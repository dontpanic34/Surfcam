package com.surfcam.core

import com.surfcam.core.director.Director
import com.surfcam.core.director.DirectorConfig
import com.surfcam.core.director.SidePlacement
import com.surfcam.core.director.Subject
import com.surfcam.core.geometry.CameraModel
import com.surfcam.core.model.Box
import com.surfcam.core.model.Detection
import com.surfcam.core.model.Frame
import com.surfcam.core.model.WorldProjection
import com.surfcam.core.tracking.Tracker
import org.junit.Assert.*
import org.junit.Test

class SidePlacementTest {
    private val group = listOf(0.0, 5.0, 8.0)

    @Test fun pilotCanProtectEitherEdgeWithoutLosingTheCentre() {
        for (sign in listOf(-1, 1)) {
            val positions = group.map { 12.0 + sign * it }
            val pilot = SidePlacement()
            for (i in 0..5) {
                val seen = if (i == 3) emptyList() else positions
                assertNull(pilot.update(i * 500_000L, 12.0, 18.0, seen, positions))
            }
            val aim = pilot.update(3_000_000L, 12.0, 18.0, positions, positions)!!
            assertEquals(12.0 + sign * 2.6, aim, 1e-6)
            for (i in 7..18) assertNull(pilot.update(i * 500_000L, aim, 18.0, positions, positions))
        }
    }

    @Test fun protectsOneSurferAtTheEdgeEvenWithSomebodyAtTheCentre() {
        val pilot = SidePlacement()
        val pair = listOf(0.0, 8.0)
        for (i in 0..4) assertNull(pilot.update(i * 650_000L, 0.0, 18.0, pair, pair))
        assertEquals(2.6, pilot.update(3_250_000L, 0.0, 18.0, pair, pair)!!, 1e-6)
    }

    @Test fun noShiftForIsolatedOrConflictingTargets() {
        for (positions in listOf(group + (-7.0), listOf(8.0), listOf(5.0, 8.0), listOf(0.0, 3.5, 5.0))) {
            val pilot = SidePlacement()
            for (i in 0..12) assertNull(pilot.update(i * 500_000L, 0.0, 18.0, positions, positions))
        }
    }

    @Test fun longGapBreaksEvidenceAndHiddenOppositeSurferIsProtected() {
        val pilot = SidePlacement()
        for (i in listOf(0, 1, 2, 6, 7, 8, 9, 10, 11)) {
            assertNull(pilot.update(i * 500_000L, 0.0, 18.0, group, group))
        }
        assertNull(pilot.update(6_000_000L, 0.0, 18.0, group, group + (-7.0)))
    }

    @Test fun compareWithReferenceAndRespectClipLock() {
        fun run(enabled: Boolean, locked: Boolean = false, recenter: Boolean = true): Double {
            val director = Director(Subject.EVERYONE, 0.0, DirectorConfig(
                sidePlacement = enabled, recenterOnGroup = recenter, lineupReturn = false))
            val tracker = Tracker()
            val camera = CameraModel(1280, 720, 18.0)
            val detections = group.map {
                val x = camera.xForAzimuthOffset(it)
                Detection(Box(x - 6, 350.0, x + 6, 370.0), 0.8)
            }
            var aim = 0.0
            for (i in 0..9) {
                val now = i * 500_000L
                val f = Frame(now, 0.0, 0.0, camera, 5.0, detections)
                val tracks = tracker.update(WorldProjection.observeAll(f), now)
                aim = director.onFrame(f, tracks, 0.0, null, locked && i in 3..7).aimDeg
            }
            return aim
        }
        assertEquals(0.0, run(false), 1e-6)
        assertEquals(0.0, run(true, locked = true), 1e-6)
        assertEquals(0.0, run(true, recenter = false), 1e-6)
        assertEquals(2.6, run(true), 0.05)
    }
}
