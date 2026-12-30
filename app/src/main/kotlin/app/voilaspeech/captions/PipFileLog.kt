package app.voilaspeech.captions

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** File-only diagnostics; never participates in the caption UI or PiP lifecycle. */
object PipFileLog {
    private val _messages = MutableStateFlow("")
    val messages = _messages.asStateFlow()
    fun clear() { _messages.value = "" }

    private fun file(context: Context) = File(context.filesDir, "pip-diagnostics.txt")

    @Synchronized
    fun write(context: Context, message: String) {
        try {
            _messages.update { (it + "\n" + "${SystemClock.elapsedRealtime()} $message").trim().lineSequence().toList().takeLast(14).joinToString("\n") }
            val f = file(context)
            if (f.length() > 2_000_000) {
                val previous = File(context.filesDir, "pip-diagnostics-previous.txt")
                previous.delete()
                f.renameTo(previous)
            }
            f.appendText("${System.currentTimeMillis()} (+${SystemClock.elapsedRealtime()}ms) $message\n")
        } catch (_: Exception) {
            // Diagnostics must not interrupt captions.
        }
    }

    @Synchronized
    fun export(context: Context, uri: Uri) {
        context.contentResolver.openOutputStream(uri)?.bufferedWriter()?.use { out ->
            val previous = File(context.filesDir, "pip-diagnostics-previous.txt")
            if (previous.exists()) { out.write(previous.readText()); out.write("\n") }
            val current = file(context)
            if (current.exists()) out.write(current.readText())
        } ?: error("Cannot open destination")
    }
}
