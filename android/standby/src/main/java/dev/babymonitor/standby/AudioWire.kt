package dev.babymonitor.standby

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs

internal const val AUDIO = "ima1"
internal const val SAMPLE_RATE = 16000
internal const val FRAME_SAMPLES = 640
internal const val LEASE_MS = 5000L
internal const val FRAME_BYTES = 348 // 8-byte header + 324-byte block + 16-byte tag

// Each 40 ms block is independent. A dropped block never changes the
// predictor for the next one. First sample and step index precede low nibble first.
internal object Ima {
    private val steps = intArrayOf(
        7,8,9,10,11,12,13,14,16,17,19,21,23,25,28,31,34,37,41,45,50,55,60,66,73,80,88,
        97,107,118,130,143,157,173,190,209,230,253,279,307,337,371,408,449,494,544,598,658,
        724,796,876,963,1060,1166,1282,1411,1552,1707,1878,2066,2272,2499,2749,3024,3327,
        3660,4026,4428,4871,5358,5894,6484,7132,7845,8630,9493,10442,11487,12635,13899,
        15289,16818,18500,20350,22385,24623,27086,29794,32767
    )
    private val change = intArrayOf(-1,-1,-1,-1,2,4,6,8)

    private class State(var sample: Int, var index: Int) {
        fun apply(code: Int) {
            val step = steps[index]
            var delta = step shr 3
            if (code and 4 != 0) delta += step
            if (code and 2 != 0) delta += step shr 1
            if (code and 1 != 0) delta += step shr 2
            sample = (sample + if (code and 8 != 0) -delta else delta).coerceIn(-32768, 32767)
            index = (index + change[code and 7]).coerceIn(0, 88)
        }

        fun next(target: Int): Int {
            val step = steps[index]
            var diff = abs(target - sample)
            var code = if (target < sample) 8 else 0
            if (diff >= step) { code += 4; diff -= step }
            if (diff >= step shr 1) { code += 2; diff -= step shr 1 }
            if (diff >= step shr 2) code++
            apply(code)
            return code
        }
    }

    fun encode(pcm: ShortArray): ByteArray {
        require(pcm.size == FRAME_SAMPLES)
        val delta = abs(pcm[1].toInt() - pcm[0])
        var index = 0
        while (index < 88 && steps[index] < delta) index++
        val state = State(pcm[0].toInt(), index)
        val block = ByteBuffer.allocate(324).order(ByteOrder.LITTLE_ENDIAN)
        block.putShort(pcm[0]).put(index.toByte()).put(0)
        for (i in 1 until pcm.size step 2) {
            val low = state.next(pcm[i].toInt())
            val high = if (i + 1 < pcm.size) state.next(pcm[i + 1].toInt()) else 0
            block.put((low or (high shl 4)).toByte())
        }
        return block.array()
    }

    fun decode(block: ByteArray): ShortArray {
        require(block.size == 324 && block[2].toInt() in 0..88 && block[3].toInt() == 0)
        val pcm = ShortArray(FRAME_SAMPLES)
        pcm[0] = ByteBuffer.wrap(block).order(ByteOrder.LITTLE_ENDIAN).short
        val state = State(pcm[0].toInt(), block[2].toInt())
        for (i in 1 until pcm.size) {
            val byte = block[4 + (i - 1) / 2].toInt()
            state.apply(if (i % 2 == 1) byte and 15 else (byte shr 4) and 15)
            pcm[i] = state.sample.toShort()
        }
        return pcm
    }
}

// Temporary ECDH keys are separate from device identities. A fresh sender
// key and signed probe are required for every short audio lease.
internal class AudioKeys {
    private val pair = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()
    val public = encoded(pair.public.encoded)

    fun derive(session: String, challenge: String, listener: String, source: String) =
        AudioFrames(deriveMedia(AUDIO, session, challenge, listener, source))

    fun video(session: String, challenge: String, listener: String, source: String) =
        deriveMedia(VIDEO, session, challenge, listener, source)

    private fun deriveMedia(kind: String, session: String, challenge: String,
                            listener: String, source: String): MediaFrames {
        check((listener == public) xor (source == public))
        val peer = if (listener == public) source else listener
        val der = Base64.getUrlDecoder().decode(peer)
        require(der.size == 91 && encoded(der) == peer)
        val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(der))
        val shared = KeyAgreement.getInstance("ECDH").run {
            init(pair.private)
            doPhase(key, true)
            generateSecret()
        }
        // RFC 5869, SHA-256, one 32-byte output block.
        val salt = Base64.getUrlDecoder().decode(checkedNonce(challenge))
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(salt, "HmacSHA256"))
        val prk = mac.doFinal(shared)
        shared.fill(0)
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        prk.fill(0)
        mac.update("BM1|$kind|$session|$listener|$source".toByteArray(Charsets.US_ASCII))
        val raw = mac.doFinal(byteArrayOf(1))
        return MediaFrames(SecretKeySpec(raw, "AES"), public == source).also { raw.fill(0) }
    }
}

internal class MediaFrames(private val key: SecretKeySpec, private val sending: Boolean) {
    private var sequence = 0

    private fun transform(mode: Int, header: ByteArray, block: ByteArray): ByteArray {
        val iv = ByteBuffer.allocate(12).putLong(0).put(header, 0, 4).array()
        return Cipher.getInstance("AES/GCM/NoPadding").run {
            init(mode, key, GCMParameterSpec(128, iv))
            updateAAD(header)
            doFinal(block)
        }
    }

    fun seal(block: ByteArray, elapsed: Long): ByteArray {
        check(sending && sequence < 256 && elapsed in 0 until LEASE_MS)
        val header = ByteBuffer.allocate(8).putInt(++sequence).putInt(elapsed.toInt()).array()
        return header + transform(Cipher.ENCRYPT_MODE, header, block)
    }

    fun open(packet: ByteArray, elapsed: Long): ByteArray? {
        check(!sending && packet.size > 24)
        val data = ByteBuffer.wrap(packet)
        val count = data.int
        val offset = data.int.toLong()
        if (count !in (sequence + 1)..256 || offset !in 0 until LEASE_MS ||
            elapsed - offset !in -100L..1500L) return null
        val block = transform(Cipher.DECRYPT_MODE, packet.copyOf(8), packet.copyOfRange(8, packet.size))
        sequence = count
        return block
    }
}

internal class AudioFrames(private val frames: MediaFrames) {
    fun seal(pcm: ShortArray, elapsed: Long): ByteArray {
        val block = Ima.encode(pcm)
        return try { frames.seal(block, elapsed) } finally { block.fill(0) }
    }

    fun open(packet: ByteArray, elapsed: Long): ShortArray? {
        check(packet.size == FRAME_BYTES)
        val block = frames.open(packet, elapsed) ?: return null
        return try { Ima.decode(block) } finally { block.fill(0) }
    }
}
