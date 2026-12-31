package dev.babymonitor.standby

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import okhttp3.WebSocket

/** Binding only observes a session. Only an explicit tap in the foreground can start one. */
class StandbyService : Service() {
    internal inner class LocalBinder : Binder() {
        val service get() = this@StandbyService
    }

    override fun onBind(intent: Intent): Binder = LocalBinder()

    private val main = Handler(Looper.getMainLooper())
    private val power by lazy { getSystemService(PowerManager::class.java)!! }
    private val notifications by lazy { getSystemService(NotificationManager::class.java)!! }
    private val connectivity by lazy { getSystemService(ConnectivityManager::class.java) }
    private val client by lazy {
        val manager = connectivity
        standbyClient.newBuilder().dns(StandbyDns { name ->
            manager?.activeNetwork?.getAllByName(name)?.toList()
        }).build()
    }
    private var networkObserver: ConnectivityManager.NetworkCallback? = null
    private val store by lazy { Store(this) }
    private var wake: PowerManager.WakeLock? = null
    private var notified = ""
    private var output: AlarmOutput? = null
    private var incident = 0L
    private var nextPulse = 0L
    private var nextCheck = 0L
    private var lastSoundAlert = 0
    private var previousAlarm = ""
    internal var settings = ""
        private set
    internal var alarmProblem = ""
        private set
    internal var alarmHistory = ""
        private set
    internal var observer: (() -> Unit)? = null
    internal var link: Link? = null
        private set
    private var finishedReport = ""
    internal val sessionReport: String
        get() {
            val current = link ?: return finishedReport
            if (current.config.role != SUB || !current.report.started) return ""
            return current.report.summary(SystemClock.elapsedRealtime(), current.reconnects,
                screenOffProofs, current.audio.alertCount)
        }
    internal var result = ""
        private set
    internal var screenOffProofs = 0
        private set

    // Keep setup credentials in this process only. Neither intents nor the
    // notification carry a key, ticket or hostname.
    private var pending: Link? = null
    internal val starting get() = pending != null

    // Keep an unused code only while the UI is bound. The server enforces the
    // original expiry, which can be earlier than this local retention limit.
    private class Retry(val config: Config, val microphone: Boolean, val camera: Boolean,
                        val until: Long, val start: () -> Unit)
    private var retry: Retry? = null
    private val expireRetry = Runnable {
        discardRetry()
        result = "Setup timed out. Scan a new code."
        observer?.invoke()
    }
    internal val retryConfig get() = retry?.config
    internal val retryMicrophone get() = retry?.microphone == true
    internal val retryCamera get() = retry?.camera == true

    internal fun retrySetup() {
        val saved = retry ?: return
        if (SystemClock.elapsedRealtime() >= saved.until) return expireRetry.run()
        saved.start()
    }

    internal fun discardRetry() {
        main.removeCallbacks(expireRetry)
        retry = null
        result = ""
    }

    internal fun start(config: Config, ticket: String, id: Identity, transport: WebSocket.Factory = client,
                       microphone: Boolean = false, alarmOutput: AlarmOutput? = null,
                       until: Long = SystemClock.elapsedRealtime() + if (config.role == MONITOR) 300_000L else 120_000L,
                       camera: Boolean = false, pairing: Boolean = false) {
        require(!microphone || config.role == MONITOR)
        require(!pairing || config.role == MONITOR && !microphone)
        require(!camera || microphone)
        if (link != null || starting) return
        discardRetry()
        finishedReport = ""
        output = if (config.role == SUB) alarmOutput ?: AlarmPulse(this) else null
        settings = ""
        alarmProblem = ""
        alarmHistory = ""
        previousAlarm = ""
        lastSoundAlert = 0
        nextCheck = 0L
        screenOffProofs = 0
        val mic = if (microphone) LocalMic(this) else null
        pending = Link(config, ticket, id, store, ::publish, ::finish, transport,
            listenerDefaults = config.role == SUB,
            pairingSession = pairing,
            wifi = if (ticket.isEmpty() && store.read() == config && transport === client)
                WifiPath.create(this, config, id, store) else null,
            proof = { if (!power.isInteractive) screenOffProofs++ },
            input = mic,
            noise = mic?.let { WhiteNoise(NoiseSpeaker(this, it), ::publish) },
            camera = if (camera) CameraFeed(this) else null,
            supply = if (microphone) BatteryReader(this)::snapshot else null,
            unusedSetup = { scan ->
                retry = Retry(scan.config, microphone, camera, until) {
                    start(scan.config, scan.ticket, id, transport, microphone, until = until, camera = camera, pairing = pairing)
                }
            })
        try {
            startForegroundService(Intent(this, StandbyService::class.java).setAction(START))
        } catch (e: RuntimeException) {
            pending = null
            output = null
            throw e
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACK) {
            if (incident != 0L && intent.getLongExtra(INCIDENT, 0) == incident) acknowledge()
            if (link == null && !starting) stopSelf(startId)
            return START_NOT_STICKY
        }
        if (intent?.action == STOP) {
            pending = null
            discardRetry()
            link?.stop() ?: stopSelf(startId)
            return START_NOT_STICKY
        }
        if (link != null) return START_NOT_STICKY
        val next = pending
        if (next == null || intent?.action != START) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        pending = null
        link = next
        try {
            notifications.createNotificationChannel(
                NotificationChannel(CHANNEL, "Baby Monitor", NotificationManager.IMPORTANCE_LOW).apply {
                    setSound(null, null)
                    enableVibration(false)
                    setShowBadge(false)
                })
            notified = detail(next)
            val note = notification(notified)
            if (Build.VERSION.SDK_INT >= 29) {
                val kind = when {
                    next.camera != null && Build.VERSION.SDK_INT >= 30 ->
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                    next.audio.input != null && Build.VERSION.SDK_INT >= 30 ->
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                    next.config.role == SUB -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                    Build.VERSION.SDK_INT >= 34 -> ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                    else -> 0
                }
                startForeground(NOTICE, note, if (next.audio.input != null)
                    kind or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else kind)
            } else {
                startForeground(NOTICE, note)
            }
            wake = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BabyMonitor:standby").apply {
                setReferenceCounted(false)
            }
            renewWakeLock()
            next.audio.input?.start(next::capture)
            watchNetwork(next)
            next.start()
            if (link === next && next.config.role == SUB) checkSubscriber()
        } catch (_: RuntimeException) {
            next.camera?.stop()
            next.interrupted()
            finish("Could not start. Open the app and check permissions.")
            return START_NOT_STICKY
        }
        observer?.invoke()
        return START_NOT_STICKY
    }

    // Independent of the socket handler. Closing a WebSocket cancels its
    // callbacks, but must never cancel an alarm deadline or an active alarm.
    private fun checkSubscriber() {
        val current = link ?: return
        if (current.config.role != SUB) return
        if (syncAlarm(current)) publishStatus(current)
        main.postDelayed(::checkSubscriber, 500)
    }

    private val endPulse = Runnable { output?.stop() }

    private fun syncAlarm(current: Link): Boolean {
        val player = output ?: return false
        val now = SystemClock.elapsedRealtime()
        val watch = current.watch
        current.sampleAlarm(now)
        if (now >= nextCheck) {
            settings = player.check(watch.options)
            current.report.settings(settings)
            nextCheck = now + 5000
        }
        if (watch.ringing) {
            if (incident == 0L) {
                incident = SystemClock.elapsedRealtimeNanos().coerceAtLeast(1)
                nextPulse = now
                alarmHistory = if (watch.testRinging) "Test alarm attempted · Check that you heard or felt it."
                    else "Last alarm · " + watch.failure!!.label
            }
            if (now >= nextPulse) {
                alarmProblem = player.play(watch.options)
                if (!watch.testing) current.report.pulse(alarmProblem, loss = true)
                main.removeCallbacks(endPulse)
                main.postDelayed(endPulse, 1100)
                nextPulse = now + 3500
            }
        } else if (incident != 0L) {
            incident = 0L
            main.removeCallbacks(endPulse)
            player.stop()
        }
        // Coalesce simultaneous cues. Only a loss alarm repeats and it
        // must never be displaced by a power change or a sound event.
        val sound = current.audio.alertCount != lastSoundAlert && current.audio.mode == SoundMode.NOTIFY
        lastSoundAlert = current.audio.alertCount
        val power = current.report.takePower() && watch.options.power
        val recovery = current.report.takeRecovery() && watch.options.recovery
        if (!watch.ringing && !watch.testing && (sound || power || recovery)) {
            if (power) alarmHistory = if (current.power?.low == true) "Monitor battery low" else "Monitor unplugged"
            alarmProblem = if (sound || power) player.play(watch.options) else player.recovered(watch.options)
            current.report.pulse(alarmProblem, loss = false)
            main.removeCallbacks(endPulse)
            main.postDelayed(endPulse, 1100)
        }
        val state = listOf(watch.summary(), alarmProblem, settings, alarmHistory).joinToString()
        if (previousAlarm == state) return false
        previousAlarm = state
        return true
    }

    internal fun configure(options: AlarmOptions) {
        val current = link ?: return
        if (current.config.role != SUB) return
        if (current.watch.failure != null || current.watch.testing) return
        current.watch.configure(options)
        store.alarm = options
        nextCheck = 0L
        alarmProblem = ""
        publish()
    }

    internal fun testAlarm() {
        val current = link ?: return
        if (current.config.role != SUB || !current.connected || current.watch.armed) return
        current.watch.test(SystemClock.elapsedRealtime())
        alarmHistory = ""
        alarmProblem = ""
        publish()
    }

    internal fun acknowledge() {
        val current = link ?: return
        if (current.config.role != SUB) return
        current.watch.acknowledge()
        publish()
    }

    internal fun disarm() {
        val current = link ?: return
        if (current.config.role != SUB) return
        current.watch.reset()
        alarmProblem = ""
        if (current.terminal) current.stop() else publish()
    }

    private fun watchNetwork(current: Link) {
        val manager = connectivity ?: return
        val observer = object : ConnectivityManager.NetworkCallback() {
            private var previous: Network? = null
            private var seenNetwork = false

            override fun onAvailable(network: Network) {
                if (link !== current || previous == network) return
                previous = network
                // Registration reports the current network once.
                if (seenNetwork) current.networkChanged()
                seenNetwork = true
            }

            override fun onLost(network: Network) {
                if (network == previous) previous = null
            }
        }
        try {
            manager.registerDefaultNetworkCallback(observer, main)
            networkObserver = observer
        } catch (_: RuntimeException) {
            // Socket failure and the periodic ping still trigger retries.
        }
    }

    private fun renewWakeLock() {
        // A stalled service must not keep the CPU awake indefinitely.
        val lock = wake ?: return
        lock.acquire(10 * 60_000L)
        main.postDelayed(::renewWakeLock, 5 * 60_000L)
    }

    private fun notification(status: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, StandbyActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1,
            Intent(this, StandbyService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        val builder = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.status)
            .setContentTitle(when {
                link?.camera != null -> "Baby Monitor · Microphone and video"
                link?.audio?.input != null -> "Baby Monitor · Microphone"
                link?.config?.role == SUB -> "Baby Monitor · Listener"
                link?.pairingSession == true -> "Baby Monitor · Pair a listener"
                else -> "Baby Monitor · Connection test"
            })
            .setContentText(status)
            .setStyle(NotificationCompat.BigTextStyle().bigText(status))
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setContentIntent(open)
            .setSilent(true).setOnlyAlertOnce(true).setOngoing(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        if (incident != 0L && link?.config?.role == SUB) {
            val ack = PendingIntent.getService(this, incident.hashCode(),
                Intent(this, StandbyService::class.java).setAction(ACK).putExtra(INCIDENT, incident),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            builder.setCategory(NotificationCompat.CATEGORY_ALARM)
                .addAction(R.drawable.status, "Silence", ack)
        }
        return builder.addAction(R.drawable.status,
            if (link?.config?.role == SUB) "Disconnect" else "Stop", stop).build()
    }

    private fun detail(current: Link): String {
        val watch = current.watch
        val alarm = if (current.config.role == SUB && (watch.armed || watch.testing)) watch.summary() else ""
        val checks = if (alarm.isNotEmpty()) settings else ""
        val viewers = if (current.config.role == MONITOR) current.subscribers.filter { it.connected }
            .joinToString(" · ") { "Subscriber ${it.slot + 1} · ${it.summary}" } else ""
        val speaker = current.noiseState?.takeIf { it.playing }?.let { "White noise · " + it.label }.orEmpty()
        return listOf(alarm, alarmProblem, speaker, current.audioStatus, current.videoStatus, current.powerLabel, viewers, current.status, current.routeLabel, checks)
            .filter { it.isNotEmpty() }.joinToString(" · ")
    }

    private fun publish() {
        val current = link ?: return
        syncAlarm(current)
        publishStatus(current)
    }

    private fun publishStatus(current: Link) {
        val status = detail(current)
        if (notified != status && notifications.areNotificationsEnabled()) {
            notifications.notify(NOTICE, notification(status))
            notified = status
        }
        observer?.invoke()
    }

    private fun finish(message: String) {
        finishedReport = sessionReport
        result = message
        link = null
        release()
        retry?.let { main.postDelayed(expireRetry, (it.until - SystemClock.elapsedRealtime()).coerceAtLeast(0L)) }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        observer?.invoke()
    }

    private fun release() {
        incident = 0L
        output?.stop()
        output = null
        networkObserver?.let { connectivity?.unregisterNetworkCallback(it) }
        networkObserver = null
        main.removeCallbacksAndMessages(null)
        wake?.let { if (it.isHeld) it.release() }
        wake = null
    }

    override fun onDestroy() {
        observer = null
        pending = null
        discardRetry()
        link?.interrupted()
        link = null
        release()
        super.onDestroy()
    }

    companion object {
        internal const val START = "start"
        internal const val STOP = "stop"
        internal const val ACK = "silence"
        private const val INCIDENT = "incident"
        private const val CHANNEL = "standby"
        private const val NOTICE = 1
    }
}
