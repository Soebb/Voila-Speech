package app.voilaspeech.captions

import android.Manifest
import android.app.PictureInPictureParams
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import app.voilaspeech.R
import app.voilaspeech.ui.main.MainActivity
import app.voilaspeech.voilaApp
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The live subtitles' window. Asks for the system's consent, starts [CaptionsService] and shrinks to a picture-in-picture
 * window, which floats over other apps without a permission of its own. Closing the window ends the subtitles.
 */
class CaptionsActivity : ComponentActivity() {
    private var small by mutableStateOf(false)
    private var pipError by mutableStateOf<String?>(null)
    private fun trace(message: String) = PipTrace.add(message)
    /** The consent is given: become small as soon as this window is in front again. */
    private var shrink = false
    private var pipAttempted = false
    private var showDiagnostic by mutableStateOf(false)

    private val microphone = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) askToRecord() else finish()
    }

    private val record = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val consent = result.data
        if (result.resultCode != RESULT_OK || consent == null) return@registerForActivityResult finish()
        showDiagnostic = true
        trace("Screen capture approved")
        pipError = "Screen capture approved; starting captions…"
        CaptionsService.start(this, consent)
        trace("Service start requested")
        closeWhenOff()
        shrink = true
        // The service starts asynchronously. Do not enter PiP before its state is active.
        lifecycleScope.launch {
            val active = withTimeoutOrNull(10_000L) {
                CaptionsService.state.first { it != null }
            }
            if (active == null) {
                trace("Service startup timed out")
                pipError = "Captions service did not become active."
                shrink = false
                return@launch
            }
            trace("Service active; waiting for RESUMED")
            lifecycle.withResumed {
                trace("Consent retry: " + lifecycle.currentState)
                tryEnterPip()
            }
        }
    }

    private val pipParams get() = PictureInPictureParams.Builder().setAspectRatio(Rational(21, 9)).apply {
        if (Build.VERSION.SDK_INT >= 31) setAutoEnterEnabled(CaptionsService.state.value != null).setSeamlessResizeEnabled(false)
        if (Build.VERSION.SDK_INT >= 33) setTitle(getString(R.string.captions))
    }.build()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        trace("Activity onCreate saved=${savedInstanceState != null}")
        setContent {
            val state by CaptionsService.state.collectAsStateWithLifecycle()
            val diagnostic by PipTrace.messages.collectAsStateWithLifecycle()
            // nothing to see behind the system's question
            Box(Modifier.fillMaxSize()) {
                state?.let { Captions(it, small, onClose = ::finish) }
                if (showDiagnostic && diagnostic.isNotEmpty()) {
                    BasicText(
                        text = diagnostic + "\nTap to clear",
                        modifier = Modifier.align(Alignment.TopCenter).safeDrawingPadding()
                            .background(Color(0xFF9B1C1C)).clickable { PipTrace.clear() }.padding(12.dp),
                        style = TextStyle(color = Color.White, fontSize = if (small) 9.sp else 14.sp),
                    )
                }

            }
        }
        when {
            CaptionsService.state.value != null -> closeWhenOff()
            savedInstanceState != null -> Unit // the question is still open
            voilaApp.models.installed.value.isEmpty() -> {
                startActivity(Intent(this, MainActivity::class.java))
                finish()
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
        finish()
    }

    override fun onPostResume() {
        super.onPostResume()
        trace("onPostResume: " + lifecycle.currentState)
        tryEnterPip()
    }

    // from the page back to the small window; Android 12+ does it by itself
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT < 31 && CaptionsService.state.value != null) enterPipWithDiagnostics()
    }

    private fun tryEnterPip() {
        trace("tryEnterPip: shrink=$shrink attempted=$pipAttempted state=${lifecycle.currentState}")
        if (!shrink || pipAttempted || CaptionsService.state.value == null || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        shrink = false
        pipAttempted = true
        enterPipWithDiagnostics()
    }

    private fun enterPipWithDiagnostics() {
        pipError = "Trying PiP…"
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
            pipError = "PiP: device does not report picture-in-picture support."
            trace(pipError!!)
            return
        }
        try {
            trace("Before enterPiP serviceActive=${CaptionsService.state.value != null} finishing=$isFinishing")
            pipError = if (enterPictureInPictureMode(pipParams)) null
                else "PiP: Android returned false (entry rejected)."
            trace(pipError ?: "PiP entry accepted")
        } catch (e: Exception) {
            pipError = "PiP: ${e.javaClass.simpleName}: ${e.message ?: "No error message"}"
            trace(pipError!!)
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        trace("onPictureInPictureModeChanged: $isInPictureInPictureMode")
        trace("PiP callback lifecycle=" + lifecycle.currentState)
        small = isInPictureInPictureMode
        if (isInPictureInPictureMode) setPictureInPictureParams(pipParams)
        // the window was closed, not enlarged
        else if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) finish()
    }

    override fun onStart() {
        super.onStart()
        trace("Activity onStart")
    }

    override fun onResume() {
        super.onResume()
        trace("Activity onResume")
    }

    override fun onPause() {
        trace("Activity onPause")
        super.onPause()
    }

    override fun onStop() {
        trace("Activity onStop")
        super.onStop()
    }

    override fun onDestroy() {
        trace("Activity onDestroy finishing=$isFinishing")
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
