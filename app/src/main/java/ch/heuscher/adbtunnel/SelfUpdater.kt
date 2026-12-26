package ch.heuscher.adbtunnel

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.util.Log
import android.widget.Toast
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

data class ReleaseInfo(
    val versionCode: Long,
    val versionName: String,
    val sha256: String,
    val apkUrl: String,
)

/**
 * Checks GitHub Releases (`ci-latest/version.json`) for a newer signed build of adb-tunnel,
 * verifies its SHA-256 digest, and installs it via Android's PackageInstaller.
 */
object SelfUpdater {
    const val VERSION_URL =
        "https://github.com/stephansdigitalerassistent/adb-tunnel/releases/download/ci-latest/version.json"
    private const val ALLOWED_APK_PREFIX =
        "https://github.com/stephansdigitalerassistent/adb-tunnel/releases/download/"
    private val SHA256_RE = Regex("^[a-f0-9]{64}$")

    fun parseReleaseInfo(rawJson: String): ReleaseInfo? {
        return try {
            val obj = JSONObject(rawJson)
            val versionCode = obj.optLong("versionCode", -1L)
            val versionName = obj.optString("versionName", "").trim()
            val sha256 = obj.optString("sha256", "").trim().lowercase()
            val apkUrl = obj.optString("apkUrl", "").trim()
            if (versionCode <= 0L) return null
            if (!SHA256_RE.matches(sha256)) return null
            if (!isAllowedApkUrl(apkUrl)) return null
            ReleaseInfo(versionCode, versionName.ifEmpty { "1.0.$versionCode" }, sha256, apkUrl)
        } catch (_: Exception) {
            null
        }
    }

    // A prefix check alone lets "../" or percent-encoded segments climb out of this repository's releases.
    private fun isAllowedApkUrl(url: String): Boolean =
        url.startsWith(ALLOWED_APK_PREFIX) && !url.contains("..") && !url.contains('%') && !url.contains('\\')

    fun isUpdateAvailable(currentVersionCode: Long, remoteVersionCode: Long): Boolean =
        remoteVersionCode > currentVersionCode

    fun currentVersionCode(context: Context): Long {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        @Suppress("DEPRECATION")
        return resolveVersionCode(Build.VERSION.SDK_INT, { info.longVersionCode }, { info.versionCode })
    }

    internal fun resolveVersionCode(
        sdkInt: Int,
        longVersionCode: () -> Long,
        legacyVersionCode: () -> Int,
    ): Long = if (sdkInt >= Build.VERSION_CODES.P) longVersionCode() else legacyVersionCode().toLong()

    fun fetchLatestRelease(versionUrl: String = VERSION_URL): ReleaseInfo? {
        val conn = (URL(versionUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10_000
            readTimeout = 10_000
            instanceFollowRedirects = true
        }
        return try {
            if (conn.responseCode !in 200..299) return null
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            parseReleaseInfo(body)
        } finally {
            conn.disconnect()
        }
    }

    fun sha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buf = ByteArray(16_384)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Downloads the release APK, verifies SHA-256, and hands it to Android's PackageInstaller.
     * Returns null on success (user confirmation dialog will appear), or an error message.
     */
    fun downloadAndInstall(context: Context, release: ReleaseInfo): String? {
        if (!isAllowedApkUrl(release.apkUrl)) return "Ungültige APK-URL"
        val apkFile = File(context.cacheDir, "adb-tunnel-update.apk")
        var sessionId = -1
        var committed = false
        try {
            val conn = (URL(release.apkUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 15_000
                readTimeout = 60_000
                instanceFollowRedirects = true
            }
            try {
                if (conn.responseCode !in 200..299) return "Download fehlgeschlagen (HTTP ${conn.responseCode})"
                conn.inputStream.use { input ->
                    apkFile.outputStream().use { out -> input.copyTo(out) }
                }
            } finally {
                conn.disconnect()
            }

            val actualSha = sha256Hex(apkFile)
            if (actualSha != release.sha256) {
                apkFile.delete()
                return "SHA-256 Prüfsumme stimmt nicht überein"
            }

            val installer = context.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            sessionId = installer.createSession(params)
            installer.openSession(sessionId).use { session ->
                FileInputStream(apkFile).use { input ->
                    session.openWrite("adb-tunnel.apk", 0, apkFile.length()).use { out ->
                        input.copyTo(out)
                        session.fsync(out)
                    }
                }
                val intent = Intent(context, UpdateReceiver::class.java)
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
                val pi = PendingIntent.getBroadcast(context, sessionId, intent, flags)
                session.commit(pi.intentSender)
                committed = true
            }
            return null
        } catch (e: Exception) {
            Log.e(TAG, "self-update failed", e)
            if (sessionId >= 0 && !committed) {
                try {
                    context.packageManager.packageInstaller.abandonSession(sessionId)
                } catch (_: Exception) {
                }
            }
            return e.message ?: e.javaClass.simpleName
        } finally {
            apkFile.delete()
        }
    }
}

class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                if (confirm != null) {
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(confirm)
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                Toast.makeText(context, "ADB Tunnel aktualisiert", Toast.LENGTH_SHORT).show()
            }
            else -> {
                val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "Update fehlgeschlagen"
                Toast.makeText(context, "Update: $msg", Toast.LENGTH_LONG).show()
            }
        }
    }
}
