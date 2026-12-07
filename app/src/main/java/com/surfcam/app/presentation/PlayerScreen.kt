package com.surfcam.app.presentation

import android.content.Context
import android.content.res.Configuration
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import com.surfcam.app.domain.reframe.ReframePlanner
import android.view.TextureView
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenu
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.video.VideoFrameMetadataListener
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.surfcam.app.data.learning.FeedbackRecord
import com.surfcam.app.data.learning.LearningRepository
import com.surfcam.app.data.library.LibraryVideo
import com.surfcam.app.data.library.VideoLibrary
import com.surfcam.app.data.reframe.PathStore
import com.surfcam.app.data.reframe.Reframer
import com.surfcam.app.data.library.ClipCutter
import com.surfcam.app.data.library.SessionPart
import com.surfcam.app.domain.naming.VideoNaming
import com.surfcam.app.presentation.theme.SurfCamTheme
import com.surfcam.app.presentation.theme.SurfColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt

/** Ce que l'on sait du fichier filmé : définition, cadence, codec. */
private data class VideoInfo(val width: Int, val height: Int, val fps: Float?, val codec: String?)

private fun readVideoInfo(context: Context, uri: Uri): VideoInfo? {
    val extractor = MediaExtractor()
    return try {
        extractor.setDataSource(context, uri, null)
        (0 until extractor.trackCount).firstNotNullOfOrNull { i ->
            val f = extractor.getTrackFormat(i)
            val mime = f.getString(MediaFormat.KEY_MIME) ?: return@firstNotNullOfOrNull null
            if (!mime.startsWith("video/")) return@firstNotNullOfOrNull null
            val rotated = f.containsKey(MediaFormat.KEY_ROTATION) && f.getInteger(MediaFormat.KEY_ROTATION) % 180 != 0
            val w = f.getInteger(MediaFormat.KEY_WIDTH)
            val h = f.getInteger(MediaFormat.KEY_HEIGHT)
            val fps = if (f.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                try {
                    f.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat()
                } catch (_: ClassCastException) {
                    f.getFloat(MediaFormat.KEY_FRAME_RATE)
                }
            } else null
            VideoInfo(if (rotated) h else w, if (rotated) w else h, fps?.takeIf { it > 0f }, if (mime.contains("hevc")) "H.265" else if (mime.contains("avc")) "H.264" else mime.substringAfter('/'))
        }
    } catch (_: Exception) {
        null
    } finally {
        extractor.release()
    }
}

/**
 * Lecteur intégré : balayage du doigt sur la barre pour avancer image par image, boutons d'image précédente/suivante,
 * ralenti, glissement horizontal sur la vidéo pour changer de clip, suppression, et jugement « Bonne vague » /
 * « Fausse alerte » pour les clips créés par la détection.
 */
@Composable
fun PlayerScreen(
    videos: List<LibraryVideo>,
    startIndex: Int,
    library: VideoLibrary,
    learning: LearningRepository,
    onDelete: (LibraryVideo) -> Unit,
    onBack: () -> Unit,
    /** Passe tout seul au morceau suivant quand celui-ci se termine (morceaux d'une session non assemblée). */
    autoAdvance: Boolean = false,
    /** Chapitres du film : instants (ms depuis le début) des vagues, marqués sur la barre de défilement. */
    chapters: List<Long> = emptyList(),
    /** Pour les clips rejetés par l'appli : « Garder » les récupère comme vague ; « Rejeter » (onDelete) les supprime. */
    onKeepReject: ((LibraryVideo) -> Unit)? = null,
    /** Vague d'une session filmée : « Ajuster » la rouvre dans la revue, à sa place dans le film, pour recaler début et fin. */
    canAdjust: (LibraryVideo) -> Boolean = { false },
    onAdjust: ((LibraryVideo) -> Unit)? = null,
    /** « Pas une vague » : la range dans les vagues rejetées (rien n'est supprimé) et note la correction. */
    onNotWave: ((LibraryVideo) -> Unit)? = null,
) {
    val context = LocalContext.current
    var currentKey by remember { mutableStateOf(videos[startIndex.coerceIn(0, videos.lastIndex)].key) }
    val index = videos.indexOfFirst { it.key == currentKey }.coerceAtLeast(0)
    val video = videos[index]
    val portrait = LocalConfiguration.current.orientation == Configuration.ORIENTATION_PORTRAIT
    BackHandler(onBack = onBack)

    val player = remember {
        ExoPlayer.Builder(context).build().also { it.setSeekParameters(SeekParameters.EXACT) }
    }
    val scrubber = remember { Scrubber(player) }
    val reframer = remember { Reframer(context) }
    DisposableEffect(Unit) {
        onDispose {
            scrubber.release()
            player.release()
            reframer.cancel()
        }
    }

    var speed by remember { mutableFloatStateOf(1f) }
    var holdBoost by remember { mutableStateOf(false) }
    var speedMenu by remember { mutableStateOf(false) }
    var moreMenu by remember { mutableStateOf(false) }
    var playing by remember { mutableStateOf(true) }
    var positionMs by remember { mutableLongStateOf(0L) }
    var durationMs by remember { mutableLongStateOf(0L) }
    var scrubbing by remember { mutableStateOf(false) }
    var wasPlaying by remember { mutableStateOf(false) }
    var scrubValue by remember { mutableFloatStateOf(0f) }
    var stepPosition by remember { mutableStateOf(0.0) }
    var feedback by remember { mutableStateOf<FeedbackRecord?>(null) }
    var report by remember { mutableStateOf<String?>(null) }
    var info by remember { mutableStateOf<VideoInfo?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }
    val pathStore = remember { PathStore(context) }
    var reframeProgress by remember { mutableStateOf<Int?>(null) }
    var reframeMenu by remember { mutableStateOf(false) }
    // Extraction à la main : on marque un début et une fin, la vague est découpée sans réencodage ; on peut le refaire.
    var markIn by remember(currentKey) { mutableStateOf<Long?>(null) }
    var extracting by remember { mutableStateOf(false) }
    var extractedCount by remember(currentKey) { mutableIntStateOf(0) }
    val advance = remember { mutableStateOf<() -> Unit>({}) }
    // Zoom et déplacement de l'image à la main (pincement, double toucher, boutons) ; remis à zéro à chaque clip.
    var zoomScale by remember { mutableFloatStateOf(1f) }
    var panX by remember { mutableFloatStateOf(0f) }
    var panY by remember { mutableFloatStateOf(0f) }
    var boxSize by remember { mutableStateOf(androidx.compose.ui.unit.IntSize.Zero) }
    var videoAspect by remember { mutableFloatStateOf(16f / 9f) }
    var hasPath by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var controlsVisible by remember { mutableStateOf(true) }
    var interaction by remember { mutableLongStateOf(0L) }

    LaunchedEffect(video.key) {
        zoomScale = 1f
        panX = 0f
        panY = 0f
        player.setMediaItem(MediaItem.fromUri(video.uri))
        player.prepare()
        player.setPlaybackSpeed(speed)
        player.playWhenReady = true
        report = null
        info = null
        feedback = withContext(Dispatchers.IO) { learning.records().firstOrNull { it.clipName == video.name } }
        info = withContext(Dispatchers.IO) { readVideoInfo(context, video.uri) }
        hasPath = withContext(Dispatchers.IO) { pathStore.has(video.name) } && VideoNaming.parse(video.name)?.reframed != true
    }
    LaunchedEffect(reframeProgress != null) {
        while (reframeProgress != null) {
            val p = reframer.progress()
            if (p >= 0) reframeProgress = p
            delay(300)
        }
    }
    LaunchedEffect(speed) { player.setPlaybackSpeed(speed) }
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                playing = isPlaying
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) advance.value()
            }

            override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    videoAspect = videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
                }
            }
        }
        player.addListener(listener)
        onDispose { player.removeListener(listener) }
    }
    LaunchedEffect(player) {
        while (true) {
            if (!scrubbing) positionMs = player.currentPosition
            durationMs = maxOf(player.duration, 0L)
            delay(100)
        }
    }
    // Les commandes se retirent d'elles-mêmes en paysage quand la vidéo joue ; un toucher les ramène.
    LaunchedEffect(interaction, playing, portrait) {
        controlsVisible = true
        if (!portrait && playing) {
            delay(3_500)
            controlsVisible = false
        }
    }

    val fps = info?.fps ?: player.videoFormat?.frameRate?.takeIf { it > 0f }
    fun touched() {
        interaction = System.nanoTime()
    }
    fun goTo(newIndex: Int) {
        if (newIndex in videos.indices) currentKey = videos[newIndex].key
    }
    advance.value = { if (autoAdvance && index + 1 in videos.indices) goTo(index + 1) }

    fun step(direction: Int) {
        player.pause()
        val frameMs = 1000.0 / (fps ?: 30f)
        val base = if (abs(player.currentPosition - stepPosition) > frameMs * 2.5) player.currentPosition.toDouble() else stepPosition
        stepPosition = (base + direction * frameMs).coerceIn(0.0, durationMs.toDouble())
        positionMs = stepPosition.roundToInt().toLong()
        scrubber.seek(positionMs, exact = true)
        touched()
    }
    /** Taille réelle de la vidéo affichée dans son cadre (sans les bandes noires), en pixels. */
    fun displayedSize(): Pair<Float, Float> {
        val bw = boxSize.width.toFloat().coerceAtLeast(1f)
        val bh = boxSize.height.toFloat().coerceAtLeast(1f)
        return if (bw / bh > videoAspect) (bh * videoAspect) to bh else bw to (bw / videoAspect)
    }

    /**
     * @param followZoom null : suivi du surfeur avec zoom automatique ; un nombre : suivi avec ce zoom fixe (×2, ×3, ×4) ;
     * @param currentView vrai : exporte la vue actuelle (zoom et position faits à la main), sans suivi.
     */
    fun startReframe(followZoom: Float?, currentView: Boolean) {
        if (reframeProgress != null) return
        scope.launch {
            val path = if (currentView) {
                val (dw, dh) = displayedSize()
                ReframePlanner.fixed(0.5f - panX / (zoomScale * dw), 0.5f - panY / (zoomScale * dh), 1f / zoomScale)
            } else {
                val frames = withContext(Dispatchers.IO) { pathStore.load(video.name) }
                if (frames.isNullOrEmpty()) {
                    report = "Pas de chemin du surfeur pour ce clip : active le mode recadrage avant la prochaine session."
                    return@launch
                }
                ReframePlanner.plan(frames, followZoom?.let { 1f / it })
            }
            player.pause()
            report = null
            reframeProgress = 0
            reframer.start(video, path) { ok, error ->
                reframeProgress = null
                if (!ok) {
                    report = "Recadrage impossible : $error"
                } else {
                    scope.launch {
                        val saved = withContext(Dispatchers.IO) {
                            library.importFile(reframer.outputFile, VideoNaming.reframedName(video.name) + ".mp4")
                        }
                        reframer.outputFile.delete()
                        report = if (saved) "Clip recadré enregistré : ${VideoNaming.reframedName(video.name)}" else "Le clip recadré n'a pas pu être enregistré."
                    }
                }
            }
        }
    }

    /** Découpe la vague marquée entre [markIn] et la position actuelle, sans réencoder, et l'ajoute à la bibliothèque. */
    fun extractWave(startMs: Long, endMs: Long) {
        if (extracting) return
        if (endMs - startMs < 500) { report = "La fin doit être après le début (au moins une demi-seconde)."; return }
        extracting = true
        report = "Extraction en cours…"
        val source = video
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                val parsed = VideoNaming.parse(source.name)
                val baseMs = parsed?.dateTime?.toInstant()?.toEpochMilli() ?: source.modifiedMs
                val clipStartMs = baseMs + startMs
                val taken = library.list().map { it.name.removeSuffix(".mp4") }.toSet()
                var number = 1
                while (VideoNaming.clipName(clipStartMs, number) in taken) number++
                val name = VideoNaming.clipName(clipStartMs, number)
                val total = if (source.durationMs > 0) source.durationMs else durationMs
                val error = ClipCutter(context).cut(listOf(SessionPart(source.uri, total * 1000L)), startMs * 1000L, endMs * 1000L, "$name.mp4")
                error to name
            }
            extracting = false
            if (result.first == null) {
                extractedCount++
                markIn = null
                report = "Vague extraite : ${result.second} (${formatClock(startMs)} → ${formatClock(endMs)}). Tu peux en marquer une autre."
            } else {
                report = "Extraction impossible : ${result.first}"
            }
        }
    }

    fun judge(good: Boolean) {
        val record = feedback ?: return
        // Un second toucher sur le même choix le retire.
        val newValue = if (record.good == good) null else good
        feedback = record.copy(good = newValue)
        report = null
        touched()
        Thread {
            learning.setJudgement(video.name, newValue)
            learning.recalibrate()
            report = learning.lastReport()
        }.start()
    }

    val qualityLabel = info?.let { i ->
        val definition = if (maxOf(i.width, i.height) >= 3800) "4K" else "${minOf(i.width, i.height)}p"
        buildString {
            append(definition)
            fps?.let { append(" · ${if (abs(it - it.roundToInt()) < 0.05f) it.roundToInt().toString() else "%.2f".format(it)} i/s") }
            i.codec?.let { append(" · $it") }
            if (video.durationMs > 0) append(" · ${"%.0f".format(video.sizeBytes * 8.0 / (video.durationMs / 1000.0) / 1_000_000.0)} Mb/s")
        }
    }

    val videoSurface: @Composable (Modifier) -> Unit = { modifier ->
        Box(
            modifier
                .clipToBounds()
                .onSizeChanged { boxSize = it }
                .pointerInput(index, videos.size) {
                    // Pincement : zoom ; un doigt zoomé : déplacement ; un doigt non zoomé : glissement de droite à gauche = clip
                    // suivant, de gauche à droite = clip précédent.
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false)
                        var totalDx = 0f
                        var multiTouch = false
                        do {
                            val event = awaitPointerEvent()
                            if (event.changes.size > 1) multiTouch = true
                            val zoomChange = event.calculateZoom()
                            val pan = event.calculatePan()
                            if (zoomChange != 1f) zoomScale = (zoomScale * zoomChange).coerceIn(1f, 8f)
                            if (zoomScale > 1.01f) {
                                val maxX = (zoomScale - 1f) * size.width / 2f
                                val maxY = (zoomScale - 1f) * size.height / 2f
                                panX = (panX + pan.x).coerceIn(-maxX, maxX)
                                panY = (panY + pan.y).coerceIn(-maxY, maxY)
                                event.changes.forEach { if (it.positionChanged()) it.consume() }
                            } else {
                                panX = 0f
                                panY = 0f
                                if (!multiTouch) totalDx += pan.x
                            }
                        } while (event.changes.any { it.pressed })
                        if (!multiTouch && zoomScale <= 1.01f) {
                            if (totalDx < -120f) goTo(index + 1) else if (totalDx > 120f) goTo(index - 1)
                        }
                    }
                }
                .pointerInput(Unit) {
                    detectTapGestures(
                        // Appui long : lecture à ×2 tant que le doigt reste posé, comme sur les applis de vidéo.
                        onLongPress = {
                            if (player.isPlaying) {
                                holdBoost = true
                                player.setPlaybackSpeed(2f)
                            }
                        },
                        onPress = {
                            tryAwaitRelease()
                            if (holdBoost) {
                                holdBoost = false
                                player.setPlaybackSpeed(speed)
                            }
                        },
                        onDoubleTap = {
                            zoomScale = if (zoomScale > 1.01f) 1f else 2.5f
                            panX = 0f
                            panY = 0f
                        },
                        onTap = {
                            if (portrait) {
                                if (player.isPlaying) player.pause() else player.play()
                            } else {
                                controlsVisible = !controlsVisible
                                if (controlsVisible) interaction = System.nanoTime()
                            }
                        },
                    )
                },
            contentAlignment = Alignment.Center,
        ) {
            AndroidView(
                modifier = Modifier
                    .aspectRatio(videoAspect)
                    .graphicsLayer {
                        scaleX = zoomScale
                        scaleY = zoomScale
                        translationX = panX
                        translationY = panY
                    },
                factory = { ctx -> TextureView(ctx).also { player.setVideoTextureView(it) } },
            )
            if (holdBoost) {
                Text(
                    "▶▶  ×2", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 15.sp,
                    modifier = Modifier.align(Alignment.TopCenter).padding(top = 18.dp).clip(RoundedCornerShape(20.dp)).background(Color(0xB3000000)).padding(horizontal = 14.dp, vertical = 7.dp),
                )
            }
        }
    }

    val scrubBar: @Composable (Modifier) -> Unit = { modifier ->
      Box(modifier, contentAlignment = Alignment.CenterStart) {
        Slider(
            value = if (scrubbing) scrubValue else if (durationMs > 0) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f,
            onValueChange = {
                if (!scrubbing) {
                    scrubbing = true
                    wasPlaying = player.isPlaying
                    player.pause()
                }
                scrubValue = it
                positionMs = (it * durationMs).toLong()
                stepPosition = positionMs.toDouble()
                scrubber.seek(positionMs, exact = false)
                touched()
            },
            onValueChangeFinished = {
                scrubbing = false
                scrubber.seek(positionMs, force = true, exact = true)
                if (wasPlaying) player.play()
            },
            modifier = Modifier.fillMaxWidth(),
            colors = SliderDefaults.colors(
                thumbColor = SurfColors.Aqua,
                activeTrackColor = SurfColors.Aqua,
                inactiveTrackColor = Color(0x55FFFFFF),
            ),
        )
        // Chapitres : un trait jaune par vague, à sa place dans le film.
        if (chapters.isNotEmpty() && durationMs > 0) {
            Canvas(Modifier.fillMaxWidth().height(28.dp)) {
                val pad = 10.dp.toPx()
                chapters.forEach { c ->
                    val x = pad + (c.toFloat() / durationMs).coerceIn(0f, 1f) * (size.width - 2 * pad)
                    drawLine(Color(0xFFFFD166), Offset(x, 0f), Offset(x, 8.dp.toPx()), strokeWidth = 3.dp.toPx(), cap = StrokeCap.Round)
                }
            }
        }
      }
    }

    val transport: @Composable () -> Unit = {
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        RoundButton(PlayerIcon.PREVIOUS, 40.dp) { goTo(index - 1); touched() }
        RoundButton(PlayerIcon.FRAME_BACK, 40.dp) { step(-1) }
        RoundButton(if (playing) PlayerIcon.PAUSE else PlayerIcon.PLAY, 60.dp, filled = true) {
            if (player.isPlaying) player.pause() else {
                if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
                player.play()
            }
            touched()
        }
        RoundButton(PlayerIcon.FRAME_NEXT, 40.dp) { step(1) }
        RoundButton(PlayerIcon.NEXT, 40.dp) { goTo(index + 1); touched() }
        if (!extracting) {
            val start = markIn
            if (start == null) {
                SpeedChip("[ Début" + if (extractedCount > 0) " ($extractedCount ✓)" else "", false) {
                    markIn = positionMs
                    report = "Début marqué à ${formatClock(positionMs)} : va jusqu'à la fin de la vague puis touche « Fin ]»."
                    touched()
                }
            } else {
                SpeedChip("Fin ] (début ${formatClock(start)})", true) { extractWave(start, positionMs); touched() }
                SpeedChip("✕", false) { markIn = null; report = null; touched() }
            }
        } else {
            SpeedChip("Extraction…", true) {}
        }
        Box {
            SpeedChip("×" + (if (speed == speed.toInt().toFloat()) speed.toInt().toString() else speed.toString().replace('.', ',')) + " ▾", speed != 1f) { speedMenu = true }
            DropdownMenu(expanded = speedMenu, onDismissRequest = { speedMenu = false }) {
                listOf(0.25f to "×0,25 (très lent)", 0.5f to "×0,5 (lent)", 1f to "×1 (normal)", 2f to "×2 (rapide)").forEach { (value, label) ->
                    DropdownMenuItem(text = { Text(label) }, onClick = { speed = value; speedMenu = false; touched() })
                }
            }
        }
        if (zoomScale > 1.01f) {
            SpeedChip("Zoom ×%.1f ✕".format(zoomScale).replace('.', ','), true) {
                zoomScale = 1f
                panX = 0f
                panY = 0f
                touched()
            }
        }
      }
    }

    val isReject = VideoNaming.isReject(video.name) && onKeepReject != null
    // Qui surfe cette vague : un prénom choisi dans la liste (ou ajouté à la volée), gardé avec le clip.
    val surfers = remember { com.surfcam.app.data.library.MyWaves(context) }
    var surferNames by remember { mutableStateOf(surfers.names()) }
    var surferHere by remember(video.name) { mutableStateOf(surfers.surferOf(video.name)) }
    val isWaveClip = VideoNaming.isReject(video.name) || VideoNaming.parse(video.name)?.let { !it.isSession && !it.isFilm && !it.isMontage } == true
    val judgement: @Composable (Boolean) -> Unit = { horizontal ->
        if (isWaveClip) {
            SurferPicker(surferNames, surferHere, onSelect = { n ->
                surfers.setSurfer(video.name, n)
                surferHere = n
                touched()
            }, onAdd = { n ->
                if (surfers.addName(n)) surferNames = surfers.names()
                surfers.setSurfer(video.name, n)
                surferHere = n
                touched()
            })
        }
        if (isWaveClip && !VideoNaming.isReject(video.name) && (onAdjust != null || onNotWave != null)) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (onAdjust != null && canAdjust(video)) JudgeButton("Ajuster début / fin", false, SurfColors.Aqua) { onAdjust(video) }
                if (onNotWave != null) JudgeButton("Pas une vague", false, SurfColors.Alert) { onNotWave(video) }
            }
        }
        if (isReject) {
            val buttons: @Composable () -> Unit = {
                JudgeButton("Garder : c'est une vague", false, SurfColors.Ok) { onKeepReject?.invoke(video) }
                if (onAdjust != null && canAdjust(video)) JudgeButton("Ajuster début / fin", false, SurfColors.Aqua) { onAdjust(video) }
            }
            if (horizontal) Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) { buttons() }
            else Column(verticalArrangement = Arrangement.spacedBy(10.dp)) { buttons() }
        }
    }

    val header: @Composable () -> Unit = {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            RoundButton(PlayerIcon.BACK, 40.dp, onClick = onBack)
            Column(Modifier.weight(1f)) {
                // « Dorian · vague 2 · 12 h 36 » quand on sait qui surfe (numéro parmi ses vagues de cette liste).
                val who = surferHere
                val rank = if (who != null) videos.take(index + 1).count { surfers.surferOf(it.name) == who } else 0
                val clockText = VideoNaming.parse(video.name)?.dateTime?.let { " · ${it.hour} h ${"%02d".format(it.minute)}" }.orEmpty()
                Text(
                    if (who != null) "$who · vague $rank$clockText" else VideoNaming.displayTitle(video.name),
                    color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("${index + 1} / ${videos.size}", color = SurfColors.Muted, fontSize = 11.sp)
                    qualityLabel?.let {
                        Text(
                            it, color = SurfColors.Aqua, fontSize = 11.sp, fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(Color(0x66000000)).padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }
            }
            if (reframeProgress != null) {
                SpeedChip("Recadrage ${reframeProgress}% · annuler", true) {
                    reframer.cancel()
                    reframeProgress = null
                }
            }
            RoundButton(PlayerIcon.SHARE, 40.dp) { shareVideo(context, video) }
            Box {
                RoundButton(PlayerIcon.MORE, 40.dp) { moreMenu = true }
                DropdownMenu(expanded = moreMenu, onDismissRequest = { moreMenu = false }) {
                    if (hasPath) {
                        DropdownMenuItem(text = { Text("Recadrer sur le surfeur · zoom auto") }, onClick = { moreMenu = false; startReframe(null, false) })
                        listOf(2f, 3f, 4f).forEach { z ->
                            DropdownMenuItem(text = { Text("Recadrer sur le surfeur · ×${z.toInt()}") }, onClick = { moreMenu = false; startReframe(z, false) })
                        }
                    }
                    DropdownMenuItem(
                        text = { Text(if (zoomScale > 1.01f) "Recadrer cette vue (×%.1f)".format(zoomScale).replace('.', ',') else "Recadrer cette vue (zoome d'abord)") },
                        enabled = zoomScale > 1.01f,
                        onClick = { moreMenu = false; startReframe(null, true) },
                    )
                    if (!hasPath) DropdownMenuItem(text = { Text("Suivi du surfeur indisponible pour ce clip") }, enabled = false, onClick = {})
                    DropdownMenuItem(text = { Text("Supprimer le clip", color = SurfColors.Alert) }, onClick = { moreMenu = false; confirmDelete = true })
                }
            }
        }
    }

    val timeText = "${formatClock(positionMs)} / ${formatClock(durationMs)}"

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Supprimer ce clip ?") },
            text = { Text("${VideoNaming.displayTitle(video.name)}\nIl sera définitivement supprimé du téléphone.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    val neighbour = videos.getOrNull(index + 1) ?: videos.getOrNull(index - 1)
                    onDelete(video)
                    if (neighbour != null) currentKey = neighbour.key else onBack()
                }) { Text("Supprimer", color = SurfColors.Alert) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Annuler") } },
        )
    }

    SurfCamTheme {
        Surface(Modifier.fillMaxSize(), color = Color.Black) {
            if (portrait) {
                Column(
                    Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    header()
                    videoSurface(Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(12.dp)))
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        scrubBar(Modifier.fillMaxWidth())
                        Text(timeText, color = Color.White, fontSize = 12.sp, modifier = Modifier.align(Alignment.End))
                    }
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { transport() }
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.CenterHorizontally) { judgement(true) }
                    if (isWaveClip && surferNames.isEmpty()) {
                        Text("Qui surfe cette vague ? « + Ajouter » pour créer un prénom.", color = SurfColors.Muted, fontSize = 12.sp)
                    }
                    report?.let { Text(it, color = SurfColors.Warn, fontSize = 12.sp) }
                    Text("Glisse la vidéo pour changer de clip · reste appuyé dessus pour lire en ×2 · pince pour zoomer.", color = SurfColors.Muted, fontSize = 11.sp)
                }
            } else {
                Box(Modifier.fillMaxSize()) {
                    videoSurface(Modifier.fillMaxSize())
                    AnimatedVisibility(visible = controlsVisible, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.fillMaxSize()) {
                        Box(Modifier.fillMaxSize()) {
                            Box(
                                Modifier.fillMaxWidth().align(Alignment.TopCenter)
                                    .background(Brush.verticalGradient(listOf(Color(0xCC000000), Color.Transparent)))
                                    .windowInsetsPadding(WindowInsets.safeDrawing).padding(horizontal = 12.dp, vertical = 8.dp),
                            ) { header() }
                            Column(
                                Modifier.align(Alignment.CenterEnd).windowInsetsPadding(WindowInsets.safeDrawing).padding(12.dp),
                                horizontalAlignment = Alignment.End,
                            ) { judgement(false) }
                            Column(
                                Modifier.fillMaxWidth().align(Alignment.BottomCenter)
                                    .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xCC000000))))
                                    .windowInsetsPadding(WindowInsets.safeDrawing).padding(horizontal = 16.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                report?.let { Text(it, color = SurfColors.Warn, fontSize = 11.sp) }
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    scrubBar(Modifier.weight(1f))
                                    Text(timeText, color = Color.White, fontSize = 12.sp)
                                }
                                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { transport() }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Fait suivre l'image au doigt : une seule demande de position à la fois, la dernière gagne. Chaque demande est envoyée
 * quand l'image de la précédente est affichée, sinon les demandes s'empilent et l'image reste figée puis saute.
 */
private class Scrubber(private val player: ExoPlayer) {
    private val handler = Handler(Looper.getMainLooper())
    private var pending = -1L
    private var inFlight = false
    private var issuedAt = 0L
    private var exact = true

    @Volatile
    private var active = false

    private val frameListener = VideoFrameMetadataListener { _, _, _, _ ->
        if (active) handler.post {
            inFlight = false
            drain()
        }
    }

    init {
        player.setVideoFrameMetadataListener(frameListener)
    }

    fun seek(positionMs: Long, force: Boolean = false, exact: Boolean = true) {
        pending = positionMs
        this.exact = exact
        if (force) inFlight = false
        drain()
    }

    fun release() {
        handler.removeCallbacksAndMessages(null)
        player.clearVideoFrameMetadataListener(frameListener)
    }

    private fun drain() {
        if (pending < 0) {
            active = false
            return
        }
        // Garde-fou : si aucune image n'est revenue (même position), on ne reste pas bloqué.
        if (inFlight && SystemClock.uptimeMillis() - issuedAt < 400) return
        val target = pending
        pending = -1
        inFlight = true
        active = true
        issuedAt = SystemClock.uptimeMillis()
        // Pendant le glissement on saute à l'image clé la plus proche (instantané) ; au lâcher, position exacte.
        player.setSeekParameters(if (exact) SeekParameters.EXACT else SeekParameters.CLOSEST_SYNC)
        player.seekTo(target)
    }
}

private enum class PlayerIcon { PLAY, PAUSE, FRAME_BACK, FRAME_NEXT, PREVIOUS, NEXT, BACK, TRASH, SHARE, MORE }

@Composable
private fun RoundButton(icon: PlayerIcon, size: Dp, filled: Boolean = false, danger: Boolean = false, onClick: () -> Unit) {
    val tint = if (filled) SurfColors.OnAqua else if (danger) SurfColors.Alert else Color.White
    Box(
        Modifier
            .size(size)
            .clip(CircleShape)
            .background(if (filled) SurfColors.Aqua else Color(0x80000000))
            .border(1.dp, if (filled) Color.Transparent else Color(0xFF3B5565), CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(size * 0.5f)) {
            val w = this.size.width
            val h = this.size.height
            val stroke = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round)
            fun triangle(left: Float, right: Float, pointRight: Boolean): Path = Path().apply {
                if (pointRight) {
                    moveTo(left, h * 0.1f); lineTo(left, h * 0.9f); lineTo(right, h * 0.5f)
                } else {
                    moveTo(right, h * 0.1f); lineTo(right, h * 0.9f); lineTo(left, h * 0.5f)
                }
                close()
            }
            when (icon) {
                PlayerIcon.PLAY -> drawPath(triangle(w * 0.2f, w * 0.9f, true), tint)
                PlayerIcon.PAUSE -> {
                    drawRect(tint, Offset(w * 0.2f, h * 0.1f), androidx.compose.ui.geometry.Size(w * 0.22f, h * 0.8f))
                    drawRect(tint, Offset(w * 0.58f, h * 0.1f), androidx.compose.ui.geometry.Size(w * 0.22f, h * 0.8f))
                }
                // Image précédente : barre + triangle vers la gauche ; image suivante : l'inverse.
                PlayerIcon.FRAME_BACK -> {
                    drawRect(tint, Offset(w * 0.1f, h * 0.1f), androidx.compose.ui.geometry.Size(w * 0.14f, h * 0.8f))
                    drawPath(triangle(w * 0.35f, w * 0.95f, false), tint)
                }
                PlayerIcon.FRAME_NEXT -> {
                    drawRect(tint, Offset(w * 0.76f, h * 0.1f), androidx.compose.ui.geometry.Size(w * 0.14f, h * 0.8f))
                    drawPath(triangle(w * 0.05f, w * 0.65f, true), tint)
                }
                PlayerIcon.PREVIOUS -> {
                    drawLine(tint, Offset(w * 0.65f, h * 0.15f), Offset(w * 0.3f, h * 0.5f), strokeWidth = 2.5.dp.toPx(), cap = StrokeCap.Round)
                    drawLine(tint, Offset(w * 0.3f, h * 0.5f), Offset(w * 0.65f, h * 0.85f), strokeWidth = 2.5.dp.toPx(), cap = StrokeCap.Round)
                }
                PlayerIcon.NEXT -> {
                    drawLine(tint, Offset(w * 0.35f, h * 0.15f), Offset(w * 0.7f, h * 0.5f), strokeWidth = 2.5.dp.toPx(), cap = StrokeCap.Round)
                    drawLine(tint, Offset(w * 0.7f, h * 0.5f), Offset(w * 0.35f, h * 0.85f), strokeWidth = 2.5.dp.toPx(), cap = StrokeCap.Round)
                }
                PlayerIcon.BACK -> {
                    drawLine(tint, Offset(w * 0.8f, h * 0.5f), Offset(w * 0.2f, h * 0.5f), strokeWidth = 2.5.dp.toPx(), cap = StrokeCap.Round)
                    drawLine(tint, Offset(w * 0.2f, h * 0.5f), Offset(w * 0.5f, h * 0.2f), strokeWidth = 2.5.dp.toPx(), cap = StrokeCap.Round)
                    drawLine(tint, Offset(w * 0.2f, h * 0.5f), Offset(w * 0.5f, h * 0.8f), strokeWidth = 2.5.dp.toPx(), cap = StrokeCap.Round)
                }
                PlayerIcon.SHARE -> {
                    // Trois points reliés : le symbole habituel du partage.
                    val a = Offset(w * 0.75f, h * 0.2f)
                    val b = Offset(w * 0.25f, h * 0.5f)
                    val c = Offset(w * 0.75f, h * 0.8f)
                    drawLine(tint, a, b, strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
                    drawLine(tint, b, c, strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
                    drawCircle(tint, 3.2.dp.toPx(), a)
                    drawCircle(tint, 3.2.dp.toPx(), b)
                    drawCircle(tint, 3.2.dp.toPx(), c)
                }
                PlayerIcon.MORE -> {
                    drawCircle(tint, 2.2.dp.toPx(), Offset(w * 0.5f, h * 0.2f))
                    drawCircle(tint, 2.2.dp.toPx(), Offset(w * 0.5f, h * 0.5f))
                    drawCircle(tint, 2.2.dp.toPx(), Offset(w * 0.5f, h * 0.8f))
                }
                PlayerIcon.TRASH -> {
                    drawLine(tint, Offset(w * 0.1f, h * 0.22f), Offset(w * 0.9f, h * 0.22f), strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
                    drawLine(tint, Offset(w * 0.38f, h * 0.1f), Offset(w * 0.62f, h * 0.1f), strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
                    val body = Path().apply {
                        moveTo(w * 0.2f, h * 0.22f); lineTo(w * 0.28f, h * 0.92f); lineTo(w * 0.72f, h * 0.92f); lineTo(w * 0.8f, h * 0.22f)
                    }
                    drawPath(body, tint, style = stroke)
                }
            }
        }
    }
}

@Composable
private fun SpeedChip(text: String, selected: Boolean, onClick: () -> Unit) {
    Text(
        text,
        color = if (selected) SurfColors.OnAqua else Color.White,
        fontSize = 13.sp,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier
            .clip(RoundedCornerShape(20.dp))
            .background(if (selected) SurfColors.Aqua else Color(0x80000000))
            .border(1.dp, Color(0xFF3B5565), RoundedCornerShape(20.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
    )
}

@Composable
private fun JudgeButton(text: String, selected: Boolean, color: Color, onClick: () -> Unit) {
    Text(
        (if (selected) "✓ " else "") + text,
        color = if (selected) Color.Black else Color.White,
        fontSize = 14.sp,
        fontWeight = FontWeight.Bold,
        modifier = Modifier
            .clip(RoundedCornerShape(24.dp))
            .background(if (selected) color else Color(0xB3000000))
            .border(2.dp, color, RoundedCornerShape(24.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 12.dp),
    )
}

/** Ouvre le partage Android pour le clip : messagerie, réseaux, Drive… */
internal fun shareVideo(context: android.content.Context, video: LibraryVideo) {
    // Le fichier part sous le nom du surfeur (« Dorian vague 2 12h36 07-12.mp4 ») quand on sait qui surfe.
    val uri = try {
        com.surfcam.app.data.library.ShareNames.shareUri(context, video, com.surfcam.app.data.library.VideoLibrary(context).list())
    } catch (_: Exception) {
        video.uri
    }
    val send = android.content.Intent(android.content.Intent.ACTION_SEND)
        .setType("video/mp4")
        .putExtra(android.content.Intent.EXTRA_STREAM, uri)
        .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
    context.startActivity(android.content.Intent.createChooser(send, "Partager le clip").addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
}

private fun formatClock(ms: Long): String {
    val tenths = ms / 100
    return "%d:%02d,%d".format(tenths / 600, tenths / 10 % 60, tenths % 10)
}
