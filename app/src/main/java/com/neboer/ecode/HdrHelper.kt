package com.neboer.ecode

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Gainmap
import android.os.Build
import android.view.WindowManager
import androidx.annotation.RequiresApi
import kotlin.math.roundToInt

object HdrHelper {

    /**
     * 检查系统版本与屏幕硬件是否支持 Ultra HDR / Gainmap 渲染
     * 需 Android 14 (API 34) 及以上，且屏幕具备 HDR 显示能力
     */
    fun isHdrSupported(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            return false
        }
        val display = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            context.display
        } else {
            @Suppress("DEPRECATION")
            (context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager)?.defaultDisplay
        } ?: return false

        // API 34+ 优先使用 display.mode.supportedHdrTypes
        val modeHdrTypes = display.mode.supportedHdrTypes
        if (modeHdrTypes.isNotEmpty()) return true

        @Suppress("DEPRECATION")
        val hdrCapabilities = display.hdrCapabilities ?: return false
        @Suppress("DEPRECATION")
        val supportedTypes = hdrCapabilities.supportedHdrTypes ?: return false
        return supportedTypes.isNotEmpty()
    }

    /**
     * 为二维码位图附加 HDR 增益遮罩 (Gainmap)。
     *
     * **增益按位图的实际像素算,不按模块网格**(旧版逐模块判定 BitMatrix,是错的那一版):
     * 圆点/圆角/液态这些造型里,一个模块格子只有中间那块被画上码点,格子四角仍是白底 ——
     * 模块级判定会把整格都算成"暗",那些白角拿不到增益,看上去就像每个点都凹进去一格。
     * 逐像素判定天然跟着造型走,而且抗锯齿的过渡像素还能拿到中间值,边缘是渐变的。
     *
     * 判据是两点亮度之间拉一条斜坡:比"白底减一成"还亮给满额增益,比"码点加一成"还暗给零,
     * 中间线性过渡。两色亮度太接近(比如白点配白卡)时退化成固定阈值,免得除零。
     */
    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    fun attachGainmap(bitmap: Bitmap, dotColor: Int, plateColor: Int, maxRatio: Float = 8.0f) {
        val size = bitmap.width
        if (size <= 0 || bitmap.height != size) return
        val gainmapBitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)

        val dotLum = luminance(dotColor)
        val plateLum = luminance(plateColor)
        val span = plateLum - dotLum
        val lo: Float
        val hi: Float
        if (span > 0.2f) {
            lo = dotLum + span * 0.15f
            hi = plateLum - span * 0.15f
        } else {
            // 分别不出亮暗就按固定阈值:既然两色接近,怎么给都不影响观感
            lo = 0.35f
            hi = 0.65f
        }

        val source = IntArray(size)
        val row = IntArray(size)
        for (py in 0 until size) {
            bitmap.getPixels(source, 0, size, 0, py, size, 1)
            for (px in 0 until size) {
                val ramp = (luminance(source[px]) - lo) / (hi - lo)
                val gain = (ramp.coerceIn(0f, 1f) * 255f).roundToInt()
                row[px] = Color.rgb(gain, gain, gain)
            }
            gainmapBitmap.setPixels(row, 0, size, 0, py, size, 1)
        }

        val gainmap = Gainmap(gainmapBitmap).apply {
            setRatioMin(1.0f, 1.0f, 1.0f)
            setRatioMax(maxRatio, maxRatio, maxRatio)
            setDisplayRatioForFullHdr(maxRatio)
            setMinDisplayRatioForHdrTransition(1.0f)
            setGamma(1.0f, 1.0f, 1.0f)
            setEpsilonSdr(0f, 0f, 0f)
            setEpsilonHdr(0f, 0f, 0f)
        }

        bitmap.gainmap = gainmap
    }

    /** Rec.709 相对亮度(0..1)。只看 RGB:底板那层白纱是半透的,但颜色仍是满白 */
    private fun luminance(color: Int): Float =
        (0.2126f * Color.red(color) + 0.7152f * Color.green(color) + 0.0722f * Color.blue(color)) / 255f
}
