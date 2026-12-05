package ch.heuscher.adbtunnel

import android.content.Context
import android.net.Uri
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * A pairing link's server settings, and what applying them takes: saving them, registering this
 * phone's key with the portal named in the link, and starting the tunnel. Used by [PairActivity]
 * when the person taps "Mit Server verbinden", and by [SetupService] once it has made the phone
 * ready, from a link the person opened before (kept by [savePending] for [PENDING_MS]).
 */
internal object PairSetup {
    data class Link(
        val host: String,
        val port: Int,
        val user: String,
        val remotePort: Int,
        val hostKey: String,
        val callback: String,
        val token: String,
        /** The server's adb key as Android's question shows it; empty when the link has none. */
        val adbFingerprint: String = "",
    )

    private const val PENDING_PREFS = "setup_pending"
    private const val KEY_LINK = "link"
    private const val KEY_UNTIL = "until"
    const val PENDING_MS = 30 * 60 * 1000L

    fun fromUri(uri: Uri?): Link = Link(
        host = uri?.getQueryParameter("host")?.trim().orEmpty(),
        port = uri?.getQueryParameter("port")?.toIntOrNull()?.takeIf { it in 1..65535 } ?: Config.SERVER_PORT,
        user = uri?.getQueryParameter("user")?.trim().takeUnless { it.isNullOrEmpty() } ?: Config.SERVER_USER,
        remotePort = uri?.getQueryParameter("remotePort")?.toIntOrNull()?.takeIf { Config.isValidRemotePort(it) }
            ?: Config.DEFAULT_REMOTE_PORT,
        hostKey = uri?.getQueryParameter("hostKey")?.trim().orEmpty(),
        callback = uri?.getQueryParameter("callback")?.trim().orEmpty(),
        token = uri?.getQueryParameter("token")?.trim().orEmpty(),
        adbFingerprint = ServerAdbKey.clean(uri?.getQueryParameter("adbFingerprint")).orEmpty(),
    )

    /** Saves the server settings; [resolvedHostKey] comes from [PairLink.hostKeyFor]. */
    fun save(context: Context, link: Link, resolvedHostKey: String) {
        Storage.of(context).getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE).edit()
            .putString(Config.KEY_SERVER_HOST, link.host)
            .putInt(Config.KEY_SERVER_PORT, link.port)
            .putString(Config.KEY_SERVER_USER, link.user)
            .putInt(Config.KEY_REMOTE_PORT, link.remotePort)
            .putString(Config.KEY_SERVER_HOST_KEY, resolvedHostKey)
            .commit()
        // A link without one leaves what an earlier link brought.
        if (link.adbFingerprint.isNotEmpty()) ServerAdbKey.save(context, link.adbFingerprint)
    }

    /** POSTs this phone's public key to the link's portal; null on success, else what went wrong. Blocking. */
    fun register(link: Link, pubkey: String): String? {
        if (!link.callback.startsWith("https://")) return null
        return try {
            val conn = (URL(link.callback).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 10_000
                readTimeout = 10_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                if (link.token.isNotEmpty()) setRequestProperty("Authorization", "Bearer ${link.token}")
            }
            val body = JSONObject().put("pubkey", pubkey).toString()
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            conn.disconnect()
            if (code in 200..299) null else "HTTP $code"
        } catch (e: Exception) {
            e.message ?: e.javaClass.simpleName
        }
    }

    fun savePending(context: Context, link: Link, now: Long = System.currentTimeMillis()) {
        val json = JSONObject()
            .put("host", link.host).put("port", link.port).put("user", link.user)
            .put("remotePort", link.remotePort).put("hostKey", link.hostKey)
            .put("callback", link.callback).put("token", link.token)
            .put("adbFingerprint", link.adbFingerprint)
        prefs(context).edit().putString(KEY_LINK, json.toString()).putLong(KEY_UNTIL, now + PENDING_MS).commit()
    }

    /** The link the person asked to be set up for, while that request is fresh. */
    fun pending(context: Context, now: Long = System.currentTimeMillis()): Link? {
        val p = prefs(context)
        if (now > p.getLong(KEY_UNTIL, 0)) return null
        val json = p.getString(KEY_LINK, null)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return null
        return Link(
            host = json.optString("host"),
            port = json.optInt("port", Config.SERVER_PORT),
            user = json.optString("user", Config.SERVER_USER),
            remotePort = json.optInt("remotePort", Config.DEFAULT_REMOTE_PORT),
            hostKey = json.optString("hostKey"),
            callback = json.optString("callback"),
            token = json.optString("token"),
            adbFingerprint = ServerAdbKey.clean(json.optString("adbFingerprint")).orEmpty(),
        )
    }

    fun clearPending(context: Context) {
        prefs(context).edit().clear().commit()
    }

    private fun prefs(context: Context) =
        Storage.of(context).getSharedPreferences(PENDING_PREFS, Context.MODE_PRIVATE)
}
