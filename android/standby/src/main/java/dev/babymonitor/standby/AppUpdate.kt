package dev.babymonitor.standby

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Only a paired, idle phone can request an update. No public download links. */
internal class AppUpdate(private val context: Context) {
    private val directory = File(context.cacheDir, "installer")
    private val apk = File(directory, "release.apk")

    fun discard() { apk.delete() }

    // Use a separate, bounded download and leave the installer out of the media service.
    fun check(config: Config, id: Identity): String? {
        check(directory.isDirectory || directory.mkdirs())
        discard()
        val tmp = File.createTempFile("download", ".part", directory)
        try {
            val client = standbyClient.newBuilder().callTimeout(90, TimeUnit.SECONDS).build()
            if (!download(client, config.host, id, tmp)) return null
            val version = inspect(tmp) ?: return null
            check(tmp.renameTo(apk))
            return version
        } finally { tmp.delete() }
    }

    @Suppress("DEPRECATION")
    private fun inspect(file: File): String? {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES
            else PackageManager.GET_SIGNATURES
        val installed = pm.getPackageInfo(context.packageName, flags)
        val candidate = requireNotNull(pm.getPackageArchiveInfo(file.path, flags))
        return compatibleRelease(installed, candidate)
    }

    fun installer(expected: String): Intent {
        check(inspect(apk) == expected)
        val uri = FileProvider.getUriForFile(context, context.packageName + ".updates", apk)
        return Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    companion object {
        private const val MAX_BYTES = 32L * 1024 * 1024

        @Suppress("DEPRECATION")
        private fun signers(info: PackageInfo) =
            if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else info.signatures

        fun compatibleRelease(installed: PackageInfo, candidate: PackageInfo): String? {
            require(candidate.packageName == installed.packageName)
            val trusted = signers(installed)?.singleOrNull()
            require(trusted != null && signers(candidate)?.singleOrNull() == trusted)
            if (PackageInfoCompat.getLongVersionCode(candidate) <= PackageInfoCompat.getLongVersionCode(installed))
                return null
            require((candidate.applicationInfo?.minSdkVersion ?: Int.MAX_VALUE) <= Build.VERSION.SDK_INT)
            return requireNotNull(candidate.versionName).also {
                require(it.matches(Regex("[0-9]{1,3}([.][0-9]{1,3}){1,2}")))
            }
        }

        fun download(client: OkHttpClient, host: String, id: Identity, file: File): Boolean {
            require(!client.followRedirects && !client.followSslRedirects)
            fun request(path: String) = Request.Builder().url("https://$host/v1/android/$path")
                .header("Accept-Encoding", "identity")
            val token = client.newCall(request("challenge").build()).execute().use { reply ->
                if (reply.code != 200) throw IOException()
                val json = reply.peekBody(1024).string()
                checkedNonce(JSONObject(json).getString("nonce"))
            }
            val get = request("apk").header("X-Update-Key", id.key)
                .header("X-Update-Nonce", token)
                .header("X-Update-Proof", id.sign("android-update", token)).build()
            client.newCall(get).execute().use { reply ->
                if (reply.code == 204) return false
                if (reply.code != 200) throw IOException()
                val total = reply.body.contentLength()
                require(total in 1..MAX_BYTES)
                val input = reply.body.byteStream()
                file.outputStream().use { out ->
                    var remaining = total
                    val buffer = ByteArray(16384)
                    while (remaining > 0) {
                        val bytes = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                        if (bytes <= 0) throw IOException()
                        out.write(buffer, 0, bytes)
                        remaining -= bytes
                    }
                }
                return true
            }
        }
    }
}
