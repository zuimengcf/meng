package io.localsync

import io.localsync.core.ConflictPolicy
import io.localsync.core.Hlc
import io.localsync.core.HlcClock
import io.localsync.core.IncrementalCollection
import io.localsync.core.Units
import io.localsync.crypto.SimpleKeyRing
import io.localsync.net.RpcException
import com.google.gson.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Random

class SyncEngineTest {

    private val clock = VClock()
    private fun advance(ms: Long = 1) = clock.advance(ms)

    private fun mesh(vararg names: String, policy: ConflictPolicy = ConflictPolicy.DELETE_WINS): Map<String, TestDevice> {
        val net = Net()
        val ds = names.associateWith { TestDevice(it, clock, net, policy) }
        pairAll(ds.values)
        return ds
    }

    private fun assertSame(ds: Collection<TestDevice>) {
        val first = ds.first().table.mapValues { it.value.copy(localOnly = null) }
        ds.forEach { d -> assertEquals("device ${d.name}", first, d.table.mapValues { it.value.copy(localOnly = null) }) }
    }

    private fun expectRpc(code: Int, block: () -> Unit) {
        try {
            block(); fail("expected HTTP $code")
        } catch (e: RpcException) {
            assertEquals(e.message, code, e.code)
        }
    }


    @Test
    fun createUpdateDeletePropagate() {
        val ds = mesh("a", "b"); val a = ds.getValue("a"); val b = ds.getValue("b")
        a.put(Note("1", "hello", "world"))
        advance(); a.syncWith(b)
        assertEquals("hello", b.table["1"]?.title)
        advance(); b.edit("1") { title = "hi" }
        advance(); b.syncWith(a)
        assertEquals("hi", a.table["1"]?.title)
        advance(); a.del("1")
        advance(); b.syncWith(a)
        assertNull(b.table["1"])
        assertSame(ds.values)
    }

    @Test
    fun fieldLevelMerge() {
        val ds = mesh("a", "b"); val a = ds.getValue("a"); val b = ds.getValue("b")
        a.put(Note("1", "t", "b"))
        advance(); a.syncWith(b)
        advance(); a.edit("1") { title = "A-title" }
        advance(); b.edit("1") { body = "B-body" }
        advance(); a.syncWith(b)
        assertEquals(Note("1", "A-title", "B-body"), a.table["1"])
        assertSame(ds.values)
    }

    @Test
    fun groupedUnitIsAtomic() {
        val ds = mesh("a", "b"); val a = ds.getValue("a"); val b = ds.getValue("b")
        a.put(Note("1", pos = 0, chapter = 0))
        advance(); a.syncWith(b)
        advance(); a.edit("1") { pos = 100 }; a.engine.scan()
        advance(); b.edit("1") { chapter = 5; pos = 7 }; b.engine.scan()
        advance(); a.syncWith(b)
        assertEquals(5, a.table["1"]!!.chapter)
        assertEquals(7, a.table["1"]!!.pos)
        assertSame(ds.values)
    }

    @Test
    fun excludedFieldStaysLocal() {
        val ds = mesh("a", "b"); val a = ds.getValue("a"); val b = ds.getValue("b")
        a.put(Note("1", "x", localOnly = "A"))
        b.put(Note("1", "x", localOnly = "B"))
        advance(); a.syncWith(b)
        advance(); a.edit("1") { title = "y" }
        advance(); a.syncWith(b)
        assertEquals("y", b.table["1"]!!.title)
        assertEquals("B", b.table["1"]!!.localOnly)
    }

    @Test
    fun deleteWinsOverConcurrentEdit_butRecreateRevives() {
        val ds = mesh("a", "b"); val a = ds.getValue("a"); val b = ds.getValue("b")
        a.put(Note("1", "t"))
        advance(); a.syncWith(b)
        advance(); a.del("1")
        advance(); b.edit("1") { title = "edited later" }
        advance(); a.syncWith(b)
        assertNull(a.table["1"]); assertNull(b.table["1"])
        advance(); b.put(Note("1", "re-added"))
        advance(); b.syncWith(a)
        assertEquals("re-added", a.table["1"]?.title)
        assertSame(ds.values)
    }

    @Test
    fun updateRevivesPolicy() {
        val ds = mesh("a", "b", policy = ConflictPolicy.UPDATE_REVIVES); val a = ds.getValue("a"); val b = ds.getValue("b")
        a.put(Note("1", "t", "body"))
        advance(); a.syncWith(b)
        advance(); a.del("1"); a.engine.scan()
        advance(); b.edit("1") { title = "keep me" }; b.engine.scan()
        advance(); a.syncWith(b)
        assertEquals("keep me", a.table["1"]?.title)
        assertEquals("body", a.table["1"]?.body)
        assertSame(ds.values)
    }

    @Test
    fun relayThroughMiddleDevice() {
        val net = Net()
        val a = TestDevice("a", clock, net); val b = TestDevice("b", clock, net); val c = TestDevice("c", clock, net)
        pair(a, b); pair(b, c)
        a.put(Note("1", "from a"))
        advance(); a.syncWith(b)
        advance(); c.syncWith(b)
        assertEquals("from a", c.table["1"]?.title)
        advance(); c.del("1")
        advance(); c.syncWith(b)
        advance(); b.syncWith(a)
        assertNull(a.table["1"])
    }

    @Test
    fun noEchoAfterSync() {
        val ds = mesh("a", "b")
        ds.getValue("a").put(Note("1", "x"))
        advance(); ds.getValue("a").syncWith(ds.getValue("b"))
        assertEquals(0, ds.getValue("b").engine.scan().opCount)
        assertEquals(0, ds.getValue("a").engine.scan().opCount)
    }

    @Test
    fun refusedRecordBecomesShadowAndIsNotDeletedElsewhere() {
        val ds = mesh("a", "b"); val a = ds.getValue("a"); val b = ds.getValue("b")
        b.refuse += "1"
        a.put(Note("1", "x"))
        advance(); a.syncWith(b)
        assertNull(b.table["1"])
        advance(); b.syncWith(a)
        assertEquals("x", a.table["1"]?.title)
        b.refuse.clear()
        advance(); b.engine.scan()
        assertEquals("x", b.table["1"]?.title)
    }

    @Test
    fun disabledCollectionMaterializesOnEnable() {
        val ds = mesh("a", "b"); val a = ds.getValue("a"); val b = ds.getValue("b")
        b.engine.setEnabled(emptySet())
        a.put(Note("1", "x"))
        advance(); a.syncWith(b)
        assertNull(b.table["1"])
        b.engine.setEnabled(setOf("notes"))
        advance(); b.engine.scan()
        assertEquals("x", b.table["1"]?.title)
    }

    @Test
    fun compactionKeepsLogSmall() {
        val ds = mesh("a", "b"); val a = ds.getValue("a")
        a.put(Note("1", "x"))
        repeat(50) { i -> advance(); a.edit("1") { pos = i; chapter = i }; a.engine.scan() }
        assertTrue("ops=${a.engine.opCount()}", a.engine.opCount() <= 2)
        advance(); a.syncWith(ds.getValue("b"))
        assertEquals(49, ds.getValue("b").table["1"]!!.pos)
    }

    @Test
    fun interruptedSyncResumes() {
        val net = Net()
        val a = TestDevice("a", clock, net); val b = TestDevice("b", clock, net)
        pair(a, b)
        repeat(700) { a.put(Note("$it", "n$it")) }
        advance()
        var calls = 0
        net.beforeRequest = { _, _ -> if (++calls == 4) throw java.io.IOException("drop") }
        runCatching { a.syncWith(b) }
        net.beforeRequest = null
        advance(); a.syncWith(b)
        assertSame(listOf(a, b))
    }

    @Test
    fun randomizedConvergence() {
        repeat(30) { round ->
            val rnd = Random(round.toLong())
            val names = arrayOf("a", "b", "c", "d")
            val policy = if (round % 2 == 0) ConflictPolicy.DELETE_WINS else ConflictPolicy.UPDATE_REVIVES
            val ds = mesh(*names, policy = policy)
            repeat(300) {
                advance(rnd.nextInt(5).toLong())
                val d = ds.getValue(names[rnd.nextInt(names.size)])
                val id = rnd.nextInt(8).toString()
                when (rnd.nextInt(10)) {
                    0, 1 -> d.put(Note(id, "t${rnd.nextInt(100)}", "b${rnd.nextInt(100)}"))
                    2, 3 -> d.edit(id) { title = "e${rnd.nextInt(100)}" }
                    4 -> d.edit(id) { body = null }
                    5 -> d.edit(id) { pos = rnd.nextInt(1000); chapter = rnd.nextInt(10) }
                    6 -> d.del(id)
                    7 -> d.engine.scan()
                    else -> {
                        val from = names[rnd.nextInt(names.size)]
                        val to = names[rnd.nextInt(names.size)]
                        if (from != to) ds.getValue(from).syncWith(ds.getValue(to))
                    }
                }
            }
            repeat(2) {
                for (x in names) for (y in names) if (x != y) { advance(); ds.getValue(x).syncWith(ds.getValue(y)) }
            }
            assertSame(ds.values)
            ds.values.forEach { assertEquals(0, it.engine.scan().opCount) }
        }
    }


    @Test
    fun clockDriftRejectsWholeBatch() {
        val net = Net()
        val a = TestDevice("a", clock, net)
        val skewed = VClock(clock.t + 3L * 24 * 3600 * 1000)
        val b = TestDevice("b", skewed, net, ownClock = { skewed.t + (clock.t - 1_700_000_000_000L) })
        pair(a, b)
        b.put(Note("1", "from the future")); b.put(Note("2", "also"))
        b.engine.scan()
        val before = a.engine.versionVector()
        expectRpc(409) { b.syncWith(a) }
        try { a.syncWith(b); fail() } catch (e: io.localsync.core.ClockDriftException) { }
        assertTrue(a.table.isEmpty())
        assertEquals(before, a.engine.versionVector())
        assertEquals(0, a.engine.opCount())
    }

    @Test
    fun hlcSaturates() {
        val c = HlcClock("n", Hlc(1000, Int.MAX_VALUE, "n"), { 1000L })
        val h = c.tick()
        assertEquals(1001L, h.wall); assertEquals(0, h.counter)
        assertEquals(Long.MAX_VALUE, Hlc.satAdd(Long.MAX_VALUE - 1, 10))
        val c2 = HlcClock("n", Hlc(Long.MAX_VALUE, Int.MAX_VALUE, "n"), { 0L }, Long.MAX_VALUE)
        assertEquals(Long.MAX_VALUE, c2.tick().wall)
        assertFalse(HlcClock("n", null, { Long.MAX_VALUE - 5 }).isTooFarAhead(Hlc(Long.MAX_VALUE, 0, "x")))
    }


    @Test
    fun unpairedDeviceIsRejected() {
        val net = Net()
        val a = TestDevice("a", clock, net); val b = TestDevice("b", clock, net)
        expectRpc(401) { a.syncWith(b) }
        try { SimpleKeyRing(a.node.identity, "x", groupPassword = ""); fail() } catch (e: IllegalArgumentException) { }
        val r = b.node.handle("POST", "/localsync/hello", "{}".toByteArray())
        assertEquals(400, r.code)
    }

    @Test
    fun groupPasswordMode() {
        val net = Net()
        val a = TestDevice("a", clock, net, groupPassword = "s1")
        val b = TestDevice("b", clock, net, groupPassword = "s1")
        val c = TestDevice("c", clock, net, groupPassword = "wrong")
        a.put(Note("1", "x"))
        advance(); a.syncWith(b)
        assertEquals("x", b.table["1"]?.title)
        expectRpc(401) { c.syncWith(b) }
    }

    @Test
    fun tamperedOrReplayedMessagesRejected() {
        val ds = mesh("a", "b"); val a = ds.getValue("a"); val b = ds.getValue("b")
        val net = a.net
        net.interceptor = { _, _, resp -> if (resp.first == 200) resp.first to resp.second.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() } else resp }
        expectRpc(502) { a.syncWith(b) }
        net.interceptor = null
        a.put(Note("1", "x")); a.engine.scan()
        net.log.clear()
        a.syncWith(b)
        val (url, body) = net.log.first { it.first.endsWith("/localsync/push") }
        val r = b.node.handle("POST", "/localsync/push", body!!)
        assertEquals(409, r.code)
        val pull = net.log.first { it.first.endsWith("/localsync/pull") }.second!!
        assertEquals(400, b.node.handle("POST", "/localsync/push", pull).code)
        advance(10 * 60_000)
        assertEquals(401, b.node.handle("POST", url.substringAfter("http://b"), body).code)
    }

    @Test
    fun responseMustComeFromTargetPeer() {
        val ds = mesh("a", "b", "c"); val a = ds.getValue("a")
        val net = a.net
        val c = ds.getValue("c")
        val r = c.node.handle("POST", "/localsync/hello",
            a.node.rpcClient.let { _ -> ByteArray(0) })
        assertEquals(400, r.code)
        net.nodes["b"] = c.node
        expectRpc(400) { a.syncWith(ds.getValue("b")) }
    }


    @Test
    fun versionVectorOnlyAdvancesWithAppliedOps() {
        val ds = mesh("a", "b", "c"); val a = ds.getValue("a"); val b = ds.getValue("b"); val c = ds.getValue("c")
        c.put(Note("c1", "c")); advance(); c.syncWith(a)
        a.put(Note("a1", "a")); advance()
        a.syncWith(b)
        val vb = b.engine.versionVector()
        assertEquals(a.engine.versionVector()[a.node.deviceId], vb[a.node.deviceId])
        assertEquals(c.engine.versionVector()[c.node.deviceId], vb[c.node.deviceId])
        b.engine.recordPeerAck(a.node.deviceId, mapOf("ghost" to 99L))
        assertNull(b.engine.versionVector()["ghost"])
    }


    @Test
    fun tombstonesCollectedAfterAllPeersAck() {
        val ds = mesh("a", "b", "c"); val a = ds.getValue("a"); val b = ds.getValue("b"); val c = ds.getValue("c")
        a.put(Note("1", "x")); a.put(Note("2", "keep"))
        advance(); a.syncWith(b); a.syncWith(c)
        advance(); a.del("1")
        advance(); a.syncWith(b)
        advance(40L * 24 * 3600 * 1000)
        assertEquals(0, a.node.collectGarbage().purged)
        assertEquals("x", c.table["1"]?.title)
        advance(); c.syncWith(b)
        assertNull(c.table["1"])
        for (x in ds.values) for (y in ds.values) if (x !== y) { advance(); x.syncWith(y) }
        advance(40L * 24 * 3600 * 1000)
        ds.values.forEach { assertEquals("${it.name}", 1, it.node.collectGarbage().purged) }
        ds.values.forEach { assertNull(it.store.getState("notes", "1")) }
        for (x in ds.values) for (y in ds.values) if (x !== y) { advance(); x.syncWith(y) }
        ds.values.forEach { assertNull(it.table["1"]); assertEquals("keep", it.table["2"]?.title) }
    }

    @Test
    fun tombstoneNotCollectedBeforeMinAge() {
        val ds = mesh("a", "b"); val a = ds.getValue("a"); val b = ds.getValue("b")
        a.put(Note("1", "x")); advance(); a.syncWith(b)
        a.del("1"); advance(); a.syncWith(b); b.syncWith(a)
        assertEquals(0, a.node.collectGarbage().purged)
    }


    class TokenColl : IncrementalCollection {
        val data = HashMap<String, Pair<String, Int>>() // key -> (value, version)
        var loads = 0
        override val name = "inc"
        override fun tokens() = data.mapValues { it.value.second.toString() }
        override fun load(keys: Collection<String>): Map<String, Units> {
            loads += keys.size
            return keys.mapNotNull { k -> data[k]?.let { k to mapOf<String, com.google.gson.JsonElement>("v" to JsonPrimitive(it.first)) } }.toMap()
        }
        override fun upsert(key: String, units: Units): Boolean {
            data[key] = units["v"]!!.asString to ((data[key]?.second ?: 0) + 1); return true
        }
        override fun delete(key: String) { data.remove(key) }
    }

    @Test
    fun incrementalScanOnlyLoadsChangedRecords() {
        val ds = mesh("a", "b"); val a = ds.getValue("a"); val b = ds.getValue("b")
        val ca = TokenColl(); val cb = TokenColl()
        a.node.registerCollection(ca); b.node.registerCollection(cb)
        repeat(1000) { ca.data["k$it"] = "v$it" to 1 }
        val first = a.engine.scan(listOf("inc"))
        assertEquals(1000, first.created)
        ca.data["k5"] = "changed" to 2; ca.data["k6"] = "changed" to 2; ca.data.remove("k7")
        val r = a.engine.scan(listOf("inc"))
        assertEquals(2, r.loaded); assertEquals(2, r.updated); assertEquals(1, r.deleted)
        assertEquals(0, a.engine.scan(listOf("inc")).loaded)
        a.engine.markDirty("inc", listOf("k9"))
        assertEquals(1, a.engine.scan(listOf("inc")).loaded)
        advance(); a.syncWith(b)
        assertEquals(999, cb.data.size); assertEquals("changed", cb.data["k5"]?.first)
        b.engine.scan(listOf("inc"))
        assertEquals(0, b.engine.scan(listOf("inc")).loaded)
    }
}
