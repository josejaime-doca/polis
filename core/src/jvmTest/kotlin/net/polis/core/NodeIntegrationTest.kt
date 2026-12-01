package net.polis.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Dos nodos reales conectados por TCP en local, sin ningún servidor. */
class NodeIntegrationTest {

    private suspend fun waitFor(what: String, cond: () -> Boolean) {
        try {
            withTimeout(60_000) { while (!cond()) delay(100) }
        } catch (e: Exception) {
            throw AssertionError("Tiempo agotado esperando: $what", e)
        }
    }

    @Test
    fun fullFlowBetweenTwoNodes() = runBlocking { withTimeout(300_000) { fullFlow() } }

    private suspend fun fullFlow() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val a = PolisNode(MemoryStorage(), TcpTransport(47571), null, scope)
        val b = PolisNode(MemoryStorage(), TcpTransport(47572), null, scope)
        val c = PolisNode(MemoryStorage(), TcpTransport(47573), null, scope)
        try {
            listOf(a, b, c).forEach { it.start() }
            waitFor("arranque") { a.state.value.ready && b.state.value.ready && c.state.value.ready }

            a.createIdentity("ana")
            b.createIdentity("@Beto")
            c.createIdentity("carla")
            assertEquals("beto", b.state.value.identity!!.handle)

            a.createOrg("#Partido-Verde", "Organización de prueba")
            val orgId = a.state.value.orgs.keys.single()
            val orgA = a.state.value.orgs[orgId]!!
            assertEquals("partido-verde", orgA.name)
            assertTrue(orgA.isAdmin(a.state.value.me!!))

            // B y C se conectan a A (C solo hará de nodo intermedio, no es miembro).
            b.addPeer("127.0.0.1:47571")
            c.addPeer("127.0.0.1:47571")
            waitFor("B conoce el registro de #partido-verde") { orgId in b.state.value.registry.orgs }

            b.acceptInvite(a.inviteCode(orgId).let { code ->
                // El código lleva direcciones de A; forzamos la de loopback para el test.
                val inv = InviteCode.decode(code)!!
                inv.copy(peers = listOf("127.0.0.1:47571")).encode()
            }, "Quiero participar")
            val bId = b.state.value.me!!
            waitFor("A recibe la solicitud") { a.state.value.orgs[orgId]!!.pendingJoins.any { it.identity == bId } }
            val join = a.state.value.orgs[orgId]!!.pendingJoins.single()
            assertEquals("beto", join.handle)

            a.approveJoin(orgId, join, "militante")
            waitFor("B es miembro con claves") { b.state.value.orgs[orgId]?.isMember(bId) == true }
            assertEquals("militante", b.state.value.orgs[orgId]!!.members[bId]!!.roleId)

            // Un militante no puede abrir mesas de debate: la acción se ignora.
            b.createDebate(orgId, "Mesa ilegítima", "")
            a.createDebate(orgId, "Presupuestos 2027", "Debate abierto")
            waitFor("B ve la mesa") { b.state.value.orgs[orgId]!!.debates.any { it.title == "Presupuestos 2027" } }
            assertFalse(a.state.value.orgs[orgId]!!.debates.any { it.title == "Mesa ilegítima" })

            val debateId = b.state.value.orgs[orgId]!!.debates.single().id
            val pdf = Crypto.randomBytes(600_000)
            b.post(orgId, debateId, "Propongo esto", listOf(LocalFile("propuesta.pdf", "application/pdf", pdf)))
            waitFor("A ve el mensaje de B") {
                a.state.value.orgs[orgId]!!.debates.single().posts.any { it.text == "Propongo esto" }
            }
            val ref = a.state.value.orgs[orgId]!!.debates.single().posts.single().files.single()
            waitFor("A recibe los trozos") { a.readFile(ref) != null }
            assertContentEquals(pdf, a.readFile(ref))

            // C retransmite el tangle pero no puede leer nada de la organización.
            waitFor("C tiene el tangle") { c.state.value.txCount >= a.state.value.txCount - 1 }
            assertTrue(c.state.value.orgs.isEmpty())

            // Expulsión con rotación de clave.
            a.removeMember(orgId, bId)
            waitFor("B ya no es miembro") { b.state.value.orgs[orgId]?.isMember(bId) == false }
            a.createDebate(orgId, "Mesa secreta", "")
            delay(3000)
            assertFalse(b.state.value.orgs[orgId]!!.debates.any { it.title == "Mesa secreta" })
            assertTrue(a.state.value.orgs[orgId]!!.debates.any { it.title == "Mesa secreta" })
        } finally {
            listOf(a, b, c).forEach { it.stop() }
            scope.cancel()
        }
    }
}
