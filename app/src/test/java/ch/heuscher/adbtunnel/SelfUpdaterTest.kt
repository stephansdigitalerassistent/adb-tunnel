package ch.heuscher.adbtunnel

import android.os.Build
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SelfUpdaterTest {
    private val validSha = "a".repeat(64)
    private val validUrl =
        "https://github.com/stephansdigitalerassistent/adb-tunnel/releases/download/ci-latest/adb-tunnel.apk"

    @Test
    fun parsesValidReleaseJson() {
        val json = """{"versionCode":42,"versionName":"1.0.42","sha256":"$validSha","apkUrl":"$validUrl"}"""
        val info = SelfUpdater.parseReleaseInfo(json)
        assertNotNull(info)
        assertEquals(42L, info!!.versionCode)
        assertEquals("1.0.42", info.versionName)
        assertEquals(validSha, info.sha256)
        assertTrue(SelfUpdater.isUpdateAvailable(41L, info.versionCode))
        assertFalse(SelfUpdater.isUpdateAvailable(42L, info.versionCode))
    }

    @Test
    fun rejectsUntrustedUrlOrBadSha() {
        val badUrl = """{"versionCode":42,"sha256":"$validSha","apkUrl":"https://evil.example/a.apk"}"""
        assertNull(SelfUpdater.parseReleaseInfo(badUrl))

        val badSha = """{"versionCode":42,"sha256":"not-hex","apkUrl":"$validUrl"}"""
        assertNull(SelfUpdater.parseReleaseInfo(badSha))

        val traversal = validUrl.replace("ci-latest/", "../../../evil/repo/releases/download/x/")
        assertNull(SelfUpdater.parseReleaseInfo("""{"versionCode":42,"sha256":"$validSha","apkUrl":"$traversal"}"""))

        val encoded = validUrl.replace("ci-latest/", "%2e%2e/%2e%2e/")
        assertNull(SelfUpdater.parseReleaseInfo("""{"versionCode":42,"sha256":"$validSha","apkUrl":"$encoded"}"""))

        assertNull(SelfUpdater.parseReleaseInfo("""{"versionCode":0,"sha256":"$validSha","apkUrl":"$validUrl"}"""))
        assertNull(SelfUpdater.parseReleaseInfo("not json"))
    }

    @Test
    fun defaultsVersionNameAndNormalizesSha() {
        val json = """{"versionCode":7,"sha256":"${"A".repeat(64)}","apkUrl":"$validUrl"}"""
        val info = SelfUpdater.parseReleaseInfo(json)
        assertNotNull(info)
        assertEquals("1.0.7", info!!.versionName)
        assertEquals(validSha, info.sha256)
    }

    @Test
    fun resolvesLegacyVersionCodeBeforeApi28WithoutTouchingLongVersionCode() {
        val version = SelfUpdater.resolveVersionCode(
            sdkInt = Build.VERSION_CODES.O_MR1,
            longVersionCode = { throw AssertionError("longVersionCode must not be read before API 28") },
            legacyVersionCode = { 123 },
        )
        assertEquals(123L, version)
    }

    @Test
    fun resolvesLongVersionCodeFromApi28Onwards() {
        val version = SelfUpdater.resolveVersionCode(
            sdkInt = Build.VERSION_CODES.P,
            longVersionCode = { 5_000_000_042L },
            legacyVersionCode = { throw AssertionError("versionCode must not be read on API 28+") },
        )
        assertEquals(5_000_000_042L, version)
    }
}
