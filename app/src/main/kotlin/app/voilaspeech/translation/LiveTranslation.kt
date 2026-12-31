package app.voilaspeech.translation

import android.content.Context
import app.voilaspeech.captions.CaptionLines
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.soebb.tinytranslate.IncrementalTranslationSession
import org.soebb.tinytranslate.TranslationOptions
import org.soebb.tinytranslate.ModelManager
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/** Latest-input-wins translation using the experimental session API. */
internal class LiveTranslation private constructor(
    private val models: ModelManager,
    private val source: String,
    private val target: String,
    private val threads: Int,
    private val beam: Int,
    private val streamDelayMs: Long,
    private val publish: (CaptionLines) -> Unit,
) {
    private data class Request(val id: Long, val lines: CaptionLines, val offeredAt: Long)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val input = Channel<Request>(Channel.CONFLATED)
    private val generation = AtomicLong()
    private val lock = Any()
    @Volatile private var closed = false
    private var lastOffered: CaptionLines? = null // audio thread only
    private var session: IncrementalTranslationSession? = null
    private var activeRevision = -1L
    private var activeRequest: Request? = null
    private var lastPublished: CaptionLines? = null
    private var previousResult = ""

    private fun show(id: Long, output: CaptionLines) {
        scope.launch(Dispatchers.Main.immediate) {
            if (!closed && id == generation.get()) publish(output)
        }
    }

    init {
        scope.launch {
            try {
                models.open(source, target).use { translator ->
                    translator.setThreads(threads)
                    val options = TranslationOptions.Builder().beamSize(beam).controls(0).build()
                    var previousTranslator: org.soebb.tinytranslate.TinyTranslate? = null
                    var cachedPreviousSource = ""
                    var cachedPreviousResult = ""
                    try {
                        val live = translator.incremental(options, object : IncrementalTranslationSession.Listener {
                            override fun onUpdate(result: IncrementalTranslationSession.Result) {
                                synchronized(lock) {
                                    val req = activeRequest ?: return
                                    if (closed || req.id != generation.get() || result.revision != activeRevision) return
                                    // Cumulative snapshots may revise their suffix. The library's
                                    // stablePrefix is best-effort, not a committed prefix.
                                    val output = CaptionLines(previousResult, result.text)
                                    if (output != lastPublished) {
                                        lastPublished = output
                                        show(req.id, output)
                                    }
                                }
                            }
                            override fun onError(revision: Long, error: Throwable) {
                                synchronized(lock) {
                                    val req = activeRequest ?: return
                                    if (closed || req.id != generation.get() || revision != activeRevision) return
                                    android.util.Log.w("LiveTranslation", "Translation failed", error)
                                }
                            }
                        })
                        synchronized(lock) { session = live }
                        var lastStart = 0L
                        try {
                            for (first in input) {
                                var request = first
                                val burstStart = android.os.SystemClock.elapsedRealtime()
                                while (isActive) {
                                    while (true) {
                                        val newer = input.tryReceive().getOrNull() ?: break
                                        request = newer
                                    }
                                    if (request.id != generation.get()) break
                                    val now = android.os.SystemClock.elapsedRealtime()
                                    val startAfter = maxOf(lastStart + streamDelayMs,
                                        minOf(request.offeredAt + streamDelayMs, burstStart + maxOf(500L, streamDelayMs * 2)))
                                    if (now >= startAfter) break
                                    delay(startAfter - now)
                                }
                                if (request.id != generation.get()) continue
                                val lines = request.lines
                                if (lines.current.isBlank()) {
                                    synchronized(lock) {
                                        previousResult = ""; lastPublished = null
                                    }
                                    show(request.id, CaptionLines())
                                    continue
                                }
                                var prev = ""
                                if (lines.previous.isNotBlank()) {
                                    if (lines.previous != cachedPreviousSource) {
                                        // The live session owns its translator; use a separate one
                                        // only when the previous line needs a complete translation.
                                        if (previousTranslator == null) {
                                            previousTranslator = models.open(source, target)
                                            previousTranslator.setThreads(threads)
                                        }
                                        cachedPreviousResult = previousTranslator.translate(lines.previous, options)
                                        cachedPreviousSource = lines.previous
                                    }
                                    prev = cachedPreviousResult
                                }
                                if (request.id != generation.get()) continue
                                synchronized(lock) {
                                    if (request.id != generation.get() || closed) return@synchronized
                                    previousResult = prev
                                    lastPublished = null
                                    activeRequest = request
                                    activeRevision = live.update(lines.current)
                                    lastStart = android.os.SystemClock.elapsedRealtime()
                                }
                            }
                        } finally {
                            synchronized(lock) { session = null; activeRequest = null; live.close() }
                        }
                    } finally {
                        previousTranslator?.close()
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                android.util.Log.w("LiveTranslation", "Translation failed", e)
                if (!closed) show(generation.get(), CaptionLines(current = "Translation failed"))
            }
        }
    }

    fun offer(lines: CaptionLines, lang: String) {
        if (closed) return
        val code = lang.lowercase(Locale.ROOT).replace('_', '-').substringBefore('-')
        val next = if (code.isNotEmpty() && code == source) lines else CaptionLines()
        if (next == lastOffered) return
        lastOffered = next
        synchronized(lock) {
            val id = generation.incrementAndGet()
            activeRequest = null
            session?.cancel()
            input.trySend(Request(id, next, android.os.SystemClock.elapsedRealtime()))
        }
    }

    fun close() {
        synchronized(lock) {
            closed = true
            generation.incrementAndGet()
            activeRequest = null
            session?.close()
            session = null
        }
        input.close()
        scope.cancel()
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
                prefs.getInt("stream_delay_ms", 250).takeIf { it in listOf(150, 200, 250, 300, 350, 450, 600) }?.toLong() ?: 250L, publish)
        }
    }
}
