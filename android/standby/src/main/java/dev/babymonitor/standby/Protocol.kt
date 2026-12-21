package dev.babymonitor.standby

import java.security.KeyFactory
import java.security.KeyPair
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

internal const val MONITOR = "monitor"
internal const val SUB = "subscriber"

internal fun encoded(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
private fun decoded(text: String): ByteArray = Base64.getUrlDecoder().decode(text).also {
    require(encoded(it) == text)
}

private val random = SecureRandom()
internal fun nonce(): String = encoded(ByteArray(32).also { random.nextBytes(it) })
internal fun checkedNonce(text: String): String = text.also {
    require(it.length == 43 && decoded(it).size == 32)
}

internal fun fingerprint(key: String) = MessageDigest.getInstance("SHA-256")
    .digest(decoded(key)).take(8).joinToString("") { "%02X".format(it) }.chunked(4).joinToString(" ")

private fun publicKey(text: String) = KeyFactory.getInstance("EC").generatePublic(
    X509EncodedKeySpec(decoded(text).also { require(it.size == 91) })
)

private fun input(parts: Array<out String>): ByteArray {
    require(parts.all { it.length <= 160 && it.none { ch -> ch == '|' || ch.code > 127 } })
    return ("BM1|" + parts.joinToString("|")).toByteArray(Charsets.US_ASCII)
}

internal class Identity(private val pair: KeyPair) {
    val key = encoded(pair.public.encoded)

    fun sign(vararg parts: String): String = Signature.getInstance("SHA256withECDSA").run {
        initSign(pair.private)
        update(input(parts))
        encoded(sign())
    }

    companion object {
        fun verify(peer: String, signature: String, vararg parts: String) {
            require(Signature.getInstance("SHA256withECDSA").run {
                initVerify(publicKey(peer))
                update(input(parts))
                verify(decoded(signature))
            })
        }
    }
}

internal data class Config(val role: String, val host: String, val owner: String) {
    fun invite(ticket: String) = "BM1|subscriber|" + host + "|" + checkedNonce(ticket) + "|" + owner
}

internal class Scan(val config: Config, val ticket: String) {
    companion object {
        private val name = Regex("""(?:[a-z0-9][a-z0-9-]{0,62}\.)+[a-z]{2,63}""")
        fun parse(qr: String, mine: String): Scan {
            require(qr.length <= 500)
            val fields = qr.split('|')
            require(fields.size in 4..5 && fields[0] == "BM1")
            val role = fields[1]
            val host = fields[2]
            require(host.length <= 253 && name.matches(host))
            val owner = when (role) {
                MONITOR -> { require(fields.size == 4); mine }
                SUB -> {
                    require(fields.size == 5 && fields[4] != mine)
                    publicKey(fields[4])
                    fields[4]
                }
                else -> error("Unknown role")
            }
            return Scan(Config(role, host, owner), checkedNonce(fields[3]))
        }
    }
}
