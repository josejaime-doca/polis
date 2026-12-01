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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.DocumentScanner
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.UploadFile
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import net.polis.core.InvoiceParser
import net.polis.core.LedgerData
import net.polis.core.LedgerEntryView
import net.polis.core.LocalFile
import net.polis.core.OrgView
import net.polis.core.Perm

private val DEFAULT_CATEGORIES = listOf("Cuotas", "Donaciones", "Subvenciones", "Material", "Imprenta", "Alquiler", "Suministros", "Viajes", "Actos", "Comunicación", "Servicios", "Otros")
private val GREEN = Color(0xFF2E7D32)
private val RED = Color(0xFFC62828)

private fun money(cents: Long) = InvoiceParser.formatCents(cents) + " €"

@Composable
fun FinanceTab(ui: Ui, org: OrgView) {
    val canEdit = org.can(ui.me, Perm.EDIT_ACCOUNTS)
    val readable = org.ledger.filter { it.data != null && !it.voided }
    val locked = org.ledger.count { it.data == null }
    val income = readable.filter { it.data!!.income }.sumOf { it.data!!.amountCents }
    val expense = readable.filter { !it.data!!.income }.sumOf { it.data!!.amountCents }
    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
                Column(Modifier.fillMaxWidth().padding(16.dp)) {
                    Text("Saldo", style = MaterialTheme.typography.labelLarge)
                    Text(money(income - expense), style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                    Row {
                        Text("Ingresos ${money(income)}", color = GREEN, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                        Text("Gastos ${money(expense)}", color = RED, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (canEdit) Button(onClick = { ui.nav.go(Screen.NewEntry(org.orgId)) }, enabled = org.financeEpoch != null) { Text("Nuevo movimiento") }
                OutlinedButton(onClick = {
                    ui.act {
                        val csv = buildCsv(org)
                        if (ui.platform.saveFile("contabilidad-${org.name}.csv", "text/csv", csv.encodeToByteArray())) ui.snackbar.showSnackbar("CSV guardado")
                    }
                }, enabled = readable.isNotEmpty()) { Text("Exportar CSV") }
            }
        }
        if (canEdit && org.financeEpoch == null) item { Hint("Preparando la clave de finanzas… (la crea la administración automáticamente)") }
        if (locked > 0) item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.Lock, null, Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Hint("$locked movimientos aún cifrados para ti: recibirás la clave de finanzas en cuanto la administración o Tesorería estén conectadas.")
            }
        }
        val byCategory = readable.filter { !it.data!!.income }.groupBy { it.data!!.category }.mapValues { e -> e.value.sumOf { it.data!!.amountCents } }
        if (byCategory.isNotEmpty()) {
            item { SectionTitle("Gastos por categoría") }
            items(byCategory.entries.sortedByDescending { it.value }.toList(), key = { "cat-" + it.key }) { (cat, total) ->
                Row(Modifier.fillMaxWidth()) {
                    Text(cat, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    Text(money(total), style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
        item { SectionTitle("Movimientos") }
        if (org.ledger.isEmpty()) item { Hint("Sin movimientos.") }
        items(org.ledger.sortedByDescending { it.data?.date ?: "" }, key = { it.id }) { e -> EntryRow(ui, org, e) }
    }
}

@Composable
private fun EntryRow(ui: Ui, org: OrgView, e: LedgerEntryView) {
    val d = e.data
    ListItem(
        modifier = Modifier.clickable(enabled = d != null) { ui.nav.go(Screen.Entry(org.orgId, e.id)) },
        headlineContent = {
            Text(d?.concept?.ifBlank { d.category } ?: "Movimiento cifrado", maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = if (e.voided) MaterialTheme.colorScheme.onSurfaceVariant else Color.Unspecified)
        },
        supportingContent = {
            Text(if (d == null) "Sin clave de finanzas" else listOfNotNull(d.date, d.category, d.counterparty.ifBlank { null }, if (e.voided) "ANULADO" else null).joinToString(" · "),
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        },
        trailingContent = {
            if (d != null) Text((if (d.income) "+" else "−") + money(d.amountCents), color = if (e.voided) Color.Gray else if (d.income) GREEN else RED, fontWeight = FontWeight.SemiBold)
        },
    )
    HorizontalDivider()
}

private fun buildCsv(org: OrgView): String {
    fun q(s: String) = "\"" + s.replace("\"", "\"\"") + "\""
    val sb = StringBuilder("fecha;tipo;importe;iva;categoria;concepto;contraparte;nif;factura;estado;adjuntos\n")
    org.ledger.filter { it.data != null }.sortedBy { it.data!!.date }.forEach { e ->
        val d = e.data!!
        sb.append(listOf(
            d.date, if (d.income) "ingreso" else "gasto", InvoiceParser.formatCents(d.amountCents), InvoiceParser.formatCents(d.taxCents),
            q(d.category), q(d.concept), q(d.counterparty), d.taxId, q(d.invoiceNumber), if (e.voided) "anulado" else "vigente",
            d.files.size.toString(),
        ).joinToString(";")).append('\n')
    }
    return sb.toString()
}

// ---------------------------------------------------------------- nuevo movimiento

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun NewEntryScreen(ui: Ui, orgId: String) {
    val org = ui.st.orgs[orgId]
    var income by remember { mutableStateOf(false) }
    var amount by remember { mutableStateOf("") }
    var tax by remember { mutableStateOf("") }
    var date by remember { mutableStateOf(ui.platform.today()) }
    var category by remember { mutableStateOf("") }
    var concept by remember { mutableStateOf("") }
    var counterparty by remember { mutableStateOf("") }
    var taxId by remember { mutableStateOf("") }
    var number by remember { mutableStateOf("") }
    val files = remember { mutableStateListOf<LocalFile>() }
    var detected by remember { mutableStateOf<String?>(null) }

    suspend fun analyze(f: LocalFile) {
        files += f
        val text = ui.platform.recognizeText(f)
        if (text.isNullOrBlank()) { detected = "No se ha podido leer texto: rellena los campos a mano."; return }
        val p = InvoiceParser.parse(text)
        val found = ArrayList<String>()
        p.totalCents?.let { amount = InvoiceParser.formatCents(it); found += "importe" }
        p.taxCents?.let { tax = InvoiceParser.formatCents(it); found += "IVA" }
        p.date?.let { date = it; found += "fecha" }
        p.taxId?.let { taxId = it; found += "NIF" }
        p.invoiceNumber?.let { number = it; found += "nº de factura" }
        p.vendor?.let { if (counterparty.isBlank()) counterparty = it; if (concept.isBlank()) concept = it; found += "emisor" }
        detected = if (found.isEmpty()) "No se han reconocido campos: revisa a mano." else "Detectado: ${found.joinToString(", ")}. Revísalo antes de guardar."
    }

    OrgTheme(org) {
        Scaffold(
            containerColor = Color.White,
            topBar = {
                TopAppBar(
                    title = { Text("Nuevo movimiento") },
                    navigationIcon = { IconButton(onClick = { ui.nav.back() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Atrás") } },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.White),
                )
            },
            snackbarHost = { SnackbarHost(ui.snackbar) },
        ) { pad ->
            if (org == null) return@Scaffold
            Column(
                Modifier.padding(pad).imePadding().padding(16.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { ui.act { ui.platform.scanDocument()?.let { analyze(it) } } }, enabled = !ui.busy) {
                        Icon(Icons.Filled.DocumentScanner, null); Spacer(Modifier.width(6.dp)); Text("Escanear")
                    }
                    OutlinedButton(onClick = { ui.act { ui.platform.pickFile(listOf("image/*", "application/pdf"))?.let { analyze(it) } } }, enabled = !ui.busy) {
                        Icon(Icons.Filled.UploadFile, null); Spacer(Modifier.width(6.dp)); Text("Subir factura")
                    }
                }
                detected?.let {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.AutoAwesome, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(it, style = MaterialTheme.typography.bodySmall)
                    }
                }
                if (files.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    files.forEach { f -> AssistChip(onClick = { files.remove(f) }, label = { Text(f.name, maxLines = 1) }) }
                }
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    SegmentedButton(!income, { income = false }, SegmentedButtonDefaults.itemShape(0, 2)) { Text("Gasto") }
                    SegmentedButton(income, { income = true }, SegmentedButtonDefaults.itemShape(1, 2)) { Text("Ingreso") }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(amount, { amount = it }, label = { Text("Importe total €") }, singleLine = true, modifier = Modifier.weight(1f),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
                    OutlinedTextField(tax, { tax = it }, label = { Text("IVA €") }, singleLine = true, modifier = Modifier.weight(0.7f),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
                }
                OutlinedTextField(date, { date = it.take(10) }, label = { Text("Fecha (AAAA-MM-DD)") }, singleLine = true)
                Text("Categoría", style = MaterialTheme.typography.labelLarge)
                val categories = (DEFAULT_CATEGORIES + org.ledger.mapNotNull { it.data?.category }).distinct()
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    categories.forEach { c -> FilterChip(category == c, { category = c }, label = { Text(c) }) }
                }
                OutlinedTextField(category, { category = it.take(60) }, label = { Text("o escribe otra") }, singleLine = true)
                OutlinedTextField(concept, { concept = it.take(300) }, label = { Text("Concepto") })
                OutlinedTextField(counterparty, { counterparty = it.take(200) }, label = { Text(if (income) "Pagador" else "Proveedor") }, singleLine = true)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(taxId, { taxId = it.take(20).uppercase() }, label = { Text("NIF/CIF") }, singleLine = true, modifier = Modifier.weight(1f))
                    OutlinedTextField(number, { number = it.take(40) }, label = { Text("Nº factura") }, singleLine = true, modifier = Modifier.weight(1f))
                }
                Hint("El movimiento y sus facturas se cifran con la clave de finanzas: solo quien tiene permiso de ver la contabilidad puede leerlos.")
                Button(
                    onClick = {
                        val cents = InvoiceParser.parseAmount(amount)
                        val data = LedgerData(
                            income = income, amountCents = cents ?: 0, date = date.trim(), category = category.trim().ifBlank { "Otros" },
                            concept = concept.trim(), counterparty = counterparty.trim(), taxId = taxId.trim(), invoiceNumber = number.trim(),
                            taxCents = InvoiceParser.parseAmount(tax) ?: 0,
                        )
                        val attached = files.toList()
                        ui.act {
                            require(cents != null && cents > 0) { "Importe no válido" }
                            require(Regex("""\d{4}-\d{2}-\d{2}""").matches(data.date)) { "Fecha no válida (AAAA-MM-DD)" }
                            ui.node.addLedgerEntry(orgId, data, attached)
                            ui.nav.back()
                        }
                    },
                    enabled = amount.isNotBlank() && !ui.busy, modifier = Modifier.fillMaxWidth(),
                ) { Text("Guardar movimiento") }
            }
        }
    }
}

// ---------------------------------------------------------------- detalle

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EntryScreen(ui: Ui, orgId: String, entryId: String) {
    val org = ui.st.orgs[orgId]
    val e = org?.ledger?.firstOrNull { it.id == entryId }
    var voiding by remember { mutableStateOf(false) }
    OrgTheme(org) {
        Scaffold(
            containerColor = Color.White,
            topBar = {
                TopAppBar(
                    title = { Text("Movimiento") },
                    navigationIcon = { IconButton(onClick = { ui.nav.back() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Atrás") } },
                    actions = {
                        if (org != null && e != null && !e.voided && org.can(ui.me, Perm.EDIT_ACCOUNTS)) TextButton(onClick = { voiding = true }) { Text("Anular") }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.White),
                )
            },
            snackbarHost = { SnackbarHost(ui.snackbar) },
        ) { pad ->
            val d = e?.data
            if (org == null || e == null || d == null) {
                Box(Modifier.padding(pad).fillMaxSize(), contentAlignment = Alignment.Center) { Text("No disponible") }
                return@Scaffold
            }
            Column(Modifier.padding(pad).padding(16.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text((if (d.income) "+" else "−") + money(d.amountCents), style = MaterialTheme.typography.headlineMedium,
                    color = if (d.income) GREEN else RED, fontWeight = FontWeight.Bold)
                if (e.voided) Text("ANULADO: ${e.voidReason}", color = MaterialTheme.colorScheme.error)
                Field("Concepto", d.concept)
                Field("Categoría", d.category)
                Field("Fecha", d.date)
                Field(if (d.income) "Pagador" else "Proveedor", d.counterparty)
                Field("NIF/CIF", d.taxId)
                Field("Nº factura", d.invoiceNumber)
                if (d.taxCents > 0) Field("IVA", money(d.taxCents))
                Field("Registrado por", "@${e.authorHandle} · ${ui.platform.formatTime(e.time)}")
                if (d.files.isNotEmpty()) {
                    SectionTitle("Justificantes")
                    d.files.forEach { FileItem(ui, it) }
                }
            }
        }
    }
    if (voiding && e != null) {
        var reason by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { voiding = false },
            title = { Text("Anular movimiento") },
            text = {
                Column {
                    Hint("Los movimientos no se borran: quedan anulados con su motivo para que la contabilidad sea auditable.")
                    OutlinedTextField(reason, { reason = it }, label = { Text("Motivo") })
                }
            },
            confirmButton = { TextButton(onClick = { ui.act { ui.node.voidLedgerEntry(orgId, entryId, reason) }; voiding = false }, enabled = reason.isNotBlank()) { Text("Anular") } },
            dismissButton = { TextButton(onClick = { voiding = false }) { Text("Cancelar") } },
        )
    }
}

@Composable
private fun Field(label: String, value: String) {
    if (value.isBlank()) return
    Column {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyLarge)
    }
}
