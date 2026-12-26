package dev.babymonitor.standby

import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/** Only a locally camera-enabled run can own this pump. All state is main-thread confined. */
internal class VideoPump(
    private val camera: VideoInput,
    private val senders: List<VideoSender>,
    private val queued: (Int) -> Long,
    private val transmit: (Int, ByteArray) -> Boolean,
    private val change: () -> Unit,
    private val separateQueues: () -> Boolean = { false }
) {
    private val main = Handler(Looper.getMainLooper())
    private var running = false
    private var failed = false
    private var lower = false
    private var draining = false
    private var cursor = 0
    private var generation = 0L
    private var last = 0L
    private val deadline = Runnable { sync() }
    private val pump = Runnable { drain() }
    val state get() = when {
        failed -> "error"
        running && last > 0L && SystemClock.elapsedRealtime() - last < 2500 -> "ok"
        else -> "starting"
    }
    val status get() = when {
        failed -> "Camera unavailable"
        !running -> "Camera off · Available on request"
        state != "ok" -> "Waiting for camera…"
        lower -> "Sending video · Reduced quality"
        else -> "Sending video"
    }

    private fun stop() {
        generation++
        main.removeCallbacksAndMessages(null)
        last = 0
        draining = false
        if (running) {
            running = false
            camera.stop()
        }
        lower = false
    }

    fun reset() {
        senders.forEach { it.reset() }
        stop()
        failed = false
    }

    fun congested(slot: Int) {
        senders[slot].lowUntil = SystemClock.elapsedRealtime() + 12000
        adjust()
    }

    private fun adjust() {
        if (!running) return
        val now = SystemClock.elapsedRealtime()
        val low = senders.any { it.active && now < it.lowUntil }
        if (low != lower) {
            lower = low
            camera.quality(low)
        }
    }

    fun sync() {
        val now = SystemClock.elapsedRealtime()
        main.removeCallbacks(deadline)
        senders.filter { it.until <= now }.forEach { it.reset() }
        val end = senders.map { it.until }.filter { it > now }.minOrNull()
        if (end == null) {
            stop()
            return
        }
        main.postDelayed(deadline, end - now)
        if (running || failed) return adjust()
        val token = ++generation
        running = true
        fun error() {
            if (token != generation) return
            failed = true
            stop()
            senders.forEach { it.reset() }
            change()
        }
        try {
            camera.start({ bytes, at ->
                try {
                    if (token == generation && running) frame(bytes, at)
                } catch (_: Exception) { error() } finally { bytes.fill(0) }
            }, ::error)
            adjust()
        } catch (_: RuntimeException) { error() }
    }

    // Allow a deliberate new Watch after an error, never restart an
    // unrequested camera from a network callback.
    fun noWatchers() {
        if (!running) failed = false
    }

    private fun frame(bytes: ByteArray, at: Long) {
        val now = SystemClock.elapsedRealtime()
        if (!senders.any { it.active }) return sync()
        val wasStarting = state != "ok"
        last = now
        for (sender in senders) sender.offer(bytes, at, now)
        adjust()
        if (!draining) drain()
        if (wasStarting) change()
    }

    private fun drain() {
        draining = false
        if (!running) return
        val now = SystemClock.elapsedRealtime()
        // Round-robin at most one small fragment per turn. Leave the socket
        // clear for audio and control packets, shedding old pictures first.
        for (i in senders.indices) {
            val slot = (cursor + i) % senders.size
            val sender = senders[slot]
            val part = sender.pending ?: continue
            if (!sender.active || now - part.at > 400) {
                sender.pending = null
                if (sender.active) congested(slot)
                continue
            }
            if (queued(slot) == 0L) {
                // Only a successful write consumes a turn. A socket busy
                // every other tick must not starve one subscriber.
                if (!transmit(slot, part.pop())) return
                cursor = (slot + 1) % senders.size
                if (part.done) sender.pending = null
                break
            }
            if (now - part.at > 100) congested(slot)
            if (!separateQueues()) break
        }
        if (senders.any { it.pending != null }) {
            draining = true
            main.postDelayed(pump, 10)
        }
    }
}
