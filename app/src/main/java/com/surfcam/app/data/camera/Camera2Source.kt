package com.surfcam.app.data.camera

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.DynamicRangeProfiles
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.MediaCodec
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.util.Size
import android.view.Surface
import com.surfcam.app.data.encoder.HevcEncoder
import com.surfcam.app.data.engine.Trail
import com.surfcam.app.domain.model.CaptureConfig
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/** Objectif choisi pour la session : le principal, ou le téléobjectif optique (changement = nouvelle session). */
enum class Lens { MAIN, TELE }

/** Ce que le téléphone sait faire, et la caméra retenue pour filmer. */
data class CameraProbe(
    val cameraId: String,
    /** Si non nul : objectif physique à utiliser à l'intérieur de la caméra logique [cameraId]. */
    val physicalId: String?,
    /** Objectif téléobjectif utilisable par bascule en cours de session (null si absent ou si le téléobjectif est déjà forcé). */
    val telePhysicalId: String?,
    val videoStreamUseCases: Boolean,
    /** Cadence maximale annoncée par l'objectif pour cette définition (peut être inférieure à 60). */
    val maxFpsAtSize: Int,
    val config: CaptureConfig,
    val fpsRange: Range<Int>,
    val sensorOrientation: Int,
    val minZoom: Float,
    val maxZoom: Float,
    /** Focale de l'objectif exprimée en pixels de l'image d'analyse, à zoom ×1 (sert à estimer la distance des surfeurs). */
    val focalPx1x: Float = 0f,
    /** Objectif principal (grand angle) de la même caméra logique, pour filmer le témoin large en même temps que le téléobjectif. */
    val widePhysicalId: String? = null,
    /** Double caméra : focale de l'objectif principal en pixels de l'image d'analyse, à ×1 (pour le champ du plan large). */
    val wideFocalPx1x: Float = 0f,
    /** Double caméra : plus grande image YUV 16:9 que l'objectif principal peut donner à l'analyse (le plan large y est recadré). */
    val wideAnalysisSize: Size? = null,
    /** État du HDR 10 bits en clair, pour l'écran d'infos. */
    val hdrText: String = "",
)

/**
 * Caméra arrière pilotée directement avec Camera2 : la 4K part vers l'encodeur, un aperçu léger vers l'écran.
 * Mise au point verrouillée à l'infini ; exposition et balance des blancs laissées converger puis verrouillées,
 * pour que les reflets de l'eau ne fassent pas varier l'image.
 */
class Camera2Source(context: Context) {

    interface Listener {
        fun onLockChanged(locked: Boolean)
        fun onLensInfo(text: String)
        fun onError(message: String)

        /**
         * Indicateur d'objectif affiché à l'écran : quel objectif fait réellement l'image et avec quel recadrage.
         * [ok] = true : vrai ×5 (tout le capteur du téléobjectif) ; false : ×10 recadré ou ×5 + zoom numérique ; null : autre.
         */
        fun onLensBadge(text: String, ok: Boolean?) = Unit

        /** Le flux d'analyse a été refusé par la caméra : la session continue sans lui. */
        fun onAnalysisUnavailable() = Unit

        /** Le téléphone refuse de filmer le témoin large en même temps : la session continue sans lui. [why] dit pourquoi. */
        fun onWitnessUnavailable(why: String) = Unit

        /** Le témoin large est bien filmé en même temps que le téléobjectif. */
        fun onWitnessActive() = Unit

        /** Double caméra refusée par le téléphone : la session doit repartir sans (analyse sur le téléobjectif ou zoom dynamique). */
        fun onDualRefused(why: String) = Unit

        /** Vrai tant que l'image vient entièrement d'un objectif (aucun recadrage numérique) ; sert à avertir à l'écran. */
        fun onZoomKind(optical: Boolean) = Unit

        /** Vrai tant que la stabilisation optique fonctionne ; faux si le téléphone ne l'applique pas. */
        fun onStabilization(active: Boolean) = Unit

        /** Réglages que le téléphone applique réellement (pose, sensibilité, mise au point), pour le diagnostic. */
        fun onCaptureInfo(text: String) = Unit

        /** Le téléphone refuse la session en HDR : à relancer en 8 bits (le HDR est désactivé pour la suite). */
        fun onHdrRefused() = Unit
    }

    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val thread = HandlerThread("camera2").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }

    private var characteristics: CameraCharacteristics? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    // Nul en mode aperçu seul (avant la session) : la caméra ne filme alors que vers l'écran.
    private var encoderSurface: Surface? = null
    private var previewSurface: Surface? = null
    private var analysisSurface: Surface? = null
    private var witnessSurface: Surface? = null
    private var widePhysicalId: String? = null
    private var analysisWide = false

    // Instrumentation : compteurs pour le journal de diagnostic, et rapport Camera2 écrit une fois par session.
    @Volatile
    var captureFailures = 0L
        private set
    @Volatile
    var buffersLost = 0L
        private set
    /** Fichier où écrire le rapport Camera2 de la session (null : pas de rapport). */
    @Volatile
    var reportFile: java.io.File? = null
    private var reportDone = false
    private var reportWideSize: Size? = null
    private var diagFrameCounter = 0L
    private var witnessConfirmed = false
    private var analysisDropped = false
    private var fpsRange: Range<Int>? = null
    private var listener: Listener? = null
    private var physicalId: String? = null

    // Bascule automatique sur le téléobjectif à partir de ×5 : la caméra ne le fait pas toute seule pour une app tierce.
    // Possible seulement à 30 i/s ou moins (le téléobjectif ne filme pas à 60 i/s) et si le téléobjectif n'est pas déjà forcé.
    private var telePhysicalId: String? = null
    /** Caméra ouverte et focale équivalente de l'objectif principal : pour l'indicateur d'objectif. */
    private var openedId: String? = null
    private var mainEquivMm = 0f
    /** Caméra logique (celle qui regroupe les objectifs) : sert à reconnaître un téléobjectif recadré. */
    private var logicalId: String? = null
    private var lastBadge = ""
    private var lastBadgeKey = ""
    private var teleSwitchAllowed = false
    private var teleActive = false
    private var lastLensSwitchMs = 0L
    private var useStreamUseCases = false
    private var retriedWithoutUseCases = false
    private var lastLensInfo = ""
    private var digitalAtTeleSinceMs = 0L

    private var zoom = 1f
    private var lastOptical: Boolean? = null
    private var tenBit = false

    @Volatile
    private var highQualityProcessing = true

    /** Vrai quand la sensibilité monte (peu de lumière) : on adoucit la netteté, qui sinon accentue le grain. */
    private var lowLight = false

    /** Traitement d'image au maximum (réduction de bruit, netteté) ou réglages rapides du téléphone, qui chauffent moins. */
    fun setHighQualityProcessing(on: Boolean) {
        handler.post {
            if (highQualityProcessing != on) {
                highQualityProcessing = on
                applyRequest()
            }
        }
    }
    private var hdrNote: String? = null
    private var lastInfoMs = 0L
    private val hdrPrefs = context.getSharedPreferences("camera", Context.MODE_PRIVATE)
    private var zoomOptical = true
    private var lensOk = true
    private var lastStabilized: Boolean? = null
    private var locked = false

    /** Mise au point : continue (défaut), sur un point touché, ou fixée à l'infini. */
    enum class FocusMode { AUTO, POINT, INFINITY }

    @Volatile
    var focusMode = FocusMode.AUTO
        private set
    private var focusRegion: android.hardware.camera2.params.MeteringRectangle? = null
    private var displayRotationDegrees = 90

    /** Met au point sur le point touché (coordonnées relatives 0 à 1 dans l'image affichée) et garde cette mise au point. */
    fun focusAt(nx: Float, ny: Float, rotationDegrees: Int) {
        handler.post {
            val chars = characteristics ?: return@post
            val active = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return@post
            val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            // Image affichée tournée de 180° par rapport au capteur selon le sens du téléphone.
            val flip = (sensorOrientation - rotationDegrees + 360) % 360 == 180
            val x = if (flip) 1f - nx else nx
            val y = if (flip) 1f - ny else ny
            val visibleW = active.width() / maxOf(1f, zoom)
            val visibleH = visibleW * 9f / 16f
            val px = active.centerX() - visibleW / 2f + x * visibleW
            val py = active.centerY() - visibleH / 2f + y * visibleH
            val half = (visibleW * 0.06f).toInt().coerceAtLeast(16)
            val left = (px.toInt() - half).coerceIn(active.left, active.right - 2 * half)
            val top = (py.toInt() - half).coerceIn(active.top, active.bottom - 2 * half)
            focusRegion = android.hardware.camera2.params.MeteringRectangle(left, top, 2 * half, 2 * half, 1000)
            focusMode = FocusMode.POINT
            applyRequest(triggerAf = true)
        }
    }

    @Volatile
    private var torch = false

    /** Allume ou éteint la LED du flash en continu (voyant d'enregistrement : quelques instants à intervalles réguliers). */
    fun setTorch(on: Boolean) {
        handler.post {
            if (torch != on) {
                torch = on
                applyRequest()
            }
        }
    }

    fun setFocusMode(mode: FocusMode) {
        handler.post {
            focusMode = mode
            if (mode != FocusMode.POINT) focusRegion = null
            applyRequest(triggerAf = false)
        }
    }

    /** Faux (défaut) : exposition et balance des blancs restent automatiques toute la session, comme l'appli vidéo du Pixel. */
    @Volatile
    var lockExposure = false
    private var lockPending = false
    private var framesSinceChange = 0
    private var closed = false

    /**
     * Vrai ×5 : sur le Pixel 10 Pro, le téléobjectif apparaît deux fois, comme l'objectif 4 (tout le capteur, champ ≈ 18°) et
     * comme l'objectif 6 (le centre du même capteur, champ ≈ 9°, un « ×10 »). Le plus long était pris d'office, donc le ×10.
     * Vrai : on écarte un objectif qui n'est que le recadrage d'un autre (même focale, capteur plus petit).
     */
    @Volatile
    var trueFive: Boolean = false

    /** Choisit la caméra, la définition et la cadence ; [maxFps] permet de retomber à 30 si 60 échoue. */
    fun probe(maxFps: Int, lens: Lens, hd: Boolean = false, hdr: Boolean = false, p720: Boolean = false): CameraProbe {
        var best: Pair<String, CameraCharacteristics>? = null
        var bestZoom = 0f
        for (id in manager.cameraIdList) {
            val c = manager.getCameraCharacteristics(id)
            if (c.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_BACK) continue
            val maxRatio = c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.upper ?: 1f
            if (maxRatio > bestZoom) {
                bestZoom = maxRatio
                best = id to c
            }
        }
        val (id, logical) = best ?: throw IllegalStateException("Aucune caméra arrière")

        // Téléobjectif : on cible l'objectif physique le plus long. Le zoom 5× de la caméra logique
        // n'est que numérique dans ce mode de capture, il ne bascule pas sur le téléobjectif.
        var cameraId = id
        var physical: String? = null
        var sizeChars = logical
        val mainEquiv = equivFocal(logical)
        mainEquivMm = mainEquiv
        logicalId = id
        val teles = logical.physicalCameraIds
            .mapNotNull { pid -> runCatching { pid to manager.getCameraCharacteristics(pid) }.getOrNull() }
            .filter { equivFocal(it.second) >= 2.5f * mainEquiv }
        fun focalOf(c: CameraCharacteristics) = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 0f
        fun sensorWidth(c: CameraCharacteristics) = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)?.width ?: 0f
        val teleCandidate = (if (trueFive) teles.filter { c ->
            teles.none { o -> o.first != c.first && kotlin.math.abs(focalOf(o.second) - focalOf(c.second)) < 0.05f && sensorWidth(o.second) > sensorWidth(c.second) * 1.2f }
        }.ifEmpty { teles } else teles).maxByOrNull { equivFocal(it.second) }
        if (lens == Lens.TELE) {
            val tele = teleCandidate ?: throw IllegalStateException("Pas de téléobjectif optique accessible sur ce téléphone")
            sizeChars = tele.second
            if (tele.first in manager.cameraIdList) cameraId = tele.first else physical = tele.first
        }
        // Réglages de contrôle (exposition, cadence) : ceux de la caméra réellement ouverte.
        val chars = if (cameraId == id) logical else sizeChars

        val map = sizeChars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: throw IllegalStateException("Caméra sans configuration de flux")
        val sizes = map.getOutputSizes(MediaCodec::class.java)
            ?: throw IllegalStateException("La caméra ne sait pas filmer vers l'encodeur")
        val size = if (p720) sizes.firstOrNull { it.width == 1280 && it.height == 720 } ?: pickSize(sizes, hd) else pickSize(sizes, hd)

        val minFrameNs = map.getOutputMinFrameDuration(MediaCodec::class.java, size)
        val sizeMaxFps = if (minFrameNs > 0) (1_000_000_000L / minFrameNs).toInt() else 30
        val ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.toList().orEmpty()
        val wantedFps = if (maxFps >= 60 && sizeMaxFps >= 59 && ranges.any { it.upper >= 60 }) 60 else 30
        val range = ranges.filter { it.upper == wantedFps }.let { r ->
            r.firstOrNull { it.lower == wantedFps } ?: r.maxByOrNull { it.lower }
        } ?: ranges.maxByOrNull { it.upper } ?: Range(30, 30)

        val fps = range.upper
        // Débits généreux : la mousse et l'eau en mouvement sont très détaillées, un débit juste donne une image molle et blocs.
        val bitrate = when {
            size.width >= 3840 && fps >= 60 -> 100_000_000
            size.width >= 3840 -> 80_000_000
            // 720p (option « place » : environ trois fois moins de Go par heure).
            size.width <= 1280 -> if (fps >= 60) 24_000_000 else 16_000_000
            // 1080p : débit relevé (l'écume et l'eau en mouvement sont très coûteuses à coder ; 32 Mb/s donnait des blocs).
            fps >= 60 -> 70_000_000
            else -> 50_000_000
        }
        val zoomRange = if (lens == Lens.TELE) null else chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
        val useCases = chars.get(CameraCharacteristics.SCALER_AVAILABLE_STREAM_USE_CASES)
        val videoUseCase = useCases?.contains(CameraMetadata.SCALER_AVAILABLE_STREAM_USE_CASES_VIDEO_RECORD.toLong()) == true
        characteristics = chars
        hdrNote = when {
            !hdr -> "désactivé dans les réglages"
            fps > 30 -> "indisponible à 60 i/s"
            else -> hdrUsable(chars)
        }
        tenBit = hdr && fps <= 30 && hdrNote == null
        val hdrText = if (tenBit) "actif (10 bits HLG)" else "inactif : ${hdrNote ?: "?"}"
        // Objectif principal de la même caméra logique : témoin large et, en double caméra, plan large qui détecte.
        val wide = if (lens == Lens.TELE && physical != null) logical.physicalCameraIds
            .mapNotNull { pid -> runCatching { pid to manager.getCameraCharacteristics(pid) }.getOrNull() }
            .filter { it.first != physical }
            .minByOrNull { kotlin.math.abs(equivFocal(it.second) - mainEquiv) } else null
        return CameraProbe(
            cameraId = cameraId,
            physicalId = physical,
            telePhysicalId = if (lens == Lens.MAIN) teleCandidate?.first else null,
            videoStreamUseCases = videoUseCase,
            maxFpsAtSize = sizeMaxFps,
            config = CaptureConfig(size.width, size.height, fps, bitrate, tenBit = tenBit),
            fpsRange = range,
            sensorOrientation = sizeChars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90,
            minZoom = maxOf(1f, zoomRange?.lower ?: 1f),
            // En 1080p le téléobjectif (≈ 12 Mpx utiles) permet un recadrage ×10 qui garde le détail natif ; en 4K il serait agrandi.
            maxZoom = minOf(zoomRange?.upper ?: 1f, if (hd) MAX_ZOOM_HD else MAX_ZOOM),
            hdrText = hdrText,
            widePhysicalId = wide?.first,
            wideFocalPx1x = wide?.let { equivFocal(it.second) / 36f * CaptureConfig.ANALYSIS_WIDTH } ?: 0f,
            wideAnalysisSize = wide?.second?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?.getOutputSizes(android.graphics.ImageFormat.YUV_420_888)
                ?.filter { it.width <= MAX_WIDE_ANALYSIS_WIDTH && kotlin.math.abs(it.width * 9 - it.height * 16) <= it.width / 50 }
                ?.maxByOrNull { it.width },
            // Focale de l'objectif qui fait réellement l'image (le téléobjectif en session) : avec celle de la caméra logique, le
            // cerveau croyait voir 70,7° de champ au lieu d'environ 15° et tournait le gimbal 4 à 5 fois trop (session du 12/11).
            focalPx1x = equivFocal(sizeChars) / 36f * CaptureConfig.ANALYSIS_WIDTH,
        )
    }

    @SuppressLint("MissingPermission")
    fun open(
        probe: CameraProbe,
        encoderSurface: Surface?,
        previewSurface: Surface?,
        analysisSurface: Surface?,
        zoom: Float,
        listener: Listener,
        witnessSurface: Surface? = null,
        /** Double caméra : l'image d'analyse vient de l'objectif principal (plan large), le film du téléobjectif. */
        analysisOnWide: Boolean = false,
    ) {
        this.witnessSurface = if (tenBit) null else witnessSurface
        this.analysisWide = analysisOnWide && !tenBit && probe.widePhysicalId != null
        this.widePhysicalId = probe.widePhysicalId
        this.reportWideSize = probe.wideAnalysisSize
        this.reportDone = false
        this.witnessConfirmed = false
        this.encoderSurface = encoderSurface
        this.previewSurface = previewSurface
        this.analysisSurface = analysisSurface
        this.analysisDropped = false
        this.fpsRange = probe.fpsRange
        this.physicalId = probe.physicalId
        this.telePhysicalId = probe.telePhysicalId
        this.openedId = probe.cameraId
        this.lastBadge = ""
        this.lastBadgeKey = ""
        // Zoom sans coupure : on ne recrée plus la session pour basculer sur le téléobjectif. Le rapport de zoom est posé sur la
        // caméra logique et c'est le téléphone qui passe lui-même d'un objectif à l'autre, sans couper l'image (comme l'appli
        // Appareil photo). L'objectif réellement actif reste écrit dans le rapport pour le vérifier.
        this.teleSwitchAllowed = SEAMLESS_ZOOM.not() && probe.telePhysicalId != null && probe.physicalId == null && probe.fpsRange.upper <= 30
        this.teleActive = false
        this.useStreamUseCases = probe.videoStreamUseCases
        this.retriedWithoutUseCases = false
        this.lastLensInfo = ""
        this.lastOptical = null
        this.lastStabilized = null
        this.lensOk = true
        this.listener = listener
        this.zoom = zoom
        if (teleSwitchAllowed && zoom >= TELEPHOTO_SWITCH) {
            // Ouverture déjà zoomée au-delà de ×5 : on part directement sur le téléobjectif.
            teleActive = true
            physicalId = telePhysicalId
        }
        closed = false
        Trail.mark("ouverture de la caméra ${probe.cameraId} physique=${physicalId ?: "-"}")
        manager.openCamera(
            probe.cameraId,
            object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (closed) {
                        camera.close()
                        return
                    }
                    device = camera
                    createSession()
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    device = null
                    if (!closed) listener.onError("Caméra déconnectée")
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    device = null
                    if (!closed) listener.onError("Erreur caméra ($error)")
                }
            },
            handler,
        )
    }

    /** Branche ou débranche l'aperçu : la session est recréée, l'encodeur garde la même surface. */
    fun setPreviewSurface(surface: Surface?) {
        handler.post {
            if (previewSurface === surface) return@post
            previewSurface = surface
            if (device != null && !closed) createSession()
        }
    }

    fun setZoom(ratio: Float) {
        handler.post {
            zoom = ratio
            // Hystérésis : on monte sur le télé à ×5, on ne redescend que sous ×4,6 ; et jamais deux changements en moins
            // d'une seconde et demie. Sans cela, un pincement qui hésite autour de ×5 recréerait la session en boucle.
            if (SEAMLESS_ZOOM && teleActive && ratio < TELEPHOTO_RELEASE && device != null && !closed) {
                // Téléobjectif forcé et on dézoome : retour à la caméra logique (zoom continu).
                teleActive = false
                physicalId = null
                lastLensSwitchMs = android.os.SystemClock.elapsedRealtime()
                unlock()
                createSession()
                return@post
            }
            val wantTele = teleSwitchAllowed && (if (teleActive) ratio >= TELEPHOTO_RELEASE else ratio >= TELEPHOTO_SWITCH)
            val now = android.os.SystemClock.elapsedRealtime()
            if (wantTele != teleActive && device != null && !closed && now - lastLensSwitchMs >= MIN_SWITCH_GAP_MS) {
                // On change d'objectif : la session est recréée (coupure d'une fraction de seconde), l'exposition est à refaire.
                lastLensSwitchMs = now
                teleActive = wantTele
                physicalId = if (wantTele) telePhysicalId else null
                unlock()
                createSession()
            } else {
                // Changement d'objectif refusé (trop rapproché du précédent) : sans nouvel essai, on resterait en zoom
                // numérique sur l'objectif principal alors qu'on a demandé ×5. On réessaie dès que le délai est écoulé.
                if (wantTele != teleActive && !closed) {
                    handler.postDelayed({ if (!closed && zoom == ratio) setZoom(ratio) }, MIN_SWITCH_GAP_MS - (now - lastLensSwitchMs) + 50)
                }
                applyRequest()
            }
        }
    }

    /** Relâche puis refait converger l'exposition et la balance des blancs (changement de lumière). */
    fun relock() {
        handler.post {
            unlock()
            applyRequest()
        }
    }

    fun stop() {
        closed = true
        handler.post {
            try {
                session?.stopRepeating()
            } catch (_: Exception) {
            }
            session?.close()
            session = null
            device?.close()
            device = null
        }
    }

    fun release() {
        stop()
        thread.quitSafely()
    }

    /** Ferme la caméra et attend que ce soit fait : indispensable avant de la rouvrir aussitôt après. */
    fun releaseBlocking() {
        closed = true
        val done = CountDownLatch(1)
        handler.post {
            try {
                session?.stopRepeating()
            } catch (_: Exception) {
            }
            session?.close()
            session = null
            device?.close()
            device = null
            done.countDown()
        }
        done.await(1, TimeUnit.SECONDS)
        thread.quitSafely()
    }

    private fun unlock() {
        locked = false
        lockPending = false
        framesSinceChange = 0
        listener?.onLockChanged(false)
    }

    private fun createSession() {
        val camera = device ?: return
        Trail.mark("création de la session (HDR=$tenBit, aperçu=${previewSurface != null}, analyse=${analysisSurface != null})")
        session?.close()
        session = null
        val outputs = mutableListOf<OutputConfiguration>()
        encoderSurface?.let { outputs += output(it, CameraMetadata.SCALER_AVAILABLE_STREAM_USE_CASES_VIDEO_RECORD) }
        previewSurface?.let { outputs += output(it, CameraMetadata.SCALER_AVAILABLE_STREAM_USE_CASES_PREVIEW) }
        analysisSurface?.let { outputs += output(it, CameraMetadata.SCALER_AVAILABLE_STREAM_USE_CASES_PREVIEW, if (analysisWide) widePhysicalId else null) }
        // Témoin large : un second film, pris par l'objectif principal de la même caméra pendant que le téléobjectif filme.
        val witness = witnessSurface
        val wide = widePhysicalId
        if (witness != null && wide != null) outputs += output(witness, CameraMetadata.SCALER_AVAILABLE_STREAM_USE_CASES_VIDEO_RECORD, wide)
        else if (witness != null) dropWitness("pas d'objectif principal séparé dans cette caméra")
        if (outputs.isEmpty()) return
        try {
            val config = SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    outputs,
                    executor,
                    object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(configured: CameraCaptureSession) {
                            if (closed) {
                                configured.close()
                                return
                            }
                            session = configured
                            Trail.mark("session configurée")
                            if (witnessSurface != null && !witnessConfirmed) {
                                witnessConfirmed = true
                                listener?.onWitnessActive()
                            }
                            unlock()
                            applyRequest()
                            scheduleReport()
                        }

                        override fun onConfigureFailed(failed: CameraCaptureSession) {
                            if (closed) return
                            Trail.mark("configuration refusée (HDR=$tenBit)")
                            if (witnessSurface != null) {
                                dropWitness("configuration à deux objectifs refusée par la caméra")
                                createSession()
                            } else if (analysisWide) {
                                listener?.onDualRefused("configuration plan large + téléobjectif refusée par la caméra")
                            } else if (tenBit) {
                                // Le téléphone refuse le HDR avec ces flux : on le coupe pour les prochaines sessions.
                                hdrPrefs.edit().putBoolean(HDR_BROKEN_KEY, true).apply()
                                listener?.onHdrRefused()
                            } else if (useStreamUseCases && !retriedWithoutUseCases) {
                                // Certaines combinaisons refusent les cas d'usage de flux : on réessaie sans.
                                retriedWithoutUseCases = true
                                useStreamUseCases = false
                                createSession()
                            } else if (analysisSurface != null && !analysisDropped) {
                                // Quatre flux de trop pour ce téléphone : on garde la 4K et l'aperçu, sans l'analyse.
                                analysisDropped = true
                                analysisSurface = null
                                listener?.onAnalysisUnavailable()
                                createSession()
                            } else {
                                listener?.onError("Configuration de la caméra refusée")
                            }
                        }
                    },
                )
            // Le témoin large est le premier sacrifié : si le téléphone n'accepte pas deux objectifs à la fois, on le retire
            // avant de toucher à l'analyse ou au film principal.
            if (witnessSurface != null && widePhysicalId != null) {
                val supported = try { camera.isSessionConfigurationSupported(config) } catch (_: Exception) { true }
                if (!supported) {
                    dropWitness("le téléphone n'accepte pas l'objectif principal et le téléobjectif en même temps")
                    createSession()
                    return
                }
            }
            if (analysisWide) {
                val supported = try { camera.isSessionConfigurationSupported(config) } catch (_: Exception) { true }
                if (!supported) {
                    listener?.onDualRefused("le téléphone n'accepte pas l'analyse sur l'objectif principal pendant que le téléobjectif filme")
                    return
                }
            }
            camera.createCaptureSession(config)
        } catch (e: Exception) {
            // Refus immédiat de la configuration : si le témoin large en fait partie, on le retire et on recommence sans lui.
            if (witnessSurface != null) {
                dropWitness("configuration à deux objectifs refusée (${e.javaClass.simpleName})")
                createSession()
                return
            }
            if (analysisWide) {
                listener?.onDualRefused("configuration plan large + téléobjectif refusée (${e.javaClass.simpleName})")
                return
            }
            listener?.onError("Session caméra impossible : ${e.message}")
        }
    }

    private fun applyRequest(triggerAf: Boolean = false) {
        val camera = device ?: return
        val current = session ?: return
        val chars = characteristics ?: return
        val encoder = encoderSurface
        if (encoder == null && previewSurface == null) return
        try {
            val template = if (encoder != null) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW
            val builder = camera.createCaptureRequest(template)
            encoder?.let { builder.addTarget(it) }
            previewSurface?.let { builder.addTarget(it) }
            analysisSurface?.let { builder.addTarget(it) }
            witnessSurface?.let { builder.addTarget(it) }
            fpsRange?.let { builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }

            val afModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()
            val region = focusRegion
            when {
                focusMode == FocusMode.INFINITY || afModes.isEmpty() -> {
                    builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                    builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, 0f)
                }
                focusMode == FocusMode.POINT && region != null && afModes.contains(CaptureRequest.CONTROL_AF_MODE_AUTO) -> {
                    builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                    builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(region))
                    builder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(region))
                }
                afModes.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO) ->
                    builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                else -> builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            }
            if (triggerAf && focusMode == FocusMode.POINT) {
                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
                current.capture(builder.build(), captureCallback, handler)
                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
            }

            // Stabilisation électronique coupée (elle recadre l'image et déformerait le cadrage), mais stabilisation optique
            // activée : elle ne recadre pas et amortit les secousses du vent, surtout au téléobjectif.
            if (supports(chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES), CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)) {
                builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
            }
            val ois = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
            if (supports(ois, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)) {
                builder.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
            }

            if (torch && characteristics?.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true) {
                builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
            }

            // Traitement d'image au meilleur niveau : moins de bruit, plus de netteté, ombrages et franges de couleur corrigés.
            // À 60 i/s le téléphone n'a pas le temps de tout faire : on garde alors ses réglages rapides.
            if ((fpsRange?.upper ?: 30) <= 30 && highQualityProcessing) {
                fun best(key: CaptureRequest.Key<Int>, available: CameraCharacteristics.Key<IntArray>, mode: Int) {
                    if (supports(chars.get(available), mode)) builder.set(key, mode)
                }
                best(CaptureRequest.NOISE_REDUCTION_MODE, CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES, CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY)
                // Netteté maximale en bonne lumière ; à forte sensibilité elle accentue le grain, on la réduit.
                best(
                    CaptureRequest.EDGE_MODE, CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES,
                    if (lowLight) CaptureRequest.EDGE_MODE_FAST else CaptureRequest.EDGE_MODE_HIGH_QUALITY,
                )
                best(CaptureRequest.SHADING_MODE, CameraCharacteristics.SHADING_AVAILABLE_MODES, CaptureRequest.SHADING_MODE_HIGH_QUALITY)
                best(CaptureRequest.HOT_PIXEL_MODE, CameraCharacteristics.HOT_PIXEL_AVAILABLE_HOT_PIXEL_MODES, CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY)
                best(CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE, CameraCharacteristics.COLOR_CORRECTION_AVAILABLE_ABERRATION_MODES, CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY)
            }

            // Sur le téléobjectif (déjà ×5 par rapport à l'objectif principal), seul l'excédent est du zoom numérique.
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, if (teleActive) maxOf(1f, zoom / TELEPHOTO_SWITCH) else zoom)
            zoomOptical = if (teleActive) zoom <= TELEPHOTO_SWITCH + 0.01f else zoom <= 1.01f
            emitOptical()

            if (locked) {
                if (chars.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE) == true) {
                    builder.set(CaptureRequest.CONTROL_AE_LOCK, true)
                }
                if (chars.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE) == true) {
                    builder.set(CaptureRequest.CONTROL_AWB_LOCK, true)
                }
            }
            current.setRepeatingRequest(builder.build(), captureCallback, handler)
        } catch (e: Exception) {
            if (!closed) listener?.onError("Requête caméra impossible : ${e.message}")
        }
    }

    private fun chars(): CameraCharacteristics? = characteristics

    /** Renvoie null si le HDR 10 bits est possible, sinon la raison en français. */
    private fun hdrUsable(chars: CameraCharacteristics): String? {
        if (android.os.Build.VERSION.SDK_INT < 33) return "Android trop ancien"
        if (hdrPrefs.getBoolean(HDR_BROKEN_KEY, false)) return "refusé par le téléphone lors d'un essai précédent"
        if (!HevcEncoder.supportsMain10()) return "encodeur H.265 sans 10 bits"
        val profiles = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES) ?: return "la caméra n'annonce aucun profil HDR"
        if (!profiles.supportedProfiles.contains(DynamicRangeProfiles.HLG10)) return "profil HLG10 absent"
        // En HDR tous les flux sont en HLG10 : l'analyse doit alors pouvoir sortir en P010 (YUV 10 bits), à la taille voulue.
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return "flux de la caméra inconnus"
        val p010 = map.getOutputSizes(android.graphics.ImageFormat.YCBCR_P010)
        if (p010 == null || p010.none { it.width == CaptureConfig.ANALYSIS_WIDTH && it.height == CaptureConfig.ANALYSIS_HEIGHT }) {
            return "l'analyse ne peut pas sortir en 10 bits (P010)"
        }
        return null
    }

    private fun supports(available: IntArray?, mode: Int): Boolean = available?.contains(mode) == true

    /** Rapport Camera2 (interrogation seulement), 3 s après la mise en route de la session, une fois par session. */
    private fun scheduleReport() {
        val file = reportFile ?: return
        if (reportDone) return
        reportDone = true
        handler.postDelayed({
            val dev = device ?: return@postDelayed
            if (closed) return@postDelayed
            val current = "film=${encoderSurface != null} écran=${previewSurface != null} analyse=${if (analysisSurface == null) "aucune" else if (analysisWide) "objectif principal $widePhysicalId" else "téléobjectif"}" +
                " témoin=${witnessSurface != null} HDR=$tenBit objectif=${physicalId ?: "logique"} principal=${widePhysicalId ?: "-"} cas_d_usage=$useStreamUseCases"
            try {
                Camera2Report.write(file, manager, dev, physicalId, widePhysicalId, reportWideSize, current, executor)
                com.surfcam.app.data.engine.SessionLog.ev("camera2", "rapport Camera2 écrit : ${file.name}")
            } catch (t: Throwable) {
                com.surfcam.app.data.engine.SessionLog.ev("camera2", "rapport Camera2 impossible : ${t.javaClass.simpleName} ${t.message}")
            }
        }, 3_000)
    }

    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: android.hardware.camera2.CaptureFailure) {
            captureFailures++
            com.surfcam.app.data.engine.Diag.line("K;${com.surfcam.app.data.engine.Diag.nowUs()};echec_capture;image ${failure.frameNumber} raison ${failure.reason}${if (failure.wasImageCaptured()) " (image prise)" else ""}")
        }

        override fun onCaptureBufferLost(session: CameraCaptureSession, request: CaptureRequest, target: Surface, frameNumber: Long) {
            buffersLost++
            val which = when (target) {
                encoderSurface -> "film"
                previewSurface -> "écran"
                analysisSurface -> "analyse"
                witnessSurface -> "témoin"
                else -> "autre"
            }
            com.surfcam.app.data.engine.Diag.line("K;${com.surfcam.app.data.engine.Diag.nowUs()};tampon_perdu;$which image $frameNumber")
        }

        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult,
        ) {
            if (com.surfcam.app.data.engine.Diag.on && ++diagFrameCounter % 5 == 0L) {
                com.surfcam.app.data.engine.Diag.line(
                    "X;${(result.get(CaptureResult.SENSOR_TIMESTAMP) ?: 0L) / 1_000};${result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: -1};" +
                        "${result.get(CaptureResult.SENSOR_SENSITIVITY) ?: -1};${result.frameNumber}",
                )
            }
            reportLens(result)
            if (!lockExposure || locked || lockPending) return
            framesSinceChange++
            val aeState = result.get(CaptureResult.CONTROL_AE_STATE)
            val converged = aeState == null ||
                aeState == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                aeState == CaptureResult.CONTROL_AE_STATE_LOCKED
            // Convergence normale, ou verrouillage forcé si la lumière faible empêche d'y arriver.
            if ((framesSinceChange >= CONVERGENCE_FRAMES && converged) || framesSinceChange >= MAX_CONVERGENCE_FRAMES) {
                lockPending = true
                handler.post {
                    if (closed) return@post
                    locked = true
                    lockPending = false
                    applyRequest()
                    listener?.onLockChanged(true)
                }
            }
        }
    }

    private fun dropWitness(why: String) {
        if (witnessSurface == null) return
        witnessSurface = null
        listener?.onWitnessUnavailable(why)
    }

    private fun output(surface: Surface, streamUseCase: Int, physicalOverride: String? = null): OutputConfiguration =
        OutputConfiguration(surface).also {
            (physicalOverride ?: physicalId)?.let { id -> it.setPhysicalCameraId(id) }
            if (useStreamUseCases) it.setStreamUseCase(streamUseCase.toLong())
            // Le téléphone ne mélange pas HDR et SDR dans une même session : tous les flux passent en HLG10.
            if (tenBit) it.setDynamicRangeProfile(DynamicRangeProfiles.HLG10)
        }

    /** Avertit l'écran dès que l'image n'est plus entièrement optique : zoom au-delà de l'objectif, ou mauvais objectif actif. */
    private fun emitOptical() {
        val optical = zoomOptical && lensOk
        if (optical != lastOptical) {
            lastOptical = optical
            listener?.onZoomKind(optical)
        }
    }

    /** Remonte l'objectif réellement utilisé, pour vérifier à l'écran que le zoom est bien optique. */
    private fun reportLens(result: TotalCaptureResult) {
        val nowMs = android.os.SystemClock.elapsedRealtime()
        if (nowMs - lastInfoMs >= 1_000) {
            lastInfoMs = nowMs
            val exposureNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
            val focus = result.get(CaptureResult.LENS_FOCUS_DISTANCE)
            val af = when (result.get(CaptureResult.CONTROL_AF_STATE)) {
                CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED, CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED -> "net"
                CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN, CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN -> "en recherche"
                CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED -> "pas net"
                CaptureResult.CONTROL_AF_STATE_PASSIVE_UNFOCUSED -> "flou"
                CaptureResult.CONTROL_AF_STATE_INACTIVE -> "AF inactif"
                else -> "?"
            }
            // Bascule en mode faible lumière avec une marge (entrée à ISO 500, sortie sous 300) pour ne pas osciller.
            if (iso != null) {
                val next = if (lowLight) iso > 300 else iso >= 500
                if (next != lowLight) {
                    lowLight = next
                    applyRequest()
                }
            }
            val text = buildString {
                if (exposureNs != null && exposureNs > 0) append("pose 1/").append((1_000_000_000L / exposureNs).coerceAtLeast(1)).append(" s")
                if (iso != null) append(" · ISO ").append(iso).append(if (lowLight) " (faible lumière)" else "")
                if (focus != null) append(" · mise au point ").append(if (focus < 0.01f) "infini" else "%.1f m".format(1f / focus))
                append(" · ").append(af)
                // Modes réellement appliqués par le téléphone (il peut ignorer une demande) : réduction de bruit et netteté.
                fun mode(v: Int?) = when (v) { 0 -> "aucun"; 1 -> "rapide"; 2 -> "max"; 3 -> "minimal"; 4 -> "ZSL"; else -> "?" }
                append("\nTraitement : bruit ").append(mode(result.get(CaptureResult.NOISE_REDUCTION_MODE)))
                append(" · netteté ").append(mode(result.get(CaptureResult.EDGE_MODE)))
            }
            listener?.onCaptureInfo(text)
        }
        val active = result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
        // Téléobjectif demandé mais autre objectif actif : on est en train de recadrer l'objectif principal.
        val tele = telePhysicalId
        // Garantie du téléobjectif optique : en zoom continu, si le téléphone reste sur l'objectif principal (recadrage
        // numérique) plus d'une seconde alors qu'on demande ×5 ou plus, on ouvre directement le téléobjectif.
        if (SEAMLESS_ZOOM && !teleActive && tele != null && zoom >= TELEPHOTO_SWITCH - 0.05f) {
            val nowMs = android.os.SystemClock.elapsedRealtime()
            if (active == tele) {
                digitalAtTeleSinceMs = 0L
            } else {
                if (digitalAtTeleSinceMs == 0L) digitalAtTeleSinceMs = nowMs
                if (nowMs - digitalAtTeleSinceMs > 1_000L && !closed && device != null) {
                    digitalAtTeleSinceMs = 0L
                    com.surfcam.app.data.engine.SessionLog.ev("objectif", "×5 demandé mais objectif actif $active (numérique) : ouverture forcée du téléobjectif optique $tele")
                    handler.post {
                        teleActive = true
                        physicalId = tele
                        lastLensSwitchMs = android.os.SystemClock.elapsedRealtime()
                        unlock()
                        createSession()
                    }
                }
            }
        } else {
            digitalAtTeleSinceMs = 0L
        }
        // Téléobjectif imposé pour toute la session (tournage) : l'objectif réellement actif doit être celui demandé.
        val forced = if (tele == null) physicalId else null
        val ok = !(teleActive && active != null && tele != null && active != tele) && !(forced != null && active != null && active != forced)
        if (SEAMLESS_ZOOM && !teleActive) {
            // Zoom continu : optique seulement à ×1 sur le principal ou à ×5 quand le téléphone est réellement sur le télé.
            val nowOptical = zoom <= 1.01f || (tele != null && active == tele && kotlin.math.abs(zoom - TELEPHOTO_SWITCH) < 0.06f)
            if (nowOptical != zoomOptical) {
                zoomOptical = nowOptical
                emitOptical()
            }
        }
        if (ok != lensOk) {
            lensOk = ok
            emitOptical()
        }
        val ois = chars()?.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
        val supported = supports(ois, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
        val mode = result.get(CaptureResult.LENS_OPTICAL_STABILIZATION_MODE)
        val stabilized = supported && (mode == null || mode == CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
        if (stabilized != lastStabilized) {
            lastStabilized = stabilized
            listener?.onStabilization(stabilized)
        }
        val focal = result.get(CaptureResult.LENS_FOCAL_LENGTH)
        val text = buildString {
            append("objectif ").append(active ?: physicalId ?: "unique")
            if (focal != null) append(" · ").append("%.1f".format(focal)).append(" mm")
        }
        if (text != lastLensInfo) {
            lastLensInfo = text
            listener?.onLensInfo(text)
        }
        lensBadge(active)
    }

    /** Focale équivalente 24x36 : permet de comparer les objectifs entre eux. */
    /**
     * Indicateur d'objectif (essai du 16/12 : « je suis bien plus zoomé que Google Caméra ») : dit à l'écran si l'image vient
     * du vrai ×5 (tout le capteur du téléobjectif, champ ≈ 18°), du ×10 recadré (moitié centrale du capteur, ≈ 9°) ou d'un zoom
     * numérique. Calculé à partir de l'objectif réellement actif renvoyé par le téléphone, pas de ce qu'on a demandé.
     */
    private fun lensBadge(active: String?) {
        val id = active ?: physicalId ?: openedId ?: return
        // Recalculé seulement quand l'objectif ou le zoom change (pas à chaque image).
        val key = "$id/$zoom/$teleActive/$physicalId"
        if (key == lastBadgeKey) return
        lastBadgeKey = key
        val c = runCatching { manager.getCameraCharacteristics(id) }.getOrNull() ?: return
        val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return
        val width = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)?.width ?: return
        if (focal <= 0f || width <= 0f || mainEquivMm <= 0f) return
        val equiv = focal * 36f / width
        val isTele = equiv >= 2.5f * mainEquivMm
        // Part numérique réellement appliquée sur cet objectif.
        val digital = when {
            teleActive -> maxOf(1f, zoom / TELEPHOTO_SWITCH)
            physicalId != null || (openedId != null && id == openedId && isTele) -> zoom
            isTele -> zoom / TELEPHOTO_SWITCH // zoom continu sur la caméra logique : le téléphone compte le télé pour ×5
            else -> zoom
        }.coerceAtLeast(1f)
        // Téléobjectif recadré : un autre objectif a la même focale et un capteur nettement plus large (sur ce Pixel, 6 contre 4).
        val cropped = isTele && runCatching { (logicalId ?: openedId)?.let { manager.getCameraCharacteristics(it) } }.getOrNull()
            ?.physicalCameraIds.orEmpty().any { o ->
                o != id && runCatching { manager.getCameraCharacteristics(o) }.getOrNull()?.let { oc ->
                    val of = oc.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 0f
                    val ow = oc.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)?.width ?: 0f
                    kotlin.math.abs(of - focal) < 0.05f && ow > width * 1.2f
                } == true
            }
        val fov = Math.toDegrees(2.0 * kotlin.math.atan(width / 2.0 / focal / digital)).toFloat()
        val digitalText = if (digital > 1.05f) " + numérique ×%.1f".format(digital).replace('.', ',') else ""
        val (text, ok) = when {
            isTele && cropped -> "×10 RECADRÉ$digitalText · %.0f°".format(fov) to false
            isTele -> (if (digital > 1.05f) "×5$digitalText · %.0f°".format(fov) else "VRAI ×5 · %.0f°".format(fov)) to (digital <= 1.05f)
            else -> "objectif $id ×%.1f · %.0f°".format(equiv / mainEquivMm * digital, fov).replace('.', ',') to null
        }
        if (text == lastBadge) return
        lastBadge = text
        com.surfcam.app.data.engine.SessionLog.ev("objectif", "indicateur à l'écran : $text (objectif $id)")
        listener?.onLensBadge(text, ok)
    }

    private fun equivFocal(c: CameraCharacteristics): Float {
        val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return 0f
        val width = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)?.width ?: return 0f
        return if (width > 0f) focal * 36f / width else 0f
    }

    private fun pickSize(sizes: Array<Size>, hd: Boolean): Size {
        if (hd) {
            sizes.firstOrNull { it.width == 1920 && it.height == 1080 }?.let { return it }
            val widescreen = sizes.filter { it.width * 9 == it.height * 16 && it.width <= 1920 }
            widescreen.maxByOrNull { it.width * it.height }?.let { return it }
        }
        sizes.firstOrNull { it.width == 3840 && it.height == 2160 }?.let { return it }
        val widescreen = sizes.filter { it.width * 9 == it.height * 16 }
        return (widescreen.ifEmpty { sizes.toList() }).maxBy { it.width * it.height }
    }

    private companion object {
        // Environ deux secondes de convergence avant de verrouiller.
        const val CONVERGENCE_FRAMES = 90

        // Zoom maximal proposé (au-delà, l'image n'est plus que du recadrage numérique) et seuil du téléobjectif.
        // ×5 = le téléobjectif optique : au-delà, ce ne serait que du zoom numérique (image molle et pixelisée).
        const val MAX_ZOOM = 5f
        const val MAX_ZOOM_HD = 10f
        /** Vrai : zoom continu sur la caméra logique (pas de recréation de session, donc pas de coupure). */
        const val SEAMLESS_ZOOM = true
        /** Plan large : au plus 4K de large (au-delà, la mémoire et la chaleur ne valent plus le gain de détail). */
        const val MAX_WIDE_ANALYSIS_WIDTH = 4032
        const val TELEPHOTO_SWITCH = 5f
        const val TELEPHOTO_RELEASE = 4.6f
        const val MIN_SWITCH_GAP_MS = 1_500L
        const val HDR_BROKEN_KEY = "hdr_broken"

        // Au plus environ quatre à huit secondes d'attente, selon la cadence.
        const val MAX_CONVERGENCE_FRAMES = 240
    }
}
