package com.surfcam.app.presentation

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.surfcam.app.data.library.Tidier
import com.surfcam.app.presentation.theme.SurfCamTheme
import com.surfcam.app.presentation.theme.SurfColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Une vidéo choisie dans le sélecteur d'Android (Google Photos compris), gardée en mémoire par SurfCam. */
private data class CloudVideo(val uri: Uri, val name: String, val size: Long)

/**
 * Liste des vidéos choisies dans le sélecteur, gardée dans les préférences (lien seulement : rien n'est copié sur le
 * téléphone). Google ne laisse plus une appli parcourir Google Photos toute seule : c'est l'utilisateur qui choisit les
 * vidéos, une fois ; SurfCam s'en souvient ensuite et les lit à la demande (téléchargées par Google Photos si besoin).
 */
private class CloudStore(context: Context) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("cloud", Context.MODE_PRIVATE)

    fun load(): List<CloudVideo> = prefs.getString("items", "").orEmpty().lines().mapNotNull { line ->
        val p = line.split('\t')
        if (p.size < 3) null else CloudVideo(Uri.parse(p[0]), p[1], p[2].toLongOrNull() ?: 0L)
    }

    private fun save(list: List<CloudVideo>) {
        prefs.edit().putString("items", list.joinToString("\n") { "${it.uri}\t${it.name.replace('\t', ' ')}\t${it.size}" }).apply()
    }

    /** Ajoute les vidéos choisies (nom et taille lus auprès du sélecteur). Rend le nombre de nouvelles. */
    fun add(uris: List<Uri>): Int {
        val list = load().toMutableList()
        var added = 0
        for (uri in uris) {
            try { app.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) { }
            var name = uri.lastPathSegment ?: "vidéo"
            var size = 0L
            try {
                app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        c.getString(0)?.let { name = it }
                        if (!c.isNull(1)) size = c.getLong(1)
                    }
                }
            } catch (_: Exception) { }
            // Même nom et même taille déjà dans la liste : on remplace le lien (il peut avoir changé), sans doublon.
            val i = list.indexOfFirst { it.name == name && it.size == size }
            if (i >= 0) list[i] = CloudVideo(uri, name, size) else { list += CloudVideo(uri, name, size); added++ }
        }
        save(list)
        return added
    }

    fun forget(v: CloudVideo) = save(load().filterNot { it.uri == v.uri })
}

private val dayRe = Regex("""^(\d{4})-(\d{2})-(\d{2}) (\d{2})h(\d{2})""")

private fun dayLabel(name: String): String {
    val m = dayRe.find(name) ?: return "Sans date"
    return try {
        java.time.LocalDate.of(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt())
            .format(java.time.format.DateTimeFormatter.ofPattern("EEEE d MMMM yyyy", java.util.Locale.FRENCH)).replaceFirstChar { it.uppercase() }
    } catch (_: Exception) { "Sans date" }
}

private fun titleOf(name: String): String = name.removeSuffix(".mp4").replace(dayRe, "").removePrefix(" - ").ifBlank { name }

/**
 * « Vidéos dans le cloud » : les vidéos SurfCam sauvegardées dans Google Photos (et effacées du téléphone) restent lisibles
 * dans SurfCam. On les ajoute une fois avec le sélecteur ; elles sont ensuite classées par jour puis en vagues, sessions,
 * plans larges, rejets, d'après leur nom, avec miniature. Toucher = lire ; appui long = retirer de la liste (la vidéo reste
 * dans Google Photos).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun CloudVideosScreen(onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember { CloudStore(context) }
    val tidier = remember { Tidier(context) }
    var videos by remember { mutableStateOf(store.load()) }
    var message by remember { mutableStateOf<String?>(null) }
    var playing by remember { mutableStateOf<Pair<List<CloudVideo>, Int>?>(null) }
    var confirmForget by remember { mutableStateOf<CloudVideo?>(null) }
    val maxPick = remember { try { android.provider.MediaStore.getPickImagesMaxLimit() } catch (_: Exception) { 100 } }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(maxPick.coerceAtLeast(2))) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            val added = withContext(Dispatchers.IO) { store.add(uris) }
            videos = store.load()
            message = "$added vidéo(s) ajoutée(s)" + (if (added < uris.size) " (${uris.size - added} déjà dans la liste)" else "") + "."
        }
    }

    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        SurfCamTheme {
            Surface(Modifier.fillMaxSize(), color = SurfColors.Night) {
                val p = playing
                if (p != null) {
                    CloudPlayer(p.first, p.second) { playing = null }
                    return@Surface
                }
                Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("‹", color = SurfColors.Foam, fontSize = 26.sp, modifier = Modifier.clip(CircleShape).clickable { onClose() }.padding(horizontal = 14.dp, vertical = 4.dp))
                        Column(Modifier.weight(1f)) {
                            Text("Vidéos dans le cloud", color = SurfColors.Foam, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                            Text("${videos.size} vidéo(s) · lues depuis Google Photos", color = SurfColors.Muted, fontSize = 12.sp)
                        }
                    }
                    Text(
                        "Ajouter depuis Google Photos",
                        color = SurfColors.OnAqua, fontSize = 14.sp, fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp).fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(SurfColors.Aqua)
                            .clickable { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)) }.padding(12.dp),
                    )
                    message?.let { Text(it, color = SurfColors.Muted, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp)) }
                    confirmForget?.let { v ->
                        Row(Modifier.padding(horizontal = 12.dp, vertical = 4.dp).fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(SurfColors.Card).padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("Retirer « ${titleOf(v.name)} » de la liste ? (elle reste dans Google Photos)", color = SurfColors.Foam, fontSize = 12.sp, modifier = Modifier.weight(1f))
                            Text("Retirer", color = Color(0xFFFF5A52), fontWeight = FontWeight.Bold, fontSize = 13.sp, modifier = Modifier.clickable { store.forget(v); videos = store.load(); confirmForget = null }.padding(8.dp))
                            Text("Non", color = SurfColors.Muted, fontSize = 13.sp, modifier = Modifier.clickable { confirmForget = null }.padding(8.dp))
                        }
                    }
                    if (videos.isEmpty()) {
                        Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("Aucune vidéo pour l'instant.", color = SurfColors.Foam, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                            Text("Touche « Ajouter depuis Google Photos », puis choisis tes vagues et sessions (tu peux en prendre beaucoup d'un coup). SurfCam les range par jour et par famille d'après leur nom et s'en souvient.", color = SurfColors.Muted, fontSize = 13.sp)
                            Text("Si Google Photos n'apparaît pas dans le sélecteur : Paramètres du téléphone → Applis → Applis par défaut (ou « Appli multimédia cloud ») → Google Photos.", color = SurfColors.Muted, fontSize = 13.sp)
                        }
                    } else {
                        val order = listOf("Vagues", "Sessions", "Plans larges", "Rejets", "Films", "Autres")
                        val byDay = videos.groupBy { dayLabel(it.name) }.toList().sortedByDescending { (_, l) -> l.maxOf { it.name } }
                        LazyVerticalGrid(GridCells.Adaptive(150.dp), Modifier.fillMaxSize().padding(horizontal = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            for ((day, dayList) in byDay) {
                                item(span = { GridItemSpan(maxLineSpan) }, key = "d-$day") {
                                    Text(day, color = SurfColors.Foam, fontSize = 16.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 14.dp))
                                }
                                val families = dayList.groupBy { tidier.kindOf(it.name) ?: "Autres" }.toList().sortedBy { order.indexOf(it.first) }
                                for ((family, list) in families) {
                                    val sorted = list.sortedBy { it.name }
                                    item(span = { GridItemSpan(maxLineSpan) }, key = "f-$day-$family") {
                                        Text("$family · ${sorted.size}", color = SurfColors.Muted, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 4.dp))
                                    }
                                    items(sorted, key = { it.uri.toString() }) { v ->
                                        CloudTile(v, Modifier.combinedClickable(onClick = { playing = sorted to sorted.indexOf(v) }, onLongClick = { confirmForget = v }))
                                    }
                                }
                            }
                            item(span = { GridItemSpan(maxLineSpan) }, key = "end") { Box(Modifier.padding(24.dp)) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CloudTile(v: CloudVideo, modifier: Modifier) {
    val context = LocalContext.current
    val thumb by produceState<ImageBitmap?>(null, v.uri) {
        value = withContext(Dispatchers.IO) {
            try { context.contentResolver.loadThumbnail(v.uri, android.util.Size(320, 180), null).asImageBitmap() } catch (_: Exception) {
                try {
                    val r = android.media.MediaMetadataRetriever()
                    try { r.setDataSource(context, v.uri); r.getScaledFrameAtTime(1_000_000, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 320, 180)?.asImageBitmap() } finally { r.release() }
                } catch (_: Exception) { null }
            }
        }
    }
    Box(modifier.fillMaxWidth().aspectRatio(16f / 10f).clip(RoundedCornerShape(10.dp)).background(SurfColors.Card)) {
        thumb?.let { Image(it, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) }
            ?: Text("☁", color = SurfColors.Muted, fontSize = 28.sp, modifier = Modifier.align(Alignment.Center))
        Row(Modifier.align(Alignment.BottomStart).fillMaxWidth().background(Color(0xAA000000)).padding(horizontal = 6.dp, vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(titleOf(v.name), color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, modifier = Modifier.weight(1f))
            if (v.size > 0) Text("${v.size / 1_000_000} Mo", color = Color(0xFFCFD8DC), fontSize = 10.sp)
        }
    }
}

/** Lecteur plein écran : la liste de la famille en file d'attente (suivante / précédente avec les commandes du lecteur). */
@Composable
private fun CloudPlayer(list: List<CloudVideo>, start: Int, onBack: () -> Unit) {
    val context = LocalContext.current
    BackHandler(onBack = onBack)
    val player = remember {
        ExoPlayer.Builder(context).build().apply {
            setMediaItems(list.map { MediaItem.fromUri(it.uri) }, start.coerceIn(0, list.lastIndex), 0L)
            prepare()
            playWhenReady = true
        }
    }
    var title by remember { mutableStateOf(titleOf(list[start.coerceIn(0, list.lastIndex)].name)) }
    var error by remember { mutableStateOf<String?>(null) }
    DisposableEffect(player) {
        val l = object : androidx.media3.common.Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) { title = titleOf(list.getOrNull(player.currentMediaItemIndex)?.name ?: ""); error = null }
            override fun onPlayerError(e: androidx.media3.common.PlaybackException) {
                error = "Lecture impossible (${e.errorCodeName}). Si la vidéo vient de Google Photos, rechoisis-la avec « Ajouter » : le lien a pu expirer."
            }
        }
        player.addListener(l)
        onDispose { player.removeListener(l); player.release() }
    }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(factory = { PlayerView(it).apply { this.player = player; setShowNextButton(true); setShowPreviousButton(true) } }, modifier = Modifier.fillMaxSize())
        Row(Modifier.align(Alignment.TopStart).windowInsetsPadding(WindowInsets.safeDrawing).padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("‹", color = Color.White, fontSize = 26.sp, modifier = Modifier.clip(CircleShape).background(Color(0x66000000)).clickable { onBack() }.padding(horizontal = 14.dp, vertical = 2.dp))
            Text(title, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 8.dp))
        }
        error?.let { Text(it, color = Color.White, fontSize = 13.sp, modifier = Modifier.align(Alignment.Center).padding(24.dp).background(Color(0xAA000000)).padding(12.dp)) }
    }
}
