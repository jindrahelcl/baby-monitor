package dev.babymonitor.standby

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.*
import android.graphics.drawable.*
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.*
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlin.math.roundToInt

internal const val LAKE = 0xff0b202a.toInt()
internal const val INK = 0xff0a342f.toInt()
internal const val MINT = 0xffa7f3d0.toInt()
internal const val WHITE = 0xfff4faf8.toInt()
internal const val GREY = 0xffadc2c8.toInt()
internal const val WARM = 0xffffd3a1.toInt()
internal const val PANEL = 0xff142f3a.toInt()
private const val LINE = 0xff27444e.toInt()
private const val SKY = 0xff142d40.toInt()

internal fun Context.dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()
internal fun Context.symbol(id: Int, tint: Int = MINT, size: Int = 20) = getDrawable(id)!!.mutate().apply {
    setBounds(0, 0, dp(size), dp(size))
    setTint(tint)
}

private fun Context.rounded(color: Int, radius: Int = 18) = GradientDrawable().apply {
    setColor(color)
    cornerRadius = dp(radius).toFloat()
}

private fun Context.feedback(color: Int = Color.TRANSPARENT, radius: Int = 16) =
    RippleDrawable(ColorStateList.valueOf(0x302aab9a), rounded(color, radius), rounded(WHITE, radius))

internal fun Context.word(value: String, size: Int, tint: Int = WHITE, bold: Boolean = false) =
    TextView(this).apply {
        text = value
        typeface = resources.getFont(if (bold) R.font.dm_bold else R.font.dm_regular)
        textSize = size.toFloat()
        includeFontPadding = false
        letterSpacing = if (bold) -.035f else -.012f
        setTextColor(tint)
    }

internal fun Context.tool(icon: Int, label: String, tap: () -> Unit) = ImageButton(this).apply {
    setImageDrawable(symbol(icon, WHITE, 22))
    contentDescription = label
    background = feedback(radius = 28)
    setOnClickListener { tap() }
}

internal fun LinearLayout.line() {
    addView(View(context).apply { setBackgroundColor(LINE) }, -1, context.dp(1))
}

internal fun LinearLayout.row(id: Int, name: String, value: String = "", highlighted: Boolean = false,
                              arrow: Int = R.drawable.ic_chevron_right, tap: (() -> Unit)? = null) {
    val c = context
    val item = LinearLayout(c).apply {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = c.dp(56)
        setPadding(0, c.dp(8), 0, c.dp(8))
        if (tap != null) {
            isFocusable = true
            background = c.feedback()
            setOnClickListener { tap() }
        }
        addView(ImageView(c).apply { setImageDrawable(c.symbol(id)) }, c.dp(20), c.dp(20))
        addView(c.word(name, 15), LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = c.dp(11) })
        if (value.isNotEmpty()) addView(c.word(value, 14, if (highlighted) MINT else GREY).apply {
            maxWidth = c.dp(120)
            gravity = Gravity.END
        }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = c.dp(6) })
        if (tap != null && arrow != 0) addView(ImageView(c).apply {
            setImageDrawable(c.symbol(arrow, if (arrow == R.drawable.ic_check) MINT else GREY))
        }, LinearLayout.LayoutParams(c.dp(18), c.dp(18)).apply { marginStart = c.dp(6) })
        contentDescription = listOf(name, value).filter(String::isNotEmpty).joinToString(", ")
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        if (tap != null) accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = Button::class.java.name
            }
        }
    }
    addView(item, -1, -2)
}

internal fun LinearLayout.switchRow(id: Int, title: String, on: Boolean, change: (Boolean) -> Unit) {
    val c = context
    addView(Switch(c).apply {
        text = title
        typeface = resources.getFont(R.font.dm_regular)
        textSize = 15f
        letterSpacing = -.02f
        setTextColor(WHITE)
        isChecked = on
        switchPadding = c.dp(6)
        switchMinWidth = c.dp(46)
        minHeight = c.dp(62)
        setCompoundDrawablesRelative(c.symbol(id), null, null, null)
        compoundDrawablePadding = c.dp(10)
        setPadding(c.dp(12), c.dp(6), c.dp(12), c.dp(6))
        background = c.feedback(PANEL)
        val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        thumbTintList = ColorStateList(states, intArrayOf(INK, GREY))
        trackTintList = ColorStateList(states, intArrayOf(MINT, 0xff43606a.toInt()))
        setOnCheckedChangeListener { _, checked -> change(checked) }
    }, -1, -2)
}

/** A local sheet with room to scroll at large text sizes and on small displays. */
internal class LakeSheet(host: Activity, title: String) : Dialog(host) {
    val items = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }

    init {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        setTitle(title)
        val header = LinearLayout(host).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(host.word(title, 21, bold = true), LinearLayout.LayoutParams(0, -2, 1f))
            addView(host.tool(R.drawable.ic_x, "Close") { dismiss() }, host.dp(48), host.dp(48))
        }
        val panel = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            background = host.rounded(0xff102731.toInt(), 25)
            setPadding(host.dp(20), host.dp(12), host.dp(20), host.dp(18))
            addView(header, -1, -2)
            addView(ScrollView(host).apply { addView(items) }, -1, -2)
        }
        setContentView(panel)
        setCanceledOnTouchOutside(true)
        window?.apply {
            addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            setGravity(Gravity.BOTTOM)
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setDimAmount(.64f)
            setLayout(minOf(host.resources.displayMetrics.widthPixels, host.dp(560)), -2)
        }
    }

    fun note(message: String, warn: Boolean = false) {
        if (message.isBlank()) return
        items.addView(context.word(message, 14, if (warn) WARM else GREY).apply {
            setPadding(0, context.dp(7), 0, context.dp(12))
        }, -1, -2)
    }

    fun option(icon: Int, title: String, value: String = "", selected: Boolean? = null, tap: () -> Unit) {
        val arrow = when (selected) {
            true -> R.drawable.ic_check
            false -> 0
            null -> R.drawable.ic_chevron_right
        }
        items.row(icon, title, value, selected == true, arrow) {
            dismiss()
            tap()
        }
        if (selected == true) items.getChildAt(items.childCount - 1).isSelected = true
    }
}

/** Raster of the web client's night.svg. Preserve the house and moon as the
 * height changes, extending the sky above and the lake below on tall screens. */
@SuppressLint("ViewConstructor")
private class LakeArt(c: Context) : View(c) {
    private val scene = resources.getDrawable(R.drawable.lakeside, c.theme) as BitmapDrawable
    private val sky = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
        intArrayOf(0xcc0a1b29.toInt(), 0x000a1b29))
    private val fade = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
        intArrayOf(0x000b202a, LAKE))
    override fun onDraw(canvas: Canvas) {
        val w = width
        val h = height
        val visibleHeight = minOf((w * 1.14f).toInt(), (h * 1.15f).toInt())
        val top = maxOf(0, (h - visibleHeight) / 2)
        canvas.drawColor(SKY)
        canvas.drawRect(0f, (h / 2).toFloat(), w.toFloat(), h.toFloat(), paint)
        scene.setBounds(0, top, w, top + visibleHeight)
        scene.draw(canvas)
        sky.setBounds(0, 0, w, minOf(h / 2, context.dp(100)))
        sky.draw(canvas)
        fade.setBounds(0, h * 80 / 100, w, h)
        fade.draw(canvas)
    }
    private val paint = Paint().apply { color = LAKE }
}

@SuppressLint("ViewConstructor")
internal class RoomLevel(c: Context) : View(c) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = MINT }
    private val levels = IntArray(28)
    fun sample(db: Int) {
        levels.copyInto(levels, 0, 1)
        levels[levels.lastIndex] = (db + 60).coerceIn(0, 60)
        invalidate()
    }
    fun clear() { levels.fill(0) }
    override fun onDraw(canvas: Canvas) {
        val step = width.toFloat() / levels.size
        val mid = height * .5f
        levels.forEachIndexed { index, level ->
            val x = (index + .5f) * step
            val radius = step * .22f
            val size = radius + level / 60f * (mid - radius)
            canvas.drawRoundRect(x - radius, mid - size, x + radius, mid + size, radius, radius, paint)
        }
    }
}

/** The artwork, video and QR occupy the same space. Status updates can
 * repaint the rows without recreating the viewer or the held action. */
internal class Lakeside(private val c: Activity) {
    val primary = ListenButton(c)
    private var hasAction = false
    val options = LinearLayout(c).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = c.dp(116)
    }
    private val head = c.word("", 28, bold = true).apply {
        gravity = Gravity.CENTER
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val detail = c.word("", 15, GREY).apply { gravity = Gravity.CENTER }
    private val status = LinearLayout(c).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        minimumHeight = c.dp(80)
        addView(head, -1, -2)
        addView(detail, LinearLayout.LayoutParams(-2, -2).apply { topMargin = c.dp(6) })
    }
    private val name = c.word("", 18, bold = true).apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        val mark = c.getDrawable(R.drawable.mark)!!
        mark.setBounds(0, 0, c.dp(28), c.dp(28))
        setCompoundDrawablesRelative(mark, null, null, null)
        compoundDrawablePadding = c.dp(10)
        gravity = Gravity.CENTER_VERTICAL
    }
    private val gear = c.tool(R.drawable.ic_settings, "Settings") {}
    private val footer = c.word("", 14, GREY).apply {
        gravity = Gravity.CENTER
        minimumHeight = c.dp(52)
        compoundDrawablePadding = c.dp(6)
        setPadding(c.dp(12), c.dp(4), c.dp(12), c.dp(4))
    }
    private val art = LakeArt(c)
    val level = RoomLevel(c)
    private val watch = Button(c).apply {
        isAllCaps = false
        typeface = resources.getFont(R.font.dm_bold)
        text = "Watch video"
        textSize = 14f
        setTextColor(WHITE)
        stateListAnimator = null
        background = c.feedback(0xe60a1a22.toInt(), 28)
        setCompoundDrawablesRelative(c.symbol(R.drawable.ic_video, WHITE, 18), null, null, null)
        compoundDrawablePadding = c.dp(8)
        setPadding(c.dp(18), 0, c.dp(18), 0)
    }
    val media = FrameLayout(c)
    private val scene = object : FrameLayout(c) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            // ScrollView asks for a natural height before distributing extra space.
            // A QR bitmap or the first video frame must never size the whole page.
            val spec = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY)
                heightMeasureSpec else MeasureSpec.makeMeasureSpec(minimumHeight, MeasureSpec.EXACTLY)
            super.onMeasure(widthMeasureSpec, spec)
        }
    }.apply {
        minimumHeight = c.dp(240)
        addView(art, -1, -1)
        addView(LinearLayout(c).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(c.dp(20), 0, c.dp(8), 0)
            addView(name, LinearLayout.LayoutParams(0, -1, 1f))
            addView(gear, c.dp(48), c.dp(48))
        }, FrameLayout.LayoutParams(-1, c.dp(56), Gravity.TOP))
        addView(media, FrameLayout.LayoutParams(-1, -1).apply { topMargin = c.dp(56) })
        addView(watch, FrameLayout.LayoutParams(-2, c.dp(48), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            .apply { bottomMargin = c.dp(10) })
        addView(level, FrameLayout.LayoutParams(c.dp(156), c.dp(32), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            .apply { bottomMargin = c.dp(12) })
    }
    private val controls = LinearLayout(c).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(c.dp(20), c.dp(4), c.dp(20), c.dp(4))
        addView(status, -1, -2)
        addView(options, -1, -2)
        addView(primary, LinearLayout.LayoutParams(-1, -2).apply { topMargin = c.dp(14) })
        addView(footer, -2, -2)
    }
    private val column = LinearLayout(c).apply {
        orientation = LinearLayout.VERTICAL
        addView(scene, LinearLayout.LayoutParams(-1, -2, 1f))
        addView(controls, -1, -2)
    }
    val scroll = ScrollView(c).apply {
        isFillViewport = true
        addView(column, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER_HORIZONTAL))
        ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val max = c.dp(530)
            val desired = if (width - paddingLeft - paddingRight > max) max else -1
            if (column.layoutParams.width != desired) column.layoutParams = column.layoutParams.apply { width = desired }
        }
    }

    fun reset(title: String, settings: (() -> Unit)?) {
        name.text = title
        gear.visibility = if (settings == null) View.INVISIBLE else View.VISIBLE
        gear.setOnClickListener { settings?.invoke() }
        options.removeAllViews()
        watch.visibility = View.GONE
        level.visibility = View.GONE
        footer("")
        hasAction = false
        scene.minimumHeight = c.dp(240)
        art.visibility = View.VISIBLE
    }

    fun headline(title: String, subtitle: String, warning: Boolean = false, icon: Int = 0) {
        if (head.text != title) head.text = title
        head.setTextColor(if (warning) WARM else WHITE)
        detail.text = subtitle
        detail.setTextColor(if (warning) WARM else GREY)
        detail.setCompoundDrawablesRelative(if (icon != 0) c.symbol(icon, MINT, 17) else null, null, null, null)
        detail.compoundDrawablePadding = c.dp(5)
    }

    fun note(message: String, warning: Boolean = false) {
        if (message.isEmpty()) return
        options.addView(c.word(message, 14, if (warning) WARM else GREY).apply {
            gravity = Gravity.CENTER
            setPadding(0, c.dp(6), 0, c.dp(6))
        }, -1, -2)
    }

    fun action(label: String, icon: Int = 0, danger: Boolean = false, hold: Link? = null, tap: () -> Unit = {}) {
        hasAction = true
        val active = hold?.previewing == true
        val color = if (danger) 0xffffb1a3.toInt() else INK
        with(primary) {
            listenTo(hold)
            visibility = View.VISIBLE
            isAllCaps = false
            stateListAnimator = null
            typeface = resources.getFont(R.font.dm_bold)
            textSize = 17f
            letterSpacing = -.018f
            text = label
            gravity = Gravity.CENTER
            background = c.feedback(when { danger -> 0xff402d32.toInt(); active -> WHITE; else -> MINT }, 40)
            minHeight = c.dp(58)
            setTextColor(color)
            icon(if (icon == 0) null else c.symbol(icon, color, 21))
            setOnClickListener { tap() }
        }
    }

    fun finishUpdate() {
        if (!hasAction) {
            primary.listenTo(null)
            primary.visibility = View.INVISIBLE
        }
        if (level.visibility == View.GONE) level.clear()
    }

    fun footer(label: String, icon: Int = 0, tap: (() -> Unit)? = null) {
        footer.text = label
        footer.setCompoundDrawablesRelative(if (icon == 0) null else c.symbol(icon, GREY, 16), null, null, null)
        footer.background = if (tap == null) null else c.feedback()
        footer.setOnClickListener(if (tap == null) null else View.OnClickListener { tap() })
        footer.isClickable = tap != null
        footer.isFocusable = tap != null
    }

    fun picture(view: View?, qr: Boolean = false) {
        if (view?.parent !== media) {
            media.removeAllViews()
            if (view != null) media.addView(view, -1, -1)
        }
        if (qr) scene.minimumHeight = c.dp(344)
        art.visibility = if (view == null) View.VISIBLE else View.INVISIBLE
    }

    fun watch(tap: () -> Unit) {
        watch.visibility = View.VISIBLE
        watch.setOnClickListener { tap() }
    }
}
