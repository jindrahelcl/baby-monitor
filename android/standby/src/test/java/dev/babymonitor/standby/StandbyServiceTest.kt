package dev.babymonitor.standby

import android.app.Service
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.media.AudioManager
import android.net.ConnectivityManager
import android.os.Looper
import android.os.PowerManager
import android.view.View
import android.view.ViewGroup
import android.view.MotionEvent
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
import org.robolectric.shadows.ShadowAudioTrack
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowPowerManager
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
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

    @Test fun incompatibleRelayStopsBeforeSendingCredentials() {
        val controller = Robolectric.buildService(StandbyService::class.java).create()
        val service = controller.get()
        val socket = start(service, nonce())
        socket.receive("challenge", "nonce" to nonce(), "protocol" to "2")
        assertTrue(socket.sent.isEmpty())
        assertNull(service.link)
        assertTrue(service.result.contains("Incompatible"))
        controller.destroy()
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

    private fun View.findViewWithContentDescription(value: String): View? {
        if (contentDescription == value) return this
        if (this is ViewGroup) for (index in 0 until childCount) {
            getChildAt(index).findViewWithContentDescription(value)?.let { return it }
        }
        return null
    }

    private fun View.labels(): List<TextView> = when (this) {
        is ViewGroup -> (0 until childCount).flatMap { getChildAt(it).labels() }
        is TextView -> listOf(this)
        else -> emptyList()
    }

    @Test fun pairListenerShowsACodeWithTwoExistingDevicesAndExplainsOldPiLimit() {
        val controller = Robolectric.buildService(StandbyService::class.java).create()
        val service = controller.get()
        val app = shadowOf(service.application)
        val second = phone()
        val store = Store(service)
        store.save(config)
        store.pin(0, subscriber.key)
        store.pin(1, second.key)
        store.rename(1, second.key, "Laptop")
        app.setComponentNameAndServiceForBindService(ComponentName(service, StandbyService::class.java),
            service.onBind(Intent()))
        service.start(config, "", owner, transport, pairing = true)
        service.onStartCommand(app.nextStartedService, 0, 1)
        Robolectric.buildActivity(StandbyActivity::class.java).setup().use { activity ->
            val main = shadowOf(Looper.getMainLooper())
            main.idle()
            val root = activity.get().window.decorView
            fun ready(socket: Socket, expanded: Boolean) {
                socket.receive("challenge", "nonce" to nonce(), "release" to "0.9")
                socket.receive("ready", "session" to nonce(), "key" to subscriber.key,
                    "multi" to "2", "key2" to second.key, "roster" to if (expanded) "1" else "")
            }
            val old = sockets.single()
            ready(old, false)
            assertTrue(root.labels().any { it.text.startsWith("Update the Pi") })
            assertFalse(root.labels().any { it.text == "Connection test" })
            assertEquals(1, old.sent.size)
            service.link!!.stop()
            service.start(config, "", owner, transport, pairing = true)
            // Binding the activity can also enqueue a service intent.
            val start = generateSequence { app.nextStartedService }.first { it.action == StandbyService.START }
            service.onStartCommand(start, 0, 2)
            main.idle()
            assertEquals(2, sockets.size)
            val next = sockets.last()
            ready(next, true)
            assertEquals("invite", next.sent.last().getString("type"))
            assertNull(service.link!!.audio.input)
            assertNull(service.link!!.camera)
            next.receive("invite", "ticket" to nonce())
            assertNotNull(root.findViewWithContentDescription("Private listener invitation"))
            next.receive("expired")
            root.findViewWithContentDescription("Settings")!!.performClick()
            val panel = org.robolectric.shadows.ShadowDialog.getLatestDialog()
            val row = panel.window!!.decorView.labels().single { it.text == "Pair a listener" }
            (row.parent as View).performClick()
            assertEquals(2, next.sent.count { it.getString("type") == "invite" })
            next.receive("invite", "ticket" to nonce())
            assertNotNull(root.findViewWithContentDescription("Private listener invitation"))
            assertEquals("Laptop", store.name(1, second.key))
            assertEquals(subscriber.key, store.pinned(0))
            service.link!!.stop()
        }
        controller.destroy()
    }

    @Test fun savingWithoutAConnectionRequiresApprovalForThisInvitationAndListener() {
        val store = Store(org.robolectric.RuntimeEnvironment.getApplication(), "approval")
        val guest = config.copy(role = SUB)
        val ticket = nonce()
        for ((key, code) in listOf(subscriber.key to nonce(), phone().key to ticket)) {
            var finished = false
            val link = Link(guest, ticket, subscriber, store, {}, { finished = true }, transport)
            link.start()
            val socket = sockets.last()
            socket.receive("challenge", "nonce" to nonce())
            socket.receive("waiting")
            socket.receive("paired", "signature" to owner.sign("paired", key, code))
            assertTrue(finished)
            assertNull(store.read())
            assertFalse(link.connected || link.watch.armed)
        }
    }

    @Test fun failedLookupTriesOnlyTheSameNameOnTheCurrentNetwork() {
        val lookups = mutableListOf<String>()
        val address = InetAddress.getLoopbackAddress()
        val system = object : okhttp3.Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                lookups.add(hostname)
                if (lookups.size == 1) throw UnknownHostException()
                return listOf(address)
            }
        }
        val dns = StandbyDns(system) { name -> lookups.add(name); listOf(address) }
        assertEquals(listOf(address), dns.lookup(config.host))
        assertEquals(listOf(config.host, config.host), lookups)
        assertEquals(listOf(address), dns.lookup(config.host))
        assertEquals(3, lookups.size)
    }

    @Test fun failedDnsKeepsTheScannedHostAndOnlyATapSendsTheUnusedCode() {
        val controller = Robolectric.buildService(StandbyService::class.java).create()
        val service = controller.get()
        val app = shadowOf(service.application)
        val scan = Scan.parse("BM1|monitor|relay.example.org|" + nonce(), owner.key)
        service.start(scan.config, scan.ticket, owner, transport)
        service.onStartCommand(app.nextStartedService, 0, 1)
        val old = sockets.single()
        assertEquals(scan.config.host, old.request().url.host)
        app.setComponentNameAndServiceForBindService(ComponentName(service, StandbyService::class.java),
            service.onBind(Intent()))
        app.grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        Robolectric.buildActivity(StandbyActivity::class.java).setup().use {
            val main = shadowOf(Looper.getMainLooper())
            main.idle()
            old.listener.onFailure(old, UnknownHostException("private detail"), null)
            main.idleFor(Duration.ofSeconds(25))
            assertNull(Store(service).read())
            assertNull(service.link)
            assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld)
            assertEquals(1, sockets.size)
            assertTrue(old.sent.isEmpty())
            val labels = it.get().window.decorView.labels()
            assertTrue(labels.any { v -> v.text == scan.config.host })
            assertFalse(labels.any { v -> "private detail" in v.text || scan.ticket in v.text })
            labels.filterIsInstance<Button>().single { v -> v.text == "Retry" }.performClick()
            val command = generateSequence { app.nextStartedService }.first { cmd -> cmd.action == StandbyService.START }
            assertNull(command.extras)
            service.onStartCommand(command, 0, 2)
            assertNull(service.retryConfig)
            assertEquals(2, sockets.size)
            val fresh = sockets.last()
            assertEquals(old.request().url, fresh.request().url)
            old.receive("challenge", "nonce" to nonce())
            assertTrue(old.sent.isEmpty())
            // A newly enrolled monitor has no approved subscriber yet.
            fresh.receive("challenge", "nonce" to nonce())
            assertEquals(scan.ticket, fresh.sent.single().getString("ticket"))
            assertNull(Store(service).read())
            fresh.receive("ready", "session" to nonce(), "key" to "")
            assertEquals(scan.config, Store(service).read())
            assertTrue(service.link?.ready == true)
            assertTrue(service.link?.trusted.isNullOrEmpty())
            service.link!!.stop()
        }
        controller.destroy()
    }

    @Test fun retryCannotExtendSetupOrRepeatAuthentication() {
        val controller = Robolectric.buildService(StandbyService::class.java).create()
        val service = controller.get()
        val main = shadowOf(Looper.getMainLooper())
        fun failDns(socket: Socket) {
            socket.listener.onFailure(socket, UnknownHostException(), null)
            main.idle()
        }
        failDns(start(service, nonce()))
        main.idleFor(Duration.ofMinutes(4))
        service.retrySetup()
        service.onStartCommand(shadowOf(service.application).nextStartedService, 0, 2)
        failDns(sockets.last())
        assertEquals(config, service.retryConfig)
        main.idleFor(Duration.ofSeconds(61))
        assertNull(service.retryConfig)
        service.retrySetup()
        assertFalse(service.starting)
        sockets.clear()
        val sent = start(service, nonce())
        sent.receive("challenge", "nonce" to nonce())
        failDns(sent)
        assertNull(service.retryConfig)
        assertNull(Store(service).read())
        sockets.clear()
        failDns(start(service, nonce()))
        service.discardRetry()
        service.retrySetup()
        assertFalse(service.starting)
        assertNull(service.retryConfig)
        controller.destroy()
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
            assertFalse(labels.any { v -> v.text.startsWith("Verified while") })
            it.get().window.decorView.findViewWithContentDescription("Settings")!!.performClick()
            val panel = org.robolectric.shadows.ShadowDialog.getLatestDialog()
            val row = panel.window!!.decorView.labels().single { v -> v.text == "Connection details" }
            (row.parent as View).performClick()
            val dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
            assertTrue(shadowOf(dialog).message.toString().contains("Verified while screen off · 65"))
            dialog.dismiss()
            labels.filterIsInstance<Button>().single { v -> v.text == "End test" }.performClick()
            assertNotNull(service.link)
            org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
                .getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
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
        assertFalse(next.sent.any { it.getString("type") == "stop" })
        assertNull(service.link)
        assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld)
        // Android may recreate the process after a reboot. Saved pairing
        // must never be treated as an instruction to reopen a sensor.
        val restarted = Robolectric.buildService(StandbyService::class.java).create()
        for (command in listOf(null, Intent(StandbyService.START))) {
            assertEquals(Service.START_NOT_STICKY, restarted.get().onStartCommand(command, 0, 3))
            assertNull(restarted.get().link)
        }
        restarted.destroy()
    }

    private class Alarm : AlarmOutput {
        var pulses = 0
        var playing = false
        var checkResult = "Alarm volume 4/7"
        override fun check(options: AlarmOptions) = checkResult
        override fun play(options: AlarmOptions): String {
            pulses++
            playing = true
            return ""
        }
        override fun stop() { playing = false }
    }

    private val monitorRun = nonce()
    private fun Socket.subscribe(): Pair<String, String> {
        receive("challenge", "nonce" to nonce())
        val channel = nonce()
        assertEquals(if (sockets.size == 1) "" else "1", sent.single().optString("resume"))
        val seq = sockets.size.toString()
        receive("joined", "key" to owner.key, "session" to channel, "run" to monitorRun,
            "sequence" to seq, "signature" to owner.sign("run", monitorRun, seq, channel))
        val n = sent.last().getString("nonce")
        receive("reply", "nonce" to n, "signature" to owner.sign("reply", channel, n))
        return Pair(channel, n)
    }

    private fun subscriberService(service: StandbyService, alarm: Alarm): Link {
        val sub = Config(SUB, config.host, owner.key)
        service.start(sub, "", subscriber, transport, alarmOutput = alarm)
        val command = shadowOf(service.application).nextStartedService
        service.onStartCommand(command, 0, 1)
        sockets.single().subscribe()
        return service.link!!
    }

    @Test fun listenerPressSurvivesRedrawAndVideoDoesNotMoveTheControls() {
        val controller = Robolectric.buildService(StandbyService::class.java).create()
        val service = controller.get()
        val app = shadowOf(service.application)
        app.setComponentNameAndServiceForBindService(ComponentName(service, StandbyService::class.java),
            service.onBind(Intent()))
        service.start(config.copy(role = SUB), "", subscriber, transport, alarmOutput = Alarm())
        service.onStartCommand(app.nextStartedService, 0, 1)
        val link = service.link!!
        val socket = sockets.single()
        val channel = nonce()
        socket.receive("challenge", "nonce" to nonce(), "release" to "0.9")
        socket.receive("joined", "key" to owner.key, "session" to channel, "audio" to AUDIO,
            "sound" to SOUND, "video" to VIDEO, "peerRelease" to "0.9")
        val n = socket.sent.last().getString("nonce")
        val token = nonce()
        val report = "-35,400,10,0,0,0,-96"
        socket.receive("reply", "nonce" to n, "permit" to token, "mic" to "ok", "source" to "",
            "sound" to report, "camera" to "idle", "image" to "",
            "signature" to owner.sign("reply", channel, n, "", "ok", token, "", "idle,0", report, "", "idle", ""))
        assertTrue(link.connected && link.watch.armed)
        Robolectric.buildActivity(StandbyActivity::class.java).setup().use { activity ->
            val main = shadowOf(Looper.getMainLooper())
            main.idle()
            val root = activity.get().window.decorView
            fun button(label: String) = root.labels().filterIsInstance<Button>().single { it.text == label }
            val hold = button("Hold to listen")
            fun press(action: Int) {
                val event = MotionEvent.obtain(0, 0, action, 10f, 10f, 0)
                try { hold.dispatchTouchEvent(event) } finally { event.recycle() }
            }
            for (end in listOf(MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL)) {
                press(MotionEvent.ACTION_DOWN)
                assertEquals(SoundMode.LIVE, link.audio.mode)
                service.observer?.invoke()
                assertSame(hold, button("Release to return"))
                press(end)
                assertEquals(SoundMode.AUTO, link.audio.mode)
            }
            val point = IntArray(2)
            hold.getLocationInWindow(point)
            button("Watch video").performClick()
            main.idle()
            assertTrue(link.watching)
            val frame = android.graphics.Bitmap.createBitmap(480, 1280, android.graphics.Bitmap.Config.RGB_565)
            checkNotNull(link.onVideo).invoke(frame)
            main.idle()
            val here = IntArray(2)
            hold.getLocationInWindow(here)
            assertArrayEquals(point, here)
            root.findViewWithContentDescription("Full screen")!!.performClick()
            root.findViewWithContentDescription("Exit full screen")!!.performClick()
            root.findViewWithContentDescription("Hide video")!!.performClick()
            assertFalse(link.watching)
            fun pick(row: String, option: String) {
                (root.labels().single { it.text == row }.parent as View).performClick()
                val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog()
                val choice = dialog.window!!.decorView.labels().single { it.text == option }
                if (choice is Button) choice.performClick() else (choice.parent as View).performClick()
                main.idle()
            }
            pick("Listen on sound", "Live audio")
            assertEquals(SoundMode.LIVE, link.audio.mode)
            button("Listen on sound").performClick()
            assertEquals(SoundMode.AUTO, link.audio.mode)
            pick("Connection alarm", "30 s")
            assertEquals(30, link.watch.options.delay)
            org.robolectric.shadows.ShadowDialog.getLatestDialog().dismiss()
            main.idle()
            press(MotionEvent.ACTION_DOWN)
            activity.pause()
            assertEquals(SoundMode.AUTO, link.audio.mode)
            activity.resume()
            assertTrue(link.watch.armed)
        }
        link.stop()
        controller.destroy()
    }

    @Test fun soundAlertsWhileLockedPulseOncePerEventWithoutStartingPlayback() {
        val controller = Robolectric.buildService(StandbyService::class.java).create()
        val service = controller.get()
        val alarm = Alarm()
        service.start(Config(SUB, config.host, owner.key), "", subscriber, transport, alarmOutput = alarm)
        service.onStartCommand(shadowOf(service.application).nextStartedService, 0, 1)
        val socket = sockets.single()
        val channel = nonce()
        socket.receive("challenge", "nonce" to nonce())
        socket.receive("joined", "key" to owner.key, "session" to channel, "audio" to AUDIO, "sound" to SOUND)
        val link = service.link!!
        fun reply(request: String): String {
            val probe = socket.sent.last()
            assertEquals(request, probe.getString("sound"))
            val listen = probe.getString("listen")
            assertEquals(request == "auto,0", listen.isNotEmpty())
            val n = probe.getString("nonce")
            val permit = nonce()
            val report = "-35,400,10,0,0,0,-96"
            socket.receive("reply", "nonce" to n, "permit" to permit, "mic" to "ok", "source" to "",
                "sound" to report, "signature" to owner.sign("reply", channel, n, listen, "ok", permit, "", request, report))
            return n
        }
        assertFalse(link.watch.armed)
        reply("idle,0")
        assertTrue(link.watch.armed)
        reply("auto,0")
        link.select(SoundMode.NOTIFY)
        val n = reply("notify,0")
        shadowOf(service.getSystemService(PowerManager::class.java)!!).setIsInteractive(false)
        fun event(index: String, state: String) {
            val report = "-35,400,10,$state,0,-96"
            socket.receive("sound", "nonce" to n, "index" to index, "sound" to report,
                "signature" to owner.sign("sound", channel, n, index, report))
        }
        event("1", "1,1")
        event("2", "1,1")
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1200))
        assertEquals(1, alarm.pulses)
        assertFalse(alarm.playing)
        event("3", "1,0")
        event("4", "2,1")
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        assertEquals(2, alarm.pulses)
        assertFalse(link.audio.listening)
        assertFalse(link.watch.ringing)
        link.stop()
        controller.destroy()
    }

    @Test fun subscriberAlarmRepeatsWhileLockedAndRearmsAfterVerifiedRecovery() {
        val controller = Robolectric.buildService(StandbyService::class.java).create()
        val service = controller.get()
        val alarm = Alarm()
        val link = subscriberService(service, alarm)
        val main = shadowOf(Looper.getMainLooper())
        assertTrue(link.watch.armed)
        shadowOf(service.getSystemService(PowerManager::class.java)!!).setIsInteractive(false)
        sockets.last().drop()
        main.idleFor(Duration.ofSeconds(14))
        assertEquals(0, alarm.pulses)
        main.idleFor(Duration.ofSeconds(1))
        assertEquals(1, alarm.pulses)
        val notifications = shadowOf(service.getSystemService(NotificationManager::class.java)!!)
        val note = notifications.getNotification(1)
        val action = note.actions.single { it.title == "Silence" }
        val silence = shadowOf(action.actionIntent).savedIntent
        main.idleFor(Duration.ofMillis(3500))
        assertEquals(2, alarm.pulses)
        service.onStartCommand(silence, 0, 2)
        assertFalse(alarm.playing)
        assertTrue(link.watch.acknowledged)
        main.idleFor(Duration.ofSeconds(7))
        assertEquals(2, alarm.pulses)
        assertTrue(link.reconnects > 1)
        sockets.last().subscribe()
        assertTrue(link.watch.recovered)
        assertEquals(1, link.report.alarms)
        assertEquals(1, link.report.recovered)
        assertEquals(25500L, link.report.lastRecovery)
        assertEquals(0, link.report.missed)
        assertFalse(link.watch.acknowledged)
        sockets.last().drop()
        main.idleFor(Duration.ofSeconds(15))
        assertTrue(alarm.playing)
        service.onStartCommand(silence, 0, 3)
        assertTrue(alarm.playing) // A previous incident cannot silence a new one.
        link.stop()
        assertFalse(alarm.playing)
        assertNull(service.link)
        assertTrue(service.sessionReport.contains("Loss alarms attempted · 2"))
        assertFalse(service.sessionReport.contains(config.host))
        controller.destroy()
    }

    @Test fun bedtimeAndVolumeChangesRemainVisibleAndRecoveryIsOptIn() {
        val controller = Robolectric.buildService(StandbyService::class.java).create()
        val service = controller.get()
        val alarm = Alarm()
        val link = subscriberService(service, alarm)
        service.configure(AlarmOptions(recovery = true))
        assertTrue(link.watch.armed)
        val clock = shadowOf(Looper.getMainLooper())
        shadowOf(service.getSystemService(PowerManager::class.java)!!).setIsInteractive(false)
        alarm.checkResult = "DND · Total silence"
        sockets.last().drop()
        clock.idleFor(Duration.ofSeconds(5))
        assertEquals(alarm.checkResult, service.settings)
        alarm.checkResult = "Alarm volume is muted"
        clock.idleFor(Duration.ofSeconds(10))
        assertEquals(alarm.checkResult, service.settings)
        assertTrue(link.report.settingsChanges >= 2)
        assertEquals(1, alarm.pulses)
        service.acknowledge()
        sockets.last().subscribe()
        assertTrue(link.watch.recovered)
        assertEquals(2, alarm.pulses)
        clock.idleFor(Duration.ofSeconds(2))
        assertEquals(2, alarm.pulses)
        link.stop()
        controller.destroy()
    }

    @Test fun anUnconfirmedStopCannotDisableTheAlarm() {
        val controller = Robolectric.buildService(StandbyService::class.java).create()
        val alarm = Alarm()
        val link = subscriberService(controller.get(), alarm)
        assertTrue(link.watch.armed)
        sockets.single().receive("ended")
        assertTrue(link.terminal)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(15))
        assertEquals(1, alarm.pulses)
        assertEquals(Failure.UNCONFIRMED, link.watch.failure)
        assertEquals(1, sockets.size)
        link.stop()
        controller.destroy()
    }

    @Test fun alarmSoundUsesAndReleasesAlarmFocusWithoutChangingVolume() {
        val controller = Robolectric.buildService(StandbyService::class.java).create()
        val service = controller.get()
        val manager = service.getSystemService(AudioManager::class.java)!!
        val player = AlarmPulse(service)
        val options = AlarmOptions(vibrate = false)
        val system = shadowOf(manager)
        system.setStreamVolume(0)
        assertTrue(player.check(options).contains("volume is muted"))
        system.setStreamVolume(4)
        system.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        val writes = mutableListOf<ByteArray>()
        val capture = ShadowAudioTrack.OnAudioDataWrittenListener { _, data, format ->
            assertEquals(16000, format.sampleRate)
            writes.add(data)
        }
        ShadowAudioTrack.addAudioDataListener(capture)
        try {
            repeat(2) {
                assertEquals("", player.play(options))
                player.stop()
            }
        } finally {
            ShadowAudioTrack.removeAudioDataListener(capture)
        }
        assertEquals(2, writes.size)
        assertArrayEquals(writes[0], writes[1])
        assertEquals(25600, writes.first().size)
        assertTrue(writes.first().take(9600).any { it.toInt() != 0 })
        assertTrue(writes.first().slice(9600 until 12800).all { it.toInt() == 0 })
        assertTrue(writes.first().drop(12800).any { it.toInt() != 0 })
        val focus = system.lastAbandonedAudioFocusRequest
        assertEquals(android.media.AudioAttributes.USAGE_ALARM, focus.audioAttributes.usage)
        assertEquals(4, manager.getStreamVolume(AudioManager.STREAM_ALARM))
        system.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        assertEquals("Audio focus unavailable", player.play(options))
        player.stop()
        controller.destroy()
    }

    @Test fun delayedTestUsesTheSameOutputAndCannotRunOnTheMonitor() {
        val controller = Robolectric.buildService(StandbyService::class.java).create()
        val service = controller.get()
        val alarm = Alarm()
        val link = subscriberService(service, alarm)
        val main = shadowOf(Looper.getMainLooper())
        service.disarm()
        service.testAlarm()
        main.idleFor(Duration.ofSeconds(4))
        assertEquals(0, alarm.pulses)
        main.idleFor(Duration.ofSeconds(1))
        assertTrue(alarm.playing)
        service.acknowledge()
        assertFalse(alarm.playing)
        assertFalse(link.watch.armed)
        link.stop()
        sockets.clear()
        start(service).login()
        service.testAlarm()
        assertFalse(service.link!!.watch.testing)
        assertFalse(service.link!!.armAlarm())
        main.idleFor(Duration.ofSeconds(20))
        assertEquals(1, alarm.pulses)
        controller.destroy()
    }
}
