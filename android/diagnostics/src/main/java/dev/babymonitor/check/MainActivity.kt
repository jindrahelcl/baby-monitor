package dev.babymonitor.check

import android.Manifest.permission.*
import android.app.Activity
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.*
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.*
import android.view.WindowInsets
import android.widget.*
import java.text.DateFormat

/** A standalone test screen. Settings, permissions and results stay on this installation. */
class MainActivity : Activity() {
    private val mint = Color.rgb(165, 240, 204)
    private val ink = Color.rgb(16, 29, 35)
    private val white = Color.rgb(240, 247, 248)
    private val grey = Color.rgb(181, 202, 207)
    private val amber = Color.rgb(255, 206, 147)
    private val panel = Color.rgb(28, 47, 55)
    private val field = Color.rgb(40, 64, 73)
    private val alerts by lazy { Alerts(this) }
    private lateinit var scroll: ScrollView
    private lateinit var body: LinearLayout
    private val main = Handler(Looper.getMainLooper())
    private var role = MONITOR
    private var monitorTime = 0
    private var alarmTime = 0
    private var threshold = -30
    private var denied = false
    private var pendingUntil = 0L
    private val isMonitor get() = role == MONITOR
    private val seconds get() = if (isMonitor) listOf(30, 300, 1800)[monitorTime]
                               else listOf(20, 120, 900, 3600)[alarmTime]

    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5).toInt()
    private fun rounded(color: Int, radius: Int = 16) = GradientDrawable().apply {
        cornerRadius = dp(radius).toFloat()
        setColor(color)
    }
    private fun LinearLayout.put(view: View, top: Int = 0, weight: Float = 0f, left: Int = 0) {
        val width = if (weight > 0) 0 else if (orientation == LinearLayout.VERTICAL) MATCH_PARENT else WRAP_CONTENT
        addView(view, LinearLayout.LayoutParams(width, WRAP_CONTENT, weight).apply {
            topMargin = dp(top)
            marginStart = dp(left)
        })
    }
    private fun LinearLayout.label(value: String, size: Int = 15, color: Int = grey,
                                   top: Int = 0, bold: Boolean = false): TextView {
        val view = TextView(this@MainActivity).apply {
            text = value
            textSize = size.toFloat()
            setTextColor(color)
            if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        put(view, top)
        return view
    }
    private fun LinearLayout.group(horizontal: Boolean = false, card: Boolean = false, top: Int = 12) =
        LinearLayout(this@MainActivity).also {
            it.orientation = if (horizontal) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            it.gravity = Gravity.CENTER_VERTICAL
            if (card) {
                it.background = rounded(panel, 22)
                it.setPadding(dp(18), dp(16), dp(18), dp(16))
            }
            put(it, top)
        }

    private fun button(title: String, active: Boolean, action: () -> Unit) = Button(this).apply {
        text = title
        isAllCaps = false
        textSize = 15f
        minWidth = 0
        minHeight = dp(50)
        setPadding(dp(4), dp(9), dp(4), dp(9))
        background = rounded(if (active) mint else field, 14)
        setTextColor(if (active) ink else white)
        stateListAnimator = null
        setOnClickListener { action() }
    }

    private fun LinearLayout.choices(items: List<String>, index: Int, select: (Int) -> Unit) {
        group(horizontal = true, top = 9).apply {
            items.forEachIndexed { i, text ->
                put(button(text, i == index) { select(i) }.apply { isSelected = i == index },
                    weight = 1f, left = if (i == 0) 0 else 6)
            }
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        role = state?.getString("role") ?: results().getString("lastRole", MONITOR)!!
        monitorTime = state?.getInt("monitorTime") ?: 0
        alarmTime = state?.getInt("alarmTime") ?: 0
        threshold = state?.getInt("threshold") ?: -30
        body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(22), dp(20), dp(26))
        }
        scroll = ScrollView(this).apply {
            addView(body)
            if (Build.VERSION.SDK_INT >= 30) {
                if (Build.VERSION.SDK_INT < 35) {
                    @Suppress("DEPRECATION")
                    window.setDecorFitsSystemWindows(false)
                }
                setOnApplyWindowInsetsListener { _, insets ->
                    val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                    setPadding(bars.left, bars.top, bars.right, bars.bottom)
                    insets
                }
            }
        }
        setContentView(scroll)
    }

    override fun onSaveInstanceState(out: Bundle) {
        out.putString("role", role)
        out.putInt("monitorTime", monitorTime)
        out.putInt("alarmTime", alarmTime)
        out.putInt("threshold", threshold)
        super.onSaveInstanceState(out)
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    override fun onPause() {
        main.removeCallbacksAndMessages(null)
        super.onPause()
    }

    private fun render() {
        main.removeCallbacksAndMessages(null)
        val live = ProbeService.live
        live?.let { role = it.role }
        body.removeAllViews()
        body.label("Monitor Check", 25, white, bold = true).apply {
            gravity = Gravity.CENTER_VERTICAL
            val icon = getDrawable(R.drawable.mark)!!
            icon.setBounds(0, 0, dp(36), dp(36))
            setCompoundDrawablesRelative(icon, null, null, null)
            compoundDrawablePadding = dp(12)
        }
        body.label("Android " + Build.VERSION.RELEASE + "   ·   API " + Build.VERSION.SDK_INT +
            "   ·   Local only", 14, grey, 8)
        if (live != null || SystemClock.elapsedRealtime() < pendingUntil) {
            showRunning()
        } else {
            body.choices(listOf("Monitor", "Subscriber"), if (isMonitor) 0 else 1) {
                role = if (it == 0) MONITOR else SUBSCRIBER
                denied = false
                render()
                scroll.scrollTo(0, 0)
            }
            showResults()
            showSetup()
        }
        body.label("Diagnostics only. No live monitoring, saved recordings or network access.",
            13, grey, 18)
    }

    private fun showSetup() {
        val card = body.group(card = true, top = 18)
        card.label(if (isMonitor) "Screen-off capture" else "Screen-off alarm", 22, white, bold = true)
        card.label(if (isMonitor)
            "Start, then lock the phone. Clap once after 10 seconds. Keep the screen off until the test ends. The camera runs briefly at 15 seconds."
        else "Start, then lock the phone. Listen for the test alarm and come back to confirm. Pick a longer delay to cross your Bedtime schedule.",
            16, white, 8)
        card.label(if (isMonitor) "Test length" else "Alarm delay", 14, grey, 18, true)
        card.choices(if (isMonitor) listOf("30 sec", "5 min", "30 min") else
            listOf("20 sec", "2 min", "15 min", "1 hour"), if (isMonitor) monitorTime else alarmTime) {
            if (isMonitor) monitorTime = it else alarmTime = it
            render()
        }
        if (isMonitor) {
            val value = card.label(getString(R.string.threshold, threshold), 14, grey, 16, true)
            card.put(SeekBar(this).apply {
                contentDescription = "Sound threshold in dBFS"
                min = 0
                max = 50
                progress = threshold + 60
                minimumHeight = dp(46)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(view: SeekBar, progress: Int, fromUser: Boolean) {
                        threshold = progress - 60
                        value.text = getString(R.string.threshold, threshold)
                    }
                    override fun onStartTrackingTouch(view: SeekBar) {}
                    override fun onStopTrackingTouch(view: SeekBar) {}
                })
            })
            card.label("Lower values pick up quieter sounds.", 14)
            val dnd = alerts.dnd()
            when (dnd) {
                "off" -> card.label("DND off  ·  Enable it to reduce interruptions.", 14, amber, 12)
                "unknown" -> card.label("Check Do Not Disturb in Settings.", 14, amber, 12)
                else -> card.label("DND active  ·  " + dnd, 14, mint, 12)
            }
        } else {
            card.label(alerts.alarmInfo(), 15, amber, 16)
            card.label("Use a comfortable alarm volume. Check Bedtime exceptions in system settings.", 14, grey, 8)
        }
        if (denied) {
            body.label("Allow the requested permissions to run this check. If Android stops asking, use App settings.", 15, amber, 14)
            body.put(button("App settings", false) {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + packageName)))
            }, top = 10)
        }
        body.put(button(if (isMonitor) "Start capture test" else "Schedule test alarm", true) { startCheck() }, top = 18)
        if (!isMonitor) body.put(button("Test alarm settings", false) {
            startActivity(Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                .putExtra(Settings.EXTRA_CHANNEL_ID, Alerts.ALERT))
        }, top = 9)
    }

    private fun showRunning() {
        val card = body.group(card = true, top = 22)
        val title = card.label("Starting…", 23, mint, bold = true)
        val detail = card.label("", 16, white, 10)
        val meter = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 96
            contentDescription = "Microphone level"
        }
        if (isMonitor) card.put(meter, 18)
        val level = if (isMonitor) card.label("", 14, grey, 8) else null
        body.put(button("Stop test", false) {
            startService(Intent(this, ProbeService::class.java).setAction(ProbeService.STOP))
        }, top = 16)
        fun refresh() {
            val now = ProbeService.live
            if (now != null) pendingUntil = 0L
            if (now == null && SystemClock.elapsedRealtime() >= pendingUntil) {
                render()
                return
            }
            if (now != null) {
                title.text = now.title
                detail.text = now.text
                meter.progress = now.level + 96
                level?.text = getString(R.string.peak, now.level)
            }
            main.postDelayed(::refresh, 250L)
        }
        refresh()
    }

    private fun showResults() {
        val prefs = results()
        val title = prefs.getString(role + "Title", null) ?: return
        val time = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
            .format(java.util.Date(prefs.getLong(role + "Time", 0)))
        val card = body.group(card = true, top = 18)
        card.label("LAST TEST   /   " + time, 12, grey, bold = true)
        card.label(title, 21, if (title == "Capture checks passed" || title == "Alarm heard") mint else amber, 7, true)
        card.label(prefs.getString(role + "Text", "")!!, 15, white, 9)
        if (prefs.getBoolean(role + "Confirm", false)) {
            card.choices(listOf("Heard it", "No sound"), -1) {
                prefs.edit().putBoolean(role + "Confirm", false)
                    .putString(role + "Title", if (it == 0) "Alarm heard" else "Alarm not heard").apply()
                getSystemService(NotificationManager::class.java)!!.cancel(2)
                render()
            }
        }
    }

    private fun startCheck() {
        if (SystemClock.elapsedRealtime() < pendingUntil || ProbeService.live != null) return
        val permissions = mutableListOf<String>()
        if (isMonitor) permissions.addAll(listOf(RECORD_AUDIO, CAMERA))
        if (Build.VERSION.SDK_INT >= 33) permissions.add(POST_NOTIFICATIONS)
        val missing = permissions.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), 1)
            return
        }
        pendingUntil = SystemClock.elapsedRealtime() + 2500
        try {
            startForegroundService(Intent(this, ProbeService::class.java).setAction(role)
                .putExtra("duration", seconds * 1000L).putExtra("threshold", threshold))
            scroll.scrollTo(0, 0)
            render()
        } catch (_: RuntimeException) {
            pendingUntil = 0L
            Toast.makeText(this, "Open the app and check permissions before starting.", Toast.LENGTH_LONG).show()
        }
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code != 1) return
        denied = results.isEmpty() || results.any { it != PackageManager.PERMISSION_GRANTED }
        if (denied) render() else startCheck()
    }
}
