package com.surfcam.app.domain.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class CleanupPlannerTest {

    private val paris = ZoneId.of("Europe/Paris")
    private fun at(h: Int, mi: Int) = ZonedDateTime.of(2026, 12, 7, h, mi, 0, 0, paris).toInstant().toEpochMilli()
    private fun item(name: String, size: Long, durS: Long = 60, modified: Long = 0, phone: Boolean = true) =
        CleanItem((if (phone) "phone:" else "card:") + name, "$name.mp4", phone, size, durS * 1000, modified)

    private fun keysOf(plan: CleanupPlan, c: CleanCategory) = plan.groups.firstOrNull { it.category == c }?.items?.map { it.name }.orEmpty()

    @Test
    fun `un film créé plusieurs fois à l'identique, on garde le plus récent`() {
        val v = listOf(
            item("2026-12-07 12h28 - Film des vagues", 300_000_000, 55, modified = 1),
            item("2026-12-07 12h28 - Film des vagues (1)", 301_000_000, 55, modified = 2),
            item("2026-12-07 12h28 - Film des vagues (2)", 300_500_000, 55, modified = 3),
            // Autre durée : un autre film, pas un doublon.
            item("2026-12-07 12h28 - Film des vagues (3)", 900_000_000, 157, modified = 4),
        )
        val dup = keysOf(CleanupPlanner.plan(v, emptyList(), emptyList(), paris), CleanCategory.DUPLICATE_FILMS)
        assertEquals(setOf("2026-12-07 12h28 - Film des vagues.mp4", "2026-12-07 12h28 - Film des vagues (1).mp4"), dup.toSet())
    }

    @Test
    fun `deux surfeurs avec la même durée ne sont pas des doublons`() {
        val v = listOf(
            item("2026-12-07 12h28 - Film des vagues - Dorian", 300_000_000, 55, 1),
            item("2026-12-07 12h28 - Film des vagues - Lucas", 300_000_000, 55, 2),
        )
        assertTrue(keysOf(CleanupPlanner.plan(v, emptyList(), emptyList(), paris), CleanCategory.DUPLICATE_FILMS).isEmpty())
    }

    @Test
    fun `les vagues ne sont jamais proposées, même rangées par erreur ailleurs`() {
        val wave = item("2026-12-07 12h37 - Vague 3", 200_000_000)
        val framed = item("2026-12-07 12h37 - Vague 3 (cadré)", 100_000_000)
        val onCard = item("2026-12-07 12h37 - Vague 3", 200_000_000, phone = false)
        val plan = CleanupPlanner.plan(listOf(wave, framed, onCard), listOf(wave), listOf(CleanSession(at(12, 20), at(13, 0), wave.key, listOf(framed.key))), paris)
        assertTrue(plan.groups.all { g -> g.items.none { it.name.contains("Vague") } })
        assertTrue(plan.sessions.all { s -> s.items.none { it.name.contains("Vague") } })
    }

    @Test
    fun `copie déjà sur la carte seulement si même nom et même taille`() {
        val v = listOf(
            item("2026-12-07 12h20 - Session - partie 01", 750_000_000),
            item("2026-12-07 12h20 - Session - partie 01", 750_000_000, phone = false),
            item("2026-12-07 12h22 - Session - partie 02", 750_000_000),
            item("2026-12-07 12h22 - Session - partie 02", 400_000_000, phone = false), // copie incomplète
        )
        val plan = CleanupPlanner.plan(v, emptyList(), emptyList(), paris)
        val g = plan.groups.first { it.category == CleanCategory.ALREADY_ON_CARD }
        assertEquals(listOf("phone:2026-12-07 12h20 - Session - partie 01"), g.items.map { it.key })
    }

    @Test
    fun `morceaux d'une session recollée seulement si le film est complet`() {
        val p1 = item("2026-12-07 12h20 - Session - partie 01", 750_000_000, 120)
        val p2 = item("2026-12-07 12h22 - Session - partie 02", 750_000_000, 120)
        val full = item("2026-12-07 12h20 - Session", 1_500_000_000, 239)
        val short = item("2026-12-07 12h20 - Session (1)", 750_000_000, 120)
        val ok = CleanupPlanner.plan(listOf(p1, p2, full), emptyList(), listOf(CleanSession(at(12, 20), at(12, 24), full.key, listOf(p1.key, p2.key))), paris)
        assertEquals(2, ok.groups.first { it.category == CleanCategory.MERGED_PARTS }.items.size)
        val ko = CleanupPlanner.plan(listOf(p1, p2, short), emptyList(), listOf(CleanSession(at(12, 20), at(12, 24), short.key, listOf(p1.key, p2.key))), paris)
        assertTrue(ko.groups.none { it.category == CleanCategory.MERGED_PARTS })
    }

    @Test
    fun `une session entière emporte son témoin large mais pas celui d'une autre session`() {
        val p1 = item("2026-12-07 12h20 - Session - partie 01", 750_000_000, 120)
        val w1 = item("2026-12-07 12h20 - Large - partie 01", 120_000_000, 120)
        val wOther = item("2026-12-07 14h05 - Large - partie 01", 120_000_000, 120)
        val plan = CleanupPlanner.plan(listOf(p1, w1, wOther), emptyList(), listOf(CleanSession(at(12, 20), at(12, 22), null, listOf(p1.key))), paris)
        assertEquals(setOf(p1.key, w1.key), plan.sessions.single().items.map { it.key }.toSet())
        assertEquals(2, plan.groups.first { it.category == CleanCategory.WITNESS }.items.size)
    }
}
