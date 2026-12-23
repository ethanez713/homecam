package com.homecam.app.media

import com.homecam.core.lens.FocusMap
import com.homecam.core.media.FrameRect
import com.homecam.proto.PrivacyMask
import org.webrtc.JavaI420Buffer
import org.webrtc.VideoFrame
import org.webrtc.VideoProcessor
import org.webrtc.VideoSink
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.ceil
import kotlin.math.floor

/**
 * Blanks masked regions **in the frame, before it reaches the encoder** (§2.8), so masked
 * areas exist in neither the live stream nor the recording. This is what distinguishes a
 * privacy mask from a detection zone: a zone only limits where detection runs, and the
 * pixels still leave the phone.
 *
 * With no mask and no timestamp overlay the frame is forwarded untouched. That matters
 * for more than tidiness: an untouched texture frame stays on the GPU all the way into
 * the hardware encoder, while either one forces a readback to I420. The cost is real,
 * so it is paid only when one of them is on.
 */
class PrivacyMaskProcessor(
    private val raster: OsdRaster = OsdRaster(),
) : VideoProcessor {

    @Volatile var mask: PrivacyMask = PrivacyMask.getDefaultInstance()

    @Volatile var osdEnabled: Boolean = false

    @Volatile var osdAlias: String = ""

    /**
     * A quarter-turn added to every delivered frame's rotation. Applied here, upstream of
     * both the live track and the recorder, so a viewer's rotation lands identically on
     * the stream and on what gets written — the same reason the mask itself lives here.
     */
    @Volatile var orientationDegrees: Int = 0

    private var sink: VideoSink? = null

    /**
     * Extra consumers — the recorder — attached downstream of the mask, so they see
     * exactly the frames a viewer would and cannot be given the unmasked original.
     */
    private val extraSinks = CopyOnWriteArrayList<VideoSink>()

    override fun setSink(sink: VideoSink?) { this.sink = sink }

    fun addSink(sink: VideoSink) { extraSinks.addIfAbsent(sink) }

    fun removeSink(sink: VideoSink) { extraSinks.remove(sink) }

    override fun onCapturerStarted(success: Boolean) = Unit
    override fun onCapturerStopped() = Unit

    override fun onFrameCaptured(frame: VideoFrame) {
        val rects = mask.rectsList
        val burn = osdEnabled
        val alias = osdAlias
        if (rects.isEmpty() && !burn) {
            // The untouched fast path keeps a texture frame on the GPU all the way to the
            // encoder, so only pay for a rewrapped frame when a rotation is actually set.
            if (orientationDegrees == 0) {
                deliver(frame)
            } else {
                deliver(VideoFrame(frame.buffer, rotationOf(frame), frame.timestampNs))
            }
            return
        }
        // A frame we cannot read back is a frame we must not forward: when a mask is set,
        // streaming the original would leak the pixels the mask promised to remove.
        val masked = render(frame, rects, rotationOf(frame), burn, alias) ?: return
        deliver(masked)
        masked.release()
    }

    private fun rotationOf(frame: VideoFrame): Int = (frame.rotation + orientationDegrees) % 360

    private fun deliver(frame: VideoFrame) {
        sink?.onFrame(frame)
        extraSinks.forEach { it.onFrame(frame) }
    }

    /** The returned frame owns the readback memory: it is freed when the last consumer releases it. */
    private fun render(
        frame: VideoFrame,
        rects: List<PrivacyMask.Rect>,
        rotation: Int,
        burn: Boolean,
        alias: String,
    ): VideoFrame? {
        val i420 = frame.buffer.toI420() ?: return null
        try {
            val width = i420.width
            val height = i420.height

            val y = i420.dataY.duplicate()
            val u = i420.dataU.duplicate()
            val v = i420.dataV.duplicate()

            for (rect in rects) {
                val onBuffer = toBuffer(rect, rotation)
                blank(y, i420.strideY, width, height, onBuffer, BLACK_LUMA)
                blank(u, i420.strideU, (width + 1) / 2, (height + 1) / 2, onBuffer, NEUTRAL_CHROMA)
                blank(v, i420.strideV, (width + 1) / 2, (height + 1) / 2, onBuffer, NEUTRAL_CHROMA)
            }
            if (burn) {
                raster.draw(
                    y, u, v,
                    i420.strideY, i420.strideU, i420.strideV,
                    width, height, rotation, alias,
                )
            }

            val masked = JavaI420Buffer.wrap(
                width, height,
                y, i420.strideY, u, i420.strideU, v, i420.strideV,
                i420::release,
            )
            return VideoFrame(masked, rotation, frame.timestampNs)
        } catch (e: RuntimeException) {
            i420.release()
            throw e
        }
    }

    /** A mask is drawn on the upright picture; the buffer is that picture before [rotation] is applied. */
    private fun toBuffer(rect: PrivacyMask.Rect, rotation: Int): FrameRect {
        val (x1, y1) = FocusMap.toSensor(rect.left, rect.top, rotation)
        val (x2, y2) = FocusMap.toSensor(rect.right, rect.bottom, rotation)
        return FrameRect(minOf(x1, x2), minOf(y1, y2), maxOf(x1, x2), maxOf(y1, y2))
    }

    /** Rounds outward, so a pixel the mask only partly covers is blanked. */
    private fun blank(
        plane: ByteBuffer,
        stride: Int,
        planeWidth: Int,
        planeHeight: Int,
        rect: FrameRect,
        value: Byte,
    ) {
        val left = floor(rect.left * planeWidth).toInt()
        val right = ceil(rect.right * planeWidth).toInt()
        val top = floor(rect.top * planeHeight).toInt()
        val bottom = ceil(rect.bottom * planeHeight).toInt()
        if (right <= left || bottom <= top) return

        val row = ByteArray(right - left) { value }
        for (line in top until bottom) {
            val offset = line * stride + left
            if (offset + row.size > plane.capacity()) continue
            plane.position(offset)
            plane.put(row)
        }
        plane.rewind()
    }

    private companion object {
        // Black in I420 is Y=16 and U=V=128: zeroing the chroma planes gives a green rectangle.
        const val BLACK_LUMA: Byte = 16
        const val NEUTRAL_CHROMA: Byte = -128  // 128 unsigned
    }
}
