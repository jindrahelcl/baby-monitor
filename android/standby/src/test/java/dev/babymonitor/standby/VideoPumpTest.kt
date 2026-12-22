package dev.babymonitor.standby

import android.os.Looper
import android.os.SystemClock
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VideoPumpTest {
    private val source = object : VideoInput {
        var running = false
        var reduced = false
        lateinit var frame: (ByteArray, Long) -> Unit
        lateinit var fail: () -> Unit
        override fun start(onFrame: (ByteArray, Long) -> Unit, onError: () -> Unit) {
            check(!running)
            running = true
            frame = onFrame
            fail = onError
        }
        override fun quality(low: Boolean) { reduced = low }
        override fun stop() { running = false }
    }
    private val peers = listOf(VideoSender(), VideoSender())
    private var queued = 0L
    private var polls = 0
    private var alternate = false
    private val sent = mutableListOf<Int>()
    private val pump = VideoPump(source, peers, {
        if (alternate && ++polls % 2 == 0) 348L else queued
    }, { slot, _ -> sent.add(slot) }, {})
    private val session = nonce()
    private fun waitFor(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    private fun request(slot: Int, valid: Boolean = true) {
        peers[slot].grant(AudioKeys().public, valid, pump.state, session, nonce())
        pump.sync()
    }

    @Test fun expiredWatchNeverOpensAndLastLeaseClosesCamera() {
        request(0, false)
        assertFalse(source.running)
        request(0)
        waitFor(2000)
        request(1)
        waitFor(3000)
        assertTrue(source.running)
        source.frame(ByteArray(40), SystemClock.elapsedRealtime())
        assertEquals(listOf(1), sent)
        waitFor(2000)
        assertFalse(source.running)
        val late = ByteArray(50) { 1 }
        source.frame(late, SystemClock.elapsedRealtime())
        assertArrayEquals(ByteArray(50), late)
        assertEquals(listOf(1), sent)
    }

    @Test fun audioBacklogShedsPicturesAndReducesQualityBeforeRetry() {
        request(0)
        request(1)
        queued = 348
        source.frame(ByteArray(4000), SystemClock.elapsedRealtime())
        waitFor(450)
        assertTrue(source.reduced)
        assertTrue(sent.isEmpty())
        assertTrue(peers.all { it.pending == null })
        queued = 0
        waitFor(400)
        source.frame(ByteArray(4000), SystemClock.elapsedRealtime())
        waitFor(100)
        assertEquals(6, sent.size)
        assertTrue(sent.zipWithNext().all { it.first != it.second })
        pump.reset()
        assertFalse(source.running)
    }

    @Test fun aBusySocketDoesNotTakeAwayAViewersTurn() {
        request(0)
        request(1)
        alternate = true
        source.frame(ByteArray(4000), SystemClock.elapsedRealtime())
        waitFor(150)
        assertEquals(listOf(0, 1, 0, 1, 0, 1), sent)
        pump.reset()
    }

    @Test fun failedCameraRequiresANewRequestAndDropsLateCallbacks() {
        request(0)
        val old = source.frame
        source.fail()
        assertEquals("error", pump.state)
        assertFalse(source.running)
        request(0)
        assertFalse(source.running)
        pump.noWatchers()
        request(1)
        assertTrue(source.running)
        old(ByteArray(100), SystemClock.elapsedRealtime())
        assertTrue(sent.isEmpty())
        source.frame(ByteArray(100), SystemClock.elapsedRealtime())
        assertEquals(listOf(1), sent)
        pump.reset()
    }
}
