package com.surfcam.app.presentation

import android.graphics.Bitmap
import com.surfcam.app.data.library.FavoritesStore
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.surfcam.app.data.engine.SessionStats
import com.surfcam.app.data.engine.SessionStatsStore
import com.surfcam.app.data.learning.FeedbackRecord
import com.surfcam.app.data.learning.LearningRepository
import com.surfcam.app.data.library.LibraryVideo
import com.surfcam.app.data.library.SessionAssembler
import com.surfcam.app.service.OfflineAnalysis
import com.surfcam.app.data.library.VideoLibrary
import com.surfcam.app.data.reframe.PathStore
import com.surfcam.app.domain.library.MediaInfo
import com.surfcam.app.data.library.MyWaves
import com.surfcam.app.domain.library.SessionGroup
import com.surfcam.app.domain.library.SessionGrouper
import com.surfcam.app.domain.naming.VideoNaming
import com.surfcam.app.presentation.theme.SurfCamTheme
import com.surfcam.app.presentation.theme.SurfColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.TextStyle
import java.util.Locale

/** Une journée : le nombre de vidéos et leur taille, pour l'en-tête repliable. */
private data class DayGroup(val date: LocalDate, val count: Int, val sizeBytes: Long)

/** Ce que le lecteur doit jouer : une liste (morceaux d'une session, vagues…), par où commencer, et les chapitres du film. */
private class PlayRequest(
    val keys: List<String>,
    val startKey: String,
    val autoAdvance: Boolean = false,
    val chapters: List<Long> = emptyList(),
)

/** Le montage ouvert : les vagues proposées (dans l'ordre du temps) et son identité pour retenir les choix. */
private class MontageRequest(val id: String, val title: String, val keys: List<String>)

/**
 * Ouverture directe d'un sous-écran de la bibliothèque (SurfCam 3) : la revue d'une session, un film, le lecteur ou « Faire
 * de la place ». Quand ce sous-écran se ferme, la bibliothèque rend la main (onBack) au lieu d'afficher sa propre liste.
 */
sealed interface LibraryStart {
    /** Revue de la session filmée qui commence à [sessionStartMs] (même calcul que la bibliothèque). */
    data class Review(val sessionStartMs: Long) : LibraryStart
    data class Montage(val id: String, val title: String, val keys: List<String>) : LibraryStart
    data class Play(val keys: List<String>, val startKey: String, val autoAdvance: Boolean = false) : LibraryStart
    data object Cleanup : LibraryStart
}

/** Une session d'un jour : filmée en entier ([group] non nul) ou reconstituée à partir de vagues proches. */
private class DaySession(
    val startMs: Long,
    val endMs: Long,
    val waves: List<LibraryVideo>,
    val group: SessionGroup?,
    /** Clips tombés pendant la session mais absents de son tri (ni gardés, ni ajoutés) : anciens doubles, versions recadrées… */
    val others: List<LibraryVideo> = emptyList(),
)

/** Plus de 20 minutes sans vague : c'est une autre session, le même jour. */
private const val SESSION_GAP_MS = 20 * 60_000L

private fun dateOfMs(ms: Long): LocalDate = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).toLocalDate()

private fun clock(ms: Long): String {
    val t = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault())
    return "${t.hour} h ${"%02d".format(t.minute)}"
}

internal fun startOf(video: LibraryVideo): Long =
    VideoNaming.parse(video.name)?.dateTime?.toInstant()?.toEpochMilli() ?: (video.modifiedMs - video.durationMs)

internal fun infoOf(video: LibraryVideo): MediaInfo {
    val parsed = VideoNaming.parse(video.name)
    val kind = when {
        parsed?.isMontage == true || video.name.contains("Film des vagues") -> MediaInfo.Kind.MONTAGE
        parsed?.isFilm == true -> MediaInfo.Kind.FILM
        parsed?.isSession == true || video.isSession -> MediaInfo.Kind.PART
        else -> MediaInfo.Kind.WAVE
    }
    return MediaInfo(video.key, startOf(video), video.durationMs, kind, parsed?.number ?: 1)
}

/** Session filmée (morceaux ou film) dont cette vague est un chapitre, parmi toutes les vidéos. */
internal fun filmedSessionIn(all: List<LibraryVideo>, v: LibraryVideo): SessionGroup? =
    SessionGrouper.group(all.filter { !it.pending }.map(::infoOf)).sessions
        .firstOrNull { g -> (g.parts.isNotEmpty() || g.film != null) && g.waves.any { it.key == v.key } }

/**
 * Session filmée où ajuster ce clip : celle dont il est un chapitre, sinon (clip rejeté, qui n'en fait pas partie)
 * celle dont les heures le contiennent.
 */
internal fun adjustableSessionIn(all: List<LibraryVideo>, v: LibraryVideo): SessionGroup? {
    filmedSessionIn(all, v)?.let { return it }
    val t = VideoNaming.rejectStart(v.name)?.toInstant()?.toEpochMilli() ?: return null
    return SessionGrouper.group(all.filter { !it.pending }.map(::infoOf)).sessions
        .firstOrNull { g -> (g.parts.isNotEmpty() || g.film != null) && t >= g.startMs - 60_000 && t <= g.endMs }
}

/**
 * « Pas une vague » : range le clip dans les vagues rejetées (rien n'est supprimé), met à jour l'index de sa session et
 * note la correction. À appeler hors du fil principal. Rend le nouveau nom, ou null si le rangement a échoué.
 */
internal fun markNotWave(context: android.content.Context, library: VideoLibrary, v: LibraryVideo): String? {
    val all = library.list()
    val g = filmedSessionIn(all, v)
    val newName = library.demoteToReject(v) ?: return null
    val old = v.name.removeSuffix(".mp4")
    com.surfcam.app.data.library.MyWaves(context).rename(old, newName)
    val store = com.surfcam.app.data.library.SessionIndexStore(context)
    if (g != null) store.update(indexKeyIn(all, g), old, newName, com.surfcam.app.domain.library.IndexEntry.Kind.REJECTED)
    val day = java.text.SimpleDateFormat("yyyy-MM-dd", Locale.FRANCE).format(java.util.Date(startOf(v)))
    store.logCorrection(day, "lecteur · PAS UNE VAGUE · $old → $newName")
    return newName
}

/** Clé de l'index d'une session : nom de sa partie 01 (même recollée en un seul film). */
internal fun indexKeyIn(all: List<LibraryVideo>, g: SessionGroup): String {
    val byKey = all.associateBy { it.key }
    val first = g.parts.minByOrNull { it.partNumber }?.let { byKey[it.key] }
    return first?.name?.removeSuffix(".mp4") ?: (g.film?.let { byKey[it.key] }?.name?.removeSuffix(".mp4") + " - partie 01")
}

/**
 * « C'est une vague » sur un clip rejeté : il redevient un clip normal, et la session où il est tombé le compte désormais
 * comme gardé (sinon il disparaissait de la revue et du calendrier). L'appli retient qu'elle s'était trompée.
 * À appeler hors du fil principal. Rend le nouveau nom, ou null.
 */
internal fun markIsWave(context: android.content.Context, library: VideoLibrary, learning: LearningRepository, v: LibraryVideo): String? {
    val all = library.list()
    val g = adjustableSessionIn(all, v)
    val newName = library.promoteRejected(v) ?: return null
    val old = v.name.removeSuffix(".mp4")
    learning.markRecovered(v.name, newName)
    com.surfcam.app.data.library.MyWaves(context).rename(old, newName)
    com.surfcam.app.data.engine.SessionLog.recoveredReport(context, v.name, newName, v.durationMs / 1000f)
    val store = com.surfcam.app.data.library.SessionIndexStore(context)
    if (g != null) store.update(indexKeyIn(all, g), old, newName, com.surfcam.app.domain.library.IndexEntry.Kind.KEPT)
    val t = VideoNaming.rejectStart(v.name)?.toInstant()?.toEpochMilli() ?: v.modifiedMs
    store.logCorrection(java.text.SimpleDateFormat("yyyy-MM-dd", Locale.FRANCE).format(java.util.Date(t)), "rejets · C'EST UNE VAGUE · $old → $newName")
    return newName
}

private fun dayLabel(date: LocalDate): String {
    val today = LocalDate.now()
    val month = date.month.getDisplayName(TextStyle.FULL, Locale.FRANCE)
    return when (date) {
        today -> "Aujourd'hui · ${date.dayOfMonth} $month"
        today.minusDays(1) -> "Hier · ${date.dayOfMonth} $month"
        else -> "${date.dayOfMonth} $month ${date.year}"
    }
}

/**
 * Les vidéos enregistrées par l'app, rangées par jour. Une session est un film (ses morceaux de 2 minutes, assemblables
 * en un seul fichier) dont les vagues sont les chapitres, repérés par des traits sur une frise ; les vagues qui n'en font
 * pas partie sont listées seules.
 */
@Composable
fun LibraryScreen(
    library: VideoLibrary,
    learning: LearningRepository,
    sessionRunning: Boolean,
    onBack: () -> Unit,
    /** Nom (sans .mp4) d'une vague à ouvrir directement en ajustement, gardée ou rejetée. */
    adjustClip: String? = null,
    onAdjustClosed: () -> Unit = {},
    /** Sous-écran à ouvrir directement ; null = la bibliothèque complète, comme avant. */
    start: LibraryStart? = null,
) {
    var videos by remember { mutableStateOf<List<LibraryVideo>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }
    var toDelete by remember { mutableStateOf<List<LibraryVideo>?>(null) }
    var deleteText by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    // « Faire de la place » ouvert, et les fausses alertes qu'il propose (elles ne sont pas dans la liste principale).
    var cleanup by remember { mutableStateOf(start is LibraryStart.Cleanup) }
    var cleanupRejects by remember { mutableStateOf<List<LibraryVideo>>(emptyList()) }
    // Progression des copies et des assemblages en cours (0 à 1).
    val copying = remember { mutableStateMapOf<String, Float>() }
    val assembling = remember { mutableStateMapOf<Long, Float>() }
    val assemblers = remember { mutableMapOf<Long, com.surfcam.app.data.library.SessionMerger>() }
    var confirmMerge by remember { mutableStateOf<SessionGroup?>(null) }
    var pendingMerges by remember { mutableStateOf(emptyList<com.surfcam.app.data.library.SessionMerger.Pending>()) }
    LaunchedEffect(Unit) { pendingMerges = withContext(Dispatchers.IO) { com.surfcam.app.data.library.SessionMerger(context).pending() } }
    var message by remember { mutableStateOf<String?>(null) }
    var feedback by remember { mutableStateOf<Map<String, FeedbackRecord>>(emptyMap()) }
    // Fichiers qu'Android refuse de supprimer sans demander (créés par une autre version de l'appli, ou réinstallée).
    val systemDelete = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartIntentSenderForResult(),
    ) { result ->
        message = if (result.resultCode == android.app.Activity.RESULT_OK) "Supprimé." else "Suppression annulée : ces fichiers sont gardés."
        scope.launch { videos = withContext(Dispatchers.IO) { library.list() } }
    }
    var request by remember { mutableStateOf((start as? LibraryStart.Play)?.let { PlayRequest(it.keys, it.startKey, it.autoAdvance) }) }
    var montage by remember { mutableStateOf((start as? LibraryStart.Montage)?.let { MontageRequest(it.id, it.title, it.keys) }) }
    // Session ouverte en revue (heure de début), voir SessionReviewScreen.
    var review by remember { mutableStateOf((start as? LibraryStart.Review)?.sessionStartMs) }
    // Accueil en calendrier ; l'ancienne liste (recherche, filtres, sélection) reste accessible par « Liste détaillée ».
    var oldList by remember { mutableStateOf(false) }
    var reviewEdit by remember { mutableStateOf<String?>(null) }
    // Film des vagues d'où l'on venait avant d'aller ajuster une vague : on y revient en quittant la revue.
    var montageAfterReview by remember { mutableStateOf<MontageRequest?>(null) }
    var selectedDay by remember { mutableStateOf<LocalDate?>(null) }
    var shownMonth by remember { mutableStateOf<java.time.YearMonth?>(null) }
    val paths = remember { PathStore(context) }
    val statsStore = remember { SessionStatsStore(context) }
    var sessionStats by remember { mutableStateOf<List<SessionStats>>(emptyList()) }
    // Jours et sessions dont l'état est l'inverse de l'état par défaut (aujourd'hui ouvert ; chapitres repliés).
    val favStore = remember { FavoritesStore(context) }
    var favs by remember { mutableStateOf(favStore.all()) }
    // Recherche, filtres et sélection.
    var tab by remember { mutableStateOf("all") }
    var dayFilter by remember { mutableStateOf<LocalDate?>(null) }
    var judge by remember { mutableStateOf("all") }
    var favOnly by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var selecting by remember { mutableStateOf(false) }
    val chosen = remember { mutableStateListOf<String>() }
    val openChapters = remember { mutableStateListOf<Long>() }
    // Analyse d'une session déjà filmée (service d'arrière-plan) et confirmation avant de la lancer.
    val analysis by OfflineAnalysis.job.collectAsState()
    var confirmFind by remember { mutableStateOf<SessionGroup?>(null) }
    LaunchedEffect(analysis?.done) {
        val job = analysis
        if (job?.done == true) {
            message = job.result
            videos = withContext(Dispatchers.IO) { library.list() }
            OfflineAnalysis.dismiss()
        }
    }
    val picked = remember { mutableStateMapOf<Long, String>() }

    // Rafraîchi toutes les 3 s : une vidéo « en traitement » devient lisible sans rien faire.
    LaunchedEffect(Unit) {
        while (true) {
            videos = withContext(Dispatchers.IO) { library.list() }
            feedback = withContext(Dispatchers.IO) { learning.records().associateBy { it.clipName } }
            sessionStats = withContext(Dispatchers.IO) { statsStore.all() }
            loaded = true
            delay(3_000)
        }
    }

    /**
     * Supprime les vidéos. Celles qu'Android refuse (créées par une autre version de l'appli) passent par sa fenêtre de
     * confirmation au lieu d'échouer en silence et de réapparaître trois secondes plus tard.
     */
    fun deleteVideos(list: List<LibraryVideo>, done: String? = null) {
        val keys = list.map { it.key }.toSet()
        videos = videos.filter { it.key !in keys }
        scope.launch {
            val refused = withContext(Dispatchers.IO) {
                list.filter { v ->
                    val ok = library.delete(v)
                    if (ok) { learning.forget(v.name); paths.delete(v.name) }
                    !ok
                }
            }
            if (refused.isNotEmpty()) {
                try {
                    val sender = android.provider.MediaStore.createDeleteRequest(context.contentResolver, refused.map { it.uri }).intentSender
                    systemDelete.launch(androidx.activity.result.IntentSenderRequest.Builder(sender).build())
                } catch (e: Exception) {
                    message = "${refused.size} fichier(s) n'ont pas pu être supprimés (${e.javaClass.simpleName})."
                }
            } else if (done != null) {
                message = done
            }
            videos = withContext(Dispatchers.IO) { library.list() }
        }
    }

    /** Recolle une session (ou reprend un recollage interrompu), en supprimant chaque morceau dès qu'il est recollé. */
    fun runMerge(key: Long, parts: List<LibraryVideo>, resume: com.surfcam.app.data.library.SessionMerger.Pending?) {
        val merger = com.surfcam.app.data.library.SessionMerger(context)
        assemblers[key] = merger
        assembling[key] = 0f
        message = null
        scope.launch {
            val result = withContext(Dispatchers.IO) { merger.merge(parts, resume) { done, total -> assembling[key] = done.toFloat() / total } }
            assembling.remove(key)
            assemblers.remove(key)
            videos = withContext(Dispatchers.IO) { library.list() }
            pendingMerges = withContext(Dispatchers.IO) { com.surfcam.app.data.library.SessionMerger(context).pending() }
            message = result.error ?: ("Session recollée en un seul fichier : ${result.filmName}." +
                if (result.notDeleted > 0) " ${result.notDeleted} morceau(x) n'ont pas pu être supprimés : supprime-les depuis la session." else " Les morceaux ont été supprimés au fur et à mesure.")
        }
    }

    val byKey = videos.associateBy { it.key }
    // Le témoin large n'est ni une vague ni un morceau de session : il ne doit pas apparaître comme « autre clip ».
    val playable = videos.filter { !it.pending && !VideoNaming.isWidePart(it.name) }
    val grouping = SessionGrouper.group(playable.map(::infoOf))
    val freeBytes = remember(videos.size) { try { android.os.StatFs(android.os.Environment.getExternalStorageDirectory().path).availableBytes } catch (_: Exception) { 0L } }

    /** La session filmée (morceaux ou film) dont cette vague est un chapitre, s'il y en a une. */
    fun filmedSessionOf(v: LibraryVideo): SessionGroup? =
        grouping.sessions.firstOrNull { g -> (g.parts.isNotEmpty() || g.film != null) && g.waves.any { it.key == v.key } }

    /** Clé de l'index d'une session : nom de sa partie 01 (même recollée en un seul film). */
    fun indexKeyOf(g: SessionGroup): String {
        val first = g.parts.minByOrNull { it.partNumber }?.let { byKey[it.key] }
        return first?.name?.removeSuffix(".mp4") ?: (g.film?.let { byKey[it.key] }?.name?.removeSuffix(".mp4") + " - partie 01")
    }

    // Ouverture directe en ajustement d'une vague (depuis « Trier les vagues ») : on retourne là-bas en quittant la revue.
    var adjustFromOutside by remember { mutableStateOf(false) }
    // Grille « Qui surfe ? » (ex « Trier les vagues ») ouverte depuis une session, et retour vers elle après un ajustement.
    var whoGrid by remember { mutableStateOf<String?>(null) }
    var adjustFromGrid by remember { mutableStateOf(false) }
    whoGrid?.let { gridDay ->
        MyWavesScreen(library = library, learning = learning, startDay = gridDay, onBack = { whoGrid = null }, onAdjust = { name ->
            scope.launch {
                val found = withContext(Dispatchers.IO) {
                    val all = library.list()
                    val v = (all + library.listRejected()).firstOrNull { it.name.removeSuffix(".mp4") == name }
                    v?.let { adjustableSessionIn(all, it) }
                }
                if (found != null) {
                    whoGrid = null
                    reviewEdit = name
                    review = found.startMs
                    adjustFromGrid = true
                }
            }
        })
        return
    }
    var adjustHandled by remember { mutableStateOf(false) }
    LaunchedEffect(adjustClip, loaded) {
        if (adjustClip == null || adjustHandled || !loaded) return@LaunchedEffect
        adjustHandled = true
        val found = withContext(Dispatchers.IO) {
            val all = library.list()
            val v = (all + library.listRejected()).firstOrNull { it.name.removeSuffix(".mp4") == adjustClip }
            v?.let { adjustableSessionIn(all, it) }
        }
        if (found != null) {
            reviewEdit = adjustClip
            review = found.startMs
            adjustFromOutside = true
        } else onAdjustClosed()
    }

    // Ouverture directe (SurfCam 3) : on attend la liste des vidéos avant d'ouvrir le sous-écran, puis on rend la main dès
    // qu'il est refermé.
    if (start != null) {
        LaunchedEffect(Unit) {
            if (start is LibraryStart.Cleanup) cleanupRejects = withContext(Dispatchers.IO) { library.listRejected() }
        }
        val subOpen = request != null || montage != null || review != null || cleanup || montageAfterReview != null
        LaunchedEffect(subOpen, loaded) { if (loaded && !subOpen) onBack() }
        if (!loaded || !subOpen) {
            SurfCamTheme {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text("Chargement…", color = SurfColors.Muted) }
                }
            }
            return
        }
    }

    val current = request
    if (current != null) {
        val list = current.keys.mapNotNull { byKey[it] }
        val start = list.indexOfFirst { it.key == current.startKey }
        if (list.isNotEmpty() && start >= 0) {
            PlayerScreen(
                videos = list,
                startIndex = start,
                library = library,
                learning = learning,
                autoAdvance = current.autoAdvance,
                chapters = current.chapters,
                onDelete = { video ->
                    val at = list.indexOfFirst { it.key == video.key }
                    val neighbour = list.getOrNull(at + 1) ?: list.getOrNull(at - 1)
                    deleteVideos(listOf(video))
                    request = neighbour?.let { n -> PlayRequest(current.keys.filter { it != video.key }, n.key, current.autoAdvance, current.chapters) }
                },
                onBack = { request = null },
                canAdjust = { v -> filmedSessionOf(v) != null },
                onAdjust = { v ->
                    filmedSessionOf(v)?.let { g ->
                        reviewEdit = v.name.removeSuffix(".mp4")
                        request = null
                        // Le film des vagues passe avant la revue à l'affichage : on le met de côté le temps d'ajuster.
                        montageAfterReview = montage
                        montage = null
                        review = g.startMs
                    }
                },
                onNotWave = { v ->
                    val at = list.indexOfFirst { it.key == v.key }
                    val neighbour = list.getOrNull(at + 1) ?: list.getOrNull(at - 1)
                    scope.launch {
                        val newName = withContext(Dispatchers.IO) { markNotWave(context, library, v) }
                        if (newName == null) { message = "Impossible de ranger cette vague."; return@launch }
                        videos = withContext(Dispatchers.IO) { library.list() }
                        message = "Rangée dans « Vagues rejetées » (rien n'est supprimé)."
                        request = neighbour?.let { n -> PlayRequest(current.keys.filter { it != v.key }, n.key, current.autoAdvance, current.chapters) }
                    }
                },
            )
            return
        }
        request = null
    }

    if (cleanup) {
        fun clean(v: LibraryVideo) = com.surfcam.app.domain.library.CleanItem(v.key, v.name, !v.isExternal, v.sizeBytes, v.durationMs, v.modifiedMs)
        val plan = remember(videos, cleanupRejects) {
            com.surfcam.app.domain.library.CleanupPlanner.plan(
                videos.filter { !it.pending }.map(::clean),
                cleanupRejects.filter { !it.pending }.map(::clean),
                grouping.sessions.filter { it.parts.isNotEmpty() || it.film != null }.map { g ->
                    com.surfcam.app.domain.library.CleanSession(g.startMs, g.endMs, g.film?.key, g.parts.map { it.key })
                },
            )
        }
        CleanupScreen(
            plan = plan,
            phoneFreeBytes = freeBytes,
            videosBytes = videos.sumOf { it.sizeBytes } + cleanupRejects.sumOf { it.sizeBytes },
            onDelete = { chosenItems ->
                val all = (videos + cleanupRejects).associateBy { it.key }
                val list = chosenItems.mapNotNull { all[it.key] }
                val bytes = list.sumOf { it.sizeBytes }
                cleanupRejects = cleanupRejects.filter { r -> list.none { it.key == r.key } }
                deleteVideos(list, "${formatSize(bytes)} libérés.")
                cleanup = false
            },
            onBack = { cleanup = false },
        )
        return
    }

    val activeMontage = montage
    if (activeMontage != null) {
        // Une vague ajustée entre-temps est remplacée par sa nouvelle version.
        val byName = videos.associateBy { it.name.removeSuffix(".mp4") }
        val waves = activeMontage.keys.mapNotNull { k ->
            com.surfcam.app.data.library.ClipReplacements.replacementOfKey(k)?.let { byName[it] } ?: byKey[k]
        }.distinctBy { it.key }
        MontageScreen(
            title = activeMontage.title,
            montageId = activeMontage.id,
            waves = waves,
            onPreview = { list -> request = PlayRequest(list.map { it.key }, list.first().key, autoAdvance = true) },
            onPlay = { list, v -> request = PlayRequest(list.map { it.key }, v.key) },
            onExported = { message = it; scope.launch { videos = withContext(Dispatchers.IO) { library.list() } } },
            onBack = { montage = null },
        )
        return
    }

    val reviewGroup = review?.let { r -> grouping.sessions.firstOrNull { it.startMs == r } }
    // Session demandée introuvable (supprimée entre-temps) : on referme au lieu d'afficher la bibliothèque.
    if (start != null && review != null && reviewGroup == null && montage == null && request == null) {
        LaunchedEffect(review) { review = null }
    }
    if (reviewGroup != null) {
        val pieces = reviewGroup.parts.sortedBy { it.partNumber }.mapNotNull { byKey[it.key] }
        val film = reviewGroup.film?.let { byKey[it.key] }
        val parts = pieces.ifEmpty { listOfNotNull(film) }
        if (parts.isNotEmpty()) {
            ReviewStudioScreen(
                title = "Session ${clock(reviewGroup.startMs)} → ${clock(reviewGroup.endMs)}",
                parts = parts,
                indexKey = if (pieces.isNotEmpty()) pieces.first().name.removeSuffix(".mp4") else film!!.name.removeSuffix(".mp4") + " - partie 01",
                sessionStartMs = reviewGroup.startMs,
                fallback = { _, rejected ->
                    // Session sans index ni rapport : positions d'après les noms (à la minute près).
                    reviewGroup.waves.mapNotNull { w ->
                        byKey[w.key]?.let { v ->
                            val at = reviewGroup.offsetOf(w)
                            com.surfcam.app.domain.library.IndexEntry(v.name.removeSuffix(".mp4"), at, at + w.durationMs, com.surfcam.app.domain.library.IndexEntry.Kind.KEPT)
                        }
                    } + rejected.mapNotNull { v ->
                        val t = VideoNaming.rejectStart(v.name)?.toInstant()?.toEpochMilli() ?: return@mapNotNull null
                        if (t < reviewGroup.startMs || t > reviewGroup.endMs) return@mapNotNull null
                        val at = t - reviewGroup.startMs
                        com.surfcam.app.domain.library.IndexEntry(v.name.removeSuffix(".mp4"), at, at + v.durationMs, com.surfcam.app.domain.library.IndexEntry.Kind.REJECTED)
                    }
                },
                onMontage = { title, list ->
                    scope.launch {
                        videos = withContext(Dispatchers.IO) { library.list() }
                        montage = MontageRequest("revue-${reviewGroup.startMs}-${title.hashCode()}", title, list.map { it.key })
                    }
                },
                onBack = {
                    review = null
                    reviewEdit = null
                    if (adjustFromOutside) { adjustFromOutside = false; onAdjustClosed(); return@ReviewStudioScreen }
                    if (adjustFromGrid) { adjustFromGrid = false; whoGrid = dateOfMs(reviewGroup.startMs).toString(); return@ReviewStudioScreen }
                    montage = montageAfterReview
                    montageAfterReview = null
                    scope.launch { videos = withContext(Dispatchers.IO) { library.list() } }
                },
                editWave = reviewEdit,
                onEditConsumed = { reviewEdit = null },
            )
            return
        }
        review = null
    }
    // Ouverture directe : rien d'autre à montrer (vidéo ou session disparue) ; on referme sans afficher la bibliothèque.
    if (start != null) {
        SurfCamTheme { Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {} }
        return
    }

    // Toutes les vagues (chapitres de session ou vagues seules), les films de vagues et les sessions.
    val sessionOfWave = HashMap<String, String>()
    grouping.sessions.forEach { g -> g.waves.forEach { sessionOfWave[it.key] = clock(g.startMs) } }
    val waveInfos = grouping.sessions.flatMap { it.waves } + grouping.looseWaves.filter { it.kind == MediaInfo.Kind.WAVE }
    val montageInfos = grouping.looseWaves.filter { it.kind == MediaInfo.Kind.MONTAGE }
    val allDates = (grouping.sessions.map { dateOfMs(it.startMs) } + waveInfos.map { dateOfMs(it.startMs) } + montageInfos.map { dateOfMs(it.startMs) })
        .distinct().sortedDescending()
    val q = query.trim().lowercase()
    val waveOnlyFilter = judge != "all" || favOnly

    // Une même vague peut appartenir à deux sessions (deux départs dans la même minute, 16/12) : une seule fois dans la liste.
    val shownWaves = waveInfos.distinctBy { it.key }.mapNotNull { info -> byKey[info.key]?.let { info to it } }
        .filter { (info, v) ->
            (dayFilter == null || dateOfMs(info.startMs) == dayFilter) &&
                (!favOnly || v.name in favs) &&
                (judge == "all" || when (judge) {
                    "good" -> feedback[v.name]?.good == true
                    "bad" -> feedback[v.name]?.good == false
                    else -> feedback[v.name]?.good == null
                }) &&
                (q.isEmpty() || "${VideoNaming.shortTitle(v.name)} ${clock(info.startMs)} ${v.name}".lowercase().contains(q))
        }
        .sortedByDescending { it.first.startMs }
    val shownMontages = if (waveOnlyFilter) emptyList() else montageInfos.distinctBy { it.key }.mapNotNull { info -> byKey[info.key]?.let { info to it } }
        .filter { (info, v) ->
            (dayFilter == null || dateOfMs(info.startMs) == dayFilter) &&
                (q.isEmpty() || "${VideoNaming.shortTitle(v.name)} ${clock(info.startMs)}".lowercase().contains(q))
        }
        .sortedByDescending { it.first.startMs }
    val shownSessions = if (waveOnlyFilter) emptyList() else grouping.sessions.filter { g ->
        (dayFilter == null || dateOfMs(g.startMs) == dayFilter) &&
            (q.isEmpty() || "session ${clock(g.startMs)} ${clock(g.endMs)}".lowercase().contains(q))
    }
    val showFilms = (tab == "all" || tab == "film") && shownMontages.isNotEmpty()
    val showSessions = (tab == "all" || tab == "session") && shownSessions.isNotEmpty()
    val showWaves = (tab == "all" || tab == "wave") && shownWaves.isNotEmpty()
    val tipSession = grouping.sessions.firstOrNull { it.film != null && it.parts.isNotEmpty() }

    @Composable
    fun SessionItem(group: SessionGroup) {
        val partVideos = group.parts.mapNotNull { byKey[it.key] }
        val filmVideo = group.film?.let { byKey[it.key] }
        val waveVideos = group.waves.mapNotNull { byKey[it.key] }
        SessionCard(
            library = library,
            group = group,
            parts = partVideos,
            film = filmVideo,
            waves = waveVideos,
            feedback = feedback,
            battery = statsStore.forSession(group.startMs, sessionStats),
            chaptersOpen = group.startMs in openChapters,
            pickedKey = picked[group.startMs],
            progress = assembling[group.startMs],
            onToggleChapters = { if (group.startMs in openChapters) openChapters.remove(group.startMs) else openChapters.add(group.startMs) },
            onPick = { key -> if (picked[group.startMs] == key) picked.remove(group.startMs) else picked[group.startMs] = key },
            onMontage = {
                montage = MontageRequest("session-${group.startMs}", "Session ${clock(group.startMs)} → ${clock(group.endMs)}", waveVideos.map { it.key })
            },
            onPlayWave = { w -> request = PlayRequest(waveVideos.map { it.key }, w.key) },
            onPlay = {
                if (partVideos.isNotEmpty() || filmVideo?.let { VideoNaming.parse(it.name)?.isFilm } == true) {
                    review = group.startMs
                    return@SessionCard
                }
                val chapters = group.waves.map { group.offsetOf(it) }
                request = if (filmVideo != null) {
                    PlayRequest(listOf(filmVideo.key), filmVideo.key, chapters = chapters)
                } else {
                    PlayRequest(partVideos.map { it.key }, partVideos.first().key, autoAdvance = true)
                }
            },
            onAssemble = { confirmMerge = group },
            onCancelAssemble = { assemblers[group.startMs]?.cancelled = true },
            canFindWaves = !OfflineAnalysis.running && !sessionRunning,
            onFindWaves = { confirmFind = group },
            onDeleteParts = {
                deleteText = "Supprimer les ${partVideos.size} morceaux de 2 minutes ? Le film assemblé est conservé."
                toDelete = partVideos
            },
            onDeleteSession = {
                deleteText = "Supprimer la session (film et ${partVideos.size} morceaux) ? Les vagues sont conservées."
                toDelete = partVideos + listOfNotNull(filmVideo)
            },
        )
    }

    // ---------------------------------------------------------------------------------------------------------------------
    // Accueil en calendrier : les jours filmés, les sessions du jour choisi, et les surfeurs.
    // ---------------------------------------------------------------------------------------------------------------------
    val myWaves = remember { MyWaves(context) }
    val surferNames = remember(videos) { myWaves.names() }
    val surferOfClip = remember(videos) { myWaves.allSurfers().mapValues { MyWaves.capitalized(it.value) } }
    fun surferOfVideo(v: LibraryVideo): String? = surferOfClip[v.name.removeSuffix(".mp4")]

    // Pour chaque session filmée qui a un tri (index) : les vagues gardées ou ajoutées, et les autres clips de la plage horaire.
    val sortedBySession by produceState(emptyMap<Long, Pair<List<String>, Set<String>>>(), videos.size, videos.sumOf { it.name.hashCode().toLong() }) {
        value = withContext(Dispatchers.IO) {
            val store = com.surfcam.app.data.library.SessionIndexStore(context)
            grouping.sessions.filter { it.parts.isNotEmpty() || it.film != null }.mapNotNull { g ->
                val idx = try { store.read(indexKeyOf(g)) } catch (_: Exception) { null } ?: return@mapNotNull null
                val kept = idx.filter { it.kind != com.surfcam.app.domain.library.IndexEntry.Kind.REJECTED }.sortedBy { it.startMs }.map { it.name }
                g.startMs to (kept to kept.toSet())
            }.toMap()
        }
    }
    val videoByName = remember(videos) { videos.associateBy { it.name.removeSuffix(".mp4") } }

    /** Vagues d'une session filmée : celles de son tri s'il existe, sinon toutes celles de sa plage horaire. */
    fun wavesOf(g: SessionGroup): Pair<List<LibraryVideo>, List<LibraryVideo>> {
        val chapters = g.waves.mapNotNull { byKey[it.key] }
        val sorted = sortedBySession[g.startMs] ?: return chapters to emptyList()
        val kept = sorted.first.mapNotNull { videoByName[it] }.distinctBy { it.key }
        return kept to chapters.filter { it.name.removeSuffix(".mp4") !in sorted.second }
    }

    /** Les sessions d'un jour : celles filmées en entier, et les vagues seules regroupées (plus de 20 min d'écart = autre session). */
    fun sessionsOf(day: LocalDate): List<DaySession> {
        val recorded = grouping.sessions.filter { dateOfMs(it.startMs) == day }
            .map { g -> val (kept, others) = wavesOf(g); DaySession(g.startMs, g.endMs, kept, g, others) }
        val loose = grouping.looseWaves.filter { it.kind == MediaInfo.Kind.WAVE && dateOfMs(it.startMs) == day }.sortedBy { it.startMs }
        val inferred = mutableListOf<MutableList<MediaInfo>>()
        for (w in loose) {
            val last = inferred.lastOrNull()?.last()
            if (last == null || w.startMs - last.endMs > SESSION_GAP_MS) inferred += mutableListOf(w) else inferred.last() += w
        }
        return (recorded + inferred.map { g -> DaySession(g.first().startMs, g.last().endMs, g.mapNotNull { byKey[it.key] }, null) })
            .sortedBy { it.startMs }
    }

    val wavesPerDay: Map<LocalDate, Int> = remember(videos, sortedBySession) {
        val m = HashMap<LocalDate, Int>()
        grouping.sessions.forEach { g -> m.merge(dateOfMs(g.startMs), wavesOf(g).first.size, Int::plus) }
        grouping.looseWaves.filter { it.kind == MediaInfo.Kind.WAVE }.forEach { w -> m.merge(dateOfMs(w.startMs), 1, Int::plus) }
        m
    }

    @Composable
    fun SurferChip(name: String, count: Int, onClick: () -> Unit) {
        Text(
            "▶ $name · $count", color = Color.Black, fontSize = 13.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.clip(RoundedCornerShape(14.dp)).background(surferColor(name)).clickable(onClick = onClick)
                .padding(horizontal = 10.dp, vertical = 6.dp),
        )
    }

    @Composable
    fun DaySessionCard(s: DaySession) {
        val g = s.group
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.surfaceVariant).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("${clock(s.startMs)} → ${clock(s.endMs)}", color = SurfColors.Foam, fontSize = 18.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                Text(
                    if (g != null && (g.parts.isNotEmpty() || g.film != null)) "session filmée" else "vagues seules",
                    color = SurfColors.Muted, fontSize = 12.sp,
                )
            }
            Text("${s.waves.size} vague${if (s.waves.size > 1) "s" else ""}", color = SurfColors.Muted, fontSize = 13.sp)
            val bySurfer = s.waves.groupBy { surferOfVideo(it) }.filterKeys { it != null }.toList().sortedByDescending { it.second.size }
            if (s.waves.isNotEmpty()) {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    bySurfer.forEach { (name, list) ->
                        SurferChip(name!!, list.size) {
                            montage = MontageRequest("jour-${s.startMs}-$name", "Film de $name · ${clock(s.startMs)}", list.sortedBy { startOf(it) }.map { it.key })
                        }
                    }
                    val unnamed = s.waves.count { surferOfVideo(it) == null }
                    Text(
                        if (unnamed > 0) "Qui surfe ? · $unnamed sans nom" else "Qui surfe ?", color = SurfColors.Aqua, fontSize = 13.sp, fontWeight = FontWeight.Bold,
                        modifier = Modifier.clip(RoundedCornerShape(14.dp)).border(1.dp, SurfColors.Aqua, RoundedCornerShape(14.dp))
                            .clickable { whoGrid = dateOfMs(s.startMs).toString() }.padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                    Text(
                        "▶ Toutes · ${s.waves.size}", color = SurfColors.Foam, fontSize = 13.sp,
                        modifier = Modifier.clip(RoundedCornerShape(14.dp)).border(1.dp, Color(0xFF2D4252), RoundedCornerShape(14.dp))
                            .clickable { montage = MontageRequest("jour-${s.startMs}", "Session ${clock(s.startMs)} → ${clock(s.endMs)}", s.waves.sortedBy { startOf(it) }.map { it.key }) }
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (g != null && (g.parts.isNotEmpty() || g.film != null)) {
                    Button(onClick = { review = g.startMs }) { Text("Ouvrir la session") }
                    Box {
                        var menu by remember { mutableStateOf(false) }
                        TextButton(onClick = { menu = true }) { Text("⋯", fontSize = 20.sp, color = SurfColors.Foam) }
                        androidx.compose.material3.DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            if (g.parts.size > 1 && assembling[g.startMs] == null) androidx.compose.material3.DropdownMenuItem(
                                text = { Text("Recoller en 1 fichier") }, enabled = !sessionRunning,
                                onClick = { menu = false; confirmMerge = g },
                            )
                            androidx.compose.material3.DropdownMenuItem(
                                text = { Text("Retrouver les vagues (réanalyser)") }, enabled = !OfflineAnalysis.running && !sessionRunning,
                                onClick = { menu = false; confirmFind = g },
                            )
                            // Le film entier de la session (morceaux, film recollé, témoin large) ; les vagues restent.
                            val wide = videos.filter { w ->
                                val t = VideoNaming.widePartStart(w.name)?.toInstant()?.toEpochMilli() ?: return@filter false
                                t >= g.startMs - 60_000L && t <= g.endMs
                            }
                            val sessionFiles = (g.parts.mapNotNull { byKey[it.key] } + listOfNotNull(g.film?.let { byKey[it.key] }) + wide).distinctBy { it.key }
                            if (sessionFiles.isNotEmpty()) androidx.compose.material3.DropdownMenuItem(
                                text = { Text("Supprimer le film de la session · ${formatSize(sessionFiles.sumOf { it.sizeBytes })}", color = SurfColors.Alert) },
                                enabled = !sessionRunning,
                                onClick = {
                                    menu = false
                                    deleteText = "Supprimer le film complet de la session ${clock(g.startMs)} → ${clock(g.endMs)} " +
                                        "(${sessionFiles.size} fichiers, ${formatSize(sessionFiles.sumOf { it.sizeBytes })}) ? " +
                                        "Tes ${s.waves.size} vagues sont gardées, mais tu ne pourras plus y chercher une vague ratée."
                                    toDelete = sessionFiles
                                },
                            )
                        }
                    }
                } else if (s.waves.isNotEmpty()) {
                    Button(onClick = { request = PlayRequest(s.waves.sortedBy { startOf(it) }.map { it.key }, s.waves.minBy { startOf(it) }.key, autoAdvance = true) }) {
                        Text("Voir les vagues")
                    }
                }
            }
            if (s.others.isNotEmpty()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "${s.others.size} autre${if (s.others.size > 1) "s" else ""} clip${if (s.others.size > 1) "s" else ""} de cette heure-là ne sont pas dans ton tri",
                        color = SurfColors.Muted, fontSize = 12.sp, modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = { request = PlayRequest(s.others.sortedBy { startOf(it) }.map { it.key }, s.others.minBy { startOf(it) }.key) }) {
                        Text("Les voir", fontSize = 12.sp)
                    }
                }
            }
            g?.let { assembling[it.startMs] }?.let { p ->
                Text("Recollage : ${(p * 100).toInt()} % (garde l'écran allumé)", color = SurfColors.Muted, fontSize = 12.sp)
            }
        }
    }

    @Composable
    fun CalendarHome() {
        val days = wavesPerDay.keys + grouping.sessions.map { dateOfMs(it.startMs) }
        val latest = days.maxOrNull() ?: LocalDate.now()
        val day = selectedDay ?: latest
        val month = shownMonth ?: java.time.YearMonth.from(day)
        LazyColumn(
            verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.fillMaxSize(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 48.dp),
        ) {
            // Mes surfeurs : le film de chacun, tous jours confondus.
            item(key = "surfeurs") {
                val counts = surferNames.associateWith { n -> playable.filter { surferOfVideo(it).equals(n, ignoreCase = true) } }
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("MES SURFEURS", color = SurfColors.Muted, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    if (surferNames.isEmpty()) {
                        Text("Dans « Revoir la session », touche « Qui ? » sur une vague pour dire qui surfe.", color = SurfColors.Muted, fontSize = 12.sp)
                    }
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        counts.forEach { (name, list) ->
                            SurferChip(name, list.size) {
                                if (list.isNotEmpty()) montage = MontageRequest("surfeur-$name", "Film de $name", list.sortedBy { startOf(it) }.map { it.key })
                            }
                        }
                    }
                }
            }
            // Le mois.
            item(key = "mois") {
                Column(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.surfaceVariant).padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { shownMonth = month.minusMonths(1) }) { Text("‹", fontSize = 22.sp) }
                        Text(
                            month.month.getDisplayName(TextStyle.FULL, Locale.FRANCE).replaceFirstChar { it.titlecase(Locale.FRANCE) } + " ${month.year}",
                            color = SurfColors.Foam, fontSize = 17.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f),
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        )
                        TextButton(onClick = { shownMonth = month.plusMonths(1) }) { Text("›", fontSize = 22.sp) }
                    }
                    Row(Modifier.fillMaxWidth()) {
                        listOf("L", "M", "M", "J", "V", "S", "D").forEach {
                            Text(it, color = SurfColors.Muted, fontSize = 12.sp, modifier = Modifier.weight(1f), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                        }
                    }
                    val first = month.atDay(1)
                    val lead = first.dayOfWeek.value - 1
                    val cells = lead + month.lengthOfMonth()
                    for (week in 0 until (cells + 6) / 7) {
                        Row(Modifier.fillMaxWidth()) {
                            for (d in 0 until 7) {
                                val n = week * 7 + d - lead + 1
                                Box(Modifier.weight(1f).aspectRatio(1f).padding(2.dp), contentAlignment = Alignment.Center) {
                                    if (n in 1..month.lengthOfMonth()) {
                                        val date = month.atDay(n)
                                        val filmed = date in days
                                        val isSel = date == day
                                        Column(
                                            Modifier.fillMaxSize().clip(CircleShape)
                                                .background(if (filmed) SurfColors.Aqua.copy(alpha = if (isSel) 1f else 0.25f) else Color.Transparent)
                                                .border(if (date == LocalDate.now()) 1.dp else 0.dp, if (date == LocalDate.now()) SurfColors.Foam else Color.Transparent, CircleShape)
                                                .clickable(enabled = filmed) { selectedDay = date },
                                            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
                                        ) {
                                            Text("$n", color = if (isSel && filmed) SurfColors.OnAqua else if (filmed) SurfColors.Foam else SurfColors.Muted,
                                                fontSize = 14.sp, fontWeight = if (filmed) FontWeight.Bold else FontWeight.Normal)
                                            wavesPerDay[date]?.takeIf { it > 0 }?.let {
                                                Text("$it", color = if (isSel) SurfColors.OnAqua else SurfColors.Aqua, fontSize = 9.sp, lineHeight = 9.sp)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            // Les sessions du jour choisi.
            item(key = "jour") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(dayLabel(day).uppercase(Locale.FRANCE), color = SurfColors.Muted, fontSize = 12.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                }
            }
            val list = sessionsOf(day)
            if (list.isEmpty()) item(key = "rien") { Text("Rien de filmé ce jour-là.", color = SurfColors.Muted) }
            // Films des vagues créés ce jour-là (un seul fichier chacun).
            val films = playable.filter { it.name.contains("Film des vagues") && dateOfMs(startOf(it)) == day }.sortedBy { startOf(it) }
            if (films.isNotEmpty()) item(key = "films") {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("FILMS CRÉÉS", color = SurfColors.Muted, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    films.forEach { f ->
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surfaceVariant)
                                .clickable { request = PlayRequest(films.map { it.key }, f.key) }.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("▶ ${VideoNaming.shortTitle(f.name)} · ${clock(startOf(f))}", color = SurfColors.Foam, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                            Text(
                                "${f.durationMs / 60_000} min ${"%02d".format(f.durationMs / 1000 % 60)} s · ${formatSize(f.sizeBytes)}",
                                color = SurfColors.Muted, fontSize = 12.sp,
                            )
                            Text(
                                "✕", color = SurfColors.Muted, fontSize = 16.sp,
                                modifier = Modifier.padding(start = 6.dp).clip(CircleShape).clickable {
                                    deleteText = "Supprimer « ${VideoNaming.shortTitle(f.name)} » (${formatSize(f.sizeBytes)}) ? Les vagues sont gardées : tu pourras le recréer."
                                    toDelete = listOf(f)
                                }.padding(horizontal = 8.dp, vertical = 2.dp),
                            )
                        }
                    }
                }
            }
            itemsIndexed(list, key = { i, s -> "s-${s.startMs}-$i" }) { _, s -> DaySessionCard(s) }
        }
    }

    fun toggleChosen(key: String) {
        if (key in chosen) chosen.remove(key) else chosen.add(key)
    }

    SurfCamTheme {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                Column(Modifier.fillMaxSize().padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Box(
                            Modifier.size(40.dp).clip(CircleShape).border(1.dp, Color(0xFF2D4252), CircleShape)
                                .clickable { if (selecting) { selecting = false; chosen.clear() } else onBack() },
                            contentAlignment = Alignment.Center,
                        ) {
                            Canvas(Modifier.size(18.dp)) {
                                val t = SurfColors.Foam
                                drawLine(t, Offset(size.width * 0.85f, size.height * 0.5f), Offset(size.width * 0.15f, size.height * 0.5f), strokeWidth = 2.5.dp.toPx(), cap = StrokeCap.Round)
                                drawLine(t, Offset(size.width * 0.15f, size.height * 0.5f), Offset(size.width * 0.5f, size.height * 0.15f), strokeWidth = 2.5.dp.toPx(), cap = StrokeCap.Round)
                                drawLine(t, Offset(size.width * 0.15f, size.height * 0.5f), Offset(size.width * 0.5f, size.height * 0.85f), strokeWidth = 2.5.dp.toPx(), cap = StrokeCap.Round)
                            }
                        }
                        Column(Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("Mes vidéos", color = SurfColors.Foam, fontSize = 24.sp, fontWeight = FontWeight.ExtraBold, modifier = Modifier.weight(1f))
                            }
                            val shown = shownWaves.size + shownSessions.size + shownMontages.size
                            Text(
                                if (!oldList) "${formatSize(videos.sumOf { it.sizeBytes })} de vidéos" + (if (freeBytes > 0) " · ${formatSize(freeBytes)} libres" else "")
                                else if (shown == videos.size) "${videos.count { !it.pending }} vidéos" else "$shown sur ${videos.size}",
                                color = if (!oldList && freeBytes in 1 until 60_000_000_000L) SurfColors.Alert else SurfColors.Muted, fontSize = 12.sp,
                            )
                        }
                        if (!oldList && videos.isNotEmpty()) {
                            OutlinedButton(onClick = {
                                scope.launch {
                                    cleanupRejects = withContext(Dispatchers.IO) { library.listRejected() }
                                    cleanup = true
                                }
                            }) { Text("Faire de la place", fontSize = 13.sp) }
                        }
                    }
                    if (oldList) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        androidx.compose.material3.OutlinedTextField(
                            value = query,
                            onValueChange = { query = it },
                            singleLine = true,
                            placeholder = { Text("Chercher : « vague 19 », « 16 h »…", fontSize = 13.sp) },
                            shape = RoundedCornerShape(24.dp),
                            modifier = Modifier.weight(1f),
                        )
                        FilterPill(if (selecting) "Terminer" else "Sélectionner", selecting) {
                            selecting = !selecting
                            if (!selecting) chosen.clear()
                        }
                    }
                    val filtersActive = dayFilter != null || judge != "all" || favOnly
                    var showFilters by remember { mutableStateOf(false) }
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("all" to "Tout", "wave" to "Vagues", "session" to "Sessions", "film" to "Films").forEach { (id, label) ->
                            FilterPill(label, tab == id) { tab = id }
                        }
                        FilterPill((if (showFilters) "Filtres ▴" else "Filtres ▾") + if (filtersActive) " •" else "", filtersActive) { showFilters = !showFilters }
                    }
                    if (showFilters) {
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterPill("Tous les jours", dayFilter == null) { dayFilter = null }
                            allDates.forEach { d -> FilterPill(dayChipLabel(d), dayFilter == d) { dayFilter = if (dayFilter == d) null else d } }
                        }
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf("all" to "Toutes", "good" to "✓ Bonnes", "bad" to "✗ Fausses alertes", "none" to "Non jugées").forEach { (id, label) ->
                                FilterPill(label, judge == id) { judge = id }
                            }
                            FilterPill("★ Favoris", favOnly, highlight = true) { favOnly = !favOnly }
                        }
                    }
                    }

                    message?.let { Banner(it) }
                    pendingMerges.filter { p -> assemblers.isEmpty() }.forEach { p ->
                        Column(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surfaceVariant).padding(12.dp),
                        ) {
                            Text("Le recollage de « ${p.filmBase} » s'est arrêté avant la fin (${p.done.size}/${p.planned.size} morceaux). Rien n'est perdu.", fontSize = 13.sp)
                            TextButton(enabled = !sessionRunning, onClick = {
                                val names = p.planned.toSet()
                                runMerge(-1L, videos.filter { it.name.removeSuffix(".mp4") in names }, p)
                            }) { Text("Reprendre") }
                        }
                    }
                    assembling[-1L]?.let { Text("Recollage : ${(it * 100).toInt()} %", color = SurfColors.Muted, fontSize = 12.sp) }
                    analysis?.takeIf { !it.done }?.let { job ->
                        Column(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surfaceVariant).padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text("${job.phase} de la session ${job.title} : ${(job.progress * 100).toInt()} % · ${job.found} vague(s)", color = SurfColors.Foam, fontSize = 13.sp)
                            LinearProgressIndicator(progress = { job.progress }, modifier = Modifier.fillMaxWidth(), color = SurfColors.Aqua)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    job.etaMinutes()?.let { "Encore environ $it min · tu peux verrouiller l'écran" } ?: "Estimation du temps en cours…",
                                    color = SurfColors.Muted, fontSize = 12.sp, modifier = Modifier.weight(1f),
                                )
                                TextButton(onClick = { OfflineAnalysis.cancel() }) { Text("Annuler") }
                            }
                        }
                    }
                    val pendingCount = videos.count { it.pending }
                    if (pendingCount > 0) {
                        if (sessionRunning) {
                            Banner("Un fichier est en cours d'écriture : il sera lisible dès qu'il sera terminé.")
                        } else {
                            // Plus aucune session ne tourne : un fichier encore « en traitement » est resté incomplet (arrêt brutal).
                            Column(
                                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Color(0x33FF6B6B)).padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text("$pendingCount fichier(s) incomplet(s) : l'app s'est arrêtée pendant l'enregistrement, ils ne sont pas lisibles.", color = SurfColors.Foam, fontSize = 13.sp)
                                Button(
                                    onClick = {
                                        val broken = videos.filter { it.pending }
                                        scope.launch(Dispatchers.IO) { broken.forEach { library.delete(it) } }
                                        videos = videos.filter { !it.pending }
                                    },
                                    colors = ButtonDefaults.buttonColors(containerColor = SurfColors.Alert, contentColor = Color.White),
                                ) { Text("Supprimer ces fichiers") }
                            }
                        }
                    }
                    if (loaded && videos.isEmpty()) {
                        Text(
                            "Aucune vidéo pour l'instant. Elles apparaîtront ici dès que l'app aura enregistré un clip ou une session.",
                            color = SurfColors.Muted,
                        )
                    }

                    if (!oldList) CalendarHome() else LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 96.dp),
                    ) {
                        item(key = "storage") {
                            Column(
                                Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.surfaceVariant).padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text("${formatSize(videos.sumOf { it.sizeBytes })} de vidéos" + if (freeBytes > 0) " · ${formatSize(freeBytes)} libres sur le téléphone" else "", color = SurfColors.Muted, fontSize = 12.sp)
                                tipSession?.let {
                                    Text(
                                        "Astuce : le film de la session ${clock(it.startMs)} est assemblé, tu peux supprimer ses ${it.parts.size} morceaux (${formatSize(it.parts.mapNotNull { p -> byKey[p.key]?.sizeBytes }.sum())}).",
                                        color = SurfColors.Info, fontSize = 12.sp,
                                    )
                                }
                            }
                        }
                        if (loaded && !showFilms && !showSessions && !showWaves && videos.isNotEmpty()) {
                            item(key = "empty") {
                                Text("Aucune vidéo ne correspond. Retire un filtre ou change de jour.", color = SurfColors.Muted, modifier = Modifier.fillMaxWidth().padding(24.dp))
                            }
                        }
                        if (showFilms) {
                            item(key = "h-films") { SectionTitle("Films · ${shownMontages.size}") }
                            items(shownMontages, key = { it.first.key }) { (info, video) ->
                                MediaRow(
                                    library = library, video = video, kicker = "FILM DES VAGUES", kickerColor = SurfColors.Aqua,
                                    title = "${VideoNaming.shortTitle(video.name)} · ${clock(info.startMs)}",
                                    sub = "${formatSize(video.sizeBytes)}", record = null, favorite = null,
                                    selecting = selecting, selected = video.key in chosen, copyProgress = copying[video.key],
                                    onToggleFavorite = {},
                                    onCopy = { },
                                    onClick = { if (selecting) toggleChosen(video.key) else request = PlayRequest(listOf(video.key), video.key) },
                                    onLongClick = { selecting = true; if (video.key !in chosen) chosen.add(video.key) },
                                )
                            }
                        }
                        if (showSessions) {
                            item(key = "h-sessions") { SectionTitle("Sessions · ${shownSessions.size}") }
                            itemsIndexed(shownSessions, key = { i, g -> "session-${g.startMs}-$i" }) { _, group -> SessionItem(group) }
                        }
                        if (showWaves) {
                            item(key = "h-waves") { SectionTitle("Vagues · ${shownWaves.size}") }
                            items(shownWaves, key = { it.first.key }) { (info, video) ->
                                val label = sessionOfWave[video.key]
                                MediaRow(
                                    library = library, video = video,
                                    kicker = if (label != null) "VAGUE · SESSION $label" else "VAGUE SEULE", kickerColor = Color(0xFFFFD166),
                                    title = "${VideoNaming.shortTitle(video.name)} · ${clock(info.startMs)}",
                                    sub = "${formatDuration(video.durationMs)} · ${formatSize(video.sizeBytes)}" + if (video.isExternal) " · ${video.volumeLabel}" else "",
                                    record = feedback[video.name], favorite = video.name in favs,
                                    selecting = selecting, selected = video.key in chosen, copyProgress = copying[video.key],
                                    onToggleFavorite = { favs = favStore.toggle(video.name) },
                                    onCopy = {
                                        message = null
                                        copying[video.key] = 0f
                                        scope.launch {
                                            val ok = withContext(Dispatchers.IO) { library.copyToPhone(video) { copying[video.key] = it } }
                                            copying.remove(video.key)
                                            message = if (ok) "Copiée sur le téléphone : ${VideoNaming.shortTitle(video.name)}" else "La copie a échoué : ${VideoNaming.shortTitle(video.name)}"
                                        }
                                    },
                                    onClick = {
                                        if (selecting) toggleChosen(video.key)
                                        else request = PlayRequest(shownWaves.map { it.second.key }, video.key)
                                    },
                                    onLongClick = { selecting = true; if (video.key !in chosen) chosen.add(video.key) },
                                )
                            }
                        }
                    }
                }

                if (selecting) {
                    val chosenWaves = chosen.mapNotNull { byKey[it] }.filter { infoOf(it).kind == MediaInfo.Kind.WAVE }
                    Column(
                        Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant).padding(horizontal = 14.dp, vertical = 10.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("${chosen.size} choisie(s)", color = SurfColors.Muted, fontSize = 12.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                enabled = chosenWaves.size >= 2,
                                onClick = {
                                    val ordered = chosenWaves.sortedBy { startOf(it) }
                                    montage = MontageRequest("selection-${System.currentTimeMillis()}", "Sélection de ${ordered.size} vagues", ordered.map { it.key })
                                    selecting = false
                                    chosen.clear()
                                },
                            ) { Text("Créer un film", fontSize = 13.sp) }
                            OutlinedButton(
                                enabled = chosenWaves.isNotEmpty(),
                                onClick = { favs = favStore.addAll(chosenWaves.map { it.name }) },
                            ) { Text("★ Favoris", fontSize = 13.sp) }
                            OutlinedButton(
                                enabled = chosen.isNotEmpty(),
                                onClick = {
                                    val list = chosen.mapNotNull { byKey[it] }
                                    deleteText = "Supprimer ${list.size} vidéo(s) ? Elles seront définitivement supprimées du téléphone."
                                    toDelete = list
                                },
                            ) { Text("Supprimer", fontSize = 13.sp, color = SurfColors.Alert) }
                        }
                    }
                }
            }

            confirmMerge?.let { group ->
                val partVideos = group.parts.sortedBy { it.partNumber }.mapNotNull { byKey[it.key] }
                AlertDialog(
                    onDismissRequest = { confirmMerge = null },
                    title = { Text("Recoller en un seul fichier ?") },
                    text = {
                        Text(
                            "Les ${partVideos.size} morceaux de 2 minutes deviennent un seul film, sans place en plus : chaque morceau est supprimé dès " +
                                "qu'il est recollé. Rien n'est réencodé. Si le téléphone s'éteint en cours, le recollage reprend où il s'est arrêté. " +
                                "Garde l'écran allumé (quelques minutes).",
                        )
                    },
                    confirmButton = {
                        TextButton(enabled = !sessionRunning, onClick = { confirmMerge = null; runMerge(group.startMs, partVideos, null) }) { Text("Recoller") }
                    },
                    dismissButton = { TextButton(onClick = { confirmMerge = null }) { Text("Annuler") } },
                )
            }

            confirmFind?.let { group ->
                val partVideos = group.parts.mapNotNull { byKey[it.key] }
                val sources = if (partVideos.isNotEmpty()) partVideos else listOfNotNull(group.film?.let { byKey[it.key] })
                val minutes = (sources.sumOf { it.durationMs } / 60_000L).toInt().coerceAtLeast(1)
                AlertDialog(
                    onDismissRequest = { confirmFind = null },
                    title = { Text("Retrouver les vagues ?") },
                    text = {
                        Text(
                            "SurfCam regarde toute la session (${minutes} min) et crée un clip par vague trouvée, comme pendant l'enregistrement. " +
                                "Compte environ $minutes min d'analyse : branche le téléphone, tu peux verrouiller l'écran. " +
                                "Les vagues déjà enregistrées ne sont pas refaites.",
                        )
                    },
                    confirmButton = {
                        TextButton(onClick = {
                            val existing = group.waves.map { it.startMs to it.endMs }
                            OfflineAnalysis.start(context, sources, group.startMs, "${clock(group.startMs)} → ${clock(group.endMs)}", existing)
                            confirmFind = null
                        }) { Text("Lancer l'analyse") }
                    },
                    dismissButton = { TextButton(onClick = { confirmFind = null }) { Text("Annuler") } },
                )
            }

            toDelete?.let { list ->
                AlertDialog(
                    onDismissRequest = { toDelete = null },
                    title = { Text("Supprimer ?") },
                    text = { Text(deleteText) },
                    confirmButton = {
                        TextButton(onClick = {
                            deleteVideos(list)
                            chosen.clear()
                            selecting = false
                            toDelete = null
                        }) { Text("Supprimer", color = SurfColors.Alert) }
                    },
                    dismissButton = { TextButton(onClick = { toDelete = null }) { Text("Annuler") } },
                )
            }
        }
    }
}

@Composable
private fun FilterPill(text: String, selected: Boolean, highlight: Boolean = false, onClick: () -> Unit) {
    val bg = if (selected) (if (highlight) Color(0xFFFFD166) else SurfColors.Aqua) else Color.Transparent
    Text(
        text,
        color = if (selected) SurfColors.OnAqua else SurfColors.Muted,
        fontSize = 13.sp,
        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
        maxLines = 1,
        modifier = Modifier
            .clip(RoundedCornerShape(20.dp))
            .background(bg)
            .border(1.dp, if (selected) bg else Color(0xFF2D4252), RoundedCornerShape(20.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 9.dp),
    )
}

@Composable
private fun SectionTitle(text: String) {
    Text(text.uppercase(), color = SurfColors.Muted, fontSize = 12.sp, letterSpacing = 1.sp, modifier = Modifier.padding(start = 2.dp, top = 6.dp))
}

private fun dayChipLabel(date: LocalDate): String {
    val today = LocalDate.now()
    val month = date.month.getDisplayName(TextStyle.SHORT, Locale.FRANCE)
    return when (date) {
        today -> "Aujourd'hui · ${date.dayOfMonth} $month"
        today.minusDays(1) -> "Hier · ${date.dayOfMonth} $month"
        else -> "${date.dayOfMonth} $month ${date.year}"
    }
}

/** Une vidéo (vague ou film) en ligne : miniature avec durée, étiquette de type, titre avec l'heure, jugement et étoile. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun MediaRow(
    library: VideoLibrary,
    video: LibraryVideo,
    kicker: String,
    kickerColor: Color,
    title: String,
    sub: String,
    record: FeedbackRecord?,
    favorite: Boolean?,
    selecting: Boolean,
    selected: Boolean,
    copyProgress: Float?,
    onToggleFavorite: () -> Unit,
    onCopy: () -> Unit,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val thumbnail by produceState<Bitmap?>(null, video.id, video.pending) {
        value = if (video.pending) null else withContext(Dispatchers.IO) { library.thumbnail(video, 320, 180) }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(if (selected) Color(0xFF1B2D3B) else MaterialTheme.colorScheme.surfaceVariant)
            .then(if (selected) Modifier.border(1.dp, SurfColors.Aqua, RoundedCornerShape(14.dp)) else Modifier)
            .combinedClickable(enabled = !video.pending, onClick = onClick, onLongClick = onLongClick)
            .padding(8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(Modifier.width(120.dp).aspectRatio(16f / 9f).clip(RoundedCornerShape(10.dp)).background(Color.Black)) {
            thumbnail?.let { Image(it.asImageBitmap(), null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) }
            if (video.pending) {
                Text("En traitement…", color = SurfColors.Warn, fontSize = 11.sp, modifier = Modifier.align(Alignment.Center))
            } else {
                Text(
                    formatDuration(video.durationMs),
                    color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.align(Alignment.BottomEnd).padding(5.dp).clip(RoundedCornerShape(5.dp)).background(Color(0xA6000000)).padding(horizontal = 5.dp, vertical = 1.dp),
                )
            }
            if (selecting) {
                Text(
                    if (selected) "✓" else "",
                    color = SurfColors.OnAqua, fontSize = 13.sp, fontWeight = FontWeight.ExtraBold,
                    modifier = Modifier
                        .align(Alignment.TopStart).padding(6.dp).size(22.dp).clip(CircleShape)
                        .background(if (selected) SurfColors.Aqua else Color(0x59000000))
                        .border(2.dp, if (selected) SurfColors.Aqua else Color.White, CircleShape)
                        .wrapContentSize(Alignment.Center),
                )
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(kicker, color = kickerColor, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp, maxLines = 1)
            Text(title, color = SurfColors.Foam, fontWeight = FontWeight.Bold, fontSize = 15.sp, maxLines = 1)
            if (copyProgress != null) {
                Text("Copie : ${(copyProgress * 100).toInt()} %", color = SurfColors.Aqua, fontSize = 12.sp)
            } else {
                Text(sub, color = SurfColors.Muted, fontSize = 12.sp, maxLines = 1)
            }
            if (video.isExternal && !video.pending && copyProgress == null) {
                Text("Copier sur le téléphone", color = SurfColors.Info, fontSize = 12.sp, modifier = Modifier.clickable(onClick = onCopy))
            }
        }
        if (record?.good != null) {
            val good = record.good == true
            Text(
                if (good) "✓" else "✗",
                color = Color(0xFF06212A), fontSize = 11.sp, fontWeight = FontWeight.ExtraBold,
                modifier = Modifier.size(20.dp).clip(CircleShape).background(if (good) SurfColors.Ok else SurfColors.Alert).wrapContentSize(Alignment.Center),
            )
        }
        if (favorite != null) {
            Text(
                if (favorite) "★" else "☆",
                color = if (favorite) Color(0xFFFFD166) else SurfColors.Muted, fontSize = 24.sp,
                modifier = Modifier.size(44.dp).clip(CircleShape).clickable(onClick = onToggleFavorite).wrapContentSize(Alignment.Center),
            )
        }
    }
}

/**
 * Carte d'une session : le film (miniature, heures, taille), sa frise où chaque trait jaune est une vague, les boutons
 * Lire / Assembler / Supprimer, et la liste dépliable des vagues (les chapitres).
 */
@Composable
private fun SessionCard(
    library: VideoLibrary,
    group: SessionGroup,
    parts: List<LibraryVideo>,
    film: LibraryVideo?,
    waves: List<LibraryVideo>,
    feedback: Map<String, FeedbackRecord>,
    battery: SessionStats?,
    chaptersOpen: Boolean,
    pickedKey: String?,
    progress: Float?,
    onToggleChapters: () -> Unit,
    onPick: (String) -> Unit,
    onMontage: () -> Unit,
    onPlayWave: (LibraryVideo) -> Unit,
    onPlay: () -> Unit,
    onAssemble: () -> Unit,
    onCancelAssemble: () -> Unit,
    canFindWaves: Boolean,
    onFindWaves: () -> Unit,
    onDeleteParts: () -> Unit,
    onDeleteSession: () -> Unit,
) {
    val cover = film ?: parts.firstOrNull()
    val thumbnail by produceState<Bitmap?>(null, cover?.key) {
        value = cover?.let { withContext(Dispatchers.IO) { library.thumbnail(it, 320, 180) } }
    }
    val totalMs = (group.endMs - group.startMs).coerceAtLeast(1L)
    val sizeBytes = parts.sumOf { it.sizeBytes } + (film?.sizeBytes ?: 0L)
    val waveKeys = group.waves.map { it.key }

    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surfaceVariant).padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Top) {
            Box(Modifier.width(132.dp).aspectRatio(16f / 9f).clip(RoundedCornerShape(10.dp)).background(Color.Black).clickable(onClick = onPlay)) {
                thumbnail?.let { Image(it.asImageBitmap(), null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) }
                Text(
                    formatDuration(maxOf(totalMs, parts.sumOf { it.durationMs }, film?.durationMs ?: 0L)),
                    color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.align(Alignment.BottomEnd).padding(5.dp).clip(RoundedCornerShape(5.dp)).background(Color(0xA6000000)).padding(horizontal = 5.dp, vertical = 1.dp),
                )
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("FILM · SESSION", color = SurfColors.Aqua, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
                Text("${clock(group.startMs)} → ${clock(group.endMs)}", color = SurfColors.Foam, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                Text(
                    buildString {
                        append("Film complet")
                        append(" · ${formatSize(sizeBytes)} · ${waves.size} vague(s)")
                    },
                    color = SurfColors.Muted, fontSize = 12.sp,
                )
                battery?.let {
                    Text(
                        if (it.charged) "Batterie : branché" else "Batterie : −${it.percentUsed} pts" + (it.percentPerHour?.let { p -> " · ${"%.0f".format(p)} %/h" } ?: ""),
                        color = SurfColors.Info, fontSize = 12.sp,
                    )
                }
            }
            Box(Modifier.size(40.dp).clip(CircleShape).clickable(onClick = onDeleteSession), contentAlignment = Alignment.Center) {
                TrashIcon()
            }
        }

        if (waves.isNotEmpty()) {
            // Frise : un trait jaune par vague, à sa place dans le film. Toucher un trait le sélectionne.
            Box(
                Modifier.fillMaxWidth().height(40.dp).pointerInput(waveKeys) {
                    detectTapGestures { p ->
                        val nearest = group.waves.indices.minByOrNull { i -> kotlin.math.abs(group.offsetOf(group.waves[i]).toFloat() / totalMs * size.width - p.x) }
                        if (nearest != null) onPick(waveKeys[nearest])
                    }
                },
            ) {
                Canvas(Modifier.fillMaxSize()) {
                    drawLine(Color(0xFF2D4252), Offset(0f, size.height / 2), Offset(size.width, size.height / 2), strokeWidth = 6.dp.toPx(), cap = StrokeCap.Round)
                    group.waves.forEachIndexed { i, w ->
                        val x = (group.offsetOf(w).toFloat() / totalMs * size.width).coerceIn(2.dp.toPx(), size.width - 2.dp.toPx())
                        val selected = waveKeys[i] == pickedKey
                        drawLine(
                            Color(0xFFFFD166).copy(alpha = if (selected) 1f else 0.7f),
                            Offset(x, size.height * 0.15f), Offset(x, size.height * 0.85f),
                            strokeWidth = (if (selected) 5 else 3).dp.toPx(), cap = StrokeCap.Round,
                        )
                    }
                }
            }
            val pickedWave = waves.firstOrNull { it.key == pickedKey }
            Text(
                pickedWave?.let {
                    val offsetMin = group.offsetOf(group.waves[waves.indexOf(it)]) / 60_000
                    "${VideoNaming.shortTitle(it.name)} · ${clock(startOf(it))} · à ${offsetMin} min du début du film · ${formatDuration(it.durationMs)}"
                } ?: "Touche un trait jaune pour voir où se trouve la vague dans le film.",
                color = SurfColors.Foam, fontSize = 12.sp,
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Color(0x33000000)).padding(horizontal = 10.dp, vertical = 8.dp),
            )
        }

        if (progress != null) {
            LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth(), color = SurfColors.Aqua)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Recollage : ${(progress * 100).toInt()} % (garde l'écran allumé)", color = SurfColors.Muted, fontSize = 12.sp, modifier = Modifier.weight(1f))
                TextButton(onClick = onCancelAssemble) { Text("Annuler") }
            }
        } else {
            // Les boutons passent à la ligne quand l'écran est étroit : sinon le dernier sortait de l'écran.
            @OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
            androidx.compose.foundation.layout.FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Button(onClick = onPlay, enabled = cover != null) { Text(if (parts.isNotEmpty()) "Revoir la session" else "Lire") }
                if (film == null && parts.size >= 2) {
                    OutlinedButton(onClick = onAssemble) { Text("Recoller en un seul fichier", fontSize = 13.sp) }
                }
                if (cover != null) {
                    OutlinedButton(onClick = onFindWaves, enabled = canFindWaves) { Text("Retrouver les vagues", fontSize = 13.sp) }
                }
                if (waves.size >= 2) {
                    OutlinedButton(onClick = onMontage) { Text("Film des vagues", fontSize = 13.sp) }
                }
                if (film != null && parts.isNotEmpty()) {
                    OutlinedButton(onClick = onDeleteParts) { Text("Supprimer les ${parts.size} morceaux", fontSize = 12.sp, color = SurfColors.Alert) }
                }
            }
        }

        if (waves.isNotEmpty()) {
            Text(
                (if (chaptersOpen) "▾" else "▸") + " ${waves.size} chapitres (vagues de cette session)",
                color = SurfColors.Muted, fontSize = 13.sp,
                modifier = Modifier.fillMaxWidth().clickable(onClick = onToggleChapters).padding(vertical = 8.dp),
            )
            if (chaptersOpen) {
                waves.forEach { w ->
                    ChapterRow(library, w, feedback[w.name], selected = w.key == pickedKey) { onPlayWave(w) }
                }
            }
        }
    }
}

@Composable
private fun ChapterRow(library: VideoLibrary, video: LibraryVideo, record: FeedbackRecord?, selected: Boolean, onPlay: () -> Unit) {
    val thumbnail by produceState<Bitmap?>(null, video.id) { value = withContext(Dispatchers.IO) { library.thumbnail(video, 240, 135) } }
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .then(if (selected) Modifier.border(1.dp, Color(0xFFFFD166), RoundedCornerShape(12.dp)) else Modifier)
            .clickable(onClick = onPlay)
            .padding(6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(Modifier.width(104.dp).aspectRatio(16f / 9f).clip(RoundedCornerShape(8.dp)).background(Color.Black)) {
            thumbnail?.let { Image(it.asImageBitmap(), null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) }
            Text(
                formatDuration(video.durationMs),
                color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.align(Alignment.BottomEnd).padding(4.dp).clip(RoundedCornerShape(4.dp)).background(Color(0xA6000000)).padding(horizontal = 4.dp),
            )
        }
        Column(Modifier.weight(1f)) {
            Text(VideoNaming.shortTitle(video.name), color = SurfColors.Foam, fontSize = 15.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            Text("${clock(startOf(video))} · ${formatSize(video.sizeBytes)}", color = SurfColors.Muted, fontSize = 12.sp, maxLines = 1)
        }
        if (record?.good != null) {
            val good = record.good == true
            Text(
                if (good) "✓" else "✗",
                color = Color(0xFF06212A), fontSize = 11.sp, fontWeight = FontWeight.ExtraBold,
                modifier = Modifier.size(20.dp).clip(CircleShape).background(if (good) SurfColors.Ok else SurfColors.Alert).wrapContentSize(Alignment.Center),
            )
        }
    }
}

@Composable
private fun TrashIcon() {
    Canvas(Modifier.size(20.dp)) {
        val w = size.width
        val h = size.height
        val c = SurfColors.Alert
        drawLine(c, Offset(w * 0.1f, h * 0.22f), Offset(w * 0.9f, h * 0.22f), strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
        drawLine(c, Offset(w * 0.38f, h * 0.1f), Offset(w * 0.62f, h * 0.1f), strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
        val body = Path().apply {
            moveTo(w * 0.2f, h * 0.22f); lineTo(w * 0.28f, h * 0.92f); lineTo(w * 0.72f, h * 0.92f); lineTo(w * 0.8f, h * 0.22f)
        }
        drawPath(body, c, style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round))
    }
}

@Composable
private fun Banner(text: String) {
    Text(
        text,
        color = SurfColors.Warn,
        fontSize = 13.sp,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0x33FFC857))
            .padding(12.dp),
    )
}

private fun formatDuration(ms: Long): String {
    val total = ms / 1000
    return "%d:%02d".format(total / 60, total % 60)
}

private fun formatSize(bytes: Long): String =
    if (bytes >= 1_000_000_000L) "%.1f Go".format(bytes / 1e9) else "${bytes / 1_000_000} Mo"
