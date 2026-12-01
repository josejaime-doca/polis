package net.polis.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI

/**
 * Abre el puerto TCP de Polis en el router de casa mediante UPnP IGD, si el router lo permite.
 * Así el móvil se vuelve accesible desde internet mientras está en esa Wi-Fi y puede hacer
 * de puente para los miembros que están detrás de la red móvil (CGNAT).
 */
class UpnpPortMapper : PortMapper {
    private val services = listOf(
        "urn:schemas-upnp-org:service:WANIPConnection:2",
        "urn:schemas-upnp-org:service:WANIPConnection:1",
        "urn:schemas-upnp-org:service:WANPPPConnection:1",
    )

    override suspend fun map(port: Int): PeerAddress? = withContext(Dispatchers.IO) {
        runCatching {
            val location = discover() ?: return@runCatching null
            val uri = URI(location)
            // El router debe estar en la red local: no seguimos direcciones externas.
            if (uri.host == null || !Addresses.isLocal(uri.host)) return@runCatching null
            val desc = http(uri, "GET", uri.rawPath ?: "/", null, null) ?: return@runCatching null
            val (serviceType, control) = findService(desc) ?: return@runCatching null
            val controlUri = uri.resolve(control)
            val localIp = DatagramSocket().use { s ->
                s.connect(InetSocketAddress(uri.host, uri.port.takeIf { it > 0 } ?: 80))
                s.localAddress.hostAddress
            } ?: return@runCatching null
            val args = linkedMapOf(
                "NewRemoteHost" to "", "NewExternalPort" to "$port", "NewProtocol" to "TCP",
                "NewInternalPort" to "$port", "NewInternalClient" to localIp, "NewEnabled" to "1",
                "NewPortMappingDescription" to "Polis", "NewLeaseDuration" to "3600",
            )
            soap(controlUri, serviceType, "AddPortMapping", args) ?: return@runCatching null
            val ext = soap(controlUri, serviceType, "GetExternalIPAddress", emptyMap())
                ?.let { Regex("<NewExternalIPAddress>([^<]+)</NewExternalIPAddress>").find(it)?.groupValues?.get(1) }
                ?: return@runCatching null
            if (Addresses.isLocal(ext.trim()) || isCgnat(ext.trim())) null else PeerAddress(ext.trim(), port)
        }.getOrNull()
    }

    private fun discover(): String? {
        DatagramSocket().use { s ->
            s.soTimeout = 2500
            val msg = ("M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\n" +
                "ST: urn:schemas-upnp-org:device:InternetGatewayDevice:1\r\n\r\n").encodeToByteArray()
            s.send(DatagramPacket(msg, msg.size, InetAddress.getByName("239.255.255.250"), 1900))
            val buf = ByteArray(2048)
            repeat(4) {
                val p = DatagramPacket(buf, buf.size)
                runCatching { s.receive(p) }.getOrNull() ?: return null
                val text = p.data.decodeToString(0, p.length)
                Regex("(?im)^location:\\s*(\\S+)").find(text)?.let { return it.groupValues[1] }
            }
        }
        return null
    }

    internal fun findService(xml: String): Pair<String, String>? {
        val blocks = Regex("(?s)<service>(.*?)</service>").findAll(xml).map { it.groupValues[1] }
        for (type in services) {
            for (b in blocks) {
                if (b.contains(type)) {
                    val control = Regex("<controlURL>([^<]+)</controlURL>").find(b)?.groupValues?.get(1) ?: continue
                    return type to control.trim()
                }
            }
        }
        return null
    }

    private fun soap(uri: URI, serviceType: String, action: String, args: Map<String, String>): String? {
        val body = buildString {
            append("<?xml version=\"1.0\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" ")
            append("s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body><u:$action xmlns:u=\"$serviceType\">")
            args.forEach { (k, v) -> append("<$k>$v</$k>") }
            append("</u:$action></s:Body></s:Envelope>")
        }
        return http(uri, "POST", uri.rawPath ?: "/", body, "\"$serviceType#$action\"")
    }

    /** HTTP/1.0 mínimo sobre socket (solo para hablar con el router de la red local). */
    private fun http(uri: URI, method: String, path: String, body: String?, soapAction: String?): String? {
        val port = uri.port.takeIf { it > 0 } ?: 80
        Socket().use { s ->
            s.connect(InetSocketAddress(uri.host, port), 3000)
            s.soTimeout = 4000
            val bytes = body?.encodeToByteArray() ?: ByteArray(0)
            val head = buildString {
                append("$method $path HTTP/1.0\r\nHost: ${uri.host}:$port\r\n")
                if (body != null) append("Content-Type: text/xml; charset=\"utf-8\"\r\nContent-Length: ${bytes.size}\r\n")
                if (soapAction != null) append("SOAPAction: $soapAction\r\n")
                append("Connection: close\r\n\r\n")
            }
            s.getOutputStream().apply { write(head.encodeToByteArray()); write(bytes); flush() }
            // Respuesta acotada: un dispositivo malicioso de la red no puede agotar la memoria.
            val resp = readBounded(s.getInputStream(), 64 * 1024).decodeToString()
            val status = resp.lineSequence().firstOrNull() ?: return null
            if (!status.contains(" 200")) return null
            return resp.substringAfter("\r\n\r\n")
        }
    }

    private fun readBounded(input: java.io.InputStream, max: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(4096)
        while (out.size() < max) {
            val n = input.read(buf, 0, minOf(buf.size, max - out.size()))
            if (n < 0) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun isCgnat(ip: String): Boolean {
        val p = ip.split('.').mapNotNull { it.toIntOrNull() }
        return p.size != 4 || (p[0] == 100 && p[1] in 64..127) || p[0] == 0
    }
}
