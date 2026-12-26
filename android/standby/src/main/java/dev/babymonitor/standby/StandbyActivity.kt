package dev.babymonitor.standby

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.*
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.journeyapps.barcodescanner.CaptureActivity

class PrivateScanner : CaptureActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        super.onCreate(savedInstanceState)
    }
}

class StandbyActivity : Activity() {
    private val mint = Color.rgb(165, 240, 204)
    private val warm = Color.rgb(255, 211, 161)
    private val grey = Color.rgb(190, 210, 216)
    private val ink = Color.rgb(16, 29, 35)
    private val panel = Color.rgb(28, 47, 55)
    private lateinit var body: LinearLayout
    private lateinit var root: FrameLayout
    private lateinit var scroll: ScrollView
    private var videoSource: Link? = null
    private var pane: VideoPane? = null
    private var full = false
    private var removeBack: (() -> Unit)? = null
    private val store by lazy { Store(this) }
    private var identity: Identity? = null
    private val updater by lazy { AppUpdate(applicationContext) }
    private var checking = false
    private var download: Pair<Config, String>? = null
    private var scan: Scan? = null
    private var service: StandbyService? = null
    private val link get() = service?.link
    private var bound = false
    private var meter: ProgressBar? = null
    private var soundDialog: AlertDialog? = null
    private val refreshMeter = object : Runnable {
        override fun run() {
            val view = meter ?: return
            val audio = link?.audio ?: return
            view.progress = (audio.level + 60).coerceIn(0, 60)
            body.postDelayed(this, 100)
        }
    }
    private var withMicrophone = false
    private var withCamera = false
    private var afterPermission: Config? = null
    private val binding = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            if (!bound) return
            service = (binder as StandbyService.LocalBinder).service
            service?.observer = ::render
            render()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            service = null
            note = "Standby interrupted. Start again on this phone."
            render()
        }
    }
    private var note = ""
    private fun dp(x: Int) = (x * resources.displayMetrics.density + 0.5).toInt()
    private fun tile(color: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(18).toFloat()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(24), dp(20), dp(24))
        }
        scroll = ScrollView(this).apply {
            addView(body)
            if (Build.VERSION.SDK_INT >= 30) {
                @Suppress("DEPRECATION")
                if (Build.VERSION.SDK_INT < 35) window.setDecorFitsSystemWindows(false)
                setOnApplyWindowInsetsListener { _, insets ->
                    val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                    setPadding(bars.left, bars.top, bars.right, bars.bottom)
                    insets
                }
            }
        }
        root = FrameLayout(this).apply { addView(scroll, FrameLayout.LayoutParams(-1, -1)) }
        setContentView(root)
        render()
    }

    override fun onStart() {
        super.onStart()
        bound = bindService(Intent(this, StandbyService::class.java), binding, BIND_AUTO_CREATE)
    }

    override fun onStop() {
        // The started foreground service keeps the link when the phone locks.
        soundDialog?.dismiss()
        soundDialog = null
        body.removeCallbacks(refreshMeter)
        service?.observer = null
        // PiP remains started while visible. A hidden viewer stops requesting
        // video, leaving audio and the loss alarm under service control.
        val current = link
        if (current?.config?.role == SUB && current.watching)
            current.toggleVideo()
        detachViewer()
        fullscreen(false)
        service = null
        if (bound) unbindService(binding)
        bound = false
        super.onStop()
    }

    private fun text(value: String, size: Int = 16, color: Int = grey, top: Int = 10) =
        TextView(this).apply {
            text = value
            textSize = size.toFloat()
            setTextColor(color)
            if (size >= 20) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setLineSpacing(dp(2).toFloat(), 1f)
            body.addView(this, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(top) })
        }

    private fun action(title: String, primary: Boolean = true, fn: () -> Unit) {
        body.addView(Button(this).apply {
            text = title
            isAllCaps = false
            textSize = 16f
            minHeight = dp(54)
            setTextColor(if (primary) ink else Color.WHITE)
            background = tile(if (primary) mint else panel)
            stateListAnimator = null
            setOnClickListener {
                isEnabled = false
                fn()
                isEnabled = true
            }
        }, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(14) })
    }

    private fun render() {
        if (isFinishing || isDestroyed) return
        val live = link
        val retry = service?.retryConfig
        val config = live?.config ?: scan?.config ?: retry ?: store.read()
        val monitor = config?.role == MONITOR
        body.removeCallbacks(refreshMeter)
        meter = null
        body.removeAllViews()
        if (prepareViewer(live)) return
        text("Baby Monitor", 25, Color.WHITE, 0).apply {
            gravity = Gravity.CENTER_VERTICAL
            val icon = getDrawable(R.drawable.mark)!!
            icon.setBounds(0, 0, dp(36), dp(36))
            setCompoundDrawablesRelative(icon, null, null, null)
            compoundDrawablePadding = dp(12)
        }
        if (live == null) text("v" + BuildConfig.VERSION_NAME, 14)
        val message = note.ifEmpty { if (scan == null) service?.result.orEmpty() else "" }
        if (message.isNotEmpty()) text(message, 16, warm, 20)
        if (service?.starting == true) {
            text("Starting…")
            return
        }
        if (config == null) {
            text("Connect this phone", 23, mint, 28)
            text("For the bedroom phone, scan the setup code in the Pi terminal. For the subscriber, scan the code on the bedroom phone.")
            action("Scan QR code") { scanCode() }
            text("Scanning uses the camera locally. Check the server name before you connect.", 14)
            return
        }
        val monitorName = if (monitor || scan != null) "" else store.monitorName
        text(if (monitor) "MONITOR" else "SUBSCRIBER", 13, mint, 20)
        text(monitorName.ifEmpty { config.host }, 19, Color.WHITE, 4)
        if (monitorName.isNotEmpty() && live == null) text(config.host, 14)
        if (checking) {
            text("Checking for updates on the Pi…", 17)
            return
        }
        if (live == null) {
            if (retry != null && scan == null) {
                val microphone = service?.retryMicrophone == true
                val camera = service?.retryCamera == true
                text("Setup paused", 22, Color.WHITE, 24)
                text(if (camera) "Microphone and camera off. Retry will restart the microphone and allow video on request."
                    else if (microphone) "Microphone off. Retry will turn it back on and use the same code."
                    else "Check your connection, then retry with the same code.")
                action("Retry") { begin(config, microphone, camera) }
                action("Cancel", false) {
                    service?.discardRetry()
                    note = ""
                    render()
                }
                return
            }
            text(if (scan != null) "Check this server" else "Disconnected", 22, Color.WHITE, 24)
            if (scan != null) {
                text("Continue only if this is your own server and the code came from a trusted screen.")
            }
            if (monitor) {
                text("Monitoring keeps the microphone on while locked. Turn on Do Not Disturb and check exceptions first.")
                action("Start monitor") { begin(config, true) }
                text("Audio only. The camera stays off.", 14)
                action("Start with video", false) { begin(config, true, true) }
                text("Also allow paired subscribers to watch. The camera opens only while requested.", 14)
                action("Start standby", false) { begin(config, false) }
                text("Test the connection with the microphone and camera off.", 14)
            } else {
                text("Connect first, then choose audio, alerts or video.")
                action(if (scan == null) "Connect" else "Request pairing") { begin(config, false) }
            }
            if (scan != null) action("Cancel", false) {
                scan = null
                note = ""
                render()
            } else {
                if (!monitor) {
                    action("Name this monitor", false) {
                        editName("Monitor name", store.monitorName) { if (store.read() == config) store.monitorName = it }
                    }
                    action("Scan another invitation", false) { scanCode() }
                }
                val update = download?.takeIf { it.first == config }?.second
                if (update == null) action("Check for updates", false) { checkUpdate(config) }
                else {
                    action("Install v$update") { installUpdate(config, update) }
                    action("Dismiss update", false) {
                        updater.discard()
                        download = null
                        note = ""
                        render()
                    }
                }
            }
            if (!monitor) reportButton()
            return
        }
        val state = when (live.status) {
            "Subscriber authenticated" -> "Monitor running"
            "Monitor authenticated" -> "Monitor connected"
            "Waiting for subscriber" -> if (live.audio.input != null) "Monitor running · Waiting for subscriber" else live.status
            else -> live.status
        }
        text(state, 22, Color.WHITE, 18).apply {
            background = tile(panel)
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        if (live.routeLabel.isNotEmpty()) text(live.routeLabel, 15, mint)
        if (live.versionNotice.isNotEmpty()) text(live.versionNotice, 14, warm)
        val audio = live.audio
        val detail = live.audioStatus
        if (detail.isNotEmpty()) text(detail, 18,
            if (audio.health in liveStates && !audio.missing) mint else warm)
        if (audio.input != null || audio.available && audio.listening) {
            meter = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                contentDescription = "Sound level"
                max = 60
                body.addView(this, LinearLayout.LayoutParams(-1, dp(18)).also { it.topMargin = dp(6) })
            }
            refreshMeter.run()
        }
        if (!monitor && live.watch.ringing) showAlarm(live)
        if (!monitor && live.powerLabel.isNotEmpty())
            text(live.powerLabel, 15, if (live.power?.low == true) warm else grey)
        if (monitor && live.videoStatus.isNotEmpty()) text(live.videoStatus, 16, mint)
        if (!monitor && live.watching) {
            pane?.let { body.addView(it, LinearLayout.LayoutParams(-1, dp(318)).also { p -> p.topMargin = dp(12) }) }
            action("Stop watching", false) { live.toggleVideo() }
        } else if (!monitor && live.connected && live.videoAvailable) {
            action("Watch", false) { live.toggleVideo() }
        }
        if (!monitor && live.connected) {
            if (!audio.available) text("Standby only · Use Start monitor on the bedroom phone for audio.", 14)
            else if (!audio.controls) action(if (audio.listening) "Stop listening" else "Listen") { live.toggleListening() }
            else {
                when (audio.mode) {
                    SoundMode.IDLE -> {
                        val preferred = store.lastMode
                        val modes = listOf(SoundMode.LIVE to "Listen", SoundMode.AUTO to "Listen on sound",
                            SoundMode.NOTIFY to "Alert only").sortedBy { it.first != preferred }
                        modes.forEachIndexed { index, (mode, title) ->
                            action(title, index == 0) { live.select(mode) }
                        }
                    }
                    SoundMode.NOTIFY -> {
                        text("One alert per event. Room audio stays on the monitor.", 14)
                        action("Stop alerts") { live.select(SoundMode.IDLE) }
                    }
                    SoundMode.AUTO -> {
                        text("Includes up to 5 seconds before the trigger. Switch to Listen for live audio.", 14)
                        action("Stop listening on sound") { live.select(SoundMode.IDLE) }
                    }
                    SoundMode.LIVE -> action("Stop listening") { live.select(SoundMode.IDLE) }
                }
                text(if (audio.applying) "Waiting for monitor confirmation…" else audio.options.label(), 14)
                action("Sound settings", false) { soundSettings(live) }
            }
        }
        if (!monitor && live.connected && audio.available) {
            action("Listening volume · " + store.volume + "%", false) { volumeDialog(live) }
        }
        if (!monitor && !live.watch.ringing && (live.connected || live.watch.armed || live.watch.testing)) {
            showAlarm(live)
        }
        if (monitor && audio.input != null) text(audio.options.label(), 14)
        if (monitor && audio.input == null) text("Standby · Microphone off", 15)
        if (monitor && audio.input != null && live.connected && !audio.available && !live.multi && !live.hasDirect)
            text("Standby connection only · Check the Pi and subscriber versions.", 14, warm)
        if (monitor && (live.ready || live.subscribers.isNotEmpty())) {
            when {
                live.qr.isNotEmpty() -> {
                    showQr(live.qr)
                    text("One use. Expires in two minutes. Keep this screen private.", 14)
                    action("Cancel invitation", false) { live.cancelInvite() }
                }
                live.candidate.isNotEmpty() -> {
                    val key = live.candidate
                    text("Approve only if all four groups match the subscriber screen.", 16, warm)
                    code(key)
                    action("Codes match · Approve") { if (live.candidate == key) live.approve() }
                    action("Reject", false) { live.cancelInvite() }
                }
                else -> {
                    val subscribers = live.subscribers
                    if (subscribers.isEmpty()) text("No subscriber approved. Keep both screens nearby for pairing.")
                    if (live.ready && subscribers.all { it.approved } && subscribers.size < (if (live.multi) 2 else 1)) {
                        action(if (subscribers.isEmpty()) "Pair a subscriber" else "Pair another subscriber") { live.invite() }
                    }
                    for (subscriber in subscribers) {
                        val number = subscriber.slot + 1
                        val state = when {
                            !subscriber.approved -> "Unexpected device. Revoke before pairing."
                            subscriber.connected -> subscriber.summary
                            else -> "Offline"
                        }
                        val alias = if (subscriber.approved) store.name(subscriber.slot, subscriber.key) else ""
                        val title = alias.ifEmpty { "Subscriber $number" }
                        text("$title · $state", 17, if (subscriber.approved) grey else warm, 20)
                        action("Manage $title", false) { manage(live, subscriber, title, alias) }
                    }
                }
            }
        } else if (!monitor && !live.connected && !live.terminal && live.reconnects == 0 && store.read() != config) {
            text(if (live.ready) "This phone’s fingerprint" else "Match this code on the monitor.")
            code(live.localKey)
        }
        action(if (audio.input != null) "Stop monitor" else if (monitor) "Stop standby" else "Disconnect", false) { live.stop() }
        if (!monitor) reportButton()
        action("Connection details", false) {
            val info = listOf("App v" + BuildConfig.VERSION_NAME, config.host,
                "Verified while screen off · ${service?.screenOffProofs ?: 0}",
                "Reconnect attempts · ${live.reconnects}")
            AlertDialog.Builder(this).setTitle("Connection details").setMessage(info.joinToString("\n"))
                .setPositiveButton("Close", null).show()
        }
    }

    private fun editName(title: String, current: String, save: (String) -> Unit) {
        val name = EditText(this).apply {
            hint = "Name on this phone"
            setText(current)
            setSingleLine()
            filters = arrayOf(android.text.InputFilter.LengthFilter(32))
            setSelectAllOnFocus(true)
        }
        AlertDialog.Builder(this).setTitle(title).setView(name).setNegativeButton("Cancel", null)
            .setPositiveButton("Save") { _, _ ->
                save(name.text.toString())
                render()
            }.show()
    }

    private fun manage(live: Link, device: SubscriberInfo, title: String, alias: String) {
        fun stillHere() = link === live && live.subscribers.any { it.slot == device.slot && it.key == device.key }
        val dialog = AlertDialog.Builder(this).setTitle(title)
            .setMessage("Subscriber ${device.slot + 1} · " + fingerprint(device.key))
            .setNegativeButton("Close", null)
            .setNeutralButton("Revoke") { _, _ ->
                AlertDialog.Builder(this).setTitle("Revoke $title?")
                    .setMessage("This disconnects the device. It will need a new invitation to connect again.")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Revoke") { _, _ -> if (stillHere()) live.revoke(device.slot) }.show()
            }
        if (device.approved) dialog.setPositiveButton("Rename") { _, _ ->
            editName("Subscriber name", alias) { if (stillHere()) store.rename(device.slot, device.key, it) }
        }
        dialog.show()
    }

    private fun volumeDialog(live: Link) {
        val bar = SeekBar(this).apply {
            min = 1
            max = 100
            progress = store.volume
            contentDescription = "Listening volume"
        }
        fun title() = "Listening volume · ${bar.progress}%"
        val dialog = AlertDialog.Builder(this).setTitle(title())
            .setMessage("Alarm volume stays separate.").setView(bar)
            .setPositiveButton("Done", null).show()
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(view: SeekBar, progress: Int, user: Boolean) {
                if (user && link === live) {
                    live.setVolume(progress)
                    dialog.setTitle(title())
                }
            }
            override fun onStartTrackingTouch(view: SeekBar) {}
            override fun onStopTrackingTouch(view: SeekBar) {}
        })
        dialog.setOnDismissListener { render() }
    }

    private fun reportButton() {
        val host = service ?: return
        if (host.sessionReport.isEmpty()) return
        action("Session report", false) {
            AlertDialog.Builder(this).setTitle("Session report")
                .setMessage(host.sessionReport).setPositiveButton("Close", null).show()
        }
    }

    private fun detachViewer() {
        videoSource?.onVideo = null
        videoSource = null
        pane?.let {
            it.frame(null)
            (it.parent as? ViewGroup)?.removeView(it)
        }
        pane = null
    }

    // Keep frame delivery independent from status redraws. During PiP the
    // compact view is the only content, even if the connection ends.
    private fun prepareViewer(live: Link?): Boolean {
        val source = live?.takeIf { it.config.role == SUB && it.watching }
        if (source !== videoSource) {
            detachViewer()
            videoSource = source
            source?.onVideo = { bitmap -> if (videoSource === source) pane?.frame(bitmap) }
        }
        if (source == null || source.watch.ringing) fullscreen(false)
        val pip = isInPictureInPictureMode
        val overlay = pip || full
        scroll.visibility = if (overlay) View.GONE else View.VISIBLE
        if (source == null && !pip) {
            if (pane != null) detachViewer()
            return false
        }
        val viewer = pane ?: VideoPane(this, {
            fullscreen(!full)
            render()
        }, { videoSource?.toggleVideo() }).also { pane = it }
        viewer.mode(full, pip, source?.videoStatus ?: "Video stopped")
        if (overlay) {
            if (viewer.parent !== root) root.addView(viewer, FrameLayout.LayoutParams(-1, -1))
        } else if (viewer.parent === root) root.removeView(viewer)
        return overlay
    }

    private fun fullscreen(value: Boolean) {
        if (full == value) return
        full = value
        val bars = WindowCompat.getInsetsController(window, window.decorView)
        if (value) {
            bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            bars.hide(WindowInsetsCompat.Type.systemBars())
            if (Build.VERSION.SDK_INT >= 33) {
                val back = android.window.OnBackInvokedCallback {
                    fullscreen(false)
                    render()
                }
                val dispatcher = onBackInvokedDispatcher
                dispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, back)
                removeBack = { dispatcher.unregisterOnBackInvokedCallback(back) }
            }
        } else {
            removeBack?.invoke()
            removeBack = null
            bars.show(WindowInsetsCompat.Type.systemBars())
            bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_DEFAULT
        }
    }

    // Android 13+ registers the platform back dispatcher in fullscreen().
    // Older devices deliver Back through this Activity callback instead.
    @android.annotation.SuppressLint("GestureBackNavigation")
    @Deprecated("Compatibility with devices before Android 13")
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (!full) return super.onBackPressed()
        fullscreen(false)
        render()
    }

    override fun onPictureInPictureModeChanged(inPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(inPictureInPictureMode, newConfig)
        render()
    }

    private fun soundSettings(current: Link) {
        val value = current.audio.options
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }
        fun label(title: String) = TextView(this).apply {
            text = title
            setPadding(0, dp(8), 0, dp(4))
            form.addView(this)
        }
        val reading = label("Checking room level…")
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 60
            form.addView(this, LinearLayout.LayoutParams(-1, dp(16)))
        }
        val limit = label("Trigger above ${value.threshold} dBFS")
        val threshold = SeekBar(this).apply {
            max = 55
            progress = value.threshold + 60
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(view: SeekBar, progress: Int, user: Boolean) {
                    limit.text = "Trigger above ${progress - 60} dBFS"
                }
                override fun onStartTrackingTouch(view: SeekBar) {}
                override fun onStopTrackingTouch(view: SeekBar) {}
            })
            form.addView(this, LinearLayout.LayoutParams(-1, dp(44)))
        }
        label("Move left to pick up quieter sounds.")
        fun select(labels: List<String>, index: Int) = Spinner(this).apply {
            adapter = ArrayAdapter(this@StandbyActivity, android.R.layout.simple_spinner_dropdown_item, labels)
            setSelection(index)
            form.addView(this, LinearLayout.LayoutParams(-1, dp(50)))
        }
        val times = SoundOptions.durations
        val tails = SoundOptions.tails
        val minimum = select(times.map { "Trigger after ${it / 1000.0} seconds" }, times.indexOf(value.minimum))
        val quiet = select(tails.map { "End after $it seconds of quiet" }, tails.indexOf(value.quiet))
        val refresh = object : Runnable {
            override fun run() {
                if (link !== current || !current.connected || !current.audio.controls) {
                    bar.progress = 0
                    soundDialog?.dismiss()
                    return
                }
                val level = current.audio.report.level
                bar.progress = level + 60
                reading.text = if (level == -96) "Waiting for level…" else "Room peak · $level dBFS"
                bar.postDelayed(this, 250)
            }
        }
        current.settings(true)
        var applied = false
        soundDialog = AlertDialog.Builder(this).setTitle("Sound settings")
            .setView(ScrollView(this).apply { addView(form) })
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Apply") { _, _ ->
                if (link === current && current.connected) {
                    applied = true
                    current.settings(false, SoundOptions(threshold.progress - 60,
                        times[minimum.selectedItemPosition], tails[quiet.selectedItemPosition]))
                }
            }.setOnDismissListener {
                bar.removeCallbacks(refresh)
                soundDialog = null
                if (!applied) current.settings(false)
            }.show()
        bar.post(refresh)
    }

    private fun showAlarm(current: Link) {
        val host = service ?: return
        val watch = current.watch
        val options = watch.options
        val warning = watch.failure != null || watch.ringing
        text(watch.summary(), if (warning) 21 else 18, if (warning) warm else mint, 18)
        if (watch.ringing) action("Silence alarm") { host.acknowledge() }
        if (host.alarmProblem.isNotEmpty()) text(host.alarmProblem, 15, warm)
        if (host.settings.isNotEmpty()) text(host.settings, 14)
        if (host.alarmHistory.isNotEmpty() && !watch.ringing) text(host.alarmHistory, 14)
        when {
            watch.testing -> if (!watch.ringing) action("Cancel alarm test", false) { host.disarm() }
            watch.armed -> {
                if (!current.terminal) action("Turn off loss alarm", false) { host.disarm() }
                if (current.terminal) text("Disconnect, then check the monitor before connecting again.", 14, warm)
            }
            else -> {
                val modes = when {
                    options.sound && options.vibrate -> "Sound and vibration"
                    options.sound -> "Sound"
                    else -> "Vibration"
                }
                text("Check Bedtime and Do Not Disturb exceptions. Test while locked before arming.", 14)
                if (current.power != null && options.power) text("Arming includes unplugged and low battery alerts.", 14)
                action("Arm loss alarm · " + options.delay + " s") {
                    note = ""
                    if (!current.armAlarm()) {
                        note = "Wait for a fresh monitor reply."
                        render()
                    }
                }
                action("Test alarm in 5 seconds", false) { host.testAlarm() }
                action(modes + " · Change settings", false) { alarmSettings(current, host) }
            }
        }
    }

    private fun alarmSettings(current: Link, host: StandbyService) {
        val options = current.watch.options
        val delays = listOf(10, 15, 30, 60)
        val mode = when {
            options.sound && options.vibrate -> 0
            options.sound -> 1
            else -> 2
        }
        val choices = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }
        fun selector(labels: List<String>, index: Int) = Spinner(this).apply {
            adapter = ArrayAdapter(this@StandbyActivity, android.R.layout.simple_spinner_dropdown_item, labels)
            setSelection(index)
            choices.addView(this, LinearLayout.LayoutParams(-1, dp(54)))
        }
        val delay = selector(delays.map { "Alarm after " + it + " seconds" }, delays.indexOf(options.delay))
        val signal = selector(listOf("Sound and vibration", "Sound only", "Vibration only"), mode)
        fun option(title: String, enabled: Boolean) = CheckBox(this).apply {
            text = title
            isChecked = enabled
            choices.addView(this)
        }
        val battery = option("Monitor unplugged or battery at 20%", options.power)
        val recovered = option("One short cue after alarm recovery", options.recovery)
        AlertDialog.Builder(this).setTitle("Loss alarm settings")
            .setView(ScrollView(this).apply { addView(choices) })
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Apply") { _, _ ->
                if (link === current) host.configure(AlarmOptions(delays[delay.selectedItemPosition],
                    signal.selectedItemPosition != 2, signal.selectedItemPosition != 1, battery.isChecked, recovered.isChecked))
            }.show()
    }

    private fun code(key: String) {
        text(fingerprint(key), 20, mint).typeface = Typeface.MONOSPACE
    }

    private fun showQr(payload: String) {
        val matrix = QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, 600, 600)
        val pixels = IntArray(600 * 600) { if (matrix[it % 600, it / 600]) Color.BLACK else Color.WHITE }
        val bitmap = Bitmap.createBitmap(pixels, 600, 600, Bitmap.Config.RGB_565)
        body.addView(ImageView(this).apply {
            setImageBitmap(bitmap)
            contentDescription = "Private subscriber invitation"
            adjustViewBounds = true
            maxHeight = dp(310)
        }, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(16) })
    }

    private fun idle(config: Config) = service?.starting == false && link == null &&
        scan == null && service?.retryConfig == null && store.read() == config

    private fun checkUpdate(config: Config) {
        if (checking || !idle(config)) return
        checking = true
        note = ""
        render()
        val updates = updater
        kotlin.concurrent.thread(name = "app-update") {
            val result = runCatching { updates.check(config, localIdentity()) }
            runOnUiThread {
                checking = false
                if (isFinishing || isDestroyed || store.read() != config || link != null) return@runOnUiThread
                val version = result.getOrNull()
                download = version?.let { config to it }
                note = when {
                    result.isFailure -> "Could not verify an update. Check your connection and Pi version."
                    version == null -> "No newer update is available on the Pi."
                    else -> "Version $version is ready. Android will ask you to confirm installation."
                }
                render()
            }
        }
    }

    private fun installUpdate(config: Config, version: String) {
        if (!idle(config) || download != (config to version)) return
        try {
            if (!packageManager.canRequestPackageInstalls()) {
                note = "Allow updates from Baby Monitor, then come back and tap Install."
                render()
                startActivity(Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    android.net.Uri.parse("package:$packageName")))
            } else {
                startActivity(updater.installer(version))
            }
        } catch (_: Exception) {
            download = null
            note = "Android could not open this update. Check for updates again."
            render()
        }
    }

    private fun begin(config: Config, microphone: Boolean, camera: Boolean = false) {
        if (afterPermission != null) return
        val required = mutableListOf<String>()
        if (microphone) required += Manifest.permission.RECORD_AUDIO
        if (camera) required += Manifest.permission.CAMERA
        if (Build.VERSION.SDK_INT >= 33) required += Manifest.permission.POST_NOTIFICATIONS
        if (Build.VERSION.SDK_INT >= 37 && scan == null && store.read() == config)
            required += Manifest.permission.ACCESS_LOCAL_NETWORK
        val missing = required.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) return connect(config, microphone, camera)
        afterPermission = config
        withMicrophone = microphone
        withCamera = camera
        requestPermissions(missing.toTypedArray(), 2)
    }

    private fun connect(config: Config, microphone: Boolean, camera: Boolean) {
        try {
            val host = service ?: error("Service unavailable")
            if (scan == null && host.retryConfig == config) {
                host.retrySetup()
            } else {
                // Permission dialogs can outlive a pending code.
                if (scan == null && store.read() != config) return render()
                val id = identity ?: localIdentity().also { identity = it }
                host.start(config, scan?.ticket.orEmpty(), id, microphone = microphone, camera = camera)
            }
            scan = null
            note = ""
        } catch (_: Exception) {
            note = "Unable to start. Check the device key and server name."
        }
        render()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        if (requestCode != 2) return
        val config = afterPermission ?: return
        afterPermission = null
        if (results.isNotEmpty() && results.size == permissions.size &&
            results.indices.all { results[it] == PackageManager.PERMISSION_GRANTED ||
                Build.VERSION.SDK_INT >= 37 && permissions[it] == Manifest.permission.ACCESS_LOCAL_NETWORK }) {
            connect(config, withMicrophone, withCamera)
        } else {
            note = if (withCamera) "Allow camera, microphone and notifications for video. Choose Start monitor for audio only."
                else if (withMicrophone) "Allow microphone and notifications to start monitoring. Standby needs no microphone."
                else "Allow notifications to see the connection status and stop it from the notification."
            render()
        }
    }

    @Suppress("DEPRECATION")
    private fun scanCode() {
        startActivityForResult(Intent(this, PrivateScanner::class.java)
            .setAction("com.google.zxing.client.android.SCAN")
            .putExtra("SCAN_FORMATS", "QR_CODE")
            .putExtra("BEEP_ENABLED", false)
            .putExtra("BARCODE_IMAGE_ENABLED", false)
            .putExtra("SCAN_ORIENTATION_LOCKED", false), 1)
    }

    @Deprecated("Private scanner result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 1 || resultCode != RESULT_OK) return
        try {
            val id = identity ?: localIdentity().also { identity = it }
            scan = Scan.parse(data?.getStringExtra("SCAN_RESULT").orEmpty(), id.key)
            note = ""
        } catch (_: Exception) {
            scan = null
            note = "Invalid setup code or unavailable Android key. Scan a new code."
        }
        render()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        render()
    }

}
