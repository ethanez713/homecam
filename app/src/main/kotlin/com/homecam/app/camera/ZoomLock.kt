package com.homecam.app.camera

import com.homecam.app.media.ZoomableCapture
import com.homecam.proto.ZoomInLock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Keeps each lens at the zoom it was left at while the owner's zoom-in lock is on. Positions are
 * remembered here before they are written to settings, because a lens can reopen in between.
 */
class ZoomLock(
    private val setting: () -> ZoomInLock,
    /** Applies an edit to the stored setting, later and off this thread. An edit that returns null changes nothing. */
    private val store: (edit: (ZoomInLock) -> ZoomInLock?) -> Unit,
) {
    private val positions = ConcurrentHashMap<String, Float>()
    private val newestStore = AtomicLong()
    private var wasEnabled = setting().enabled

    init { rememberStored() }

    fun applyTo(capture: ZoomableCapture, lensId: String) {
        val stored = setting()
        val position = if (stored.enabled) positions[lensId] ?: stored.zoomByLensMap[lensId]?.coerceIn(0f, 1f) else null
        capture.setZoomLock(stored.enabled, position)
    }

    fun setZoom(capture: ZoomableCapture, lensId: String, ratio: Float) {
        val position = ratio.coerceIn(0f, 1f)
        if (setting().enabled) {
            positions[lensId] = position
            capture.setZoomLock(true, position)
            store(lensId, position)
        }
        capture.setZoom(position)
    }

    /** [capture] is about to film through another lens than [lensId]. */
    fun onLeaving(capture: ZoomableCapture, lensId: String) {
        if (setting().enabled) capture.zoomPosition()?.let { positions[lensId] = it }
    }

    /** [captures] are the open ones with their lens ids, primary first. */
    fun onSetting(enabled: Boolean, captures: List<Pair<ZoomableCapture, String>>) {
        val turningOn = enabled && !wasEnabled
        wasEnabled = enabled
        rememberStored()
        if (turningOn) {
            captures.firstOrNull()?.let { (primary, lensId) ->
                primary.zoomPosition()?.let {
                    positions[lensId] = it
                    store(lensId, it)
                }
            }
        }
        captures.forEach { (capture, lensId) -> applyTo(capture, lensId) }
    }

    private fun rememberStored() {
        setting().zoomByLensMap.forEach { (id, ratio) -> positions.putIfAbsent(id, ratio.coerceIn(0f, 1f)) }
    }

    /** Only the newest edit still applies, so a slow write cannot put an older position back. */
    private fun store(lensId: String, position: Float) {
        val mine = newestStore.incrementAndGet()
        store { current ->
            if (mine != newestStore.get() || !current.enabled || current.zoomByLensMap[lensId] == position) null
            else current.toBuilder().putZoomByLens(lensId, position).build()
        }
    }
}
