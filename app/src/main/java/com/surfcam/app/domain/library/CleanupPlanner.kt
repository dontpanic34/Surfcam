package com.surfcam.app.domain.library

import com.surfcam.app.domain.naming.VideoNaming
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.roundToLong

/** Une vidéo vue par l'écran « Faire de la place » : ce qu'il faut pour la ranger, sans rien d'Android. */
data class CleanItem(
    val key: String,
    val name: String,
    /** Vrai pour la mémoire du téléphone, faux pour une carte ou une clé USB. */
    val onPhone: Boolean,
    val sizeBytes: Long,
    val durationMs: Long,
    val modifiedMs: Long,
)

/** Une session filmée : son film assemblé (s'il existe), ses morceaux de 2 minutes, et sa plage horaire. */
data class CleanSession(val startMs: Long, val endMs: Long, val filmKey: String?, val partKeys: List<String>)

/** Ce qu'on peut supprimer, rangé du plus sûr au plus engageant. Les vagues (« Vague N ») n'y figurent jamais. */
enum class CleanCategory {
    /** Même film des vagues créé plusieurs fois (même durée, même taille) : on garde le plus récent. */
    DUPLICATE_FILMS,
    /** Fichier du téléphone dont une copie identique (même nom, même taille) est déjà sur la carte. */
    ALREADY_ON_CARD,
    /** Morceaux de 2 minutes d'une session déjà recollée en un seul film complet. */
    MERGED_PARTS,
    /** Clips que l'appli a rangés en fausse alerte. */
    REJECTS,
    /** Témoin large (objectif principal), filmé en même temps que le téléobjectif. */
    WITNESS,
    /** Tous les films des vagues créés : ils se recréent à partir des vagues. */
    CREATED_FILMS,
}

data class CleanGroup(val category: CleanCategory, val items: List<CleanItem>) {
    val bytes: Long get() = items.sumOf { it.sizeBytes }
}

/** Une session entière (film, morceaux, témoin large) qu'on peut supprimer en gardant ses vagues. */
data class CleanSessionChoice(val startMs: Long, val endMs: Long, val items: List<CleanItem>) {
    val bytes: Long get() = items.sumOf { it.sizeBytes }
}

data class CleanupPlan(val groups: List<CleanGroup>, val sessions: List<CleanSessionChoice>)

object CleanupPlanner {

    /** Un film assemblé ne remplace ses morceaux que s'il en a presque toute la durée. */
    private const val COMPLETE_FILM_RATIO = 0.95

    /** Deux films sont le même s'ils ont la même durée à la seconde près et une taille à 3 % près. */
    private const val SAME_SIZE_RATIO = 0.03

    /** Le témoin d'une session commence au plus une minute avant elle (les noms sont à la minute près). */
    private const val WITNESS_MARGIN_MS = 60_000L

    fun isWave(name: String): Boolean {
        val p = VideoNaming.parse(name) ?: return false
        return !p.isSession && !p.isMontage && p.number > 0
    }

    fun isCreatedFilm(name: String): Boolean = VideoNaming.parse(name)?.isMontage == true || name.contains("Film des vagues")

    /**
     * Les films créés en double : même surfeur (ou aucun), même durée à la seconde, même taille à 3 % près. On garde le plus
     * récent de chaque groupe ; seuls les autres sont renvoyés. Les vagues ne sont jamais concernées.
     */
    fun duplicateFilms(items: List<CleanItem>): List<CleanItem> =
        items.filter { !isWave(it.name) && isCreatedFilm(it.name) }
            .groupBy { (VideoNaming.parse(it.name)?.label ?: "") to (it.durationMs / 1000.0).roundToLong() }.values.flatMap { same ->
                val newest = same.maxByOrNull { it.modifiedMs } ?: return@flatMap emptyList()
                same.filter { it !== newest && abs(it.sizeBytes - newest.sizeBytes) <= newest.sizeBytes * SAME_SIZE_RATIO }
            }

    fun plan(
        videos: List<CleanItem>,
        rejects: List<CleanItem>,
        sessions: List<CleanSession>,
        zone: ZoneId = ZoneId.systemDefault(),
    ): CleanupPlan {
        // Garde-fou : une vague ne peut jamais être proposée, quelle que soit la catégorie.
        val safe = videos.filter { !isWave(it.name) }
        val byKey = safe.associateBy { it.key }
        val groups = mutableListOf<CleanGroup>()

        groups += CleanGroup(CleanCategory.DUPLICATE_FILMS, duplicateFilms(safe))

        val onCard = safe.filter { !it.onPhone }.map { it.name to it.sizeBytes }.toSet()
        groups += CleanGroup(CleanCategory.ALREADY_ON_CARD, safe.filter { it.onPhone && (it.name to it.sizeBytes) in onCard })

        groups += CleanGroup(CleanCategory.MERGED_PARTS, sessions.flatMap { s ->
            val film = s.filmKey?.let { byKey[it] } ?: return@flatMap emptyList()
            val parts = s.partKeys.mapNotNull { byKey[it] }
            if (parts.isEmpty() || film.durationMs < parts.sumOf { it.durationMs } * COMPLETE_FILM_RATIO) emptyList() else parts
        })

        groups += CleanGroup(CleanCategory.REJECTS, rejects.filter { !isWave(it.name) })

        val witness = safe.filter { VideoNaming.isWidePart(it.name) }
        groups += CleanGroup(CleanCategory.WITNESS, witness)

        groups += CleanGroup(CleanCategory.CREATED_FILMS, safe.filter { isCreatedFilm(it.name) })

        val choices = sessions.map { s ->
            val own = (listOfNotNull(s.filmKey) + s.partKeys).mapNotNull { byKey[it] }
            val wide = witness.filter { w ->
                val t = VideoNaming.widePartStart(w.name, zone)?.toInstant()?.toEpochMilli() ?: return@filter false
                t >= s.startMs - WITNESS_MARGIN_MS && t <= s.endMs
            }
            CleanSessionChoice(s.startMs, s.endMs, (own + wide).distinctBy { it.key })
        }.filter { it.items.isNotEmpty() }.sortedBy { it.startMs }

        return CleanupPlan(groups.filter { it.items.isNotEmpty() }, choices)
    }
}
