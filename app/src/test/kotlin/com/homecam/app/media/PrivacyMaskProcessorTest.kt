package com.homecam.app.media

import com.homecam.proto.PrivacyMask
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.webrtc.JavaI420Buffer
import org.webrtc.VideoFrame
import java.nio.ByteBuffer

class PrivacyMaskProcessorTest {

    private val topLeftCorner = PrivacyMask.newBuilder()
        .addRects(PrivacyMask.Rect.newBuilder().setLeft(0f).setTop(0f).setRight(0.25f).setBottom(0.25f))
        .build()

    @Test
    fun `the readback memory lives until the last consumer releases the masked frame`() {
        val camera = TextureFrame()
        var kept: VideoFrame? = null
        val processor = PrivacyMaskProcessor().apply {
            mask = topLeftCorner
            addSink { it.retain(); kept = it }
        }

        processor.onFrameCaptured(VideoFrame(camera, 0, 0))
        assertFalse("freed while a consumer still held the frame", camera.readbackFreed)

        kept!!.release()
        assertTrue("leaked", camera.readbackFreed)
    }

    @Test
    fun `a mask covers the same part of the upright picture however the frame is turned`() {
        for (rotation in listOf(0, 90, 180, 270)) {
            val processor = PrivacyMaskProcessor().apply { mask = topLeftCorner }
            var upright: List<Pair<Int, Int>> = emptyList()
            processor.addSink { upright = blackPixelsUpright(it) }

            processor.onFrameCaptured(VideoFrame(TextureFrame(), rotation, 0))

            val expected = (0 until SIZE / 4).flatMap { x -> (0 until SIZE / 4).map { y -> x to y } }
            assertEquals("rotation $rotation", expected.toSet(), upright.toSet())
        }
    }

    private fun blackPixelsUpright(frame: VideoFrame): List<Pair<Int, Int>> {
        val buffer = frame.buffer.toI420()!!
        val last = SIZE - 1
        val black = (0 until SIZE).flatMap { x -> (0 until SIZE).map { y -> x to y } }
            .filter { (x, y) -> buffer.dataY.get(y * buffer.strideY + x) == 16.toByte() }
            .map { (x, y) ->
                when (frame.rotation) {
                    90 -> last - y to x
                    180 -> last - x to last - y
                    270 -> y to last - x
                    else -> x to y
                }
            }
        buffer.release()
        return black
    }

    /** Like a camera frame: every readback is fresh native memory that its release frees. */
    private class TextureFrame : VideoFrame.Buffer {
        var readbackFreed = false
            private set

        override fun getWidth() = SIZE
        override fun getHeight() = SIZE
        override fun retain() = Unit
        override fun release() = Unit
        override fun cropAndScale(x: Int, y: Int, w: Int, h: Int, scaleW: Int, scaleH: Int) = this

        override fun toI420(): VideoFrame.I420Buffer {
            fun plane(size: Int) = ByteBuffer.allocateDirect(size * size).apply {
                repeat(capacity()) { put(it, 100) }
            }
            return JavaI420Buffer.wrap(
                SIZE, SIZE, plane(SIZE), SIZE, plane(SIZE / 2), SIZE / 2, plane(SIZE / 2), SIZE / 2,
            ) { readbackFreed = true }
        }
    }

    private companion object { const val SIZE = 16 }
}
