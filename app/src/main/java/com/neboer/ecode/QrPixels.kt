package com.neboer.ecode

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter

internal fun qrPixels(content: String, size: Int): IntArray {
    require(size > 0) { "二维码尺寸必须为正数" }
    val matrix = QRCodeWriter().encode(
        content, BarcodeFormat.QR_CODE, size, size,
        mapOf(EncodeHintType.MARGIN to 4),
    )
    require(matrix.width == size && matrix.height == size) { "二维码尺寸不足以容纳内容" }
    return IntArray(size * size) { index ->
        if (matrix[index % size, index / size]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
    }
}
