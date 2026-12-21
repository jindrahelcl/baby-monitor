package dev.babymonitor.check

import android.app.KeyguardManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.*
import java.util.Locale

internal const val MONITOR = "monitor"
internal const val SUBSCRIBER = "subscriber"

internal fun Context.results() = getSharedPreferences("checks", Context.MODE_PRIVATE)

internal data class Live(val role: String, val title: String, val text: String, val level: Int = -96)

class ProbeService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val timer = Runnable { tick() }
    private val power by lazy { getSystemService(PowerManager::class.java)!! }
    private val keyguard by lazy { getSystemService(KeyguardManager::class.java)!! }
    private val alerts by lazy { Alerts(this) }
    private var wake: PowerManager.WakeLock? = null
    private var mic: Microphone? = null
    private var camera: CameraProbe? = null
    private var running = false
    private var monitor = false
    private var started = 0L
    private var darkAt = 0L
    private var duration = 0L
    private var latestLevel = -96
    private var firstDnd = ""
    private var dndChanged = false
    private lateinit var stats: MonitorStats

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            if (running) finish("Stopped", "The test was cancelled.") else stopSelf()
            return START_NOT_STICKY
        }
        if (running) return START_NOT_STICKY
        if (intent == null || intent.action !in listOf(MONITOR, SUBSCRIBER)) {
            stopSelf()
            return START_NOT_STICKY
        }
        monitor = intent.action == MONITOR
        val role = if (monitor) MONITOR else SUBSCRIBER
        duration = intent.getLongExtra("duration", 30000L).coerceIn(if (monitor) 30000L else 15000L, 3600000L)
        stats = MonitorStats(intent.getIntExtra("threshold", -30))
        started = SystemClock.elapsedRealtime()
        darkAt = 0L
        dndChanged = false
        camera = null
        latestLevel = -96
        running = true
        live = Live(role, "Starting", "Keep this screen open for a moment.")
        // If Android kills the process, never restore an old green result for this run.
        save("Test interrupted", "No result. Restart the test and keep the app running.", false)
        try {
            val notification = alerts.progress(monitor)
            if (Build.VERSION.SDK_INT >= 30 && monitor) {
                startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
            } else if (Build.VERSION.SDK_INT >= 34) {
                startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else if (Build.VERSION.SDK_INT >= 29) {
                // Older subscribers need no capture capabilities.
                startForeground(1, notification, 0)
            } else {
                startForeground(1, notification)
            }
            wake = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MonitorCheck:probe")
                .apply { acquire(duration + 75000) }
            firstDnd = alerts.dnd()
            if (monitor) {
                mic = Microphone(main, { time, count, level, muted ->
                    latestLevel = level
                    if (darkAt > 0 && time >= darkAt) stats.audio(time - darkAt, count, level, muted)
                }, { reason -> finish("Microphone failed", reason) }).also { it.start() }
            }
            tick()
        } catch (e: RuntimeException) {
            finish("Could not start", "Check app permissions and try again. " + e.javaClass.simpleName)
        }
        return START_NOT_STICKY
    }

    private fun tick() {
        if (!running) return
        val now = SystemClock.elapsedRealtime()
        if (monitor) monitorTick(now) else alertTick(now)
        if (running) main.postDelayed(timer, if (monitor && darkAt == 0L) 200L else 500L)
    }

    private fun monitorTick(now: Long) {
        if (darkAt == 0L) {
            if (power.isInteractive) {
                if (now - started >= 60000) {
                    finish("Screen stayed on", "Start again and lock the phone within a minute.")
                } else live = Live(MONITOR, "Lock the phone now",
                    "Clap once about 10 seconds after locking. Wait " + duration / 1000 +
                    " seconds before waking the screen.", latestLevel)
                return
            }
            darkAt = now
        }
        val elapsed = now - darkAt
        if (power.isInteractive && elapsed < duration) {
            finish("Screen woke early", "Screen off for " + elapsed / 1000 + " of " +
                duration / 1000 + " seconds. Run again without waking the phone.")
            return
        }

        if (elapsed >= duration) {
            reportMonitor(elapsed)
            return
        }
        if (elapsed in 15000L..21999L && camera == null) {
            val run = stats
            camera = CameraProbe(this, main,
                {
                    if (!power.isInteractive) {
                        run.frames++
                        if (keyguard.isKeyguardLocked) run.keyguardSeen = true
                    }
                },
                { if (!power.isInteractive) run.cameraClosed = true },
                { run.cameraError = it })
            camera?.start()
        }
        if (elapsed >= 22000L) camera?.close()
        live = Live(MONITOR, "Checking capture", "Keep the screen off.", latestLevel)
    }

    private fun reportMonitor(ms: Long) {
        val audio = stats.audioOK(ms)
        val video = stats.videoOK()
        val policy = when {
            stats.silenced -> "Android silenced the microphone"
            stats.checkedPolicy -> "No silencing reported"
            else -> "Silencing check unavailable"
        }
        val event = stats.soundAt?.let { String.format(Locale.US, "Sound at %.1f s", it / 1000.0) }
            ?: "No sound above threshold at 6–14 s"
        val cameraStatus = stats.cameraError ?: if (stats.cameraClosed) "closed" else "close unconfirmed"
        val screen = if (stats.keyguardSeen) "Lock screen detected" else "Lock unconfirmed"
        val passed = audio && video && stats.keyguardSeen
        val details = listOf(
            "Screen off for " + ms / 1000 + " s  ·  " + screen,
            (if (audio) "Audio OK" else "Check audio") + "  ·  Longest gap " + stats.gap(ms) + " ms",
            event + "  ·  Peak " + stats.peakDb + " dBFS",
            policy,
            (if (video) "Video OK" else "Check video") + "  ·  " + stats.frames + " frames, " + cameraStatus
        )
        finish(if (passed) "Capture checks passed" else "Review capture results", details.joinToString("\n"))
    }

    private fun alertTick(now: Long) {
        if (alerts.dnd() != firstDnd) dndChanged = true
        val left = duration - (now - started)
        if (left > 0) {
            live = Live(SUBSCRIBER, "Alarm in " + (left + 999) / 1000 + " s",
                "Lock the phone and listen for the alarm.\n" + alerts.alarmInfo())
            return
        }
        val screen = if (power.isInteractive) "Screen was on" else "Screen was off"
        val lock = if (keyguard.isKeyguardLocked) "locked" else "lock unconfirmed"
        val details = listOf(
            screen + "  ·  " + lock,
            "DND at start " + firstDnd + if (dndChanged) "  ·  Change detected" else "",
            alerts.alarmInfo(),
            "Attempted after " + (now - started) / 1000 + " s"
        ).joinToString("\n")
        try {
            alerts.attempt()
            finish("Did you hear the alarm?", details, true)
        } catch (e: RuntimeException) {
            finish("Alarm failed", details + "\n" + e.javaClass.simpleName)
        }
    }

    private fun save(title: String, text: String, confirm: Boolean) {
        val role = if (monitor) MONITOR else SUBSCRIBER
        results().edit().putString("lastRole", role)
            .putString(role + "Title", title).putString(role + "Text", text)
            .putBoolean(role + "Confirm", confirm).putLong(role + "Time", System.currentTimeMillis()).apply()
    }

    private fun finish(title: String, text: String, confirm: Boolean = false) {
        if (!running) return
        save(title, text, confirm)
        release()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun release() {
        running = false
        main.removeCallbacks(timer)
        mic?.stop()
        camera?.close()
        if (wake?.isHeld == true) wake?.release()
        live = null
    }

    override fun onDestroy() {
        if (running) release()
        super.onDestroy()
    }

    companion object {
        const val STOP = "stop"
        internal var live: Live? = null
            private set
    }
}
