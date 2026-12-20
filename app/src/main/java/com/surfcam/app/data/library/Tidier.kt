package com.surfcam.app.data.library

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import com.surfcam.app.domain.naming.VideoNaming

/**
 * Range les fichiers SurfCam arrivés ailleurs sur le téléphone (transfert depuis un autre téléphone, copie à la main…) là où
 * l'appli les cherche : vidéos dans Movies/CodexSurfCam (rejets dans Movies/CodexSurfCam/Rejets), rapports et journaux dans
 * Téléchargements/CodexSurfCam. On les reconnaît à leur nom (« 2026-12-09 13h56 - Vague 3.mp4 », « … - Session - partie 02 »,
 * « … - Large - partie 05 », « … - Rejet 4 », « SurfCam-rapport-… »). Les vidéos sont DÉPLACÉES (rien n'est copié ni supprimé) ;
 * les rapports et journaux, invisibles pour l'appli tant qu'elle n'en est pas propriétaire, sont copiés depuis un dossier
 * choisi par l'utilisateur (l'original reste en place).
 */
class Tidier(context: Context) {
    private val ctx: Context = context.applicationContext
    private val resolver = ctx.contentResolver

    class Found(val uri: Uri, val name: String, val size: Long, val from: String, val to: String, val kind: String)

    class Scan(val toMove: List<Found>, val alreadyThere: Int, val duplicates: Int)

    /** Famille d'une vidéo SurfCam d'après son nom, ou null si ce n'est pas une vidéo SurfCam. */
    fun kindOf(name: String): String? {
        if (!name.endsWith(".mp4", ignoreCase = true)) return null
        if (VideoNaming.isReject(name)) return "Rejets"
        if (VideoNaming.isWidePart(name) && name.matches(Regex("""^\d{4}-\d{2}-\d{2} \d{2}h\d{2} - Large - partie \d+( \(\d+\))?\.mp4$"""))) return "Plans larges"
        val p = VideoNaming.parse(name) ?: return null
        return when {
            p.isMontage -> "Films"
            p.isSession || p.isFilm -> "Sessions"
            else -> "Vagues"
        }
    }

    /** Cherche toutes les vidéos SurfCam hors de leur dossier, sur tous les supports du téléphone. */
    fun scan(): Scan {
        val all = ArrayList<Found>()
        val placed = HashMap<String, Long>()
        for (volume in MediaStore.getExternalVolumeNames(ctx)) {
            val base = MediaStore.Video.Media.getContentUri(volume)
            try {
                resolver.query(
                    base,
                    arrayOf(MediaStore.Video.Media._ID, MediaStore.Video.Media.DISPLAY_NAME, MediaStore.Video.Media.RELATIVE_PATH, MediaStore.Video.Media.SIZE, MediaStore.Video.Media.IS_PENDING),
                    null, null, null,
                )?.use { c ->
                    while (c.moveToNext()) {
                        val name = c.getString(1) ?: continue
                        if (c.getInt(4) != 0) continue
                        val kind = kindOf(name) ?: continue
                        val path = (c.getString(2) ?: "").trimEnd('/')
                        // Ne jamais proposer de déplacer les prises des autres éditions de SurfCam.
                        if (path.startsWith("Movies/SurfCam", ignoreCase = true)) continue
                        val to = if (kind == "Rejets") "Movies/CodexSurfCam/Rejets" else "Movies/CodexSurfCam"
                        val size = c.getLong(3)
                        if (path.equals(to, ignoreCase = true)) { placed[name] = size; continue }
                        all += Found(ContentUris.withAppendedId(base, c.getLong(0)), name, size, path.ifEmpty { "(racine)" }, to, kind)
                    }
                }
            } catch (_: Exception) {
            }
        }
        // Une vidéo du même nom et de même taille déjà rangée : c'est un doublon, on n'y touche pas.
        val dup = all.filter { placed[it.name] == it.size }
        val move = (all - dup.toSet()).groupBy { it.name }.values.map { copies -> copies.maxBy { it.size } }
        return Scan(move.sortedBy { it.name }, placed.size, all.size - move.size)
    }

    /** Déplace les vidéos (autorisation déjà donnée par l'utilisateur pour celles d'une autre appli). Rend (déplacées, échecs). */
    fun move(items: List<Found>, onProgress: (Int) -> Unit = {}): Pair<Int, List<String>> {
        var ok = 0
        val failed = ArrayList<String>()
        items.forEachIndexed { i, f ->
            try {
                val n = resolver.update(f.uri, ContentValues().apply { put(MediaStore.Video.Media.RELATIVE_PATH, f.to + "/") }, null, null)
                if (n > 0) ok++ else failed += f.name
            } catch (e: Exception) {
                failed += "${f.name} (${e.message ?: e.javaClass.simpleName})"
            }
            onProgress(i + 1)
        }
        return ok to failed
    }

    // ---- Rapports, journaux, notes : copiés depuis un dossier choisi ----

    private fun textDest(name: String): String? = when {
        name.startsWith("SurfCam-journal-") -> "Download/CodexSurfCam/Journaux"
        name.startsWith("SurfCam-rapport-") || name.startsWith("SurfCam-camera2-") || name.startsWith("SurfCam-index-") ||
            name.startsWith("SurfCam-corrections-") || name.startsWith("SurfCam-diag") -> "Download/CodexSurfCam/Rapports"
        name.startsWith("SurfCam-note-") || name.startsWith("SurfCam-") -> "Download/CodexSurfCam"
        Regex("""^\d{4}-\d{2}-\d{2} \d{2}h\d{2} - (Vague|Rejet) \d+ - rapport\.txt$""").matches(name) -> "Download/CodexSurfCam"
        else -> null
    }

    /** Copie les rapports et journaux SurfCam trouvés dans le dossier [tree] (et ses sous-dossiers). Rend (copiés, déjà là, échecs). */
    fun copyTexts(tree: Uri, onProgress: (String) -> Unit = {}): Triple<Int, Int, List<String>> {
        val found = ArrayList<Pair<Uri, String>>()
        fun walk(docId: String, depth: Int) {
            if (depth > 4) return
            try {
                resolver.query(
                    DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId),
                    arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE),
                    null, null, null,
                )?.use { c ->
                    while (c.moveToNext()) {
                        val id = c.getString(0) ?: continue
                        val name = c.getString(1) ?: continue
                        if (c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) walk(id, depth + 1)
                        else if (textDest(name) != null && !name.endsWith(".mp4")) found += DocumentsContract.buildDocumentUriUsingTree(tree, id) to name
                    }
                }
            } catch (_: Exception) {
            }
        }
        walk(DocumentsContract.getTreeDocumentId(tree), 0)
        var copied = 0
        var skipped = 0
        val failed = ArrayList<String>()
        for ((src, name) in found.distinctBy { it.second }) {
            val dest = textDest(name) ?: continue
            onProgress(name)
            if (existsInDownloads(name)) { skipped++; continue }
            try {
                val target = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name)
                    put(MediaStore.Downloads.RELATIVE_PATH, "$dest/")
                    put(MediaStore.Downloads.MIME_TYPE, if (name.endsWith(".m4a")) "audio/mp4" else if (name.endsWith(".jpg")) "image/jpeg" else "text/plain")
                }) ?: throw IllegalStateException("création refusée")
                resolver.openInputStream(src).use { input ->
                    resolver.openOutputStream(target, "w").use { out -> input!!.copyTo(out!!) }
                }
                copied++
            } catch (e: Exception) {
                failed += "$name (${e.message ?: e.javaClass.simpleName})"
            }
        }
        return Triple(copied, skipped, failed)
    }

    private fun existsInDownloads(name: String): Boolean = try {
        resolver.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.Downloads._ID), "${MediaStore.Downloads.DISPLAY_NAME} = ?", arrayOf(name), null)?.use { it.count > 0 } ?: false
    } catch (_: Exception) {
        false
    }
}
