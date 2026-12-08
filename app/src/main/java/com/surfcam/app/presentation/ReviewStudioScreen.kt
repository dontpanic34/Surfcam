package com.surfcam.app.presentation

import android.content.Context
import android.media.MediaMetadataRetriever
import android.view.TextureView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import com.surfcam.app.data.library.ClipCutter
import com.surfcam.app.data.library.LibraryVideo
import com.surfcam.app.data.library.MyWaves
import com.surfcam.app.data.library.SessionAssembler
import com.surfcam.app.data.library.SessionIndexStore
import com.surfcam.app.data.library.SessionPart
import com.surfcam.app.data.library.VideoLibrary
import com.surfcam.app.domain.library.IndexEntry
import com.surfcam.app.domain.naming.VideoNaming
import com.surfcam.app.presentation.theme.SurfColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/*
 * Revue de session de SurfCam 3 : c'est l'utilisateur qui relit l'enregistrement complet et marque les vraies vagues ;
 * R7 ne fait que proposer. Quatre gestes : ajouter (bouton maintenu pendant la vague), ajuster (poignées sur la frise),
 * rejeter, dire qui surfe. Le film, c'est les vagues à la suite, dans l'ordre.
 *
 * Repris de la revue V2 : morceaux enchaînés sans assemblage, index de la session, découpe sans réencodage, prénoms,
 * journal des corrections, bilan copiable.
 */

private enum class WaveState { PROPOSED, KEPT, ADDED, REJECTED }

private data class SWave(val entry: IndexEntry, val video: LibraryVideo, val exact: Boolean)

private class SData(val parts: List<SessionPart>, val waves: List<SWave>)

private val CKept = Color(0xFF46D39A)
private val CAdded = Color(0xFF6FB7FF)
private val CRej = Color(0xFFE8823A)
private val CProp = Color(0xFF9FB0BB)

/** Marges du bouton maintenu : la vague commence un peu avant l'appui et finit un peu après le relâchement. */
private const val HOLD_BEFORE_MS = 2_000L
private const val HOLD_AFTER_MS = 1_000L
/** Temps de réaction : le take-off est juste avant l'appui (multiplié par la vitesse de lecture). */
private const val REACTION_MS = 600L

@Composable
fun ReviewStudioScreen(
    title: String,
    parts: List<LibraryVideo>,
    indexKey: String = parts.first().name.removeSuffix(".mp4"),
    sessionStartMs: Long,
    fallback: (all: List<LibraryVideo>, rejected: List<LibraryVideo>) -> List<IndexEntry>,
    onMontage: (title: String, waves: List<LibraryVideo>) -> Unit,
    onBack: () -> Unit,
    editWave: String? = null,
    onEditConsumed: () -> Unit = {},
) {
    val context = LocalContext.current
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val library = remember { VideoLibrary(context) }
    val index = remember { SessionIndexStore(context) }
    val myWaves = remember { MyWaves(context) }
    val prefs = remember { context.getSharedPreferences("revue", Context.MODE_PRIVATE) }
    val landscape = LocalConfiguration.current.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE

    // --- Données : l'index exact de la session, complété par les vagues placées d'après leur nom (à la minute près). ---
    var reload by remember { mutableIntStateOf(0) }
    val data by produceState<SData?>(null, reload) {
        value = withContext(Dispatchers.IO) {
            val measured = ClipCutter(context).measure(parts.map { it.uri }, parts.map { it.durationMs })
            val all = library.list()
            val rejected = library.listRejected()
            val byName = (all + rejected).associateBy { it.name.removeSuffix(".mp4") }
            val stored = index.read(indexKey).orEmpty()
            val storedNames = stored.map { it.name }.toSet()
            val approx = fallback(all, rejected).filter { it.name !in storedNames }
            val waves = (stored.map { it to true } + approx.map { it to false })
                .mapNotNull { (e, ex) -> byName[e.name]?.let { SWave(e, it, ex) } }
                .distinctBy { it.entry.name }
                .sortedBy { it.entry.startMs }
            SData(measured, waves)
        }
    }
    var verified by remember { mutableStateOf(prefs.getStringSet("ok_$indexKey", emptySet()).orEmpty()) }
    fun setVerified(name: String, on: Boolean = true) {
        verified = if (on) verified + name else verified - name
        prefs.edit().putStringSet("ok_$indexKey", verified).apply()
    }
    var surferVersion by remember { mutableIntStateOf(0) }
    var takeoffVersion by remember { mutableIntStateOf(0) }
    fun takeoffOf(w: SWave): Long = prefs.getLong("to_${w.entry.name}", w.entry.startMs + minOf(5_000L, (w.entry.endMs - w.entry.startMs) / 3))

    // --- Lecteur : les morceaux à la suite. ---
    val player = remember { ExoPlayer.Builder(context).build().also { it.setSeekParameters(SeekParameters.EXACT) } }
    DisposableEffect(Unit) { onDispose { player.release() } }
    LaunchedEffect(parts.map { it.key }) {
        player.setMediaItems(parts.map { MediaItem.fromUri(it.uri) })
        player.prepare()
        player.playWhenReady = false
    }
    val prefix = remember(data) {
        val d = data?.parts ?: emptyList()
        LongArray(d.size + 1).also { a -> d.forEachIndexed { i, p -> a[i + 1] = a[i] + p.durationUs / 1000 } }
    }
    val totalMs = prefix.lastOrNull() ?: 0L
    var positionMs by remember { mutableLongStateOf(0L) }
    var playing by remember { mutableStateOf(false) }
    var speed by remember { mutableFloatStateOf(2f) }

    fun seek(ms: Long, exact: Boolean = true) {
        if (prefix.size < 2) return
        val t = ms.coerceIn(0, (totalMs - 1).coerceAtLeast(0))
        var i = 0
        while (i < prefix.size - 2 && t >= prefix[i + 1]) i++
        player.setSeekParameters(if (exact) SeekParameters.EXACT else SeekParameters.CLOSEST_SYNC)
        player.seekTo(i, t - prefix[i])
        positionMs = t
    }


    // --- État de l'écran. ---
    val waves = data?.waves ?: emptyList()
    fun stateOf(w: SWave): WaveState = when (w.entry.kind) {
        IndexEntry.Kind.REJECTED -> WaveState.REJECTED
        IndexEntry.Kind.ADDED -> WaveState.ADDED
        IndexEntry.Kind.KEPT -> if (w.entry.name in verified) WaveState.KEPT else WaveState.PROPOSED
    }
    val good = waves.filter { stateOf(it) == WaveState.KEPT || stateOf(it) == WaveState.ADDED }
    fun numberOf(w: SWave): Int = waves.filter { it.entry.kind != IndexEntry.Kind.REJECTED }.indexOf(w) + 1
    val surfers = remember(waves, surferVersion) { waves.associate { it.entry.name to myWaves.surferOf(it.video.name) } }
    var names by remember { mutableStateOf(myWaves.names()) }
    var selected by remember { mutableStateOf<String?>(null) }
    val sel = waves.firstOrNull { it.entry.name == selected }
    var panel by remember { mutableStateOf<String?>(null) } // "who", "bounds", "new"
    var quickWho by remember { mutableStateOf<String?>(null) }
    var quickUntil by remember { mutableLongStateOf(0L) }
    var holdFrom by remember { mutableStateOf<Pair<Long, Long>?>(null) } // début, take-off
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var messageAt by remember { mutableLongStateOf(0L) }
    fun say(text: String) { message = text; messageAt = System.currentTimeMillis() }
    var sheet by remember { mutableStateOf<String?>(null) } // "list", "share"
    var filmProgress by remember { mutableStateOf<Float?>(null) }
    var assembler by remember { mutableStateOf<SessionAssembler?>(null) }
    val day = remember(sessionStartMs) { java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.FRANCE).format(java.util.Date(sessionStartMs)) }
    fun log(text: String) = index.logCorrection(day, "session $indexKey · $text")

    val proposalHere = if (sel == null && holdFrom == null) waves.firstOrNull { stateOf(it) == WaveState.PROPOSED && positionMs in (it.entry.startMs - 1_500)..(it.entry.endMs + 500) } else null

    // Suivi de la lecture : position, partie relue, ralenti automatique, boucle pendant le réglage des bornes.
    val latestWaves = rememberUpdatedState(waves)
    val latestSel = rememberUpdatedState(sel)
    val latestPanel = rememberUpdatedState(panel)
    LaunchedEffect(player, prefix) {
        while (true) {
            val i = player.currentMediaItemIndex
            if (i in 0 until prefix.size - 1) positionMs = prefix[i] + player.currentPosition.coerceAtLeast(0)
            playing = player.isPlaying
            val s = latestSel.value
            if (s != null && latestPanel.value == "bounds" && playing && positionMs > s.entry.endMs + 800) seek(s.entry.startMs)
            if (player.playbackParameters.speed != speed) player.setPlaybackSpeed(speed)
            delay(80)
        }
    }

    // Ouvert depuis le lecteur pour ajuster une vague précise.
    LaunchedEffect(data, prefix) {
        val w = editWave?.let { n -> data?.waves?.firstOrNull { it.entry.name == n } } ?: return@LaunchedEffect
        if (prefix.size < 2) return@LaunchedEffect
        selected = w.entry.name; panel = "bounds"
        seek(w.entry.startMs - 1_000); player.play()
        onEditConsumed()
    }
    LaunchedEffect(quickUntil) { if (quickUntil > 0) { delay((quickUntil - System.currentTimeMillis()).coerceAtLeast(0)); if (System.currentTimeMillis() >= quickUntil) quickWho = null } }
    LaunchedEffect(messageAt) { if (messageAt > 0) { delay(4_000); if (System.currentTimeMillis() - messageAt >= 3_900) message = null } }

    // --- Corrections (mêmes fichiers et même index que la revue V2). ---
    var pendingKind by remember { mutableStateOf<Pair<SWave, Boolean>?>(null) }
    var setKindRef: ((SWave, Boolean) -> Unit)? = null
    val writeConsent = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartIntentSenderForResult()) { r ->
        val p = pendingKind
        pendingKind = null
        if (r.resultCode == android.app.Activity.RESULT_OK && p != null) setKindRef?.invoke(p.first, p.second) else say("Rien n'a été changé")
    }
    fun askWrite(w: SWave, keep: Boolean): Boolean = try {
        val sender = android.provider.MediaStore.createWriteRequest(context.contentResolver, listOf(w.video.uri)).intentSender
        pendingKind = w to keep
        writeConsent.launch(androidx.activity.result.IntentSenderRequest.Builder(sender).build())
        true
    } catch (_: Exception) { false }
    fun setKind(w: SWave, keep: Boolean) {
        if (keep && w.entry.kind != IndexEntry.Kind.REJECTED) { setVerified(w.entry.name); log("VÉRIFIÉE · ${w.entry.name}"); say("Vague ${numberOf(w)} validée"); return }
        busy = true
        scope.launch {
            val newName = withContext(Dispatchers.IO) { if (keep) library.promoteRejected(w.video) else library.demoteToReject(w.video) }
            if (newName != null) {
                val kind = if (keep) IndexEntry.Kind.KEPT else IndexEntry.Kind.REJECTED
                withContext(Dispatchers.IO) {
                    if (w.exact) index.update(indexKey, w.entry.name, newName, kind)
                    else index.append(indexKey, IndexEntry(newName, w.entry.startMs, w.entry.endMs, kind))
                    myWaves.rename(w.video.name.removeSuffix(".mp4"), newName)
                }
                if (keep) setVerified(newName)
                log((if (keep) "C'EST UNE VAGUE" else "PAS UNE VAGUE") + " · ${w.entry.name} → $newName · ${w.entry.startMs} → ${w.entry.endMs} ms")
                say(if (keep) "C'est une vague : gardée" else "Pas une vague : rangée dans les rejetées (rien n'est supprimé)")
                if (selected == w.entry.name) selected = newName
            } else if (pendingKind == null && askWrite(w, keep)) {
                say("Autorise SurfCam 3 à modifier ce clip (créé par la V2)")
            } else say("Impossible de changer cette vague (Android a refusé)")
            busy = false
            reload++
        }
    }
    setKindRef = ::setKind

    /** Ajoute une vague, ou remplace les bornes d'une vague existante : le clip est redécoupé dans l'enregistrement complet. */
    fun saveBounds(startMs: Long, endMs: Long, target: SWave?, takeoff: Long?, then: (String) -> Unit = {}) {
        val d = data ?: return
        busy = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                val taken = (library.list() + library.listRejected()).map { it.name.removeSuffix(".mp4") }.toSet()
                var n = 1
                while (VideoNaming.clipName(sessionStartMs + startMs, n) in taken) n++
                val name = VideoNaming.clipName(sessionStartMs + startMs, n)
                val error = ClipCutter(context).cut(d.parts, startMs * 1000, endMs * 1000, "$name.mp4")
                if (error == null) {
                    if (target == null) {
                        index.append(indexKey, IndexEntry(name, startMs, endMs, IndexEntry.Kind.ADDED))
                        log("AJOUTÉE · $name · $startMs → $endMs ms")
                    } else {
                        val old = target.video.name.removeSuffix(".mp4")
                        myWaves.rename(old, name)
                        com.surfcam.app.data.library.ClipReplacements.note(target.video.key, old, name)
                        if (!library.delete(target.video)) library.demoteToReject(target.video)
                        val kind = if (target.entry.kind == IndexEntry.Kind.REJECTED) IndexEntry.Kind.KEPT else target.entry.kind
                        val entry = IndexEntry(name, startMs, endMs, kind)
                        if (target.exact) index.replace(indexKey, target.entry.name, entry) else index.append(indexKey, entry)
                        log("AJUSTÉE · $old → $name · début ${target.entry.startMs} → $startMs ms · fin ${target.entry.endMs} → $endMs ms")
                    }
                    prefs.edit().putLong("to_$name", (takeoff ?: target?.let { prefs.getLong("to_${it.entry.name}", -1L) }?.takeIf { it in startMs..endMs } ?: (startMs + minOf(3_000L, (endMs - startMs) / 3)))).apply()
                }
                error to name
            }
            busy = false
            if (result.first == null) {
                setVerified(result.second)
                takeoffVersion++
                if (selected != null) selected = result.second
                say(if (target == null) "Vague ajoutée · ${durationLabel(endMs - startMs)}" else "Vague ajustée · ${durationLabel(endMs - startMs)}")
                then(result.second)
            } else say("Impossible : ${result.first}")
            reload++
        }
    }

    fun holdStart() {
        if (busy || holdFrom != null || data == null) return
        holdFrom = (positionMs - HOLD_BEFORE_MS).coerceAtLeast(0) to (positionMs - (REACTION_MS * player.playbackParameters.speed).toLong()).coerceAtLeast(0)
        if (!player.isPlaying) player.play()
    }
    fun holdEnd() {
        val h = holdFrom ?: return
        holdFrom = null
        val end = (positionMs + HOLD_AFTER_MS).coerceAtMost(totalMs)
        if (end - h.first < 2_500) { say("Trop court : maintiens le bouton pendant toute la vague"); return }
        val overlap = waves.firstOrNull { (stateOf(it) == WaveState.PROPOSED || stateOf(it) == WaveState.REJECTED) && h.first < it.entry.endMs && end > it.entry.startMs }
        saveBounds(h.first, end, overlap, h.second) { name -> quickWho = name; quickUntil = System.currentTimeMillis() + 7_000 }
    }
    fun setWho(name: String?, n: String?) {
        val w = waves.firstOrNull { it.entry.name == name } ?: return
        myWaves.setSurfer(w.video.name, n); surferVersion++
        log("SURFEUR · ${w.entry.name} · ${n ?: "personne"}")
        if (w.entry.kind == IndexEntry.Kind.KEPT && w.entry.name !in verified) setVerified(w.entry.name)
    }

    fun shareFilm(list: List<LibraryVideo>, label: String?) {
        if (list.isEmpty()) return
        player.pause()
        scope.launch {
            val ordered = list.sortedBy { startOf(it) }
            val names = ordered.map { it.name }.toSet()
            val mp = context.getSharedPreferences("montage", Context.MODE_PRIVATE)
            val existing = withContext(Dispatchers.IO) {
                library.list().filter { !it.pending && com.surfcam.app.domain.library.CleanupPlanner.isCreatedFilm(it.name) }
                    .firstOrNull { mp.getStringSet("contenu_${it.name}", null) == names }
            }
            val film = existing ?: run {
                val base = VideoNaming.montageName(startOf(ordered.first()), label)
                val a = SessionAssembler(context)
                assembler = a
                filmProgress = 0f
                val error = withContext(Dispatchers.IO) { a.assemble(ordered, "$base.mp4") { filmProgress = it } }
                filmProgress = null
                assembler = null
                if (error != null) { say("Film impossible : $error"); null }
                else withContext(Dispatchers.IO) { library.list().filter { !it.pending && com.surfcam.app.domain.library.FilmMatcher.baseOf(it.name) == base }.maxByOrNull { it.modifiedMs } }
                    ?.also { mp.edit().putStringSet("contenu_${it.name}", names).apply() }
            }
            film?.let { log("FILM PARTAGÉ · ${it.name} · ${ordered.size} vagues"); shareVideo(context, it) }
        }
    }

    BackHandler {
        when {
            sheet != null -> sheet = null
            panel != null -> panel = null
            selected != null -> selected = null
            else -> onBack()
        }
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Interface
    // ---------------------------------------------------------------------------------------------------------------
    val video: @Composable (Modifier) -> Unit = { m ->
        Box(m.background(Color.Black)) {
            AndroidView(modifier = Modifier.fillMaxSize(), factory = { ctx -> TextureView(ctx).also { player.setVideoTextureView(it) } })
            val cur = waves.lastOrNull { positionMs in it.entry.startMs..it.entry.endMs && (it.entry.kind != IndexEntry.Kind.REJECTED) }
            cur?.let { w ->
                val st = stateOf(w)
                Row(
                    Modifier.padding(8.dp).clip(RoundedCornerShape(7.dp)).background(Color(0xB8050F14)).padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(Modifier.size(9.dp).clip(CircleShape).background(colorOfState(st)))
                    Text(
                        "Vague ${numberOf(w)}" + (surfers[w.entry.name]?.let { " · $it" } ?: ""),
                        color = SurfColors.Foam, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                    )
                }
            }
            Text(
                "${clockOf(sessionStartMs + positionMs)} · ${durationLabel(positionMs)} / ${durationLabel(totalMs)}",
                color = SurfColors.Foam, fontSize = 11.sp,
                modifier = Modifier.align(Alignment.BottomStart).padding(8.dp).clip(RoundedCornerShape(7.dp)).background(Color(0xB8050F14)).padding(horizontal = 8.dp, vertical = 3.dp),
            )
        }
    }

    val transport: @Composable () -> Unit = {
        Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
            Glyph("⏮", "Vague précédente") { waves.lastOrNull { it.entry.kind != IndexEntry.Kind.REJECTED && it.entry.startMs < positionMs - 2_500 }?.let { seek(it.entry.startMs) } }
            Box(
                Modifier.size(52.dp).clip(CircleShape).background(SurfColors.Foam).clickable { if (player.isPlaying) player.pause() else player.play() },
                contentAlignment = Alignment.Center,
            ) { Text(if (playing) "❚❚" else "▶", color = SurfColors.Night, fontSize = 20.sp, fontWeight = FontWeight.Bold) }
            Glyph("⏭", "Vague suivante") { waves.firstOrNull { it.entry.kind != IndexEntry.Kind.REJECTED && it.entry.startMs > positionMs + 500 }?.let { seek(it.entry.startMs) } }
        }
    }

    var mpp by remember { mutableFloatStateOf(prefs.getFloat("zoom", 60f)) }
    val timeline: @Composable () -> Unit = {
        Column(Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "${good.size} vagues" + (waves.count { stateOf(it) == WaveState.PROPOSED }.takeIf { it > 0 }?.let { " · $it à valider" } ?: "") +
                        (if (waves.any { !it.exact }) " · ≈ = position à la minute" else ""),
                    color = SurfColors.Muted, fontSize = 11.sp, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Glyph("−", "Dézoomer", small = true) { mpp = (mpp * 1.6f).coerceAtMost(totalMs / 200f + 1f); prefs.edit().putFloat("zoom", mpp).apply() }
                Glyph("+", "Zoomer", small = true) { mpp = (mpp / 1.6f).coerceAtLeast(5f); prefs.edit().putFloat("zoom", mpp).apply() }
            }
            MiniMap(totalMs, positionMs, mpp, waves.map { Triple(it.entry.startMs, it.entry.endMs, colorOfState(stateOf(it))) }, emptyList()) { player.pause(); seek(it) }
            StudioTimeline(
                totalMs = totalMs, positionMs = positionMs, mpp = mpp, onZoom = { mpp = it.coerceIn(5f, totalMs / 200f + 1f) },
                waves = waves, stateOf = { stateOf(it) }, numberOf = { numberOf(it) }, surfers = surfers, takeoffOf = { takeoffOf(it) }, takeoffVersion = takeoffVersion,
                selected = sel, hold = holdFrom?.first, seen = emptyList(), parts = data?.parts.orEmpty(), prefix = prefix,
                sessionStartMs = sessionStartMs, height = if (landscape) 96.dp else 124.dp,
                onScrub = { ms, exact -> player.pause(); seek(ms, exact) },
                onSelect = { w -> selected = w?.entry?.name; panel = null; if (w != null) seek(w.entry.startMs - 1_000) },
                onBounds = { w, s, e -> if (!busy) saveBounds(s, e, w, takeoffOf(w).takeIf { it in s..e }) },
                onTakeoff = { w, t -> prefs.edit().putLong("to_${w.entry.name}", t).apply(); takeoffVersion++; setVerified(w.entry.name); log("TAKE-OFF · ${w.entry.name} · $t ms"); say("Take-off placé à ${clockOf(sessionStartMs + t)}") },
            )
        }
    }

    // Bande des vagues : une miniature par vague, dans l'ordre ; un toucher amène la frise dessus et la sélectionne.
    val waveStrip: @Composable () -> Unit = {
        val listState = androidx.compose.foundation.lazy.rememberLazyListState()
        val focus = sel ?: waves.lastOrNull { positionMs >= it.entry.startMs - 2_000 } ?: waves.firstOrNull()
        val focusIndex = focus?.let { waves.indexOf(it) } ?: -1
        LaunchedEffect(focusIndex) { if (focusIndex >= 0) listState.animateScrollToItem((focusIndex - 1).coerceAtLeast(0)) }
        androidx.compose.foundation.lazy.LazyRow(
            state = listState,
            modifier = Modifier.fillMaxWidth().height(if (landscape) 58.dp else 72.dp),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            itemsIndexed(waves, key = { i, w -> "$i·${w.entry.name}" }) { _, w ->
                val st = stateOf(w)
                val isSel = sel?.entry?.name == w.entry.name
                val playingNow = positionMs in w.entry.startMs..w.entry.endMs
                Box(
                    Modifier.fillMaxHeight().aspectRatio(16f / 9f).clip(RoundedCornerShape(8.dp))
                        .border(2.dp, if (isSel) SurfColors.Foam else if (playingNow) SurfColors.Aqua else Color.Transparent, RoundedCornerShape(8.dp))
                        .clickable { selected = w.entry.name; panel = null; seek(w.entry.startMs - 1_000) },
                ) {
                    S3Thumb(library, w.video, Modifier.fillMaxSize())
                    if (st == WaveState.REJECTED) Box(Modifier.fillMaxSize().background(Color(0x88000000)))
                    Text(
                        if (st == WaveState.REJECTED) "✕" else "${numberOf(w)}", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.ExtraBold,
                        modifier = Modifier.padding(4.dp),
                    )
                    Row(
                        Modifier.align(Alignment.BottomStart).fillMaxWidth().background(Color(0x99000000)).padding(horizontal = 4.dp, vertical = 2.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(surfers[w.entry.name] ?: "?", color = surfers[w.entry.name]?.let { surferColor(it) } ?: Color(0xFFCFD8DC), fontSize = 10.sp, maxLines = 1, fontWeight = FontWeight.SemiBold)
                        Text(durationLabel(w.entry.endMs - w.entry.startMs), color = Color.White, fontSize = 10.sp)
                    }
                    Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(3.dp).background(colorOfState(st)))
                }
            }
        }
    }

    // Zone de relecture : la proposition R7 du moment, puis le bouton à maintenir pendant la vague.
    val relecture: @Composable ColumnScope.() -> Unit = {
        val next = waves.firstOrNull { stateOf(it) == WaveState.PROPOSED && it.entry.startMs > positionMs }
        Row(
            Modifier.fillMaxWidth().heightIn(min = 46.dp).clip(RoundedCornerShape(12.dp)).background(SurfColors.Card)
                .border(1.dp, if (holdFrom != null) CAdded else if (proposalHere != null) CProp else Color.Transparent, RoundedCornerShape(12.dp))
                .padding(start = 12.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Column(Modifier.weight(1f)) {
                when {
                    holdFrom != null -> {
                        Text("Vague en cours de marquage…", color = Color(0xFFCFE6FF), fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        Text("relâche à la fin de la vague", color = SurfColors.Muted, fontSize = 11.sp)
                    }
                    proposalHere != null -> {
                        Text("Clip gardé par l'appli : bon ?", color = SurfColors.Foam, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        Text("${clockOf(sessionStartMs + proposalHere.entry.startMs)} · ${durationLabel(proposalHere.entry.endMs - proposalHere.entry.startMs)}", color = SurfColors.Muted, fontSize = 11.sp)
                    }
                    else -> {
                        Text(if (busy) "Découpe en cours…" else "Une vague manque ? Maintiens le bouton pendant la vague", color = SurfColors.Foam, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        Text(
                            "Touche un clip sur la frise pour l'ajuster, le valider ou le rejeter" + (next?.let { " · prochain clip dans ${durationLabel(it.entry.startMs - positionMs)}" } ?: ""),
                            color = SurfColors.Muted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            if (proposalHere != null) {
                Text("Oui", color = Color(0xFF062A1C), fontWeight = FontWeight.ExtraBold, fontSize = 13.sp,
                    modifier = Modifier.clip(RoundedCornerShape(9.dp)).background(CKept).clickable(enabled = !busy) {
                        setKind(proposalHere, true); quickWho = proposalHere.entry.name; quickUntil = System.currentTimeMillis() + 7_000
                    }.padding(horizontal = 14.dp, vertical = 9.dp))
                Text("Non", color = Color(0xFFFFBF90), fontWeight = FontWeight.ExtraBold, fontSize = 13.sp,
                    modifier = Modifier.clip(RoundedCornerShape(9.dp)).background(Color(0xFF3A2412)).clickable(enabled = !busy) { setKind(proposalHere, false) }
                        .padding(horizontal = 14.dp, vertical = 9.dp))
            }
        }
        val down = holdFrom != null
        Box(
            Modifier.fillMaxWidth().height(if (landscape) 50.dp else 64.dp).clip(RoundedCornerShape(16.dp))
                .background(if (down) CAdded else Color(0xFF12324A)).border(2.dp, CAdded, RoundedCornerShape(16.dp))
                .pointerInput(busy, data) { detectTapGestures(onPress = { holdStart(); tryAwaitRelease(); holdEnd() }) },
            contentAlignment = Alignment.Center,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(if (down) "Vague en cours… relâche à la fin" else "Maintenir pendant la vague", color = if (down) Color(0xFF04213B) else Color(0xFFCFE6FF), fontWeight = FontWeight.ExtraBold, fontSize = 15.sp)
                if (!down && !landscape) Text("appuie au take-off, relâche quand elle finit", color = Color(0xFF9CC7EE), fontSize = 11.sp)
            }
        }
    }

    val whoChips: @Composable (String) -> Unit = { name ->
        val current = surfers[name]
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 2.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Qui ?", color = SurfColors.Muted, fontSize = 12.sp)
            names.forEach { n ->
                Row(
                    Modifier.clip(RoundedCornerShape(9.dp)).background(if (current == n) surferColor(n) else SurfColors.Card)
                        .clickable { setWho(name, n); quickWho = null; if (panel == "who") panel = null }.padding(horizontal = 11.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(Modifier.size(9.dp).clip(CircleShape).background(surferColor(n)))
                    Text(n, color = if (current == n) Color.Black else SurfColors.Foam, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                }
            }
            Text("＋", color = SurfColors.Foam, fontSize = 15.sp, modifier = Modifier.clip(RoundedCornerShape(9.dp)).background(SurfColors.Card).clickable { panel = "new"; selected = selected ?: name }.padding(horizontal = 12.dp, vertical = 7.dp))
            if (current != null) Text("Personne", color = SurfColors.Muted, fontSize = 12.sp, modifier = Modifier.clickable { setWho(name, null) }.padding(8.dp))
        }
    }

    val panels: @Composable () -> Unit = {
        val target = sel?.entry?.name ?: quickWho
        when {
            panel == "new" && target != null -> {
                var newName by remember { mutableStateOf("") }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = newName, onValueChange = { newName = it }, singleLine = true, label = { Text("Prénom") }, modifier = Modifier.weight(1f))
                    S3Button("OK", primary = true, enabled = newName.isNotBlank()) {
                        val n = MyWaves.capitalized(newName.trim())
                        myWaves.addName(n); names = myWaves.names(); setWho(target, n); panel = null; quickWho = null
                    }
                }
            }
            sel != null && panel == "who" -> whoChips(sel.entry.name)
            sel != null && panel == "bounds" -> Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("↻ en boucle", color = SurfColors.Aqua, fontSize = 12.sp)
                Pill("Début ici", enabled = !busy) { if (positionMs < sel.entry.endMs - 1_000) saveBounds(positionMs, sel.entry.endMs, sel, takeoffOf(sel).takeIf { it >= positionMs }) else say("Le début doit être avant la fin") }
                Pill("Fin ici", enabled = !busy) { if (positionMs > sel.entry.startMs + 1_000) saveBounds(sel.entry.startMs, positionMs, sel, takeoffOf(sel).takeIf { it <= positionMs }) else say("La fin doit être après le début") }
                Pill("Take-off ici", enabled = !busy) {
                    val t = positionMs.coerceIn(sel.entry.startMs, sel.entry.endMs)
                    prefs.edit().putLong("to_${sel.entry.name}", t).apply(); takeoffVersion++; setVerified(sel.entry.name); log("TAKE-OFF · ${sel.entry.name} · $t ms")
                }
            }
            sel == null && quickWho != null -> whoChips(quickWho!!)
            else -> {}
        }
    }

    val tools: @Composable () -> Unit = {
        Row(Modifier.fillMaxWidth().background(SurfColors.Deep).padding(horizontal = 4.dp, vertical = 6.dp), horizontalArrangement = Arrangement.SpaceAround, verticalAlignment = Alignment.CenterVertically) {
            if (sel == null) {
                Tool("▦", "Vagues ${good.size}") { sheet = "list" }
                Row(Modifier.clip(RoundedCornerShape(9.dp)).background(SurfColors.Card).padding(2.dp)) {
                    listOf(1f, 2f, 4f).forEach { v ->
                        Text("×${v.toInt()}", color = if (speed == v) SurfColors.Night else SurfColors.Muted, fontWeight = FontWeight.Bold, fontSize = 13.sp,
                            modifier = Modifier.clip(RoundedCornerShape(7.dp)).background(if (speed == v) SurfColors.Foam else Color.Transparent).clickable { speed = v }.padding(horizontal = 11.dp, vertical = 8.dp))
                    }
                }
                Tool("↗", "Partager") { player.pause(); sheet = "share" }
            } else {
                val st = stateOf(sel)
                Tool("✓", "Vague", on = st == WaveState.KEPT || st == WaveState.ADDED, color = CKept, enabled = !busy) { setKind(sel, true) }
                Tool("✕", "Pas une vague", on = st == WaveState.REJECTED, color = CRej, enabled = !busy) { setKind(sel, false) }
                Tool("●", "Surfeur", on = panel == "who") { panel = if (panel == "who") null else "who" }
                Tool("⟷", "Bornes", on = panel == "bounds", enabled = !busy) { panel = if (panel == "bounds") null else "bounds"; if (panel == "bounds") { seek(sel.entry.startMs); player.play() } }
                Tool("↗", "Partager", enabled = st != WaveState.REJECTED) { player.pause(); shareVideo(context, sel.video); log("PARTAGÉE · ${sel.entry.name}") }
                Tool("✔", "Terminé") { selected = null; panel = null }
            }
        }
    }

    val header: @Composable () -> Unit = {
        Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("‹", color = SurfColors.Foam, fontSize = 24.sp) }
            Column(Modifier.weight(1f)) {
                Text(title, color = SurfColors.Foam, fontSize = 15.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(if (data == null) "Chargement…" else "${java.text.SimpleDateFormat("EEEE d MMMM", java.util.Locale.FRANCE).format(java.util.Date(sessionStartMs)).replaceFirstChar { it.uppercase() }} · ${durationLabel(totalMs)}", color = SurfColors.Muted, fontSize = 11.sp)
            }
            Box {
                var menu by remember { mutableStateOf(false) }
                TextButton(onClick = { menu = true }) { Text("⋯", color = SurfColors.Foam, fontSize = 22.sp) }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("Copier le bilan (pour régler la détection)") }, enabled = data != null, onClick = {
                        menu = false
                        clipboard.setText(androidx.compose.ui.text.AnnotatedString(studioSummary(title, indexKey, sessionStartMs, waves, surfers) { stateOf(it) }))
                        say("Bilan copié : colle-le dans la conversation")
                    })
                }
            }
        }
    }

    Surface(color = SurfColors.Night, modifier = Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
            if (landscape) {
                Column(Modifier.fillMaxSize()) {
                    header()
                    Row(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        video(Modifier.weight(1f).fillMaxHeight().clip(RoundedCornerShape(10.dp)))
                        Column(Modifier.width(320.dp).fillMaxHeight().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            transport()
                            if (sel == null) relecture() else SelectedCard(sel, stateOf(sel), numberOf(sel), surfers[sel.entry.name], sessionStartMs, takeoffOf(sel))
                            panels()
                            if (waves.isNotEmpty()) waveStrip()
                            tools()
                        }
                    }
                    timeline()
                }
            } else {
                Column(Modifier.fillMaxSize()) {
                    header()
                    video(Modifier.fillMaxWidth().aspectRatio(16f / 9f))
                    transport()
                    timeline()
                    if (waves.isNotEmpty()) waveStrip()
                    Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (sel == null) relecture() else SelectedCard(sel, stateOf(sel), numberOf(sel), surfers[sel.entry.name], sessionStartMs, takeoffOf(sel))
                        panels()
                    }
                    tools()
                }
            }

            message?.let { m ->
                Text(
                    m, color = SurfColors.Night, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 76.dp, start = 16.dp, end = 16.dp)
                        .clip(RoundedCornerShape(12.dp)).background(SurfColors.Foam).clickable { message = null }.padding(horizontal = 14.dp, vertical = 10.dp),
                )
            }
            filmProgress?.let { p ->
                Column(
                    Modifier.align(Alignment.Center).padding(24.dp).clip(RoundedCornerShape(16.dp)).background(SurfColors.Card).padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text("Création du film : ${(p * 100).toInt()} %", color = SurfColors.Foam, fontWeight = FontWeight.Bold)
                    LinearProgressIndicator(progress = { p }, modifier = Modifier.width(240.dp), color = SurfColors.Aqua)
                    TextButton(onClick = { assembler?.cancelled = true }) { Text("Annuler") }
                }
            }
            if (sheet == "list") WaveListSheet(
                waves = waves.filter { it.entry.kind != IndexEntry.Kind.REJECTED } + waves.filter { it.entry.kind == IndexEntry.Kind.REJECTED },
                stateOf = { stateOf(it) }, numberOf = { numberOf(it) }, surfers = surfers, library = library, sessionStartMs = sessionStartMs,
                onPick = { w -> sheet = null; selected = w.entry.name; panel = null; seek(w.entry.startMs - 1_000) },
                onSurferFilm = { n, list -> sheet = null; shareFilm(list.map { it.video }, n) },
                onClose = { sheet = null },
            )
            if (sheet == "share") ShareStudioSheet(
                good = good, surfers = surfers,
                onSession = { sheet = null; shareFilm(good.map { it.video }, null) },
                onSurfer = { n, list -> sheet = null; shareFilm(list.map { it.video }, n) },
                onClose = { sheet = null },
            )
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------------
// Frise : tête de lecture fixe au centre, la frise défile ; pistes miniatures, vagues, take-off, relu.
// ---------------------------------------------------------------------------------------------------------------------

@Composable
private fun StudioTimeline(
    totalMs: Long,
    positionMs: Long,
    mpp: Float,
    onZoom: (Float) -> Unit,
    waves: List<SWave>,
    stateOf: (SWave) -> WaveState,
    numberOf: (SWave) -> Int,
    surfers: Map<String, String?>,
    takeoffOf: (SWave) -> Long,
    takeoffVersion: Int,
    selected: SWave?,
    hold: Long?,
    seen: List<LongRange>,
    parts: List<SessionPart>,
    prefix: LongArray,
    sessionStartMs: Long,
    height: androidx.compose.ui.unit.Dp,
    onScrub: (Long, Boolean) -> Unit,
    onSelect: (SWave?) -> Unit,
    onBounds: (SWave, Long, Long) -> Unit,
    onTakeoff: (SWave, Long) -> Unit,
) {
    val context = LocalContext.current
    val density = androidx.compose.ui.platform.LocalDensity.current
    val pos = rememberUpdatedState(positionMs)
    val zoom = rememberUpdatedState(mpp)
    val ws = rememberUpdatedState(waves)
    val selNow = rememberUpdatedState(selected)
    val total = rememberUpdatedState(totalMs)
    // Les actions changent à chaque affichage (elles dépendent des vidéos chargées) : le geste lit toujours les dernières.
    val scrubU = rememberUpdatedState(onScrub)
    val selectU = rememberUpdatedState(onSelect)
    val boundsU = rememberUpdatedState(onBounds)
    val takeoffU = rememberUpdatedState(onTakeoff)
    val zoomU = rememberUpdatedState(onZoom)
    val takeoffOfU = rememberUpdatedState(takeoffOf)
    // Bornes en cours de glissement (affichées avant l'enregistrement).
    var dragStart by remember { mutableStateOf<Long?>(null) }
    var dragEnd by remember { mutableStateOf<Long?>(null) }
    var dragTo by remember { mutableStateOf<Long?>(null) }
    var widthPx by remember { mutableFloatStateOf(1f) }

    // Miniatures à la demande, gardées en mémoire (les plus anciennes sont oubliées).
    val thumbs = remember { mutableStateMapOf<String, ImageBitmap>() }
    val order = remember { ArrayDeque<String>() }
    val tilePx = with(density) { 56.dp.toPx() }
    val quantum = listOf(2_000L, 5_000L, 10_000L, 30_000L, 60_000L, 120_000L, 300_000L).firstOrNull { it >= tilePx * mpp } ?: 600_000L
    val firstK = ((positionMs - widthPx / 2 * mpp) / quantum).toLong() - 1
    val lastK = ((positionMs + widthPx / 2 * mpp) / quantum).toLong() + 1
    val retrievers = remember { HashMap<Int, MediaMetadataRetriever>() }
    DisposableEffect(Unit) { onDispose { retrievers.values.forEach { runCatching { it.release() } }; retrievers.clear() } }
    LaunchedEffect(quantum, firstK, lastK, parts.size) {
        if (parts.isEmpty() || prefix.size < 2) return@LaunchedEffect
        for (k in firstK..lastK) {
            val t = k * quantum
            if (t < 0 || t >= totalMs) continue
            val key = "$quantum:$k"
            if (thumbs.containsKey(key)) continue
            val bmp = withContext(Dispatchers.IO) {
                var i = 0
                while (i < prefix.size - 2 && t >= prefix[i + 1]) i++
                try {
                    val r = retrievers.getOrPut(i) { MediaMetadataRetriever().also { it.setDataSource(context, parts[i].uri) } }
                    r.getScaledFrameAtTime((t - prefix[i]) * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 112, 63)?.asImageBitmap()
                } catch (_: Exception) { null }
            } ?: continue
            thumbs[key] = bmp
            order.addLast(key)
            while (order.size > 160) thumbs.remove(order.removeFirst())
        }
    }

    val label = remember(density) { android.graphics.Paint().apply { isAntiAlias = true; color = 0xFF8FA3AF.toInt(); textSize = with(density) { 10.sp.toPx() } } }
    val bold = remember(density) { android.graphics.Paint().apply { isAntiAlias = true; textSize = with(density) { 11.sp.toPx() }; typeface = android.graphics.Typeface.DEFAULT_BOLD } }

    Canvas(
        Modifier.fillMaxWidth().height(height).pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown()
                val w = size.width.toFloat()
                fun tAt(x: Float) = (pos.value + (x - w / 2) * zoom.value).toLong().coerceIn(0, total.value)
                fun xAt(t: Long) = w / 2 + (t - pos.value) / zoom.value
                val g = geometry(size.height.toFloat(), density.density)
                val s = selNow.value
                val y = down.position.y
                val x0 = down.position.x
                val grab = with(density) { 16.dp.toPx() }
                var mode = "pan"
                if (s != null && y in (g.wavesTop - grab / 2)..(g.annBottom + grab / 2)) {
                    when {
                        y < g.annTop && kotlin.math.abs(x0 - xAt(s.entry.startMs)) < grab -> mode = "start"
                        y < g.annTop && kotlin.math.abs(x0 - xAt(s.entry.endMs)) < grab -> mode = "end"
                        y >= g.wavesBottom - 4 && kotlin.math.abs(x0 - xAt(takeoffOfU.value(s))) < grab -> mode = "to"
                    }
                }
                val startPos = pos.value
                var moved = false
                var pinchDist = 0f
                val startZoom = zoom.value
                while (true) {
                    val ev = awaitPointerEvent()
                    val pressed = ev.changes.filter { it.pressed }
                    if (pressed.size >= 2) {
                        val d = (pressed[0].position - pressed[1].position).getDistance()
                        if (pinchDist == 0f) pinchDist = d else if (d > 10f) zoomU.value(startZoom * pinchDist / d)
                        moved = true
                        ev.changes.forEach { it.consume() }
                        continue
                    }
                    val c = ev.changes.firstOrNull() ?: break
                    if (!c.pressed) break
                    val dx = c.position.x - x0
                    if (kotlin.math.abs(dx) > 6f) moved = true
                    if (moved && pinchDist == 0f) when (mode) {
                        "pan" -> scrubU.value((startPos - dx * zoom.value).toLong().coerceIn(0, total.value), false)
                        "start" -> dragStart = tAt(c.position.x).coerceAtMost((dragEnd ?: s!!.entry.endMs) - 1_000)
                        "end" -> dragEnd = tAt(c.position.x).coerceAtLeast((dragStart ?: s!!.entry.startMs) + 1_000)
                        "to" -> dragTo = tAt(c.position.x).coerceIn(s!!.entry.startMs, s.entry.endMs)
                    }
                    c.consume()
                }
                when {
                    !moved && mode == "pan" -> {
                        val hit = if (y in g.wavesTop..g.annBottom) ws.value.firstOrNull { v -> x0 >= xAt(v.entry.startMs) - 6 && x0 <= xAt(v.entry.endMs) + 6 } else null
                        selectU.value(hit)
                    }
                    mode == "pan" && pinchDist == 0f -> scrubU.value(pos.value, true)
                    mode == "start" || mode == "end" -> {
                        val st = dragStart ?: s!!.entry.startMs
                        val en = dragEnd ?: s!!.entry.endMs
                        if (moved && (st != s!!.entry.startMs || en != s.entry.endMs)) boundsU.value(s, st, en)
                    }
                    mode == "to" -> dragTo?.let { takeoffU.value(s!!, it) }
                }
                dragStart = null; dragEnd = null; dragTo = null
            }
        },
    ) {
        widthPx = size.width
        val w = size.width
        val g = geometry(size.height, density.density)
        fun x(t: Long) = w / 2 + (t - positionMs) / mpp
        val from = positionMs - w / 2 * mpp
        val to = positionMs + w / 2 * mpp
        // Règle des heures.
        val steps = listOf(1_000L, 2_000L, 5_000L, 10_000L, 30_000L, 60_000L, 120_000L, 300_000L, 600_000L)
        val step = steps.firstOrNull { it / mpp >= 70 * density.density } ?: 600_000L
        var t = (from / step).toLong() * step
        while (t <= to) {
            if (t in 0..totalMs) {
                val xx = x(t)
                drawLine(Color(0xFF243746), Offset(xx, g.rulerBottom - 4), Offset(xx, size.height), 1f)
                drawContext.canvas.nativeCanvas.drawText(clockOf(sessionStartMs + t).let { if (step >= 60_000) it.substring(0, 5) else it }, xx + 3, g.rulerBottom - 6, label)
            }
            t += step
        }
        // Miniatures.
        for (k in firstK..lastK) {
            val tt = k * quantum
            if (tt < 0 || tt >= totalMs) continue
            val xx = x(tt)
            val wpx = (quantum / mpp).coerceAtMost(tilePx) - 2
            val img = thumbs["$quantum:$k"]
            if (img != null) drawImage(img, dstOffset = IntOffset(xx.toInt(), g.thumbsTop.toInt()), dstSize = IntSize(wpx.toInt().coerceAtLeast(1), (g.thumbsBottom - g.thumbsTop).toInt()))
            else drawRect(Color(0xFF1A2B36), Offset(xx, g.thumbsTop), Size(wpx.coerceAtLeast(1f), g.thumbsBottom - g.thumbsTop))
        }
        // Relu.
        seen.forEach { r -> val a = x(r.first); val b = x(r.last); if (b > 0 && a < w) drawRect(SurfColors.Aqua, Offset(a, g.thumbsBottom + 1), Size(b - a, 3 * density.density)) }
        // Vagues.
        drawRect(Color(0xFF0D1A22), Offset(0f, g.wavesTop), Size(w, g.wavesBottom - g.wavesTop))
        for (v in waves) {
            val isSel = selected?.entry?.name == v.entry.name
            val s0 = if (isSel) dragStart ?: v.entry.startMs else v.entry.startMs
            val e0 = if (isSel) dragEnd ?: v.entry.endMs else v.entry.endMs
            val a = x(s0); val b = x(e0)
            if (b < -20 || a > w + 20) continue
            val st = stateOf(v)
            val top = g.wavesTop + 3; val h = g.wavesBottom - g.wavesTop - 6
            when (st) {
                WaveState.PROPOSED -> {
                    drawRect(CKept.copy(alpha = 0.45f), Offset(a, top), Size(b - a, h))
                    drawRect(CKept, Offset(a, top), Size(b - a, h), style = Stroke(1.5f * density.density, pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 7f))))
                }
                WaveState.REJECTED -> {
                    drawRect(Color(0xFF3A2412), Offset(a, top), Size(b - a, h))
                    clipRect(a, top, b, top + h) { var xx = a - h; while (xx < b) { drawLine(CRej, Offset(xx, top + h), Offset(xx + h, top), 2f * density.density); xx += 7 * density.density } }
                }
                else -> drawRect(colorOfState(st), Offset(a, top), Size(b - a, h))
            }
            surfers[v.entry.name]?.let { drawRect(surferColor(it), Offset(a, top), Size(b - a, 4 * density.density)) }
            if (!v.exact) drawRect(Color.White.copy(alpha = 0.5f), Offset(a, top), Size(b - a, h), style = Stroke(1f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(3f, 4f))))
            if (b - a > 18 * density.density) {
                val txt = when (st) { WaveState.REJECTED -> "✕"; else -> "${numberOf(v)}" } +
                    (surfers[v.entry.name]?.takeIf { b - a > 70 * density.density }?.let { " · $it" } ?: "") + (if (!v.exact) " ≈" else "")
                bold.color = if (st == WaveState.REJECTED) 0xFFE6EDF1.toInt() else 0xFF05231C.toInt()
                drawContext.canvas.nativeCanvas.save()
                drawContext.canvas.nativeCanvas.clipRect(a, top, b, top + h)
                drawContext.canvas.nativeCanvas.drawText(txt, a + 5 * density.density, top + h - 7 * density.density, bold)
                drawContext.canvas.nativeCanvas.restore()
            }
            // Take-off.
            val tk = if (isSel) dragTo ?: takeoffOf(v) else takeoffOf(v)
            if (st != WaveState.REJECTED) {
                val xt = x(tk); val cy = (g.annTop + g.annBottom) / 2; val r = 6 * density.density
                val p = Path().apply { moveTo(xt, cy - r); lineTo(xt + r, cy); lineTo(xt, cy + r); lineTo(xt - r, cy); close() }
                drawPath(p, if (isSel) SurfColors.Warn else Color(0xBFF1F4F5))
            }
            if (isSel) {
                drawRect(SurfColors.Foam, Offset(a, top - 1), Size(b - a, h + 2), style = Stroke(2 * density.density))
                for (xx in listOf(a, b)) {
                    drawRoundRect(SurfColors.Foam, Offset(xx - 6 * density.density, g.wavesTop - 3 * density.density), Size(12 * density.density, g.wavesBottom - g.wavesTop + 6 * density.density), CornerRadius(4 * density.density))
                    drawRect(SurfColors.Night, Offset(xx - 1 * density.density, g.wavesTop + 8 * density.density), Size(2 * density.density, g.wavesBottom - g.wavesTop - 16 * density.density))
                }
            }
        }
        hold?.let { hs -> val a = x(hs); drawRect(CAdded.copy(alpha = 0.55f), Offset(minOf(a, w / 2), g.wavesTop + 3), Size(kotlin.math.abs(w / 2 - a), g.wavesBottom - g.wavesTop - 6)) }
        // Hors session.
        val xs = x(0); val xe = x(totalMs)
        if (xs > 0) drawRect(Color(0x66000000), Offset.Zero, Size(xs, size.height))
        if (xe < w) drawRect(Color(0x66000000), Offset(xe, 0f), Size(w - xe, size.height))
        // Tête de lecture.
        drawRect(SurfColors.Aqua, Offset(w / 2 - density.density, 2f), Size(2 * density.density, size.height))
        drawPath(Path().apply { moveTo(w / 2 - 7 * density.density, 0f); lineTo(w / 2 + 7 * density.density, 0f); lineTo(w / 2, 8 * density.density); close() }, SurfColors.Aqua)
    }
}

private class TlGeometry(val rulerBottom: Float, val thumbsTop: Float, val thumbsBottom: Float, val wavesTop: Float, val wavesBottom: Float, val annTop: Float, val annBottom: Float)

private fun geometry(h: Float, d: Float): TlGeometry {
    val ruler = 16 * d
    val rest = h - ruler
    val thumbs = rest * 0.36f
    val waves = rest * 0.40f
    val wavesTop = ruler + thumbs + 6 * d
    return TlGeometry(ruler, ruler, ruler + thumbs, wavesTop, wavesTop + waves, wavesTop + waves + 2 * d, h - 2 * d)
}

/** Toute la session en petit : vagues, partie relue, fenêtre visible. Toucher ou glisser pour aller loin. */
@Composable
private fun MiniMap(totalMs: Long, positionMs: Long, mpp: Float, marks: List<Triple<Long, Long, Color>>, seen: List<LongRange>, onSeek: (Long) -> Unit) {
    var wpx by remember { mutableFloatStateOf(1f) }
    val total = rememberUpdatedState(totalMs)
    val seekU = rememberUpdatedState(onSeek)
    Canvas(
        Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp).height(18.dp).pointerInput(Unit) {
            awaitEachGesture {
                val d = awaitFirstDown()
                seekU.value((d.position.x / size.width * total.value).toLong())
                while (true) {
                    val ev = awaitPointerEvent(); val c = ev.changes.firstOrNull() ?: break
                    if (!c.pressed) break
                    seekU.value((c.position.x / size.width * total.value).toLong().coerceIn(0, total.value)); c.consume()
                }
            }
        },
    ) {
        wpx = size.width
        if (totalMs <= 0) return@Canvas
        drawRoundRect(Color(0xFF111F28), cornerRadius = CornerRadius(4.dp.toPx()))
        seen.forEach { r -> drawRect(SurfColors.Aqua, Offset(r.first.toFloat() / totalMs * size.width, 0f), Size(((r.last - r.first).toFloat() / totalMs * size.width).coerceAtLeast(1f), 2.dp.toPx())) }
        marks.forEach { (a, b, c) -> drawRect(c, Offset(a.toFloat() / totalMs * size.width, 4.dp.toPx()), Size(((b - a).toFloat() / totalMs * size.width).coerceAtLeast(2f), size.height - 7.dp.toPx())) }
        // Largeur visible de la frise ≈ largeur de l'écran.
        val win = size.width * mpp
        val a = (positionMs - win / 2) / totalMs * size.width
        val b = (positionMs + win / 2) / totalMs * size.width
        drawRect(SurfColors.Foam, Offset(a.coerceAtLeast(0f), 0.5f), Size((b.coerceAtMost(size.width) - a.coerceAtLeast(0f)).coerceAtLeast(3f), size.height - 1f), style = Stroke(1.5f))
    }
}

// ---------------------------------------------------------------------------------------------------------------------
// Petits éléments.
// ---------------------------------------------------------------------------------------------------------------------

@Composable
private fun SelectedCard(w: SWave, st: WaveState, number: Int, who: String?, sessionStartMs: Long, takeoff: Long) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(SurfColors.Card).border(1.dp, colorOfState(st), RoundedCornerShape(12.dp)).padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                "Vague $number · " + when (st) { WaveState.PROPOSED -> "gardée par l'appli"; WaveState.KEPT -> "validée"; WaveState.ADDED -> "ajoutée"; WaveState.REJECTED -> "rejetée" } + (who?.let { " · $it" } ?: ""),
                color = SurfColors.Foam, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
            )
            Text(
                "${clockOf(sessionStartMs + w.entry.startMs)} → ${clockOf(sessionStartMs + w.entry.endMs)} · ${durationLabel(w.entry.endMs - w.entry.startMs)} · take-off ${clockOf(sessionStartMs + takeoff)}" + if (!w.exact) " · ≈ à la minute" else "",
                color = SurfColors.Muted, fontSize = 11.sp,
            )
            Text("Tire les poignées blanches (début, fin) ou le losange (take-off) sur la frise", color = SurfColors.Muted, fontSize = 11.sp)
        }
    }
}

@Composable
private fun Glyph(text: String, description: String, small: Boolean = false, onClick: () -> Unit) {
    Box(
        Modifier.size(if (small) 36.dp else 44.dp).clip(RoundedCornerShape(10.dp)).clickable(onClickLabel = description, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Text(text, color = SurfColors.Foam, fontSize = if (small) 18.sp else 16.sp, fontWeight = FontWeight.Bold) }
}

@Composable
private fun Tool(icon: String, label: String, on: Boolean = false, color: Color = SurfColors.Aqua, enabled: Boolean = true, onClick: () -> Unit) {
    Column(
        Modifier.clip(RoundedCornerShape(10.dp)).clickable(enabled = enabled, onClick = onClick).padding(horizontal = 6.dp, vertical = 4.dp).heightIn(min = 44.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
    ) {
        val c = if (!enabled) SurfColors.Muted.copy(alpha = 0.4f) else if (on) color else SurfColors.Foam
        Text(icon, color = c, fontSize = 18.sp, fontWeight = FontWeight.Bold)
        Text(label, color = c, fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

@Composable
private fun Pill(text: String, enabled: Boolean = true, onClick: () -> Unit) {
    Text(
        text, color = if (enabled) SurfColors.Foam else SurfColors.Muted, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
        modifier = Modifier.clip(RoundedCornerShape(9.dp)).background(SurfColors.Card).clickable(enabled = enabled, onClick = onClick).padding(horizontal = 12.dp, vertical = 9.dp),
    )
}

private fun colorOfState(s: WaveState) = when (s) {
    WaveState.PROPOSED -> CKept.copy(alpha = 0.6f)
    WaveState.KEPT -> CKept
    WaveState.ADDED -> CAdded
    WaveState.REJECTED -> CRej
}

@Composable
private fun WaveListSheet(
    waves: List<SWave>,
    stateOf: (SWave) -> WaveState,
    numberOf: (SWave) -> Int,
    surfers: Map<String, String?>,
    library: VideoLibrary,
    sessionStartMs: Long,
    onPick: (SWave) -> Unit,
    onSurferFilm: (String, List<SWave>) -> Unit,
    onClose: () -> Unit,
) {
    var filter by remember { mutableStateOf("all") }
    val names = waves.mapNotNull { surfers[it.entry.name] }.distinct()
    val shown = waves.filter { w ->
        val st = stateOf(w)
        when {
            filter == "all" -> st != WaveState.REJECTED
            filter == "prop" -> st == WaveState.PROPOSED
            filter == "ok" -> st == WaveState.KEPT || st == WaveState.ADDED
            filter == "rej" -> st == WaveState.REJECTED
            filter.startsWith("s:") -> surfers[w.entry.name] == filter.removePrefix("s:") && st != WaveState.REJECTED
            else -> true
        }
    }
    Box(Modifier.fillMaxSize().background(Color(0x99000000)).clickable(onClick = onClose)) {
        Column(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().heightIn(max = 620.dp).clip(RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp))
                .background(SurfColors.Card).clickable(enabled = false) {}.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("Vagues de la session", color = SurfColors.Foam, fontSize = 17.sp, fontWeight = FontWeight.Bold)
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                (listOf("all" to "Toutes", "prop" to "À valider", "ok" to "Validées", "rej" to "Rejetées") + names.map { "s:$it" to it }).forEach { (k, l) ->
                    S3Chip(l, filter == k) { filter = k }
                }
            }
            LazyVerticalGrid(GridCells.Adaptive(110.dp), Modifier.weight(1f, fill = false), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(shown, key = { it.entry.name }) { w ->
                    val st = stateOf(w)
                    Box(Modifier.aspectRatio(16f / 9f).clip(RoundedCornerShape(8.dp)).clickable { onPick(w) }) {
                        S3Thumb(library, w.video, Modifier.fillMaxSize())
                        Text(if (st == WaveState.REJECTED) "✕" else "${numberOf(w)}", color = Color.White, fontWeight = FontWeight.ExtraBold, fontSize = 12.sp, modifier = Modifier.padding(5.dp))
                        Row(Modifier.align(Alignment.BottomStart).fillMaxWidth().background(Color(0xAA000000)).padding(horizontal = 5.dp, vertical = 3.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(surfers[w.entry.name] ?: "?", color = Color.White, fontSize = 10.5.sp, maxLines = 1)
                            Text(durationLabel(w.entry.endMs - w.entry.startMs), color = Color.White, fontSize = 10.5.sp)
                        }
                        Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(3.dp).background(colorOfState(st)))
                    }
                }
            }
            if (filter.startsWith("s:") && shown.isNotEmpty()) {
                val n = filter.removePrefix("s:")
                S3Button("Film de $n · vague après vague (${shown.size})", Modifier.fillMaxWidth(), primary = true) {
                    onSurferFilm(n, shown.filter { stateOf(it) == WaveState.KEPT || stateOf(it) == WaveState.ADDED || stateOf(it) == WaveState.PROPOSED })
                }
            }
        }
    }
}

@Composable
private fun ShareStudioSheet(good: List<SWave>, surfers: Map<String, String?>, onSession: () -> Unit, onSurfer: (String, List<SWave>) -> Unit, onClose: () -> Unit) {
    val bySurfer = good.groupBy { surfers[it.entry.name] }.filterKeys { it != null }.mapKeys { it.key!! }
    Box(Modifier.fillMaxSize().background(Color(0x99000000)).clickable(onClick = onClose)) {
        Column(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().clip(RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp))
                .background(SurfColors.Card).clickable(enabled = false) {}.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Partager un film", color = SurfColors.Foam, fontSize = 17.sp, fontWeight = FontWeight.Bold)
            Text("Les vagues validées à la suite, dans l'ordre. Pour une seule vague : touche-la sur la frise, puis « Partager ».", color = SurfColors.Muted, fontSize = 12.sp)
            S3Row("Film de la session", "${good.size} vagues · ${durationLabel(good.sumOf { it.entry.endMs - it.entry.startMs })}", enabled = good.isNotEmpty(), onClick = onSession)
            bySurfer.forEach { (n, list) -> S3Row("Film de $n", "${list.size} vagues · ${durationLabel(list.sumOf { it.entry.endMs - it.entry.startMs })}") { onSurfer(n, list) } }
            if (good.isEmpty()) Text("Valide d'abord des vagues (Oui, ou le bouton maintenu).", color = SurfColors.Warn, fontSize = 12.sp)
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------------
// Outils.
// ---------------------------------------------------------------------------------------------------------------------

private fun clockOf(ms: Long): String = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.FRANCE).format(java.util.Date(ms))

private fun durationLabel(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    return if (s >= 3600) "%d h %02d".format(s / 3600, s / 60 % 60) else if (s >= 60) "%d min %02d".format(s / 60, s % 60) else "$s s"
}

internal fun parseSeen(text: String?): List<LongRange> = text?.split(',')?.mapNotNull { p ->
    val (a, b) = p.split('-').mapNotNull { it.toLongOrNull() }.takeIf { it.size == 2 } ?: return@mapNotNull null
    if (b > a) a..b else null
} ?: emptyList()

/** Ajoute une plage relue et fusionne celles qui se touchent. */
internal fun addRange(list: List<LongRange>, a: Long, b: Long): List<LongRange> {
    if (b <= a) return list
    val all = (list + listOf(a..b)).sortedBy { it.first }
    val out = ArrayList<LongRange>()
    for (r in all) {
        val last = out.lastOrNull()
        if (last != null && r.first <= last.last + 300) out[out.size - 1] = last.first..maxOf(last.last, r.last) else out += r
    }
    return out
}

private fun studioSummary(title: String, key: String, sessionStartMs: Long, waves: List<SWave>, surfers: Map<String, String?>, stateOf: (SWave) -> WaveState): String {
    val f = java.text.SimpleDateFormat("HH:mm:ss.S", java.util.Locale.FRANCE)
    val day = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.FRANCE).format(java.util.Date(sessionStartMs))
    return buildString {
        appendLine("SurfCam bilan · $day · $title · $key")
        appendLine("${waves.count { stateOf(it) == WaveState.KEPT }} validées · ${waves.count { stateOf(it) == WaveState.ADDED }} ajoutées · ${waves.count { stateOf(it) == WaveState.PROPOSED }} gardées par l'appli non vues · ${waves.count { stateOf(it) == WaveState.REJECTED }} rejetées")
        appendLine("n;tri;début;fin;durée_s;début_ms;fin_ms;surfeur;clip;exact")
        waves.forEachIndexed { i, w ->
            val e = w.entry
            val tri = when (stateOf(w)) { WaveState.KEPT -> "GARDÉE"; WaveState.ADDED -> "AJOUTÉE"; WaveState.PROPOSED -> "PROPOSÉE"; WaveState.REJECTED -> "REJETÉE" }
            appendLine(listOf(i + 1, tri, f.format(java.util.Date(sessionStartMs + e.startMs)), f.format(java.util.Date(sessionStartMs + e.endMs)),
                "%.1f".format(java.util.Locale.US, (e.endMs - e.startMs) / 1000.0), e.startMs, e.endMs, surfers[e.name] ?: "", e.name, if (w.exact) "oui" else "minute").joinToString(";"))
        }
    }
}
