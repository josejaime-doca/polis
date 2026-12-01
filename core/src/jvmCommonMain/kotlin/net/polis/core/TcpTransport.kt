package net.polis.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket

/** Transporte TCP con tramas de longitud prefijada. Funciona en red local y con IPv6 público. */
class TcpTransport(
    private val preferredPort: Int = DEFAULT_PORT,
    /** Proxy SOCKS5 de Tor (si está disponible), para conectar a direcciones .onion. */
    private val socks: () -> PeerAddress? = { null },
) : Transport {
    companion object {
        const val DEFAULT_PORT = 47470
        const val MAX_FRAME = 2 * 1024 * 1024
    }

    @Volatile private var server: ServerSocket? = null
    override val port: Int get() = server?.localPort ?: preferredPort

    override suspend fun listen(onConnection: suspend (Connection) -> Unit) = coroutineScope {
        val s = withContext(Dispatchers.IO) {
            runCatching { ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(preferredPort)) } }
                .getOrElse { ServerSocket(0) }
        }
        server = s
        while (isActive && !s.isClosed) {
            val socket = runCatching { withContext(Dispatchers.IO) { s.accept() } }.getOrNull() ?: break
            launch { onConnection(TcpConnection(socket)) }
        }
    }

    override suspend fun connect(address: PeerAddress): Connection = withContext(Dispatchers.IO) {
        val socket = Socket()
        if (Addresses.isOnion(address.host)) {
            val proxy = socks() ?: throw java.io.IOException("Tor aún no está listo")
            socket.connect(InetSocketAddress(proxy.host, proxy.port), 8000)
            socket.soTimeout = 90_000
            socks5Connect(socket, address.host, address.port)
        } else {
            socket.connect(InetSocketAddress(address.host, address.port), 8000)
        }
        TcpConnection(socket)
    }

    /** Cliente SOCKS5 mínimo (RFC 1928) con nombre de dominio, para que Tor resuelva la .onion. */
    private fun socks5Connect(socket: Socket, host: String, port: Int) {
        val out = socket.getOutputStream()
        val inp = DataInputStream(socket.getInputStream())
        out.write(byteArrayOf(5, 1, 0)); out.flush()
        val greeting = ByteArray(2).also { inp.readFully(it) }
        if (greeting[0].toInt() != 5 || greeting[1].toInt() != 0) throw java.io.IOException("SOCKS: método no aceptado")
        val name = host.encodeToByteArray()
        require(name.size < 256)
        out.write(byteArrayOf(5, 1, 0, 3, name.size.toByte()) + name + byteArrayOf((port ushr 8).toByte(), port.toByte()))
        out.flush()
        val head = ByteArray(4).also { inp.readFully(it) }
        if (head[1].toInt() != 0) throw java.io.IOException("SOCKS: conexión rechazada (código ${head[1]})")
        val skip = when (head[3].toInt()) {
            1 -> 4
            4 -> 16
            3 -> inp.readUnsignedByte()
            else -> throw java.io.IOException("SOCKS: respuesta inválida")
        }
        inp.readFully(ByteArray(skip + 2))
    }

    override fun localAddresses(): List<PeerAddress> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filter { !it.isLoopbackAddress && !it.isLinkLocalAddress }
            .map { PeerAddress((it.hostAddress ?: "").substringBefore('%'), port) }
    }.getOrDefault(emptyList()).filter { it.host.isNotBlank() }.let { list ->
        // IPv6 global primero si existe: permite conexiones directas por internet sin NAT.
        list.sortedBy { a -> if (a.host.contains(':') && !a.host.startsWith("fd") && !a.host.startsWith("fc")) 0 else 1 }
    }

    override fun stop() {
        runCatching { server?.close() }
    }

    private class TcpConnection(private val socket: Socket) : Connection {
        private val input = DataInputStream(socket.getInputStream().buffered())
        private val output = DataOutputStream(socket.getOutputStream().buffered())
        override val remote = PeerAddress(
            (socket.inetAddress?.hostAddress ?: "?").substringBefore('%'),
            socket.port,
        )

        init {
            socket.tcpNoDelay = true
            socket.soTimeout = 120_000
        }

        override suspend fun send(frame: ByteArray) = withContext(Dispatchers.IO) {
            synchronized(output) {
                output.writeInt(frame.size)
                output.write(frame)
                output.flush()
            }
        }

        override suspend fun receive(): ByteArray? = withContext(Dispatchers.IO) {
            try {
                val len = input.readInt()
                if (len < 0 || len > MAX_FRAME) null else ByteArray(len).also { input.readFully(it) }
            } catch (_: Exception) {
                null
            }
        }

        override fun close() {
            runCatching { socket.close() }
        }
    }
}
