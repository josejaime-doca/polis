package net.polis.core

/** Cifrado simétrico con nonce aleatorio: nonce(12) || ct. */
object SecretBox {
    fun seal(key: ByteArray, plaintext: ByteArray, aad: ByteArray = ByteArray(0)): ByteArray {
        val nonce = Crypto.randomBytes(12)
        return nonce + Crypto.aeadEncrypt(key, nonce, plaintext, aad)
    }

    fun open(key: ByteArray, box: ByteArray, aad: ByteArray = ByteArray(0)): ByteArray? {
        if (box.size < 12 + 16) return null
        return Crypto.aeadDecrypt(key, box.copyOfRange(0, 12), box.copyOfRange(12, box.size), aad)
    }
}

/** Claves públicas de un destinatario: X25519 (clásica) y ML-KEM-768 (poscuántica). */
class BoxPub(val x25519: ByteArray, val kem: ByteArray) {
    companion object {
        fun of(x25519B64: String, kemB64: String): BoxPub? = runCatching {
            BoxPub(x25519B64.unb64(), kemB64.unb64()).takeIf { it.x25519.size == 32 && it.kem.size == SealedBox.KEM_PUB }
        }.getOrNull()
    }
}

/** Claves privadas correspondientes a [BoxPub]. */
class BoxKeys(val x25519: KeyPair, val kemPriv: ByteArray, val kemPub: ByteArray)

/**
 * Caja sellada anónima e híbrida poscuántica:
 * versión(1) || efímera X25519(32) || cifrado ML-KEM-768(1088) || nonce(12) || ct.
 *
 * La clave se deriva de los DOS secretos (X25519 y ML-KEM): para abrirla habría que romper
 * ambos. Así lo guardado hoy en el tangle sigue protegido aunque en el futuro existan
 * ordenadores cuánticos capaces de romper X25519. No revela quién la envía.
 */
object SealedBox {
    const val KEM_PUB = 1184
    private const val KEM_CT = 1088
    private const val VERSION: Byte = 3
    private val INFO = "polis-sealed-pq-v3".utf8()

    fun seal(to: BoxPub, plaintext: ByteArray): ByteArray {
        val eph = Crypto.x25519KeyPair()
        val kem = Crypto.mlkemEncapsulate(to.kem)
        val key = deriveKey(Crypto.x25519(eph.private, to.x25519), kem.secret, eph.public, kem.ciphertext, to)
        val nonce = Crypto.randomBytes(12)
        val header = byteArrayOf(VERSION) + eph.public + kem.ciphertext
        return header + nonce + Crypto.aeadEncrypt(key, nonce, plaintext, header)
    }

    fun open(me: BoxKeys, box: ByteArray): ByteArray? {
        if (box.size < 1 + 32 + KEM_CT + 12 + 16 || box[0] != VERSION) return null
        val ephPub = box.copyOfRange(1, 33)
        val kemCt = box.copyOfRange(33, 33 + KEM_CT)
        val header = box.copyOfRange(0, 33 + KEM_CT)
        val nonce = box.copyOfRange(33 + KEM_CT, 45 + KEM_CT)
        val kemSecret = Crypto.mlkemDecapsulate(me.kemPriv, kemCt) ?: return null
        val key = deriveKey(Crypto.x25519(me.x25519.private, ephPub), kemSecret, ephPub, kemCt, BoxPub(me.x25519.public, me.kemPub))
        return Crypto.aeadDecrypt(key, nonce, box.copyOfRange(45 + KEM_CT, box.size), header)
    }

    private fun deriveKey(classic: ByteArray, pq: ByteArray, ephPub: ByteArray, kemCt: ByteArray, to: BoxPub) =
        Crypto.hkdf(classic + pq, ephPub + Crypto.sha256(kemCt) + to.x25519 + Crypto.sha256(to.kem), INFO, 32)
}

/** Clave pública X25519 correspondiente a una privada (para validar claves recibidas). */
fun x25519PublicOf(privateKey: ByteArray): ByteArray {
    val base = ByteArray(32).also { it[0] = 9 }
    return Crypto.x25519(privateKey, base)
}

/** Comprueba que una clave privada ML-KEM corresponde a la pública (encapsula y desencapsula). */
fun mlkemMatches(privateKey: ByteArray, publicKey: ByteArray): Boolean = runCatching {
    val r = Crypto.mlkemEncapsulate(publicKey)
    Crypto.mlkemDecapsulate(privateKey, r.ciphertext)?.contentEquals(r.secret) == true
}.getOrDefault(false)
