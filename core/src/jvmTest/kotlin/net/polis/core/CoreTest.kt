package net.polis.core

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CoreTest {
    private fun boxKeys(): BoxKeys {
        val x = Crypto.x25519KeyPair()
        val k = Crypto.mlkemKeyPair()
        return BoxKeys(x, k.private, k.public)
    }

    @Test
    fun hybridSealedBoxRoundTrip() {
        val me = boxKeys()
        val box = SealedBox.seal(BoxPub(me.x25519.public, me.kemPub), "hola".utf8())
        assertEquals("hola", SealedBox.open(me, box)!!.decodeToString())
        assertNull(SealedBox.open(boxKeys(), box))
        // Con la clave X25519 correcta pero sin la ML-KEM correcta no se abre: hace falta romper ambas.
        val other = boxKeys()
        assertNull(SealedBox.open(BoxKeys(me.x25519, other.kemPriv, other.kemPub), box))
        box[box.size - 1] = (box[box.size - 1].toInt() xor 1).toByte()
        assertNull(SealedBox.open(me, box))
    }

    @Test
    fun mlkemMatchesOnlyItsOwnKey() {
        val a = Crypto.mlkemKeyPair()
        val b = Crypto.mlkemKeyPair()
        assertTrue(mlkemMatches(a.private, a.public))
        assertFalse(mlkemMatches(b.private, a.public))
        assertEquals(1184, a.public.size)
    }

    @Test
    fun txSignatureAndPow() {
        val kp = Crypto.ed25519KeyPair()
        val tx = Tx.create(kp, emptyList(), TxKind.USER, """{"handle":"ana","boxPub":""}""")
        assertTrue(tx.isStructurallyValid())
        assertFalse(tx.copy(body = """{"handle":"eva","boxPub":""}""").isStructurallyValid())
        // Cambiar el tipo a uno más barato invalida la prueba de trabajo o la firma.
        assertFalse(tx.copy(kind = TxKind.MSG).isStructurallyValid())
        assertFalse(tx.copy(nonce = tx.nonce + 1).isStructurallyValid())
        assertFalse(tx.copy(v = 1).isStructurallyValid())
        val parsed = Tx.parse(tx.wire())!!
        assertEquals(tx.id(), parsed.id())
    }

    @Test
    fun tangleOrdersParentsFirstAndWaitsForMissing() {
        val kp = Crypto.ed25519KeyPair()
        val a = Tx.create(kp, emptyList(), TxKind.MSG, "{}")
        val b = Tx.create(kp, listOf(a.id()), TxKind.MSG, "{}")
        val c = Tx.create(kp, listOf(a.id(), b.id()), TxKind.MSG, "{}")
        val t = Tangle()
        assertTrue(t.add(c) is Tangle.AddResult.MissingParents)
        assertTrue(t.add(b) is Tangle.AddResult.MissingParents)
        val r = t.add(a)
        assertTrue(r is Tangle.AddResult.Added && r.ids.size == 3)
        assertEquals(listOf(a.id(), b.id(), c.id()), t.ordered().map { it.first })
        assertEquals(listOf(c.id()), t.tips())
    }

    @Test
    fun chunksRoundTripAndTamperDetection() {
        val data = Crypto.randomBytes(Chunks.CHUNK_SIZE * 2 + 1234)
        val enc = Chunks.encrypt("doc.pdf", "application/pdf", data)
        assertEquals(3, enc.chunks.size)
        val map = enc.chunks.toMap().toMutableMap()
        assertContentEquals(data, Chunks.decrypt(enc.ref) { map[it] })
        val first = enc.chunks.first().first
        map[first] = map[first]!!.copyOf().also { it[10] = (it[10].toInt() xor 1).toByte() }
        assertNull(Chunks.decrypt(enc.ref) { map[it] })
        assertFalse(Chunks.isValidChunk(first, map[first]!!))
    }

    @Test
    fun documentLimitIsEnforced() {
        val big = ByteArray((Chunks.Kind.DOCUMENT.maxBytes + 1).toInt())
        assertTrue(runCatching { Chunks.encrypt("x.pdf", "application/pdf", big) }.isFailure)
    }

    @Test
    fun inviteCodeRoundTrip() {
        val code = InviteCode("ab".repeat(16), "partido", "pub", "kem", listOf("192.168.1.2:47470")).encode()
        assertEquals("partido", InviteCode.decode(code)!!.name)
        assertNotNull(PeerAddress.parse("[2001:db8::1]:47470"))
        assertEquals(47470, PeerAddress.parse("10.0.0.1:47470")!!.port)
    }
}
