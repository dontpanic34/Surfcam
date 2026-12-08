package com.surfcam.app.presentation

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.util.LruCache
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.surfcam.app.data.engine.Phase
import com.surfcam.app.data.engine.RecordingEngine
import com.surfcam.app.data.engine.SessionOptions
import com.surfcam.app.data.library.LibraryVideo
import com.surfcam.app.data.library.VideoLibrary
import com.surfcam.app.presentation.theme.SurfCamTheme
import com.surfcam.app.presentation.theme.SurfColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.TextStyle
import java.util.Locale

/** Les quatre onglets de SurfCam 3. */
enum class S3Tab(val label: String) { FILMER("Filmer"), SESSIONS("Sessions"), SURFEURS("Surfeurs"), STUDIO("Studio") }

/**
 * Où l'on en est dans SurfCam 3 (onglet, session ou surfeur ouvert, réglages). Gardé par l'activité : on le retrouve en
 * revenant de la caméra, du lecteur ou de la revue.
 */
class ShellState {
    var tab by mutableStateOf(S3Tab.FILMER)
    var session by mutableStateOf<Long?>(null)
    var surfer by mutableStateOf<String?>(null)
    var settings by mutableStateOf(false)
    var message by mutableStateOf<String?>(null)
}

/**
 * SurfCam 3 : quatre onglets (Filmer, Sessions, Surfeurs, Studio) et une roue dentée pour les réglages. Les écrans lourds
 * (caméra, revue, lecteur, montage) sont ceux de la version précédente, ouverts par l'activité : la barre d'onglets n'y
 * apparaît pas, la vidéo garde toute la place.
 */
@Composable
fun AppShell(
    shell: ShellState,
    engine: RecordingEngine,
    options: SessionOptions,
    onOptionsChange: (SessionOptions) -> Unit,
    crashReport: String?,
    onDismissCrash: () -> Unit,
    onOpenCamera: () -> Unit,
    onOpenGimbal: () -> Unit,
    onOpenRejects: () -> Unit,
    onOpenMine: () -> Unit,
    onOpenLibrary: () -> Unit,
    onLibrary: (LibraryStart) -> Unit,
) {
    val context = LocalContext.current
    val library = remember { VideoLibrary(context) }
    val state by engine.state.collectAsStateWithLifecycle()
    val running = state.phase == Phase.RUNNING || state.phase == Phase.STARTING

    // Les vidéos et les sessions, relues toutes les 5 s (une session qui se termine apparaît seule).
    var videos by remember { mutableStateOf<List<LibraryVideo>?>(null) }
    var sessions by remember { mutableStateOf<List<SessionSummary>>(emptyList()) }
    var reload by remember { mutableIntStateOf(0) }
    LaunchedEffect(reload) {
        var force = true
        while (true) {
            val v = withContext(Dispatchers.IO) { try { library.list() } catch (_: Exception) { emptyList() } }
            if (force || v != videos) {
                force = false
                sessions = withContext(Dispatchers.IO) { try { SessionCatalog.build(context, v) } catch (_: Exception) { emptyList() } }
                videos = v
            }
            delay(5_000)
        }
    }
    fun refresh() { reload++ }

    // Voir aussi les vidéos de SurfCam V2 (autre appli) : Android le demande une fois.
    var mediaAllowed by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED)
    }
    val askMedia = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { mediaAllowed = it; refresh() }

    val delete = rememberDeleter(library) { shell.message = it; refresh() }

    BackHandler(enabled = shell.settings) { shell.settings = false }
    BackHandler(enabled = !shell.settings && shell.session != null) { shell.session = null }
    BackHandler(enabled = !shell.settings && shell.session == null && shell.surfer != null) { shell.surfer = null }
    BackHandler(enabled = !shell.settings && shell.session == null && shell.surfer == null && shell.tab != S3Tab.FILMER) { shell.tab = S3Tab.FILMER }

    val all = videos.orEmpty()
    val ctx = S3Context(
        library = library, videos = all, sessions = sessions, loaded = videos != null, running = running,
        onLibrary = onLibrary, delete = delete, refresh = ::refresh, shell = shell,
    )

    SurfCamTheme {
        if (shell.settings) {
            SettingsPage(
                engine = engine, options = options, onOptionsChange = onOptionsChange, running = running, videos = all,
                onOpenGimbal = onOpenGimbal, onOpenRejects = onOpenRejects, onOpenMine = onOpenMine, onOpenLibrary = onOpenLibrary,
                onCleanup = { onLibrary(LibraryStart.Cleanup) }, onBack = { shell.settings = false },
            )
            return@SurfCamTheme
        }
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize()) {
                Box(Modifier.weight(1f).fillMaxWidth().consumeWindowInsets(WindowInsets.navigationBars)) {
                    val openSession = shell.session?.let { k -> sessions.firstOrNull { it.startMs == k } }
                    // Session ouverte puis supprimée (ou disparue) : retour à la liste.
                    LaunchedEffect(shell.session, sessions, videos != null) {
                        if (videos != null && shell.session != null && openSession == null) shell.session = null
                    }
                    when {
                        shell.tab == S3Tab.SESSIONS && shell.session != null && openSession == null -> Box(Modifier.fillMaxSize())
                        shell.tab == S3Tab.SESSIONS && openSession != null -> SessionPage(ctx, openSession, onOpenRejects, onOpenMine) { shell.session = null }
                        shell.tab == S3Tab.SURFEURS && shell.surfer != null -> SurferPage(ctx, shell.surfer!!) { shell.surfer = null }
                        shell.tab == S3Tab.FILMER -> HomeScreen(
                            engine = engine, options = options, onOptionsChange = onOptionsChange,
                            crashReport = crashReport, onDismissCrash = onDismissCrash,
                            onOpenCamera = onOpenCamera, onOpenLibrary = { shell.tab = S3Tab.SESSIONS },
                            onOpenGimbal = onOpenGimbal, onOpenRejects = onOpenRejects, onOpenMine = onOpenMine,
                            onOpenSettings = { shell.settings = true }, showAfterSession = false,
                        )
                        shell.tab == S3Tab.SESSIONS -> SessionsTab(ctx, mediaAllowed, onAskMedia = { askMedia.launch(Manifest.permission.READ_MEDIA_VIDEO) }, onOpenLibrary = onOpenLibrary)
                        shell.tab == S3Tab.SURFEURS -> SurfersTab(ctx)
                        else -> StudioTab(ctx)
                    }
                    shell.message?.let { m ->
                        LaunchedEffect(m) { delay(4_000); if (shell.message == m) shell.message = null }
                        Box(Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.BottomCenter) {
                            Text(
                                m, color = SurfColors.Night, fontSize = 14.sp,
                                modifier = Modifier.clip(RoundedCornerShape(14.dp)).background(SurfColors.Foam).clickable { shell.message = null }
                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                            )
                        }
                    }
                }
                TabBar(shell.tab, running) { t ->
                    shell.tab = t
                    if (t != S3Tab.SESSIONS) shell.session = null
                    if (t != S3Tab.SURFEURS) shell.surfer = null
                }
            }
        }
    }
}

/** Ce que les onglets partagent : vidéos, sessions, et comment ouvrir les écrans de lecture ou supprimer. */
class S3Context(
    val library: VideoLibrary,
    val videos: List<LibraryVideo>,
    val sessions: List<SessionSummary>,
    val loaded: Boolean,
    val running: Boolean,
    val onLibrary: (LibraryStart) -> Unit,
    /** Supprime des vidéos après confirmation déjà donnée ; le texte s'affiche une fois fini. */
    val delete: (List<LibraryVideo>, String) -> Unit,
    val refresh: () -> Unit,
    val shell: ShellState,
)

@Composable
private fun TabBar(selected: S3Tab, running: Boolean, onSelect: (S3Tab) -> Unit) {
    Row(
        Modifier.fillMaxWidth().background(SurfColors.Deep).windowInsetsPadding(WindowInsets.navigationBars).height(64.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for (t in S3Tab.entries) {
            val on = t == selected
            val tint = if (on) SurfColors.Aqua else SurfColors.Muted
            Column(
                Modifier.weight(1f).fillMaxSize().clickable { onSelect(t) },
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
            ) {
                Box {
                    Canvas(Modifier.size(24.dp)) { tabIcon(t, tint) }
                    if (t == S3Tab.FILMER && running) Box(Modifier.size(8.dp).clip(CircleShape).background(SurfColors.Alert).align(Alignment.TopEnd))
                }
                Text(t.label, color = tint, fontSize = 12.sp, fontWeight = if (on) FontWeight.Bold else FontWeight.Medium)
            }
        }
    }
}

private fun DrawScope.tabIcon(t: S3Tab, c: Color) {
    val w = size.width
    val h = size.height
    val st = Stroke(2.dp.toPx(), cap = StrokeCap.Round)
    when (t) {
        S3Tab.FILMER -> {
            drawRoundRect(c, Offset(w * 0.06f, h * 0.26f), Size(w * 0.62f, h * 0.5f), androidx.compose.ui.geometry.CornerRadius(3.dp.toPx()), style = st)
            val p = androidx.compose.ui.graphics.Path().apply { moveTo(w * 0.7f, h * 0.42f); lineTo(w * 0.95f, h * 0.3f); lineTo(w * 0.95f, h * 0.7f); lineTo(w * 0.7f, h * 0.58f) }
            drawPath(p, c, style = st)
        }
        S3Tab.SESSIONS -> {
            for (k in 0..2) drawRoundRect(c, Offset(w * 0.08f, h * (0.14f + k * 0.28f)), Size(w * 0.84f, h * 0.18f), androidx.compose.ui.geometry.CornerRadius(2.dp.toPx()), style = st)
        }
        S3Tab.SURFEURS -> {
            drawCircle(c, w * 0.17f, Offset(w * 0.5f, h * 0.3f), style = st)
            drawArc(c, 200f, 140f, false, Offset(w * 0.16f, h * 0.55f), Size(w * 0.68f, h * 0.7f), style = st)
        }
        S3Tab.STUDIO -> {
            drawRoundRect(c, Offset(w * 0.08f, h * 0.2f), Size(w * 0.84f, h * 0.6f), androidx.compose.ui.geometry.CornerRadius(3.dp.toPx()), style = st)
            val p = androidx.compose.ui.graphics.Path().apply { moveTo(w * 0.42f, h * 0.36f); lineTo(w * 0.64f, h * 0.5f); lineTo(w * 0.42f, h * 0.64f); close() }
            drawPath(p, c)
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------------
// Petits éléments communs aux écrans de SurfCam 3.
// ---------------------------------------------------------------------------------------------------------------------

internal fun s3Clock(ms: Long): String {
    val t = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault())
    return "${t.hour} h ${"%02d".format(t.minute)}"
}

/** « Dimanche 7 décembre » (et l'année si ce n'est pas celle en cours). */
internal fun s3Day(ms: Long): String {
    val t = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault())
    val day = t.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.FRANCE).replaceFirstChar { it.uppercase() }
    val month = t.month.getDisplayName(TextStyle.FULL, Locale.FRANCE)
    val year = if (t.year != java.time.LocalDate.now().year) " ${t.year}" else ""
    return "$day ${t.dayOfMonth} $month$year"
}

internal fun s3Size(bytes: Long): String =
    if (bytes >= 1_000_000_000L) "%.1f Go".format(Locale.FRANCE, bytes / 1e9) else "${(bytes / 1_000_000L).coerceAtLeast(0)} Mo"

internal fun s3Duration(ms: Long): String {
    val min = (ms / 60_000L).coerceAtLeast(0)
    return if (min >= 60) "${min / 60} h ${"%02d".format(min % 60)}" else if (min >= 1) "$min min" else "${(ms / 1000L).coerceAtLeast(0)} s"
}

internal fun s3Plural(n: Int, one: String, many: String = one + "s") = "$n ${if (n > 1) many else one}"

private object ThumbCache {
    val cache = LruCache<String, Bitmap>(80)
}

/** Vignette d'une vidéo (chargée à part, gardée en mémoire) ; un fond uni tant qu'elle n'est pas prête. */
@Composable
internal fun S3Thumb(library: VideoLibrary, video: LibraryVideo?, modifier: Modifier) {
    val bitmap by produceState(video?.let { ThumbCache.cache.get(it.key) }, video?.key) {
        if (video == null || value != null) return@produceState
        value = withContext(Dispatchers.IO) { library.thumbnail(video, 480, 270) }?.also { ThumbCache.cache.put(video.key, it) }
    }
    Box(modifier.clip(RoundedCornerShape(12.dp)).background(SurfColors.Card)) {
        bitmap?.let { Image(it.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) }
    }
}

/** En-tête d'écran : retour éventuel, titre, sous-titre, et des boutons à droite. */
@Composable
internal fun S3Header(title: String, subtitle: String? = null, onBack: (() -> Unit)? = null, actions: @Composable RowScope.() -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(bottom = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        if (onBack != null) S3IconButton(onClick = onBack) { c ->
            drawLine(c, Offset(size.width * 0.8f, size.height * 0.5f), Offset(size.width * 0.2f, size.height * 0.5f), 2.5.dp.toPx(), StrokeCap.Round)
            drawLine(c, Offset(size.width * 0.2f, size.height * 0.5f), Offset(size.width * 0.48f, size.height * 0.2f), 2.5.dp.toPx(), StrokeCap.Round)
            drawLine(c, Offset(size.width * 0.2f, size.height * 0.5f), Offset(size.width * 0.48f, size.height * 0.8f), 2.5.dp.toPx(), StrokeCap.Round)
        }
        Column(Modifier.weight(1f)) {
            Text(title, color = SurfColors.Foam, fontSize = 26.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (subtitle != null) Text(subtitle, color = SurfColors.Muted, fontSize = 13.sp, maxLines = 2)
        }
        actions()
    }
}

/** Bouton rond de 48 dp avec une petite icône dessinée. */
@Composable
internal fun S3IconButton(onClick: () -> Unit, icon: DrawScope.(Color) -> Unit) {
    Box(
        Modifier.size(48.dp).clip(CircleShape).background(SurfColors.Card).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Canvas(Modifier.size(22.dp)) { icon(SurfColors.Foam) } }
}

internal fun DrawScope.gearIcon(c: Color) {
    drawCircle(c, size.width * 0.22f, center, style = Stroke(2.2.dp.toPx()))
    for (k in 0 until 8) {
        val a = k * (Math.PI / 4).toFloat()
        drawLine(
            c,
            Offset(center.x + size.width * 0.3f * kotlin.math.cos(a), center.y + size.width * 0.3f * kotlin.math.sin(a)),
            Offset(center.x + size.width * 0.44f * kotlin.math.cos(a), center.y + size.width * 0.44f * kotlin.math.sin(a)),
            2.4.dp.toPx(), StrokeCap.Round,
        )
    }
}

internal fun DrawScope.calendarIcon(c: Color) {
    drawRoundRect(c, Offset(size.width * 0.1f, size.height * 0.18f), Size(size.width * 0.8f, size.height * 0.72f), androidx.compose.ui.geometry.CornerRadius(3.dp.toPx()), style = Stroke(2.dp.toPx()))
    drawLine(c, Offset(size.width * 0.1f, size.height * 0.4f), Offset(size.width * 0.9f, size.height * 0.4f), 2.dp.toPx())
    drawLine(c, Offset(size.width * 0.32f, size.height * 0.08f), Offset(size.width * 0.32f, size.height * 0.26f), 2.dp.toPx(), StrokeCap.Round)
    drawLine(c, Offset(size.width * 0.68f, size.height * 0.08f), Offset(size.width * 0.68f, size.height * 0.26f), 2.dp.toPx(), StrokeCap.Round)
}

/** Bouton d'action : plein (principal) ou discret, toujours au moins 48 dp de haut. */
@Composable
internal fun S3Button(label: String, modifier: Modifier = Modifier, primary: Boolean = false, enabled: Boolean = true, danger: Boolean = false, onClick: () -> Unit) {
    val bg = when {
        !enabled -> SurfColors.Card
        primary -> SurfColors.Aqua
        else -> SurfColors.Card
    }
    val fg = when {
        !enabled -> SurfColors.Muted
        primary -> SurfColors.OnAqua
        danger -> SurfColors.Alert
        else -> SurfColors.Foam
    }
    Box(
        modifier.height(52.dp).clip(RoundedCornerShape(16.dp)).background(bg).clickable(enabled = enabled, onClick = onClick).padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center,
    ) { Text(label, color = fg, fontSize = 15.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis) }
}

/** Titre de section, discret. */
@Composable
internal fun S3Section(text: String) {
    Text(text.uppercase(Locale.FRANCE), color = SurfColors.Muted, fontSize = 12.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp, modifier = Modifier.padding(top = 10.dp))
}

/** Bloc à coins arrondis qui regroupe des lignes. */
@Composable
internal fun S3Group(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(SurfColors.Deep), content = content)
}

/** Ligne de liste : titre, précision, et à droite un compteur ou un chevron. 56 dp au moins. */
@Composable
internal fun S3Row(title: String, detail: String? = null, trailing: String = "›", danger: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = onClick).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, color = if (!enabled) SurfColors.Muted else if (danger) SurfColors.Alert else SurfColors.Foam, fontSize = 15.sp, fontWeight = FontWeight.Medium)
            if (!detail.isNullOrEmpty()) Text(detail, color = SurfColors.Muted, fontSize = 12.sp)
        }
        Text(trailing, color = SurfColors.Muted, fontSize = 15.sp, modifier = Modifier.padding(start = 8.dp))
    }
}

/**
 * Suppression : le fichier part tout de suite si l'appli en est propriétaire ; sinon (filmé par SurfCam V2, par exemple)
 * Android affiche sa propre fenêtre de confirmation, au lieu d'un échec silencieux.
 */
@Composable
internal fun rememberDeleter(library: VideoLibrary, onDone: (String) -> Unit): (List<LibraryVideo>, String) -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val consent = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        onDone(if (r.resultCode == android.app.Activity.RESULT_OK) "Supprimé." else "Suppression annulée : ces fichiers sont gardés.")
    }
    return remember(library) {
        { list, doneText ->
            scope.launch {
                val refused = withContext(Dispatchers.IO) { list.filter { !library.delete(it) } }
                if (refused.isEmpty()) onDone(doneText) else try {
                    val sender = android.provider.MediaStore.createDeleteRequest(context.contentResolver, refused.map { it.uri }).intentSender
                    consent.launch(IntentSenderRequest.Builder(sender).build())
                } catch (e: Exception) {
                    onDone("${refused.size} fichier(s) n'ont pas pu être supprimés.")
                }
            }
        }
    }
}
