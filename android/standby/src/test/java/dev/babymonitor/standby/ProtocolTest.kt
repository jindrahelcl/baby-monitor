package dev.babymonitor.standby

import com.google.zxing.BinaryBitmap
import com.google.zxing.BarcodeFormat
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.QRCodeWriter
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import org.junit.Assert.*
import org.junit.Test

internal fun phone() = Identity(KeyPairGenerator.getInstance("EC").apply {
    initialize(ECGenParameterSpec("secp256r1"))
}.generateKeyPair())

class ProtocolTest {
    @Test fun invitationSurvivesQrRoundTrip() {
        val owner = phone()
        val subscriber = phone()
        val origin = Scan.parse("BM1|monitor|monitor.example.com|" + nonce(), owner.key)
        val token = nonce()
        val qr = origin.config.invite(token)
        val matrix = QRCodeWriter().encode(qr, BarcodeFormat.QR_CODE, 600, 600)
        val pixels = IntArray(600 * 600) { if (matrix[it % 600, it / 600]) -16777216 else -1 }
        val bitmap = BinaryBitmap(HybridBinarizer(RGBLuminanceSource(600, 600, pixels)))
        val scan = Scan.parse(QRCodeReader().decode(bitmap).text, subscriber.key)
        assertEquals(SUB, scan.config.role)
        assertEquals(owner.key, scan.config.owner)
        assertEquals(token, scan.ticket)
        assertEquals(19, fingerprint(subscriber.key).length)
        assertThrows(IllegalArgumentException::class.java) { Scan.parse(qr, owner.key) }
    }

    @Test fun qrCannotInjectUrlsPathsOrQueryStrings() {
        for (host in listOf("localhost", "https://example.com", "example.com/u", "a@b.example", "a.b?q=1", "10.0.0.1"))
            assertThrows(IllegalArgumentException::class.java) {
                Scan.parse("BM1|monitor|" + host + "|" + nonce(), phone().key)
            }
    }

    @Test fun repliesAreBoundToKeyRoleSessionAndChallenge() {
        val owner = phone()
        val session = nonce()
        val challenge = nonce()
        val sig = owner.sign("reply", session, challenge)
        Identity.verify(owner.key, sig, "reply", session, challenge)
        for (bad in listOf(arrayOf("probe", session, challenge), arrayOf("reply", nonce(), challenge),
            arrayOf("reply", session, nonce()))) {
            assertThrows(IllegalArgumentException::class.java) { Identity.verify(owner.key, sig, *bad) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            Identity.verify(phone().key, sig, "reply", session, challenge)
        }
    }
}
