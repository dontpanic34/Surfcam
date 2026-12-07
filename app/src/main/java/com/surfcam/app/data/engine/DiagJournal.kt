package com.surfcam.app.data.engine

import android.os.SystemClock
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Journal de diagnostic (instrumentation), séparé du journal de capteurs que le banc de rejeu relit : horodatages de chaque
 * étape d'une image, gyroscope à 50 Hz, ordres Bluetooth, associations du pisteur, boîtes peu sûres, exposition, chaleur et
 * batterie. Écriture asynchrone : la caméra, l'analyse et le Bluetooth ne font que déposer une ligne dans une file, un fil
 * dédié écrit sur le disque. Si la file déborde, la ligne est perdue et comptée (ligne P). Ne décide de rien.
 */
class DiagJournal(val file: File) {
    private val queue = ArrayBlockingQueue<String>(CAPACITY)
    private val dropped = AtomicLong(0)

    @Volatile
    private var running = true
    private val thread = Thread({ loop() }, "journal-diag").apply {
        isDaemon = true
        priority = Thread.MIN_PRIORITY
        start()
    }

    val droppedCount: Long get() = dropped.get()

    fun line(s: String) {
        if (!running || !queue.offer(s)) dropped.incrementAndGet()
    }

    private fun loop() {
        try {
            BufferedWriter(FileWriter(file), 64 * 1024).use { w ->
                w.write(HEADER)
                var reported = 0L
                var lastFlush = SystemClock.elapsedRealtime()
                val batch = ArrayList<String>(1024)
                while (running || queue.isNotEmpty()) {
                    val first = queue.poll(250, TimeUnit.MILLISECONDS)
                    if (first != null) {
                        batch += first
                        queue.drainTo(batch, 4096)
                    }
                    for (l in batch) {
                        w.write(l)
                        w.write('\n'.code)
                    }
                    batch.clear()
                    val d = dropped.get()
                    if (d != reported) {
                        w.write("P;${Diag.nowUs()};$d\n")
                        reported = d
                    }
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastFlush >= FLUSH_MS) {
                        w.flush()
                        lastFlush = now
                    }
                }
                w.write("# fin du journal · lignes perdues : ${dropped.get()}\n")
            }
        } catch (e: Exception) {
            SessionLog.ev("diag", "journal de diagnostic interrompu : ${e.message}")
        }
    }

    /** Vide la file puis ferme le fichier (au plus 3 s d'attente). */
    fun close() {
        running = false
        thread.join(3_000)
    }

    companion object {
        const val CAPACITY = 20_000
        const val FLUSH_MS = 2_000L
        val HEADER = """
            |# SurfCam journal de diagnostic v1
            |# Horloge : microsecondes, base elapsedRealtimeNanos (celle du gyroscope). Celle des images dépend de
            |# SENSOR_INFO_TIMESTAMP_SOURCE (rapport Camera2) ; t_capture = horodatage de l'image, les autres = horloge du téléphone.
            |# G;t;cap_cumulé_deg;vitesse_pan_deg_s;gyro_x;gyro_y;gyro_z(rad/s);gravité_x;gravité_y;gravité_z          gyroscope ≈ 50 Hz
            |# I;t_capture;t_reçue;t_convertie;t_début_inférence;t_fin_inférence;t_décision;t_fin_cerveau;source;recadrage;champ_deg;n_sûres;n_faibles
            |# W;t_capture;x1,y1,x2,y2,score|…      boîtes peu sûres (0,10 ≤ score < 0,25), ignorées par le cerveau, image d'analyse 1280×720
            |# A;t;piste;type;az_prédit;él_prédit;az_mesuré;él_mesuré;d2;σ_az;σ_él;âge_ms;rapport_taille   pisteur (A normale, S seconde chance, N nouvelle)
            |# F;t;piste;absence_ms;observations     piste fermée
            |# O;t_décision;delta_deg;durée_s;état;piste     ordre du cerveau au gimbal
            |# B;t;étape;détail     Bluetooth : ordre (mis en file), ecrit (ok/échec), attente, reessai, accuse (statut)
            |# X;t_capture;exposition_ns;iso;numéro_image     exposition, une image sur 5
            |# K;t;type;détail     caméra : échec de capture, tampon perdu
            |# C;t;vague;avance_réelle_s     début de clip (avance réelle, image clé comprise)
            |# S;t;état_thermique;marge_thermique;batterie_%;batterie_°C;courant_mA;analyses;latence_p50_ms;latence_p95_ms;échecs_capture;tampons_perdus;écart_max_entre_analyses_ms;lignes_perdues
            |# P;t;lignes_perdues_cumulées
            |
        """.trimMargin()
    }
}

/** Point d'accès unique au journal de diagnostic de la session en cours (null hors session). */
object Diag {
    @Volatile
    var journal: DiagJournal? = null

    val on: Boolean get() = journal != null

    fun line(s: String) {
        journal?.line(s)
    }

    fun nowUs(): Long = SystemClock.elapsedRealtimeNanos() / 1_000

    /** Nombre décimal avec un point, quelle que soit la langue du téléphone. */
    fun f(v: Double, digits: Int = 3): String = String.format(Locale.ROOT, "%.${digits}f", v)
    fun f(v: Float, digits: Int = 3): String = f(v.toDouble(), digits)
}
