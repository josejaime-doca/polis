package net.polis.core

import org.bouncycastle.crypto.ec.CustomNamedCurves
import org.bouncycastle.math.ec.ECAlgorithms
import org.bouncycastle.math.ec.ECPoint
import org.bouncycastle.util.BigIntegers
import java.math.BigInteger

actual object Ring {
    private val params = CustomNamedCurves.getByName("secp256r1")
    private val curve = params.curve
    private val G: ECPoint = params.g
    private val n: BigInteger = params.n

    private fun randScalar(): BigInteger {
        while (true) {
            val k = BigInteger(1, Crypto.randomBytes(32))
            if (k.signum() > 0 && k < n) return k
        }
    }

    private fun enc(p: ECPoint) = p.normalize().getEncoded(true)
    private fun scalar(b: BigInteger) = BigIntegers.asUnsignedByteArray(32, b)

    private fun hashToScalar(vararg parts: ByteArray): BigInteger {
        var data = ByteArray(0)
        for (p in parts) data += p
        return BigInteger(1, Crypto.sha256(data)).mod(n)
    }

    /** Punto con logaritmo discreto desconocido, derivado del contexto (prueba e incremento). */
    private fun hashToPoint(data: ByteArray): ECPoint {
        var ctr = 0
        while (true) {
            val x = Crypto.sha256(byteArrayOf((ctr ushr 8).toByte(), ctr.toByte()) + data)
            val p = runCatching { curve.decodePoint(byteArrayOf(0x02) + x) }.getOrNull()
            if (p != null && p.isValid && !p.isInfinity) return p
            ctr++
        }
    }

    private fun ringHash(ring: List<ByteArray>, context: ByteArray): ByteArray {
        var data = context
        for (k in ring) data += k
        return Crypto.sha256(data)
    }

    actual fun keyPair(): KeyPair {
        val x = randScalar()
        return KeyPair(scalar(x), enc(G.multiply(x)))
    }

    actual fun keyImage(privateKey: ByteArray, ring: List<ByteArray>, context: ByteArray): String {
        val h = hashToPoint(ringHash(ring, context))
        return enc(h.multiply(BigInteger(1, privateKey))).b64()
    }

    actual fun sign(message: ByteArray, ring: List<ByteArray>, index: Int, privateKey: ByteArray, context: ByteArray): RingSignature {
        val size = ring.size
        require(index in 0 until size)
        val pts = ring.map { curve.decodePoint(it) }
        val rh = ringHash(ring, context)
        val h = hashToPoint(rh)
        val x = BigInteger(1, privateKey)
        require(enc(G.multiply(x)).contentEquals(enc(pts[index]))) { "La clave no pertenece al anillo" }
        val image = h.multiply(x).normalize()
        val imageBytes = enc(image)
        val c = arrayOfNulls<BigInteger>(size)
        val s = arrayOfNulls<BigInteger>(size)
        val u = randScalar()
        c[(index + 1) % size] = hashToScalar(rh, imageBytes, message, enc(G.multiply(u)), enc(h.multiply(u)))
        var i = (index + 1) % size
        while (i != index) {
            val si = randScalar()
            s[i] = si
            val l = ECAlgorithms.sumOfTwoMultiplies(G, si, pts[i], c[i])
            val r = ECAlgorithms.sumOfTwoMultiplies(h, si, image, c[i])
            c[(i + 1) % size] = hashToScalar(rh, imageBytes, message, enc(l), enc(r))
            i = (i + 1) % size
        }
        s[index] = u.subtract(x.multiply(c[index])).mod(n)
        return RingSignature(scalar(c[0]!!).b64(), s.map { scalar(it!!).b64() }, imageBytes.b64())
    }

    actual fun verify(message: ByteArray, ring: List<ByteArray>, sig: RingSignature, context: ByteArray): Boolean = verifyInner(message, ring, sig, context)

    private fun verifyInner(message: ByteArray, ring: List<ByteArray>, sig: RingSignature, context: ByteArray): Boolean { return try {
        if (ring.isEmpty() || sig.s.size != ring.size) false else {
            val pts = ring.map { curve.decodePoint(it) }
            val rh = ringHash(ring, context)
            val h = hashToPoint(rh)
            val imageBytes = sig.keyImage.unb64()
            val image = curve.decodePoint(imageBytes)
            if (image.isInfinity || !image.isValid) false else {
                val c0 = BigInteger(1, sig.c0.unb64())
                var c = c0
                for (i in ring.indices) {
                    val si = BigInteger(1, sig.s[i].unb64())
                    if (si >= n || c >= n) return false
                    val l = ECAlgorithms.sumOfTwoMultiplies(G, si, pts[i], c)
                    val r = ECAlgorithms.sumOfTwoMultiplies(h, si, image, c)
                    c = hashToScalar(rh, imageBytes, message, enc(l), enc(r))
                }
                c == c0
            }
        }
    } catch (_: Exception) {
        false
    } }
}
