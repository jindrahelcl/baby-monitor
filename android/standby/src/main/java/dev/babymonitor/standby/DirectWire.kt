package dev.babymonitor.standby

import android.os.Handler
import android.os.Looper
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Socket
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.*
import kotlin.concurrent.thread

// Discovery supplies an address only. The QR identity signs a separate
// TLS certificate. Authenticate that pin BEFORE identifying the listener.
internal object DirectTls {
    class Server(val tls: SSLContext, val certificate: ByteArray, val pin: String, val signature: String)

    private fun digest(bytes: ByteArray) = encoded(MessageDigest.getInstance("SHA-256").digest(bytes))

    fun server(id: Identity, keys: KeyStore, alias: String, password: CharArray? = null): Server {
        val certificate = keys.getCertificate(alias).encoded
        require(certificate.size in 1..4096)
        val pin = digest(certificate)
        val factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        factory.init(keys, password)
        val manager = factory.keyManagers.filterIsInstance<X509KeyManager>().first()
        require(digest(manager.getCertificateChain(alias).first().encoded) == pin)
        // Do not let TLS select a different credential from the app keystore.
        val selected = object : X509KeyManager by manager {
            override fun chooseServerAlias(type: String?, issuers: Array<out java.security.Principal>?,
                                           socket: Socket?) = if (type == "EC") alias else null
        }
        val context = SSLContext.getInstance("TLS").apply { init(arrayOf(selected), null, null) }
        return Server(context, certificate, pin, id.sign("wifi-server", pin))
    }

    // Use the system TLS implementation with exactly one authenticated
    // trust anchor. No public CA or LAN-supplied name can stand in for it.
    private fun client(certificate: ByteArray): SSLContext {
        val trust = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("paired", CertificateFactory.getInstance("X.509")
                .generateCertificate(certificate.inputStream()))
        }
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        factory.init(trust)
        return SSLContext.getInstance("TLS").apply { init(null, factory.trustManagers, null) }
    }

    private fun secure(socket: Socket, context: SSLContext, client: Boolean): SSLSocket {
        socket.soTimeout = 3000
        socket.tcpNoDelay = true
        val tls = context.socketFactory.createSocket(
            socket, socket.inetAddress.hostAddress, socket.port, true) as SSLSocket
        tls.useClientMode = client
        tls.enabledProtocols = tls.supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }.toTypedArray()
        tls.startHandshake()
        return tls
    }

    fun accept(socket: Socket, server: Server, approved: (String) -> Boolean): DirectChannel {
        socket.soTimeout = 3000
        DataOutputStream(socket.getOutputStream()).apply {
            writeShort(server.certificate.size)
            write(server.certificate)
            writeUTF(server.signature)
        }
        val tls = secure(socket, server.tls, false)
        val challenge = nonce()
        val out = DataOutputStream(tls.outputStream)
        out.writeUTF(challenge)
        val input = DataInputStream(tls.inputStream)
        val key = input.readUTF()
        require(key.length == 122 && approved(key))
        Identity.verify(key, input.readUTF(), "wifi", server.pin, challenge)
        return DirectChannel(tls, key)
    }

    fun connect(socket: Socket, owner: String, me: Identity): DirectChannel {
        socket.soTimeout = 3000
        val intro = DataInputStream(socket.getInputStream())
        val size = intro.readUnsignedShort()
        require(size in 1..4096)
        val certificate = ByteArray(size).also { intro.readFully(it) }
        val pin = digest(certificate)
        Identity.verify(owner, intro.readUTF(), "wifi-server", pin)
        val tls = secure(socket, client(certificate), true)
        val challenge = checkedNonce(DataInputStream(tls.inputStream).readUTF())
        val out = DataOutputStream(tls.outputStream)
        out.writeUTF(me.key)
        out.writeUTF(me.sign("wifi", pin, challenge))
        return DirectChannel(tls, owner)
    }
}

/** Short bounded frames carry the same signed messages and encrypted media as the relay. */
internal class DirectChannel(private val socket: SSLSocket, val key: String) {
    private val main = Handler(Looper.getMainLooper())
    private val outbound = ArrayBlockingQueue<ByteArray>(48)
    private val pending = AtomicLong()
    private val closing = AtomicBoolean()
    private val end = ByteArray(0)
    val queued get() = pending.get()

    fun start(text: (String) -> Unit, media: ((ByteArray) -> Unit)?, lost: () -> Unit) {
        thread(name = "Room writer", isDaemon = true) {
            try {
                val out = DataOutputStream(socket.outputStream)
                while (true) {
                    val packet = outbound.take()
                    if (packet === end) break
                    out.write(packet)
                    pending.addAndGet(-packet.size.toLong())
                }
            } catch (_: Exception) {
                // The reader reports a single close to the session.
            } finally { runCatching { socket.close() } }
        }
        thread(name = "Room reader", isDaemon = true) {
            val slots = java.util.concurrent.Semaphore(64)
            try {
                socket.soTimeout = 12000
                val input = DataInputStream(socket.inputStream)
                while (!closing.get()) {
                    val header = input.readUnsignedShort()
                    val binary = header and 0x8000 != 0
                    val size = header and 0x7fff
                    require(size in 1..2048 && (!binary || media != null))
                    val bytes = ByteArray(size)
                    input.readFully(bytes)
                    slots.acquire()
                    main.post {
                        try {
                            if (binary) media?.invoke(bytes) else text(bytes.toString(Charsets.UTF_8))
                        } finally { slots.release() }
                    }
                }
            } catch (_: Exception) {
                // No peer data or addresses in logs.
            } finally {
                close()
                main.post(lost)
            }
        }
    }

    fun send(text: String) = send(text.toByteArray(Charsets.UTF_8), false)
    fun send(bytes: ByteArray, binary: Boolean = true): Boolean {
        if (closing.get() || bytes.size !in 1..2048) return false
        val header = bytes.size or if (binary) 0x8000 else 0
        val packet = byteArrayOf((header shr 8).toByte(), header.toByte()) + bytes
        pending.addAndGet(packet.size.toLong())
        if (outbound.offer(packet)) return true
        close()
        return false
    }

    fun close(final: String? = null) {
        if (final != null) send(final)
        if (!closing.compareAndSet(false, true)) return
        if (!outbound.offer(end)) {
            outbound.clear()
            outbound.offer(end)
        }
        // A blocked write must not hold an old connection open after Stop.
        main.postDelayed({
            if (!socket.isClosed) thread(isDaemon = true) { runCatching { socket.close() } }
        }, 500)
    }
}
