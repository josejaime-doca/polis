package net.polis.core

/**
 * Bencode (formato de BitTorrent), usado por la DHT pública.
 * Cadenas -> ByteArray, enteros -> Long, listas -> List, diccionarios -> Map<String, Any>.
 */
object Bencode {
    fun encode(value: Any): ByteArray {
        val out = ArrayList<Byte>()
        fun bytes(b: ByteArray) { "${b.size}:".encodeToByteArray().forEach { out += it }; b.forEach { out += it } }
        fun write(v: Any) {
            when (v) {
                is ByteArray -> bytes(v)
                is String -> bytes(v.encodeToByteArray())
                is Int -> "i${v}e".encodeToByteArray().forEach { out += it }
                is Long -> "i${v}e".encodeToByteArray().forEach { out += it }
                is List<*> -> { out += 'l'.code.toByte(); v.forEach { write(it!!) }; out += 'e'.code.toByte() }
                is Map<*, *> -> {
                    out += 'd'.code.toByte()
                    // Las claves deben ir ordenadas por sus bytes.
                    v.entries.map { it.key.toString() to it.value!! }.sortedBy { it.first }.forEach { (k, x) -> bytes(k.encodeToByteArray()); write(x) }
                    out += 'e'.code.toByte()
                }
                else -> throw IllegalArgumentException("Tipo no soportado: ${v::class}")
            }
        }
        write(value)
        return out.toByteArray()
    }

    fun decode(data: ByteArray): Any? = runCatching {
        var pos = 0
        fun read(depth: Int): Any {
            require(depth < 32)
            return when (val c = data[pos].toInt().toChar()) {
                'i' -> {
                    val end = indexOf(data, 'e', pos)
                    val n = data.decodeToString(pos + 1, end).toLong()
                    pos = end + 1
                    n
                }
                'l' -> {
                    pos++
                    val list = ArrayList<Any>()
                    while (data[pos].toInt().toChar() != 'e') list += read(depth + 1)
                    pos++
                    list
                }
                'd' -> {
                    pos++
                    val map = LinkedHashMap<String, Any>()
                    while (data[pos].toInt().toChar() != 'e') {
                        val k = (read(depth + 1) as ByteArray).decodeToString()
                        map[k] = read(depth + 1)
                    }
                    pos++
                    map
                }
                in '0'..'9' -> {
                    val colon = indexOf(data, ':', pos)
                    val len = data.decodeToString(pos, colon).toInt()
                    require(len >= 0 && colon + 1 + len <= data.size)
                    val s = data.copyOfRange(colon + 1, colon + 1 + len)
                    pos = colon + 1 + len
                    s
                }
                else -> throw IllegalArgumentException("Byte inesperado $c")
            }
        }
        read(0)
    }.getOrNull()

    private fun indexOf(data: ByteArray, ch: Char, from: Int): Int {
        for (i in from until data.size) if (data[i].toInt().toChar() == ch) return i
        throw IllegalArgumentException("Fin inesperado")
    }
}
