package dev.babymonitor.standby

import android.app.Service
import android.content.ComponentName
import android.content.Intent
import android.net.ConnectivityManager
import android.os.Looper
import android.os.PowerManager
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config as TestSdk
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowPowerManager
import java.io.IOException
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@TestSdk(sdk = [26, 37])
class StandbyServiceTest {
    private val owner = phone()
    private val subscriber = phone()
    private val config = Config(MONITOR, "monitor.example.com", owner.key)
    private val sockets = mutableListOf<Socket>()
    private val transport = object : WebSocket.Factory {
        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket =
            Socket(request, listener).also { sockets.add(it) }
    }

    private class Socket(private val req: Request, val listener: WebSocketListener) : WebSocket {
        var closed = false
        val sent = mutableListOf<JSONObject>()
        override fun request() = req
        override fun queueSize() = 0L
        override fun send(text: String): Boolean {
            sent.add(JSONObject(text))
            return !closed
        }
        override fun send(bytes: ByteString) = false
        override fun close(code: Int, reason: String?): Boolean {
            closed = true
            return true
        }
        override fun cancel() { closed = true }

        fun receive(kind: String, vararg fields: Pair<String, String>) {
            listener.onMessage(this, packet(kind, *fields))
            shadowOf(Looper.getMainLooper()).idle()
        }

        fun drop() {
            listener.onFailure(this, IOException("Offline"), null)
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private fun start(service: StandbyService, ticket: String = ""): Socket {
        Store(service).trusted = subscriber.key
        service.start(config, ticket, owner, transport)
        val command = shadowOf(service.application).nextStartedService
        assertEquals(StandbyService.START, command.action)
        assertNull(command.extras)
        assertEquals(Service.START_NOT_STICKY, service.onStartCommand(command, 0, 1))
        return sockets.single()
    }

    private fun Socket.login(ticket: String = ""): String {
        receive("challenge", "nonce" to nonce())
        assertEquals(ticket, sent.single().getString("ticket"))
        val session = nonce()
        receive("ready", "session" to session, "key" to subscriber.key)
        receive("joined", "key" to subscriber.key)
        return session
    }

    private fun Socket.checkReply(session: String) {
        val n = nonce()
        receive("probe", "nonce" to n, "signature" to subscriber.sign("probe", session, n))
        assertEquals("reply", sent.last().getString("type"))
        Identity.verify(owner.key, sent.last().getString("signature"), "reply", session, n)
    }

    private fun Socket.handoff(order: Int, ticket: String = ""): String {
        val channel = nonce()
        receive("challenge", "nonce" to nonce(), "channel" to channel)
        val auth = sent.single()
        assertEquals(ticket, auth.getString("ticket"))
        assertEquals(order.toString(), auth.getString("sequence"))
        val run = checkedNonce(auth.getString("run"))
        Identity.verify(owner.key, auth.getString("runProof"), "run", run, order.toString(), channel)
        receive("ready", "session" to channel, "key" to subscriber.key)
        receive("joined", "key" to subscriber.key)
        checkReply(channel)
        return run
    }

    @Test fun changingNetworksWhileLockedPreservesOnlyTheLocallyStartedRun() {
        val controller = Robolectric.buildService(StandbyService::class.java).create()
        val service = controller.get()
        val manager = shadowOf(service.getSystemService(ConnectivityManager::class.java)!!)
        val ticket = nonce()
        val wifi = ShadowNetwork.newInstance(901)
        val mobile = ShadowNetwork.newInstance(902)
        val old = start(service, ticket)
        val callback = manager.networkCallbacks.single()
        callback.onAvailable(wifi)
        callback.onAvailable(mobile)
        assertEquals(1, sockets.size) // Never retry an enrollment.
        val run = old.handoff(0, ticket)
        shadowOf(service.getSystemService(PowerManager::class.java)!!).setIsInteractive(false)
        callback.onAvailable(mobile)
        assertFalse(old.closed)
        callback.onAvailable(wifi)
        assertTrue(old.closed)
        assertEquals(2, sockets.size)
        old.drop()
        assertEquals(run, sockets.last().handoff(1))
        sockets.last().drop()
        callback.onLost(wifi)
        callback.onAvailable(mobile)
        assertEquals(run, sockets.last().handoff(2))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        assertEquals(3, sockets.size)
        assertEquals(2, service.screenOffProofs)
        service.link!!.stop()
        assertFalse(manager.networkCallbacks.contains(callback))
        callback.onAvailable(wifi)
        assertEquals(3, sockets.size)
        sockets.clear()
        assertNotEquals(run, start(service).handoff(0))
        controller.destroy()
    }

    @Test fun monitorRefusesADifferentChannelAfterAuthentication() {
        val controller = Robolectric.buildService(StandbyService::class.java).create()
        val service = controller.get()
        val socket = start(service)
        socket.receive("challenge", "nonce" to nonce(), "channel" to nonce())
        socket.receive("ready", "session" to nonce(), "key" to subscriber.key)
        assertNull(service.link)
        assertTrue(socket.closed)
        controller.destroy()
    }

    private fun View.labels(): List<TextView> = when (this) {
        is ViewGroup -> (0 until childCount).flatMap { getChildAt(it).labels() }
        is TextView -> listOf(this)
        else -> emptyList()
    }

    @Test fun lockAndRecreateActivityWithoutInterruptingTheLink() {
        val controller = Robolectric.buildService(StandbyService::class.java).create()
        val service = controller.get()
        val app = shadowOf(service.application)
        app.setComponentNameAndServiceForBindService(ComponentName(service, StandbyService::class.java),
            service.onBind(Intent()))
        val socket = start(service)
        val session = socket.login()
        val wake = ShadowPowerManager.getLatestWakeLock()
        assertTrue(wake.isHeld)
        assertNotNull(shadowOf(service).lastForegroundNotification)
        val screen = shadowOf(service.getSystemService(PowerManager::class.java)!!)
        Robolectric.buildActivity(StandbyActivity::class.java).setup().use {
            shadowOf(Looper.getMainLooper()).idle()
            assertNotNull(service.observer)
            socket.checkReply(session)
            assertEquals(0, service.screenOffProofs)
        }
        assertNull(service.observer)
        screen.setIsInteractive(false)
        repeat(65) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
            socket.checkReply(session)
        }
        assertEquals(65, service.screenOffProofs)
        assertFalse(socket.closed)
        screen.setIsInteractive(true)
        Robolectric.buildActivity(StandbyActivity::class.java).setup().use {
            shadowOf(Looper.getMainLooper()).idle()
            val labels = it.get().window.decorView.labels()
            assertTrue(labels.any { v -> v.text == "Verified while screen off · 65" })
            labels.filterIsInstance<Button>().single { v -> v.text == "Stop standby" }.performClick()
        }
        assertNull(service.link)
        assertEquals("stop", socket.sent.last().getString("type"))
        assertTrue(socket.closed)
        assertFalse(wake.isHeld)
        controller.destroy()
    }

    @Test fun retryAfterLossUsesFreshSessionAndStopCancelsBackoff() {
        val controller = Robolectric.buildService(StandbyService::class.java).create()
        val service = controller.get()
        val ticket = nonce()
        val old = start(service, ticket)
        old.login(ticket)
        old.drop()
        assertFalse(service.link!!.ready)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals(2, sockets.size)
        // A server can still be waiting for the old socket to time out.
        val busy = sockets.last()
        busy.receive("challenge", "nonce" to nonce())
        assertEquals("", busy.sent.single().getString("ticket"))
        busy.listener.onClosing(busy, 1013, "")
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals(2, sockets.size)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals(3, sockets.size)
        val fresh = sockets.last()
        val session = fresh.login()
        old.receive("revoked")
        assertEquals(subscriber.key, Store(service).trusted)
        fresh.checkReply(session)
        fresh.drop()
        val action = shadowOf(service).lastForegroundNotification.actions.single()
        val stop = shadowOf(action.actionIntent).savedIntent
        assertEquals(StandbyService.STOP, stop.action)
        assertEquals(StandbyService::class.java.name, stop.component!!.className)
        service.onStartCommand(stop, 0, 2)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(6))
        assertEquals(3, sockets.size)
        assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld)
        assertNull(service.link)
        controller.destroy()
    }

    @Test fun noRestartFromIntentOrFailedEnrollment() {
        val controller = Robolectric.buildService(StandbyService::class.java).create()
        val service = controller.get()
        for (intent in listOf(null, Intent(StandbyService.START), Intent(StandbyService.STOP))) {
            assertEquals(Service.START_NOT_STICKY, service.onStartCommand(intent, 0, 1))
            assertNull(service.link)
        }
        start(service, nonce()).drop()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(1))
        assertNull(service.link)
        assertEquals(1, sockets.size)
        assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld)
        controller.destroy()
    }

    @Test fun badSignatureStopsWithoutRetry() {
        val controller = Robolectric.buildService(StandbyService::class.java).create()
        val service = controller.get()
        val socket = start(service)
        socket.login()
        socket.receive("probe", "nonce" to nonce(), "signature" to subscriber.sign("wrong"))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(1))
        assertNull(service.link)
        assertEquals(1, sockets.size)
        assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld)
        controller.destroy()
    }

    @Test fun policyRejectionAndDestructionDoNotRestartTheMonitor() {
        val controller = Robolectric.buildService(StandbyService::class.java).create()
        val service = controller.get()
        val socket = start(service)
        socket.login()
        socket.listener.onClosing(socket, 1008, "")
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(1))
        assertNull(service.link)
        assertEquals(1, sockets.size)
        assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld)
        sockets.clear()
        val next = start(service)
        next.login()
        controller.destroy()
        assertTrue(next.closed)
        assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld)
    }
}
