package com.surfcam.app.data.library

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.media.MediaMetadataRetriever
import android.provider.DocumentsContract
import android.provider.MediaStore
import com.surfcam.app.data.storage.SafCard
import android.util.Size
import com.surfcam.app.data.storage.StorageTarget
import com.surfcam.app.domain.naming.VideoNaming

/** Une vidéo enregistrée par l'app. [pending] : le fichier est encore en cours d'écriture ou de finalisation. */
data class LibraryVideo(
    val id: Long,
    val volume: String,
    val volumeLabel: String,
    val uri: Uri,
    val name: String,
    val modifiedMs: Long,
    val durationMs: Long,
    val sizeBytes: Long,
    val pending: Boolean,
) {
    val isSession: Boolean get() = name.startsWith("SurfCam_Session") || name.contains(" - Session - partie ")

    /** Vrai si la vidéo est sur un support externe (carte SD, clé USB) plutôt que sur le téléphone. */
    val isExternal: Boolean get() = volume != StorageTarget.PHONE

    /** Identifiant unique toutes sources confondues (un même numéro peut exister sur deux supports). */
    val key: String get() = "$volume:$id"
}

/** Liste les vidéos du dossier Movies/CodexSurfCam sur tous les supports, y compris celles qui ne sont pas encore terminées. */
class VideoLibrary(context: Context) {

    private companion object {
        val durations = java.util.concurrent.ConcurrentHashMap<String, Long>()
    }

    private val appContext = context.applicationContext
    private val resolver = appContext.contentResolver
    private val storage = StorageTarget(appContext)

    // Un film en cours de recollage (SessionMerger) reste caché jusqu'à la fin.
    fun list(): List<LibraryVideo> = listAll().filter { !VideoNaming.isReject(it.name) && !it.name.contains(SessionMerger.IN_PROGRESS) }

    /** Les clips que l'appli a rejetés (fausses alertes) mais gardés à part, du plus récent au plus ancien. */
    fun listRejected(): List<LibraryVideo> = listAll().filter { VideoNaming.isReject(it.name) }

    private fun listAll(): List<LibraryVideo> {
        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.DATE_MODIFIED,
            MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.IS_PENDING,
        )
        val args = Bundle().apply {
            putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "${MediaStore.Video.Media.RELATIVE_PATH} LIKE ?")
            putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf("Movies/CodexSurfCam/%"))
            putStringArray(ContentResolver.QUERY_ARG_SORT_COLUMNS, arrayOf(MediaStore.Video.Media.DATE_MODIFIED))
            putInt(ContentResolver.QUERY_ARG_SORT_DIRECTION, ContentResolver.QUERY_SORT_DIRECTION_DESCENDING)
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
        }
        val result = ArrayList<LibraryVideo>()
        for (volume in storage.available()) {
            if (volume.name == SafCard.VOLUME) { result += listSaf(volume.label); continue }
            val collection = StorageTarget.videoUri(volume.name)
            try {
                resolver.query(collection, projection, args, null)?.use { c ->
                    val idCol = c.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                    val nameCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                    val dateCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_MODIFIED)
                    val durCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION)
                    val sizeCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
                    val pendingCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.IS_PENDING)
                    while (c.moveToNext()) {
                        val id = c.getLong(idCol)
                        result += LibraryVideo(
                            id = id,
                            volume = volume.name,
                            volumeLabel = volume.label,
                            uri = ContentUris.withAppendedId(collection, id),
                            name = c.getString(nameCol) ?: "vidéo",
                            modifiedMs = c.getLong(dateCol) * 1000L,
                            durationMs = c.getLong(durCol),
                            sizeBytes = c.getLong(sizeCol),
                            pending = c.getInt(pendingCol) == 1,
                        )
                    }
                }
            } catch (_: Exception) {
                // Un support qui vient d'être retiré ou pas encore indexé : on l'ignore, il réapparaîtra au prochain passage.
            }
        }
        return result.sortedByDescending { it.modifiedMs }
    }

    fun delete(video: LibraryVideo): Boolean = try {
        if (video.volume == SafCard.VOLUME) DocumentsContract.deleteDocument(resolver, video.uri)
        else resolver.delete(video.uri, null, null) > 0
    } catch (_: Exception) {
        false
    }

    fun thumbnail(video: LibraryVideo, width: Int, height: Int): Bitmap? = try {
        if (video.volume == SafCard.VOLUME) frameOf(video.uri, width, height)
        else resolver.loadThumbnail(video.uri, Size(width, height), null)
    } catch (_: Exception) {
        null
    }

    /** Range un fichier produit par l'app dans les vidéos du téléphone (Movies/CodexSurfCam) sous le nom [displayName] (avec .mp4). */
    fun importFile(file: java.io.File, displayName: String): Boolean {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/CodexSurfCam")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val target = resolver.insert(StorageTarget.videoUri(StorageTarget.PHONE), values) ?: return false
        return try {
            file.inputStream().use { input -> resolver.openOutputStream(target)!!.use { output -> input.copyTo(output) } }
            resolver.update(target, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
            true
        } catch (_: Exception) {
            resolver.delete(target, null, null)
            false
        }
    }

    /**
     * Copie une vidéo d'un support externe vers le téléphone (dossier Movies/CodexSurfCam). L'original reste en place.
     * [onProgress] reçoit une valeur de 0 à 1. Renvoie false si la copie a échoué : le fichier partiel est alors supprimé.
     */
    fun copyToPhone(video: LibraryVideo, onProgress: (Float) -> Unit): Boolean {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, video.name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/CodexSurfCam")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val target = resolver.insert(StorageTarget.videoUri(StorageTarget.PHONE), values) ?: return false
        return try {
            val total = video.sizeBytes.coerceAtLeast(1)
            var copied = 0L
            val buffer = ByteArray(1 shl 20)
            resolver.openInputStream(video.uri)!!.use { input ->
                resolver.openOutputStream(target)!!.use { output ->
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        copied += n
                        onProgress((copied.toFloat() / total).coerceAtMost(1f))
                    }
                }
            }
            val done = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
            resolver.update(target, done, null, null)
            true
        } catch (_: Exception) {
            resolver.delete(target, null, null)
            false
        }
    }

    /** Récupère un clip rejeté : il devient une vague normale (nom et dossier habituels). Renvoie le nouveau nom, ou null. */
    fun promoteRejected(video: LibraryVideo): String? {
        val start = VideoNaming.rejectStart(video.name)?.toInstant()?.toEpochMilli() ?: video.modifiedMs
        val taken = list().map { it.name.removeSuffix(".mp4") }.toSet()
        var number = 1
        while (VideoNaming.clipName(start, number) in taken) number++
        val name = VideoNaming.clipName(start, number)
        if (video.volume == SafCard.VOLUME) return if (moveSaf(video, "Movies/CodexSurfCam", "$name.mp4")) name else null
        return try {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, "$name.mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/CodexSurfCam")
            }
            if (resolver.update(video.uri, values, null, null) > 0) name else null
        } catch (_: Exception) {
            null
        }
    }

    /** L'utilisateur dit « pas une vague » : le clip passe dans « Vagues rejetées » (rien n'est supprimé). Renvoie le nouveau nom. */
    fun demoteToReject(video: LibraryVideo): String? {
        val start = VideoNaming.parse(video.name)?.dateTime?.toInstant()?.toEpochMilli() ?: video.modifiedMs
        val taken = listRejected().map { it.name.removeSuffix(".mp4") }.toSet()
        var number = 1
        while (VideoNaming.rejectName(start, number) in taken) number++
        val name = VideoNaming.rejectName(start, number)
        if (video.volume == SafCard.VOLUME) return if (moveSaf(video, "Movies/CodexSurfCam/Rejets", "$name.mp4")) name else null
        return try {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, "$name.mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/CodexSurfCam/Rejets")
            }
            if (resolver.update(video.uri, values, null, null) > 0) name else null
        } catch (_: Exception) {
            null
        }
    }

    // ---- Carte USB (SAF) : invisible pour MediaStore, on lit directement ses dossiers Movies/CodexSurfCam et Movies/CodexSurfCam/Rejets.

    private fun listSaf(label: String): List<LibraryVideo> {
        val tree = SafCard.treeUri(appContext) ?: return emptyList()
        val out = ArrayList<LibraryVideo>()
        val cols = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED, DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_MIME_TYPE,
        )
        // Movies/CodexSurfCam et tous ses sous-dossiers (un dossier par jour et par famille : Movies/CodexSurfCam/2026-12-14/Vagues…).
        fun walk(dir: Uri, depth: Int) {
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getDocumentId(dir))
            try {
                resolver.query(children, cols, null, null, null)?.use { c ->
                    while (c.moveToNext()) {
                        val name = c.getString(1) ?: continue
                        val docId = c.getString(0)
                        if (c.getString(4) == DocumentsContract.Document.MIME_TYPE_DIR) {
                            if (depth < 3) walk(DocumentsContract.buildDocumentUriUsingTree(tree, docId), depth + 1)
                            continue
                        }
                        // Seulement les vidéos terminées (un « .part » est une copie en cours, effacée si elle échoue).
                        if (!name.endsWith(".mp4")) continue
                        val uri = DocumentsContract.buildDocumentUriUsingTree(tree, docId)
                        val size = c.getLong(3)
                        out += LibraryVideo(
                            id = docId.hashCode().toLong(), volume = SafCard.VOLUME, volumeLabel = label, uri = uri, name = name,
                            modifiedMs = c.getLong(2), durationMs = durationOf(uri, size), sizeBytes = size, pending = false,
                        )
                    }
                }
            } catch (_: Exception) {
                // Carte retirée pendant la lecture : elle réapparaîtra au prochain passage.
            }
        }
        walk(SafCard.existingFolder(appContext, "Movies/CodexSurfCam") ?: return emptyList(), 0)
        return out
    }

    /** Durée lue dans le fichier (MediaStore ne la fournit pas ici), gardée en mémoire tant que le fichier ne change pas. */
    private fun durationOf(uri: Uri, size: Long): Long {
        val key = "$uri|$size"
        durations[key]?.let { return it }
        val ms = try {
            MediaMetadataRetriever().run {
                try { setDataSource(appContext, uri); extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L } finally { release() }
            }
        } catch (_: Exception) { 0L }
        durations[key] = ms
        return ms
    }

    private fun frameOf(uri: Uri, width: Int, height: Int): Bitmap? = MediaMetadataRetriever().run {
        try {
            setDataSource(appContext, uri)
            getScaledFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, width, height)
        } catch (_: Exception) { null } finally { release() }
    }

    /** Déplace un fichier de la carte vers [path] sous le nom [newName] ; rien n'est supprimé. */
    private fun moveSaf(video: LibraryVideo, path: String, newName: String): Boolean = try {
        val target = SafCard.folder(appContext, path)!!
        val parent = SafCard.existingFolder(appContext, if (VideoNaming.isReject(video.name)) "Movies/CodexSurfCam/Rejets" else "Movies/CodexSurfCam")
        val moved = if (parent != null && DocumentsContract.getDocumentId(parent) != DocumentsContract.getDocumentId(target))
            DocumentsContract.moveDocument(resolver, video.uri, parent, target)!! else video.uri
        DocumentsContract.renameDocument(resolver, moved, newName) != null || video.name == newName
    } catch (_: Exception) {
        false
    }

    /** Les clips rejetés sont conservés automatiquement ; aucune purge n'est faite sans demande de l'utilisateur. */
}
