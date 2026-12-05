package ch.heuscher.adbtunnel

import android.content.Context
import android.content.SharedPreferences

/**
 * The server's own adb key, by the fingerprint Android's "Allow USB debugging?" question shows:
 * MD5 of the key, 16 bytes in upper case hex with colons. It comes with the pairing link
 * (`adbFingerprint=`), so the person who opened the link does not also have to find and answer that
 * question the first time the server connects. [AllowDialogService] answers it for exactly this key
 * and no other, once; after that Android knows the key ("Always allow from this computer").
 */
internal object ServerAdbKey {
    private val ONE = Regex("^([0-9A-F]{2}:){15}[0-9A-F]{2}$")
    private val ANY = Regex("(?<![0-9A-Fa-f:])([0-9A-Fa-f]{2}:){15}[0-9A-Fa-f]{2}(?![0-9A-Fa-f:])")

    /** [text] as a fingerprint in Android's spelling, or null when it is not one. */
    fun clean(text: String?): String? = text?.trim()?.uppercase()?.takeIf { ONE.matches(it) }

    /** Every fingerprint in [text], in Android's spelling. */
    fun fingerprintsIn(text: String): Set<String> = ANY.findAll(text).map { it.value.uppercase() }.toSet()

    private fun prefs(context: Context) =
        Storage.of(context).getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE)

    fun save(context: Context, fingerprint: String) = save(prefs(context), fingerprint)

    internal fun save(prefs: SharedPreferences, fingerprint: String) {
        val clean = clean(fingerprint) ?: return
        // Applying a pairing link arms the wait again in case USB debugging authorizations were revoked.
        prefs.edit()
            .putString(Config.KEY_SERVER_ADB_FINGERPRINT, clean)
            .remove(Config.KEY_SERVER_ADB_ALLOWED)
            .commit()
    }

    /** The fingerprint still to be allowed, or null when there is none or it was allowed already. */
    fun pending(context: Context): String? = pending(prefs(context))

    internal fun pending(prefs: SharedPreferences): String? {
        val fingerprint = clean(prefs.getString(Config.KEY_SERVER_ADB_FINGERPRINT, null)) ?: return null
        return fingerprint.takeIf { it != prefs.getString(Config.KEY_SERVER_ADB_ALLOWED, null) }
    }

    /** The server's fingerprint, allowed or not, for comparing with the question. */
    fun expected(context: Context): String? = expected(prefs(context))

    internal fun expected(prefs: SharedPreferences): String? =
        clean(prefs.getString(Config.KEY_SERVER_ADB_FINGERPRINT, null))

    fun markAllowed(context: Context, fingerprint: String) = markAllowed(prefs(context), fingerprint)

    internal fun markAllowed(prefs: SharedPreferences, fingerprint: String) {
        val clean = clean(fingerprint) ?: return
        prefs.edit().putString(Config.KEY_SERVER_ADB_ALLOWED, clean).commit()
    }
}
