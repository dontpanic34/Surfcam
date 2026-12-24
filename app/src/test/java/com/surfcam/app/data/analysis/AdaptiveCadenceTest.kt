package com.surfcam.app.data.analysis

import org.junit.Assert.*
import org.junit.Test

class AdaptiveCadenceTest {
    @Test fun staysPreciseThroughIsolatedStalls() {
        val guard = AdaptiveCadence()
        var us = 0L
        repeat(40) {
            assertFalse(guard.selectFast(us, false, false))
            us += if (it % 4 == 0) 1_600_000L else 600_000L
        }
    }

    @Test fun fiveSlowIntervalsInSevenSwitchOnce() {
        val guard = AdaptiveCadence()
        var us = 0L
        for (dt in listOf(800, 900, 500, 700, 500, 800, 800)) {
            assertFalse(guard.selectFast(us, false, false))
            us += dt * 1000L
        }
        assertTrue(guard.selectFast(us, false, false))
        assertEquals(800L, guard.medianMs)
        repeat(20) { assertTrue(guard.selectFast(us + it * 300_000L, true, false)) }
    }

    @Test fun waitsUntilEndOfCandidateOrClip() {
        val guard = AdaptiveCadence()
        repeat(15) { assertFalse(guard.selectFast(it * 750_000L, true, false)) }
        assertTrue(guard.selectFast(15 * 750_000L, false, false))
    }

    @Test fun slowStartDoesNotLockTheFastModel() {
        val guard = AdaptiveCadence(warmupUs = 20_000_000L)
        var us = 5_000_000_000L
        repeat(20) { assertFalse(guard.selectFast(us, false, false)); us += 900_000L } // 18 s lentes au démarrage
        repeat(60) { assertFalse(guard.selectFast(us, false, false)); us += 500_000L } // puis cadence normale
        repeat(8) { guard.selectFast(us, false, false); us += 900_000L }
        assertTrue(guard.fast) // un vrai ralentissement ensuite bascule toujours
    }

    @Test fun ignoresIntentionalSlowingAndClockReset() {
        val guard = AdaptiveCadence()
        repeat(20) { assertFalse(guard.selectFast(it * 1_000_000L, false, true)) }
        repeat(7) { assertFalse(guard.selectFast(it * 800_000L, false, false)) }
        repeat(7) { assertFalse(guard.selectFast(it * 800_000L, false, false)) }
    }
}
