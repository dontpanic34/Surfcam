package com.surfcam.app.presentation

import android.view.TextureView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import com.surfcam.app.data.library.ClipCutter
import com.surfcam.app.data.library.LibraryVideo
import com.surfcam.app.data.library.MyWaves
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

/** Une vague de la session, telle que la revue l'affiche. */
private data class ReviewWave(val entry: IndexEntry, val video: LibraryVideo)

/** Bornes en cours de réglage : nouvelle vague ([target] null) ou vague existante à ajuster. */
/** Vague en cours d'ajout ou d'ajustement ; endMs = -1 tant que la fin n'est pas marquée. */
private data class Edit(val startMs: Long, val endMs: Long, val target: ReviewWave?)

private class ReviewData(val parts: List<SessionPart>, val waves: List<ReviewWave>, val exact: Boolean)

private val KeptColor = Color(0xFF46D39A)
private val RejectedColor = Color(0xFFFFA24D)
private val AddedColor = Color(0xFF6FB7FF)

private fun colorOf(kind: IndexEntry.Kind) = when (kind) {
    IndexEntry.Kind.KEPT -> KeptColor
    IndexEntry.Kind.REJECTED -> RejectedColor
    IndexEntry.Kind.ADDED -> AddedColor
}

/**
 * Revue d'une session, après le surf : le film complet (les morceaux de 2 minutes enchaînés, sans assemblage) avec, sur la
 * barre de lecture, un trait par vague — vert gardée par l'appli, orange vue puis rejetée, bleu ajoutée à la main. On voit
 * d'un coup d'œil si une vague manque, on l'ajoute là où elle est, on corrige les erreurs, on dit qui surfe, et on fait le
 * film d'un surfeur.
 *
 * @param parts les morceaux de la session, dans l'ordre
 * @param sessionStartMs heure de début de la session (pour nommer les vagues ajoutées)
 * @param fallback vagues et rejets à placer d'après leur nom (à la minute près) si la session n'a ni index ni rapport
 */
@Composable
fun SessionReviewScreen(
    title: String,
    parts: List<LibraryVideo>,
    /** Nom de la partie 01 de la session (clé de son index), même quand la session a été recollée en un seul film. */
    indexKey: String = parts.first().name.removeSuffix(".mp4"),
    sessionStartMs: Long,
    fallback: (all: List<LibraryVideo>, rejected: List<LibraryVideo>) -> List<IndexEntry>,
    onMontage: (title: String, waves: List<LibraryVideo>) -> Unit,
    onBack: () -> Unit,
    /** Ouvrir directement l'ajustement de cette vague (nom du clip), venue du lecteur ; [onEditConsumed] quand c'est fait. */
    editWave: String? = null,
    onEditConsumed: () -> Unit = {},
) {
    val context = LocalContext.current
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val library = remember { VideoLibrary(context) }
    val index = remember { SessionIndexStore(context) }
    val myWaves = remember { MyWaves(context) }
    val firstPart = indexKey
    BackHandler(onBack = onBack)

    var reload by remember { mutableIntStateOf(0) }
    val data by produceState<ReviewData?>(null, reload) {
        value = withContext(Dispatchers.IO) {
            val measured = ClipCutter(context).measure(parts.map { it.uri }, parts.map { it.durationMs })
            val all = library.list()
            val rejected = library.listRejected()
            val byName = (all + rejected).associateBy { it.name.removeSuffix(".mp4") }
            val stored = index.read(firstPart)
            val entries = stored ?: fallback(all, rejected)
            val waves = entries.mapNotNull { e -> byName[e.name]?.let { ReviewWave(e, it) } }.sortedBy { it.entry.startMs }
                .distinctBy { it.entry.name to it.entry.startMs } // une même ligne notée deux fois dans l'index
            ReviewData(measured, waves, stored != null)
        }
    }

    val player = remember { ExoPlayer.Builder(context).build() }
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
    var speed by remember { mutableStateOf(1f) }
    // Suit la lecture en continu. Relancé quand les durées des morceaux sont connues : avant, la boucle gardait une table vide
    // et le curseur ne bougeait que lorsqu'on sautait quelque part.
    LaunchedEffect(player, prefix) {
        while (true) {
            val i = player.currentMediaItemIndex
            if (i in 0 until prefix.size - 1) positionMs = prefix[i] + player.currentPosition.coerceAtLeast(0)
            playing = player.isPlaying
            delay(100)
        }
    }

    // Au retour d'un film (ou d'un partage), la revue reprend là où on en était, liste comprise.
    var restored by remember { mutableStateOf(false) }
    LaunchedEffect(prefix) {
        if (!restored && prefix.size >= 2) {
            restored = true
            if (editWave == null) ReviewMemory.position[indexKey]?.let { ms ->
                var i = 0
                while (i < prefix.size - 2 && ms >= prefix[i + 1]) i++
                player.seekTo(i, ms - prefix[i]); positionMs = ms
            }
        }
    }
    LaunchedEffect(positionMs) { if (restored) ReviewMemory.position[indexKey] = positionMs }

    fun seek(ms: Long) {
        if (prefix.size < 2) return
        val t = ms.coerceIn(0, (totalMs - 1).coerceAtLeast(0))
        var i = 0
        while (i < prefix.size - 2 && t >= prefix[i + 1]) i++
        player.seekTo(i, t - prefix[i])
        positionMs = t
    }

    var message by remember { mutableStateOf<String?>(null) }
    /** Nom du clip qu'on vient d'ajouter ou d'ajuster : un bouton « Partager » s'affiche à côté du message. */
    var justSaved by remember { mutableStateOf<String?>(null) }
    var adding by remember { mutableStateOf<Edit?>(null) }
    val day = remember(sessionStartMs) { java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.FRANCE).format(java.util.Date(sessionStartMs)) }
    fun log(text: String) = index.logCorrection(day, "session $firstPart · $text")
    var busy by remember { mutableStateOf(false) }
    var whoFor by remember { mutableStateOf<ReviewWave?>(null) }
    var names by remember { mutableStateOf(myWaves.names()) }
    var surferVersion by remember { mutableIntStateOf(0) }
    LaunchedEffect(data, prefix) {
        val w = editWave?.let { n -> data?.waves?.firstOrNull { it.entry.name == n } } ?: return@LaunchedEffect
        if (prefix.size < 2) return@LaunchedEffect
        adding = Edit(w.entry.startMs, w.entry.endMs, w)
        val ms = (w.entry.startMs - 3_000).coerceAtLeast(0)
        var i = 0
        while (i < prefix.size - 2 && ms >= prefix[i + 1]) i++
        player.seekTo(i, ms - prefix[i]); positionMs = ms
        player.play()
        onEditConsumed()
    }

    val waves = data?.waves ?: emptyList()
    val current = waves.lastOrNull { positionMs in it.entry.startMs..it.entry.endMs }
    /** Qui surfe chaque vague, et le numéro de la vague pour ce surfeur dans la session (« Dorian · vague 2 »). Les rejetées ne comptent pas. */
    val surfers = remember(waves, surferVersion) { waves.associate { it.entry.name to myWaves.surferOf(it.video.name) } }
    val surferRank = remember(surfers, waves) {
        val count = HashMap<String, Int>()
        waves.filter { it.entry.kind != IndexEntry.Kind.REJECTED }.mapNotNull { w ->
            surfers[w.entry.name]?.let { name -> w.entry.name to count.merge(name, 1, Int::plus)!! }
        }.toMap()
    }
    fun surferTitle(w: ReviewWave): String? = surfers[w.entry.name]?.let { name -> surferRank[w.entry.name]?.let { "$name · vague $it" } ?: name }
    /**
     * La vague à mettre en avant dans la liste : celle qu'on lit (on y entre 2 s avant son début, puisque « ‹ Vague »,
     * « Vague › » et la liste se placent juste avant), sinon la prochaine. Ainsi une ligne est toujours mise en avant
     * et la liste avance toute seule au fil de la lecture.
     */
    val focus = current
        ?: waves.firstOrNull { positionMs in (it.entry.startMs - 2_000)..it.entry.endMs }
        ?: waves.firstOrNull { it.entry.startMs > positionMs }
    val focusPlaying = focus != null && positionMs >= focus.entry.startMs - 2_000

    fun setKind(w: ReviewWave, keep: Boolean) {
        justSaved = null
        busy = true
        scope.launch {
            val newName = withContext(Dispatchers.IO) {
                if (keep) library.promoteRejected(w.video) else library.demoteToReject(w.video)
            }
            if (newName != null) {
                val kind = if (keep) IndexEntry.Kind.KEPT else IndexEntry.Kind.REJECTED
                withContext(Dispatchers.IO) {
                    index.update(firstPart, w.entry.name, newName, kind)
                    myWaves.rename(w.video.name.removeSuffix(".mp4"), newName)
                }
                log((if (keep) "C'EST UNE VAGUE" else "PAS UNE VAGUE") + " · ${w.entry.name} → $newName · ${w.entry.startMs} → ${w.entry.endMs} ms")
                message = if (keep) "Gardée comme vague : $newName" else "Rangée dans « Vagues rejetées » (rien n'est supprimé)."
            } else {
                message = "Impossible de changer cette vague."
            }
            busy = false
            reload++
        }
    }

    /**
     * Enregistre une vague ajoutée, ou les nouvelles bornes d'une vague existante : le clip est redécoupé dans le film complet,
     * l'ancien fichier est ensuite retiré (son contenu reste dans le film de la session), le prénom et la vignette suivent.
     */
    fun saveEdit(edit: Edit) {
        val d = data ?: return
        val (startMs, endMs, target) = edit
        busy = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                val taken = library.list().map { it.name.removeSuffix(".mp4") }.toSet()
                var n = 1
                while (VideoNaming.clipName(sessionStartMs + startMs, n) in taken) n++
                val name = VideoNaming.clipName(sessionStartMs + startMs, n)
                val error = ClipCutter(context).cut(d.parts, startMs * 1000, endMs * 1000, "$name.mp4")
                if (error == null) {
                    if (target == null) {
                        index.append(firstPart, IndexEntry(name, startMs, endMs, IndexEntry.Kind.ADDED))
                        log("AJOUTÉE · $name · $startMs → $endMs ms")
                    } else {
                        val old = target.video.name.removeSuffix(".mp4")
                        myWaves.rename(old, name)
                        com.surfcam.app.data.library.ClipReplacements.note(target.video.key, old, name)
                        if (!library.delete(target.video)) library.demoteToReject(target.video)
                        // Ajuster un rejet, c'est dire que c'était une vague : le nouveau clip est un clip normal, gardé.
                        val kind = if (target.entry.kind == IndexEntry.Kind.REJECTED) IndexEntry.Kind.KEPT else target.entry.kind
                        index.replace(firstPart, target.entry.name, IndexEntry(name, startMs, endMs, kind))
                        log("AJUSTÉE · $old → $name · début ${target.entry.startMs} → $startMs ms (${startMs - target.entry.startMs} ms) · fin ${target.entry.endMs} → $endMs ms (${endMs - target.entry.endMs} ms)")
                    }
                }
                error to name
            }
            busy = false
            adding = null
            justSaved = if (result.first == null) result.second else null
            message = result.first?.let { "Impossible : $it" } ?: if (target == null) "Vague ajoutée : ${result.second}" else "Vague ajustée : ${result.second}"
            reload++
        }
    }

    Surface(color = SurfColors.Night, modifier = Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
            // En-tête : retour, titre, bilan.
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onBack) { Text("‹ Retour", color = SurfColors.Aqua) }
                Column(Modifier.weight(1f)) {
                    Text(title, color = SurfColors.Foam, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                    val k = waves.count { it.entry.kind == IndexEntry.Kind.KEPT }
                    val r = waves.count { it.entry.kind == IndexEntry.Kind.REJECTED }
                    val a = waves.count { it.entry.kind == IndexEntry.Kind.ADDED }
                    Text(
                        if (data == null) "Chargement…" else "$k gardées · $r rejetées · $a ajoutées" + if (data?.exact == false) " · positions à la minute près" else "",
                        color = SurfColors.Muted, fontSize = 12.sp,
                    )
                }
                // Copie le tri de la session (heures de chaque vague, gardée / rejetée / ajoutée, surfeur) pour le coller
                // dans une conversation et régler la détection.
                Box {
                    var menu by remember { mutableStateOf(false) }
                    TextButton(onClick = { menu = true }) { Text("⋯", color = SurfColors.Foam, fontSize = 22.sp) }
                    androidx.compose.material3.DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        androidx.compose.material3.DropdownMenuItem(
                            text = { Text("Copier le bilan (pour régler la détection)") }, enabled = data != null,
                            onClick = {
                                menu = false
                                clipboard.setText(androidx.compose.ui.text.AnnotatedString(reviewSummary(title, firstPart, sessionStartMs, waves, surfers)))
                                message = "Bilan copié : colle-le dans la conversation."
                            },
                        )
                    }
                }
            }

            // Films des surfeurs, toujours visibles en haut (plus besoin de descendre sous toutes les vagues).
            val good = waves.filter { it.entry.kind != IndexEntry.Kind.REJECTED }
            val bySurfer = good.groupBy { surfers[it.entry.name] }.filterKeys { it != null }.toList().sortedByDescending { it.second.size }
            if (good.isNotEmpty()) {
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 10.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Films", color = SurfColors.Muted, fontSize = 12.sp)
                    bySurfer.forEach { (name, list) ->
                        Text(
                            "▶ ${name!!} · ${list.size}", color = Color.Black, fontSize = 13.sp, fontWeight = FontWeight.Bold,
                            modifier = Modifier.clip(RoundedCornerShape(14.dp)).background(surferColor(name))
                                .clickable { player.pause(); onMontage("Film de $name", list.map { it.video }) }.padding(horizontal = 10.dp, vertical = 5.dp),
                        )
                    }
                    Text(
                        "▶ Toutes · ${good.size}", color = SurfColors.Foam, fontSize = 13.sp,
                        modifier = Modifier.clip(RoundedCornerShape(14.dp)).border(1.dp, SurfColors.Line, RoundedCornerShape(14.dp))
                            .clickable { player.pause(); onMontage(title, good.map { it.video }) }.padding(horizontal = 10.dp, vertical = 5.dp),
                    )
                }
            }

            // Vidéo.
            Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(Color.Black)) {
                AndroidView(modifier = Modifier.fillMaxSize(), factory = { ctx -> TextureView(ctx).also { player.setVideoTextureView(it) } })
                current?.let { w ->
                    Text(
                        surferTitle(w) ?: (when (w.entry.kind) { IndexEntry.Kind.KEPT -> "Vague ${waves.indexOf(w) + 1}"; IndexEntry.Kind.REJECTED -> "Rejetée"; IndexEntry.Kind.ADDED -> "Ajoutée" }),
                        color = Color.Black, fontSize = 13.sp, fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(8.dp).clip(RoundedCornerShape(6.dp)).background(colorOf(w.entry.kind)).padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
            }

            // Fil de lecture avec les vagues.
            Timeline(totalMs, positionMs, waves, sessionStartMs, surfers, adding?.let { it.startMs to (if (it.endMs > it.startMs) it.endMs else positionMs) }, onSeek = { seek(it) }, modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp))
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(clockOf(sessionStartMs + positionMs), color = SurfColors.Foam, fontSize = 13.sp)
                Text("${durationText(positionMs)} / ${durationText(totalMs)}", color = SurfColors.Muted, fontSize = 13.sp)
            }

            // Commandes.
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                SmallAction("‹ Vague") { waves.lastOrNull { it.entry.startMs < positionMs - 3000 }?.let { seek(it.entry.startMs) } }
                SmallAction("−10 s") { seek(positionMs - 10_000) }
                Button(onClick = { if (player.isPlaying) player.pause() else player.play() }, colors = ButtonDefaults.buttonColors(containerColor = SurfColors.Aqua)) {
                    Text(if (playing) "Pause" else "Lire", color = SurfColors.OnAqua, fontWeight = FontWeight.Bold)
                }
                SmallAction("+10 s") { seek(positionMs + 10_000) }
                SmallAction("Vague ›") { waves.firstOrNull { it.entry.startMs > positionMs + 500 }?.let { seek(it.entry.startMs) } }
            }
            val edit = adding
            if (edit == null) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Vitesse", color = SurfColors.Muted, fontSize = 12.sp)
                    listOf(1f, 2f, 4f).forEach { s ->
                        SmallAction("×${s.toInt()}", selected = speed == s) { speed = s; player.setPlaybackSpeed(s) }
                    }
                    Spacer(Modifier.weight(1f))
                    Button(
                        onClick = { justSaved = null; message = null; adding = Edit(positionMs, -1, null); player.play() },
                        enabled = data != null && !busy,
                        colors = ButtonDefaults.buttonColors(containerColor = AddedColor),
                    ) { Text("+ Vague ici", color = Color.Black, fontWeight = FontWeight.Bold) }
                }
            } else {
                // Marquage en direct : la vidéo continue, on touche « Début ici » puis « Fin ici » au bon moment.
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 2.dp).clip(RoundedCornerShape(10.dp))
                        .background(SurfColors.Card).border(2.dp, AddedColor, RoundedCornerShape(10.dp)).padding(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    val s0 = edit.startMs
                    val e0 = edit.endMs
                    Text(
                        (if (edit.target == null) "Nouvelle vague" else "Ajuster ${surferTitle(edit.target) ?: "la vague ${waves.indexOf(edit.target) + 1}"}") +
                            " : début ${clockOf(sessionStartMs + s0)} · fin " + (if (e0 > s0) "${clockOf(sessionStartMs + e0)} (${(e0 - s0) / 1000} s)" else "à marquer"),
                        color = SurfColors.Foam, fontSize = 13.sp, fontWeight = FontWeight.Bold,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                val e = if (edit.endMs > positionMs + 1000) edit.endMs else -1
                                adding = edit.copy(startMs = positionMs, endMs = e)
                            },
                            enabled = !busy, modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.buttonColors(containerColor = AddedColor),
                        ) { Text("Début ici", color = Color.Black, fontWeight = FontWeight.Bold) }
                        Button(
                            onClick = {
                                if (positionMs > edit.startMs + 1000) { adding = edit.copy(endMs = positionMs); player.pause(); message = null }
                                else message = "La fin doit être après le début."
                            },
                            enabled = !busy, modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.buttonColors(containerColor = AddedColor),
                        ) { Text("Fin ici", color = Color.Black, fontWeight = FontWeight.Bold) }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (busy) Text("Découpe en cours…", color = SurfColors.Muted, fontSize = 12.sp)
                        Spacer(Modifier.weight(1f))
                        if (e0 > s0) SmallAction("Revoir") { seek(s0); player.play() }
                        SmallAction("Annuler") { if (!busy) { adding = null; message = null } }
                        SmallAction("Enregistrer", selected = true) { if (!busy && e0 > s0) { player.pause(); saveEdit(edit) } }
                    }
                }
            }
            message?.let {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(it, color = SurfColors.Warn, fontSize = 12.sp, modifier = Modifier.weight(1f))
                    val saved = justSaved?.let { n -> waves.firstOrNull { w -> w.entry.name == n } }
                    if (saved != null) {
                        TextButton(onClick = { player.pause(); log("PARTAGÉE · ${saved.entry.name}"); shareVideo(context, saved.video) }) {
                            Text("Partager", color = SurfColors.Aqua, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }

            // Liste des vagues, puis les films par surfeur.
            val listState = androidx.compose.foundation.lazy.rememberLazyListState()
            LaunchedEffect(focus?.entry?.name) {
                val i = focus?.let { waves.indexOf(it) } ?: -1
                if (i >= 0) listState.animateScrollToItem(i)
            }
            LazyColumn(Modifier.fillMaxWidth().weight(1f).padding(top = 4.dp), state = listState) {
                // Clé unique même si deux vagues portent le même nom (anciennes versions qui numérotaient deux clips pareil).
                itemsIndexed(waves, key = { i, w -> "$i·${w.entry.name}" }) { i, w ->
                    val who = surfers[w.entry.name]
                    WaveRow(
                        title = surferTitle(w),
                        w = w,
                        number = i + 1,
                        clock = clockOf(sessionStartMs + w.entry.startMs),
                        who = who,
                        thumb = { myWaves.silhouette(w.video.name) ?: library.thumbnail(w.video, 160, 90) },
                        playingNow = focus == w && focusPlaying,
                        upNext = focus == w && !focusPlaying,
                        onPlay = { seek(w.entry.startMs); player.play() },
                        onShare = { player.pause(); log("PARTAGÉE · ${w.entry.name}"); shareVideo(context, w.video) },
                        onWho = { whoFor = w },
                        onToggle = { setKind(w, keep = w.entry.kind == IndexEntry.Kind.REJECTED) },
                        onAdjust = { adding = Edit(w.entry.startMs, w.entry.endMs, w); seek(w.entry.startMs - 3_000); player.play() },
                        enabled = !busy,
                    )
                }
                if (bySurfer.isEmpty()) item {
                    Text(
                        "Touche « Qui ? » sur une vague pour dire qui surfe : le film de chaque surfeur apparaîtra en haut.",
                        color = SurfColors.Muted, fontSize = 12.sp, modifier = Modifier.padding(12.dp),
                    )
                }
            }
        }
    }

    // Qui surfe cette vague ?
    whoFor?.let { w ->
        var newName by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { whoFor = null },
            title = { Text("Qui surfe ?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    names.forEach { n ->
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable {
                                myWaves.setSurfer(w.video.name, n); surferVersion++; whoFor = null
                                log("SURFEUR · ${w.entry.name} · $n")
                            }.padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(Modifier.size(12.dp).clip(CircleShape).background(surferColor(n)))
                            Spacer(Modifier.width(10.dp))
                            Text(n, fontSize = 16.sp)
                        }
                    }
                    androidx.compose.material3.OutlinedTextField(value = newName, onValueChange = { newName = it }, label = { Text("Nouveau prénom") }, singleLine = true)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val n = newName.trim()
                    if (n.isNotEmpty()) {
                        myWaves.addName(n); names = myWaves.names(); myWaves.setSurfer(w.video.name, n); surferVersion++
                    }
                    whoFor = null
                }) { Text(if (newName.isBlank()) "Fermer" else "Ajouter") }
            },
            dismissButton = { TextButton(onClick = { myWaves.setSurfer(w.video.name, null); surferVersion++; whoFor = null }) { Text("Personne") } },
        )
    }
}

/** Durée visible dans le fil zoomé : assez court pour que chaque vague soit un bloc bien large, avec son numéro. */
private const val ZOOM_WINDOW_MS = 4 * 60_000L

/** Pendant qu'on marque une vague : 1 minute seulement, pour que le curseur avance bien à l'œil. */
private const val MARK_WINDOW_MS = 60_000L

/**
 * Le fil de lecture en deux étages :
 *  - en haut, un fil zoomé sur 4 minutes autour de l'endroit où l'on est : chaque vague y est un bloc large avec son numéro
 *    (le même que dans la liste), l'heure est marquée chaque minute ; on le fait glisser du doigt pour avancer ou reculer
 *    finement, on touche un bloc pour aller au début de la vague ;
 *  - en bas, toute la session en petit, avec un cadre qui montre la partie zoomée ; on le touche pour sauter loin.
 */
@Composable
private fun Timeline(
    totalMs: Long,
    positionMs: Long,
    waves: List<ReviewWave>,
    sessionStartMs: Long,
    /** Prénom du surfeur de chaque vague (clé : nom du clip), pour la lettre et la couleur sur le fil. */
    surfers: Map<String, String?>,
    /** Vague en cours de marquage (début, fin ou position actuelle), dessinée en bleu par-dessus. */
    pending: Pair<Long, Long>?,
    onSeek: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val window = (if (pending != null) MARK_WINDOW_MS else ZOOM_WINDOW_MS).coerceAtMost(totalMs.coerceAtLeast(1))
    // Le fil reste immobile et c'est le curseur qui avance ; arrivé près du bord droit, le fil tourne la page
    // (le curseur repart à gauche). Comme une pellicule qu'on fait défiler par pages.
    val page = remember { longArrayOf(-1L, 0L) } // [début de la page, largeur]
    if (page[0] < 0 || page[1] != window || positionMs < page[0] || positionMs > page[0] + window * 85 / 100) {
        page[0] = positionMs - window * 15 / 100
        page[1] = window
    }
    val from = page[0].coerceIn(0, (totalMs - window).coerceAtLeast(0))
    val latestPos = androidx.compose.runtime.rememberUpdatedState(positionMs)
    val latestFrom = androidx.compose.runtime.rememberUpdatedState(from)
    val latestWindow = androidx.compose.runtime.rememberUpdatedState(window)
    val latestWaves = androidx.compose.runtime.rememberUpdatedState(waves)
    val density = androidx.compose.ui.platform.LocalDensity.current
    val labelPaint = remember(density) {
        android.graphics.Paint().apply { isAntiAlias = true; color = 0xFF9FB3C2.toInt(); textSize = with(density) { 11.sp.toPx() } }
    }
    val numberPaint = remember(density) {
        android.graphics.Paint().apply {
            isAntiAlias = true; color = android.graphics.Color.BLACK; textSize = with(density) { 12.sp.toPx() }
            typeface = android.graphics.Typeface.DEFAULT_BOLD; textAlign = android.graphics.Paint.Align.CENTER
        }
    }
    Column(modifier) {
        // Fil zoomé.
        Canvas(
            Modifier.fillMaxWidth().height(58.dp)
                .pointerInput(totalMs) {
                    detectTapGestures { o ->
                        if (totalMs <= 0) return@detectTapGestures
                        val t = latestFrom.value + (o.x / size.width * latestWindow.value).toLong()
                        val hit = latestWaves.value.firstOrNull { t in it.entry.startMs..it.entry.endMs }
                        onSeek(hit?.entry?.startMs ?: t)
                    }
                }
                .pointerInput(totalMs) {
                    // Glisser le fil comme une pellicule : vers la gauche on avance, vers la droite on recule.
                    var pos = 0L
                    detectHorizontalDragGestures(
                        onDragStart = { pos = latestPos.value },
                        onHorizontalDrag = { change, dx ->
                            change.consume()
                            pos = (pos - (dx / size.width * latestWindow.value).toLong()).coerceIn(0, totalMs)
                            onSeek(pos)
                        },
                    )
                },
        ) {
            if (totalMs <= 0) return@Canvas
            val w = size.width
            fun x(t: Long) = w * (t - from) / window
            val bandTop = 4f
            val bandH = size.height * 0.58f
            drawRect(Color(0xFF16242F), topLeft = Offset(0f, bandTop), size = Size(w, bandH))
            // Repères : sur 4 min, un trait toutes les 30 s et l'heure chaque minute ; sur 1 min (marquage), toutes les 5 s et l'heure toutes les 15 s.
            val fine = window <= MARK_WINDOW_MS
            val step = if (fine) 5_000L else 30_000L
            val labelEvery = if (fine) 15_000L else 60_000L
            val clock0 = sessionStartMs + from
            var tick = ((clock0 + step - 1) / step) * step
            while (tick <= sessionStartMs + from + window) {
                val tx = x(tick - sessionStartMs)
                val full = tick % labelEvery == 0L
                drawRect(Color(0xFF3A5163), topLeft = Offset(tx - 0.5f, bandTop + bandH), size = Size(1f, if (full) 10f else 5f))
                if (full) {
                    val label = if (fine) clockOf(tick) else clockOf(tick).dropLast(3)
                    val lw = labelPaint.measureText(label)
                    drawContext.canvas.nativeCanvas.drawText(label, (tx - lw / 2).coerceIn(0f, w - lw), size.height - 2f, labelPaint)
                }
                tick += step
            }
            // Les vagues, avec leur numéro dans la liste.
            waves.forEachIndexed { i, v ->
                if (v.entry.endMs < from || v.entry.startMs > from + window) return@forEachIndexed
                val x0 = x(v.entry.startMs).coerceAtLeast(0f)
                val x1 = x(v.entry.endMs).coerceAtMost(w).coerceAtLeast(x0 + 4f)
                val r = androidx.compose.ui.geometry.CornerRadius(6f, 6f)
                val who = surfers[v.entry.name]?.takeIf { v.entry.kind != IndexEntry.Kind.REJECTED }
                drawRoundRect(who?.let { surferColor(it) } ?: colorOf(v.entry.kind), topLeft = Offset(x0 + 1f, bandTop), size = Size(x1 - x0 - 2f, bandH), cornerRadius = r)
                val label = who?.let { surferLetter(it) } ?: "${i + 1}"
                if (x1 - x0 > numberPaint.measureText(label) + 6f) {
                    drawContext.canvas.nativeCanvas.drawText(label, (x0 + x1) / 2, bandTop + bandH / 2 + numberPaint.textSize / 3, numberPaint)
                }
            }
            pending?.let { (ps, pe) ->
                val x0 = x(ps).coerceIn(0f, w)
                val x1 = x(pe).coerceIn(0f, w)
                if (x1 > x0) drawRect(AddedColor.copy(alpha = 0.55f), topLeft = Offset(x0, bandTop), size = Size(x1 - x0, bandH))
                drawRect(AddedColor, topLeft = Offset(x0 - 2f, 0f), size = Size(4f, bandTop + bandH + 4f))
            }
            val px = x(positionMs)
            drawRect(Color.White, topLeft = Offset(px - 1.5f, 0f), size = Size(3f, bandTop + bandH + 4f))
        }
        // Toute la session en petit.
        Canvas(
            Modifier.fillMaxWidth().height(22.dp).padding(top = 4.dp)
                .pointerInput(totalMs) { detectTapGestures { o -> if (totalMs > 0) onSeek((o.x / size.width * totalMs).toLong()) } }
                .pointerInput(totalMs) {
                    detectHorizontalDragGestures { change, _ ->
                        change.consume()
                        if (totalMs > 0) onSeek((change.position.x / size.width * totalMs).toLong().coerceIn(0, totalMs))
                    }
                },
        ) {
            if (totalMs <= 0) return@Canvas
            val w = size.width
            val h = size.height
            drawRect(Color(0xFF16242F), size = Size(w, h))
            waves.forEach { v ->
                val x0 = w * v.entry.startMs / totalMs
                val x1 = (w * v.entry.endMs / totalMs).coerceAtLeast(x0 + 2f)
                val who = surfers[v.entry.name]?.takeIf { v.entry.kind != IndexEntry.Kind.REJECTED }
                drawRect((who?.let { surferColor(it) } ?: colorOf(v.entry.kind)).copy(alpha = 0.8f), topLeft = Offset(x0, h * 0.25f), size = Size(x1 - x0, h * 0.5f))
            }
            // Cadre de la partie zoomée.
            val f0 = w * from / totalMs
            val f1 = w * (from + window) / totalMs
            drawRect(Color.White.copy(alpha = 0.18f), topLeft = Offset(f0, 0f), size = Size(f1 - f0, h))
            drawRect(Color.White, topLeft = Offset(f0, 0f), size = Size(f1 - f0, h), style = androidx.compose.ui.graphics.drawscope.Stroke(2f))
        }
    }
}

@Composable
private fun WaveRow(
    /** « Dorian · vague 2 » quand on sait qui surfe, sinon null (le titre est alors « numéro · heure »). */
    title: String?,
    w: ReviewWave,
    number: Int,
    clock: String,
    who: String?,
    thumb: () -> android.graphics.Bitmap?,
    playingNow: Boolean,
    upNext: Boolean,
    onPlay: () -> Unit,
    onShare: () -> Unit,
    onWho: () -> Unit,
    onToggle: () -> Unit,
    onAdjust: () -> Unit,
    enabled: Boolean,
) {
    val image by produceState<android.graphics.Bitmap?>(null, w.entry.name) { value = withContext(Dispatchers.IO) { thumb() } }
    val color = colorOf(w.entry.kind)
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp).clip(RoundedCornerShape(10.dp))
            .background(if (playingNow) SurfColors.Line else SurfColors.Card)
            .border(if (playingNow || upNext) 2.dp else 0.dp, if (playingNow) SurfColors.Aqua else if (upNext) SurfColors.Muted else Color.Transparent, RoundedCornerShape(10.dp))
            .clickable(onClick = onPlay).padding(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(5.dp).height(44.dp).clip(RoundedCornerShape(3.dp)).background(color))
        Spacer(Modifier.width(8.dp))
        Box(Modifier.size(56.dp).clip(RoundedCornerShape(6.dp)).background(Color.Black)) {
            image?.let { Image(it.asImageBitmap(), null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) }
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title ?: "$number · $clock", color = SurfColors.Foam, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                if (playingNow || upNext) {
                    Spacer(Modifier.width(6.dp))
                    Text(
                        if (playingNow) "▶ en lecture" else "à suivre", color = if (playingNow) SurfColors.OnAqua else SurfColors.Night, fontSize = 11.sp, fontWeight = FontWeight.Bold,
                        modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(if (playingNow) SurfColors.Aqua else SurfColors.Muted).padding(horizontal = 6.dp, vertical = 1.dp),
                    )
                }
            }
            Text(
                (if (title != null) "n° $number · $clock" else when (w.entry.kind) {
                    IndexEntry.Kind.KEPT -> "Gardée par l'appli"
                    IndexEntry.Kind.REJECTED -> "Vue puis rejetée"
                    IndexEntry.Kind.ADDED -> "Ajoutée à la main"
                }) + " · ${(w.entry.endMs - w.entry.startMs) / 1000} s",
                color = color, fontSize = 12.sp,
            )
        }
        ShareIcon(onClick = onShare)
        Spacer(Modifier.width(4.dp))
        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                who ?: "Qui ?",
                color = if (who != null) Color.Black else SurfColors.Foam, fontSize = 13.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.clip(RoundedCornerShape(12.dp)).background(who?.let { surferColor(it) } ?: SurfColors.Line)
                    .border(1.dp, SurfColors.Line, RoundedCornerShape(12.dp)).clickable(onClick = onWho).padding(horizontal = 10.dp, vertical = 4.dp),
            )
            if (w.entry.kind != IndexEntry.Kind.REJECTED) {
                Text(
                    "Ajuster",
                    color = SurfColors.Aqua, fontSize = 12.sp,
                    modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(enabled = enabled, onClick = onAdjust).padding(horizontal = 6.dp, vertical = 3.dp),
                )
            }
            Text(
                if (w.entry.kind == IndexEntry.Kind.REJECTED) "C'est une vague" else "Pas une vague",
                color = SurfColors.Muted, fontSize = 12.sp,
                modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(enabled = enabled, onClick = onToggle).padding(horizontal = 6.dp, vertical = 3.dp),
            )
        }
    }
}

/** Icône « partager » (trois points reliés), dessinée à la main : touche-la pour envoyer le clip. */
@Composable
private fun ShareIcon(onClick: () -> Unit) {
    Box(Modifier.size(44.dp).clip(CircleShape).clickable(onClick = onClick), contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(22.dp)) {
            val c = SurfColors.Aqua
            val r = size.width * 0.13f
            val a = Offset(size.width * 0.78f, size.height * 0.18f)
            val b = Offset(size.width * 0.22f, size.height * 0.5f)
            val d = Offset(size.width * 0.78f, size.height * 0.82f)
            drawLine(c, a, b, strokeWidth = size.width * 0.08f)
            drawLine(c, b, d, strokeWidth = size.width * 0.08f)
            drawCircle(c, r, a); drawCircle(c, r, b); drawCircle(c, r, d)
        }
    }
}

@Composable
private fun SmallAction(text: String, selected: Boolean = false, onClick: () -> Unit) {
    Text(
        text,
        color = if (selected) SurfColors.OnAqua else SurfColors.Foam, fontSize = 13.sp,
        modifier = Modifier.clip(RoundedCornerShape(8.dp)).background(if (selected) SurfColors.Aqua else SurfColors.Card)
            .clickable(onClick = onClick).padding(horizontal = 10.dp, vertical = 7.dp),
    )
}

/** Texte du tri d'une session : une ligne par vague, dans l'ordre, avec heures exactes et position dans la session. */
private fun reviewSummary(title: String, key: String, sessionStartMs: Long, waves: List<ReviewWave>, surfers: Map<String, String?>): String {
    val f = java.text.SimpleDateFormat("HH:mm:ss.S", java.util.Locale.FRANCE)
    val day = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.FRANCE).format(java.util.Date(sessionStartMs))
    val k = waves.count { it.entry.kind == IndexEntry.Kind.KEPT }
    val r = waves.count { it.entry.kind == IndexEntry.Kind.REJECTED }
    val a = waves.count { it.entry.kind == IndexEntry.Kind.ADDED }
    return buildString {
        appendLine("SurfCam bilan · $day · $title · $key")
        appendLine("$k gardées · $r rejetées · $a ajoutées")
        appendLine("n;tri;début;fin;durée_s;début_ms;fin_ms;surfeur;clip")
        waves.forEachIndexed { i, w ->
            val e = w.entry
            val tri = when (e.kind) { IndexEntry.Kind.KEPT -> "GARDÉE"; IndexEntry.Kind.REJECTED -> "REJETÉE"; IndexEntry.Kind.ADDED -> "AJOUTÉE" }
            appendLine(listOf(i + 1, tri, f.format(java.util.Date(sessionStartMs + e.startMs)), f.format(java.util.Date(sessionStartMs + e.endMs)),
                "%.1f".format(java.util.Locale.US, (e.endMs - e.startMs) / 1000.0), e.startMs, e.endMs, surfers[e.name] ?: "", e.name).joinToString(";"))
        }
    }
}

private fun clockOf(ms: Long): String = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.FRANCE).format(java.util.Date(ms))

private fun durationText(ms: Long): String {
    val s = ms / 1000
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}

/** Dernière position de lecture de chaque session revue (le temps que l'appli reste ouverte). */
private object ReviewMemory {
    val position = HashMap<String, Long>()
}
