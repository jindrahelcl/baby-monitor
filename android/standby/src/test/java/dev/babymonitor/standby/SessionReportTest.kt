package dev.babymonitor.standby

import org.junit.Assert.*
import org.junit.Test

class SessionReportTest {
    private val watch = LossWatch()
    private val report = SessionReport()

    private fun sample(now: Long, proof: Long?, mic: String = "ok", playing: Boolean = false, delivered: Long? = null) {
        watch.observe(now, proof, mic, playing, delivered)
        report.observe(now, proof, watch)
    }

    @Test fun twelveHoursOfNetworkCallAndPlaybackInterruptions() {
        var proof = 0L
        var sound = 0L
        val alarms = mutableListOf<Long>()
        var ringing = false
        watch.arm(0, true)
        for (now in 0L until 12 * 3600000L step 500L) {
            val phase = now % 3600000L
            val down = phase in 600000L until 628000L
            val muted = phase in 1200000L until 1221000L
            val silent = phase in 1800000L until 1825000L
            val switching = phase in 2400000L until 2406000L
            val playing = phase < 3000000L
            if (!down && !switching && now % 2000L == 0L) proof = now
            if (playing && !down && !muted && !silent && !switching) sound = now
            sample(now, if (down || switching) null else proof, if (muted) "muted" else "ok",
                playing, if (playing) sound else null)
            if (watch.ringing && !ringing) {
                alarms.add(phase)
                report.pulse(if (muted) "Audio focus unavailable" else "", true)
                if (down) watch.acknowledge()
            }
            ringing = watch.ringing
            if (!down && !switching && !muted && !silent) assertNull(watch.failure)
        }
        assertEquals(List(12) { listOf(613000L, 1215000L, 1814500L) }.flatten(), alarms)
        assertEquals(36, report.alarms)
        assertEquals(48, report.recovered)
        assertEquals(12, report.outputErrors)
        assertEquals(24, report.gaps)
        assertEquals(30000L, report.longest)
        assertEquals(30000L, report.worstRecovery)
        assertEquals(0, report.missed)
    }

    @Test fun aLongPauseWithoutAnAlarmIsVisibleEvenIfTheNextReplyIsHealthy() {
        watch.arm(0, true)
        sample(0, 0)
        sample(21000, 21000)
        assertEquals(1, report.missed)
        assertEquals(1, report.gaps)
        sample(23500, 21000)
        sample(27000, 21000)
        sample(31000, null)
        sample(40000, 40000)
        assertEquals(2, report.gaps)
        assertEquals(2, report.missed)
        assertEquals(19000L, report.lastRecovery)
        assertEquals(0, report.alarms)
        watch.reset()
        sample(40500, 40000)
        sample(90000, 90000)
        assertEquals(2, report.missed)
    }

    @Test fun powerChangesAreOptionalDeduplicatedAndIndependentOfLoss() {
        assertNull(MonitorPower.read("unknown"))
        for (value in listOf("101,1", "-1,0", "00,1", "99,2", "80", "1,0,1"))
            assertThrows(IllegalArgumentException::class.java) { MonitorPower.read(value) }
        report.power(MonitorPower.read("60,1"), watch)
        watch.arm(0, true)
        sample(0, 0)
        report.power(MonitorPower.read("60,0"), watch)
        assertTrue(report.takePower())
        report.power(null, watch)
        report.power(MonitorPower.read("58,0"), watch)
        assertFalse(report.takePower())
        report.power(MonitorPower.read("20,0"), watch)
        assertTrue(report.takePower())
        report.power(MonitorPower.read("18,0"), watch)
        assertFalse(report.takePower())
        report.power(MonitorPower.read("19,1"), watch)
        report.power(MonitorPower.read("20,0"), watch)
        assertTrue(report.takePower())
        assertFalse(report.takePower())
        assertEquals(2, report.unplugged)
        assertFalse(watch.ringing)
        sample(16000, null)
        report.pulse("", true)
        report.pulse("", true)
        watch.acknowledge()
        sample(17000, null)
        sample(18000, 18000, "muted")
        assertFalse(report.takeRecovery())
        sample(19500, 19500)
        assertTrue(report.takeRecovery())
        assertFalse(report.takeRecovery())
        assertEquals(1, report.alarms)
        assertEquals(19500L, report.lastRecovery)
    }
}
