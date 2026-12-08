package com.surfcam.app.presentation

import android.content.Context
import com.surfcam.app.data.library.LibraryVideo
import com.surfcam.app.data.library.MyWaves
import com.surfcam.app.data.library.SessionIndexStore
import com.surfcam.app.domain.library.IndexEntry
import com.surfcam.app.domain.library.MediaInfo
import com.surfcam.app.domain.library.SessionGroup
import com.surfcam.app.domain.library.SessionGrouper
import com.surfcam.app.domain.naming.VideoNaming

/**
 * Une session telle que SurfCam 3 la montre : une seule carte, quel que soit le nombre de fichiers. Même découpage que la
 * bibliothèque (mêmes heures de début), pour que « Revoir et trier » ouvre exactement la même session.
 */
data class SessionSummary(
    val startMs: Long,
    val endMs: Long,
    /** La session filmée en entier (morceaux ou film recollé), ou null pour des vagues seules regroupées. */
    val group: SessionGroup?,
    /** Les vagues de la session : celles de son tri s'il existe, sinon toutes celles de sa plage horaire. */
    val waves: List<LibraryVideo>,
    /** Fichiers du film complet : morceaux, film recollé, témoin large. */
    val files: List<LibraryVideo>,
    /** Prénom → vagues, pour les vagues dont le surfeur est connu. */
    val surfers: Map<String, List<LibraryVideo>>,
) {
    val filmed: Boolean get() = group != null && (group.parts.isNotEmpty() || group.film != null)
    val unnamed: Int get() = waves.size - surfers.values.sumOf { it.size }
    val bytes: Long get() = (waves + files).distinctBy { it.key }.sumOf { it.sizeBytes }
    val onCard: Boolean get() = (waves + files).any { it.isExternal }
    val onPhone: Boolean get() = (waves + files).any { !it.isExternal }
}

object SessionCatalog {
    /** Plus de 20 minutes sans vague : c'est une autre session, le même jour (comme la bibliothèque). */
    private const val SESSION_GAP_MS = 20 * 60_000L

    /** À appeler hors du fil principal : lit l'index de chaque session. */
    fun build(context: Context, videos: List<LibraryVideo>): List<SessionSummary> {
        val playable = videos.filter { !it.pending && !VideoNaming.isWidePart(it.name) }
        val byKey = videos.associateBy { it.key }
        val byName = videos.associateBy { it.name.removeSuffix(".mp4") }
        val grouping = SessionGrouper.group(playable.map(::infoOf))
        val store = SessionIndexStore(context)
        val surferOf = try { MyWaves(context).allSurfers().mapValues { MyWaves.capitalized(it.value) } } catch (_: Exception) { emptyMap() }
        val wide = videos.filter { !it.pending && VideoNaming.isWidePart(it.name) }

        fun summary(start: Long, end: Long, group: SessionGroup?, waves: List<LibraryVideo>): SessionSummary {
            val files = if (group == null) emptyList() else {
                val own = group.parts.mapNotNull { byKey[it.key] } + listOfNotNull(group.film?.let { byKey[it.key] })
                val witness = wide.filter { w ->
                    val t = VideoNaming.widePartStart(w.name)?.toInstant()?.toEpochMilli() ?: return@filter false
                    t >= start - 60_000L && t <= end
                }
                (own + witness).distinctBy { it.key }
            }
            val named = waves.mapNotNull { v -> surferOf[v.name.removeSuffix(".mp4")]?.let { it to v } }
                .groupBy({ it.first }, { it.second })
            return SessionSummary(start, end, group, waves, files, named)
        }

        val recorded = grouping.sessions.filter { it.parts.isNotEmpty() || it.film != null }.map { g ->
            val chapters = g.waves.mapNotNull { byKey[it.key] }
            val index = try { store.read(indexKeyIn(videos, g)) } catch (_: Exception) { null }
            val waves = if (index == null) chapters else {
                index.filter { it.kind != IndexEntry.Kind.REJECTED }.sortedBy { it.startMs }.mapNotNull { byName[it.name] }.distinctBy { it.key }
            }
            summary(g.startMs, g.endMs, g, waves)
        }
        val loose = grouping.looseWaves.filter { it.kind == MediaInfo.Kind.WAVE }.sortedBy { it.startMs }
        val inferred = mutableListOf<MutableList<MediaInfo>>()
        for (w in loose) {
            val last = inferred.lastOrNull()?.last()
            if (last == null || w.startMs - last.endMs > SESSION_GAP_MS) inferred += mutableListOf(w) else inferred.last() += w
        }
        val looseSessions = inferred.map { g -> summary(g.first().startMs, g.last().endMs, null, g.mapNotNull { byKey[it.key] }) }
        return (recorded + looseSessions).filter { it.waves.isNotEmpty() || it.files.isNotEmpty() }.sortedByDescending { it.startMs }
    }

    /** Les films des vagues créés (Studio), du plus récent au plus ancien. */
    fun films(videos: List<LibraryVideo>): List<LibraryVideo> =
        videos.filter { !it.pending && (VideoNaming.parse(it.name)?.isMontage == true || it.name.contains("Film des vagues")) }
            .sortedByDescending { it.modifiedMs }
}
