package com.surfcam.core

import com.surfcam.core.director.*
import com.surfcam.core.geometry.CameraModel
import com.surfcam.core.model.*
import com.surfcam.core.tracking.Tracker
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs

/** Recherche de « Pic auto » : la caméra simulée va instantanément où le pilote l'envoie, champ de 18° (vrai ×5). */
class PeakSearchTest {
    private val cam = CameraModel(1280, 720, 18.0)

    private class Run(val director: Director, val cam: CameraModel) {
        val tracker = Tracker(); var heading = 0.0; var i = 0
        val notes = ArrayList<String>(); val aims = ArrayList<Double>()
        fun step(surfer: Double?, clip: Boolean = false) {
            val t = i++ * 500_000L
            val dets = listOfNotNull(surfer?.takeIf { abs(it - heading) < cam.hfovDeg / 2 }?.let {
                val x = cam.xForAzimuthOffset(it - heading); Detection(Box(x - 6, 350.0, x + 6, 370.0), 0.7)
            })
            val f = Frame(t, heading, 0.0, cam, 5.0, dets)
            val c = director.onFrame(f, tracker.update(WorldProjection.observeAll(f), t), heading, null, clip)
            if (c.gimbalOrder != null) heading = c.aimDeg
            notes += c.note; aims += c.aimDeg
        }
    }
    private fun run(cfg: DirectorConfig = DirectorConfig(autoPeak = true)) = Run(Director(Subject.EVERYONE, 0.0, cfg), cam)

    @Test fun oneShortTourThenRestAtThePeak() {
        val r = run()
        repeat(240) { r.step(null) } // 2 minutes sans personne
        assertTrue(r.aims.take(59).all { it == 0.0 })
        val searching = r.notes.count { it.contains("recherche") }
        assertTrue("$searching images de recherche", searching in 16..64) // 32 s au plus sur 120
        assertTrue(r.aims.any { it > 8.0 } && r.aims.any { it < -8.0 })
        assertTrue(r.aims.all { abs(it) <= 25.0 })
        assertEquals(0.0, r.aims[140], 1e-6) // tour fini : retour au pic et repos
    }

    @Test fun findsAGroupOutsideTheFrameAndStaysOnIt() {
        val r = run()
        repeat(160) { r.step(16.0) } // hors champ au départ (champ ±9°)
        assertTrue("cap final ${r.heading}", abs(r.heading - 16.0) < 9.0)
        assertTrue(r.director.cameramanReport().contains("1 recherche(s), 1 réussie(s)"))
        val off = run(DirectorConfig(autoPeak = true, autoSearch = false))
        repeat(160) { off.step(16.0) }
        assertEquals(0.0, off.heading, 1e-6)
    }

    @Test fun aClipStopsTheSearchAtOnce() {
        val r = run()
        repeat(64) { r.step(null) }
        assertTrue(r.notes.last().contains("recherche"))
        r.step(null, clip = true)
        assertFalse(r.notes.last().contains("recherche"))
        repeat(40) { r.step(null) } // et le délai repart de zéro
        assertFalse(r.notes.last().contains("recherche"))
    }

    @Test fun neverLeavesTheDrawnZone() {
        val r = run()
        r.director.setPeakZone(-6.0, 6.0, 0L)
        repeat(240) { r.step(12.0) }
        assertTrue(r.aims.all { abs(it) <= 6.0 + 1e-6 })
    }
}
