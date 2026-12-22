package dev.babymonitor.standby

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.SystemClock
import java.util.Locale

internal const val POWER = "battery1"

internal data class MonitorPower(val percent: Int, val plugged: Boolean) {
    init { require(percent in 0..100) }
    val low get() = !plugged && percent <= 20
    val label get() = "Monitor battery $percent% · " + when {
        plugged -> "Plugged in"
        low -> "Low battery"
        else -> "Unplugged"
    }

    fun wire() = "$percent," + if (plugged) "1" else "0"

    companion object {
        fun read(value: String): MonitorPower? {
            if (value == "unknown") return null
            val result = MonitorPower(value.substringBefore(',').toInt(), value.endsWith(",1"))
            require(result.wire() == value)
            return result
        }
    }
}

// Read the sticky battery snapshot only for a paired receiver requesting updates.
// The two receivers share a sample. No permanent broadcast receiver or history.
internal class BatteryReader(private val context: Context) {
    private var next = 0L
    private var cached = "unknown"
    fun snapshot(): String {
        val now = SystemClock.elapsedRealtime()
        if (now < next) return cached
        next = now + 1500
        cached = try {
            val info = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val scale = info?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            val level = info?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val source = info?.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1) ?: -1
            if (scale <= 0 || level !in 0..scale || source < 0) "unknown"
            else MonitorPower((100L * level / scale).toInt(), source != 0).wire()
        } catch (_: RuntimeException) { "unknown" }
        return cached
    }
}

/** Receiver-local totals. No timestamps, keys, sensor samples or event log go to disk. */
internal class SessionReport {
    private var first: Long? = null
    private var latest: Long? = null
    private var gapOpen = false
    private var issue: Long? = null
    private var armedAt: Long? = null
    private var attempted = false
    private var previousPower: MonitorPower? = null
    private var pendingPower = false
    private var pendingRecovery = false
    private var lastSettings = ""
    var checks = 0
        private set
    var gaps = 0
        private set
    var longest = 0L
        private set
    var alarms = 0
        private set
    var recovered = 0
        private set
    var worstRecovery = 0L
        private set
    var missed = 0
        private set
    var outputErrors = 0
        private set
    var unplugged = 0
        private set
    var settingsChanges = 0
        private set
    var lastRecovery = 0L
        private set
    val started get() = first != null

    fun settings(value: String) {
        if (value != lastSettings && lastSettings.isNotEmpty()) settingsChanges++
        lastSettings = value
    }

    fun power(value: MonitorPower?, watch: LossWatch) {
        if (value == null) return
        val removed = previousPower?.plugged == true && !value.plugged
        if (removed) unplugged++
        if (watch.armed && (removed || value.low && previousPower?.low != true)) pendingPower = true
        previousPower = value
    }

    // Runs through reconnects even when there is no transport. Only accepted,
    // fresh, signed replies can advance proof or close an ongoing reply gap.
    fun observe(now: Long, proof: Long?, watch: LossWatch) {
        val last = latest
        if (last != null) {
            val gap = (proof ?: now).coerceAtLeast(last) - last
            val elapsed = if (proof == last) now - last else gap
            longest = maxOf(longest, elapsed)
            if (elapsed >= 5000 && !gapOpen) {
                gaps++
                gapOpen = true
            }
        }
        if (proof != null && (last == null || proof > last)) {
            if (last != null && watch.armed && armedAt != null && issue == null &&
                proof - maxOf(last, checkNotNull(armedAt)) >= watch.options.delay * 1000L &&
                watch.failure == null) missed++
            if (first == null) first = proof
            latest = proof
            checks++
            gapOpen = false
        }
        if (!watch.armed) {
            issue = null
            armedAt = null
            pendingPower = false
            pendingRecovery = false
            return
        }
        if (armedAt == null) {
            armedAt = now
            pendingPower = previousPower?.low == true
        }
        if (watch.failure != null) {
            if (issue == null) {
                issue = watch.failedSince ?: now
                attempted = false
            }
            return
        }
        val start = issue ?: return
        lastRecovery = now - start
        worstRecovery = maxOf(worstRecovery, lastRecovery)
        recovered++
        if (lastRecovery >= watch.options.delay * 1000L && !attempted) missed++
        pendingRecovery = attempted
        issue = null
    }

    fun pulse(problem: String, loss: Boolean) {
        if (loss && !attempted) {
            alarms++
            attempted = true
        }
        if (problem.isNotEmpty()) outputErrors++
    }

    fun takePower(): Boolean = pendingPower.also { pendingPower = false }
    fun takeRecovery(): Boolean = pendingRecovery.also { pendingRecovery = false }

    fun summary(now: Long, retries: Int, screenOff: Int, soundAlerts: Int): String {
        fun span(ms: Long) = String.format(Locale.ROOT, "%.1f s", ms / 1000.0)
        val seconds = (now - (first ?: now)).coerceAtLeast(0L) / 1000
        val duration = String.format(Locale.ROOT, "%d h %02d min %02d s", seconds / 3600, seconds / 60 % 60, seconds % 60)
        return listOf(
            "$duration · $checks verified replies",
            "$screenOff with screen off · $retries retries",
            "Reply gaps ≥5 s · $gaps · Longest " + span(longest),
            "Loss alarms attempted · $alarms",
            "Recoveries while armed · $recovered",
            "Last " + span(lastRecovery) + " · Longest " + span(worstRecovery),
            "Overdue without an alarm attempt · $missed",
            "Sound alerts detected · $soundAlerts",
            "Output errors · $outputErrors",
            "Monitor unplugged · $unplugged times",
            "Alarm setting changes · $settingsChanges",
            "An attempt does not confirm that an alert was audible."
        ).joinToString("\n")
    }
}
