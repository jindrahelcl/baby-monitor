package dev.babymonitor.standby

internal data class AlarmOptions(val delay: Int = 15, val sound: Boolean = true, val vibrate: Boolean = true,
                                 val power: Boolean = true, val recovery: Boolean = false) {
    init {
        require(delay in listOf(10, 15, 30, 60))
        require(sound || vibrate)
    }
}

internal enum class Failure(val label: String) {
    CONNECTION("The monitor stopped replying"),
    MICROPHONE("Microphone unavailable"),
    AUDIO("Audio stopped arriving"),
    UNCONFIRMED("Monitoring ended unexpectedly")
}

/** One subscriber's alarm. Times are local, monotonic milliseconds.
 * The failure deadline survives reconnects and changes of failure type. */
internal class LossWatch {
    var options = AlarmOptions()
        private set
    var armed = false
        private set
    var failure: Failure? = null
        private set
    var acknowledged = false
        private set
    var ringing = false
        private set
    var recovered = false
        private set
    private var expectsMic = false
    private var lastReply = 0L
    private var lastAudio: Long? = null
    var failedSince: Long? = null
        private set
    private var testAt: Long? = null
    val testing get() = testAt != null
    val testRinging get() = testing && ringing

    fun configure(value: AlarmOptions) {
        // Editing a healthy session must not reset its last verified reply.
        if (failure == null && !testing) options = value
    }

    fun arm(proof: Long, microphone: Boolean) {
        reset()
        armed = true
        expectsMic = microphone
        lastReply = proof
    }

    fun test(now: Long) {
        if (!armed && !testing) testAt = now + 5000
    }

    fun acknowledge() {
        if (testing) return reset()
        if (!ringing) return
        ringing = false
        acknowledged = true
    }

    fun reset() {
        testAt = null
        armed = false
        recovered = false
        lastAudio = null
        clearFailure()
    }

    private fun clearFailure() {
        failure = null
        failedSince = null
        acknowledged = false
        ringing = false
    }

    // Only a verified reply for the original run can supply a non-null proof.
    // Playback timestamps come from packets accepted by the audio output.
    fun observe(now: Long, proof: Long?, mic: String?, listening: Boolean, delivered: Long?,
                terminal: Boolean = false) {
        testAt?.let {
            if (now >= it + 6000) reset() else ringing = now >= it
            return
        }
        if (!armed) return
        if (proof != null) lastReply = proof
        if (!listening) lastAudio = null
        else if (delivered != null) lastAudio = delivered
        else if (lastAudio == null) lastAudio = now

        val problem = when {
            terminal -> Failure.UNCONFIRMED
            proof == null || now - lastReply >= 5000 -> Failure.CONNECTION
            expectsMic && mic !in liveStates -> Failure.MICROPHONE
            listening && (delivered == null || now - delivered >= 1500) -> Failure.AUDIO
            else -> null
        }
        if (problem == null) {
            if (failure != null) recovered = true
            clearFailure()
            return
        }

        val start = when (problem) {
            Failure.CONNECTION, Failure.UNCONFIRMED -> lastReply
            Failure.MICROPHONE -> now
            Failure.AUDIO -> lastAudio ?: now
        }
        if (failedSince == null) failedSince = start
        val elapsed = now - checkNotNull(failedSince)
        // Allow initial playout to fill. Never clear a prior warning until
        // actual audio arrives when listening is selected.
        if (failure == null && problem == Failure.AUDIO && elapsed < 1500) return
        recovered = false
        failure = problem
        ringing = !acknowledged && elapsed >= options.delay * 1000L
    }

    fun summary(): String = when {
        testRinging -> "Test alarm"
        testing -> "Test scheduled · Lock the phone now"
        !armed -> "Connection alarm off"
        ringing -> "Alarm · " + failure!!.label
        acknowledged -> failure!!.label + " · Silenced until recovery"
        failure != null -> failure!!.label + " · Alarm on"
        recovered -> "Connection restored · Alarm on"
        else -> "Connection alarm on · " + options.delay + " s"
    }
}
