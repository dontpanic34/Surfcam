package com.surfcam.app.data.library

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import com.surfcam.app.data.engine.SessionLog
import com.surfcam.app.domain.naming.VideoNaming
import java.util.Locale

/**
 * Exporte une journée entière dans un dossier choisi une fois pour toutes (dossier du Drive, carte SD, clé USB…) : vagues,
 * rejets, sessions, rapports et journaux de capteurs, rangés par sous-dossier. Ne supprime jamais rien sur le téléphone.
 */
class Exporter(context: Context) {
    private val appContext = context.applicationContext
    private val resolver = appContext.contentResolver
    private val prefs = appContext.getSharedPreferences("export", Context.MODE_PRIVATE)

    fun folder(): Uri? = prefs.getString("tree", null)?.let(Uri::parse)

    fun folderLabel(): String? = folder()?.let { Uri.decode(it.lastPathSegment ?: it.toString()) }

    /** Mémorise le dossier choisi (et garde le droit d'y écrire après le redémarrage). */
    fun setFolder(tree: Uri) {
        try {
            appContext.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        } catch (_: Exception) {
        }
        prefs.edit().putString("tree", tree.toString()).apply()
    }

    private fun isWave(name: String): Boolean {
        val p = VideoNaming.parse(name) ?: return false
        return !p.isSession && !p.isFilm && !p.isMontage
    }

    /** Un fichier à exporter : sous-dossier de destination, nom, taille, jour auquel il appartient. */
    class Item(
        val folder: String, val name: String, val size: Long, val day: java.time.LocalDate, val alwaysResend: Boolean = false,
        /** Où se trouve le fichier sur le téléphone, pour pouvoir le supprimer (l'un ou l'autre, ou aucun pour un fichier calculé). */
        val uri: Uri? = null, val file: java.io.File? = null,
        val open: () -> java.io.InputStream?,
    )

    /** Ce qu'il y a à exporter pour un jour donné, pour la liste des jours. */
    class DaySummary(val day: java.time.LocalDate, val waves: Int, val rejects: Int, val sessions: Int, val reports: Int, val bytes: Long)

    private val dayInName = Regex("(20\\d{2})-(\\d{2})-(\\d{2})")

    /**
     * Jour auquel appartient un fichier : la date écrite dans son nom (celle de la prise de vue), sinon sa date de modification.
     * La date de modification seule ne suffit pas : un fichier déplacé plus tard vers la carte SD la voit changer.
     */
    private fun dayOf(name: String, modifiedMs: Long): java.time.LocalDate {
        dayInName.find(name)?.let { m ->
            try {
                return java.time.LocalDate.of(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt())
            } catch (_: Exception) {
            }
        }
        return java.time.Instant.ofEpochMilli(modifiedMs).atZone(java.time.ZoneId.systemDefault()).toLocalDate()
    }

    /** Les jours où l'appli a enregistré quelque chose, du plus récent au plus ancien. */
    fun days(): List<DaySummary> = everything(null).groupBy { it.day }.map { (day, items) ->
        DaySummary(
            day,
            waves = items.count { it.folder == "Vagues" && it.name.endsWith(".mp4") },
            rejects = items.count { it.folder == "Rejets" && it.name.endsWith(".mp4") },
            sessions = items.count { it.folder == "Sessions" },
            reports = items.count { it.name.endsWith(".txt") },
            bytes = items.sumOf { it.size.coerceAtLeast(0L) },
        )
    }.sortedByDescending { it.day }

    fun everything(day: java.time.LocalDate?, dedupe: Boolean = true): List<Item> {
        val library = VideoLibrary(appContext)
        val videos = (library.list() + library.listRejected()).filter { !it.pending && (day == null || dayOf(it.name, it.modifiedMs) == day) }
            .let { all -> if (dedupe) all.groupBy { it.name }.values.map { copies -> copies.maxBy { it.sizeBytes } } else all }.sortedBy { it.modifiedMs }
        val items = ArrayList<Item>()
        for (v in videos) {
            val base = v.name.removeSuffix(".mp4")
            val folder = when {
                VideoNaming.isReject(v.name) -> "Rejets"
                VideoNaming.isWidePart(v.name) -> "Témoin large"
                v.isSession || VideoNaming.parse(v.name)?.isFilm == true -> "Sessions"
                isWave(v.name) -> "Vagues"
                else -> "Autres"
            }
            val d = dayOf(v.name, v.modifiedMs)
            items += Item(folder, "$base.mp4", v.sizeBytes, d, uri = v.uri) { resolver.openInputStream(v.uri) }
            if (folder == "Vagues" || folder == "Rejets") {
                findDownload("$base - rapport.txt")?.let { report -> items += Item(folder, "$base - rapport.txt", sizeOf(report), d, uri = report) { resolver.openInputStream(report) } }
            }
        }
        // Rapports de session et journaux de capteurs (ceux qui permettent de rejouer la session) : dans Téléchargements et
        // dans le dossier privé de l'appli ; chaque nom n'est pris qu'une fois.
        for ((prefix, folder, privateDir) in listOf(Triple("SurfCam-rapport-", "Rapports", "rapports"), Triple("SurfCam-journal-", "Journaux", "journaux"), Triple("SurfCam-note-", "Notes vocales", "notes"), Triple("SurfCam-index-", "Rapports", "index"), Triple("SurfCam-corrections-", "Rapports", "corrections"))) {
            val names = HashSet<String>()
            try {
                resolver.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    arrayOf(MediaStore.Downloads._ID, MediaStore.Downloads.DISPLAY_NAME, MediaStore.Downloads.SIZE, MediaStore.Downloads.DATE_MODIFIED),
                    "${MediaStore.Downloads.DISPLAY_NAME} LIKE ?", arrayOf("$prefix%"), null)?.use { cursor ->
                    while (cursor.moveToNext()) {
                        val name = cursor.getString(1) ?: continue
                        val d = dayOf(name, cursor.getLong(3) * 1000L)
                        if (day != null && d != day) continue
                        val uri = android.content.ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cursor.getLong(0))
                        // L'index et les corrections changent quand on corrige les vagues : toujours renvoyés (quelques Ko).
                        if (names.add(name)) items += Item(folder, name, cursor.getLong(2), d, alwaysResend = prefix in EDITABLE, uri = uri) { resolver.openInputStream(uri) }
                    }
                }
            } catch (_: Exception) { }
            java.io.File(appContext.filesDir, privateDir).listFiles()?.filter { it.isFile && it.name !in names }?.forEach { file ->
                val d = dayOf(file.name, file.lastModified())
                if (day == null || d == day) items += Item(folder, file.name, file.length(), d, alwaysResend = prefix in EDITABLE, file = file) { file.inputStream() }
            }
        }
        // Les vignettes des silhouettes (une par vague, gardée ou rejetée) : elles servent à juger et à améliorer le tri.
        java.io.File(appContext.filesDir, "silhouettes").listFiles()?.filter { it.isFile && it.name.endsWith(".jpg") }?.forEach { file ->
            val d = dayOf(file.name, file.lastModified())
            if (day == null || d == day) items += Item("Silhouettes", file.name, file.length(), d, file = file) { file.inputStream() }
        }
        // Qui surfe chaque vague (« Trier mes vagues » et le lecteur), un petit fichier par jour : il dit qui est sur chaque clip,
        // ce qui sert ensuite à mesurer et à entraîner la reconnaissance.
        val who = MyWaves(appContext).allSurfers()
        for ((d, clips) in items.filter { (it.folder == "Vagues" || it.folder == "Rejets") && it.name.endsWith(".mp4") }.groupBy { it.day }) {
            val names = clips.map { it.name.removeSuffix(".mp4") }.distinct().sorted()
            val text = buildString {
                append("Surfeurs des vagues du $d (${names.count { it in who }} sur ${names.size} renseignées)\n")
                for (n in names) append((who[n] ?: "?").padEnd(16)).append(n).append('\n')
            }.toByteArray()
            items += Item("Rapports", "SurfCam-surfeurs-$d.txt", text.size.toLong(), d, alwaysResend = true) { java.io.ByteArrayInputStream(text) }
        }
        // Un jour où un film de session assemblé existe, ses morceaux de 2 minutes ne sont pas renvoyés en double.
        val filmDays = items.filter { it.folder == "Sessions" && VideoNaming.parse(it.name)?.isFilm == true }.map { it.day }.toSet()
        val kept = if (!dedupe) items else items.filter { it.folder != "Sessions" || it.day !in filmDays || VideoNaming.parse(it.name)?.isFilm == true }
        val order = listOf("Rapports", "Journaux", "Notes vocales", "Silhouettes", "Vagues", "Rejets", "Sessions", "Témoin large", "Autres")
        return kept.sortedBy { order.indexOf(it.folder) }
    }

    /** Ce que contient un jour, par groupe, pour proposer la suppression : nombre de fichiers et place occupée. */
    fun dayContent(day: java.time.LocalDate): Map<String, Pair<Int, Long>> =
        everything(day, dedupe = false).filter { it.uri != null || it.file != null }.distinctBy { it.uri ?: it.file }.groupBy { groupOf(it.folder) }
            .mapValues { (_, l) -> l.size to l.sumOf { it.size.coerceAtLeast(0L) } }

    /** Groupes proposés à la suppression. */
    fun groupOf(folder: String): String = when (folder) {
        "Vagues" -> GROUP_WAVES
        "Rejets" -> GROUP_REJECTS
        "Sessions", "Témoin large" -> GROUP_SESSIONS
        else -> GROUP_REPORTS
    }

    class DeleteResult(val deleted: Int, val freedBytes: Long, val needConsent: List<Uri>, val failed: Int)

    /**
     * Supprime du téléphone (et de la carte SD) les fichiers du jour [day] appartenant aux groupes [groups]. Ne touche jamais au
     * dossier d'export ni au Drive. Une vidéo créée par une installation précédente de l'appli demande l'accord d'Android : elle
     * est rendue dans [DeleteResult.needConsent] pour que l'écran le demande.
     */
    fun deleteDay(day: java.time.LocalDate, groups: Set<String>): DeleteResult {
        var deleted = 0
        var freed = 0L
        var failed = 0
        val consent = ArrayList<Uri>()
        for (item in everything(day, dedupe = false).filter { groupOf(it.folder) in groups && (it.uri != null || it.file != null) }.distinctBy { it.uri ?: it.file }) {
            try {
                val ok = when {
                    item.file != null -> item.file.delete()
                    item.uri != null -> resolver.delete(item.uri, null, null) > 0
                    else -> continue
                }
                if (ok) { deleted++; freed += item.size.coerceAtLeast(0L) } else failed++
            } catch (e: SecurityException) {
                item.uri?.let { consent += it } ?: failed++
            } catch (_: Exception) {
                failed++
            }
        }
        SessionLog.ev("suppression", "jour $day, groupes ${groups.joinToString()} : $deleted fichier(s) supprimé(s), ${freed / 1_000_000} Mo libérés, ${consent.size} à confirmer, $failed échec(s)")
        return DeleteResult(deleted, freed, consent, failed)
    }

    companion object {
        /** Fichiers que la revue modifie : renvoyés à chaque export. */
        val EDITABLE = setOf("SurfCam-index-", "SurfCam-corrections-")
        const val GROUP_WAVES = "Vagues"
        const val GROUP_REJECTS = "Rejets"
        const val GROUP_SESSIONS = "Films de session"
        const val GROUP_REPORTS = "Rapports, journaux, vignettes, notes"
    }

    /** UPLOADING : SurfCam a remis le fichier complet à l'appli Drive, qui le met encore en ligne (le Drive affiche alors une taille plus petite). */
    enum class Status { SENT, UPLOADING, PARTIAL, MISSING }

    // Fichiers que SurfCam a copiés en entier vers le dossier d'export (clé « dossier/nom », valeur : taille). Sert à ne pas
    // prendre pour « incomplet » un fichier que l'appli Drive est simplement en train de mettre en ligne.
    private fun handedKey(item: Item) = "remis_${item.folder}/${item.name}"
    private fun wasHanded(item: Item) = item.size > 0 && prefs.getLong(handedKey(item), -1L) == item.size
    /** Oublie qu'un fichier a été remis à Drive : le prochain envoi le refera entièrement. */
    fun forget(item: Item) { prefs.edit().remove(handedKey(item)).apply() }

    /**
     * Ce qui est déjà dans le dossier d'export, fichier par fichier, sans rien créer ni envoyer : envoyé (même nom et même
     * taille), incomplet (présent mais plus petit, envoi interrompu) ou manquant. Clé : « dossier/nom ». Null si le dossier
     * d'export n'est pas choisi ou illisible.
     */
    fun check(items: List<Item>): Map<String, Status>? {
        val tree = folder() ?: return null
        val rootId = try { DocumentsContract.getTreeDocumentId(tree) } catch (_: Exception) { return null }
        val folders = children(tree, rootId)
        val out = HashMap<String, Status>()
        for ((name, group) in items.groupBy { it.folder }) {
            val here = folders[name]?.let { children(tree, it.first) } ?: emptyMap()
            for (item in group) {
                val there = here[item.name]?.second
                out["${item.folder}/${item.name}"] = when {
                    there == null -> Status.MISSING
                    item.alwaysResend || item.size <= 0 || there >= item.size -> Status.SENT
                    wasHanded(item) -> Status.UPLOADING
                    else -> Status.PARTIAL
                }
            }
        }
        return out
    }

    /** Place libre sur le téléphone : l'appli Drive garde une copie de chaque fichier tant qu'elle ne l'a pas envoyé. */
    fun phoneFreeBytes(): Long = try { android.os.StatFs(android.os.Environment.getDataDirectory().path).availableBytes } catch (_: Exception) { Long.MAX_VALUE }

    private val folderCache = HashMap<String, String>()

    /**
     * Envoie un seul fichier dans le dossier d'export, en suivant l'avancement ([onBytes] reçoit les octets copiés). Ne
     * renvoie pas un fichier déjà présent avec la même taille. Vérifie la taille après copie. Rend null si c'est bon, sinon
     * la raison de l'échec, en clair.
     */
    fun sendOne(item: Item, onBytes: (Long) -> Unit, cancelled: () -> Boolean = { false }): String? {
        val tree = folder() ?: return "Choisis d'abord le dossier d'export."
        return try {
            val rootId = DocumentsContract.getTreeDocumentId(tree)
            val dirId = folderCache.getOrPut(item.folder) { ensureFolder(tree, rootId, item.folder) }
            val old = children(tree, dirId)[item.name]
            if (!item.alwaysResend && old != null && old.second >= item.size && old.second > 0L) { onBytes(item.size); return null }
            // Déjà remis en entier à Drive, qui le met en ligne : surtout ne pas le supprimer ni le renvoyer (ça relançait sa
            // mise en ligne à zéro, d'où les fichiers « refusés » vingt fois).
            if (!item.alwaysResend && old != null && wasHanded(item)) { onBytes(item.size); return null }
            if (item.size > 0 && phoneFreeBytes() < item.size + 300_000_000L) return "téléphone presque plein : laisse l'appli Drive finir d'envoyer, puis reprends"
            val dirUri = DocumentsContract.buildDocumentUriUsingTree(tree, dirId)
            val mime = if (item.name.endsWith(".mp4")) "video/mp4" else if (item.name.endsWith(".jpg")) "image/jpeg" else if (item.name.endsWith(".m4a")) "audio/mp4" else "text/plain"
            // Copie incomplète d'un essai précédent sur le Drive (plus petite que le fichier du téléphone) : on la supprime du
            // Drive et on envoie un fichier neuf à la place (Drive gère mal l'écrasement : il gardait l'ancienne taille).
            // Les « … - incomplet.mp4 » laissés par la version précédente sont supprimés de la même façon. Seules des copies
            // sur le Drive sont supprimées, jamais le fichier du téléphone.
            val siblings = children(tree, dirId)
            val leftover = item.name.removeSuffix(".mp4") + " - incomplet.mp4"
            if (item.name.endsWith(".mp4")) siblings[leftover]?.let { runCatching { DocumentsContract.deleteDocument(resolver, DocumentsContract.buildDocumentUriUsingTree(tree, it.first)) } }
            val target = if (old != null && (item.alwaysResend || old.second <= 0L)) DocumentsContract.buildDocumentUriUsingTree(tree, old.first)
            else {
                if (old != null) {
                    val oldUri = DocumentsContract.buildDocumentUriUsingTree(tree, old.first)
                    val deleted = try { DocumentsContract.deleteDocument(resolver, oldUri) } catch (_: Exception) { false }
                    // Suppression refusée par Drive : on la met de côté sous un autre nom pour ne pas la confondre.
                    if (!deleted) try { DocumentsContract.renameDocument(resolver, oldUri, leftover) } catch (_: Exception) { }
                }
                DocumentsContract.createDocument(resolver, dirUri, mime, item.name) ?: return "création du fichier refusée par Drive"
            }
            val input = item.open() ?: return "fichier introuvable sur le téléphone"
            var copied = 0L
            input.use { src ->
                (resolver.openOutputStream(target, "wt") ?: return "écriture refusée par Drive").use { out ->
                    val buf = ByteArray(256 * 1024)
                    var last = 0L
                    while (true) {
                        if (cancelled()) return "arrêté"
                        val n = src.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        copied += n
                        if (copied - last >= 2_000_000L) { onBytes(copied); last = copied }
                    }
                }
            }
            onBytes(copied)
            // On juge sur ce qui a été réellement copié : la taille affichée par Drive peut rester l'ancienne quelques minutes.
            if (item.size > 0 && copied != item.size) "copie incomplète (${copied / 1_000_000} Mo sur ${item.size / 1_000_000} Mo) : touche pour réessayer"
            else { if (item.size > 0) prefs.edit().putLong(handedKey(item), item.size).apply(); null }
        } catch (e: Exception) {
            val m = e.message ?: e.javaClass.simpleName
            if (m.contains("ENOSPC")) "téléphone plein (l'appli Drive garde une copie en attente d'envoi)" else m
        }
    }

    class AllResult(val sent: Int, val skipped: Int, val failed: List<String>, val bytes: Long)

    fun exportAll(items: List<Item>, onProgress: (Int, Int, String) -> Unit): AllResult {
        val tree = folder() ?: return AllResult(0, 0, listOf("Choisis d'abord le dossier d'export."), 0)
        val rootId = try { DocumentsContract.getTreeDocumentId(tree) } catch (_: Exception) { return AllResult(0, 0, listOf("Dossier d'export illisible : choisis-le de nouveau."), 0) }
        var sent = 0
        var skipped = 0
        var bytes = 0L
        val failed = ArrayList<String>()
        val folderIds = HashMap<String, String>()
        val existing = HashMap<String, Map<String, Pair<String, Long>>>()
        for ((i, first) in items.withIndex()) {
            onProgress(i, items.size, first.name)
            val toSend = listOf(first)
            for (item in toSend) try {
                val dirId = folderIds.getOrPut(item.folder) { ensureFolder(tree, rootId, item.folder) }
                val here = existing.getOrPut(item.folder) { children(tree, dirId) }
                val old = here[item.name]
                if (!item.alwaysResend && old != null && old.second >= item.size && old.second > 0L) { skipped++; continue }
                val dirUri = DocumentsContract.buildDocumentUriUsingTree(tree, dirId)
                val mime = if (item.name.endsWith(".mp4")) "video/mp4" else if (item.name.endsWith(".jpg")) "image/jpeg" else if (item.name.endsWith(".m4a")) "audio/mp4" else "text/plain"
                val target = old?.let { DocumentsContract.buildDocumentUriUsingTree(tree, it.first) }
                    ?: DocumentsContract.createDocument(resolver, dirUri, mime, item.name) ?: throw IllegalStateException("création impossible")
                val input = item.open() ?: throw IllegalStateException("lecture impossible")
                val copied = input.use { src -> resolver.openOutputStream(target, "wt")?.use { out -> src.copyTo(out) } ?: throw IllegalStateException("écriture impossible") }
                val targetSize = sizeOf(target)
                if (targetSize > 0 && item.size > 0 && targetSize != item.size && targetSize != copied) throw IllegalStateException("taille différente après copie")
                sent++
                bytes += copied
            } catch (e: Exception) {
                failed += "${item.folder}/${item.name} : ${e.javaClass.simpleName} ${e.message ?: ""}".trim()
            }
            if (failed.lastOrNull()?.contains("ENOSPC") == true) break
        }
        onProgress(items.size, items.size, "")
        return AllResult(sent, skipped, failed, bytes)
    }

    private fun children(tree: Uri, dirDocId: String): Map<String, Pair<String, Long>> {
        val out = HashMap<String, Pair<String, Long>>()
        try {
            resolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, dirDocId),
                arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_SIZE),
                null, null, null)?.use { c ->
                    while (c.moveToNext()) {
                        val name = c.getString(1) ?: continue
                        val e = c.getString(0) to (if (c.isNull(2)) 0L else c.getLong(2))
                        // Deux fichiers du même nom (copie incomplète + copie complète) : on retient le plus gros.
                        if ((out[name]?.second ?: -1L) < e.second) out[name] = e
                    }
                }
        } catch (_: Exception) { }
        return out
    }

    private fun ensureFolder(tree: Uri, parentId: String, name: String): String {
        children(tree, parentId)[name]?.let { return it.first }
        val parent = DocumentsContract.buildDocumentUriUsingTree(tree, parentId)
        val created = DocumentsContract.createDocument(resolver, parent, DocumentsContract.Document.MIME_TYPE_DIR, name)
            ?: throw IllegalStateException("création du dossier impossible : $name")
        return DocumentsContract.getDocumentId(created)
    }

    private fun sizeOf(uri: Uri): Long = try {
        resolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_SIZE), null, null, null)?.use { if (it.moveToFirst()) it.getLong(0) else -1L } ?: -1L
    } catch (_: Exception) { -1L }

    private fun findDownload(displayName: String): Uri? = try {
        resolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.Downloads._ID),
            "${MediaStore.Downloads.DISPLAY_NAME} = ?", arrayOf(displayName), null,
        )?.use { c ->
            if (c.moveToFirst()) android.content.ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, c.getLong(0)) else null
        }
    } catch (_: Exception) {
        null
    }
}
