package dev.babymonitor.check

import kotlin.math.abs
import kotlin.math.log10

/** Only counters and timings survive a read. Times are elapsed milliseconds since screen-off. */
internal class MonitorStats(private val threshold: Int) {
    var lastRead = 0L
        private set
    var samples = 0L
        private set
    var longestGap = 0L
        private set
    var peakDb = -96
        private set
    var soundAt: Long? = null
        private set
    var silenced = false
        private set
    var checkedPolicy = false
        private set
    var frames = 0
    var cameraClosed = false
    var cameraError: String? = null
    var keyguardSeen = false

    fun audio(ms: Long, count: Int, levelDb: Int, muted: Boolean?) {
        if (count <= 0 || ms < lastRead) return
        longestGap = maxOf(longestGap, ms - lastRead)
        lastRead = ms
        samples += count
        if (muted != null) checkedPolicy = true
        if (muted == true) silenced = true
        if (ms in 6000L..14000L) {
            peakDb = maxOf(peakDb, levelDb)
            if (levelDb >= threshold && soundAt == null) soundAt = ms
        }
    }

    fun gap(end: Long) = maxOf(longestGap, end - lastRead)
    fun audioOK(end: Long) = !silenced && soundAt != null && gap(end) <= 1000 &&
        samples >= end * SAMPLE_RATE * 9 / 10000
    fun videoOK() = cameraError == null && frames >= 3 && cameraClosed

    companion object {
        const val SAMPLE_RATE = 16000
        fun level(samples: ShortArray, size: Int): Int {
            var peak = 0
            for (i in 0 until size) peak = maxOf(peak, abs(samples[i].toInt()))
            return if (peak == 0) -96 else (20 * log10(peak / 32768.0)).toInt()
        }
    }
}
