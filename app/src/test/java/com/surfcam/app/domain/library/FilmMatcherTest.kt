package com.surfcam.app.domain.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FilmMatcherTest {
    private val base = "2026-12-07 12h31 - Film des vagues"
    private val chosen = setOf("a.mp4", "b.mp4", "c.mp4")

    private fun film(key: String, name: String, ms: Long, content: Set<String>? = null) = FilmMatcher.Film(key, name, ms, content)

    @Test fun `aucun film existant, rien a remplacer`() {
        val r = FilmMatcher.find(listOf(film("1", "2026-12-07 13h00 - Film des vagues.mp4", 55_000)), base, null, chosen, 55_000)
        assertTrue(r.none)
    }

    @Test fun `meme contenu enregistre, film identique`() {
        val r = FilmMatcher.find(listOf(film("1", "$base.mp4", 10_000, chosen)), base, null, chosen, 55_000)
        assertEquals(listOf("1"), r.same.map { it.key })
    }

    @Test fun `contenu different, film a remplacer`() {
        val r = FilmMatcher.find(listOf(film("1", "$base.mp4", 55_000, setOf("a.mp4", "b.mp4"))), base, null, chosen, 55_000)
        assertEquals(listOf("1"), r.different.map { it.key })
        assertTrue(r.same.isEmpty())
    }

    @Test fun `ancien film sans contenu connu, compare par la duree`() {
        val films = listOf(film("1", "$base.mp4", 55_400), film("2", "$base (1).mp4", 55_000), film("3", "$base (2).mp4", 48_000))
        val r = FilmMatcher.find(films, base, null, chosen, 55_000)
        assertEquals(setOf("1", "2"), r.same.map { it.key }.toSet())
        assertEquals(listOf("3"), r.different.map { it.key })
    }

    @Test fun `le film d'un surfeur n'est pas confondu avec le film sans prenom`() {
        val r = FilmMatcher.find(listOf(film("1", "$base - Dorian.mp4", 55_000)), base, null, chosen, 55_000)
        assertTrue(r.none)
    }

    @Test fun `le film suivi par ce montage compte meme s'il a un autre nom`() {
        val r = FilmMatcher.find(listOf(film("9", "2026-12-07 12h20 - Film des vagues.mp4", 30_000, setOf("z.mp4"))), base, "9", chosen, 55_000)
        assertEquals(listOf("9"), r.different.map { it.key })
    }

    @Test fun `trois copies du meme film, deux a supprimer, le plus recent garde`() {
        val mo = 1_000_000L
        val items = listOf(
            CleanItem("1", "$base.mp4", true, 345 * mo, 55_000, 1),
            CleanItem("2", "$base (1).mp4", true, 345 * mo, 55_000, 2),
            CleanItem("3", "$base (2).mp4", true, 345 * mo, 55_000, 3),
            CleanItem("4", "2026-12-07 12h40 - Film des vagues.mp4", true, 985 * mo, 120_000, 4),
            CleanItem("5", "2026-12-07 12h31 - Vague 3.mp4", true, 345 * mo, 55_000, 5),
        )
        assertEquals(setOf("1", "2"), CleanupPlanner.duplicateFilms(items).map { it.key }.toSet())
    }
}
