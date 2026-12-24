package com.surfcam.core.director

import com.surfcam.core.heading.GimbalOrder
import com.surfcam.core.model.Frame
import com.surfcam.core.model.WorldProjection
import com.surfcam.core.tracking.Track
import kotlin.math.abs

/** Qui filmer. */
enum class Subject {
    /** L'utilisateur, reconnu par son manchon de couleur : l'appli le cherche, le suit en permanence, filme ses vagues. */
    ME,

    /** N'importe quel surfeur qui part sur une vague : l'appli attend au pic et suit celui qui surfe. */
    EVERYONE,
}

enum class DirectorState(val label: String) {
    WAIT_AT_PEAK("Attente au pic"),
    SEARCH("Recherche large"),
    ACQUIRE("Accrochage"),
    FOLLOW("Suivi"),
    LOST("Cible perdue"),
}

data class DirectorConfig(
    /** Zoom de suivi et de tournage (téléobjectif). */
    val followZoom: Double = 5.0,
    /**
     * Zoom de surveillance (mode tout le monde) et de recherche (mode moi). Égal au zoom de suivi par défaut : l'appli ne quitte
     * alors jamais le téléobjectif. Plus petit (choisi par l'utilisateur à l'aperçu, ×3,5 par exemple), l'appli surveille tout
     * le pic en plus large et resserre sur le téléobjectif ×5 dès qu'un surfeur part (« zoom dynamique »).
     */
    val searchZoom: Double = 5.0,
    /** Zoom dynamique : après le dernier départ possible ou la fin d'une vague, on garde le ×5 encore ce délai avant de rélargir. */
    val zoomOutAfterUs: Long = 2_500_000,
    /** Mode moi : sans voir l'utilisateur depuis ce délai, on part le chercher (si aucun clip ne tourne). */
    val searchAfterUs: Long = 8_000_000,
    /** Mode moi, au démarrage : délai avant la première recherche si l'utilisateur n'est pas dans le champ. */
    val initialSearchAfterUs: Long = 4_000_000,
    /** Une cible perdue est encore visée là où elle devait aller pendant ce délai. */
    val coastUs: Long = 1_500_000,
    /**
     * Mode tout le monde : après une vague, délai avant de revenir au pic. 4 s jusqu'au 07/12 : la caméra restait là où la vague
     * s'était finie et ratait le départ suivant (12:39, Étienne puis Dorian partis pendant qu'elle regardait ailleurs ; Othman,
     * parti alors qu'elle était revenue, bien cadré). Le clip garde de toute façon sa fin.
     */
    val returnToPeakAfterUs: Long = 1_000_000,
    /** Recherche : temps passé sur chaque direction (il faut plusieurs images pour voir le manchon). */
    val searchDwellUs: Long = 2_500_000,
    /** Recherche : écart entre deux directions, en fraction du champ de recherche. */
    val searchStepFraction: Double = 0.7,
    /** Recherche : nombre de directions de part et d'autre du pic. */
    val searchSidePositions: Int = 2,
    /** Accrochage : la cible doit être confirmée (manchon vu au zoom de suivi) dans ce délai. */
    val confirmTimeoutUs: Long = 8_000_000,
    /** Accrochage : une cible qui n'est plus vue depuis ce délai est abandonnée. */
    val acquireLostUs: Long = 3_000_000,
    /** Une direction où l'accrochage a échoué est ignorée pendant ce délai (fausse tache de couleur). */
    val ignoreUs: Long = 60_000_000,
    val ignoreRadiusDeg: Double = 3.0,
    /** Taille minimale (pixels) d'une tache de couleur pour lancer un accrochage. */
    val minBlobPixels: Int = 6,
    /** Accrochage : part du demi-champ dans laquelle la cible doit être centrée avant de zoomer. */
    val centeredFraction: Double = 0.3,
    /**
     * 07/12 : la caméra bougeait sans arrêt pendant l'attente, pour de simples « départs possibles » (surfeurs assis que la
     * houle fait bouger). Elle ne tourne plus vers un candidat que s'il approche du bord : au-delà de cette part du demi-champ.
     */
    val candidateEdgeFraction: Double = 0.6,
    /**
     * 07/12 : dans le tube, le surfeur disparaît ; la caméra continuait sur sa lancée puis revenait. Pendant une vague, une
     * cible invisible depuis ce délai n'est plus extrapolée : la caméra reste où elle l'a vue pour la dernière fois.
     */
    val rideHoldAfterUs: Long = 400_000,
    /**
     * Recentrage sur le groupe (mode tout le monde, attente au pic) : quand personne n'est au centre de l'image depuis
     * [recenterAfterUs] alors que des surfeurs sont visibles sur les côtés, le gimbal vise le milieu de ce groupe au lieu du
     * pic, à au plus [recenterMaxDeg] du pic. Sessions du 14/12/2026 : ~40 % du temps sans personne au centre, des surfeurs
     * toujours visibles sur les côtés.
     */
    val recenterOnGroup: Boolean = true,
    /** 20 s jusqu'au 16/12/2026 ; 10 s avec la mémoire du line-up (le groupe caché par une vague ne remet plus le compte à zéro). */
    val recenterAfterUs: Long = 10_000_000,
    /** « Centre » de l'image : la bande du milieu, cette fraction de la largeur (0,3 = de 35 % à 65 %). */
    val recenterCentreFraction: Double = 0.3,
    val recenterMaxDeg: Double = 25.0,
    /**
     * Mémoire du line-up (16/12/2026) : un surfeur qui attend disparaît souvent derrière une vague qui passe. Avant, une seule
     * image sans personne remettait à zéro le compte des [recenterAfterUs] : le 15/12, les surfeurs n'étaient visibles d'affilée
     * que 6 s en médiane, et le gimbal ne s'est replacé que 6 fois en 74 min. Désormais chaque surfeur vu reste compté à sa
     * dernière place pendant ce délai, même caché. 0 = ancien comportement (visibles à l'image en cours seulement).
     */
    val lineupMemoryUs: Long = 15_000_000,
    /** Carte du line-up : où les surfeurs ont attendu pendant ce délai (5 min). Sert de place d'attente et de premier arrêt de recherche. */
    val lineupMapUs: Long = 300_000_000,
    /** Points de carte nécessaires avant de s'en servir (sinon : le pic). */
    val lineupMinPoints: Int = 8,
    /** Attente et retour après une vague à la place du line-up (carte) plutôt qu'au pic des départs. */
    val lineupReturn: Boolean = true,
    /** Personne en vue depuis [sweepAfterUs] : retour d'abord là où les surfeurs attendaient (carte du line-up). */
    val smartSearch: Boolean = true,
    /** Après une recherche sans résultat, repos à la place d'attente avant la suivante. */
    val searchRestUs: Long = 60_000_000,
    /**
     * Balayage au ×5 (avec le recentrage) : personne de visible depuis [sweepAfterUs] → le gimbal fait le tour de la zone
     * autour du pic, par pas de [searchStepFraction] du champ, [searchDwellUs] à chaque arrêt, jusqu'à [recenterMaxDeg] de
     * chaque côté. Au premier surfeur vu, il s'arrête et se recentre sur lui ; sinon il revient au pic.
     */
    val sweepAfterUs: Long = 20_000_000,
    /** Balayage activé. Coupé par défaut depuis la session du 15/12/2026 : il a balayé ~15 min sans rien trouver au lieu de filmer le pic. */
    val sweep: Boolean = false,
    /** Essai Codex en mode tout le monde. Désactivé par défaut pour les rejeux de référence. */
    val sidePlacement: Boolean = false,
    val autoPeak: Boolean = false,
    /** « Pic auto » : personne en vue depuis [autoSearchAfterUs] → un tour court des places voisines ([PeakSearch]), puis repos [searchRestUs]. */
    val autoSearch: Boolean = true,
    val autoSearchAfterUs: Long = 30_000_000,
    val autoSearchDwellUs: Long = 4_000_000,
    val autoSearchStep: Double = 0.5,
)

/** Ce que le pilote demande à l'appli pour cette image. */
data class Command(
    val state: DirectorState,
    /** Ordre à envoyer au gimbal maintenant, s'il y en a un. */
    val gimbalOrder: GimbalOrder?,
    /** Zoom voulu. L'appli ne le change que s'il diffère du zoom actuel. */
    val zoom: Double,
    /** Piste suivie, s'il y en a une. */
    val targetTrackId: Int?,
    /** Cap visé (degrés), pour l'affichage et le rapport. */
    val aimDeg: Double,
    val note: String,
)

/**
 * Le pilote : décide à chaque image où pointer le gimbal et à quel zoom filmer.
 *
 * Mode moi : attente → recherche large (dézoom, balayage autour du pic, repérage du manchon) → accrochage (pivot, zoom, le
 * manchon doit être confirmé au téléobjectif) → suivi permanent (assis, à la rame, en vague) → perdu (on vise où il devait aller,
 * puis on recherche).
 *
 * Mode tout le monde : attente au pic → suivi du surfeur qui part → retour au pic.
 *
 * Règle d'or : **jamais de changement de zoom pendant qu'un clip est en cours** (vague, ou marge avant/après), ni pendant
 * qu'un départ est possible (ces secondes se retrouvent dans la marge avant du clip) : le changement d'objectif coupe l'image
 * et se verrait dans le clip.
 */
class Director(
    val subject: Subject,
    initialPeakDeg: Double,
    val config: DirectorConfig = DirectorConfig(),
) {
    val peak = PeakEstimator(initialPeakDeg)
    private val gimbal = GimbalPlanner()

    var state: DirectorState = DirectorState.WAIT_AT_PEAK
        private set
    private var stateSinceUs = Long.MIN_VALUE
    private var targetId: Int? = null
    private var targetLastSeenUs = 0L
    private var userLastSeenUs = Long.MIN_VALUE
    private var lastRideEndUs = Long.MIN_VALUE
    private var zoom = if (subject == Subject.EVERYONE) config.searchZoom else config.followZoom
    private var startUs = Long.MIN_VALUE

    /** Zoom dynamique (surveillance plus large que le suivi) : on resserre au départ d'un surfeur, on rélargit au pic. */
    val dynamicZoom: Boolean get() = config.searchZoom < config.followZoom - 0.05
    private var zoomInUntilUs = Long.MIN_VALUE
    /** Recentrage sur le groupe : depuis quand le centre est vide (µs), et la direction visée à la place du pic. */
    private var centreEmptySinceUs = Long.MIN_VALUE
    private var groupDeg: Double? = null
    private val side = SidePlacement()
    private val waitingGroup = WaitingGroup()
    private val peakSearch = PeakSearch(config.autoSearchAfterUs, config.searchRestUs, config.autoSearchDwellUs, config.autoSearchStep)
    private var userZoneCentre: Double? = null
    private var sideMoves = 0
    /** Dernière place vue (azimut) et instant, par piste : la mémoire du line-up. */
    private val lineup = HashMap<Int, Pair<Double, Long>>()
    /** Carte du line-up (azimut, instant) sur [DirectorConfig.lineupMapUs], et place d'attente qui en découle. */
    private val lineupMap = ArrayDeque<Pair<Double, Long>>()
    private val mapLastByTrack = HashMap<Int, Long>()
    private var homeDeg = 0.0
    private var homeAtUs = Long.MIN_VALUE
    /** Note du caméraman. */
    private var waitUs = 0L
    private var framedUs = 0L
    private var lastWaitUs = Long.MIN_VALUE
    private var repositions = 0
    private var searches = 0
    private var searchesFound = 0
    private val searchStops = ArrayList<Double>()
    private var searchFromHome = false
    /** Balayage : depuis quand personne n'est visible, arrêt en cours (-1 : pas de balayage) et depuis quand on y est. */
    private var nobodySinceUs = Long.MIN_VALUE
    private var sweepIndex = -1
    private var sweepPosSinceUs = 0L

    // Recherche
    private var searchIndex = 0
    private var searchPositionSinceUs = 0L

    // Accrochage
    private var acquireDeg = 0.0
    private var acquireTrackId: Int? = null
    private var acquireLastSeenUs = 0L
    private val ignored = ArrayList<Pair<Double, Long>>()

    /**
     * @param frame l'image analysée (cap, géométrie, détections, taches de couleur)
     * @param tracks pistes à jour (repère fixe)
     * @param currentHeadingDeg cap réel maintenant (gyroscope), pour calculer les ordres
     * @param ridingTrackId piste en train de surfer (détecteur de vagues), null sinon
     * @param clipActive un clip est en cours (vague ou marges) : zoom verrouillé
     */
    /**
     * Demi-largeur de la zone du pic tracée par l'utilisateur (degrés), ou null s'il n'a rien tracé. La recherche balaie cette
     * zone et pas au-delà. Le centre de la zone est le pic, qui se recale sur les départs observés (marée) ; la largeur reste.
     */
    @Volatile
    var peakHalfWidthDeg: Double? = null
        private set

    /** L'utilisateur a tracé la zone du pic à l'écran : de [leftDeg] à [rightDeg], en cap absolu. */
    fun setPeakZone(leftDeg: Double, rightDeg: Double, timeUs: Long) {
        val lo = minOf(leftDeg, rightDeg)
        val hi = maxOf(leftDeg, rightDeg)
        peak.setByUser((lo + hi) / 2.0, timeUs)
        userZoneCentre = peak.peakDeg
        waitingGroup.reset()
        peakHalfWidthDeg = (hi - lo) / 2.0
    }

    /**
     * Champ horizontal de ce qui est filmé (degrés), quand il diffère de celui de l'image analysée : en double caméra, le plan
     * large (objectif principal) analyse et le téléobjectif ×5 filme. Cadrer, c'est placer le surfeur dans le champ du ×5.
     * Null : on filme ce qu'on analyse (au zoom demandé).
     */
    @Volatile
    var filmHfovDeg: Double? = null

    private fun filmHfov(frame: Frame): Double = filmHfovDeg ?: (frame.camera.hfovDeg * frame.zoom / zoom)

    /** Piste candidate à un départ (votes en cours), fournie par le détecteur de vagues. */
    var candidateTrackId: Int? = null

    /**
     * Heure de la décision (l'image a été prise plus tôt : l'analyse prend 300 à 400 ms). La cible est projetée jusqu'à cette heure,
     * et les ordres au gimbal sont datés de cette heure.
     */
    private var decisionUs = 0L

    fun onFrame(frame: Frame, tracks: List<Track>, currentHeadingDeg: Double, ridingTrackId: Int?, clipActive: Boolean, decisionTimeUs: Long = frame.timeUs): Command {
        val now = frame.timeUs
        decisionUs = maxOf(decisionTimeUs, now)
        if (startUs == Long.MIN_VALUE) {
            startUs = now
            stateSinceUs = now
            userLastSeenUs = now
        }
        ignored.removeAll { now - it.second > config.ignoreUs }
        val zoomLocked = clipActive || ridingTrackId != null || candidateTrackId != null
        return when (subject) {
            Subject.EVERYONE -> everyone(frame, tracks, currentHeadingDeg, ridingTrackId, zoomLocked)
            Subject.ME -> me(frame, tracks, currentHeadingDeg, ridingTrackId, zoomLocked)
        }
    }

    /** L'utilisateur désigne la direction actuelle comme pic. */
    fun setPeakHere(headingDeg: Double, timeUs: Long) {
        peak.setByUser(headingDeg, timeUs)
        userZoneCentre = headingDeg
        waitingGroup.reset()
    }

    /** Un départ de vague gardé, pour réestimer le pic. */
    fun onRideKept(takeoffAzimuthDeg: Double, timeUs: Long) {
        peak.addTakeoff(takeoffAzimuthDeg, timeUs)
        lastRideEndUs = timeUs
    }

    // ---------------------------------------------------------------------------------------------------------------------
    // Mode tout le monde
    // ---------------------------------------------------------------------------------------------------------------------

    private fun everyone(frame: Frame, tracks: List<Track>, heading: Double, ridingId: Int?, zoomLocked: Boolean): Command {
        val now = frame.timeUs
        if (zoomLocked || !config.recenterOnGroup) side.reset()
        val auto = config.autoPeak && config.recenterOnGroup
        if (zoomLocked) peakSearch.interrupt()
        if (!auto && config.lineupMemoryUs > 0) {
            for (t in tracks) if (t.isVisibleAt(now)) lineup[t.id] = t.azimuthDeg to now
            lineup.entries.removeIf { now - it.value.second > config.lineupMemoryUs }
        }
        if (dynamicZoom) {
            // Zoom dynamique : un surfeur part (vague ou départ possible) → téléobjectif ×5 ; calme depuis un moment → surveillance.
            val active = ridingId != null || candidateTrackId != null
            if (active) zoomInUntilUs = now + config.zoomOutAfterUs
            zoom = if (active || now < zoomInUntilUs) config.followZoom else config.searchZoom
        }
        if (ridingId != null) {
            centreEmptySinceUs = Long.MIN_VALUE
            nobodySinceUs = Long.MIN_VALUE
            sweepIndex = -1
            // Après la vague : retour à la place du line-up (carte), pas à l'ancien recentrage.
            if (config.lineupReturn) groupDeg = null
            lastWaitUs = Long.MIN_VALUE
            // Une vague part : on suit le surfeur (au ×5 en zoom dynamique, au zoom en cours sinon).
            val t = tracks.firstOrNull { it.id == ridingId }
            if (t != null) {
                targetId = t.id
                if (t.isVisibleAt(now)) targetLastSeenUs = now
                lastRideEndUs = now
                enter(DirectorState.FOLLOW, now)
                if (now - t.lastSeenUs >= config.rideHoldAfterUs) return hold(heading, "vague de #${t.id} : surfeur caché, on attend où il a disparu")
                return aimAtTrack(frame, t, heading, GimbalStyle.RIDE, "vague de #${t.id}")
            }
        }
        // Départ possible, pas encore confirmé : on commence déjà à tourner vers lui, sinon un surfeur qui part près du bord
        // sort du téléobjectif avant la fin de la confirmation.
        candidateTrackId?.let { id -> tracks.firstOrNull { it.id == id && it.isVisibleAt(now) } }?.let { c ->
            // En zoom dynamique on resserre sur lui : il faut le centrer, sinon il sort du champ plus étroit du ×5.
            val hfovAfterZoom = filmHfov(frame)
            if (dynamicZoom || abs(c.azimuthDeg - heading) > config.candidateEdgeFraction * hfovAfterZoom / 2) {
                lastRideEndUs = now
                return aimAtTrack(frame, c, heading, GimbalStyle.RIDE, "départ possible de #${c.id} près du bord")
            }
            return hold(heading, "départ possible de #${c.id}, dans le champ : on ne bouge pas")
        }
        // Après une vague : on reste un moment là où elle s'est finie (le surfeur peut repartir), puis retour au pic.
        if (auto && zoomLocked) {
            lastWaitUs = Long.MIN_VALUE
            return hold(heading, "fin du clip ou départ possible")
        }
        if (state == DirectorState.FOLLOW && now - lastRideEndUs < config.returnToPeakAfterUs) {
            return hold(heading, "fin de vague, on attend avant de revenir au pic")
        }
        targetId = null
        if (!zoomLocked) peak.update(now)
        enter(DirectorState.WAIT_AT_PEAK, now)
        val hfov = filmHfov(frame)
        val seenNow = tracks.filter { it.isVisibleAt(now) }
        // Note du caméraman : part du temps d'attente avec au moins un surfeur dans le cadre.
        if (lastWaitUs != Long.MIN_VALUE) {
            val dt = (now - lastWaitUs).coerceIn(0L, 2_000_000L)
            waitUs += dt
            if (seenNow.isNotEmpty()) framedUs += dt
        }
        lastWaitUs = now
        if (auto) {
            val zone = peakHalfWidthDeg
            val centre = if (zone != null) userZoneCentre ?: peak.peakDeg else peak.peakDeg
            val limit = minOf(zone ?: config.recenterMaxDeg, config.recenterMaxDeg)
            val goal = waitingGroup.target(now, hfov, centre, limit, seenNow.map { it.azimuthDeg })
            if (config.autoSearch) {
                val inZone = seenNow.map { it.azimuthDeg }.filter { abs(it - centre) <= limit }
                peakSearch.target(now, hfov, goal, centre, limit, inZone, waitingGroup.lastKnown(now), waitingGroup.confirmedUs == now)?.let { deg ->
                    return aimAt(now, heading, deg, 0.0, hfov, GimbalStyle.REPOSITION, null, "Pic auto · recherche (%+.0f° du pic)".format(deg - peak.peakDeg))
                }
            }
            val note = if (abs(goal - heading) > 0.05 * hfov) "Pic auto · retour au groupe" else "Pic auto · en attente"
            return aimAt(now, heading, goal, 0.0, hfov, GimbalStyle.REPOSITION, null, note)
        }
        // Carte du line-up : où les surfeurs attendent, sur plusieurs minutes (un point par piste et par seconde au plus).
        if (config.lineupMapUs > 0) {
            for (t in seenNow) {
                val last = mapLastByTrack[t.id]
                if (last == null || now - last >= 1_000_000L) {
                    lineupMap.addLast(t.azimuthDeg to now)
                    mapLastByTrack[t.id] = now
                }
            }
            while (lineupMap.isNotEmpty() && now - lineupMap.first().second > config.lineupMapUs) lineupMap.removeFirst()
            if (mapLastByTrack.size > 500) mapLastByTrack.entries.removeIf { now - it.value > 10_000_000L }
        }
        val home = home(now, hfov)
        if (config.recenterOnGroup && !zoomLocked) {
            // Surfeurs présents : visibles maintenant, ou vus il y a peu et peut-être cachés par une vague (mémoire du line-up).
            val visible = if (config.lineupMemoryUs > 0) lineup.values.map { it.first } else seenNow.map { it.azimuthDeg }
            if (visible.isNotEmpty()) {
                if (sweepIndex >= 0) {
                    // Trouvé pendant la recherche : on se recentre sur ce qu'on voit, et la recherche s'arrête.
                    setGroup(visible.sorted().let { it[it.size / 2] }.coerceIn(peak.peakDeg - config.recenterMaxDeg, peak.peakDeg + config.recenterMaxDeg))
                    sweepIndex = -1
                    searchesFound++
                    centreEmptySinceUs = Long.MIN_VALUE
                }
                nobodySinceUs = Long.MIN_VALUE
            } else if (config.smartSearch || config.sweep) {
                if (nobodySinceUs == Long.MIN_VALUE) nobodySinceUs = now
                if (sweepIndex < 0 && now - nobodySinceUs >= config.sweepAfterUs) {
                    // Arrêts : d'abord là où les surfeurs attendaient ces dernières minutes (carte du line-up), puis, avec le
                    // balayage, 1 à gauche, 1 à droite, 2 à gauche… autour de cette place.
                    val stepDeg = config.searchStepFraction * hfov
                    searchStops.clear()
                    if (config.smartSearch && abs(home - heading) > 0.3 * hfov) searchStops += home
                    if (config.sweep) {
                        val n = (config.recenterMaxDeg / stepDeg).toInt().coerceAtLeast(1)
                        for (k in 1..n) { searchStops += home - k * stepDeg; searchStops += home + k * stepDeg }
                    }
                    if (searchStops.isEmpty()) nobodySinceUs = now + config.searchRestUs // déjà à la bonne place : rien à chercher
                    else { sweepIndex = 0; sweepPosSinceUs = now; searches++; searchFromHome = config.smartSearch && searchStops[0] == home }
                }
                if (sweepIndex >= 0) {
                    val stops = searchStops
                    if (now - sweepPosSinceUs >= config.searchDwellUs) { sweepIndex++; sweepPosSinceUs = now }
                    if (sweepIndex >= stops.size) {
                        // Tour complet sans personne : retour à la place du line-up, nouvel essai seulement après un repos
                        // (le 15/12, le balayage sans fin avait remplacé l'attente au pic pendant ~15 min).
                        sweepIndex = -1; nobodySinceUs = now + config.searchRestUs; groupDeg = null
                    } else {
                        val deg = stops[sweepIndex].coerceIn(peak.peakDeg - config.recenterMaxDeg, peak.peakDeg + config.recenterMaxDeg)
                        val label = if (sweepIndex == 0 && searchFromHome) "personne en vue : retour là où les surfeurs attendaient"
                            else "balayage ×5 : personne en vue, arrêt ${sweepIndex + 1}/${stops.size}"
                        return aimAt(now, heading, deg, 0.0, hfov, GimbalStyle.REPOSITION, null, "$label (%+.0f° du pic)".format(deg - peak.peakDeg))
                    }
                }
            }
            val inCentre = visible.any { abs(it - heading) < config.recenterCentreFraction * hfov / 2 }
            if (config.sidePlacement && sweepIndex < 0) {
                // Les observations récentes protègent aussi un surfeur masqué. Seules les
                // détections de cette image peuvent confirmer le groupe au bord.
                val recent = lineup.values.filter { now - it.second <= 1_500_000L }.map { it.first }
                val target = side.update(now, heading, hfov, seenNow.map { it.azimuthDeg }, recent)
                if (target != null && abs(target - peak.peakDeg) <= config.recenterMaxDeg) {
                    setGroup(target)
                    centreEmptySinceUs = Long.MIN_VALUE
                    sideMoves++
                    return aimAt(now, heading, target, 0.0, hfov, GimbalStyle.REPOSITION, null, "Codex : marge latérale du groupe")
                }
            }
            when {
                inCentre || visible.isEmpty() -> centreEmptySinceUs = Long.MIN_VALUE
                centreEmptySinceUs == Long.MIN_VALUE -> centreEmptySinceUs = now
                now - centreEmptySinceUs >= config.recenterAfterUs -> {
                    // Milieu du groupe visible, borné autour du pic : on vise là tant que le centre n'est pas de nouveau vide.
                    setGroup(visible.sorted().let { it[it.size / 2] }.coerceIn(peak.peakDeg - config.recenterMaxDeg, peak.peakDeg + config.recenterMaxDeg))
                    centreEmptySinceUs = Long.MIN_VALUE
                }
            }
            groupDeg?.let { g ->
                return aimAt(now, heading, g, 0.0, hfov, GimbalStyle.REPOSITION, null, "attente au pic, recentré sur le groupe (%+.0f° du pic)".format(g - peak.peakDeg))
            }
        }
        val label = if (home != peak.peakDeg) "attente à la place du line-up (%+.0f° du pic)".format(home - peak.peakDeg) else "attente au pic"
        return aimAt(now, heading, home, 0.0, filmHfov(frame), GimbalStyle.REPOSITION, null, label)
    }

    private fun setGroup(deg: Double) {
        if (groupDeg == null || abs(deg - groupDeg!!) > 0.5) repositions++
        groupDeg = deg
    }

    /**
     * Place d'attente : là où les surfeurs ont attendu ces dernières minutes (fenêtre de la largeur du cadre qui en contient le
     * plus, les plus récents comptant davantage), bornée autour du pic. Sans carte (pas assez de points) : le pic.
     */
    private fun home(now: Long, hfov: Double): Double {
        if (!config.lineupReturn || lineupMap.size < config.lineupMinPoints) return peak.peakDeg
        if (now - homeAtUs < 2_000_000L && homeAtUs != Long.MIN_VALUE) return homeDeg
        val pts = lineupMap.map { it.first to (1.0 - (now - it.second).toDouble() / config.lineupMapUs).coerceAtLeast(0.05) }.sortedBy { it.first }
        val w = 0.6 * hfov
        var best = 0.0; var bi = 0; var bj = 0; var j = 0; var sum = 0.0
        for (i in pts.indices) {
            while (j < pts.size && pts[j].first - pts[i].first <= w) { sum += pts[j].second; j++ }
            if (sum > best) { best = sum; bi = i; bj = j }
            sum -= pts[i].second
        }
        val inWin = pts.subList(bi, bj)
        val centre = inWin.sumOf { it.first * it.second } / inWin.sumOf { it.second }
        homeDeg = centre.coerceIn(peak.peakDeg - config.recenterMaxDeg, peak.peakDeg + config.recenterMaxDeg)
        homeAtUs = now
        return homeDeg
    }

    /** Note du caméraman, pour le rapport : part du temps d'attente avec un surfeur dans le cadre, replacements, recherches. */
    fun cameramanReport(): String {
        val share = if (waitUs > 0) 100.0 * framedUs / waitUs else 0.0
        return "surfeurs dans le cadre %.0f %% du temps d'attente (%.0f min sur %.0f) · %d replacement(s) sur le groupe · %d recherche(s), %d réussie(s)"
            .format(share, framedUs / 6e7, waitUs / 6e7, repositions + waitingGroup.moves, searches + peakSearch.searches, searchesFound + peakSearch.found)
            .plus(if (config.autoPeak) " · Pic auto" else "")
            .plus(if (config.sidePlacement) " · $sideMoves correction(s) latérale(s) Codex" else "")
    }

    /** Part du temps d'attente avec un surfeur dans le cadre, de 0 à 1 (null tant qu'on n'a pas attendu). */
    val framedShare: Double? get() = if (waitUs > 0) framedUs.toDouble() / waitUs else null

    // ---------------------------------------------------------------------------------------------------------------------
    // Mode moi
    // ---------------------------------------------------------------------------------------------------------------------

    private fun me(frame: Frame, tracks: List<Track>, heading: Double, ridingId: Int?, zoomLocked: Boolean): Command {
        val now = frame.timeUs
        // La piste de l'utilisateur : celle qui porte le manchon (la plus sûre s'il y en a plusieurs).
        val user = tracks.filter { it.isUser }.maxByOrNull { it.markerLogOdds }
        if (user != null && user.isVisibleAt(now)) userLastSeenUs = now

        // Une vague en cours prime sur tout.
        if (ridingId != null) {
            val t = tracks.firstOrNull { it.id == ridingId }
            if (t != null) {
                targetId = t.id
                enter(DirectorState.FOLLOW, now)
                return aimAtTrack(frame, t, heading, GimbalStyle.RIDE, "en vague")
            }
        }

        if (user != null && (state != DirectorState.SEARCH || user.isVisibleAt(now))) {
            targetId = user.id
            targetLastSeenUs = user.lastSeenUs
            val missing = now - user.lastSeenUs
            if (zoom < config.followZoom && !zoomLocked) {
                // Repéré en vue large : on centre puis on zoome.
                enter(DirectorState.ACQUIRE, now)
                return acquireStep(frame, heading, user.azimuthDeg, user.velocityAzDegPerSec, "manchon reconnu, on zoome")
            }
            if (missing <= config.coastUs) {
                enter(DirectorState.FOLLOW, now)
                return aimAtTrack(frame, user, heading, GimbalStyle.FOLLOW, if (missing == 0L) "suivi" else "suivi (prédit)")
            }
            if (missing < config.searchAfterUs || zoomLocked) {
                enter(DirectorState.LOST, now)
                return hold(heading, "perdu depuis %.1f s, on garde le cadre".format(missing / 1e6))
            }
        }

        if (zoomLocked) {
            // Clip en cours ou départ possible, utilisateur hors de vue : ni balayage ni zoom. On tourne vers le départ
            // possible s'il y en a un, sinon on garde le cadre.
            candidateTrackId?.let { id -> tracks.firstOrNull { it.id == id && it.isVisibleAt(now) } }?.let { c ->
                return aimAtTrack(frame, c, heading, GimbalStyle.RIDE, "départ possible de #${c.id}")
            }
            return hold(heading, "clip en cours, on garde le cadre")
        }

        when (state) {
            DirectorState.ACQUIRE -> {
                val cmd = acquire(frame, tracks, heading, zoomLocked)
                if (cmd != null) return cmd
            }
            DirectorState.SEARCH -> {
                if (!zoomLocked) return search(frame, tracks, heading)
            }
            else -> Unit
        }

        val limit = if (userLastSeenUs == startUs) config.initialSearchAfterUs else config.searchAfterUs
        if (!zoomLocked && now - userLastSeenUs >= limit) {
            enter(DirectorState.SEARCH, now)
            searchIndex = 0
            searchPositionSinceUs = now
            return search(frame, tracks, heading)
        }
        enter(DirectorState.WAIT_AT_PEAK, now)
        if (!zoomLocked) zoom = config.followZoom
        return aimAt(now, heading, peak.peakDeg, 0.0, frame.camera.hfovDeg, GimbalStyle.REPOSITION, null, "attente au pic, manchon pas encore vu")
    }

    private fun search(frame: Frame, tracks: List<Track>, heading: Double): Command {
        val now = frame.timeUs
        zoom = config.searchZoom
        // Candidats : une silhouette qui montre le manchon, sinon une tache de couleur assez grosse.
        val marked = tracks.filter { it.isVisibleAt(now) && it.markerLogOdds > 0 && !isIgnored(it.azimuthDeg) }
            .maxByOrNull { it.markerLogOdds }
        if (marked != null) {
            startAcquire(now, marked.azimuthDeg, marked.id)
            return acquireStep(frame, heading, marked.azimuthDeg, marked.velocityAzDegPerSec, "manchon sur #${marked.id}")
        }
        if (frame.zoom <= config.searchZoom * 1.05) {
            val blob = frame.blobs.filter { it.pixels >= config.minBlobPixels }
                .map { WorldProjection.blobAzimuth(frame, it) to it.pixels }
                .filter { !isIgnored(it.first) }
                .maxByOrNull { it.second }
            if (blob != null) {
                startAcquire(now, blob.first, null)
                return acquireStep(frame, heading, blob.first, 0.0, "tache de couleur (${blob.second} px)")
            }
        }
        // Balayage : pic, puis alternativement à gauche et à droite, de plus en plus loin.
        val hfov = frame.camera.hfovDeg.coerceAtLeast(1.0)
        val positions = searchPositions(hfov)
        if (now - searchPositionSinceUs >= config.searchDwellUs) {
            searchIndex = (searchIndex + 1) % positions.size
            searchPositionSinceUs = now
        }
        searchIndex %= positions.size
        val target = peak.peakDeg + positions[searchIndex] * config.searchStepFraction * hfov
        return aimAt(now, heading, target, 0.0, hfov, GimbalStyle.REPOSITION, null, "recherche, direction ${searchIndex + 1}/${positions.size}")
    }

    private fun searchPositions(hfov: Double): List<Int> {
        // Zone tracée par l'utilisateur : juste assez de directions pour la couvrir d'un bord à l'autre, pas plus.
        val sides = peakHalfWidthDeg?.let { half ->
            kotlin.math.ceil(((half - hfov / 2.0) / (config.searchStepFraction * hfov)).coerceAtLeast(0.0)).toInt()
        } ?: config.searchSidePositions
        val list = arrayListOf(0)
        for (k in 1..sides) {
            list += -k
            list += k
        }
        return list
    }

    private fun startAcquire(now: Long, deg: Double, trackId: Int?) {
        enter(DirectorState.ACQUIRE, now)
        acquireDeg = deg
        acquireTrackId = trackId
        acquireLastSeenUs = now
    }

    private fun acquire(frame: Frame, tracks: List<Track>, heading: Double, zoomLocked: Boolean): Command? {
        val now = frame.timeUs
        // On suit la piste candidate si elle existe, sinon la tache de couleur la plus proche de la direction visée.
        val t = acquireTrackId?.let { id -> tracks.firstOrNull { it.id == id } }
            ?: tracks.filter { it.isVisibleAt(now) && abs(it.azimuthDeg - acquireDeg) < config.ignoreRadiusDeg && it.markerLogOdds > 0 }
                .maxByOrNull { it.markerLogOdds }
        if (t != null) {
            acquireTrackId = t.id
            acquireDeg = t.azimuthDeg
            if (t.isVisibleAt(now)) acquireLastSeenUs = now
        } else {
            val blob = frame.blobs.filter { it.pixels >= config.minBlobPixels / 2 }
                .map { WorldProjection.blobAzimuth(frame, it) }
                .minByOrNull { abs(it - acquireDeg) }
            if (blob != null && abs(blob - acquireDeg) < config.ignoreRadiusDeg * 2) {
                acquireDeg = blob
                acquireLastSeenUs = now
            }
        }
        val failed = now - acquireLastSeenUs > config.acquireLostUs || now - stateSinceUs > config.confirmTimeoutUs
        if (failed) {
            ignored += acquireDeg to now
            enter(DirectorState.SEARCH, now)
            searchPositionSinceUs = now
            return if (zoomLocked) hold(heading, "accrochage abandonné") else search(frame, tracks, heading)
        }
        return acquireStep(frame, heading, acquireDeg, t?.velocityAzDegPerSec ?: 0.0, "accrochage", zoomLocked)
    }

    /** Centre la cible ; une fois centrée, resserre le zoom d'un cran. */
    private fun acquireStep(frame: Frame, heading: Double, deg: Double, rate: Double, note: String, zoomLocked: Boolean = false): Command {
        val now = frame.timeUs
        val hfov = frame.camera.hfovDeg
        val error = deg - heading
        if (!zoomLocked && abs(error) <= config.centeredFraction * hfov / 2.0 && abs(frame.zoom - zoom) < 0.05 && zoom < config.followZoom) {
            zoom = when {
                zoom < config.searchZoom -> config.searchZoom
                else -> config.followZoom
            }
        }
        return aimAt(now, heading, deg, rate, hfov, GimbalStyle.REPOSITION, acquireTrackId, note)
    }

    private fun isIgnored(deg: Double) = ignored.any { abs(it.first - deg) < config.ignoreRadiusDeg }

    // ---------------------------------------------------------------------------------------------------------------------

    private fun aimAtTrack(frame: Frame, t: Track, heading: Double, style: GimbalStyle, note: String): Command {
        // Projection jusqu'à l'heure de la décision, et pas seulement jusqu'à l'heure de l'image ; limitée à 0,6 s, au-delà la
        // vitesse estimée devient trop incertaine.
        val dt = ((decisionUs - t.filterTimeUs) / 1e6).coerceIn(0.0, 0.6)
        val predicted = t.azimuthDeg + t.velocityAzDegPerSec * dt
        return aimAt(frame.timeUs, heading, predicted, t.velocityAzDegPerSec, filmHfov(frame), style, t.id, note)
    }

    private fun aimAt(now: Long, heading: Double, deg: Double, rate: Double, hfov: Double, style: GimbalStyle, trackId: Int?, note: String): Command {
        val order = gimbal.plan(maxOf(now, decisionUs), heading, deg, rate, hfov, style)
        return Command(state, order, zoom, trackId, deg, note)
    }

    private fun hold(heading: Double, note: String) = Command(state, null, zoom, targetId, heading, note)

    private fun enter(s: DirectorState, now: Long) {
        if (s != state) {
            state = s
            stateSinceUs = now
        }
    }
}
