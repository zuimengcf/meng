package io.localsync

import io.localsync.core.InMemorySyncStore
import io.localsync.net.KernelPaths
import io.localsync.net.KernelProfile
import io.localsync.net.RpcException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Verifies that the kernel appId namespace isolates endpoints, handshake and discovery. */
class AppNamespaceTest {
    private val clock = VClock()

    @Test
    fun profilesDeriveDistinctNamespaces() {
        val a = KernelProfile.forApp("appa")
        val b = KernelProfile.forApp("appb")
        assertNotEquals(a.basePort, b.basePort)
        assertNotEquals(a.multicastPort, b.multicastPort)
        assertNotEquals(a.pathPrefix, b.pathPrefix)
        assertNotEquals(a.mdnsServiceType, b.mdnsServiceType)
        assertNotEquals(a.dbName, b.dbName)
        assertNotEquals(a.metaDir, b.metaDir)
        assertEquals("/localsync", KernelProfile.LOCALSYNC.pathPrefix)
        assertEquals(53318, KernelProfile.LOCALSYNC.basePort)
        assertEquals(53317, KernelProfile.LOCALSYNC.multicastPort)
        assertTrue(KernelProfile.LOCALSYNC.localSendCompat)
        assertTrue(!a.localSendCompat)
    }

    @Test
    fun defaultProfileKeepsLegacyPaths() {
        assertEquals("/localsync/info", KernelPaths.DEFAULT.info)
        assertEquals("/appb/info", KernelPaths(KernelProfile.forApp("appb")).info)
    }

    @Test
    fun invalidAppIdIsRejected() {
        for (bad in listOf("", "App", "a b", "-x", "a".repeat(40))) {
            try {
                KernelProfile.forApp(bad)
                fail("expected rejection for '$bad'")
            } catch (e: IllegalArgumentException) {
                // expected
            }
        }
    }

    @Test
    fun differentAppIdsCannotPairOrFetchInfo() {
        val net = Net()
        val a = LocalSyncNode(InMemorySyncStore(), "a", net, clock.fn, profile = KernelProfile.forApp("appa"))
        val b = LocalSyncNode(InMemorySyncStore(), "b", net, clock.fn, profile = KernelProfile.forApp("appb"))
        net.nodes["a"] = a
        net.nodes["b"] = b
        try {
            a.startPairing("http://b")
            fail("pairing across appIds must be refused")
        } catch (e: RpcException) {
            assertTrue("expected 4xx, got ${e.code}", e.code in 400..499)
        }
        try {
            a.fetchInfo("http://b")
            fail("info across appIds must be refused")
        } catch (e: RpcException) {
            assertTrue("expected 4xx, got ${e.code}", e.code in 400..499)
        }
    }

    @Test
    fun sameAppIdPairsAndSeesSameDevice() {
        val profile = KernelProfile.forApp("appa")
        val net = Net()
        val a = LocalSyncNode(InMemorySyncStore(), "a", net, clock.fn, profile = profile)
        val b = LocalSyncNode(InMemorySyncStore(), "b", net, clock.fn, profile = profile)
        net.nodes["a"] = a
        net.nodes["b"] = b
        val p = a.startPairing("http://b")
        val q = b.pendingPairings().first { it.peerId == a.deviceId }
        assertEquals(p.code, q.code)
        a.confirmPairing(p.peerId)
        b.confirmPairing(a.deviceId)
        val info = a.fetchInfo("http://b")
        assertEquals("appa", info.appId)
        assertEquals(b.deviceId, info.deviceId)
    }
}
