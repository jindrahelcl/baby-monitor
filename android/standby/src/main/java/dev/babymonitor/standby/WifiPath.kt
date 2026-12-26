package dev.babymonitor.standby

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.*
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Semaphore
import kotlin.concurrent.thread

internal interface DirectNetwork {
    fun listen(accept: (DirectChannel) -> Unit, available: (Boolean) -> Unit)
    fun find(done: (DirectChannel?) -> Unit)
    fun close()
}

// A discovery response is untrusted. Never use it to contact an internet
// address or a different interface, even if mobile data is the default.
internal fun onLink(local: InetAddress, prefix: Int, remote: InetAddress): Boolean {
    if (local !is Inet4Address || remote !is Inet4Address || local == remote || prefix !in 1..30 ||
        remote.isLoopbackAddress || remote.isMulticastAddress || remote.isAnyLocalAddress) return false
    val a = local.address
    val b = remote.address
    return (0 until prefix).all { bit ->
        (a[bit / 8].toInt() xor b[bit / 8].toInt()) and (128 shr (bit % 8)) == 0
    }
}

@Suppress("DEPRECATION")
internal class WifiPath private constructor(
    private val cm: ConnectivityManager,
    private val nsd: NsdManager,
    private val config: Config,
    private val id: Identity,
    private val store: Store
) : DirectNetwork {
    companion object {
        private const val TYPE = "_babymon._tcp"
        fun create(context: Context, config: Config, id: Identity, store: Store): WifiPath? {
            if (Build.VERSION.SDK_INT >= 37 &&
                context.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED)
                return null
            return WifiPath(context.getSystemService(ConnectivityManager::class.java) ?: return null,
                context.getSystemService(NsdManager::class.java) ?: return null, config, id, store)
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var registration: NsdManager.RegistrationListener? = null
    private var discovery: NsdManager.DiscoveryListener? = null
    private var listener: ServerSocket? = null
    private var connecting: Socket? = null
    private val handshakes = Semaphore(3)
    private var generation = 0L
    private var selected: Network? = null
    private var address: LinkAddress? = null

    private fun observe(change: (Network?, LinkAddress?) -> Unit) {
        val wifi = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
        val observer = object : ConnectivityManager.NetworkCallback() {
            override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) {
                if (callback !== this) return
                val local = lp.linkAddresses.firstOrNull { it.address is Inet4Address &&
                    !it.address.isLoopbackAddress && it.prefixLength in 1..30 } ?: return onLost(network)
                if (network == selected && local == address) return
                selected = network
                address = local
                change(network, local)
            }

            override fun onLost(network: Network) {
                if (callback !== this || selected != network) return
                selected = null
                address = null
                change(null, null)
            }
        }
        callback = observer
        try {
            cm.registerNetworkCallback(wifi, observer, main)
        } catch (_: RuntimeException) {
            change(null, null)
        }
    }

    private fun stopHosting() {
        registration?.let { runCatching { nsd.unregisterService(it) } }
        registration = null
        listener?.let { runCatching { it.close() } }
        listener = null
    }

    override fun listen(accept: (DirectChannel) -> Unit, available: (Boolean) -> Unit) {
        observe { network, local ->
            val token = ++generation
            stopHosting()
            available(false)
            if (network == null || local == null) return@observe
            thread(isDaemon = true, name = "Room listener") {
                val server = runCatching { wifiServer(id) }.getOrNull() ?: return@thread
                val socket = runCatching { ServerSocket(0, 4, local.address) }.getOrNull() ?: return@thread
                main.post {
                    if (token != generation || socket.isClosed) {
                        runCatching { socket.close() }
                    } else {
                        listener = socket
                        advertise(network, socket.localPort, available)
                    }
                }
                try {
                    while (!socket.isClosed) {
                        val peer = socket.accept()
                        if (!onLink(local.address, local.prefixLength, peer.inetAddress) || !handshakes.tryAcquire()) {
                            peer.close()
                            continue
                        }
                        authenticate(peer, server, token, accept)
                    }
                } catch (_: Exception) {
                    main.post {
                        if (generation == token) {
                            stopHosting()
                            available(false)
                        }
                    }
                } finally { runCatching { socket.close() } }
            }
        }
    }

    private fun advertise(network: Network, port: Int, available: (Boolean) -> Unit) {
        val observer = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                main.post { if (registration === this) available(true) }
            }
            override fun onRegistrationFailed(info: NsdServiceInfo, error: Int) {
                main.post { if (registration === this) stopHosting() }
            }
            override fun onServiceUnregistered(info: NsdServiceInfo) {}
            override fun onUnregistrationFailed(info: NsdServiceInfo, error: Int) {}
        }
        registration = observer
        try {
            val info = NsdServiceInfo().apply {
                serviceType = TYPE
                serviceName = "Room-" + nonce().take(8)
                setPort(port)
                if (Build.VERSION.SDK_INT >= 33) setNetwork(network)
            }
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, observer)
        } catch (_: RuntimeException) { stopHosting() }
    }

    private fun authenticate(peer: Socket, server: DirectTls.Server, token: Long, accept: (DirectChannel) -> Unit) {
        val timeout = Runnable { runCatching { peer.close() } }
        main.postDelayed(timeout, 5000)
        thread(isDaemon = true, name = "Room approval") {
            try {
                val channel = DirectTls.accept(peer, server) { it == store.pinned(0) || it == store.pinned(1) }
                main.post { if (token == generation) accept(channel) else channel.close() }
            } catch (_: Exception) {
                runCatching { peer.close() }
            } finally {
                main.removeCallbacks(timeout)
                handshakes.release()
            }
        }
    }

    override fun find(done: (DirectChannel?) -> Unit) {
        val token = ++generation
        var connected: DirectChannel? = null
        fun finish(channel: DirectChannel?) {
            if (token != generation) {
                channel?.close()
                return
            }
            if (channel == null) close() else {
                // Keep watching the chosen Wi-Fi until the link detaches.
                // Losing it should switch to the Pi without a TCP timeout.
                generation++
                connected = channel
                stopFinding()
            }
            done(channel)
        }
        // A missing Wi-Fi interface must not delay a mobile connection.
        main.postDelayed({ if (selected == null) finish(null) }, 350)
        main.postDelayed({ finish(null) }, 3200)
        observe { network, local ->
            connected?.let {
                it.close()
                return@observe
            }
            if (network == null || local == null || discovery != null) return@observe finish(null)
            val candidates = ArrayDeque<NsdServiceInfo>()
            var seen = 0
            var resolving = false
            fun next() {
                if (generation != token || resolving || candidates.isEmpty()) return
                resolving = true
                fun skip() { resolving = false; next() }
                val resolver = object : NsdManager.ResolveListener {
                    override fun onResolveFailed(info: NsdServiceInfo, error: Int) { main.post { skip() } }
                    override fun onServiceResolved(info: NsdServiceInfo) {
                        main.post {
                            if (generation != token) return@post
                            val hosts = if (Build.VERSION.SDK_INT >= 34) info.hostAddresses else listOfNotNull(info.host)
                            val host = hosts.firstOrNull { onLink(local.address, local.prefixLength, it) }
                            if (host == null || info.port !in 1..65535) return@post skip()
                            val peer = Socket()
                            connecting = peer
                            thread(isDaemon = true, name = "Room connection") {
                                val channel = try {
                                    network.bindSocket(peer)
                                    peer.connect(InetSocketAddress(host, info.port), 1100)
                                    DirectTls.connect(peer, config.owner, id)
                                } catch (_: Exception) {
                                    runCatching { peer.close() }
                                    null
                                }
                                main.post {
                                    if (connecting === peer) connecting = null
                                    if (channel != null) finish(channel) else skip()
                                }
                            }
                        }
                    }
                }
                try { nsd.resolveService(candidates.removeFirst(), resolver) }
                catch (_: RuntimeException) { skip() }
            }
            val observer = object : NsdManager.DiscoveryListener {
                override fun onServiceFound(info: NsdServiceInfo) {
                    main.post {
                        if (generation != token || seen >= 8) return@post
                        if (Build.VERSION.SDK_INT >= 33 && info.network != null && info.network != network) return@post
                        seen++
                        candidates.addLast(info)
                        next()
                    }
                }
                override fun onStartDiscoveryFailed(type: String, error: Int) { main.post { finish(null) } }
                override fun onStopDiscoveryFailed(type: String, error: Int) {}
                override fun onDiscoveryStarted(type: String) {}
                override fun onDiscoveryStopped(type: String) {}
                override fun onServiceLost(info: NsdServiceInfo) {}
            }
            discovery = observer
            try {
                if (Build.VERSION.SDK_INT >= 33)
                    nsd.discoverServices(TYPE, NsdManager.PROTOCOL_DNS_SD, network, { main.post(it) }, observer)
                else nsd.discoverServices(TYPE, NsdManager.PROTOCOL_DNS_SD, observer)
            } catch (_: RuntimeException) { finish(null) }
        }
    }

    private fun stopFinding() {
        connecting?.let { runCatching { it.close() } }
        connecting = null
        discovery?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        discovery = null
    }

    override fun close() {
        generation++
        stopHosting()
        stopFinding()
        callback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        callback = null
        selected = null
        address = null
    }
}
