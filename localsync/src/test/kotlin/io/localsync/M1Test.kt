package io.localsync

import io.localsync.files.PendingStore
import io.localsync.net.PeerAddr
import io.localsync.net.RpcException
import io.localsync.send.IncomingMessage
import io.localsync.send.MsgPaths
import io.localsync.send.MsgReq
import io.localsync.net.wireGson
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class M1Test {
    private val clock = VClock()

    private fun bytes(n: Int, seed: Long = 7) = ByteArray(n).also { Random(seed).nextBytes(it) }

    private fun pairedFolders(): Pair<TestDevice, TestDevice> {
        val net = Net()
        val a = TestDevice("a", clock, net); val b = TestDevice("b", clock, net)
        pair(a, b)
        a.folder(); b.folder()
        return a to b
    }

    private fun restart(d: TestDevice): TestDevice {
        val n = TestDevice(d.name, clock, d.net, store = d.store)
        n.folder(reuse = d.dir)
        return n
    }

    // ---------------- 4.1 ----------------

    @Test
    fun pendingSurvivesRestart() {
        val (a, b) = pairedFolders()
        val big = bytes(4 * 1024 * 1024)
        b.write("p.bin", big)
        var gets = 0
        a.net.beforeRequest = { url, _ -> if (url.endsWith("/files/block") && ++gets == 13) throw java.io.IOException("killed") }
        runCatching { a.syncWith(b) }
        a.net.beforeRequest = null
        val pj = File(a.dir, ".localsync/${PendingStore.FILE}")
        assertTrue("pending.json written", pj.isFile)
        val saved = PendingStore(a.dir!!).load().getValue("p.bin")
        assertTrue("flushed ${saved.verified.size}", saved.verified.size >= PendingStore.FLUSH_EVERY)

        val a2 = restart(a)
        val need = a2.node.folders().getValue("f").needs()
        assertEquals(listOf("p.bin"), need.map { it.path })
        assertTrue("missing ${need[0].missing.size}", need[0].missing.size in 1..(16 - PendingStore.FLUSH_EVERY))

        val r = a2.node.syncWith(b.addr)
        assertArrayEquals(big, a2.read("p.bin"))
        assertTrue("re-pulled ${r.blocksIn}", r.blocksIn in 1..PendingStore.FLUSH_EVERY)
        assertFalse("pending.json cleared", pj.exists())
        assertFalse("A 的 pending.json 不该被同步到 B", File(b.dir, ".localsync/${PendingStore.FILE}").exists())
        val bMeta = File(b.dir, ".localsync").listFiles()?.map { it.name }.orEmpty()
        assertTrue("B 侧元数据目录只有自己的缓存: $bMeta", bMeta.all { it.startsWith("scan-cache") || it.startsWith(".tmp") })
        assertTrue("p.bin 已在 B 侧落地", File(b.dir, "p.bin").isFile)
    }

    @Test
    fun corruptPendingFileIsIgnored() {
        val (a, b) = pairedFolders()
        File(a.dir, ".localsync").mkdirs()
        File(a.dir, ".localsync/${PendingStore.FILE}").writeText("{not json")
        val a2 = restart(a)
        assertTrue(a2.node.folders().getValue("f").needs().isEmpty())
        b.write("x.txt", "hello".toByteArray())
        a2.node.syncWith(b.addr)
        assertEquals("hello", String(a2.read("x.txt")!!))
    }

    // ---------------- 4.2 ----------------

    private fun tmpFile(name: String, data: ByteArray): File =
        File(TempDirs.dir("src"), name).apply { writeBytes(data) }

    @Test
    fun pendingOfferDoesNotBlockOtherPeers() {
        val net = Net()
        val a = TestDevice("a", clock, net); val b = TestDevice("b", clock, net); val c = TestDevice("c", clock, net)
        pair(a, c)
        a.node.inbox = TempDirs.dir("inbox")
        b.node.quickSendPollMs = 20
        val held = AtomicReference<(Boolean) -> Unit>()
        val asked = CountDownLatch(1)
        a.node.onIncomingOfferAsync = { _, answer -> held.set(answer); asked.countDown() }

        val data = bytes(300_000)
        val result = AtomicReference<Any>()
        val t = Thread { result.set(runCatching { b.node.sendFiles(PeerAddr("http://a", a.node.deviceId), listOf(tmpFile("x.jpg", data))) }) }
        t.start()
        assertTrue(asked.await(5, TimeUnit.SECONDS))
        c.put(Note("1", "from c"))
        val rep = c.syncWith(a)
        assertEquals("from c", a.table["1"]?.title)
        assertTrue(rep.pushed >= 1)
        Thread.sleep(100)
        assertTrue(t.isAlive)
        held.get()(true)
        t.join(5000)
        @Suppress("UNCHECKED_CAST")
        val r = (result.get() as Result<io.localsync.send.QuickSender.Result>).getOrThrow()
        assertTrue(r.accepted)
        assertArrayEquals(data, File(a.node.inbox, "x.jpg").readBytes())
    }

    @Test
    fun repeatedPrepareIsIdempotentAndRejectWorks() {
        val net = Net()
        val a = TestDevice("a", clock, net); val b = TestDevice("b", clock, net)
        a.node.inbox = TempDirs.dir("inbox")
        b.node.quickSendPollMs = 10
        var calls = 0
        a.node.onIncomingOfferAsync = { _, answer ->
            calls++
            Thread { Thread.sleep(80); answer(false); answer(true) }.start()
        }
        val r = b.node.sendFiles(PeerAddr("http://a", a.node.deviceId), listOf(tmpFile("y.bin", bytes(1000))))
        assertFalse(r.accepted)
        assertEquals("one offer per send, however many retries", 1, calls)
        assertTrue(net.log.count { it.first.endsWith("/send/prepare") } > 1)
    }

    // ---------------- 4.3 ----------------

    @Test
    fun textReachesPairedPeer() {
        val net = Net()
        val a = TestDevice("a", clock, net); val b = TestDevice("b", clock, net)
        pair(a, b)
        val got = CopyOnWriteArrayList<IncomingMessage>()
        b.node.onMessage = { got += it }
        val r = a.node.sendText(b.addr, "验证码 123456")
        assertTrue(r.delivered); assertFalse(r.viaFile)
        a.node.sendText(b.addr, "验证码 123456", msgId = r.msgId)
        assertEquals(1, got.size)
        assertEquals("验证码 123456", got[0].text)
        assertEquals(a.node.deviceId, got[0].senderId)
        assertEquals("a", got[0].senderName)
        assertEquals("text", got[0].type)
        a.node.sendText(b.addr, "https://example.com", type = "link")
        assertEquals("link", got[1].type)
    }

    @Test
    fun longTextFallsBackToFileChannel() {
        val net = Net()
        val a = TestDevice("a", clock, net); val b = TestDevice("b", clock, net)
        pair(a, b)
        b.node.inbox = TempDirs.dir("inbox")
        b.node.onIncomingOffer = { it.isText && it.paired }
        val got = CopyOnWriteArrayList<IncomingMessage>()
        b.node.onMessage = { got += it }
        val long = "长文本。".repeat(30_000) // > 64 KiB
        val r = a.node.sendText(b.addr, long)
        assertTrue(r.delivered); assertTrue(r.viaFile)
        assertEquals(1, got.size)
        assertEquals("file-text", got[0].type)
        assertEquals(long, got[0].text)
        assertTrue(File(got[0].path!!).isFile)
    }

    @Test
    fun unpairedCannotUseMessageRoute() {
        val net = Net()
        val a = TestDevice("a", clock, net); val b = TestDevice("b", clock, net)
        val pub = io.localsync.crypto.Bytes.unb64(b.node.identity.publicB64)
        val qs = a.node.rpcClient.newQuickSendKey(pub)
        val body = wireGson.toJson(MsgReq("m1", "text", "hi", "a", 1)).toByteArray()
        try {
            a.node.rpcClient.callQuickSend(PeerAddr("http://b", b.node.deviceId), pub, MsgPaths.MSG, body, qs)
            fail()
        } catch (e: RpcException) { assertEquals(401, e.code) }
    }

    @Test
    fun unpairedTextGoesThroughConfirmedFileChannel() {
        val net = Net()
        val a = TestDevice("a", clock, net); val b = TestDevice("b", clock, net)
        b.node.inbox = TempDirs.dir("inbox")
        var offered: io.localsync.send.IncomingOffer? = null
        b.node.onIncomingOffer = { offered = it; true }
        val got = CopyOnWriteArrayList<IncomingMessage>()
        b.node.onMessage = { got += it }
        val r = a.node.sendText(PeerAddr("http://b", b.node.deviceId), "hello there")
        assertTrue(r.delivered); assertTrue(r.viaFile)
        assertTrue(offered!!.isText); assertFalse(offered!!.paired)
        assertEquals("hello there", got.single().text)
    }
}
