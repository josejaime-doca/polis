package net.polis.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface

/**
 * Descubrimiento en la red local: cada nodo anuncia por broadcast UDP un identificador
 * aleatorio de sesión y su puerto TCP. No revela la identidad: la autenticación ocurre después,
 * cifrada, en el handshake.
 */
class UdpDiscovery(private val port: Int = DEFAULT_PORT) : Discovery {
    companion object {
        const val DEFAULT_PORT = 47474
        private const val INTERVAL_MS = 5_000L
    }

    @Serializable
    private data class Announce(val polis: Int, val id: String, val port: Int)

    private val session = Crypto.randomBytes(8).hex()

    @Volatile private var socket: DatagramSocket? = null

    override suspend fun run(port: Int, announce: () -> Boolean, onPeer: (PeerAddress) -> Unit) = coroutineScope {
        val s = withContext(Dispatchers.IO) {
            DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                bind(InetSocketAddress(this@UdpDiscovery.port))
            }
        }
        socket = s
        val payload = encodeJson(Announce.serializer(), Announce(2, session, port)).encodeToByteArray()
        launch(Dispatchers.IO) {
            while (isActive && !s.isClosed) {
                if (announce()) for (target in broadcastAddresses()) {
                    runCatching { s.send(DatagramPacket(payload, payload.size, target, this@UdpDiscovery.port)) }
                }
                delay(INTERVAL_MS)
            }
        }
        withContext(Dispatchers.IO) {
            val buf = ByteArray(1024)
            while (isActive && !s.isClosed) {
                val packet = DatagramPacket(buf, buf.size)
                if (runCatching { s.receive(packet) }.isFailure) break
                val a = decodeOrNull(Announce.serializer(), packet.data.decodeToString(0, packet.length)) ?: continue
                if (a.polis != 2 || a.id == session || a.port !in 1..65535) continue
                val host = packet.address.hostAddress ?: continue
                // Solo direcciones de la red local: un anuncio no puede hacernos conectar fuera.
                if (!Addresses.isLocal(host)) continue
                onPeer(PeerAddress(host, a.port))
            }
        }
    }

    private fun broadcastAddresses(): List<InetAddress> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.interfaceAddresses.mapNotNull { ia -> ia.broadcast } }
    }.getOrDefault(emptyList()).ifEmpty { listOf(InetAddress.getByName("255.255.255.255")) }

    override fun stop() {
        runCatching { socket?.close() }
    }
}
