package com.surfcam.app.data.library

import java.util.concurrent.ConcurrentHashMap

/**
 * Clips remplacés par une version recoupée (« Ajuster » dans la revue) : un film des vagues ouvert avant l'ajustement
 * affiche directement la nouvelle version à la place de l'ancienne. Tenu en mémoire tant que l'appli reste ouverte.
 */
object ClipReplacements {
    private val byOldKey = ConcurrentHashMap<String, String>()
    private val byOldName = ConcurrentHashMap<String, String>()

    fun note(oldKey: String, oldName: String, newName: String) {
        byOldKey[oldKey] = newName.removeSuffix(".mp4")
        byOldName[oldName.removeSuffix(".mp4")] = newName.removeSuffix(".mp4")
    }

    /** Nom actuel (sans .mp4) d'un clip, en suivant les ajustements successifs. */
    fun currentName(name: String): String {
        var n = name.removeSuffix(".mp4")
        repeat(20) { n = byOldName[n] ?: return n }
        return n
    }

    /** Nom actuel (sans .mp4) du clip qui avait cette clé, s'il a été remplacé ; null sinon. */
    fun replacementOfKey(key: String): String? = byOldKey[key]?.let { currentName(it) }
}
