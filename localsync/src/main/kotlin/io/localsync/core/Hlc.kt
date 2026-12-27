package io.localsync.core

data class Hlc(val wall: Long, val counter: Int, val node: String) : Comparable<Hlc> {

    override fun compareTo(other: Hlc): Int {
        if (wall != other.wall) return wall.compareTo(other.wall)
        if (counter != other.counter) return counter.compareTo(other.counter)
        return node.compareTo(other.node)
    }

    fun encode(): String = String.format("%016x%08x@%s", wall, counter, node)

    override fun toString(): String = encode()

    companion object {
        fun decode(s: String): Hlc {
            val at = s.indexOf('@')
            require(at == 24) { "bad hlc: $s" }
            return Hlc(
                s.substring(0, 16).toLong(16),
                s.substring(16, 24).toLong(16).toInt(),
                s.substring(25)
            )
        }

        fun cmp(a: String?, b: String?): Int = when {
            a == null && b == null -> 0
            a == null -> -1
            b == null -> 1
            else -> a.compareTo(b)
        }

        fun max(a: String?, b: String?): String? = if (cmp(a, b) >= 0) a else b

        fun satAdd(a: Long, b: Long): Long {
            val r = a + b
            return if (((a xor r) and (b xor r)) < 0) (if (b > 0) Long.MAX_VALUE else Long.MIN_VALUE) else r
        }
    }
}

class HlcClock(
    private val node: String,
    initial: Hlc? = null,
    private val now: () -> Long = System::currentTimeMillis,
    private val maxForwardDriftMs: Long = 24L * 3600 * 1000
) {
    private var last: Hlc = initial ?: Hlc(0, 0, node)

    @Synchronized
    fun tick(): Hlc {
        val pt = now()
        last = if (pt > last.wall) Hlc(pt, 0, node) else bump(last.wall, last.counter)
        return last
    }

    private fun bump(wall: Long, counter: Int): Hlc =
        if (counter == Int.MAX_VALUE) Hlc(Hlc.satAdd(wall, 1), 0, node) else Hlc(wall, counter + 1, node)

    fun isTooFarAhead(remote: Hlc): Boolean = Hlc.satAdd(now(), maxForwardDriftMs) < remote.wall

    @Synchronized
    fun receive(remote: Hlc): Boolean {
        val pt = now()
        if (isTooFarAhead(remote)) return false
        val wall = maxOf(pt, last.wall, remote.wall)
        last = when {
            wall == last.wall && wall == remote.wall -> bump(wall, maxOf(last.counter, remote.counter))
            wall == last.wall -> bump(wall, last.counter)
            wall == remote.wall -> bump(wall, remote.counter)
            else -> Hlc(wall, 0, node)
        }
        return true
    }

    @Synchronized
    fun current(): Hlc = last
}
