package com.surfcam.app.presentation

import android.content.Intent
import android.provider.Settings
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalContext
import com.surfcam.app.service.DoNotDisturb
import com.surfcam.app.domain.geometry.DistanceEstimator
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.border
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.text.style.TextAlign
import android.os.PowerManager
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.ui.graphics.StrokeCap
import android.os.SystemClock
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.platform.LocalView
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import com.surfcam.app.data.engine.EngineState
import com.surfcam.app.data.engine.Phase
import com.surfcam.app.data.engine.RecordingEngine
import com.surfcam.app.data.engine.SessionOptions
import com.surfcam.app.data.engine.TrialSetup
import com.surfcam.app.domain.model.CaptureConfig
import com.surfcam.app.presentation.theme.SurfColors
import com.surfcam.app.presentation.theme.SurfCamTheme
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers

private const val SLEEP_AFTER_MS = 60_000L

@Composable
fun RecordingScreen(
    engine: RecordingEngine,
    onOpenHome: () -> Unit,
    onOpenLibrary: () -> Unit,
    onOpenGimbal: () -> Unit,
    options: SessionOptions,
    hasCamera: Boolean,
    crashReport: String?,
    onDismissCrash: () -> Unit,
    onOptionsChange: (SessionOptions) -> Unit,
    onStartSession: () -> Unit,
    onStopSession: () -> Unit,
) {
    val state by engine.state.collectAsStateWithLifecycle()
    val running = state.phase == Phase.RUNNING || state.phase == Phase.STARTING
    var showInfo by rememberSaveable { mutableStateOf(false) }

    // Aperçu seul tant que l'écran est visible et qu'aucune session n'est en cours.
    val lifecycleOwner = LocalLifecycleOwner.current
    var resumed by remember { mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) resumed = true
            if (event == Lifecycle.Event.ON_PAUSE) resumed = false
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(state.phase, resumed, hasCamera, options.trueFive, options.detector) {
        val idle = state.phase == Phase.IDLE || state.phase == Phase.PREVIEW
        if (resumed && hasCamera && idle) {
            engine.startPreview(options)
        } else if (!resumed) {
            engine.stopPreview()
        }
    }

    // Écran noir après une minute sans toucher pendant une session ; un toucher le réveille.
    val view = LocalView.current
    var lastTouch by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    var asleep by remember { mutableStateOf(false) }
    LaunchedEffect(running, options.sleepScreen) {
        asleep = false
        lastTouch = SystemClock.elapsedRealtime()
        if (!running || !options.sleepScreen) return@LaunchedEffect
        while (true) {
            delay(1_000)
            if (!asleep && SystemClock.elapsedRealtime() - lastTouch >= SLEEP_AFTER_MS) asleep = true
        }
    }
    DisposableEffect(asleep) {
        val window = (view.context as? android.app.Activity)?.window
        window?.attributes = window?.attributes?.also { it.screenBrightness = if (asleep) 0.01f else -1f }
        com.surfcam.app.data.engine.EnergyMeter.screenDark = asleep
        onDispose {
            window?.attributes = window?.attributes?.also { it.screenBrightness = -1f }
        }
    }
    val deviceForSleep by rememberDeviceStatus()

    val startGuarded = { onStartSession() }

    SurfCamTheme {
        if (crashReport != null) CrashDialog(crashReport, onDismissCrash)
        if (showInfo) InfoDialog(state, options, onOptionsChange, engine, running, onOpenGimbal = { showInfo = false; onOpenGimbal() }) { showInfo = false }
        Surface(
            modifier = Modifier.fillMaxSize().pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        awaitPointerEvent(PointerEventPass.Initial)
                        lastTouch = SystemClock.elapsedRealtime()
                    }
                }
            },
            color = MaterialTheme.colorScheme.background,
        ) {
            Box(Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(Modifier.weight(1f).fillMaxHeight()) {
                        Viewfinder(engine, state, hasCamera, options, onOptionsChange, Modifier.fillMaxSize(), onBack = onOpenHome)
                        // Pastille de qualité : un toucher passe 4K → HD → FHD → 4K. Figée pendant une session (la caméra est
                        // réglée au démarrage).
                        QualityBadge(options, running, Modifier.align(androidx.compose.ui.Alignment.BottomEnd).padding(10.dp)) {
                            onOptionsChange(options.nextQuality())
                        }
                    }
                    SideControls(
                        state, running, options, onOptionsChange, engine,
                        onOpenLibrary, onOpenHome, { showInfo = true }, startGuarded, onStopSession,
                    )
                }
                if (asleep) SleepOverlay(deviceForSleep) {
                    asleep = false
                    lastTouch = SystemClock.elapsedRealtime()
                }
            }
        }
    }
}

@Composable
private fun QualityBadge(options: SessionOptions, running: Boolean, modifier: Modifier, onTap: () -> Unit) {
    Surface(
        modifier = modifier.badgeClickable(!running, onTap),
        shape = androidx.compose.foundation.shape.RoundedCornerShape(50),
        color = androidx.compose.ui.graphics.Color.Black.copy(alpha = if (running) 0.35f else 0.6f),
        border = androidx.compose.foundation.BorderStroke(1.5.dp, if (running) SurfColors.Muted else SurfColors.Foam),
    ) {
        Text(
            "${options.qualityBadge} · ${options.targetFps}",
            color = if (running) SurfColors.Muted else SurfColors.Foam,
            fontSize = 15.sp,
            fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
        )
    }
}

private fun Modifier.badgeClickable(enabled: Boolean, onClick: () -> Unit): Modifier =
    this.then(Modifier.clip(androidx.compose.foundation.shape.RoundedCornerShape(50)).clickable(enabled = enabled, onClick = onClick))

// ---------------------------------------------------------------------------------------------
// Viseur : l'image de la caméra, avec l'état de la session en pastilles par-dessus.
// ---------------------------------------------------------------------------------------------

@Composable
private fun Viewfinder(
    engine: RecordingEngine, state: EngineState, hasCamera: Boolean,
    options: SessionOptions, onOptionsChange: (SessionOptions) -> Unit,
    modifier: Modifier, onBack: () -> Unit = {},
) {
    val context = LocalContext.current
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val running = state.phase == Phase.RUNNING
    val preview = state.phase == Phase.PREVIEW
    val horizon by rememberHorizonAngle()
    val device by rememberDeviceStatus()
    val rotationDegrees = when (LocalView.current.display?.rotation) {
        android.view.Surface.ROTATION_90 -> 90
        android.view.Surface.ROTATION_180 -> 180
        android.view.Surface.ROTATION_270 -> 270
        else -> 0
    }
    var drawingPeak by remember { mutableStateOf(false) }
    var showCrop by rememberSaveable { mutableStateOf(false) }
    var leveling by remember { mutableStateOf(false) }
    val gimbalState by remember { com.surfcam.app.data.gimbal.GimbalHub.link(context) }.state.collectAsStateWithLifecycle()
    val gimbalConnected = gimbalState.connected
    // À l'aperçu, on se relie au gimbal déjà choisi : les réglages d'horizon sont alors disponibles avant de lancer.
    LaunchedEffect(preview) {
        val address = context.getSharedPreferences("gimbal", android.content.Context.MODE_PRIVATE).getString("address", null)
        val link = com.surfcam.app.data.gimbal.GimbalHub.link(context)
        val allowed = androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.BLUETOOTH_CONNECT) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (preview && address != null && allowed && !link.state.value.connected && !link.state.value.connecting) link.connect(address)
    }
    LaunchedEffect(leveling) { if (leveling) { delay(12_000); leveling = false } }
    LaunchedEffect(state.message) { if (state.message != null) leveling = false }

    Box(
        modifier = modifier.clip(RoundedCornerShape(20.dp)).background(Color.Black),
        contentAlignment = Alignment.Center,
    ) {
        AndroidView(
            modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f),
            factory = { ctx ->
                SurfaceView(ctx).apply {
                    holder.setFixedSize(CaptureConfig.PREVIEW_WIDTH, CaptureConfig.PREVIEW_HEIGHT)
                    holder.addCallback(object : SurfaceHolder.Callback {
                        override fun surfaceCreated(h: SurfaceHolder) = engine.setPreviewSurface(h.surface)
                        override fun surfaceChanged(h: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
                        override fun surfaceDestroyed(h: SurfaceHolder) = engine.setPreviewSurface(null)
                    })
                }
            },
        )

        // Un seul horizon : une ligne en pointillés au centre de l'image, verte quand le téléphone est de niveau.
        if (hasCamera) horizon?.takeIf { kotlin.math.abs(it) <= 30f }?.let { angle ->
            val color = levelColor(angle)
            Canvas(Modifier.fillMaxWidth().aspectRatio(16f / 9f)) {
                val c = Offset(size.width / 2, size.height / 2)
                val half = size.width * 0.3f
                val a = Math.toRadians(-angle.toDouble())
                val dx = (kotlin.math.cos(a) * half).toFloat()
                val dy = (kotlin.math.sin(a) * half).toFloat()
                drawLine(color.copy(alpha = 0.9f), Offset(c.x - dx, c.y - dy), Offset(c.x + dx, c.y + dy), strokeWidth = 2.dp.toPx(),
                    pathEffect = androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(14.dp.toPx(), 8.dp.toPx())))
                drawLine(Color.White.copy(alpha = 0.4f), Offset(c.x - 14.dp.toPx(), c.y), Offset(c.x + 14.dp.toPx(), c.y), strokeWidth = 1.5.dp.toPx())
            }
        }

        // Option « Cadre du ×5 » : à l'aperçu, ce que filmera le téléobjectif, au centre de la vue large (rapport zoom ÷ 5).
        val teleFrame = remember { context.getSharedPreferences("affichage", android.content.Context.MODE_PRIVATE).getBoolean("cadre5", false) }
        if (teleFrame && preview && state.zoom < 4.9f) {
            val frac = (state.zoom / 5f).coerceIn(0.1f, 1f)
            Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f), contentAlignment = Alignment.Center) {
                Box(Modifier.fillMaxWidth(frac).aspectRatio(16f / 9f).border(2.dp, Color.White.copy(alpha = 0.85f), RoundedCornerShape(4.dp))) {
                    Text("×5", color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(4.dp).clip(RoundedCornerShape(4.dp)).background(Color(0x99000000)).padding(horizontal = 5.dp, vertical = 1.dp))
                }
            }
        }

        // Cadres des surfeurs vus par la détection ; en rouge celui qui surfe.
        state.analysis?.let { snapshot ->
            Canvas(Modifier.fillMaxWidth().aspectRatio(16f / 9f)) {
                for (box in snapshot.boxes) {
                    drawRect(
                        color = if (box.riding) SurfColors.Alert else SurfColors.Aqua.copy(alpha = 0.8f),
                        topLeft = Offset(box.left * size.width, box.top * size.height),
                        size = Size((box.right - box.left) * size.width, (box.bottom - box.top) * size.height),
                        style = Stroke(width = if (box.riding) 2.5.dp.toPx() else 1.dp.toPx()),
                    )
                }
            }
        }

        // Toucher l'image : mise au point sur ce point. Pincer : zoom, avant de lancer seulement.
        val currentZoom by rememberUpdatedState(state.zoom)
        var ring by remember { mutableStateOf<Offset?>(null) }
        LaunchedEffect(ring) { if (ring != null) { delay(1_500); ring = null } }
        Box(
            Modifier
                .fillMaxSize()
                .pointerInput(rotationDegrees) {
                    detectTapGestures { p ->
                        val areaH = size.width * 9f / 16f
                        val offsetY = (size.height - areaH) / 2f
                        val nx = p.x / size.width
                        val ny = (p.y - offsetY) / areaH
                        if (nx in 0f..1f && ny in 0f..1f) {
                            engine.focusAt(nx, ny, rotationDegrees)
                            ring = p
                        }
                    }
                }
                .pointerInput(Unit) {
                    detectTransformGestures { _, _, zoomChange, _ ->
                        if (zoomChange != 1f && engine.state.value.phase != Phase.RUNNING) engine.setZoom(currentZoom * zoomChange)
                    }
                },
        )
        ring?.let { p ->
            Canvas(Modifier.fillMaxSize()) { drawCircle(SurfColors.Warn, radius = 34.dp.toPx(), center = p, style = Stroke(width = 2.dp.toPx())) }
        }
        // Repère de comparaison uniquement sur l'écran. L'encodeur conserve le ×5 entier.
        if (showCrop && state.lensBadgeOk == true) {
            Canvas(Modifier.fillMaxWidth().aspectRatio(16f / 9f)) {
                drawRect(Color(0xFFFFD35E), Offset(size.width / 4, size.height / 4),
                    Size(size.width / 2, size.height / 2), style = Stroke(width = 1.5.dp.toPx()))
            }
        }
        if (preview) PeakZoneTool(engine, state, drawingPeak) { drawingPeak = false }

        if (!hasCamera) {
            Text("Autorise l'accès à la caméra pour voir l'image", color = SurfColors.Muted, style = MaterialTheme.typography.bodyLarge)
        }

        // ---- Bandeau du haut : retour et état à gauche ; inclinaison et batteries à droite. ----
        var manualLevel by remember { mutableStateOf(false) }
        LaunchedEffect(state.message) {
            // Le redressement automatique n'a pas suffi : les flèches de réglage manuel apparaissent.
            val m = state.message ?: return@LaunchedEffect
            if (m.contains("pas tout à fait droit") || m.contains("n'a pas réagi")) manualLevel = true
        }
        Row(
            Modifier.align(Alignment.TopStart).fillMaxWidth().padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (!running) {
                Box(
                    Modifier.size(40.dp).clip(CircleShape).background(SurfColors.Night.copy(alpha = 0.7f)).clickable(onClick = onBack),
                    contentAlignment = Alignment.Center,
                ) { Text("‹", color = SurfColors.Foam, fontSize = 24.sp, fontWeight = FontWeight.Bold) }
            }
            if (state.clipActive) {
                Row(
                    Modifier.clip(RoundedCornerShape(50)).background(SurfColors.Alert).padding(horizontal = 11.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.size(8.dp).clip(CircleShape).background(Color.White))
                    Spacer(Modifier.width(6.dp))
                    Text("REC", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
            } else {
                val (label, color) = statusPill(state)
                Pill(label, color)
            }
            if (running) {
                var now by remember { mutableStateOf(System.currentTimeMillis()) }
                LaunchedEffect(Unit) { while (true) { now = System.currentTimeMillis(); delay(1_000) } }
                val secs = ((now - state.startedAtMs).coerceAtLeast(0L) / 1000).toInt()
                InfoChip("%d:%02d:%02d · %d vague%s".format(secs / 3600, secs / 60 % 60, secs % 60, state.waves, if (state.waves > 1) "s" else ""), SurfColors.Foam)
                // Note du caméraman en direct : part du temps d'attente avec un surfeur dans le cadre.
                engine.framedShare()?.let { sh -> InfoChip("cadre %d %%".format((sh * 100).toInt()), if (sh >= 0.6) SurfColors.Ok else if (sh >= 0.35) SurfColors.Warn else SurfColors.Alert) }
            }
            Spacer(Modifier.weight(1f))
            // Objectif : affiché seulement s'il y a un problème (×5 non confirmé pendant la session).
            if (running && state.lens == com.surfcam.app.data.camera.Lens.TELE && !state.opticalZoom) InfoChip("×5 non confirmé", SurfColors.Alert)
            // Indicateur d'objectif, toujours visible (aperçu et tournage) : vert = vrai ×5, orange = recadré ou zoom numérique.
            state.lensBadge?.let {
                val ok = state.lensBadgeOk
                InfoChip(if (showCrop && ok == true) "×5 · repère ×10" else it,
                    when (ok) { true -> SurfColors.Ok; false -> SurfColors.Warn; null -> SurfColors.Foam },
                    Modifier.clickable(enabled = ok == true) { showCrop = !showCrop })
            }
            // Inclinaison seule : un toucher redresse tout seul ; un appui long montre les flèches de réglage manuel.
            horizon?.takeIf { kotlin.math.abs(it) <= 30f }?.let { angle ->
                val tilted = kotlin.math.abs(angle) > 0.3f
                Text(
                    if (leveling) "…" else "%+.1f°".format(angle).replace('.', ','),
                    color = if (leveling) SurfColors.Aqua else levelColor(angle), fontSize = 15.sp, fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.widthIn(min = 64.dp).clip(RoundedCornerShape(50)).background(SurfColors.Night.copy(alpha = 0.85f))
                        .border(1.dp, if (tilted && !leveling) levelColor(angle).copy(alpha = 0.7f) else Color.Transparent, RoundedCornerShape(50))
                        .pointerInput(tilted, leveling, state.clipActive) {
                            detectTapGestures(
                                onTap = {
                                    if (tilted && !leveling && !state.clipActive) {
                                        leveling = true
                                        engine.levelNow(rotationDegrees)
                                        haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress)
                                    }
                                },
                                onLongPress = { manualLevel = !manualLevel },
                            )
                        }
                        .padding(horizontal = 14.dp, vertical = 9.dp),
                )
            }
            // Batteries : téléphone (et sa température), puis gimbal.
            val d = device
            val parts = buildList {
                if (d != null && d.batteryPercent >= 0) add(Triple("Tél", "${d.batteryPercent} %" + (d.temperatureC?.let { " · %.0f°".format(it) } ?: ""),
                    if (d.batteryPercent in 0..15 && !d.charging) SurfColors.Alert else d.temperatureC?.let { temperatureColor(it) } ?: SurfColors.Foam))
                if (gimbalConnected) gimbalState.battery?.let { b -> add(Triple("Gimbal", "$b %", if (b <= 15) SurfColors.Alert else SurfColors.Foam)) }
            }
            if (parts.isNotEmpty()) Row(
                Modifier.clip(RoundedCornerShape(50)).background(SurfColors.Night.copy(alpha = 0.8f)).padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically,
            ) {
                parts.forEach { (label, value, color) ->
                    Text(label, color = SurfColors.Muted, fontSize = 11.sp)
                    Text(value, color = color, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }

        // Pastilles de réglage, sur leur propre ligne : le bandeau du haut n'a pas la place pour elles.
        if (!running && state.phase == Phase.PREVIEW && !drawingPeak) {
            val ctx = LocalContext.current
            var tick by remember { mutableStateOf(0) }
            val ready = remember(tick, options) { TrialSetup.ready(ctx, options) }
            val auto = remember(tick, options) { TrialSetup.active(ctx, options) }
            val sides = remember(tick) { TrialSetup.cameramanOn(ctx) }
            Row(Modifier.align(Alignment.TopStart).padding(start = 12.dp, top = 60.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                InfoChip(
                    if (ready) "✓ Essai ×5 prêt" else "⚠ À régler · toucher ici",
                    if (ready) SurfColors.Ok else SurfColors.Warn,
                    Modifier.clickable(enabled = !ready) { onOptionsChange(TrialSetup.apply(ctx, options)); tick++ },
                )
                InfoChip(
                    if (auto) "Pic auto" else if (sides) "Côtés" else "Réf. 16/12",
                    if (auto) SurfColors.Aqua else SurfColors.Muted,
                    Modifier.clickable { onOptionsChange(TrialSetup.next(ctx, options)); tick++ },
                )
                // Filet de sécurité : sans la session entière, une vague que l'appli n'a pas vue est perdue.
                InfoChip(
                    if (options.fullSession) "Session entière : oui · ${options.gigabytesPerHour()} Go/h" else "Session entière : non",
                    if (options.fullSession) SurfColors.Ok else SurfColors.Warn,
                    Modifier.clickable { onOptionsChange(options.copy(fullSession = !options.fullSession)) },
                )
            }
        }

        // ---- Messages, sous le bandeau du haut, centrés. ----
        val notice = banner(state)
        // Un message d'erreur reste affiché tant que la session n'a pas redémarré : il ne disparaît plus tout seul.
        LaunchedEffect(notice?.first, state.phase) { if (notice != null && state.phase != Phase.ERROR) { delay(4_000); engine.dismissNotice() } }
        Column(
            Modifier.align(Alignment.TopCenter).padding(top = 58.dp).fillMaxWidth(0.62f),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (running && state.followNote.isNotEmpty()) InfoChip(state.followNote, SurfColors.Foam)
            notice?.let { (text, color) ->
                Text(
                    text, color = color, fontSize = 13.sp, maxLines = 3, textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    modifier = Modifier.clip(RoundedCornerShape(12.dp)).clickable { engine.dismissNotice() }
                        .background(SurfColors.Night.copy(alpha = 0.9f)).padding(horizontal = 14.dp, vertical = 8.dp),
                )
            }
        }

        // ---- Bandeau du bas : actions à gauche, zoom à droite (avant de lancer). ----
        Row(
            Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Horizon : ↺ / ↻ par pas de 1° ou 0,1° (appui long = répété), et « Auto » d'après le capteur de gravité.
            if (manualLevel && gimbalConnected && !state.clipActive && !drawingPeak) {
                HorizonControl(onNudge = { d -> engine.nudgeHorizon(d); haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.TextHandleMove) })
            }
            if (running) {
                var talking by remember { mutableStateOf(false) }
                var flagged by remember { mutableStateOf(0) }
                val askMic = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { ok ->
                    if (ok) talking = com.surfcam.app.data.engine.VoiceNote.start(context)
                }
                DisposableEffect(Unit) { onDispose { com.surfcam.app.data.engine.VoiceNote.stop(context); talking = false } }
                ActionChip(if (talking) "● Finir la note" else "Note vocale", highlighted = talking) {
                    if (talking) {
                        com.surfcam.app.data.engine.VoiceNote.stop(context)
                        talking = false
                    } else if (androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                        talking = com.surfcam.app.data.engine.VoiceNote.start(context)
                    } else {
                        askMic.launch(android.Manifest.permission.RECORD_AUDIO)
                    }
                }
                ActionChip(if (flagged > 0) "Problème noté ($flagged)" else "Problème ici", highlighted = false) {
                    engine.markProblem()
                    flagged++
                    haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress)
                }
            }
            if (state.focusMode != com.surfcam.app.data.camera.Camera2Source.FocusMode.AUTO && (preview || running)) {
                ActionChip("Remettre la mise au point auto", highlighted = false) { engine.setFocusMode(com.surfcam.app.data.camera.Camera2Source.FocusMode.AUTO) }
            }
            Spacer(Modifier.weight(1f))
        }
        if (preview) ZoomDial(state, engine, Modifier.align(Alignment.BottomCenter).padding(bottom = 10.dp))
    }
}

/**
 * Réglage de l'horizon sur l'écran de tournage : l'angle actuel au centre (vert quand c'est droit), ↺ / ↻ pour tourner l'image,
 * le pas (1° ou 0,1°) et « Auto ». Un appui long sur une flèche répète le pas.
 */
@Composable
private fun HorizonControl(onNudge: (Float) -> Unit) {
    var fine by remember { mutableStateOf(false) }
    val step = if (fine) 0.1f else 1f
    val shape = RoundedCornerShape(50)
    Row(
        Modifier.clip(shape).background(SurfColors.Night.copy(alpha = 0.82f)).border(1.dp, Color.White.copy(alpha = 0.16f), shape),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RepeatButton("↺", "Tourner l'horizon à gauche") { onNudge(step) }
        RepeatButton("↻", "Tourner l'horizon à droite") { onNudge(-step) }
        Text(
            if (fine) "0,1°" else "1°", color = SurfColors.Foam, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.clip(shape).clickable { fine = !fine }.background(Color.White.copy(alpha = 0.10f)).padding(horizontal = 10.dp, vertical = 7.dp),
        )
    }
}

/** Bouton rond : un appui = une fois ; appui long = répété toutes les 0,25 s. */
@Composable
private fun RepeatButton(symbol: String, description: String, onStep: () -> Unit) {
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val latest = androidx.compose.runtime.rememberUpdatedState(onStep)
    Box(
        Modifier.size(44.dp).clip(CircleShape).pointerInput(Unit) {
            detectTapGestures(onPress = {
                latest.value()
                val job = scope.launch { delay(450); while (true) { latest.value(); delay(250) } }
                tryAwaitRelease()
                job.cancel()
            })
        },
        contentAlignment = Alignment.Center,
    ) { Text(symbol, color = SurfColors.Foam, fontSize = 22.sp, fontWeight = FontWeight.Bold) }
}

/** Un bouton posé sur l'image : pastille sombre, texte clair ; claire quand l'action est en cours ou faite. */
@Composable
private fun ActionChip(text: String, highlighted: Boolean, onClick: () -> Unit) {
    Text(
        text,
        color = if (highlighted) SurfColors.Night else SurfColors.Foam,
        fontSize = 13.sp,
        fontWeight = FontWeight.Medium,
        maxLines = 1,
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(if (highlighted) SurfColors.Foam else SurfColors.Night.copy(alpha = 0.82f))
            .border(1.dp, Color.White.copy(alpha = 0.16f), RoundedCornerShape(50))
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
    )
}

/** Avant de lancer : ×1, ×2 et ×5 pour viser. Pendant le tournage, l'appli est toujours au ×5 optique. */
/**
 * Zoom à la manière de Google Caméra : la valeur dans une pastille, au-dessus d'une règle graduée (1 · 2 · 5) qu'on fait glisser
 * pour un réglage continu ; toucher un chiffre y va directement. Échelle logarithmique, comme sur le Pixel.
 */
@Composable
private fun ZoomDial(state: EngineState, engine: RecordingEngine, modifier: Modifier = Modifier) {
    val minZ = state.minZoom.coerceAtLeast(0.5f)
    val maxZ = minOf(state.maxZoom, 5f)
    if (maxZ <= minZ + 0.05f) return
    val lnMin = kotlin.math.ln(minZ)
    val lnMax = kotlin.math.ln(maxZ)
    val zoom = rememberUpdatedState(state.zoom)
    val labels = listOf(0.5f, 1f, 2f, 5f).filter { it >= minZ - 0.01f && it <= maxZ + 0.01f }
    val widthDp = 300.dp
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            "×" + "%.1f".format(state.zoom).replace('.', ',').removeSuffix(",0"),
            color = SurfColors.Night, fontSize = 15.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.clip(RoundedCornerShape(50)).background(Color(0xFFFFE0CC)).padding(horizontal = 14.dp, vertical = 6.dp),
        )
        Box(
            Modifier.width(widthDp).height(50.dp).clip(RoundedCornerShape(50)).background(Color(0xCC1A1210))
                .pointerInput(minZ, maxZ) {
                    val start = 18.dp.toPx()
                    val span = size.width - 2 * start
                    fun zoomAt(x: Float) = kotlin.math.exp(lnMin + ((x - start) / span).coerceIn(0f, 1f) * (lnMax - lnMin)).toFloat()
                    // Le téléphone ne passe sur le vrai téléobjectif qu'à ×5,0 tout rond : on colle sur les chiffres (×4,8 → ×5).
                    fun snap(z: Float): Float {
                        val near = labels.minByOrNull { kotlin.math.abs(kotlin.math.ln(it / z)) } ?: return z
                        return if (kotlin.math.abs(kotlin.math.ln(near / z)) < 0.05f || (near == 5f && z >= 4.7f)) near else z
                    }
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        val x0 = down.position.x
                        val z0 = zoom.value
                        var moved = false
                        while (true) {
                            val ev = awaitPointerEvent()
                            val c = ev.changes.firstOrNull() ?: break
                            if (!c.pressed) break
                            val dx = c.position.x - x0
                            if (kotlin.math.abs(dx) > 6f) moved = true
                            if (moved) {
                                // Glisser : la règle se déplace sous le doigt (vers la gauche = zoom plus fort).
                                val ln = (kotlin.math.ln(z0) + dx / span * (lnMax - lnMin)).coerceIn(lnMin, lnMax)
                                engine.setZoom(snap(kotlin.math.exp(ln)))
                            }
                            c.consume()
                        }
                        if (!moved) {
                            // Toucher près d'un chiffre : exactement ce zoom.
                            val z = zoomAt(x0)
                            val near = labels.minByOrNull { kotlin.math.abs(kotlin.math.ln(it / z)) }
                            engine.setZoom(if (near != null && kotlin.math.abs(kotlin.math.ln(near / z)) < 0.18f) near else snap(z))
                        }
                    }
                },
        ) {
            Canvas(Modifier.fillMaxSize()) {
                val start = 18.dp.toPx()
                val span = size.width - 2 * start
                fun xOf(z: Float) = start + ((kotlin.math.ln(z) - lnMin) / (lnMax - lnMin)) * span
                // Graduations fines tous les 0,1 (ln), plus hautes aux chiffres.
                var z = minZ
                while (z <= maxZ + 0.001f) {
                    val x = xOf(z)
                    val major = labels.any { kotlin.math.abs(it - z) < 0.04f }
                    drawLine(Color(0x99FFFFFF), Offset(x, size.height * (if (major) 0.18f else 0.26f)), Offset(x, size.height * 0.48f), strokeWidth = (if (major) 2f else 1.2f) * density)
                    z += if (z < 1f) 0.1f else if (z < 2f) 0.1f else 0.25f
                }
                val xc = xOf(state.zoom.coerceIn(minZ, maxZ))
                drawRoundRect(Color(0xFFFFE0CC), Offset(xc - 3.dp.toPx(), size.height * 0.12f), androidx.compose.ui.geometry.Size(6.dp.toPx(), size.height * 0.42f), androidx.compose.ui.geometry.CornerRadius(3.dp.toPx()))
            }
            labels.forEach { l ->
                val f = ((kotlin.math.ln(l) - lnMin) / (lnMax - lnMin))
                Text(
                    "%.1f".format(l).replace('.', ',').removeSuffix(",0"),
                    color = Color(0xFFE8C9B8), fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.align(Alignment.BottomStart).padding(bottom = 4.dp)
                        .offset(x = 18.dp + (widthDp - 36.dp) * f - 6.dp),
                )
            }
        }
    }
}

@Composable
private fun ZoomPresets(state: EngineState, engine: RecordingEngine) {
    val presets = listOf(1f, 2f, 5f).filter { it <= state.maxZoom + 0.01f }
    Row(
        Modifier.clip(RoundedCornerShape(50)).background(SurfColors.Night.copy(alpha = 0.82f)).padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        for (ratio in presets) {
            val selected = kotlin.math.abs(state.zoom - ratio) / ratio < 0.06f
            Box(
                Modifier.size(38.dp).clip(CircleShape).background(if (selected) SurfColors.Foam else Color.Transparent).clickable { engine.setZoom(ratio) },
                contentAlignment = Alignment.Center,
            ) {
                Text("×" + ratio.toInt(), color = if (selected) SurfColors.Night else SurfColors.Foam, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun Pill(text: String, color: Color, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(50))
            .background(Color(0xB30B1620))
            .border(1.dp, Color(0x29FFFFFF), RoundedCornerShape(50))
            .padding(start = 10.dp, end = 14.dp, top = 7.dp, bottom = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(Modifier.size(9.dp).clip(CircleShape).background(color))
        Text(text, color = SurfColors.Foam, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
    }
}

/**
 * Avant de lancer : « Définir le pic », puis on trace un rectangle au doigt du début à la fin du pic. Seuls les bords gauche et
 * droit comptent ; ils sont convertis en directions. La zone reste dessinée sur l'aperçu.
 */
@Composable
private fun androidx.compose.foundation.layout.BoxScope.PeakZoneTool(engine: RecordingEngine, state: EngineState, drawing: Boolean, onDone: () -> Unit) {
    val zone by engine.peakZone.collectAsStateWithLifecycle()
    var from by remember { mutableStateOf<Offset?>(null) }
    var to by remember { mutableStateOf<Offset?>(null) }
    // Zone déjà tracée : bande dessinée à sa place pour le zoom courant (state.zoom relu à chaque recomposition).
    val z = zone
    if (z != null && !drawing && state.zoom > 0f) {
        val x0 = engine.previewXOf(z.first)
        val x1 = engine.previewXOf(z.second)
        if (x0 != null && x1 != null) {
            Canvas(Modifier.fillMaxSize()) {
                val areaH = size.width * 9f / 16f
                val top = (size.height - areaH) / 2f
                val l = (x0 * size.width).coerceIn(0f, size.width)
                val r = (x1 * size.width).coerceIn(0f, size.width)
                drawRect(SurfColors.Aqua.copy(alpha = 0.18f), topLeft = Offset(l, top), size = Size(r - l, areaH))
                drawRect(SurfColors.Aqua, topLeft = Offset(l, top), size = Size(r - l, areaH), style = Stroke(width = 2.dp.toPx()))
            }
        }
    }
    if (drawing) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color(0x33000000))
                .pointerInput(Unit) {
                    detectDragGestures(
                        onDragStart = { p -> from = p; to = p },
                        onDrag = { change, _ -> to = change.position },
                        onDragEnd = {
                            val a = from
                            val b = to
                            if (a != null && b != null && size.width > 0) engine.setPeakZoneFromPreview(a.x / size.width, b.x / size.width)
                            from = null
                            to = null
                            onDone()
                        },
                        onDragCancel = { from = null; to = null },
                    )
                },
        )
        val a = from
        val b = to
        if (a != null && b != null) {
            Canvas(Modifier.fillMaxSize()) {
                val tl = Offset(minOf(a.x, b.x), minOf(a.y, b.y))
                val sz = Size(kotlin.math.abs(a.x - b.x), kotlin.math.abs(a.y - b.y))
                drawRect(SurfColors.Warn.copy(alpha = 0.2f), topLeft = tl, size = sz)
                drawRect(SurfColors.Warn, topLeft = tl, size = sz, style = Stroke(width = 2.dp.toPx()))
            }
        }
        InfoChip("Trace un rectangle du début à la fin du pic", SurfColors.Warn, modifier = Modifier.align(Alignment.Center))
    }
}

@Composable
private fun InfoChip(text: String, color: Color, modifier: Modifier = Modifier) {
    Text(
        text,
        color = color,
        fontSize = 12.sp,
        fontWeight = FontWeight.Medium,
        modifier = modifier
            .clip(RoundedCornerShape(50))
            .background(SurfColors.Night.copy(alpha = 0.8f))
            .padding(horizontal = 11.dp, vertical = 5.dp),
    )
}

private fun statusPill(state: EngineState): Pair<String, Color> = when (state.phase) {
    Phase.IDLE -> "Prêt" to SurfColors.Muted
    Phase.PREVIEW -> "Aperçu" to SurfColors.Info
    Phase.STARTING -> "Démarrage…" to SurfColors.Warn
    Phase.ERROR -> "Erreur" to SurfColors.Alert
    Phase.RUNNING -> when {
        state.clipActive -> "Enregistrement d'une vague" to SurfColors.Alert
        state.analysis?.riding == true -> "Vague détectée" to SurfColors.Alert
        state.analysisStatus?.startsWith("Détection indisponible") == true -> "Détection indisponible" to SurfColors.Warn
        state.analysisStatus?.startsWith("Analyse arrêtée") == true -> "Détection arrêtée" to SurfColors.Alert
        state.analysisStatus == "Chargement du modèle…" -> "Chargement de la détection" to SurfColors.Warn
        state.analysisReceived == 0 -> "Aucune image reçue" to SurfColors.Warn
        state.analysis == null -> "Détection prête" to SurfColors.Warn
        else -> "En attente · ${state.analysis.model} · ${state.analysis.inferenceMs} ms" to SurfColors.Ok
    }
}

private fun resolutionLabel(config: CaptureConfig): String {
    val name = if (config.width >= 3840) "4K" else "${config.height}p"
    return "$name · ${config.fps} i/s"
}


/** Message à afficher sur le viseur : alerte en cours, sinon arrêt automatique ou bilan de la dernière session. */
private fun banner(state: EngineState): Pair<String, Color>? {
    state.message?.let { return it to SurfColors.Warn }
    if (state.phase == Phase.IDLE || state.phase == Phase.PREVIEW) {
        state.endedReason?.let { return "Session arrêtée automatiquement : $it. Tes vidéos sont sauvegardées." to SurfColors.Warn }
        state.lastSummary?.let { return it to SurfColors.Foam }
    }
    return null
}

// ---------------------------------------------------------------------------------------------
// Commandes sur le bord droit, dans les bandes noires à côté de l'image, à la manière de l'appareil photo du Pixel.
// ---------------------------------------------------------------------------------------------

@Composable
private fun SideControls(
    state: EngineState,
    running: Boolean,
    options: SessionOptions,
    onOptionsChange: (SessionOptions) -> Unit,
    engine: RecordingEngine,
    onOpenLibrary: () -> Unit,
    onOpenHome: () -> Unit,
    onOpenSettings: () -> Unit,
    onStartSession: () -> Unit,
    onStopSession: () -> Unit,
) {
    val context = LocalContext.current
    var storages by remember { mutableStateOf(engine.storage.available()) }
    LaunchedEffect(running) {
        // Sondé toutes les 3 s : brancher ou retirer une carte SD / une clé USB se voit sans rien faire.
        while (!running) {
            storages = withContext(Dispatchers.IO) { engine.storage.available() }
            delay(3_000)
        }
    }
    val dndAllowed by produceState(DoNotDisturb.isAllowed(context)) {
        while (true) {
            value = DoNotDisturb.isAllowed(context)
            delay(2_000)
        }
    }

    Column(
        modifier = Modifier.width(112.dp).fillMaxHeight(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            RoundIcon(36.dp, on = false, onClick = onOpenSettings) { tint ->
                // Engrenage : anneau, huit dents épaisses et trou central.
                drawCircle(tint, radius = 5.5.dp.toPx(), center = center, style = Stroke(3.dp.toPx()))
                for (k in 0 until 8) {
                    val ang = k * (Math.PI / 4).toFloat()
                    drawLine(
                        tint,
                        Offset(center.x + 6.5.dp.toPx() * kotlin.math.cos(ang), center.y + 6.5.dp.toPx() * kotlin.math.sin(ang)),
                        Offset(center.x + 9.5.dp.toPx() * kotlin.math.cos(ang), center.y + 9.5.dp.toPx() * kotlin.math.sin(ang)),
                        strokeWidth = 3.5.dp.toPx(), cap = StrokeCap.Butt,
                    )
                }
            }
            if (running && state.gimbalStatus != null) {
                RoundIcon(36.dp, on = state.followEnabled, warn = state.gimbalStatus?.startsWith("Gimbal connecté") != true, onClick = { engine.setFollowEnabled(!state.followEnabled) }) { tint ->
                    drawLine(tint, Offset(center.x - 9.dp.toPx(), center.y), Offset(center.x + 9.dp.toPx(), center.y), strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
                    drawLine(tint, Offset(center.x - 9.dp.toPx(), center.y), Offset(center.x - 5.dp.toPx(), center.y - 4.dp.toPx()), strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
                    drawLine(tint, Offset(center.x - 9.dp.toPx(), center.y), Offset(center.x - 5.dp.toPx(), center.y + 4.dp.toPx()), strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
                    drawLine(tint, Offset(center.x + 9.dp.toPx(), center.y), Offset(center.x + 5.dp.toPx(), center.y - 4.dp.toPx()), strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
                    drawLine(tint, Offset(center.x + 9.dp.toPx(), center.y), Offset(center.x + 5.dp.toPx(), center.y + 4.dp.toPx()), strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
                }
            }
        }

        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            // Bouton de prise de vue : rond blanc, point turquoise au repos, carré rouge pendant la session.
            Box(
                Modifier
                    .size(72.dp)
                    .clip(CircleShape)
                    .border(4.dp, SurfColors.Foam, CircleShape)
                    .clickable(onClick = if (running) onStopSession else onStartSession),
                contentAlignment = Alignment.Center,
            ) {
                if (running) {
                    Box(Modifier.size(28.dp).clip(RoundedCornerShape(6.dp)).background(SurfColors.Alert))
                } else {
                    Box(Modifier.size(54.dp).clip(CircleShape).background(SurfColors.Aqua))
                }
            }
        }

        // Vignette de la dernière vague, en bas à droite comme dans Google Caméra.
        val lastThumb by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, state.waves, running) {
            value = withContext(Dispatchers.IO) {
                try {
                    val lib = com.surfcam.app.data.library.VideoLibrary(context)
                    lib.list().filter { !it.pending && com.surfcam.app.domain.library.CleanupPlanner.isWave(it.name) }.maxByOrNull { it.modifiedMs }
                        ?.let { lib.thumbnail(it, 160, 160) }?.asImageBitmap()
                } catch (_: Exception) { null }
            }
        }
        Box(
            Modifier
                .size(56.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .border(2.dp, Color(0x55FFFFFF), CircleShape)
                .clickable(onClick = onOpenLibrary),
            contentAlignment = Alignment.Center,
        ) {
            lastThumb?.let { androidx.compose.foundation.Image(it, null, contentScale = androidx.compose.ui.layout.ContentScale.Crop, modifier = Modifier.fillMaxSize()) }
            if (lastThumb == null) Canvas(Modifier.size(22.dp)) {
                val tri = Path().apply {
                    moveTo(size.width * 0.28f, size.height * 0.15f)
                    lineTo(size.width * 0.28f, size.height * 0.85f)
                    lineTo(size.width * 0.85f, size.height * 0.5f)
                    close()
                }
                drawPath(tri, SurfColors.Aqua)
            }
        }
    }
}

/** Petit bouton rond dessiné à la main ; plein quand [on], contour orange quand [warn]. */
@Composable
private fun RoundIcon(
    size: androidx.compose.ui.unit.Dp,
    on: Boolean,
    warn: Boolean = false,
    onClick: () -> Unit,
    draw: androidx.compose.ui.graphics.drawscope.DrawScope.(Color) -> Unit,
) {
    val tint = if (on) SurfColors.OnAqua else SurfColors.Foam
    Box(
        Modifier
            .size(size)
            .clip(CircleShape)
            .background(if (on) SurfColors.Aqua else Color(0x66000000))
            .border(1.dp, if (warn) SurfColors.Warn else Color(0xFF3B5565), CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(size * 0.6f)) { draw(tint) }
    }
}

/** Pastille de réglage rapide : un toucher change la valeur. */
@Composable
private fun SideChip(text: String, warn: Boolean, wide: Boolean = false, onClick: () -> Unit) {
    Text(
        text,
        color = if (warn) SurfColors.Warn else SurfColors.Foam,
        fontSize = 12.sp,
        fontWeight = FontWeight.SemiBold,
        maxLines = 1,
        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .then(if (wide) Modifier.width(104.dp) else Modifier.width(49.dp))
            .clip(RoundedCornerShape(10.dp))
            .background(Color(0x66000000))
            .border(1.dp, if (warn) SurfColors.Warn else Color(0xFF3B5565), RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 7.dp, horizontal = 2.dp),
    )
}

/**
 * Sélecteur de zoom à la manière de l'appareil photo du Pixel : pastilles 0,5 / 1 / 2 / 5 / 10, et une règle qui apparaît
 * quelques secondes quand le zoom change (pincement ou pastille) et que l'on peut faire glisser pour un réglage fin.
 */
@Composable
private fun ZoomSelector(state: EngineState, engine: RecordingEngine, modifier: Modifier = Modifier) {
    val dual = state.dualWatch
    if (dual != null && (state.phase == Phase.RUNNING || state.phase == Phase.STARTING)) {
        // Double caméra : le plan large détecte au zoom choisi, le téléobjectif ×5 filme en continu.
        Text(
            "Double caméra · large ×${"%.1f".format(dual).replace('.', ',')} détecte · ×5 filme",
            color = SurfColors.Ok,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = modifier.clip(RoundedCornerShape(50)).background(SurfColors.Night.copy(alpha = 0.8f)).padding(horizontal = 12.dp, vertical = 4.dp),
        )
        return
    }
    val watch = state.watchZoom
    if (watch != null && (state.phase == Phase.RUNNING || state.phase == Phase.STARTING)) {
        // Zoom dynamique : surveillance au zoom choisi, téléobjectif ×5 dès qu'un surfeur part.
        val tele = state.zoom >= 4.95f
        Text(
            if (tele) "×5 · surfeur en vue" else "Surveillance ×${"%.1f".format(watch).replace('.', ',')} · ×5 au départ",
            color = if (tele) SurfColors.Ok else SurfColors.Foam,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = modifier.clip(RoundedCornerShape(50)).background(SurfColors.Night.copy(alpha = 0.8f)).padding(horizontal = 12.dp, vertical = 4.dp),
        )
        return
    }
    if (state.lens == com.surfcam.app.data.camera.Lens.TELE) {
        // Tournage : téléobjectif fixe, aucun réglage de zoom possible.
        Text(
            if (state.opticalZoom) "×5 optique · téléobjectif" else "×5 · téléobjectif non confirmé",
            color = if (state.opticalZoom) SurfColors.Ok else SurfColors.Alert,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = modifier.clip(RoundedCornerShape(50)).background(SurfColors.Night.copy(alpha = 0.8f)).padding(horizontal = 12.dp, vertical = 4.dp),
        )
        return
    }
    val presets = listOf(0.5f, 1f, 2f, 5f, 10f).filter { it >= state.minZoom - 0.01f && it <= state.maxZoom + 0.01f }
    var rulerVisible by remember { mutableStateOf(false) }
    LaunchedEffect(state.zoom) {
        rulerVisible = true
        delay(2_000)
        rulerVisible = false
    }
    val currentZoom by rememberUpdatedState(state.zoom)
    val minZ = state.minZoom
    val maxZ = state.maxZoom
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (!state.stabilized) {
            Text(
                "Stabilisation inactive",
                color = SurfColors.Warn,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.clip(RoundedCornerShape(50)).background(SurfColors.Night.copy(alpha = 0.8f)).padding(horizontal = 12.dp, vertical = 4.dp),
            )
        }
        if (!state.opticalZoom && state.zoom > 5.05f && (state.config?.width ?: 9999) <= 1920) {
            Text(
                "Recadrage ×%.0f en 1080p : détail du téléobjectif conservé".format(state.zoom),
                color = SurfColors.Foam,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.clip(RoundedCornerShape(50)).background(SurfColors.Night.copy(alpha = 0.8f)).padding(horizontal = 12.dp, vertical = 4.dp),
            )
        } else if (!state.opticalZoom && state.zoom > 1.05f) {
            Text(
                "Zoom numérique : image moins nette",
                color = SurfColors.Warn,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.clip(RoundedCornerShape(50)).background(SurfColors.Night.copy(alpha = 0.8f)).padding(horizontal = 12.dp, vertical = 4.dp),
            )
        }
        // Avant de lancer, la règle reste affichée : le zoom choisi ici est le zoom de surveillance de la session.
        if ((rulerVisible || state.phase != Phase.RUNNING) && maxZ > minZ) {
            val w = state.zoom.coerceIn(2f, 5f)
            Text(
                if (state.zoom >= 4.95f) "×5 : téléobjectif fixe pendant la session"
                else "Plan large ×${"%.1f".format(w).replace('.', ',')} qui détecte, téléobjectif ×5 qui filme" + if (state.zoom < 1.95f) " (×2 minimum)" else "",
                color = SurfColors.Foam, fontSize = 11.sp,
                modifier = Modifier.clip(RoundedCornerShape(50)).background(SurfColors.Night.copy(alpha = 0.8f)).padding(horizontal = 10.dp, vertical = 3.dp),
            )
            Text(
                "×%.1f".format(state.zoom).replace('.', ','),
                color = SurfColors.Warn,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.clip(RoundedCornerShape(50)).background(SurfColors.Night.copy(alpha = 0.8f)).padding(horizontal = 12.dp, vertical = 4.dp),
            )
            Canvas(
                Modifier
                    .width(240.dp)
                    .height(26.dp)
                    .clip(RoundedCornerShape(13.dp))
                    .background(Color(0x66000000))
                    .pointerInput(minZ, maxZ) {
                        detectHorizontalDragGestures { _, dx ->
                            if (engine.state.value.phase == Phase.RUNNING) return@detectHorizontalDragGestures
                            val span = kotlin.math.ln(maxZ / minZ)
                            engine.setZoom(currentZoom * kotlin.math.exp(-dx / size.width * span))
                        }
                    },
            ) {
                val span = kotlin.math.ln(maxZ / minZ)
                fun xOf(z: Float) = size.width * (0.5f + (kotlin.math.ln(z / currentZoom) / span) * 1.6f)
                var z = minZ
                // Graduations tous les 10 % (échelle logarithmique), plus longues sur les valeurs de référence.
                while (z <= maxZ * 1.001f) {
                    val x = xOf(z)
                    if (x in 0f..size.width) {
                        val major = presets.any { kotlin.math.abs(it - z) / it < 0.04f }
                        drawLine(
                            Color(if (major) 0xFFFFFFFF else 0x88FFFFFF),
                            Offset(x, size.height * (if (major) 0.2f else 0.35f)),
                            Offset(x, size.height * (if (major) 0.8f else 0.65f)),
                            strokeWidth = 1.2.dp.toPx(),
                        )
                    }
                    z *= 1.1f
                }
                drawLine(
                    SurfColors.Warn, Offset(size.width / 2, 2.dp.toPx()), Offset(size.width / 2, size.height - 2.dp.toPx()),
                    strokeWidth = 2.5.dp.toPx(), cap = StrokeCap.Round,
                )
            }
        }
        Row(
            Modifier.clip(RoundedCornerShape(50)).background(Color(0x99000000)).padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            presets.forEach { ratio ->
                val selected = kotlin.math.abs(state.zoom - ratio) / ratio < 0.04f
                val label = if (ratio < 1f) ",5" else "${ratio.toInt()}"
                Box(
                    Modifier
                        .size(if (selected) 40.dp else 34.dp)
                        .clip(CircleShape)
                        .background(if (selected) Color(0xFFFFD9C7) else Color.Transparent)
                        .clickable { engine.setZoom(ratio) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        if (selected) "$label×" else label,
                        color = if (selected) Color(0xFF3A1B0E) else Color.White,
                        fontSize = if (selected) 14.sp else 13.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Panneau « Infos » : aide, réglages avancés, diagnostic, test manuel, apprentissage.
// ---------------------------------------------------------------------------------------------

@Composable
internal fun InfoDialog(
    state: EngineState,
    options: SessionOptions,
    onOptionsChange: (SessionOptions) -> Unit,
    engine: RecordingEngine,
    running: Boolean,
    onOpenGimbal: () -> Unit,
    onDismiss: () -> Unit,
) {
    val portrait = androidx.compose.ui.platform.LocalConfiguration.current.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT
    var advanced by remember { mutableStateOf(false) }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surface,
            modifier = if (portrait) Modifier.fillMaxWidth(0.94f).fillMaxHeight(0.92f) else Modifier.fillMaxWidth(0.86f).fillMaxHeight(0.92f),
        ) {
            Column(Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Réglages", color = SurfColors.Aqua, fontSize = 20.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    Button(onClick = onDismiss) { Text("Fermer") }
                }
                if (portrait) {
                    Column(Modifier.weight(1f).padding(top = 10.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        QualitySection(options, running, onOptionsChange)
                        SessionSection(options, running, onOptionsChange)
                        AdvancedHeader(advanced) { advanced = !advanced }
                        if (advanced) AdvancedSections(state, options, onOptionsChange, engine, running, onOpenGimbal)
                    }
                } else if (advanced) {
                    Column(Modifier.weight(1f).padding(top = 10.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("◂ Retour aux réglages", color = SurfColors.Aqua, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.clip(RoundedCornerShape(12.dp)).clickable { advanced = false }.padding(8.dp))
                        AdvancedSections(state, options, onOptionsChange, engine, running, onOpenGimbal)
                    }
                } else {
                    Row(Modifier.weight(1f).padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Column(Modifier.weight(1f).fillMaxHeight()) { QualitySection(options, running, onOptionsChange) }
                        Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            SessionSection(options, running, onOptionsChange)
                            AdvancedHeader(false) { advanced = true }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Choice(items: List<String>, selected: Int, enabled: Boolean, onSelect: (Int) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
        items.forEachIndexed { i, t ->
            val on = i == selected
            Box(
                Modifier.weight(1f).clip(RoundedCornerShape(10.dp))
                    .background(if (on) SurfColors.Aqua else Color.Transparent)
                    .border(1.dp, if (on) SurfColors.Aqua else Color(0xFF3A5260), RoundedCornerShape(10.dp))
                    .clickable(enabled = enabled) { onSelect(i) }.padding(vertical = 10.dp),
                contentAlignment = Alignment.Center,
            ) { Text(t, color = if (on) Color(0xFF05241F) else SurfColors.Muted, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1) }
        }
    }
}

/** La prise de vue n'est plus un choix : toujours le téléobjectif optique, en 1080p à 30 images/s. */
@Composable
internal fun QualitySection(options: SessionOptions, running: Boolean, onOptionsChange: (SessionOptions) -> Unit) {
    Section("Vidéo") {
        Text("${options.qualityLabel} · ${options.targetFps} images/s · téléobjectif ×5 optique", color = SurfColors.Foam, fontSize = 13.sp)
        Text(
            "Aucun zoom numérique : tout est filmé au téléobjectif. Session complète ≈ ${options.gigabytesPerHour()} Go/h.",
            color = SurfColors.Muted, fontSize = 11.sp, lineHeight = 14.sp,
        )
    }
}

@Composable
internal fun SessionSection(options: SessionOptions, running: Boolean, onOptionsChange: (SessionOptions) -> Unit) {
    Section("Session") {
        OptionSwitch("Garder toute la session", "", options.fullSession) { if (!running) onOptionsChange(options.copy(fullSession = it)) }
        OptionSwitch("Voyant LED", "", options.ledBlink) { onOptionsChange(options.copy(ledBlink = it)) }
        OptionSwitch("Écran noir après 1 min", "", options.sleepScreen) { onOptionsChange(options.copy(sleepScreen = it)) }
    }
}

@Composable
internal fun AdvancedHeader(open: Boolean, onToggle: () -> Unit) {
    Text(
        (if (open) "▾" else "▸") + " Avancé",
        color = SurfColors.Aqua, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable(onClick = onToggle).padding(14.dp),
    )
}

@Composable
internal fun AdvancedSections(
    state: EngineState,
    options: SessionOptions,
    onOptionsChange: (SessionOptions) -> Unit,
    engine: RecordingEngine,
    running: Boolean,
    onOpenGimbal: () -> Unit,
) {
    val context = LocalContext.current
    Section("Réglages fins") {
        OptionSwitch("Verrouiller l'exposition", "Si l'image pompe quand un surfeur passe", options.lockExposure) { if (!running) onOptionsChange(options.copy(lockExposure = it)) }
        if (running) Text("Modifiable avant de démarrer.", color = SurfColors.Muted, fontSize = 11.sp)
    }
    if (!running) {
        Section("Tête motorisée") {
            OutlinedButton(onClick = onOpenGimbal) { Text("Essai et calibrage du gimbal") }
        }
    }
    if (state.phase == Phase.RUNNING) DiagnosticSection(state)
    if (state.phase == Phase.RUNNING) {
        Section("Test manuel") {
            if (state.clipActive) {
                Button(
                    onClick = engine::finishClip,
                    modifier = Modifier.fillMaxWidth().height(44.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = SurfColors.Alert, contentColor = Color.White),
                ) { Text("Fin de vague · +${CaptureConfig.POST_ROLL_SEC} s") }
            } else {
                Button(onClick = engine::startClip, modifier = Modifier.fillMaxWidth().height(44.dp)) {
                    Text("Début de vague · -${CaptureConfig.PRE_ROLL_SEC} s")
                }
            }
        }
    }
    state.lastClip?.let { Section("Dernier clip") { Text(it, color = SurfColors.Foam, fontSize = 13.sp) } }
    details(state)?.let { Section("Technique") { Text(it, color = SurfColors.Muted, fontSize = 12.sp, lineHeight = 17.sp) } }
}

@Composable
private fun PresetCard(title: String, subtitle: String, selected: Boolean, onClick: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
            .border(2.dp, if (selected) SurfColors.Aqua else SurfColors.Line, RoundedCornerShape(14.dp))
            .clickable(onClick = onClick).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(title, color = SurfColors.Foam, fontSize = 15.sp, fontWeight = FontWeight.Bold)
        Text(subtitle, color = SurfColors.Muted, fontSize = 12.sp, lineHeight = 16.sp)
    }
}

@Composable
private fun Help(title: String, text: String) {
    Column {
        Text(title, color = SurfColors.Foam, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        Text(text, color = SurfColors.Muted, fontSize = 12.sp, lineHeight = 16.sp)
    }
}

/** Journal des décisions du suivi : à copier ou partager pour comprendre pourquoi le gimbal a bougé. */
@Composable
private fun DiagnosticSection(state: EngineState) {
    Section("Diagnostic de la détection") {
        Text(
            "Modèle : ${state.analysisStatus ?: "—"}\nImages reçues de la caméra : ${state.analysisReceived}",
            color = SurfColors.Foam,
            fontSize = 12.sp,
        )
        state.analysis?.let { snapshot ->
            snapshot.thumbnail?.let { bitmap ->
                Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(8.dp))) {
                    Image(bitmap = bitmap.asImageBitmap(), contentDescription = null, modifier = Modifier.fillMaxSize())
                    Canvas(Modifier.fillMaxSize()) {
                        for (box in snapshot.boxes) {
                            drawRect(
                                color = if (box.marked) SurfColors.Ok else if (box.riding) SurfColors.Alert else SurfColors.Aqua,
                                topLeft = Offset(box.left * size.width, box.top * size.height),
                                size = Size((box.right - box.left) * size.width, (box.bottom - box.top) * size.height),
                                style = Stroke(width = 1.5.dp.toPx()),
                            )
                        }
                    }
                }
            }
            Text(
                "${snapshot.model} · ${snapshot.frames} analysées · ${snapshot.personsInFrame} personne(s) · confiance max %.2f · ${snapshot.inferenceMs} ms · écart d'horloge ${snapshot.clockOffsetMs} ms"
                    .format(snapshot.bestConfidence),
                color = SurfColors.Muted,
                fontSize = 11.sp,
            )
        }
    }
}

@Composable
internal fun Section(title: String, content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(title, color = SurfColors.Aqua, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        content()
    }
}

@Composable
internal fun OptionSwitch(title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Column(Modifier.weight(1f)) {
            Text(title, color = SurfColors.Foam, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            if (subtitle.isNotEmpty()) Text(subtitle, color = SurfColors.Muted, fontSize = 11.sp, lineHeight = 14.sp)
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

private fun details(state: EngineState): String? {
    if (state.phase != Phase.RUNNING) return null
    val config = state.config ?: return null
    return buildString {
        append("${config.width}×${config.height} à ${config.fps} i/s")
        if (state.maxFpsAtSize in 1 until 59) append(" (max ${state.maxFpsAtSize} avec cet objectif)")
        append("\nTampon : %.1f s · %d Mo".format(state.bufferedSec, state.bufferedMb))
        if (state.keyFrameIntervalSec > 0f) append("\nImage clé toutes les %.1f s".format(state.keyFrameIntervalSec))
        append("\nZoom ${"%.1f".format(if (state.lens == com.surfcam.app.data.camera.Lens.TELE) state.zoom * 5f else state.zoom)}×")
        state.lensInfo?.let { append("\nObjectif : $it") }
        state.captureInfo?.let { append("\nCapture : $it") }
        append("\nChaleur : ").append(thermalLabel(state.thermalStatus)).append(" · allègement ").append(state.thermalLevel)
        append(" · analyse toutes les ").append(CaptureConfig.ANALYSIS_INTERVAL_MS * when (state.thermalLevel) { 0 -> 1; 1 -> 2; else -> 4 }).append(" ms")
    }
}

// ---------------------------------------------------------------------------------------------
// Rapport de plantage.
// ---------------------------------------------------------------------------------------------

@Composable
internal fun CrashDialog(report: String, onDismiss: () -> Unit) {
    val clipboard = LocalClipboardManager.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("L'app s'est arrêtée la dernière fois") },
        text = {
            Text(
                report.take(3000),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.verticalScroll(rememberScrollState()),
            )
        },
        confirmButton = {
            TextButton(onClick = { clipboard.setText(AnnotatedString(report)) }) { Text("Copier") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Fermer") } },
    )
}

private fun thermalLabel(status: Int): String = when (status) {
    PowerManager.THERMAL_STATUS_NONE -> "normale"
    PowerManager.THERMAL_STATUS_LIGHT -> "légère"
    PowerManager.THERMAL_STATUS_MODERATE -> "modérée"
    PowerManager.THERMAL_STATUS_SEVERE -> "forte"
    PowerManager.THERMAL_STATUS_CRITICAL -> "critique"
    else -> "extrême"
}

private fun thermalColor(status: Int): Color = when {
    status <= PowerManager.THERMAL_STATUS_LIGHT -> SurfColors.Ok
    status == PowerManager.THERMAL_STATUS_MODERATE -> SurfColors.Warn
    else -> SurfColors.Alert
}
