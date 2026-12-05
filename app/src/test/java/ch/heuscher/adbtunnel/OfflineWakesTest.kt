package ch.heuscher.adbtunnel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OfflineWakesTest {
    @Test
    fun startsShortAndDoublesUpToTheOldCheck() {
        val wakes = OfflineWakes()
        assertFalse(wakes.woken)
        val sleeps = List(7) { wakes.nextSleepMs() / 60_000L }
        assertEquals(listOf(3L, 6L, 12L, 24L, 30L, 30L, 30L), sleeps)
        assertTrue(wakes.woken)
    }

    @Test
    fun aNetworkStartsTheNextStretchShortAgain() {
        val wakes = OfflineWakes()
        repeat(4) { wakes.nextSleepMs() }
        wakes.reset()
        assertFalse(wakes.woken)
        assertEquals(OfflineWakes.FIRST_MS, wakes.nextSleepMs())
    }
}
