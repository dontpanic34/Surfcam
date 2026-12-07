package com.surfcam.app.domain.library

/**
 * Où se trouve chaque vague dans le film complet d'une session, à la fraction de seconde près.
 *
 * Écrit pendant le tournage (un fichier par session, nommé comme sa partie 01). Pour les sessions plus anciennes, on le
 * reconstitue à partir du rapport de session (précision d'environ une demi-seconde).
 */
data class IndexEntry(
    /** Nom du fichier de la vague, sans « .mp4 ». */
    val name: String,
    /** Début et fin, en ms depuis le début de la session (première image de la partie 01). */
    val startMs: Long,
    val endMs: Long,
    val kind: Kind,
) {
    enum class Kind {
        /** Gardée par l'appli (ou récupérée par l'utilisateur). */
        KEPT,

        /** Vue puis rejetée par l'appli (fichier rangé dans « Vagues rejetées »). */
        REJECTED,

        /** Ajoutée à la main par l'utilisateur pendant la revue. */
        ADDED,
    }
}

object SessionIndexFormat {

    fun line(e: IndexEntry): String = "${e.name};${e.startMs};${e.endMs};${e.kind.name}"

    fun parse(text: String): List<IndexEntry> = text.lineSequence().mapNotNull { l ->
        val p = l.trim().split(';')
        if (p.size != 4) return@mapNotNull null
        val kind = runCatching { IndexEntry.Kind.valueOf(p[3]) }.getOrNull() ?: return@mapNotNull null
        val s = p[1].toLongOrNull() ?: return@mapNotNull null
        val e = p[2].toLongOrNull() ?: return@mapNotNull null
        IndexEntry(p[0], s, e, kind)
    }.toList()

    private val clock = Regex("""^(\d{2}):(\d{2}):(\d{2}(?:\.\d+)?)\s""")
    private val keptClip = Regex("""clip\s+enregistré : (.+?)\.mp4 \(([\d,.]+) s""")
    private val rejectedClip = Regex("""clip\s+rejeté \(fausse alerte\) mais gardé dans « Vagues rejetées » : (.+?) \(([\d,.]+) s""")

    /**
     * Reconstitue l'index depuis un rapport de session : la ligne « segment <partie 01> commence » donne l'heure du début, chaque
     * ligne « clip enregistré » / « rejeté … gardé » l'heure de la fin du clip et sa durée. Rend null si le rapport ne concerne pas
     * cette session.
     */
    fun fromReport(lines: Sequence<String>, firstPartName: String): List<IndexEntry>? {
        var t0: Double? = null
        val out = ArrayList<IndexEntry>()
        for (l in lines) {
            val c = clock.find(l) ?: continue
            val t = c.groupValues[1].toInt() * 3600.0 + c.groupValues[2].toInt() * 60.0 + c.groupValues[3].toDouble()
            if (t0 == null) {
                if ("segment $firstPartName commence" in l) t0 = t
                continue
            }
            val m = keptClip.find(l)?.let { it to IndexEntry.Kind.KEPT } ?: rejectedClip.find(l)?.let { it to IndexEntry.Kind.REJECTED } ?: continue
            val dur = m.first.groupValues[2].replace(',', '.').toDoubleOrNull() ?: continue
            var end = t - t0
            if (end < -43_200) end += 86_400.0 // passage de minuit
            val endMs = Math.round(end * 1000)
            out += IndexEntry(m.first.groupValues[1], (endMs - Math.round(dur * 1000)).coerceAtLeast(0), endMs, m.second)
        }
        return if (t0 == null) null else out
    }
}
