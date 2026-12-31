package com.neboer.ecode

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build

/** 二维码位图渲染器:固定 4 模块白静区 + 黑方点,不透明白底,按需挂载 Ultra HDR 增益图。 */
object QrBitmapRenderer {
    fun render(content: String, size: Int, hdr: Boolean): Bitmap {
        val pixels = qrPixels(content, size)
        val bitmap = Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888)
        bitmap.setHasAlpha(false)
        if (hdr && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            HdrHelper.attachGainmap(bitmap, Color.BLACK, Color.WHITE)
        }
        return bitmap
    }
}
