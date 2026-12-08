package com.surfcam.app.domain.analysis

import com.surfcam.core.clip.ClipAction
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

class JournalReplayTest {

    @Test fun `un clip va du depart a l'arret`() {
        assertEquals(listOf(ClipRange(1, 9)), JournalReplay.rangesOf(listOf(ClipAction.Start(1), ClipAction.Stop(9))))
    }

    @Test fun `une fausse vague jetee ne donne aucun clip`() {
        val r = JournalReplay.rangesOf(listOf(ClipAction.Start(1), ClipAction.Discard("assis"), ClipAction.Start(20), ClipAction.Stop(30)))
        assertEquals(listOf(ClipRange(20, 30)), r)
    }

    @Test fun `la fin provisoire compte, sauf si la vague reprend`() {
        assertEquals(listOf(ClipRange(1, 5)), JournalReplay.rangesOf(listOf(ClipAction.Start(1), ClipAction.Hold(5), ClipAction.Stop(10))))
        assertEquals(listOf(ClipRange(1, 12)), JournalReplay.rangesOf(listOf(ClipAction.Start(1), ClipAction.Hold(5), ClipAction.Resume, ClipAction.Stop(12))))
    }

    /** Rejeu d'un vrai journal (SURFCAM_JOURNAL) ; écrit les passages au format de cmp_bilan.py (SURFCAM_RIDES_CSV). */
    @Test fun `rejeu d'un vrai journal`() {
        val path = System.getenv("SURFCAM_JOURNAL")
        assumeTrue(path != null && File(path).exists())
        val r = File(path!!).bufferedReader().use { JournalReplay.replay(it) }
        val t0 = 12 * 3600 + 20 * 60 + 12.8
        fun clk(us: Long): String { val s = t0 + us / 1e6; return "%02d:%02d:%04.1f".format((s / 3600).toInt(), (s / 60 % 60).toInt(), s % 60) }
        System.getenv("SURFCAM_RIDES_CSV")?.let { out ->
            File(out).printWriter().use { w ->
                w.println("debut;fin;gardee;raison")
                r.ranges.forEach { w.println("${clk(it.startUs)};${clk(it.endUs)};true;r7") }
            }
        }
        println("journal : ${r.frames} images, ${r.durationUs / 60_000_000} min, ${r.ranges.size} passages")
    }
}
