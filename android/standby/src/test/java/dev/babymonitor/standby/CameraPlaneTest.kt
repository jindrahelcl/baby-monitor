package dev.babymonitor.standby

import java.nio.ByteBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Test

class CameraPlaneTest {
    @Test fun rotatesStridedSamplesWithPadding() {
        val samples = ByteBuffer.wrap(byteArrayOf(9, 1, 0, 2, 0, 3, 0, 0, 0, 4, 0, 5, 0, 6))
        samples.position(1)
        fun rotate(turns: Int) = ByteArray(6).also {
            cameraPlane(samples, 8, 2, 3, 2, it, 0, 1, 3, 2, turns)
        }
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6), rotate(0))
        assertArrayEquals(byteArrayOf(4, 1, 5, 2, 6, 3), rotate(1))
        assertArrayEquals(byteArrayOf(6, 5, 4, 3, 2, 1), rotate(2))
        assertArrayEquals(byteArrayOf(3, 6, 2, 5, 1, 4), rotate(3))
    }

    @Test fun downsamplesAndInterleavesChromaAfterLuma() {
        val result = ByteArray(12) { 1 }
        val u = ByteBuffer.wrap(byteArrayOf(2, 3, 4, 5, 6, 7, 8, 9))
        val v = ByteBuffer.wrap(byteArrayOf(12, 13, 14, 15, 16, 17, 18, 19))
        cameraPlane(u, 4, 1, 4, 2, result, 9, 2, 2, 1, 0)
        cameraPlane(v, 4, 1, 4, 2, result, 8, 2, 2, 1, 0)
        assertArrayEquals(byteArrayOf(1, 1, 1, 1, 1, 1, 1, 1, 12, 2, 14, 4), result)
    }
}
