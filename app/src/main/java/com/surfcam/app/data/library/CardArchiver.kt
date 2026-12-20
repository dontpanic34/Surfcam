package com.surfcam.app.data.library

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.surfcam.app.data.storage.SafCard
import java.security.MessageDigest

/**
 * Copie toute une journée de SurfCam (vidéos : vagues, rejets, plans larges, sessions ; et rapports, journaux, notes) sur la
 * carte USB choisie, dans un dossier par jour : Movies/CodexSurfCam/<jour>/<famille>/. Chaque fichier est copié sous un nom
 * provisoire « .part », relu en entier, comparé (SHA-256) à l'original, puis renommé. Rien n'est effacé du téléphone ici :
 * [freeUp] ne supprime, sur demande, que les vidéos dont la copie est vérifiée sur la carte.
 */
class CardArchiver(context: Context) {
    private val app = context.applicationContext
    private val resolver = app.contentResolver
    private val exporter = Exporter(app)

    fun days(): List<Exporter.DaySummary> = exporter.days()
    /**
     * Fichiers du jour qui sont sur le TÉLÉPHONE (MediaStore ou dossier privé de l'appli). Les vidéos déjà sur la carte, que
     * la bibliothèque liste aussi, sont écartées : elles ne servent jamais de source et ne sont jamais proposées à la suppression.
     */
    fun items(day: java.time.LocalDate): List<Exporter.Item> = exporter.everything(day, dedupe = false)
        .filter { it.uri == null || it.uri.authority == android.provider.MediaStore.AUTHORITY }
        .groupBy { it.folder + "/" + it.name }.values.map { copies -> copies.maxBy { it.size } }

    private fun folderPath(day: java.time.LocalDate, item: Exporter.Item) = "Movies/CodexSurfCam/$day/${item.folder}"

    // Dossiers de la carte déjà trouvés ou créés (chemin → document), pour ne pas les rechercher à chaque fichier : sur la carte
    // du 15/12, une recherche ratée faisait recréer « SurfCam », refusé (« Failed to mkdir …/CodexSurfCam (1) »).
    private val folders = HashMap<String, Uri>()

    private fun folder(path: String): Uri? {
        folders[path]?.let { return it }
        var dir = SafCard.folder(app, "") ?: return null
        var sofar = ""
        for (part in path.split('/').filter { it.isNotBlank() }) {
            sofar = if (sofar.isEmpty()) part else "$sofar/$part"
            folders[sofar]?.let { dir = it; continue }
            val found = SafCard.child(app, dir, part) ?: try {
                DocumentsContract.createDocument(resolver, dir, DocumentsContract.Document.MIME_TYPE_DIR, part)
            } catch (_: Exception) { null }
            // Création refusée : le dossier existe sans doute déjà (recherche ratée) ; on le recherche une seconde fois.
                ?: run { Thread.sleep(300); SafCard.child(app, dir, part) }
                ?: return null
            dir = found
            folders[sofar] = dir
        }
        return dir
    }

    private fun sizeOf(uri: Uri): Long = try {
        resolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_SIZE), null, null, null)?.use { if (it.moveToFirst()) it.getLong(0) else -1L } ?: -1L
    } catch (_: Exception) { -1L }

    /** Fichiers déjà complets sur la carte (même nom, même taille dans le dossier du jour) : clé « famille/nom ». */
    fun onCard(day: java.time.LocalDate, items: List<Exporter.Item>): Set<String> {
        val out = HashSet<String>()
        for ((folder, group) in items.groupBy { it.folder }) {
            val dir = SafCard.existingFolder(app, "Movies/CodexSurfCam/$day/$folder") ?: continue
            for (item in group) {
                if (item.alwaysResend) continue
                val f = SafCard.child(app, dir, item.name) ?: continue
                if (item.size > 0 && sizeOf(f) == item.size) out += "${item.folder}/${item.name}"
            }
        }
        return out
    }

    /** Copie un fichier. Rend null si c'est fait et vérifié (ou déjà sur la carte), sinon la raison en clair. */
    fun copyOne(day: java.time.LocalDate, item: Exporter.Item, onBytes: (Long) -> Unit, cancelled: () -> Boolean): String? {
        return try {
            if (SafCard.isPhoneFolder(app)) return "le dossier choisi est sur le téléphone, pas sur la carte"
            if (!SafCard.isReady(app)) return "carte absente ou non montée"
            val dir = folder(folderPath(day, item)) ?: return "dossier de la carte impossible à créer"
            val existing = SafCard.child(app, dir, item.name)
            if (existing != null) {
                if (!item.alwaysResend && item.size > 0 && sizeOf(existing) == item.size) { onBytes(item.size); return null }
                // Copie incomplète ou ancienne (sur la carte seulement) : remplacée.
                try { DocumentsContract.deleteDocument(resolver, existing) } catch (_: Exception) { }
            }
            val free = SafCard.freeBytes(app)
            if (free != null && item.size > 0 && free < item.size + 50_000_000L) return "carte pleine"
            SafCard.child(app, dir, item.name + ".part")?.let { try { DocumentsContract.deleteDocument(resolver, it) } catch (_: Exception) { } }
            val target = DocumentsContract.createDocument(resolver, dir, "application/octet-stream", item.name + ".part") ?: return "création refusée par la carte"
            try {
                val md = MessageDigest.getInstance("SHA-256")
                var copied = 0L
                val input = (try { item.open() } catch (_: java.io.FileNotFoundException) { null })
                    ?: run { DocumentsContract.deleteDocument(resolver, target); return ABSENT }
                input.use { src ->
                    (resolver.openOutputStream(target, "w") ?: return "écriture refusée par la carte").use { out ->
                        val buf = ByteArray(1024 * 1024)
                        var last = 0L
                        while (true) {
                            if (cancelled()) { out.flush(); DocumentsContract.deleteDocument(resolver, target); return "arrêté" }
                            val n = src.read(buf)
                            if (n < 0) break
                            md.update(buf, 0, n); out.write(buf, 0, n); copied += n
                            if (copied - last >= 4_000_000L) { onBytes(copied); last = copied }
                        }
                    }
                }
                val srcHash = md.digest()
                val rd = MessageDigest.getInstance("SHA-256")
                var back = 0L
                (resolver.openInputStream(target) ?: return "relecture impossible").use { r ->
                    val buf = ByteArray(1024 * 1024)
                    while (true) { val n = r.read(buf); if (n < 0) break; rd.update(buf, 0, n); back += n }
                }
                if (back != copied || !rd.digest().contentEquals(srcHash)) {
                    DocumentsContract.deleteDocument(resolver, target)
                    return "copie non conforme à l'original (réessaie)"
                }
                val renamed = try { DocumentsContract.renameDocument(resolver, target, item.name) } catch (_: Exception) { null }
                if (renamed == null) {
                    // Un fichier du même nom existe déjà (copie précédente que la recherche n'avait pas vue) : s'il est
                    // complet, on garde celui-là ; sinon on le remplace par la copie vérifiée.
                    val other = SafCard.child(app, dir, item.name)
                    if (other != null && item.size > 0 && sizeOf(other) == item.size) {
                        DocumentsContract.deleteDocument(resolver, target)
                    } else {
                        other?.let { try { DocumentsContract.deleteDocument(resolver, it) } catch (_: Exception) { } }
                        (try { DocumentsContract.renameDocument(resolver, target, item.name) } catch (_: Exception) { null })
                            ?: return "renommage refusé par la carte"
                    }
                }
                onBytes(item.size)
                null
            } catch (e: Exception) {
                try { DocumentsContract.deleteDocument(resolver, target) } catch (_: Exception) { }
                throw e
            }
        } catch (e: Exception) {
            val m = e.message ?: e.javaClass.simpleName
            if (m.contains("ENOSPC")) "carte pleine" else m
        }
    }

    companion object {
        /** Le fichier n'est plus sur le téléphone (déjà déplacé ou supprimé) : rien à copier, ce n'est pas une erreur. */
        const val ABSENT = "absent du téléphone"
    }

    class FreeResult(val deleted: Int, val freedBytes: Long, val needConsent: List<Uri>, val failed: Int)

    /** Vidéos du téléphone dont la copie complète est sur la carte (les rapports et journaux ne sont jamais proposés). */
    fun freeable(day: java.time.LocalDate, items: List<Exporter.Item>): List<Exporter.Item> {
        val ok = onCard(day, items)
        return items.filter { it.name.endsWith(".mp4") && it.uri?.authority == android.provider.MediaStore.AUTHORITY && "${it.folder}/${it.name}" in ok }
    }

    /** Supprime du téléphone ces vidéos (déjà vérifiées sur la carte). Une vidéo d'une autre installation demande l'accord d'Android. */
    fun freeUp(list: List<Exporter.Item>): FreeResult {
        var deleted = 0; var freed = 0L; var failed = 0
        // Garde-fou : jamais de suppression si le « dossier de la carte » est en fait sur le téléphone.
        if (SafCard.isPhoneFolder(app)) return FreeResult(0, 0, emptyList(), list.size)
        val consent = ArrayList<Uri>()
        for (item in list) {
            val uri = item.uri ?: continue
            if (uri.authority != android.provider.MediaStore.AUTHORITY) continue // jamais un fichier de la carte
            try {
                if (resolver.delete(uri, null, null) > 0) { deleted++; freed += item.size.coerceAtLeast(0L) } else failed++
            } catch (_: SecurityException) { consent += uri } catch (_: Exception) { failed++ }
        }
        com.surfcam.app.data.engine.SessionLog.ev("carte", "libération du téléphone : $deleted vidéo(s) supprimée(s) (${freed / 1_000_000} Mo), ${consent.size} à confirmer, $failed échec(s)")
        return FreeResult(deleted, freed, consent, failed)
    }
}
