package com.surfcam.app.presentation

import android.app.Activity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.surfcam.app.data.library.Tidier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * « Ranger des vidéos transférées » : retrouve les vidéos SurfCam arrivées ailleurs sur le téléphone (transfert depuis un
 * autre téléphone) et les remet dans Movies/CodexSurfCam, d'après leur nom. Puis, au choix, copie les rapports et journaux d'un
 * dossier choisi vers Téléchargements/CodexSurfCam. Rien n'est supprimé.
 */
@Composable
internal fun TidyDialog(onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val tidier = remember { Tidier(context) }
    var scan by remember { mutableStateOf<Tidier.Scan?>(null) }
    var busy by remember { mutableStateOf(true) }
    var result by remember { mutableStateOf<String?>(null) }
    var textResult by remember { mutableStateOf<String?>(null) }

    fun rescan() {
        busy = true
        scope.launch { scan = withContext(Dispatchers.IO) { tidier.scan() }; busy = false }
    }
    // Pour voir les vidéos copiées par une autre appli, il faut l'accès aux vidéos du téléphone.
    val mediaPermission = if (android.os.Build.VERSION.SDK_INT >= 33) android.Manifest.permission.READ_MEDIA_VIDEO else android.Manifest.permission.READ_EXTERNAL_STORAGE
    val askMedia = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) result = "Sans l'accès aux vidéos, SurfCam ne voit pas celles copiées par l'appli de transfert. Autorise « Vidéos » (toutes) dans les réglages de l'appli."
        rescan()
    }
    LaunchedEffect(Unit) {
        if (androidx.core.content.ContextCompat.checkSelfPermission(context, mediaPermission) == android.content.pm.PackageManager.PERMISSION_GRANTED) rescan()
        else askMedia.launch(mediaPermission)
    }

    fun doMove() {
        val list = scan?.toMove.orEmpty()
        busy = true
        scope.launch {
            val (ok, failed) = withContext(Dispatchers.IO) { tidier.move(list) }
            result = "$ok vidéo(s) rangée(s) dans SurfCam." + (if (failed.isNotEmpty()) "\n${failed.size} refusée(s) : " + failed.take(5).joinToString(", ") else "")
            scan = withContext(Dispatchers.IO) { tidier.scan() }
            busy = false
        }
    }
    // Les vidéos copiées par une autre appli lui appartiennent : Android demande une fois l'accord pour toutes.
    val consent = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        if (r.resultCode == Activity.RESULT_OK) doMove() else result = "Rangement annulé : rien n'a bougé."
    }
    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree == null) return@rememberLauncherForActivityResult
        busy = true
        textResult = "Recherche des rapports et journaux…"
        scope.launch {
            val (copied, skipped, failed) = withContext(Dispatchers.IO) { tidier.copyTexts(tree) }
            textResult = "Rapports et journaux : $copied copié(s) dans Téléchargements/CodexSurfCam" + (if (skipped > 0) ", $skipped déjà là" else "") +
                (if (failed.isNotEmpty()) ", ${failed.size} échec(s)" else "") + (if (copied + skipped + failed.size == 0) " (aucun trouvé dans ce dossier)" else "") + "."
            busy = false
        }
    }

    AlertDialog(
        onDismissRequest = { if (!busy) onClose() },
        title = { Text("Ranger des vidéos transférées") },
        text = {
            Column(Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val s = scan
                if (s == null) Text("Recherche des vidéos SurfCam sur tout le téléphone…")
                else {
                    if (s.toMove.isEmpty()) Text("Aucune vidéo SurfCam à ranger : tout est déjà dans le dossier SurfCam (${s.alreadyThere} vidéo(s)).")
                    else {
                        Text("${s.toMove.size} vidéo(s) SurfCam trouvée(s) hors du dossier SurfCam :", fontWeight = FontWeight.SemiBold)
                        s.toMove.groupBy { it.kind }.toSortedMap(compareBy { listOf("Vagues", "Sessions", "Plans larges", "Rejets", "Films").indexOf(it) }).forEach { (kind, l) ->
                            Text("• $kind : ${l.size} (${"%.1f".format(l.sumOf { it.size } / 1e9).replace('.', ',')} Go)")
                        }
                        Text("Où elles sont : " + s.toMove.groupBy { it.from }.entries.sortedByDescending { it.value.size }.take(4).joinToString(" · ") { "${it.key} (${it.value.size})" })
                        Text("Elles seront déplacées (pas copiées, rien n'est supprimé) dans Movies/CodexSurfCam, les rejets dans Movies/CodexSurfCam/Rejets. L'appli les classe ensuite d'elle-même en vagues, sessions et plans larges d'après leur nom.")
                    }
                    if (s.duplicates > 0) Text("${s.duplicates} doublon(s) (même nom, déjà rangé ou en double) laissé(s) en place.")
                }
                result?.let { Text(it, fontWeight = FontWeight.SemiBold) }
                Text("Rapports et journaux (facultatif) : choisis le dossier où ton appli de transfert les a mis ; ils seront copiés dans Téléchargements/CodexSurfCam.")
                textResult?.let { Text(it, fontWeight = FontWeight.SemiBold) }
            }
        },
        confirmButton = {
            val list = scan?.toMove.orEmpty()
            TextButton(enabled = !busy && list.isNotEmpty(), onClick = {
                try {
                    val sender = android.provider.MediaStore.createWriteRequest(context.contentResolver, list.map { it.uri }).intentSender
                    consent.launch(IntentSenderRequest.Builder(sender).build())
                } catch (_: Exception) {
                    doMove()
                }
            }) { Text(if (busy && scan != null) "Rangement…" else "Ranger (${list.size})") }
        },
        dismissButton = {
            Column {
                TextButton(enabled = !busy, onClick = { pickFolder.launch(null) }) { Text("Rapports et journaux…") }
                TextButton(enabled = !busy, onClick = onClose) { Text("Fermer") }
            }
        },
    )
}
