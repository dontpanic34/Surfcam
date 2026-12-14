package com.surfcam.app.presentation

import androidx.activity.compose.rememberLauncherForActivityResult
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.surfcam.app.data.library.LibraryVideo
import com.surfcam.app.data.library.VideoLibrary
import com.surfcam.app.data.storage.SafCard
import com.surfcam.app.data.storage.SdMover
import com.surfcam.app.data.storage.StorageTarget
import com.surfcam.app.domain.naming.VideoNaming
import com.surfcam.app.presentation.theme.SurfColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Une journée de vidéos sur le téléphone, et ce qui en est déjà sur la carte. */
private class CardDay(val day: java.time.LocalDate, val toCopy: List<LibraryVideo>, val onCard: Int) {
    val bytes: Long get() = toCopy.sumOf { it.sizeBytes.coerceAtLeast(0L) }
}

private val stampRe = Regex("""(20\d{2})-(\d{2})-(\d{2})""")

private fun dayOfVideo(v: LibraryVideo): java.time.LocalDate {
    stampRe.find(v.name)?.let { m ->
        try { return java.time.LocalDate.of(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt()) } catch (_: Exception) { }
    }
    return java.time.Instant.ofEpochMilli(v.modifiedMs).atZone(java.time.ZoneId.systemDefault()).toLocalDate()
}

private fun cardKey(name: String) = name.replace(Regex("""(\.mp4)+$"""), "")

/**
 * « Copier une journée sur la carte USB » : envoie toutes les vidéos d'un jour (vagues, plans larges, sessions, rejets) qui sont
 * encore sur le téléphone vers la carte choisie, par la même file d'envoi que pendant le tournage : copie, relecture complète
 * et comparaison d'empreinte, puis effacement du téléphone. Les vidéos se lisent ensuite dans SurfCam depuis la carte, comme
 * avant. Une vidéo déjà sur la carte (même nom) n'est pas renvoyée.
 */
@Composable
internal fun CardCopyDialog(initialDay: java.time.LocalDate? = null, onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val library = remember { VideoLibrary(context) }
    var ready by remember { mutableStateOf<Boolean?>(null) }
    var days by remember { mutableStateOf<List<CardDay>?>(null) }
    var confirm by remember { mutableStateOf<CardDay?>(null) }
    var free by remember { mutableStateOf<Long?>(null) }
    var pending by remember { mutableIntStateOf(SdMover.pendingCount(context)) }
    var startedWith by remember { mutableIntStateOf(0) }
    var note by remember { mutableStateOf<String?>(null) }

    fun reload() {
        scope.launch {
            val r = withContext(Dispatchers.IO) { SafCard.isReady(context) }
            ready = r
            free = withContext(Dispatchers.IO) { SafCard.freeBytes(context) }
            days = withContext(Dispatchers.IO) {
                val all = try { library.list() + library.listRejected() } catch (_: Exception) { emptyList() }
                val onCard = all.filter { it.volume == SafCard.VOLUME }.map { cardKey(it.name) }.toSet()
                all.filter { it.volume == StorageTarget.PHONE && !it.pending }.groupBy { dayOfVideo(it) }.map { (d, l) ->
                    CardDay(d, l.filter { cardKey(it.name) !in onCard }.sortedBy { it.name }, all.count { it.volume == SafCard.VOLUME && dayOfVideo(it) == d })
                }.filter { it.toCopy.isNotEmpty() }.sortedByDescending { it.day }
            }
        }
    }
    LaunchedEffect(Unit) { reload() }
    // Ouvert depuis une session : son jour est présélectionné ; s'il n'a plus rien à copier, on le dit au lieu de tout refaire.
    var preselected by remember { mutableStateOf(false) }
    LaunchedEffect(days, ready) {
        val list = days ?: return@LaunchedEffect
        if (initialDay == null || preselected || ready != true) return@LaunchedEffect
        preselected = true
        val d = list.firstOrNull { it.day == initialDay }
        if (d != null) confirm = d
        else note = "Cette journée est déjà entièrement sur la carte : rien à recopier."
    }
    // Suivi de la file d'envoi (les copies continuent même si on ferme cette fenêtre).
    LaunchedEffect(Unit) {
        while (true) {
            val p = SdMover.pendingCount(context)
            if (p < pending && p == 0 && startedWith > 0) { note = "Copie terminée : les vidéos sont sur la carte et se lisent dans SurfCam."; reload() }
            pending = p
            delay(2_000)
        }
    }
    val pickCard = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree != null) {
            note = try { SafCard.remember(context, tree); "Carte choisie." } catch (e: Exception) { "Accès à la carte refusé : ${e.message}" }
            reload()
        }
    }

    fun start(d: CardDay) {
        for (v in d.toCopy) {
            val path = if (VideoNaming.isReject(v.name)) "Movies/SurfCam/Rejets" else "Movies/SurfCam"
            SdMover.enqueue(context, v.uri, v.name, SafCard.VOLUME, path)
        }
        startedWith = SdMover.pendingCount(context)
        pending = startedWith
        note = "${d.toCopy.size} vidéo(s) en cours de copie sur la carte. Tu peux fermer : la copie continue tant que l'appli est ouverte."
    }

    val fmt = remember { java.time.format.DateTimeFormatter.ofPattern("EEEE d MMMM", java.util.Locale.FRENCH) }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Copier sur la carte USB") },
        text = {
            Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when (ready) {
                    null -> Text("Recherche de la carte…")
                    false -> {
                        Text(if (SafCard.treeUri(context) == null) "Aucune carte choisie pour l'instant." else "La carte n'est pas branchée ou pas lisible. Branche le hub avec la carte, puis réessaie.")
                        Text("Choisir la carte : touche la carte dans le sélecteur, puis « Utiliser ce dossier ».", color = SurfColors.Muted, fontSize = 13.sp)
                    }
                    true -> {
                        Text(SafCard.label(context) + (free?.let { " · ${"%.1f".format(it / 1e9).replace('.', ',')} Go libres" } ?: ""), fontWeight = FontWeight.SemiBold)
                        if (pending > 0) {
                            Text("Copie en cours : $pending vidéo(s) restante(s)", fontWeight = FontWeight.SemiBold)
                            if (startedWith > 0) LinearProgressIndicator(progress = { ((startedWith - pending).toFloat() / startedWith).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                        }
                        val list = days
                        if (list == null) Text("Recherche des vidéos du téléphone…")
                        else if (list.isEmpty()) Text("Tout est déjà sur la carte : plus aucune vidéo à copier depuis le téléphone.")
                        else {
                            Text("Touche un jour pour copier ses vidéos encore sur le téléphone :", color = SurfColors.Muted, fontSize = 13.sp)
                            list.forEach { d ->
                                Row(
                                    Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(if (confirm == d) SurfColors.Aqua.copy(alpha = 0.18f) else SurfColors.Card)
                                        .clickable(enabled = pending == 0) { confirm = d }.padding(10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(d.day.format(fmt).replaceFirstChar { it.uppercase() }, fontWeight = FontWeight.SemiBold)
                                        val kinds = d.toCopy.groupBy {
                                            when {
                                                VideoNaming.isReject(it.name) -> "rejets"
                                                VideoNaming.isWidePart(it.name) -> "plans larges"
                                                it.isSession || VideoNaming.parse(it.name)?.isFilm == true -> "sessions"
                                                else -> "vagues"
                                            }
                                        }.entries.joinToString(" · ") { "${it.value.size} ${it.key}" }
                                        Text(kinds + (if (d.onCard > 0) " · ${d.onCard} déjà sur la carte" else ""), color = SurfColors.Muted, fontSize = 12.sp)
                                    }
                                    Text("%.1f Go".format(d.bytes / 1e9).replace('.', ','), fontSize = 13.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                        confirm?.let { d ->
                            val tooBig = free != null && d.bytes > free!!
                            Text(
                                if (tooBig) "Pas assez de place sur la carte pour ce jour (${"%.1f".format(d.bytes / 1e9)} Go)."
                                else "Chaque vidéo est copiée, relue en entier et comparée avec l'original ; seulement si elle est identique, elle est effacée du téléphone pour libérer la place. Elle se lit ensuite dans SurfCam depuis la carte, comme avant. La carte doit rester branchée pour les regarder.",
                                fontSize = 13.sp,
                            )
                        }
                    }
                }
                note?.let { Text(it, fontWeight = FontWeight.SemiBold, fontSize = 13.sp) }
            }
        },
        confirmButton = {
            val d = confirm
            when {
                ready == false -> TextButton(onClick = { pickCard.launch(null) }) { Text("Choisir la carte") }
                d != null && pending == 0 && !(free != null && d.bytes > free!!) -> TextButton(onClick = { start(d); confirm = null }) { Text("Copier ${d.toCopy.size} vidéo(s)") }
                else -> TextButton(onClick = onClose) { Text("Fermer") }
            }
        },
        dismissButton = {
            if (ready == false || confirm != null) TextButton(onClick = { if (confirm != null) confirm = null else onClose() }) { Text(if (confirm != null) "Annuler" else "Fermer") }
        },
    )
}
