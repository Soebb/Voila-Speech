package app.voilaspeech.captions

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import java.io.File

/** File-only diagnostics; never participates in the caption UI or PiP lifecycle. */
object PipFileLog {
    private fun file(context: Context) = File(context.filesDir, "pip-diagnostics.txt")

    @Synchronized
    fun write(context: Context, message: String) {
        try {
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
