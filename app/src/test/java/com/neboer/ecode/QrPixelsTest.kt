package com.neboer.ecode

import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QrPixelsTest {
    @Test
    fun everyPixelIsOpaqueBlackOrWhite() {
        val pixels = qrPixels("NEU-ECODE-APPEARANCE-PREVIEW", 560)
        assertEquals(560 * 560, pixels.size)
        assertTrue(pixels.any { it == 0xFF000000.toInt() })
        assertTrue(pixels.any { it == -1 })
        assertTrue(pixels.all { it == -1 || it == 0xFF000000.toInt() })
        assertTrue(pixels.all { (it ushr 24) == 255 })
    }

    @Test
    fun rendererKeepsFourModuleQuietZone() {
        val size = 290
        val pixels = qrPixels("A", size)
        // 版本一为 21 个模块，加两侧各 4 个模块静区，整数放大 10 倍。
        for (y in 0 until size) for (x in 0 until size) {
            if (x < 40 || x >= 250 || y < 40 || y >= 250) {
                assertEquals(-1, pixels[y * size + x])
            }
        }
        assertEquals(0xFF000000.toInt(), pixels[40 * size + 40])
    }

    @Test
    fun generatedPixelsDecodeAtMultipleSizes() {
        val contents = listOf("NEU-ECODE-APPEARANCE-PREVIEW", "0123456789".repeat(30))
        for (size in listOf(120, 212, 560, 960)) for (content in contents) {
            val source = RGBLuminanceSource(size, size, qrPixels(content, size))
            val result = QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source)))
            assertEquals(content, result.text)
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectNonPositiveSize() {
        qrPixels("preview", 0)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectSizeTooSmallForModules() {
        qrPixels("preview", 1)
    }
}
