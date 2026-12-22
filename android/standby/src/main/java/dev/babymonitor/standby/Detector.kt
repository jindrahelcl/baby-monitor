package dev.babymonitor.standby

/** Session-only preferences. Levels are digital peaks in dBFS. */
internal data class SoundOptions(val threshold: Int = -35, val minimum: Int = 400, val quiet: Int = 10) {
    init {
        require(threshold in -60..-5 && minimum in durations && quiet in tails)
    }

    fun wire() = "$threshold,$minimum,$quiet"
    fun label() = "$threshold dBFS · ${minimum / 1000.0} s trigger · $quiet s quiet"

    companion object {
        val durations = listOf(200, 400, 800, 1200, 2000)
        val tails = listOf(2, 5, 10, 20, 30, 60)
        fun read(fields: List<String>) = SoundOptions(fields[0].toInt(), fields[1].toInt(), fields[2].toInt())
    }
}

internal const val SOUND = "gate1"
internal enum class SoundMode(val audio: Boolean, val events: Boolean) {
    IDLE(false, false), LIVE(true, false), NOTIFY(false, true), AUTO(true, true)
}

private fun bit(flag: Boolean) = if (flag) 1 else 0

internal data class SoundRequest(val mode: SoundMode = SoundMode.IDLE, val meter: Boolean = false,
                                val apply: SoundOptions? = null) {
    fun wire() = mode.name.lowercase() + "," + bit(meter) + (apply?.let { "," + it.wire() } ?: "")

    companion object {
        fun read(value: String): SoundRequest {
            val p = value.split(',')
            require(p.size == 2 || p.size == 5)
            val request = SoundRequest(SoundMode.valueOf(p[0].uppercase()), p[1] == "1",
                if (p.size == 5) SoundOptions.read(p.drop(2)) else null)
            require(request.wire() == value)
            return request
        }
    }
}

internal data class SoundReport(val options: SoundOptions = SoundOptions(), val event: Int = 0,
                               val active: Boolean = false, val playing: Boolean = false, val level: Int = -96) {
    fun wire() = options.wire() + ",$event,${bit(active)},${bit(playing)},$level"

    companion object {
        fun read(value: String, request: SoundRequest): SoundReport {
            val p = value.split(',')
            require(p.size == 7)
            val report = SoundReport(SoundOptions.read(p), p[3].toInt(), p[4] == "1", p[5] == "1", p[6].toInt())
            require(report.wire() == value && report.event in 0..999999999 && report.level in -96..0)
            require(!report.active || report.event > 0)
            require(!report.playing || request.mode == SoundMode.AUTO && report.event > 0)
            require(request.mode.events || report.event == 0)
            require(request.meter || report.level == -96)
            return report
        }
    }
}

/**
 * Each input block is 40 ms. A confirmed event starts a single read cursor
 * in the previous five seconds. Sending one block per capture keeps the
 * transport paced and prevents replay of overlaps on a second trigger.
 */
internal class Detector {
    var options = SoundOptions()
        private set
    var event = 0
        private set
    var active = false
        private set
    var playing = false
        private set
    private var loud = 0
    private var quiet = 0
    private var previous: Long? = null
    private var remaining = 0
    private class Block(val pcm: ShortArray, val at: Long)
    private val history = java.util.ArrayDeque<Block>()
    val buffered get() = history.size

    fun configure(value: SoundOptions) {
        if (value == options) return
        options = value
        loud = 0
        quiet = 0
    }

    fun discardAudio() {
        while (history.isNotEmpty()) history.removeFirst().pcm.fill(0)
        playing = false
        remaining = 0
    }

    fun interrupt() {
        discardAudio()
        active = false
        previous = null
        loud = 0
        quiet = 0
    }

    fun report(request: SoundRequest, level: Int): SoundReport = SoundReport(options,
        if (request.mode.events) event else 0, request.mode.events && active,
        request.mode == SoundMode.AUTO && playing, if (request.meter) level else -96)

    // The caller clears the returned copy after sending it. Never retain
    // audio unless a paired subscriber explicitly chose automatic playback.
    fun push(pcm: ShortArray, at: Long, automatic: Boolean): ShortArray? {
        require(pcm.size == FRAME_SAMPLES)
        previous?.let { if (at - it !in 0L..160L) interrupt() }
        previous = at
        if (peakDb(pcm) >= options.threshold) {
            quiet = 0
            if (!active && ++loud * 40 >= options.minimum) {
                event++
                active = true
            }
        } else {
            loud = 0
            if (active && ++quiet * 40 >= options.quiet * 1000) active = false
        }
        if (!automatic) {
            discardAudio()
            return null
        }
        // A dropped input block must not stretch the five-second window.
        while (history.isNotEmpty() && at - history.first.at > 5000) {
            history.removeFirst().pcm.fill(0)
            if (remaining > 0) remaining--
        }
        // Start immediately with whatever history is available after arming.
        if (active) remaining = history.size + 1
        playing = remaining > 0
        history.addLast(Block(pcm.copyOf(), at))
        if (playing) {
            remaining--
            return history.removeFirst().pcm
        }
        if (history.size > 125) history.removeFirst().pcm.fill(0)
        return null
    }
}
