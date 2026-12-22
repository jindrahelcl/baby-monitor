package dev.babymonitor.standby

import org.junit.Assert.*
import org.junit.Test

class VideoWireTest {
    private val source = AudioKeys()
    private val listener = AudioKeys()
    private val session = nonce()
    private val grant = nonce()
    private val tx = source.video(session, grant, listener.public, source.public)
    private val rx = PictureReader(listener.video(session, grant, listener.public, source.public))

    private fun parts(bytes: ByteArray): List<ByteArray> {
        val picture = Picture(tx.seal(bytes, 15), 0)
        return buildList { while (!picture.done) add(picture.pop()) }
    }

    @Test fun onlyCompleteFreshPicturesAreDisplayedOnce() {
        val jpeg = ByteArray(MAX_JPEG) { it.toByte() }
        val chunks = parts(jpeg)
        assertEquals(24, chunks.size)
        assertTrue(chunks.all { it.size <= 2011 })
        for (c in chunks.dropLast(1)) assertNull(rx.read(c, 40))
        assertArrayEquals(jpeg, rx.read(chunks.last(), 40))
        for (c in chunks) assertNull(rx.read(c, 41))
        val partial = parts(jpeg)
        assertNull(rx.read(partial[0], 50))
        for (c in partial.drop(2)) assertNull(rx.read(c, 50))
        assertNull(rx.read(parts(byteArrayOf(1)).single(), 1516))
        assertArrayEquals(jpeg, parts(jpeg).mapNotNull { rx.read(it, 80) }.single())
    }

    @Test fun invalidFramingAndUnauthenticatedPicturesAreRejected() {
        val jpeg = ByteArray(100)
        val c = parts(jpeg).single()
        assertTrue(runCatching { rx.read(c.clone().apply { this[2] = 25 }, 30) }.isFailure)
        assertTrue(runCatching { rx.read(c.clone().apply { this[10] = 20 }, 30) }.isFailure)
        assertTrue(runCatching { rx.read(c.clone().apply { this[12] = (this[12] + 1).toByte() }, 30) }.isFailure)
        val viewer = AudioKeys()
        val other = PictureReader(viewer.video(session, grant, viewer.public, source.public))
        assertTrue(runCatching { other.read(c, 30) }.isFailure)
        val audio = source.derive(session, grant, listener.public, source.public)
        val mixed = Picture(audio.seal(tone(), 15), 0)
        assertTrue(runCatching { rx.read(mixed.pop(), 30) }.isFailure)
        assertArrayEquals(jpeg, rx.read(c, 30))
    }
}
