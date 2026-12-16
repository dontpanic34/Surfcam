package com.surfcam.app.presentation

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.surfcam.app.domain.library.CleanCategory
import com.surfcam.app.domain.library.CleanItem
import com.surfcam.app.domain.library.CleanupPlan
import com.surfcam.app.presentation.theme.SurfCamTheme
import com.surfcam.app.presentation.theme.SurfColors
import java.time.Instant
import java.time.ZoneId
import java.time.format.TextStyle
import java.util.Locale

/** Ce que chaque catégorie veut dire, en une ligne, et si elle est cochée d'office (seulement les vrais doublons). */
private fun titleOf(c: CleanCategory) = when (c) {
    CleanCategory.DUPLICATE_FILMS -> "Films en double"
    CleanCategory.ALREADY_ON_CARD -> "Déjà copiés sur la carte SD"
    CleanCategory.MERGED_PARTS -> "Morceaux déjà recollés"
    CleanCategory.REJECTS -> "Fausses alertes"
    CleanCategory.WITNESS -> "Témoin large (toutes sessions)"
    CleanCategory.CREATED_FILMS -> "Tous les films créés"
}

private fun explainOf(c: CleanCategory) = when (c) {
    CleanCategory.DUPLICATE_FILMS -> "Le même film créé plusieurs fois. On garde le plus récent."
    CleanCategory.ALREADY_ON_CARD -> "Une copie identique est sur la carte : seul le téléphone est libéré."
    CleanCategory.MERGED_PARTS -> "Le film de la session contient déjà ces morceaux de 2 minutes."
    CleanCategory.REJECTS -> "Clips que l'appli a jugés « pas une vague ». Jette un œil avant si tu as un doute."
    CleanCategory.WITNESS -> "Le plan large filmé en même temps. Ne sert qu'à vérifier une vague ratée."
    CleanCategory.CREATED_FILMS -> "Ils se recréent en une minute à partir des vagues."
}

private fun checkedByDefault(c: CleanCategory) =
    c == CleanCategory.DUPLICATE_FILMS || c == CleanCategory.ALREADY_ON_CARD || c == CleanCategory.MERGED_PARTS

private fun gb(bytes: Long): String =
    if (bytes >= 1_000_000_000L) "%.1f Go".format(Locale.FRANCE, bytes / 1e9) else "${bytes / 1_000_000} Mo"

private fun sessionLabel(startMs: Long, endMs: Long): String {
    val a = Instant.ofEpochMilli(startMs).atZone(ZoneId.systemDefault())
    val b = Instant.ofEpochMilli(endMs).atZone(ZoneId.systemDefault())
    val month = a.month.getDisplayName(TextStyle.SHORT, Locale.FRANCE)
    return "${a.dayOfMonth} $month · ${a.hour} h ${"%02d".format(a.minute)} → ${b.hour} h ${"%02d".format(b.minute)}"
}

/**
 * « Faire de la place » : tout ce qui peut partir, rangé du plus sûr au plus engageant, avec la place gagnée. Seuls les
 * vrais doublons sont cochés d'office ; rien n'est supprimé sans la confirmation finale. Les vagues n'y figurent jamais.
 */
@Composable
fun CleanupScreen(
    plan: CleanupPlan,
    phoneFreeBytes: Long,
    videosBytes: Long,
    onDelete: (List<CleanItem>) -> Unit,
    onBack: () -> Unit,
) {
    BackHandler(onBack = onBack)
    val groups = remember(plan) { mutableStateListOf<CleanCategory>().apply { addAll(plan.groups.map { it.category }.filter(::checkedByDefault)) } }
    val sessions = remember(plan) { mutableStateListOf<Long>() }
    var confirm by remember { mutableStateOf(false) }
    val selected = (plan.groups.filter { it.category in groups }.flatMap { it.items } +
        plan.sessions.filter { it.startMs in sessions }.flatMap { it.items }).distinctBy { it.key }
    val selectedBytes = selected.sumOf { it.sizeBytes }

    @Composable
    fun Choice(checked: Boolean, title: String, detail: String, size: String, onToggle: () -> Unit) {
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.surfaceVariant).clickable(onClick = onToggle).padding(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(checked = checked, onCheckedChange = { onToggle() }, colors = CheckboxDefaults.colors(checkedColor = SurfColors.Aqua))
            Column(Modifier.weight(1f)) {
                Text(title, color = SurfColors.Foam, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                if (detail.isNotEmpty()) Text(detail, color = SurfColors.Muted, fontSize = 12.sp)
            }
            Text(size, color = SurfColors.Foam, fontSize = 14.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(start = 8.dp))
        }
    }

    SurfCamTheme {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(horizontal = 14.dp, vertical = 10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Box(
                        Modifier.size(40.dp).clip(CircleShape).border(1.dp, Color(0xFF2D4252), CircleShape).clickable(onClick = onBack),
                        contentAlignment = Alignment.Center,
                    ) { Text("←", color = SurfColors.Foam, fontSize = 20.sp) }
                    Column {
                        Text("Faire de la place", color = SurfColors.Foam, fontSize = 24.sp, fontWeight = FontWeight.ExtraBold)
                        Text(
                            (if (phoneFreeBytes > 0) "${gb(phoneFreeBytes)} libres sur le téléphone · " else "") + "vidéos SurfCam : ${gb(videosBytes)}",
                            color = SurfColors.Muted, fontSize = 12.sp,
                        )
                    }
                }
                LazyColumn(
                    Modifier.weight(1f).padding(top = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(bottom = 16.dp),
                ) {
                    item { Text("Tes vagues ne sont jamais supprimées ici.", color = SurfColors.Info, fontSize = 13.sp) }
                    if (plan.groups.isEmpty() && plan.sessions.isEmpty()) {
                        item { Text("Rien à supprimer : aucun doublon, aucune session filmée.", color = SurfColors.Muted) }
                    }
                    items(plan.groups, key = { it.category.name }) { g ->
                        Choice(
                            checked = g.category in groups,
                            title = "${titleOf(g.category)} · ${g.items.size}",
                            detail = explainOf(g.category),
                            size = gb(g.bytes),
                        ) { if (g.category in groups) groups.remove(g.category) else groups.add(g.category) }
                    }
                    if (plan.sessions.isNotEmpty()) {
                        item {
                            Column(Modifier.padding(top = 8.dp)) {
                                Text("SESSIONS FILMÉES EN ENTIER", color = SurfColors.Muted, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                Text(
                                    "Le film complet de la session et son témoin large. Les vagues restent, mais tu ne pourras plus y chercher une vague ratée.",
                                    color = SurfColors.Muted, fontSize = 12.sp,
                                )
                            }
                        }
                        itemsIndexed(plan.sessions, key = { i, s -> "s-${s.startMs}-$i" }) { _, s ->
                            Choice(
                                checked = s.startMs in sessions,
                                title = sessionLabel(s.startMs, s.endMs),
                                detail = "${s.items.size} fichier${if (s.items.size > 1) "s" else ""}",
                                size = gb(s.bytes),
                            ) { if (s.startMs in sessions) sessions.remove(s.startMs) else sessions.add(s.startMs) }
                        }
                    }
                }
                Button(
                    onClick = { confirm = true },
                    enabled = selected.isNotEmpty(),
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = SurfColors.Alert, contentColor = Color.White),
                ) { Text(if (selected.isEmpty()) "Coche ce que tu veux supprimer" else "Supprimer · ${gb(selectedBytes)}", fontSize = 15.sp) }
            }
        }
        if (confirm) {
            AlertDialog(
                onDismissRequest = { confirm = false },
                title = { Text("Supprimer ${selected.size} fichier${if (selected.size > 1) "s" else ""} ?") },
                text = { Text("${gb(selectedBytes)} libérés. C'est définitif. Tes vagues ne sont pas touchées.") },
                confirmButton = {
                    TextButton(onClick = { confirm = false; onDelete(selected) }) { Text("Supprimer", color = SurfColors.Alert) }
                },
                dismissButton = { TextButton(onClick = { confirm = false }) { Text("Annuler") } },
            )
        }
    }
}

