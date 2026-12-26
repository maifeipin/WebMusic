package com.maifeipin.webmusic.core.auth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QrCodeBitmapGeneratorTest {

    @Test
    fun encodesTvLoginVerificationUrlIntoSquareQrMatrix() {
        val url = "https://music.maifeipin.com/tv-login?code=ABCD-EFGH"
        val matrix = QrCodeBitmapGenerator.encodeQrMatrix(url, 320)
        assertEquals(320, matrix.width)
        assertEquals(320, matrix.height)

        var darkCount = 0
        var lightCount = 0
        for (y in 0 until matrix.height) {
            for (x in 0 until matrix.width) {
                if (matrix.get(x, y)) darkCount++ else lightCount++
            }
        }
        assertTrue("QR code must contain dark modules", darkCount > 1000)
        assertTrue("QR code must contain light modules", lightCount > 1000)
    }
}
