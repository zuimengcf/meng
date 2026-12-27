package io.localsync

import io.localsync.crypto.Pairing
import io.localsync.net.PeerAddr
import io.localsync.net.RpcException
import io.localsync.net.MiniHttpServer
import io.localsync.net.UrlConnectionTransport
import io.localsync.core.InMemorySyncStore
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Random

class PairingAndSendTest {
    private val clock = VClock()

    @Test
    fun pairingCodesMatchAndEnableSync() {
        val net = Net()
        val a = TestDevice("a", clock, net); val b = TestDevice("b", clock, net)
        var shown: String? = null
        b.node.onPairingRequest = { shown = it.code }
        val p = a.node.startPairing("http://b")
        assertEquals(p.code, shown)
        assertEquals(6, p.code.length)
        assertEquals(b.node.identity.fingerprint, p.fingerprint)
        a.node.confirmPairing(b.node.deviceId)
        try { a.syncWith(b); fail() } catch (e: RpcException) { assertEquals(401, e.code) }
        b.node.confirmPairing(a.node.deviceId)
        a.put(Note("1", "x")); a.syncWith(b)
        assertEquals("x", b.table["1"]?.title)
        val again = LocalSyncNode(b.store, "b2", net, clock.fn)
        assertTrue(again.trustedPeers().any { it.deviceId == a.node.deviceId })
        assertEquals(b.node.deviceId, again.deviceId)
    }

    @Test
    fun tamperedRevealIsDetected() {
        val net = Net()
        val a = TestDevice("a", clock, net); val b = TestDevice("b", clock, net)
        val mitm = io.localsync.crypto.DeviceIdentity.generate()
        net.interceptor = null
        val orig = net.nodes.getValue("b")
        net.nodes["b"] = orig
        val realRequest = net::request
        val evil = object : io.localsync.net.Transport {
            override fun request(method: String, url: String, body: ByteArray?): Pair<Int, ByteArray> {
                if (url.endsWith("/pair/reveal")) {
                    val j = com.google.gson.JsonParser.parseString(String(body!!)).asJsonObject
                    j.addProperty("pub", mitm.publicB64)
                    return realRequest(method, url, j.toString().toByteArray())
                }
                return realRequest(method, url, body)
            }
        }
        val a2 = LocalSyncNode(InMemorySyncStore(), "a2", evil, clock.fn)
        try { a2.startPairing("http://b"); fail() } catch (e: RpcException) { assertEquals(403, e.code) }
        assertTrue(b.node.pendingPairings().isEmpty())
    }

    @Test
    fun sasDependsOnBothNonces() {
        val k1 = ByteArray(65) { 1 }; val k2 = ByteArray(65) { 2 }
        val c1 = Pairing.code(k1, k2, ByteArray(16) { 3 }, ByteArray(16) { 4 })
        val c2 = Pairing.code(k1, k2, ByteArray(16) { 3 }, ByteArray(16) { 5 })
        assertNotEquals(c1, c2)
    }

    private fun tmpFile(name: String, data: ByteArray): File {
        val d = TempDirs.dir("src")
        return File(d, name).apply { writeBytes(data) }
    }

    @Test
    fun quickSendToUnpairedDevice() {
        val net = Net()
        val a = TestDevice("a", clock, net); val b = TestDevice("b", clock, net)
        val inbox = TempDirs.dir("inbox")
        b.node.inbox = inbox
        var offer: io.localsync.send.IncomingOffer? = null
        b.node.onIncomingOffer = { offer = it; true }
        val data = ByteArray(2_500_000).also { Random(1).nextBytes(it) }
        val f = tmpFile("photo.jpg", data)
        val r = a.node.sendFiles(PeerAddr("http://b", b.node.deviceId), listOf(f, tmpFile("note.txt", "hi".toByteArray())))
        assertTrue(r.accepted)
        assertArrayEquals(data, File(inbox, "photo.jpg").readBytes())
        assertEquals("hi", File(inbox, "note.txt").readText())
        assertEquals(a.node.identity.fingerprint, offer!!.fingerprint)
        assertFalse(offer!!.paired)
        val hello = net.log.last().second!!
        assertEquals(401, b.node.handle("POST", "/localsync/hello", hello).code)
    }

    @Test
    fun quickSendRejectedAndResumed() {
        val net = Net()
        val a = TestDevice("a", clock, net); val b = TestDevice("b", clock, net)
        b.node.inbox = TempDirs.dir("inbox")
        b.node.onIncomingOffer = { false }
        val data = ByteArray(3_000_000).also { Random(2).nextBytes(it) }
        val f = tmpFile("v.mp4", data)
        assertFalse(a.node.sendFiles(PeerAddr("http://b", b.node.deviceId), listOf(f)).accepted)
        b.node.onIncomingOffer = { true }
        var chunks = 0
        net.beforeRequest = { url, _ -> if (url.endsWith("/send/chunk") && ++chunks == 2) throw java.io.IOException("drop") }
        runCatching { a.node.sendFiles(PeerAddr("http://b", b.node.deviceId), listOf(f)) }
        net.beforeRequest = null
        var progressStart = -1L
        val r = a.node.sendFiles(PeerAddr("http://b", b.node.deviceId), listOf(f), progress = { s, _ -> if (progressStart < 0) progressStart = s })
        assertTrue(r.accepted)
        assertTrue("resumed from $progressStart", progressStart > 1_000_000)
        assertArrayEquals(data, File(b.node.inbox, "v.mp4").readBytes())
    }

    @Test
    fun realHttpEndToEnd() {
        val a = LocalSyncNode(InMemorySyncStore(), "A", UrlConnectionTransport())
        val b = LocalSyncNode(InMemorySyncStore(), "B", UrlConnectionTransport())
        a.start(0); b.start(0)
        try {
            val p = a.startPairing("http://127.0.0.1:${b.port}")
            a.confirmPairing(p.peerId); b.confirmPairing(a.deviceId)
            val da = TempDirs.dir("ha"); val db = TempDirs.dir("hb")
            a.registerFolder(io.localsync.files.FolderSpec("x", da)); b.registerFolder(io.localsync.files.FolderSpec("x", db))
            val data = ByteArray(1_000_000).also { Random(3).nextBytes(it) }
            File(da, "f.bin").writeBytes(data)
            val r = a.syncWith(PeerAddr("http://127.0.0.1:${b.port}", b.deviceId))
            assertArrayEquals(data, File(db, "f.bin").readBytes())
            assertTrue(r.blocksOut > 0)
            assertEquals(b.deviceId, a.fetchInfo("http://127.0.0.1:${b.port}").deviceId)
        } finally {
            a.stop(); b.stop()
        }
    }
}
