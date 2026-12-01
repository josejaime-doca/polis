@file:OptIn(ExperimentalEncodingApi::class)

package net.polis.core

import kotlinx.serialization.json.Json
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/** Configuración JSON determinista usada para todo lo que se firma o se transmite. */
val PolisJson = Json {
    encodeDefaults = true
    ignoreUnknownKeys = true
    classDiscriminator = "t"
}

/** Decodifica JSON sin lanzar excepciones: los datos de la red no son de fiar. */
fun <T> decodeOrNull(serializer: kotlinx.serialization.KSerializer<T>, json: String): T? =
    runCatching { PolisJson.decodeFromString(serializer, json) }.getOrNull()

fun <T> encodeJson(serializer: kotlinx.serialization.SerializationStrategy<T>, value: T): String =
    PolisJson.encodeToString(serializer, value)

fun ByteArray.b64(): String = Base64.UrlSafe.encode(this)
fun String.unb64(): ByteArray = Base64.UrlSafe.decode(this)

private const val HEX = "0123456789abcdef"

fun ByteArray.hex(): String {
    val sb = StringBuilder(size * 2)
    for (b in this) {
        val v = b.toInt() and 0xff
        sb.append(HEX[v ushr 4]).append(HEX[v and 0x0f])
    }
    return sb.toString()
}

fun String.unhex(): ByteArray {
    require(length % 2 == 0) { "hex impar" }
    return ByteArray(length / 2) { i ->
        ((HEX.indexOf(this[2 * i]) shl 4) or HEX.indexOf(this[2 * i + 1])).toByte()
    }
}

fun String.utf8(): ByteArray = encodeToByteArray()

fun ByteArray.leadingZeroBits(): Int {
    var bits = 0
    for (b in this) {
        val v = b.toInt() and 0xff
        if (v == 0) { bits += 8; continue }
        var mask = 0x80
        while ((mask and v) == 0) { bits++; mask = mask ushr 1 }
        break
    }
    return bits
}

/** Identificador corto y legible de una clave pública (para mostrar en pantalla). */
fun shortId(publicKeyB64: String): String = Crypto.sha256(publicKeyB64.unb64()).hex().take(8)
