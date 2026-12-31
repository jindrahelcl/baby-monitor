package dev.babymonitor.standby

import android.os.Looper
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import kotlin.math.abs

internal class TestNoise : NoiseOutput {
    var level = 0
    var started = 0
    var failure: String? = null
    var interrupt: () -> Unit = {}
    override fun start(volume: Int, interrupted: () -> Unit) {
        started++
        interrupt = interrupted
        level = volume
    }
    override fun volume(value: Int) { level = value }
    override fun problem() = failure
    override fun stop() { level = 0 }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WhiteNoiseTest {
    private val fake = TestNoise()
    private val noise = WhiteNoise(fake) {}
    private val clock = shadowOf(Looper.getMainLooper())

    @Test fun changingVolumeKeepsTheOriginalTimerAndExpiryInvalidatesOldCommands() {
        assertEquals(NoiseState(), noise.state)
        noise.change(NoiseCommand(0, 20, 15))
        clock.idleFor(Duration.ofMinutes(10))
        assertEquals(5, noise.state.left)
        noise.change(NoiseCommand(1, 25, 15))
        assertEquals(1, fake.started)
        assertEquals(25, fake.level)
        assertEquals(NoiseState.read("on,2,25,15,5"), noise.state)
        clock.idleFor(Duration.ofMinutes(5))
        assertFalse(noise.state.playing)
        noise.change(NoiseCommand(2, 20, 0))
        assertEquals(0, fake.level)
        assertEquals(3L, noise.state.revision)
    }

    @Test fun stoppedOrInterruptedSoundDoesNotRestartByItself() {
        noise.change(NoiseCommand(0, 20, 0))
        clock.idleFor(Duration.ofMinutes(61))
        assertEquals(20, fake.level)
        fake.interrupt()
        assertEquals("error", noise.state.mode)
        assertEquals(0, fake.level)
        fake.failure = "muted"
        noise.change(NoiseCommand(2, 20, 30))
        assertEquals("muted", noise.state.mode)
        fake.failure = null
        clock.idleFor(Duration.ofSeconds(2))
        assertEquals(0, fake.level)
        noise.change(NoiseCommand(4, 10, 15))
        noise.close()
        noise.change(NoiseCommand(0, 20, 15))
        assertEquals(0, fake.level)
    }

    @Test fun requireFreshAuthenticatedRequestBeforeStartingSpeaker() {
        val session = nonce()
        val subscriber = phone()
        val owner = phone()
        val input = object : Input {
            override var forwarding = false
            override fun health() = "ok"
            override fun start(frame: (ShortArray, Long) -> Unit) = error("Synthetic input only")
            override fun close() {}
        }
        val channel = LiveAudio(input, Speaker()).apply { joined(true, true) }
        fun request(token: String, cmd: String, signed: String = cmd): String {
            val n = nonce()
            val msg = JSONObject(packet("probe", "nonce" to n, "permit" to token,
                "listen" to "", "sound" to "idle,0", "noise" to cmd,
                "signature" to subscriber.sign("probe", session, n, token, "", "idle,0", signed)))
            return channel.respond(msg, subscriber.key, owner, session, n, noise = noise).toMap().getValue("permit")
        }
        val play = "0,25,30"
        assertThrows(IllegalArgumentException::class.java) { request("", play) }
        val permit = request("", "")
        assertThrows(Exception::class.java) { request(permit, play, "") }
        clock.idleFor(Duration.ofMillis(LEASE_MS + 1))
        val fresh = request(permit, play)
        assertEquals(0, fake.started)
        request(fresh, play)
        assertEquals(1, fake.started)
        assertFalse(input.forwarding)
        noise.close()
    }

    @Test fun boundedFlatNoiseAndCanonicalMessages() {
        val pcm = noiseSamples()
        assertEquals(288000, pcm.size)
        assertTrue(pcm.all { it.toInt() in -4096..4095 })
        assertTrue(abs(pcm.average()) < 50)
        val power = pcm.sumOf { it.toDouble() * it }
        assertTrue(power / pcm.size in 5.4e6..5.8e6)
        for (lag in listOf(1, 2, 48, 480, 48000)) {
            val correlation = (lag until pcm.size).sumOf { pcm[it].toDouble() * pcm[it - lag] }
            assertTrue(abs(correlation / power) < .02)
        }
        for (cmd in listOf("0,0,15", "01,20,0", "0,101,15", "0,20,1", "-1,1,0", "0,1,0,0"))
            assertThrows(IllegalArgumentException::class.java) { NoiseCommand.read(cmd) }
        for (status in listOf("off,0,20,15,15", "on,1,1,30,31", "off,0,0,0,0", "on,1,50,30,0"))
            assertThrows(IllegalArgumentException::class.java) { NoiseState.read(status) }
    }
}
