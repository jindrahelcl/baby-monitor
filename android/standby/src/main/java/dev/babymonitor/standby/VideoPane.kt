package dev.babymonitor.standby

import android.annotation.SuppressLint
import android.app.Activity
import android.app.PictureInPictureParams
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.util.Rational
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/** Reuse the same image surface through status updates, fullscreen and PiP.
 * The remote camera never receives zoom or pan commands. */
@SuppressLint("ViewConstructor")
internal class VideoPane(
    private val screen: Activity,
    toggleFull: () -> Unit,
    stop: () -> Unit
) : FrameLayout(screen) {
    private fun dp(value: Int) = (value * resources.displayMetrics.density + .5f).toInt()
    private val picture = ImageView(screen).apply {
        scaleType = ImageView.ScaleType.MATRIX
        contentDescription = "Live view from monitor"
    }
    private val caption = TextView(screen).apply {
        gravity = Gravity.CENTER
        setPadding(dp(8), dp(6), dp(8), dp(6))
        setTextColor(Color.WHITE)
        setBackgroundColor(0xa0000000.toInt())
        textSize = 14f
    }
    private val controls = LinearLayout(screen).apply {
        gravity = Gravity.CENTER
        setBackgroundColor(0xbf000000.toInt())
    }
    private val matrix = Matrix()
    private var zoom = 1f
    private var dx = 0f
    private var dy = 0f
    private var frameWidth = 0
    private var frameHeight = 0
    private var status = ""
    private var pip = false
    private val fullButton: Button
    private val stopButton: Button

    init {
        keepScreenOn = true
        setBackgroundColor(Color.BLACK)
        addView(picture, LayoutParams(-1, -1))
        addView(caption, LayoutParams(-1, -2, Gravity.TOP))
        addView(controls, LayoutParams(-1, dp(48), Gravity.BOTTOM))
        fun button(title: String, description: String, action: () -> Unit) = Button(screen).apply {
            text = title
            textSize = 14f
            isAllCaps = false
            contentDescription = description
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, 0)
            setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener { action() }
        }
        controls.addView(button("−", "Zoom out") { scale(1 / 1.5f) }, dp(48), -1)
        controls.addView(button("+", "Zoom in") { scale(1.5f) }, dp(48), -1)
        fullButton = button("Full screen", "Full screen", toggleFull)
        controls.addView(fullButton, LinearLayout.LayoutParams(0, -1, 1f))
        if (screen.packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
            controls.addView(button("PiP", "Picture in picture") { enterPip() }, dp(48), -1)
        }
        stopButton = button("Stop", "Stop watching", stop)
        controls.addView(stopButton, dp(52), -1)
        gestures()
    }

    fun mode(full: Boolean, inPip: Boolean, message: String) {
        pip = inPip
        status = message
        fullButton.text = if (full) "Exit" else "Full screen"
        fullButton.contentDescription = if (full) "Exit full screen" else "Full screen"
        controls.visibility = if (pip) GONE else VISIBLE
        stopButton.visibility = if (full) VISIBLE else GONE
        updateCaption()
    }

    private fun updateCaption() {
        caption.text = status.ifEmpty { "Waiting for video…" }
        caption.visibility = if (pip && frameWidth > 0) GONE else VISIBLE
    }

    fun frame(bitmap: Bitmap?) {
        val w = bitmap?.width ?: 0
        val h = bitmap?.height ?: 0
        if (bitmap == null) picture.setImageDrawable(null) else picture.setImageBitmap(bitmap)
        if (w != frameWidth || h != frameHeight) {
            frameWidth = w
            frameHeight = h
            applyZoom()
            updateCaption()
        }
    }

    private fun enterPip() {
        val ratio = if (frameHeight == 0) 4f / 3 else frameWidth.toFloat() / frameHeight
        val aspect = Rational((ratio.coerceIn(.45f, 2.3f) * 1000).toInt(), 1000)
        val entered = try {
            // Enter only after a tap. Hiding the app normally stops video.
            val params = PictureInPictureParams.Builder().setAspectRatio(aspect)
            val bounds = android.graphics.Rect()
            if (picture.getGlobalVisibleRect(bounds)) params.setSourceRectHint(bounds)
            screen.enterPictureInPictureMode(params.build())
        } catch (_: RuntimeException) { false }
        if (!entered) Toast.makeText(screen, "Picture in picture unavailable", Toast.LENGTH_SHORT).show()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun gestures() {
        val pinch = ScaleGestureDetector(screen, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                scale(detector.scaleFactor)
                return true
            }
        })
        var x = 0f
        var y = 0f
        picture.setOnTouchListener { view, event ->
            if (event.pointerCount > 1 || zoom > 1f) view.parent.requestDisallowInterceptTouchEvent(true)
            pinch.onTouchEvent(event)
            if (event.actionMasked == MotionEvent.ACTION_MOVE && event.pointerCount == 1 && zoom > 1f) {
                dx += event.x - x
                dy += event.y - y
                applyZoom()
            }
            val pointer = if (event.actionMasked == MotionEvent.ACTION_POINTER_UP && event.actionIndex == 0) 1 else 0
            x = event.getX(pointer)
            y = event.getY(pointer)
            true
        }
    }

    private fun scale(factor: Float) {
        zoom = (zoom * factor).coerceIn(1f, 4f)
        applyZoom()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        applyZoom()
    }

    private fun applyZoom() {
        if (frameWidth == 0 || frameHeight == 0 || width == 0 || height == 0) return
        val factor = zoom * minOf(width.toFloat() / frameWidth, height.toFloat() / frameHeight)
        val x = (width - frameWidth * factor) / 2
        val y = (height - frameHeight * factor) / 2
        dx = dx.coerceIn(minOf(0f, x), maxOf(0f, -x))
        dy = dy.coerceIn(minOf(0f, y), maxOf(0f, -y))
        matrix.setScale(factor, factor)
        matrix.postTranslate(x + dx, y + dy)
        picture.imageMatrix = matrix
    }
}
