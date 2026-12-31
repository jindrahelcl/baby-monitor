package dev.babymonitor.standby

import android.os.SystemClock
import org.json.JSONObject

// Two independent subscribers read the same physical microphone. A local
// forwarding bit belongs to a single grant and must never enable its sibling.
internal class MicTap(val device: Input, private val flags: BooleanArray, private val slot: Int) : Input by device {
    override var forwarding: Boolean
        get() = flags[slot]
        set(value) {
            flags[slot] = value
            device.forwarding = flags.any { it }
        }
}

/** All lease transitions and detector state run on Link's main thread. */
internal class LiveAudio(val input: Input?, private val output: Output) {
    private var permit = ""
    private var issued = 0L
    private var requested = ""
    private var listener: AudioKeys? = null
    private var frames: AudioFrames? = null
    var lastSound: Long? = null
        private set
    private var receivedLevel = -96
    private var askedAt = 0L
    private var remote = ""
    var available = false
        private set
    var controls = false
        private set
    private var detector = Detector()
    // A handoff drops every media grant. Keep only the local detector
    // running so a continuous sound does not become a second alert.
    private var detectorMode = SoundMode.IDLE
    private var current = SoundRequest()
    private var sentRequest = SoundRequest()
    private var choice = SoundRequest()
    private var remoteReport = SoundReport()
    private var reported = SoundReport()
    private var progress = 0
    private var nextMeter = 0L
    private var lastAlert = 0
    private var startAt = 0L
    var alertCount = 0
        private set
    val mode get() = if (input != null) current.mode else choice.mode
    val report get() = if (input != null) detector.report(current, input.level) else remoteReport
    val options get() = if (input != null) detector.options else remoteReport.options
    val applying get() = choice.apply != null
    val listening get() = listener != null
    val expecting get() = listening && (mode == SoundMode.LIVE || remoteReport.playing)
    val changed get() = requested != listener?.public.orEmpty() || controls && sentRequest != choice
    val health get() = input?.health() ?: remote
    val level get() = when {
        health !in liveStates -> -96
        input != null -> input.level
        lastSound?.let { SystemClock.elapsedRealtime() - it < 300 } == true -> receivedLevel
        else -> -96
    }
    val missing get() = expecting && SystemClock.elapsedRealtime() - (lastSound ?: askedAt) > 1500

    fun joined(enabled: Boolean, sound: Boolean = false) {
        reset()
        available = enabled
        controls = enabled && sound
        if (!enabled || !controls && choice.mode.events) {
            listener = null
            choice = SoundRequest()
        }
        if (!controls) choice = SoundRequest(choice.mode)
    }

    fun reset() {
        permit = ""
        requested = ""
        remote = ""
        available = false
        controls = false
        current = SoundRequest()
        choice = choice.copy(meter = false)
        sentRequest = SoundRequest()
        remoteReport = SoundReport()
        progress = 0
        silence()
    }

    private fun silence() {
        input?.forwarding = false
        detector.discardAudio()
        frames = null
        lastSound = null
        output.close()
    }

    fun close() {
        listener = null
        choice = SoundRequest()
        reset()
        detectorMode = SoundMode.IDLE
        detector.interrupt()
        input?.close()
    }

    fun describe(): String {
        if (input != null) {
            val state = input.health()
            if (state !in liveStates) return micLabel(state)
            return when {
                input.forwarding && controls && mode == SoundMode.AUTO -> "Sending sound event"
                input.forwarding -> "Sending live audio"
                mode == SoundMode.NOTIFY -> "Sound alerts only"
                mode == SoundMode.AUTO -> "Waiting for sound"
                else -> micLabel(state)
            }
        }
        if (!available || remote.isEmpty()) return ""
        if (remote !in liveStates) return micLabel(remote)
        return when {
            mode == SoundMode.NOTIFY -> if (remoteReport.active) "Sound detected · Alert $alertCount"
                else "Alerts only · $alertCount this session"
            mode == SoundMode.AUTO && !expecting -> "Waiting for sound"
            !listening -> micLabel(remote)
            missing -> "No fresh audio"
            lastSound == null -> "Waiting for audio…"
            mode == SoundMode.AUTO -> "Playing event · Up to 5 s behind"
            else -> "Listening live"
        }
    }

    fun expire(now: Long) {
        if (input != null) {
            if (input.health() !in liveStates) {
                detector.interrupt()
                if (frames != null) silence()
            }
            if (now - issued >= LEASE_MS && (frames != null || current != SoundRequest())) {
                current = SoundRequest()
                silence()
            }
        }
        if (lastSound?.let { now - it > 1500 } == true) output.close()
    }

    // Rejoining the same run keeps event continuity. A replacement viewer
    // receives the shared settings, never a previous subscriber's event.
    fun clearEvents() {
        val settings = detector.options
        detector.interrupt()
        detectorMode = SoundMode.IDLE
        detector = Detector().apply { configure(settings) }
    }

    fun shareOptions(value: SoundOptions) = detector.configure(value)

    fun respond(msg: JSONObject, trusted: String, id: Identity, session: String, n: String,
                video: VideoSender? = null, camera: String = "idle", power: String? = null,
                noise: WhiteNoise? = null): Array<Pair<String, String>> {
        val mic = checkNotNull(input)
        val token = msg.getString("permit")
        val listen = msg.getString("listen")
        val request = if (controls) SoundRequest.read(msg.getString("sound"))
            else SoundRequest(if (listen.isEmpty()) SoundMode.IDLE else SoundMode.LIVE)
        val extra = if (controls) arrayOf(request.wire()) else emptyArray()
        val watch = if (video != null) msg.getString("watch") else ""
        val viewing = if (video != null) arrayOf(watch) else emptyArray()
        val command = if (noise == null) emptyArray() else arrayOf(msg.getString("noise"))
        Identity.verify(trusted, msg.getString("signature"), "probe", session, n, token, listen, *extra, *viewing, *command)
        val now = SystemClock.elapsedRealtime()
        val fresh = permit.isNotEmpty() && token == permit && now - issued in 0 until LEASE_MS
        val change = command.singleOrNull()?.takeIf { it.isNotEmpty() }?.let {
            require(controls && token.isNotEmpty() && token == permit)
            NoiseCommand.read(it)
        }
        if (controls) {
            require(request.mode.audio == listen.isNotEmpty())
            require(request == SoundRequest() || token == permit && permit.isNotEmpty())
        }
        if (!fresh || request.mode != current.mode || requested != listen) {
            detector.discardAudio()
            // Never reuse a block that began before the listener subscribed.
            startAt = now + if (mic is LocalMic || mic is MicTap && mic.device is LocalMic) 40L else 0L
        }
        if (fresh) {
            if (request.mode != detectorMode) detector.interrupt()
            detectorMode = request.mode
            request.apply?.let { detector.configure(it) }
        }
        current = if (fresh) request else SoundRequest()
        requested = listen
        val state = mic.health()
        if (state !in liveStates) detector.interrupt()
        val keys = if (fresh && listen.isNotEmpty() && state in liveStates) AudioKeys() else null
        val source = keys?.public.orEmpty()
        frames = keys?.derive(session, n, listen, source)
        permit = nonce()
        reported = detector.report(current, mic.level)
        val signed = if (controls) arrayOf(request.wire(), reported.wire()) else emptyArray()
        val picture = video?.grant(watch, fresh, camera, session, n)
        val videoProof = if (picture == null) emptyArray() else arrayOf(watch, picture.first, picture.second)
        val battery = if (power == null) emptyArray() else arrayOf(power)
        if (fresh && change != null) noise?.change(change)
        val status = noise?.state?.wire()
        val speaker = if (status == null) emptyArray() else arrayOf(command[0], status)
        val signature = id.sign("reply", session, n, listen, state, permit, source, *signed, *videoProof, *battery, *speaker)
        issued = SystemClock.elapsedRealtime()
        nextMeter = issued + 500
        progress = 0
        mic.forwarding = frames != null && (mode == SoundMode.LIVE || reported.playing)
        val fields = if (controls) arrayOf("sound" to reported.wire()) else emptyArray()
        val image = if (picture == null) emptyArray() else arrayOf("camera" to picture.first, "image" to picture.second)
        val supply = if (power == null) emptyArray() else arrayOf("power" to power)
        val playback = if (status == null) emptyArray() else arrayOf("noise" to status)
        return arrayOf("signature" to signature, "mic" to state, "permit" to permit, "source" to source,
            *fields, *image, *supply, *playback)
    }

    fun capture(pcm: ShortArray, at: Long): ByteArray? {
        val now = SystemClock.elapsedRealtime()
        expire(now)
        val mic = input ?: return null
        if (mic.health() !in liveStates || now - at !in 0L..150L) return null
        if (!detectorMode.events && frames == null) return null
        if (at < maxOf(issued, startAt)) return null
        val automatic = frames != null && mode == SoundMode.AUTO
        val block = if (detectorMode.events) detector.push(pcm, at, automatic) else null
        mic.forwarding = frames != null && (mode == SoundMode.LIVE || block != null)
        return try {
            if (!mic.forwarding) null else frames?.seal(block ?: pcm, at - issued)
        } finally { block?.fill(0) }
    }

    // Only transitions and requested level readings travel between the signed
    // heartbeat replies. They can never renew an audio lease or connection proof.
    fun event(id: Identity, session: String, n: String): Array<Pair<String, String>>? {
        if (!controls || n.isEmpty() || (!current.mode.events && !current.meter)) return null
        val now = SystemClock.elapsedRealtime()
        if (now - issued !in 0 until LEASE_MS) return null
        val next = report
        if (reported.event == next.event && reported.active == next.active && reported.playing == next.playing
            && (!current.meter || now < nextMeter)) return null
        reported = next
        nextMeter = now + 500
        val index = (++progress).toString()
        val value = next.wire()
        return arrayOf("nonce" to n, "index" to index, "sound" to value,
            "signature" to id.sign("sound", session, n, index, value))
    }

    fun select(value: SoundMode) {
        check(input == null && available && (!value.events || controls))
        if (value == choice.mode) return
        val next = if (value.audio) AudioKeys() else null
        silence()
        listener = next
        choice = choice.copy(mode = value)
        remoteReport = remoteReport.copy(active = false, playing = false)
        askedAt = SystemClock.elapsedRealtime()
    }

    fun toggle() = select(if (listening) SoundMode.IDLE else SoundMode.LIVE)

    fun settings(meter: Boolean, value: SoundOptions? = null) {
        check(input == null && controls)
        choice = choice.copy(meter = meter, apply = value ?: choice.apply)
    }

    fun request(id: Identity, session: String, n: String, video: VideoReceiver? = null,
                noise: String? = null): Array<Pair<String, String>> {
        requested = if (permit.isEmpty()) "" else listener?.public.orEmpty()
        sentRequest = if (permit.isEmpty()) SoundRequest() else choice
        val fields = if (controls) arrayOf("sound" to sentRequest.wire()) else emptyArray()
        val signed = if (controls) arrayOf(sentRequest.wire()) else emptyArray()
        val watch = video?.request(permit.isNotEmpty())
        val viewing = if (watch != null) arrayOf(watch) else emptyArray()
        val camera = if (watch != null) arrayOf("watch" to watch) else emptyArray()
        require(noise.isNullOrEmpty() || controls && permit.isNotEmpty())
        val speaker = if (noise == null) emptyArray() else arrayOf(noise)
        val playback = if (noise == null) emptyArray() else arrayOf("noise" to noise)
        return arrayOf("signature" to id.sign("probe", session, n, permit, requested, *signed, *viewing, *speaker),
            "permit" to permit, "listen" to requested, *fields, *camera, *playback)
    }

    private fun receiveReport(value: SoundReport) {
        if (current.mode != choice.mode) return
        if (mode == SoundMode.NOTIFY && value.active && value.event > lastAlert) {
            lastAlert = value.event
            alertCount++
        }
        if (mode == SoundMode.AUTO && value.playing != remoteReport.playing) {
            lastSound = null
            askedAt = SystemClock.elapsedRealtime()
            if (!value.playing) output.close()
        }
        remoteReport = value
    }

    fun acceptEvent(msg: JSONObject, owner: String, session: String, n: String) {
        require(controls && n.isNotEmpty() && msg.getString("nonce") == n)
        val index = msg.getString("index")
        val value = msg.getString("sound")
        require(index == (progress + 1).toString())
        Identity.verify(owner, msg.getString("signature"), "sound", session, n, index, value)
        progress++
        if (SystemClock.elapsedRealtime() - issued < LEASE_MS) receiveReport(SoundReport.read(value, current))
    }

    fun accept(msg: JSONObject, owner: String, session: String, n: String, sent: Long,
               video: VideoReceiver? = null, power: Boolean = false, noise: String? = null) {
        val next = checkedNonce(msg.getString("permit"))
        val state = msg.getString("mic")
        val source = msg.getString("source")
        require(state in micStates && (source.isEmpty() || (requested.isNotEmpty() && state in liveStates)))
        val extra = if (controls) arrayOf(sentRequest.wire(), msg.getString("sound")) else emptyArray()
        val videoProof = video?.signed(msg) ?: emptyArray()
        val battery = if (power) arrayOf(msg.getString("power")) else emptyArray()
        val speaker = if (noise == null) emptyArray() else arrayOf(noise, msg.getString("noise"))
        Identity.verify(owner, msg.getString("signature"), "reply", session, n, requested, state, next, source,
            *extra, *videoProof, *battery, *speaker)
        video?.accept(msg, session, n, sent)
        permit = next
        remote = state
        issued = sent
        progress = 0
        current = sentRequest
        if (controls) {
            val value = SoundReport.read(extra[1], current)
            if (value.options == current.apply && choice.apply == current.apply) choice = choice.copy(apply = null)
            sentRequest = sentRequest.copy(apply = null)
            if (SystemClock.elapsedRealtime() - sent < LEASE_MS) receiveReport(value)
        }
        if (requested != listener?.public.orEmpty() || source.isEmpty() || SystemClock.elapsedRealtime() - sent >= LEASE_MS) {
            silence()
        } else {
            frames = listener!!.derive(session, n, requested, source)
        }
    }

    fun play(bytes: ByteArray) {
        if (!expecting) return
        val now = SystemClock.elapsedRealtime()
        val samples = frames?.open(bytes, now - issued) ?: return
        try {
            if (output.play(samples)) {
                lastSound = now
                receivedLevel = peakDb(samples)
            }
        } finally { samples.fill(0) }
    }
}

/** Only reconnect to the same locally started monitor, across increasing channel numbers. */
internal data class MonitorBinding(val run: String, val order: Long, val session: String) {
    fun resumes(old: MonitorBinding): Boolean = run == old.run &&
        (if (session == old.session) order == old.order else order > old.order)

    companion object {
        fun read(msg: JSONObject, key: String, session: String): MonitorBinding? {
            if (!msg.has("run") && !msg.has("sequence") && !msg.has("signature")) return null
            val run = checkedNonce(msg.getString("run"))
            val order = msg.getString("sequence")
            require(order.matches(Regex("0|[1-9][0-9]{0,9}")))
            Identity.verify(key, msg.getString("signature"), "run", run, order, session)
            return MonitorBinding(run, order.toLong(), session)
        }
    }
}
