package dev.babymonitor.standby

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.spec.ECGenParameterSpec

internal fun localIdentity(): Identity {
    val alias = "standby-v1"
    val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    if (store.containsAlias(alias)) {
        return Identity(KeyPair(store.getCertificate(alias).publicKey, store.getKey(alias, null) as PrivateKey))
    }
    val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
        .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
        .setDigests(KeyProperties.DIGEST_SHA256).build()
    val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
    generator.initialize(spec)
    return Identity(generator.generateKeyPair())
}

internal class Store(context: Context, name: String = "trusted") {
    private val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)

    fun read(): Config? {
        val role = prefs.getString("role", null) ?: return null
        return Config(role, prefs.getString("host", "")!!, prefs.getString("owner", "")!!)
    }

    fun save(config: Config) {
        if (read() != config) prefs.edit().remove("monitorName").apply()
        prefs.edit().putString("role", config.role).putString("host", config.host)
            .putString("owner", config.owner).apply()
    }

    var trusted: String
        get() = prefs.getString("subscriber", "")!!
        set(value) { prefs.edit().putString("subscriber", value).apply() }

    // Keep the original pairing in place when upgrading a single-viewer monitor.
    fun pinned(slot: Int): String = when (slot) {
        0 -> trusted
        1 -> prefs.getString("subscriber2", "")!!
        else -> error("Invalid subscriber")
    }

    fun pin(slot: Int, key: String) {
        require(slot in 0..1)
        if (pinned(slot) != key) prefs.edit().remove("name$slot").apply()
        if (slot == 0) trusted = key else prefs.edit().putString("subscriber2", key).apply()
    }

    // Revoke on the monitor immediately, including when the Pi is offline.
    // Retry only for the exact identity that occupied this slot.
    fun revoke(slot: Int, key: String) {
        require(slot in 0..1)
        prefs.edit().remove("name$slot").remove(if (slot == 0) "subscriber" else "subscriber2")
            .putString("revoking$slot", key).apply()
    }

    fun pendingRevocation(slot: Int, key: String): Boolean {
        val old = prefs.getString("revoking$slot", null) ?: return false
        if (key.isNotEmpty() && key == old) return true
        prefs.edit().remove("revoking$slot").apply()
        return false
    }

    // Local labels never substitute for keys during pairing or revocation.
    fun name(slot: Int, key: String): String =
        if (key.isNotEmpty() && pinned(slot) == key) prefs.getString("name$slot", "").orEmpty() else ""

    fun rename(slot: Int, key: String, value: String) {
        if (key.isNotEmpty() && pinned(slot) == key)
            prefs.edit().putString("name$slot", label(value)).apply()
    }

    var monitorName: String
        get() = prefs.getString("monitorName", "").orEmpty()
        set(value) { prefs.edit().putString("monitorName", label(value)).apply() }

    private fun label(value: String) = value.filter {
        !it.isISOControl() && it.category != CharCategory.FORMAT
    }.trim().take(32)

    var alarm: AlarmOptions
        get() = runCatching {
            AlarmOptions(prefs.getInt("delay", 15), prefs.getBoolean("sound", true),
                prefs.getBoolean("vibrate", true), prefs.getBoolean("power", true),
                prefs.getBoolean("recovery", false))
        }.getOrDefault(AlarmOptions())
        set(value) {
            prefs.edit().putInt("delay", value.delay).putBoolean("sound", value.sound)
                .putBoolean("vibrate", value.vibrate).putBoolean("power", value.power)
                .putBoolean("recovery", value.recovery).apply()
        }

    var detector: SoundOptions
        get() = runCatching {
            SoundOptions.read(prefs.getString("detector", "").orEmpty().split(','))
        }.getOrDefault(SoundOptions())
        set(value) { prefs.edit().putString("detector", value.wire()).apply() }

    var volume: Int
        get() = prefs.getInt("volume", 100).coerceIn(1, 100)
        set(value) { prefs.edit().putInt("volume", value.coerceIn(1, 100)).apply() }

    // Only the order of the buttons is restored. Media still requires a tap.
    var lastMode: SoundMode
        get() = SoundMode.entries.firstOrNull { it.name == prefs.getString("mode", "") } ?: SoundMode.IDLE
        set(value) {
            if (value != SoundMode.IDLE) prefs.edit().putString("mode", value.name).apply()
        }

    fun forget() = prefs.edit().clear().apply()
}

// Conscrypt may require raw ECDSA for TLS. Keep that capability separate
// from the QR identity, whose signing permissions must never be broadened.
internal fun wifiServer(id: Identity): DirectTls.Server {
    val alias = "standby-tls-v1"
    val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    if (!keys.containsAlias(alias)) {
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256).build()
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
            initialize(spec)
            generateKeyPair()
        }
    }
    return DirectTls.server(id, keys, alias)
}
