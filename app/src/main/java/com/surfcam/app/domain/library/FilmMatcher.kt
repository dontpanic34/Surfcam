package com.surfcam.app.domain.library

import kotlin.math.abs

/**
 * Avant de créer un film des vagues : y a-t-il déjà un film pour ces vagues, et est-il identique ?
 *
 * Un film « déjà fait » est celui que ce montage a créé la dernière fois, ou un film qui porterait le même nom (même première
 * vague, même surfeur). Il est identique si son contenu enregistré est exactement la sélection ; pour un film d'une ancienne
 * version (contenu inconnu), si sa durée correspond à celle de la sélection.
 */
object FilmMatcher {

    data class Film(
        val key: String,
        val name: String,
        val durationMs: Long,
        /** Noms des vagues du film, connus pour les films créés depuis cette version ; null sinon. */
        val content: Set<String>?,
    )

    data class Existing(val same: List<Film>, val different: List<Film>) {
        val none: Boolean get() = same.isEmpty() && different.isEmpty()
    }

    /** Une durée de film peut différer de quelques images de la somme des clips (montage sans réencodage). */
    private const val DURATION_TOLERANCE_MS = 1_500L

    private val duplicateSuffix = Regex(""" \(\d+\)$""")

    /** Nom sans extension ni « (1) » ajouté par Android quand le nom existait déjà. */
    fun baseOf(name: String): String = name.removeSuffix(".mp4").replace(duplicateSuffix, "")

    fun find(films: List<Film>, base: String, trackedKey: String?, chosen: Set<String>, chosenDurationMs: Long): Existing {
        val candidates = films.filter { it.key == trackedKey || baseOf(it.name) == base }.distinctBy { it.key }
        val (same, different) = candidates.partition { isSame(it, chosen, chosenDurationMs) }
        return Existing(same, different)
    }

    fun isSame(film: Film, chosen: Set<String>, chosenDurationMs: Long): Boolean =
        film.content?.let { it == chosen } ?: (abs(film.durationMs - chosenDurationMs) <= DURATION_TOLERANCE_MS)
}
