package com.surfcam.app.presentation

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.surfcam.app.data.library.FavoritesStore
import com.surfcam.app.data.library.LibraryVideo
import com.surfcam.app.data.library.MyWaves
import com.surfcam.app.domain.naming.VideoNaming
import com.surfcam.app.presentation.theme.SurfColors

/** Les vagues de chaque surfeur (prénom → vagues lisibles, de la plus récente à la plus ancienne). */
@Composable
private fun rememberSurferWaves(ctx: S3Context): Pair<List<String>, Map<String, List<LibraryVideo>>> {
    val context = LocalContext.current
    return remember(ctx.videos) {
        val my = MyWaves(context)
        val names = try { my.names() } catch (_: Exception) { emptyList() }
        val who = try { my.allSurfers().mapValues { MyWaves.capitalized(it.value) } } catch (_: Exception) { emptyMap() }
        val waves = ctx.videos.filter { !it.pending && !VideoNaming.isWidePart(it.name) && !WaveFilter.isFilmOrSession(it.name) }
        val by = waves.mapNotNull { v -> who[v.name.removeSuffix(".mp4")]?.let { it to v } }
            .groupBy({ it.first }, { it.second })
            .mapValues { (_, l) -> l.sortedByDescending { startOf(it) } }
        // Un prénom attribué mais absent de la liste (ancienne version) apparaît quand même.
        val all = (names + by.keys).distinctBy { it.lowercase() }
        all to by
    }
}

/** Ce qui n'est pas une vague : films des vagues, morceaux et films de session. */
internal object WaveFilter {
    fun isFilmOrSession(name: String): Boolean {
        val p = VideoNaming.parse(name)
        return name.contains("Film des vagues") || p?.isMontage == true || p?.isSession == true || name.contains(" - Session")
    }
}

// ---------------------------------------------------------------------------------------------------------------------
// Onglet Surfeurs
// ---------------------------------------------------------------------------------------------------------------------

@Composable
fun SurfersTab(ctx: S3Context) {
    val (names, waves) = rememberSurferWaves(ctx)
    LazyColumn(
        Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            S3Header("Surfeurs", if (names.isEmpty()) null else s3Plural(names.size, "surfeur")) {
                S3IconButton(onClick = { ctx.shell.settings = true }) { gearIcon(it) }
            }
        }
        if (names.isEmpty()) item {
            Text(
                "Personne pour l'instant. Ouvre une session, touche « Revoir et trier », puis « Qui ? » sur une vague pour dire qui surfe. " +
                    "Chaque surfeur aura ensuite sa page, ses films et ses partages.",
                color = SurfColors.Muted, fontSize = 15.sp, modifier = Modifier.padding(vertical = 16.dp),
            )
        }
        items(names, key = { it }) { name ->
            val list = waves[name].orEmpty()
            val sessions = list.mapNotNull { v -> ctx.sessions.firstOrNull { s -> s.waves.any { it.key == v.key } }?.startMs }.distinct().size
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(SurfColors.Deep).clickable { ctx.shell.surfer = name }.padding(10.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box {
                    S3Thumb(ctx.library, list.firstOrNull(), Modifier.width(96.dp).aspectRatio(16f / 9f))
                    Box(Modifier.padding(6.dp).size(14.dp).clip(CircleShape).background(surferColor(name)))
                }
                Column(Modifier.weight(1f)) {
                    Text(name, color = SurfColors.Foam, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    Text(
                        if (list.isEmpty()) "Aucune vague" else "${s3Plural(list.size, "vague")} · ${s3Plural(sessions.coerceAtLeast(1), "session")}",
                        color = SurfColors.Muted, fontSize = 13.sp,
                    )
                }
                Text("›", color = SurfColors.Muted, fontSize = 18.sp)
            }
        }
    }
}

@Composable
fun SurferPage(ctx: S3Context, name: String, onBack: () -> Unit) {
    val context = LocalContext.current
    val (_, waves) = rememberSurferWaves(ctx)
    val list = waves[name].orEmpty()
    var share by remember { mutableStateOf(false) }
    // Ses vagues rangées par session (la plus récente d'abord) ; une vague hors de toute session forme son propre groupe.
    val bySession = remember(list, ctx.sessions) {
        list.groupBy { v -> ctx.sessions.firstOrNull { s -> s.waves.any { it.key == v.key } }?.startMs ?: startOf(v) }
            .toList().sortedByDescending { it.first }
            .map { (k, l) -> k to l.sortedBy { startOf(it) } }
    }
    val favs = remember(list) { FavoritesStore(context).all() }
    LazyColumn(
        Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item { S3Header(name, "${s3Plural(list.size, "vague")} · ${s3Plural(bySession.size, "session")}", onBack = onBack) }
        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                S3Button("Voir toutes ses vagues", Modifier.fillMaxWidth(), primary = true, enabled = list.isNotEmpty()) {
                    val ordered = list.sortedBy { startOf(it) }
                    ctx.onLibrary(LibraryStart.Play(ordered.map { it.key }, ordered.first().key, autoAdvance = true))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    S3Button("Créer son film", Modifier.weight(1f), enabled = list.isNotEmpty()) {
                        ctx.onLibrary(LibraryStart.Montage("s3-surfeur-$name", "Film de $name", list.sortedBy { startOf(it) }.map { it.key }))
                    }
                    S3Button("Partager", Modifier.weight(1f), enabled = list.isNotEmpty()) { share = true }
                }
            }
        }
        if (list.isEmpty()) item {
            Text("Aucune vague attribuée à $name pour l'instant.", color = SurfColors.Muted, modifier = Modifier.padding(vertical = 16.dp))
        }
        items(bySession, key = { it.first }) { (start, l) ->
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(SurfColors.Deep).padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(s3Day(start), color = SurfColors.Foam, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                        Text("${s3Clock(start)} · ${s3Plural(l.size, "vague")}", color = SurfColors.Muted, fontSize = 12.sp)
                    }
                    TextButton(onClick = { ctx.onLibrary(LibraryStart.Montage("s3-surfeur-$name-$start", "Film de $name · ${s3Clock(start)}", l.map { it.key })) }) { Text("Film") }
                    TextButton(onClick = { shareFiles(context, l, ctx.videos, "SurfCam : vagues de $name") }) { Text("Partager") }
                }
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    l.forEach { v ->
                        Box(Modifier.width(140.dp).aspectRatio(16f / 9f).clickable { ctx.onLibrary(LibraryStart.Play(l.map { it.key }, v.key)) }) {
                            S3Thumb(ctx.library, v, Modifier.fillMaxSize())
                            if (v.name in favs) Text("★", color = SurfColors.Warn, fontSize = 16.sp, modifier = Modifier.align(Alignment.TopEnd).padding(6.dp))
                        }
                    }
                }
            }
        }
    }
    if (share) ShareDialog(
        ctx, name,
        buildList {
            add(ShareGroup("Toutes ses vagues", list.sortedBy { startOf(it) }, "Film de $name", "s3-surfeur-$name"))
            bySession.take(6).forEach { (start, l) -> add(ShareGroup("${s3Day(start)} · ${s3Clock(start)}", l, "Film de $name · ${s3Clock(start)}", "s3-surfeur-$name-$start")) }
            list.filter { it.name in favs }.takeIf { it.isNotEmpty() }?.let { add(ShareGroup("Ses favoris", it.sortedBy { v -> startOf(v) }, "Film de $name · best-of", "s3-surfeur-$name-favoris")) }
        },
    ) { share = false }
}

// ---------------------------------------------------------------------------------------------------------------------
// Onglet Studio : créer des films et retrouver ceux déjà créés.
// ---------------------------------------------------------------------------------------------------------------------

@Composable
fun StudioTab(ctx: S3Context) {
    val context = LocalContext.current
    val films = remember(ctx.videos) { SessionCatalog.films(ctx.videos) }
    val (names, surferWaves) = rememberSurferWaves(ctx)
    var pickSession by remember { mutableStateOf(false) }
    var pickSurfer by remember { mutableStateOf(false) }
    var filmMenu by remember { mutableStateOf<LibraryVideo?>(null) }
    var confirmDelete by remember { mutableStateOf<LibraryVideo?>(null) }
    // Films en double déjà présents (créés avant la détection) : même règle que « Faire de la place ».
    val duplicates = remember(films) {
        val byKey = films.associateBy { it.key }
        com.surfcam.app.domain.library.CleanupPlanner.duplicateFilms(
            films.map { com.surfcam.app.domain.library.CleanItem(it.key, it.name, !it.isExternal, it.sizeBytes, it.durationMs, it.modifiedMs) },
        ).mapNotNull { byKey[it.key] }
    }
    var confirmDuplicates by remember { mutableStateOf(false) }
    val favorites = remember(ctx.videos) {
        val favs = FavoritesStore(context).all()
        ctx.videos.filter { it.name in favs && !it.pending }.sortedBy { startOf(it) }
    }
    LazyColumn(
        Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            S3Header("Studio", "Créer et retrouver tes films") {
                S3IconButton(onClick = { ctx.shell.settings = true }) { gearIcon(it) }
            }
        }
        item { S3Section("Créer un film") }
        item {
            S3Group {
                S3Row("Film d'une session", "Toutes ses vagues, dans l'ordre", enabled = ctx.sessions.any { it.waves.isNotEmpty() }) { pickSession = true }
                S3Row("Film d'un surfeur", "Toutes ses vagues, toutes sessions", enabled = surferWaves.isNotEmpty()) { pickSurfer = true }
                S3Row("Best-of des favoris", if (favorites.isEmpty()) "Ajoute des étoiles dans le lecteur" else s3Plural(favorites.size, "vague"), enabled = favorites.isNotEmpty()) {
                    ctx.onLibrary(LibraryStart.Montage("s3-bestof", "Best-of", favorites.map { it.key }))
                }
            }
        }
        item { S3Section("Films créés · ${films.size}") }
        if (duplicates.isNotEmpty()) item {
            S3Group {
                S3Row(
                    "${s3Plural(duplicates.size, "film")} en double",
                    "Libère ${s3Size(duplicates.sumOf { it.sizeBytes })} · le plus récent de chaque film est gardé",
                    danger = true, enabled = !ctx.running,
                ) { confirmDuplicates = true }
            }
        }
        if (films.isEmpty()) item {
            Text("Aucun film pour l'instant. Choisis une session ou un surfeur ci-dessus : coche les vagues, puis « Créer le film ».", color = SurfColors.Muted, fontSize = 14.sp)
        }
        items(films, key = { it.key }) { f ->
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(SurfColors.Deep)
                    .clickable { ctx.onLibrary(LibraryStart.Play(films.map { it.key }, f.key)) }.padding(10.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                S3Thumb(ctx.library, f, Modifier.width(112.dp).aspectRatio(16f / 9f))
                Column(Modifier.weight(1f)) {
                    Text(filmTitle(f), color = SurfColors.Foam, fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("${s3Day(startOf(f))} · ${s3Clock(startOf(f))}", color = SurfColors.Muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("${s3Duration(f.durationMs)} · ${s3Size(f.sizeBytes)}" + if (f in duplicates) " · en double" else "", color = if (f in duplicates) SurfColors.Warn else SurfColors.Muted, fontSize = 12.sp, maxLines = 1)
                }
                Box(Modifier.size(48.dp).clip(CircleShape).clickable { filmMenu = f }, contentAlignment = Alignment.Center) {
                    Text("⋯", color = SurfColors.Foam, fontSize = 22.sp)
                }
            }
        }
    }

    if (pickSession) PickDialog(
        "Film de quelle session ?",
        ctx.sessions.filter { it.waves.isNotEmpty() }.map { s -> "${s3Day(s.startMs)} · ${s3Clock(s.startMs)} · ${s3Plural(s.waves.size, "vague")}" to s },
        onDismiss = { pickSession = false },
    ) { s ->
        pickSession = false
        ctx.onLibrary(LibraryStart.Montage("s3-session-${s.startMs}", "Session ${s3Clock(s.startMs)} → ${s3Clock(s.endMs)}", s.waves.map { it.key }))
    }
    if (pickSurfer) PickDialog(
        "Film de quel surfeur ?",
        names.filter { surferWaves[it].orEmpty().isNotEmpty() }.map { n -> "$n · ${s3Plural(surferWaves[n].orEmpty().size, "vague")}" to n },
        onDismiss = { pickSurfer = false },
    ) { n ->
        pickSurfer = false
        ctx.onLibrary(LibraryStart.Montage("s3-surfeur-$n", "Film de $n", surferWaves[n].orEmpty().sortedBy { startOf(it) }.map { it.key }))
    }
    filmMenu?.let { f ->
        AlertDialog(
            onDismissRequest = { filmMenu = null },
            title = { Text(filmTitle(f)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    S3Button("Lire", Modifier.fillMaxWidth(), primary = true) { filmMenu = null; ctx.onLibrary(LibraryStart.Play(listOf(f.key), f.key)) }
                    S3Button("Partager", Modifier.fillMaxWidth()) { filmMenu = null; shareFiles(context, listOf(f), ctx.videos, "SurfCam : ${VideoNaming.shortTitle(f.name)}") }
                    S3Button("Supprimer", Modifier.fillMaxWidth(), danger = true) { filmMenu = null; confirmDelete = f }
                }
            },
            confirmButton = { TextButton(onClick = { filmMenu = null }) { Text("Fermer") } },
        )
    }
    if (confirmDuplicates) AlertDialog(
        onDismissRequest = { confirmDuplicates = false },
        title = { Text("Supprimer les films en double ?") },
        text = { Text("${s3Plural(duplicates.size, "copie")} identique(s) à un autre film (même durée, même taille). Le plus récent de chaque film est gardé. ${s3Size(duplicates.sumOf { it.sizeBytes })} libérés. Les vagues ne sont pas touchées.") },
        confirmButton = { TextButton(onClick = { confirmDuplicates = false; ctx.delete(duplicates, "${s3Size(duplicates.sumOf { it.sizeBytes })} libérés.") }) { Text("Supprimer", color = SurfColors.Alert) } },
        dismissButton = { TextButton(onClick = { confirmDuplicates = false }) { Text("Annuler") } },
    )
    confirmDelete?.let { f ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("Supprimer ce film ?") },
            text = { Text("« ${filmTitle(f)} » (${s3Size(f.sizeBytes)}). Les vagues sont gardées : tu pourras le recréer.") },
            confirmButton = { TextButton(onClick = { confirmDelete = null; ctx.delete(listOf(f), "Film supprimé.") }) { Text("Supprimer", color = SurfColors.Alert) } },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Annuler") } },
        )
    }
}

/** Liste de choix simple dans une fenêtre (sessions, surfeurs). */
@Composable
internal fun <T> PickDialog(title: String, items: List<Pair<String, T>>, onDismiss: () -> Unit, onPick: (T) -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                if (items.isEmpty()) Text("Rien à choisir pour l'instant.", color = SurfColors.Muted)
                items.forEach { (label, value) ->
                    Text(
                        label, color = SurfColors.Foam, fontSize = 15.sp,
                        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { onPick(value) }.padding(vertical = 14.dp, horizontal = 4.dp),
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Annuler") } },
    )
}

/** Titre lisible d'un film : « Film de Dorian » quand le prénom est dans le nom, sinon « Film des vagues ». */
internal fun filmTitle(f: LibraryVideo): String =
    VideoNaming.parse(f.name)?.label?.let { "Film de $it" } ?: "Film des vagues"
