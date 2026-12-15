package com.surfcam.app.data.gimbal

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.surfcam.app.domain.gimbal.FollowBox
import com.surfcam.app.domain.gimbal.FollowController
import kotlin.math.abs

/**
 * Fait pivoter un gimbal DJI Osmo Mobile pour garder le surfeur au centre de l'image. Utilise l'appareil et le
 * calibrage enregistrés par l'écran « Tête motorisée ». Par sécurité : arrêt si le surfeur est perdu plus de
 * [LOST_TIMEOUT_MS] ou si plus rien n'arrive de l'analyse, et à la fin de la session.
 */
class GimbalFollower(context: Context) {

    private val link = GimbalHub.link(context)
    private val prefs = context.getSharedPreferences("gimbal", Context.MODE_PRIVATE)
    private val handler = Handler(Looper.getMainLooper())

    @Volatile
    var enabled = true
        set(value) {
            field = value
            if (!value) haltOnce()
        }

    /** Surfeur actuellement suivi (identifiant du cadre), -1 si aucun. */
    @Volatile
    var targetId = -1
        private set
    private var lastLogAtMs = 0L
    private var gyro: GyroYaw? = null
    private val accuracy = com.surfcam.app.domain.gimbal.GyroMath.Accuracy()
    private var cmdCounter = 0
    private var lastTargetIdLogged = -1

    /** Pilotage par le nouveau cerveau (:core) : quand vrai, [onFrame] ne décide plus rien, seuls les ordres reçus comptent. */
    @Volatile
    var externalControl = false

    /** Cap (degrés, positif à droite) à l'instant [timeUs] (horloge de démarrage, µs), d'après l'historique du gyroscope. */
    fun headingAtUs(timeUs: Long): Double? = gyro?.timeline?.at(timeUs)

    /** Exécute un ordre du cerveau : [deltaDeg] (positif à droite) en [durationSec]. */
    fun executeOrder(deltaDeg: Double, durationSec: Double, what: String) {
        if (!started || !enabled || !link.state.value.connected) return
        sendRotate((if (invert) -deltaDeg else deltaDeg).toFloat(), durationSec.toFloat(), what)
        // Cap commandé cumulé, pour le rapport (il restait à 0 quand le cerveau pilotait le gimbal).
        yawCmdDeg += deltaDeg.toFloat()
    }

    /** Rotation réelle mesurée au gyroscope depuis le début du suivi (degrés, positif vers la droite) ; 0 sans gyroscope. */
    val gyroYawDeg: Float get() = gyro?.cumulativeDeg ?: 0f
    val gyroRateDegPerSec: Float get() = gyro?.rateDegPerSec ?: 0f

    /**
     * Envoie un ordre de pivotement au gimbal et le consigne : angle ordonné, durée, instant d'envoi, fin estimée. Une fois
     * le mouvement fini, la rotation réellement mesurée par le téléphone est comparée à l'ordre. Ne change rien au pilotage.
     */
    private fun sendRotate(stepForLink: Float, seconds: Float, what: String) {
        link.rotateBy(stepForLink, seconds)
        val id = ++cmdCounter
        val ordered = if (invert) -stepForLink else stepForLink
        val g0 = gyro?.cumulativeDeg
        log("ORDRE #$id ($what) : %+.1f° en %.1f s · envoyé maintenant, fin estimée dans %.1f s".format(ordered, seconds, seconds))
        if (g0 != null) {
            handler.postDelayed({
                val g1 = gyro?.cumulativeDeg ?: return@postDelayed
                val measured = g1 - g0
                accuracy.add(ordered, measured)
                log("MESURE #$id : commandé %+.1f° · réellement tourné (gyroscope) %+.1f° · écart %+.1f°".format(ordered, measured, measured - ordered))
            }, (seconds * 1000).toLong() + 500L)
        }
    }
    private val appContext = context.applicationContext

    private fun log(text: String, throttleMs: Long = 0L) {
        val now = SystemClock.elapsedRealtime()
        if (throttleMs > 0 && now - lastLogAtMs < throttleMs) return
        lastLogAtMs = now
        GimbalLog.add(text)
    }

    /** Direction du pic (cap par rapport au départ) : le gimbal y revient quand il n'a plus de surfeur. */
    @Volatile
    var peakYawDeg = 0f
        private set
    private var clipActive = false
    private var clipEndedAtMs = 0L

    /** Mémorise la direction actuelle comme étant le pic. */
    fun setPeakHere() {
        peakYawDeg = yawCmdDeg
        log("PIC redéfini : cap %+.1f° par rapport au départ".format(peakYawDeg))
    }

    /** Pendant qu'une vague est en cours de clip, le gimbal ne repart pas vers le pic ; il attend 2 s après la fin. */
    fun setClipActive(active: Boolean) {
        if (clipActive && !active) clipEndedAtMs = SystemClock.elapsedRealtime()
        clipActive = active
    }

    private var lastSeenAtMs = 0L
    private var lastMarkedSeenAtMs = 0L

    /** Le gimbal n'attend que le pic tant qu'aucune vague ne part et que l'utilisateur n'est pas reconnu (réglage « Attendre au pic »). */
    @Volatile
    var waitAtPeak = true

    /** L'utilisateur (manchon) a été reconnu il y a moins de 90 s : seulement alors, le chercher a un sens (il vient de disparaître). */
    val markedSeenRecently: Boolean
        get() = lastMarkedSeenAtMs > 0 && SystemClock.elapsedRealtime() - lastMarkedSeenAtMs < SEARCH_WINDOW_MS

    /** Vrai pendant la recherche en zoom large : le gimbal n'exécute ni retour au pic, ni balayage, ni poursuite à l'aveugle. */
    @Volatile
    var passive = false

    /** Depuis combien de millisecondes plus aucun surfeur n'est suivi ; 0 si on en suit un, ou si on n'en a encore jamais vu. */
    val lostForMs: Long
        get() = if (targetId != -1 || lastSeenAtMs == 0L) 0L else SystemClock.elapsedRealtime() - lastSeenAtMs

    /**
     * Recherche en zoom large : pivote le gimbal vers une tache de la couleur du manchon (position horizontale [xNorm],
     * 0 à 1, dans une image de [hfovDeg] degrés de large). Renvoie vrai quand elle est assez centrée pour zoomer dessus.
     */
    fun centerOn(xNorm: Float, hfovDeg: Float): Boolean {
        if (!started || !enabled || !link.state.value.connected) return false
        val now = SystemClock.elapsedRealtime()
        val error = (xNorm - 0.5f) * hfovDeg
        if (abs(error) <= CENTERED_DEG) return true
        if (now < nextStepAtMs) return false
        val step = FollowController.clampToZone(yawCmdDeg, error.coerceIn(-12f, 12f), zoneDeg)
        if (abs(step) < 0.5f) return abs(error) <= 2f * CENTERED_DEG
        val seconds = (0.7f + abs(step) / 20f).coerceIn(0.7f, 1.6f)
        sendRotate(if (invert) -step else step, seconds, "vers le manchon repéré")
        yawCmdDeg += step
        prevWorld = null
        velocity = 0f
        nextStepAtMs = now + ((seconds + 0.5f) * 1000).toLong()
        return false
    }

    /** Remet le chrono « perdu » à zéro (après une recherche, pour ne pas relancer aussitôt la suivante). */
    fun resetLost() {
        lastSeenAtMs = SystemClock.elapsedRealtime()
    }
    private var lastCommandAtMs = 0L
    private var nextStepAtMs = 0L
    /** Cap ordonné depuis la direction de départ, en degrés (positif vers la droite). */
    @Volatile
    var yawCmdDeg = 0f
        private set
    private var wasConnected: Boolean? = null
    private var prevWorld: Float? = null
    private var prevWorldAtMs = 0L
    private var velocity = 0f
    private var style = FollowController.FollowStyle.NORMAL
    private var zoneDeg = 45f
    private var savedAddress: String? = null
    private var lastReconnectAtMs = 0L

    /** Cherche le surfeur en balayant la zone quand il est perdu (activé quand on le repère par son manchon). */
    @Volatile
    var searchEnabled = false
    private var searchPhase = 0
    private var sweeps = 0
    private var lastX: Float? = null
    private var moving = false
    private var gain = 0f
    private var invert = false
    private var started = false

    private val watchdog = object : Runnable {
        override fun run() {
            if (!started) return
            val now = SystemClock.elapsedRealtime()
            if (moving && now - lastCommandAtMs > STALL_TIMEOUT_MS) haltOnce()
            // Liaison perdue (gimbal éteint un instant, trop loin) : on retente toutes les 6 secondes.
            val s = link.state.value
            if (wasConnected != s.connected) { wasConnected = s.connected; log("liaison gimbal : ${if (s.connected) "connectée" else "perdue (${s.status})"}") }
            val address = savedAddress
            if (address != null && !s.connected && !s.connecting && now - lastReconnectAtMs > 6_000) {
                lastReconnectAtMs = now
                link.connect(address)
            }
            handler.postDelayed(this, 500)
        }
    }

    /** Se connecte au gimbal enregistré. Renvoie un message d'erreur, ou null si la connexion est lancée. */
    fun start(): String? {
        val address = prefs.getString("address", null) ?: return "Aucun gimbal enregistré : fais d'abord l'essai dans « Tête motorisée »"
        invert = prefs.getBoolean("invert", false)
        savedAddress = address
        // Une fois : le style « Centré » devient celui par défaut (le surfeur doit rester au centre de la vidéo) ; modifiable ensuite.
        if (!prefs.getBoolean("centerV1", false)) prefs.edit().putString("followStyle", FollowController.FollowStyle.CENTER.name).putBoolean("centerV1", true).apply()
        waitAtPeak = prefs.getBoolean("waitAtPeak", true)
        style = FollowController.FollowStyle.fromName(prefs.getString("followStyle", null))
        zoneDeg = prefs.getFloat("zoneDeg", 45f)
        yawCmdDeg = 0f
        peakYawDeg = 0f
        prevWorld = null
        velocity = 0f
        nextStepAtMs = 0L
        searchPhase = 0
        sweeps = 0
        GimbalLog.start(appContext, "Début du suivi (le pic = direction de départ) · attente au pic ${if (waitAtPeak) "oui : ne bouge que pour une vague ou pour moi" else "non : suit tout le monde"} · style ${style.label} (zone libre ${(style.edgeFraction * 200).toInt()} % du champ) · zone ±${zoneDeg.toInt()}° · recherche ${if (searchEnabled) "oui" else "non"}")
        if (!link.state.value.connected && !link.state.value.connecting) link.connect(address)
        gyro = GyroYaw(appContext).also { it.start() }
        if (gyro?.available != true) log("gyroscope indisponible : pas de mesure de rotation réelle")
        started = true
        handler.postDelayed(watchdog, 500)
        return null
    }

    fun status(): String {
        val s = link.state.value
        return when {
            s.connected -> if (enabled) "Gimbal connecté · suivi actif" else "Gimbal connecté · suivi en pause"
            s.connecting -> "Gimbal : connexion…"
            else -> "Gimbal : ${s.status}"
        }
    }

    /**
     * À appeler à chaque image analysée : surfeurs vus, champ de vision horizontal de l'image en degrés.
     * Un pas de pivotement à la fois, avec anticipation du déplacement du surfeur, puis une courte pause le temps que le
     * gimbal bouge et que l'analyse rattrape son retard.
     */
    fun onFrame(boxes: List<FollowBox>, hfovDeg: Float) {
        if (externalControl) return
        if (!started || !enabled || !link.state.value.connected) return
        val now = SystemClock.elapsedRealtime()
        // « Attendre au pic » : le gimbal ne bouge que pour une vague (surfeur en vague) ou pour l'utilisateur (manchon reconnu) ;
        // des surfeurs qui attendent dans l'eau, eux, ne le font pas pivoter.
        val pool = if (waitAtPeak) boxes.filter { it.marked || it.riding } else boxes
        if (pool.any { it.marked }) lastMarkedSeenAtMs = now
        val target = FollowController.chooseTarget(pool, lastX)
        targetId = target?.id ?: -1
        if (target != null) {
            if (lastTargetIdLogged != -1 && target.id != lastTargetIdLogged) {
                val old = boxes.firstOrNull { it.id == lastTargetIdLogged }
                val gone = if (lastSeenAtMs > 0) "(cible vue pour la dernière fois il y a %.1f s)".format((now - lastSeenAtMs) / 1000f) else ""
                val why = if (old == null) "l'ancienne cible #$lastTargetIdLogged n'est plus dans l'image $gone"
                else "#$lastTargetIdLogged toujours visible mais #${target.id} est prioritaire (${if (target.marked) "manchon" else if (target.riding) "en vague" else "plus grande/plus proche"})"
                log("CHANGEMENT DE CIBLE #$lastTargetIdLogged → #${target.id} (x %.2f, ancien x %s) : %s".format(target.centerX, lastX?.let { "%.2f".format(it) } ?: "?", why))
            }
            lastTargetIdLogged = target.id
        }
        if (target == null) {
            if (waitAtPeak && boxes.isNotEmpty()) log("attente au pic : ${boxes.size} personne(s) en vue, aucune ne surfe et aucun manchon reconnu : je ne bouge pas", 5000)
            else log("aucune cible (${boxes.size} personne(s) retenue(s)) · perdu depuis ${if (lastSeenAtMs > 0) (now - lastSeenAtMs) / 1000 else -1} s", 1000)
            if (passive) return
            // Surfeur perdu un moment (écume, tube) : on continue sur sa lancée, avec une vitesse qui s'amortit vite,
            // pour que le gimbal s'arrête en douceur à l'endroit où il devrait ressortir. Au-delà, on oublie sa vitesse.
            val pw = prevWorld
            val age = (now - prevWorldAtMs) / 1000f
            if (pw != null && age in 0.2f..COAST_SECONDS && abs(velocity) > 1.5f && now >= nextStepAtMs) {
                val decay = Math.exp((-age / COAST_TAU).toDouble()).toFloat()
                val travelled = velocity * COAST_TAU * (1f - decay)
                val predictedError = pw + travelled - yawCmdDeg
                val vNow = velocity * decay
                val wanted = FollowController.edgeStep(predictedError, vNow, 0f, hfovDeg, style.edgeFraction, style.step.maxStepDeg)
                val step = FollowController.clampToZone(yawCmdDeg, wanted, zoneDeg)
                if (abs(step) >= 0.5f) {
                    val seconds = (abs(step) / maxOf(2.5f, 1.1f * abs(vNow)) * style.moveScale).coerceIn(0.5f, 1.6f)
                    sendRotate(if (invert) -step else step, seconds, "sur sa lancée")
                    yawCmdDeg += step
                    log("cible cachée depuis %.1f s : je continue sur sa lancée (vitesse %+.1f °/s amortie) → PAS %+.1f°".format(age, vNow, step))
                    nextStepAtMs = now + ((seconds + style.settleSeconds) * 1000).toLong()
                }
            }
            if (now - lastSeenAtMs > LOST_TIMEOUT_MS) {
                prevWorld = null
                velocity = 0f
            }
            // Plus de surfeur depuis un moment : retour à la direction de départ, face à la zone de surf.
            if (searchEnabled && markedSeenRecently && lastSeenAtMs > 0 && now - lastSeenAtMs > SEARCH_AFTER_MS && sweeps < MAX_SWEEPS && now >= nextStepAtMs) {
                searchStep(now, hfovDeg)
            } else if (lastSeenAtMs > 0 && now - lastSeenAtMs > HOME_AFTER_MS && !clipActive && now - clipEndedAtMs > CLIP_END_DELAY_MS &&
                abs(yawCmdDeg - peakYawDeg) > 3f && now >= nextStepAtMs
            ) {
                returnHome(now)
            }
            return
        }
        lastSeenAtMs = now
        searchPhase = 0
        sweeps = 0
        if (now < nextStepAtMs) return
        lastX = target.centerX
        val error = (target.centerX - 0.5f) * hfovDeg
        val who = "cible #${target.id} (${boxes.size} vue(s)${if (target.marked) ", manchon" else if (target.riding) ", en vague" else ""}) x=%.2f".format(target.centerX)
        // Position du surfeur dans un repère fixe : là où le gimbal est tourné (somme des pas ordonnés) plus l'écart vu.
        val world = yawCmdDeg + error
        prevWorld?.let { pw ->
            val dt = (now - prevWorldAtMs) / 1000f
            if (dt in 0.15f..3f) {
                val v = (world - pw) / dt
                // Un « déplacement » irréaliste (gimbal bougé à la main, cible qui change) n'est pas une vitesse de surfeur.
                if (abs(v) > MAX_PLAUSIBLE_SPEED) { velocity = 0f; log("vitesse aberrante %.0f °/s ignorée (gimbal bougé à la main ? cible changée ?)".format(v)) }
                else velocity += VELOCITY_SMOOTHING * (v - velocity)
            }
        }
        prevWorld = world
        prevWorldAtMs = now
        // Le gimbal reste immobile tant que le surfeur est dans la partie centrale ; il ne bouge que près du bord.
        val wanted = FollowController.edgeStep(error, velocity, style.leadSeconds, hfovDeg, style.edgeFraction, style.step.maxStepDeg)
        // Le gimbal ne sort jamais de la zone de surf (de part et d'autre de sa direction de départ).
        val step = FollowController.clampToZone(yawCmdDeg, wanted, zoneDeg)
        if (abs(step) < 0.5f) {
            log("$who · écart %+.1f° · vitesse %+.1f °/s → reste immobile (zone libre ±%.1f°)".format(error, velocity, style.edgeFraction * hfovDeg), 1000)
            return
        }
        // Le pivotement dure le temps de suivre le surfeur à sa vitesse (au moins 2,5 °/s) : mouvement continu, sans à-coups.
        val speed = maxOf(2.5f, 1.1f * abs(velocity))
        val seconds = (abs(step) / speed * style.moveScale).coerceIn(0.5f, 1.6f)
        sendRotate(if (invert) -step else step, seconds, "suivi")
        yawCmdDeg += step
        log("$who · écart %+.1f° · vitesse %+.1f °/s → PAS %+.1f° en %.1f s (cap %+.0f° depuis le départ)".format(error, velocity, step, seconds, yawCmdDeg))
        nextStepAtMs = now + ((seconds + style.settleSeconds) * 1000).toLong()
    }

    /** Un pas de balayage : vers la droite jusqu'au bord de la zone, puis vers la gauche, puis retour au centre. */
    private fun searchStep(now: Long, hfovDeg: Float) {
        val width = (hfovDeg * 0.8f).coerceAtLeast(5f)
        var next = when (searchPhase) {
            0 -> yawCmdDeg + width
            1 -> yawCmdDeg - width
            else -> yawCmdDeg + width
        }
        when (searchPhase) {
            0 -> if (next >= zoneDeg) { next = zoneDeg; searchPhase = 1 }
            1 -> if (next <= -zoneDeg) { next = -zoneDeg; searchPhase = 2 }
            else -> if (next >= 0f) { next = 0f; searchPhase = 0; sweeps++ }
        }
        val step = next - yawCmdDeg
        if (abs(step) < 0.5f) {
            // Déjà au bord : on passe directement à la phase suivante au prochain tour.
            nextStepAtMs = now + 500
            return
        }
        val seconds = (abs(step) / 25f + 0.6f).coerceIn(0.8f, 2.5f)
        log("RECHERCHE : balayage %+.0f° (phase %d, passage %d)".format(step, searchPhase, sweeps))
        sendRotate(if (invert) -step else step, seconds, "recherche")
        yawCmdDeg = next
        prevWorld = null
        velocity = 0f
        nextStepAtMs = now + ((seconds + SEARCH_DWELL_SECONDS) * 1000).toLong()
    }

    private fun returnHome(now: Long) {
        val back = peakYawDeg - yawCmdDeg
        val seconds = (abs(back) / 30f + 0.8f).coerceIn(1f, 4f)
        log("RETOUR au pic : %+.0f°".format(back))
        sendRotate(if (invert) -back else back, seconds, "retour au pic")
        yawCmdDeg = peakYawDeg
        prevWorld = null
        velocity = 0f
        nextStepAtMs = now + ((seconds + 0.5f) * 1000).toLong()
    }

    private fun haltOnce() {
        if (moving) link.stop()
        moving = false
    }

    fun stop() {
        log("Fin du suivi · fidélité des pivotements : ${accuracy.summary()}")
        gyro?.stop()
        gyro = null
        started = false
        targetId = -1
        handler.removeCallbacks(watchdog)
        // La liaison reste ouverte pour l'accueil ; on arrête seulement le mouvement.
        link.stop()
    }

    private companion object {
        const val LOST_TIMEOUT_MS = 2_500L
        /** Poursuite à l'aveugle d'un surfeur caché : durée maximale et constante d'amortissement de sa vitesse (secondes). */
        const val COAST_SECONDS = 1.8f
        const val CENTERED_DEG = 1.5f
        const val SEARCH_WINDOW_MS = 90_000L
        const val COAST_TAU = 0.6f
        const val HOME_AFTER_MS = 4_000L
        const val CLIP_END_DELAY_MS = 2_000L
        const val SEARCH_AFTER_MS = 12_000L
        const val MAX_SWEEPS = 2
        const val SEARCH_DWELL_SECONDS = 2.5f
        const val VELOCITY_SMOOTHING = 0.5f
        const val MAX_PLAUSIBLE_SPEED = 45f
        const val STALL_TIMEOUT_MS = 1_500L
    }
}
