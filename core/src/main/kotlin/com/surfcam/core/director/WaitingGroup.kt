package com.surfcam.core.director

import kotlin.math.abs

/** Cap du groupe en attente, dans le repère du gyroscope. Les numéros de piste
 * peuvent changer à chaque passage d'écume, on confirme donc des positions. */
internal class WaitingGroup {
    private data class Sight(val us: Long, val angles: List<Double>)
    private val history = ArrayDeque<Sight>()
    private val places = ArrayList<Pair<Double, Long>>()
    private var saved: Double? = null
    /** Dernière image où une position du groupe a été confirmée. */
    var confirmedUs = Long.MIN_VALUE
        private set
    private var changedUs = 0L
    var moves = 0
        private set
    private var old: Double? = null

    /** Dernière place connue du groupe, même oubliée comme place d'attente : premier arrêt d'une recherche. */
    fun lastKnown(now: Long): Double? = (saved ?: old)?.takeIf { now - confirmedUs <= 600_000_000L }

    fun reset() {
        history.clear()
        places.clear()
        saved = null
        old = null
    }

    fun target(now: Long, width: Double, peak: Double, limit: Double, seen: List<Double>): Double {
        if (width <= 0.0) return peak
        val radius = 0.04 * width
        while (history.isNotEmpty() && now - history.first().us > 5_000_000L) history.removeFirst()
        places.removeAll { now - it.second > 12_000_000L || abs(it.first - peak) > limit }
        if (saved != null && now - confirmedUs > 90_000_000L) {
            old = saved
            saved = null
        }
        val previous = (saved ?: peak).coerceIn(peak - limit, peak + limit)
        val visible = seen.filter { abs(it - peak) <= limit }
        if (visible.isEmpty()) return previous
        val stable = visible.filter { az ->
            // Une seule voix par image, même si deux boîtes se chevauchent.
            var last = now
            var count = 1
            for (i in history.indices.reversed()) {
                val frame = history[i]
                if (last - frame.us > 2_000_000L) break
                if (frame.angles.any { abs(it - az) <= radius }) {
                    last = frame.us
                    count++
                }
            }
            count >= 3 && now - last >= 2_000_000L
        }
        history.addLast(Sight(now, visible))
        if (stable.isEmpty()) return previous
        confirmedUs = now
        for (az in stable) {
            places.removeAll { abs(it.first - az) <= radius }
            places += az to now
        }
        if (saved != null && now - changedUs < 4_000_000L) return previous

        // Garder le plus de positions dans les 76 % centraux. À égalité,
        // privilégier les positions récentes puis le cap déjà retenu.
        val sorted = places.sortedBy { it.first }
        // Si les deux bords sont occupés, conserver tous les surfeurs déjà
        // cadrés plutôt que de sacrifier l'un des deux aux marges de sécurité.
        val span = sorted.last().first - sorted.first().first
        if (span > width * 0.76 && span <= width &&
            sorted.all { abs(it.first - previous) <= width * 0.5 }) return previous
        val margin = width * 0.38
        var best = Double.NEGATIVE_INFINITY
        var desired = previous
        for (i in sorted.indices) {
            val left = sorted[i].first
            var score = 0.0
            for (j in i..sorted.lastIndex) {
                val right = sorted[j].first
                if (right - left > 2 * margin) break
                score += 1.0 - 0.35 * (now - sorted[j].second) / 12_000_000.0
                // Laisser le pic dans le cadre autant que possible.
                val centre = (left + right) / 2
                val aim = (0.7 * centre + 0.3 * peak).coerceIn(right - margin, maxOf(left + margin, right - margin))
                val value = score - 0.12 * abs(aim - previous) / width
                if (value > best) {
                    best = value
                    desired = aim
                }
            }
        }
        // Ne pas faire osciller la nacelle à chaque petite variation.
        if (abs(desired - previous) < 0.075 * width) return previous
        saved = desired
        changedUs = now
        moves++
        return desired
    }
}
