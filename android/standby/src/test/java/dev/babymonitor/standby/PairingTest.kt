package dev.babymonitor.standby

import android.os.Looper
import android.os.SystemClock
import okhttp3.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.util.Base64
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import java.net.Proxy
import java.time.Duration
import java.util.concurrent.TimeUnit

/** Real Kotlin state machines and a fresh Python server. Synthetic keys only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PairingTest {
    private fun until(done: () -> Boolean) {
        repeat(150) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
            if (done()) return
            Thread.sleep(25)
        }
        fail("No expected state change")
    }

    @Test fun onlyFreshSignedRequestsCanEnableAudio() {
        val subscriber = phone()
        val monitor = phone()
        val session = nonce()
        val mic = object : Input {
            override var forwarding = false
            override fun health() = "ok"
            override fun start(frame: (ShortArray, Long) -> Unit) = error("No real microphone")
            override fun close() {}
        }
        val channel = LiveAudio(mic, Speaker())
        channel.joined(true)
        val listen = AudioKeys().public
        fun request(token: String, key: String = listen): String {
            val n = nonce()
            val msg = JSONObject(packet("probe", "nonce" to n, "permit" to token, "listen" to key,
                "signature" to subscriber.sign("probe", session, n, token, key)))
            return channel.respond(msg, subscriber.key, monitor, session, n).toMap().getValue("permit")
        }
        val permit = request("")
        assertFalse(mic.forwarding)
        request(permit)
        assertTrue(mic.forwarding)
        assertNotNull(channel.capture(tone(), SystemClock.elapsedRealtime()))
        val stale = request(permit)
        assertFalse(mic.forwarding)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(LEASE_MS + 1))
        val fresh = request(stale)
        assertFalse(mic.forwarding)
        request(fresh)
        assertTrue(mic.forwarding)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(LEASE_MS + 1))
        assertNull(channel.capture(tone(), SystemClock.elapsedRealtime()))
        assertFalse(mic.forwarding)
        channel.reset()
    }

    @Test fun continuingSoundKeepsItsEventAcrossAHandoffWithoutSendingAudio() {
        val owner = phone()
        val subscriber = phone()
        val mic = object : Input {
            override var forwarding = false
            override fun health() = "ok"
            override fun start(frame: (ShortArray, Long) -> Unit) = error("No real microphone")
            override fun close() {}
        }
        val channel = LiveAudio(mic, Speaker())
        fun subscribe(): SoundReport {
            val session = nonce()
            channel.joined(true, true)
            fun probe(token: String, request: String): Map<String, String> {
                val n = nonce()
                val packet = JSONObject(packet("probe", "nonce" to n, "permit" to token,
                    "listen" to "", "sound" to request,
                    "signature" to subscriber.sign("probe", session, n, token, "", request)))
                return channel.respond(packet, subscriber.key, owner, session, n).toMap()
            }
            val first = probe("", "idle,0")
            assertEquals("-35,400,10,0,0,0,-96", first.getValue("sound"))
            val notify = SoundRequest(SoundMode.NOTIFY)
            return SoundReport.read(probe(first.getValue("permit"), notify.wire()).getValue("sound"), notify)
        }
        fun frames(count: Int) {
            repeat(count) {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(40))
                assertNull(channel.capture(ShortArray(640) { 8000 }, SystemClock.elapsedRealtime()))
                assertFalse(mic.forwarding)
            }
        }
        assertFalse(subscribe().active)
        frames(10)
        assertTrue(channel.report.active)
        assertEquals(1, channel.report.event)
        channel.reset()
        frames(30)
        assertFalse(channel.report.active)
        assertNull(channel.event(owner, nonce(), nonce()))
        val resumed = subscribe()
        assertTrue(resumed.active)
        assertEquals(1, resumed.event)
        frames(10)
        assertEquals(1, channel.report.event)
        channel.close()
    }

    @Test fun subscriberResumesOnlyAnAuthenticatedContinuation() {
        val old = MonitorBinding(nonce(), 2, nonce())
        assertTrue(old.resumes(old))
        assertTrue(old.copy(order = 3, session = nonce()).resumes(old))
        assertFalse(old.copy(run = nonce(), order = 3, session = nonce()).resumes(old))
        assertFalse(old.copy(order = 1, session = nonce()).resumes(old))
        assertFalse(old.copy(session = nonce()).resumes(old))
    }

    private lateinit var updates: OkHttpClient
    private lateinit var updateHost: String

    private fun withServer(test: (WebSocket.Factory, String) -> Unit) {
        val python = System.getenv("BM_TEST_PYTHON")
        assumeTrue("Set BM_TEST_PYTHON to the service venv interpreter", !python.isNullOrEmpty())
        val fixture = ProcessBuilder(python, "../../server/tests/fixture.py")
            .redirectError(ProcessBuilder.Redirect.INHERIT).start()
        var http: OkHttpClient? = null
        try {
            val (port, ticket, cert) = fixture.inputStream.bufferedReader().readLine().split(" ")
            val store = KeyStore.getInstance("JKS").apply {
                load(null, null)
                setCertificateEntry("fixture", CertificateFactory.getInstance("X.509")
                    .generateCertificate(Base64.getDecoder().decode(cert).inputStream()))
            }
            val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
                init(store)
            }.trustManagers.single() as X509TrustManager
            val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
            val net = OkHttpClient.Builder().sslSocketFactory(tls.socketFactory, trust)
                .proxy(Proxy.NO_PROXY).build()
            http = net
            updates = net.newBuilder().followRedirects(false).followSslRedirects(false).build()
            updateHost = "127.0.0.1:$port"
            val loopback = object : WebSocket.Factory {
                override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
                    assertEquals("https", request.url.scheme)
                    val req = request.newBuilder().url("wss://127.0.0.1:" + port + request.url.encodedPath).build()
                    return net.newWebSocket(req, listener)
                }
            }
            test(loopback, ticket)
        } finally {
            http?.dispatcher?.cancelAll()
            fixture.destroy()
            if (!fixture.waitFor(3, TimeUnit.SECONDS)) fixture.destroyForcibly()
        }
    }

    @Test fun directAndRelayedListenersSurviveIndependentPathChanges() = withServer { relay, ticket ->
        val app = RuntimeEnvironment.getApplication()
        val monitor = phone()
        val store = Store(app, "mix")
        val setup = Scan.parse("BM1|monitor|monitor.example.com|" + ticket, monitor.key)
        val enrollment = Link(setup.config, ticket, monitor, store, {}, {}, relay)
        enrollment.start()
        until { enrollment.ready }
        val listeners = List(2) { phone() }
        val stores = List(2) { Store(app, "mix-sub-$it") }
        listeners.forEachIndexed { slot, id ->
            enrollment.invite()
            until { enrollment.qr.isNotEmpty() }
            val scan = Scan.parse(enrollment.qr, id.key)
            val sub = Link(scan.config, scan.ticket, id, stores[slot], {}, {}, relay)
            sub.start()
            until { enrollment.candidate == id.key }
            enrollment.approve()
            until { sub.connected }
            sub.stop()
            until { !enrollment.subscribers[slot].connected }
        }
        enrollment.stop()
        val room = TestRoom(monitor, store)
        val owner = Link(setup.config, "", monitor, store, {}, {}, relay, wifi = room)
        owner.start()
        until { owner.ready }
        val local = Link(stores[0].read()!!, "", listeners[0], stores[0], {}, {}, relay,
            wifi = room.listener(listeners[0]))
        val remote = Link(stores[1].read()!!, "", listeners[1], stores[1], {}, {}, relay)
        local.start()
        remote.start()
        until { local.connected && remote.connected }
        assertEquals("Direct Wi-Fi", local.routeLabel)
        assertEquals("Via Pi", remote.routeLabel)
        assertTrue(local.armAlarm())
        assertTrue(owner.subscribers.all { it.connected })
        owner.networkChanged()
        assertTrue(local.connected && owner.hasDirect)
        until { owner.ready && remote.connected }
        room.offered = false
        room.last!!.close()
        until { local.connected && local.routeLabel == "Via Pi" }
        assertTrue(local.watch.armed)
        assertTrue(remote.connected)
        room.offered = true
        local.networkChanged()
        until { local.connected && local.routeLabel == "Direct Wi-Fi" }
        assertTrue(local.watch.armed)
        assertTrue(owner.subscribers.all { it.connected })

        // Model the monitor still seeing an open Wi-Fi socket when the
        // same listener reconnects through mobile data.
        room.offered = false
        val replacement = Link(stores[0].read()!!, "", listeners[0], stores[0], {}, {}, relay)
        replacement.start()
        until { replacement.connected && !owner.hasDirect }
        local.stop()
        assertTrue(remote.connected)
        assertTrue(replacement.armAlarm())
        owner.stop()
        until { !replacement.connected && !remote.connected }
        assertFalse(replacement.watch.armed)
    }

    @Test fun pendingOfflineRevocationClearsOnlyTheOriginalSubscriberOnThePi() = withServer { relay, ticket ->
        val app = RuntimeEnvironment.getApplication()
        val monitor = phone()
        val id = phone()
        val store = Store(app, "revocation")
        val setup = Scan.parse("BM1|monitor|monitor.example.com|" + ticket, monitor.key)
        val enrollment = Link(setup.config, ticket, monitor, store, {}, {}, relay)
        enrollment.start()
        until { enrollment.ready }
        enrollment.invite()
        until { enrollment.qr.isNotEmpty() }
        val scan = Scan.parse(enrollment.qr, id.key)
        val sub = Link(scan.config, scan.ticket, id, Store(app, "viewer"), {}, {}, relay)
        sub.start()
        until { enrollment.candidate == id.key }
        enrollment.approve()
        until { sub.connected }
        enrollment.stop()
        until { !sub.connected }
        store.revoke(0, id.key)
        assertTrue(store.pendingRevocation(0, id.key))
        val next = Link(setup.config, "", monitor, store, {}, {}, relay, wifi = TestRoom(monitor, store))
        next.start()
        until { next.ready && next.subscribers.isEmpty() }
        assertFalse(store.pendingRevocation(0, id.key))
        next.stop()
        store.revoke(0, id.key)
        assertFalse(store.pendingRevocation(0, phone().key))
    }

    @Test fun moreThanTwoPairingsShareTwoChannelsAcrossBothPaths() = withServer { relay, ticket ->
        val app = RuntimeEnvironment.getApplication()
        val monitor = phone()
        val store = Store(app, "many")
        val config = Scan.parse("BM1|monitor|monitor.example.com|" + ticket, monitor.key).config
        val people = List(3) { phone() }
        val clients = List(3) { Store(app, "many-$it") }
        val results = Array(3) { "" }
        val enrolling = Link(config, ticket, monitor, store, {}, {}, relay, pairingSession = true)
        enrolling.start()
        val paired = people.mapIndexed { i, id ->
            if (i > 0) enrolling.invite()
            until { enrolling.qr.isNotEmpty() }
            val scan = Scan.parse(enrolling.qr, id.key)
            val listener = Link(scan.config, scan.ticket, id, clients[i], {}, { results[i] = it }, relay)
            listener.start()
            until { enrolling.candidate == id.key }
            assertNull(clients[i].read())
            assertFalse(enrolling.needsRoom)
            enrolling.approve()
            until { clients[i].read() != null }
            assertEquals(id.key, store.pinned(i))
            listener
        }
        assertTrue(paired[0].connected && paired[1].connected)
        assertFalse(paired[2].connected)
        assertTrue(results[2].startsWith("Paired. Two listeners"))
        assertEquals(3, enrolling.subscribers.size)
        store.rename(2, people[2].key, "Kitchen")
        enrolling.stop()
        until { paired.none { it.connected } }

        val room = TestRoom(monitor, store)
        val mic = object : Input {
            override var forwarding = false
            override fun health() = "ok"
            override fun start(frame: (ShortArray, Long) -> Unit) = error("No real microphone")
            override fun close() {}
        }
        val heard = IntArray(3)
        val owner = Link(config, "", monitor, store, {}, {}, relay, input = mic, wifi = room)
        owner.start()
        until { owner.ready }
        assertEquals(people.map { it.key }, owner.subscribers.map { it.key })
        assertEquals("Kitchen", store.name(2, people[2].key))
        fun join(i: Int, local: Boolean = false): Link {
            results[i] = ""
            val output = object : Output {
                override fun play(samples: ShortArray): Boolean { heard[i]++; return true }
                override fun close() {}
            }
            return Link(clients[i].read()!!, "", people[i], clients[i], {}, { results[i] = it }, relay,
                output = output, wifi = if (local) room.listener(people[i]) else null).also { it.start() }
        }
        // The relay assigns channel zero even though the direct listener
        // already has the first audio pipeline on the monitor.
        val third = join(2, true)
        until { third.connected }
        val first = join(0)
        until { first.connected }
        assertTrue(first.armAlarm() && third.armAlarm())
        first.select(SoundMode.LIVE)
        until { mic.forwarding }
        owner.capture(tone(), SystemClock.elapsedRealtime())
        until { heard[0] == 1 }
        assertEquals(0, heard[2])
        for (local in listOf(false, true)) {
            val extra = join(1, local)
            until { results[1].isNotEmpty() }
            assertTrue(results[1].startsWith("Two listeners"))
            assertFalse(extra.connected)
            assertTrue(third.connected && first.connected && mic.forwarding)
        }
        first.stop()
        until { !mic.forwarding && owner.subscribers.count { it.connected } == 1 }
        val next = join(1)
        until { next.connected }
        assertTrue(next.armAlarm())
        owner.revoke(0)
        assertTrue(next.connected && third.connected)
        owner.revoke(2)
        until { clients[2].read() == null && !third.connected }
        assertTrue(next.connected)
        assertFalse(third.watch.armed)
        assertEquals(people[1].key, owner.subscribers.single().key)
        owner.stop()
        until { !next.connected }
        assertFalse(next.watch.armed)
    }

    @Test fun standalonePairing() = withServer { loopback, ticket ->
        val first = phone()
        val second = phone()
        val monitorStore = Store(RuntimeEnvironment.getApplication(), "one")
        val subStore = Store(RuntimeEnvironment.getApplication(), "two")
        val setup = Scan.parse("BM1|monitor|monitor.example.com|" + ticket, first.key)
        var ended = ""
        val owner = Link(setup.config, ticket, first, monitorStore, {}, {}, loopback)
        owner.start()
        until { owner.ready }
        owner.invite()
        until { owner.qr.isNotEmpty() }
        val scan = Scan.parse(owner.qr, second.key)
        val sub = Link(scan.config, scan.ticket, second, subStore, {}, { ended = it }, loopback)
        sub.start()
        until { owner.candidate == second.key }
        assertFalse(sub.connected)
        assertNull(subStore.read())
        owner.approve()
        until { sub.connected }
        assertEquals(first.key, subStore.read()!!.owner)
        assertEquals("", owner.versionNotice)
        assertEquals("", sub.versionNotice)
        assertNull(sub.noiseState)
        val apk = java.io.File.createTempFile("update", ".part")
        try {
            assertTrue(AppUpdate.download(updates, updateHost, second, apk))
            assertEquals("synthetic release", apk.readText())
            assertThrows(java.io.IOException::class.java) {
                AppUpdate.download(updates, updateHost, phone(), apk)
            }
        } finally { apk.delete() }
        assertEquals(second.key, monitorStore.trusted)
        assertFalse(owner.armAlarm())
        assertTrue(sub.armAlarm())
        owner.stop()
        until { ended == "Standby ended." }
        assertFalse(sub.watch.armed)
        // A second local Start uses the same pairing, this time with a synthetic mic.
        val mic = object : Input {
            override var forwarding = false
            var state = "ok"
            var closed = false
            override fun health() = state
            override fun start(frame: (ShortArray, Long) -> Unit) = error("No real microphone")
            override fun close() { closed = true }
        }
        val heard = mutableListOf<ShortArray>()
        val speaker = object : Output {
            override fun play(samples: ShortArray) = heard.add(samples.clone())
            override fun close() {}
        }
        val noise = TestNoise()
        val restarted = Link(monitorStore.read()!!, "", first, monitorStore, {}, {}, loopback, input = mic,
            noise = WhiteNoise(noise) {})
        restarted.start()
        until { restarted.ready }
        val returning = Link(subStore.read()!!, "", second, subStore, {}, { ended = it }, loopback, output = speaker)
        returning.start()
        until { returning.connected }
        assertTrue(returning.armAlarm())
        assertTrue(returning.audio.available)
        assertEquals("ok", returning.audio.health)
        assertEquals(NoiseState(), returning.noiseState)
        assertTrue(returning.setNoise(NoiseCommand(0, 20, 30)))
        until { returning.noiseState?.playing == true }
        assertEquals(20, noise.level)
        assertTrue(returning.setNoise(NoiseCommand(1, 0, 0)))
        until { returning.noiseState?.playing == false }
        assertEquals(0, noise.level)
        assertFalse(mic.forwarding)
        restarted.capture(tone(), SystemClock.elapsedRealtime())
        returning.toggleListening()
        until { mic.forwarding }
        restarted.capture(tone(), SystemClock.elapsedRealtime())
        until { heard.isNotEmpty() }
        assertArrayEquals(Ima.decode(Ima.encode(tone())), heard.single())
        returning.toggleListening()
        until { !mic.forwarding }
        mic.state = "muted"
        returning.toggleListening()
        until { returning.audio.health == "muted" }
        assertFalse(mic.forwarding)
        mic.state = "ok"
        until { mic.forwarding }
        // Replace the real loopback socket. Restore Listen only for this run.
        restarted.networkChanged()
        assertFalse(mic.forwarding)
        until { restarted.ready && returning.reconnects > 0 && returning.connected && mic.forwarding }
        assertEquals(1, restarted.reconnects)
        restarted.capture(tone(), SystemClock.elapsedRealtime())
        until { heard.size == 2 }
        assertTrue(returning.audio.controls)
        returning.select(SoundMode.IDLE)
        until { !mic.forwarding }
        returning.settings(true, SoundOptions(-24, 200, 2))
        until { !returning.audio.applying && returning.audio.options == SoundOptions(-24, 200, 2) }
        assertEquals(returning.audio.options, restarted.audio.options)
        assertEquals(returning.audio.options, monitorStore.detector)
        returning.settings(false)
        returning.select(SoundMode.NOTIFY)
        until { restarted.audio.mode == SoundMode.NOTIFY }
        fun frames(count: Int, amplitude: Int) {
            repeat(count) {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(40))
                restarted.capture(ShortArray(640) { amplitude.toShort() }, SystemClock.elapsedRealtime())
            }
        }
        frames(5, 8000)
        until { returning.audio.alertCount == 1 }
        assertEquals(2, heard.size)
        assertFalse(mic.forwarding)
        frames(50, 0)
        until { !returning.audio.report.active }
        returning.select(SoundMode.AUTO)
        until { restarted.audio.mode == SoundMode.AUTO }
        frames(4, 33)
        frames(5, 16000)
        until { heard.size >= 3 }
        assertEquals(33, heard[2].first().toInt())
        assertTrue(returning.audio.expecting)
        assertFalse(returning.watch.ringing)
        returning.select(SoundMode.IDLE)
        until { !mic.forwarding }
        assertFalse(returning.audio.expecting)
        assertEquals(SoundMode.AUTO, subStore.lastMode)
        restarted.revoke()
        assertFalse(mic.forwarding)
        until { restarted.trusted.isEmpty() && subStore.read() == null }
        assertFalse(returning.watch.armed)
        restarted.stop()
        assertTrue(mic.closed)
    }

    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun twoViewersShareOnlyTheMediaTheyRequest() = withServer { loopback, ticket ->
        val app = RuntimeEnvironment.getApplication()
        val monitor = phone()
        val store = Store(app, "monitor")
        val setup = Scan.parse("BM1|monitor|monitor.example.com|" + ticket, monitor.key)
        val mic = object : Input {
            override var forwarding = false
            override fun health() = "ok"
            override fun start(frame: (ShortArray, Long) -> Unit) = error("No real microphone")
            override fun close() {}
        }
        val camera = object : VideoInput {
            var opens = 0
            var frame: ((ByteArray, Long) -> Unit)? = null
            override fun start(onFrame: (ByteArray, Long) -> Unit, onError: () -> Unit) {
                check(frame == null)
                opens++
                frame = onFrame
            }
            override fun quality(low: Boolean) {}
            override fun stop() { frame = null }
        }
        var supply = "75,1"
        val owner = Link(setup.config, ticket, monitor, store, {}, {}, loopback, input = mic, camera = camera,
            supply = { supply })
        owner.start()
        until { owner.ready }
        assertTrue(owner.multi)
        val heard = IntArray(2)
        val pictures = IntArray(2)
        val visible = BooleanArray(2)
        val ended = Array(2) { "" }
        val viewers = List(2) { slot ->
            val id = phone()
            owner.invite()
            until { owner.qr.isNotEmpty() }
            val scan = Scan.parse(owner.qr, id.key)
            val output = object : Output {
                override fun play(samples: ShortArray): Boolean {
                    heard[slot]++
                    return true
                }
                override fun close() {}
            }
            val link = Link(scan.config, scan.ticket, id, Store(app, "viewer$slot"), {},
                { ended[slot] = it }, loopback, output = output)
            link.onVideo = { bitmap ->
                visible[slot] = bitmap != null
                if (bitmap != null) {
                    assertEquals(192, bitmap.width)
                    pictures[slot]++
                }
            }
            link.start()
            until { owner.candidate == id.key }
            assertFalse(link.connected)
            assertEquals("", store.pinned(slot))
            owner.approve()
            until { link.connected }
            assertTrue(link.videoAvailable)
            assertEquals(id.key, store.pinned(slot))
            link
        }
        val (listener, watcher) = viewers
        assertTrue(viewers.all { it.power == MonitorPower(75, true) })
        assertTrue(listener.armAlarm())
        supply = "73,0"
        assertEquals(listener.localKey, store.trusted)
        assertTrue(owner.subscribers.size == 2 && owner.subscribers.all { it.connected && it.approved })
        owner.capture(tone(), SystemClock.elapsedRealtime())
        assertFalse(mic.forwarding)
        assertEquals(0, camera.opens)

        val image = java.awt.image.BufferedImage(192, 128, java.awt.image.BufferedImage.TYPE_INT_RGB)
        val random = java.util.Random(1)
        for (x in 0 until image.width) for (y in 0 until image.height) image.setRGB(x, y, random.nextInt())
        val jpeg = java.io.ByteArrayOutputStream().let {
            javax.imageio.ImageIO.write(image, "jpg", it)
            it.toByteArray()
        }
        assertTrue(jpeg.size in 2001..MAX_JPEG)
        // A grant can rotate or the socket can be busy between fragments.
        // Feed a continuous camera cadence, including through renewals. Both
        // live viewers must make repeated progress and idle viewers must see
        // nothing, even when pictures arrive after Stop.
        fun stream(first: Boolean, second: Boolean, count: Int = 2) {
            val start = pictures.clone()
            val active = booleanArrayOf(first, second)
            val since = SystemClock.elapsedRealtime()
            var next = since
            repeat(300) {
                val now = SystemClock.elapsedRealtime()
                if (now >= next) {
                    camera.frame!!.invoke(jpeg.clone(), now)
                    next = now + 250
                }
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
                for (i in active.indices) if (!active[i]) assertEquals(start[i], pictures[i])
                if (active.indices.all { !active[it] || pictures[it] - start[it] >= count }) return
                Thread.sleep(25)
            }
            fail("Missing video. Requests=" + active.toList() + " frames=" +
                active.indices.map { pictures[it] - start[it] } + " states=" + viewers.map { it.videoStatus })
        }
        watcher.toggleVideo()
        until { camera.frame != null }
        assertFalse(mic.forwarding)
        listener.toggleListening()
        until { mic.forwarding }
        owner.capture(tone(), SystemClock.elapsedRealtime())
        stream(false, true)
        until { heard[0] == 1 }
        assertEquals(0, heard[1])
        assertEquals(0, pictures[0])

        val options = SoundOptions(-24, 200, 2)
        watcher.settings(true, options)
        until { watcher.audio.options == options && listener.audio.options == options }
        listener.toggleVideo()
        until { owner.subscribers.all { "Video" in it.summary } }
        stream(true, true, count = 4)
        assertEquals(1, camera.opens)
        assertTrue(viewers.all { it.power == MonitorPower(73, false) })
        assertTrue(listener.report.takePower())
        assertFalse(watcher.report.takePower())
        assertTrue(visible.all { it })
        watcher.toggleVideo()
        assertFalse(visible[1])
        until { "Video" !in owner.subscribers[1].summary }
        stream(true, false)
        listener.toggleVideo()
        until { camera.frame == null }
        assertTrue(mic.forwarding)
        watcher.toggleVideo()
        until { camera.frame != null }
        owner.revoke(0)
        until { ended[0].isNotEmpty() && owner.subscribers.size == 1 }
        assertFalse(mic.forwarding)
        assertFalse(visible[0])
        assertEquals("", store.trusted)
        assertEquals(watcher.localKey, store.pinned(1))
        assertTrue(watcher.connected)
        stream(false, true)
        owner.stop()
        assertNull(camera.frame)
        until { ended[1] == "Monitor stopped." }
        assertFalse(visible[1])
        assertEquals(0, watcher.reconnects)
    }
}
