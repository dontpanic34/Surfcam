package com.surfcam.core

import com.surfcam.core.clip.ClipAction
import com.surfcam.core.clip.ClipPlanner
import com.surfcam.core.geometry.CameraModel
import com.surfcam.core.heading.GimbalOrder
import com.surfcam.core.heading.HeadingTimeline
import com.surfcam.core.model.Box
import com.surfcam.core.model.Detection
import com.surfcam.core.model.Frame
import com.surfcam.core.model.WorldProjection
import com.surfcam.core.ride.RideDetector
import com.surfcam.core.ride.RideEvent
import com.surfcam.core.tracking.Hungarian
import com.surfcam.core.tracking.Tracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreTest {

    private val tele = CameraModel(1280, 720, 16.4)

    @Test
    fun cameraRoundTrip() {
        for (x in listOf(0.0, 100.0, 640.0, 1000.0, 1280.0)) {
            assertEquals(x, tele.xForAzimuthOffset(tele.azimuthOffsetDeg(x)), 1e-6)
        }
        assertEquals(8.2, tele.azimuthOffsetDeg(1280.0), 1e-6)
        // ≈ 78 px par degré au centre : la valeur utilisée par l'appli actuelle.
        assertEquals(78.0, tele.pxPerDegAtCenter, 1.0)
        val wide = CameraModel(1280, 720, 70.0)
        assertEquals(wide.zoomedBy(5.0).hfovDeg, 15.9, 0.3)
    }

    @Test
    fun headingInterpolatesAndReconstructs() {
        val h = HeadingTimeline()
        h.add(0, 0.0)
        h.add(1_000_000, 10.0)
        assertEquals(5.0, h.at(500_000)!!, 1e-9)
        assertEquals(10.0, h.at(2_000_000)!!, 1e-9)
        // Gyroscope tous les 0,5 s, un ordre de +4,6° en 1,6 s à t = 1 s : le cap reconstitué suit la rampe entre deux relevés.
        val gyro = listOf(0L to 0.0, 500_000L to 0.0, 1_000_000L to 0.0, 1_500_000L to 1.4, 2_000_000L to 2.9, 2_500_000L to 4.3, 3_000_000L to 4.6, 3_500_000L to 4.6)
        val r = HeadingTimeline.reconstruct(gyro, listOf(GimbalOrder(1_000_000, 4.6, 1_600_000)))
        assertEquals(0.0, r.at(900_000)!!, 0.05)
        assertEquals(2.2, r.at(1_750_000)!!, 0.2)
        assertEquals(4.6, r.at(3_200_000)!!, 0.1)
    }

    @Test
    fun hungarianFindsGlobalOptimum() {
        // Au plus proche un par un, la ligne 0 prendrait la colonne 0 (1) et la ligne 1 la colonne 1 (10) : total 11.
        // L'optimum est 0→1 (2) et 1→0 (2) : total 4.
        val a = Hungarian.solve(arrayOf(doubleArrayOf(1.0, 2.0), doubleArrayOf(2.0, 10.0)))
        assertEquals(1, a[0])
        assertEquals(0, a[1])
        val forbidden = Hungarian.solve(arrayOf(doubleArrayOf(Double.POSITIVE_INFINITY, 3.0), doubleArrayOf(Double.POSITIVE_INFINITY, 1.0)))
        assertEquals(-1, forbidden[0])
        assertEquals(1, forbidden[1])
    }

    private fun frame(tUs: Long, heading: Double, vararg boxes: Pair<Double, Double>, h: Double = 60.0, aspect: Double = 1.5): Frame =
        Frame(tUs, heading, 0.0, tele, 5.0, boxes.map { (x, y) -> Detection(Box(x - h / aspect / 2, y - h / 2, x + h / aspect / 2, y + h / 2), 0.8) })

    @Test
    fun gimbalStepDoesNotBreakTheTrack() {
        // Un surfeur immobile à l'azimut +2° ; le gimbal pivote de 0 à +6° en une seconde : à l'image il saute de ~470 px.
        val tracker = Tracker()
        var id: Int? = null
        for (i in 0..10) {
            val heading = (i * 0.6).coerceAtMost(6.0)
            val x = tele.xForAzimuthOffset(2.0 - heading)
            val tracks = tracker.update(WorldProjection.observeAll(frame(i * 500_000L, heading, x to 360.0)), i * 500_000L)
            assertEquals(1, tracks.size)
            if (id == null) id = tracks[0].id else assertEquals(id, tracks[0].id)
        }
    }

    @Test
    fun sizeMismatchBlocksIdentitySwap() {
        // Cas du clip « Vague 9 » : le surfeur en vague (grande boîte) disparaît une image ; une petite silhouette voisine
        // ne doit pas reprendre son identité.
        val tracker = Tracker()
        val t0 = tracker.update(WorldProjection.observeAll(frame(0, 0.0, 600.0 to 330.0, h = 70.0)), 0)
        val big = t0.single().id
        tracker.update(WorldProjection.observeAll(frame(500_000, 0.0, 580.0 to 332.0, h = 70.0)), 500_000)
        val after = tracker.update(WorldProjection.observeAll(frame(1_000_000, 0.0, 570.0 to 330.0, h = 15.0, aspect = 1.2)), 1_000_000)
        val small = after.first { it.lastSeenUs == 1_000_000L }
        assertTrue("la petite silhouette ne doit pas reprendre la piste du surfeur", small.id != big)
    }

    @Test
    fun sittingSurferDoesNotTriggerAndRiderDoes() {
        val tracker = Tracker()
        val rides = RideDetector()
        var started: RideEvent.Started? = null
        var ended: RideEvent.Ended? = null
        // Surfeur assis (monte et descend avec la houle) pendant 20 s, puis part sur une vague à ~3 corps/s pendant 8 s.
        var t = 0L
        while (t < 40_000_000) {
            val sec = t / 1e6
            val (az, el, aspect) = when {
                sec < 20 -> Triple(1.0, 0.15 * kotlin.math.sin(sec * 1.3), 1.15)
                sec < 28 -> Triple(1.0 + (sec - 20) * 2.3, 0.0, 1.6)
                else -> Triple(1.0 + 8 * 2.3, 0.0, 1.15)
            }
            val heading = if (sec < 21) 0.0 else (az - 1.0)
            val x = tele.xForAzimuthOffset(az - heading)
            val y = tele.yForElevationOffset(el)
            // Assis : 30 px (tête et buste) ; debout sur la vague : 75 px (×2,5, comme les vraies vagues du 07/12).
            val h = if (sec in 20.0..28.0) 75.0 else 30.0
            val tracks = tracker.update(WorldProjection.observeAll(frame(t, heading, x to y, h = h, aspect = aspect)), t)
            // Une image sur sept ratée pendant la vague : la confirmation ne doit pas repartir de zéro.
            val missed = sec in 20.0..28.0 && (t / 500_000) % 7 == 3L
            val ev = rides.onFrame(if (missed) emptyList() else tracks, t)
            if (ev is RideEvent.Started) {
                assertNull("pas de déclenchement assis", if (sec < 20) ev else null)
                started = ev
            }
            if (ev is RideEvent.Ended) ended = ev
            t += 500_000
        }
        assertNotNull("la vague doit déclencher", started)
        assertTrue("départ estimé près de 20 s : ${started!!.takeoffUs}", started!!.takeoffUs in 19_000_000..22_000_000)
        assertNotNull(ended)
        assertTrue("vague gardée : ${ended!!.reason}", ended.kept)
    }

    @Test
    fun shortRideIsNotRejectedByDuration() {
        val tracker = Tracker()
        val rides = RideDetector()
        var ended: RideEvent.Ended? = null
        // 1,5 s de glisse, puis le surfeur reste sur place : il faut laisser passer le délai de fin pour que la course soit jugée.
        for (i in 0..24) {
            val t = i * 250_000L
            val az = if (i < 3) 0.0 else (minOf(i, 8) - 2) * 1.5
            val x = tele.xForAzimuthOffset(az)
            val aspect = if (i in 3..6) 1.6 else 1.1
            val tracks = tracker.update(WorldProjection.observeAll(frame(t, 0.0, x to 360.0, h = 60.0, aspect = aspect)), t)
            val event = rides.onFrame(tracks, t)
            if (event is RideEvent.Ended) ended = event
        }
        assertNotNull("a short moving ride should be evaluated", ended)
        assertTrue("duration alone must not reject a surf ride", ended!!.reason != "trop courte (0,0 s < 2,0 s)")
    }

    @Test
    fun clipPlannerDiscardsRejectedRide() {
        val p = ClipPlanner()
        val s = p.onRide(RideEvent.Started(1, 10_000_000, 2.0, 1.4), 11_000_000)
        assertEquals(ClipAction.Start(5_000_000), s.single())
        val f = com.surfcam.core.ride.RideFeatures(1_000_000, 1.0, 1.0, 1.0, 1.0, 0.5, 3, false, 1.0)
        val e = p.onRide(RideEvent.Ended(1, 10_000_000, 11_000_000, f, false, "trop courte"), 12_000_000)
        assertTrue(e.single() is ClipAction.Discard)
    }
    @Test
    fun dynamicZoomTightensOnTakeoffAndWidensBack() {
        // Surveillance à ×3,5 : au calme le pilote demande ×3,5 ; un départ possible → ×5 ; 2,5 s après, retour à ×3,5.
        val director = com.surfcam.core.director.Director(
            com.surfcam.core.director.Subject.EVERYONE, 0.0, com.surfcam.core.director.DirectorConfig(searchZoom = 3.5),
        )
        val tracker = Tracker()
        fun step(tUs: Long, candidate: Boolean): Double {
            val f = frame(tUs, 0.0, 640.0 to 360.0)
            val tracks = tracker.update(WorldProjection.observeAll(f), tUs)
            director.candidateTrackId = if (candidate) tracks.first().id else null
            return director.onFrame(f, tracks, 0.0, null, false).zoom
        }
        assertEquals(3.5, step(0, false), 1e-9)
        assertEquals(5.0, step(500_000, true), 1e-9)
        assertEquals(5.0, step(2_000_000, false), 1e-9)
        assertEquals(3.5, step(3_500_000, false), 1e-9)
        // Sans zoom dynamique (×5 partout), le pilote ne demande jamais autre chose que ×5.
        val fixed = com.surfcam.core.director.Director(com.surfcam.core.director.Subject.EVERYONE, 0.0)
        assertEquals(5.0, fixed.onFrame(frame(0, 0.0), emptyList(), 0.0, null, false).zoom, 1e-9)
    }

    @Test
    fun recentersOnTheGroupWhenTheCentreStaysEmpty() {
        // Attente au pic, téléobjectif de 9° : un surfeur assis à 3,5° du centre (hors de la bande du milieu, 30 % du champ).
        // Ancien réglage (sans mémoire, 20 s) : au pic avant 20 s, sur lui après. Nouveau (16/12) : sur lui dès ~10 s.
        // Quelqu'un au centre : on reste autour du centre.
        val cam = CameraModel(1280, 720, 9.0)
        val old = com.surfcam.core.director.DirectorConfig(lineupMemoryUs = 0, recenterAfterUs = 20_000_000, lineupReturn = false, smartSearch = false)
        fun aimAfter(seconds: Int, offsetDeg: Double, cfg: com.surfcam.core.director.DirectorConfig = com.surfcam.core.director.DirectorConfig(), hiddenEvery: Int = 0): Double {
            val director = com.surfcam.core.director.Director(com.surfcam.core.director.Subject.EVERYONE, 0.0, cfg)
            val tracker = Tracker()
            val x = cam.xForAzimuthOffset(offsetDeg)
            var aim = 0.0
            for (i in 0..seconds * 2) {
                val t = i * 500_000L
                // hiddenEvery : une image sur N sans personne (une vague passe devant le surfeur).
                val hidden = hiddenEvery > 0 && i % hiddenEvery == 0
                val f = Frame(t, 0.0, 0.0, cam, 5.0, if (hidden) emptyList() else listOf(Detection(Box(x - 6, 350.0, x + 6, 370.0), 0.7)))
                val tracks = tracker.update(WorldProjection.observeAll(f), t)
                aim = director.onFrame(f, tracks, 0.0, null, false).aimDeg
            }
            return aim
        }
        assertEquals(0.0, aimAfter(15, 3.5, old), 1e-6)
        assertTrue(aimAfter(25, 3.5, old) > 3.0)
        assertEquals(0.0, aimAfter(25, 0.5, old), 1e-6)
        assertEquals(0.0, aimAfter(3, 3.5), 1e-6)
        assertTrue(aimAfter(12, 3.5) > 3.0)
        assertTrue(kotlin.math.abs(aimAfter(25, 0.5)) < 1.0)
        // Le surfeur disparaît une image sur 6 derrière les vagues : l'ancien réglage ne se replace jamais, le nouveau si.
        assertEquals(0.0, aimAfter(40, 3.5, old, hiddenEvery = 6), 1e-6)
        assertTrue(aimAfter(15, 3.5, hiddenEvery = 6) > 3.0)
    }

    @Test
    fun searchGoesFirstToWhereSurfersWereWaiting() {
        // Des surfeurs attendent 30 s à 6° du pic (la caméra les voit, cap réel 6°), puis plus personne pendant 30 s, caméra
        // revenue au pic (cap 0) : la recherche commence par la place où ils attendaient, pas par un balayage.
        val cam = CameraModel(1280, 720, 9.0)
        val director = com.surfcam.core.director.Director(com.surfcam.core.director.Subject.EVERYONE, 0.0)
        val tracker = Tracker()
        val x = cam.xForAzimuthOffset(0.0)
        for (i in 0..60) {
            val t = i * 500_000L
            val f = Frame(t, 6.0, 0.0, cam, 5.0, listOf(Detection(Box(x - 6, 350.0, x + 6, 370.0), 0.7)))
            director.onFrame(f, tracker.update(WorldProjection.observeAll(f), t), 6.0, null, false)
        }
        val notes = mutableListOf<String>()
        var aim = 0.0
        for (i in 61..140) {
            val t = i * 500_000L
            val f = Frame(t, 0.0, 0.0, cam, 5.0, emptyList())
            val c = director.onFrame(f, tracker.update(WorldProjection.observeAll(f), t), 0.0, null, false)
            notes += c.note; aim = c.aimDeg
        }
        assertEquals(6.0, aim, 0.5)
        assertTrue(director.cameramanReport().startsWith("surfeurs dans le cadre"))
    }

    @Test
    fun sweepsAtX5WhenNobodyIsSeenThenStopsOnTheFirstSurfer() {
        // Personne en vue pendant 20 s : balayage autour du pic. Un surfeur apparaît : arrêt et recentrage sur lui.
        val cam = CameraModel(1280, 720, 9.0)
        val director = com.surfcam.core.director.Director(com.surfcam.core.director.Subject.EVERYONE, 0.0, com.surfcam.core.director.DirectorConfig(sweep = true))
        val tracker = Tracker()
        val aims = mutableListOf<Double>()
        for (i in 0..56) { // 28 s sans personne
            val t = i * 500_000L
            val f = Frame(t, 0.0, 0.0, cam, 5.0, emptyList())
            aims += director.onFrame(f, tracker.update(WorldProjection.observeAll(f), t), 0.0, null, false).aimDeg
        }
        assertEquals(0.0, aims[30], 1e-6) // à 15 s : encore au pic
        assertTrue(aims.drop(41).any { it < -3.0 } && aims.drop(41).any { it > 3.0 }) // après 20 s : à gauche puis à droite
        // Un surfeur apparaît à 2° à droite (cap réel 0) : le balayage s'arrête et on vise vers lui.
        val x = cam.xForAzimuthOffset(2.0)
        var aim = 0.0
        for (i in 57..60) {
            val t = i * 500_000L
            val f = Frame(t, 0.0, 0.0, cam, 5.0, listOf(Detection(Box(x - 6, 350.0, x + 6, 370.0), 0.7)))
            aim = director.onFrame(f, tracker.update(WorldProjection.observeAll(f), t), 0.0, null, false).aimDeg
        }
        assertEquals(2.0, aim, 0.5)
    }

    @Test
    fun dualCameraAimsTheTeleAtACandidateSeenOnlyInTheWideShot() {
        // Double caméra : plan large de 20° qui détecte, téléobjectif de 9° qui filme. Un départ possible à 4° du centre est bien
        // dans le plan large, mais au bord du champ filmé : le pilote doit tourner vers lui. Sans le champ du téléobjectif, il
        // croirait le surfeur bien cadré (4° sur un champ de 20°) et ne bougerait pas.
        val wide = CameraModel(1280, 720, 20.0)
        fun run(film: Double?): List<GimbalOrder> {
            val director = com.surfcam.core.director.Director(com.surfcam.core.director.Subject.EVERYONE, 0.0)
            director.filmHfovDeg = film
            val tracker = Tracker()
            val x = wide.xForAzimuthOffset(4.0)
            val orders = mutableListOf<GimbalOrder>()
            for (i in 0..2) {
                val t = i * 500_000L
                val f = Frame(t, 0.0, 0.0, wide, 5.0, listOf(Detection(Box(x - 10, 340.0, x + 10, 380.0), 0.8)))
                val tracks = tracker.update(WorldProjection.observeAll(f), t)
                director.candidateTrackId = tracks.first().id
                director.onFrame(f, tracks, 0.0, null, false).gimbalOrder?.let { orders += it }
            }
            return orders
        }
        val dual = run(9.0)
        println("double caméra : ordres ${dual.map { "%+.2f° en %.2f s".format(it.deltaDeg, it.durationUs / 1e6) }}")
        assertTrue(dual.isNotEmpty() && dual.first().deltaDeg > 0.0)
        assertTrue(run(null).isEmpty())
    }
}

class JournalTest {
    @Test
    fun roundTrip() {
        val f = Frame(123_456, 2.5, -0.3, CameraModel(1280, 720, 16.4), 5.0,
            listOf(Detection(Box(10.0, 20.0, 30.0, 70.0), 0.81, 0.01)), listOf(com.surfcam.core.model.MarkerBlob(15.0, 30.0, 9)))
        val sw = java.io.StringWriter()
        com.surfcam.core.journal.FrameJournal.writeFrame(sw, f)
        com.surfcam.core.journal.FrameJournal.writeEvent(sw, 200_000, "gimbal", "ordre +4,6° en 1,6 s")
        val entries = com.surfcam.core.journal.FrameJournal.read(java.io.BufferedReader(java.io.StringReader(sw.toString()))).toList()
        val g = (entries[0] as com.surfcam.core.journal.FrameJournal.Entry.FrameEntry).frame
        assertEquals(f.timeUs, g.timeUs)
        assertEquals(0.81, g.detections[0].confidence, 1e-3)
        assertEquals(9, g.blobs[0].pixels)
        assertEquals("ordre +4,6° en 1,6 s", (entries[1] as com.surfcam.core.journal.FrameJournal.Entry.Event).text)
    }

}
