package dev.babymonitor.standby

import org.junit.Assert.*
import org.junit.Test

class LossWatchTest {
    private val watch = LossWatch()
    private fun sample(now: Long, proof: Long? = 0, mic: String? = "ok",
                       listening: Boolean = false, delivered: Long? = null) =
        watch.observe(now, proof, mic, listening, delivered)

    @Test fun warningAndAlarmDeadlinesSurviveSocketLossAndRepeatedRetries() {
        sample(30000, null)
        assertFalse(watch.ringing)
        watch.arm(0, true)
        sample(4999)
        assertNull(watch.failure)
        sample(5000)
        assertEquals(Failure.CONNECTION, watch.failure)
        sample(8000, null)
        sample(12000, null)
        sample(14999, null)
        assertFalse(watch.ringing)
        sample(15000, null)
        assertTrue(watch.ringing)
        sample(17000, 17000, "muted")
        assertTrue(watch.ringing)
        watch.acknowledge()
        sample(28000, null)
        assertTrue(watch.acknowledged)
        assertFalse(watch.ringing)
        sample(29000, 29000, "stalled")
        assertTrue(watch.acknowledged)
        sample(30000, 30000)
        assertFalse(watch.acknowledged)
        assertTrue(watch.recovered)
        sample(45000, null)
        assertTrue(watch.ringing)
    }

    @Test fun microphoneAndMissingPlaybackCanFailWithFreshHeartbeats() {
        watch.arm(0, true)
        sample(2000, 2000, "muted")
        assertEquals(Failure.MICROPHONE, watch.failure)
        for (now in 3000L..17000L step 1000L) sample(now, now, "muted")
        assertTrue(watch.ringing)
        sample(18000, 18000, "ok", true)
        assertTrue(watch.ringing)
        sample(18100, 18000, "ok", true, 18100)
        assertFalse(watch.ringing)
        sample(19600, 19000, "ok", true, 18100)
        assertEquals(Failure.AUDIO, watch.failure)
        sample(33100, 33000, "ok", true, 18100)
        assertTrue(watch.ringing)
        sample(34000, 34000, "ok", false)
        assertFalse(watch.ringing)
        sample(35000, 35000, null)
        assertEquals(Failure.MICROPHONE, watch.failure)
    }

    @Test fun timingAndTestAreLocalToThisSession() {
        assertThrows(IllegalArgumentException::class.java) { AlarmOptions(10, false, false) }
        watch.configure(AlarmOptions(30, sound = false))
        watch.test(0)
        sample(4999)
        assertFalse(watch.ringing)
        sample(5000)
        assertTrue(watch.testRinging)
        sample(11000)
        assertFalse(watch.testing)
        assertFalse(watch.armed)
        watch.arm(11000, false)
        watch.test(11000)
        assertFalse(watch.testing)
        sample(11000, 11000, null)
        assertNull(watch.failure)
        sample(26000, null)
        assertFalse(watch.ringing)
        sample(41000, null)
        assertTrue(watch.ringing)
        watch.reset()
        sample(90000, null)
        assertFalse(watch.ringing)
    }
}
