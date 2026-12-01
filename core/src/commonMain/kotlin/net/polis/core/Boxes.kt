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

/**
 * Caja sellada anónima para un destinatario X25519: efímera(32) || nonce(12) || ct.
 * Solo quien posee la clave privada del destinatario puede abrirla, y no revela quién la envía.
 */
object SealedBox {
    private val INFO = "polis-sealed-v1".utf8()

    fun seal(recipientPub: ByteArray, plaintext: ByteArray): ByteArray {
        val eph = Crypto.x25519KeyPair()
        val key = deriveKey(Crypto.x25519(eph.private, recipientPub), eph.public, recipientPub)
        val nonce = Crypto.randomBytes(12)
        return eph.public + nonce + Crypto.aeadEncrypt(key, nonce, plaintext, eph.public)
    }

    fun open(recipient: KeyPair, box: ByteArray): ByteArray? {
        if (box.size < 32 + 12 + 16) return null
        val ephPub = box.copyOfRange(0, 32)
        val nonce = box.copyOfRange(32, 44)
        val key = deriveKey(Crypto.x25519(recipient.private, ephPub), ephPub, recipient.public)
        return Crypto.aeadDecrypt(key, nonce, box.copyOfRange(44, box.size), ephPub)
    }

    private fun deriveKey(shared: ByteArray, ephPub: ByteArray, recipientPub: ByteArray) =
        Crypto.hkdf(shared, ephPub + recipientPub, INFO, 32)
}

/** Clave pública X25519 correspondiente a una privada (para validar claves recibidas). */
fun x25519PublicOf(privateKey: ByteArray): ByteArray {
    val base = ByteArray(32).also { it[0] = 9 }
    return Crypto.x25519(privateKey, base)
}
