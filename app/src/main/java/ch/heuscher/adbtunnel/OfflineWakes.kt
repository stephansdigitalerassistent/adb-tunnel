package ch.heuscher.adbtunnel

/**
 * How often a phone without any network but with Wi-Fi switched on wakes to give Wi-Fi a chance.
 * An Onyx Boox freezes its CPU 2.5 s after the screen stops changing and refuses every wake lock
 * then; when its access point dropped it during such a freeze, it stayed offline until someone
 * touched it, 22 minutes on 2026-12-05. Short drops come back after the first wakes; a phone that
 * really is out of range soon wakes only every [LONGEST_MS], as it did before.
 */
internal class OfflineWakes {
    private var lastMs = 0L

    /** Whether the stretch has had a wake already: the one that ended the last sleep. */
    val woken: Boolean get() = lastMs > 0

    /** The network is back, or Wi-Fi is off: the next stretch starts short again. */
    fun reset() {
        lastMs = 0
    }

    /** How long to sleep until the next wake: [FIRST_MS], then twice as long each time. */
    fun nextSleepMs(): Long {
        lastMs = (lastMs * 2).coerceIn(FIRST_MS, LONGEST_MS)
        return lastMs
    }

    companion object {
        const val FIRST_MS = 3 * 60_000L
        /** The check that was the only one before: an airplane-mode night stays quiet. */
        const val LONGEST_MS = 30 * 60_000L
        /** Awake after each wake: a scan, association and DHCP take a few seconds each. */
        const val WINDOW_MS = 20_000L
    }
}
