package app.voilaspeech.captions

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import app.voilaspeech.R

/** A lightweight, draggable system overlay. All calls are on the main thread. */
internal class FloatingCaptions(private val context: Context, private val onClose: () -> Unit) {
    private val wm = context.getSystemService(WindowManager::class.java)
    private var root: LinearLayout? = null
    private var text: TextView? = null
    private var params: WindowManager.LayoutParams? = null
    private val position = context.getSharedPreferences("floating_captions", Context.MODE_PRIVATE)
    private fun dp(n: Int) = (n * context.resources.displayMetrics.density + 0.5f).toInt()

    fun open() {
        if (root != null) return
        val metrics = context.resources.displayMetrics
        val layout = WindowManager.LayoutParams(
            position.getInt("width_dp", 0).let { if (it > 0) dp(it) else metrics.widthPixels - dp(24) }.coerceIn(dp(120).coerceAtMost(metrics.widthPixels), metrics.widthPixels),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (position.getFloat("x", 0.03f) * metrics.widthPixels).toInt().coerceIn(0, (metrics.widthPixels - width).coerceAtLeast(0))
            y = (position.getFloat("y", 0.65f) * metrics.heightPixels).toInt()
                .coerceIn(0, (metrics.heightPixels - dp(80)).coerceAtLeast(0))
        }
        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            filterTouchesWhenObscured = true
            background = GradientDrawable().apply {
                setColor(0xE619191F.toInt())
                cornerRadius = dp(12).toFloat()
            }
            setPadding(dp(8), dp(2), dp(8), dp(8))
        }
        val bar = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        val handle = TextView(context).apply {
            text = "━━━━"
            setTextColor(0xFFBBBBBB.toInt())
            gravity = Gravity.CENTER
            contentDescription = context.getString(R.string.captions)
        }
        bar.addView(handle, LinearLayout.LayoutParams(0, dp(32), 1f))
        val close = TextView(context).apply {
            text = "×"
            textSize = 24f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            contentDescription = context.getString(R.string.stop_listening)
            setOnClickListener { onClose() }
        }
        bar.addView(close, LinearLayout.LayoutParams(dp(40), dp(32)))
        panel.addView(bar)
        val label = TextView(context).apply {
            textSize = 20f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = position.getInt("lines", 4).coerceIn(1, 8)
            minLines = maxLines
            setPadding(dp(8), dp(4), dp(8), dp(8))
            text = ""
        }
        panel.addView(label, LinearLayout.LayoutParams(-1, -2))
        val grip = TextView(context).apply {
            text = "◢"
            textSize = 20f
            setTextColor(0xFFBBBBBB.toInt())
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            contentDescription = "Resize subtitles"
        }
        panel.addView(grip, LinearLayout.LayoutParams(-1, dp(36)))
        var resizeX = 0f
        var resizeY = 0f
        var initialWidth = 0
        var initialLines = 0
        grip.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    resizeX = event.rawX; resizeY = event.rawY
                    initialWidth = layout.width; initialLines = label.maxLines
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val maxWidth = (metrics.widthPixels - layout.x).coerceAtLeast(1)
                    layout.width = (initialWidth + event.rawX - resizeX).toInt()
                        .coerceIn(dp(120).coerceAtMost(maxWidth), maxWidth)
                    val lines = (initialLines + ((event.rawY - resizeY) / (label.lineHeight * 0.8f).coerceAtLeast(1f)).toInt()).coerceIn(1, 8)
                    label.maxLines = lines
                    label.minLines = lines
                    runCatching { wm.updateViewLayout(panel, layout) }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    position.edit().putInt("width_dp", (layout.width / metrics.density).toInt()).putInt("lines", label.maxLines).apply()
                    true
                }
                else -> true
            }
        }
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        handle.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX; downY = event.rawY
                    startX = layout.x; startY = layout.y
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    layout.x = (startX + event.rawX - downX).toInt().coerceIn(0, (metrics.widthPixels - layout.width).coerceAtLeast(0))
                    layout.y = (startY + event.rawY - downY).toInt().coerceIn(0, (metrics.heightPixels - panel.height).coerceAtLeast(0))
                    runCatching { wm.updateViewLayout(panel, layout) }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    position.edit()
                        .putFloat("x", layout.x.toFloat() / metrics.widthPixels.coerceAtLeast(1))
                        .putFloat("y", layout.y.toFloat() / metrics.heightPixels.coerceAtLeast(1))
                        .apply()
                    true
                }
                else -> true
            }
        }
        wm.addView(panel, layout)
        root = panel
        text = label
        params = layout
    }

    fun show(state: CaptionsService.State) {
        // Keep the last displayed subtitle until a new one is available.
        if (!state.failed && state.lines.current.isBlank() && state.lines.previous.isBlank()) return
        text?.text = when {
            state.failed -> context.getString(R.string.status_error)
            state.lines.current.isBlank() -> state.lines.previous
            state.lines.previous.isBlank() -> state.lines.current
            else -> state.lines.previous + "\n" + state.lines.current
        }
    }

    fun close() {
        val view = root ?: return
        root = null
        text = null
        params = null
        runCatching { wm.removeView(view) }
    }
}
