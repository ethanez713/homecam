package com.homecam.app.camera

import android.util.Log
import com.homecam.app.media.CameraXVideoCapturer
import com.homecam.core.media.CaptureWatchdog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Notices that the camera has stopped giving frames, and gets it back: through a window the phone
 * opens by itself where Android allows one, otherwise through a notification that asks for a tap.
 */
class CaptureRecovery(
    private val host: Host,
    private val scope: CoroutineScope,
    private val elapsedMs: () -> Long,
) {
    data class Feed(val running: Boolean, val frameCount: Long, val lastErrorCode: Int?)

    interface Host {
        val privacyOn: Boolean

        /** The primary lens, or null before it opens. */
        val feed: Feed?
        fun setBlind(blind: Boolean)

        /** False when Android would not let this phone open a window now. */
        fun openResumeWindow(): Boolean
        fun showPaused()
        fun cancelPaused()

        /** Throws when Android refuses. */
        fun enterForeground()
        suspend fun restartCapture()
        fun logBlind(errorCode: Int?)
        fun logRecovered()
        fun logError(where: String, message: String?)
    }

    private val watchdog = CaptureWatchdog()
    private var lastResumeAtMs: Long? = null

    val isBlind: Boolean get() = watchdog.isBlind

    /** Returns the frame rate since the last call. */
    fun watch(): Float {
        val feed = host.feed
        val observation = watchdog.observe(
            CaptureWatchdog.Sample(
                nowMs = elapsedMs(),
                running = feed?.running == true && !host.privacyOn,
                frameCount = feed?.frameCount ?: 0L,
            ),
        )
        when (observation.signal) {
            CaptureWatchdog.Signal.BECAME_BLIND -> onBlind(feed?.lastErrorCode)
            CaptureWatchdog.Signal.ESCALATE -> host.showPaused()
            CaptureWatchdog.Signal.RECOVERED -> {
                host.setBlind(false)
                host.cancelPaused()
                host.logRecovered()
            }
            null -> Unit
        }
        return observation.framesPerSecond
    }

    /** Capture was stopped on purpose, so there is nothing to recover. */
    fun forget() {
        watchdog.reset()
        host.setBlind(false)
        host.cancelPaused()
    }

    private fun onBlind(errorCode: Int?) {
        host.setBlind(true)
        host.logBlind(errorCode)
        // A window would win the camera back from an app the owner opened on purpose, so
        // that case gets only the notification.
        if (!CameraXVideoCapturer.isHeldByAnotherApp(errorCode) && host.openResumeWindow()) {
            watchdog.noteRecoveryAttempt(elapsedMs())
        } else {
            host.showPaused()
        }
    }

    /**
     * Re-enters the foreground while a window is up, which is what makes Android
     * re-evaluate while-in-use camera access, then restarts capture. [done] runs once that has
     * happened or was not needed.
     *
     * The resume activity and the home screen both ask, and the second ask arrives
     * before a frame from the first restart can exist, so a second one inside
     * [COOLDOWN_MS] is ignored.
     */
    fun resume(done: () -> Unit) {
        if (host.privacyOn || host.feed == null || !isBlind || coolingDown()) return done()
        lastResumeAtMs = elapsedMs()
        try {
            host.enterForeground()
        } catch (e: Exception) {
            Log.w(TAG, "could not re-enter the foreground to resume capture", e)
            host.showPaused()
            return done()
        }
        scope.launch {
            try {
                host.restartCapture()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "capture did not resume", e)
                host.logError("resume_capture", e.message)
                host.showPaused()
            } finally {
                done()
            }
        }
    }

    private fun coolingDown(): Boolean = lastResumeAtMs?.let { elapsedMs() - it < COOLDOWN_MS } == true

    companion object {
        private const val TAG = "CaptureRecovery"
        const val COOLDOWN_MS = 3_000L
    }
}
