package net.polis.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import net.polis.core.OrgView
import net.polis.core.Perm
import net.polis.core.PollView
import net.polis.core.nowMillis

@Composable
fun PollsTab(ui: Ui, org: OrgView) {
    var create by remember { mutableStateOf(false) }
    val now = nowMillis()
    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (org.can(ui.me, Perm.CREATE_VOTE)) item { Button(onClick = { create = true }, enabled = !ui.busy) { Text("Convocar votación") } }
        if (org.polls.isEmpty()) item { Hint("No hay votaciones todavía.") }
        items(org.polls.sortedWith(compareByDescending<PollView> { it.isOpen(now) }.thenByDescending { it.time }), key = { it.id }) { p ->
            PollCard(ui, org, p) { ui.nav.go(Screen.Poll(org.orgId, p.id)) }
        }
    }
    if (create) CreatePollDialog(ui, org) { create = false }
}

@Composable
private fun PollCard(ui: Ui, org: OrgView, p: PollView, onClick: () -> Unit) {
    val open = p.isOpen(nowMillis())
    val voted = remember(p.turnout, p.id) { ui.node.hasVoted(org.orgId, p) }
    OutlinedCard(Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(if (p.secret) Icons.Filled.Lock else Icons.Filled.Person, null, Modifier.padding(end = 6.dp), tint = MaterialTheme.colorScheme.primary)
                Text(p.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            Text(
                listOf(
                    if (p.secret) "Voto secreto" else "Voto nominal",
                    if (open) "cierra ${ui.platform.formatTime(p.closesAt)}" else "cerrada",
                    "${p.turnout} votos",
                ).joinToString(" · "),
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (open && !voted && ui.node.canVoteIn(org.orgId, p)) Text("Pendiente de tu voto", color = MaterialTheme.colorScheme.tertiary, style = MaterialTheme.typography.labelMedium)
            if (voted) Text("Ya has votado ✓", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
        }
    }
}

private val DURATIONS = listOf("1 hora" to 3_600_000L, "1 día" to 86_400_000L, "3 días" to 3 * 86_400_000L, "1 semana" to 7 * 86_400_000L, "2 semanas" to 14 * 86_400_000L)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CreatePollDialog(ui: Ui, org: OrgView, onDismiss: () -> Unit) {
    var title by remember { mutableStateOf("") }
    var description by remember { mutableStateOf("") }
    val options = remember { mutableStateListOf("", "") }
    var secret by remember { mutableStateOf(true) }
    var maxChoices by remember { mutableStateOf(1) }
    var duration by remember { mutableStateOf(DURATIONS[1].second) }
    var minRank by remember { mutableStateOf(0) }
    val census = org.voteCensus(minRank)
    val withKeys = census.count { it in org.voteKeys }
    val withRight = census.size
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Nueva votación") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(title, { title = it.take(200) }, label = { Text("Pregunta") })
                OutlinedTextField(description, { description = it.take(4000) }, label = { Text("Explicación (opcional)") }, minLines = 2)
                Text("Opciones", style = MaterialTheme.typography.labelLarge)
                options.forEachIndexed { i, o ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(o, { options[i] = it.take(200) }, label = { Text("Opción ${i + 1}") }, singleLine = true, modifier = Modifier.weight(1f))
                        if (options.size > 2) TextButton(onClick = { options.removeAt(i) }) { Text("✕") }
                    }
                }
                if (options.size < 20) TextButton(onClick = { options += "" }) { Text("Añadir opción") }
                TextButton(onClick = { options.clear(); options.addAll(listOf("A favor", "En contra", "Abstención")) }) { Text("Usar A favor / En contra / Abstención") }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(if (secret) "Voto secreto" else "Voto nominal", style = MaterialTheme.typography.titleSmall)
                        Hint(if (secret) "Nadie, ni la administración, sabrá qué ha votado cada persona. El recuento es verificable."
                        else "Se verá qué ha votado cada miembro. Se puede cambiar el voto hasta el cierre.")
                    }
                    Switch(secret, { secret = it })
                }
                Text("Máximo de opciones por voto: $maxChoices", style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    (1..maxOf(2, options.size)).forEach { n -> FilterChip(maxChoices == n, { maxChoices = n }, label = { Text("$n") }) }
                }
                Text("Duración", style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    DURATIONS.forEach { (label, ms) -> FilterChip(duration == ms, { duration = ms }, label = { Text(label) }) }
                }
                Text("Quién vota", style = MaterialTheme.typography.labelLarge)
                ChoiceRow("Todos los cargos con derecho a voto", minRank == 0) { minRank = 0 }
                org.roles.values.filter { Perm.VOTE in it.perms }.sortedByDescending { it.rank }.drop(0).forEach { r ->
                    ChoiceRow("Desde ${r.name} hacia arriba", minRank == r.rank && minRank != 0) { minRank = r.rank }
                }
                Hint(if (secret) "Censo: $withKeys de $withRight personas con derecho tienen ya su clave de voto." else "Censo: $withRight personas.")
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val opts = options.toList()
                ui.act {
                    ui.node.createPoll(org.orgId, title, description, opts, maxChoices.coerceAtMost(opts.count { it.isNotBlank() }), secret, nowMillis() + duration, minRank)
                    onDismiss()
                }
            }, enabled = title.isNotBlank() && options.count { it.isNotBlank() } >= 2 && !ui.busy) { Text("Convocar") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancelar") } },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PollScreen(ui: Ui, orgId: String, pollId: String) {
    val org = ui.st.orgs[orgId]
    val p = org?.polls?.firstOrNull { it.id == pollId }
    OrgTheme(org) {
        PolisScaffold(
            ui,
            topBar = {
                BackTopBar(
                    onBack = { ui.nav.back() },
                    title = { Text("Votación", maxLines = 1) },
                    actions = {
                        if (org != null && p != null && p.isOpen(nowMillis()) && (p.creator == ui.me || org.isAdmin(ui.me))) {
                            TextButton(onClick = { ui.act { ui.node.closePoll(orgId, pollId) } }) { Text("Cerrar ya") }
                        }
                    },
                )
            },
        ) { pad ->
            if (org == null || p == null) {
                Box(Modifier.padding(pad).fillMaxSize(), contentAlignment = Alignment.Center) { Text("Votación no disponible") }
                return@PolisScaffold
            }
            PollBody(ui, org, p, Modifier.padding(pad))
        }
    }
}

@Composable
private fun PollBody(ui: Ui, org: OrgView, p: PollView, modifier: Modifier) {
    val open = p.isOpen(nowMillis())
    val voted = remember(p.turnout, p.votes) { ui.node.hasVoted(org.orgId, p) }
    val canVote = remember(p.id, org.voteKeys) { ui.node.canVoteIn(org.orgId, p) }
    val myNominal = p.votes[ui.me]
    val selected = remember(p.id, myNominal) { mutableStateListOf<Int>().apply { myNominal?.let { addAll(it) } } }
    Column(modifier.padding(16.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(p.title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
        if (p.description.isNotBlank()) Text(p.description)
        Text(
            buildString {
                append(if (p.secret) "Voto secreto" else "Voto nominal")
                append(" · convoca @${p.creatorHandle}")
                append(if (open) " · cierra ${ui.platform.formatTime(p.closesAt)}" else " · cerrada")
                if (p.maxChoices > 1) append(" · hasta ${p.maxChoices} opciones")
                if (p.minRank > 0) org.roles.values.firstOrNull { it.rank == p.minRank }?.let { append(" · desde ${it.name}") }
            },
            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (p.secret) {
            Hint("Tu papeleta se publica con una firma de anillo: demuestra que estás en el censo (${p.eligible.size} personas) sin revelar quién eres, e impide votar dos veces.")
            val withRight = org.voteCensus(p.minRank).size
            if (p.eligible.size < withRight) {
                Text("El censo de esta votación tiene ${p.eligible.size} de $withRight personas con derecho a voto (el resto aún no tenía clave de voto al convocarla).",
                    color = MaterialTheme.colorScheme.tertiary, style = MaterialTheme.typography.bodySmall)
            }
        }
        HorizontalDivider()

        val showVoting = open && canVote && (!voted || !p.secret)
        if (showVoting) {
            Text(if (voted) "Puedes cambiar tu voto hasta el cierre" else "Tu voto", style = MaterialTheme.typography.titleSmall)
            p.options.forEachIndexed { i, o ->
                val checked = i in selected
                Row(
                    Modifier.fillMaxWidth().toggleable(checked, onValueChange = {
                        if (p.maxChoices == 1) { selected.clear(); selected += i }
                        else if (checked) selected.remove(i) else if (selected.size < p.maxChoices) selected += i
                    }).padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (p.maxChoices == 1) RadioButton(checked, null) else Checkbox(checked, null)
                    Spacer(Modifier.width(8.dp))
                    Text(o)
                }
            }
            Button(
                onClick = { val c = selected.toList(); ui.act { ui.node.vote(org.orgId, p.id, c); ui.snackbar.showSnackbar(if (p.secret) "Papeleta depositada" else "Voto registrado") } },
                enabled = selected.isNotEmpty() && !ui.busy, modifier = Modifier.fillMaxWidth(),
            ) { Text(if (p.secret) "Depositar papeleta secreta" else "Votar") }
            HorizontalDivider()
        } else if (open && voted) {
            Text("Ya has votado ✓", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)
        } else if (open && !canVote) {
            Hint(if (p.secret) "No estás en el censo de esta votación." else "Tu cargo no tiene derecho a voto en esta votación.")
        }

        Text(
            when {
                p.finalized -> "Resultado (recuento fijado al cierre)"
                open -> "Recuento provisional"
                else -> "Plazo terminado: pendiente de que se fije el recuento"
            },
            style = MaterialTheme.typography.titleSmall,
        )
        // Verificación individual: cada votante comprueba que su papeleta está en el recuento final.
        when (ui.node.myVoteCounted(org.orgId, p)) {
            true -> Text("Tu papeleta está incluida en el recuento ✓", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall)
            false -> Text("¡Atención! Votaste pero tu papeleta NO se ha incluido en el recuento final. Avisa a la organización.",
                color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodySmall)
            null -> Unit
        }
        val total = p.tallies.sum().coerceAtLeast(1)
        val max = p.tallies.maxOrNull() ?: 0
        p.options.forEachIndexed { i, o ->
            val n = p.tallies.getOrElse(i) { 0 }
            Column {
                Row {
                    Text(o, Modifier.weight(1f), fontWeight = if (!open && n == max && n > 0) FontWeight.Bold else FontWeight.Normal)
                    Text("$n (${n * 100 / total} %)")
                }
                LinearProgressIndicator(progress = { n.toFloat() / total }, modifier = Modifier.fillMaxWidth().height(8.dp))
            }
        }
        val census = if (p.secret) p.eligible.size else org.voteCensus(p.minRank).size
        Text("Participación: ${p.turnout} de $census", style = MaterialTheme.typography.labelMedium)
        if (!p.secret && p.votes.isNotEmpty()) {
            HorizontalDivider()
            Text("Votos nominales", style = MaterialTheme.typography.titleSmall)
            p.votes.entries.sortedBy { org.members[it.key]?.handle ?: it.key }.forEach { (who, cs) ->
                val handle = org.members[who]?.handle ?: ui.st.registry.handleOf(who)
                Text("@$handle: ${cs.joinToString(", ") { p.options.getOrElse(it) { "?" } }}", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}
