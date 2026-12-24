package com.homecam.app.camera

import com.homecam.app.detect.DetectionPipeline
import com.homecam.app.media.ContinuousCapture
import com.homecam.core.lens.LensEntry

/** Capture, recording and detection for one lens. */
class LensPipeline(
    var lensId: String,
    val capture: ContinuousCapture,
    val recorder: Recorder,
    val detection: DetectionPipeline,
    var lens: LensEntry?,
    private val onDetach: () -> Unit,
) : TurnableLens, LitLens {
    override val front: Boolean get() = lens?.front == true
    override val orientationDegrees: Int get() = capture.orientationDegrees
    override fun setOrientation(degrees: Int) = capture.setOrientation(degrees)

    override val hasFlash: Boolean? get() = lens?.hasFlash
    override val torchOn: Boolean get() = capture.torchOn
    override val averageLuma: Float get() = detection.averageLuma
    override fun setTorch(on: Boolean) { capture.setTorch(on) }

    fun stop() {
        capture.removeSink(detection)
        capture.stop()
        detection.close()
        recorder.stop()
        onDetach()
    }
}
