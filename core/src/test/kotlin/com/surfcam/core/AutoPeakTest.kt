package com.surfcam.core

import com.surfcam.core.director.*
import com.surfcam.core.geometry.CameraModel
import com.surfcam.core.model.*
import com.surfcam.core.sim.Simulator
import com.surfcam.core.tracking.Tracker
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs

class AutoPeakTest {
    private val config = DirectorConfig(autoPeak = true)

    @Test fun ignoresPassersAndKeepsBothEdges() {
        val group = WaitingGroup()
        for (i in 0..10) {
            val now = i * 500_000L
            assertEquals(0.0, group.target(now, 18.0, 0.0, 25.0, listOf(i * 1.4 - 7)), 1e-6)
        }
        group.reset()
        for (i in 0..10) assertEquals(0.0,
            group.target(i * 500_000L, 18.0, 0.0, 25.0, listOf(-8.0, 8.0)), 1e-6)
    }

    @Test fun sideGroupSurvivesFoamButNotAnOldSighting() {
        val group = WaitingGroup()
        fun see(second: Long, vararg angles: Double) =
            group.target(second * 1_000_000L, 18.0, 0.0, 25.0, angles.toList())
        assertEquals(0.0, see(0, 7.0), 0.01)
        assertEquals(0.0, see(1, 7.2), 0.01)
        see(2)
        val home = see(3, 7.1)
        assertTrue(home in 4.0..7.5)
        assertEquals(home, see(26), 0.01)
        assertEquals(0.0, see(100), 0.01)
    }

    @Test fun rideAndTailTakePriorityThenReturnToWaitingGroup() {
        val director = Director(Subject.EVERYONE, 0.0, config)
        val tracker = Tracker()
        val camera = CameraModel(1280, 720, 18.0)
        fun step(i: Int, heading: Double, surfer: Double?, riding: Boolean, clip: Boolean): Command {
            val now = i * 500_000L
            val dets = listOfNotNull(surfer?.let {
                val x = camera.xForAzimuthOffset(it - heading)
                Detection(Box(x - 6, 350.0, x + 6, 370.0), 0.8)
            })
            val frame = Frame(now, heading, 0.0, camera, 5.0, dets)
            val tracks = tracker.update(WorldProjection.observeAll(frame), now)
            return director.onFrame(frame, tracks, heading, if (riding) tracks.first { it.isVisibleAt(now) }.id else null, clip)
        }
        for (i in 0..8) step(i, 0.0, -6.0, false, false)
        for (i in 9..25) assertEquals(DirectorState.FOLLOW, step(i, 6.0, 7.0, true, true).state)
        assertNull(step(29, 6.0, null, false, true).gimbalOrder)
        val back = step(32, 6.0, null, false, false)
        assertTrue(back.aimDeg < -3.0 && back.gimbalOrder!!.deltaDeg < 0.0)
        director.setPeakZone(-1.0, 1.0, 17_000_000L)
        for (i in 35..48) assertEquals(0.0, step(i, 0.0, -7.0, false, false).aimDeg, 0.01)
    }

    @Test fun compareAt18Degrees() {
        var total = 0
        val framed = IntArray(2)
        val clips = IntArray(2)
        for (seed in 1..12) {
            val scenario = Simulator.Scenario(seed = seed, subject = Subject.EVERYONE, analysisHz = 1.5,
                inferenceLatencySec = 0.6, wideHfovDeg = 76.75, peakDeg = (seed % 3 - 1) * 5.0)
            val runs = listOf(DirectorConfig(sidePlacement = true), config).map {
                Simulator(scenario, it, repeatableSea = true).run()
            }
            assertEquals(runs[0].rides, runs[1].rides)
            total += runs[0].rides.count { it.endSec - it.startSec >= 3 }
            runs.forEachIndexed { index, result ->
                framed[index] += result.rides.count { it.endSec - it.startSec >= 3 && abs(it.startOffset) <= 0.9 }
                clips[index] += result.capturedRides { true }.first
                assertEquals(0, result.zoomChanges)
            }
        }
        println("Départs simulés dans les 90 % centraux sur $total : ${framed.toList()}, recouvrement par les clips : ${clips.toList()}")
        assertTrue(total > 0 && framed[1] >= framed[0] && clips[1] >= clips[0])
    }
}
