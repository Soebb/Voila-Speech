package app.voilaspeech.translation

import android.content.Context
import app.voilaspeech.captions.CaptionLines
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.soebb.tinytranslate.ModelManager
import java.util.Locale

/** Native streams have fixed input and cumulative, revisable output. */
internal class LiveTranslation private constructor(
    private val models: ModelManager,
    private val source: String,
    private val target: String,
    private val publish: (CaptionLines) -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val input = Channel<CaptionLines>(Channel.CONFLATED)
    @Volatile private var closed = false

    init {
        scope.launch {
            try {
                models.open(source, target).use { translator ->
                    translator.setThreads(2)
                    var last = CaptionLines()
                    var currentSource = ""
                    var currentResult = ""
                    var previousSource = ""
                    var previousResult = ""
                    for (lines in input) {
                        if (lines == last) continue
                        last = lines
                        if (lines.current.isBlank()) {
                            currentSource = ""; currentResult = ""
                            previousSource = ""; previousResult = ""
                            withContext(Dispatchers.Main.immediate) { if (!closed) publish(CaptionLines()) }
                            continue
                        }
                        if (lines.previous != previousSource) {
                            previousResult = if (lines.previous == currentSource) currentResult
                                else if (lines.previous.isBlank()) "" else translator.translate(lines.previous, 2, 0)
                            previousSource = lines.previous
                        }
                        currentSource = lines.current
                        currentResult = ""
                        translator.stream(lines.current, 2, 0, false).use { stream ->
                            while (isActive) {
                                val next = stream.next() ?: break
                                currentResult = next
                                val output = CaptionLines(previousResult, currentResult)
                                withContext(Dispatchers.Main.immediate) { if (!closed) publish(output) }
                                if (!input.isEmpty) break
                            }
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
        if (code.isNotEmpty() && code != source) input.trySend(CaptionLines())
        else if (code.isNotEmpty()) input.trySend(lines)
    }

    fun close() {
        closed = true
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
            return LiveTranslation(models, source, target, publish)
        }
    }
}
