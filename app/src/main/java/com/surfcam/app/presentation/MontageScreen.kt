package com.surfcam.app.presentation

import android.content.Context
import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.surfcam.app.data.library.LibraryVideo
import com.surfcam.app.data.library.SessionAssembler
import com.surfcam.app.data.library.VideoLibrary
import com.surfcam.app.domain.naming.VideoNaming
import com.surfcam.app.presentation.theme.SurfCamTheme
import com.surfcam.app.presentation.theme.SurfColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Montage : les vagues d'une session sont proposées dans l'ordre du temps, toutes cochées au départ (sauf les versions
 * recadrées). On retire ou remet une vague d'un toucher, on regarde le film tel qu'il sera, puis on le crée : les vagues
 * sont mises bout à bout sans réencodage. Le montage n'est qu'une liste : les choix sont retenus et on peut le rouvrir.
 */
@Composable
fun MontageScreen(
    title: String,
    montageId: String,
    waves: List<LibraryVideo>,
    onPreview: (List<LibraryVideo>) -> Unit,
    /** Lire une seule vague (toucher la vignette ou le titre) ; on peut ensuite glisser vers les autres. */
    onPlay: (all: List<LibraryVideo>, start: LibraryVideo) -> Unit = { _, v -> onPreview(listOf(v)) },
    onExported: (String) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val library = remember { VideoLibrary(context) }
    val prefs = remember { context.getSharedPreferences("montage", Context.MODE_PRIVATE) }
    val ordered = remember(waves.map { it.key }) { waves.sortedBy { VideoNaming.parse(it.name)?.dateTime?.toInstant()?.toEpochMilli() ?: it.modifiedMs } }
    // Noms des vagues retenues : par défaut toutes les vagues d'origine, sans les versions recadrées.
    val included = remember(montageId) {
        mutableStateListOf<String>().also { list ->
            // Les vagues cochées gardent leur coche après un ajustement (le clip recoupé a un nouveau nom).
            val saved = prefs.getStringSet(montageId, null)?.map { com.surfcam.app.data.library.ClipReplacements.currentName(it) + ".mp4" }?.toSet()
            val defaults = ordered.filter { VideoNaming.parse(it.name)?.reframed != true }.map { it.name }
            // Vagues apparues depuis la dernière ouverture (analyse de nuit, surfeur attribué) : cochées d'office.
            val seen = prefs.getStringSet("vues_$montageId", null)?.map { com.surfcam.app.data.library.ClipReplacements.currentName(it) + ".mp4" }?.toSet()
            list.addAll(saved?.let { sv -> sv + (if (seen != null) defaults.filter { it !in seen } else emptyList()) } ?: defaults)
        }
    }
    fun persist() {
        prefs.edit().putStringSet(montageId, included.toSet()).putStringSet("vues_$montageId", ordered.map { it.name }.toSet()).apply()
    }
    // Retient les vagues proposées dès l'ouverture, pour reconnaître les nouvelles la prochaine fois.
    androidx.compose.runtime.LaunchedEffect(montageId) {
        if (prefs.getStringSet(montageId, null) != null) persist()
    }
    // Le film créé (un seul fichier) : retenu par montage pour le retrouver en rouvrant cet écran.
    var film by remember { mutableStateOf<LibraryVideo?>(null) }
    androidx.compose.runtime.LaunchedEffect(montageId) {
        val name = prefs.getString("film_$montageId", null) ?: return@LaunchedEffect
        film = withContext(Dispatchers.IO) { library.list().firstOrNull { it.name == name && !it.pending } }
    }
    var progress by remember { mutableStateOf<Float?>(null) }
    var assembler by remember { mutableStateOf<SessionAssembler?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    BackHandler(onBack = onBack)

    val chosen = ordered.filter { it.name in included }
    // Titre de chaque vague : « Dorian · vague 2 » (numéro dans ce film, par surfeur), sinon « Vague · 12 h 28 ».
    val surfers = remember { com.surfcam.app.data.library.MyWaves(context) }
    val titles = remember(ordered) {
        val count = HashMap<String, Int>()
        ordered.associate { v ->
            val who = surfers.surferOf(v.name)
            val clock = VideoNaming.parse(v.name)?.dateTime?.let { "${it.hour} h ${"%02d".format(it.minute)}" }
            v.key to (who?.let { "$it · vague ${count.merge(it, 1, Int::plus)}" } ?: ("Vague" + (clock?.let { " · $it" } ?: "")))
        }
    }
    val totalMs = chosen.sumOf { it.durationMs }
    val totalBytes = chosen.sumOf { it.sizeBytes }

    // Fin des doublons : avant de créer, on cherche un film déjà fait pour ces vagues (voir FilmMatcher).
    var info by remember { mutableStateOf<String?>(null) }
    var sameFound by remember { mutableStateOf<Pair<List<LibraryVideo>, List<LibraryVideo>>?>(null) }
    val deleter = rememberDeleter(library) { info = (info?.let { "$it " } ?: "") + it }
    fun contentOf(name: String): Set<String>? =
        prefs.getStringSet("contenu_$name", null)?.map { com.surfcam.app.data.library.ClipReplacements.currentName(it) + ".mp4" }?.toSet()
    fun baseName(): String {
        val first = VideoNaming.parse(chosen.first().name)?.dateTime?.toInstant()?.toEpochMilli() ?: chosen.first().modifiedMs
        // « Film de Dorian · 12 h 20 » → le prénom entre dans le nom du fichier : deux films du jour ne se confondent plus.
        val label = title.takeIf { it.startsWith("Film de ") }?.removePrefix("Film de ")?.substringBefore(" · ")
        return VideoNaming.montageName(first, label)
    }
    /** Crée le film, puis supprime [replace] (anciennes versions) une fois le nouveau bien créé. */
    fun create(replace: List<LibraryVideo>) {
        val a = SessionAssembler(context)
        assembler = a
        progress = 0f
        error = null
        info = null
        val base = baseName()
        val names = chosen.map { it.name }.toSet()
        val count = chosen.size
        val duration = totalMs
        scope.launch {
            val problem = withContext(Dispatchers.IO) { a.assemble(chosen, "$base.mp4") { progress = it } }
            progress = null
            assembler = null
            if (problem != null) { error = problem; return@launch }
            val all = withContext(Dispatchers.IO) { library.list() }
            val created = all.filter { !it.pending && com.surfcam.app.domain.library.FilmMatcher.baseOf(it.name) == base }.maxByOrNull { it.modifiedMs }
            film = created
            created?.let { prefs.edit().putString("film_$montageId", it.name).putStringSet("contenu_${it.name}", names).apply() }
            val old = if (created == null) emptyList() else replace.filter { o -> o.key != created.key && all.any { it.key == o.key } }
            val text = "Film créé : $count vagues, ${formatMontageDuration(duration)}." +
                if (old.isNotEmpty()) " L'ancienne version est remplacée." else ""
            info = text
            onExported(text)
            if (old.isNotEmpty()) deleter(old, "")
        }
    }
    fun checkThenCreate() {
        val base = baseName()
        val names = chosen.map { it.name }.toSet()
        val duration = totalMs
        scope.launch {
            val all = withContext(Dispatchers.IO) { library.list() }.filter { !it.pending }
            val films = all.filter { com.surfcam.app.domain.library.CleanupPlanner.isCreatedFilm(it.name) }
            val tracked = prefs.getString("film_$montageId", null)?.let { n -> films.firstOrNull { it.name == n }?.key }
            val found = com.surfcam.app.domain.library.FilmMatcher.find(
                films.map { com.surfcam.app.domain.library.FilmMatcher.Film(it.key, it.name, it.durationMs, contentOf(it.name)) },
                base, tracked, names, duration,
            )
            val byKey = films.associateBy { it.key }
            when {
                found.none -> create(emptyList())
                found.same.isNotEmpty() -> sameFound = found.same.mapNotNull { byKey[it.key] }.sortedByDescending { it.modifiedMs } to found.different.mapNotNull { byKey[it.key] }
                // Sélection modifiée : le nouveau film remplace l'ancien.
                else -> create(found.different.mapNotNull { byKey[it.key] })
            }
        }
    }

    SurfCamTheme {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(
                Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(onClick = onBack) { Text("‹ Retour") }
                    Column {
                        Text("Film des vagues", color = SurfColors.Aqua, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                        Text(title, color = SurfColors.Muted, fontSize = 12.sp)
                    }
                }
                Text(
                    "${chosen.size} vague(s) · ${formatMontageDuration(totalMs)} · ${formatMontageSize(totalBytes)}",
                    color = SurfColors.Foam, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                )
                error?.let { Text(it, color = SurfColors.Warn, fontSize = 12.sp) }
                if (progress == null) info?.takeIf { it.isNotBlank() }?.let { Text(it, color = SurfColors.Aqua, fontSize = 13.sp) }

                film?.let { f ->
                    if (progress == null) Column(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(SurfColors.Aqua.copy(alpha = 0.15f))
                            .border(1.5.dp, SurfColors.Aqua, RoundedCornerShape(14.dp)).padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("✓ Film prêt : ${formatMontageDuration(f.durationMs)} · ${formatMontageSize(f.sizeBytes)}", color = SurfColors.Foam, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                        Text("Un seul fichier, aussi visible dans la galerie du téléphone.", color = SurfColors.Muted, fontSize = 12.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { onPreview(listOf(f)) }) { Text("▶ Lire le film") }
                            OutlinedButton(onClick = { shareVideo(context, f) }) { Text("Partager le film") }
                        }
                    }
                }
                if (progress != null) {
                    LinearProgressIndicator(progress = { progress ?: 0f }, modifier = Modifier.fillMaxWidth(), color = SurfColors.Aqua)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Création du film : ${((progress ?: 0f) * 100).toInt()} % (garde l'écran allumé)", color = SurfColors.Muted, fontSize = 12.sp, modifier = Modifier.weight(1f))
                        OutlinedButton(onClick = { assembler?.cancelled = true }) { Text("Annuler") }
                    }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedButton(onClick = { onPreview(chosen) }, enabled = chosen.isNotEmpty()) { Text("Aperçu") }
                        OutlinedButton(
                            enabled = chosen.size >= 2,
                            onClick = { checkThenCreate() },
                        ) { Text(if (film != null) "Recréer le film" else "Créer le film") }
                        OutlinedButton(onClick = {
                            val all = ordered.map { it.name }
                            if (included.size == all.size) included.clear() else { included.clear(); included.addAll(all) }
                            persist()
                        }) { Text(if (included.size == ordered.size) "Tout décocher" else "Tout cocher", fontSize = 12.sp) }
                    }
                    // Envoie les clips cochés tels quels (un fichier par vague) : WhatsApp, Drive, mail…
                    OutlinedButton(
                        enabled = chosen.isNotEmpty(),
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            val send = android.content.Intent(android.content.Intent.ACTION_SEND_MULTIPLE).apply {
                                type = "video/mp4"
                                putParcelableArrayListExtra(android.content.Intent.EXTRA_STREAM, ArrayList(run {
                                    val day = try { library.list() } catch (_: Exception) { emptyList() }
                                    chosen.map { com.surfcam.app.data.library.ShareNames.shareUri(context, it, day) }
                                }))
                                putExtra(android.content.Intent.EXTRA_SUBJECT, "SurfCam : $title")
                                addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            context.startActivity(android.content.Intent.createChooser(send, "Partager les vagues").addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                        },
                    ) { Text("Tout partager (${chosen.size} clip${if (chosen.size > 1) "s" else ""} · ${formatMontageSize(totalBytes)})") }
                }

                LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxSize()) {
                    items(ordered, key = { it.key }) { video ->
                        val on = video.name in included
                        val thumbnail by produceState<android.graphics.Bitmap?>(null, video.id) {
                            value = withContext(Dispatchers.IO) { library.thumbnail(video, 240, 135) }
                        }
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(MaterialTheme.colorScheme.surfaceVariant)
                                // Toucher la vague la lit ; seul l'interrupteur la retire ou la remet dans le film.
                                .clickable { onPlay(ordered, video) }
                                .padding(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Switch(
                                checked = on,
                                onCheckedChange = {
                                    if (it) included.add(video.name) else included.remove(video.name)
                                    persist()
                                },
                                colors = SwitchDefaults.colors(checkedTrackColor = SurfColors.Aqua, checkedThumbColor = SurfColors.OnAqua),
                            )
                            Box(Modifier.width(96.dp).aspectRatio(16f / 9f).clip(RoundedCornerShape(8.dp)).background(Color.Black)) {
                                thumbnail?.let {
                                    androidx.compose.foundation.Image(it.asImageBitmap(), null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                                }
                                Text("▶", color = Color.White, fontSize = 18.sp, modifier = Modifier.align(Alignment.Center))
                            }
                            Column(Modifier.weight(1f)) {
                                Text(
                                    titles[video.key] ?: VideoNaming.shortTitle(video.name),
                                    color = if (on) SurfColors.Foam else SurfColors.Muted,
                                    fontSize = 15.sp, fontWeight = FontWeight.Bold, maxLines = 1,
                                )
                                Text(
                                    VideoNaming.parse(video.name)?.dateTime?.let { "${it.hour} h ${"%02d".format(it.minute)}" }.orEmpty() +
                                        " · ${formatMontageDuration(video.durationMs)} · ${formatMontageSize(video.sizeBytes)}",
                                    color = SurfColors.Muted, fontSize = 12.sp, maxLines = 1,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
    sameFound?.let { (same, different) -> SurfCamTheme {
        val keep = same.first()
        val copies = same.drop(1)
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { sameFound = null },
            title = { Text("Ce film existe déjà") },
            text = {
                Text(
                    "Un film avec exactement ces vagues existe déjà (${formatMontageDuration(keep.durationMs)} · ${formatMontageSize(keep.sizeBytes)})." +
                        (if (copies.isNotEmpty()) " Il y en a ${copies.size + 1} copies : en le gardant, les copies en trop sont supprimées." else "") +
                        "\n\nLe garder, ou l'écraser par un nouveau ?",
                )
            },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = {
                    sameFound = null
                    film = keep
                    prefs.edit().putString("film_$montageId", keep.name).putStringSet("contenu_${keep.name}", chosen.map { it.name }.toSet()).apply()
                    info = "Film existant gardé."
                    if (copies.isNotEmpty()) deleter(copies, "${copies.size} copie(s) en trop supprimée(s).")
                }) { Text("Garder l'existant") }
            },
            dismissButton = {
                Row {
                    androidx.compose.material3.TextButton(onClick = { sameFound = null }) { Text("Annuler") }
                    androidx.compose.material3.TextButton(onClick = { sameFound = null; create(same + different) }) { Text("Écraser", color = SurfColors.Warn) }
                }
            },
        )
    } }
}

private fun formatMontageDuration(ms: Long): String {
    val s = ms / 1000
    return if (s >= 3600) "%d h %02d".format(s / 3600, s % 3600 / 60) else "%d min %02d s".format(s / 60, s % 60)
}

private fun formatMontageSize(bytes: Long): String = if (bytes >= 1_000_000_000L) "%.1f Go".format(bytes / 1e9) else "${bytes / 1_000_000} Mo"
