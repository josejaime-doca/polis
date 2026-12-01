package net.polis.core

import kotlinx.serialization.Serializable

/** Claves de una organización que posee este dispositivo. */
@Serializable
data class OrgKeys(
    val orgBoxPriv: String,
    val orgBoxPub: String,
    /** epoch -> claves simétricas conocidas (b64). */
    val keys: Map<Int, List<String>> = emptyMap(),
) {
    fun merge(other: OrgKeys): OrgKeys {
        val merged = HashMap<Int, List<String>>(keys)
        for ((e, ks) in other.keys) merged[e] = ((merged[e] ?: emptyList()) + ks).distinct()
        return copy(keys = merged)
    }

    val currentEpoch: Int get() = keys.keys.maxOrNull() ?: 0
}

/**
 * Identidad local. La clave de firma identifica al usuario en toda la red.
 * Para cada organización se usa además un seudónimo distinto, de modo que
 * desde fuera no se pueda saber a qué organizaciones pertenece cada usuario.
 */
@Serializable
data class Identity(
    val handle: String,
    val signPriv: String,
    val signPub: String,
    val boxPriv: String,
    val boxPub: String,
    /** orgId -> claves del seudónimo (priv, pub). */
    val pseudonyms: Map<String, Pair<String, String>> = emptyMap(),
    val orgKeys: Map<String, OrgKeys> = emptyMap(),
    /** Organizaciones a las que se ha pedido entrar: orgId -> nombre. */
    val requested: Map<String, String> = emptyMap(),
) {
    val boxKeyPair: KeyPair get() = KeyPair(boxPriv.unb64(), boxPub.unb64())

    fun sign(message: ByteArray): String = Crypto.ed25519Sign(signPriv.unb64(), message).b64()

    fun pseudonymFor(orgId: String): Pair<Identity, KeyPair> {
        val existing = pseudonyms[orgId]
        if (existing != null) return this to KeyPair(existing.first.unb64(), existing.second.unb64())
        val kp = Crypto.ed25519KeyPair()
        val updated = copy(pseudonyms = pseudonyms + (orgId to (kp.private.b64() to kp.public.b64())))
        return updated to kp
    }

    fun withOrgKeys(orgId: String, k: OrgKeys): Identity {
        val current = orgKeys[orgId]
        return copy(orgKeys = orgKeys + (orgId to (current?.merge(k) ?: k)))
    }

    companion object {
        fun create(handle: String): Identity {
            val sign = Crypto.ed25519KeyPair()
            val box = Crypto.x25519KeyPair()
            return Identity(
                handle = Names.normalizeHandle(handle),
                signPriv = sign.private.b64(), signPub = sign.public.b64(),
                boxPriv = box.private.b64(), boxPub = box.public.b64(),
            )
        }
    }
}

object Names {
    private val HANDLE = Regex("^[a-z0-9_]{3,24}$")
    private val ORG = Regex("^[a-z0-9_-]{3,32}$")

    fun normalizeHandle(s: String) = s.trim().removePrefix("@").lowercase()
    fun normalizeOrg(s: String) = s.trim().removePrefix("#").lowercase()
    fun isValidHandle(s: String) = HANDLE.matches(s)
    fun isValidOrg(s: String) = ORG.matches(s)
}
