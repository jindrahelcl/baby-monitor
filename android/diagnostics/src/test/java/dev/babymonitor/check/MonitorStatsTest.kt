package dev.babymonitor.check

import org.junit.Assert.*
import org.junit.Test

class MonitorStatsTest {
    private fun runTest(clap: Int = 10000, mute: Boolean? = null, skip: IntRange = IntRange.EMPTY) =
        MonitorStats(-30).apply {
            for (t in 50..30000 step 50) if (t !in skip)
                audio(t.toLong(), 800, if (t == clap) -30 else -70, mute)
        }

    @Test fun requiresEventInWindowEvenIfPolicyIsUnknown() {
        assertTrue(runTest().audioOK(30000))
        assertFalse(runTest(2000).audioOK(30000))
        assertFalse(runTest(15000).audioOK(30000))
        assertFalse(runTest(-1).audioOK(30000))
    }

    @Test fun detectsStallsAtBeginningMiddleAndEnd() {
        for (missing in listOf(0..1500, 17000..18100, 28000..30000))
            assertFalse(runTest(skip = missing).audioOK(30000))
    }

    @Test fun silencingIsSticky() {
        val stats = runTest(mute = true)
        stats.audio(30050, 800, -20, false)
        assertFalse(stats.audioOK(30050))
    }

    @Test fun shortReadsCannotPassAsContinuousAudio() {
        val stats = MonitorStats(-30)
        for (t in 50..30000 step 50) stats.audio(t.toLong(), 1, -28, false)
        assertFalse(stats.audioOK(30000))
    }

    @Test fun requiresFramesAndCameraRelease() {
        val stats = MonitorStats(-25)
        assertFalse(stats.videoOK())
        stats.frames = 4
        assertFalse(stats.videoOK())
        stats.cameraClosed = true
        assertTrue(stats.videoOK())
        stats.cameraError = "Disconnected"
        assertFalse(stats.videoOK())
    }

    @Test fun levelHandlesMinimumSampleAndIgnoresStaleBufferTail() {
        val pcm = shortArrayOf(0, 16384, Short.MIN_VALUE)
        assertEquals(-96, MonitorStats.level(pcm, 1))
        assertEquals(-6, MonitorStats.level(pcm, 2))
        assertEquals(0, MonitorStats.level(pcm, 3))
    }
}
