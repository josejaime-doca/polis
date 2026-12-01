package net.polis.core

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class PeerAddress(val host: String, val port: Int) {
    override fun toString() = if (':' in host) "[$host]:$port" else "$host:$port"

    companion object {
        fun parse(s: String): PeerAddress? {
            val t = s.trim()
            return runCatching {
                if (t.startsWith("[")) {
                    val end = t.indexOf(']')
                    PeerAddress(t.substring(1, end), t.substring(end + 2).toInt())
                } else {
                    val i = t.lastIndexOf(':')
                    PeerAddress(t.substring(0, i), t.substring(i + 1).toInt())
                }
            }.getOrNull()?.takeIf { it.host.isNotBlank() && it.port in 1..65535 }
        }
    }
}

/** Conexión de bajo nivel que transporta tramas (bytes) completas. */
interface Connection {
    val remote: PeerAddress
    suspend fun send(frame: ByteArray)
    /** null cuando la conexión se cierra. */
    suspend fun receive(): ByteArray?
    fun close()
}

/** Transporte intercambiable: TCP hoy; DHT, Tor o Bluetooth en próximas fases. */
interface Transport {
    val port: Int
    suspend fun listen(onConnection: suspend (Connection) -> Unit)
    suspend fun connect(address: PeerAddress): Connection
    fun localAddresses(): List<PeerAddress>
    fun stop()
}

/** Descubrimiento de otros nodos en la red local. */
interface Discovery {
    suspend fun run(selfId: String, port: Int, onPeer: (PeerAddress, String) -> Unit)
    fun stop()
}

/**
 * Punto de encuentro por internet sin servidores propios (DHT pública de BitTorrent).
 * Los temas son de 20 bytes y se derivan de secretos que solo conocen los miembros,
 * de modo que nadie de fuera puede buscar a los miembros de una organización.
 */
interface Rendezvous {
    suspend fun lookup(topic: ByteArray): List<PeerAddress>
    suspend fun announce(topic: ByteArray, port: Int)
    /** Direcciones públicas propias tal como las ven otros nodos de la DHT. */
    fun observedAddresses(): List<String>
    fun stop()
}

/**
 * Capa de anonimato (Tor). Cuando está activa, el nodo:
 * - publica su dirección .onion en lugar de su IP pública;
 * - solo se conecta por internet a direcciones .onion (a través de Tor);
 * - no usa la DHT ni UPnP, que revelarían su IP.
 * En la Wi-Fi local sigue conectando directamente.
 */
interface Anonymity {
    val enabled: Boolean
    /** Dirección .onion propia (sin puerto) cuando el servicio está publicado. */
    val onionAddress: String?
    val status: String
}

object Addresses {
    /** Puerto virtual del servicio .onion de Polis. */
    const val ONION_PORT = 47470

    fun isOnion(host: String) = host.endsWith(".onion", ignoreCase = true)

    /** Direcciones de red local o privadas (se puede conectar sin revelar la IP pública). */
    fun isLocal(host: String): Boolean {
        val h = host.lowercase()
        if (h.contains(':')) return h.startsWith("fe80") || h.startsWith("fc") || h.startsWith("fd") || h == "::1"
        val p = h.split('.').mapNotNull { it.toIntOrNull() }
        if (p.size != 4) return false
        return p[0] == 10 || p[0] == 127 || (p[0] == 192 && p[1] == 168) || (p[0] == 172 && p[1] in 16..31) || (p[0] == 169 && p[1] == 254)
    }
}

/** Apertura automática de puerto en el router (UPnP). Devuelve la dirección pública abierta. */
interface PortMapper {
    suspend fun map(port: Int): PeerAddress?
}

// ---------- Mensajes del protocolo de sincronización ----------

@Serializable
sealed class Wire {
    /** Puntas del tangle del emisor. */
    @Serializable @SerialName("tips") data class Tips(val ids: List<String>) : Wire()
    @Serializable @SerialName("gettx") data class GetTx(val ids: List<String>) : Wire()
    @Serializable @SerialName("tx") data class TxData(val txs: List<String>) : Wire()
    @Serializable @SerialName("getchunk") data class GetChunk(val ids: List<String>) : Wire()
    @Serializable @SerialName("chunk") data class ChunkData(val id: String, val data: String) : Wire()
    @Serializable @SerialName("peers") data class Peers(val addresses: List<String>) : Wire()

    fun encode(): ByteArray = PolisJson.encodeToString(serializer(), this).utf8()

    companion object {
        fun decode(b: ByteArray): Wire? = runCatching { PolisJson.decodeFromString(serializer(), b.decodeToString()) }.getOrNull()
    }
}

@Serializable
internal data class Hello(val v: Int, val sign: String, val eph: String, val rnd: String)

/**
 * Canal cifrado y autenticado entre dos nodos.
 *
 * Handshake: cada lado envía una clave efímera X25519; con el secreto compartido y el
 * hash de la transcripción se derivan dos claves (una por sentido) con HKDF. Después
 * cada lado firma la transcripción con su clave de identidad Ed25519, dentro del canal
 * ya cifrado. Las tramas siguientes usan ChaCha20-Poly1305 con contador como nonce,
 * lo que impide reordenarlas o repetirlas.
 */
class SecureChannel private constructor(
    private val conn: Connection,
    private val sendKey: ByteArray,
    private val recvKey: ByteArray,
    val peerId: String,
) {
    private var sendCounter = 0L
    private var recvCounter = 0L
    private val sendLock = Mutex()
    val remote: PeerAddress get() = conn.remote

    suspend fun send(message: Wire) = sendLock.withLock {
        val n = nonce(sendCounter++)
        conn.send(Crypto.aeadEncrypt(sendKey, n, message.encode(), ByteArray(0)))
    }

    suspend fun receive(): Wire? {
        val frame = conn.receive() ?: return null
        val plain = Crypto.aeadDecrypt(recvKey, nonce(recvCounter++), frame, ByteArray(0))
            ?: throw SecurityException("Trama manipulada")
        return Wire.decode(plain)
    }

    fun close() = conn.close()

    companion object {
        private val INFO = "polis-channel-v1".utf8()

        private fun nonce(counter: Long): ByteArray {
            val n = ByteArray(12)
            for (i in 0 until 8) n[11 - i] = (counter ushr (8 * i)).toByte()
            return n
        }

        suspend fun handshake(conn: Connection, me: Identity, initiator: Boolean): SecureChannel {
            val eph = Crypto.x25519KeyPair()
            val myHello = PolisJson.encodeToString(Hello.serializer(), Hello(1, me.signPub, eph.public.b64(), Crypto.randomBytes(16).b64())).utf8()
            conn.send(myHello)
            val theirHelloBytes = conn.receive() ?: throw SecurityException("Conexión cerrada")
            val theirHello = PolisJson.decodeFromString(Hello.serializer(), theirHelloBytes.decodeToString())
            if (theirHello.v != 1) throw SecurityException("Versión no soportada")
            if (theirHello.sign == me.signPub) throw SecurityException("Conexión consigo mismo")
            val theirEph = theirHello.eph.unb64()
            if (theirEph.size != 32) throw SecurityException("Clave efímera inválida")

            val transcript = if (initiator) myHello + theirHelloBytes else theirHelloBytes + myHello
            val th = Crypto.sha256(transcript)
            val okm = Crypto.hkdf(Crypto.x25519(eph.private, theirEph), th, INFO, 64)
            val k1 = okm.copyOfRange(0, 32)
            val k2 = okm.copyOfRange(32, 64)
            val sendKey = if (initiator) k1 else k2
            val recvKey = if (initiator) k2 else k1

            val myRole = if (initiator) "I" else "R"
            val theirRole = if (initiator) "R" else "I"
            val mySig = me.sign("polis-auth|$myRole|".utf8() + th)
            conn.send(Crypto.aeadEncrypt(sendKey, nonce(0), mySig.utf8(), ByteArray(0)))
            val theirSigFrame = conn.receive() ?: throw SecurityException("Conexión cerrada")
            val theirSig = Crypto.aeadDecrypt(recvKey, nonce(0), theirSigFrame, ByteArray(0))
                ?: throw SecurityException("Autenticación fallida")
            val ok = Crypto.ed25519Verify(theirHello.sign.unb64(), "polis-auth|$theirRole|".utf8() + th, theirSig.decodeToString().unb64())
            if (!ok) throw SecurityException("Firma de identidad inválida")

            return SecureChannel(conn, sendKey, recvKey, theirHello.sign).also {
                it.sendCounter = 1
                it.recvCounter = 1
            }
        }
    }
}

class SecurityException(message: String) : Exception(message)

/** Código de invitación: polis1:<base64 de [InviteCode]>. */
@Serializable
data class InviteCode(
    val orgId: String,
    val name: String,
    val orgBoxPub: String,
    val peers: List<String>,
    /** Secreto de la invitación: punto de encuentro en la DHT entre quien invita y quien entra. */
    val token: String = "",
) {
    fun encode(): String = "polis1:" + PolisJson.encodeToString(serializer(), this).utf8().b64()

    companion object {
        fun decode(s: String): InviteCode? = runCatching {
            val t = s.trim()
            require(t.startsWith("polis1:"))
            PolisJson.decodeFromString(serializer(), t.removePrefix("polis1:").unb64().decodeToString())
        }.getOrNull()
    }
}
