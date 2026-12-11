package com.surfcam.app.presentation

import android.Manifest
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.Surface
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import com.surfcam.app.SurfCamApp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.surfcam.app.data.engine.Phase
import com.surfcam.app.data.engine.OptionsStore
import com.surfcam.app.data.engine.SessionOptions
import com.surfcam.app.data.library.VideoLibrary
import com.surfcam.app.service.RecordingService

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val engine = (application as SurfCamApp).engine
        // Si une session s'est mal terminée, on ne laisse pas le téléphone en silence total.
        if (engine.state.value.phase != Phase.RUNNING && engine.state.value.phase != Phase.STARTING) {
            com.surfcam.app.service.DoNotDisturb.restore(this)
        }

        setContent {
            val app = application as SurfCamApp
            var crash by remember { mutableStateOf(app.readLastCrash()) }
            val optionsStore = remember { OptionsStore(applicationContext) }
            var options by remember { mutableStateOf(optionsStore.load()) }
            var showLibrary by rememberSaveable { mutableStateOf(false) }
            // L'accueil (portrait) est l'écran de départ ; on va directement à la caméra si une session tourne déjà.
            var showCamera by rememberSaveable { mutableStateOf(engine.state.value.phase == Phase.RUNNING || engine.state.value.phase == Phase.STARTING) }
            var showGimbal by rememberSaveable { mutableStateOf(false) }
            var showRejects by rememberSaveable { mutableStateOf(false) }
            var showMine by rememberSaveable { mutableStateOf(false) }
            var adjustClip by rememberSaveable { mutableStateOf<String?>(null) }
            var adjustFrom by rememberSaveable { mutableStateOf("mine") }
            val library = remember { VideoLibrary(applicationContext) }
            // SurfCam 3 : état des onglets (gardé pendant qu'un écran plein, comme la caméra ou le tri, est ouvert).
            val shell = remember { ShellState() }
            // Sous-écran de la bibliothèque ouvert directement depuis les nouvelles pages (revue, film, lecteur, ménage).
            var libraryStart by remember { mutableStateOf<LibraryStart?>(null) }
            BackHandler(enabled = showLibrary) { showLibrary = false }
            BackHandler(enabled = libraryStart != null) { libraryStart = null }
            val enginePhase by engine.state.collectAsStateWithLifecycle()
            // Arrêt automatique faute de place (ou de batterie) : on laisse 3 s pour refermer les fichiers et afficher la raison,
            // puis l'appli se ferme (l'écran restait allumé sinon). Une demande vieille de plus de 5 min est ignorée.
            LaunchedEffect(enginePhase.quitAtMs, enginePhase.phase) {
                val at = enginePhase.quitAtMs
                if (at > 0 && enginePhase.phase != Phase.RUNNING && enginePhase.phase != Phase.STARTING) {
                    kotlinx.coroutines.delay(3_000)
                    engine.quitHandled()
                    if (System.currentTimeMillis() - at < 5 * 60_000L) finishAndRemoveTask()
                }
            }
            BackHandler(enabled = !showLibrary && showCamera && enginePhase.phase != Phase.RUNNING && enginePhase.phase != Phase.STARTING) { showCamera = false }
            var hasCamera by remember {
                mutableStateOf(ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
            }
            val askCamera = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { hasCamera = it }
            LaunchedEffect(Unit) {
                if (!hasCamera) askCamera.launch(Manifest.permission.CAMERA)
            }
            val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
                if (granted[Manifest.permission.CAMERA] == true) {
                    hasCamera = true
                    startSession(options)
                }
            }
            // Hors caméra : l'orientation suit le réglage du téléphone (rotation auto, ou bouton de rotation proposé par Android quand
            // elle est verrouillée), comme toutes les applis. L'écran caméra reste en paysage (trépied).
            LaunchedEffect(showLibrary, showGimbal, showCamera, showRejects, showMine, libraryStart) {
                requestedOrientation = if (libraryStart != null || showLibrary || showGimbal || showRejects || showMine || !showCamera) ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            }
            if (showGimbal) {
                GimbalScreen(onBack = { showGimbal = false })
                return@setContent
            }
            if (showMine) {
                MyWavesScreen(library = library, learning = engine.learning, onBack = { showMine = false }, onAdjust = { name ->
                    adjustClip = name
                    adjustFrom = "mine"
                    showMine = false
                    showLibrary = true
                })
                return@setContent
            }
            if (showRejects) {
                RejectsScreen(library = library, learning = engine.learning, onBack = { showRejects = false }, onAdjust = { name ->
                    adjustClip = name
                    adjustFrom = "rejects"
                    showRejects = false
                    showLibrary = true
                })
                return@setContent
            }
            libraryStart?.let { start ->
                val phase by engine.state.collectAsStateWithLifecycle()
                LibraryScreen(
                    library = library,
                    learning = engine.learning,
                    sessionRunning = phase.phase == Phase.RUNNING || phase.phase == Phase.STARTING,
                    onBack = { libraryStart = null },
                    start = start,
                )
                return@setContent
            }
            if (showLibrary) {
                val phase by engine.state.collectAsStateWithLifecycle()
                LibraryScreen(
                    library = library,
                    learning = engine.learning,
                    sessionRunning = phase.phase == Phase.RUNNING || phase.phase == Phase.STARTING,
                    onBack = { showLibrary = false; adjustClip = null },
                    adjustClip = adjustClip,
                    onAdjustClosed = {
                        // Retour à « Trier les vagues » après avoir ajusté une vague ouverte depuis là.
                        adjustClip = null
                        showLibrary = false
                        if (adjustFrom == "rejects") showRejects = true else showMine = true
                    },
                )
                return@setContent
            }
            if (!showCamera) {
                AppShell(
                    shell = shell,
                    engine = engine,
                    options = options,
                    onOptionsChange = {
                        options = it
                        optionsStore.save(it)
                        engine.setMarkerColor(it.markerColor)
                    },
                    crashReport = crash,
                    onDismissCrash = {
                        app.clearLastCrash()
                        crash = null
                    },
                    onOpenCamera = { showCamera = true },
                    onOpenGimbal = { showGimbal = true },
                    onOpenRejects = { showRejects = true },
                    onOpenMine = { showMine = true },
                    onOpenLibrary = { showLibrary = true },
                    onLibrary = { libraryStart = it },
                )
                return@setContent
            }
            RecordingScreen(
                engine = engine,
                onOpenHome = { showCamera = false },
                onOpenLibrary = { showLibrary = true },
                onOpenGimbal = { showGimbal = true },
                options = options,
                hasCamera = hasCamera,
                crashReport = crash,
                onDismissCrash = {
                    app.clearLastCrash()
                    crash = null
                },
                onOptionsChange = {
                    options = it
                    optionsStore.save(it)
                    engine.setMarkerColor(it.markerColor)
                },
                onStartSession = {
                    val wanted = buildList {
                        add(Manifest.permission.CAMERA)
                        if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
                    }
                    permissions.launch(wanted.toTypedArray())
                },
                onStopSession = {
                    startService(Intent(this, RecordingService::class.java).setAction(RecordingService.ACTION_STOP))
                },
            )
        }
    }

    private fun startSession(options: SessionOptions) {
        val rotation = when (display.rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        val intent = Intent(this, RecordingService::class.java)
            .putExtra(RecordingService.EXTRA_ROTATION_DEGREES, rotation)
            .putExtra(RecordingService.EXTRA_FULL_SESSION, options.fullSession)
            .putExtra(RecordingService.EXTRA_STORAGE, options.storage)
            .putExtra(RecordingService.EXTRA_DND, options.doNotDisturb)
            .putExtra(RecordingService.EXTRA_LOCK_EXPOSURE, options.lockExposure)
            .putExtra(RecordingService.EXTRA_HDR, options.hdr)
            .putExtra(RecordingService.EXTRA_WIDE_WITNESS, options.wideWitness)
            .putExtra(RecordingService.EXTRA_P720, options.p720)
            .putExtra(RecordingService.EXTRA_UHD, options.uhd)
            .putExtra(RecordingService.EXTRA_FOLLOW_GIMBAL, options.followGimbal)
            .putExtra(RecordingService.EXTRA_LED, options.ledBlink)
            .putExtra(RecordingService.EXTRA_SUBJECT, options.subject.name)
            .putExtra(RecordingService.EXTRA_MARKER, options.markerColor?.name)
        ContextCompat.startForegroundService(this, intent)
    }
}
