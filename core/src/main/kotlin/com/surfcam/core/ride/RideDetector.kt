package com.surfcam.core.ride

import com.surfcam.core.tracking.Track
import com.surfcam.core.tracking.TrackPoint
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Réglages de la détection du surf. Ils sont fixes et numérotés : on les change sur le banc, jamais en direct sur le téléphone
 * (l'ancien apprentissage en ligne relevait ses seuils en ne voyant que les vagues déjà gardées, et faisait reculer l'appli).
 */
data class RideConfig(
    val version: String = "R7",
    /** Fenêtre de mesure de la vitesse au déclenchement. */
    val speedWindowUs: Long = 800_000,
    /** Vitesse (longueurs de corps par seconde, repère fixe) à dépasser pour voter « départ ». */
    val startSpeed: Double = 1.5,
    /** Part horizontale du déplacement pour voter « départ » (un surfeur assis monte et descend avec la houle). */
    val minHorizontalShare: Double = 0.6,
    /** Rapport hauteur/largeur minimal pour voter « départ » (un surfeur allongé qui rame est plus large que haut). */
    val minStandingAspect: Double = 0.9,
    /** Vote : il faut [votesNeeded] images favorables parmi celles des [voteWindowUs] dernières, étalées sur au moins [voteSpanUs]. */
    // R3 (12/11) : 2 votes au lieu de 3, étalés sur 0,3 s au lieu de 0,5. Rejeu de la session du 12/11 : 11 vraies vagues
    // déclenchées au lieu de 4, pour environ 5 fausses alertes gardées (surfeurs qui rament ou marchent près du bord).
    val votesNeeded: Int = 2,
    val voteWindowUs: Long = 2_000_000,
    val voteSpanUs: Long = 300_000,
    /** Vitesse sous laquelle le surfeur est considéré arrêté, et durée pendant laquelle il doit le rester. */
    val stopSpeed: Double = 0.7,
    val endGraceUs: Long = 1_500_000,
    /** Disparition tolérée (écume, chute, détection manquée) avant de clore la course. */
    val lostGraceUs: Long = 3_000_000,
    /** R4 : une course sans vitesse de départ depuis ce délai cède la place à un autre départ qui a réuni ses votes. */
    val yieldAfterUs: Long = 1_500_000,
    /** Durée minimale de vague toujours nulle : une vague courte ou terminée par une chute reste une vague. */
    val minRideUs: Long = 0,
    /** Garde un critère de déplacement, sans exclure une vague à cause de sa durée. */
    val minPathBodies: Double = 2.0,
    /** Une piste perdue près du bord peut être gardée après un trajet plus court. */
    val minRideLeavingUs: Long = 0,
    val minPathBodiesLeaving: Double = 1.5,
    val leavingEdgeMargin: Double = 0.25,
    /**
     * R5 (07/12) : il faut voir le surfeur **debout**. Sur la session du 07/12, sur 70 vignettes de « vagues », une douzaine
     * montraient quelqu'un debout ; le reste, des surfeurs assis au pic que la houle fait monter et descendre (et trois fois une
     * bouée). Un surfeur debout est environ deux fois plus haut à l'image qu'un surfeur assis (0,35 à 0,55° contre 0,15 à 0,20°
     * au ×5 ce jour-là). La référence « assis » est la hauteur médiane de toutes les personnes vues récemment (au pic, presque
     * tout le monde attend assis). Est « debout » une silhouette au moins [uprightFactor] fois plus haute que cette référence.
     */
    val uprightFactor: Double = 1.8,
    /**
     * R6 (07/12, vérifié sur 28 extraits vidéo) : il faut au moins [minUprightPoints] images « debout » pour garder la vague.
     * Une seule image haute est souvent un accident (deux personnes fusionnées, écume) : 8 fausses vagues en moins, aucun vrai
     * surf perdu. Le déclenchement, lui, reste à une image (le clip remonte de 5 s, on ne veut pas rater le take-off).
     */
    val minUprightPoints: Int = 3,
    /**
     * R7 (07/12, tri complet des 40 min par l'utilisateur : 16 vraies vagues, 63 fausses) : au moins une image où le surfeur
     * est [minMaxHeightRatio] fois plus haut qu'assis. Les vraies vagues montent à ×2,5–4,7 ; les fausses restantes (assis qui
     * se redressent, deux têtes fusionnées) plafonnent vers ×1,9–2,3. Rejoué : 7 fausses → 3, aucune vraie perdue, ni le 07/12
     * ni le 12/11 (vague la plus juste à ×2,48 les deux jours, d'où la marge).
     */
    val minMaxHeightRatio: Double = 2.3,
    /** Course close (rejet) si personne n'a été vu debout dans ce délai après le départ : la caméra arrête de la suivre. */
    val uprightWithinUs: Long = 3_000_000,
    /** Le départ réel peut précéder le déclenchement : on regarde aussi un peu avant. */
    val uprightLookBackUs: Long = 1_000_000,
    /** Nombre de hauteurs mesurées avant de se fier à la référence (sinon pas de contrôle « debout »). */
    val minHeightSamples: Int = 30,
    /**
     * Référence « assis » prise sur les [heightWindowUs] dernières secondes, au [heightPercentile] : des promeneurs près du
     * bord, vus en installant le trépied, la faussaient au début de la session du 07/12.
     */
    val heightWindowUs: Long = 90_000_000,
    val heightPercentile: Double = 0.4,
)

/** Ce qui caractérise une course, pour décider et pour le rapport. */
data class RideFeatures(
    val durationUs: Long,
    /** Longueur du trajet, en longueurs de corps. */
    val pathBodies: Double,
    /** Déplacement net début → fin, en longueurs de corps. */
    val netBodies: Double,
    /** Part des images où la silhouette est « debout ». */
    val standingShare: Double,
    /** Vitesse médiane (longueurs de corps/s) pendant la course. */
    val medianSpeed: Double,
    /** Taille angulaire médiane du surfeur (degrés). */
    val bodyDeg: Double,
    val points: Int,
    val endedByLoss: Boolean,
    /** Distance au bord de l'image au dernier point vu (0 = au bord, 1 = au centre). */
    val lastEdgeMargin: Double,
    /** Images où la silhouette est nettement plus haute qu'un surfeur assis (-1 = référence pas encore connue). */
    val uprightPoints: Int = -1,
    /** Plus grande hauteur vue, rapportée à la hauteur d'un surfeur assis (0 = inconnue). */
    val maxHeightRatio: Double = 0.0,
)

sealed interface RideEvent {
    val trackId: Int

    /** Départ détecté : le clip doit commencer à [takeoffUs] moins la marge avant. */
    data class Started(override val trackId: Int, val takeoffUs: Long, val triggerSpeed: Double, val triggerAspect: Double) : RideEvent

    /** Course terminée : [kept] dit si c'était une vague surfée ; [reason] explique le rejet. */
    data class Ended(
        override val trackId: Int,
        val takeoffUs: Long,
        val endUs: Long,
        val features: RideFeatures,
        val kept: Boolean,
        val reason: String,
    ) : RideEvent
}

/**
 * Détecte les vagues surfées à partir des pistes en repère fixe. Une seule course suivie à la fois (celle qu'on filme).
 *
 * Deux temps :
 * 1. **Déclenchement** rapide, pour que le clip remonte avant le take-off : un vote sur les dernières images (vitesse, part
 *    horizontale, posture). Une image ratée ou un virage n'efface pas les votes déjà acquis.
 * 2. **Décision** à la fin de la course, sur la course entière : durée et longueur du trajet. Un surfeur qui rame vite deux
 *    secondes ne parcourt pas le trajet d'une vague.
 */
class RideDetector(val config: RideConfig = RideConfig()) {

    private data class Vote(val timeUs: Long, val ok: Boolean, val moving: Boolean = ok)

    private val votes = HashMap<Int, ArrayDeque<Vote>>()

    var ridingTrackId: Int? = null
        private set
    private var takeoffUs = 0L
    private var lastMovingUs = 0L
    private var lastSeenUs = 0L
    private var lastFastUs = 0L

    /** Hauteurs (degrés) des personnes vues récemment, hors course suivie : référence « surfeur assis ». */
    private val heights = ArrayDeque<Pair<Long, Double>>()
    private var seatedHeightDeg = 0.0
    private var heightsSinceSort = 0

    /** Hauteur d'un surfeur assis (degrés), 0 tant qu'elle n'est pas connue. */
    val seatedHeight: Double get() = if (heights.size >= config.minHeightSamples) seatedHeightDeg else 0.0

    val isRiding: Boolean get() = ridingTrackId != null

    /**
     * Piste qui commence peut-être une vague (au moins un vote favorable récent), sans confirmation encore : le pilote peut
     * déjà tourner la caméra vers elle pour ne pas la laisser sortir du champ pendant la confirmation.
     */
    var candidateTrackId: Int? = null
        private set

    /** Dernières mesures par piste (pour le rapport et le diagnostic) : vitesse, part horizontale, posture, votes. */
    val lastMeasures = HashMap<Int, String>()

    /**
     * À appeler à chaque image analysée avec les pistes candidates (toutes, ou seulement celle de l'utilisateur en mode « moi »).
     */
    fun onFrame(tracks: List<Track>, timeUs: Long): RideEvent? {
        learnHeights(tracks, timeUs)
        val riding = ridingTrackId ?: return lookForStart(tracks, timeUs)
        follow(riding, tracks, timeUs)?.let { return it }
        // Pendant une course, les autres pistes continuent de voter : une fausse course (surfeur qui rame, marche) ne doit pas
        // masquer un vrai départ à côté. Si une autre piste réunit ses votes alors que la course suivie n'apporte plus de preuve
        // de surf (plus de vitesse de départ depuis [yieldAfterUs]), la course suivie est close et l'autre départ prend la main
        // à l'image suivante (ses votes sont gardés).
        val rival = vote(tracks.filter { it.id != riding }, timeUs)
        if (rival != null && timeUs - lastFastUs >= config.yieldAfterUs) {
            val track = tracks.firstOrNull { it.id == riding }
            return close(riding, track, if (track != null && track.isVisibleAt(timeUs)) lastMovingUs else lastSeenUs, endedByLoss = false)
        }
        return null
    }

    private fun learnHeights(tracks: List<Track>, now: Long) {
        for (t in tracks) {
            if (t.id == ridingTrackId || !t.isVisibleAt(now)) continue
            heights.addLast(now to t.points.last().heightDeg)
            heightsSinceSort++
        }
        while (heights.isNotEmpty() && now - heights.first().first > config.heightWindowUs) {
            heights.removeFirst()
            heightsSinceSort++
        }
        if (heightsSinceSort >= 5 && heights.isNotEmpty()) {
            val sorted = heights.map { it.second }.sorted()
            seatedHeightDeg = sorted[(sorted.size * config.heightPercentile).toInt().coerceIn(0, sorted.size - 1)]
            heightsSinceSort = 0
        }
    }

    /**
     * Hauteur « assis » pour une piste : la référence de la session, ou la taille de la piste elle-même avant son départ si
     * elle est plus petite (au pic, le surfeur qui part était assis juste avant).
     */
    private fun seatedFor(track: Track?): Double = seatedBefore(track, takeoffUs - config.uprightLookBackUs)

    private fun seatedBefore(track: Track?, beforeUs: Long): Double {
        val ref = seatedHeight
        if (ref <= 0.0) return 0.0
        val before = track?.points?.filter { it.timeUs < beforeUs }?.map { it.heightDeg }?.sorted()
        return if (before != null && before.size >= 3) minOf(ref, before[before.size / 2]) else ref
    }

    private fun uprightCount(pts: List<TrackPoint>, seated: Double): Int {
        if (seated <= 0.0) return -1
        return pts.count { it.heightDeg >= config.uprightFactor * seated }
    }

    /** Abandonne la course en cours sans décision (changement de mode, arrêt). */
    fun reset() {
        votes.clear()
        ridingTrackId = null
    }

    /** Fait voter les pistes ; rend celle qui a réuni ses votes le plus tôt (et l'heure de son premier vote favorable). */
    private fun vote(tracks: List<Track>, now: Long): Pair<Track, Long>? {
        // Les votes ne s'effacent qu'avec le temps : une image sans détection (écume, détection ratée) ne fait rien perdre.
        votes.values.removeAll { q -> q.isEmpty() || now - q.last().timeUs > config.voteWindowUs }
        var best: Pair<Track, Long>? = null
        for (t in tracks) {
            if (!t.isVisibleAt(now)) continue
            val m = measure(windowOf(t, now)) ?: continue
            // R5 : il faut aussi qu'il soit debout (plus haut qu'un surfeur assis) sur la fenêtre de mesure. Le clip remonte de 5 s :
            // attendre qu'il se lève ne fait pas perdre le take-off.
            val upright = uprightCount(windowOf(t, now), seatedBefore(t, now - config.uprightLookBackUs)) != 0
            val moving = m.speed >= config.startSpeed && m.horizontalShare >= config.minHorizontalShare && m.aspect >= config.minStandingAspect
            val ok = moving && upright
            val q = votes.getOrPut(t.id) { ArrayDeque() }
            q.addLast(Vote(now, ok, moving))
            while (q.isNotEmpty() && now - q.first().timeUs > config.voteWindowUs) q.removeFirst()
            lastMeasures[t.id] = "v %.1f h %.0f%% a %.2f votes %d/%d".format(m.speed, 100 * m.horizontalShare, m.aspect, q.count { it.ok }, q.size)
            val yes = q.filter { it.ok }
            if (yes.size >= config.votesNeeded && yes.last().timeUs - yes.first().timeUs >= config.voteSpanUs) {
                val firstYes = yes.first().timeUs
                if (best == null || firstYes < best.second) best = t to firstYes
            }
        }
        // Départ possible (la caméra seule s'en sert, et seulement près du bord) : il suffit qu'il file, même pas encore vu
        // debout. Un surfeur lointain paraît petit au début : attendre qu'il soit « debout » laissait la caméra immobile
        // pendant qu'il sortait du champ (12:39 le 07/12, Étienne parti au bord, vu debout 6 s plus tard seulement).
        candidateTrackId = votes.entries.filter { (id, q) -> q.any { it.moving } && tracks.any { it.id == id } }
            .maxByOrNull { (_, q) -> q.count { it.moving } * 10_000_000L + q.last { it.moving }.timeUs / 1_000_000 }?.key
        return best
    }

    private fun lookForStart(tracks: List<Track>, now: Long): RideEvent? {
        val (track, firstYes) = vote(tracks, now) ?: return null
        candidateTrackId = null
        val m = measure(windowOf(track, now))!!
        ridingTrackId = track.id
        // La vitesse est mesurée sur une fenêtre : le vrai départ est environ une demi-fenêtre avant le premier vote favorable.
        takeoffUs = firstYes - config.speedWindowUs / 2
        lastMovingUs = now
        lastSeenUs = now
        lastFastUs = now
        votes.remove(track.id)
        return RideEvent.Started(track.id, takeoffUs, m.speed, m.aspect)
    }

    private fun follow(id: Int, tracks: List<Track>, now: Long): RideEvent? {
        val track = tracks.firstOrNull { it.id == id }
        if (track != null && track.isVisibleAt(now)) {
            lastSeenUs = now
            val speed = measure(windowOf(track, now))?.speed ?: track.speedBodyPerSec
            if (speed >= config.stopSpeed) lastMovingUs = now
            if (speed >= config.startSpeed) lastFastUs = now
        }
        // R5 : personne vu debout depuis le départ ? Ce n'est pas une vague (surfeur assis qui monte avec la houle) : on clôt
        // tout de suite, pour que la caméra arrête de le suivre.
        if (track != null && now - takeoffUs >= config.uprightWithinUs &&
            uprightCount(track.pointsSince(takeoffUs - config.uprightLookBackUs), seatedFor(track)) == 0
        ) {
            return close(id, track, now, endedByLoss = false)
        }
        val stopped = track != null && track.isVisibleAt(now) && now - lastMovingUs >= config.endGraceUs
        // Une image où la piste manque n'est pas une perte : seule une absence plus longue que lostGraceUs clôt la course.
        val lost = now - lastSeenUs >= config.lostGraceUs
        if (!stopped && !lost) return null
        return close(id, track, if (stopped) lastMovingUs else lastSeenUs, endedByLoss = lost && !stopped)
    }

    private fun close(id: Int, track: Track?, end: Long, endedByLoss: Boolean): RideEvent.Ended {
        ridingTrackId = null
        val pts = track?.points?.filter { it.timeUs in takeoffUs..end } ?: emptyList()
        val seen = track?.points?.filter { it.timeUs in (takeoffUs - config.uprightLookBackUs)..end } ?: emptyList()
        val ref = seatedFor(track)
        val f = features(pts, takeoffUs, end, endedByLoss = endedByLoss).copy(
            uprightPoints = uprightCount(seen, ref),
            maxHeightRatio = if (ref > 0 && seen.isNotEmpty()) seen.maxOf { it.heightDeg } / ref else 0.0,
        )
        val (kept, reason) = decide(f)
        return RideEvent.Ended(id, takeoffUs, end, f, kept, reason)
    }

    private fun decide(f: RideFeatures): Pair<Boolean, String> {
        val leaving = f.endedByLoss && f.lastEdgeMargin <= config.leavingEdgeMargin
        val minDur = if (leaving) config.minRideLeavingUs else config.minRideUs
        val minPath = if (leaving) config.minPathBodiesLeaving else config.minPathBodies
        return when {
            f.durationUs < minDur -> false to "trop courte (%.1f s < %.1f s)".format(f.durationUs / 1e6, minDur / 1e6)
            f.pathBodies < minPath -> false to "trajet trop court (%.1f corps < %.1f)".format(f.pathBodies, minPath)
            f.uprightPoints in 1 until config.minUprightPoints ->
                false to "vu debout sur %d image(s) seulement, il en faut %d".format(f.uprightPoints, config.minUprightPoints)
            f.uprightPoints > 0 && f.maxHeightRatio > 0 && f.maxHeightRatio < config.minMaxHeightRatio ->
                false to "pas assez grand debout (taille max ×%.1f d'un surfeur assis, il faut ×%.1f)".format(f.maxHeightRatio, config.minMaxHeightRatio)
            f.uprightPoints == 0 -> false to "jamais vu debout (taille max ×%.1f d'un surfeur assis, il faut ×%.1f)".format(f.maxHeightRatio, config.uprightFactor)
            else -> true to "vague (%.1f s, %.1f corps, taille max ×%.1f)".format(f.durationUs / 1e6, f.pathBodies, f.maxHeightRatio)
        }
    }

    /**
     * Points sur lesquels mesurer la vitesse : la fenêtre normale, élargie jusqu'au double si une détection manquée n'y laisse
     * qu'un seul point (à 2 images/s, une seule image ratée suffirait sinon à empêcher toute mesure).
     */
    private fun windowOf(t: Track, now: Long): List<TrackPoint> {
        val w = t.pointsSince(now - config.speedWindowUs)
        return if (w.size >= 2) w else t.pointsSince(now - 2 * config.speedWindowUs)
    }

    private data class Measure(val speed: Double, val horizontalShare: Double, val aspect: Double)

    /** Vitesse nette, part horizontale et posture sur une fenêtre de points ; null si trop court. */
    private fun measure(window: List<TrackPoint>): Measure? {
        if (window.size < 2) return null
        val a = window.first()
        val b = window.last()
        val dt = (b.timeUs - a.timeUs) / 1e6
        if (dt < config.speedWindowUs / 1e6 * 0.4 || dt > config.speedWindowUs / 1e6 * 2.2) return null
        val body = window.map { it.bodyDeg }.sorted()[window.size / 2].coerceAtLeast(1e-4)
        val dAz = b.azimuthDeg - a.azimuthDeg
        val dEl = b.elevationDeg - a.elevationDeg
        val d = hypot(dAz, dEl)
        val aspect = window.map { it.aspect }.average()
        return Measure(d / body / dt, if (d < 1e-9) 0.0 else abs(dAz) / d, aspect)
    }

    companion object {
        fun features(pts: List<TrackPoint>, startUs: Long, endUs: Long, endedByLoss: Boolean, standingAspect: Double = 0.9): RideFeatures {
            if (pts.isEmpty()) return RideFeatures(endUs - startUs, 0.0, 0.0, 0.0, 0.0, 0.0, 0, endedByLoss, 1.0)
            val body = pts.map { it.bodyDeg }.sorted()[pts.size / 2].coerceAtLeast(1e-4)
            var path = 0.0
            val speeds = ArrayList<Double>()
            for (i in 1 until pts.size) {
                val d = hypot(pts[i].azimuthDeg - pts[i - 1].azimuthDeg, pts[i].elevationDeg - pts[i - 1].elevationDeg)
                path += d
                val dt = (pts[i].timeUs - pts[i - 1].timeUs) / 1e6
                if (dt > 0) speeds += d / body / dt
            }
            val net = hypot(pts.last().azimuthDeg - pts.first().azimuthDeg, pts.last().elevationDeg - pts.first().elevationDeg)
            val standing = pts.count { it.aspect >= standingAspect }.toDouble() / pts.size
            val median = if (speeds.isEmpty()) 0.0 else speeds.sorted()[speeds.size / 2]
            return RideFeatures(
                durationUs = endUs - startUs,
                pathBodies = path / body,
                netBodies = net / body,
                standingShare = standing,
                medianSpeed = median,
                bodyDeg = body,
                points = pts.size,
                endedByLoss = endedByLoss,
                lastEdgeMargin = pts.last().edgeMargin,
            )
        }
    }
}
