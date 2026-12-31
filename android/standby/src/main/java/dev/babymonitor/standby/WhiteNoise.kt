package dev.babymonitor.standby

import android.os.Handler
import android.os.Looper
import android.os.SystemClock

internal const val NOISE = "white1"
internal val noiseTimers = listOf(15, 30, 60, 0)

// The revision belongs to a single locally started run. Zero volume is
// reserved for Stop. An empty field on a heartbeat is a read, never a play.
internal data class NoiseCommand(val revision: Long, val volume: Int, val minutes: Int) {
    init {
        require(revision in 0..999999999L && minutes in noiseTimers)
        require(volume in 1..100 || volume == 0 && minutes == 0)
    }
    fun wire() = "$revision,$volume,$minutes"

    companion object {
        fun read(value: String): NoiseCommand {
            val p = value.split(',')
            require(p.size == 3)
            return NoiseCommand(p[0].toLong(), p[1].toInt(), p[2].toInt()).also { require(it.wire() == value) }
        }
    }
}

internal data class NoiseState(val mode: String = "off", val revision: Long = 0, val volume: Int = 20,
                              val minutes: Int = 30, val left: Int = 0) {
    val playing get() = mode == "on"
    val label get() = when (mode) {
        "on" -> if (minutes == 0) "$volume% · Until stopped" else "$volume% · $left min left"
        "muted" -> "Phone muted"
        "error" -> "Playback stopped"
        else -> "Off"
    }
    fun wire() = "$mode,$revision,$volume,$minutes,$left"

    companion object {
        fun read(value: String): NoiseState {
            val p = value.split(',')
            require(p.size == 5 && p[0] in setOf("on", "off", "muted", "error"))
            val s = NoiseState(p[0], p[1].toLong(), p[2].toInt(), p[3].toInt(), p[4].toInt())
            require(s.wire() == value && s.revision in 0..999999999L && s.volume in 1..100 && s.minutes in noiseTimers)
            require(if (s.playing && s.minutes > 0) s.left in 1..s.minutes else s.left == 0)
            return s
        }
    }
}

internal interface NoiseOutput {
    fun start(volume: Int, interrupted: () -> Unit)
    fun volume(value: Int)
    fun problem(): String?
    fun stop()
}

/** One speaker and one clock per monitor, independent of all listener connections. */
internal class WhiteNoise(private val output: NoiseOutput, private val changed: () -> Unit) {
    private val handler = Handler(Looper.getMainLooper())
    private var end = 0L
    private var closed = false
    var state = NoiseState()
        private set

    private fun stop(mode: String) {
        handler.removeCallbacksAndMessages(null)
        output.stop()
        end = 0L
        state = state.copy(mode = mode, revision = state.revision + 1, left = 0)
        changed()
    }

    private fun tick() {
        if (!state.playing || closed) return
        val now = SystemClock.elapsedRealtime()
        if (end != 0L && now >= end) return stop("off")
        output.problem()?.let { return stop(it) }
        val left = if (end == 0L) 0 else ((end - now + 59999) / 60000).toInt()
        if (left != state.left) {
            state = state.copy(left = left)
            changed()
        }
        handler.postDelayed(::tick, if (end == 0L) 1000L else minOf(1000L, end - now))
    }

    fun change(command: NoiseCommand) {
        if (closed) return
        val now = SystemClock.elapsedRealtime()
        if (end != 0L && now >= end) return stop("off")
        if (command.revision != state.revision) return
        if (command.volume == 0) return stop("off")
        try {
            if (state.playing) output.volume(command.volume)
            else output.start(command.volume) { if (state.playing && !closed) stop("error") }
        } catch (_: RuntimeException) {
            return stop(output.problem() ?: "error")
        }
        // Adjusting only volume must not extend a nap timer.
        if (!state.playing || command.minutes != state.minutes)
            end = if (command.minutes == 0) 0L else now + command.minutes * 60000L
        state = NoiseState("on", state.revision + 1, command.volume, command.minutes,
            if (end == 0L) 0 else ((end - now + 59999) / 60000).toInt())
        handler.removeCallbacksAndMessages(null)
        tick()
        if (state.playing) changed()
    }

    fun close() {
        closed = true
        handler.removeCallbacksAndMessages(null)
        output.stop()
        state = NoiseState()
    }
}
