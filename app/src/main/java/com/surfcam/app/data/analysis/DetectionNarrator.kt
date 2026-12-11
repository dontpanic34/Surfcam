package com.surfcam.app.data.analysis

import com.surfcam.app.data.engine.SessionLog
import com.surfcam.core.BrainOutput
import com.surfcam.core.SurfBrain
import com.surfcam.core.ride.RideEvent

/**
 * Raconte la détection dans le rapport de session, sans rien changer à ses décisions : chaque personne repérée ou perdue,
 * chaque fois que le cerveau « croit voir » un départ (piste candidate), et s'il dit oui (vague) ou non (et ses mesures).
 * Tient aussi les compteurs du bilan de fin de session.
 */
class DetectionNarrator {
    private val firstSeenUs = HashMap<Int, Long>()
    private var lastCandidate: Int? = null
    private val started = HashSet<Int>()

    private var people = 0
    private var candidates = 0
    private var refused = 0
    private var waves = 0
    private var wavesKept = 0
    private var wavesRejected = 0
    private var frames = 0L
    private var framesWithPeople = 0L

    @Synchronized
    fun onFrame(brain: SurfBrain, out: BrainOutput, timeUs: Long) {
        frames++
        val visible = out.tracks.filter { it.isVisibleAt(timeUs) }
        if (visible.isNotEmpty()) framesWithPeople++

        // Personnes repérées / perdues (une piste disparaît quand le pisteur l'abandonne).
        val ids = out.tracks.map { it.id }.toSet()
        for (t in visible) if (firstSeenUs.putIfAbsent(t.id, timeUs) == null) {
            people++
            SessionLog.ev("détection", "repère une personne #${t.id} (${visible.size} visible(s))")
        }
        val gone = firstSeenUs.keys.filter { it !in ids }
        for (id in gone) {
            val since = firstSeenUs.remove(id) ?: continue
            if (id !in started) SessionLog.ev("détection", "perd #$id après %.1f s, sans départ".format((timeUs - since) / 1e6))
            started.remove(id)
        }

        // « Il croit détecter » : une piste devient candidate ; elle est confirmée (Started) ou abandonnée (« non »).
        val cand = brain.rides.candidateTrackId
        if (cand != lastCandidate) {
            lastCandidate?.let { old ->
                val confirmed = out.rideEvent is RideEvent.Started && (out.rideEvent as RideEvent.Started).trackId == old || old in started
                if (!confirmed) {
                    refused++
                    SessionLog.ev("détection", "NON : #$old n'est pas un départ · dernières mesures : ${brain.rides.lastMeasures[old] ?: "?"}")
                }
            }
            cand?.let {
                candidates++
                SessionLog.ev("détection", "CROIT VOIR un départ : #$it · mesures : ${brain.rides.lastMeasures[it] ?: "?"}")
            }
            lastCandidate = cand
        }
        when (val e = out.rideEvent) {
            is RideEvent.Started -> { waves++; started += e.trackId; SessionLog.ev("détection", "OUI : vague confirmée #${e.trackId}") }
            is RideEvent.Ended -> if (e.kept) wavesKept++ else wavesRejected++
            null -> {}
        }
    }

    @Synchronized
    fun summary(): String =
        "bilan : $frames images analysées (${if (frames > 0) 100 * framesWithPeople / frames else 0} % avec quelqu'un) · $people personne(s) repérée(s) · " +
            "$candidates fois « croit voir un départ » → $waves vague(s) confirmée(s), $refused refus · fins de vague : $wavesKept gardée(s), $wavesRejected rejetée(s)"
}
