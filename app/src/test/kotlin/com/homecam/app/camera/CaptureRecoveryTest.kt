package com.homecam.app.camera

import androidx.camera.core.CameraState
import com.homecam.app.camera.CaptureRecovery.Feed
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureRecoveryTest {

    private var now = 100_000L
    private val done = mutableListOf<String>()
    private val host = object : CaptureRecovery.Host {
        override var privacyOn = false
        override var feed: Feed? = Feed(running = true, frameCount = 10, lastErrorCode = null)
        var windowOpens = true
        var foregroundRefused = false
        var restartFails = false
        override fun setBlind(blind: Boolean) { done += "blind $blind" }
        override fun openResumeWindow() = windowOpens.also { done += "window $it" }
        override fun showPaused() { done += "paused" }
        override fun cancelPaused() { done += "cancel" }
        override fun enterForeground() {
            if (foregroundRefused) throw SecurityException("not now")
            done += "foreground"
        }
        override suspend fun restartCapture() {
            if (restartFails) error("no camera")
            done += "restart"
        }
        override fun logBlind(errorCode: Int?) { done += "log blind $errorCode" }
        override fun logRecovered() { done += "log recovered" }
        override fun logError(where: String, message: String?) { done += "log $where $message" }
    }
    private val recovery = CaptureRecovery(host, CoroutineScope(Dispatchers.Unconfined)) { now }

    private fun watchAfter(ms: Long): Float {
        now += ms
        return recovery.watch()
    }

    private fun goBlind() {
        recovery.watch()
        repeat(8) { watchAfter(2_000) }
        assertTrue(recovery.isBlind)
    }

    private fun framesArrive() { host.feed = host.feed!!.let { it.copy(frameCount = it.frameCount + 60) } }

    private fun take(): List<String> = done.toList().also { done.clear() }

    @Test
    fun `frames that stop for fifteen seconds open the resume window, and coming back clears it`() {
        goBlind()
        assertEquals(listOf("blind true", "log blind null", "window true"), take())
        framesArrive()
        assertEquals(30f, watchAfter(2_000))
        assertEquals(listOf("blind false", "cancel", "log recovered"), take())
    }

    @Test
    fun `a window that did not bring the camera back is followed by the notification`() {
        goBlind()
        take()
        repeat(8) { watchAfter(2_000) }
        assertEquals(listOf("paused"), take())
    }

    @Test
    fun `without a window the notification asks at once`() {
        host.windowOpens = false
        goBlind()
        assertEquals("paused", take().last())
    }

    @Test
    fun `a camera another app is using is never taken back by a window`() {
        host.feed = host.feed!!.copy(lastErrorCode = CameraState.ERROR_CAMERA_IN_USE)
        goBlind()
        assertEquals(listOf("blind true", "log blind ${CameraState.ERROR_CAMERA_IN_USE}", "paused"), take())
    }

    @Test
    fun `privacy mode is not blindness, and turning it on forgets a stall`() {
        host.privacyOn = true
        recovery.watch()
        repeat(20) { assertEquals(0f, watchAfter(2_000)) }
        assertTrue(done.isEmpty())

        host.privacyOn = false
        goBlind()
        take()
        recovery.forget()
        assertFalse(recovery.isBlind)
        assertEquals(listOf("blind false", "cancel"), take())
    }

    @Test
    fun `resuming re-enters the foreground before it restarts capture`() {
        goBlind()
        take()
        recovery.resume { done += "done" }
        assertEquals(listOf("foreground", "restart", "done"), take())
    }

    @Test
    fun `a second ask within three seconds is ignored and still answered`() {
        goBlind()
        recovery.resume {}
        take()
        now += CaptureRecovery.COOLDOWN_MS - 1
        recovery.resume { done += "done" }
        assertEquals(listOf("done"), take())
        now += 1
        recovery.resume { done += "done" }
        assertEquals(listOf("foreground", "restart", "done"), take())
    }

    @Test
    fun `there is nothing to resume while the camera sees, or in privacy mode`() {
        recovery.watch()
        recovery.resume { done += "done" }
        goBlind()
        take()
        host.privacyOn = true
        recovery.resume { done += "done" }
        assertEquals(listOf("done"), take())
    }

    @Test
    fun `a refused foreground or a failed restart asks for a tap`() {
        goBlind()
        take()
        host.foregroundRefused = true
        recovery.resume { done += "done" }
        assertEquals(listOf("paused", "done"), take())

        host.foregroundRefused = false
        host.restartFails = true
        now += CaptureRecovery.COOLDOWN_MS
        recovery.resume { done += "done" }
        assertEquals(listOf("foreground", "log resume_capture no camera", "paused", "done"), take())
    }
}
