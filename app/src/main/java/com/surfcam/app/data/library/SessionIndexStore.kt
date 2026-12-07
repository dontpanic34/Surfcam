package com.surfcam.app.data.library

import android.content.Context
import com.surfcam.app.domain.library.IndexEntry
import com.surfcam.app.domain.library.SessionIndexFormat
import java.io.File

/** Index des vagues de chaque session (voir [IndexEntry]), dans la mémoire de l'appli, un fichier par session. */
class SessionIndexStore(private val context: Context) {

    private val dir = File(context.filesDir, "index").apply { mkdirs() }

    private fun file(firstPartName: String) = File(dir, firstPartName.removeSuffix(".mp4") + ".txt")

    @Synchronized
    fun append(firstPartName: String, entry: IndexEntry) {
        try {
            file(firstPartName).appendText(SessionIndexFormat.line(entry) + "\n")
        } catch (_: Exception) {
        }
    }

    /** Index de la session : celui écrit au tournage, sinon reconstitué depuis le rapport, sinon null. */
    fun read(firstPartName: String): List<IndexEntry>? {
        val f = file(firstPartName)
        if (f.exists()) return SessionIndexFormat.parse(f.readText())
        val reports = File(context.filesDir, "rapports").listFiles()?.sortedByDescending { it.lastModified() } ?: return null
        for (r in reports) {
            val parsed = try {
                r.useLines { SessionIndexFormat.fromReport(it, firstPartName.removeSuffix(".mp4")) }
            } catch (_: Exception) {
                null
            } ?: continue
            // Gardé tel quel : les changements faits pendant la revue s'y ajouteront.
            try {
                f.writeText(parsed.joinToString("") { SessionIndexFormat.line(it) + "\n" })
            } catch (_: Exception) {
            }
            return parsed
        }
        return null
    }

    /** Une vague change de nom ou de statut (récupérée, rejetée par l'utilisateur). */
    @Synchronized
    fun update(firstPartName: String, oldName: String, newName: String, kind: IndexEntry.Kind) {
        val list = read(firstPartName) ?: return
        val updated = list.map { if (it.name == oldName.removeSuffix(".mp4")) it.copy(name = newName.removeSuffix(".mp4"), kind = kind) else it }
        try {
            file(firstPartName).writeText(updated.joinToString("") { SessionIndexFormat.line(it) + "\n" })
        } catch (_: Exception) {
        }
    }
}
