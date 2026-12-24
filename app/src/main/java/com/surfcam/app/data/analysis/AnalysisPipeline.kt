package com.surfcam.app.data.analysis

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean
import android.view.Surface
import com.surfcam.app.domain.clip.ClipAction
import com.surfcam.app.domain.clip.ClipPlanner
import com.surfcam.app.domain.detection.ClockOffsetEstimator
import com.surfcam.app.domain.detection.FrameThrottle
import com.surfcam.app.domain.detection.Letterbox
import com.surfcam.app.domain.model.CaptureConfig
import com.surfcam.app.domain.tracking.SurferTracker
import com.surfcam.app.domain.tracking.RideStats
import com.surfcam.app.domain.tracking.TrackerConfig
import com.surfcam.app.domain.tracking.WaveConfig
import com.surfcam.app.domain.tracking.WaveEvent
import com.surfcam.app.domain.tracking.WaveDetector

/** Un surfeur suivi, en coordonnées relatives (0 à 1) de l'image d'analyse, pour dessiner son cadre. */
data class OverlayBox(val left: Float, val top: Float, val right: Float, val bottom: Float, val id: Int, val riding: Boolean, val marked: Boolean = false)

data class AnalysisSnapshot(
    val boxes: List<OverlayBox>,
    val inferenceMs: Long,
    val riding: Boolean,
    val recording: Boolean,
    /** Nombre d'images analysées depuis le début de la session. */
    val frames: Int = 0,
    /** Personnes trouvées par le modèle sur la dernière image, avant le suivi. */
    val personsInFrame: Int = 0,
    val bestConfidence: Float = 0f,
    /** Vignette de ce que le modèle voit (rafraîchie environ une fois par seconde), pour le diagnostic. */
    val thumbnail: Bitmap? = null,
    /** Écart mesuré entre l'horloge des images d'analyse et celle de la vidéo, en millisecondes (diagnostic). */
    val clockOffsetMs: Long = 0,
    /** Instant de l'image analysée, dans l'horloge d'analyse (microsecondes). */
    val timestampUs: Long = 0,
    /** Tache de la couleur du manchon trouvée dans toute l'image (recherche en zoom large) : x, y (0 à 1) et densité ; -1 si aucune. */
    val blobX: Float = -1f,
    val blobY: Float = -1f,
    val blobCount: Int = 0,
    /** Plus grande vitesse, en longueurs de corps par seconde, d'une personne déjà vue à l'image précédente (0 si tout le monde est immobile). */
    val maxSpeedBodyPerSec: Float = 0f,
    /** Modèle qui a analysé cette image (« YOLO26s »…). */
    val model: String = "",
)

/**
 * Chaîne d'analyse : une image réduite (1280×720) sort de la caméra, passe dans le modèle, puis dans le suivi,
 * la détection de vague et le planificateur de clips. Tourne sur son propre thread, en ne gardant que l'image la
 * plus récente : si le modèle est lent, des images sont sautées, jamais empilées. Chaque image est refermée
 * dans tous les cas pour ne pas bloquer la caméra.
 */
class AnalysisPipeline(
    private val context: Context,
    private val listener: Listener,
    waveConfig: WaveConfig = WaveConfig(),
    /** HDR 10 bits : l'image d'analyse arrive alors au format P010 (le seul compatible avec un flux HDR). */
    private val tenBit: Boolean = false,
    /**
     * Double caméra : image reçue de l'objectif principal (plan large, grande définition) et zoom de surveillance. On en
     * analyse la zone centrale correspondant à ce zoom, mise aux dimensions habituelles de l'image d'analyse. Null : l'image
     * reçue est déjà l'image d'analyse.
     */
    private val wideSource: Pair<android.util.Size, Float>? = null,
    /** Modèle(s) de détection : un seul, ou un précis pour guetter et un rapide pendant les vagues. */
    private val detectorMode: com.surfcam.app.data.engine.DetectorMode = com.surfcam.app.data.engine.DetectorMode.LEGACY,
) {
    interface Listener {
        fun onClipAction(action: ClipAction)
        fun onSnapshot(snapshot: AnalysisSnapshot)

        /** Un clip va être rejeté : les mesures de la vague qui n'en était peut-être pas une (pour pouvoir la récupérer et apprendre). */
        fun onRejectStats(stats: RideStats?) {}

        /** Message sur l'état de l'analyse ; null quand tout va bien. */
        fun onStatus(message: String?)

        /** Nombre d'images reçues de la caméra jusqu'ici, même si elles n'ont pas pu être analysées. */
        fun onReceived(count: Int)

        /** Instant de la dernière image vidéo encodée, dans l'horloge de la vidéo (pour recaler l'horloge d'analyse). */
        fun newestEncodedPtsUs(): Long?

        /** Une vague vient de se terminer : ses caractéristiques, pour l'apprentissage. */
        fun onRide(stats: RideStats)

        /** Décision du nouveau cerveau pour cette image (ordre de gimbal, zoom, état du pilote). */
        fun onBrain(output: com.surfcam.core.BrainOutput) {}
    }

    /** Nouveau cerveau (:core). Quand il est présent, il remplace l'ancien suivi, la détection de vague et le planificateur. */
    @Volatile
    var brain: com.surfcam.core.SurfBrain? = null

    /** Récit de la détection pour le rapport (personnes, « croit voir », oui/non). */
    val narrator = DetectionNarrator()

    /** Cap de la caméra (degrés) à un instant donné de l'horloge des images (µs) : gyroscope horodaté. */
    @Volatile
    var headingAt: ((Long) -> Double?)? = null
    private var lastKnownHeading = 0.0

    /** Champ horizontal (degrés) et zoom de l'image analysée en ce moment. */
    @Volatile
    var opticsProvider: (() -> Pair<Double, Double>?)? = null

    /** Journal de capteurs de la session (une ligne par image analysée) ; null = pas de journal. */
    @Volatile
    var journal: java.io.Writer? = null

    // Deux fils distincts : l'un ne fait que prélever et rendre les images de la caméra (rapide, quelques ms), l'autre
    // exécute le modèle (lent, environ 0,3 s). Garder une image pendant l'analyse bloquerait la caméra entière.
    private val readerThread = HandlerThread("analysis-reader").apply { start() }
    private val readerHandler = Handler(readerThread.looper)
    private val inferenceThread = HandlerThread("analysis-inference").apply { start() }
    private val inferenceHandler = Handler(inferenceThread.looper)
    private val reader = ImageReader.newInstance(
        wideSource?.first?.width ?: WIDTH, wideSource?.first?.height ?: HEIGHT,
        if (tenBit) ImageFormat.YCBCR_P010 else ImageFormat.YUV_420_888, 4,
    )

    /** Vrai tant que le modèle lit le tenseur d'entrée : on ne le réécrit pas avant la fin de l'analyse. */
    private val busy = AtomicBoolean(false)

    // Instrumentation (journal de diagnostic) : latence capture → fin du cerveau, et plus grand écart entre deux images analysées.
    private val latencyLock = Any()
    private val latenciesMs = ArrayList<Long>()
    private var maxGapMs = 0L
    private var lastAnalysedCaptureUs = 0L

    /** Rend puis remet à zéro les mesures depuis le dernier appel : nombre d'analyses, latence p50 et p95 (ms), écart maximal (ms). */
    fun takeTimingStats(): LongArray = synchronized(latencyLock) {
        val sorted = latenciesMs.sorted()
        fun pct(p: Double) = if (sorted.isEmpty()) -1L else sorted[((sorted.size - 1) * p).toInt()]
        val r = longArrayOf(sorted.size.toLong(), pct(0.5), pct(0.95), maxGapMs)
        latenciesMs.clear()
        maxGapMs = 0L
        r
    }

    private val letterbox = Letterbox(WIDTH, HEIGHT, OnnxPersonDetector.MODEL_WIDTH, OnnxPersonDetector.MODEL_HEIGHT)
    private val converter = YuvToTensor().also { c ->
        c.tenBit = tenBit
        wideSource?.let { (size, zoom) ->
            val w = (size.width / zoom.coerceAtLeast(1f)).toInt().coerceIn(16, size.width)
            val h = (size.height / zoom.coerceAtLeast(1f)).toInt().coerceIn(9, size.height)
            c.crop = android.graphics.Rect((size.width - w) / 2, (size.height - h) / 2, (size.width - w) / 2 + w, (size.height - h) / 2 + h)
        }
    }
    private val input = FloatArray(3 * OnnxPersonDetector.MODEL_WIDTH * OnnxPersonDetector.MODEL_HEIGHT)
    private val tracker = SurferTracker(TrackerConfig(frameHeight = HEIGHT))
    private val waveConfigInUse = waveConfig
    private val waveDetector = WaveDetector(waveConfig)
    private val planner = ClipPlanner(
        preRollUs = CaptureConfig.PRE_ROLL_SEC * 1_000_000L,
        postRollUs = CaptureConfig.POST_ROLL_SEC * 1_000_000L,
    )

    /** Modèle de guet (le précis en mode « deux modèles ») : cherche les départs. */
    @Volatile
    private var detector: OnnxPersonDetector? = null

    /** Modèle de vague (le rapide) : utilisé tant qu'un clip est ouvert. Le même objet que [detector] avec un seul modèle. */
    @Volatile
    private var rideDetector: OnnxPersonDetector? = null

    /** Modèle de la dernière image analysée, pour le compteur d'énergie et le rapport ; vide avant la première image. */
    @Volatile
    var currentModel: String = ""
        private set

    // Garde de vitesse (fil d'analyse seulement) : si le modèle de guet est trop lent sur ce téléphone, le rapide le remplace
    // pendant WATCH_RETRY_MS, puis on réessaie. Une image toutes les deux secondes ferait rater des départs.
    private val watchTimesMs = ArrayDeque<Long>()
    private val adaptive = if (detectorMode == com.surfcam.app.data.engine.DetectorMode.AUTO) AdaptiveCadence(warmupUs = 20_000_000L) else null
    private var watchBlockedUntilMs = 0L
    private var lastModel: OnnxPersonDetector? = null

    // Bilan de la session par modèle : nombre d'images et temps du modèle seul (ms), pour le rapport de fin.
    private val modelTimes = HashMap<String, ArrayList<Int>>()
    private val modelTimesLock = Any()

    @Volatile
    private var released = false

    /** Mode « moi » : seules les silhouettes portant le manchon comptent pour détecter une vague. */
    @Volatile
    var onlyMarked = false

    /** Couleur du manchon de l'utilisateur ; null = ne pas chercher. */
    @Volatile
    var markerColor: com.surfcam.app.domain.detection.MarkerColor? = null

    /** Recherche de la tache de couleur du manchon dans toute l'image à chaque analyse (zoom large, pour se retrouver). */
    @Volatile
    var scanBlob = false

    // Centres des personnes vues à l'image précédente, pour mesurer qui bouge (touché seulement par le fil d'analyse).
    private var previousCenters = HashMap<Int, Triple<Float, Float, Long>>()

    /** En pause (téléphone trop chaud) : les images sont reçues puis jetées sans être analysées. */
    @Volatile
    var paused = false
    private val throttle = FrameThrottle(MIN_INTERVAL_US)

    /** Ralentit l'analyse quand le téléphone chauffe : 1 = cadence normale, 2 = deux fois moins d'images, etc. */
    fun setSlowdown(factor: Int) {
        slowdown = factor.coerceIn(1, 8)
        throttle.minIntervalUs = baseIntervalUs * slowdown
    }

    /** Cadence de base de l'analyse (plus rapide quand le gimbal suit un surfeur : le retard compte alors). */
    fun setBaseIntervalMs(ms: Long) {
        baseIntervalUs = ms * 1_000L
        throttle.minIntervalUs = baseIntervalUs * slowdown
    }

    private var slowdown = 1
    private var baseIntervalUs = MIN_INTERVAL_US
    private var frames = 0
    private var received = 0

    // Les images d'analyse et la vidéo encodée viennent de la même caméra, mais rien ne garantit qu'elles partagent la
    // même horloge. On mesure l'écart sur les dernières images (médiane) et on le retranche avant de découper un clip.
    private val clock = ClockOffsetEstimator()

    @Volatile
    private var clockOffsetUs = 0L
    private var thumbnail: Bitmap? = null

    /** Surface à brancher sur la caméra pour alimenter l'analyse. */
    val surface: Surface get() = reader.surface

    init {
        inferenceHandler.post { loadModel() }
        reader.setOnImageAvailableListener({ onImage() }, readerHandler)
    }

    fun release() {
        released = true
        reader.setOnImageAvailableListener(null, null)
        readerHandler.post {
            reader.close()
            readerThread.quitSafely()
        }
        inferenceHandler.post {
            val ride = rideDetector
            rideDetector = null
            if (ride !== detector) ride?.close()
            detector?.close()
            detector = null
            inferenceThread.quitSafely()
        }
    }

    private fun loadModel() {
        val mode = detectorMode
        var problem: Throwable? = null
        fun open(asset: String): OnnxPersonDetector? = try {
            OnnxPersonDetector(context, asset)
        } catch (t: Throwable) {
            problem = t
            com.surfcam.app.data.engine.SessionLog.ev("détecteur", "${OnnxPersonDetector.labelOf(asset)} ne s'ouvre pas (${t.javaClass.simpleName} ${t.message ?: ""})")
            null
        }
        // Repli : si le modèle choisi ne s'ouvre pas, celui de SurfCam 3.0 prend sa place (la session ne doit jamais rester aveugle).
        val watch = open(mode.watchAsset)
            ?: (if (adaptive != null) open(mode.rideAsset) else null)
            ?: if (mode.watchAsset != OnnxPersonDetector.LEGACY_ASSET) open(OnnxPersonDetector.LEGACY_ASSET) else null
        if (watch == null) {
            listener.onStatus("Détection indisponible : ${problem?.message ?: problem?.javaClass?.simpleName ?: "?"}")
            return
        }
        // Sans le modèle rapide, celui de guet fait tout : on ne perd que de la cadence pendant les vagues.
        val ride = if (mode.rideAsset == watch.modelAsset || (adaptive != null && watch.modelAsset != mode.watchAsset)) watch
            else open(mode.rideAsset) ?: watch
        rideDetector = ride
        detector = watch
        com.surfcam.app.data.engine.SessionLog.ev(
            "détecteur",
            when {
                ride === watch -> "${mode.title} · ${watch.label} tout le temps"
                adaptive != null -> "Auto · ${watch.label} puis ${ride.label} si 5 intervalles sur 7 dépassent 667 ms"
                else -> "${mode.title} : ${watch.label} pour guetter, ${ride.label} pendant les vagues"
            },
        )
        listOf(watch, ride).distinct().forEach { d ->
            com.surfcam.app.data.engine.SessionLog.ev("détecteur", OnnxPersonDetector.choiceReport(context, d.modelAsset) ?: "${d.label} sur le processeur (pas chronométré)")
        }
        listener.onStatus(null)
    }

    /**
     * Le modèle de cette image : le rapide tant qu'un clip est ouvert (la vague est validée, le suivi veut de la cadence), le
     * précis sinon (il guette les départs ; le clip garde de toute façon les secondes d'avant). Chaque changement est noté.
     */
    private fun pickModel(timestampUs: Long): OnnxPersonDetector? {
        val watch = detector ?: return null
        val ride = rideDetector ?: watch
        val filming = brain?.clips?.isRecording ?: planner.isRecording
        val slowWatch = SystemClock.elapsedRealtime() < watchBlockedUntilMs
        val useFast = if (adaptive != null) {
            ride !== watch && adaptive.selectFast(timestampUs,
                protected = filming || brain?.rides?.candidateTrackId != null || brain?.rides?.ridingTrackId != null,
                throttled = slowdown > 1)
        } else filming || slowWatch
        val model = if (useFast) ride else watch
        if (model !== lastModel) {
            if (lastModel != null) {
                val why = when {
                    adaptive != null -> "Auto · intervalle médian ${adaptive.medianMs} ms · jusqu'à la fin de la session"
                    model === ride && filming -> "vague en cours"
                    model === ride -> "garde de vitesse"
                    else -> "retour au guet"
                }
                val text = "${model.label} ($why)"
                com.surfcam.app.data.engine.SessionLog.ev("détecteur", text)
                journal?.let { w -> synchronized(w) { com.surfcam.core.journal.FrameJournal.writeEvent(w, timestampUs, "detecteur", text) } }
            }
            lastModel = model
        }
        return model
    }

    /** Après chaque image du modèle de guet : s'il est durablement trop lent, le rapide le remplace un moment (et c'est écrit). */
    private fun watchSpeedGuard(model: OnnxPersonDetector, modelMs: Long, timestampUs: Long) {
        val ride = rideDetector ?: return
        if (model !== detector || ride === model) return
        watchTimesMs.addLast(modelMs)
        while (watchTimesMs.size > WATCH_WINDOW) watchTimesMs.removeFirst()
        if (watchTimesMs.size < WATCH_WINDOW) return
        val median = watchTimesMs.sorted()[WATCH_WINDOW / 2]
        if (median > WATCH_MAX_MS) {
            watchBlockedUntilMs = SystemClock.elapsedRealtime() + WATCH_RETRY_MS
            watchTimesMs.clear()
            val text = "garde de vitesse : ${model.label} met $median ms par image (médiane de $WATCH_WINDOW, limite $WATCH_MAX_MS ms) → ${ride.label} pendant ${WATCH_RETRY_MS / 60_000} min"
            com.surfcam.app.data.engine.SessionLog.ev("détecteur", text)
            journal?.let { w -> synchronized(w) { com.surfcam.core.journal.FrameJournal.writeEvent(w, timestampUs, "detecteur", text) } }
        }
    }

    /** Bilan de la session par modèle (images analysées, temps du modèle seul), pour le rapport ; null si rien n'a tourné. */
    fun modelSummary(): String? = synchronized(modelTimesLock) {
        if (modelTimes.isEmpty()) return null
        modelTimes.entries.sortedByDescending { it.value.size }.joinToString(" · ") { (label, times) ->
            val sorted = times.sorted()
            fun pct(p: Double) = sorted[((sorted.size - 1) * p).toInt()]
            "$label : ${sorted.size} images, ${pct(0.5)} ms par image (médiane ; 9 sur 10 sous ${pct(0.9)} ms)"
        }
    }

    /** Fil de lecture : copie l'image dans le tenseur, la rend aussitôt à la caméra, puis passe la main au modèle. */
    private fun onImage() {
        val image = try {
            reader.acquireLatestImage()
        } catch (_: IllegalStateException) {
            null
        } ?: return
        try {
            received++
            if (received == 1) com.surfcam.app.data.engine.Trail.mark("première image d'analyse reçue")
            if (received == 1 || received % HEARTBEAT_EVERY == 0) listener.onReceived(received)
            if (released || paused || detector == null || busy.get()) return
            val timestampUs = image.timestamp / 1_000
            if (!throttle.accept(timestampUs)) return

            listener.newestEncodedPtsUs()?.let { encoded ->
                clock.add(timestampUs, encoded)
                clockOffsetUs = clock.offsetUs
            }
            val receivedUs = com.surfcam.app.data.engine.Diag.nowUs()
            converter.markerColor = markerColor
            converter.convert(image, input, letterbox)
            val convertedUs = com.surfcam.app.data.engine.Diag.nowUs()
            if (received == 1) com.surfcam.app.data.engine.Trail.mark("première conversion faite")
            busy.set(true)
            inferenceHandler.post { analyse(timestampUs, receivedUs, convertedUs) }
        } catch (t: Throwable) {
            fail("conversion de l'image", t)
        } finally {
            image.close()
        }
    }

    /** Fil d'analyse : modèle, suivi, détection de vague, clips. Libère le tenseur à la fin. */
    private fun analyse(timestampUs: Long, receivedUs: Long = 0L, convertedUs: Long = 0L) {
        try {
            val model = pickModel(timestampUs) ?: return
            val started = SystemClock.elapsedRealtime()
            val inferStartUs = com.surfcam.app.data.engine.Diag.nowUs()
            var inferEndUs = 0L
            val detections = try {
                val found = model.detect(input, letterbox, timestampUs)
                inferEndUs = com.surfcam.app.data.engine.Diag.nowUs()
                val modelMs = SystemClock.elapsedRealtime() - started
                currentModel = model.label
                synchronized(modelTimesLock) {
                    val list = modelTimes.getOrPut(model.label) { ArrayList() }
                    if (list.size < MAX_TIMES) list += modelMs.toInt()
                }
                if (adaptive == null) watchSpeedGuard(model, modelMs, timestampUs)
                val marker = markerColor
                if (marker == null) found else found.map {
                    val (hits, total) = converter.markerPixels(it.box, marker)
                    it.copy(wearsMarker = com.surfcam.app.domain.detection.MarkerColor.isWorn(hits, total))
                }
            } catch (t: Throwable) {
                fail("modele", t)
                return
            }
            frames++
            if (frames == 1) com.surfcam.app.data.engine.Trail.mark("première détection terminée")
            if (frames % THUMBNAIL_EVERY == 1) thumbnail = makeThumbnail()
            val b = brain
            if (b != null) {
                analyseWithBrain(b, detections, timestampUs, started, model.label)
                diagFrame(model, timestampUs, receivedUs, convertedUs, inferStartUs, inferEndUs, detections.size)
                return
            }
            val tracks = tracker.update(detections, timestampUs)
            val event = waveDetector.onFrame(if (onlyMarked) tracks.filter { it.isMarked } else tracks, timestampUs)
            if (event is WaveEvent.Ended) event.stats?.let(listener::onRide)
            if (event is WaveEvent.Started) {
                com.surfcam.app.data.engine.SessionLog.ev(
                    "vague",
                    "déclenchement piste #${event.trackId} : vitesse %.1f longueurs de corps/s (seuil %.1f) · part horizontale %.0f %% · rapport h/l %.2f · confiance %.2f · hauteur de la boîte %.0f px".format(
                        event.speed, waveConfigInUse.startSpeed, event.horizontalShare * 100f, event.aspect, event.confidence, event.boxHeight,
                    ),
                )
            }
            val actions = (if (event != null) planner.onWave(event, timestampUs) else emptyList()) + planner.onTick(timestampUs)
            if (event is WaveEvent.Cancelled && actions.any { it is ClipAction.Discard }) {
                listener.onRejectStats(event.stats)
                com.surfcam.app.data.engine.SessionLog.ev(
                    "vague",
                    "rejetée : mouvement suivi pendant %.1f s (minimum %.1f s) · fin par ${if (event.endedByLoss) "disparition du surfeur" else "ralentissement"} · vitesse au départ %.1f · rapport h/l %.2f".format(
                        (event.stats?.durationUs ?: 0L) / 1_000_000f, waveConfigInUse.minRideUs / 1_000_000f, event.stats?.triggerSpeed ?: 0f, event.stats?.triggerAspect ?: 0f,
                    ),
                )
            }
            actions.forEach {
                // Le début d'un clip est une date de l'horloge d'analyse : on la convertit dans celle de la vidéo.
                listener.onClipAction(
                    when (it) {
                        is ClipAction.Start -> ClipAction.Start(it.fromUs - clockOffsetUs)
                        is ClipAction.Hold -> ClipAction.Hold(it.atUs - clockOffsetUs)
                        else -> it
                    },
                )
            }

            val ridingId = waveDetector.ridingId
            val visibleTracks = tracks.filter { it.lastSeenUs == timestampUs }
            var maxSpeed = 0f
            val centers = HashMap<Int, Triple<Float, Float, Long>>()
            for (t in visibleTracks) {
                val prev = previousCenters[t.id]
                val dt = if (prev != null) (timestampUs - prev.third) / 1_000_000f else 0f
                val body = t.box.height
                if (prev != null && dt > 0.05f && body > 1f) {
                    val d = kotlin.math.hypot(t.box.centerX - prev.first, t.box.centerY - prev.second)
                    maxSpeed = maxOf(maxSpeed, d / body / dt)
                }
                centers[t.id] = Triple(t.box.centerX, t.box.centerY, timestampUs)
            }
            previousCenters = centers
            val blob = if (scanBlob) markerColor?.let { converter.findMarkerBlob(it) } else null
            listener.onSnapshot(
                AnalysisSnapshot(
                    boxes = tracks.filter { it.lastSeenUs == timestampUs }.map {
                        OverlayBox(
                            it.box.left / WIDTH, it.box.top / HEIGHT, it.box.right / WIDTH, it.box.bottom / HEIGHT,
                            it.id, it.id == ridingId, it.isMarked,
                        )
                    },
                    inferenceMs = SystemClock.elapsedRealtime() - started,
                    riding = waveDetector.isRiding,
                    recording = planner.isRecording,
                    frames = frames,
                    personsInFrame = detections.size,
                    bestConfidence = detections.maxOfOrNull { it.confidence } ?: 0f,
                    thumbnail = thumbnail,
                    clockOffsetMs = clockOffsetUs / 1_000,
                    timestampUs = timestampUs,
                    blobX = blob?.first ?: -1f,
                    blobY = blob?.second ?: -1f,
                    blobCount = blob?.third ?: 0,
                    maxSpeedBodyPerSec = maxSpeed,
                    model = model.label,
                ),
            )
        } catch (t: Throwable) {
            fail("suivi", t)
        } finally {
            busy.set(false)
        }
    }

    /** Chemin du nouveau cerveau : repère fixe (cap à l'heure de l'image), pisteur, détection du surf, pilote. */
    private fun analyseWithBrain(b: com.surfcam.core.SurfBrain, detections: List<com.surfcam.app.domain.tracking.Detection>, timestampUs: Long, startedMs: Long, modelLabel: String) {
        val (hfov, zoom) = opticsProvider?.invoke() ?: return
        // Cap momentanément indisponible : on garde le dernier cap connu plutôt que 0, qui ferait sauter toutes les pistes.
        val heading = headingAt?.invoke(timestampUs) ?: lastKnownHeading
        lastKnownHeading = heading
        val cam = com.surfcam.core.geometry.CameraModel(WIDTH, HEIGHT, hfov)
        val blob = markerColor?.let { converter.findMarkerBlob(it) }
        val frame = com.surfcam.core.model.Frame(
            timeUs = timestampUs,
            headingDeg = heading,
            camera = cam,
            zoom = zoom,
            detections = detections.map {
                com.surfcam.core.model.Detection(
                    com.surfcam.core.model.Box(it.box.left.toDouble(), it.box.top.toDouble(), it.box.right.toDouble(), it.box.bottom.toDouble()),
                    it.confidence.toDouble(),
                    if (it.wearsMarker) 0.01 else 0.0,
                )
            },
            blobs = blob?.let { listOf(com.surfcam.core.model.MarkerBlob(it.first * WIDTH.toDouble(), it.second * HEIGHT.toDouble(), it.third)) } ?: emptyList(),
        )
        journal?.let { w -> synchronized(w) { com.surfcam.core.journal.FrameJournal.writeFrame(w, frame) } }
        val decisionUs = SystemClock.elapsedRealtimeNanos() / 1_000
        val nowHeading = headingAt?.invoke(decisionUs) ?: heading
        val out = b.onFrame(frame, nowHeading, decisionUs)
        lastDecisionUs = decisionUs
        lastBrainDoneUs = com.surfcam.app.data.engine.Diag.nowUs()
        lastHfov = hfov
        try { narrator.onFrame(b, out, decisionUs) } catch (_: Throwable) {}
        out.rideEvent?.let { e ->
            val text = when (e) {
                is com.surfcam.core.ride.RideEvent.Started -> "départ piste #${e.trackId} : vitesse %.1f corps/s, rapport h/l %.2f".format(e.triggerSpeed, e.triggerAspect)
                is com.surfcam.core.ride.RideEvent.Ended -> "fin piste #${e.trackId} : ${if (e.kept) "gardée" else "rejetée"} · ${e.reason} · debout %.0f %%".format(100 * e.features.standingShare)
            }
            com.surfcam.app.data.engine.SessionLog.ev("vague", text)
            journal?.let { w -> synchronized(w) { com.surfcam.core.journal.FrameJournal.writeEvent(w, timestampUs, "vague", text) } }
        }
        for (a in out.clipActions) {
            listener.onClipAction(
                when (a) {
                    is com.surfcam.core.clip.ClipAction.Start -> ClipAction.Start(a.fromUs - clockOffsetUs)
                    is com.surfcam.core.clip.ClipAction.Hold -> ClipAction.Hold(a.atUs - clockOffsetUs)
                    is com.surfcam.core.clip.ClipAction.Stop -> ClipAction.Stop(a.atUs - clockOffsetUs)
                    com.surfcam.core.clip.ClipAction.Resume -> ClipAction.Resume
                    is com.surfcam.core.clip.ClipAction.Discard -> {
                        listener.onRejectStats(null)
                        ClipAction.Discard
                    }
                },
            )
        }
        listener.onBrain(out)
        val boxes = out.tracks.filter { it.isVisibleAt(timestampUs) }.mapNotNull { t ->
            val p = t.points.lastOrNull() ?: return@mapNotNull null
            val cx = cam.xForAzimuthOffset(p.azimuthDeg - heading)
            val cy = cam.yForElevationOffset(p.elevationDeg)
            val w = cam.degToPx(p.widthDeg) / 2
            val h = cam.degToPx(p.heightDeg) / 2
            OverlayBox(((cx - w) / WIDTH).toFloat(), ((cy - h) / HEIGHT).toFloat(), ((cx + w) / WIDTH).toFloat(), ((cy + h) / HEIGHT).toFloat(), t.id, t.id == out.ridingTrackId, t.isUser)
        }
        // Fin de vague : la vignette est mise de côté pour le clip, qui ne sera enregistré que quelques secondes plus tard ;
        // une vague suivante ne doit pas l'écraser entre-temps.
        if (out.rideEvent is com.surfcam.core.ride.RideEvent.Ended) synchronized(silhouetteLock) {
            rideSilhouette?.let { finishedSilhouette = it }
            rideSilhouette = null
            rideSilhouetteHeight = 0f
        }
        boxes.firstOrNull { it.riding }?.let { keepSilhouette(it) }
        listener.onSnapshot(
            AnalysisSnapshot(
                boxes = boxes,
                inferenceMs = SystemClock.elapsedRealtime() - startedMs,
                riding = out.ridingTrackId != null,
                recording = b.clips.isRecording,
                frames = frames,
                personsInFrame = detections.size,
                bestConfidence = detections.maxOfOrNull { it.confidence } ?: 0f,
                thumbnail = thumbnail,
                clockOffsetMs = clockOffsetUs / 1_000,
                timestampUs = timestampUs,
                blobX = blob?.first ?: -1f,
                blobY = blob?.second ?: -1f,
                blobCount = blob?.third ?: 0,
                maxSpeedBodyPerSec = out.tracks.filter { it.isVisibleAt(timestampUs) }.maxOfOrNull { it.speedBodyPerSec.toFloat() } ?: 0f,
                model = modelLabel,
            ),
        )
    }

    private val silhouetteLock = Any()
    private var rideSilhouette: Bitmap? = null
    private var rideSilhouetteHeight = 0f
    private var finishedSilhouette: Bitmap? = null

    /**
     * Pendant une vague, garde la vignette où le surfeur est le plus grand : un carré centré sur lui, découpé dans l'image
     * d'analyse (celle que le modèle vient de recevoir). Sert à reconnaître à l'œil qui a pris la vague, après la session.
     */
    private var lastDecisionUs = 0L
    private var lastBrainDoneUs = 0L
    private var lastHfov = 0.0

    /** Journal de diagnostic : horodatage de chaque étape de l'image, provenance, recadrage, boîtes peu sûres. Ne décide de rien. */
    private fun diagFrame(model: OnnxPersonDetector, captureUs: Long, receivedUs: Long, convertedUs: Long, inferStartUs: Long, inferEndUs: Long, strong: Int) {
        val doneUs = lastBrainDoneUs
        synchronized(latencyLock) {
            if (doneUs > 0) latenciesMs += (doneUs - captureUs) / 1_000
            if (lastAnalysedCaptureUs > 0) maxGapMs = maxOf(maxGapMs, (captureUs - lastAnalysedCaptureUs) / 1_000)
            lastAnalysedCaptureUs = captureUs
        }
        if (!com.surfcam.app.data.engine.Diag.on) return
        val weak = model.lastWeak
        val crop = converter.crop?.let { "${it.left},${it.top},${it.right},${it.bottom}" } ?: "-"
        val source = if (wideSource != null) "LARGE" else "TELE"
        com.surfcam.app.data.engine.Diag.line(
            "I;$captureUs;$receivedUs;$convertedUs;$inferStartUs;$inferEndUs;$lastDecisionUs;$doneUs;$source;$crop;" +
                "${com.surfcam.app.data.engine.Diag.f(lastHfov, 4)};$strong;${weak.size}",
        )
        if (weak.isNotEmpty()) {
            com.surfcam.app.data.engine.Diag.line(
                "W;$captureUs;" + weak.joinToString("|") { d ->
                    val b = d.box
                    "${b.left.toInt()},${b.top.toInt()},${b.right.toInt()},${b.bottom.toInt()},${com.surfcam.app.data.engine.Diag.f(d.confidence, 2)}"
                },
            )
        }
    }

    private fun keepSilhouette(box: OverlayBox) {
        val h = box.bottom - box.top
        if (h <= rideSilhouetteHeight) return
        try {
            val cx = (box.left + box.right) / 2f * WIDTH
            val cy = (box.top + box.bottom) / 2f * HEIGHT
            val side = (maxOf(box.right - box.left, h * HEIGHT / WIDTH) * WIDTH * 2.2f).coerceIn(96f, HEIGHT.toFloat())
            val x0 = (cx - side / 2f).coerceIn(0f, WIDTH - side)
            val y0 = (cy - side / 2f).coerceIn(0f, HEIGHT - side)
            val modelWidth = OnnxPersonDetector.MODEL_WIDTH
            val area = modelWidth * OnnxPersonDetector.MODEL_HEIGHT
            val pixels = IntArray(SILHOUETTE_SIZE * SILHOUETTE_SIZE)
            for (y in 0 until SILHOUETTE_SIZE) {
                val sy = ((y0 + y * side / SILHOUETTE_SIZE) * letterbox.scale).toInt() + letterbox.offsetY
                val row = sy.coerceIn(0, OnnxPersonDetector.MODEL_HEIGHT - 1) * modelWidth
                for (x in 0 until SILHOUETTE_SIZE) {
                    val sx = (((x0 + x * side / SILHOUETTE_SIZE) * letterbox.scale).toInt() + letterbox.offsetX).coerceIn(0, modelWidth - 1)
                    val i = row + sx
                    val r = (input[i] * 255f).toInt().coerceIn(0, 255)
                    val g = (input[area + i] * 255f).toInt().coerceIn(0, 255)
                    val b = (input[2 * area + i] * 255f).toInt().coerceIn(0, 255)
                    pixels[y * SILHOUETTE_SIZE + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
            val bitmap = Bitmap.createBitmap(pixels, SILHOUETTE_SIZE, SILHOUETTE_SIZE, Bitmap.Config.ARGB_8888)
            synchronized(silhouetteLock) { rideSilhouette = bitmap; rideSilhouetteHeight = h }
        } catch (_: Throwable) {
        }
    }

    /** Rend la vignette de la dernière vague et l'oublie (appelé quand le clip est enregistré). */
    fun takeRideSilhouette(): Bitmap? = synchronized(silhouetteLock) { (finishedSilhouette ?: rideSilhouette).also { finishedSilhouette = null } }

    private fun fail(stage: String, t: Throwable) {
        released = true
        listener.onStatus("Analyse arrêtée ($stage) : ${t.javaClass.simpleName} ${t.message ?: ""}".trim())
    }

    /** Vignette 320×180 de l'image telle que le modèle la reçoit (échantillonnée, sans les bandes grises). */
    private fun makeThumbnail(): Bitmap {
        val w = THUMB_WIDTH
        val h = THUMB_HEIGHT
        val step = WIDTH / w
        val modelWidth = OnnxPersonDetector.MODEL_WIDTH
        val area = modelWidth * OnnxPersonDetector.MODEL_HEIGHT
        val pixels = IntArray(w * h)
        for (y in 0 until h) {
            val row = (y * step + letterbox.offsetY) * modelWidth
            for (x in 0 until w) {
                val i = row + x * step + letterbox.offsetX
                val r = (input[i] * 255f).toInt().coerceIn(0, 255)
                val g = (input[area + i] * 255f).toInt().coerceIn(0, 255)
                val b = (input[2 * area + i] * 255f).toInt().coerceIn(0, 255)
                pixels[y * w + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
    }

    private companion object {
        const val THUMB_WIDTH = 320
        const val THUMB_HEIGHT = 180
        const val SILHOUETTE_SIZE = 240
        const val THUMBNAIL_EVERY = 5
        const val HEARTBEAT_EVERY = 30
        const val WIDTH = CaptureConfig.ANALYSIS_WIDTH
        const val HEIGHT = CaptureConfig.ANALYSIS_HEIGHT
        const val MIN_INTERVAL_US = CaptureConfig.ANALYSIS_INTERVAL_MS * 1_000L

        /** Garde de vitesse : médiane sur WATCH_WINDOW images du modèle de guet au-delà de laquelle le rapide le remplace. */
        const val WATCH_WINDOW = 15
        const val WATCH_MAX_MS = 1_400L
        const val WATCH_RETRY_MS = 5 * 60_000L

        /** Temps gardés par modèle pour le bilan (largement plus qu'une session de deux heures). */
        const val MAX_TIMES = 20_000
    }
}
