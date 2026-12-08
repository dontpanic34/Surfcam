package com.surfcam.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.IBinder
import android.os.PowerManager
import com.surfcam.app.SurfCamApp
import com.surfcam.app.data.analysis.OfflineAnalyzer
import com.surfcam.app.data.learning.LearningRepository
import com.surfcam.app.data.library.ClipCutter
import com.surfcam.app.data.library.VideoLibrary
import com.surfcam.app.data.engine.Phase
import com.surfcam.app.domain.naming.VideoNaming
import com.surfcam.app.presentation.MainActivity

/**
 * Service au premier plan qui analyse une session déjà filmée pour en retrouver les vagues, puis découpe chaque vague en
 * clip (sans réencoder). Il tourne téléphone verrouillé ; la bibliothèque affiche l'avancement.
 */
class OfflineAnalysisService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        val title = intent.getStringExtra(EXTRA_TITLE) ?: "session"
        createChannel()
        val type = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        startForeground(NOTIFICATION_ID, notification("Analyse de la session $title", 0f, indeterminate = true), type)
        val power = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SurfCam:analysis").apply { acquire(WAKE_LOCK_TIMEOUT_MS) }
        Thread({ run(intent, title) }, "offline-analysis").start()
        return START_NOT_STICKY
    }

    private fun run(intent: Intent, title: String) {
        val startMs = intent.getLongExtra(EXTRA_START_MS, 0L)
        try {
            if ((application as SurfCamApp).engine.state.value.phase.let { it == Phase.RUNNING || it == Phase.STARTING }) {
                finish(startMs, title, "Une session est en cours : l'analyse se fera après.")
                return
            }
            val uris = (intent.getStringArrayExtra(EXTRA_URIS) ?: emptyArray()).map(Uri::parse)
            val durations = intent.getLongArrayExtra(EXTRA_DURATIONS)?.toList() ?: emptyList()
            val existing = (intent.getLongArrayExtra(EXTRA_EXISTING) ?: LongArray(0)).toList().chunked(2).map { it[0] to it[1] }

            val cutter = ClipCutter(this)
            val parts = cutter.measure(uris, durations)
            intent.getLongArrayExtra(EXTRA_R7_RANGES)?.let { flat ->
                cutR7(cutter, parts, startMs, title, flat.toList().chunked(2).map { com.surfcam.app.domain.analysis.ClipRange(it[0], it[1]) })
                return
            }
            val analyzer = OfflineAnalyzer(this)
            val watcher = Thread {
                while (!Thread.currentThread().isInterrupted) {
                    if (OfflineAnalysis.cancelRequested) analyzer.cancelled = true
                    try {
                        Thread.sleep(500)
                    } catch (_: InterruptedException) {
                        return@Thread
                    }
                }
            }.also { it.start() }
            var lastNotified = 0L
            val result = try {
                analyzer.analyse(parts, LearningRepository(this).currentConfig()) { progress, found ->
                    val now = System.currentTimeMillis()
                    OfflineAnalysis.job.value?.let { OfflineAnalysis.set(it.copy(progress = progress, found = found)) }
                    if (now - lastNotified > 3_000) {
                        lastNotified = now
                        notify("Analyse de la session $title : ${(progress * 100).toInt()} %, $found vague(s)", progress)
                    }
                }
            } finally {
                watcher.interrupt()
            }
            if (OfflineAnalysis.cancelRequested) {
                finish(startMs, title, "Analyse annulée.")
                return
            }
            val ranges = result.getOrElse {
                finish(startMs, title, "Analyse interrompue : ${it.message ?: it.javaClass.simpleName}")
                return
            }
            // On ne refait pas les vagues déjà enregistrées pendant la session.
            val fresh = ranges.filter { r ->
                val a = startMs + r.startUs / 1000
                val b = startMs + r.endUs / 1000
                existing.none { (s, e) -> a < e && b > s }
            }
            val library = VideoLibrary(this)
            val taken = library.list().map { it.name.removeSuffix(".mp4") }.toMutableSet()
            var created = 0
            var failure: String? = null
            for ((i, r) in fresh.withIndex()) {
                if (OfflineAnalysis.cancelRequested) break
                OfflineAnalysis.job.value?.let { OfflineAnalysis.set(it.copy(phase = "Création des clips", progress = i.toFloat() / fresh.size, found = fresh.size)) }
                notify("Création des clips : ${i + 1} sur ${fresh.size}", i.toFloat() / fresh.size)
                val clipStartMs = startMs + r.startUs / 1000
                var number = 1
                while (VideoNaming.clipName(clipStartMs, number) in taken) number++
                val name = VideoNaming.clipName(clipStartMs, number)
                val error = cutter.cut(parts, r.startUs, r.endUs, "$name.mp4")
                if (error == null) {
                    taken += name
                    created++
                } else {
                    failure = error
                }
            }
            val skipped = ranges.size - fresh.size
            val text = buildString {
                append("$created vague(s) retrouvée(s) dans la session $title")
                if (skipped > 0) append(" ($skipped déjà enregistrée(s))")
                append(".")
                if (failure != null) append(" Un clip n'a pas pu être créé : $failure")
                if (created == 0 && failure == null) append(" Aucune nouvelle vague.")
            }
            finish(startMs, title, text)
        } catch (t: Throwable) {
            finish(startMs, title, "Analyse interrompue : ${t.message ?: t.javaClass.simpleName}")
        }
    }

    /** R7 : découpe chaque passage du rejeu en clip, sans comparer aux clips existants. */
    private fun cutR7(cutter: ClipCutter, parts: List<com.surfcam.app.data.library.SessionPart>, startMs: Long, title: String, ranges: List<com.surfcam.app.domain.analysis.ClipRange>) {
        val totalUs = parts.sumOf { it.durationUs }
        val usable = ranges.map { com.surfcam.app.domain.analysis.ClipRange(it.startUs.coerceAtLeast(0L), minOf(it.endUs, totalUs)) }.filter { it.endUs - it.startUs >= 1_000_000L }
        val library = VideoLibrary(this)
        val indexKey = OfflineAnalysis.job.value?.indexKey
        val index = com.surfcam.app.data.library.SessionIndexStore(this)
        val prefs = getSharedPreferences("r7", Context.MODE_PRIVATE)
        val revue = getSharedPreferences("revue", Context.MODE_PRIVATE)
        // Relance sur une session déjà découpée : on ne recrée rien, on recale seulement les positions exactes dans l'index.
        val existing = library.list().map { it.name.removeSuffix(".mp4") }.toSet()
        val prior = prefs.getStringSet("clips_$startMs", emptySet()).orEmpty().filter { it in existing }
            .sortedBy { VideoNaming.parse("$it.mp4")?.let { p -> p.dateTime.toInstant().toEpochMilli() * 1000 + p.number } ?: 0L }
        if (indexKey != null && prior.isNotEmpty() && prior.size == usable.size) {
            val known = index.read(indexKey).orEmpty().map { it.name }.toSet()
            prior.zip(usable).forEach { (name, r) ->
                if (name !in known) index.append(indexKey, com.surfcam.app.domain.library.IndexEntry(name, r.startUs / 1000, r.endUs / 1000, com.surfcam.app.domain.library.IndexEntry.Kind.KEPT))
                if (!revue.contains("to_$name")) revue.edit().putLong("to_$name", r.startUs / 1000 + 5_000L).apply()
            }
            finish(startMs, title, "R7 : les ${prior.size} vagues déjà découpées sont recalées à la seconde près.", prior, r7 = true)
            return
        }
        val taken = library.list().map { it.name.removeSuffix(".mp4") }.toMutableSet()
        val created = ArrayList<String>()
        var failure: String? = null
        for ((i, r) in usable.withIndex()) {
            if (OfflineAnalysis.cancelRequested) break
            OfflineAnalysis.job.value?.let { OfflineAnalysis.set(it.copy(progress = i.toFloat() / usable.size.coerceAtLeast(1), found = usable.size)) }
            notify("Vagues R7 : ${i + 1} sur ${usable.size}", i.toFloat() / usable.size.coerceAtLeast(1))
            val clipStartMs = startMs + r.startUs / 1000
            var number = 1
            while (VideoNaming.clipName(clipStartMs, number) in taken) number++
            val name = VideoNaming.clipName(clipStartMs, number)
            val error = cutter.cut(parts, r.startUs, r.endUs, "$name.mp4")
            if (error == null) {
                taken += name; created += name
                if (indexKey != null) index.append(indexKey, com.surfcam.app.domain.library.IndexEntry(name, r.startUs / 1000, r.endUs / 1000, com.surfcam.app.domain.library.IndexEntry.Kind.KEPT))
                revue.edit().putLong("to_$name", r.startUs / 1000 + minOf(5_000L, (r.endUs - r.startUs) / 3000)).apply()
            } else failure = error
        }
        val text = buildString {
            append(if (OfflineAnalysis.cancelRequested) "R7 interrompu : " else "R7 : ")
            append("${created.size} vague(s) découpée(s) dans la session $title.")
            if (failure != null) append(" Un clip n'a pas pu être créé : $failure")
        }
        // Retenu pour la session : la page de session sait quelles vagues viennent de R7 (et ne les refait pas).
        prefs.edit().putStringSet("clips_$startMs", (prefs.getStringSet("clips_$startMs", emptySet()).orEmpty() + created).toSet()).apply()
        finish(startMs, title, text, created, r7 = true)
    }

    private fun finish(startMs: Long, title: String, text: String, r7Clips: List<String> = emptyList(), r7: Boolean = false) {
        OfflineAnalysis.set(OfflineJob(startMs, title, phase = "Terminé", progress = 1f, done = true, result = text, r7Clips = r7Clips, r7 = r7))
        getSystemService(NotificationManager::class.java).notify(
            DONE_NOTIFICATION_ID,
            Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(com.surfcam.app.R.drawable.ic_notification)
                .setContentTitle("Analyse terminée")
                .setContentText(text)
                .setContentIntent(openApp())
                .setAutoCancel(true)
                .build(),
        )
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun openApp() = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun notification(text: String, progress: Float, indeterminate: Boolean = false): Notification =
        Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(com.surfcam.app.R.drawable.ic_notification)
            .setContentTitle("SurfCam retrouve les vagues")
            .setContentText(text)
            .setContentIntent(openApp())
            .setProgress(100, (progress * 100).toInt(), indeterminate)
            .setOngoing(true)
            .build()

    private fun notify(text: String, progress: Float) {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(text, progress))
    }

    private fun createChannel() {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Analyse de session", NotificationManager.IMPORTANCE_LOW),
        )
    }

    override fun onDestroy() {
        wakeLock?.takeIf { it.isHeld }?.release()
        wakeLock = null
        super.onDestroy()
    }

    companion object {
        const val EXTRA_URIS = "uris"
        const val EXTRA_DURATIONS = "durations"
        const val EXTRA_START_MS = "start_ms"
        const val EXTRA_TITLE = "title"
        const val EXTRA_EXISTING = "existing"
        const val EXTRA_R7_RANGES = "r7_ranges"
        private const val CHANNEL_ID = "analysis"
        private const val NOTIFICATION_ID = 2
        private const val DONE_NOTIFICATION_ID = 3
        private const val WAKE_LOCK_TIMEOUT_MS = 6 * 60 * 60 * 1000L
    }
}
