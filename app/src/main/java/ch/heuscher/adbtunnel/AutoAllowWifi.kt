package ch.heuscher.adbtunnel

/**
 * Decides whether [TunnelService] should automatically turn on Wireless debugging for an unknown
 * Wi-Fi access point (BSSID) so [AllowDialogService] can answer Android's prompt.
 *
 * Keeps a per-BSSID cooldown so a prompt that fails or is dismissed is not spammed in a loop,
 * and waits while the phone is locked because Android will not show the dialog behind the
 * keyguard.
 */
class AutoAllowWifi(
    private val cooldownMs: Long = DEFAULT_COOLDOWN_MS,
    private val clock: () -> Long = System::currentTimeMillis
) {
    enum class Decision {
        ALLOW,
        WAIT_UNLOCK,
        COOLDOWN,
        DISABLED
    }

    private val attemptedAt = HashMap<String, Long>()

    @Synchronized
    fun shouldAttempt(bssid: String, enabled: Boolean, unlocked: Boolean): Decision {
        if (!enabled) return Decision.DISABLED
        if (!unlocked) return Decision.WAIT_UNLOCK
        val key = bssid.trim().lowercase()
        val now = clock()
        val last = attemptedAt[key]
        if (last != null && now - last < cooldownMs) return Decision.COOLDOWN
        attemptedAt[key] = now
        return Decision.ALLOW
    }

    @Synchronized
    fun markAllowed(bssid: String) {
        attemptedAt.remove(bssid.trim().lowercase())
    }

    @Synchronized
    fun clear() {
        attemptedAt.clear()
    }

    companion object {
        const val DEFAULT_COOLDOWN_MS = 10 * 60_000L
    }
}
