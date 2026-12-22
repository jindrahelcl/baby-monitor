package dev.babymonitor.standby

import org.junit.Assert.*
import org.junit.Test

class DetectorTest {
    private val gate = Detector()
    private var time = 0L
    private fun feed(sample: Int = 0, auto: Boolean = true, count: Int = 1): List<Int> {
        val played = mutableListOf<Int>()
        repeat(count) {
            val result = gate.push(ShortArray(640) { sample.toShort() }, time, auto)
            if (result != null) played.add(result.first().toInt())
            time += 40
        }
        return played
    }

    @Test fun oneClickAndInterruptedNoiseStayQuiet() {
        assertTrue(feed(20000, count = 9).isEmpty())
        feed()
        assertTrue(feed(20000, count = 9).isEmpty())
        time += 300
        assertTrue(feed(20000).isEmpty())
        assertFalse(gate.active)
        assertEquals(0, gate.event)
        assertEquals(1, gate.buffered)
    }

    @Test fun thresholdMinimumAndQuietTimeoutApplyWithoutAnAudioStream() {
        gate.configure(SoundOptions(-20, 200, 2))
        assertTrue(feed(1000, false, 50).isEmpty())
        assertEquals(0, gate.event)
        feed(10000, false, 4)
        assertFalse(gate.active)
        feed(10000, false)
        assertTrue(gate.active)
        feed(0, false, 49)
        assertTrue(gate.active)
        feed(10000, false)
        feed(0, false, 50)
        assertFalse(gate.active)
        assertEquals(1, gate.event)
        feed(10000, false, 5)
        assertEquals(2, gate.event)
        assertEquals(0, gate.buffered)
        assertFalse(gate.playing)
    }

    @Test fun preRollIsFiveSecondsPacedAndOverlappingSoundsNeverReplayASample() {
        gate.configure(SoundOptions(-20, 200, 2))
        val heard = mutableListOf<Int>()
        val triggered = listOf(150..154, 220..224)
        for (index in 0..425) {
            val loud = triggered.any { index in it }
            val block = feed(index + if (loud) 10000 else 0)
            if (index < 154) assertTrue(block.isEmpty())
            heard.addAll(block.map { it % 10000 })
            assertTrue(gate.buffered <= 125)
        }
        assertEquals(2, gate.event)
        assertEquals((29..273).toList(), heard)
        assertFalse(gate.playing)
    }

    @Test fun missedBlocksCannotStretchTheFiveSecondHistory() {
        gate.configure(SoundOptions(-20, 200, 2))
        // Simulate losing every other audio block for eight seconds.
        repeat(100) {
            feed(it)
            time += 40
        }
        // At t = 8160 ms the first eligible block was captured at 3200 ms.
        assertEquals(listOf(40), feed(9000, count = 5))
    }

    @Test fun coldStartAndLeavingAutoCannotExposeEarlierAudio() {
        gate.configure(SoundOptions(-20, 200, 2))
        feed(99, false, 150)
        assertEquals(0, gate.buffered)
        feed(11, true, 3)
        assertEquals(listOf(11), feed(10000, true, 5))
        gate.interrupt()
        assertEquals(0, gate.buffered)
        assertFalse(gate.playing)
        feed(22, true, 2)
        assertEquals(listOf(22), feed(14000, true, 5))
        feed(33, false)
        assertEquals(0, gate.buffered)
    }

    @Test fun settingsAndStatusUseCanonicalBoundedFields() {
        val request = SoundRequest(SoundMode.AUTO, true, SoundOptions(-42, 800, 5))
        assertEquals(request, SoundRequest.read("auto,1,-42,800,5"))
        val report = SoundReport(request.apply!!, 4, true, true, -7)
        assertEquals(report, SoundReport.read("-42,800,5,4,1,1,-7", request))
        assertThrows(IllegalArgumentException::class.java) {
            SoundReport.read("-35,400,10,0,0,1,-96", request)
        }
        for (bad in listOf("auto,1,-42,801,5", "idle,1,-90,400,5", "notify,2", "idle,0,1", "LIVE,0")) {
            assertThrows(IllegalArgumentException::class.java) { SoundRequest.read(bad) }
        }
        assertThrows(IllegalArgumentException::class.java) { SoundReport.read(report.wire(), SoundRequest()) }
        assertThrows(IllegalArgumentException::class.java) {
            SoundReport.read("-35,400,5,0,0,0,-13", SoundRequest(SoundMode.NOTIFY))
        }
    }
}
