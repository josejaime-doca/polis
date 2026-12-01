package net.polis.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import net.polis.core.Chunks
import net.polis.core.LocalFile
import net.polis.core.Perm
import net.polis.core.PostView

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DebateScreen(ui: Ui, orgId: String, debateId: String) {
    val org = ui.st.orgs[orgId]
    val d = org?.debates?.firstOrNull { it.id == debateId }
    var text by remember { mutableStateOf("") }
    val attachments = remember { mutableStateListOf<LocalFile>() }
    val listState = rememberLazyListState()
    LaunchedEffect(d?.posts?.size) { if ((d?.posts?.size ?: 0) > 0) listState.animateScrollToItem(d!!.posts.size) }
    OrgTheme(org) {
        Scaffold(
            containerColor = Color.White,
            topBar = {
                TopAppBar(
                    title = { Text(d?.title ?: "…", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    navigationIcon = { IconButton(onClick = { ui.nav.back() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Atrás") } },
                    actions = {
                        if (d != null && org != null && !d.closed && (d.author == ui.me || org.can(ui.me, Perm.MODERATE))) {
                            TextButton(onClick = { ui.act { ui.node.closeDebate(orgId, debateId) } }) { Text("Cerrar mesa") }
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.White),
                )
            },
            snackbarHost = { SnackbarHost(ui.snackbar) },
        ) { pad ->
            if (org == null || d == null) {
                Box(Modifier.padding(pad).fillMaxSize(), contentAlignment = Alignment.Center) { Text("Mesa no disponible") }
                return@Scaffold
            }
            Column(Modifier.padding(pad).fillMaxSize().imePadding()) {
                LazyColumn(Modifier.weight(1f), state = listState, contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    item {
                        Column {
                            if (d.description.isNotBlank()) Text(d.description, style = MaterialTheme.typography.bodyMedium)
                            Text("Abierta por @${d.authorHandle} · ${ui.platform.formatTime(d.time)}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                        }
                    }
                    items(d.posts, key = { it.id }) { p -> PostBubble(ui, p, p.author == ui.me) }
                }
                if (d.closed) {
                    Text("Mesa cerrada", Modifier.fillMaxWidth().padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else if (org.can(ui.me, Perm.POST)) {
                    if (attachments.isNotEmpty()) {
                        Row(Modifier.padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            attachments.forEach { f ->
                                AssistChip(onClick = { attachments.remove(f) }, label = { Text(f.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                    trailingIcon = { Icon(Icons.Filled.Close, "Quitar", Modifier.size(16.dp)) })
                            }
                        }
                    }
                    Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = {
                            ui.act {
                                val f = ui.platform.pickFile(listOf("image/*", "video/*", "application/pdf", "application/*", "text/*"))
                                if (f != null) {
                                    val kind = Chunks.kindOf(f.mime)
                                    require(f.bytes.size <= kind.maxBytes) { "Máximo ${kind.maxBytes / (1024 * 1024)} MB para un ${kind.label}" }
                                    attachments += f
                                }
                            }
                        }) { Icon(Icons.Filled.AttachFile, "Adjuntar") }
                        OutlinedTextField(text, { text = it.take(10_000) }, Modifier.weight(1f), placeholder = { Text("Tu intervención") }, maxLines = 5)
                        IconButton(onClick = {
                            val files = attachments.toList()
                            val t = text
                            ui.act { ui.node.post(orgId, debateId, t, files); text = ""; attachments.clear() }
                        }, enabled = !ui.busy && (text.isNotBlank() || attachments.isNotEmpty())) {
                            Icon(Icons.AutoMirrored.Filled.Send, "Enviar")
                        }
                    }
                } else {
                    Text("Tu cargo no permite intervenir en los debates", Modifier.fillMaxWidth().padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun PostBubble(ui: Ui, p: PostView, mine: Boolean) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = if (mine) Arrangement.End else Arrangement.Start) {
        Card(
            colors = CardDefaults.cardColors(
                containerColor = if (mine) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
            ),
            modifier = Modifier.fillMaxWidth(0.88f),
        ) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("@${p.authorHandle}", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                if (p.text.isNotBlank()) SelectionContainer { Text(p.text) }
                p.files.forEach { FileItem(ui, it) }
                Text(ui.platform.formatTime(p.time), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
