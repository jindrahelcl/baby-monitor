package dev.babymonitor.standby

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.view.KeyEvent
import android.view.MotionEvent
import android.widget.Button

/** The same view receives both ends of a press, including during status updates. */
@SuppressLint("ViewConstructor", "AppCompatCustomView")
internal class ListenButton(context: Context) : Button(context) {
    private var target: Link? = null
    private var held: Link? = null
    private var pointer = -1
    private var key = -1
    private var symbol: Drawable? = null
    private val finish = Runnable { release() }

    // Center the icon and the text together without changing the accessible label.
    fun icon(value: Drawable?) {
        symbol = value
        val space = if (value == null) 0 else value.bounds.width() + context.dp(9)
        setPaddingRelative(context.dp(10) + space, context.dp(10), context.dp(10), context.dp(10))
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val icon = symbol ?: return
        val textLayout = layout ?: return
        val start = (0 until textLayout.lineCount).minOfOrNull { textLayout.getLineLeft(it) } ?: 0f
        val left = if (layoutDirection == LAYOUT_DIRECTION_RTL) width - paddingStart else context.dp(10) + start
        canvas.save()
        canvas.translate(left.toFloat(), (height - icon.bounds.height()) / 2f)
        icon.draw(canvas)
        canvas.restore()
    }

    fun listenTo(link: Link?) {
        if (target !== link) {
            target = link
            release()
        }
    }

    private fun press(link: Link) {
        held = link
        isPressed = true
        link.preview(true)
    }

    fun release() {
        removeCallbacks(finish)
        val old = held ?: return
        held = null
        pointer = -1
        key = -1
        isPressed = false
        old.preview(false)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val link = target ?: return super.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                release()
                pointer = event.getPointerId(0)
                parent?.requestDisallowInterceptTouchEvent(true)
                press(link)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> release()
            MotionEvent.ACTION_POINTER_UP -> if (event.getPointerId(event.actionIndex) == pointer) release()
        }
        return true
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val link = target
        if (link == null || keyCode !in listOf(KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_DPAD_CENTER))
            return super.onKeyDown(keyCode, event)
        if (event.repeatCount == 0) {
            release()
            key = keyCode
            press(link)
        }
        return true
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode != key) return super.onKeyUp(keyCode, event)
        release()
        return true
    }

    // Accessibility services can send a single click without a press/release pair.
    override fun performClick(): Boolean {
        val link = target ?: return super.performClick()
        if (held != null) release() else {
            press(link)
            postDelayed(finish, 5000)
        }
        return true
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) release()
    }

    override fun onDetachedFromWindow() {
        release()
        super.onDetachedFromWindow()
    }
}
