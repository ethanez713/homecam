package com.homecam.app.qr

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.homecam.core.crypto.JvmIdentitySigner
import com.homecam.core.pairing.CameraPairingSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Random

class QrCodeTest {

    private val invite = CameraPairingSession(
        cameraIdentity = JvmIdentitySigner.generate().identity,
        cameraAlias = "Front door",
        host = "192.0.2.10",
        port = 8443,
        startedAtMs = 0,
    ).inviteText()

    @Test
    fun `an invite is read from a padded camera frame whichever way up it is`() {
        for (quarterTurns in 0..3) {
            val frame = Frame(width = 1280, height = 720, rowStride = 1344)
            frame.draw(invite, sizePx = 420, quarterTurns)
            assertEquals(invite, QrCode.read(frame.luma, frame.rowStride, frame.width, frame.height))
        }
    }

    @Test
    fun `a frame whose last row stops at the edge of the picture is read`() {
        val frame = Frame(width = 1280, height = 720, rowStride = 1344)
        frame.draw(invite, sizePx = 420, quarterTurns = 0)
        val short = frame.luma.copyOf(frame.rowStride * (frame.height - 1) + frame.width)
        assertEquals(invite, QrCode.read(short, frame.rowStride, frame.width, frame.height))
    }

    @Test
    fun `a frame with no code in it reads as nothing`() {
        val frame = Frame(width = 640, height = 480, rowStride = 640)
        assertNull(QrCode.read(frame.luma, frame.rowStride, frame.width, frame.height))
    }

    private class Frame(val width: Int, val height: Int, val rowStride: Int) {
        private val noise = Random(1)
        val luma = ByteArray(rowStride * height) { (90 + noise.nextInt(30)).toByte() }

        fun draw(text: String, sizePx: Int, quarterTurns: Int) {
            val matrix = QRCodeWriter().encode(
                text, BarcodeFormat.QR_CODE, sizePx, sizePx,
                mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.L, EncodeHintType.MARGIN to 4),
            )
            repeat(quarterTurns) { matrix.rotate90() }
            val left = (width - sizePx) / 2
            val top = (height - sizePx) / 2
            for (y in 0 until sizePx) for (x in 0 until sizePx) {
                val shade = if (matrix[x, y]) 40 else 200
                luma[(top + y) * rowStride + left + x] = (shade + noise.nextInt(30)).toByte()
            }
        }
    }
}
