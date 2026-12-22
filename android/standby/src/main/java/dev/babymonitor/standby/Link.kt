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
    private val output: Output = Speaker(),
    private val unusedSetup: (Scan) -> Unit = {},
    val camera: VideoInput? = null,
    private val supply: (() -> String)? = null
) : WebSocketListener() {
    private val isMonitor = config.role == MONITOR
    private val forwarding = BooleanArray(2)
    val audio = LiveAudio(input?.let { MicTap(it, forwarding, 0) }, output)
    private val peers = if (isMonitor) listOf(MonitorPeer(0, audio),
        MonitorPeer(1, LiveAudio(input?.let { MicTap(it, forwarding, 1) }, Speaker()))) else emptyList()
    private val receiver = VideoReceiver(::publishAudio)
    private val pump = camera?.let { source ->
        VideoPump(source, peers.map { it.camera }, { socket?.queueSize() ?: Long.MAX_VALUE },
            ::sendMedia, ::publishAudio)
    }
    var multi = false
        private set
    private var candidateSlot = 0
    val trusted get() = peers.firstOrNull { it.key.isNotEmpty() }?.key.orEmpty()
    val subscribers get() = peers.filter { it.key.isNotEmpty() }.map {
        SubscriberInfo(it.slot, it.key, it.key == store.pinned(it.slot), it.joined, it.summary())
    }
    val audioStatus get() = if (isMonitor && multi && audio.input != null) micLabel(audio.health) else audio.describe()
    val videoAvailable get() = receiver.enabled
    val watching get() = receiver.watching
    val videoStatus get() = pump?.status ?: receiver.status
    var onVideo: ((android.graphics.Bitmap?) -> Unit)?
        get() = receiver.display
        set(value) { receiver.display = value }

    val watch = LossWatch().apply { if (!isMonitor) configure(store.alarm) }
    init {
        if (isMonitor) {
            val settings = store.detector
            peers.forEach { it.audio.shareOptions(settings) }
        } else output.volume(store.volume)
    }

    fun setVolume(percent: Int) {
        if (isMonitor) return
        store.volume = percent
        output.volume(store.volume)
    }

    private var relayRelease = ""
    private var monitorRelease = ""
    val versionNotice: String get() {
        if (!challenged) return ""
        val here = BuildConfig.VERSION_NAME
        if (relayRelease != here) return if (relayRelease.isEmpty()) "Older Pi software. Update the Pi for all features."
            else "Pi v$relayRelease · App v$here. Update both for all features."
        if (!isMonitor && ready && monitorRelease != here)
            return "Monitor version differs. Update both devices for all features."
        if (peers.any { it.joined && it.release != here })
            return "A subscriber uses a different version. Update its app or refresh its tab."
        return ""
    }

    private fun release(msg: JSONObject, field: String) = msg.optString(field).takeIf {
        it.matches(Regex("[0-9]{1,3}([.][0-9]{1,3}){1,2}"))
    }.orEmpty()
    val report = SessionReport()
    private var reportsPower = false
    var power: MonitorPower? = null
        private set
    val powerLabel get() = if (!reportsPower || !connected || SystemClock.elapsedRealtime() - lastProof >= LEASE_MS) ""
        else power?.label ?: "Monitor battery unknown"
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
    private var lastProbe = 0L
    private var lastProof = 0L
    private var inviteExpiry = 0L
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
    var status = "Connecting…"
        private set
    val ready get() = session.isNotEmpty()

    fun sampleAlarm(now: Long = SystemClock.elapsedRealtime()) {
        if (isMonitor) return
        val proof = lastProof.takeIf { connected }
        watch.observe(now, proof, audio.health, audio.expecting, audio.lastSound, terminal)
        report.observe(now, proof, watch)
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
        require(isMonitor || audio.input == null && camera == null)
        require(camera == null || audio.input != null)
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

    private fun mediaDescription() = audio.describe() + videoStatus + powerLabel + peers.joinToString { it.summary() }

    private fun publishAudio() {
        val current = mediaDescription()
        if (current != description) {
            description = current
            update()
        }
    }

    private fun route(slot: Int) = if (multi) arrayOf("slot" to slot.toString()) else emptyArray()

    private fun sendMedia(slot: Int, bytes: ByteArray): Boolean {
        val ws = socket ?: return false
        val packet = if (multi) byteArrayOf(slot.toByte()) + bytes else bytes
        if (ws.send(packet.toByteString())) return true
        lost("Connection lost.")
        return false
    }

    fun capture(samples: ShortArray, at: Long) {
        if (!running || !isMonitor) return
        try {
            for (p in peers) {
                val previous = p.audio.input?.forwarding
                val frame = p.audio.capture(samples, at)
                val ws = socket ?: continue
                if (!p.joined || !p.audio.available) continue
                p.audio.event(id, session, p.answered)?.let {
                    if (!send("sound", *route(p.slot), *it)) return
                }
                if (previous != p.audio.input?.forwarding) publishAudio()
                // A video fragment already being written must never consume the
                // five audio blocks of headroom reserved for each listener.
                val room = FRAME_BYTES * (if (multi) 10 else 5) + if (pump == null) 0 else 2048
                if (frame != null && ws.queueSize() < room && !sendMedia(p.slot, frame)) return
            }
        } catch (_: Exception) {
            end("Audio transmission failed. Restart on this phone.")
        }
    }

    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
        main.post {
            if (socket !== webSocket) return@post
            try {
                check(!isMonitor && audio.available)
                if (videoAvailable && bytes.size > 0 && bytes[0].toInt() == VIDEO_TAG) {
                    if (connected && watching) receiver.receive(bytes.toByteArray())
                    return@post
                }
                check(bytes.size == FRAME_BYTES)
                if (connected && audio.listening) {
                    audio.play(bytes.toByteArray())
                    publishAudio()
                }
            } catch (_: Exception) {
                end("Could not verify or play audio.")
            }
        }
    }

    fun toggleVideo() {
        if (isMonitor || !watching && (!connected || !videoAvailable)) return
        try {
            receiver.toggle()
            if (connected && videoAvailable && pendingNonce.isEmpty()) probe()
            update()
        } catch (_: Exception) {
            // This action can run from Activity.onStop. Drop the local request
            // and recover the same connection without restarting the camera.
            if (watching) receiver.toggle()
            lost("Could not change video mode.")
        }
    }

    fun toggleListening() = select(if (audio.listening) SoundMode.IDLE else SoundMode.LIVE)
    fun select(mode: SoundMode) = changeAudio {
        audio.select(mode)
        store.lastMode = mode
    }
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
                        description = mediaDescription()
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
            if (msg.optString("protocol", "1") != "1")
                return end("Incompatible Pi version. Update the Pi and this app before connecting.")
            relayRelease = release(msg, "release")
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
            val slots = if (isMonitor) arrayOf("multi" to "2") else emptyArray()
            val video = if (!isMonitor || camera != null) arrayOf("video" to VIDEO) else emptyArray()
            val battery = if (!isMonitor || supply != null && audio.input != null)
                arrayOf("power" to POWER) else emptyArray()
            if (!send("auth", "protocol" to "1", "release" to BuildConfig.VERSION_NAME, "role" to config.role, "key" to id.key, "ticket" to credential,
                "signature" to id.sign("auth", config.role, n, credential), *continuity, *media, *slots, *video, *battery)) return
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
            multi = msg.optString("multi") == "2"
            peers[0].key = msg.getString("key")
            peers[1].key = if (multi) msg.getString("key2") else ""
            require(peers[1].key.isEmpty() || peers[1].key != peers[0].key)
            store.save(config)
            mayRetry = true
            delaySeconds = 1
            status = when {
                trusted.isEmpty() -> if (audio.input == null) "Standby started" else "Monitor running"
                subscribers.any { !it.approved } -> "Unexpected device. Revoke it before pairing."
                else -> "Waiting for subscriber"
            }
            return
        }
        check(ready)
        when (type) {
            "invite" -> {
                check(peers.take(if (multi) 2 else 1).any { it.key.isEmpty() })
                qr = config.invite(msg.getString("ticket"))
                inviteExpiry = SystemClock.elapsedRealtime() + 120000
                status = "Scan on the subscriber"
            }
            "candidate" -> {
                check(qr.isNotEmpty())
                candidateSlot = slot(msg)
                check(peers[candidateSlot].key.isEmpty())
                candidate = msg.getString("key")
                require(candidate != id.key && peers.none { it.key == candidate })
                fingerprint(candidate)
                qr = ""
                status = "Compare both screens"
            }
            "expired", "cancelled" -> {
                clearInvite()
                status = "Invitation closed"
            }
            "joined", "probe", "left", "revoked", "congested" -> {
                val p = peers[slot(msg)]
                when (type) {
                    "joined" -> {
                        val key = msg.getString("key")
                        if (key.isEmpty() || key != store.pinned(p.slot) || (p.key.isNotEmpty() && key != p.key)) {
                            if (!multi) error("Unapproved device")
                            send("kick", *route(p.slot))
                            return
                        }
                        if (candidate == key) clearInvite()
                        p.reset()
                        p.key = key
                        p.joined = true
                        p.release = release(msg, "peerRelease")
                        p.audio.joined(audio.input != null && msg.optString("audio") == AUDIO, msg.optString("sound") == SOUND)
                        p.power = supply != null && p.audio.controls && msg.optString("power") == POWER
                        p.video = multi && pump != null && p.audio.controls && msg.optString("video") == VIDEO
                        connected = true
                        status = "Verifying subscriber…"
                    }
                    "probe" -> {
                        if (!p.joined || p.key.isEmpty() || p.key != store.pinned(p.slot)) return
                        try {
                            answer(p, msg)
                        } catch (e: Exception) {
                            if (!multi) throw e
                            // Bad input from one viewer cannot stop the other.
                            p.reset()
                            connected = peers.any { it.joined }
                            pump?.sync()
                            send("kick", *route(p.slot))
                            status = "Subscriber verification failed"
                        }
                    }
                    "congested" -> pump?.congested(p.slot)
                    else -> {
                        p.reset()
                        if (type == "revoked") {
                            p.audio.clearEvents()
                            store.pin(p.slot, "")
                            p.key = ""
                            clearInvite()
                        }
                        pump?.sync()
                        if (peers.none { it.requestedVideo }) pump?.noWatchers()
                        connected = peers.any { it.joined }
                        status = when {
                            connected -> "Subscriber authenticated"
                            type == "revoked" -> "Subscriber revoked"
                            else -> "Subscriber disconnected"
                        }
                    }
                }
            }
            else -> error("Invalid operation")
        }
    }

    private fun slot(msg: JSONObject): Int = if (multi) {
        when (msg.getString("slot")) {
            "0" -> 0
            "1" -> 1
            else -> error("Unknown subscriber")
        }
    } else 0

    private fun answer(p: MonitorPeer, msg: JSONObject) {
        val n = checkedNonce(msg.getString("nonce"))
        require(n !in p.recent)
        val options = p.audio.options
        val reply = if (p.audio.available) p.audio.respond(msg, p.key, id, session, n,
            if (p.video) p.camera else null, pump?.state ?: "idle", if (p.power) supply?.invoke() else null)
        else {
            Identity.verify(p.key, msg.getString("signature"), "probe", session, n)
            arrayOf("signature" to id.sign("reply", session, n))
        }
        if (p.recent.size >= 256) p.recent.removeFirst()
        p.recent.addLast(n)
        if (!send("reply", *route(p.slot), "nonce" to n, *reply)) return
        p.answered = n
        p.requestedVideo = p.video && msg.optString("watch").isNotEmpty()
        if (p.video) {
            if (peers.none { it.requestedVideo }) pump?.noWatchers()
            pump?.sync()
        }
        proof()
        lastProof = SystemClock.elapsedRealtime()
        p.proofAt = lastProof
        status = "Subscriber authenticated"
        if (options != p.audio.options) {
            store.detector = p.audio.options
            for (other in peers) if (other !== p) other.audio.shareOptions(p.audio.options)
            update()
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
                monitorRelease = release(msg, "peerRelease")
                audio.joined(enabled, sound)
                reportsPower = enabled && sound && msg.optString("power") == POWER
                receiver.joined(enabled && sound && msg.optString("video") == VIDEO)
                inviteExpiry = 0L
                status = "Verifying monitor…"
                probe()
            }
            "reply" -> {
                val n = checkedNonce(msg.getString("nonce"))
                require(n == pendingNonce)
                val before = audio.options
                val applying = audio.applying
                if (audio.available) audio.accept(msg, config.owner, session, n, lastProbe,
                    receiver.takeIf { videoAvailable }, reportsPower)
                else Identity.verify(config.owner, msg.getString("signature"), "reply", session, n)
                if (SystemClock.elapsedRealtime() - lastProbe >= LEASE_MS) return lost("Late monitor reply.")
                proof()
                if (reportsPower) {
                    power = MonitorPower.read(msg.getString("power"))
                    report.power(power, watch)
                }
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
                if (audio.available && (audio.changed || videoAvailable && receiver.changed)) probe()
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
        val parts = if (audio.available) audio.request(id, session, pendingNonce, receiver.takeIf { videoAvailable })
            else arrayOf("signature" to id.sign("probe", session, pendingNonce))
        send("probe", "nonce" to pendingNonce, *parts)
    }

    private fun tick() {
        if (socket == null) return
        val now = SystemClock.elapsedRealtime()
        try {
            if (isMonitor) peers.forEach { it.audio.expire(now) }
            else {
                audio.expire(now)
                receiver.expire(now)
            }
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
        require(peers[candidateSlot].key.isEmpty())
        peers[candidateSlot].audio.clearEvents()
        store.pin(candidateSlot, candidate)
        if (!send("approve", "key" to candidate)) return
        clearInvite()
        status = "Approving subscriber…"
        update()
    }

    // A close binds the command to the channel and most recently answered
    // subscriber probe. A missing proof must never suppress an armed alarm.
    private fun closure(kind: String, peer: MonitorPeer, suffix: String = ""): Array<Pair<String, String>> = try {
        arrayOf("nonce$suffix" to peer.answered,
            "signature$suffix" to id.sign("close", kind, session, peer.answered))
    } catch (_: Exception) {
        emptyArray() // Stop must still release local capture.
    }

    fun revoke(slot: Int = 0) {
        if (!isMonitor || !ready || slot !in peers.indices || !multi && slot != 0) return
        val p = peers[slot]
        val confirmation = closure("revoked", p)
        store.pin(slot, "")
        p.reset()
        p.audio.clearEvents()
        connected = peers.any { it.joined }
        pump?.sync()
        send("revoke", *route(slot), *confirmation)
        update()
    }

    // A system shutdown is an interruption. Only a local Stop can sign
    // an intentional end that permits a subscriber to silence its alarm.
    fun interrupted() {
        if (!running) return
        running = false
        mayRetry = false
        detach(abort = true)
        audio.close()
        receiver.reset(true)
        watch.reset()
    }

    fun stop() {
        if (isMonitor && ready) {
            val extra = if (multi) closure("ended", peers[1], "2") else emptyArray()
            socket?.send(packet("stop", *closure("ended", peers[0]), *extra))
        }
        end(if (audio.input != null) "Monitor stopped." else if (isMonitor) "Standby stopped."
            else "Disconnected.", deliberate = true)
    }

    private fun detach(abort: Boolean = false) {
        val ws = socket
        socket = null
        pendingNonce = ""
        answered = ""
        pump?.reset()
        reportsPower = false
        power = null
        receiver.reset(false)
        peers.forEach {
            it.reset()
            it.key = ""
            it.recent.clear()
        }
        multi = false
        if (!isMonitor) audio.reset()
        main.removeCallbacksAndMessages(null)
        clearInvite()
        ticket = ""
        connected = false
        challenged = false
        session = ""
        proposedChannel = ""
        lastProof = 0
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
        receiver.reset(true)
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
