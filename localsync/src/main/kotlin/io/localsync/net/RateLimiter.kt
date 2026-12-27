package io.localsync.net

class RateLimiter(
    private val perMinute: Int = 60,
    private val burst: Int = 10,
    private val now: () -> Long = System::currentTimeMillis,
    private val maxKeys: Int = 4096
) {
    private class Bucket(var tokens: Double, var at: Long)

    private val buckets = HashMap<String, Bucket>()
    private val msPerToken = 60_000.0 / perMinute

    @Synchronized
    fun tryAcquire(key: String): Long {
        val t = now()
        if (buckets.size >= maxKeys) evict(t)
        val b = buckets.getOrPut(key) { Bucket(burst.toDouble(), t) }
        b.tokens = minOf(burst.toDouble(), b.tokens + (t - b.at) / msPerToken)
        b.at = t
        if (b.tokens >= 1.0) { b.tokens -= 1.0; return 0 }
        return maxOf(1000L, ((1.0 - b.tokens) * msPerToken).toLong())
    }

    private fun evict(t: Long) {
        buckets.entries.removeIf { (_, b) -> b.tokens + (t - b.at) / msPerToken >= burst }
        if (buckets.size >= maxKeys) buckets.clear()
    }
}

class FailureLock(
    private val maxFailures: Int = 5,
    private val windowMs: Long = 10 * 60_000L,
    private val lockMs: Long = 10 * 60_000L,
    private val now: () -> Long = System::currentTimeMillis
) {
    private class State(var count: Int, var first: Long, var lockedUntil: Long)
    private val map = HashMap<String, State>()

    @Synchronized
    fun isLocked(key: String): Boolean {
        val s = map[key] ?: return false
        if (s.lockedUntil > now()) return true
        if (s.lockedUntil != 0L) map.remove(key)
        return false
    }

    @Synchronized
    fun fail(key: String): Boolean {
        val t = now()
        if (map.size > 4096) map.entries.removeIf { (_, s) -> s.lockedUntil < t && t - s.first > windowMs }
        val s = map.getOrPut(key) { State(0, t, 0) }
        if (t - s.first > windowMs) { s.count = 0; s.first = t }
        s.count++
        if (s.count >= maxFailures) { s.lockedUntil = t + lockMs; return true }
        return false
    }

    @Synchronized
    fun succeed(key: String) { map.remove(key) }
}

class Throttle(rateBps: Long = 0) {
    @Volatile
    var rateBps: Long = rateBps
        set(v) { field = v; synchronized(this) { avail = 0.0; last = System.nanoTime() } }

    private var avail = 0.0
    private var last = System.nanoTime()

    fun acquire(bytes: Int) {
        val rate = rateBps
        if (rate <= 0 || bytes <= 0) return
        val waitNs: Long
        synchronized(this) {
            val t = System.nanoTime()
            val cap = maxOf(rate / 4.0, 64.0 * 1024)
            avail = minOf(cap, avail + (t - last) / 1e9 * rate)
            last = t
            avail -= bytes
            waitNs = if (avail < 0) (-avail / rate * 1e9).toLong() else 0L
        }
        if (waitNs > 0) Thread.sleep(waitNs / 1_000_000, (waitNs % 1_000_000).toInt())
    }
}
