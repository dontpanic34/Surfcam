package com.surfcam.core.director

import kotlin.math.abs

/**
 * Recherche courte de « Pic auto » : personne en vue depuis [emptyUs] → un tour des places voisines, puis retour à la place
 * d'attente et repos de [restUs]. Le tour est borné exprès : le 15/12/2026, un balayage sans fin avait remplacé l'attente au
 * pic pendant un quart d'heure. Une vague ou un départ possible l'interrompt aussitôt ([interrupt]).
 */
internal class PeakSearch(
    private val emptyUs: Long,
    private val restUs: Long,
    private val dwellUs: Long,
    private val stepFraction: Double,
) {
    private var emptySinceUs: Long? = null
    private var restUntilUs = Long.MIN_VALUE
    private var stops = emptyList<Double>()
    private var index = -1
    private var stopSinceUs = 0L
    private var foundDeg: Double? = null
    private var foundSinceUs = 0L
    private var lastSeenUs = 0L
    var searches = 0
        private set
    var found = 0
        private set

    fun interrupt() {
        emptySinceUs = null
        index = -1
        foundDeg = null
    }

    /**
     * Cap à viser pour chercher, ou null : on garde la place d'attente [home].
     * @param seen surfeurs visibles sur cette image, déjà limités à la zone autorisée
     * @param remembered dernière place connue du groupe, même ancienne : premier arrêt
     * @param confirmed le groupe vient d'être confirmé : le pilote normal reprend la main
     */
    fun target(
        now: Long, hfov: Double, home: Double, centre: Double, limit: Double,
        seen: List<Double>, remembered: Double?, confirmed: Boolean,
    ): Double? {
        if (seen.isNotEmpty()) {
            emptySinceUs = null
            lastSeenUs = now
            if (index >= 0) {
                index = -1
                found++
                foundSinceUs = now
                foundDeg = seen.sorted()[seen.size / 2]
            }
        }
        foundDeg?.let { deg ->
            // Quelqu'un trouvé en cherchant : on reste sur lui le temps de le confirmer, une vague peut le cacher un instant.
            if (!confirmed && now - lastSeenUs < HOLD_HIDDEN_US && now - foundSinceUs < HOLD_MAX_US) return deg
            foundDeg = null
            if (!confirmed) restUntilUs = now + restUs
            return null
        }
        if (seen.isNotEmpty()) return null
        val since = emptySinceUs ?: now.also { emptySinceUs = it }
        if (index < 0) {
            if (now - since < emptyUs || now < restUntilUs) return null
            stops = stopsAround(hfov, home, centre, limit, remembered)
            if (stops.isEmpty()) return null
            index = 0
            stopSinceUs = now
            searches++
        } else if (now - stopSinceUs >= dwellUs) {
            index++
            stopSinceUs = now
        }
        if (index < stops.size) return stops[index]
        index = -1
        restUntilUs = now + restUs
        return null
    }

    /** La dernière place connue, puis de proche en proche de chaque côté de la place d'attente, sans sortir de la zone. */
    private fun stopsAround(hfov: Double, home: Double, centre: Double, limit: Double, remembered: Double?): List<Double> {
        val step = stepFraction * hfov
        if (step <= 0.0) return emptyList()
        val wanted = ArrayList<Double>()
        remembered?.let { wanted += it }
        var k = 1
        while (k * step <= 2 * limit) {
            wanted += home - k * step
            wanted += home + k * step
            k++
        }
        val out = ArrayList<Double>()
        for (w in wanted) {
            val deg = w.coerceIn(centre - limit, centre + limit)
            if (abs(deg - home) >= 0.25 * hfov && out.none { abs(it - deg) < 0.25 * hfov }) out += deg
        }
        return out
    }

    private companion object {
        const val HOLD_HIDDEN_US = 5_000_000L
        const val HOLD_MAX_US = 15_000_000L
    }
}
