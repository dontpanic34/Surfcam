package com.surfcam.app.presentation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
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
import com.surfcam.app.service.DoNotDisturb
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
    val dndAllowed by produceState(DoNotDisturb.isAllowed(context)) { while (true) { value = DoNotDisturb.isAllowed(context); delay(2_000) } }
    val exporter = remember { com.surfcam.app.data.library.Exporter(context) }
    var showInfo by remember { mutableStateOf(false) }
    var showExport by remember { mutableStateOf(false) }
    var showTidy by remember { mutableStateOf(false) }
    var showCardCopy by remember { mutableStateOf(false) }
    var showCloud by remember { mutableStateOf(false) }
    var showDiag by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf<String?>(null) }
    val pickCard = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree != null) {
            note = try {
                com.surfcam.app.data.storage.SafCard.remember(context, tree)
                onOptionsChange(options.copy(storage = com.surfcam.app.data.storage.SafCard.VOLUME))
                "Carte USB choisie : les vidéos y seront envoyées et effacées du téléphone une fois vérifiées."
            } catch (e: Exception) { "Accès à la carte refusé : ${e.message}" }
        }
    }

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

            item { S3Section("Pendant la session") }
            item {
                S3Group {
                    S3Switch(
                        "Essai : double caméra", "Le grand-angle repère les surfeurs, le ×5 filme. Si ça ne marche pas (refus du téléphone ou personne repéré en 2 min), retour tout seul au ×5 seul",
                        options.tryDual, enabled = !running,
                    ) { onOptionsChange(options.copy(tryDual = it)) }
                    S3Row(
                        "Détecteur : ${options.detector.title}",
                        options.detector.detail + if (running) "" else " · touche pour changer",
                        trailing = if (running) "" else "›", enabled = !running,
                    ) { onOptionsChange(options.copy(detector = options.detector.next())) }
                    S3Switch(
                        "Vrai ×5 (à l'essai)", "Tout le téléobjectif (champ ≈ 18°) au lieu de son centre recadré (≈ 9°, « ×10 »). Avec le détecteur « Précis seul »",
                        options.trueFive, enabled = !running,
                    ) { onOptionsChange(options.copy(trueFive = it)) }
                    S3Switch("Écran noir après 1 min", "Économise la batterie ; touche l'écran pour le rallumer", options.sleepScreen) { onOptionsChange(options.copy(sleepScreen = it)) }
                    S3Switch("Flash clignotant", "Pour voir de l'eau que ça filme", options.ledBlink) { onOptionsChange(options.copy(ledBlink = it)) }
                    S3Switch("Témoin large", "Filme tout le pic en même temps · ≈ 3,6 Go/h", options.wideWitness, enabled = !running) { onOptionsChange(options.copy(wideWitness = it)) }
                    S3Switch(
                        "Silence pendant la session", if (options.doNotDisturb && !dndAllowed) "À autoriser une fois dans Android (touche pour ouvrir)" else "Pas de notification ni de sonnerie",
                        options.doNotDisturb && dndAllowed,
                    ) { on ->
                        onOptionsChange(options.copy(doNotDisturb = on))
                        if (on && !DoNotDisturb.isAllowed(context)) {
                            context.startActivity(android.content.Intent(android.provider.Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                        }
                    }
                    var cadre5 by remember { mutableStateOf(context.getSharedPreferences("affichage", android.content.Context.MODE_PRIVATE).getBoolean("cadre5", false)) }
                    S3Switch("Cadre du ×5 sur l'aperçu (à l'essai)", "Vue large avec un carré : ce que filmera le téléobjectif", cadre5) {
                        cadre5 = it
                        context.getSharedPreferences("affichage", android.content.Context.MODE_PRIVATE).edit().putBoolean("cadre5", it).apply()
                    }
                    S3Switch("Image HDR 10 bits (à l'essai)", "Moins de bruit, plus de nuances", options.hdr, enabled = !running) {
                        if (it) context.getSharedPreferences("camera", android.content.Context.MODE_PRIVATE).edit().putBoolean("hdr_broken", false).apply()
                        onOptionsChange(options.copy(hdr = it))
                    }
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
                    S3Row(
                        "Choisir la carte USB (hub)",
                        "Ouvre le sélecteur : touche la carte, puis « Utiliser ce dossier ». Vidéos envoyées sur la carte puis effacées du téléphone après vérification.",
                    ) { pickCard.launch(null) }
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
                    S3Row("Copier une journée sur la carte USB", "Vérifiées puis effacées du téléphone ; elles se lisent ensuite depuis la carte") { showCardCopy = true }
                    S3Row("Vidéos dans le cloud", "Lire les vidéos sauvegardées dans Google Photos, même effacées du téléphone") { showCloud = true }
                    S3Row("Ranger des vidéos transférées", "Remet dans SurfCam les vidéos copiées depuis un autre téléphone") { showTidy = true }
                    S3Row("Envoyer le rapport (sans vidéos)", "Rapport, journal de capteurs : quelques Mo, à joindre dans la conversation") {
                        note = try { SessionShare.shareReportsOnly(context) } catch (e: Exception) { "Envoi impossible : ${e.message}" }
                    }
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
                    "SurfCam 3 · essai vrai ×5 + caméraman + pastilles (violette) · $version\n" +
                        "Stockage choisi : ${if (options.storage == StorageTarget.PHONE) "téléphone" else options.storage}",
                    color = SurfColors.Muted, fontSize = 13.sp, modifier = Modifier.padding(4.dp),
                )
            }
        }
    }

    if (showInfo) InfoDialog(state, options, onOptionsChange, engine, running, onOpenGimbal = { showInfo = false; onOpenGimbal() }) { showInfo = false }
    if (showExport) ExportDayDialog(exporter) { showExport = false }
    if (showTidy) TidyDialog { showTidy = false }
    if (showCardCopy) CardCopyDialog { showCardCopy = false }
    if (showCloud) CloudVideosScreen { showCloud = false }
    if (showDiag) StorageDiagDialog(
        volumeName = storages.firstOrNull { it.name == options.storage && it.removable }?.name ?: storages.firstOrNull { it.removable }?.name,
        onClose = { showDiag = false },
    )
}

@Composable
private fun S3Switch(title: String, detail: String, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    androidx.compose.foundation.layout.Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(enabled = enabled) { onChange(!checked) }.padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
    ) {
        androidx.compose.foundation.layout.Column(Modifier.weight(1f)) {
            Text(title, color = if (enabled) SurfColors.Foam else SurfColors.Muted, fontSize = 16.sp)
            Text(detail, color = SurfColors.Muted, fontSize = 13.sp)
        }
        androidx.compose.material3.Switch(
            checked = checked, onCheckedChange = onChange, enabled = enabled,
            colors = androidx.compose.material3.SwitchDefaults.colors(checkedTrackColor = SurfColors.Aqua, checkedThumbColor = SurfColors.OnAqua),
        )
    }
}
