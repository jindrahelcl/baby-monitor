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
        if (slot == 0) trusted = key else prefs.edit().putString("subscriber2", key).apply()
    }

    fun forget() = prefs.edit().clear().apply()
}
