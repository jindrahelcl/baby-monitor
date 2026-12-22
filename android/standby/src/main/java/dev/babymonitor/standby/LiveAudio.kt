package dev.babymonitor.standby

import android.os.SystemClock
import org.json.JSONObject

/** All lease transitions run on Link's main thread. The capture thread only sees forwarding. */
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
    val listening get() = listener != null
    val changed get() = requested != listener?.public.orEmpty()
    val health get() = input?.health() ?: remote
    val level get() = when {
        health !in liveStates -> -96
        input != null -> input.level
        lastSound?.let { SystemClock.elapsedRealtime() - it < 300 } == true -> receivedLevel
        else -> -96
    }
    val missing get() = listening && SystemClock.elapsedRealtime() - (lastSound ?: askedAt) > 1500

    fun joined(enabled: Boolean) {
        reset()
        available = enabled
        if (!enabled) listener = null
    }

    fun reset() {
        permit = ""
        requested = ""
        remote = ""
        available = false
        silence()
    }

    private fun silence() {
        input?.forwarding = false
        frames = null
        lastSound = null
        output.close()
    }

    fun close() {
        listener = null
        reset()
        input?.close()
    }

    fun describe(): String {
        if (input != null) {
            val state = input.health()
            return if (input.forwarding && state in liveStates) "Sending live audio" else micLabel(state)
        }
        if (!available || remote.isEmpty()) return ""
        if (!listening || remote !in liveStates) return micLabel(remote)
        return when {
            missing -> "No fresh audio"
            lastSound == null -> "Waiting for audio…"
            else -> "Listening live"
        }
    }

    fun expire(now: Long) {
        if (input != null && input.forwarding && (now - issued >= LEASE_MS || input.health() !in liveStates))
            silence()
        if (lastSound?.let { now - it > 1500 } == true) output.close()
    }

    // Only the monitor issues a permit. A signed subscription with an old or
    // missing permit cannot enable transmission, even on a reused connection.
    fun respond(msg: JSONObject, trusted: String, id: Identity, session: String, n: String): Array<Pair<String, String>> {
        val mic = checkNotNull(input)
        val token = msg.getString("permit")
        val listen = msg.getString("listen")
        Identity.verify(trusted, msg.getString("signature"), "probe", session, n, token, listen)
        val state = mic.health()
        val accepted = listen.isNotEmpty() && state in liveStates && permit.isNotEmpty() &&
            token == permit && SystemClock.elapsedRealtime() - issued in 0 until LEASE_MS
        val keys = if (accepted) AudioKeys() else null
        val source = keys?.public.orEmpty()
        frames = keys?.derive(session, n, listen, source)
        permit = nonce()
        val signature = id.sign("reply", session, n, listen, state, permit, source)
        issued = SystemClock.elapsedRealtime()
        mic.forwarding = frames != null
        return arrayOf("signature" to signature, "mic" to state, "permit" to permit, "source" to source)
    }

    fun capture(pcm: ShortArray, at: Long): ByteArray? {
        val now = SystemClock.elapsedRealtime()
        expire(now)
        if (input?.forwarding != true || now - at !in 0L..150L || at < issued) return null
        return frames?.seal(pcm, at - issued)
    }

    fun toggle() {
        check(input == null && available)
        if (listening) {
            listener = null
            silence()
        } else {
            listener = AudioKeys()
            askedAt = SystemClock.elapsedRealtime()
        }
    }

    fun request(id: Identity, session: String, n: String): Array<Pair<String, String>> {
        requested = if (permit.isEmpty()) "" else listener?.public.orEmpty()
        return arrayOf("signature" to id.sign("probe", session, n, permit, requested),
            "permit" to permit, "listen" to requested)
    }

    fun accept(msg: JSONObject, owner: String, session: String, n: String, sent: Long) {
        val next = checkedNonce(msg.getString("permit"))
        val state = msg.getString("mic")
        val source = msg.getString("source")
        require(state in micStates && (source.isEmpty() || (requested.isNotEmpty() && state in liveStates)))
        Identity.verify(owner, msg.getString("signature"), "reply", session, n, requested, state, next, source)
        permit = next
        remote = state
        issued = sent
        if (changed || source.isEmpty() || SystemClock.elapsedRealtime() - sent >= LEASE_MS) {
            silence()
        } else {
            frames = listener!!.derive(session, n, requested, source)
        }
    }

    fun play(bytes: ByteArray) {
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
