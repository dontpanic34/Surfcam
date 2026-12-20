package com.surfcam.core.director

import kotlin.math.abs

/** Décalage minimal pour laisser de la place devant un groupe près d'un bord.
 * Les angles sont dans le repère du gyroscope, les seuils en fractions du champ entier. */
internal class SidePlacement {
    private var direction = 0
    private var firstUs = 0L
    private var lastUs = 0L

    fun reset() { direction = 0 }

    fun update(now: Long, heading: Double, width: Double, seen: List<Double>, recent: List<Double>): Double? {
        if (now - lastUs > 1_500_000L) reset()
        if (width <= 0.0 || recent.none { abs(it - heading) <= 0.15 * width }) {
            reset()
            return null
        }
        // Une personne au bord suffit, mais il faut toujours une présence centrale
        // récente, et des confirmations du même côté pendant au moins trois secondes.
        fun atEdge(sign: Int) = seen.any { (it - heading) * sign >= 0.35 * width }
        val sign = when {
            atEdge(1) -> 1
            atEdge(-1) -> -1
            else -> return null
        }
        // À gauche comme à droite, réserver au moins 10 % du cadre au bord opposé.
        // Si les deux côtés sont occupés, le pilote de référence reste prioritaire.
        val far = seen.maxOf { (it - heading) * sign }
        val opposite = recent.minOf { (it - heading) * sign }
        val shift = minOf(far - 0.30 * width, 0.40 * width + opposite, 0.20 * width)
        if (opposite <= -0.35 * width || shift < 0.05 * width - 1e-8) {
            reset()
            return null
        }
        if (direction != sign) {
            direction = sign
            firstUs = now
        }
        lastUs = now
        if (now - firstUs < 3_000_000L) return null
        reset()
        return heading + sign * shift
    }
}
