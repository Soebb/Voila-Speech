package app.voilaspeech.translation

import android.content.Context
import app.voilaspeech.captions.CaptionLines
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.soebb.tinytranslate.ModelManager
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/** Offline native output streaming; publish the latest cumulative draft immediately. */
internal class LiveTranslation private constructor(
    private val models: ModelManager,
    private val source: String,
    private val target: String,
    private val threads: Int,
    private val beam: Int,
    private val streamDelayMs: Long,
    private val minReadingMs: Long,
    private val maxReadingMs: Long,
    private val publish: (CaptionLines) -> Unit,
) {
    private data class Request(val id: Long, val lines: CaptionLines, val offeredAt: Long)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val input = Channel<Request>(Channel.CONFLATED)
    private val generation = AtomicLong()
    @Volatile private var closed = false
    private var lastOffered: CaptionLines? = null // audio thread only

    // Each displayed line has its own deadline, independent of incoming tokens.
    private val displayScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var displayed = CaptionLines()
    private var lastOutput = CaptionLines()
    private var previousJob: Job? = null
    private var currentJob: Job? = null
    private var previousExpired = false
    private var currentExpired = false

    private fun readingTime(line: String): Long =
        (1200L + line.length * 35L).coerceIn(minReadingMs, maxReadingMs)

    private fun emitDisplayed() {
        if (!closed) publish(displayed)
    }

    private fun display(output: CaptionLines) {
        if (closed) return
        if (output.current.isBlank() && output.previous.isBlank()) {
            previousJob?.cancel()
            currentJob?.cancel()
            displayed = CaptionLines()
            lastOutput = CaptionLines()
            previousExpired = false
            currentExpired = false
            emitDisplayed()
            return
        }
        // A previous-only intermediate result must not replace the current stream.
        if (output.current.isBlank()) return
        val newSentence = lastOutput.current.isBlank() ||
            output.previous != lastOutput.previous
        if (newSentence) {
            currentJob?.cancel()
            currentExpired = false
            currentJob = displayScope.launch {
                delay(readingTime(output.current))
                currentExpired = true
                displayed = displayed.copy(current = "")
                emitDisplayed()
            }
        }
        if (output.previous != lastOutput.previous) {
            previousJob?.cancel()
            previousExpired = false
            if (output.previous.isNotBlank()) {
                previousJob = displayScope.launch {
                    delay(readingTime(output.previous))
                    previousExpired = true
                    displayed = displayed.copy(previous = "")
                    emitDisplayed()
                }
            }
        }
        lastOutput = output
        displayed = CaptionLines(
            previous = if (previousExpired) "" else output.previous,
            current = if (currentExpired) "" else output.current,
        )
        emitDisplayed()
    }

    init {
        scope.launch {
            try {
                models.open(source, target).use { translator ->
                    translator.setThreads(threads)
                    var currentSource = ""
                    var currentResult = ""
                    var previousSource = ""
                    var previousResult = ""
                    var lastStart = 0L
                    for (first in input) {
                        var request = first
                        // Let a burst of partial recognition updates settle before
                        // starting a fixed-input native stream. Bound the wait so
                        // continuous speech cannot postpone translation indefinitely.
                        val burstStart = android.os.SystemClock.elapsedRealtime()
                        while (isActive) {
                            while (true) {
                                val newer = input.tryReceive().getOrNull() ?: break
                                request = newer
                            }
                            if (request.id != generation.get()) break
                            val now = android.os.SystemClock.elapsedRealtime()
                            val startAfter = maxOf(
                                lastStart + streamDelayMs,
                                minOf(request.offeredAt + streamDelayMs, burstStart + maxOf(500L, streamDelayMs * 2))
                            )
                            if (now >= startAfter) break
                            delay(startAfter - now)
                        }
                        if (request.id != generation.get()) continue
                        val lines = request.lines
                        if (lines.current.isBlank()) {
                            currentSource = ""; currentResult = ""
                            previousSource = ""; previousResult = ""
                            withContext(Dispatchers.Main.immediate) {
                                if (!closed && request.id == generation.get()) display(CaptionLines())
                            }
                            continue
                        }
                        if (lines.previous != previousSource) {
                            previousResult = if (lines.previous == currentSource) currentResult else ""
                            previousSource = lines.previous
                        }
                        currentSource = lines.current
                        currentResult = ""
                        // Finish the previous line before starting the current one.
                        if (previousSource.isNotBlank() && previousResult.isBlank()) {
                            val result = translator.translate(previousSource, beam, 0)
                            if (request.id != generation.get()) continue
                            previousResult = result
                            val output = CaptionLines(previousResult, currentResult)
                            withContext(Dispatchers.Main.immediate) {
                                if (!closed && request.id == generation.get()) display(output)
                            }
                        }
                        lastStart = android.os.SystemClock.elapsedRealtime()
                        translator.stream(lines.current, beam, 0, false).use { stream ->
                            while (isActive && request.id == generation.get()) {
                                val next = stream.next() ?: break
                                if (request.id != generation.get()) break
                                // Native stream returns cumulative text, not a token delta.
                                currentResult = next
                                val output = CaptionLines(previousResult, currentResult)
                                withContext(Dispatchers.Main.immediate) {
                                    if (!closed && request.id == generation.get()) display(output)
                                }
                            }
                        }
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                android.util.Log.w("LiveTranslation", "Translation failed", e)
                withContext(Dispatchers.Main.immediate) { if (!closed) display(CaptionLines(current = "Translation failed")) }
            }
        }
    }

    fun offer(lines: CaptionLines, lang: String) {
        if (closed) return
        val code = lang.lowercase(Locale.ROOT).replace('_', '-').substringBefore('-')
        val next = if (code.isNotEmpty() && code == source) lines else CaptionLines()
        if (next == lastOffered) return
        lastOffered = next
        val id = generation.incrementAndGet()
        input.trySend(Request(id, next, android.os.SystemClock.elapsedRealtime()))
    }

    fun close() {
        closed = true
        generation.incrementAndGet()
        input.close()
        scope.cancel()
        displayScope.cancel()
    }

    companion object {
        fun create(context: Context, publish: (CaptionLines) -> Unit): LiveTranslation? {
            val prefs = TranslationModels.prefs(context)
            if (!prefs.getBoolean("enabled", false)) return null
            val source = prefs.getString("source", "en") ?: "en"
            val target = prefs.getString("target", "fa") ?: "fa"
            val models = ModelManager(context)
            if (source == target || !models.isInstalled(source, target)) return null
            return LiveTranslation(models, source, target,
                prefs.getInt("threads", 2).coerceIn(1, 8),
                prefs.getInt("beam", 1).coerceIn(1, 4),
                prefs.getInt("stream_delay_ms", 250).takeIf { it in listOf(150, 200, 250, 300, 350, 450, 600) }?.toLong() ?: 250L,
                prefs.getInt("min_reading_ms", 1200).coerceAtLeast(0).toLong(),
                prefs.getInt("max_reading_ms", 3500).coerceAtLeast(prefs.getInt("min_reading_ms", 1200)).toLong(),
                publish)
        }
    }
}
