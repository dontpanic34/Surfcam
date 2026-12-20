package com.surfcam.app.presentation

import android.app.Activity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.surfcam.app.data.library.CardArchiver
import com.surfcam.app.data.library.Exporter
import com.surfcam.app.data.storage.SafCard
import com.surfcam.app.presentation.theme.SurfColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private fun go(bytes: Long) = if (bytes >= 1_000_000_000L) "%.1f Go".format(bytes / 1e9).replace('.', ',') else "${bytes / 1_000_000L} Mo"

/**
 * « Copier sur la carte USB » : copie TOUTE la journée de la session (vagues, rejets, plans larges, session complète, rapports,
 * journaux, notes) dans un dossier de la carte (Movies/CodexSurfCam/<jour>/…), chaque fichier relu et comparé à l'original. Rien
 * n'est effacé pendant la copie. Quand tout est vérifié, l'appli PROPOSE de libérer la place sur le téléphone (vidéos
 * seulement, celles dont la copie est vérifiée sur la carte) ; les rapports et journaux restent. Ce qui est déjà sur la carte
 * n'est pas recopié. Les vidéos se lisent ensuite dans SurfCam depuis la carte.
 */
@Composable
internal fun CardCopyDialog(initialDay: java.time.LocalDate? = null, onClose: () -> Unit) {
    val context = LocalContext.current
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val archiver = remember { CardArchiver(context) }
    var ready by remember { mutableStateOf<Boolean?>(null) }
    var free by remember { mutableStateOf<Long?>(null) }
    var dayList by remember { mutableStateOf<List<Exporter.DaySummary>?>(null) }
    var day by remember { mutableStateOf(initialDay) }
    var items by remember { mutableStateOf<List<Exporter.Item>?>(null) }
    var onCard by remember { mutableStateOf<Set<String>>(emptySet()) }
    var running by remember { mutableStateOf(false) }
    var stop by remember { mutableStateOf(false) }
    var doneFiles by remember { mutableStateOf(0) }
    var totalFiles by remember { mutableStateOf(0) }
    var doneBytes by remember { mutableLongStateOf(0L) }
    var totalBytes by remember { mutableLongStateOf(0L) }
    var currentBytes by remember { mutableLongStateOf(0L) }
    var currentName by remember { mutableStateOf("") }
    var failures by remember { mutableStateOf<List<String>>(emptyList()) }
    var note by remember { mutableStateOf<String?>(null) }
    var confirmFree by remember { mutableStateOf(false) }
    var consentPending by remember { mutableStateOf<List<Exporter.Item>>(emptyList()) }

    fun loadDay(d: java.time.LocalDate) {
        scope.launch {
            val list = withContext(Dispatchers.IO) { archiver.items(d) }
            items = list
            onCard = withContext(Dispatchers.IO) { archiver.onCard(d, list) }
            free = withContext(Dispatchers.IO) { SafCard.freeBytes(context) }
        }
    }
    fun start() {
        scope.launch {
            ready = withContext(Dispatchers.IO) { SafCard.isReady(context) && !SafCard.isPhoneFolder(context) }
            free = withContext(Dispatchers.IO) { SafCard.freeBytes(context) }
            if (ready == true && initialDay == null && day == null) dayList = withContext(Dispatchers.IO) { archiver.days() }
            day?.let { loadDay(it) }
        }
    }
    LaunchedEffect(Unit) { start() }
    DisposableEffect(running) { view.keepScreenOn = running; onDispose { view.keepScreenOn = false } }

    val pickCard = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree != null) {
            note = try { SafCard.remember(context, tree); null } catch (e: Exception) { "Accès à la carte refusé : ${e.message}" }
            start()
        }
    }
    val deleteConsent = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        val list = consentPending
        consentPending = emptyList()
        if (r.resultCode == Activity.RESULT_OK) note = "${list.size} vidéo(s) de plus supprimée(s) du téléphone."
        day?.let { loadDay(it) }
    }

    fun copy() {
        val d = day ?: return
        val all = items ?: return
        val todo = all.filter { "${it.folder}/${it.name}" !in onCard || it.alwaysResend }
        if (todo.isEmpty() || running) return
        running = true; stop = false; failures = emptyList(); note = null
        totalFiles = todo.size; doneFiles = 0
        totalBytes = todo.sumOf { it.size.coerceAtLeast(0L) }; doneBytes = 0L; currentBytes = 0L
        scope.launch {
            val failed = ArrayList<String>()
            for (item in todo) {
                if (stop) break
                currentName = item.name; currentBytes = 0L
                val err = withContext(Dispatchers.IO) { archiver.copyOne(d, item, { b -> currentBytes = b }, { stop }) }
                if (err == "arrêté") break
                if (err != null && err != CardArchiver.ABSENT) {
                    failed += "${item.name} : $err"
                    // Carte absente ou pleine : inutile d'insister sur les suivants.
                    if (err.contains("carte")) break
                }
                doneFiles++; doneBytes += item.size.coerceAtLeast(0L); currentBytes = 0L
            }
            failures = failed
            running = false
            onCard = withContext(Dispatchers.IO) { archiver.onCard(d, all) }
            free = withContext(Dispatchers.IO) { SafCard.freeBytes(context) }
            note = if (stop) "Copie arrêtée : ce qui est déjà copié reste sur la carte." else if (failed.isEmpty()) "Copie terminée et vérifiée." else null
        }
    }

    val d = day
    val list = items
    val missing = list?.count { "${it.folder}/${it.name}" !in onCard } ?: 0
    val freeable = remember(list, onCard) { if (d != null && list != null) list.filter { it.name.endsWith(".mp4") && it.uri?.authority == android.provider.MediaStore.AUTHORITY && "${it.folder}/${it.name}" in onCard } else emptyList() }
    val freeBytes = freeable.sumOf { it.size.coerceAtLeast(0L) }
    val dayFmt = remember { java.time.format.DateTimeFormatter.ofPattern("EEEE d MMMM", java.util.Locale.FRENCH) }

    AlertDialog(
        onDismissRequest = { if (!running) onClose() },
        title = { Text("Copier sur la carte USB") },
        text = {
            Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
                    ready == null -> Text("Recherche de la carte…")
                    ready == false -> {
                        Text(when {
                            SafCard.treeUri(context) == null -> "Aucune carte choisie pour l'instant."
                            SafCard.isPhoneFolder(context) -> "Le dossier choisi est dans la mémoire du TÉLÉPHONE, pas sur la carte : une copie là ne libérerait rien. Choisis la carte (son nom ressemble à « 3738-6161 », pas « Pixel » ni « primary »)."
                            else -> "La carte n'est pas branchée ou pas lisible. Branche le hub avec la carte, puis réessaie."
                        })
                        Text("Pour la choisir : touche la carte dans le sélecteur, puis « Utiliser ce dossier ».", color = SurfColors.Muted, fontSize = 13.sp)
                    }
                    d == null -> {
                        Text(SafCard.label(context) + (free?.let { " · ${go(it)} libres" } ?: ""), fontWeight = FontWeight.SemiBold)
                        val days = dayList
                        if (days == null) Text("Recherche des journées…")
                        else if (days.isEmpty()) Text("Aucune journée enregistrée sur ce téléphone.")
                        else {
                            Text("Choisis la journée à copier :", color = SurfColors.Muted, fontSize = 13.sp)
                            days.forEach { s ->
                                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(SurfColors.Card).clickable { day = s.day; loadDay(s.day) }.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Text(s.day.format(dayFmt).replaceFirstChar { it.uppercase() }, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                                    Text(go(s.bytes), fontSize = 13.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    }
                    else -> {
                        Text(d.format(dayFmt).replaceFirstChar { it.uppercase() } + " → carte, dossier « $d »", fontWeight = FontWeight.SemiBold)
                        Text(SafCard.label(context) + (free?.let { " · ${go(it)} libres" } ?: ""), color = SurfColors.Muted, fontSize = 13.sp)
                        if (list == null) Text("Recherche des fichiers du jour…")
                        else {
                            val byFolder = list.groupBy { it.folder }
                            Text(
                                byFolder.entries.joinToString(" · ") { (f, l) -> "${l.size} ${f.lowercase()}" } + " · " + go(list.sumOf { it.size.coerceAtLeast(0L) }),
                                fontSize = 13.sp,
                            )
                            if (running) {
                                val done = (doneBytes + currentBytes).coerceAtMost(totalBytes)
                                Text("$doneFiles / $totalFiles fichiers · ${go(totalBytes - done)} restants", fontWeight = FontWeight.SemiBold)
                                LinearProgressIndicator(progress = { if (totalBytes > 0) done.toFloat() / totalBytes else 0f }, modifier = Modifier.fillMaxWidth())
                                Text("En cours : $currentName (copie puis vérification)", color = SurfColors.Muted, fontSize = 12.sp)
                                Text("Garde l'écran ouvert et la carte branchée.", color = SurfColors.Muted, fontSize = 12.sp)
                            } else {
                                if (missing == 0) Text("✓ Tout est déjà sur la carte, vérifié.", color = SurfColors.Ok, fontWeight = FontWeight.SemiBold)
                                else Text("$missing fichier(s) à copier" + (if (onCard.isNotEmpty()) " · ${onCard.size} déjà sur la carte (pas recopiés)" else "") + ".", fontSize = 13.sp)
                                val need = list.filter { "${it.folder}/${it.name}" !in onCard }.sumOf { it.size.coerceAtLeast(0L) }
                                if (missing > 0 && free != null && need > free!!) Text("Pas assez de place sur la carte (${go(need)} nécessaires).", color = SurfColors.Alert, fontSize = 13.sp)
                            }
                            if (!running && freeable.isNotEmpty()) {
                                Text("Libérer le téléphone : ${freeable.size} vidéo(s) vérifiées sur la carte, ${go(freeBytes)}. Les rapports et journaux restent sur le téléphone.", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                            }
                            if (confirmFree) Text("Supprimer du téléphone ces ${freeable.size} vidéos ? Elles sont sur la carte, relues et identiques à l'original. C'est définitif sur le téléphone.", color = SurfColors.Alert, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
                if (failures.isNotEmpty()) {
                    Text("${failures.size} problème(s) :", color = SurfColors.Alert, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    failures.take(4).forEach { Text("• $it", color = SurfColors.Alert, fontSize = 12.sp) }
                    Text("Touche « Copier » pour réessayer : seul ce qui manque est recopié.", color = SurfColors.Muted, fontSize = 12.sp)
                }
                note?.let { Text(it, fontWeight = FontWeight.SemiBold, fontSize = 13.sp) }
            }
        },
        confirmButton = {
            when {
                ready == false -> TextButton(onClick = { pickCard.launch(null) }) { Text("Choisir la carte") }
                running -> TextButton(onClick = { stop = true }) { Text("Arrêter") }
                d != null && list != null && confirmFree && freeable.isNotEmpty() -> TextButton(onClick = {
                    confirmFree = false
                    scope.launch {
                        val r = withContext(Dispatchers.IO) { archiver.freeUp(freeable) }
                        note = "${r.deleted} vidéo(s) supprimée(s) du téléphone : ${go(r.freedBytes)} libérés." + (if (r.failed > 0) " ${r.failed} échec(s)." else "")
                        if (r.needConsent.isNotEmpty()) {
                            val pend = freeable.filter { it.uri in r.needConsent }
                            try {
                                val sender = android.provider.MediaStore.createDeleteRequest(context.contentResolver, r.needConsent).intentSender
                                consentPending = pend
                                deleteConsent.launch(IntentSenderRequest.Builder(sender).build())
                            } catch (_: Exception) { note = (note ?: "") + " ${r.needConsent.size} vidéo(s) demandent ton accord et n'ont pas pu être supprimées." }
                        }
                        loadDay(d)
                    }
                }) { Text("Oui, libérer ${go(freeBytes)}") }
                d != null && missing > 0 -> TextButton(onClick = { copy() }) { Text(if (failures.isNotEmpty()) "Réessayer" else "Copier $missing fichier(s)") }
                d != null && freeable.isNotEmpty() -> TextButton(onClick = { confirmFree = true }) { Text("Libérer ${go(freeBytes)} sur le téléphone") }
                else -> TextButton(onClick = onClose) { Text("Fermer") }
            }
        },
        dismissButton = {
            if (!running) TextButton(onClick = { if (confirmFree) confirmFree = false else onClose() }) { Text(if (confirmFree) "Non, garder" else "Fermer") }
        },
    )
}
