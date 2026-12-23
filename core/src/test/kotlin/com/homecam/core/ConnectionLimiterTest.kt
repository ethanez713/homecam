package com.homecam.core

import com.homecam.core.signaling.ConnectionLimiter
import com.homecam.core.signaling.RejectionCoalescer
import com.homecam.core.signaling.RejectionCoalescer.Decision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionLimiterTest {

    private class Connection { var open = true }

    private fun ConnectionLimiter.admit(address: String, connection: Connection = Connection()) =
        tryAdmit(address) { connection.open }

    @Test
    fun `one address cannot hold more than its share`() {
        val limiter = ConnectionLimiter(maxTotal = 10, maxPerAddress = 2)
        assertTrue(limiter.admit("a"))
        assertTrue(limiter.admit("a"))
        assertFalse(limiter.admit("a"))
        assertTrue("another address is unaffected", limiter.admit("b"))
    }

    @Test
    fun `the total is capped and a closed connection frees exactly one slot`() {
        val limiter = ConnectionLimiter(maxTotal = 3, maxPerAddress = 3)
        val closing = Connection()
        assertTrue(limiter.admit("a"))
        assertTrue(limiter.admit("b", closing))
        assertTrue(limiter.admit("c"))
        assertFalse(limiter.admit("d"))
        closing.open = false
        assertTrue(limiter.admit("d"))
        assertFalse(limiter.admit("e"))
    }

    @Test
    fun `a flood from one source is one row and a count`() {
        val coalescer = RejectionCoalescer(windowMs = 60_000)
        val first = coalescer.onReject("10.0.0.5|hello", 0)
        val decisions = (1..500).map { coalescer.onReject("10.0.0.5|hello", it * 100L) }
        assertEquals(Decision.Record, first)
        assertEquals(Decision.Suppress(startsWindow = true), decisions.first())
        assertTrue(decisions.drop(1).all { it == Decision.Suppress(startsWindow = false) })
        assertEquals(500, coalescer.takeSuppressed("10.0.0.5|hello"))
        assertEquals(0, coalescer.takeSuppressed("10.0.0.5|hello"))
    }

    @Test
    fun `different sources and stages are counted separately so a genuine rejection stays legible`() {
        val coalescer = RejectionCoalescer(windowMs = 60_000)
        coalescer.onReject("10.0.0.5|hello", 0)
        repeat(50) { coalescer.onReject("10.0.0.5|hello", 10L + it) }
        assertEquals(Decision.Record, coalescer.onReject("10.0.0.9|hello", 100))
        assertEquals(Decision.Record, coalescer.onReject("10.0.0.5|auth", 100))
    }

    @Test
    fun `a refusal after the window records again`() {
        val coalescer = RejectionCoalescer(windowMs = 1_000)
        coalescer.onReject("k", 0)
        coalescer.onReject("k", 500)
        assertEquals(Decision.Record, coalescer.onReject("k", 1_500))
    }

    @Test
    fun `sources that went quiet are forgotten, but not refusals still to be reported`() {
        val coalescer = RejectionCoalescer(windowMs = 1_000)
        repeat(50) { coalescer.onReject("10.0.0.$it", nowMs = 0) }
        coalescer.onReject("10.0.0.1", nowMs = 1)

        coalescer.onReject("10.0.0.99", nowMs = 2_000)

        assertEquals(2, coalescer.openWindows)
        assertEquals(1, coalescer.takeSuppressed("10.0.0.1"))
    }
}
