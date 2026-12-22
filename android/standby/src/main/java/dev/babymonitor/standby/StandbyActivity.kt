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
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.*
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
    private val store by lazy { Store(this) }
    private var identity: Identity? = null
    private var scan: Scan? = null
    private var service: StandbyService? = null
    private val link get() = service?.link
    private var bound = false
    private var meter: ProgressBar? = null
    private val refreshMeter = object : Runnable {
        override fun run() {
            val view = meter ?: return
            val audio = link?.audio ?: return
            view.progress = (audio.level + 60).coerceIn(0, 60)
            body.postDelayed(this, 100)
        }
    }
    private var withMicrophone = false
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
        setContentView(ScrollView(this).apply {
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
        })
        render()
    }

    override fun onStart() {
        super.onStart()
        bound = bindService(Intent(this, StandbyService::class.java), binding, BIND_AUTO_CREATE)
    }

    override fun onStop() {
        // The started foreground service keeps the link when the phone locks.
        body.removeCallbacks(refreshMeter)
        service?.observer = null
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
        val config = live?.config ?: scan?.config ?: store.read()
        val monitor = config?.role == MONITOR
        body.removeCallbacks(refreshMeter)
        meter = null
        body.removeAllViews()
        text("Baby Monitor", 25, Color.WHITE, 0).apply {
            gravity = Gravity.CENTER_VERTICAL
            val icon = getDrawable(R.drawable.mark)!!
            icon.setBounds(0, 0, dp(36), dp(36))
            setCompoundDrawablesRelative(icon, null, null, null)
            compoundDrawablePadding = dp(12)
        }
        text("Audio test   ·   No alarms or video", 14)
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
            text("The camera is used only to scan pairing codes. Check the server name before you connect.", 14)
            return
        }
        text(if (monitor) "MONITOR" else "SUBSCRIBER", 13, mint, 26)
        text(config.host, 19, Color.WHITE, 4)
        if (live == null) {
            text(if (scan != null) "Check this server" else "Disconnected", 22, Color.WHITE, 24)
            if (scan != null) {
                text("Continue only if this is your own server and the code came from a trusted screen.")
            }
            if (monitor) {
                text("Start monitor keeps the microphone on while locked. Only the paired subscriber can request audio. Turn on Do Not Disturb and check exceptions first.")
                action("Start monitor") { begin(config, true) }
                action("Start standby", false) { begin(config, false) }
                text("Standby tests the connection with the microphone off.", 14)
            } else {
                text("Connect first, then tap Listen to hear the monitor.")
                action(if (scan == null) "Connect" else "Request pairing") { begin(config, false) }
            }
            if (scan != null) action("Cancel", false) {
                scan = null
                note = ""
                render()
            } else if (!monitor) action("Scan another invitation", false) { scanCode() }
            return
        }
        text(live.status, 22, Color.WHITE, 18).apply {
            background = tile(panel)
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        val audio = live.audio
        val detail = audio.describe()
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
        if (!monitor && live.connected) {
            if (audio.available) {
                action(if (audio.listening) "Stop listening" else "Listen") { live.toggleListening() }
            } else text("Standby only · Use Start monitor on the bedroom phone for audio.", 14)
        }
        if (monitor && audio.input == null) text("Standby · Microphone off", 15)
        if (monitor && audio.input != null && live.connected && !audio.available)
            text("Standby connection only · Check the Pi and subscriber versions.", 14, warm)
        if (monitor && live.ready) {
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
                live.trusted.isEmpty() -> {
                    text("No subscriber approved. Keep both screens nearby for pairing.")
                    action("Pair a subscriber") { live.invite() }
                }
                else -> {
                    text("Subscriber fingerprint", 14)
                    code(live.trusted)
                    action("Revoke subscriber", false) {
                        AlertDialog.Builder(this).setTitle("Revoke this subscriber?")
                            .setMessage("It will need a new invitation to connect again.")
                            .setNegativeButton("Cancel", null)
                            .setPositiveButton("Revoke") { _, _ -> if (link === live) live.revoke() }.show()
                    }
                }
            }
        } else if (!monitor) {
            text(if (live.ready) "This phone’s fingerprint" else "Match this code on the monitor.")
            code(live.localKey)
        }
        action(if (audio.input != null) "Stop monitor" else if (monitor) "Stop standby" else "Disconnect", false) { live.stop() }
        text("Verified while screen off · ${service?.screenOffProofs ?: 0}", 14)
        text("Reconnect attempts · ${live.reconnects}", 14)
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

    private fun begin(config: Config, microphone: Boolean) {
        if (afterPermission != null) return
        val required = mutableListOf<String>()
        if (microphone) required += Manifest.permission.RECORD_AUDIO
        if (Build.VERSION.SDK_INT >= 33) required += Manifest.permission.POST_NOTIFICATIONS
        val missing = required.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) return connect(config, microphone)
        afterPermission = config
        withMicrophone = microphone
        requestPermissions(missing.toTypedArray(), 2)
    }

    private fun connect(config: Config, microphone: Boolean) {
        try {
            val host = service ?: error("Service unavailable")
            val id = identity ?: localIdentity().also { identity = it }
            host.start(config, scan?.ticket.orEmpty(), id, microphone = microphone)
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
            results.all { it == PackageManager.PERMISSION_GRANTED }) {
            connect(config, withMicrophone)
        } else {
            note = if (withMicrophone) "Allow microphone and notifications to start monitoring. Standby needs no microphone."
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
