package com.homecam.app.camera

import com.homecam.app.camera.SecondLens.Companion.HEALTH
import com.homecam.app.camera.SecondLens.Companion.PRIVACY
import com.homecam.app.camera.SecondLens.Companion.SELECTION
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SecondLensTest {

    private val host = object : SecondLens.Host {
        override var privacyOn = false
        override var healthAllows = true
        var selected: String? = "front"
        var running: String? = null
        var paused: Boolean? = null
        val done = mutableListOf<String>()
        override fun selected() = selected
        override fun running() = running
        override fun start(lensId: String) { running = lensId; done += "start $lensId" }
        override fun stop() { running = null; done += "stop" }
        override fun fit() { done += "fit" }
        override fun publishPaused(paused: Boolean) { this.paused = paused }
        override fun log(on: Boolean, reason: String) { done += "log ${if (on) "on" else "off"} $reason" }
        override fun logBindFailure(message: String?) { done += "log $message" }
    }
    private val second = SecondLens(host)

    private fun reconcile(reason: String): List<String> {
        host.done.clear()
        second.reconcile(reason)
        return host.done.toList()
    }

    @Test
    fun `a selected lens starts, and is only fitted when asked again`() {
        assertEquals(listOf("start front", "log on selection"), reconcile(SELECTION))
        assertEquals(false, host.paused)
        assertEquals(listOf("fit"), reconcile(HEALTH))
    }

    @Test
    fun `heat pauses it, says so once, and brings it back`() {
        reconcile(SELECTION)
        host.healthAllows = false
        assertEquals(listOf("stop", "log off health"), reconcile(HEALTH))
        assertEquals(true, host.paused)
        assertEquals(emptyList<String>(), reconcile(HEALTH))
        host.healthAllows = true
        assertEquals(listOf("start front", "log on health"), reconcile(HEALTH))
        assertEquals(false, host.paused)
    }

    @Test
    fun `a lens selected while the phone is hot waits and is reported as paused`() {
        host.healthAllows = false
        assertEquals(listOf("log off health"), reconcile(SELECTION))
        assertNull(host.running)
        assertEquals(true, host.paused)
    }

    @Test
    fun `choosing another lens swaps them and choosing none stops it`() {
        reconcile(SELECTION)
        host.selected = "wide"
        assertEquals(
            listOf("stop", "log off selection", "start wide", "log on selection"),
            reconcile(SELECTION),
        )
        host.selected = null
        assertEquals(listOf("stop", "log off selection"), reconcile(SELECTION))
        assertEquals(false, host.paused)
    }

    @Test
    fun `a pair the hardware refused is not tried again until the selection changes`() {
        reconcile(SELECTION)
        host.done.clear()
        second.onBindFailed(IllegalStateException("no such pair"))
        assertEquals(listOf("stop", "log off bind_failed", "log no such pair"), host.done)
        assertEquals(true, host.paused)
        assertEquals(emptyList<String>(), reconcile(HEALTH))
        assertEquals(emptyList<String>(), reconcile(PRIVACY))
        assertEquals(listOf("start front", "log on selection"), reconcile(SELECTION))
    }

    @Test
    fun `privacy mode starts nothing and lets go only of a lens no longer selected`() {
        reconcile(SELECTION)
        host.privacyOn = true
        assertEquals(emptyList<String>(), reconcile(HEALTH))
        assertEquals("front", host.running)
        host.selected = "wide"
        assertEquals(listOf("stop", "log off selection"), reconcile(SELECTION))
        assertEquals(true, host.paused)
        host.privacyOn = false
        assertEquals(listOf("start wide", "log on privacy"), reconcile(PRIVACY))
    }
}
