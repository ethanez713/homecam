package com.homecam.app.camera

import com.homecam.app.media.ContinuousCapture.Format
import com.homecam.proto.LensPair
import com.homecam.proto.Resolution
import org.junit.Assert.assertEquals
import org.junit.Test

class LensPairSizeTest {

    private val full = Format(1920, 1080, 30)

    private fun pair(a: String, b: String, width: Int, height: Int) = LensPair.newBuilder().setA(a).setB(b)
        .setMax(Resolution.newBuilder().setWidth(width).setHeight(height)).build()

    private fun fit(primary: Format, vararg pairs: LensPair) =
        LensPipelines.fitPair(primary, "wide", "front", pairs.toList())

    @Test
    fun `the second lens is held to what the pair has proven, named either way round`() {
        assertEquals(Format(1280, 720, 30), fit(full, pair("wide", "front", 1280, 720)))
        assertEquals(Format(1280, 720, 30), fit(full, pair("wide", "tele", 640, 480), pair("front", "wide", 1280, 720)))
    }

    @Test
    fun `it never runs larger than the primary`() {
        val small = Format(960, 540, 15)
        assertEquals(small, fit(small, pair("wide", "front", 1920, 1080)))
    }

    @Test
    fun `a pair with no size, or none at all, follows the primary`() {
        assertEquals(full, fit(full, pair("wide", "front", 0, 0)))
        assertEquals(full, fit(full))
    }
}
