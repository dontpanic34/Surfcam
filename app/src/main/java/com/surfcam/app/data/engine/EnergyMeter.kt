package com.surfcam.app.data.engine

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import android.os.SystemClock
import java.io.File

/**
 * Compteur d'énergie d'une session : toutes les 2 s, le courant tiré de la batterie, l'état de l'écran, du clip et de la
 * détection, et le temps processeur de chaque fil de l'appli (regroupés par poste : détection, encodage, caméra…).
 *
 * Android ne donne pas la consommation de chaque composant : le rapport sépare donc ce qui est mesuré (courant moyen selon
 * l'état de l'écran ou du clip, temps processeur par poste) de ce qui est estimé (mAh par poste), et dit comment.
 * Une mesure faite téléphone branché (batterie externe) n'a pas de sens : le rapport le signale.
 */
class EnergyMeter(
    private val context: Context,
    private val clipActive: () -> Boolean,
    private val analysisIntervalMs: () -> Long,
    /** Modèle de détection en cours (« YOLO26s »…), pour comparer le courant selon le modèle. */
    private val modelInUse: () -> String = { "" },
) {

    /** Mis à jour par l'écran de film : vrai quand l'écran est volontairement noirci pendant la session. */
    companion object {
        @Volatile
        var screenDark: Boolean = false

        /** Fil de l'appli → poste de consommation. */
        fun postOf(thread: String): String = when {
            thread.startsWith("analysis") || thread.contains("onnx", true) || thread.contains("xnn", true) || thread.contains("ort", true) -> "Détection (IA)"
            thread.startsWith("hevc") || thread.contains("codec", true) || thread.contains("Media", true) -> "Encodage vidéo"
            thread.startsWith("camera") || thread.contains("Camera", true) -> "Caméra"
            thread.startsWith("clip-writer") || thread.startsWith("session-writer") || thread.startsWith("sd-mover") || thread.startsWith("journal") -> "Écriture fichiers / carte"
            thread.contains("RenderThread") || thread == "main" || thread.startsWith("hwui") || thread.contains("Choreographer") -> "Interface (écran)"
            thread.contains("gimbal", true) || thread.contains("Bluetooth", true) || thread.contains("Gatt", true) -> "Gimbal (Bluetooth)"
            else -> "Autres"
        }
    }

    private data class Sample(val tMs: Long, val mA: Int, val plugged: Boolean, val screenOn: Boolean, val clip: Boolean, val analysisMs: Long, val model: String = "")

    private val samples = ArrayList<Sample>()
    private var startCpu: Map<String, Long> = emptyMap()
    private var startWallMs = 0L
    private var thread: Thread? = null

    fun start() {
        samples.clear()
        startCpu = cpuByPost()
        startWallMs = SystemClock.elapsedRealtime()
        thread = Thread({
            try {
                while (!Thread.currentThread().isInterrupted) {
                    // Une mesure ratée est ignorée : ce fil ne doit jamais faire planter l'appli.
                    try { sample()?.let { synchronized(samples) { samples += it } } } catch (_: Exception) {}
                    Thread.sleep(2_000)
                }
            } catch (_: Throwable) {
            }
        }, "energy-meter").also { it.isDaemon = true; it.start() }
    }

    private fun sample(): Sample? {
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val micro = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
        if (micro == Int.MIN_VALUE || micro == 0) return null
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val plugged = (intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        val pm = context.getSystemService(PowerManager::class.java)
        val screenOn = pm.isInteractive && !screenDark
        return Sample(SystemClock.elapsedRealtime(), kotlin.math.abs(micro) / 1000, plugged, screenOn, clipActive(), analysisIntervalMs(), modelInUse())
    }

    /** Temps processeur cumulé (ms) de chaque poste, d'après /proc/self/task/<fil>/stat. */
    private fun cpuByPost(): Map<String, Long> {
        val tick = 10L // 100 ticks par seconde sous Android
        val out = HashMap<String, Long>()
        File("/proc/self/task").listFiles()?.forEach { dir ->
            try {
                val stat = File(dir, "stat").readText()
                val name = stat.substring(stat.indexOf('(') + 1, stat.lastIndexOf(')'))
                val f = stat.substring(stat.lastIndexOf(')') + 2).split(' ')
                val ms = (f[11].toLong() + f[12].toLong()) * tick
                out.merge(postOf(name), ms, Long::plus)
            } catch (_: Exception) {
            }
        }
        return out
    }

    /** Arrête la mesure et rend la section « Batterie » du rapport. Les fils terminés en cours de session ne sont pas comptés. */
    fun stopAndReport(): String {
        thread?.interrupt()
        thread = null
        val endCpu = cpuByPost()
        val list = synchronized(samples) { samples.toList() }
        val wallS = (SystemClock.elapsedRealtime() - startWallMs) / 1000.0
        val sb = StringBuilder("BATTERIE — rapport de consommation\n")
        if (list.size < 3) return sb.append("Trop peu de mesures (session trop courte).").toString()

        val pluggedShare = list.count { it.plugged }.toDouble() / list.size
        if (pluggedShare > 0.2) {
            sb.append("⚠ Téléphone branché ${"%.0f".format(pluggedShare * 100)} % du temps (batterie externe) : le courant mesuré est celui de la charge,\n")
            sb.append("  pas la consommation. Pour un vrai bilan, filmer sans rien brancher (ou au moins 10 min débranché).\n")
        }
        val unplugged = list.filter { !it.plugged }
        val use = unplugged.ifEmpty { list }

        fun mah(s: List<Sample>): Double = s.sumOf { it.mA * 2.0 } / 3600.0
        val totalMah = mah(use)
        val avg = use.map { it.mA }.average()
        sb.append("Durée ${"%.1f".format(wallS / 60)} min · courant moyen ${"%.0f".format(avg)} mA · ≈ ${"%.0f".format(totalMah)} mAh mesurés sur ${use.size} relevés\n")
        sb.append("(≈ ${"%.0f".format(avg)} mAh par heure de session : une batterie de 4 800 mAh tiendrait ≈ ${"%.1f".format(4800 / avg)} h)\n\n")

        sb.append("MESURÉ — courant moyen selon l'état\n")
        fun line(label: String, a: List<Sample>, b: List<Sample>, labelB: String): String? {
            if (a.size < 3 || b.size < 3) return null
            val ma = a.map { it.mA }.average(); val mb = b.map { it.mA }.average()
            return "  $label ${"%.0f".format(ma)} mA (${a.size * 2} s) · $labelB ${"%.0f".format(mb)} mA (${b.size * 2} s) → écart ${"%+.0f".format(ma - mb)} mA\n"
        }
        val screenOn = use.filter { it.screenOn }; val screenOff = use.filter { !it.screenOn }
        val clipOn = use.filter { it.clip }; val clipOff = use.filter { !it.clip }
        line("Écran allumé", screenOn, screenOff, "écran noir")?.let(sb::append) ?: sb.append("  Écran : toujours ${if (screenOff.isEmpty()) "allumé" else "noir"} → coût non séparable (activer « Écran noir après 1 min »)\n")
        line("Clip en cours", clipOn, clipOff, "sans clip")?.let(sb::append) ?: sb.append("  Clips : pas assez de temps avec et sans clip pour comparer\n")
        val fast = use.filter { it.analysisMs in 1..150 }; val slow = use.filter { it.analysisMs > 150 }
        line("Détection rapide", fast, slow, "détection lente")?.let(sb::append)
        // Selon le modèle en cours. Avec deux modèles, le rapide tourne pendant les clips : son chiffre inclut aussi leur coût.
        val byModel = use.filter { it.model.isNotEmpty() }.groupBy { it.model }.filterValues { it.size >= 3 }
        if (byModel.isNotEmpty()) sb.append("  Modèle en cours : " + byModel.entries.sortedByDescending { it.value.size }.joinToString(" · ") { (m, l) -> "$m ${"%.0f".format(l.map { it.mA }.average())} mA (${l.size * 2} s)" } + "\n")

        // Temps processeur par poste pendant la session.
        val cpu = endCpu.mapValues { (k, v) -> (v - (startCpu[k] ?: 0L)).coerceAtLeast(0) }.filterValues { it > 0 }
        val cpuTotal = cpu.values.sum().toDouble()
        sb.append("\nMESURÉ — temps processeur de l'appli par poste (${"%.0f".format(cpuTotal / 1000)} s de calcul en ${"%.0f".format(wallS)} s)\n")
        for ((post, ms) in cpu.entries.sortedByDescending { it.value }) {
            sb.append("  ${post.padEnd(26)} ${"%5.1f".format(100 * ms / cpuTotal)} %  (${"%.0f".format(ms / 1000.0)} s, ${"%.2f".format(ms / 1000.0 / wallS)} cœur en moyenne)\n")
        }

        // Estimation par poste : l'écran d'après l'écart mesuré, le processeur au prorata, le reste = caméra + encodeur matériel + base.
        sb.append("\nESTIMÉ — part de la batterie par poste (méthode ci-dessous)\n")
        val screenMah = if (screenOn.size >= 3 && screenOff.size >= 3)
            ((screenOn.map { it.mA }.average() - screenOff.map { it.mA }.average()).coerceAtLeast(0.0) * screenOn.size * 2 / 3600.0) else null
        // Un cœur moyen d'un Pixel récent tire ≈ 350 mA à pleine charge (ordre de grandeur, à affiner par un test dédié).
        val cpuMah = cpuTotal / 1000.0 / 3600.0 * 350.0
        val rest = (totalMah - (screenMah ?: 0.0) - cpuMah).coerceAtLeast(0.0)
        fun pct(x: Double) = if (totalMah > 0) "%.0f %%".format(100 * x / totalMah) else "?"
        screenMah?.let { sb.append("  ${"Écran".padEnd(26)} ≈ ${"%.0f".format(it)} mAh (${pct(it)})\n") }
            ?: sb.append("  ${"Écran".padEnd(26)} inclus dans « caméra + base » (pas de période écran noir)\n")
        for ((post, ms) in cpu.entries.sortedByDescending { it.value }) {
            val m = cpuMah * ms / cpuTotal
            if (m >= 0.5) sb.append("  ${post.padEnd(26)} ≈ ${"%.0f".format(m)} mAh (${pct(m)}) [processeur]\n")
        }
        sb.append("  ${"Capteur caméra + encodeur matériel + base du téléphone".padEnd(26)} ≈ ${"%.0f".format(rest)} mAh (${pct(rest)}) [le reste]\n")
        sb.append("Méthode : écran = écart de courant écran allumé/noir × temps allumé ; processeur = temps de calcul × ≈350 mA par cœur ;\n")
        sb.append("le reste regroupe ce qu'Android ne permet pas de séparer (capteur, puce d'encodage, radio, base).")
        return sb.toString()
    }
}
