package com.surfcam.app.data.storage

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract

/**
 * Carte ou clé branchée en USB (hub). Android la monte « invisible pour les applis » (mountFlags=0) : elle n'apparaît ni
 * dans /storage ni dans MediaStore. Le seul accès possible est SAF : l'utilisateur choisit une fois le dossier racine de la
 * carte dans le sélecteur Android, et l'appli garde ce droit (takePersistableUriPermission), même après débranchement.
 */
object SafCard {
    /** Nom de « volume » utilisé dans les options et la file d'envoi pour désigner la carte USB choisie par SAF. */
    const val VOLUME = "saf_card"

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences("safcard", Context.MODE_PRIVATE)

    fun treeUri(c: Context): Uri? = prefs(c).getString("tree", null)?.let(Uri::parse)

    /** À appeler avec l'URI rendue par ACTION_OPEN_DOCUMENT_TREE. */
    fun remember(c: Context, tree: Uri) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        c.contentResolver.takePersistableUriPermission(tree, flags)
        prefs(c).edit().putString("tree", tree.toString()).apply()
        StorageDiag.log("CARTE USB : dossier choisi $tree")
    }

    /** Vrai si le dossier choisi est dans la mémoire du TÉLÉPHONE (« primary ») et non sur la carte : il ne doit pas servir de carte. */
    fun isPhoneFolder(c: Context): Boolean = try {
        treeUri(c)?.let { DocumentsContract.getTreeDocumentId(it).startsWith("primary") } ?: false
    } catch (_: Exception) { false }

    fun hasPermission(c: Context): Boolean {
        val tree = treeUri(c) ?: return false
        return c.contentResolver.persistedUriPermissions.any { it.uri == tree && it.isWritePermission }
    }

    /** Vrai si la carte est branchée et lisible (dossier racine accessible). */
    fun isReady(c: Context): Boolean {
        if (!hasPermission(c) || isPhoneFolder(c)) return false
        val root = rootDoc(c) ?: return false
        return try {
            c.contentResolver.query(root, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null)?.use { it.moveToFirst() } == true
        } catch (_: Exception) {
            false
        }
    }

    fun label(c: Context): String = "Carte USB" + (treeUri(c)?.let { " (" + (it.lastPathSegment?.substringBefore(':') ?: "") + ")" } ?: "")

    /** Espace libre de la carte d'après le fournisseur de documents ; null si inconnu. */
    fun freeBytes(c: Context): Long? {
        val tree = treeUri(c) ?: return null
        return try {
            val rootsUri = DocumentsContract.buildRootsUri(tree.authority)
            val wanted = DocumentsContract.getTreeDocumentId(tree).substringBefore(':')
            c.contentResolver.query(rootsUri, arrayOf(DocumentsContract.Root.COLUMN_ROOT_ID, DocumentsContract.Root.COLUMN_AVAILABLE_BYTES), null, null, null)?.use { cur ->
                while (cur.moveToNext()) {
                    if (cur.getString(0) == wanted && !cur.isNull(1)) return cur.getLong(1).takeIf { it > 0 }
                }
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun rootDoc(c: Context): Uri? {
        val tree = treeUri(c) ?: return null
        return DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
    }

    /** Document (fichier ou dossier) nommé [name] dans le dossier [parent] ; null s'il n'existe pas. */
    fun child(c: Context, parent: Uri, name: String): Uri? {
        val tree = treeUri(c) ?: return null
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getDocumentId(parent))
        c.contentResolver.query(children, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { cur ->
            while (cur.moveToNext()) if (cur.getString(1) == name) return DocumentsContract.buildDocumentUriUsingTree(tree, cur.getString(0))
        }
        return null
    }

    /** Dossier [relativePath] (ex. « Movies/CodexSurfCam/Rejets ») sous la racine choisie, créé au besoin. */
    fun folder(c: Context, relativePath: String): Uri? {
        var dir = rootDoc(c) ?: return null
        for (part in relativePath.split('/').filter { it.isNotBlank() }) {
            dir = child(c, dir, part)
                ?: DocumentsContract.createDocument(c.contentResolver, dir, DocumentsContract.Document.MIME_TYPE_DIR, part)
                ?: return null
        }
        return dir
    }

    /** Dossier [relativePath] s'il existe déjà (sans rien créer) ; null sinon ou si la carte est absente. */
    fun existingFolder(c: Context, relativePath: String): Uri? {
        if (!hasPermission(c)) return null
        var dir = rootDoc(c) ?: return null
        for (part in relativePath.split('/').filter { it.isNotBlank() }) dir = child(c, dir, part) ?: return null
        return dir
    }

    /** Écrit 2 Mo dans un fichier d'essai puis l'efface ; null si tout va bien, sinon le message d'erreur. */
    fun testWrite(c: Context): String? {
        if (!hasPermission(c)) return "Dossier de la carte pas encore choisi (Réglages → Choisir la carte USB)."
        if (!isReady(c)) return "La carte USB n'est pas branchée ou pas montée."
        val dir = folder(c, "Movies/CodexSurfCam") ?: return "Impossible de créer le dossier SurfCam sur la carte."
        var test: Uri? = null
        return try {
            test = DocumentsContract.createDocument(c.contentResolver, dir, "application/octet-stream", "surfcam-test.tmp")
                ?: return "Impossible de créer un fichier sur la carte."
            c.contentResolver.openOutputStream(test, "w")?.use { it.write(ByteArray(2 * 1024 * 1024)) } ?: return "Impossible d'écrire sur la carte."
            null
        } catch (e: Exception) {
            "${e.javaClass.simpleName} : ${e.message}"
        } finally {
            test?.let { try { DocumentsContract.deleteDocument(c.contentResolver, it) } catch (_: Exception) {} }
        }
    }
}
