package com.surfcam.app.data.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.MediaFormat
import android.os.SystemClock
import android.os.BatteryManager
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.Surface
import com.surfcam.app.R
import com.surfcam.app.service.RecordingService
import com.surfcam.app.data.analysis.AnalysisPipeline
import com.surfcam.app.data.analysis.AnalysisSnapshot
import com.surfcam.app.data.camera.Camera2Source
import com.surfcam.app.data.camera.CameraProbe
import com.surfcam.app.data.camera.Lens
import com.surfcam.app.data.encoder.HevcEncoder
import com.surfcam.app.data.learning.LearningRepository
import com.surfcam.app.data.storage.SavedClip
import com.surfcam.app.data.storage.StorageTarget
import com.surfcam.app.domain.buffer.EncodedRingBuffer
import com.surfcam.app.data.gimbal.GimbalFollower
import com.surfcam.app.data.gimbal.GimbalLog
import com.surfcam.app.domain.gimbal.FollowBox
import com.surfcam.app.domain.gimbal.FollowController
import com.surfcam.app.domain.clip.ClipAction
import com.surfcam.app.domain.model.CaptureConfig
import com.surfcam.app.domain.model.EncodedSample
import com.surfcam.app.domain.tracking.RideStats
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.Executor

enum class Phase { IDLE, PREVIEW, STARTING, RUNNING, ERROR }

data class EngineState(
    val phase: Phase = Phase.IDLE,
    val config: CaptureConfig? = null,
    val zoom: Float = 1f,
    val minZoom: Float = 1f,
    val maxZoom: Float = 1f,
    val locked: Boolean = false,
    val lens: Lens = Lens.MAIN,
    val lensInfo: String? = null,
    /** Indicateur d'objectif à l'écran (« VRAI ×5 · 18° », « ×10 RECADRÉ · 9° »…) et s'il est bon (vert), mauvais (orange) ou neutre. */
    val lensBadge: String? = null,
    val lensBadgeOk: Boolean? = null,
    /** Faux quand l'image est recadrée numériquement (zoom au-delà de l'objectif actif). */
    val opticalZoom: Boolean = true,
    /** Faux si la stabilisation optique n'est pas appliquée. */
    val stabilized: Boolean = true,
    /** Pose, sensibilité et mise au point réellement appliquées (diagnostic). */
    val captureInfo: String? = null,
    /** État du HDR 10 bits, en clair. */
    val hdrText: String? = null,
    /** Le témoin large (objectif principal) est filmé en même temps que le téléobjectif. */
    val witnessActive: Boolean = false,
    /** Focale en pixels de l'image d'analyse à zoom ×1 : permet d'estimer la distance d'un surfeur. */
    val focalPx1x: Float = 0f,
    /** Zoom de surveillance de la session (zoom dynamique), ou null sur le téléobjectif fixe. */
    val watchZoom: Float? = null,
    /** Double caméra : zoom du plan large qui détecte (le téléobjectif ×5 filme), ou null. */
    val dualWatch: Float? = null,
    val focusMode: Camera2Source.FocusMode = Camera2Source.FocusMode.AUTO,
    /** État du suivi par gimbal (null si non utilisé pour cette session). */
    val gimbalStatus: String? = null,
    val followEnabled: Boolean = false,
    /** Identifiant du surfeur que le suivi a choisi (cadre jaune à l'écran), -1 si aucun. */
    val followTargetId: Int = -1,
    /** Dernière décision du suivi, en clair (aide au réglage). */
    val followNote: String = "",
    val maxFpsAtSize: Int = 0,
    val keyFrameIntervalSec: Float = 0f,
    /** Cadence réellement obtenue de la caméra (images par seconde), mesurée sur la vidéo encodée. */
    val actualFps: Float = 0f,
    val bufferedSec: Float = 0f,
    val bufferedMb: Int = 0,
    val clipActive: Boolean = false,
    /** Dernière image analysée (cadres de suivi) ; null tant que la détection n'a rien produit. */
    val analysis: AnalysisSnapshot? = null,
    /** Message sur la détection automatique (modèle en chargement, indisponible…). */
    val analysisStatus: String? = null,
    /** Images que la caméra a envoyées à l'analyse (0 = le flux d'analyse ne reçoit rien). */
    val analysisReceived: Int = 0,
    val fullSession: Boolean = false,
    /** Numéro du fichier de la session complète en cours d'écriture (0 = aucun). */
    val sessionPart: Int = 0,
    /** Raison de l'arrêt automatique de la dernière session (espace, chaleur, batterie) ; null sinon. */
    val endedReason: String? = null,
    /**
     * Heure (ms) d'un arrêt automatique pour lequel l'appli doit se fermer toute seule (plus de place, batterie vide) :
     * sinon l'écran reste allumé et vide la batterie pour rien. 0 = pas de fermeture demandée.
     */
    val quitAtMs: Long = 0L,
    /** Bilan de la dernière session : ce qui a été enregistré (affiché une fois la session arrêtée). */
    val lastSummary: String? = null,
    val lastClip: String? = null,
    val thermalStatus: Int = PowerManager.THERMAL_STATUS_NONE,
    /** Niveau d'allègement appliqué à cause de la chaleur : 0 aucun, 1 léger, 2 fort. */
    val thermalLevel: Int = 0,
    /** Début de la session (ms) et nombre de vagues déjà enregistrées, pour l'affichage en cours de session. */
    val startedAtMs: Long = 0L,
    val waves: Int = 0,
    val message: String? = null,
)

/**
 * Orchestre la capture : caméra 4K -> encodeur H.265 -> tampon circulaire de 8 s -> clips MP4.
 * Possédé par l'application (et non par l'écran), pour continuer à tourner quand l'écran est verrouillé.
 */
class RecordingEngine(private val context: Context) {

    init {
        com.surfcam.app.data.storage.StorageDiag.init(context)
        com.surfcam.app.data.storage.SdMover.resume(context)
    }

    private val _state = MutableStateFlow(EngineState())
    val state: StateFlow<EngineState> = _state.asStateFlow()

    /** Mémoire de l'apprentissage : jugements de l'utilisateur sur les clips automatiques, et réglages qui en découlent. */
    private var follower: GimbalFollower? = null

    @Volatile
    private var clipStartPtsUs = -1L

    val learning = LearningRepository(context)
    private val myWaves = com.surfcam.app.data.library.MyWaves(context)

    /** Où les vidéos sont écrites ; l'écran y lit aussi la liste des supports branchés. */
    val storage = StorageTarget(context).also { target ->
        target.onFallback = { message ->
            _state.update { it.copy(message = message) }
            alert("SurfCam : stockage externe indisponible", message)
        }
    }

    private val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val mainExecutor = Executor { it.run() }

    private var camera: Camera2Source? = null
    private var encoder: HevcEncoder? = null
    private var witnessEncoder: HevcEncoder? = null
    private var witnessRecorder: SessionRecorder? = null
    private var ring: EncodedRingBuffer? = null
    private var recorder: ClipRecorder? = null
    private var analysis: AnalysisPipeline? = null
    private var lastRotation = 90
    private var onlyMarkedFollow = false
    private var lastOptions: SessionOptions? = null
    private var session: SessionRecorder? = null
    private var previewSurface: Surface? = null
    private var sampleCount = 0L
    // Zoom choisi à l'aperçu, retenu d'une fois sur l'autre. C'est aussi le zoom de surveillance : sous ×5, la session surveille
    // à ce zoom et passe au téléobjectif ×5 dès qu'un surfeur part (zoom dynamique) ; à ×5, elle reste sur le téléobjectif.
    private val zoomPrefs = context.getSharedPreferences("zoom", Context.MODE_PRIVATE)
    private var desiredZoom = zoomPrefs.getFloat("surveillance", 5f)
    /** Zoom de surveillance de la session en cours en zoom dynamique (une seule caméra), sinon null. */
    @Volatile private var watchZoom: Float? = null
    /**
     * Double caméra : zoom du plan large (objectif principal, recadré à ce zoom) qui détecte pendant que le téléobjectif ×5 filme.
     * Null hors double caméra.
     */
    @Volatile private var dualWatch: Float? = null
    @Volatile private var wideFocalPx1x = 0f
    @Volatile private var dualFilmHfov = 0.0
    @Volatile private var dualWideHfov = 0.0
    @Volatile private var lastZoomChangeMs = 0L
    private var clipsSaved = 0
    private val sessionIndex by lazy { com.surfcam.app.data.library.SessionIndexStore(context) }

    /** Note la position exacte du clip qui vient de se terminer dans le film complet de la session (pour la revue). */
    private fun indexClip(name: String, kind: com.surfcam.app.domain.library.IndexEntry.Kind) {
        val (part, originUs) = session?.firstPart ?: return
        val r = recorder ?: return
        if (r.lastStartPtsUs < 0 || r.lastEndPtsUs < r.lastStartPtsUs) return
        sessionIndex.append(part, com.surfcam.app.domain.library.IndexEntry(name.removeSuffix(".mp4"), (r.lastStartPtsUs - originUs) / 1000, (r.lastEndPtsUs - originUs) / 1000, kind))
    }
    private var waveCounter = 0
    private var currentClipAuto = false
    private val rideStats = mutableListOf<RideStats>()
    @Volatile
    private var pendingRejectStats: RideStats? = null
    private val safetyHandler = Handler(Looper.getMainLooper())
    private val ledHandler = Handler(Looper.getMainLooper())
    private var ledEnabled = false

    /**
     * Voyant d'enregistrement : la LED du flash donne un éclair de 0,15 s toutes les 6 s en attente, et un double éclair
     * toutes les 3 s pendant qu'une vague est enregistrée. Elle s'éteint quand le téléphone chauffe fort ou que la
     * batterie est basse.
     */
    private var ledCount = 0
    private val ledTick = object : Runnable {
        override fun run() {
            if (!ledEnabled) return
            val s = _state.value
            val battery = batteryPercent()
            val ok = s.phase == Phase.RUNNING && s.thermalLevel < 2 && (battery == null || battery.first > 15 || battery.second)
            ledCount++
            // En attente : un éclair court toutes les 6 s. Pendant une vague : un double éclair toutes les 3 s.
            if (ok && s.clipActive) {
                pulseLed()
                ledHandler.postDelayed({ pulseLed() }, 350)
            } else if (ok && ledCount % 2 == 0) {
                pulseLed()
            }
            ledHandler.postDelayed(this, 3_000)
        }
    }

    private fun pulseLed() {
        camera?.setTorch(true)
        ledHandler.postDelayed({ camera?.setTorch(false) }, 150)
    }
    private var safetyRunning = false
    private var severeSinceMs = 0L
    private var lowSpaceWarned = false
    private var lastKeyFramePtsUs = -1L
    private var lastStatsPtsUs = -1L

    private val thermalListener = PowerManager.OnThermalStatusChangedListener { status ->
        _state.update { it.copy(thermalStatus = status) }
        safetyHandler.post { checkThermal(status) }
    }

    private val safetyTick = object : Runnable {
        override fun run() {
            checkSafety()
            if (safetyRunning) safetyHandler.postDelayed(this, SAFETY_PERIOD_MS)
        }
    }

    /** [displayRotationDegrees] : rotation de l'écran (0, 90, 180, 270) au moment du démarrage. */
    @Synchronized
    fun start(displayRotationDegrees: Int, options: SessionOptions) {
        if (_state.value.phase == Phase.STARTING || _state.value.phase == Phase.RUNNING) return
        lastRotation = displayRotationDegrees
        lastOptions = options
        SessionLog.start(
            context,
            "Options : ${options.qualityLabel} ${options.targetFps} i/s demandés téléobjectif ×5 optique · HDR 10 bits demandé=${options.hdr} · session complète=${options.fullSession} " +
                "qui=${options.subject}/${options.markerColor ?: "-"} stockage=${options.storage} " +
                "expo verrouillée=${options.lockExposure} LED=${options.ledBlink} · détecteur=${options.detector.title} · vrai ×5=${options.trueFive}",
        )
        learning.currentConfig().let { SessionLog.ev("réglages", "détection de vague : vitesse de départ ${it.startSpeed} longueurs de corps/s, arrêt sous ${it.stopSpeed}, part horizontale ≥ ${it.minHorizontalShare}, rapport h/l ≥ ${it.minStandingAspect}, durée minimale ${it.minRideUs / 1_000_000f} s, confiance ≥ ${it.minTriggerConfidence}") }
        Trail.mark("DEMARRAGE ${options.qualityLabel} ${options.targetFps} i/s téléobjectif")
        clipsSaved = 0
        waveCounter = 0
        activeIntervalMs = CaptureConfig.ANALYSIS_INTERVAL_MS
        // Le support choisi doit être branché ; sinon on enregistre sur le téléphone, en le disant.
        val storageMessage = if (options.storage == StorageTarget.PHONE || storage.available().any { it.name == options.storage }) {
            storage.select(options.storage)
            SessionLog.ev("stockage", "support choisi : ${options.storage} (${storage.labelOf(options.storage)}) · supports montés : ${storage.available().joinToString { it.name + " = " + it.label }}")
            null
        } else {
            // La carte n'est pas prête : on filme quand même, les fichiers attendent sur le téléphone puis partent sur la carte (SdMover).
            storage.select(options.storage)
            SessionLog.ev("stockage", "SUPPORT CHOISI PAS PRÊT (${options.storage}) : les fichiers seront écrits sur le téléphone puis envoyés sur la carte dès qu'elle sera là · supports montés : ${storage.available().joinToString { it.name + " = " + it.label }}")
            "La carte n'est pas prête : les vidéos sont gardées sur le téléphone puis envoyées sur la carte dès qu'elle revient"
        }
        _state.value = EngineState(
            phase = Phase.STARTING,
            lens = Lens.TELE,
            zoom = desiredZoom,
            fullSession = options.fullSession,
            message = storageMessage,
        )
        if (freeBytes() < MIN_START_FREE_BYTES) {
            fail("Espace libre insuffisant pour démarrer : il faut au moins 1,5 Go")
            return
        }
        var source: Camera2Source? = null
        try {
            // Libère l'aperçu (ou les restes d'une session en erreur) avant de rouvrir la caméra pour filmer.
            releaseCamera()
            teardownPipeline()
            _state.update { it.copy(thermalStatus = power.currentThermalStatus) }
            unregisterThermalListener()
            power.addThermalStatusListener(mainExecutor, thermalListener)

            // Filmer avant tout : si la qualité choisie ne démarre pas (60 i/s refusé, caméra encore occupée ou service caméra
            // en redémarrage), on réessaie en 30 i/s, puis en 1080p 30 i/s. On ne renonce qu'après ces trois essais.
            val attempts = listOf(options.targetFps to options, 30 to options, 30 to options.copy(p720 = false, uhd = false))
            var lastError: Throwable? = null
            var started = false
            for ((i, attempt) in attempts.withIndex()) {
                if (i > 0 && attempt == attempts[i - 1]) continue
                waitForBackCamera(5_000)
                val s = Camera2Source(context)
                source = s
                val ok = try { tryStart(s, attempt.first, displayRotationDegrees, attempt.second) } catch (e: Throwable) { lastError = e; false }
                if (ok) {
                    if (i > 0) SessionLog.ev("ERREUR", "qualité demandée impossible (${lastError?.message ?: "encodeur"}) : repli sur ${attempt.second.qualityLabel} ${attempt.first} i/s")
                    started = true
                    break
                }
                SessionLog.ev("ERREUR", "démarrage ${attempt.second.qualityLabel} ${attempt.first} i/s raté : ${lastError?.message ?: "encodeur"}")
                try { s.release() } catch (_: Throwable) {}
                try { teardownPipeline() } catch (_: Throwable) {}
                source = null
            }
            if (!started) throw lastError ?: IllegalStateException("L'encodeur vidéo H.265 n'a pas démarré")
            camera = source
            beginBatteryLog()
            // Mesure batterie : jamais bloquante. Si elle échoue, on filme quand même, sans rapport batterie.
            energy = try { EnergyMeter(context, { _state.value.clipActive }, { activeIntervalMs }, { analysis?.currentModel ?: "" }).also { it.start() } } catch (e: Throwable) {
                SessionLog.ev("ERREUR", "mesure batterie désactivée : ${e.message}"); null
            }
            if (options.storage != StorageTarget.PHONE) com.surfcam.app.data.storage.StorageDiag.monitor(context, options.storage, 90)
            startSafetyChecks()
        } catch (e: Throwable) {
            source?.release()
            try {
                teardownPipeline()
            } catch (_: Throwable) {
            }
            fail("${e.javaClass.simpleName} : ${e.message ?: "démarrage impossible"}")
        }
    }

    @Synchronized
    /** Attend que le service caméra liste une caméra arrière (il peut redémarrer après un échec) ; au plus [timeoutMs]. */
    private fun waitForBackCamera(timeoutMs: Long) {
        val manager = context.getSystemService(android.hardware.camera2.CameraManager::class.java) ?: return
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            val ok = try {
                manager.cameraIdList.any { manager.getCameraCharacteristics(it).get(android.hardware.camera2.CameraCharacteristics.LENS_FACING) == android.hardware.camera2.CameraCharacteristics.LENS_FACING_BACK }
            } catch (_: Throwable) { false }
            if (ok) return
            try { Thread.sleep(250) } catch (_: InterruptedException) { return }
        }
    }

    fun stop() {
        if (_state.value.phase == Phase.IDLE || _state.value.phase == Phase.PREVIEW) return
        stopSafetyChecks()
        val detectionSummary = try { analysis?.narrator?.summary() } catch (_: Throwable) { null }
        val modelSummary = try { analysis?.modelSummary() } catch (_: Throwable) { null }
        val cameraman = try { analysis?.brain?.director?.cameramanReport() } catch (_: Throwable) { null }
        unregisterThermalListener()
        releaseCamera()
        teardownPipeline()
        follower?.stop()
        follower = null
        val batteryLine = endBatteryLog()
        energy?.let { m -> try { SessionLog.ev("batterie", "\n" + m.stopAndReport()) } catch (e: Throwable) { SessionLog.ev("ERREUR", "rapport batterie impossible : ${e.message}") } }
        energy = null
        detectionSummary?.let { SessionLog.ev("détection", it) }
        modelSummary?.let { SessionLog.ev("détecteur", "bilan : $it") }
        cameraman?.let { SessionLog.ev("caméraman", "NOTE DU CAMÉRAMAN : $it") }
        val summary = buildSummary() + (cameraman?.let { "\nCaméraman : $it" } ?: "") + (batteryLine?.let { "\n$it" } ?: "")
        Trail.mark("FIN")
        SessionLog.ev("bilan", summary.replace("\n", " | "))
        SessionLog.end(context)
        _peakZone.value = null
        _state.update { it.copy(phase = Phase.IDLE, lastSummary = summary, locked = false, clipActive = false, bufferedSec = 0f, bufferedMb = 0, analysis = null, analysisStatus = null, analysisReceived = 0, sessionPart = 0, message = null) }
    }

    /** Aperçu avant de lancer : objectif principal, de ×1 à ×2, pour viser à l'œil et tracer la zone du pic. Rien n'est enregistré. */
    @Synchronized
    fun startPreview() {
        val lens = Lens.MAIN
        val current = _state.value
        if (current.phase == Phase.STARTING || current.phase == Phase.RUNNING || current.phase == Phase.ERROR) return
        if (current.phase == Phase.PREVIEW && current.lens == lens) return
        releaseCamera()

        val source = Camera2Source(context)
        // Vrai ×5 : décidé avant la sonde, qui choisit l'objectif vers lequel l'aperçu bascule à ×5.
        source.trueFive = OptionsStore(context).load().trueFive
        try {
            val probe = source.probe(30, lens)
            camera = source
            // Le modèle tourne aussi pendant l'aperçu : il sert à estimer la distance du surfeur et le zoom conseillé.
            analysis?.release()
            // Mêmes modèles que la session : le tout premier aperçu chronomètre chacun (une seule fois, à faire à la maison).
            val previewOptions = OptionsStore(context).load()
            val previewPipeline = AnalysisPipeline(context, object : AnalysisPipeline.Listener {
                override fun onClipAction(action: ClipAction) = Unit
                override fun onSnapshot(snapshot: AnalysisSnapshot) {
                    _state.update { if (it.phase == Phase.PREVIEW) it.copy(analysis = snapshot) else it }
                }
                override fun onStatus(message: String?) = Unit
                override fun onReceived(count: Int) = Unit
                override fun newestEncodedPtsUs(): Long? = null
                override fun onRide(stats: RideStats) = Unit
            }, detectorMode = previewOptions.detector)
            previewPipeline.markerColor = previewOptions.markerColor
            analysis = previewPipeline
            val previewMax = minOf(probe.maxZoom, PREVIEW_MAX_ZOOM)
            val zoom = desiredZoom.coerceIn(probe.minZoom, previewMax)
            _state.value = EngineState(
                phase = Phase.PREVIEW,
                lens = lens,
                zoom = zoom,
                minZoom = probe.minZoom,
                maxZoom = previewMax,
                focalPx1x = probe.focalPx1x,
                endedReason = current.endedReason,
                lastSummary = current.lastSummary,
            )
            source.open(probe, null, previewSurface, previewPipeline.surface, zoom, object : Camera2Source.Listener {
                override fun onLockChanged(locked: Boolean) = Unit

                override fun onZoomKind(optical: Boolean) {
                    _state.update { it.copy(opticalZoom = optical) }
                }

                override fun onStabilization(active: Boolean) {
                SessionLog.ev("camera", "stabilisation ${if (active) "active" else "INACTIVE"}")
                    _state.update { it.copy(stabilized = active) }
                }

                override fun onCaptureInfo(text: String) {
                    _state.update { it.copy(captureInfo = text) }
                }

                override fun onLensInfo(text: String) {
                    _state.update { it.copy(lensInfo = text) }
                }
                override fun onLensBadge(text: String, ok: Boolean?) {
                    _state.update { it.copy(lensBadge = text, lensBadgeOk = ok) }
                }

                override fun onError(message: String) {
                    _state.update { it.copy(phase = Phase.IDLE, message = message) }
                }
            })
        } catch (e: Exception) {
            source.release()
            camera = null
            _state.value = EngineState(phase = Phase.IDLE, lens = lens, message = e.message ?: "Aperçu impossible", endedReason = current.endedReason, lastSummary = current.lastSummary)
        }
    }

    @Synchronized
    fun stopPreview() {
        if (_state.value.phase != Phase.PREVIEW) return
        releaseCamera()
        _state.value = EngineState(
            phase = Phase.IDLE,
            lens = _state.value.lens,
            endedReason = _state.value.endedReason,
            lastSummary = _state.value.lastSummary,
        )
    }

    @Synchronized
    fun setPreviewSurface(surface: Surface?) {
        previewSurface = surface
        camera?.setPreviewSurface(surface)
    }

    @Synchronized
    fun setZoom(ratio: Float) {
        val s = _state.value
        val clamped = ratio.coerceIn(s.minZoom, if (s.phase == Phase.PREVIEW) minOf(s.maxZoom, PREVIEW_MAX_ZOOM) else s.maxZoom)
        if (s.phase == Phase.RUNNING || s.phase == Phase.STARTING) {
            // Pendant une session, seul le zoom dynamique change le zoom (le zoom de surveillance se règle à l'aperçu).
            return
        }
        desiredZoom = clamped
        zoomPrefs.edit().putFloat("surveillance", clamped).apply()
        _state.update { it.copy(zoom = clamped) }
        camera?.setZoom(clamped)
    }

    /** Change le zoom pendant la session (zoom dynamique), sans verrou du moteur : appelé depuis le fil d'analyse. */
    private fun sessionZoom(ratio: Float) {
        val s = _state.value
        val z = ratio.coerceIn(s.minZoom, s.maxZoom)
        if (kotlin.math.abs(z - s.zoom) < 0.05f) return
        lastZoomChangeMs = android.os.SystemClock.elapsedRealtime()
        _state.update { it.copy(zoom = z) }
        camera?.setZoom(z)
        SessionLog.ev("zoom", "zoom dynamique : ×%.1f → ×%.1f".format(s.zoom, z))
        journalWriter?.let { w -> synchronized(w) { com.surfcam.core.journal.FrameJournal.writeEvent(w, android.os.SystemClock.elapsedRealtimeNanos() / 1_000, "zoom", "×%.1f → ×%.1f".format(s.zoom, z)) } }
    }

    /** Mise au point sur un point touché de l'image (0 à 1), conservée jusqu'à ce qu'on repasse en automatique. */
    @Synchronized
    fun focusAt(nx: Float, ny: Float, rotationDegrees: Int) {
        camera?.focusAt(nx, ny, rotationDegrees)
        _state.update { it.copy(focusMode = Camera2Source.FocusMode.POINT) }
    }

    @Synchronized
    fun setFocusMode(mode: Camera2Source.FocusMode) {
        camera?.setFocusMode(mode)
        _state.update { it.copy(focusMode = mode) }
    }

    /** Efface le message de fin de session ou d'arrêt automatique une fois lu. */
    fun dismissNotice() {
        _state.update { it.copy(endedReason = null, lastSummary = null, message = null, quitAtMs = 0L) }
    }

    /** Change la couleur du manchon recherché, même pendant l'aperçu ou une session. */
    fun setMarkerColor(color: com.surfcam.app.domain.detection.MarkerColor?) {
        analysis?.markerColor = color
    }

    /** Met le suivi par gimbal en pause ou le reprend pendant la session. */
    fun setFollowEnabled(enabled: Boolean) {
        follower?.enabled = enabled
        _state.update { it.copy(followEnabled = enabled && follower != null) }
    }

    @Synchronized
    fun relock() {
        camera?.relock()
    }

    /** Démarre un clip : les [CaptureConfig.PRE_ROLL_SEC] dernières secondes sont reprises du tampon. */
    @Synchronized
    fun startClip() {
        val started = recorder?.start(CaptureConfig.PRE_ROLL_SEC, waveCounter + 1) == true
        if (started) waveCounter++
        if (started) {
            clipStartPtsUs = recorder?.lastStartPtsUs ?: -1L
            currentClipAuto = false
            _state.update { it.copy(clipActive = true, message = null) }
        } else {
            _state.update { it.copy(message = "Clip impossible pour l'instant") }
        }
    }

    /**
     * Zone du pic tracée dans l'aperçu : bords gauche et droit, en degrés par rapport à l'axe de la caméra au moment du tracé
     * (négatif = à gauche). Elle vaut pour la session lancée ensuite sans bouger le trépied, puis est oubliée.
     */
    private val _peakZone = MutableStateFlow<Pair<Double, Double>?>(null)
    val peakZone: StateFlow<Pair<Double, Double>?> = _peakZone.asStateFlow()

    /** L'utilisateur a tracé le pic sur l'aperçu, de [nxLeft] à [nxRight] (0 = bord gauche de l'image, 1 = bord droit). */
    fun setPeakZoneFromPreview(nxLeft: Float, nxRight: Float) {
        val st = _state.value
        val focal = st.focalPx1x * st.zoom
        if (st.phase != Phase.PREVIEW || focal <= 0f) return
        fun deg(nx: Float) = Math.toDegrees(kotlin.math.atan(((nx.coerceIn(0f, 1f) - 0.5f) * CaptureConfig.ANALYSIS_WIDTH / focal).toDouble()))
        val left = deg(minOf(nxLeft, nxRight))
        val right = deg(maxOf(nxLeft, nxRight))
        if (right - left < 1.0) return
        _peakZone.value = left to right
    }

    fun clearPeakZone() {
        _peakZone.value = null
    }

    /** Position à l'écran (0 à 1) d'une direction de la zone du pic, pour la dessiner sur l'aperçu au zoom courant. */
    fun previewXOf(deg: Double): Float? {
        val st = _state.value
        val focal = st.focalPx1x * st.zoom
        if (focal <= 0f) return null
        return (0.5 + kotlin.math.tan(Math.toRadians(deg)) * focal / CaptureConfig.ANALYSIS_WIDTH).toFloat()
    }

    /**
     * Bouton « Mettre de niveau » : remet l'horizon à 0° avec le roulis du gimbal, tout de suite (aperçu ou session, jamais
     * pendant un clip). Le résultat s'affiche sur le viseur et s'écrit dans le rapport.
     */
    /**
     * Réglage manuel de l'horizon depuis l'écran de tournage : tourne l'horizon de l'image de [deltaDeg] (positif = sens
     * inverse des aiguilles, comme ↺), par le réglage horizontal du gimbal. Le sens réel est vérifié avec le capteur de gravité
     * sur les pas d'au moins 1° et appris. Jamais pendant un clip.
     */
    fun nudgeHorizon(deltaDeg: Float) {
        if (_state.value.clipActive || levelingBusy) return
        val link = com.surfcam.app.data.gimbal.GimbalHub.link(context)
        if (!link.state.value.connected) {
            _state.update { it.copy(message = "Gimbal non connecté : allume-le, attends qu'il soit relié, puis réessaie.") }
            return
        }
        val prefs = context.getSharedPreferences("gimbal", Context.MODE_PRIVATE)
        val leveler = com.surfcam.app.data.gimbal.HorizonLeveler(link, prefs)
        val trim = deltaDeg / leveler.trimGain()
        val learn = kotlin.math.abs(deltaDeg) >= 0.9f
        val gravity = if (learn) com.surfcam.app.data.gimbal.GravityRoll(context, 0).also { it.start() } else null
        levelScope.launch {
            try {
                if (gravity != null) kotlinx.coroutines.delay(250)
                val before = gravity?.rollDeg
                leveler.sendTrim(trim)
                SessionLog.ev("niveau", "réglage manuel de l'horizon : %+.1f° (réglage gimbal %+.1f°)".format(deltaDeg, trim))
                if (gravity != null && before != null) {
                    kotlinx.coroutines.delay(1_100)
                    val after = gravity.rollDeg ?: return@launch
                    val moved = after - before
                    if (kotlin.math.abs(moved) >= 0.3f * kotlin.math.abs(deltaDeg)) {
                        val gain = (moved / trim).let { g -> if (kotlin.math.abs(g) < 0.3f) 0.3f * kotlin.math.sign(g) else g.coerceIn(-2f, 2f) }
                        prefs.edit().putFloat("trimGain", gain).apply()
                        if ((moved > 0) != (deltaDeg > 0)) SessionLog.ev("niveau", "le gimbal a tourné dans l'autre sens : sens corrigé pour la suite")
                    }
                }
            } finally {
                gravity?.stop()
            }
        }
    }

    fun levelNow(rotationDegrees: Int) {
        if (_state.value.clipActive || levelingBusy) return
        if (!com.surfcam.app.data.gimbal.GimbalHub.hasSavedGimbal(context)) {
            _state.update { it.copy(message = "Aucun gimbal associé à l'appli : associe-le une fois depuis l'accueil (voyant Gimbal), puis réessaie.") }
            return
        }
        val link = com.surfcam.app.data.gimbal.GimbalHub.link(context)
        if (link.state.value.connected) { autoLevel(rotationDegrees); return }
        // Pas encore relié (à l'aperçu, la liaison ne s'ouvre qu'au lancement) : on s'y connecte, puis on redresse.
        val address = context.getSharedPreferences("gimbal", Context.MODE_PRIVATE).getString("address", null)
        if (address != null && !link.state.value.connecting) link.connect(address)
        _state.update { it.copy(message = "Connexion au gimbal…") }
        levelScope.launch {
            var waited = 0
            while (!link.state.value.connected && waited < 60) { kotlinx.coroutines.delay(100); waited++ }
            if (link.state.value.connected) autoLevel(rotationDegrees)
            else _state.update { it.copy(message = "Gimbal non relié : allume-le et ferme l'appli Mimo (le gimbal n'accepte qu'une appli à la fois), puis réessaie.") }
        }
    }

    /** Le bouton « Ici le pic » : la direction actuelle du gimbal devient le point de retour entre deux vagues. */
    fun markPeak() {
        follower?.setPeakHere()
        val now = android.os.SystemClock.elapsedRealtimeNanos() / 1_000
        analysis?.brain?.director?.setPeakHere(follower?.headingAtUs(now) ?: 0.0, now)
        SessionLog.ev("PIC", "L'utilisateur désigne la direction actuelle comme étant le pic")
    }

    /** Le bouton « Problème » : repère dans le rapport l'instant où l'utilisateur voit quelque chose d'anormal. */
    fun markProblem() {
        val st = _state.value
        SessionLog.ev("MARQUE", "L'UTILISATEUR SIGNALE UN PROBLÈME · cible=#${st.followTargetId} · ${st.followNote} · gimbal : ${st.gimbalStatus ?: "-"} · zoom ×${"%.1f".format(st.zoom)}")
    }

    /** Termine le clip après [CaptureConfig.POST_ROLL_SEC] secondes supplémentaires. */
    @Synchronized
    fun finishClip() {
        recorder?.finish(CaptureConfig.POST_ROLL_SEC * 1_000L)
    }

    private fun tryStart(source: Camera2Source, maxFps: Int, rotationDegrees: Int, options: SessionOptions): Boolean {
        // Toujours le téléobjectif optique, en 1080p : si le téléphone ne le donne pas, la sonde échoue et la session ne démarre
        // pas (jamais de repli silencieux sur l'objectif principal recadré).
        // Zoom dynamique si le zoom choisi à l'aperçu est sous ×5 : caméra logique (zoom continu, le téléphone passe lui-même
        // sur le téléobjectif à ×5, sinon on l'ouvre de force). Plancher ×2 : plus large, les surfeurs sont trop petits pour la détection.
        // Plan large de la double caméra : le zoom de l'aperçu s'il est sous ×5, sinon ×3.
        val watch = (if (desiredZoom < TELE_ZOOM - 0.05f) desiredZoom else DUAL_WATCH_DEFAULT).coerceIn(MIN_WATCH_ZOOM, TELE_ZOOM)
        // Session du 09/12/2026 : à ×3,6 en double caméra, l'objectif principal n'a vu personne (0 vague) alors que le ×5 seul
        // voyait des surfeurs sur 41 % des images. Désormais on filme et on détecte TOUJOURS sur le téléobjectif ×5, quel que soit
        // le zoom de l'aperçu (double caméra et zoom dynamique désactivés, code conservé derrière WIDE_WATCH).
        // Exception : l'option d'essai « double caméra » (options.tryDual), avec retour automatique au ×5 seul si elle échoue.
        val wantsWide = (WIDE_WATCH && desiredZoom < TELE_ZOOM - 0.05f) || (options.tryDual && options.allowDual)
        if (!wantsWide && desiredZoom < TELE_ZOOM - 0.05f) SessionLog.ev("objectif", "aperçu à ×%.1f : la session filme et détecte quand même au téléobjectif ×5".format(desiredZoom))
        // Base de l'appli : DOUBLE CAMÉRA. Le plan large (objectif principal, recadré au zoom choisi à l'aperçu) détecte ; le
        // téléobjectif ×5 filme en continu et le gimbal le pointe sur le surfeur repéré. Aucun changement d'objectif dans le film.
        source.trueFive = options.trueFive
        var probe: CameraProbe = source.probe(maxFps, Lens.TELE, hd = !options.uhd, hdr = options.hdr, p720 = options.p720)
        SessionLog.ev("objectif", if (options.trueFive) "VRAI ×5 (à l'essai) : tout le capteur du téléobjectif · champ ≈ %.1f°".format(FollowController.horizontalFovDeg(probe.focalPx1x, CaptureConfig.ANALYSIS_WIDTH)) else "téléobjectif recadré (« ×10 ») · champ ≈ %.1f°".format(FollowController.horizontalFovDeg(probe.focalPx1x, CaptureConfig.ANALYSIS_WIDTH)))
        val dual = wantsWide && options.allowDual && !probe.config.tenBit && probe.widePhysicalId != null &&
            probe.wideAnalysisSize != null && probe.wideFocalPx1x > 0f
        // Repli si le téléphone n'offre pas les deux objectifs ensemble : une seule caméra qui surveille au zoom choisi et passe
        // au ×5 au départ d'un surfeur (zoom dynamique).
        // Jamais de zoom dynamique pour l'essai double caméra : s'il est impossible, c'est le ×5 seul.
        val dynamic = WIDE_WATCH && wantsWide && !dual
        dualCheckStartMs = if (dual) android.os.SystemClock.elapsedRealtime() else 0L
        dualSnaps = 0; dualSeen = 0
        if (options.tryDual && options.allowDual && !dual) _state.update { it.copy(message = "Double caméra impossible ici : on filme au ×5 seul (réglage normal).") }
        if (dynamic) probe = source.probe(maxFps, Lens.MAIN, hd = !options.uhd, hdr = options.hdr, p720 = options.p720)
        watchZoom = if (dynamic) watch.coerceIn(probe.minZoom, probe.maxZoom) else null
        dualWatch = if (dual) watch else null
        if (dual) {
            wideFocalPx1x = probe.wideFocalPx1x
            dualWideHfov = FollowController.horizontalFovDeg(probe.wideFocalPx1x * watch, CaptureConfig.ANALYSIS_WIDTH).toDouble()
            dualFilmHfov = FollowController.horizontalFovDeg(probe.focalPx1x * probe.minZoom, CaptureConfig.ANALYSIS_WIDTH).toDouble()
            SessionLog.ev("double", "DOUBLE CAMÉRA : plan large ×%.1f sur l'objectif ${probe.widePhysicalId} (image ${probe.wideAnalysisSize}, champ %.1f°) qui détecte · téléobjectif ${probe.physicalId} (champ %.1f°) qui filme".format(watch, dualWideHfov, dualFilmHfov))
        } else if (wantsWide) {
            SessionLog.ev("double", "double caméra impossible (${when {
                !options.allowDual -> "refusée par le téléphone à l'essai précédent"
                probe.config.tenBit -> "HDR activé"
                probe.widePhysicalId == null -> "objectif principal séparé introuvable"
                else -> "pas d'image YUV 16:9 assez grande sur l'objectif principal"
            }})")
        }
        if (dynamic) SessionLog.ev("zoom", "ZOOM DYNAMIQUE : surveillance à ×%.1f, téléobjectif ×5 au départ d'un surfeur · objectif principal ${probe.cameraId}".format(watch))
        SessionLog.ev("objectif", "téléobjectif optique : caméra ${probe.cameraId}${probe.physicalId?.let { " (objectif physique $it)" } ?: ""} · ${probe.config.width}×${probe.config.height} à ${probe.config.fps} i/s · zoom numérique impossible (plage ×%.1f à ×%.1f)".format(probe.minZoom, probe.maxZoom))
        val config = probe.config
        _state.update { it.copy(hdrText = probe.hdrText) }
        SessionLog.ev("objectif", "HDR 10 bits : ${probe.hdrText}")
        Trail.mark("sonde ok ${config.width}x${config.height} ${config.fps}i/s 10bits=${config.tenBit} · HDR ${probe.hdrText}")
        val buffer = EncodedRingBuffer(config.bufferWindowSec * 1_000_000L)
        // Caméra arrière : le sens du fichier dépend de l'orientation du capteur et de celle de l'écran.
        val hint = (probe.sensorOrientation - rotationDegrees + 360) % 360
        val clips = ClipRecorder(context, buffer, hint, storage, { saved, error -> onClipResult(saved, error) }, { kept -> indexClip(kept.name, com.surfcam.app.domain.library.IndexEntry.Kind.REJECTED); analysis?.takeRideSilhouette()?.let { myWaves.saveSilhouette(kept.name, it) }; pendingRejectStats?.let { learning.recordRejected(kept.name, it) }; pendingRejectStats = null; SessionLog.clipSaved(context, kept.name, kept.durationSec); SessionLog.ev("clip", "rejeté (fausse alerte) mais gardé dans « Vagues rejetées » : ${kept.name} (%.1f s, ${kept.sizeBytes / (1024 * 1024)} Mo) sur ${storage.labelOf(storage.volume)}".format(kept.durationSec)) })
        ring = buffer
        recorder = clips
        sampleCount = 0
        lastKeyFramePtsUs = -1L
        lastStatsPtsUs = -1L

        val sessionRecorder = if (options.fullSession) {
            SessionRecorder(context, hint, storage) { part, message ->
                _state.update { it.copy(sessionPart = part, message = message ?: it.message) }
            }
        } else {
            null
        }
        session = sessionRecorder

        val pipeline = AnalysisPipeline(context, object : AnalysisPipeline.Listener {
            // Appelé depuis le thread d'analyse : pas de verrou du moteur ici, pour éviter tout blocage à l'arrêt.
            override fun onClipAction(action: ClipAction) {
                SessionLog.ev("clip", "décision auto : ${action::class.simpleName}")
                when (action) {
                    // Numéro pris au démarrage (et non « clips sauvegardés + 1 ») : le 07/12, une vague qui démarrait pendant l'enregistrement
                    // de la précédente prenait le même numéro, donc le même nom, et l'export vers le Drive sautait la seconde.
                    is ClipAction.Start -> if (clips.startFrom(action.fromUs, waveCounter + 1)) {
                        waveCounter++
                        if (Diag.on) Diag.line("C;${Diag.nowUs()};vague ${waveCounter};${Diag.f(clips.lastPreRollSec, 2)}")
                        clipStartPtsUs = clips.lastStartPtsUs
                        currentClipAuto = true
                        synchronized(rideStats) { rideStats.clear() }
                        _state.update { it.copy(clipActive = true, message = null) }
                    }
                    is ClipAction.Hold -> clips.hold(action.atUs)
                    ClipAction.Resume -> clips.resume()
                    is ClipAction.Stop -> clips.finish(0)
                    ClipAction.Discard -> {
                        synchronized(rideStats) { rideStats.clear() }
                        clips.discard()
                    }
                }
            }

            override fun onRejectStats(stats: RideStats?) {
                pendingRejectStats = stats
            }

            override fun onSnapshot(snapshot: AnalysisSnapshot) {
                _state.update { it.copy(analysis = if (dualWatch != null) onFilm(snapshot) else snapshot) }
                checkDualHealth(snapshot)
                follower?.let { f ->
                    val focal = _state.value.focalPx1x * _state.value.zoom
                    if (focal > 0f) {
                        f.onFrame(
                            snapshot.boxes.filter { !onlyMarkedFollow || it.marked }.map { FollowBox((it.left + it.right) / 2f, it.bottom - it.top, it.riding, it.marked, it.id) },
                            FollowController.horizontalFovDeg(focal, CaptureConfig.ANALYSIS_WIDTH),
                        )
                    }
                }
                follower?.setClipActive(_state.value.clipActive)
                logFrame(snapshot, follower)
                val targetId = follower?.targetId
                    ?: FollowController.chooseTarget(snapshot.boxes.filter { !onlyMarkedFollow || it.marked }.map { FollowBox((it.left + it.right) / 2f, it.bottom - it.top, it.riding, it.marked, it.id) }, null)?.id
                    ?: -1
                if (analysis?.brain != null) { logFrame(snapshot, follower); return }
                val note = GimbalLog.last
                if (_state.value.followTargetId != targetId || _state.value.followNote != note) _state.update { it.copy(followTargetId = targetId, followNote = note) }
            }

            override fun onStatus(message: String?) {
                _state.update { it.copy(analysisStatus = message ?: "Détection prête") }
            }

            override fun onReceived(count: Int) {
                _state.update { it.copy(analysisReceived = count) }
            }

            override fun newestEncodedPtsUs(): Long? = buffer.newestPtsUs()

            override fun onRide(stats: RideStats) {
                synchronized(rideStats) { rideStats += stats }
            }

            override fun onBrain(output: com.surfcam.core.BrainOutput) {
                val cmd = output.command
                cmd.gimbalOrder?.let { o ->
                    if (Diag.on) Diag.line("O;${Diag.nowUs()};${Diag.f(o.deltaDeg, 3)};${Diag.f(o.durationUs / 1e6, 3)};${cmd.state.label};${cmd.targetTrackId ?: -1}")
                    follower?.executeOrder(o.deltaDeg, o.durationUs / 1e6, "${cmd.state.label} : ${cmd.note}")
                    journalWriter?.let { w -> synchronized(w) { com.surfcam.core.journal.FrameJournal.writeEvent(w, o.startUs, "ordre", "%+.2f° en %.2f s · ${cmd.state.label} · ${cmd.note}".format(o.deltaDeg, o.durationUs / 1e6)) } }
                }
                // Zoom dynamique : le cerveau demande ×5 au départ d'un surfeur et le zoom de surveillance au pic. Sur le
                // téléobjectif fixe, ce qu'il demande est ignoré.
                if (watchZoom != null) sessionZoom(cmd.zoom.toFloat())
                val note = "${cmd.state.label} · ${cmd.note}"
                if (_state.value.followNote != note) {
                    if (cmd.state.label != lastBrainState) SessionLog.ev("pilote", note)
                    lastBrainState = cmd.state.label
                    _state.update { it.copy(followNote = note, followTargetId = cmd.targetTrackId ?: -1) }
                }
            }
        }, learning.currentConfig(), config.tenBit, if (dual) probe.wideAnalysisSize!! to watch else null, options.detector)
        pipeline?.markerColor = options.markerColor
        pipeline?.onlyMarked = options.subject == Subject.ME && options.markerColor != null
        onlyMarkedFollow = options.subject == Subject.ME && options.markerColor != null
        Trail.mark("analyse créée")
        analysis = pipeline
        _state.update {
            it.copy(analysisStatus = if (pipeline != null) "Chargement du modèle…" else "Détection désactivée")
        }

        val enc = HevcEncoder(config, object : HevcEncoder.Listener {
            override fun onFormat(format: MediaFormat) {
                clips.format = format
                sessionRecorder?.format = format
            }

            override fun onSample(sample: EncodedSample) {
                buffer.add(sample)
                if (sampleCount == 0L) Trail.mark("premier échantillon encodé")
                clips.onLiveSample(sample)
                sessionRecorder?.onSample(sample)
                if (sample.isKeyFrame) {
                    if (lastKeyFramePtsUs >= 0) {
                        val interval = (sample.ptsUs - lastKeyFramePtsUs) / 1_000_000f
                        _state.update { it.copy(keyFrameIntervalSec = interval) }
                    }
                    lastKeyFramePtsUs = sample.ptsUs
                }
                if (++sampleCount % STATS_EVERY == 0L) {
                    publishBufferStats(buffer)
                    if (lastStatsPtsUs >= 0 && sample.ptsUs > lastStatsPtsUs) {
                        val fps = STATS_EVERY * 1_000_000f / (sample.ptsUs - lastStatsPtsUs)
                        _state.update { it.copy(actualFps = fps) }
                    }
                    lastStatsPtsUs = sample.ptsUs
                }
            }

            override fun onError(error: Exception) {
                fail("Encodeur arrêté : ${error.message}")
            }
        })
        val encoderSurface = try {
            enc.start()
        } catch (e: Exception) {
            enc.stop()
            return false
        }
        encoder = enc
        Trail.mark("encodeur démarré")

        // Témoin large : l'objectif principal filme tout le pic en même temps que le téléobjectif (1080p, débit réduit), pour
        // savoir après coup quelles vagues sont parties et lesquelles ont déclenché.
        var witnessSurface: Surface? = null
        if (options.wideWitness && probe.widePhysicalId != null && !probe.config.tenBit) {
            val rec = SessionRecorder(context, hint, storage, namer = { ms, part -> com.surfcam.app.domain.naming.VideoNaming.widePartName(ms, part) }) { _, message ->
                if (message != null) SessionLog.ev("témoin", message)
            }
            var firstSample = true
            val wenc = HevcEncoder(CaptureConfig(1920, 1080, 30, if (options.p720) WITNESS_BITRATE / 2 else WITNESS_BITRATE), object : HevcEncoder.Listener {
                override fun onFormat(format: android.media.MediaFormat) { rec.format = format }
                override fun onSample(sample: EncodedSample) {
                    // Le témoin n'est déclaré actif qu'à l'arrivée de ses premières images, pas à la seule configuration.
                    if (firstSample) {
                        firstSample = false
                        SessionLog.ev("témoin", "premières images du témoin large reçues (horodatage ${sample.ptsUs} µs)")
                        _state.update { it.copy(witnessActive = true) }
                    }
                    rec.onSample(sample)
                }
                override fun onError(error: Exception) {
                    SessionLog.ev("témoin", "ARRÊT du témoin large : encodeur en erreur (${error.message})")
                    _state.update { it.copy(witnessActive = false, message = "Témoin large arrêté : ${error.message}") }
                }
            })
            witnessSurface = try {
                wenc.start().also { witnessEncoder = wenc; witnessRecorder = rec }
            } catch (e: Exception) {
                SessionLog.ev("témoin", "second encodeur refusé par le téléphone (${e.javaClass.simpleName}) : pas de témoin large")
                try { wenc.stop() } catch (_: Exception) {}
                rec.release()
                null
            }
        } else if (options.wideWitness) {
            SessionLog.ev("témoin", if (watchZoom != null) "zoom dynamique : pas de témoin large (l'objectif principal sert déjà à surveiller)" else "pas d'objectif principal séparé trouvé : pas de témoin large")
        }

        val startZoom = watchZoom ?: probe.minZoom
        lastZoomChangeMs = android.os.SystemClock.elapsedRealtime()
        _state.update {
            it.copy(
                phase = Phase.RUNNING,
                startedAtMs = System.currentTimeMillis(),
                waves = 0,
                focusMode = Camera2Source.FocusMode.AUTO,
                config = config,
                maxFpsAtSize = probe.maxFpsAtSize,
                zoom = startZoom,
                lens = if (watchZoom != null) Lens.MAIN else Lens.TELE,
                watchZoom = watchZoom,
                dualWatch = dualWatch,
                minZoom = probe.minZoom,
                maxZoom = probe.maxZoom,
                focalPx1x = probe.focalPx1x,
            )
        }
        source.lockExposure = options.lockExposure
        follower?.stop()
        follower = null
        if (com.surfcam.app.data.gimbal.GimbalHub.hasSavedGimbal(context)) {
            val f = GimbalFollower(context)
            val problem = f.start()
            if (problem == null) {
                follower = f
                f.searchEnabled = options.markerColor != null
                // Le suivi réclame une analyse plus fréquente : le retard de mesure se voit directement sur le gimbal.
                pipeline?.setBaseIntervalMs(FOLLOW_ANALYSIS_INTERVAL_MS)
                activeIntervalMs = FOLLOW_ANALYSIS_INTERVAL_MS
                _state.update { it.copy(gimbalStatus = f.status(), followEnabled = true) }
            } else {
                _state.update { it.copy(gimbalStatus = problem, followEnabled = false) }
            }
        } else {
            _state.update { it.copy(gimbalStatus = null, followEnabled = false) }
        }
        setupBrain(options)
        context.getSharedPreferences("gimbal", Context.MODE_PRIVATE).let { gp ->
            val at = gp.getLong("lastLevelingAt", 0L)
            val text = gp.getString("lastLeveling", null)
            // Mise à niveau faite avant cette session (à l'aperçu) : recopiée avec sa date, pour ne pas la confondre avec celle d'aujourd'hui.
            if (text != null && at > 0) {
                SessionLog.ev("niveau", "mise à niveau précédente, du " + java.text.SimpleDateFormat("dd/MM HH:mm:ss", java.util.Locale.FRANCE).format(java.util.Date(at)) + " :")
                text.lines().forEach { SessionLog.ev("niveau", "  $it") }
            }
        }
        if (follower != null && (com.surfcam.app.data.gimbal.OsmoMobileLink.ROLL_COMMAND_WORKS || com.surfcam.app.data.gimbal.OsmoMobileLink.TRIM_WORKS)) autoLevel(displayRotationDegreesForLevel)
        // Horizon surveillé pendant toute la session : mesuré, écrit dans le rapport, et retouché entre deux clips s'il dérive.
        sessionGravity?.stop()
        rollBeforeNudge = null
        nudgesThatWorsened = 0
        horizonGivenUp = false
        sessionGravity = com.surfcam.app.data.gimbal.GravityRoll(context, displayRotationDegreesForLevel).also { it.start() }
        lastRelevelMs = android.os.SystemClock.elapsedRealtime()
        source.reportFile = camera2File
        source.open(probe, encoderSurface, previewSurface, pipeline?.surface, startZoom, witnessSurface = witnessSurface, analysisOnWide = dual, listener = object : Camera2Source.Listener {
            override fun onDualRefused(why: String) {
                SessionLog.ev("double", "DOUBLE CAMÉRA REFUSÉE ($why) : nouvel essai au ×5 seul")
                _state.update { it.copy(message = "Double caméra refusée par le téléphone : on filme au ×5 seul.") }
                restartWithout { it.copy(allowDual = false) }
            }

            override fun onLockChanged(locked: Boolean) {
                _state.update { it.copy(locked = locked) }
            }

            override fun onStabilization(active: Boolean) {
                _state.update { it.copy(stabilized = active) }
            }

            override fun onCaptureInfo(text: String) {
                _state.update { it.copy(captureInfo = text) }
            }

            override fun onHdrRefused() {
                SessionLog.ev("camera", "HDR refusé par la caméra : redémarrage en 8 bits")
                // Relance aussitôt la session en 8 bits : le HDR est désormais coupé par la caméra elle-même.
                val rotation = lastRotation
                val opts = lastOptions ?: return
                Thread({
                    synchronized(this@RecordingEngine) {
                        releaseCamera()
                        teardownPipeline()
                        _state.update { it.copy(phase = Phase.IDLE) }
                        start(rotation, opts)
                    }
                }, "hdr-restart").start()
            }

            override fun onLensBadge(text: String, ok: Boolean?) {
                _state.update { it.copy(lensBadge = text, lensBadgeOk = ok) }
            }
            override fun onLensInfo(text: String) {
                _state.update { it.copy(lensInfo = text) }
                // Preuve dans le rapport : l'objectif réellement actif et sa focale, à chaque changement.
                SessionLog.ev("objectif", "actif : $text")
            }

            override fun onZoomKind(optical: Boolean) {
                _state.update { it.copy(opticalZoom = optical) }
                if (!optical) SessionLog.ev("objectif", "ATTENTION : l'image ne vient pas du téléobjectif optique")
            }

            override fun onWitnessActive() {
                SessionLog.ev("témoin", "session configurée avec le témoin large : objectif ${probe.widePhysicalId} en même temps que le téléobjectif ${probe.physicalId}")
            }

            override fun onWitnessUnavailable(why: String) {
                SessionLog.ev("témoin", "pas de témoin large : $why")
                witnessEncoder?.stop()
                witnessEncoder = null
                witnessRecorder?.release()
                witnessRecorder = null
                _state.update { it.copy(witnessActive = false, message = "Témoin large impossible sur ce téléphone : $why") }
            }

            override fun onAnalysisUnavailable() {
                _state.update { it.copy(analysisStatus = "Détection indisponible : mode manuel seulement") }
            }

            override fun onError(message: String) {
                // Le témoin large est la nouveauté la moins sûre : si la caméra tombe en erreur alors qu'il était demandé, on
                // relance une fois la session sans lui avant d'abandonner.
                val opts = lastOptions
                if (witnessSurface != null && opts != null && opts.wideWitness) {
                    SessionLog.ev("témoin", "erreur caméra avec le témoin large ($message) : nouvel essai sans le témoin")
                    val rotation = lastRotation
                    Thread({
                        synchronized(this@RecordingEngine) {
                            releaseCamera()
                            teardownPipeline()
                            _state.update { it.copy(phase = Phase.IDLE) }
                            start(rotation, opts.copy(wideWitness = false))
                        }
                    }, "witness-restart").start()
                    return
                }
                // Puis la double caméra : erreur en cours de session avec le plan large → on repart sur une seule caméra.
                if (dual && opts != null && opts.allowDual) {
                    SessionLog.ev("double", "erreur caméra en double caméra ($message) : nouvel essai sur une seule caméra")
                    restartWithout { it.copy(allowDual = false) }
                    return
                }
                fail(message)
            }
        })
        return true
    }

    /** Relance la session avec des options réduites (repli après un refus de la caméra), hors du fil de la caméra. */
    // Contrôle de l'essai double caméra : si le plan large ne repère (presque) personne pendant les premières minutes, on
    // repasse au ×5 seul. Le 09/12/2026, le plan large à ×3,6 n'avait vu personne sur 373 images (0 vague).
    @Volatile private var dualCheckStartMs = 0L
    @Volatile private var dualSnaps = 0
    @Volatile private var dualSeen = 0

    private fun checkDualHealth(snapshot: AnalysisSnapshot) {
        if (dualWatch == null || dualCheckStartMs == 0L) return
        dualSnaps++
        if (snapshot.personsInFrame > 0) dualSeen++
        val elapsed = android.os.SystemClock.elapsedRealtime() - dualCheckStartMs
        if (elapsed < DUAL_CHECK_MS || _state.value.clipActive) return
        val ratio = if (dualSnaps > 0) dualSeen.toFloat() / dualSnaps else 0f
        dualCheckStartMs = 0L
        if (ratio >= DUAL_MIN_SEEN) {
            SessionLog.ev("double", "essai double caméra : le plan large repère des personnes sur %.0f %% des images (%d/%d) : on continue".format(ratio * 100, dualSeen, dualSnaps))
            return
        }
        SessionLog.ev("double", "essai double caméra : personnes sur %.1f %% seulement des images du plan large (%d/%d) en %d s : retour au ×5 seul".format(ratio * 100, dualSeen, dualSnaps, elapsed / 1000))
        _state.update { it.copy(message = "Le plan large ne repérait personne : retour au ×5 seul pour ne pas rater de vagues.") }
        restartWithout { it.copy(allowDual = false) }
    }

    private fun restartWithout(change: (SessionOptions) -> SessionOptions) {
        val opts = lastOptions ?: return
        val rotation = lastRotation
        Thread({
            synchronized(this@RecordingEngine) {
                releaseCamera()
                teardownPipeline()
                _state.update { it.copy(phase = Phase.IDLE) }
                start(rotation, change(opts))
            }
        }, "camera-restart").start()
    }

    private fun publishBufferStats(buffer: EncodedRingBuffer) {
        val sec = buffer.spanUs() / 1_000_000f
        val mb = (buffer.sizeBytes() / (1024 * 1024)).toInt()
        _state.update { it.copy(bufferedSec = sec, bufferedMb = mb) }
    }

    private fun buildSummary(): String {
        val parts = _state.value.sessionPart
        val clips = clipsSaved
        return when {
            parts == 0 && clips == 0 ->
                "Aucune vague détectée, donc aucune vidéo. Active « Session complète » avant de démarrer pour tout garder."
            else -> buildString {
                append("Session terminée : ")
                if (parts > 0) append("$parts fichier(s) de session")
                if (parts > 0 && clips > 0) append(" et ")
                if (clips > 0) append("$clips clip(s) de vague")
                append(" enregistré(s).")
            }
        }
    }

    private fun onClipResult(saved: SavedClip?, error: String?) {
        saved?.let { SessionLog.clipSaved(context, it.name, it.durationSec) }
        SessionLog.ev("clip", if (saved != null) "enregistré : ${saved.name} (%.1f s, ${saved.sizeBytes / (1024 * 1024)} Mo) sur ${storage.labelOf(storage.volume)}".format(saved.durationSec) else if (error != null) "échec : $error" else "clip rejeté (fausse alerte)")
        if (saved != null) sessionGravity?.rollDeg?.let { SessionLog.ev("niveau", "horizon à la fin du clip ${saved.name} : %+.1f°".format(it)) }
        if (saved != null) clipsSaved++
        if (saved != null) indexClip(saved.name, com.surfcam.app.domain.library.IndexEntry.Kind.KEPT)
        if (saved != null) analysis?.takeRideSilhouette()?.let { myWaves.saveSilhouette(saved.name, it) }
        // Un clip automatique réussi est mémorisé avec ses caractéristiques : l'utilisateur pourra le juger.
        val stats = synchronized(rideStats) { rideStats.firstOrNull().also { rideStats.clear() } }
        if (saved != null && currentClipAuto && stats != null) learning.record(saved.name, stats)
        _state.update {
            it.copy(
                clipActive = false,
                waves = clipsSaved,
                lastClip = saved?.let { s ->
                    val pre = recorder?.lastPreRollSec ?: 0f
                    "${s.name} (${"%.1f".format(s.durationSec)} s dont %.1f s avant l'appui, ${s.sizeBytes / (1024 * 1024)} Mo)".format(pre)
                } ?: it.lastClip,
                message = error,
            )
        }
    }

    // ------------------------------------------------------------------------------------------
    // Garde-fous : espace, chaleur, batterie. En cas de danger, les fichiers sont refermés proprement.
    // ------------------------------------------------------------------------------------------

    // Espace libre du support d'enregistrement ; s'il est inconnu, on ne bloque pas (une erreur d'écriture le dira).
    private fun freeBytes(): Long = (if (storage.isExternal) storage.phoneFreeBytes() else storage.freeBytes()) ?: Long.MAX_VALUE

    private fun startSafetyChecks() {
        safetyRunning = true
        severeSinceMs = 0L
        ledEnabled = lastOptions?.ledBlink == true
        ledHandler.removeCallbacks(ledTick)
        if (ledEnabled) ledHandler.postDelayed(ledTick, 5_000)
        thermalLevel = 0
        coolSinceMs = 0L
        lowSpaceWarned = false
        safetyHandler.removeCallbacks(safetyTick)
        safetyHandler.postDelayed(safetyTick, SAFETY_PERIOD_MS)
    }

    private fun stopSafetyChecks() {
        safetyRunning = false
        safetyHandler.removeCallbacks(safetyTick)
        ledEnabled = false
        ledHandler.removeCallbacks(ledTick)
        camera?.setTorch(false)
    }

    private fun checkSafety() {
        if (_state.value.phase != Phase.RUNNING) return
        val free = freeBytes()
        if (free <= STOP_FREE_BYTES) {
            safeStop("Il reste moins de 800 Mo d'espace libre", quit = true)
            return
        }
        if (free <= WARN_FREE_BYTES && !lowSpaceWarned) {
            lowSpaceWarned = true
            val message = "Espace presque plein : ${free / 1_000_000} Mo libres. La session s'arrêtera à 800 Mo."
            _state.update { it.copy(message = message) }
            alert("SurfCam : espace presque plein", message)
        }
        val battery = batteryPercent()
        if (battery?.second == true) chargedDuringSession = true
        follower?.let { f -> _state.update { it.copy(gimbalStatus = f.status()) } }
        if (battery != null && battery.first <= STOP_BATTERY_PERCENT && !battery.second) {
            safeStop("Batterie presque vide (${battery.first} %)", quit = true)
            return
        }
        checkThermal(_state.value.thermalStatus)
    }

    /** Allègement progressif quand le téléphone chauffe : on garde la session et la détection, on baisse la charge. */
    private var thermalLevel = 0
    private var coolSinceMs = 0L

    private fun checkThermal(status: Int) {
        if (_state.value.phase != Phase.RUNNING) return
        if (status >= PowerManager.THERMAL_STATUS_CRITICAL) {
            safeStop("Surchauffe critique du téléphone")
            return
        }
        val now = System.currentTimeMillis()
        val wanted = when {
            status >= PowerManager.THERMAL_STATUS_SEVERE -> 2
            status >= PowerManager.THERMAL_STATUS_MODERATE -> 1
            else -> 0
        }
        if (wanted > thermalLevel) {
            coolSinceMs = 0L
            applyThermalLevel(wanted)
        } else if (wanted < thermalLevel) {
            // On ne remonte la qualité qu'après 90 s de fraîcheur, pour éviter de chauffer de nouveau aussitôt.
            if (coolSinceMs == 0L) coolSinceMs = now
            if (now - coolSinceMs > 90_000L) {
                coolSinceMs = 0L
                applyThermalLevel(wanted)
            }
        } else {
            coolSinceMs = 0L
        }
        if (wanted == 2) {
            if (severeSinceMs == 0L) severeSinceMs = now
            else if (now - severeSinceMs > SEVERE_LIMIT_MS) safeStop("Le téléphone est resté trop chaud pendant 10 minutes")
        } else {
            severeSinceMs = 0L
        }
    }

    private var activeIntervalMs = CaptureConfig.ANALYSIS_INTERVAL_MS

    private var lastFrameLogMs = 0L
    private var lastTickLogMs = 0L

    /** Une ligne du rapport à chaque demi-seconde : toutes les personnes vues, la cible, le cap du gimbal ; plus un état général toutes les 10 s. */
    /**
     * Double caméra : les cadres sont trouvés dans le plan large, mais l'écran montre le téléobjectif, plus serré. On les ramène
     * dans le champ du téléobjectif (même axe supposé : l'écart de quelques millimètres entre les deux objectifs ne compte pas
     * à la distance des surfeurs). Ceux qui sortent du champ filmé ne sont pas dessinés.
     */
    private fun onFilm(s: AnalysisSnapshot): AnalysisSnapshot {
        val k = (kotlin.math.tan(Math.toRadians(dualWideHfov / 2)) / kotlin.math.tan(Math.toRadians(dualFilmHfov / 2))).toFloat()
        if (!k.isFinite() || k <= 0f) return s
        fun m(v: Float) = 0.5f + (v - 0.5f) * k
        return s.copy(
            boxes = s.boxes.map { it.copy(left = m(it.left), top = m(it.top), right = m(it.right), bottom = m(it.bottom)) }
                .filter { it.right > 0f && it.left < 1f && it.bottom > 0f && it.top < 1f },
        )
    }

    private fun logFrame(snapshot: AnalysisSnapshot, f: GimbalFollower?) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastFrameLogMs >= 500) {
            lastFrameLogMs = now
            val st = _state.value
            val boxes = snapshot.boxes.joinToString(" ") {
                "#${it.id}(x%.2f y%.2f h%.2f%s%s)".format((it.left + it.right) / 2f, (it.top + it.bottom) / 2f, it.bottom - it.top, if (it.riding) " VAGUE" else "", if (it.marked) " MANCHON" else "")
            }
            val ageMs = (android.os.SystemClock.elapsedRealtimeNanos() / 1000L - snapshot.timestampUs) / 1000L
            val timing = if (snapshot.timestampUs > 0 && ageMs in 0..5000) "âge de l'image à la décision ${ageMs}ms (capture→fin d'inférence)" else "horloge de capture non comparable (ts=${snapshot.timestampUs}µs)"
            SessionLog.ev(
                "image",
                "n=${snapshot.frames} personnes=${snapshot.personsInFrame} conf=%.2f inférence ${snapshot.inferenceMs}ms (${snapshot.model.ifEmpty { "?" }}) · $timing · retenus: ${boxes.ifEmpty { "aucun" }} · cible=#${f?.targetId ?: -1} · cap commandé %+.1f° · gyroscope %+.1f° (%+.1f °/s) · zoom ×%.1f".format(snapshot.bestConfidence, f?.yawCmdDeg ?: 0f, f?.gyroYawDeg ?: 0f, f?.gyroRateDegPerSec ?: 0f, st.zoom),
            )
        }
        if (now - lastTickLogMs >= 10_000) {
            lastTickLogMs = now
            val st = _state.value
            val b = batteryPercent()
            SessionLog.ev(
                "état",
                "batterie=${b?.first ?: "?"}%${if (b?.second == true) " (charge)" else ""} · courant≈${currentMilliamps()} mA · chaleur niveau ${st.thermalLevel} · ${st.captureInfo ?: "-"} · ${st.gimbalStatus ?: "sans gimbal"} · vagues=${st.waves} · clip actif=${st.clipActive} · horizon ${sessionGravity?.rollDeg?.let { "%+.1f°".format(it) } ?: "?"}",
            )
            keepHorizonLevel(now, st.clipActive)
            diagStatus()
        }
    }

    private var sessionGravity: com.surfcam.app.data.gimbal.GravityRoll? = null
    private var lastRelevelMs = 0L

    @Volatile
    private var levelingBusy = false

    /**
     * Retouche l'horizon s'il a dérivé de plus de [HORIZON_TOLERANCE_DEG], jamais pendant un clip ni pendant la mise à niveau du
     * démarrage, et au plus une fois toutes les 20 s. Un seul petit ordre de roulis, avec le sens et l'amplitude appris.
     */
    private fun keepHorizonLevel(nowMs: Long, clipActive: Boolean) {
        val trim = com.surfcam.app.data.gimbal.OsmoMobileLink.TRIM_WORKS
        if (!com.surfcam.app.data.gimbal.OsmoMobileLink.ROLL_COMMAND_WORKS && !trim) return
        val roll = sessionGravity?.rollDeg ?: return
        if (follower == null || levelingBusy || clipActive || horizonGivenUp) return
        val prefs = context.getSharedPreferences("gimbal", Context.MODE_PRIVATE)
        // Garde-fou : la retouche précédente a-t-elle aggravé l'inclinaison ? Une fois : le sens appris était faux, on
        // l'inverse. Deux fois : on arrête les retouches pour cette session plutôt que de pencher de plus en plus.
        val before = rollBeforeNudge
        if (before != null && nowMs - lastRelevelMs >= 8_000) {
            rollBeforeNudge = null
            if (kotlin.math.abs(roll) > kotlin.math.abs(before) + 0.3f) {
                nudgesThatWorsened++
                if (nudgesThatWorsened >= 2) {
                    horizonGivenUp = true
                    SessionLog.ev("niveau", "les retouches aggravent l'inclinaison (%+.1f° → %+.1f°) : retouches arrêtées pour cette session".format(before, roll))
                    return
                }
                if (trim) prefs.edit().putFloat("trimGain", -prefs.getFloat("trimGain", 1f)).apply()
                else prefs.edit().putInt("rollSign", -prefs.getInt("rollSign", 1)).apply()
                SessionLog.ev("niveau", "la retouche a aggravé l'inclinaison (%+.1f° → %+.1f°) : sens de roulis inversé".format(before, roll))
            } else {
                nudgesThatWorsened = 0
            }
        }
        if (kotlin.math.abs(roll) <= HORIZON_TOLERANCE_DEG || nowMs - lastRelevelMs < 20_000) return
        val link = com.surfcam.app.data.gimbal.GimbalHub.link(context)
        if (!link.state.value.connected) return
        lastRelevelMs = nowMs
        rollBeforeNudge = roll
        if (trim) {
            // Entre deux vagues, par le réglage horizontal : au plus 3° par retouche.
            val leveler = com.surfcam.app.data.gimbal.HorizonLeveler(link, prefs)
            val cmd = (-roll / leveler.trimGain()).coerceIn(-3f, 3f)
            leveler.sendTrim(cmd)
            SessionLog.ev("niveau", "horizon penché de %+.1f° pendant la session : réglage horizontal %+.1f°".format(roll, cmd))
            return
        }
        val sign = prefs.getInt("rollSign", 1)
        val gain = prefs.getFloat("rollGain", 1f).coerceIn(0.3f, 2f)
        val cmd = (-roll / gain).coerceIn(-3f, 3f)
        link.rollSlot = prefs.getInt("rollSlot", 3)
        link.rollBy(cmd * sign, 0.8f)
        SessionLog.ev("niveau", "horizon penché de %+.1f° pendant la session : retouche de %+.1f°".format(roll, cmd))
    }

    private var rollBeforeNudge: Float? = null
    private var nudgesThatWorsened = 0
    private var horizonGivenUp = false

    private fun applyThermalLevel(level: Int) {
        SessionLog.ev("chaleur", "niveau $level (statut système ${_state.value.thermalStatus})")
        thermalLevel = level
        _state.update { it.copy(thermalLevel = level) }
        // La chaleur ne déclenche aucun mode d'économie qui réduirait l'image ou le suivi.
        // Android peut arrêter la session si la température atteint un seuil critique.
        val message = if (level > 0) {
            "Le téléphone chauffe : mets-le à l'ombre. La qualité et le suivi ne sont pas réduits."
        } else {
            "Le téléphone a refroidi. La qualité et le suivi restent inchangés."
        }
        _state.update { it.copy(message = message) }
        if (level > 0) alert("SurfCam : le téléphone chauffe", message)
    }

    /** Arrête la session proprement : les fichiers en cours sont refermés avant de couper, puis l'utilisateur est prévenu. */
    /** L'écran a pris acte de la fermeture demandée : on ne la redemande pas à la prochaine ouverture. */
    fun quitHandled() = _state.update { it.copy(quitAtMs = 0L) }

    private fun safeStop(reason: String, quit: Boolean = false) {
        SessionLog.ev("arrêt", reason + if (quit) " · l'appli se ferme" else "")
        _state.update { it.copy(endedReason = reason, quitAtMs = if (quit) System.currentTimeMillis() else 0L) }
        alert("SurfCam a arrêté la session", "$reason. Tes vidéos sont sauvegardées." + if (quit) " L'appli s'est fermée pour ne pas vider la batterie." else "")
        stop()
        context.startService(Intent(context, RecordingService::class.java).setAction(RecordingService.ACTION_STOP))
    }

    // Consommation de la session : charge au départ et à l'arrêt, et si le téléphone a été branché entre-temps.
    private var batteryStartPercent = -1
    private var energy: EnergyMeter? = null
    private var batteryStartUah = -1L
    private var sessionStartMs = 0L

    @Volatile
    private var chargedDuringSession = false

    private fun chargeCounterUah(): Long {
        val manager = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val v = manager.getLongProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)
        return if (v > 0) v else -1L
    }

    /** Courant instantané tiré de la batterie, en mA (signe ignoré : il varie selon les téléphones) ; -1 si inconnu. */
    private fun currentMilliamps(): Int {
        val manager = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val micro = manager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
        return if (micro == Int.MIN_VALUE || micro == 0) -1 else kotlin.math.abs(micro) / 1000
    }

    private fun beginBatteryLog() {
        val b = batteryPercent()
        batteryStartPercent = b?.first ?: -1
        batteryStartUah = chargeCounterUah()
        sessionStartMs = System.currentTimeMillis()
        chargedDuringSession = b?.second == true
    }

    /** Termine le relevé : enregistre la consommation et la renvoie en une phrase (null si rien n'a été relevé). */
    private fun endBatteryLog(): String? {
        if (sessionStartMs == 0L || batteryStartPercent < 0) return null
        val end = batteryPercent() ?: return null
        val endUah = chargeCounterUah()
        val charged = chargedDuringSession || end.second
        val stats = SessionStats(
            startMs = sessionStartMs,
            durationMs = System.currentTimeMillis() - sessionStartMs,
            percentStart = batteryStartPercent,
            percentEnd = end.first,
            milliampHours = if (batteryStartUah > 0 && endUah > 0 && batteryStartUah > endUah) ((batteryStartUah - endUah) / 1000).toInt() else null,
            charged = charged,
        )
        sessionStartMs = 0L
        SessionStatsStore(context).save(stats)
        return stats.describe()
    }

    private fun batteryPercent(): Pair<Int, Boolean>? {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return null
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        if (level < 0 || scale <= 0) return null
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL ||
            intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) > 0
        return (level * 100 / scale) to charging
    }

    private fun alert(title: String, text: String) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(ALERT_CHANNEL, "Alertes de session", NotificationManager.IMPORTANCE_HIGH),
        )
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)
        val builder = Notification.Builder(context, ALERT_CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setAutoCancel(true)
        if (launch != null) {
            builder.setContentIntent(PendingIntent.getActivity(context, 2, launch, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        }
        manager.notify(ALERT_ID, builder.build())
    }

    /** Android lève une exception si l'écouteur n'a jamais été ajouté ; ici ce n'est pas une erreur. */
    private fun unregisterThermalListener() {
        try {
            power.removeThermalStatusListener(thermalListener)
        } catch (_: IllegalArgumentException) {
        }
    }

    private fun releaseCamera() {
        camera?.releaseBlocking()
        camera = null
        if (_state.value.phase == Phase.PREVIEW || _state.value.phase == Phase.IDLE) {
            analysis?.release()
            analysis = null
        }
    }

    private var journalWriter: java.io.Writer? = null
    private val displayRotationDegreesForLevel: Int get() = lastRotation
    private val levelScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default)

    /**
     * Mise à niveau automatique au début de chaque session, dès que le gimbal est connecté : boucle fermée sur le capteur de
     * gravité (HorizonLeveler). Chaque étape est écrite dans le rapport ; le résultat s'affiche sur l'écran de tournage.
     */
    private fun autoLevel(rotationDegrees: Int) {
        val link = com.surfcam.app.data.gimbal.GimbalHub.link(context)
        val prefs = context.getSharedPreferences("gimbal", Context.MODE_PRIVATE)
        val gravity = com.surfcam.app.data.gimbal.GravityRoll(context, rotationDegrees)
        levelScope.launch {
            levelingBusy = true
            try {
                gravity.start()
                // Attendre la liaison (2 s au plus) et une première mesure.
                var waited = 0
                while ((!link.state.value.connected || gravity.rollDeg == null) && waited < 20) { kotlinx.coroutines.delay(100); waited++ }
                if (!link.state.value.connected) { SessionLog.ev("niveau", "gimbal non connecté : pas de mise à niveau"); return@launch }
                // Chaque étape va au rapport ; elle est aussi gardée, pour être recopiée dans le rapport de la session suivante
                // quand la mise à niveau a été faite à l'aperçu (hors session).
                val lines = ArrayList<String>()
                val report = com.surfcam.app.data.gimbal.HorizonLeveler(link, prefs).run({ gravity.rollDeg }, { SessionLog.ev("niveau", it); lines += it }, readPitch = { gravity.pitchDeg })
                prefs.edit().putString("lastLeveling", (lines + report).joinToString("\n")).putLong("lastLevelingAt", System.currentTimeMillis()).apply()
                SessionLog.ev("niveau", report)
                _state.update { it.copy(message = report) }
            } catch (e: Exception) {
                SessionLog.ev("niveau", "mise à niveau interrompue : ${e.message}")
            } finally {
                gravity.stop()
                levelingBusy = false
                lastRelevelMs = android.os.SystemClock.elapsedRealtime()
            }
        }
    }
    private var lastBrainState = ""
    private var journalFile: java.io.File? = null

    /** Copie le journal de capteurs dans Téléchargements/SurfCam/Journaux, pour l'envoyer et rejouer la session sur ordinateur. */
    private fun exportJournal(file: java.io.File, remember: Boolean = true) {
        try {
            val values = android.content.ContentValues().apply {
                put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, file.name)
                put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, android.os.Environment.DIRECTORY_DOWNLOADS + "/SurfCam/Journaux")
            }
            val uri = context.contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return
            context.contentResolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } }
            if (remember) context.getSharedPreferences("rapport", Context.MODE_PRIVATE).edit().putString("journalUri", uri.toString()).apply()
            SessionLog.ev("journal", "${if (remember) "journal de capteurs" else "fichier de diagnostic"} copié dans Téléchargements/SurfCam/Journaux/${file.name} (${file.length() / 1024} Ko)")
        } catch (e: Exception) {
            SessionLog.ev("journal", "copie du journal impossible : ${e.message}")
        }
    }

    /**
     * Réglage du pilote. « Nouveau caméraman » (16/12/2026, activé par défaut, coupable dans la carte du gimbal) : mémoire des
     * surfeurs cachés par une vague (15 s), replacement sur le groupe après 10 s au lieu de 20, carte du line-up sur 5 min (place
     * d'attente et retour après une vague), recherche d'abord là où les surfeurs attendaient. Coupé : le pilote de la V3.
     */
    private fun directorConfig(): com.surfcam.core.director.DirectorConfig {
        val gp = context.getSharedPreferences("gimbal", Context.MODE_PRIVATE)
        val base = com.surfcam.core.director.DirectorConfig(
            searchZoom = (watchZoom ?: TELE_ZOOM).toDouble(),
            recenterOnGroup = gp.getBoolean("recentrage", true),
            sweep = gp.getBoolean("balayage", false),
        )
        val cfg = if (gp.getBoolean("cameraman16", true)) base
            else base.copy(lineupMemoryUs = 0, recenterAfterUs = 20_000_000, lineupReturn = false, smartSearch = false)
        SessionLog.ev("pilote", if (gp.getBoolean("cameraman16", true))
            "NOUVEAU CAMÉRAMAN : surfeurs cachés gardés %d s · replacement après %d s · carte du line-up %d min · recherche à la place du line-up · balayage %s · recentrage %s"
                .format(cfg.lineupMemoryUs / 1_000_000, cfg.recenterAfterUs / 1_000_000, cfg.lineupMapUs / 60_000_000, if (cfg.sweep) "oui" else "non", if (cfg.recenterOnGroup) "oui" else "non")
            else "pilote de la V3 (nouveau caméraman coupé) · balayage %s · recentrage %s".format(if (cfg.sweep) "oui" else "non", if (cfg.recenterOnGroup) "oui" else "non"))
        return cfg
    }

    /** Note du caméraman en cours : part du temps d'attente avec un surfeur dans le cadre (null hors tournage). */
    fun framedShare(): Double? = if (_state.value.phase == Phase.RUNNING) analysis?.brain?.director?.framedShare else null

    /** Branche le nouveau cerveau (:core) sur l'analyse : cap gyroscope horodaté, optique, journal de capteurs. */
    private fun setupBrain(options: SessionOptions) {
        val p = analysis ?: return
        val subject = if (options.subject == Subject.ME && options.markerColor != null) com.surfcam.core.director.Subject.ME else com.surfcam.core.director.Subject.EVERYONE
        val brain = com.surfcam.core.SurfBrain(
            subject, 0.0,
            directorConfig = directorConfig(),
        )
        // Zone du pic tracée avant de lancer : le cap 0 du cerveau est l'axe de la caméra au démarrage, le même qu'à l'aperçu.
        val zone = _peakZone.value
        if (zone != null) {
            brain.director.setPeakZone(zone.first, zone.second, android.os.SystemClock.elapsedRealtimeNanos() / 1_000)
            SessionLog.ev("PIC", "zone du pic tracée : de %+.1f° à %+.1f° (largeur %.1f°) ; la caméra attend au centre et ne cherche que dans cette zone".format(zone.first, zone.second, zone.second - zone.first))
        } else {
            SessionLog.ev("PIC", "aucune zone tracée : le pic est la direction visée au lancement")
        }
        // Double caméra : on analyse le plan large mais on cadre pour le téléobjectif.
        brain.director.filmHfovDeg = if (dualWatch != null) dualFilmHfov else null
        p.brain = brain
        p.onlyMarked = false
        follower?.externalControl = true
        p.headingAt = { t: Long -> follower?.headingAtUs(t) }
        p.opticsProvider = {
            val st = _state.value
            val focal = st.focalPx1x * st.zoom
            // Juste après un changement de zoom, les images analysées peuvent encore être à l'ancien zoom : on les saute
            // (les pistes continuent sur leur lancée) plutôt que de les placer au mauvais endroit.
            val settling = watchZoom != null && android.os.SystemClock.elapsedRealtime() - lastZoomChangeMs < ZOOM_SETTLE_MS
            if (dualWatch != null) dualWideHfov to OPTICAL_ZOOM
            else if (focal > 0f && !settling) FollowController.horizontalFovDeg(focal, CaptureConfig.ANALYSIS_WIDTH).toDouble() to (if (watchZoom != null) st.zoom.toDouble() else OPTICAL_ZOOM) else null
        }
        try {
            val dir = java.io.File(context.filesDir, "journaux").apply { mkdirs() }
            val stamp = java.text.SimpleDateFormat("yyyy-MM-dd_HH'h'mm", java.util.Locale.US).format(java.util.Date())
            val name = "SurfCam-journal-$stamp.txt"
            val f = java.io.File(dir, name)
            startDiagnostics(brain, dir, stamp)
            journalFile = f
            val w = java.io.BufferedWriter(java.io.FileWriter(f), 64 * 1024)
            w.write(com.surfcam.core.journal.FrameJournal.HEADER + "\n")
            w.write("# sujet=$subject manchon=${options.markerColor} gimbal=${follower != null}\n")
            journalWriter = w
            p.journal = w
        } catch (e: Exception) {
            SessionLog.ev("journal", "impossible de créer le journal de capteurs : ${e.message}")
        }
        SessionLog.ev("cerveau", "nouveau cerveau actif · sujet $subject · règles ${p.brain?.rides?.config?.version}")
    }

    // Instrumentation : journal de diagnostic et rapport Camera2 de la session (fichiers séparés du journal de capteurs).
    private var diagFile: java.io.File? = null
    private var camera2File: java.io.File? = null

    private fun startDiagnostics(brain: com.surfcam.core.SurfBrain, dir: java.io.File, stamp: String) {
        try {
            val df = java.io.File(dir, "SurfCam-diag-$stamp.txt")
            diagFile = df
            camera2File = java.io.File(dir, "SurfCam-camera2-$stamp.txt")
            Diag.journal?.close()
            Diag.journal = DiagJournal(df)
            brain.tracker.diagnostics = { d ->
                if (d.kind == 'F') {
                    Diag.line("F;${d.timeUs};${d.trackId};${d.ageUs / 1_000};${d.hits}")
                } else {
                    Diag.line(
                        "A;${d.timeUs};${d.trackId};${d.kind};${Diag.f(d.predictedAzDeg, 4)};${Diag.f(d.predictedElDeg, 4)};" +
                            "${Diag.f(d.measuredAzDeg, 4)};${Diag.f(d.measuredElDeg, 4)};${Diag.f(d.mahalanobis2, 2)};" +
                            "${Diag.f(d.sigmaAzDeg, 4)};${Diag.f(d.sigmaElDeg, 4)};${d.ageUs / 1_000};${Diag.f(d.sizeRatio, 2)}",
                    )
                }
            }
            SessionLog.ev("diag", "journal de diagnostic : ${df.name}")
        } catch (e: Exception) {
            SessionLog.ev("diag", "journal de diagnostic impossible : ${e.message}")
        }
    }

    /** Ligne d'état toutes les 10 s : chaleur, batterie, latence des analyses, images perdues, lignes perdues. */
    private fun diagStatus() {
        val journal = Diag.journal ?: return
        try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            val status = if (android.os.Build.VERSION.SDK_INT >= 29) pm.currentThermalStatus else -1
            val headroom = if (android.os.Build.VERSION.SDK_INT >= 30) pm.getThermalHeadroom(10) else Float.NaN
            val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val tempC = (intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE).let { if (it == Int.MIN_VALUE) Double.NaN else it / 10.0 }
            val t = analysis?.takeTimingStats() ?: longArrayOf(0, -1, -1, 0)
            val cam = camera
            Diag.line(
                "S;${Diag.nowUs()};$status;${Diag.f(headroom, 3)};${batteryPercent()?.first ?: -1};${Diag.f(tempC, 1)};${currentMilliamps()};" +
                    "${t[0]};${t[1]};${t[2]};${cam?.captureFailures ?: -1};${cam?.buffersLost ?: -1};${t[3]};${journal.droppedCount}",
            )
        } catch (e: Exception) {
            Diag.line("S;${Diag.nowUs()};erreur ${e.javaClass.simpleName}")
        }
    }

    private fun stopDiagnostics() {
        val journal = Diag.journal
        Diag.journal = null
        journal?.close()
        diagFile?.let { if (it.exists()) exportJournal(it, remember = false) }
        camera2File?.let { if (it.exists()) exportJournal(it, remember = false) }
        diagFile = null
        camera2File = null
    }

    private fun teardownPipeline() {
        watchZoom = null
        dualWatch = null
        stopDiagnostics()
        sessionGravity?.stop()
        sessionGravity = null
        journalWriter?.let { w -> try { synchronized(w) { w.flush(); w.close() } } catch (_: Exception) {} }
        journalWriter = null
        journalFile?.let { exportJournal(it) }
        journalFile = null
        encoder?.stop()
        encoder = null
        witnessEncoder?.stop()
        witnessEncoder = null
        witnessRecorder?.release()
        witnessRecorder = null
        analysis?.release()
        analysis = null
        session?.release()
        session = null
        recorder?.release()
        recorder = null
        ring?.clear()
        ring = null
    }

    private fun fail(message: String) {
        // L'erreur va aussi au rapport : sans cela, une session qui ne démarre pas ne laisse aucune trace exploitable.
        SessionLog.ev("ERREUR", message)
        Trail.mark("ERREUR $message")
        _state.update { it.copy(phase = Phase.ERROR, message = message, clipActive = false) }
    }

    private companion object {
        const val STATS_EVERY = 30L

        /** Le téléobjectif vaut ×5 par rapport à l'objectif principal : c'est le zoom annoncé au cerveau, il ne change jamais. */
        const val OPTICAL_ZOOM = 5.0
        const val MIN_WATCH_ZOOM = 2f
        const val TELE_ZOOM = 5f
        /** Surveillance au plan large (double caméra ou zoom dynamique). Désactivée le 10/12/2026 : on reste au ×5. */
        const val WIDE_WATCH = false
        /** Zoom du plan large en double caméra quand l'aperçu est déjà à ×5. */
        const val DUAL_WATCH_DEFAULT = 3f
        /** Durée d'observation de l'essai double caméra avant de juger s'il marche. */
        const val DUAL_CHECK_MS = 120_000L
        /** Part minimale d'images du plan large où au moins une personne est repérée (le ×5 seul en voyait 41 % le 09/12). */
        const val DUAL_MIN_SEEN = 0.05f
        const val ZOOM_SETTLE_MS = 700L

        /** Débit du témoin large : il sert à compter les vagues, pas à être beau (≈ 3,6 Go par heure). */
        const val WITNESS_BITRATE = 8_000_000

        /** Au-delà de cette inclinaison (degrés), l'horizon est retouché entre deux clips. */
        const val HORIZON_TOLERANCE_DEG = 0.7f

        /** Avant de lancer, l'aperçu va de ×1 à ×5, pour viser à l'œil puis voir le cadre du tournage ; rien n'est enregistré. */
        const val PREVIEW_MAX_ZOOM = 5f
        const val SAFETY_PERIOD_MS = 5_000L

        // Espace : on coupe à 800 Mo (demandé), on prévient à 1,5 Go, on refuse de démarrer sous 1,5 Go.
        const val STOP_FREE_BYTES = 800L * 1024 * 1024
        const val WARN_FREE_BYTES = 1_500L * 1024 * 1024
        const val MIN_START_FREE_BYTES = 1_500L * 1024 * 1024
        const val STOP_BATTERY_PERCENT = 3
        const val SEVERE_LIMIT_MS = 600_000L
        const val FOLLOW_ANALYSIS_INTERVAL_MS = 250L
        const val REJECTS_MAX_BYTES = 1_500_000_000L
        const val ALERT_CHANNEL = "alertes"
        const val ALERT_ID = 2
    }
}
