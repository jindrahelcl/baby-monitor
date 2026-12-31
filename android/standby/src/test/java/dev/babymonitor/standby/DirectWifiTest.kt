package dev.babymonitor.standby

import android.os.Looper
import android.os.SystemClock
import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.tls.HeldCertificate
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyStore
import java.time.Duration
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

// Only discovery is simulated. Both ends use real TLS sockets, fresh test
// certificates, the app's paired identities, signed probes and media.
internal class TestRoom(private val owner: Identity, private val store: Store) : DirectNetwork {
    private val server by lazy {
        val cert = HeldCertificate.Builder().ecdsa256().commonName("monitor.example.com").build()
        val password = nonce().toCharArray()
        val keys = KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setKeyEntry("room", cert.keyPair.private, password, arrayOf(cert.certificate))
        }
        DirectTls.server(owner, keys, "room", password)
    }
    private var host: ((DirectChannel) -> Unit)? = null
    var offered = true
    var searches = 0
    var last: DirectChannel? = null

    override fun listen(accept: (DirectChannel) -> Unit, available: (Boolean) -> Unit) {
        host = accept
        available(true)
    }
    override fun find(done: (DirectChannel?) -> Unit) = error("Use a listener")
    override fun close() { host = null }

    fun listener(me: Identity, expected: String = owner.key) = object : DirectNetwork {
        override fun listen(accept: (DirectChannel) -> Unit, available: (Boolean) -> Unit) = error("Listener")
        override fun close() {}
        override fun find(done: (DirectChannel?) -> Unit) {
            searches++
            val accept = host
            if (accept == null || !offered) return done(null)
            val tls = server
            val loopback = InetAddress.getLoopbackAddress()
            ServerSocket(0, 3, loopback).use { serverSocket ->
                val accepted = FutureTask {
                    val socket = serverSocket.accept()
                    try {
                        DirectTls.accept(socket, tls, store::recognizes)
                    } catch (e: Exception) {
                        socket.close()
                        throw e
                    }
                }
                thread(isDaemon = true) { accepted.run() }
                val socket = Socket(loopback, serverSocket.localPort)
                try {
                    val channel = DirectTls.connect(socket, expected, me)
                    val arriving = accepted.get(4, TimeUnit.SECONDS)
                    last = arriving
                    accept(arriving)
                    done(channel)
                } catch (e: Exception) {
                    socket.close()
                    throw e
                }
            }
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DirectWifiTest {
    private val app = RuntimeEnvironment.getApplication()
    private val monitor = phone()
    private val listener = phone()
    private val hostConfig = dev.babymonitor.standby.Config(MONITOR, "monitor.example.com", monitor.key)
    private val subConfig = hostConfig.copy(role = SUB)
    private val store = Store(app, "room").apply { save(hostConfig); pin(0, listener.key) }
    private val other = Store(app, "listener").apply { save(subConfig) }
    private val room = TestRoom(monitor, store)
    private var relayCalls = 0
    private val unreachable = object : WebSocket.Factory {
        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
            relayCalls++
            throw IllegalStateException("Offline")
        }
    }
    private val mic = object : Input {
        override var forwarding = false
        override fun start(frame: (ShortArray, Long) -> Unit) = error("Synthetic input only")
        override fun health() = "ok"
        override fun close() {}
    }
    private var played = 0
    private val speaker = object : Output {
        override fun play(samples: ShortArray): Boolean {
            played++
            return true
        }
        override fun close() {}
    }
    private var ended = ""
    private fun host() = Link(hostConfig, "", monitor, store, {}, {}, unreachable,
        input = mic, supply = { "75,1" }, wifi = room).apply { start() }
    private fun subscriber(defaults: Boolean = false) = Link(subConfig, "", listener, other, {}, { ended = it },
        unreachable, output = speaker, wifi = room.listener(listener), listenerDefaults = defaults).apply { start() }

    @Test fun sharedSpeakerFollowsTheMonitorAndNeverStartsListening() {
        val speaker = TestNoise()
        val owner = Link(hostConfig, "", monitor, store, {}, {}, unreachable,
            input = mic, supply = { "75,1" }, wifi = room, noise = WhiteNoise(speaker) {}).apply { start() }
        val sub = subscriber()
        until { sub.connected }
        assertEquals(NoiseState(), sub.noiseState)
        assertTrue(sub.setNoise(NoiseCommand(0, 25, 15)))
        until { sub.noiseState?.playing == true }
        assertEquals(25, speaker.level)
        assertFalse(mic.forwarding)
        assertTrue(owner.setNoise(NoiseCommand(1, 0, 0)))
        assertTrue(sub.setNoise(NoiseCommand(1, 45, 0)))
        until { sub.noiseState?.revision == 2L }
        assertFalse(sub.noiseState!!.playing)
        assertEquals(0, speaker.level)
        assertTrue(sub.setNoise(NoiseCommand(2, 20, 30)))
        until { sub.noiseState?.playing == true }
        sub.stop()
        assertEquals(20, speaker.level)
        owner.interrupted()
        assertEquals(0, speaker.level)
    }

    @Test fun connectWaitsForProofAndHoldingDoesNotReplaceTheSelectedMode() {
        val owner = host()
        val sub = subscriber(defaults = true)
        until { sub.connected && owner.audio.mode == SoundMode.AUTO }
        assertTrue(sub.watch.armed)
        assertFalse(mic.forwarding || sub.watching)
        for (mode in listOf(SoundMode.AUTO, SoundMode.NOTIFY, SoundMode.IDLE)) {
            sub.select(mode)
            sub.preview(true)
            until { mic.forwarding && owner.audio.mode == SoundMode.LIVE }
            assertEquals(mode, sub.selectedMode)
            sub.preview(false)
            until { !mic.forwarding && owner.audio.mode == mode }
            assertEquals(mode, sub.audio.mode)
        }
        sub.watch.reset()
        sub.preview(true)
        until { mic.forwarding }
        room.last!!.close()
        until { sub.reconnects > 0 && sub.connected && !mic.forwarding }
        assertFalse(sub.previewing || sub.watch.armed || sub.audio.listening)
        assertEquals(SoundMode.IDLE, sub.audio.mode)
        sub.stop()
        owner.stop()
    }

    private fun until(done: () -> Boolean) {
        repeat(180) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
            if (done()) return
            Thread.sleep(12)
        }
        fail("No expected state change. Last result: $ended")
    }

    @Test fun startOfflineAndKeepMonitoringAcrossRelayFailures() {
        val owner = host()
        val requests = relayCalls
        val sub = subscriber()
        until { sub.connected }
        assertEquals(requests, relayCalls)
        assertFalse(owner.ready)
        assertTrue(owner.hasDirect)
        assertEquals("Direct Wi-Fi", sub.routeLabel)
        assertEquals(MonitorPower(75, true), sub.power)
        assertFalse(mic.forwarding)
        assertTrue(sub.armAlarm())
        sub.select(SoundMode.LIVE)
        until { mic.forwarding && sub.audio.listening }
        owner.networkChanged()
        sub.networkChanged()
        assertTrue(owner.hasDirect && mic.forwarding)
        owner.capture(tone(), SystemClock.elapsedRealtime())
        until { played > 0 }
        sub.select(SoundMode.NOTIFY)
        until { !mic.forwarding && owner.audio.mode == SoundMode.NOTIFY }
        repeat(12) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(40))
            owner.capture(tone(), SystemClock.elapsedRealtime())
        }
        until { sub.audio.alertCount > 0 }
        owner.stop()
        until { ended.isNotEmpty() }
        assertEquals("Monitor stopped.", ended)
        assertFalse(sub.watch.armed)
        assertFalse(mic.forwarding)
    }

    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun offlineVideoOnlyOpensOnRequestAndClosesOnStop() {
        var feed: ((ByteArray, Long) -> Unit)? = null
        val camera = object : VideoInput {
            override fun start(onFrame: (ByteArray, Long) -> Unit, onError: () -> Unit) { feed = onFrame }
            override fun quality(low: Boolean) {}
            override fun stop() { feed = null }
        }
        val owner = Link(hostConfig, "", monitor, store, {}, {}, unreachable,
            input = mic, camera = camera, wifi = room).apply { start() }
        val sub = subscriber()
        until { sub.connected }
        assertNull(feed)
        var pictures = 0
        sub.onVideo = { if (it != null) pictures++ }
        sub.toggleVideo()
        until { feed != null }
        val image = java.awt.image.BufferedImage(192, 128, java.awt.image.BufferedImage.TYPE_INT_RGB)
        val noise = java.util.Random(1)
        for (x in 0 until 192) for (y in 0 until 128) image.setRGB(x, y, noise.nextInt())
        val jpeg = java.io.ByteArrayOutputStream().let {
            javax.imageio.ImageIO.write(image, "jpg", it)
            it.toByteArray()
        }
        assertTrue(jpeg.size in 2001..MAX_JPEG)
        feed!!.invoke(jpeg, SystemClock.elapsedRealtime())
        until { pictures == 1 }
        assertFalse(mic.forwarding)
        sub.toggleVideo()
        until { feed == null }
        sub.stop()
        owner.stop()
    }

    @Test fun anInterruptedSubscriberCannotResumeADifferentStart() {
        val first = host()
        val sub = subscriber()
        until { sub.connected }
        assertTrue(sub.armAlarm())
        first.interrupted()
        until { !sub.connected }
        val second = host()
        until { sub.terminal }
        assertTrue(sub.watch.armed)
        assertFalse(sub.connected)
        assertFalse(mic.forwarding)
        sub.stop()
        second.stop()
    }

    @Test fun unexpectedLossAttemptsRelayAndRetainsAlarmDeadline() {
        val owner = host()
        val sub = subscriber()
        until { sub.connected }
        assertTrue(sub.armAlarm())
        val before = relayCalls
        owner.interrupted()
        until { relayCalls > before && !sub.connected }
        assertTrue(sub.watch.armed)
        sub.sampleAlarm(SystemClock.elapsedRealtime() + 16000)
        assertTrue(sub.watch.ringing)
        sub.stop()
    }

    @Test fun offlineRevokeImmediatelyRejectsTheOldListener() {
        val owner = host()
        val sub = subscriber()
        until { sub.connected }
        assertTrue(sub.armAlarm())
        owner.revoke(0)
        until { ended.isNotEmpty() }
        assertEquals("Access revoked by monitor.", ended)
        assertNull(other.read())
        assertEquals("", store.pinned(0))
        assertFalse(sub.watch.armed)
        assertThrows(java.util.concurrent.ExecutionException::class.java) {
            room.listener(listener).find { fail("Unexpected admission") }
        }
        owner.stop()
    }

    @Test fun wrongMonitorAndUnknownSubscriberCannotJoin() {
        val owner = host()
        assertThrows(IllegalArgumentException::class.java) {
            room.listener(listener, phone().key).find { fail("Wrong monitor") }
        }
        assertThrows(java.util.concurrent.ExecutionException::class.java) {
            room.listener(phone()).find { fail("Unknown listener") }
        }
        assertFalse(owner.hasDirect)
        assertFalse(mic.forwarding)
        owner.stop()
    }

    @Test fun localAddressesStayOnTheSelectedSubnet() {
        fun address(last: Int) = InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, last.toByte()))
        assertTrue(onLink(address(1), 25, address(3)))
        assertFalse(onLink(address(1), 25, address(129)))
        assertFalse(onLink(address(1), 0, address(3)))
        assertFalse(onLink(address(1), 24, address(1)))
        assertFalse(onLink(address(1), 24, InetAddress.getLoopbackAddress()))
    }
}
