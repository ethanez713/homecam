package com.homecam.app.camera

import com.homecam.app.media.ZoomableCapture
import com.homecam.proto.ZoomInLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ZoomLockTest {

    private class Capture(var position: Float? = 0f) : ZoomableCapture {
        var locked: Pair<Boolean, Float?>? = null
        override fun zoomPosition() = position
        override fun setZoom(ratio: Float) { position = ratio }
        override fun setZoomLock(enabled: Boolean, ratio: Float?) { locked = enabled to ratio }
    }

    private var stored = lock(enabled = true)
    private val writes = mutableListOf<(ZoomInLock) -> ZoomInLock?>()
    private val wide = Capture()
    private val front = Capture()

    private fun lock(enabled: Boolean, vararg zooms: Pair<String, Float>) =
        ZoomInLock.newBuilder().setEnabled(enabled).putAllZoomByLens(zooms.toMap()).build()

    private fun zoomLock() = ZoomLock({ stored }, { writes += it })

    private fun write(edit: (ZoomInLock) -> ZoomInLock?) { edit(stored)?.let { stored = it } }

    @Test
    fun `a zoom is held at once and written after`() {
        val zoom = zoomLock()
        zoom.setZoom(wide, "wide", 0.4f)
        assertEquals(true to 0.4f, wide.locked)
        assertEquals(0.4f, wide.position)
        assertTrue("not written yet", stored.zoomByLensMap.isEmpty())

        val reopened = Capture()
        zoom.applyTo(reopened, "wide")
        assertEquals(true to 0.4f, reopened.locked)

        writes.forEach(::write)
        assertEquals(mapOf("wide" to 0.4f), stored.zoomByLensMap)
    }

    @Test
    fun `an older write that finishes last does not put the older zoom back`() {
        val zoom = zoomLock()
        zoom.setZoom(wide, "wide", 0.2f)
        zoom.setZoom(wide, "wide", 0.8f)
        writes.reversed().forEach(::write)
        assertEquals(mapOf("wide" to 0.8f), stored.zoomByLensMap)
    }

    @Test
    fun `a write that lands after the lock was turned off changes nothing`() {
        zoomLock().setZoom(wide, "wide", 0.5f)
        stored = lock(enabled = false)
        writes.forEach(::write)
        assertEquals(lock(enabled = false), stored)
    }

    @Test
    fun `with the lock off a zoom moves the lens and is not kept`() {
        stored = lock(enabled = false, "wide" to 0.9f)
        val zoom = zoomLock()
        zoom.setZoom(wide, "wide", 0.5f)
        assertEquals(0.5f, wide.position)
        assertNull(wide.locked)
        assertTrue(writes.isEmpty())
        zoom.applyTo(wide, "wide")
        assertEquals(false to null, wide.locked)
    }

    @Test
    fun `a slider value outside the range is brought into it`() {
        zoomLock().setZoom(wide, "wide", 7f)
        assertEquals(1f, wide.position)
    }

    @Test
    fun `turning the lock on keeps the primary where it is and restores the other lens`() {
        stored = lock(enabled = false, "wide" to 0.1f, "front" to 0.3f)
        val zoom = zoomLock()
        wide.position = 0.6f
        front.position = 0.7f
        stored = stored.toBuilder().setEnabled(true).build()
        zoom.onSetting(true, listOf(wide to "wide", front to "front"))
        assertEquals(true to 0.6f, wide.locked)
        assertEquals(true to 0.3f, front.locked)
        writes.forEach(::write)
        assertEquals(mapOf("wide" to 0.6f, "front" to 0.3f), stored.zoomByLensMap)
    }

    @Test
    fun `the first replay of a lock that was already on keeps the stored zoom`() {
        stored = lock(enabled = true, "wide" to 0.5f)
        val zoom = zoomLock()
        zoom.onSetting(true, listOf(wide to "wide"))
        assertEquals(true to 0.5f, wide.locked)
        assertTrue(writes.isEmpty())
    }

    @Test
    fun `switching lens and back returns to the zoom that lens was left at`() {
        val zoom = zoomLock()
        wide.position = 0.6f
        zoom.onLeaving(wide, "wide")
        zoom.applyTo(wide, "front")
        assertEquals(true to null, wide.locked)
        zoom.applyTo(wide, "wide")
        assertEquals(true to 0.6f, wide.locked)
    }
}
