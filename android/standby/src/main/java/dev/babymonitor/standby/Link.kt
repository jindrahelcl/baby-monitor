package dev.babymonitor.standby

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import okhttp3.*
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

// If the process lookup fails, give Android's current default network one
// chance to resolve the same name. Do not select another network or resolver.
internal class StandbyDns(
    private val system: Dns = Dns.SYSTEM,
    private val current: (String) -> List<InetAddress>?
) : Dns {
    override fun lookup(hostname: String): List<InetAddress> = try {
        system.lookup(hostname)
    } catch (failure: UnknownHostException) {
        try {
            current(hostname)?.takeIf { it.isNotEmpty() } ?: throw failure
        } catch (_: SecurityException) {
            throw failure
        }
    }
}

internal val standbyClient by lazy {
    OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .pingInterval(15, TimeUnit.SECONDS).build()
}

internal fun packet(kind: String, vararg fields: Pair<String, String>): String =
    JSONObject().apply {
        put("type", kind)
        for ((key, value) in fields) put(key, value)
    }.toString()

/** One manually started standby connection. Only this object handles transport callbacks. */
internal class Link(
    val config: Config,
    private var ticket: String,
    private val id: Identity,
    private val store: Store,
    private val update: () -> Unit,
    private val finished: (String) -> Unit,
    private val transport: WebSocket.Factory = standbyClient,
    private val proof: () -> Unit = {},
    input: Input? = null,
    output: Output = Speaker(),
    private val unusedSetup: (Scan) -> Unit = {}
) : WebSocketListener() {
    val audio = LiveAudio(input, output)
    val watch = LossWatch()
    private var answered = ""
    var terminal = false
        private set
    private var binding: MonitorBinding? = null
    private var description = ""
    private val main = Handler(Looper.getMainLooper())
    private var socket: WebSocket? = null
    private var challenged = false
    private var session = ""
    // One random identifier per local Start. Never persist it or reuse it
    // after Stop, even if the previous socket couldn't send a final message.
    private val runId = nonce()
    private var proposedChannel = ""
    private var pendingNonce = ""
    private val recent = java.util.ArrayDeque<String>()
    private var lastProbe = 0L
    private var lastProof = 0L
    private var inviteExpiry = 0L
    private val isMonitor = config.role == MONITOR
    private var running = false
    private var mayRetry = false
    private var delaySeconds = 1
    var reconnects = 0
        private set
    val localKey get() = id.key
    var qr = ""
        private set
    var candidate = ""
        private set
    var connected = false
        private set
    var trusted = ""
        private set
    var status = "Connecting…"
        private set
    val ready get() = session.isNotEmpty()

    fun sampleAlarm(now: Long = SystemClock.elapsedRealtime()) {
        if (!isMonitor) watch.observe(now, lastProof.takeIf { connected }, audio.health,
            audio.expecting, audio.lastSound, terminal)
    }

    fun armAlarm(): Boolean {
        if (isMonitor || !connected || terminal || watch.testing || watch.armed ||
            SystemClock.elapsedRealtime() - lastProof >= 5000) return false
        watch.arm(lastProof, audio.available)
        sampleAlarm()
        update()
        return true
    }

    fun start() {
        check(!running)
        require(isMonitor || audio.input == null)
        running = true
        open()
    }

    private fun open() {
        if (!running) return
        val req = Request.Builder().url("wss://" + config.host + "/v1/standby").build()
        socket = try {
            transport.newWebSocket(req, this)
        } catch (_: RuntimeException) {
            return lost("Could not open the secure connection.")
        }
        main.postDelayed({
            if (!ready && inviteExpiry == 0L) lost("Connection timed out. Check the server and try again.", offline = true)
        }, 20000)
        main.postDelayed(::tick, 1000)
    }

    private fun send(kind: String, vararg fields: Pair<String, String>): Boolean {
        val ws = socket ?: return false
        if (ws.send(packet(kind, *fields))) return true
        lost("Connection lost.")
        return false
    }

    private fun publishAudio() {
        val current = audio.describe()
        if (current != description) {
            description = current
            update()
        }
    }

    fun capture(samples: ShortArray, at: Long) {
        if (!running || !isMonitor) return
        try {
            val previous = audio.input?.forwarding
            val frame = audio.capture(samples, at)
            val ws = socket ?: return
            if (!connected || !audio.available) return
            audio.event(id, session, answered)?.let {
                if (!send("sound", *it)) return
            }
            if (previous != audio.input?.forwarding) publishAudio()
            if (frame != null && ws.queueSize() < FRAME_BYTES * 5 &&
                !ws.send(frame.toByteString())) lost("Connection lost.")
        } catch (_: Exception) {
            end("Audio transmission failed. Restart on this phone.")
        }
    }

    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
        main.post {
            if (socket !== webSocket) return@post
            try {
                check(!isMonitor && audio.available && bytes.size == FRAME_BYTES)
                if (connected && audio.listening) {
                    audio.play(bytes.toByteArray())
                    publishAudio()
                }
            } catch (_: Exception) {
                end("Could not verify or play audio.")
            }
        }
    }

    fun toggleListening() = select(if (audio.listening) SoundMode.IDLE else SoundMode.LIVE)
    fun select(mode: SoundMode) = changeAudio { audio.select(mode) }
    fun settings(meter: Boolean, options: SoundOptions? = null) {
        if (audio.controls) changeAudio { audio.settings(meter, options) }
    }

    private fun changeAudio(change: () -> Unit) {
        if (isMonitor || !connected || !audio.available) return
        try {
            change()
            if (pendingNonce.isEmpty()) probe()
            update()
        } catch (_: Exception) {
            end("Could not change listening mode.")
        }
    }

    override fun onMessage(webSocket: WebSocket, text: String) {
        main.post {
            if (socket !== webSocket) return@post
            try {
                require(text.length <= 2048)
                val previous = status
                val message = JSONObject(text)
                process(message)
                if (socket != null) {
                    if (status != previous || message.getString("type") !in listOf("probe", "reply", "sound")) {
                        description = audio.describe()
                        update()
                    } else publishAudio()
                }
            } catch (_: Exception) {
                end("Could not verify the connection. Stop and check pairing.")
            }
        }
    }

    private fun process(msg: JSONObject) {
        val type = msg.getString("type")
        if (type == "challenge") {
            require(!challenged)
            challenged = true
            val n = checkedNonce(msg.getString("nonce"))
            val credential = ticket
            ticket = ""
            val continuity = if (isMonitor && msg.has("channel")) {
                proposedChannel = checkedNonce(msg.getString("channel"))
                val order = reconnects.toString()
                arrayOf("run" to runId, "sequence" to order,
                    "runProof" to id.sign("run", runId, order, proposedChannel))
            } else if (!isMonitor && mayRetry && binding != null) {
                arrayOf("resume" to "1")
            } else emptyArray()
            val media = if (!isMonitor || audio.input != null) arrayOf("audio" to AUDIO, "sound" to SOUND) else emptyArray()
            if (!send("auth", "role" to config.role, "key" to id.key, "ticket" to credential,
                "signature" to id.sign("auth", config.role, n, credential), *continuity, *media)) return
            status = "Verifying device…"
            return
        }
        check(challenged)
        if (isMonitor) monitorMessage(type, msg) else subscriberMessage(type, msg)
    }

    private fun monitorMessage(type: String, msg: JSONObject) {
        if (type == "ready") {
            check(!ready && config.owner == id.key)
            session = checkedNonce(msg.getString("session"))
            check(proposedChannel.isEmpty() || proposedChannel == session)
            trusted = msg.getString("key")
            store.save(config)
            mayRetry = true
            delaySeconds = 1
            status = when {
                trusted.isEmpty() -> "Standby started"
                trusted != store.trusted -> "Unexpected device. Revoke it before pairing."
                else -> "Waiting for subscriber"
            }
            return
        }
        check(ready)
        when (type) {
            "invite" -> {
                check(trusted.isEmpty())
                qr = config.invite(msg.getString("ticket"))
                inviteExpiry = SystemClock.elapsedRealtime() + 120000
                status = "Scan on the subscriber"
            }
            "candidate" -> {
                check(qr.isNotEmpty() && trusted.isEmpty())
                candidate = msg.getString("key")
                fingerprint(candidate)
                qr = ""
                status = "Compare both screens"
            }
            "expired", "cancelled" -> {
                clearInvite()
                status = "Invitation closed"
            }
            "joined" -> {
                val key = msg.getString("key")
                check(key.isNotEmpty() && key == store.trusted)
                clearInvite()
                trusted = key
                answered = ""
                audio.joined(audio.input != null && msg.optString("audio") == AUDIO, msg.optString("sound") == SOUND)
                connected = true
                lastProof = 0L
                status = "Verifying subscriber…"
            }
            "probe" -> {
                // A revocation takes effect locally before the relay confirms it.
                if (store.trusted.isEmpty()) return
                check(connected && trusted == store.trusted)
                val n = checkedNonce(msg.getString("nonce"))
                require(n !in recent)
                val options = audio.options
                val reply = if (audio.available) audio.respond(msg, trusted, id, session, n)
                else {
                    Identity.verify(trusted, msg.getString("signature"), "probe", session, n)
                    arrayOf("signature" to id.sign("reply", session, n))
                }
                if (recent.size >= 256) recent.removeFirst()
                recent.addLast(n)
                if (!send("reply", "nonce" to n, *reply)) return
                answered = n
                proof()
                lastProof = SystemClock.elapsedRealtime()
                status = "Subscriber authenticated"
                if (options != audio.options) update()
            }
            "left" -> {
                audio.reset()
                connected = false
                status = "Subscriber disconnected"
            }
            "revoked" -> {
                audio.reset()
                connected = false
                trusted = ""
                store.trusted = ""
                clearInvite()
                status = "Subscriber revoked"
            }
            else -> error("Invalid operation")
        }
    }

    private fun subscriberMessage(type: String, msg: JSONObject) {
        when (type) {
            "waiting" -> {
                check(!ready)
                inviteExpiry = SystemClock.elapsedRealtime() + 120000
                status = "Waiting for approval"
            }
            "joined" -> {
                check(!ready && msg.getString("key") == config.owner)
                session = checkedNonce(msg.getString("session"))
                val next = MonitorBinding.read(msg, config.owner, session)
                binding?.let { if (next?.resumes(it) != true) return end("Monitor restarted. Connect again.") }
                val enabled = msg.optString("audio") == AUDIO
                val sound = msg.optString("sound") == SOUND
                if (binding != null && audio.mode.events && !(enabled && sound))
                    return end("Sound detection unavailable. Check the monitor and reconnect.")
                binding = next
                audio.joined(enabled, sound)
                inviteExpiry = 0L
                status = "Verifying monitor…"
                probe()
            }
            "reply" -> {
                val n = checkedNonce(msg.getString("nonce"))
                require(n == pendingNonce)
                val before = audio.options
                val applying = audio.applying
                if (audio.available) audio.accept(msg, config.owner, session, n, lastProbe)
                else Identity.verify(config.owner, msg.getString("signature"), "reply", session, n)
                if (SystemClock.elapsedRealtime() - lastProbe >= LEASE_MS) return lost("Late monitor reply.")
                proof()
                if (!connected) store.save(config)
                pendingNonce = ""
                lastProof = SystemClock.elapsedRealtime()
                connected = true
                answered = n
                sampleAlarm()
                status = "Monitor authenticated"
                mayRetry = binding != null
                delaySeconds = 1
                if (applying || before != audio.options) update()
                if (audio.available && audio.changed) probe()
            }
            "sound" -> {
                check(connected)
                audio.acceptEvent(msg, config.owner, session, answered)
                sampleAlarm()
            }
            "revoked", "ended" -> {
                check(ready)
                val confirmed = msg.has("signature")
                if (confirmed) {
                    require(msg.getString("nonce") == answered)
                    Identity.verify(config.owner, msg.getString("signature"), "close", type, session, answered)
                }
                if (!confirmed && watch.armed) return end("Stop was not confirmed by the monitor.")
                if (type == "revoked") store.forget()
                end(when {
                    type == "revoked" -> "Access revoked by monitor."
                    audio.available -> "Monitor stopped."
                    else -> "Standby ended."
                }, deliberate = confirmed)
            }
            else -> error("Invalid operation")
        }
    }

    private fun probe() {
        pendingNonce = nonce()
        lastProbe = SystemClock.elapsedRealtime()
        val parts = if (audio.available) audio.request(id, session, pendingNonce)
            else arrayOf("signature" to id.sign("probe", session, pendingNonce))
        send("probe", "nonce" to pendingNonce, *parts)
    }

    private fun tick() {
        if (socket == null) return
        val now = SystemClock.elapsedRealtime()
        try {
            audio.expire(now)
            publishAudio()
            if (inviteExpiry != 0L && now >= inviteExpiry) {
                if (!isMonitor) return end("Invitation expired.")
                cancelInvite()
            }
            if (!isMonitor && ready) {
                if (pendingNonce.isEmpty() && now - lastProbe >= 2000) probe()
                if (pendingNonce.isNotEmpty() && now - lastProbe >= 10000)
                    return lost("No fresh reply from the monitor.")
            }
            if (connected && lastProof > 0 && now - lastProof > 5000 && status != "Standby link stale") {
                status = "Standby link stale"
                update()
            }
        } catch (_: Exception) {
            return end("Could not verify the standby link.")
        }
        if (socket != null) main.postDelayed(::tick, 1000)
    }

    fun invite() = send("invite")

    private fun clearInvite() {
        candidate = ""
        qr = ""
        inviteExpiry = 0L
    }

    fun cancelInvite() {
        clearInvite()
        send("cancel")
    }

    fun approve() {
        if (candidate.isEmpty() || SystemClock.elapsedRealtime() >= inviteExpiry) return cancelInvite()
        store.trusted = candidate
        if (!send("approve", "key" to candidate)) return
        clearInvite()
        status = "Approving subscriber…"
        update()
    }

    // A close binds the command to the channel and most recently answered
    // subscriber probe. A missing proof must never suppress an armed alarm.
    private fun closure(kind: String): Array<Pair<String, String>> = try {
        arrayOf("nonce" to answered, "signature" to id.sign("close", kind, session, answered))
    } catch (_: Exception) {
        emptyArray() // Stop must still release the local microphone.
    }

    fun revoke() {
        audio.reset()
        store.trusted = ""
        connected = false
        send("revoke", *closure("revoked"))
    }

    fun stop() {
        if (isMonitor && ready) socket?.send(packet("stop", *closure("ended")))
        end(if (audio.input != null) "Monitor stopped." else if (isMonitor) "Standby stopped."
            else "Disconnected.", deliberate = true)
    }

    private fun detach(abort: Boolean = false) {
        val ws = socket
        socket = null
        pendingNonce = ""
        answered = ""
        audio.reset()
        main.removeCallbacksAndMessages(null)
        clearInvite()
        ticket = ""
        connected = false
        challenged = false
        session = ""
        proposedChannel = ""
        lastProof = 0
        recent.clear()
        if (abort) ws?.cancel() else ws?.close(1000, null)
    }

    // Don't wait for the old network's ping deadline or a queued backoff.
    // Never start an idle monitor or replay enrollment on a network event.
    fun networkChanged() {
        if (!running || !mayRetry) return
        detach(abort = true)
        delaySeconds = 1
        retry()
    }

    private fun retry() {
        if (!running || !mayRetry) return
        reconnects++
        status = "Reconnecting…"
        open()
        update()
    }

    // A monitor must be locally started. A subscriber must already have
    // verified the signed run. Never retry enrollment or replay a ticket.
    private fun lost(message: String, offline: Boolean = false) {
        if (!running) return
        if (!mayRetry) {
            // Only a local tap can try again, and only before auth was attempted.
            if (offline && !challenged && ticket.isNotEmpty()) unusedSetup(Scan(config, ticket))
            return end(message)
        }
        detach(abort = true)
        val wait = delaySeconds
        delaySeconds = (wait * 2).coerceAtMost(30)
        status = "$message Retrying in $wait s…"
        main.postDelayed(::retry, wait * 1000L)
        update()
    }

    private fun end(message: String, deliberate: Boolean = false) {
        if (!running) return
        mayRetry = false
        detach()
        audio.close()
        if (!deliberate && !isMonitor && watch.armed) {
            // A rejected or unverifiable connection cannot be retried safely.
            // Keep the subscriber foreground alarm alive until local dismissal.
            terminal = true
            status = message
            sampleAlarm()
            update()
            return
        }
        running = false
        watch.reset()
        finished(message)
    }

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        main.post {
            if (socket !== webSocket) return@post
            if (code in listOf(1000, 1001, 1011, 1012, 1013)) {
                lost(if (code == 1013) "Previous connection still active." else "Connection closed.")
            } else end("Connection declined. Check the code, device approval and active monitor.")
        }
    }

    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        main.post {
            if (socket !== webSocket) return@post
            // Show only a category. Exception text can contain deployment details.
            lost(when (t) {
                is UnknownHostException -> "Could not resolve the server name."
                is javax.net.ssl.SSLException -> "Secure connection failed."
                is java.net.SocketTimeoutException -> "Server timed out."
                else -> "Cannot reach the server."
            }, offline = t is UnknownHostException || t is java.net.SocketTimeoutException ||
                t is java.net.ConnectException || t is java.net.NoRouteToHostException)
        }
    }
}
