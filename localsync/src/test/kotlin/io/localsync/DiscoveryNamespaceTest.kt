package io.localsync

import io.localsync.discovery.DiscoveredDevice
import io.localsync.discovery.DiscoveryHub
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** DiscoveryHub must drop peers that belong to another appId namespace. */
class DiscoveryNamespaceTest {
    private fun dev(id: String, app: String) = DiscoveredDevice(
        deviceId = id, alias = id, fingerprint = "fp-$id", pub = "", host = "10.0.0.1", port = 53318,
        lastSeen = System.currentTimeMillis(), via = "multicast", app = app)

    @Test
    fun otherAppPeersAreIgnored() {
        val hub = DiscoveryHub(emptyList(), selfId = { "me" }, appId = "appa")
        hub.found(dev("p1", "appa"))
        hub.found(dev("p2", "appb"))
        hub.found(dev("p3", "localsync"))
        val ids = hub.devices().map { it.deviceId }
        assertEquals(listOf("p1"), ids)
    }

    @Test
    fun defaultNamespaceStillAcceptsLocalSend() {
        val hub = DiscoveryHub(emptyList(), selfId = { "me" })
        hub.found(dev("p1", "localsync"))
        hub.found(dev("p2", "localsend"))
        hub.found(dev("p3", "appa"))
        val ids = hub.devices().map { it.deviceId }
        assertTrue(ids.containsAll(listOf("p1", "p2")))
        assertTrue("appa".let { !ids.contains("p3") })
    }
}
