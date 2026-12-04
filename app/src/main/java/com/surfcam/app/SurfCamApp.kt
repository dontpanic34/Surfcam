package com.surfcam.app

import android.app.Application
import android.util.Log
import com.surfcam.app.data.engine.RecordingEngine
import java.io.File
import java.util.Date

class SurfCamApp : Application() {
    /** Unique moteur de capture, partagé entre l'écran et le service d'arrière-plan. */
    lateinit var engine: RecordingEngine
        private set

    private val crashFile get() = File(filesDir, "crash.txt")

    override fun onCreate() {
        super.onCreate()
        hardCrash = com.surfcam.app.data.engine.Trail.init(this)
        // Arrêt brutal sans rapport : Android garde la raison de l'arrêt (manque de mémoire, plantage natif, appli figée, arrêt
        // forcé…). On l'ajoute au message, c'est le seul indice quand l'appli a été tuée sans laisser de trace.
        if (hardCrash != null) exitReason()?.let { hardCrash += "\n\nRaison donnée par Android : $it" }
        // Arrêt brutal pendant un démarrage en HDR : on coupe le HDR pour ne jamais replanter, et on le dit.
        if (hardCrash?.contains("hdr=true") == true) {
            getSharedPreferences("camera", MODE_PRIVATE).edit().putBoolean("hdr_broken", true).apply()
            getSharedPreferences("options", MODE_PRIVATE).edit().putBoolean("hdr", false).apply()
            hardCrash += "\n\nLe HDR a été désactivé automatiquement. Tu peux le réessayer avec « Qualité maximale »."
        }
        engine = RecordingEngine(this)

        // Garde la trace du dernier plantage : elle est affichée au lancement suivant.
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                crashFile.writeText("${Date()} · thread ${thread.name}\n" + Log.getStackTraceString(error))
            } catch (_: Exception) {
            }
            previous?.uncaughtException(thread, error)
        }
    }

    private var hardCrash: String? = null

    /** Raison du dernier arrêt de l'appli selon Android, en clair ; null si inconnue. */
    private fun exitReason(): String? = try {
        val am = getSystemService(android.app.ActivityManager::class.java)
        am.getHistoricalProcessExitReasons(packageName, 0, 1).firstOrNull()?.let { e ->
            val why = when (e.reason) {
                android.app.ApplicationExitInfo.REASON_LOW_MEMORY -> "manque de mémoire (Android a libéré de la place)"
                android.app.ApplicationExitInfo.REASON_CRASH -> "plantage de l'appli"
                android.app.ApplicationExitInfo.REASON_CRASH_NATIVE -> "plantage natif (caméra, codec ou moteur d'IA)"
                android.app.ApplicationExitInfo.REASON_ANR -> "appli figée trop longtemps (ANR)"
                android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "consommation excessive (batterie ou processeur)"
                android.app.ApplicationExitInfo.REASON_SIGNALED -> "tuée par un signal système"
                android.app.ApplicationExitInfo.REASON_USER_REQUESTED -> "arrêt demandé (arrêt forcé ou mise à jour)"
                android.app.ApplicationExitInfo.REASON_USER_STOPPED -> "arrêtée par l'utilisateur"
                android.app.ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "autorisation modifiée"
                android.app.ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "un composant dont elle dépend s'est arrêté"
                android.app.ApplicationExitInfo.REASON_FREEZER -> "gelée par Android en arrière-plan"
                android.app.ApplicationExitInfo.REASON_OTHER -> "autre raison système"
                else -> "code ${e.reason}"
            }
            val at = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.FRANCE).format(java.util.Date(e.timestamp))
            "$why à $at · importance ${e.importance} · mémoire ${e.pss / 1024} Mo" + (e.description?.let { " · $it" } ?: "")
        }
    } catch (_: Throwable) {
        null
    }

    fun readLastCrash(): String? = crashFile.takeIf { it.exists() }?.readText() ?: hardCrash

    fun clearLastCrash() {
        crashFile.delete()
        hardCrash = null
    }
}
