package com.surfcam.app.data.library

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File

/**
 * « Filmer tout le monde, trier après » : pendant chaque vague, l'appli garde une vignette de la silhouette du surfeur ; après
 * la session, l'utilisateur désigne ses vagues en touchant les vignettes. Rien ici ne touche aux vidéos elles-mêmes.
 */
class MyWaves(context: Context) {
    private val appContext = context.applicationContext
    private val dir = File(appContext.filesDir, "silhouettes")
    private val prefs = appContext.getSharedPreferences("mes_vagues", Context.MODE_PRIVATE)

    private fun key(clipName: String) = clipName.removeSuffix(".mp4")

    /** Enregistre la vignette de la silhouette du surfeur pour le clip [clipName]. */
    fun saveSilhouette(clipName: String, bitmap: Bitmap) {
        try {
            dir.mkdirs()
            File(dir, key(clipName) + ".jpg").outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        } catch (_: Exception) {
        }
    }

    fun silhouette(clipName: String): Bitmap? = try {
        File(dir, key(clipName) + ".jpg").takeIf { it.exists() }?.let { BitmapFactory.decodeFile(it.path) }
    } catch (_: Exception) {
        null
    }

    /** Une vague rejetée puis récupérée change de nom : sa vignette et le nom du surfeur suivent. */
    fun rename(oldName: String, newName: String) {
        try {
            File(dir, key(oldName) + ".jpg").takeIf { it.exists() }?.renameTo(File(dir, key(newName) + ".jpg"))
        } catch (_: Exception) {
        }
        surferOf(oldName)?.let { who ->
            setSurfer(oldName, null)
            setSurfer(newName, who)
        }
    }

    // ------------------------------------------------------------------------------------------
    // Surfeurs : une liste de prénoms que l'utilisateur complète à la volée, et pour chaque vague le prénom de celui qui
    // la surfe. Une vague a au plus un surfeur.
    // ------------------------------------------------------------------------------------------

    /** Les prénoms, dans l'ordre où ils ont été ajoutés, avec une majuscule. */
    fun names(): List<String> {
        migrateCapitals()
        return rawNames().also { SurferPalette.order = it }
    }

    private fun rawNames(): List<String> = (prefs.getString("noms", null) ?: "").split('\n').filter { it.isNotBlank() }

    fun addName(name: String): Boolean {
        val n = capitalized(name)
        if (n.isEmpty() || names().any { it.equals(n, ignoreCase = true) }) return false
        prefs.edit().putString("noms", (names() + n).joinToString("\n")).apply()
        SurferPalette.order = rawNames()
        return true
    }

    fun surferOf(clipName: String): String? = prefs.getString("qui_" + key(clipName), null)?.let { capitalized(it) }

    fun setSurfer(clipName: String, name: String?) {
        val e = prefs.edit()
        if (name == null) e.remove("qui_" + key(clipName)) else e.putString("qui_" + key(clipName), capitalized(name))
        e.apply()
    }

    /** Une fois : les prénoms saisis en minuscules avant l'ajout de la majuscule automatique (« dorian » → « Dorian »). */
    private fun migrateCapitals() {
        if (prefs.getBoolean("majuscules_ok", false)) return
        val e = prefs.edit()
        e.putString("noms", rawNames().map { capitalized(it) }.distinctBy { it.lowercase() }.joinToString("\n"))
        prefs.all.forEach { (k, v) -> if (k.startsWith("qui_") && v is String) e.putString(k, capitalized(v)) }
        e.putBoolean("majuscules_ok", true)
        e.commit()
    }

    /** Toutes les vagues qui ont un surfeur : nom du clip (sans .mp4) → prénom. */
    fun allSurfers(): Map<String, String> =
        prefs.all.filterKeys { it.startsWith("qui_") }.mapNotNull { (k, v) -> (v as? String)?.let { k.removePrefix("qui_") to it } }.toMap()

    /**
     * Signature de couleur d'une silhouette : répartition des couleurs de ce qui n'est ni l'eau (bleu), ni l'écume (blanc), ni
     * le néoprène (noir) — donc surtout la planche, la peau, un lycra ou un manchon. Deux vagues du même surfeur ont en général
     * des signatures proches. null si la vignette manque ou ne montre presque que de l'eau.
     */
    fun signature(clipName: String): FloatArray? {
        val bmp = silhouette(clipName) ?: return null
        val w = bmp.width
        val h = bmp.height
        val pixels = IntArray(w * h)
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)
        val hist = FloatArray(BINS * BINS * BINS)
        var kept = 0
        // Moitié centrale de la vignette : le surfeur y est, les bords sont surtout de l'eau.
        for (y in h / 4 until h * 3 / 4) for (x in w / 4 until w * 3 / 4) {
            val p = pixels[y * w + x]
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            val max = maxOf(r, g, b)
            val min = minOf(r, g, b)
            val water = b - r > 18 && b > 80
            val foam = min > 170
            val wetsuit = max < 60
            if (water || foam || wetsuit) continue
            hist[(r * BINS / 256) * BINS * BINS + (g * BINS / 256) * BINS + (b * BINS / 256)] += 1f
            kept++
        }
        if (kept < 40) return null
        for (i in hist.indices) hist[i] /= kept
        return hist
    }

    companion object {
        private const val BINS = 5

        /** « dorian » → « Dorian », « jean-paul » → « Jean-Paul ». */
        fun capitalized(name: String): String =
            name.trim().split('-').joinToString("-") { part -> part.trim().replaceFirstChar { it.titlecase(java.util.Locale.FRANCE) } }

        /** Ressemblance de deux signatures, de 0 (rien de commun) à 1 (mêmes couleurs dans les mêmes proportions). */
        fun resemblance(a: FloatArray, b: FloatArray): Float {
            var s = 0f
            for (i in a.indices) s += minOf(a[i], b[i])
            return s
        }
    }

}

/** Ordre des prénoms (celui de leur ajout) : chaque surfeur garde sa couleur, toutes différentes tant qu'il y en a assez. */
object SurferPalette {
    @Volatile var order: List<String> = emptyList()
}
