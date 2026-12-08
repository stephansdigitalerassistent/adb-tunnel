package ch.heuscher.adbtunnel

import android.content.Context
import android.content.SharedPreferences

/**
 * Stores the local Termux boot-loader API bearer token in ordinary app-private
 * credential-encrypted [SharedPreferences] (never device-protected [Storage], so it remains
 * protected by the phone's lock screen / PIN, and never logged).
 */
object LocalApiAuth {
    const val PREFS_NAME = "assistant_local_api"
    private const val KEY_TOKEN = "local_api_token"

    private fun prefs(context: Context): SharedPreferences {
        val appContext = context.applicationContext ?: context
        check(!appContext.isDeviceProtectedStorage) { "Credential-encrypted storage required" }
        return appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    internal fun sanitizeToken(token: String?): String? =
        token?.trim()?.takeIf {
            it.isNotEmpty() && !it.contains('\r') && !it.contains('\n') && !it.contains('\u0000')
        }

    fun getToken(context: Context): String? = try {
        sanitizeToken(prefs(context).getString(KEY_TOKEN, null))
    } catch (_: IllegalStateException) {
        null
    }

    fun saveToken(context: Context, token: String?) {
        val clean = sanitizeToken(token) ?: return
        try {
            prefs(context).edit().putString(KEY_TOKEN, clean).apply()
        } catch (_: IllegalStateException) {
            // Credential-encrypted storage is unavailable before first unlock.
        }
    }

    fun hasToken(context: Context): Boolean = getToken(context) != null
}
