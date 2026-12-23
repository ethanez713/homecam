package com.homecam.app.net

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A camera on a new DHCP lease is found by mDNS. An NSD browse never completes on its own,
 * so the locator has to act on candidates as they arrive — collecting a full list first
 * only ever ends in the discovery timeout, which throws the list away.
 */
class CameraLocatorTest {

    private val pin = byteArrayOf(1, 2, 3)

    /** Like NsdManager: reports what it has found, then keeps browsing until cancelled. */
    private fun browse(vararg found: DiscoveredCamera) = flow {
        found.forEach { emit(it) }
        awaitCancellation()
    }

    private fun locator(answering: String, vararg found: DiscoveredCamera) = CameraLocator(
        discover = { browse(*found) },
        probe = { host, _, _ -> host == answering },
    )

    @Test
    fun aCameraThatMovedIsFoundByMdnsWhileTheBrowseIsStillOpen() = runBlocking {
        val moved = locator("192.168.1.20", DiscoveredCamera("hc-a", "192.168.1.20", 8443))

        val address = moved.locate(pin, lastHost = "192.168.1.17", lastPort = 8443)

        assertEquals(CameraAddress("192.168.1.20", 8443), address)
    }

    @Test
    fun aStrangerAdvertisingTheSameServiceIsSkipped() = runBlocking {
        val crowded = locator(
            "192.168.1.20",
            DiscoveredCamera("hc-stranger", "192.168.1.40", 8443),
            DiscoveredCamera("hc-a", "192.168.1.20", 8443),
        )

        val address = crowded.locate(pin, lastHost = "", lastPort = 0)

        assertEquals(CameraAddress("192.168.1.20", 8443), address)
    }

    @Test
    fun offTheHomeNetworkTheRemoteAddressIsTriedAfterDiscoveryGivesUp() = runBlocking {
        val away = locator("cam.tailnet.ts.net")

        val address = away.locate(
            pin, lastHost = "192.168.1.20", lastPort = 8443,
            remoteHost = "cam.tailnet.ts.net", discoveryTimeoutMs = 500,
        )

        assertEquals(CameraAddress("cam.tailnet.ts.net", 8443), address)
    }

    @Test
    fun aPhoneThatCannotBrowseStillTriesTheRemoteAddress() = runBlocking {
        val locator = CameraLocator(
            discover = { flow { throw IllegalStateException("mDNS discovery failed: 0") } },
            probe = { host, _, _ -> host == "cam.tailnet.ts.net" },
        )

        val address = locator.locate(pin, lastHost = "", lastPort = 0, remoteHost = "cam.tailnet.ts.net")

        assertEquals(CameraAddress("cam.tailnet.ts.net", 8443), address)
    }
}
