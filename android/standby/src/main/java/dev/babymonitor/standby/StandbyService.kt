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
    private var networkObserver: ConnectivityManager.NetworkCallback? = null
    private val store by lazy { Store(this) }
    private var wake: PowerManager.WakeLock? = null
    private var notified = ""
    internal var observer: (() -> Unit)? = null
    internal var link: Link? = null
        private set
    internal var result = ""
        private set
    internal var screenOffProofs = 0
        private set

    // Keep setup credentials in this process only. Neither intents nor the
    // notification carry a key, ticket or hostname.
    private var pending: Link? = null
    internal val starting get() = pending != null

    internal fun start(config: Config, ticket: String, id: Identity, transport: WebSocket.Factory = standbyClient,
                       microphone: Boolean = false) {
        require(!microphone || config.role == MONITOR)
        if (link != null || starting) return
        result = ""
        screenOffProofs = 0
        pending = Link(config, ticket, id, store, ::publish, ::finish, transport,
            proof = { if (!power.isInteractive) screenOffProofs++ },
            input = if (microphone) LocalMic(this) else null)
        try {
            startForegroundService(Intent(this, StandbyService::class.java).setAction(START))
        } catch (e: RuntimeException) {
            pending = null
            throw e
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            pending = null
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
                NotificationChannel(CHANNEL, "Standby", NotificationManager.IMPORTANCE_LOW).apply {
                    setSound(null, null)
                    enableVibration(false)
                    setShowBadge(false)
                })
            notified = detail(next)
            val note = notification(notified)
            if (Build.VERSION.SDK_INT >= 29) {
                val kind = when {
                    next.audio.input != null && Build.VERSION.SDK_INT >= 30 ->
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                    next.config.role == SUB -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                    Build.VERSION.SDK_INT >= 34 -> ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                    else -> 0
                }
                startForeground(NOTICE, note, kind)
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
        } catch (_: RuntimeException) {
            next.audio.close()
            finish("Could not start. Open the app and check permissions.")
            return START_NOT_STICKY
        }
        observer?.invoke()
        return START_NOT_STICKY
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
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.status)
            .setContentTitle(when {
                link?.audio?.input != null -> "Baby Monitor · Microphone"
                link?.config?.role == SUB -> "Baby Monitor · Subscriber"
                else -> "Baby Monitor · Standby"
            })
            .setContentText(status)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setContentIntent(open)
            .setSilent(true).setOnlyAlertOnce(true).setOngoing(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(R.drawable.status, "Stop", stop)
            .build()
    }

    private fun detail(current: Link) =
        listOf(current.audio.describe(), current.status).filter { it.isNotEmpty() }.joinToString(" · ")

    private fun publish() {
        val status = detail(link ?: return)
        if (notified != status && notifications.areNotificationsEnabled()) {
            notifications.notify(NOTICE, notification(status))
            notified = status
        }
        observer?.invoke()
    }

    private fun finish(message: String) {
        result = message
        link = null
        release()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        observer?.invoke()
    }

    private fun release() {
        networkObserver?.let { connectivity?.unregisterNetworkCallback(it) }
        networkObserver = null
        main.removeCallbacksAndMessages(null)
        wake?.let { if (it.isHeld) it.release() }
        wake = null
    }

    override fun onDestroy() {
        observer = null
        pending = null
        link?.stop()
        release()
        super.onDestroy()
    }

    companion object {
        internal const val START = "start"
        internal const val STOP = "stop"
        private const val CHANNEL = "standby"
        private const val NOTICE = 1
    }
}
