package com.homecam.app.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpotlightTest {

    private class Lens(override val hasFlash: Boolean?, override var averageLuma: Float = 10f) : LitLens {
        override var torchOn = false
            private set
        override fun setTorch(on: Boolean) { torchOn = on }
    }

    private val wide = Lens(hasFlash = true)
    private val front = Lens(hasFlash = false, averageLuma = 30f)
    private var open: List<LitLens> = listOf(wide, front)
    private var auto = true
    private var phoneHasFlash = true
    private var now = 1_000L
    private val audit = mutableListOf<String>()
    private val log = mutableListOf<String>()
    private val viewer = Actor("AAAA-BBBB", "Pocket phone", "192.0.2.7")
    private val spotlight = Spotlight(
        lenses = { open },
        autoEnabled = { auto },
        phoneHasFlash = { phoneHasFlash },
        record = { detail, by -> audit += "$detail by ${by?.label}" },
        log = { on, isAuto, luma, ms -> log += "$on $isAuto $luma $ms" },
        nowMs = { now },
    )

    @Test
    fun `a detection in the dark lights the scene until twenty seconds after the last one`() {
        spotlight.onDetection(wide)
        assertTrue(wide.torchOn)
        now += 15_000
        spotlight.onDetection(wide)
        now += 20_000
        spotlight.tick()
        assertTrue("the second detection moved the end", wide.torchOn)
        now += 1
        spotlight.tick()
        assertFalse(wide.torchOn)
        assertEquals(listOf("spotlight (auto) by null"), audit)
        assertEquals(listOf("true true 10.0 null", "false true 10.0 35001"), log)
    }

    @Test
    fun `daylight, the setting off, or a lens without the torch lights nothing`() {
        spotlight.onDetection(front)
        auto = false
        spotlight.onDetection(wide)
        auto = true
        wide.averageLuma = 50f
        spotlight.onDetection(wide)
        assertFalse(wide.torchOn)
        assertTrue(audit.isEmpty())
    }

    @Test
    fun `a light somebody turned on stays theirs to turn off`() {
        spotlight.set(true, viewer)
        spotlight.onDetection(wide)
        now += 60_000
        spotlight.tick()
        assertTrue(wide.torchOn)
        spotlight.set(false, viewer)
        assertFalse(wide.torchOn)
        assertEquals(listOf("spotlight on by Pocket phone", "spotlight off by Pocket phone"), audit)
        assertEquals(listOf("true false 10.0 null", "false false 10.0 60000"), log)
    }

    @Test
    fun `taking over the automatic light keeps it on past its window`() {
        spotlight.onDetection(wide)
        spotlight.set(true, viewer)
        now += 60_000
        spotlight.tick()
        assertTrue(wide.torchOn)
    }

    @Test
    fun `turning on the primary's light puts out the one the second lens lit`() {
        open = listOf(front, wide)
        spotlight.onDetection(wide)
        assertTrue(wide.torchOn)
        spotlight.set(true, viewer)
        assertFalse(wide.torchOn)
        assertTrue(front.torchOn)
    }

    @Test
    fun `turning off the automatic light by hand is logged as the automatic one ending`() {
        spotlight.onDetection(wide)
        now += 5_000
        spotlight.set(false, viewer)
        assertEquals("false true 10.0 5000", log.last())
    }

    @Test
    fun `the automatic light goes out with the lens that lit it, and only that one`() {
        open = listOf(front, wide)
        spotlight.onDetection(wide)
        spotlight.onLensStopping(front)
        assertTrue(wide.torchOn)
        spotlight.onLensStopping(wide)
        assertFalse(wide.torchOn)
        log.clear()
        now += 60_000
        spotlight.tick()
        assertTrue("already over", log.isEmpty())
    }

    @Test
    fun `the live view's torch takes the light over without an audit row`() {
        spotlight.onDetection(wide)
        audit.clear()
        spotlight.setTorch(true)
        now += 60_000
        spotlight.tick()
        assertTrue(wide.torchOn)
        assertTrue(audit.isEmpty())
    }

    @Test
    fun `a single lens nobody has catalogued goes by the phone's own flash`() {
        val unknown = Lens(hasFlash = null)
        open = listOf(unknown)
        phoneHasFlash = false
        spotlight.onDetection(unknown)
        assertFalse(unknown.torchOn)
        phoneHasFlash = true
        spotlight.onDetection(unknown)
        assertTrue(unknown.torchOn)
    }
}
