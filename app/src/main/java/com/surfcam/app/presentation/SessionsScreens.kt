package com.surfcam.app.presentation

import androidx.compose.foundation.lazy.itemsIndexed
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.surfcam.app.data.library.FavoritesStore
import com.surfcam.app.data.library.LibraryVideo
import com.surfcam.app.data.library.ShareNames
import com.surfcam.app.presentation.theme.SurfColors
import com.surfcam.app.service.OfflineAnalysis

// ---------------------------------------------------------------------------------------------------------------------
// Onglet Sessions : l'historique, de la plus récente à la plus ancienne. Une session = une carte, jamais ses fichiers.
// ---------------------------------------------------------------------------------------------------------------------

@Composable
fun SessionsTab(ctx: S3Context, mediaAllowed: Boolean, onAskMedia: () -> Unit, onOpenLibrary: () -> Unit) {
    var filter by remember { mutableIntStateOf(0) }
    var showCloud by remember { mutableStateOf(false) }
    if (showCloud) CloudVideosScreen { showCloud = false }
    val shown = when (filter) {
        1 -> ctx.sessions.filter { it.unnamed > 0 }
        2 -> ctx.sessions.filter { it.waves.isNotEmpty() && it.unnamed == 0 }
        else -> ctx.sessions
    }
    LazyColumn(
        Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(key = "titre") {
            S3Header(
                "Sessions",
                if (!ctx.loaded) "Chargement…" else "${s3Plural(ctx.sessions.size, "session")} · ${s3Size(ctx.videos.sumOf { it.sizeBytes })} de vidéos",
            ) {
                S3IconButton(onClick = onOpenLibrary) { calendarIcon(it) }
                S3IconButton(onClick = { ctx.shell.settings = true }) { gearIcon(it) }
            }
        }
        item(key = "analyse") { OfflineBanner() }
        if (!mediaAllowed) item(key = "v2") {
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(SurfColors.Deep).padding(14.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("Voir aussi les sessions filmées avec SurfCam V2", color = SurfColors.Foam, fontSize = 14.sp, modifier = Modifier.weight(1f))
                S3Button("Autoriser", primary = true, onClick = onAskMedia)
            }
        }
        item(key = "cloud") {
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(SurfColors.Deep).clickable { showCloud = true }.padding(14.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("☁  Vidéos dans le cloud (Google Photos)", color = SurfColors.Foam, fontSize = 14.sp, modifier = Modifier.weight(1f))
                Text("›", color = SurfColors.Muted, fontSize = 18.sp)
            }
        }
        if (ctx.sessions.isNotEmpty()) item(key = "filtres") {
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("Toutes", "À identifier", "Identifiées").forEachIndexed { i, label -> S3Chip(label, filter == i) { filter = i } }
            }
        }
        if (ctx.loaded && ctx.sessions.isEmpty()) item(key = "vide") {
            Text("Aucune session pour l'instant. Filme ta première session depuis l'onglet Filmer.", color = SurfColors.Muted, fontSize = 15.sp, modifier = Modifier.padding(vertical = 24.dp))
        }
        if (ctx.loaded && ctx.sessions.isNotEmpty() && shown.isEmpty()) item(key = "rien") {
            Text("Aucune session dans ce filtre.", color = SurfColors.Muted, modifier = Modifier.padding(vertical = 16.dp))
        }
        // Clé unique même si deux sessions ont le même début (le crash « Key was already used »).
        itemsIndexed(shown, key = { i, s -> "${s.startMs}·$i" }) { _, s ->
            if (s === shown.first() && filter == 0) SessionHero(ctx, s) else SessionRow(ctx, s)
        }
    }
}

@Composable
internal fun S3Chip(label: String, selected: Boolean, onClick: () -> Unit) {
    Text(
        label, color = if (selected) SurfColors.OnAqua else SurfColors.Foam, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
        modifier = Modifier.clip(RoundedCornerShape(20.dp)).background(if (selected) SurfColors.Aqua else SurfColors.Card)
            .clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 12.dp),
    )
}

private fun cover(s: SessionSummary): LibraryVideo? = s.waves.firstOrNull() ?: s.files.firstOrNull()

private fun statusOf(s: SessionSummary): Pair<String, Color> = when {
    s.waves.isEmpty() -> "Aucune vague" to SurfColors.Muted
    s.unnamed > 0 -> "${s.unnamed} à identifier" to SurfColors.Warn
    else -> "Identifiées" to SurfColors.Ok
}

private fun whereOf(s: SessionSummary): String? = when {
    s.onCard && s.onPhone -> "téléphone + carte"
    s.onCard -> "carte SD"
    else -> null
}

private fun facts(s: SessionSummary): String = listOfNotNull(
    s3Plural(s.waves.size, "vague"),
    s.surfers.size.takeIf { it > 0 }?.let { s3Plural(it, "surfeur") },
    whereOf(s),
).joinToString(" · ")

/** La dernière session, en grand. */
@Composable
private fun SessionHero(ctx: S3Context, s: SessionSummary) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(SurfColors.Deep).clickable { ctx.shell.session = s.startMs },
    ) {
        Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f)) {
            S3Thumb(ctx.library, cover(s), Modifier.fillMaxSize())
            Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xCC0A151C)))))
            Column(Modifier.align(Alignment.BottomStart).padding(14.dp)) {
                Text("DERNIÈRE SESSION", color = SurfColors.Aqua, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
                Text(s3Day(s.startMs), color = SurfColors.Foam, fontSize = 22.sp, fontWeight = FontWeight.ExtraBold)
                Text("${s3Clock(s.startMs)} → ${s3Clock(s.endMs)} · ${s3Duration(s.endMs - s.startMs)}", color = SurfColors.Foam, fontSize = 13.sp)
            }
        }
        Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(facts(s), color = SurfColors.Foam, fontSize = 14.sp, modifier = Modifier.weight(1f))
            val (st, c) = statusOf(s)
            Text(st, color = c, fontSize = 13.sp, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun SessionRow(ctx: S3Context, s: SessionSummary) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(SurfColors.Deep).clickable { ctx.shell.session = s.startMs }.padding(10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        S3Thumb(ctx.library, cover(s), Modifier.width(112.dp).aspectRatio(16f / 9f))
        Column(Modifier.weight(1f)) {
            Text(s3Day(s.startMs), color = SurfColors.Foam, fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("${s3Clock(s.startMs)} → ${s3Clock(s.endMs)} · ${facts(s)}", color = SurfColors.Muted, fontSize = 12.sp, maxLines = 2)
            val (st, c) = statusOf(s)
            Text(st, color = c, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        }
    }
}

/** Analyse d'une session en cours (retrouver les vagues manquées) : progression, puis le bilan. */
@Composable
internal fun OfflineBanner() {
    val job by OfflineAnalysis.job.collectAsState()
    val j = job ?: return
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(SurfColors.Deep).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (!j.done) {
            Text("${j.phase} de la session ${j.title} : ${(j.progress * 100).toInt()} % · ${s3Plural(j.found, "vague")}", color = SurfColors.Foam, fontSize = 14.sp)
            LinearProgressIndicator(progress = { j.progress }, modifier = Modifier.fillMaxWidth(), color = SurfColors.Aqua)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(j.etaMinutes()?.let { "Encore environ $it min · tu peux verrouiller l'écran" } ?: "Estimation en cours…", color = SurfColors.Muted, fontSize = 12.sp, modifier = Modifier.weight(1f))
                TextButton(onClick = { OfflineAnalysis.cancel() }) { Text("Annuler") }
            }
        } else {
            Text(j.result ?: "Analyse terminée.", color = SurfColors.Foam, fontSize = 14.sp)
            TextButton(onClick = { OfflineAnalysis.dismiss() }) { Text("OK") }
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------------
// Page d'une session : tout ce qui la concerne est ici.
// ---------------------------------------------------------------------------------------------------------------------

@Composable
fun SessionPage(ctx: S3Context, s: SessionSummary, onOpenRejects: () -> Unit, onOpenMine: () -> Unit, onBack: () -> Unit) {
    val context = LocalContext.current
    var share by remember { mutableStateOf(false) }
    val exporter = remember { com.surfcam.app.data.library.Exporter(context) }
    var exportDay by remember { mutableStateOf<java.time.LocalDate?>(null) }
    exportDay?.let { d -> ExportDayScreen(exporter, d, autoSend = true) { exportDay = null } }
    var cardCopy by remember { mutableStateOf(false) }
    if (cardCopy) CardCopyDialog(java.time.Instant.ofEpochMilli(s.startMs).atZone(java.time.ZoneId.systemDefault()).toLocalDate()) { cardCopy = false }
    var surferMenu by remember { mutableStateOf<String?>(null) }
    var confirmFind by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    val sessionTitle = "Session ${s3Clock(s.startMs)} → ${s3Clock(s.endMs)}"
    val waveKeys = s.waves.map { it.key }

    // --- R7 : rejeu du journal de capteurs de la session --------------------------------------------------------------
    val scope = rememberCoroutineScope()
    val analysisKey = s.group?.startMs ?: s.startMs
    val job by OfflineAnalysis.job.collectAsState()
    val r7Clips = remember(job, ctx.videos, analysisKey) {
        context.getSharedPreferences("r7", android.content.Context.MODE_PRIVATE).getStringSet("clips_$analysisKey", emptySet()).orEmpty()
    }
    var confirmKeepR7 by remember { mutableStateOf(false) }
    var demoting by remember { mutableStateOf(false) }
    var r7Busy by remember { mutableStateOf<String?>(null) }
    var mismatch by remember { mutableStateOf<Pair<android.net.Uri, String>?>(null) }
    val sources = remember(s, ctx.videos) {
        val parts = s.group?.parts.orEmpty().sortedBy { it.partNumber }.mapNotNull { p -> ctx.videos.firstOrNull { it.key == p.key } }
        parts.ifEmpty { listOfNotNull(s.group?.film?.let { f -> ctx.videos.firstOrNull { it.key == f.key } }) }
    }
    fun runR7From(open: () -> java.io.InputStream?) {
        r7Busy = "Rejeu du journal avec R7…"
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    open()?.bufferedReader()?.use { com.surfcam.app.domain.analysis.JournalReplay.replay(it) }
                } catch (e: Exception) { null }
            }
            r7Busy = null
            when {
                result == null -> ctx.shell.message = "Impossible de lire ce journal."
                result.frames == 0 -> ctx.shell.message = "Ce fichier n'est pas un journal de capteurs SurfCam."
                result.ranges.isEmpty() -> ctx.shell.message = "R7 ne trouve aucune vague dans ce journal (${result.frames} images)."
                !OfflineAnalysis.startR7(context, sources, analysisKey, "${s3Clock(s.startMs)} → ${s3Clock(s.endMs)}", result.ranges.map { it.startUs to it.endUs }, s.group?.let { indexKeyIn(ctx.videos, it) }) ->
                    ctx.shell.message = "Une analyse est déjà en cours : annule-la d'abord."
                else -> ctx.shell.message = "R7 : ${s3Plural(result.ranges.size, "vague")} trouvée(s), découpage en cours."
            }
        }
    }
    fun runR7(uri: android.net.Uri) = runR7From { context.contentResolver.openInputStream(uri) }
    // Le journal doit être celui de cette session : son nom porte l'heure du départ (« SurfCam-journal-2026-12-07_12h20 »).
    fun checkJournal(uri: android.net.Uri) {
        val name = try {
            context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        } catch (_: Exception) { null } ?: ""
        val stamp = Regex("""SurfCam-journal-(\d{4})-(\d{2})-(\d{2})_(\d{2})h(\d{2})""").find(name)?.groupValues?.drop(1)?.map { it.toInt() }
        val at = stamp?.let { (y, mo, d, h, mi) -> java.time.ZonedDateTime.of(y, mo, d, h, mi, 0, 0, java.time.ZoneId.systemDefault()).toInstant().toEpochMilli() }
        if (at != null && kotlin.math.abs(at - analysisKey) <= 3 * 60_000L) runR7(uri) else mismatch = uri to name
    }
    val pickJournal = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) checkJournal(uri) }
    // Ranger les autres vagues dans « Vagues rejetées » : Android demande l'accord pour les fichiers créés par la V2.
    var pendingDemote by remember { mutableStateOf<List<LibraryVideo>>(emptyList()) }
    fun demoteNow(list: List<LibraryVideo>) {
        demoting = true
        scope.launch {
            val moved = withContext(Dispatchers.IO) { list.count { v -> try { markNotWave(context, ctx.library, v) != null } catch (_: Exception) { false } } }
            demoting = false
            ctx.shell.message = if (moved == list.size) "${s3Plural(moved, "vague")} rangée(s) dans « Vagues rejetées »." else "$moved sur ${list.size} rangée(s) ; les autres n'ont pas pu être déplacées."
            ctx.refresh()
        }
    }
    val writeConsent = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        if (r.resultCode == android.app.Activity.RESULT_OK) demoteNow(pendingDemote) else ctx.shell.message = "Rien n'a été déplacé."
        pendingDemote = emptyList()
    }
    fun keepOnlyR7() {
        val others = s.waves.filter { it.name.removeSuffix(".mp4") !in r7Clips }
        if (others.isEmpty()) return
        try {
            val sender = android.provider.MediaStore.createWriteRequest(context.contentResolver, others.map { it.uri }).intentSender
            pendingDemote = others
            writeConsent.launch(androidx.activity.result.IntentSenderRequest.Builder(sender).build())
        } catch (_: Exception) {
            demoteNow(others)
        }
    }
    // Journal de cette session écrit par SurfCam 3 lui-même : gardé dans l'appli à chaque session, pas besoin de le chercher.
    val ownJournal: java.io.File? = remember(analysisKey) {
        val stampOf = Regex("""SurfCam-journal-(\d{4})-(\d{2})-(\d{2})_(\d{2})h(\d{2})""")
        java.io.File(context.filesDir, "journaux").listFiles().orEmpty().filter { it.length() > 0 }.firstOrNull { f ->
            val st = stampOf.find(f.name)?.groupValues?.drop(1)?.map { it.toInt() } ?: return@firstOrNull false
            val at = java.time.ZonedDateTime.of(st[0], st[1], st[2], st[3], st[4], 0, 0, java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
            kotlin.math.abs(at - analysisKey) <= 3 * 60_000L
        }
    }

    fun review() {
        if (s.filmed) ctx.onLibrary(LibraryStart.Review(s.startMs))
        else if (s.waves.isNotEmpty()) ctx.onLibrary(LibraryStart.Play(waveKeys, waveKeys.first(), autoAdvance = true))
    }

    LazyColumn(
        Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item { S3Header(s3Day(s.startMs), "${s3Clock(s.startMs)} → ${s3Clock(s.endMs)} · ${s3Duration(s.endMs - s.startMs)}", onBack = onBack) }
        item {
            Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).clickable(enabled = s.waves.isNotEmpty()) {
                ctx.onLibrary(LibraryStart.Play(waveKeys, waveKeys.first(), autoAdvance = true))
            }) {
                S3Thumb(ctx.library, cover(s), Modifier.fillMaxSize())
                if (s.waves.isNotEmpty()) Box(
                    Modifier.align(Alignment.Center).size(64.dp).clip(CircleShape).background(Color(0x990A151C)),
                    contentAlignment = Alignment.Center,
                ) { Text("▶", color = SurfColors.Foam, fontSize = 26.sp) }
            }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Stat(Modifier.weight(1f), "${s.waves.size}", if (s.waves.size > 1) "vagues" else "vague")
                Stat(Modifier.weight(1f), "${s.surfers.size}", if (s.surfers.size > 1) "surfeurs" else "surfeur")
                Stat(Modifier.weight(1f), "${s.unnamed}", "à identifier", if (s.unnamed > 0) SurfColors.Warn else SurfColors.Foam)
            }
        }
        item { OfflineBanner() }
        if (r7Clips.isNotEmpty()) item {
            val others = s.waves.filter { it.name.removeSuffix(".mp4") !in r7Clips }
            val mine = s.waves.count { it.name.removeSuffix(".mp4") in r7Clips }
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(SurfColors.Deep).padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("R7 a retenu ${s3Plural(mine, "vague")} dans cette session.", color = SurfColors.Foam, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                if (others.isNotEmpty()) {
                    Text(
                        "${s3Plural(others.size, "autre vague")} vien${if (others.size > 1) "nent" else "t"} de l'ancien détecteur ou de l'ancienne analyse.",
                        color = SurfColors.Muted, fontSize = 13.sp,
                    )
                    S3Button("Garder seulement les vagues R7", Modifier.fillMaxWidth(), primary = true, enabled = !ctx.running && !demoting) { confirmKeepR7 = true }
                } else {
                    Text("La session ne contient plus que les vagues R7.", color = SurfColors.Ok, fontSize = 13.sp)
                }
            }
        }
        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                S3Button(if (s.filmed) "Revoir et trier" else "Revoir les vagues", Modifier.fillMaxWidth(), primary = true, enabled = s.filmed || s.waves.isNotEmpty()) { review() }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    S3Button("Créer un film", Modifier.weight(1f), enabled = s.waves.isNotEmpty()) {
                        ctx.onLibrary(LibraryStart.Montage("s3-session-${s.startMs}", sessionTitle, waveKeys))
                    }
                    S3Button("Partager", Modifier.weight(1f), enabled = s.waves.isNotEmpty()) { share = true }
                }
                // Envoie vers le Drive tout ce que l'appli a enregistré ce jour-là : vagues, rejets, plans larges, session,
                // rapports, journaux. Même écran que « Exporter une journée », avec l'envoi lancé d'un geste.
                S3Button("☁  Envoyer tout vers le Drive", Modifier.fillMaxWidth()) {
                    exportDay = java.time.Instant.ofEpochMilli(s.startMs).atZone(java.time.ZoneId.systemDefault()).toLocalDate()
                }
                // Copie les vidéos du téléphone vers la carte USB (vérifiées, puis effacées du téléphone) ; elles se lisent ensuite depuis la carte.
                S3Button("▣  Copier sur la carte USB", Modifier.fillMaxWidth()) { cardCopy = true }
            }
        }
        item { S3Section("Surfeurs") }
        item {
            S3Group {
                if (s.surfers.isEmpty() && s.waves.isNotEmpty()) S3Row("Personne n'est encore identifié", "Dans « Revoir et trier », touche « Qui ? » sur chaque vague", onClick = { review() })
                s.surfers.entries.sortedByDescending { it.value.size }.forEach { (name, list) ->
                    Row(
                        Modifier.fillMaxWidth().clickable { surferMenu = name }.padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Box(Modifier.size(14.dp).clip(CircleShape).background(surferColor(name)))
                        Text(name, color = SurfColors.Foam, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                        Text(s3Plural(list.size, "vague"), color = SurfColors.Muted, fontSize = 14.sp)
                        Text("›", color = SurfColors.Muted, fontSize = 15.sp)
                    }
                }
                if (s.unnamed > 0 && s.surfers.isNotEmpty()) S3Row(
                    "${s3Plural(s.unnamed, "vague")} sans prénom", "Les identifier",
                    onClick = { if (s.filmed) review() else onOpenMine() },
                )
                if (s.waves.isEmpty()) S3Row("Aucune vague dans cette session", null, trailing = "", enabled = false) {}
            }
        }
        item { S3Section("La session") }
        item {
            S3Group {
                if (s.waves.isNotEmpty()) S3Row("Voir toutes les vagues", "À la suite, une par une", onClick = {
                    ctx.onLibrary(LibraryStart.Play(waveKeys, waveKeys.first(), autoAdvance = true))
                })
                if (s.filmed) S3Row("Enregistrement complet", "${s3Plural(s.files.size, "fichier")} · ${s3Size(s.files.sumOf { it.sizeBytes })}", onClick = { review() })
                if (s.filmed) S3Row(
                    "Retrouver les vagues avec R7", if (OfflineAnalysis.running) "Une analyse est en cours" else "Rejoue le journal de la session avec le détecteur actuel",
                    enabled = !ctx.running, onClick = { confirmFind = true },
                )
                S3Row("Vagues rejetées", "Les fausses alertes, pour récupérer une bonne vague", onClick = onOpenRejects)
            }
        }
        item { S3Section("Fichiers") }
        item {
            S3Group {
                S3Row(
                    "Place occupée : ${s3Size(s.bytes)}",
                    "Sur " + (whereOf(s) ?: "le téléphone") + if (!s.filmed) " · pas d'enregistrement complet" else "",
                    trailing = "", enabled = false,
                ) {}
                if (s.files.isNotEmpty()) S3Row(
                    "Supprimer l'enregistrement complet", "Libère ${s3Size(s.files.sumOf { it.sizeBytes })} · les vagues sont gardées",
                    danger = true, enabled = !ctx.running, onClick = { confirmDelete = true },
                )
            }
        }
    }

    if (share) ShareDialog(
        ctx, sessionTitle,
        buildList {
            add(ShareGroup("Toutes les vagues", s.waves, sessionTitle, "s3-session-${s.startMs}"))
            s.surfers.entries.sortedByDescending { it.value.size }.forEach { (n, l) -> add(ShareGroup("Les vagues de $n", l, "Film de $n · ${s3Clock(s.startMs)}", "s3-surfeur-$n-${s.startMs}")) }
            val favs = FavoritesStore(context).all()
            s.waves.filter { it.name in favs }.takeIf { it.isNotEmpty() }?.let { add(ShareGroup("Les favoris", it, "Best-of · ${s3Clock(s.startMs)}", "s3-favoris-${s.startMs}")) }
        },
    ) { share = false }

    surferMenu?.let { name ->
        val list = s.surfers[name].orEmpty()
        AlertDialog(
            onDismissRequest = { surferMenu = null },
            title = { Text("$name · ${s3Plural(list.size, "vague")}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    S3Button("Voir ses vagues", Modifier.fillMaxWidth(), primary = true, enabled = list.isNotEmpty()) {
                        surferMenu = null
                        ctx.onLibrary(LibraryStart.Play(list.map { it.key }, list.first().key, autoAdvance = true))
                    }
                    S3Button("Créer son film", Modifier.fillMaxWidth(), enabled = list.isNotEmpty()) {
                        surferMenu = null
                        ctx.onLibrary(LibraryStart.Montage("s3-surfeur-$name-${s.startMs}", "Film de $name · ${s3Clock(s.startMs)}", list.map { it.key }))
                    }
                    S3Button("Partager ses vagues", Modifier.fillMaxWidth(), enabled = list.isNotEmpty()) {
                        surferMenu = null
                        shareFiles(context, list, ctx.videos, "SurfCam : vagues de $name")
                    }
                }
            },
            confirmButton = { TextButton(onClick = { surferMenu = null }) { Text("Fermer") } },
        )
    }

    if (confirmFind) {
        val running = OfflineAnalysis.running
        AlertDialog(
            onDismissRequest = { confirmFind = false },
            title = { Text("Retrouver les vagues avec R7") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "R7 rejoue le journal de capteurs de cette session : toutes les détections du tournage repassent dans le détecteur actuel. " +
                            "Quelques secondes, puis chaque vague retenue est découpée dans l'enregistrement complet. Rien n'est supprimé.",
                        fontSize = 14.sp,
                    )
                    if (ownJournal == null) Text(
                        "Choisis le fichier « SurfCam-journal-${java.text.SimpleDateFormat("yyyy-MM-dd_HH'h'mm", java.util.Locale.US).format(java.util.Date(analysisKey))}.txt » " +
                            "dans Téléchargements › SurfCam › Journaux, ou directement dans ton Drive (menu ☰ du sélecteur).",
                        fontSize = 14.sp, color = SurfColors.Aqua,
                    )
                    if (running) Text("Une analyse est en cours (ancienne méthode) : annule-la d'abord, ses clips ne sont créés qu'à la fin.", fontSize = 13.sp, color = SurfColors.Warn)
                    if (running) S3Button("Annuler l'analyse en cours", Modifier.fillMaxWidth()) { OfflineAnalysis.cancel() }
                }
            },
            confirmButton = {
                TextButton(enabled = !running && sources.isNotEmpty(), onClick = {
                    confirmFind = false
                    if (ownJournal != null) runR7From { ownJournal.inputStream() } else pickJournal.launch(arrayOf("text/plain", "*/*"))
                }) { Text(if (ownJournal != null) "Lancer R7" else "Choisir le journal") }
            },
            dismissButton = { TextButton(onClick = { confirmFind = false }) { Text("Fermer") } },
        )
    }

    mismatch?.let { (uri, name) ->
        AlertDialog(
            onDismissRequest = { mismatch = null },
            title = { Text("Ce journal correspond-il à la session ?") },
            text = { Text("« ${name.ifBlank { "fichier choisi" }} » ne porte pas l'heure de départ de cette session (${s3Clock(analysisKey)}). Avec le mauvais journal, les vagues seraient découpées au mauvais endroit.") },
            confirmButton = { TextButton(onClick = { mismatch = null; runR7(uri) }) { Text("Utiliser quand même") } },
            dismissButton = { TextButton(onClick = { mismatch = null; pickJournal.launch(arrayOf("text/plain", "*/*")) }) { Text("En choisir un autre") } },
        )
    }

    r7Busy?.let { AlertDialog(onDismissRequest = {}, title = { Text("R7") }, text = { Text(it) }, confirmButton = {}) }

    if (confirmKeepR7) {
        val others = s.waves.filter { it.name.removeSuffix(".mp4") !in r7Clips }
        AlertDialog(
            onDismissRequest = { confirmKeepR7 = false },
            title = { Text("Garder seulement les vagues R7 ?") },
            text = {
                Text(
                    "${s3Plural(others.size, "autre vague")} de cette session ${if (others.size > 1) "vont" else "va"} dans « Vagues rejetées ». Rien n'est supprimé : " +
                        "tu pourras en récupérer une avec « C'est une vague ». Android va te demander l'autorisation pour les fichiers créés par la V2.",
                )
            },
            confirmButton = { TextButton(onClick = { confirmKeepR7 = false; keepOnlyR7() }) { Text("Ranger les ${others.size}") } },
            dismissButton = { TextButton(onClick = { confirmKeepR7 = false }) { Text("Annuler") } },
        )
    }

    if (confirmDelete) {
        val bytes = s.files.sumOf { it.sizeBytes }
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Supprimer l'enregistrement complet ?") },
            text = { Text("${s3Plural(s.files.size, "fichier")} · ${s3Size(bytes)}. Tes ${s3Plural(s.waves.size, "vague")} sont gardées, mais tu ne pourras plus y chercher une vague manquée. C'est définitif.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    ctx.delete(s.files, "${s3Size(bytes)} libérés.")
                }) { Text("Supprimer", color = SurfColors.Alert) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Annuler") } },
        )
    }
}

@Composable
private fun Stat(modifier: Modifier, value: String, label: String, color: Color = SurfColors.Foam) {
    Column(
        modifier.clip(RoundedCornerShape(16.dp)).background(SurfColors.Deep).padding(vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(value, color = color, fontSize = 24.sp, fontWeight = FontWeight.ExtraBold)
        Text(label, color = SurfColors.Muted, fontSize = 12.sp)
    }
}

// ---------------------------------------------------------------------------------------------------------------------
// Partage : quelles vagues, sous quelle forme. Les fichiers d'origine ne sont jamais modifiés.
// ---------------------------------------------------------------------------------------------------------------------

/** Un choix du panneau de partage : son libellé, ses vagues, et le titre du film si on choisit « un seul film ». */
class ShareGroup(val label: String, val videos: List<LibraryVideo>, val filmTitle: String, val montageId: String)

/** Ouvre le menu de partage Android avec ces clips, nommés « Dorian vague 2 12h31 07-12 » quand le surfeur est connu. */
internal fun shareFiles(context: android.content.Context, list: List<LibraryVideo>, all: List<LibraryVideo>, subject: String) {
    if (list.isEmpty()) return
    val uris = ArrayList(list.map { ShareNames.shareUri(context, it, all) })
    val send = if (uris.size == 1) {
        Intent(Intent.ACTION_SEND).apply { type = "video/mp4"; putExtra(Intent.EXTRA_STREAM, uris.first()) }
    } else {
        Intent(Intent.ACTION_SEND_MULTIPLE).apply { type = "video/mp4"; putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris) }
    }.apply {
        putExtra(Intent.EXTRA_SUBJECT, subject)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        clipData = android.content.ClipData.newRawUri(null, uris.first()).also { c -> uris.drop(1).forEach { c.addItem(android.content.ClipData.Item(it)) } }
    }
    try {
        context.startActivity(Intent.createChooser(send, "Partager").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: Exception) {
    }
}

@Composable
internal fun ShareDialog(ctx: S3Context, title: String, groups: List<ShareGroup>, onDismiss: () -> Unit) {
    val context = LocalContext.current
    var chosen by remember { mutableIntStateOf(0) }
    var asFilm by remember { mutableStateOf(false) }
    val g = groups.getOrNull(chosen)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Partager") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Quelles vagues ?", color = SurfColors.Muted, fontSize = 13.sp)
                groups.forEachIndexed { i, grp ->
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { chosen = i }.padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = chosen == i, onClick = { chosen = i }, colors = RadioButtonDefaults.colors(selectedColor = SurfColors.Aqua))
                        Text("${grp.label} · ${grp.videos.size}", color = SurfColors.Foam, fontSize = 15.sp)
                    }
                }
                Text("Sous quelle forme ?", color = SurfColors.Muted, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp))
                listOf(false to "Un fichier par vague", true to "Un seul film (à créer)").forEach { (film, label) ->
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { asFilm = film }.padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = asFilm == film, onClick = { asFilm = film }, colors = RadioButtonDefaults.colors(selectedColor = SurfColors.Aqua))
                        Text(label, color = SurfColors.Foam, fontSize = 15.sp)
                    }
                }
                if (g != null) Text(
                    if (asFilm) "Le film sera créé à partir de ${s3Plural(g.videos.size, "vague")}, puis tu pourras le partager depuis l'écran du film."
                    else "${s3Plural(g.videos.size, "fichier")} · ${s3Size(g.videos.sumOf { it.sizeBytes })} · qualité d'origine",
                    color = SurfColors.Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp),
                )
            }
        },
        confirmButton = {
            TextButton(enabled = g != null && g.videos.isNotEmpty(), onClick = {
                val grp = g ?: return@TextButton
                onDismiss()
                if (asFilm) ctx.onLibrary(LibraryStart.Montage(grp.montageId, grp.filmTitle, grp.videos.map { it.key }))
                else shareFiles(context, grp.videos, ctx.videos, "SurfCam : ${grp.label.lowercase()} · $title")
            }) { Text(if (asFilm) "Créer le film" else "Partager") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Annuler") } },
    )
}

