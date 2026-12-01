package net.polis.core

import kotlinx.serialization.Serializable

/**
 * Transacción del tangle. Cada una aprueba hasta [Tangle.MAX_PARENTS] transacciones
 * anteriores (sus padres), lleva una pequeña prueba de trabajo contra el spam y
 * va firmada por su autor.
 */
@Serializable
data class Tx(
    val v: Int = 1,
    val parents: List<String>,
    val author: String,
    val time: Long,
    val kind: String,
    val body: String,
    val nonce: Long = 0,
    val sig: String = "",
) {
    fun signingBytes(): ByteArray = PolisJson.encodeToString(serializer(), copy(sig = "")).utf8()
    fun hash(): ByteArray = Crypto.sha256(signingBytes())
    fun id(): String = hash().hex()
    fun wire(): String = PolisJson.encodeToString(serializer(), this)

    companion object {
        /** Bits a cero exigidos en el hash (≈16 000 intentos de media). */
        const val POW_BITS = 14
        const val MAX_BODY = 64 * 1024
        const val MAX_FUTURE_MS = 10 * 60 * 1000L

        fun parse(wire: String): Tx? = runCatching { PolisJson.decodeFromString(serializer(), wire) }.getOrNull()

        /** Crea, mina y firma una transacción. Operación costosa: ejecutar fuera del hilo principal. */
        fun create(signer: KeyPair, parents: List<String>, kind: String, body: String): Tx {
            var tx = Tx(parents = parents.distinct().sorted(), author = signer.public.b64(), time = nowMillis(), kind = kind, body = body)
            var nonce = Crypto.randomBytes(4).fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xff) }
            while (true) {
                tx = tx.copy(nonce = nonce)
                if (tx.hash().leadingZeroBits() >= POW_BITS) break
                nonce++
            }
            return tx.copy(sig = Crypto.ed25519Sign(signer.private, tx.signingBytes()).b64())
        }
    }

    /** Validación sin contexto: formato, tamaño, prueba de trabajo y firma. */
    fun isStructurallyValid(now: Long = nowMillis()): Boolean {
        if (v != 1) return false
        if (parents.size > Tangle.MAX_PARENTS || parents.toSet().size != parents.size) return false
        if (parents.any { it.length != 64 }) return false
        if (body.length > MAX_BODY) return false
        if (time > now + MAX_FUTURE_MS) return false
        val authorKey = runCatching { author.unb64() }.getOrNull() ?: return false
        if (authorKey.size != 32) return false
        val bytes = signingBytes()
        if (Crypto.sha256(bytes).leadingZeroBits() < POW_BITS) return false
        val signature = runCatching { sig.unb64() }.getOrNull() ?: return false
        return Crypto.ed25519Verify(authorKey, bytes, signature)
    }
}
