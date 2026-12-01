package net.polis.core

/** Campos detectados en una factura o ticket. Todo es opcional: el usuario revisa antes de guardar. */
data class InvoiceFields(
    val totalCents: Long? = null,
    val taxCents: Long? = null,
    val taxRate: Int? = null,
    val date: String? = null,
    val taxId: String? = null,
    val invoiceNumber: String? = null,
    val vendor: String? = null,
)

/**
 * Detección heurística de campos en facturas y tickets (pensada para España):
 * total, IVA, fecha, NIF/CIF del emisor, número de factura y nombre del comercio.
 * Trabaja sobre el texto que devuelve el OCR del dispositivo, sin enviar nada fuera.
 */
object InvoiceParser {
    private val AMOUNT = Regex("""(?<![\d.,])(\d{1,3}(?:[.\s]\d{3})*|\d+)[.,](\d{2})(?!\d)""")
    private val DATE_NUM = Regex("""\b(\d{1,2})[/.\-](\d{1,2})[/.\-](\d{2}|\d{4})\b""")
    private val DATE_ISO = Regex("""\b(20\d{2})-(\d{2})-(\d{2})\b""")
    private val DATE_TEXT = Regex(
        """\b(\d{1,2})\s+(?:de\s+)?(enero|febrero|marzo|abril|mayo|junio|julio|agosto|septiembre|setiembre|octubre|noviembre|diciembre)\s+(?:de\s+)?(\d{4})\b""",
        RegexOption.IGNORE_CASE,
    )
    private val MONTHS = listOf("enero", "febrero", "marzo", "abril", "mayo", "junio", "julio", "agosto", "septiembre", "octubre", "noviembre", "diciembre")
    private val NIF = Regex("""\b([A-HJNP-SUVW][-\s]?\d{7}[-\s]?[0-9A-J]|\d{8}[-\s]?[A-Z]|[XYZ][-\s]?\d{7}[-\s]?[A-Z])\b""")
    private val INVOICE_NO = Regex(
        """\b(?:factura|fra\.?|n[º°o]\s*(?:de\s*)?factura|invoice|ticket|n[º°]\s*ticket|simplificada)\s*(?:n[º°o.]*|num(?:ero|\.)?|#)?\s*[:\-]?\s*(?=[A-Z0-9/\-.]*\d)([A-Z0-9][A-Z0-9/\-.]{2,24})""",
        RegexOption.IGNORE_CASE,
    )
    private val TOTAL_LABEL = Regex("""(total\s*(?:a\s*pagar|factura|eur|€|importe)?|importe\s*total|total\s*con\s*iva|a\s*pagar)""", RegexOption.IGNORE_CASE)
    private val TAX_LABEL = Regex("""\b(i\.?v\.?a\.?|cuota\s*iva|impuestos?)\b""", RegexOption.IGNORE_CASE)
    private val RATE = Regex("""\b(21|10|4|5|0)\s*%""")
    private val SUBTOTAL_LABEL = Regex("""(subtotal|base\s*imponible|base|sin\s*iva)""", RegexOption.IGNORE_CASE)

    fun parse(text: String): InvoiceFields {
        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        return InvoiceFields(
            totalCents = findTotal(lines),
            taxCents = findTax(lines),
            taxRate = RATE.findAll(text).map { it.groupValues[1].toInt() }.filter { it > 0 }.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key,
            date = findDate(text),
            taxId = NIF.find(text.uppercase())?.groupValues?.get(1)?.replace(Regex("[-\\s]"), ""),
            invoiceNumber = INVOICE_NO.findAll(text).map { it.groupValues[1].trimEnd('.', '-') }
                .firstOrNull { it.any(Char::isDigit) && !DATE_NUM.matches(it) },
            vendor = findVendor(lines),
        )
    }

    fun amountsIn(line: String): List<Long> = AMOUNT.findAll(line).mapNotNull { m ->
        val whole = m.groupValues[1].replace(".", "").replace(" ", "").toLongOrNull() ?: return@mapNotNull null
        whole * 100 + m.groupValues[2].toLong()
    }.toList()

    private fun findTotal(lines: List<String>): Long? {
        // 1) Líneas con "TOTAL" que no sean subtotal ni base: la última suele ser la buena.
        val candidates = ArrayList<Long>()
        for ((i, line) in lines.withIndex()) {
            if (!TOTAL_LABEL.containsMatchIn(line) || SUBTOTAL_LABEL.containsMatchIn(line)) continue
            if (Regex("total\\s+(iva|impuestos)", RegexOption.IGNORE_CASE).containsMatchIn(line)) continue
            val inLine = amountsIn(line)
            if (inLine.isNotEmpty()) candidates += inLine.last()
            else lines.getOrNull(i + 1)?.let { amountsIn(it).lastOrNull() }?.let { candidates += it }
        }
        if (candidates.isNotEmpty()) return candidates.max()
        // 2) Sin etiqueta: el mayor importe del documento.
        return lines.flatMap { amountsIn(it) }.maxOrNull()
    }

    private fun findTax(lines: List<String>): Long? {
        for ((i, line) in lines.withIndex()) {
            if (!TAX_LABEL.containsMatchIn(line) || SUBTOTAL_LABEL.containsMatchIn(line)) continue
            if (Regex("(incluido|incl\\.?)", RegexOption.IGNORE_CASE).containsMatchIn(line) && amountsIn(line).isEmpty()) continue
            val amounts = amountsIn(line).ifEmpty { lines.getOrNull(i + 1)?.let { amountsIn(it) } ?: emptyList() }
            if (amounts.isNotEmpty()) return amounts.last()
        }
        return null
    }

    private fun findDate(text: String): String? {
        DATE_ISO.find(text)?.let { m -> return valid(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt()) }
        DATE_TEXT.find(text)?.let { m ->
            val month = MONTHS.indexOf(m.groupValues[2].lowercase().replace("setiembre", "septiembre")) + 1
            valid(m.groupValues[3].toInt(), month, m.groupValues[1].toInt())?.let { return it }
        }
        for (m in DATE_NUM.findAll(text)) {
            val d = m.groupValues[1].toInt()
            val mo = m.groupValues[2].toInt()
            var y = m.groupValues[3].toInt()
            if (y < 100) y += 2000
            valid(y, mo, d)?.let { return it }
        }
        return null
    }

    private fun valid(y: Int, m: Int, d: Int): String? {
        if (y !in 2000..2100 || m !in 1..12 || d !in 1..31) return null
        return "$y-${m.toString().padStart(2, '0')}-${d.toString().padStart(2, '0')}"
    }

    private fun findVendor(lines: List<String>): String? =
        lines.take(6).firstOrNull { l ->
            val letters = l.count { it.isLetter() }
            letters >= 3 && letters >= l.length / 2 &&
                !Regex("(factura|ticket|fecha|nif|cif|tel|www|http|@|calle|c/|avda|simplificada)", RegexOption.IGNORE_CASE).containsMatchIn(l)
        }?.take(80)

    /** "12,50" o "12.50" o "1.234,56" -> céntimos. */
    fun parseAmount(s: String): Long? {
        val t = s.trim().replace("€", "").replace(" ", "")
        if (t.isEmpty()) return null
        val normalized = when {
            t.contains(',') -> t.replace(".", "").replace(',', '.')
            else -> t
        }
        val parts = normalized.split('.')
        return when (parts.size) {
            1 -> parts[0].toLongOrNull()?.times(100)
            2 -> {
                val whole = parts[0].ifEmpty { "0" }.toLongOrNull() ?: return null
                val frac = parts[1].padEnd(2, '0').take(2).toLongOrNull() ?: return null
                whole * 100 + frac
            }
            else -> null
        }
    }

    fun formatCents(cents: Long): String {
        val neg = cents < 0
        val abs = if (neg) -cents else cents
        val euros = (abs / 100).toString().reversed().chunked(3).joinToString(".").reversed()
        return (if (neg) "-" else "") + euros + "," + (abs % 100).toString().padStart(2, '0')
    }
}
