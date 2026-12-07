package com.surfcam.app.domain.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SessionIndexTest {

    // Extrait du vrai rapport de la session du 07/12 à 12h20.
    private val report = """
        12:20:12.8 (+    0,5 s)  segment 2026-12-07 12h20 - Session - partie 01 commence à l'horodatage 1562990935816 µs
        12:22:12.9 (+  120,7 s)  segment 2026-12-07 12h22 - Session - partie 02 commence à l'horodatage 1563110943412 µs
        12:28:36.4 (+  504,1 s)  clip    enregistré : 2026-12-07 12h28 - Vague 1.mp4 (10,5 s, 62 Mo) sur Téléphone
        12:29:11.3 (+  539,0 s)  clip    enregistré : 2026-12-07 12h28 - Vague 2.mp4 (25,0 s, 149 Mo) sur Téléphone
        12:46:32.3 (+ 1580,1 s)  clip    rejeté (fausse alerte) mais gardé dans « Vagues rejetées » : 2026-12-07 12h46 - Rejet 1 (8,7 s, 51 Mo) sur Téléphone
    """.trimIndent()

    @Test
    fun rebuildsTheIndexFromAReport() {
        val e = SessionIndexFormat.fromReport(report.lineSequence(), "2026-12-07 12h20 - Session - partie 01")!!
        assertEquals(3, e.size)
        assertEquals(IndexEntry("2026-12-07 12h28 - Vague 1", 493_100, 503_600, IndexEntry.Kind.KEPT), e[0])
        assertEquals(IndexEntry.Kind.REJECTED, e[2].kind)
        assertEquals("2026-12-07 12h46 - Rejet 1", e[2].name)
        assertEquals(1_570_800, e[2].startMs)
    }

    @Test
    fun ignoresAReportOfAnotherSession() {
        assertNull(SessionIndexFormat.fromReport(report.lineSequence(), "2026-12-07 13h53 - Session - partie 01"))
    }

    @Test
    fun linesRoundTrip() {
        val a = IndexEntry("2026-12-07 12h28 - Vague 1", 1200, 9800, IndexEntry.Kind.ADDED)
        assertEquals(listOf(a), SessionIndexFormat.parse(SessionIndexFormat.line(a) + "\nligne cassée\n"))
    }
}
