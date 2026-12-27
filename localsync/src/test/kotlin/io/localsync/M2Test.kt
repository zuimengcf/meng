package io.localsync

import io.localsync.core.InMemorySyncStore
import io.localsync.net.MiniHttpServer
import io.localsync.net.PeerAddr
import io.localsync.net.PooledTransport
import io.localsync.net.RpcResponse
import io.localsync.net.UrlConnectionTransport
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.Socket
import java.nio.file.Files
import java.util.Random

class M2Test {
    private val clock = VClock()
    private fun bytes(n: Int, seed: Long = 11) = ByteArray(n).also { Random(seed).nextBytes(it) }

    private fun echoServer(keepAliveMs: Int = 35_000): MiniHttpServer =
        MiniHttpServer({ _, path, body -> RpcResponse(200, (path + ":" + body.size).toByteArray()) }, keepAliveMs = keepAliveMs)
            .also { it.start(0, "127.0.0.1") }

    // ---------------- 4.16 ----------------

    @Test
    fun pooledTransportReusesConnections() {
        val s = echoServer()
        val t = PooledTransport()
        try {
            repeat(100) { i ->
                val (code, body) = t.request("POST", "http://127.0.0.1:${s.port}/x/$i", ByteArray(i * 10))
                assertEquals(200, code)
                assertEquals("/x/$i:${i * 10}", String(body))
            }
            assertTrue("opened ${t.connectionsOpened}", t.connectionsOpened <= 5)
            assertTrue("server accepted ${s.connectionsAccepted}", s.connectionsAccepted <= 5)
            assertEquals(100, s.requestsServed)
        } finally { t.close(); s.stop() }
    }

    @Test
    fun pooledTransportConcurrentRequestsBoundedIdle() {
        val s = echoServer()
        val t = PooledTransport(maxIdlePerHost = 4)
        try {
            val threads = (0 until 8).map { k ->
                Thread { repeat(25) { i -> check(t.request("POST", "http://127.0.0.1:${s.port}/c/$k", ByteArray(i)).first == 200) } }
            }
            threads.forEach { it.start() }; threads.forEach { it.join() }
            assertEquals(200, s.requestsServed)
            assertTrue("idle ${t.idleCount()}", t.idleCount() <= 4)
            assertTrue("opened ${t.connectionsOpened}", t.connectionsOpened < 100)
        } finally { t.close(); s.stop() }
    }

    @Test
    fun staleKeepAliveConnectionIsRetriedTransparently() {
        val s = echoServer(keepAliveMs = 150)
        val t = PooledTransport(idleTimeoutMs = 10_000)
        try {
            assertEquals(200, t.request("POST", "http://127.0.0.1:${s.port}/a", ByteArray(3)).first)
            Thread.sleep(500)
            val (code, body) = t.request("POST", "http://127.0.0.1:${s.port}/b", ByteArray(5))
            assertEquals(200, code); assertEquals("/b:5", String(body))
            assertEquals(2, t.connectionsOpened)
        } finally { t.close(); s.stop() }
    }

    @Test
    fun serverHonoursConnectionCloseAndHttp10() {
        val s = echoServer()
        try {
            for (req in listOf(
                "POST /p HTTP/1.1\r\nHost: x\r\nConnection: close\r\nContent-Length: 2\r\n\r\nhi",
                "POST /p HTTP/1.0\r\nContent-Length: 2\r\n\r\nhi"
            )) {
                Socket("127.0.0.1", s.port).use { sock ->
                    sock.soTimeout = 3000
                    sock.getOutputStream().write(req.toByteArray()); sock.getOutputStream().flush()
                    val all = sock.getInputStream().readBytes()
                    val text = String(all)
                    assertTrue(text, text.startsWith("HTTP/1.1 200"))
                    assertTrue(text, text.contains("Connection: close"))
                    assertTrue(text, text.endsWith("/p:2"))
                }
            }
            val (code, body) = UrlConnectionTransport().request("POST", "http://127.0.0.1:${s.port}/old", ByteArray(4))
            assertEquals(200, code); assertEquals("/old:4", String(body))
            Socket("127.0.0.1", s.port).use { sock ->
                sock.soTimeout = 3000
                val two = "POST /1 HTTP/1.1\r\nContent-Length: 1\r\n\r\nxPOST /2 HTTP/1.1\r\nContent-Length: 2\r\nConnection: close\r\n\r\nyy"
                sock.getOutputStream().write(two.toByteArray())
                val text = String(sock.getInputStream().readBytes())
                assertTrue(text, text.contains("/1:1") && text.contains("/2:2"))
            }
        } finally { s.stop() }
    }

    @Test
    fun realHttpSyncAndSendOverPool() {
        val ta = PooledTransport(); val tb = PooledTransport()
        val a = LocalSyncNode(InMemorySyncStore(), "A", ta)
        val b = LocalSyncNode(InMemorySyncStore(), "B", tb)
        a.start(0); b.start(0)
        try {
            val url = "http://127.0.0.1:${b.port}"
            val p = a.startPairing(url)
            a.confirmPairing(p.peerId); b.confirmPairing(a.deviceId)
            val da = TempDirs.dir("pa"); val db = TempDirs.dir("pb")
            a.registerFolder(io.localsync.files.FolderSpec("x", da)); b.registerFolder(io.localsync.files.FolderSpec("x", db))
            val data = bytes(3_000_000)
            File(da, "f.bin").writeBytes(data)
            a.syncWith(PeerAddr(url, b.deviceId))
            assertArrayEquals(data, File(db, "f.bin").readBytes())
            b.inbox = TempDirs.dir("pin")
            b.onIncomingOffer = { true }
            val src = File(TempDirs.dir("ps"), "q.bin").apply { writeBytes(bytes(2_500_000, 3)) }
            assertTrue(a.sendFiles(PeerAddr(url, b.deviceId), listOf(src)).accepted)
            assertArrayEquals(src.readBytes(), File(b.inbox, "q.bin").readBytes())
            assertTrue("opened ${ta.connectionsOpened}", ta.connectionsOpened <= 16)
            assertTrue("reused ${ta.connectionsReused}", ta.connectionsReused > 3 * ta.connectionsOpened)
        } finally { a.stop(); b.stop(); ta.close(); tb.close() }
    }

    // ---------------- 4.5 ----------------

    @Test
    fun aimdWindowGrowsAndHalves() {
        val w = io.localsync.net.AimdWindow(4, 1, 16)
        repeat(4) { w.onSuccess() }
        assertEquals(5, w.size)
        repeat(200) { w.onSuccess() }
        assertEquals(16, w.size)
        w.onFailure(); assertEquals(8, w.size)
        repeat(10) { w.onFailure() }; assertEquals(1, w.size)
        assertEquals(1, io.localsync.net.AimdWindow.fixed(1).also { it.onSuccess(); it.onSuccess() }.size)
    }

    private class Rtt(val net: Net, val ms: Long) {
        val inflight = java.util.concurrent.atomic.AtomicInteger()
        val peak = java.util.concurrent.atomic.AtomicInteger()
        var filter: (String) -> Boolean = { true }
        init {
            net.beforeRequest = { url, _ ->
                if (filter(url)) { peak.accumulateAndGet(inflight.incrementAndGet()) { a, b -> maxOf(a, b) } }
                Thread.sleep(ms)
            }
            net.interceptor = { url, _, r -> if (filter(url)) inflight.decrementAndGet(); r }
        }
        fun reset() { peak.set(0); inflight.set(0) }
    }

    private fun timePull(window: Int, data: ByteArray): Pair<Long, Int> {
        val net = Net()
        val a = TestDevice("a", clock, net); val b = TestDevice("b", clock, net)
        pair(a, b); a.folder(); b.folder()
        b.write("big.bin", data)
        a.node.blockWindow = window
        val rtt = Rtt(net, 100).apply { filter = { it.endsWith("/files/block") } }
        val t0 = System.nanoTime()
        val r = a.syncWith(b)
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertArrayEquals(data, a.read("big.bin"))
        assertEquals(16, r.blocksIn)
        return ms to rtt.peak.get()
    }
    @Test
    fun blockWindowBeatsSerialUnder100msRtt() {
        val data = bytes(4 * 1024 * 1024)
        val (serial, p1) = timePull(1, data)
        val (windowed, p4) = timePull(4, data)
        assertEquals(1, p1)
        assertTrue("peak $p4", p4 in 4..16)
        println("BENCH block pull 4MiB @100ms RTT: window1=${serial}ms window4(AIMD)=${windowed}ms peak=$p4")
        assertTrue("serial ${serial}ms vs window ${windowed}ms", serial * 2 >= windowed * 3)
    }

    @Test
    fun realSocketWindowedPoolBeatsSerialNoPool() {
        class Delay(val inner: io.localsync.net.Transport, val ms: Long) : io.localsync.net.Transport {
            override fun request(method: String, url: String, body: ByteArray?): Pair<Int, ByteArray> {
                if (url.contains("/files/")) Thread.sleep(ms)
                return inner.request(method, url, body)
            }
        }
        fun run(window: Int, pooled: Boolean): Long {
            val tr: io.localsync.net.Transport = if (pooled) PooledTransport() else UrlConnectionTransport()
            val a = LocalSyncNode(InMemorySyncStore(), "A", Delay(tr, 100))
            val b = LocalSyncNode(InMemorySyncStore(), "B", UrlConnectionTransport())
            a.start(0); b.start(0)
            try {
                val url = "http://127.0.0.1:${b.port}"
                val p = a.startPairing(url); a.confirmPairing(p.peerId); b.confirmPairing(a.deviceId)
                val da = TempDirs.dir("wa"); val db = TempDirs.dir("wb")
                a.registerFolder(io.localsync.files.FolderSpec("x", da)); b.registerFolder(io.localsync.files.FolderSpec("x", db))
                val data = bytes(4 * 1024 * 1024, 21)
                File(db, "f.bin").writeBytes(data)
                a.blockWindow = window
                val t0 = System.nanoTime()
                a.syncWith(PeerAddr(url, b.deviceId))
                val ms = (System.nanoTime() - t0) / 1_000_000
                assertArrayEquals(data, File(da, "f.bin").readBytes())
                return ms
            } finally { a.stop(); b.stop(); (tr as? PooledTransport)?.close() }
        }
        val serial = run(1, false)
        val windowed = run(4, true)
        println("BENCH real socket 4MiB @100ms RTT: window1+noPool=${serial}ms window4+pool=${windowed}ms")
        assertTrue("serial ${serial}ms vs window ${windowed}ms", serial * 2 >= windowed * 3)
    }

    private fun timeSend(window: Int, recvWindow: Int, f: File): Pair<Long, Int> {
        val net = Net()
        val a = TestDevice("a", clock, net); val b = TestDevice("b", clock, net)
        b.node.inbox = TempDirs.dir("win")
        b.node.onIncomingOffer = { true }
        b.node.receiveWindow = recvWindow
        a.node.quickSendWindow = window
        val rtt = Rtt(net, 100).apply { filter = { it.endsWith("/send/chunk") } }
        val t0 = System.nanoTime()
        assertTrue(a.node.sendFiles(PeerAddr("http://b", b.node.deviceId), listOf(f)).accepted)
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertArrayEquals(f.readBytes(), File(b.node.inbox, f.name).readBytes())
        return ms to rtt.peak.get()
    }

    @Test
    fun quickSendWindowBeatsSerialAndOldReceiverStaysSerial() {
        val f = File(TempDirs.dir("qs"), "v.bin").apply { writeBytes(bytes(8 * 1024 * 1024, 5)) }
        val (serial, p1) = timeSend(1, 8, f)
        val (windowed, p4) = timeSend(4, 8, f)
        assertEquals(1, p1); assertEquals(4, p4)
        println("BENCH quick send 8MiB @100ms RTT: window1=${serial}ms window4=${windowed}ms")
        assertTrue("serial ${serial}ms vs window ${windowed}ms", serial >= 2 * windowed)
        val (_, pOld) = timeSend(4, 0, f)
        assertEquals(1, pOld)
    }

    @Test
    fun outOfOrderChunksAreBufferedAndDuplicatesIdempotent() {
        val net = Net()
        val a = TestDevice("a", clock, net); val b = TestDevice("b", clock, net)
        pair(a, b)
        b.node.inbox = TempDirs.dir("ooo")
        b.node.onIncomingOffer = { true }
        val data = bytes(3000, 9)
        val sha = io.localsync.crypto.Bytes.hex(io.localsync.crypto.Bytes.sha256(data))
        val call = { path: String, body: ByteArray -> a.node.rpcClient.call(b.addr, path, body) }
        val prep = io.localsync.net.wireGson.fromJson(String(call(io.localsync.send.QuickSendPaths.PREPARE,
            io.localsync.net.wireGson.toJson(io.localsync.send.PrepareReq("a", listOf(io.localsync.send.SendFileMeta("o.bin", 3000, sha)), "o1")).toByteArray())),
            io.localsync.send.PrepareResp::class.java)
        assertTrue(prep.accepted); assertEquals(8, prep.window)
        fun chunk(off: Int, len: Int) = io.localsync.net.wireGson.fromJson(String(call(io.localsync.send.QuickSendPaths.CHUNK,
            io.localsync.net.Frames.pack(io.localsync.send.ChunkHeader(prep.session, 0, off.toLong()), data.copyOfRange(off, off + len)))),
            io.localsync.send.ChunkResp::class.java)
        assertEquals(0L, chunk(2000, 1000).received)
        assertEquals(0L, chunk(1000, 1000).received)
        assertFalse(File(b.node.inbox, "o.bin").exists())
        val r = chunk(0, 1000)
        assertTrue(r.done); assertEquals(3000L, r.received)
        assertTrue(chunk(1000, 1000).done)
        assertArrayEquals(data, File(b.node.inbox, "o.bin").readBytes())
    }
}
