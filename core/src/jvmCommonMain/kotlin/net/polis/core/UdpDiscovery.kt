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
 * Descubrimiento en la red local: cada nodo anuncia por broadcast UDP su identidad y
 * su puerto TCP. No revela nada más; la autenticación ocurre después en el handshake.
 */
class UdpDiscovery(private val port: Int = DEFAULT_PORT) : Discovery {
    companion object {
        const val DEFAULT_PORT = 47474
        private const val INTERVAL_MS = 5_000L
    }

    @Serializable
    private data class Announce(val polis: Int, val id: String, val port: Int)

    @Volatile private var socket: DatagramSocket? = null

    override suspend fun run(selfId: String, port: Int, onPeer: (PeerAddress, String) -> Unit) = coroutineScope {
        val s = withContext(Dispatchers.IO) {
            DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                bind(InetSocketAddress(this@UdpDiscovery.port))
            }
        }
        socket = s
        val payload = PolisJson.encodeToString(Announce.serializer(), Announce(1, selfId, port)).encodeToByteArray()
        launch(Dispatchers.IO) {
            while (isActive && !s.isClosed) {
                for (target in broadcastAddresses()) {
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
                val a = runCatching {
                    PolisJson.decodeFromString(Announce.serializer(), packet.data.decodeToString(0, packet.length))
                }.getOrNull() ?: continue
                if (a.polis != 1 || a.id == selfId || a.port !in 1..65535) continue
                onPeer(PeerAddress(packet.address.hostAddress ?: continue, a.port), a.id)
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
