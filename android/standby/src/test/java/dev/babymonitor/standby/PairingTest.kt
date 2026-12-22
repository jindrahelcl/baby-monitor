package dev.babymonitor.standby

import android.os.Looper
import okhttp3.*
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

    @Test fun standalonePairing() {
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
            val loopback = object : WebSocket.Factory {
                override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
                    assertEquals("https", request.url.scheme)
                    val req = request.newBuilder().url("wss://127.0.0.1:" + port + request.url.encodedPath).build()
                    return net.newWebSocket(req, listener)
                }
            }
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
            assertEquals(second.key, monitorStore.trusted)
            owner.stop()
            until { ended == "Standby ended." }
            val restarted = Link(monitorStore.read()!!, "", first, monitorStore, {}, {}, loopback)
            restarted.start()
            until { restarted.ready }
            val returning = Link(subStore.read()!!, "", second, subStore, {}, { ended = it }, loopback)
            returning.start()
            until { returning.connected }
            // Replace the real loopback socket while the monitor service is
            // active. The Android subscriber can rejoin without pairing.
            restarted.networkChanged()
            until { restarted.ready && !returning.connected }
            assertEquals(1, restarted.reconnects)
            val afterSwitch = Link(subStore.read()!!, "", second, subStore, {}, {}, loopback)
            afterSwitch.start()
            until { afterSwitch.connected }
            restarted.revoke()
            until { restarted.trusted.isEmpty() && subStore.read() == null }
            restarted.stop()
        } finally {
            http?.dispatcher?.cancelAll()
            fixture.destroy()
            if (!fixture.waitFor(3, TimeUnit.SECONDS)) fixture.destroyForcibly()
        }
    }
}
