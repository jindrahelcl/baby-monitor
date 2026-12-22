package dev.babymonitor.standby

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import okhttp3.*
import org.json.JSONObject
import java.util.concurrent.TimeUnit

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
    private val proof: () -> Unit = {}
) : WebSocketListener() {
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

    fun start() {
        check(!running)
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
            if (!ready && inviteExpiry == 0L) lost("Connection timed out. Check the server and try again.")
        }, 20000)
        main.postDelayed(::tick, 1000)
    }

    private fun send(kind: String, vararg fields: Pair<String, String>): Boolean {
        val ws = socket ?: return false
        if (ws.send(packet(kind, *fields))) return true
        lost("Connection lost.")
        return false
    }

    override fun onMessage(webSocket: WebSocket, text: String) {
        main.post {
            if (socket !== webSocket) return@post
            try {
                require(text.length <= 2048)
                val previous = status
                val message = JSONObject(text)
                process(message)
                if (socket != null && (status != previous || message.getString("type") !in listOf("probe", "reply"))) update()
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
            val binding = if (isMonitor && msg.has("channel")) {
                proposedChannel = checkedNonce(msg.getString("channel"))
                val order = reconnects.toString()
                arrayOf("run" to runId, "sequence" to order,
                    "runProof" to id.sign("run", runId, order, proposedChannel))
            } else emptyArray()
            if (!send("auth", "role" to config.role, "key" to id.key, "ticket" to credential,
                "signature" to id.sign("auth", config.role, n, credential), *binding)) return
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
                Identity.verify(trusted, msg.getString("signature"), "probe", session, n)
                if (recent.size >= 256) recent.removeFirst()
                recent.addLast(n)
                if (!send("reply", "nonce" to n, "signature" to id.sign("reply", session, n))) return
                proof()
                lastProof = SystemClock.elapsedRealtime()
                status = "Subscriber authenticated"
            }
            "left" -> {
                connected = false
                status = "Subscriber disconnected"
            }
            "revoked" -> {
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
                inviteExpiry = 0L
                status = "Verifying monitor…"
                probe()
            }
            "reply" -> {
                val n = checkedNonce(msg.getString("nonce"))
                require(n == pendingNonce && SystemClock.elapsedRealtime() - lastProbe < 10000)
                Identity.verify(config.owner, msg.getString("signature"), "reply", session, n)
                proof()
                if (!connected) store.save(config)
                pendingNonce = ""
                lastProof = SystemClock.elapsedRealtime()
                connected = true
                status = "Monitor authenticated"
            }
            "revoked" -> {
                store.forget()
                end("Access revoked by monitor.")
            }
            "ended" -> end("Standby ended.")
            else -> error("Invalid operation")
        }
    }

    private fun probe() {
        pendingNonce = nonce()
        lastProbe = SystemClock.elapsedRealtime()
        send("probe", "nonce" to pendingNonce, "signature" to id.sign("probe", session, pendingNonce))
    }

    private fun tick() {
        if (socket == null) return
        val now = SystemClock.elapsedRealtime()
        try {
            if (inviteExpiry != 0L && now >= inviteExpiry) {
                if (!isMonitor) return end("Invitation expired.")
                cancelInvite()
            }
            if (!isMonitor && ready) {
                if (pendingNonce.isEmpty() && now - lastProbe >= 2000) probe()
                if (pendingNonce.isNotEmpty() && now - lastProbe >= 10000)
                    return end("No fresh reply from the monitor.")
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

    fun revoke() {
        store.trusted = ""
        connected = false
        send("revoke")
    }

    fun stop() {
        if (isMonitor && ready) socket?.send(packet("stop"))
        end(if (isMonitor) "Standby stopped." else "Disconnected.")
    }

    private fun detach(abort: Boolean = false) {
        val ws = socket
        socket = null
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

    // Retry transport loss only during a locally started, already enrolled
    // monitor run. Never replay a setup ticket, approval or old session.
    private fun lost(message: String) {
        if (!running) return
        if (!mayRetry) return end(message)
        detach(abort = true)
        val wait = delaySeconds
        delaySeconds = (wait * 2).coerceAtMost(30)
        status = "$message Retrying in $wait s…"
        main.postDelayed(::retry, wait * 1000L)
        update()
    }

    private fun end(message: String) {
        if (!running) return
        running = false
        mayRetry = false
        detach()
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
                is java.net.UnknownHostException -> "Could not resolve the server name."
                is javax.net.ssl.SSLException -> "Secure connection failed."
                is java.net.SocketTimeoutException -> "Server timed out."
                else -> "Cannot reach the server."
            })
        }
    }
}
