package ch.heuscher.adbtunnel

import android.content.Context

const val TAG = "AdbTunnel"

/**
 * Where the tunnel goes. The server account can listen on its own 127.0.0.1 port for this phone
 * and open a local forward to the CCU home relay (127.0.0.1:8188). No shell; with a dynamic port
 * only the key's forced command, which registers the phone (server/adbtunnel-session.sh).
 */
object Config {
    const val SERVER_HOST = "147.224.185.125"
    const val SERVER_PORT = 22
    const val SERVER_USER = "adbtunnel"

    /** Pinned: the tunnel carries full control of this phone, so it must never reach an impostor. */
    const val SERVER_HOST_KEY =
        "ecdsa-sha2-nistp256 AAAAE2VjZHNhLXNoYTItbmlzdHAyNTYAAAAIbmlzdHAyNTYAAABBBFhsstvJOJlVYPh8/U7nuT5pkK6AgCvuLtjQJmCA4+S2qC9R0nZhloKbNoW/XKqrmgdi1hNmmLwPFb/H14G+w78="

    /** The server port this phone may listen on. Per phone; change with the remotePort extra. */
    const val DEFAULT_REMOTE_PORT = 5555

    /**
     * Asks the server for any free loopback port. The server's forced command
     * (server/adbtunnel-session.sh) then answers `PORT=<n>` on an exec channel.
     */
    const val DYNAMIC_REMOTE_PORT = 0

    /** Local forward on the phone (127.0.0.1:8088) to the server's CCU home relay (127.0.0.1:8188). */
    const val LOCAL_HOME_PORT = 8088
    const val SERVER_HOME_PORT = 8188

    const val PREFS = "tunnel"
    const val KEY_REMOTE_PORT = "remotePort"
    const val KEY_SERVER_HOST = "serverHost"
    const val KEY_SERVER_PORT = "serverPort"
    const val KEY_SERVER_USER = "serverUser"
    const val KEY_SERVER_HOST_KEY = "serverHostKey"
    /** True from pressing the icon until pressing Stop. See TunnelService.wanted. */
    const val KEY_WANTED = "wanted"
    /** True once this app's key is paired with Wireless debugging. See SelfAdb. */
    const val KEY_PAIRED = "paired"
    /** The server's adb key fingerprint from the pairing link, and the one already allowed. See ServerAdbKey. */
    const val KEY_SERVER_ADB_FINGERPRINT = "serverAdbFingerprint"
    const val KEY_SERVER_ADB_ALLOWED = "serverAdbAllowed"
    /** Whether [TunnelService] auto-allows Wireless debugging on newly encountered Wi-Fi BSSIDs. */
    const val KEY_AUTO_ALLOW_NEW_WIFI = "autoAllowNewWifi"
    const val EXTRA_REMOTE_PORT = "remotePort"
    const val EXTRA_AUTO_ALLOW_NEW_WIFI = "autoAllowNewWifi"
    /** The code of Android's "Pair device with pairing code" dialog, by notification or by extra. */
    const val EXTRA_PAIR_CODE = "pairCode"
    /** The dialog's port. Without it the app looks it up. */
    const val EXTRA_PAIR_PORT = "pairPort"

    fun serverHost(context: Context): String =
        Storage.of(context).getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_SERVER_HOST, null)?.takeIf { it.isNotBlank() } ?: SERVER_HOST

    fun serverPort(context: Context): Int =
        Storage.of(context).getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getInt(KEY_SERVER_PORT, SERVER_PORT).takeIf { it in 1..65535 } ?: SERVER_PORT

    fun serverUser(context: Context): String =
        Storage.of(context).getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_SERVER_USER, null)?.takeIf { it.isNotBlank() } ?: SERVER_USER

    fun serverHostKey(context: Context): String =
        Storage.of(context).getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_SERVER_HOST_KEY, null)?.takeIf { it.isNotBlank() } ?: SERVER_HOST_KEY

    fun autoAllowNewWifi(context: Context): Boolean =
        Storage.of(context).getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_ALLOW_NEW_WIFI, true)

    fun setAutoAllowNewWifi(context: Context, enabled: Boolean) {
        Storage.of(context).getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_AUTO_ALLOW_NEW_WIFI, enabled).apply()
    }

    /** A fixed port, or [DYNAMIC_REMOTE_PORT]. */
    fun isValidRemotePort(port: Int): Boolean = port in 0..65535

    /** The port in the server's `PORT=<n>` answer, or null when the line is anything else. */
    fun parseAssignedPort(line: String?): Int? {
        val trimmed = line?.trim() ?: return null
        if (!trimmed.startsWith("PORT=")) return null
        return trimmed.removePrefix("PORT=").toIntOrNull()?.takeIf { it in 1..65535 }
    }
}
