package com.surfcam.app.presentation

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.surfcam.app.data.library.Exporter
import com.surfcam.app.presentation.theme.SurfCamTheme
import com.surfcam.app.presentation.theme.SurfColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** État d'un fichier dans l'écran d'export. */
private sealed interface Tile {
    data object Sent : Tile
    data object Missing : Tile
    data object Partial : Tile
    data object Uploading : Tile
    data object Queued : Tile
    data class Sending(val fraction: Float) : Tile
    data class Failed(val why: String) : Tile
}

private val CSent = Color(0xFF46D39A)
private val CFail = Color(0xFFFF5A52)
private val CWait = Color(0xFFDDB36C)
private val CSel = Color(0xFF6FB7FF)

private fun keyOf(i: Exporter.Item) = "${i.folder}/${i.name}"

/**
 * Export d'une journée, comme un vrai outil : chaque fichier avec sa miniature, classé par famille (vagues, plan large,
 * session complète, rejets, puis rapports et journaux), son état vérifié dans le dossier d'export (vert = envoyé, rouge =
 * échec, orange = en cours ou en attente, gris = pas encore envoyé) et une barre d'avancement pendant l'envoi.
 * On touche un fichier pour le sélectionner ; « Envoyer » les envoie un par un. Rien n'est supprimé du téléphone.
 */
@Composable
internal fun ExportDayScreen(exporter: Exporter, day: java.time.LocalDate, autoSend: Boolean = false, onClose: () -> Unit) {
    val context = LocalContext.current
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    var items by remember { mutableStateOf<List<Exporter.Item>?>(null) }
    val tiles = remember { mutableStateMapOf<String, Tile>() }
    val selected = remember { mutableStateMapOf<String, Boolean>() }
    var running by remember { mutableStateOf(false) }
    var stop by remember { mutableStateOf(false) }
    var banner by remember { mutableStateOf<String?>(null) }
    // Avancement global de l'envoi : fichiers traités / total, octets envoyés / total.
    var runTotal by remember { mutableStateOf(0) }
    var runDone by remember { mutableStateOf(0) }
    var runBytesTotal by remember { mutableStateOf(0L) }
    var runBytesDone by remember { mutableStateOf(0L) }
    var runCurrent by remember { mutableStateOf(0L) }
    var runStartMs by remember { mutableStateOf(0L) }
    // Pause automatique quand le téléphone manque de place : texte affiché, et durée des pauses (exclue du temps restant).
    var runWait by remember { mutableStateOf<String?>(null) }
    var runPausedMs by remember { mutableStateOf(0L) }
    var folderOk by remember { mutableStateOf(true) }
    val dayLabel = remember(day) { day.format(java.time.format.DateTimeFormatter.ofPattern("EEEE d MMMM", java.util.Locale.FRENCH)).replaceFirstChar { it.uppercase() } }

    fun load() {
        scope.launch {
            val list = withContext(Dispatchers.IO) { try { exporter.everything(day) } catch (_: Exception) { emptyList() } }
            val st = withContext(Dispatchers.IO) { try { exporter.check(list) } catch (_: Exception) { null } }
            folderOk = st != null
            for (i in list) {
                val k = keyOf(i)
                if (tiles[k] is Tile.Failed) continue
                tiles[k] = when (st?.get(k)) {
                    Exporter.Status.SENT -> Tile.Sent
                    Exporter.Status.PARTIAL -> Tile.Partial
                    Exporter.Status.UPLOADING -> Tile.Uploading
                    else -> Tile.Missing
                }
            }
            items = list
        }
    }
    LaunchedEffect(day) { load() }
    DisposableEffect(running) {
        view.keepScreenOn = running
        onDispose { view.keepScreenOn = false }
    }

    fun send() {
        val list = items ?: return
        val todo = list.filter { selected[keyOf(it)] == true }
        if (todo.isEmpty() || running) return
        running = true
        stop = false
        banner = null
        todo.forEach { tiles[keyOf(it)] = Tile.Queued }
        runTotal = todo.size; runDone = 0
        runBytesTotal = todo.sumOf { it.size.coerceAtLeast(0L) }; runBytesDone = 0L; runCurrent = 0L
        runStartMs = android.os.SystemClock.elapsedRealtime(); runPausedMs = 0L; runWait = null
        // L'appli Drive garde une copie de chaque fichier tant qu'elle ne l'a pas envoyé : quand la place manque, on attend
        // qu'elle libère de la place (jusqu'à 45 min) et on reprend tout seul, au lieu de s'arrêter.
        suspend fun waitForRoom(need: Long): Boolean {
            val t0 = android.os.SystemClock.elapsedRealtime()
            try {
                while (!stop) {
                    val free = withContext(Dispatchers.IO) { exporter.phoneFreeBytes() }
                    if (free >= need) return true
                    val waited = android.os.SystemClock.elapsedRealtime() - t0
                    if (waited > 45 * 60_000L) return false
                    runWait = "En pause : l'appli Drive envoie ce qu'elle a en attente pour libérer de la place (${gigabytesOf(free)} libres, il faut ${gigabytesOf(need)}). Reprise automatique · ${durationOf(waited / 1000)} d'attente."
                    kotlinx.coroutines.delay(10_000)
                }
                return false
            } finally {
                runWait = null
                runPausedMs += android.os.SystemClock.elapsedRealtime() - t0
            }
        }
        scope.launch {
            for (item in todo) {
                if (stop) break
                val k = keyOf(item)
                val need = item.size.coerceAtLeast(0L) + 300_000_000L
                var error: String? = null
                for (attempt in 0 until 3) {
                    if (!waitForRoom(need)) { error = if (stop) null else "téléphone toujours plein après 45 min d'attente"; break }
                    tiles[k] = Tile.Sending(0f)
                    runCurrent = 0L
                    error = withContext(Dispatchers.IO) {
                        exporter.sendOne(item, onBytes = { b -> runCurrent = b; tiles[k] = Tile.Sending(if (item.size > 0) (b.toFloat() / item.size).coerceIn(0f, 1f) else 1f) }, cancelled = { stop })
                    }
                    if (error == null || !error.contains("plein")) break
                }
                runCurrent = 0L
                if (stop && error == null && tiles[k] !is Tile.Sending) break
                runDone++; runBytesDone += item.size.coerceAtLeast(0L)
                if (error == null) { tiles[k] = Tile.Sent; selected.remove(k) }
                else {
                    tiles[k] = Tile.Failed(error)
                    if (error.contains("plein")) { banner = "Arrêt : $error."; break }
                }
            }
            // Ce qui n'a pas été traité (arrêt) redevient « à envoyer » ; on revérifie tout dans le dossier d'export.
            todo.forEach { val k = keyOf(it); if (tiles[k] == Tile.Queued) tiles[k] = Tile.Missing }
            running = false
            load()
        }
    }

    // Depuis la revue : « Envoyer vers le Drive » sélectionne tout ce qui manque et lance l'envoi sans autre geste.
    var autoDone by remember { mutableStateOf(false) }
    LaunchedEffect(items, folderOk) {
        val list = items ?: return@LaunchedEffect
        if (!autoSend || autoDone || running) return@LaunchedEffect
        autoDone = true
        list.filter { it.alwaysResend || (tiles[keyOf(it)] != Tile.Sent && tiles[keyOf(it)] != Tile.Uploading) }.forEach { selected[keyOf(it)] = true }
        if (folderOk && selected.isNotEmpty()) send()
    }

    Dialog(onDismissRequest = { if (!running) onClose() }, properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false)) {
        SurfCamTheme {
            Surface(Modifier.fillMaxSize(), color = SurfColors.Night) {
                Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                    // En-tête : retour, jour, bilan.
                    val list = items.orEmpty()
                    val sent = list.count { tiles[keyOf(it)] == Tile.Sent || tiles[keyOf(it)] == Tile.Uploading }
                    val failed = list.count { tiles[keyOf(it)] is Tile.Failed }
                    val missing = list.filter { tiles[keyOf(it)] != Tile.Sent && tiles[keyOf(it)] != Tile.Uploading }
                    val sel = list.filter { selected[keyOf(it)] == true }
                    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("‹", color = SurfColors.Foam, fontSize = 26.sp, modifier = Modifier.clip(CircleShape).clickable(enabled = !running) { onClose() }.padding(horizontal = 14.dp, vertical = 4.dp))
                        Column(Modifier.weight(1f)) {
                            Text("Export · $dayLabel", color = SurfColors.Foam, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                            Text(
                                if (items == null) "Vérification du dossier d'export…"
                                else "Journée : $sent / ${list.size} sur le Drive" + (if (failed > 0) " · $failed échec(s)" else "") +
                                    (if (missing.isNotEmpty()) " · il manque ${missing.size} (${gigabytesOf(missing.sumOf { it.size.coerceAtLeast(0L) })})" else " · tout est sur le Drive ✓"),
                                color = if (failed > 0) CFail else if (missing.isEmpty() && items != null) CSent else SurfColors.Muted, fontSize = 12.sp,
                            )
                        }
                    }
                    if (!folderOk) Text("Dossier d'export illisible : choisis-le de nouveau dans « Exporter une journée ».", color = CFail, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 16.dp))
                    banner?.let { Text(it, color = CWait, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) }
                    // Actions.
                    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (!running) {
                            Text(
                                if (sel.size < missing.size) "Tout sélectionner (${missing.size})" else "Tout désélectionner",
                                color = SurfColors.Foam, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.clip(RoundedCornerShape(10.dp)).background(SurfColors.Card).clickable(enabled = missing.isNotEmpty()) {
                                    if (sel.size < missing.size) missing.forEach { selected[keyOf(it)] = true } else selected.clear()
                                }.padding(horizontal = 12.dp, vertical = 10.dp),
                            )
                            Text(
                                "Envoyer (${sel.size}) · ${gigabytesOf(sel.sumOf { it.size.coerceAtLeast(0L) })}",
                                color = if (sel.isEmpty()) SurfColors.Muted else SurfColors.OnAqua, fontSize = 13.sp, fontWeight = FontWeight.Bold,
                                modifier = Modifier.weight(1f).clip(RoundedCornerShape(10.dp)).background(if (sel.isEmpty()) SurfColors.Card else SurfColors.Aqua)
                                    .clickable(enabled = sel.isNotEmpty() && folderOk) { send() }.padding(horizontal = 12.dp, vertical = 10.dp),
                            )
                        } else {
                            val doneBytes = (runBytesDone + runCurrent).coerceAtMost(runBytesTotal)
                            val frac = if (runBytesTotal > 0) doneBytes.toFloat() / runBytesTotal else if (runTotal > 0) runDone.toFloat() / runTotal else 0f
                            Column(Modifier.weight(1f).padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("Cet envoi : $runDone / $runTotal", color = SurfColors.Foam, fontSize = 13.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                                    Text("${runTotal - runDone} restant(s) · ${gigabytesOf(runBytesTotal - doneBytes)}", color = SurfColors.Muted, fontSize = 12.sp)
                                }
                                LinearProgressIndicator(progress = { frac }, modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)), color = CWait, trackColor = SurfColors.Card)
                                // Temps restant d'après le débit moyen depuis le début de l'envoi (affiché après 10 s et 5 Mo).
                                runWait?.let { Text(it, color = CWait, fontSize = 11.sp) }
                                val elapsed = android.os.SystemClock.elapsedRealtime() - runStartMs - runPausedMs
                                val eta = if (elapsed > 10_000 && doneBytes > 5_000_000L) ((runBytesTotal - doneBytes).toDouble() * elapsed / doneBytes / 1000).toLong() else -1L
                                val speed = if (elapsed > 10_000) doneBytes / 1e6 / (elapsed / 1000.0) else 0.0
                                Text(
                                    "${(frac * 100).toInt()} %" + (if (eta >= 0) " · encore ${durationOf(eta)} · ${"%.1f".format(speed).replace('.', ',')} Mo/s" else " · calcul du temps restant…") + " · garde l'écran ouvert",
                                    color = SurfColors.Muted, fontSize = 11.sp,
                                )
                            }
                            Text("Arrêter", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold,
                                modifier = Modifier.clip(RoundedCornerShape(10.dp)).background(CFail).clickable { stop = true }.padding(horizontal = 14.dp, vertical = 10.dp))
                        }
                    }
                    Row(Modifier.padding(horizontal = 16.dp, vertical = 2.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Legend(CSent, "✓ envoyé"); Legend(CFail, "✗ échec"); Legend(CWait, "⏳ en cours"); Legend(CSel, "sélectionné")
                    }
                    if (items == null) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text("Chargement…", color = SurfColors.Muted) }
                    } else {
                        val families = listOf("Vagues" to "Vagues", "Témoin large" to "Plan large (témoin)", "Sessions" to "Session complète (morceaux de 2 min)", "Rejets" to "Rejets", "Autres" to "Autres")
                        val textItems = list.filter { f -> families.none { it.first == f.folder } }
                        LazyVerticalGrid(GridCells.Adaptive(150.dp), Modifier.fillMaxSize().padding(horizontal = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            for ((folder, title) in families) {
                                val group = list.filter { it.folder == folder && it.name.endsWith(".mp4") }
                                if (group.isEmpty()) continue
                                item(span = { GridItemSpan(maxLineSpan) }, key = "h-$folder") {
                                    val ok = group.count { tiles[keyOf(it)] == Tile.Sent || tiles[keyOf(it)] == Tile.Uploading }
                                    Row(Modifier.padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Text(title, color = SurfColors.Foam, fontSize = 15.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                                        Text("$ok / ${group.size}", color = if (ok == group.size) CSent else SurfColors.Muted, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                                    }
                                }
                                items(group, key = { keyOf(it) }) { item ->
                                    ExportTile(item, tiles[keyOf(item)] ?: Tile.Missing, selected[keyOf(item)] == true, day) {
                                        if (running) return@ExportTile
                                        val k = keyOf(item)
                                        when (val t = tiles[k]) {
                                            is Tile.Failed -> { banner = "Échec de « ${shortName(item.name, day)} » : ${t.why}. Touche-le de nouveau pour le réessayer."; tiles[k] = Tile.Missing; selected[k] = true }
                                            Tile.Uploading -> if (banner?.startsWith("☁ « ${shortName(item.name, day)}") == true) {
                                                exporter.forget(item); tiles[k] = Tile.Missing; selected[k] = true
                                                banner = "« ${shortName(item.name, day)} » sera renvoyé en entier."
                                            } else banner = "☁ « ${shortName(item.name, day)} » est complet dans l'appli Drive, qui le met en ligne (le Drive affiche une taille plus petite en attendant). Rien à faire. Touche-le encore pour le renvoyer quand même."
                                            Tile.Sent -> banner = "« ${shortName(item.name, day)} » est déjà sur le Drive (même taille)."
                                            else -> if (selected[k] == true) selected.remove(k) else selected[k] = true
                                        }
                                    }
                                }
                            }
                            if (textItems.isNotEmpty()) {
                                item(span = { GridItemSpan(maxLineSpan) }, key = "h-textes") {
                                    val ok = textItems.count { tiles[keyOf(it)] == Tile.Sent || tiles[keyOf(it)] == Tile.Uploading }
                                    Column(Modifier.padding(top = 10.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Text("Rapports, journaux, notes, silhouettes", color = SurfColors.Foam, fontSize = 15.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                                            Text("$ok / ${textItems.size}", color = if (ok == textItems.size) CSent else SurfColors.Muted, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                                        }
                                        textItems.forEach { item ->
                                            val k = keyOf(item)
                                            val t = tiles[k] ?: Tile.Missing
                                            Row(
                                                Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(if (selected[k] == true) CSel.copy(alpha = 0.18f) else Color.Transparent)
                                                    .clickable(enabled = !running && t != Tile.Sent) { if (selected[k] == true) selected.remove(k) else selected[k] = true }.padding(6.dp),
                                                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            ) {
                                                Badge(t)
                                                Text(item.name, color = SurfColors.Foam, fontSize = 12.sp, maxLines = 1, modifier = Modifier.weight(1f))
                                                if (t is Tile.Sending) LinearProgressIndicator(progress = { t.fraction }, modifier = Modifier.size(60.dp, 4.dp), color = CWait)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ExportTile(item: Exporter.Item, t: Tile, isSelected: Boolean, day: java.time.LocalDate, onClick: () -> Unit) {
    val context = LocalContext.current
    val thumb by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, item.uri) {
        value = withContext(Dispatchers.IO) {
            try { item.uri?.let { context.contentResolver.loadThumbnail(it, android.util.Size(320, 180), null).asImageBitmap() } } catch (_: Exception) { null }
        }
    }
    val edge = when {
        t == Tile.Sent || t == Tile.Uploading -> CSent
        t is Tile.Failed -> CFail
        t is Tile.Sending || t == Tile.Queued -> CWait
        isSelected -> CSel
        else -> Color(0xFF2B3D4A)
    }
    Box(
        Modifier.fillMaxWidth().aspectRatio(16f / 10f).clip(RoundedCornerShape(10.dp)).border(3.dp, edge, RoundedCornerShape(10.dp)).background(SurfColors.Card).clickable(onClick = onClick),
    ) {
        thumb?.let { Image(it, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize().padding(3.dp).clip(RoundedCornerShape(7.dp))) }
        if (t == Tile.Missing || t == Tile.Partial) Box(Modifier.fillMaxSize().background(Color(0x55000000)))
        Box(Modifier.align(Alignment.TopEnd).padding(6.dp)) { Badge(t) }
        Column(Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(3.dp).background(Color(0xAA000000)).padding(horizontal = 6.dp, vertical = 3.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(shortName(item.name, day), color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, modifier = Modifier.weight(1f))
                Text(gigabytesOf(item.size.coerceAtLeast(0L)), color = Color(0xFFCFD8DC), fontSize = 10.sp)
            }
            when (t) {
                is Tile.Sending -> LinearProgressIndicator(progress = { t.fraction }, modifier = Modifier.fillMaxWidth().height(4.dp).padding(top = 2.dp), color = CWait)
                is Tile.Failed -> Text(t.why, color = CFail, fontSize = 9.sp, maxLines = 1)
                Tile.Partial -> Text("incomplet sur le Drive : sera remplacé", color = CWait, fontSize = 9.sp)
                Tile.Uploading -> Text("complet · Drive le met en ligne", color = CSent, fontSize = 9.sp)
                else -> {}
            }
        }
    }
}

@Composable
private fun Badge(t: Tile) {
    val (txt, bg) = when (t) {
        Tile.Sent -> "✓" to CSent
        Tile.Uploading -> "☁" to CSent
        is Tile.Failed -> "✗" to CFail
        is Tile.Sending, Tile.Queued -> "⏳" to CWait
        Tile.Partial -> "!" to CWait
        Tile.Missing -> "○" to Color(0xFF5D6B75)
    }
    Box(Modifier.size(22.dp).clip(CircleShape).background(bg), contentAlignment = Alignment.Center) {
        Text(txt, color = Color.Black, fontSize = 12.sp, fontWeight = FontWeight.ExtraBold)
    }
}

@Composable
private fun Legend(c: Color, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(Modifier.size(10.dp).clip(CircleShape).background(c))
        Text(label, color = SurfColors.Muted, fontSize = 11.sp)
    }
}

private fun shortName(name: String, day: java.time.LocalDate): String =
    name.removeSuffix(".mp4").removePrefix("$day ").replace(Regex("^\\d{2}h\\d{2} - "), "")

private fun gigabytesOf(bytes: Long) = if (bytes >= 1_000_000_000L) "%.1f Go".format(bytes / 1e9).replace('.', ',') else "${bytes / 1_000_000L} Mo"

private fun durationOf(sec: Long): String = when {
    sec < 60 -> "moins d'1 min"
    sec < 3600 -> "${(sec + 30) / 60} min"
    else -> "${sec / 3600} h ${"%02d".format((sec % 3600) / 60)}"
}
