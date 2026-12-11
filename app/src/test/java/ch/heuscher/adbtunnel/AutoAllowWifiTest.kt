package ch.heuscher.adbtunnel

import org.junit.Assert.assertEquals
import org.junit.Test

class AutoAllowWifiTest {
    @Test
    fun disabledNeverAttempts() {
        val policy = AutoAllowWifi(cooldownMs = 10_000L, clock = { 1_000L })
        assertEquals(
            AutoAllowWifi.Decision.DISABLED,
            policy.shouldAttempt("92:4c:79:eb:2f:a1", enabled = false, unlocked = true)
        )
    }

    @Test
    fun waitsWhileLockedAndAllowsOnceUnlocked() {
        var now = 1_000L
        val policy = AutoAllowWifi(cooldownMs = 10_000L, clock = { now })
        assertEquals(
            AutoAllowWifi.Decision.WAIT_UNLOCK,
            policy.shouldAttempt("92:4c:79:eb:2f:a1", enabled = true, unlocked = false)
        )
        assertEquals(
            AutoAllowWifi.Decision.ALLOW,
            policy.shouldAttempt("92:4c:79:eb:2f:a1", enabled = true, unlocked = true)
        )
    }

    @Test
    fun enforcesCooldownPerBssidAndNormalizesCase() {
        var now = 1_000L
        val policy = AutoAllowWifi(cooldownMs = 10_000L, clock = { now })
        assertEquals(
            AutoAllowWifi.Decision.ALLOW,
            policy.shouldAttempt("92:4C:79:EB:2F:A1", enabled = true, unlocked = true)
        )
        now += 5_000L
        assertEquals(
            AutoAllowWifi.Decision.COOLDOWN,
            policy.shouldAttempt("92:4c:79:eb:2f:a1", enabled = true, unlocked = true)
        )
        // Different BSSID is not blocked by the first one's cooldown.
        assertEquals(
            AutoAllowWifi.Decision.ALLOW,
            policy.shouldAttempt("aa:bb:cc:dd:ee:ff", enabled = true, unlocked = true)
        )
        // After cooldown expires, the first BSSID can be attempted again.
        now += 5_000L
        assertEquals(
            AutoAllowWifi.Decision.ALLOW,
            policy.shouldAttempt("92:4c:79:eb:2f:a1", enabled = true, unlocked = true)
        )
    }

    @Test
    fun markAllowedClearsCooldown() {
        val policy = AutoAllowWifi(cooldownMs = 10_000L, clock = { 1_000L })
        assertEquals(
            AutoAllowWifi.Decision.ALLOW,
            policy.shouldAttempt("92:4c:79:eb:2f:a1", enabled = true, unlocked = true)
        )
        policy.markAllowed("92:4C:79:EB:2F:A1")
        assertEquals(
            AutoAllowWifi.Decision.ALLOW,
            policy.shouldAttempt("92:4c:79:eb:2f:a1", enabled = true, unlocked = true)
        )
    }
}
