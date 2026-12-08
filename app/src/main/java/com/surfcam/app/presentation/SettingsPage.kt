package com.surfcam.app.presentation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.surfcam.app.data.engine.RecordingEngine
import com.surfcam.app.data.engine.SessionOptions
import com.surfcam.app.data.library.LibraryVideo
import com.surfcam.app.data.storage.SdMover
import com.surfcam.app.data.storage.StorageChoice
import com.surfcam.app.data.storage.StorageTarget
import com.surfcam.app.presentation.theme.SurfColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** Réglages : tournage, stockage, export technique (pour l'analyse), outils et version. */
@Composable
fun SettingsPage(
    engine: RecordingEngine,
    options: SessionOptions,
    onOptionsChange: (SessionOptions) -> Unit,
    running: Boolean,
    videos: List<LibraryVideo>,
    onOpenGimbal: () -> Unit,
    onOpenRejects: () -> Unit,
    onOpenMine: () -> Unit,
    onOpenLibrary: () -> Unit,
    onCleanup: () -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val state by engine.state.collectAsStateWithLifecycle()
    var storages by remember { mutableStateOf<List<StorageChoice>>(emptyList()) }
    LaunchedEffect(Unit) {
        while (true) {
            storages = withContext(Dispatchers.IO) { try { engine.storage.available() } catch (_: Exception) { emptyList() } }
            delay(5_000)
        }
    }
    val pending by produceState(0) { while (true) { value = try { SdMover.pendingCount(context) } catch (_: Exception) { 0 }; delay(3_000) } }
    val exporter = remember { com.surfcam.app.data.library.Exporter(context) }
    var showInfo by remember { mutableStateOf(false) }
    var showExport by remember { mutableStateOf(false) }
    var showDiag by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf<String?>(null) }

    val version = remember { try { context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "?" } catch (_: Exception) { "?" } }
    val used = videos.filter { !it.pending }
    val byVolume = used.groupBy { it.volumeLabel }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        LazyColumn(
            Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item { S3Header("Réglages", onBack = onBack) }

            item { S3Section("Tournage") }
            item {
                S3Group {
                    S3Row("Réglages de tournage", "Zoom, sensibilité, enregistrement complet, avancé") { showInfo = true }
                    S3Row("Stabilisateur (gimbal)", "Connexion, test, réglages du DJI") { onOpenGimbal() }
                }
            }

            item { S3Section("Stockage") }
            item {
                S3Group {
                    storages.forEach { s ->
                        val mine = used.filter { it.volume == s.name }.sumOf { it.sizeBytes }
                        S3Row(
                            s.label + if (s.name == options.storage) " · choisi" else "",
                            "Libre : ${s.freeBytes?.let { s3Size(it) } ?: "inconnu"} · SurfCam : ${s3Size(mine)}",
                            trailing = "",
                            enabled = true,
                        ) {}
                    }
                    if (storages.isEmpty()) S3Row("Supports", byVolume.entries.joinToString { "${it.key} : ${s3Size(it.value.sumOf { v -> v.sizeBytes })}" }.ifEmpty { "—" }, trailing = "") {}
                    S3Row("Faire de la place", "Doublons, enregistrements complets déjà triés…", enabled = !running) { onCleanup() }
                    S3Row(
                        "Diagnostic de la carte SD", "Vérifie que la carte accepte l'écriture",
                    ) { showDiag = true }
                    if (pending > 0) S3Row("Transferts vers la carte en attente", s3Plural(pending, "fichier"), trailing = "") {}
                }
            }

            item { S3Section("Export technique (pour l'analyse)") }
            item {
                S3Group {
                    S3Row("Exporter une journée vers Drive", "Vidéos, rapports, journaux du jour choisi") { showExport = true }
                    S3Row("Tout partager de la dernière session", "Vagues, refusées, session, rapports, journal") {
                        note = try { SessionShare.shareEverything(context) } catch (e: Exception) { "Partage impossible : ${e.message}" }
                    }
                }
            }
            note?.let { item { Text(it, color = SurfColors.Warn, fontSize = 14.sp, modifier = Modifier.padding(4.dp)) } }

            item { S3Section("Outils") }
            item {
                S3Group {
                    S3Row("Trier mes vagues (qui surfe ?)", "L'écran de tri de la version 2") { onOpenMine() }
                    S3Row("Vagues rejetées", "Ce que le détecteur a écarté") { onOpenRejects() }
                    S3Row("Bibliothèque détaillée", "L'ancienne vue « Mes vidéos », complète") { onOpenLibrary() }
                }
            }

            item { S3Section("Version") }
            item {
                Text(
                    "SurfCam 3 · $version\n" +
                        "Stockage choisi : ${if (options.storage == StorageTarget.PHONE) "téléphone" else options.storage}",
                    color = SurfColors.Muted, fontSize = 13.sp, modifier = Modifier.padding(4.dp),
                )
            }
        }
    }

    if (showInfo) InfoDialog(state, options, onOptionsChange, engine, running, onOpenGimbal = { showInfo = false; onOpenGimbal() }) { showInfo = false }
    if (showExport) ExportDayDialog(exporter) { showExport = false }
    if (showDiag) StorageDiagDialog(
        volumeName = storages.firstOrNull { it.name == options.storage && it.removable }?.name ?: storages.firstOrNull { it.removable }?.name,
        onClose = { showDiag = false },
    )
}
