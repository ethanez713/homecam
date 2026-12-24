package com.homecam.app.media

/** A capture whose zoom slider can be moved, and held across the restarts that reset it. */
interface ZoomableCapture {
    fun zoomPosition(): Float?
    fun setZoom(ratio: Float)
    fun setZoomLock(enabled: Boolean, ratio: Float?)
}
