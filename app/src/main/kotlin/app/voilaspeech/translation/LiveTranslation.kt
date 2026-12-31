package app.voilaspeech.translation

import android.content.Context
import app.voilaspeech.captions.CaptionLines
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.soebb.tinytranslate.ModelManager
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/** Offline, whole-text translation; only the newest hypothesis may update the overlay. */
internal class LiveTranslation private constructor(
    private val models: ModelManager,
    private val source: String,
    private val target: String,
    private val threads: Int,
    private val beam: Int,
    private val smooth: Boolean,
    private val publish: (CaptionLines) -> Unit,
) {
    private data class Request(val id: Long, val lines: CaptionLines, val offeredAt: Long)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val input = Channel<Request>(Channel.CONFLATED)
    private val generation = AtomicLong()
    @Volatile private var closed = false
    private var lastOffered: CaptionLines? = null // audio thread only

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
                    var draftSource = ""
                    var draftResult = ""
                    var draftShown = ""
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
                                lastStart + 250L,
                                minOf(request.offeredAt + 120L, burstStart + 500L)
                            )
                            if (now >= startAfter) break
                            delay(startAfter - now)
                        }
                        if (request.id != generation.get()) continue
                        val lines = request.lines
                        if (lines.current.isBlank()) {
                            currentSource = ""; currentResult = ""
                            previousSource = ""; previousResult = ""
                            draftSource = ""; draftResult = ""; draftShown = ""
                            withContext(Dispatchers.Main.immediate) {
                                if (!closed && request.id == generation.get()) publish(CaptionLines())
                            }
                            continue
                        }
                        if (lines.previous != previousSource) {
                            previousResult = if (lines.previous == currentSource && draftSource == currentSource) draftResult else ""
                            previousSource = lines.previous
                        }
                        if (lines.current != draftSource && !lines.current.startsWith(draftSource)) {
                            draftResult = ""; draftShown = ""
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
                                if (!closed && request.id == generation.get()) publish(output)
                            }
                        }
                        lastStart = android.os.SystemClock.elapsedRealtime()
                        val result = translator.translate(lines.current, beam, 0)
                        if (request.id != generation.get()) continue
                        if (smooth) {
                            val stable = stablePrefix(draftResult, result)
                            if (stable.startsWith(draftShown)) draftShown = stable
                            currentResult = draftShown
                        } else currentResult = result
                        draftSource = lines.current
                        draftResult = result
                        val output = CaptionLines(previousResult, currentResult)
                        withContext(Dispatchers.Main.immediate) {
                            if (!closed && request.id == generation.get()) publish(output)
                        }
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                android.util.Log.w("LiveTranslation", "Translation failed", e)
                withContext(Dispatchers.Main.immediate) { if (!closed) publish(CaptionLines(current = "Translation failed")) }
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
    }

    companion object {
        private fun stablePrefix(old: String, new: String): String {
            val a = old.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            val b = new.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            val count = a.zip(b).takeWhile { (x, y) ->
                x.trimEnd('.', '!', '?', ',', '…', '。', '؟').equals(y.trimEnd('.', '!', '?', ',', '…', '。', '؟'), ignoreCase = true)
            }.size
            return b.take(count).joinToString(" ").trimEnd('.', '!', '?', ',', '…', '。', '؟')
        }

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
                prefs.getBoolean("smooth", true), publish)
        }
    }
}
