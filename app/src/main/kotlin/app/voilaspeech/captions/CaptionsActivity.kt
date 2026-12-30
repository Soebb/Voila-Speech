package app.voilaspeech.captions

import android.Manifest
import android.app.PictureInPictureParams
import android.content.Intent
import android.content.res.Configuration
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewTreeObserver
import androidx.lifecycle.Lifecycle
import android.util.Rational
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import app.voilaspeech.R
import app.voilaspeech.ui.main.MainActivity
import app.voilaspeech.voilaApp
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * The live subtitles' window. Asks for the system's consent, starts [CaptionsService] and shrinks to a picture-in-picture
 * window, which floats over other apps without a permission of its own. Closing the window ends the subtitles.
 */
class CaptionsActivity : ComponentActivity() {
    private var small by mutableStateOf(false)
    /** The consent is given: become small as soon as this window is in front again. */
    private var shrink = false
    private var entryPending = false
    private var drawListener: ViewTreeObserver.OnDrawListener? = null

    private val microphone = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) askToRecord() else finishLogged("microphone permission denied")
    }

    private val record = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val consent = result.data
        if (result.resultCode != RESULT_OK || consent == null) return@registerForActivityResult finishLogged("screen capture consent denied or missing")
        PipFileLog.write(this, "Screen capture approved")
        CaptionsService.start(this, consent)
        closeWhenOff()
        shrink = true
        schedulePipWhenReady()
    }

    private val window get() = PictureInPictureParams.Builder().setAspectRatio(Rational(21, 9)).apply {
        if (Build.VERSION.SDK_INT >= 31) setAutoEnterEnabled(CaptionsService.state.value != null).setSeamlessResizeEnabled(false)
        if (Build.VERSION.SDK_INT >= 33) setTitle(getString(R.string.captions))
    }.build()

    override fun onCreate(savedInstanceState: Bundle?) {
        PipFileLog.write(this, "Activity create saved=${savedInstanceState != null}")
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            val state by CaptionsService.state.collectAsStateWithLifecycle()
            val diagnostic by PipFileLog.messages.collectAsStateWithLifecycle()
            Box(Modifier.fillMaxSize()) {
                state?.let { Captions(it, small, onClose = { finishLogged("close button") }) }
                if (!small && diagnostic.isNotEmpty()) {
                    BasicText(text = diagnostic + "\nTap to clear",
                        modifier = Modifier.align(Alignment.TopCenter).safeDrawingPadding()
                            .background(Color(0xFF9B1C1C)).clickable { PipFileLog.clear() }.padding(12.dp),
                        style = TextStyle(color = Color.White, fontSize = 14.sp))
                }
            }
        }
        when {
            CaptionsService.state.value != null -> closeWhenOff()
            savedInstanceState != null -> Unit // the question is still open
            voilaApp.models.installed.value.isEmpty() -> {
                startActivity(Intent(this, MainActivity::class.java))
                finishLogged("no installed model")
            }
            else -> microphone.launch(Manifest.permission.RECORD_AUDIO) // answers at once if it is granted
        }
    }

    private fun askToRecord() {
        val manager = getSystemService(MediaProjectionManager::class.java)
        record.launch(
            // without the choice of a single app: the sound always comes from all of them. Android 17 has a builder that
            // takes a reason to show, but offers the single app again and leaves the reason out
            if (Build.VERSION.SDK_INT >= 34) manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            else manager.createScreenCaptureIntent(),
        )
    }

    /** Turned off from the tile or by the system. */
    private fun closeWhenOff() = lifecycleScope.launch {
        CaptionsService.state.dropWhile { it == null }.first { it == null }
        finishLogged("service state became null")
    }

    private fun finishLogged(reason: String) {
        PipFileLog.write(this, "Activity finish: $reason")
        finish()
    }

    override fun onStart() {
        super.onStart()
        PipFileLog.write(this, "Activity start pip=$isInPictureInPictureMode")
    }

override fun onResume() {
        super.onResume()
        PipFileLog.write(this, "Activity resume")
    }

    override fun onPause() {
        PipFileLog.write(this, "Activity pause pip=$isInPictureInPictureMode")
        super.onPause()
    }

    override fun onStop() {
        PipFileLog.write(this, "Activity stop pip=$isInPictureInPictureMode")
        super.onStop()
    }

    override fun onPostResume() {
        super.onPostResume()
        schedulePipWhenReady()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        PipFileLog.write(this, "Window focus=$hasFocus pip=$isInPictureInPictureMode")
        if (hasFocus) schedulePipWhenReady()
    }

    /** Enter only after the consent dialog has returned and a focused window has drawn.
     * A posted callback alone can run before the first traversal of the resumed window.
     */
    private fun schedulePipWhenReady() {
        if (!shrink || entryPending || isFinishing || isDestroyed ||
            !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || !hasWindowFocus()) return
        val decor = getWindow().decorView
        entryPending = true
        val listener = object : ViewTreeObserver.OnDrawListener {
            override fun onDraw() {
                // Removing an OnDrawListener during dispatch is not allowed.
                decor.post {
                    removeDrawListener()
                    entryPending = false
                    if (!shrink || isFinishing || isDestroyed) return@post
                    if (!hasWindowFocus() || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                        schedulePipWhenReady()
                        return@post
                    }
                    shrink = false
                    PipFileLog.write(this@CaptionsActivity, "Draw completed; requesting PiP")
                    runCatching { enterPictureInPictureMode(window) }
                        .onSuccess { PipFileLog.write(this@CaptionsActivity, "PiP request result=$it") }
                        .onFailure { PipFileLog.write(this@CaptionsActivity, "PiP error: $it") }
                }
            }
        }
        drawListener = listener
        decor.viewTreeObserver.addOnDrawListener(listener)
        decor.invalidate()
    }

    private fun removeDrawListener() {
        val listener = drawListener ?: return
        val observer = getWindow().decorView.viewTreeObserver
        if (observer.isAlive) observer.removeOnDrawListener(listener)
        drawListener = null
    }

    // from the page back to the small window; Android 12+ does it by itself
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT < 31 && CaptionsService.state.value != null) runCatching { enterPictureInPictureMode(window) }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        PipFileLog.write(this, "PiP changed=$isInPictureInPictureMode lifecycle=${lifecycle.currentState}")
        small = isInPictureInPictureMode
        if (isInPictureInPictureMode) setPictureInPictureParams(window)
        // the window was closed, not enlarged
        else if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) finishLogged("PiP false while below STARTED")
    }

    override fun onDestroy() {
        removeDrawListener()
        PipFileLog.write(this, "Activity destroy finishing=$isFinishing")
        if (isFinishing) stopService(Intent(this, CaptionsService::class.java))
        super.onDestroy()
    }
}

@Composable
private fun Captions(state: CaptionsService.State, small: Boolean, onClose: () -> Unit) {
    Box(Modifier.fillMaxSize().background(Color(0xFF141218)), contentAlignment = Alignment.Center) {
        val lines = state.lines
        val hint = when {
            state.failed -> stringResource(R.string.status_error)
            lines.current.isEmpty() -> stringResource(R.string.captions_waiting)
            else -> null
        }
        BasicText(
            text = buildAnnotatedString {
                if (hint != null) {
                    withStyle(SpanStyle(color = FADED)) { append(hint) }
                } else {
                    if (lines.previous.isNotEmpty()) withStyle(SpanStyle(color = FADED)) { append(lines.previous + "\n") }
                    append(lines.current)
                }
            },
            style = TextStyle(color = Color.White, textAlign = TextAlign.Center, fontWeight = FontWeight.Medium, lineHeight = 1.25.em),
            // as large as the window allows
            autoSize = TextAutoSize.StepBased(minFontSize = 9.sp, maxFontSize = if (small) 18.sp else 30.sp, stepSize = 0.5.sp),
            modifier = if (small) Modifier.padding(8.dp) else Modifier.safeDrawingPadding().padding(24.dp, 72.dp),
        )
        if (!small) {
            IconButton(onClick = onClose, modifier = Modifier.align(Alignment.TopEnd).safeDrawingPadding().padding(8.dp)) {
                Icon(painterResource(R.drawable.ic_close), stringResource(R.string.stop_listening), tint = Color.White)
            }
        }
    }
}

private val FADED = Color.White.copy(alpha = 0.6f)
