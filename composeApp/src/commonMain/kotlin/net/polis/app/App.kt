package net.polis.app

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import net.polis.core.Chunks
import net.polis.core.DebateView
import net.polis.core.FileRef
import net.polis.core.JoinView
import net.polis.core.LocalFile
import net.polis.core.MemberView
import net.polis.core.NodeState
import net.polis.core.OrgView
import net.polis.core.Perm
import net.polis.core.PolisNode
import net.polis.core.PostView
import net.polis.core.RolePresets
import net.polis.core.shortId

/** Funciones que dependen de la plataforma (Android hoy, iOS más adelante). */
interface PlatformActions {
    suspend fun pickFile(): LocalFile?
    fun openFile(name: String, mime: String, bytes: ByteArray)
    fun copyText(text: String)
    fun shareText(text: String)
    fun decodeImage(bytes: ByteArray): ImageBitmap?
    fun formatTime(millis: Long): String
}

sealed class Screen {
    data object Home : Screen()
    data object Network : Screen()
    data class Org(val orgId: String) : Screen()
    data class Debate(val orgId: String, val debateId: String) : Screen()
}

class Navigator {
    private val stack = mutableStateListOf<Screen>(Screen.Home)
    val current: Screen get() = stack.last()
    val canGoBack: Boolean get() = stack.size > 1
    fun go(s: Screen) { stack.add(s) }
    fun back() { if (stack.size > 1) stack.removeAt(stack.size - 1) }
    fun root(s: Screen) { stack.clear(); stack.add(s) }
}

private val PolisLight = lightColorScheme(
    primary = Color(0xFF6A1B9A), onPrimary = Color.White,
    secondary = Color(0xFF00897B), tertiary = Color(0xFFD84315),
)
private val PolisDark = darkColorScheme(
    primary = Color(0xFFCE93D8), secondary = Color(0xFF80CBC4), tertiary = Color(0xFFFFAB91),
)

@Composable
fun PolisApp(node: PolisNode, platform: PlatformActions, nav: Navigator, dark: Boolean) {
    MaterialTheme(colorScheme = if (dark) PolisDark else PolisLight) {
        val st by node.state.collectAsState()
        val snackbar = remember { SnackbarHostState() }
        val scope = rememberCoroutineScope()
        var busy by remember { mutableStateOf(false) }
        val run: (suspend () -> Unit) -> Unit = { block ->
            scope.launch {
                busy = true
                try { block() } catch (e: Throwable) { snackbar.showSnackbar(e.message ?: "Error") } finally { busy = false }
            }
        }
        val ui = Ui(node, platform, nav, run, st)
        Surface(Modifier.fillMaxSize()) {
            when {
                !st.ready -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                st.identity == null -> OnboardingScreen(ui, busy, snackbar)
                else -> when (val s = nav.current) {
                    Screen.Home, Screen.Network -> MainScreen(ui, s, busy, snackbar)
                    is Screen.Org -> OrgScreen(ui, s.orgId, busy, snackbar)
                    is Screen.Debate -> DebateScreen(ui, s.orgId, s.debateId, busy, snackbar)
                }
            }
        }
    }
}

class Ui(
    val node: PolisNode,
    val platform: PlatformActions,
    val nav: Navigator,
    val run: (suspend () -> Unit) -> Unit,
    val st: NodeState,
) {
    val me: String get() = st.me ?: ""
}

// ====================================================================== alta

@Composable
private fun OnboardingScreen(ui: Ui, busy: Boolean, snackbar: SnackbarHostState) {
    var handle by remember { mutableStateOf("") }
    Scaffold(snackbarHost = { SnackbarHost(snackbar) }) { pad ->
        Column(
            Modifier.padding(pad).padding(24.dp).fillMaxSize().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Spacer(Modifier.heightIn(min = 32.dp))
            Text("Polis", style = MaterialTheme.typography.displayMedium, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
            Text("Organización sin servidores. Tus datos viajan cifrados de móvil a móvil.", style = MaterialTheme.typography.bodyLarge)
            OutlinedTextField(
                value = handle, onValueChange = { handle = it.take(25) },
                label = { Text("Elige tu @usuario") }, prefix = { Text("@") }, singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                "Se generarán tus claves en este dispositivo. Nadie más las tendrá: si desinstalas la app sin copia de seguridad, perderás esta identidad.",
                style = MaterialTheme.typography.bodySmall,
            )
            Button(onClick = { ui.run { ui.node.createIdentity(handle) } }, enabled = !busy && handle.length >= 3, modifier = Modifier.fillMaxWidth()) {
                Text(if (busy) "Generando claves…" else "Crear identidad")
            }
        }
    }
}

// ====================================================================== inicio

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MainScreen(ui: Ui, screen: Screen, busy: Boolean, snackbar: SnackbarHostState) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Polis") },
                actions = { Text("@${ui.st.identity?.handle}", modifier = Modifier.padding(end = 16.dp), style = MaterialTheme.typography.labelLarge) },
            )
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(selected = screen == Screen.Home, onClick = { ui.nav.root(Screen.Home) },
                    icon = { Icon(Icons.Filled.Groups, null) }, label = { Text("Organizaciones") })
                NavigationBarItem(selected = screen == Screen.Network, onClick = { ui.nav.root(Screen.Network) },
                    icon = { Icon(Icons.Filled.Hub, null) }, label = { Text("Red (${ui.st.peers.size})") })
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { pad ->
        Box(Modifier.padding(pad)) {
            if (screen == Screen.Network) NetworkTab(ui, busy) else OrgListTab(ui, busy)
        }
    }
}

@Composable
private fun OrgListTab(ui: Ui, busy: Boolean) {
    var showCreate by remember { mutableStateOf(false) }
    var showJoin by remember { mutableStateOf(false) }
    val myOrgs = ui.st.orgs.values.filter { it.isMember(ui.me) }.sortedBy { it.name }
    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { showCreate = true }, enabled = !busy) { Text("Crear organización") }
                OutlinedButton(onClick = { showJoin = true }, enabled = !busy) { Text("Unirme") }
            }
        }
        if (myOrgs.isEmpty() && ui.st.pendingRequests.isEmpty()) {
            item { Text("Aún no perteneces a ninguna organización. Crea una o únete con un código de invitación.", style = MaterialTheme.typography.bodyMedium) }
        }
        items(myOrgs, key = { it.orgId }) { org ->
            Card(Modifier.fillMaxWidth().clickable { ui.nav.go(Screen.Org(org.orgId)) }) {
                Column(Modifier.padding(16.dp)) {
                    Text("#${org.name}", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    if (org.description.isNotBlank()) Text(org.description, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.heightIn(min = 6.dp))
                    val role = org.roleOf(ui.me)?.name ?: ""
                    Text(
                        listOfNotNull(role, if (org.isAdmin(ui.me)) "Administración" else null, "${org.members.size} miembros", "${org.debates.size} mesas")
                            .filter { it.isNotBlank() }.joinToString(" · "),
                        style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.secondary,
                    )
                    if (org.pendingJoins.isNotEmpty() && org.can(ui.me, Perm.MANAGE_MEMBERS)) {
                        Text("${org.pendingJoins.size} solicitudes pendientes", color = MaterialTheme.colorScheme.tertiary, style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
        if (ui.st.pendingRequests.isNotEmpty()) {
            item { Text("Solicitudes enviadas", style = MaterialTheme.typography.titleSmall) }
            items(ui.st.pendingRequests.entries.toList(), key = { it.key }) { (_, name) ->
                ListItem(headlineContent = { Text("#$name") }, supportingContent = { Text("Esperando a que la administración te admita") })
            }
        }
    }
    if (showCreate) CreateOrgDialog(ui) { showCreate = false }
    if (showJoin) JoinDialog(ui) { showJoin = false }
}

@Composable
private fun CreateOrgDialog(ui: Ui, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf("") }
    var description by remember { mutableStateOf("") }
    var political by remember { mutableStateOf(true) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Nueva organización") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it.take(33) }, label = { Text("#nombre") }, prefix = { Text("#") }, singleLine = true)
                OutlinedTextField(description, { description = it.take(2000) }, label = { Text("Descripción") }, minLines = 2)
                Text("Estructura de cargos", style = MaterialTheme.typography.labelLarge)
                PresetOption("Política (Presidencia, Secretaría General, Tesorería…)", political) { political = true }
                PresetOption("Genérica (Coordinación, Junta, Miembro…)", !political) { political = false }
                Text("Quedarás como administración. Podrás cambiar cargos más adelante.", style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton(onClick = {
                ui.run { ui.node.createOrg(name, description, if (political) RolePresets.political else RolePresets.generic) }
                onDismiss()
            }, enabled = name.length >= 3) { Text("Crear") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancelar") } },
    )
}

@Composable
private fun PresetOption(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().selectable(selected, onClick = onClick), verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected, onClick)
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun JoinDialog(ui: Ui, onDismiss: () -> Unit) {
    var code by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Unirme a una organización") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(code, { code = it.trim() }, label = { Text("Código de invitación") }, minLines = 2, maxLines = 4)
                OutlinedTextField(note, { note = it.take(500) }, label = { Text("Mensaje para la administración") }, minLines = 2)
                Text("Tu solicitud viaja cifrada: solo la organización puede leerla.", style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton(onClick = { ui.run { ui.node.acceptInvite(code, note) }; onDismiss() }, enabled = code.startsWith("polis1:")) { Text("Enviar solicitud") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancelar") } },
    )
}

// ====================================================================== red

@Composable
private fun NetworkTab(ui: Ui, busy: Boolean) {
    var address by remember { mutableStateOf("") }
    val st = ui.st
    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
                Column(Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.Lock, null)
                        Spacer(Modifier.width(8.dp))
                        Text("Red sin servidores", style = MaterialTheme.typography.titleMedium)
                    }
                    Text("Este móvil guarda y comparte trozos cifrados con los demás nodos. Ninguno puede leer lo que no le corresponde.", style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.heightIn(min = 8.dp))
                    Text("Identidad: ${shortId(ui.me)} · ${st.txCount} transacciones", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.labelMedium)
                }
            }
        }
        item { Text("Mis direcciones", style = MaterialTheme.typography.titleSmall) }
        if (st.localAddresses.isEmpty()) item { Text("Sin red", style = MaterialTheme.typography.bodySmall) }
        items(st.localAddresses) { a ->
            SelectionContainer { Text(a, fontFamily = FontFamily.Monospace, modifier = Modifier.clickable { ui.platform.copyText(a) }) }
        }
        item { Text("Conectados ahora (${st.peers.size})", style = MaterialTheme.typography.titleSmall) }
        if (st.peers.isEmpty()) item { Text("Buscando nodos en la red local…", style = MaterialTheme.typography.bodySmall) }
        items(st.peers, key = { it.peerId }) { p ->
            ListItem(headlineContent = { Text("@${p.handle}") }, supportingContent = { Text(p.address, fontFamily = FontFamily.Monospace) })
        }
        item {
            Text("Añadir nodo manualmente", style = MaterialTheme.typography.titleSmall)
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(address, { address = it.trim() }, label = { Text("ip:puerto") }, singleLine = true, modifier = Modifier.weight(1f))
                Spacer(Modifier.width(8.dp))
                Button(onClick = { ui.run { ui.node.addPeer(address) }; address = "" }, enabled = !busy && address.isNotBlank()) { Text("Conectar") }
            }
        }
        if (st.knownAddresses.isNotEmpty()) {
            item { Text("Nodos conocidos (${st.knownAddresses.size})", style = MaterialTheme.typography.titleSmall) }
            items(st.knownAddresses.take(30)) { Text(it, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall) }
        }
    }
}

// ====================================================================== organización

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun OrgScreen(ui: Ui, orgId: String, busy: Boolean, snackbar: SnackbarHostState) {
    val org = ui.st.orgs[orgId]
    var tab by remember { mutableStateOf(0) }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("#${org?.name ?: "…"}") },
                navigationIcon = { IconButton(onClick = { ui.nav.back() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Atrás") } },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { pad ->
        if (org == null || !org.isMember(ui.me)) {
            Box(Modifier.padding(pad).fillMaxSize(), contentAlignment = Alignment.Center) { Text("Ya no perteneces a esta organización") }
            return@Scaffold
        }
        val canManage = org.can(ui.me, Perm.MANAGE_MEMBERS)
        val tabs = buildList {
            add("Mesas")
            add("Miembros")
            if (canManage) add("Solicitudes (${org.pendingJoins.size})")
            add("Cargos")
            add("Invitar")
        }
        Column(Modifier.padding(pad)) {
            ScrollableTabRow(selectedTabIndex = tab.coerceAtMost(tabs.size - 1), edgePadding = 8.dp) {
                tabs.forEachIndexed { i, t -> Tab(selected = tab == i, onClick = { tab = i }, text = { Text(t) }) }
            }
            when (tabs.getOrNull(tab)?.substringBefore(" (")) {
                "Mesas" -> DebatesTab(ui, org, busy)
                "Miembros" -> MembersTab(ui, org)
                "Solicitudes" -> JoinsTab(ui, org)
                "Cargos" -> RolesTab(ui, org)
                "Invitar" -> InviteTab(ui, org)
            }
        }
    }
}

@Composable
private fun DebatesTab(ui: Ui, org: OrgView, busy: Boolean) {
    var show by remember { mutableStateOf(false) }
    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (org.description.isNotBlank()) item { Text(org.description, style = MaterialTheme.typography.bodyMedium) }
        if (org.can(ui.me, Perm.CREATE_DEBATE)) item { Button(onClick = { show = true }, enabled = !busy) { Text("Abrir mesa de debate") } }
        if (org.debates.isEmpty()) item { Text("No hay mesas de debate todavía.", style = MaterialTheme.typography.bodyMedium) }
        items(org.debates.sortedByDescending { it.posts.lastOrNull()?.time ?: it.time }, key = { it.id }) { d ->
            DebateCard(ui, d) { ui.nav.go(Screen.Debate(org.orgId, d.id)) }
        }
    }
    if (show) {
        var title by remember { mutableStateOf("") }
        var desc by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { show = false },
            title = { Text("Nueva mesa de debate") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(title, { title = it.take(200) }, label = { Text("Título") }, singleLine = true)
                    OutlinedTextField(desc, { desc = it.take(4000) }, label = { Text("Descripción") }, minLines = 3)
                }
            },
            confirmButton = { TextButton(onClick = { ui.run { ui.node.createDebate(org.orgId, title, desc) }; show = false }, enabled = title.isNotBlank()) { Text("Abrir") } },
            dismissButton = { TextButton(onClick = { show = false }) { Text("Cancelar") } },
        )
    }
}

@Composable
private fun DebateCard(ui: Ui, d: DebateView, onClick: () -> Unit) {
    Card(Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(d.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                if (d.closed) AssistChip(onClick = onClick, label = { Text("Cerrada") })
            }
            if (d.description.isNotBlank()) Text(d.description, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
            Text(
                "@${d.authorHandle} · ${d.posts.size} intervenciones · ${ui.platform.formatTime(d.posts.lastOrNull()?.time ?: d.time)}",
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary,
            )
        }
    }
}

@Composable
private fun MembersTab(ui: Ui, org: OrgView) {
    var selected by remember { mutableStateOf<MemberView?>(null) }
    LazyColumn(contentPadding = PaddingValues(vertical = 8.dp)) {
        val sorted = org.members.values.sortedWith(compareByDescending<MemberView> { org.rankOf(it.identity) }.thenBy { it.handle })
        items(sorted, key = { it.identity }) { m ->
            val roleName = org.roles[m.roleId]?.name ?: m.roleId
            ListItem(
                headlineContent = { Text("@${m.handle}" + if (m.identity == ui.me) " (tú)" else "") },
                supportingContent = { Text(roleName + if (m.admin) " · Administración" else "") },
                modifier = Modifier.clickable(enabled = m.identity != ui.me && org.can(ui.me, Perm.MANAGE_MEMBERS)) { selected = m },
            )
            HorizontalDivider()
        }
        item {
            TextButton(onClick = { ui.run { ui.node.leave(org.orgId) } }, modifier = Modifier.padding(16.dp), enabled = org.founder != ui.me) {
                Text("Abandonar la organización")
            }
        }
    }
    selected?.let { m -> MemberDialog(ui, org, m) { selected = null } }
}

@Composable
private fun MemberDialog(ui: Ui, org: OrgView, m: MemberView, onDismiss: () -> Unit) {
    val myRank = org.rankOf(ui.me)
    val assignable = org.roles.values.filter { org.isAdmin(ui.me) || it.rank < myRank }.sortedByDescending { it.rank }
    var roleId by remember { mutableStateOf(m.roleId) }
    var confirmRemove by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("@${m.handle}") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("Cargo", style = MaterialTheme.typography.labelLarge)
                assignable.forEach { r -> PresetOption(r.name, roleId == r.id) { roleId = r.id } }
                if (org.isAdmin(ui.me) && m.identity != org.founder) {
                    TextButton(onClick = { ui.run { ui.node.setAdmin(org.orgId, m.identity, !m.admin) }; onDismiss() }) {
                        Text(if (m.admin) "Quitar administración" else "Hacer administración")
                    }
                }
                if (m.identity != org.founder) {
                    TextButton(onClick = { confirmRemove = true }) { Text("Expulsar", color = MaterialTheme.colorScheme.error) }
                }
                if (confirmRemove) {
                    Text("Se rotará la clave de la organización: @${m.handle} no podrá leer nada de lo que se publique a partir de ahora.", style = MaterialTheme.typography.bodySmall)
                    Button(onClick = { ui.run { ui.node.removeMember(org.orgId, m.identity) }; onDismiss() }) { Text("Confirmar expulsión") }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { ui.run { ui.node.setRole(org.orgId, m.identity, roleId) }; onDismiss() }, enabled = roleId != m.roleId) { Text("Guardar cargo") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cerrar") } },
    )
}

@Composable
private fun JoinsTab(ui: Ui, org: OrgView) {
    var selected by remember { mutableStateOf<JoinView?>(null) }
    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (org.pendingJoins.isEmpty()) item { Text("No hay solicitudes pendientes.") }
        items(org.pendingJoins, key = { it.identity }) { j ->
            Card(Modifier.fillMaxWidth().clickable { selected = j }) {
                Column(Modifier.padding(16.dp)) {
                    Text("@${j.handle}", style = MaterialTheme.typography.titleMedium)
                    if (j.note.isNotBlank()) Text("“${j.note}”", style = MaterialTheme.typography.bodyMedium)
                    Text("Huella: ${shortId(j.identity)} · ${ui.platform.formatTime(j.time)}", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
    selected?.let { j ->
        val myRank = org.rankOf(ui.me)
        val assignable = org.roles.values.filter { org.isAdmin(ui.me) || it.rank < myRank }.sortedBy { it.rank }
        var roleId by remember(j) { mutableStateOf(assignable.firstOrNull()?.id ?: "") }
        AlertDialog(
            onDismissRequest = { selected = null },
            title = { Text("Admitir a @${j.handle}") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("Comprueba la huella ${shortId(j.identity)} con la persona antes de admitirla.", style = MaterialTheme.typography.bodySmall)
                    assignable.forEach { r -> PresetOption(r.name, roleId == r.id) { roleId = r.id } }
                }
            },
            confirmButton = { TextButton(onClick = { ui.run { ui.node.approveJoin(org.orgId, j, roleId) }; selected = null }, enabled = roleId.isNotBlank()) { Text("Admitir") } },
            dismissButton = { TextButton(onClick = { selected = null }) { Text("Cancelar") } },
        )
    }
}

@Composable
private fun RolesTab(ui: Ui, org: OrgView) {
    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items(org.roles.values.sortedByDescending { it.rank }, key = { it.id }) { r ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text("${r.name}  ·  rango ${r.rank}", style = MaterialTheme.typography.titleSmall)
                    Text(r.perms.sortedBy { it.ordinal }.joinToString(", ") { it.label }, style = MaterialTheme.typography.bodySmall)
                    val n = org.members.values.count { it.roleId == r.id }
                    Text("$n miembros", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary)
                }
            }
        }
        item { Text("Votaciones, contabilidad y tickets llegarán en la próxima fase; los permisos ya están definidos.", style = MaterialTheme.typography.bodySmall) }
    }
}

@Composable
private fun InviteTab(ui: Ui, org: OrgView) {
    val code = remember(org.orgId, ui.st.localAddresses) { runCatching { ui.node.inviteCode(org.orgId) }.getOrDefault("") }
    Column(Modifier.padding(16.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Comparte este código con quien quieras invitar. Al usarlo, su móvil se conectará a la red y te enviará una solicitud cifrada que podrás aceptar o rechazar.")
        Card { SelectionContainer { Text(code, Modifier.padding(12.dp), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall) } }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { ui.platform.copyText(code) }) { Text("Copiar") }
            OutlinedButton(onClick = { ui.platform.shareText(code) }) { Text("Compartir") }
        }
        Text("El código no contiene ninguna clave secreta: solo cómo encontrar la organización.", style = MaterialTheme.typography.bodySmall)
    }
}

// ====================================================================== mesa de debate

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DebateScreen(ui: Ui, orgId: String, debateId: String, busy: Boolean, snackbar: SnackbarHostState) {
    val org = ui.st.orgs[orgId]
    val d = org?.debates?.firstOrNull { it.id == debateId }
    var text by remember { mutableStateOf("") }
    val attachments = remember { mutableStateListOf<LocalFile>() }
    val listState = rememberLazyListState()
    LaunchedEffect(d?.posts?.size) { if ((d?.posts?.size ?: 0) > 0) listState.animateScrollToItem(d!!.posts.size) }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(d?.title ?: "…", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = { IconButton(onClick = { ui.nav.back() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Atrás") } },
                actions = {
                    if (d != null && org != null && !d.closed && (d.author == ui.me || org.can(ui.me, Perm.MODERATE))) {
                        TextButton(onClick = { ui.run { ui.node.closeDebate(orgId, debateId) } }) { Text("Cerrar mesa") }
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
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
                        Text("Abierta por @${d.authorHandle} · ${ui.platform.formatTime(d.time)}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary)
                    }
                }
                items(d.posts, key = { it.id }) { p -> PostBubble(ui, p, p.author == ui.me) }
            }
            if (d.closed) {
                Text("Mesa cerrada", Modifier.fillMaxWidth().padding(16.dp), color = MaterialTheme.colorScheme.secondary)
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
                        ui.run {
                            val f = ui.platform.pickFile()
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
                        ui.run { ui.node.post(orgId, debateId, t, files); text = ""; attachments.clear() }
                    }, enabled = !busy && (text.isNotBlank() || attachments.isNotEmpty())) {
                        Icon(Icons.AutoMirrored.Filled.Send, "Enviar")
                    }
                }
            } else {
                Text("Tu cargo no permite intervenir en los debates", Modifier.fillMaxWidth().padding(16.dp), color = MaterialTheme.colorScheme.secondary)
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
                Text(ui.platform.formatTime(p.time), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary)
            }
        }
    }
}

@Composable
private fun FileItem(ui: Ui, ref: FileRef) {
    // chunkVersion cambia cada vez que llega un trozo: así se refresca el progreso.
    val version = ui.st.chunkVersion
    val progress = remember(ref.sha256, version) { ui.node.fileProgress(ref) }
    val isImage = ref.mime.startsWith("image/")
    val image: ImageBitmap? = remember(ref.sha256, progress >= 1f) {
        if (isImage && progress >= 1f) ui.node.readFile(ref)?.let { ui.platform.decodeImage(it) } else null
    }
    if (image != null) {
        Image(image, ref.name, Modifier.fillMaxWidth().heightIn(max = 280.dp).clickable { ui.node.readFile(ref)?.let { ui.platform.openFile(ref.name, ref.mime, it) } },
            contentScale = ContentScale.Fit)
        return
    }
    Row(
        Modifier.fillMaxWidth().clickable(enabled = progress >= 1f) {
            ui.node.readFile(ref)?.let { ui.platform.openFile(ref.name, ref.mime, it) }
        }.padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.AutoMirrored.Filled.InsertDriveFile, null)
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(ref.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
            Text(formatSize(ref.size) + if (progress < 1f) " · descargando ${(progress * 100).toInt()} %" else "", style = MaterialTheme.typography.labelSmall)
            if (progress < 1f) LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
        }
    }
}

private fun formatSize(bytes: Long): String = when {
    bytes >= 1024 * 1024 -> "${bytes * 10 / (1024 * 1024) / 10.0} MB"
    bytes >= 1024 -> "${bytes / 1024} KB"
    else -> "$bytes B"
}
