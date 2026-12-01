package net.polis.core

/**
 * Cubo de fichas: permite ráfagas de [burst] y una media de [perSecond] por segundo.
 * Se usa por conexión para que un nodo malicioso no pueda saturar a otro.
 */
class RateLimiter(private val perSecond: Double, private val burst: Double) {
    private var tokens = burst
    private var last = nowMillis()

    fun tryTake(cost: Double = 1.0): Boolean {
        val now = nowMillis()
        tokens = minOf(burst, tokens + (now - last) / 1000.0 * perSecond)
        last = now
        if (tokens < cost) return false
        tokens -= cost
        return true
    }
}
