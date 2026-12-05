package ch.heuscher.adbtunnel

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerAdbKeyTest {
    private val fp = "A1:B2:C3:D4:E5:F6:07:18:29:3A:4B:5C:6D:7E:8F:90"
    private val other = "11:22:33:44:55:66:77:88:99:AA:BB:CC:DD:EE:FF:00"

    @Test
    fun cleanTakesOnlyAWholeFingerprint() {
        assertEquals(fp, ServerAdbKey.clean(" ${fp.lowercase()} "))
        assertNull(ServerAdbKey.clean(fp.dropLast(3)))
        assertNull(ServerAdbKey.clean("$fp:00"))
        assertNull(ServerAdbKey.clean("0e:ef:15:88:5f:5e"))
        assertNull(ServerAdbKey.clean(null))
    }

    @Test
    fun findsTheFingerprintInAndroidsQuestion() {
        val text = "The computer's RSA key fingerprint is:\n$fp"
        assertEquals(setOf(fp), ServerAdbKey.fingerprintsIn(text))
        assertEquals(setOf(fp), ServerAdbKey.fingerprintsIn("Fingerabdruck des RSA-Schlüssels:\n${fp.lowercase()}"))
        assertEquals(setOf(fp, other), ServerAdbKey.fingerprintsIn("$fp and ${other.lowercase()}"))
    }

    @Test
    fun aWifiAddressOrALongerRunIsNoFingerprint() {
        assertTrue(ServerAdbKey.fingerprintsIn("Allow wireless debugging on 0e:ef:15:88:5f:5e?").isEmpty())
        assertTrue(ServerAdbKey.fingerprintsIn("$fp:01:02").isEmpty())
        assertTrue(ServerAdbKey.fingerprintsIn("00:$fp").isEmpty())
    }

    @Test
    fun tracksPendingExpectedAndRePairLifecycle() {
        val prefs = MapPreferences()
        assertNull(ServerAdbKey.pending(prefs))
        assertNull(ServerAdbKey.expected(prefs))

        ServerAdbKey.save(prefs, " ${fp.lowercase()} ")
        assertEquals(fp, ServerAdbKey.pending(prefs))
        assertEquals(fp, ServerAdbKey.expected(prefs))

        // Garbage does not clobber a saved key.
        ServerAdbKey.save(prefs, "not-a-fingerprint")
        assertEquals(fp, ServerAdbKey.expected(prefs))

        // Once allowed, no longer pending, still expected if Android asks again.
        ServerAdbKey.markAllowed(prefs, fp.lowercase())
        assertNull(ServerAdbKey.pending(prefs))
        assertEquals(fp, ServerAdbKey.expected(prefs))

        // Re-applying a pairing link re-arms pending in case authorizations were revoked.
        ServerAdbKey.save(prefs, fp)
        assertEquals(fp, ServerAdbKey.pending(prefs))
    }

    private class MapPreferences : SharedPreferences {
        private val data = HashMap<String, Any?>()

        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        override fun getAll(): MutableMap<String, *> = HashMap(data)
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = key in data
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val staged = HashMap<String, Any?>()
            private val removals = HashSet<String>()
            private var cleared = false

            override fun putString(key: String, value: String?) = apply { staged[key] = value; removals -= key }
            override fun putStringSet(key: String, values: MutableSet<String>?) = apply { staged[key] = values }
            override fun putInt(key: String, value: Int) = apply { staged[key] = value }
            override fun putLong(key: String, value: Long) = apply { staged[key] = value }
            override fun putFloat(key: String, value: Float) = apply { staged[key] = value }
            override fun putBoolean(key: String, value: Boolean) = apply { staged[key] = value }
            override fun remove(key: String) = apply { removals += key; staged -= key }
            override fun clear() = apply { cleared = true; staged.clear(); removals.clear() }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (cleared) data.clear()
                removals.forEach(data::remove)
                for ((k, v) in staged) if (v == null) data.remove(k) else data[k] = v
            }
        }
    }
}
