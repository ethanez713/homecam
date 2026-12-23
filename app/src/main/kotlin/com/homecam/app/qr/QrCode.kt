package com.homecam.app.qr

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.EncodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

object QrCode {

    /**
     * Low error correction on purpose: the invite is ~150 bytes and the QR is read from
     * 30 cm away in good light, so spending modules on redundancy only makes it denser
     * and harder to scan.
     */
    fun render(text: String, sizePx: Int): Bitmap {
        val matrix = QRCodeWriter().encode(
            text,
            BarcodeFormat.QR_CODE,
            sizePx,
            sizePx,
            mapOf(
                EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.L,
                EncodeHintType.MARGIN to 1,
            ),
        )
        val pixels = IntArray(sizePx * sizePx)
        for (y in 0 until sizePx) {
            val row = y * sizePx
            for (x in 0 until sizePx) {
                pixels[row + x] = if (matrix[x, y]) Color.BLACK else Color.WHITE
            }
        }
        return Bitmap.createBitmap(pixels, sizePx, sizePx, Bitmap.Config.ARGB_8888)
    }

    /** The text of a QR code in a camera frame's luma plane, whichever way up it is, or null. */
    fun read(luma: ByteArray, rowStride: Int, width: Int, height: Int): String? {
        // The last row of a camera plane may stop at the picture's edge, short of a full stride.
        val padded = if (luma.size < rowStride * height) luma.copyOf(rowStride * height) else luma
        val source = PlanarYUVLuminanceSource(padded, rowStride, height, 0, 0, width, height, false)
        return try {
            QRCodeReader().decode(
                BinaryBitmap(HybridBinarizer(source)),
                mapOf(DecodeHintType.TRY_HARDER to true),
            ).text
        } catch (_: ReaderException) {
            null
        }
    }
}
