package io.localsync

import io.localsync.core.InMemorySyncStore
import io.localsync.discovery.DiscoveredDevice
import io.localsync.discovery.DiscoveryHub
import io.localsync.net.KernelProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The zero-configuration path: `syncFolder()` + `syncOnce()`. */
class ZeroConfigTest {
    private val clock = VClock()

    private fun dev(name: String, net: Net, dir: File): LocalSyncNode {
        val node = LocalSyncNode(InMemorySyncStore(), name, net, clock.fn, profile = KernelProfile.forApp("appa"))
        net.nodes[name] = node
        val f = node.syncFolder(dir)
        assertEquals("localsync", f.spec.id)
        assertEquals(".ls-appa", f.spec.metaDir)
        return node
    }

    private fun pair(a: LocalSyncNode, b: LocalSyncNode) {
        val p = a.startPairing("http://b")
        val q = b.pendingPairings().first { it.peerId == a.deviceId }
        assertEquals(p.code, q.code)
        a.confirmPairing(p.peerId)
        b.confirmPairing(a.deviceId)
    }

    private fun hub(self: LocalSyncNode, peer: LocalSyncNode, name: String) =
        DiscoveryHub(emptyList(), { self.deviceId }, appId = "appa").apply {
            found(DiscoveredDevice(peer.deviceId, name, "fp", "", name, 1, System.currentTimeMillis(), "test", app = "appa"))
        }

    @Test
    fun syncFolderCreatesDirAndInjectsMetaDir() {
        val dir = File(TempDirs.dir("zc"), "localsync")
        val node = LocalSyncNode(InMemorySyncStore(), "a", Net(), clock.fn, profile = KernelProfile.forApp("appa"))
        val f = node.syncFolder(dir)
        assertEquals("localsync", f.spec.id)
        assertEquals(".ls-appa", f.spec.metaDir)
        assertTrue(dir.isDirectory)
        assertEquals(LocalSyncNode.DEFAULT_FOLDER_ID, "localsync")
    }

    @Test
    fun syncOnceSyncsTrustedVisiblePeer() {
        val net = Net()
        val dirA = File(TempDirs.dir("zc-a"), "localsync")
        val dirB = File(TempDirs.dir("zc-b"), "localsync")
        val a = dev("a", net, dirA)
        val b = dev("b", net, dirB)
        net.nodes["b:1"] = b
        pair(a, b)

        File(dirA, "note.txt").writeText("hello")
        clock.advance(1000)
        a.attachDiscovery(hub(a, b, "b"))

        var reported = 0
        a.onSyncDone = { _, _ -> reported++ }
        assertEquals(1, a.syncOnce())
        assertEquals(1, reported)
        assertEquals("hello", File(dirB, "note.txt").readText())
    }

    @Test
    fun syncOnceSkipsUntrustedPeer() {
        val net = Net()
        val a = dev("a", net, File(TempDirs.dir("zc-a"), "localsync"))
        val b = dev("b", net, File(TempDirs.dir("zc-b"), "localsync"))
        a.attachDiscovery(hub(a, b, "b"))
        assertEquals(0, a.syncOnce())
    }

    @Test
    fun autoSyncCanBeStartedAndStopped() {
        val net = Net()
        val a = dev("a", net, File(TempDirs.dir("zc-a"), "localsync"))
        a.startAutoSync(50)
        a.startAutoSync(50)
        a.stopAutoSync()
        a.stopAutoSync()
        // stop() also stops the scheduler; must not throw on a second call
        a.stop()
    }
}
