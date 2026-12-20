package com.smartcast.tvreceiver.cast

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import java.net.URLEncoder

/**
 * Generates high-contrast scannable QR code Bitmaps using ZXing core.
 */
object QrCodeGenerator {

    fun buildPairingUri(host: String, port: Int, token: String, tvName: String): String {
        val encodedName = URLEncoder.encode(tvName, "UTF-8")
        return "smartcast://pair?host=$host&port=$port&token=$token&name=$encodedName"
    }

    fun generateBitmap(content: String, sizePx: Int = 360): Bitmap? {
        return try {
            val hints = mapOf(
                EncodeHintType.CHARACTER_SET to "UTF-8",
                EncodeHintType.MARGIN to 2
            )
            val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
            val width = matrix.width
            val height = matrix.height
            val pixels = IntArray(width * height)
            for (y in 0 until height) {
                val offset = y * width
                for (x in 0 until width) {
                    pixels[offset + x] = if (matrix.get(x, y)) Color.BLACK else Color.WHITE
                }
            }
            Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
        } catch (_: Exception) {
            null
        }
    }
}
