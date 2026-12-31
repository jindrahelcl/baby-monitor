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
    private lateinit var screen: Lakeside
    private val scroll get() = screen.scroll
    private lateinit var root: FrameLayout
    private var allowVideo = false
    private var sheet: LakeSheet? = null
    private var modal: AlertDialog? = null
    private var previous: Link? = null
    private var pairingStart = false
    private var lastQr = ""
    private var qrView: ImageView? = null
    private var rendering = false
    private val refreshMeter = object : Runnable {
        override fun run() {
            if (screen.level.visibility != View.VISIBLE) return
            val audio = link?.audio ?: return
            screen.level.sample(audio.level)
            screen.level.postDelayed(this, 100)
        }
    }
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
    private var soundDialog: AlertDialog? = null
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
            note = "Connection interrupted. Start again on this phone."
            render()
        }
    }
    private var note = ""
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        screen = Lakeside(this)
        root = FrameLayout(this).apply {
            setBackgroundColor(LAKE)
            addView(scroll, FrameLayout.LayoutParams(-1, -1))
        }
        setContentView(root)
        render()
    }

    override fun onStart() {
        super.onStart()
        bound = bindService(Intent(this, StandbyService::class.java), binding, BIND_AUTO_CREATE)
    }

    override fun onPause() {
        screen.primary.release()
        super.onPause()
    }

    override fun onStop() {
        // Keep listening and the alarm in the foreground service. A hidden
        // viewer no longer requests video. Visible PiP remains started.
        service?.observer = null
        dismissPanels()
        screen.level.removeCallbacks(refreshMeter)
        val current = link
        if (current?.config?.role == SUB && current.watching) current.toggleVideo()
        detachViewer()
        fullscreen(false)
        service = null
        if (bound) unbindService(binding)
        bound = false
        super.onStop()
    }

    private fun dismissPanels() {
        sheet?.dismiss()
        modal?.dismiss()
        soundDialog?.dismiss()
    }

    private fun sheet(title: String, build: LakeSheet.() -> Unit) {
        sheet?.dismiss()
        val panel = LakeSheet(this, title)
        sheet = panel
        panel.setOnDismissListener { if (sheet === panel) sheet = null }
        panel.build()
        panel.show()
    }

    private fun show(builder: AlertDialog.Builder) {
        val dialog = builder.create()
        modal = dialog
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.setOnDismissListener { if (modal === dialog) modal = null }
        dialog.show()
    }

    private fun render() {
        if (isFinishing || isDestroyed || rendering) return
        rendering = true
        try {
            drawScreen()
            screen.finishUpdate()
        } finally {
            rendering = false
        }
    }

    private fun drawScreen() {
        val live = link
        val retry = service?.retryConfig
        val config = live?.config ?: scan?.config ?: retry ?: store.read()
        val monitor = config?.role == MONITOR
        val invitation = !live?.qr.isNullOrEmpty() || !live?.candidate.isNullOrEmpty()
        if (live !== previous || live?.watch?.ringing == true || invitation) dismissPanels()
        previous = live
        screen.level.removeCallbacks(refreshMeter)
        if (prepareViewer(live)) return
        if (live?.qr.isNullOrEmpty()) {
            lastQr = ""
            qrView = null
        }
        val hasMenu = config != null && !checking && scan == null && retry == null && service?.starting == false
        val brand = if (monitor || config == null || scan != null) "Baby Monitor"
            else store.monitorName.ifEmpty { "Bedroom" }
        screen.reset(brand, if (hasMenu) ({ settings(checkNotNull(config), live) }) else null)
        if (!invitation) screen.picture(pane)
        val message = note.ifEmpty { if (scan == null) service?.result.orEmpty() else "" }
        when {
            service?.starting == true -> screen.headline(if (pairingStart && monitor) "Pair a listener"
                else if (monitor) "Starting…" else "Connecting…", "")
            checking -> screen.headline("Checking for updates", "Connecting to your Pi…")
            config == null -> {
                screen.headline("Connect this phone", "Scan the setup code on your Pi or the invitation on the bedroom phone.")
                screen.note(message, true)
                screen.action("Scan QR code", R.drawable.ic_qr_code) { scanCode() }
                screen.footer("The camera is only used to scan", R.drawable.ic_lock_keyhole)
            }
            live == null -> disconnected(config, retry, message)
            monitor -> monitorScreen(live)
            else -> listenerScreen(live)
        }
    }

    private fun disconnected(config: Config, retry: Config?, message: String) {
        val monitor = config.role == MONITOR
        if (retry != null && scan == null) {
            val microphone = service?.retryMicrophone == true
            val camera = service?.retryCamera == true
            screen.headline("Setup paused", config.host, true)
            screen.note(message, true)
            screen.note(when {
                camera -> "Retry will restart the microphone and allow video on request."
                microphone -> "Retry will turn the microphone back on."
                else -> "Check your connection, then retry with the same code."
            })
            screen.action("Retry") { begin(retry, microphone, camera) }
            screen.footer("Cancel") {
                service?.discardRetry()
                note = ""
                render()
            }
            return
        }
        if (scan != null) {
            screen.headline("Check this server", config.host)
            screen.note("Continue only if this is your server and the code came from a trusted screen.")
            screen.note(message, true)
            screen.note(if (monitor) "Setup keeps the microphone and camera off."
                else "If two listeners are already connected, you can connect later.")
            screen.action(if (monitor) "Set up monitor" else "Request pairing", R.drawable.ic_radio) {
                pairingStart = monitor
                begin(config, false)
            }
            screen.footer("Cancel") {
                scan = null
                allowVideo = false
                pairingStart = false
                note = ""
                render()
            }
            return
        }
        val version = download?.takeIf { it.first == config }?.second
        if (version != null) {
            screen.headline("Update available", message)
            screen.action("Install v$version", R.drawable.ic_download) { installUpdate(config, version) }
            screen.footer("Dismiss update") {
                updater.discard()
                download = null
                note = ""
                render()
            }
            return
        }
        if (monitor) {
            screen.headline("Ready to start", "The microphone stays on\nwhen you lock this phone.")
            screen.options.switchRow(R.drawable.ic_video, "Allow video on request", allowVideo) {
                allowVideo = it
                videoHint()
            }
            screen.action("Start monitoring", R.drawable.ic_mic) {
                pairingStart = false
                begin(config, true, allowVideo)
            }
            videoHint()
        } else {
            screen.headline("Disconnected", "Connect to the bedroom phone.")
            screen.options.row(R.drawable.ic_audio_lines, "Listen on sound", "On connect")
            screen.options.line()
            screen.options.row(R.drawable.ic_shield_check, "Connection alarm", store.alarm.delay.toString() + " s")
            screen.action("Connect", R.drawable.ic_radio) { begin(config, false) }
            screen.footer("Alarm turns on when connected", R.drawable.ic_shield_check)
        }
        if (message != "Disconnected." && !(monitor && message in listOf("Monitor stopped.", "Standby stopped.")))
            screen.note(message, message != "Monitor stopped.")
    }

    private fun videoHint() {
        if (allowVideo) screen.footer("Only paired listeners can watch", R.drawable.ic_video)
        else screen.footer("Camera stays off", R.drawable.ic_lock_keyhole)
    }

    private fun canPair(live: Link) = live.pairingProblem.isEmpty() && !live.preparingInvitation &&
        live.qr.isEmpty() && live.candidate.isEmpty()

    private fun monitorScreen(live: Link) {
        val input = live.audio.input
        if (live.qr.isNotEmpty()) {
            screen.picture(invitation(live.qr), qr = true)
            screen.headline("Pair a listener", "Scan this code on the other phone.")
            screen.note("One use. Expires in two minutes. Keep this screen private.")
            screen.action("Cancel invitation", R.drawable.ic_x) {
                if (live.pairingSession) live.stop() else live.cancelInvite()
                render()
            }
            screen.footer(if (input == null) "Microphone and camera off" else live.audioStatus)
            return
        }
        if (live.candidate.isNotEmpty()) {
            val key = live.candidate
            screen.picture(null)
            screen.headline("Compare the codes", "Approve only if all four groups match on both screens.")
            code(key)
            if (live.needsRoom) {
                screen.note("Disconnect one listener to finish pairing this older device.", true)
            } else if (live.full) {
                screen.note("Two listeners are connected. This one can connect later.")
            }
            if (!live.needsRoom) screen.action("Codes match · Approve", R.drawable.ic_check) {
                if (link === live && live.candidate == key) live.approve()
            }
            screen.footer("Reject") { if (live.candidate == key) live.cancelInvite(); render() }
            return
        }
        if (live.pairingSession) {
            val paired = live.pairingNote.startsWith("Listener paired")
            val problem = live.pairingProblem
            val info = when {
                !live.ready -> if (live.reconnects > 0) "Waiting for the Pi. Check the connection." else "Connecting to the Pi…"
                live.preparingInvitation -> if (live.requesting) "Getting a QR code…" else "Saving the pairing…"
                problem.isNotEmpty() -> problem
                paired && live.full -> "Two listeners are connected. The new one can connect later."
                paired -> "Tap Done, then start monitoring."
                else -> live.pairingNote.ifEmpty { "Request a new QR code to try again." }
            }
            screen.headline(if (paired) "Listener paired" else "Pair a listener", info, live.ready && problem.isNotEmpty())
            if (live.subscribers.isNotEmpty()) screen.options.row(R.drawable.ic_users,
                "Paired listeners", live.subscribers.size.toString()) { listeners(live) }
            if (!paired && canPair(live)) {
                screen.action("Show QR code", R.drawable.ic_qr_code) { live.invite() }
                screen.footer("Done") { live.stop() }
            } else {
                screen.action(if (live.preparingInvitation) "Cancel" else "Done") { live.stop() }
                screen.footer("Microphone and camera off")
            }
            return
        }
        val devices = live.subscribers
        val count = devices.count { it.connected && it.approved }
        val audience = when (count) {
            0 -> "Waiting for a listener"
            1 -> "1 listener"
            else -> "$count listeners"
        }
        val problem = input != null && live.audio.health !in liveStates
        val title = when {
            input == null -> "Connection test"
            problem -> "Check microphone"
            else -> "Monitoring"
        }
        screen.headline(title, when {
            problem -> live.audioStatus
            input == null -> "Microphone and camera off"
            else -> "Microphone on · $audience"
        }, problem)
        if (input != null) level()
        if (input != null) {
            val value = when {
                live.camera == null -> "Off"
                live.videoStatus.startsWith("Camera off") -> "On request"
                else -> live.videoStatus
            }
            screen.options.row(if (live.camera == null) R.drawable.ic_video_off else R.drawable.ic_video,
                "Camera", value, live.videoStatus.startsWith("Sending"))
            noiseRow(live)
        }
        if (devices.isEmpty() && canPair(live)) {
            screen.options.row(R.drawable.ic_qr_code, "Pair a listener") { live.invite() }
        } else if (devices.isNotEmpty()) {
            screen.options.row(R.drawable.ic_users, "Listeners", "$count connected") { listeners(live) }
        }
        if (devices.any { !it.approved }) screen.note("Unrecognized listener. Check paired devices.", true)
        if (live.requesting) screen.note("Getting a QR code…")
        else if (live.pairingNote.isNotEmpty()) screen.note(live.pairingNote)
        if (!live.ready && !live.hasDirect && live.routeLabel.isEmpty()) screen.note(live.status, true)
        if (live.status == "Reply overdue") screen.note("Listener reply overdue", true)
        if (live.connected && input != null && !live.audio.available && !live.multi && !live.hasDirect)
            screen.note("This listener only supports a connection test.", true)
        screen.note(live.versionNotice, true)
        screen.action(if (input == null) "End test" else "Stop monitoring", R.drawable.ic_square, danger = true) {
            confirmEnd(live)
        }
        screen.footer(live.routeLabel.ifEmpty { if (live.ready) "Connected to the Pi" else "" }, R.drawable.ic_wifi)
    }

    private fun level() {
        screen.level.visibility = View.VISIBLE
        refreshMeter.run()
    }

    private fun listenerScreen(live: Link) {
        val audio = live.audio
        val watch = live.watch
        if (!live.connected && !live.terminal && live.reconnects == 0 && live.pairingListener) {
            screen.headline("Waiting for approval", "Compare this code on the bedroom phone.")
            code(live.localKey)
            screen.action("Cancel pairing", R.drawable.ic_x) { live.stop() }
            return
        }
        val failure = watch.failure
        val problem = when {
            watch.testRinging -> "Test alarm"
            failure != null -> failure.label
            live.terminal -> live.status
            live.status == "Reply overdue" -> "The monitor stopped replying"
            live.connected && audio.available && audio.health !in liveStates -> micLabel(audio.health)
            live.connected && audio.missing -> "Audio stopped arriving"
            else -> ""
        }
        val mode = live.selectedMode
        val playing = audio.mode == SoundMode.AUTO && audio.expecting
        val title = when {
            watch.testRinging -> "Test alarm"
            problem.isNotEmpty() -> "Check the monitor"
            !live.connected -> if (live.reconnects > 0) "Reconnecting…" else "Connecting…"
            !audio.available -> "Connection test"
            audio.mode == SoundMode.IDLE -> "Audio off"
            audio.mode == SoundMode.NOTIFY -> if (audio.report.active) "Sound detected" else "Alerts only"
            playing -> "Sound detected"
            else -> live.audioStatus.ifEmpty { "Connected" }
        }
        val battery = live.power?.takeIf { live.powerLabel.isNotEmpty() }
        val route = listOfNotNull(live.routeLabel, battery?.let {
            it.percent.toString() + "%" + if (it.plugged) " · Plugged in" else if (it.low) " · Low battery" else ""
        }).joinToString("   ·   ")
        val detail = when {
            watch.testRinging -> "This is a test of the connection alarm."
            problem.isNotEmpty() -> problem + if (watch.acknowledged) " · Silenced until recovery" else ""
            !live.connected -> live.status
            !audio.available -> "Microphone and camera off · $route"
            else -> route
        }
        screen.headline(title, detail, problem.isNotEmpty() || battery?.low == true,
            when {
                problem.isNotEmpty() || !live.connected -> 0
                battery?.plugged == true -> R.drawable.ic_battery_charging
                battery != null -> R.drawable.ic_battery_medium
                else -> R.drawable.ic_wifi
            })
        if (!live.watching && live.connected && live.videoAvailable) screen.watch { live.toggleVideo() }
        else if (!live.watching && audio.expecting) level()
        if (live.connected && audio.available) {
            screen.options.row(mode.icon, mode.label, arrow = R.drawable.ic_chevron_down) { modeSheet(live) }
            screen.options.line()
        }
        if (live.connected || watch.armed || watch.testing) {
            val state = when {
                watch.testing -> "Testing"
                watch.acknowledged -> "Silenced"
                watch.armed -> "On · " + watch.options.delay + " s"
                else -> "Off"
            }
            screen.options.row(if (watch.armed) R.drawable.ic_shield_check else R.drawable.ic_shield_off,
                "Connection alarm", state, watch.armed) { alarmSheet(live) }
            if (live.connected) noiseRow(live)
        }
        if (watch.testing && !watch.ringing) screen.note("Test scheduled. Lock the phone now.")
        if (audio.applying) screen.note("Waiting for sound settings to update…")
        if (watch.armed || watch.testing) {
            val warnings = service?.settings.orEmpty().split(" · ").filterNot {
                it.startsWith("Alarm volume ") && it.contains("/") || it == "DND off" || it == "DND"
            }
            screen.note(warnings.joinToString(" · "), true)
        }
        screen.note(service?.alarmProblem.orEmpty(), true)
        screen.note(live.versionNotice, true)
        if (watch.ringing) {
            screen.action("Silence alarm", R.drawable.ic_bell) { service?.acknowledge() }
        } else if (live.connected && audio.available) {
            if (mode == SoundMode.LIVE) {
                val back = if (audio.controls) SoundMode.AUTO else SoundMode.IDLE
                screen.action(if (audio.controls) back.label else "Stop listening", back.icon) { live.select(back) }
            } else {
                screen.action(if (live.previewing) "Release to return" else "Hold to listen", R.drawable.ic_ear, hold = live)
            }
        } else {
            screen.action("Disconnect", R.drawable.ic_x, danger = true) { confirmEnd(live) }
            return
        }
        screen.footer("Disconnect") { confirmEnd(live) }
    }
    private fun settings(config: Config, live: Link?) = sheet("Settings") {
        if (live == null) {
            if (config.role == MONITOR) {
                option(R.drawable.ic_qr_code, "Pair a listener") {
                    if (idle(config)) {
                        pairingStart = true
                        begin(config, false)
                    }
                }
                option(R.drawable.ic_radio, "Test connection") {
                    if (idle(config)) {
                        pairingStart = false
                        begin(config, false)
                    }
                }
                note("Pairing and connection tests keep the microphone and camera off.")
            } else {
                option(R.drawable.ic_ear, "Name this monitor") {
                    editName("Monitor name", store.monitorName) { if (store.read() == config) store.monitorName = it }
                }
                option(R.drawable.ic_qr_code, "Scan another invitation") { scanCode() }
            }
            items.line()
            option(R.drawable.ic_download, "Check for updates") { checkUpdate(config) }
        } else {
            if (config.role == MONITOR) {
                option(R.drawable.ic_users, "Paired listeners", live.subscribers.size.toString()) { listeners(live) }
                if (canPair(live)) option(R.drawable.ic_qr_code, "Pair a listener") {
                    if (link === live) live.invite()
                } else if (live.pairingProblem.isNotEmpty()) note(live.pairingProblem)
                if (live.audio.input != null) note(live.audio.options.label())
            } else {
                if (live.connected && live.audio.available) {
                    option(R.drawable.ic_headphones, "Room sound") { modeSheet(live) }
                    if (live.audio.controls) option(R.drawable.ic_sliders_horizontal, "Sound settings") { soundSettings(live) }
                }
                if (live.connected || live.watch.armed || live.watch.testing) {
                    option(R.drawable.ic_shield_check, "Connection alarm", if (live.watch.armed) "On" else "Off") { alarmSheet(live) }
                }
            }
            items.line()
            option(R.drawable.ic_radio, "Connection details") {
                val detail = listOf("App v" + BuildConfig.VERSION_NAME, config.host, live.status, live.routeLabel,
                    live.audioStatus, live.videoStatus, live.powerLabel, live.versionNotice,
                    "Verified while screen off · ${service?.screenOffProofs ?: 0}", "Reconnect attempts · ${live.reconnects}")
                show(AlertDialog.Builder(this@StandbyActivity).setTitle("Connection details")
                    .setMessage(detail.filter(String::isNotEmpty).joinToString("\n")).setPositiveButton("Close", null))
            }
        }
        if (config.role == SUB && !service?.sessionReport.isNullOrEmpty()) {
            option(R.drawable.ic_audio_lines, "Session report") {
                show(AlertDialog.Builder(this@StandbyActivity).setTitle("Session report")
                    .setMessage(service?.sessionReport).setPositiveButton("Close", null))
            }
        }
        note("Baby Monitor v" + BuildConfig.VERSION_NAME + " · " + config.host)
    }

    private fun listeners(live: Link) = sheet("Paired listeners") {
        if (link !== live) return@sheet
        if (canPair(live)) option(R.drawable.ic_qr_code, "Pair a listener") {
            if (link === live) live.invite()
        } else if (live.pairingProblem.isNotEmpty()) note(live.pairingProblem)
        for (device in live.subscribers) {
            val alias = if (device.approved) store.name(device.slot, device.key) else ""
            val label = alias.ifEmpty { "Listener ${device.slot + 1}" }
            option(R.drawable.ic_headphones, label) { manage(live, device, label, alias) }
            note(if (device.approved) device.summary else "Unexpected device. Revoke before pairing.", !device.approved)
            items.line()
        }
    }

    private fun confirmEnd(live: Link) {
        val monitor = live.config.role == MONITOR
        val test = monitor && live.audio.input == null
        val title = if (test) "End test" else if (monitor) "Stop monitoring" else "Disconnect"
        show(AlertDialog.Builder(this).setTitle("$title?")
            .setMessage(when {
                test -> "This ends the connection test for all listeners."
                monitor -> "This disconnects everyone and turns off the microphone and camera."
                else -> "Listening and the connection alarm will stop on this phone."
            })
            .setNegativeButton("Cancel", null)
            .setPositiveButton(title) { _, _ -> if (link === live) live.stop() })
    }

    private fun modeSheet(live: Link) = sheet("Room sound") {
        val modes = if (live.audio.controls) listOf(SoundMode.AUTO, SoundMode.LIVE, SoundMode.NOTIFY, SoundMode.IDLE)
            else listOf(SoundMode.LIVE, SoundMode.IDLE)
        for (mode in modes) {
            option(mode.icon, mode.label, selected = mode == live.selectedMode) {
                if (link === live && live.connected && (!mode.events || live.audio.controls)) live.select(mode)
            }
        }
        items.line()
        if (live.audio.controls) note("Listen on sound includes up to 5 seconds before the sound.")
        val label = word("Listening volume · ${store.volume}%", 14, GREY)
        label.setPadding(0, dp(12), 0, 0)
        items.addView(label)
        val bar = SeekBar(this@StandbyActivity).apply {
            min = 1
            max = 100
            progress = store.volume
            contentDescription = "Listening volume"
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(view: SeekBar, progress: Int, user: Boolean) {
                    if (user && link === live) {
                        live.setVolume(progress)
                        label.text = "Listening volume · $progress%"
                    }
                }
                override fun onStartTrackingTouch(view: SeekBar) {}
                override fun onStopTrackingTouch(view: SeekBar) {}
            })
        }
        items.addView(bar, -1, dp(48))
        if (live.audio.controls) option(R.drawable.ic_sliders_horizontal, "Sound settings") {
            if (link === live && live.connected && live.audio.controls) soundSettings(live)
        }
    }

    private fun noiseRow(live: Link) {
        val state = live.noiseState ?: return
        screen.options.line()
        screen.options.row(R.drawable.ic_waves, "White noise",
            if (live.changingNoise) "Updating…" else state.label, state.playing) {
            if (link === live && !live.changingNoise) live.noiseState?.let { noiseSheet(live, it) }
        }
    }

    private fun noiseSheet(live: Link, state: NoiseState) = sheet("White noise") {
        note("Plays on the bedroom phone. Start low and check that sound alerts still work.")
        when (state.mode) {
            "muted" -> note("Turn up media volume on the bedroom phone and try again.", true)
            "error" -> note("Check the bedroom phone’s speaker and try again.", true)
        }
        fun send(volume: Int, minutes: Int) {
            if (link !== live || !live.setNoise(NoiseCommand(state.revision, volume, minutes)))
                Toast.makeText(this@StandbyActivity, "Check the latest white noise settings and try again.",
                    Toast.LENGTH_SHORT).show()
        }
        if (state.playing) {
            option(R.drawable.ic_square, "Stop white noise") { send(0, 0) }
            items.line()
        }
        val label = word("White noise volume · ${state.volume}%", 14, GREY)
        label.setPadding(0, dp(12), 0, 0)
        items.addView(label)
        val bar = SeekBar(this@StandbyActivity).apply {
            min = 1
            max = 100
            progress = state.volume
            contentDescription = "White noise volume"
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(view: SeekBar, progress: Int, user: Boolean) {
                    label.text = "White noise volume · $progress%"
                }
                override fun onStartTrackingTouch(view: SeekBar) {}
                override fun onStopTrackingTouch(view: SeekBar) {}
            })
        }
        items.addView(bar, -1, dp(48))
        var minutes = state.minutes
        note(if (state.playing && state.minutes > 0) "Timer · ${state.left} min left" else "Stop after")
        val times = LinearLayout(this@StandbyActivity)
        fun select(value: Int) {
            minutes = value
            noiseTimers.forEachIndexed { index, duration ->
                val chosen = value == duration
                val button = times.getChildAt(index) as Button
                button.isSelected = chosen
                button.setTextColor(if (chosen) INK else WHITE)
                button.background = GradientDrawable().apply {
                    cornerRadius = dp(14).toFloat()
                    setColor(if (chosen) MINT else PANEL)
                }
            }
        }
        for (duration in noiseTimers) {
            times.addView(Button(this@StandbyActivity).apply {
                text = if (duration == 0) "No timer" else "$duration min"
                isAllCaps = false
                textSize = 14f
                typeface = resources.getFont(R.font.dm_bold)
                setPadding(0, 0, 0, 0)
                minHeight = dp(48)
                setOnClickListener { select(duration) }
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(2), 0, dp(2), 0) })
        }
        select(minutes)
        items.addView(times, -1, -2)
        option(R.drawable.ic_waves, if (state.playing) "Apply changes" else "Start white noise") {
            send(bar.progress, minutes)
        }
    }

    private fun alarmSheet(live: Link) {
        val host = service ?: return
        val watch = live.watch
        sheet("Connection alarm") {
            if (watch.testing) {
                note(watch.summary())
                option(R.drawable.ic_x, "Cancel alarm test") { if (link === live) host.disarm() }
                return@sheet
            }
            if (watch.ringing) {
                option(R.drawable.ic_bell, "Silence alarm") { if (link === live) host.acknowledge() }
                return@sheet
            }
            if (!live.terminal) {
                items.switchRow(R.drawable.ic_shield_check, "Alarm for this session", watch.armed) { checked ->
                    dismiss()
                    if (link === live) {
                        if (!checked) host.disarm()
                        else if (!live.armAlarm()) Toast.makeText(this@StandbyActivity,
                            "Wait for a fresh monitor reply.", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            note("The alarm sounds if the monitor stops replying, its microphone stops working or audio stops arriving.")
            if (watch.failure == null) {
                val times = LinearLayout(this@StandbyActivity)
                for (delay in listOf(10, 15, 30, 60)) {
                    val chosen = watch.options.delay == delay
                    times.addView(Button(this@StandbyActivity).apply {
                        text = "$delay s"
                        isAllCaps = false
                        isSelected = chosen
                        setTextColor(if (chosen) INK else WHITE)
                        textSize = 14f
                        typeface = resources.getFont(R.font.dm_bold)
                        setPadding(0, 0, 0, 0)
                        minHeight = dp(48)
                        background = GradientDrawable().apply {
                            cornerRadius = dp(14).toFloat()
                            setColor(if (chosen) MINT else PANEL)
                        }
                        setOnClickListener {
                            if (link === live) {
                                host.configure(watch.options.copy(delay = delay))
                                alarmSheet(live)
                            }
                        }
                    }, LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(2), 0, dp(2), 0) })
                }
                items.addView(times, -1, -2)
                option(R.drawable.ic_sliders_horizontal, "Alarm settings") { alarmSettings(live, host) }
                if (!watch.armed && live.connected)
                    option(R.drawable.ic_bell, "Test alarm in 5 seconds") { if (link === live) host.testAlarm() }
            }
            note("The alarm turns on each time you connect.")
            if (watch.armed) note("Turn it off here to run a test. Check that you hear it with the phone locked.")
            note(host.settings)
            note(host.alarmProblem, true)
            note(host.alarmHistory)
        }
    }

    private fun code(key: String) {
        screen.options.addView(word(fingerprint(key), 21, MINT, true).apply {
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
        }, -1, -2)
    }

    private fun invitation(payload: String): ImageView {
        qrView?.takeIf { lastQr == payload }?.let { return it }
        val matrix = QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, 600, 600)
        val pixels = IntArray(600 * 600) { if (matrix[it % 600, it / 600]) Color.BLACK else Color.WHITE }
        val bitmap = Bitmap.createBitmap(pixels, 600, 600, Bitmap.Config.RGB_565)
        lastQr = payload
        return ImageView(this).apply {
            setImageBitmap(bitmap)
            contentDescription = "Private listener invitation"
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(16), dp(6), dp(16), dp(16))
            qrView = this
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
        show(AlertDialog.Builder(this).setTitle(title).setView(name).setNegativeButton("Cancel", null)
            .setPositiveButton("Save") { _, _ ->
                save(name.text.toString())
                render()
            })
    }

    private fun manage(live: Link, device: SubscriberInfo, title: String, alias: String) {
        fun stillHere() = link === live && live.subscribers.any { it.slot == device.slot && it.key == device.key }
        val dialog = AlertDialog.Builder(this).setTitle(title)
            .setMessage("Listener ${device.slot + 1} · " + fingerprint(device.key))
            .setNegativeButton("Close", null)
            .setNeutralButton("Revoke") { _, _ ->
                show(AlertDialog.Builder(this).setTitle("Revoke $title?")
                    .setMessage("This disconnects the device. It will need a new invitation to connect again.")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Revoke") { _, _ -> if (stillHere()) live.revoke(device.slot) })
            }
        if (device.approved) dialog.setPositiveButton("Rename") { _, _ ->
            editName("Listener name", alias) { if (stillHere()) store.rename(device.slot, device.key, it) }
        }
        show(dialog)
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
            if (viewer.parent !== root) {
                (viewer.parent as? ViewGroup)?.removeView(viewer)
                root.addView(viewer, FrameLayout.LayoutParams(-1, -1))
            }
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
        soundDialog?.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        bar.post(refresh)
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
        show(AlertDialog.Builder(this).setTitle("Connection alarm settings")
            .setView(ScrollView(this).apply { addView(choices) })
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Apply") { _, _ ->
                if (link === current) host.configure(AlarmOptions(delays[delay.selectedItemPosition],
                    signal.selectedItemPosition != 2, signal.selectedItemPosition != 1, battery.isChecked, recovered.isChecked))
            })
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
                host.start(config, scan?.ticket.orEmpty(), id, microphone = microphone, camera = camera,
                    pairing = pairingStart && config.role == MONITOR && !microphone)
            }
            scan = null
            allowVideo = false
            note = ""
        } catch (_: Exception) {
            pairingStart = false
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
            allowVideo = false
            note = if (withCamera) "Camera permission is needed for video. Start again for audio only."
                else if (withMicrophone) "Allow microphone and notifications to start monitoring. Test connection keeps the microphone off."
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

private val SoundMode.label get() = when (this) {
    SoundMode.AUTO -> "Listen on sound"
    SoundMode.LIVE -> "Live audio"
    SoundMode.NOTIFY -> "Alerts only"
    SoundMode.IDLE -> "Audio off"
}

private val SoundMode.icon get() = when (this) {
    SoundMode.AUTO -> R.drawable.ic_audio_lines
    SoundMode.LIVE -> R.drawable.ic_headphones
    SoundMode.NOTIFY -> R.drawable.ic_bell
    SoundMode.IDLE -> R.drawable.ic_volume_x
}
