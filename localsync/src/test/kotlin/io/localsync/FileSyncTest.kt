package io.localsync

import io.localsync.files.FolderCollection
import io.localsync.files.IgnoreRules
import io.localsync.net.PeerAddr
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Random

private val ROUNDS = (System.getenv("FILE_ROUNDS") ?: "4").toInt()

class FileSyncTest {
    private val clock = VClock()
    private val rnd = Random(42)
    private fun bytes(n: Int) = ByteArray(n).also { rnd.nextBytes(it) }

    private fun devices(vararg names: String, ignore: List<String> = emptyList()): List<TestDevice> {
        val net = Net()
        val ds = names.map { TestDevice(it, clock, net) }
        pairAll(ds)
        ds.forEach { it.folder("f", ignore) }
        return ds
    }

    private fun fullMesh(ds: List<TestDevice>, rounds: Int = 2) = repeat(rounds) {
        for (x in ds) for (y in ds) if (x !== y) { clock.advance(); x.syncWith(y) }
    }

    @Test
    fun ignoreRules() {
        val r = IgnoreRules(listOf("# c", "*.tmp", "/build", "**/cache/**", "!keep.tmp", "a?c.txt", "node_modules/"))
        assertTrue(r.isIgnored("x.tmp")); assertTrue(r.isIgnored("d/e/x.tmp"))
        assertFalse(r.isIgnored("keep.tmp"))
        assertTrue(r.isIgnored("build/out.bin")); assertFalse(r.isIgnored("src/build/out.bin"))
        assertTrue(r.isIgnored("a/cache/x")); assertTrue(r.isIgnored("abc.txt")); assertFalse(r.isIgnored("abbc.txt"))
        assertTrue(r.isIgnored("p/node_modules/x/y.js"))
        assertTrue(r.isIgnored(".lstmp-abc-123")); assertTrue(r.isIgnored("d/.lstmp-abc"))
        assertFalse(r.isIgnored("notes.md"))
    }

    @Test
    fun filesPropagateBothDirections() {
        val (a, b) = devices("a", "b")
        val big = bytes(3 * 1024 * 1024 + 17)
        a.write("big.bin", big)
        a.write("dir/sub/small.txt", "hello".toByteArray())
        a.write("empty", ByteArray(0))
        a.syncWith(b)
        assertArrayEquals(big, b.read("big.bin"))
        assertEquals("hello", String(b.read("dir/sub/small.txt")!!))
        assertArrayEquals(ByteArray(0), b.read("empty"))
        assertEquals(File(a.dir, "big.bin").lastModified(), File(b.dir, "big.bin").lastModified())

        b.write("from-b.txt", "b!".toByteArray())
        a.syncWith(b)
        assertEquals("b!", String(a.read("from-b.txt")!!))
        assertEquals(a.tree(), b.tree())
        assertEquals(0, a.engine.scan().opCount); assertEquals(0, b.engine.scan().opCount)
    }

    @Test
    fun modifyAndDelete() {
        val (a, b) = devices("a", "b")
        a.write("x.txt", "v1".toByteArray()); a.syncWith(b)
        b.write("x.txt", "v2-longer".toByteArray()); b.syncWith(a)
        assertEquals("v2-longer", String(a.read("x.txt")!!))
        File(a.dir, "x.txt").delete(); clock.advance(); a.syncWith(b)
        assertNull(b.read("x.txt"))
        assertEquals(a.tree(), b.tree())
    }

    @Test
    fun concurrentEditKeepsConflictCopy() {
        val (a, b) = devices("a", "b")
        a.write("doc.md", "base".toByteArray()); a.syncWith(b)
        a.write("doc.md", "A edit".toByteArray()); a.engine.scan()
        b.write("doc.md", "B edit!".toByteArray()); b.engine.scan()
        a.syncWith(b)
        fullMesh(listOf(a, b))
        val ta = a.tree(); val tb = b.tree()
        assertEquals(ta, tb)
        assertEquals("both versions survive: $ta", 2, ta.size)
        val winner = String(a.read("doc.md")!!)
        val loser = ta.keys.first { it.contains(".sync-conflict-") }
        assertTrue(loser.startsWith("doc.sync-conflict-") && loser.endsWith(".md"))
        assertNotEquals(winner, String(a.read(loser)!!))
        assertEquals(setOf("A edit", "B edit!"), setOf(winner, String(a.read(loser)!!)))
    }

    @Test
    fun fastForwardThroughThirdDeviceIsNotAConflict() {
        val (a, b, c) = devices("a", "b", "c")
        a.write("n.txt", "1".toByteArray()); a.syncWith(b); a.syncWith(c)
        a.write("n.txt", "22".toByteArray()); a.engine.scan()
        a.write("n.txt", "333".toByteArray()); a.syncWith(b)
        b.syncWith(c)
        assertEquals("333", String(c.read("n.txt")!!))
        assertEquals(1, c.tree().size)
    }

    @Test
    fun interruptedTransferResumes() {
        val (a, b) = devices("a", "b")
        val big = bytes(4 * 1024 * 1024)
        a.write("big.bin", big)
        var puts = 0
        a.net.beforeRequest = { url, _ -> if (url.endsWith("/files/put") && ++puts == 10) throw java.io.IOException("wifi dropped") }
        runCatching { a.syncWith(b) }
        a.net.beforeRequest = null
        assertNull(b.read("big.bin"))
        val r = a.syncWith(b)
        assertArrayEquals(big, b.read("big.bin"))
        assertTrue("resumed, sent ${r.blocksOut}", r.blocksOut in 1..24)
    }

    @Test
    fun interruptedPullResumesAfterRestartOfVerifiedSet() {
        val (a, b) = devices("a", "b")
        val big = bytes(2 * 1024 * 1024)
        b.write("p.bin", big)
        var gets = 0
        a.net.beforeRequest = { url, _ -> if (url.endsWith("/files/block") && ++gets == 6) throw java.io.IOException("drop") }
        runCatching { a.syncWith(b) }
        a.net.beforeRequest = null
        val r = a.syncWith(b)
        assertArrayEquals(big, a.read("p.bin"))
        assertTrue("pulled ${r.blocksIn}", r.blocksIn in 1..12)
    }

    @Test
    fun renameReusesLocalBlocks() {
        val (a, b) = devices("a", "b")
        val big = bytes(2 * 1024 * 1024)
        a.write("old.bin", big); a.syncWith(b)
        File(a.dir, "old.bin").renameTo(File(a.dir, "new.bin")); clock.advance()
        val r = a.syncWith(b)
        assertArrayEquals(big, b.read("new.bin"))
        assertNull(b.read("old.bin"))
        assertEquals(0, r.blocksOut)
    }

    @Test
    fun ignoredFilesStayLocal() {
        val (a, b) = devices("a", "b", ignore = listOf("*.log"))
        a.write("keep.txt", "k".toByteArray()); a.write("debug.log", "x".toByteArray())
        a.write(".localsyncignore", "secret/\n".toByteArray())
        a.write("secret/pw.txt", "p".toByteArray())
        a.syncWith(b)
        assertEquals(setOf("keep.txt", ".localsyncignore"), b.tree().keys)
    }

    @Test
    fun pathTraversalRejected() {
        val (a, _) = devices("a", "b")
        val f = a.node.folders().getValue("f")
        assertFalse(f.upsert("../evil", mapOf()))
        assertNull(f.getBlock("../../etc/passwd", "x", 0))
    }

    @Test
    fun conflictNameIsDeterministic() {
        assertEquals("a.sync-conflict-12345678.txt", FolderCollection.conflictName("a.txt", "1234567890"))
        assertEquals("Makefile.sync-conflict-12345678", FolderCollection.conflictName("Makefile", "1234567890"))
    }

    @Test
    fun randomizedFolderConvergence() {
        repeat(ROUNDS) { round ->
            val r = Random(round.toLong())
            val ds = devices("a", "b", "c")
            val names = listOf("a.txt", "b.bin", "d/c.txt", "d/e/f.dat", "g.md")
            repeat(40) {
                val d = ds[r.nextInt(ds.size)]
                val p = names[r.nextInt(names.size)]
                when (r.nextInt(7)) {
                    0, 1 -> d.write(p, ByteArray(r.nextInt(128_000)).also(r::nextBytes))
                    2 -> d.write(p, "small ${r.nextInt(5)}".toByteArray())
                    3 -> { File(d.dir, p).delete(); clock.advance(1000) }
                    4 -> d.engine.scan()
                    else -> {
                        val x = ds[r.nextInt(ds.size)]; val y = ds[r.nextInt(ds.size)]
                        if (x !== y) x.syncWith(y)
                    }
                }
            }
            fullMesh(ds, 3)
            val t = ds[0].tree()
            ds.forEach { assertEquals("round $round ${it.name}", t, it.tree()) }
            ds.forEach { d -> assertTrue(d.node.folders().values.all { it.needs().isEmpty() }) }
            ds.forEach { assertEquals(0, it.engine.scan().opCount) }
        }
    }

    @Test
    fun helloAdvertisesSharedFoldersAndReportsMissing() {
        val a = TestDevice("adv-a", clock, Net())
        val b = TestDevice("adv-b", clock, a.net)
        pair(a, b)
        a.folder("meng")
        a.folder("docs")
        val missingAtB = ArrayList<List<String>>()
        b.node.onPeerMissingFolders = { _, m -> missingAtB += m }
        a.syncWith(b)
        assertEquals(listOf("docs", "meng"), missingAtB.flatten().sorted())
        assertEquals(listOf("docs", "meng"), b.syncWith(a).missingFolders.sorted())
        b.folder("meng")
        assertEquals(listOf("docs"), b.syncWith(a).missingFolders.sorted())
        assertTrue(a.syncWith(b).missingFolders.none { it == "meng" })
    }

    @Test
    fun noMissingFoldersWhenPeerSharesNothing() {
        val a = TestDevice("nm-a", clock, Net())
        val b = TestDevice("nm-b", clock, a.net)
        pair(a, b)
        assertTrue(a.syncWith(b).missingFolders.isEmpty())
        assertTrue(b.syncWith(a).missingFolders.isEmpty())
        a.folder("meng")
        assertEquals(listOf("meng"), b.syncWith(a).missingFolders)
        assertTrue(a.syncWith(b).missingFolders.isEmpty())
    }

    @Test
    fun deleteWinsEvenWhenFileWasTouchedLocally() {
        val (a, b) = devices("da", "db")
        a.write("gone.txt", "payload".toByteArray())
        a.syncWith(b)
        assertNotNull(b.read("gone.txt"))
        // Touch the replica file so its size/mtime no longer matches the cached entry.
        val replica = File(b.dir, "gone.txt")
        replica.writeBytes("payload-modified-longer".toByteArray())
        b.engine.scan()
        // Delete on a and sync: the delete must actually remove the local file instead of resurrecting it.
        File(a.dir, "gone.txt").delete()
        clock.advance(1000)
        a.engine.scan()
        a.syncWith(b)
        assertNull("deleted file must not stay on disk", b.read("gone.txt"))
    }

    @Test
    fun orphanTempsAreSwept() {
        val (a, _) = devices("ta", "tb")
        val folder = a.node.folders().getValue("f")
        val orphan = File(a.dir, ".lstmp-deadbeef-12345678")
        orphan.writeBytes(ByteArray(16))
        orphan.setLastModified(clock.t - 10 * 60_000L)
        val removed = folder.sweepTemps(graceMs = 60_000L)
        assertEquals(1, removed)
        assertFalse("orphan temp should be gone", orphan.exists())
    }
}
