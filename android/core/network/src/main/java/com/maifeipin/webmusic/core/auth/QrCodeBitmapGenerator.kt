package com.maifeipin.webmusic.core.auth

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/**
 * 本地离线二维码生成（纯 Java ZXing Core，零原生库、零外网图片 API 依赖）。
 */
object QrCodeBitmapGenerator {

    fun encodeQrMatrix(content: String, sizePx: Int = 512): BitMatrix {
        require(content.isNotBlank()) { "QR content cannot be blank" }
        val safeSize = sizePx.coerceIn(128, 1024)
        val hints = mapOf(
            EncodeHintType.CHARACTER_SET to "UTF-8",
            EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
            EncodeHintType.MARGIN to 1
        )
        return QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, safeSize, safeSize, hints)
    }

    fun generateBitmap(content: String, sizePx: Int = 512): Bitmap? {
        if (content.isBlank()) return null
        return try {
            val matrix = encodeQrMatrix(content, sizePx)
            val width = matrix.width
            val height = matrix.height
            val pixels = IntArray(width * height)
            for (y in 0 until height) {
                val offset = y * width
                for (x in 0 until width) {
                    pixels[offset + x] = if (matrix.get(x, y)) Color.BLACK else Color.WHITE
                }
            }
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
                setPixels(pixels, 0, width, 0, 0, width, height)
            }
        } catch (_: Exception) {
            null
        }
    }
}
