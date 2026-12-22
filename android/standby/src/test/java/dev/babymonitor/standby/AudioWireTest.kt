package dev.babymonitor.standby

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.*

internal fun tone() = ShortArray(FRAME_SAMPLES) { (sin(2 * PI * it * 440 / SAMPLE_RATE) * 12000).toInt().toShort() }

class AudioWireTest {
    @Test fun independentBlocksDecodeWithoutCarryingOverState() {
        for (samples in listOf(tone(), ShortArray(640), ShortArray(640) { Short.MIN_VALUE },
            ShortArray(640) { Short.MAX_VALUE })) {
            val encoded = Ima.encode(samples)
            assertEquals(324, encoded.size)
            val actual = Ima.decode(encoded)
            assertEquals(samples.first(), actual.first())
            assertTrue(samples.indices.map { abs(samples[it] - actual[it]) }.average() < 200)
        }
    }

    @Test fun leasesRejectReplaysStalePacketsAndModification() {
        val sender = AudioKeys()
        val receiver = AudioKeys()
        val session = nonce()
        val n = nonce()
        val tx = sender.derive(session, n, receiver.public, sender.public)
        val rx = receiver.derive(session, n, receiver.public, sender.public)
        val samples = tone()
        val first = tx.seal(samples, 0)
        val second = tx.seal(samples, 40)
        assertEquals(FRAME_BYTES, first.size)
        assertNull(rx.open(first, 1501))
        for (index in listOf(7, 9, first.lastIndex)) {
            val bad = first.clone()
            bad[index] = (bad[index].toInt() xor 1).toByte()
            assertThrows(java.security.GeneralSecurityException::class.java) { rx.open(bad, 100) }
        }
        assertArrayEquals(Ima.decode(Ima.encode(samples)), rx.open(second, 140))
        assertNull(rx.open(first, 150))
        assertNull(rx.open(second, 150))
        val next = receiver.derive(session, nonce(), receiver.public, sender.public)
        assertThrows(java.security.GeneralSecurityException::class.java) { next.open(first, 100) }
        assertThrows(IllegalStateException::class.java) { tx.seal(samples, LEASE_MS) }
    }
}
