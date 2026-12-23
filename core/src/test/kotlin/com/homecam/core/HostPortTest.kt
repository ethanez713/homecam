package com.homecam.core

import com.homecam.core.signaling.HostPort
import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.URI

class HostPortTest {

    @Test
    fun `reads a name or an address, with or without a port`() {
        assertEquals(HostPort("cam.tail1234.ts.net", 0), HostPort.parse(" cam.tail1234.ts.net "))
        assertEquals(HostPort("100.64.0.9", 9443), HostPort.parse("100.64.0.9:9443"))
        assertEquals(HostPort("fd7a:115c:a1e0::9", 0), HostPort.parse("fd7a:115c:a1e0::9"))
        assertEquals(HostPort("fd7a:115c:a1e0::9", 9443), HostPort.parse("[fd7a:115c:a1e0::9]:9443"))
        assertEquals(HostPort("", 0), HostPort.parse(""))
    }

    @Test
    fun `a port that is not one is left out`() {
        assertEquals(HostPort("cam", 0), HostPort.parse("cam:99999"))
        assertEquals(HostPort("cam", 0), HostPort.parse("cam:"))
    }

    @Test
    fun `what it prints reads back the same`() {
        for (address in listOf(HostPort("cam", 0), HostPort("cam", 1), HostPort("fd7a::9", 0), HostPort("fd7a::9", 8443))) {
            assertEquals(address, HostPort.parse(address.toString()))
        }
    }

    @Test
    fun `an IPv6 host makes a URI whose host and port can be read`() {
        assertEquals(8443, URI("wss://${HostPort.forUri("fd7a::9")}:8443/signal").port)
    }
}
