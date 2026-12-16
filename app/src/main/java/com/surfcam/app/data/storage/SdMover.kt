package com.surfcam.app.data.storage

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import java.security.MessageDigest
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Envoie en arrière-plan, vers le support choisi (carte SD), les fichiers que l'enregistrement vient d'écrire sur le téléphone.
 * L'enregistrement ne dépend ainsi jamais de la carte (bus USB, hub, alimentation) : si elle disparaît ou se réinitialise, les
 * fichiers attendent sur le téléphone et la copie reprend dès qu'elle revient. Un fichier n'est effacé du téléphone qu'une fois
 * sa copie vérifiée à l'octet près (carte USB par SAF : effacement définitif, voulu par l'utilisateur pour libérer la place). Les envois en attente survivent à un redémarrage de l'appli.
 */
object SdMover {
    private const val SEP = "\u0001"
    private data class Job(val uri: String, val name: String, val volume: String, val path: String) {
        fun encode() = listOf(uri, name, volume, path).joinToString(SEP)
    }

    private val queue = LinkedBlockingQueue<Job>()
    private var worker: Thread? = null

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences("sdmover", Context.MODE_PRIVATE)

    private fun persisted(c: Context): List<Job> = (prefs(c).getStringSet("jobs", emptySet()) ?: emptySet()).mapNotNull {
        val p = it.split(SEP)
        if (p.size == 4) Job(p[0], p[1], p[2], p[3]) else null
    }

    private fun save(c: Context, jobs: List<Job>) {
        prefs(c).edit().putStringSet("jobs", jobs.map { it.encode() }.toSet()).apply()
    }

    @Synchronized
    fun pendingCount(c: Context): Int = persisted(c).size

    /** Met un fichier (déjà sur le téléphone) en file d'attente pour la carte [volume], dans le dossier [relativePath]. */
    @Synchronized
    /** Un seul « .mp4 » à la fin du nom (« x.mp4.mp4 » → « x.mp4 »). */
    internal fun oneExtension(name: String): String = name.replace(Regex("""(\.mp4)+$"""), ".mp4")

    fun enqueue(c: Context, uri: Uri?, rawName: String, volume: String, relativePath: String) {
        if (uri == null || volume == StorageTarget.PHONE) return
        // Les appelants ajoutent « .mp4 » à un nom qui le contient parfois déjà (rapport du 14/12 : « … partie 01.mp4.mp4 »).
        val name = oneExtension(rawName)
        val job = Job(uri.toString(), name, volume, relativePath)
        // Déjà en file pour la même carte (même fichier ou même nom) : on ne le met pas deux fois.
        if (persisted(c).any { it.volume == volume && (it.uri == job.uri || (it.name == name && it.path == relativePath)) }) {
            StorageDiag.log("ENVOI VERS LA CARTE : « $name » est déjà en file d'attente, pas de doublon")
            return
        }
        save(c, persisted(c) + job)
        queue.add(job)
        ensureWorker(c.applicationContext)
        StorageDiag.log("ENVOI VERS LA CARTE : « $name » mis en file d'attente (${persisted(c).size} en attente)")
    }

    /** À appeler au démarrage de l'appli : reprend les envois restés en attente. */
    @Synchronized
    fun resume(c: Context) {
        val jobs = persisted(c)
        if (jobs.isEmpty()) return
        queue.clear()
        queue.addAll(jobs)
        ensureWorker(c.applicationContext)
        StorageDiag.log("ENVOI VERS LA CARTE : reprise de ${jobs.size} fichier(s) en attente")
    }

    @Synchronized
    private fun ensureWorker(app: Context) {
        if (worker?.isAlive == true) return
        worker = Thread({ loop(app) }, "sd-mover").also { it.start() }
    }

    private fun loop(app: Context) {
        while (true) {
            val job = queue.poll(20, TimeUnit.SECONDS) ?: return
            val done = try { process(app, job) } catch (e: Exception) {
                StorageDiag.log("ENVOI VERS LA CARTE : erreur sur « ${job.name} » : ${e.javaClass.simpleName} ${e.message}")
                false
            }
            if (!done) {
                // La carte n'est pas là ou la copie a échoué : on réessaie plus tard, sans bloquer les autres.
                try { Thread.sleep(15_000) } catch (_: InterruptedException) { return }
                queue.add(job)
            }
        }
    }

    /** Renvoie vrai si le fichier est sur la carte et effacé du téléphone, ou s'il n'existe plus. */
    private fun process(app: Context, job: Job): Boolean {
        val resolver = app.contentResolver
        val source = Uri.parse(job.uri)
        val sourceSize = try { resolver.openFileDescriptor(source, "r")?.use { it.statSize } } catch (_: Exception) { null }
        if (sourceSize == null || sourceSize <= 0) {
            forget(app, job)
            StorageDiag.log("ENVOI VERS LA CARTE : « ${job.name} » n'existe plus sur le téléphone, abandon")
            return true
        }
        if (job.volume == SafCard.VOLUME) return processSaf(app, job, source, sourceSize)
        if (!MediaStore.getExternalVolumeNames(app).contains(job.volume)) return false
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, oneExtension(job.name))
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, job.path)
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val target = resolver.insert(StorageTarget.videoUri(job.volume), values) ?: return false
        try {
            resolver.openInputStream(source)!!.use { input -> resolver.openOutputStream(target, "w")!!.use { output -> input.copyTo(output) } }
            val copied = resolver.openFileDescriptor(target, "r")?.use { it.statSize } ?: -1L
            if (copied != sourceSize) {
                resolver.delete(target, null, null)
                StorageDiag.log("ENVOI VERS LA CARTE : copie de « ${job.name} » incomplète ($copied sur $sourceSize octets), nouvel essai")
                return false
            }
            resolver.update(target, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            try { resolver.delete(target, null, null) } catch (_: Exception) {}
            throw e
        }
        // Conserver la copie téléphone : la référence SurfCam interdit toute suppression automatique.
        forget(app, job)
        StorageDiag.log("ENVOI VERS LA CARTE : « ${job.name} » copié sur la carte (${sourceSize / (1024 * 1024)} Mo) ; copie téléphone conservée")
        return true
    }

    /**
     * Carte USB par SAF : copie, puis relecture complète depuis la carte et comparaison SHA-256 avec l'original. Seulement si
     * tout concorde, l'original est effacé définitivement du téléphone (pas de corbeille), pour libérer la place pendant la
     * session (choix explicite de l'utilisateur). Au moindre doute, l'original reste et on réessaie plus tard.
     */
    private fun processSaf(app: Context, job: Job, source: Uri, sourceSize: Long): Boolean {
        val resolver = app.contentResolver
        if (!SafCard.isReady(app)) return false
        val dir = SafCard.folder(app, job.path) ?: return false
        // Un essai précédent interrompu a pu laisser un fichier partiel du même nom : on écrit sous un nom provisoire.
        // Les appelants ajoutent « .mp4 » à un nom qui le contient parfois déjà : un seul suffixe sur la carte.
        val finalName = oneExtension(job.name)
        val tmpName = finalName + ".part"
        SafCard.child(app, dir, tmpName)?.let { try { DocumentsContract.deleteDocument(resolver, it) } catch (_: Exception) {} }
        val target = DocumentsContract.createDocument(resolver, dir, "application/octet-stream", tmpName) ?: return false
        try {
            val srcHash = resolver.openInputStream(source)!!.use { input ->
                resolver.openOutputStream(target, "w")!!.use { output -> copyHashing(input, output) }
            }
            val (copiedSize, copiedHash) = resolver.openInputStream(target)!!.use { readHashing(it) }
            if (copiedSize != sourceSize || !copiedHash.contentEquals(srcHash)) {
                DocumentsContract.deleteDocument(resolver, target)
                StorageDiag.log("ENVOI VERS LA CARTE : copie de « ${job.name} » non conforme ($copiedSize sur $sourceSize octets), nouvel essai")
                return false
            }
        } catch (e: Exception) {
            try { DocumentsContract.deleteDocument(resolver, target) } catch (_: Exception) {}
            throw e
        }
        // Nom définitif : s'il existe déjà un fichier de ce nom (copie précédente identique), le fournisseur ajoute un suffixe.
        val final = DocumentsContract.renameDocument(resolver, target, finalName) ?: target
        val deleted = try { resolver.delete(source, null, null) > 0 } catch (e: Exception) {
            StorageDiag.log("ENVOI VERS LA CARTE : « ${job.name} » copié et vérifié, mais effacement du téléphone impossible : ${e.message}")
            false
        }
        forget(app, job)
        StorageDiag.log("ENVOI VERS LA CARTE : « ${job.name} » copié et vérifié sur la carte USB (${sourceSize / (1024 * 1024)} Mo) ; " +
            (if (deleted) "effacé du téléphone" else "copie téléphone conservée") + " · $final")
        return true
    }

    private fun copyHashing(input: java.io.InputStream, output: java.io.OutputStream): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(1024 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            md.update(buf, 0, n)
            output.write(buf, 0, n)
        }
        output.flush()
        (output as? java.io.FileOutputStream)?.fd?.sync()
        return md.digest()
    }

    private fun readHashing(input: java.io.InputStream): Pair<Long, ByteArray> {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(1024 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            md.update(buf, 0, n)
            total += n
        }
        return total to md.digest()
    }

    @Synchronized
    private fun forget(app: Context, job: Job) {
        save(app, persisted(app).filter { it.encode() != job.encode() })
    }
}
