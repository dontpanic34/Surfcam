package com.surfcam.app.data.library

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import com.surfcam.app.domain.naming.VideoNaming

/**
 * Partage d'un clip sous un nom parlant, « Dorian vague 2 12h36 07-12.mp4 », sans renommer ni copier le fichier : le
 * clip garde son nom dans l'appli (l'index, les prénoms, le tri s'y réfèrent) et l'appli qui reçoit le partage voit le
 * nouveau nom. Rien n'est dupliqué : [NamedShareProvider] sert directement le fichier d'origine.
 */
object ShareNames {
    fun authority(context: Context) = context.packageName + ".partage"

    /**
     * Nom de partage d'un clip : prénom, numéro de la vague de ce surfeur ce jour-là, heure, jour. Sans prénom connu : le nom
     * d'origine. [dayVideos] sert à numéroter (vagues du même jour) ; vide, le numéro est omis.
     */
    fun nameFor(context: Context, video: LibraryVideo, dayVideos: List<LibraryVideo>): String {
        val surfers = MyWaves(context)
        val who = surfers.surferOf(video.name) ?: return video.name
        val t = VideoNaming.parse(video.name)?.dateTime
        val start = t?.toInstant()?.toEpochMilli()
        val sameDay = dayVideos.filter { v ->
            val d = VideoNaming.parse(v.name)?.dateTime
            d != null && t != null && d.toLocalDate() == t.toLocalDate() && surfers.surferOf(v.name) == who
        }.sortedBy { VideoNaming.parse(it.name)?.dateTime?.toInstant()?.toEpochMilli() ?: 0L }
        val rank = sameDay.indexOfFirst { it.key == video.key }.takeIf { it >= 0 }?.plus(1)
            ?: sameDay.count { (VideoNaming.parse(it.name)?.dateTime?.toInstant()?.toEpochMilli() ?: 0L) <= (start ?: 0L) }.takeIf { it > 0 }
        val parts = listOfNotNull(
            who,
            rank?.let { "vague $it" } ?: "vague",
            t?.let { "%dh%02d".format(it.hour, it.minute) },
            t?.let { "%02d-%02d".format(it.dayOfMonth, it.monthValue) },
        )
        return parts.joinToString(" ").replace(Regex("[\\\\/:*?\"<>|]"), "-") + ".mp4"
    }

    /** Adresse à partager : le fichier d'origine, présenté sous [displayName]. */
    fun uriFor(context: Context, video: LibraryVideo, displayName: String): Uri =
        Uri.Builder().scheme("content").authority(authority(context))
            .appendPath(video.uri.toString()).appendPath(displayName).build()

    /** Adresse de partage d'un clip avec son nom parlant (ou son nom d'origine si personne n'est désigné). */
    fun shareUri(context: Context, video: LibraryVideo, dayVideos: List<LibraryVideo>): Uri {
        val name = nameFor(context, video, dayVideos)
        return if (name == video.name) video.uri else uriFor(context, video, name)
    }
}

/** Sert un clip de l'appli sous un autre nom (voir [ShareNames]). Lecture seule, accès accordé au cas par cas. */
class NamedShareProvider : ContentProvider() {
    override fun onCreate() = true

    private fun original(uri: Uri): Uri? = uri.pathSegments.getOrNull(0)?.let(Uri::parse)
    private fun displayName(uri: Uri): String = uri.pathSegments.getOrNull(1) ?: "clip.mp4"

    override fun getType(uri: Uri) = "video/mp4"

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        val src = original(uri) ?: return null
        return context!!.contentResolver.openFileDescriptor(src, "r")
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val size = original(uri)?.let { src ->
            try { context!!.contentResolver.openFileDescriptor(src, "r")?.use { it.statSize } } catch (_: Exception) { null }
        }
        val row = cols.map { c ->
            when (c) {
                OpenableColumns.DISPLAY_NAME -> displayName(uri)
                OpenableColumns.SIZE -> size
                else -> null
            }
        }
        return MatrixCursor(cols, 1).apply { addRow(row.toTypedArray()) }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}
