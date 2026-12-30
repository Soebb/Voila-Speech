package app.voilaspeech.captions

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import app.voilaspeech.ui.main.MainActivity
import app.voilaspeech.voilaApp

/** Requests the overlay and recording permissions before starting the capture service. */
class CaptionsActivity : ComponentActivity() {
    private val overlay = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (Settings.canDrawOverlays(this)) requestMic() else finish()
    }
    private val microphone = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) askToRecord() else finish()
    }
    private val record = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val consent = result.data
        if (result.resultCode == RESULT_OK && consent != null) CaptionsService.start(this, consent)
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return
        if (CaptionsService.state.value != null) { finish(); return }
        if (voilaApp.models.installed.value.isEmpty()) {
            startActivity(Intent(this, MainActivity::class.java))
            finish()
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            overlay.launch(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + packageName)))
        } else requestMic()
    }

    private fun requestMic() = microphone.launch(Manifest.permission.RECORD_AUDIO)

    private fun askToRecord() {
        val manager = getSystemService(MediaProjectionManager::class.java)
        record.launch(if (Build.VERSION.SDK_INT >= 34)
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        else manager.createScreenCaptureIntent())
    }
}
