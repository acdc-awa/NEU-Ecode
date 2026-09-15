package com.neboer.ecode

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import kotlin.math.roundToInt

enum class BackPressMode { SINGLE, DOUBLE }

/** 二维码展示时的亮度模式: FULL=全屏最高亮度(默认,传统); HDR=仅二维码HDR局部高亮(实验性); SYSTEM=保持系统亮度 */
enum class QrBrightnessMode { FULL, HDR, SYSTEM }

/**
 * 二维码码点造型。定位角恒为方块 —— 它是扫码器定位用的,跟着变会明显降低识别率。
 *
 * LIQUID 不做连通域轮廓,而是"圆角模块 + 相邻方向补直角":视觉上连成一片,
 * 实现上每个模块独立绘制,不需要图论。
 */
enum class QrDotStyle { SQUARE, ROUND, ROUNDED, LIQUID }

/** 内联编辑模式的栏目 */
enum class EditTab { BG, QR, BALANCE }

/** 悬浮编辑卡停靠的屏幕边缘 */
enum class PanelDock { LEFT, RIGHT }

class AppSettings(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    var backPressMode: BackPressMode
        get() = when (prefs.getString(KEY_BACK_PRESS_MODE, "double")) {
            "single" -> BackPressMode.SINGLE
            else -> BackPressMode.DOUBLE
        }
        set(value) = prefs.edit().putString(KEY_BACK_PRESS_MODE, value.name.lowercase()).apply()

    /** 打开应用时二维码是否直接显示(会话内点卡片切换不持久化,下次开屏仍按此偏好) */
    var qrShowOnLaunch: Boolean
        get() = prefs.getBoolean(KEY_QR_SHOW_ON_LAUNCH, true)
        set(value) = prefs.edit().putBoolean(KEY_QR_SHOW_ON_LAUNCH, value).apply()

    /** 二维码展示时的亮度/高亮模式,默认全屏最高亮度(传统);HDR 局部高亮为实验性功能 */
    var qrBrightnessMode: QrBrightnessMode
        get() = when (prefs.getString(KEY_QR_BRIGHTNESS_MODE, "full")) {
            "hdr" -> QrBrightnessMode.HDR
            "system" -> QrBrightnessMode.SYSTEM
            else -> QrBrightnessMode.FULL
        }
        set(value) = prefs.edit().putString(KEY_QR_BRIGHTNESS_MODE, value.name.lowercase()).apply()

    // --- 自定义背景设置 ---
    var customBgEnabled: Boolean
        get() = prefs.getBoolean(KEY_CUSTOM_BG_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_CUSTOM_BG_ENABLED, value).apply()

    /** 壁纸上那层黑色遮罩的不透明度(0=原图,0.8=压得很暗) */
    var bgDimAlpha: Float
        get() = prefs.getFloat(KEY_BG_DIM_ALPHA, 0.25f)
        set(value) = prefs.edit().putFloat(KEY_BG_DIM_ALPHA, value).apply()

    /** 在"居中填充全屏"基准之上的额外放大倍数,1.0 恰为铺满 */
    var bgScale: Float
        get() = prefs.getFloat(KEY_BG_SCALE, 1.0f)
        set(value) = prefs.edit().putFloat(KEY_BG_SCALE, value).apply()

    var bgTranslateX: Float
        get() = prefs.getFloat(KEY_BG_TRANS_X, 0f)
        set(value) = prefs.edit().putFloat(KEY_BG_TRANS_X, value).apply()

    var bgTranslateY: Float
        get() = prefs.getFloat(KEY_BG_TRANS_Y, 0f)
        set(value) = prefs.edit().putFloat(KEY_BG_TRANS_Y, value).apply()

    // --- 二维码组件个性化 ---
    var qrCustomPosEnabled: Boolean
        get() = prefs.getBoolean(KEY_QR_CUSTOM_POS_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_QR_CUSTOM_POS_ENABLED, value).apply()

    var qrCenterXRatio: Float
        get() = prefs.getFloat(KEY_QR_CENTER_X_RATIO, 0.5f)
        set(value) = prefs.edit().putFloat(KEY_QR_CENTER_X_RATIO, value).apply()

    var qrCenterYRatio: Float
        get() = prefs.getFloat(KEY_QR_CENTER_Y_RATIO, 0.38f)
        set(value) = prefs.edit().putFloat(KEY_QR_CENTER_Y_RATIO, value).apply()

    var qrSizeDp: Int
        get() = prefs.getInt(KEY_QR_SIZE_DP, 240)
        set(value) = prefs.edit().putInt(KEY_QR_SIZE_DP, value).apply()

    var qrCardAlpha: Float
        get() = prefs.getFloat(KEY_QR_CARD_ALPHA, 1.0f)
        set(value) = prefs.edit().putFloat(KEY_QR_CARD_ALPHA, value).apply()

    var qrCardRadiusDp: Int
        get() = prefs.getInt(KEY_QR_CARD_RADIUS_DP, 20)
        set(value) = prefs.edit().putInt(KEY_QR_CARD_RADIUS_DP, value).apply()

    var qrFrostedGlass: Boolean
        get() = prefs.getBoolean(KEY_QR_FROSTED_GLASS, false)
        set(value) = prefs.edit().putBoolean(KEY_QR_FROSTED_GLASS, value).apply()

    var qrDotStyle: QrDotStyle
        get() = when (prefs.getString(KEY_QR_DOT_STYLE, "square")) {
            "round" -> QrDotStyle.ROUND
            "rounded" -> QrDotStyle.ROUNDED
            "liquid" -> QrDotStyle.LIQUID
            else -> QrDotStyle.SQUARE
        }
        set(value) = prefs.edit().putString(KEY_QR_DOT_STYLE, value.name.lowercase()).apply()

    var qrDotColor: Int
        get() = prefs.getInt(KEY_QR_DOT_COLOR, Color.BLACK)
        set(value) = prefs.edit().putInt(KEY_QR_DOT_COLOR, value).apply()

    /**
     * 二维码卡片的底色。注意位图自身的底永远是白的(见 [MainActivity.generateQRBitmap] 的注释:
     * HDR 增益图与扫码静区都要求白底),所以这个颜色表现为二维码图形外围的一圈卡边,
     * 宽度由 [qrPaddingDp] 决定 —— 边距调到 0 时它几乎不可见。
     */
    var qrCardBgColor: Int
        get() = prefs.getInt(KEY_QR_CARD_BG_COLOR, Color.WHITE)
        set(value) = prefs.edit().putInt(KEY_QR_CARD_BG_COLOR, value).apply()

    /** 二维码卡片内侧边距(dp)：二维码图形与卡色边框之间的留白 */
    var qrPaddingDp: Int
        get() = prefs.getInt(KEY_QR_PADDING_DP, 14)
        set(value) = prefs.edit().putInt(KEY_QR_PADDING_DP, value).apply()

    /**
     * 二维码卡片描边颜色。**0 = 跟随主题**(平时的 colorOutlineVariant、磨砂时的白色玻璃高光),
     * 非 0 就是用户挑的绝对颜色。
     */
    var qrCardStrokeColor: Int
        get() = prefs.getInt(KEY_QR_STROKE_COLOR, 0)
        set(value) = prefs.edit().putInt(KEY_QR_STROKE_COLOR, value).apply()

    /** 二维码上方那颗"二维码有效"状态药丸是否显示 */
    var qrStatusVisible: Boolean
        get() = prefs.getBoolean(KEY_QR_STATUS_VISIBLE, true)
        set(value) = prefs.edit().putBoolean(KEY_QR_STATUS_VISIBLE, value).apply()

    /**
     * 白色遮罩(位图底色)留在码点外的宽度,**单位是模块**。
     *
     * 它是"白色遮罩裹得紧不紧"与"遮罩圆角能开多大"共用的那一根轴:圆角弧在每条轴上最多
     * 吃进 (1 − 1/√2)·r ≈ 0.29r,所以半径上限就是 3 × 这个宽度 —— 想更紧就得接受更小的
     * 圆角,想圆就得留更多白。这个取舍交给用户,而不是替他猜。
     */
    var qrPlateMargin: Int
        get() = prefs.getInt(KEY_QR_PLATE_MARGIN, QR_PLATE_MARGIN_DEFAULT)
            .coerceIn(QR_PLATE_MARGIN_MIN, QR_PLATE_MARGIN_MAX)
        set(value) = prefs.edit()
            .putInt(KEY_QR_PLATE_MARGIN, value.coerceIn(QR_PLATE_MARGIN_MIN, QR_PLATE_MARGIN_MAX))
            .apply()

    /**
     * 二维码位图的底板颜色(白,可半透)。
     *
     * 底板本身必须是白的(扫码静区 + HDR 增益图的基图),所以它不能跟着"卡片颜色"走。
     * 磨砂开着时它变成一层半透白纱:后面的模糊壁纸透过来,才有"液态玻璃"的样子 ——
     * 而且此时那个滑块的含义已经从"卡片不透明度"变成"清晰度",越清晰白纱越实(越糊越透)。
     *
     * 上限压在 [FROST_PLATE_MAX_ALPHA] 而不是 1.0:完全不透的白板会把玻璃挡得一点看不见,
     * 卡片又变回"一块白纸浮在圆角玻璃上"——这正是"磨砂看着不像磨砂"的观感来源。
     */
    val qrPlateColor: Int
        get() {
            if (!qrFrostedGlass) return Color.WHITE
            val veil = FROST_PLATE_MIN_ALPHA +
                (FROST_PLATE_MAX_ALPHA - FROST_PLATE_MIN_ALPHA) * qrFrostClarity
            return Color.argb((255 * veil).roundToInt().coerceIn(0, 255), 255, 255, 255)
        }

    /** 磨砂清晰度(1 = 最清晰)。磨砂开着时面板上那个滑块就是它,与 [qrCardAlpha] 同一个值 */
    val qrFrostClarity: Float
        get() = qrCardAlpha.coerceIn(FROST_CLARITY_MIN, 1f)

    /** 模糊的降采样倍率:越不清晰降得越狠。1/4 几乎看不出糊,1/24 是一块磨砂玻璃 */
    val qrFrostDownsample: Int
        get() = (4 + (1f - qrFrostClarity) * 20f).roundToInt()

    // --- 余额组件个性化 ---
    var balanceCustomPosEnabled: Boolean
        get() = prefs.getBoolean(KEY_BALANCE_CUSTOM_POS_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_BALANCE_CUSTOM_POS_ENABLED, value).apply()

    var balanceCenterXRatio: Float
        get() = prefs.getFloat(KEY_BALANCE_CENTER_X_RATIO, 0.5f)
        set(value) = prefs.edit().putFloat(KEY_BALANCE_CENTER_X_RATIO, value).apply()

    var balanceCenterYRatio: Float
        get() = prefs.getFloat(KEY_BALANCE_CENTER_Y_RATIO, 0.58f)
        set(value) = prefs.edit().putFloat(KEY_BALANCE_CENTER_Y_RATIO, value).apply()

    var balanceCardAlpha: Float
        get() = prefs.getFloat(KEY_BALANCE_CARD_ALPHA, 1.0f)
        set(value) = prefs.edit().putFloat(KEY_BALANCE_CARD_ALPHA, value).apply()

    var balanceFrostedGlass: Boolean
        get() = prefs.getBoolean(KEY_BALANCE_FROSTED_GLASS, false)
        set(value) = prefs.edit().putBoolean(KEY_BALANCE_FROSTED_GLASS, value).apply()

    /** 0 = 跟随主题(colorSurfaceContainer);Color.TRANSPARENT 是合法的可选值(只剩文字浮在壁纸上) */
    var balanceBgColor: Int
        get() = prefs.getInt(KEY_BALANCE_BG_COLOR, 0)
        set(value) = prefs.edit().putInt(KEY_BALANCE_BG_COLOR, value).apply()

    /** 0 = 跟随主题 */
    var balanceTextColor: Int
        get() = prefs.getInt(KEY_BALANCE_TEXT_COLOR, 0)
        set(value) = prefs.edit().putInt(KEY_BALANCE_TEXT_COLOR, value).apply()

    var balanceVisible: Boolean
        get() = prefs.getBoolean(KEY_BALANCE_VISIBLE, true)
        set(value) = prefs.edit().putBoolean(KEY_BALANCE_VISIBLE, value).apply()

    var balanceCornerRadiusDp: Int
        get() = prefs.getInt(KEY_BALANCE_CORNER_RADIUS_DP, 20)
        set(value) = prefs.edit().putInt(KEY_BALANCE_CORNER_RADIUS_DP, value).apply()

    /** 余额胶囊描边颜色。0 = 跟随主题,非 0 是用户挑的绝对颜色 */
    var balanceCardStrokeColor: Int
        get() = prefs.getInt(KEY_BALANCE_STROKE_COLOR, 0)
        set(value) = prefs.edit().putInt(KEY_BALANCE_STROKE_COLOR, value).apply()

    // --- 悬浮编辑卡自身的状态(拖动/收起是编辑体验的一部分,重进编辑模式时接着上次的位置) ---
    var panelDock: PanelDock
        get() = if (prefs.getString(KEY_PANEL_DOCK, "left") == "right") PanelDock.RIGHT else PanelDock.LEFT
        set(value) = prefs.edit().putString(KEY_PANEL_DOCK, value.name.lowercase()).apply()

    /** 面板顶边的纵向位置(占屏高比例,0..1),拖动结束后写回 */
    var panelYRatio: Float
        get() = prefs.getFloat(KEY_PANEL_Y_RATIO, 0.62f)
        set(value) = prefs.edit().putFloat(KEY_PANEL_Y_RATIO, value).apply()

    var panelMinimized: Boolean
        get() = prefs.getBoolean(KEY_PANEL_MINIMIZED, false)
        set(value) = prefs.edit().putBoolean(KEY_PANEL_MINIMIZED, value).apply()

    /**
     * 重置所有自定义布局与外观配置为原生默认。
     *
     * 键表集中在 [LAYOUT_KEYS] 里循环移除,而不是一长串 remove():新增外观键时只改一处,
     * 不会出现"加了控件却漏了重置"的半吊子状态。
     */
    fun resetLayoutDefaults() {
        prefs.edit().apply {
            LAYOUT_KEYS.forEach { remove(it) }
        }.apply()
    }

    companion object {
        private const val PREF_NAME = "ecode_settings"
        private const val KEY_BACK_PRESS_MODE = "back_press_mode"
        private const val KEY_QR_SHOW_ON_LAUNCH = "qr_show_on_launch"
        private const val KEY_QR_BRIGHTNESS_MODE = "qr_brightness_mode"

        // 更新下载源曾是可选项(update_source),2026-09-14 起改为"直连优先 + 5 秒后转镜像测速",
        // 那个 key 不再读写;老版本留下的值留着不清理也无害

        // 自定义背景
        private const val KEY_CUSTOM_BG_ENABLED = "custom_bg_enabled"
        private const val KEY_BG_DIM_ALPHA = "bg_dim_alpha"
        private const val KEY_BG_SCALE = "bg_scale"
        private const val KEY_BG_TRANS_X = "bg_trans_x"
        private const val KEY_BG_TRANS_Y = "bg_trans_y"

        // 二维码组件
        private const val KEY_QR_CUSTOM_POS_ENABLED = "qr_custom_pos_enabled"
        private const val KEY_QR_CENTER_X_RATIO = "qr_center_x_ratio"
        private const val KEY_QR_CENTER_Y_RATIO = "qr_center_y_ratio"
        private const val KEY_QR_SIZE_DP = "qr_size_dp"
        private const val KEY_QR_CARD_ALPHA = "qr_card_alpha"
        private const val KEY_QR_CARD_RADIUS_DP = "qr_card_radius_dp"
        private const val KEY_QR_FROSTED_GLASS = "qr_frosted_glass"
        private const val KEY_QR_DOT_STYLE = "qr_dot_style"
        private const val KEY_QR_DOT_COLOR = "qr_dot_color"
        private const val KEY_QR_CARD_BG_COLOR = "qr_card_bg_color"
        private const val KEY_QR_PADDING_DP = "qr_padding_dp"
        private const val KEY_QR_PLATE_MARGIN = "qr_plate_margin"
        private const val KEY_QR_STROKE_COLOR = "qr_stroke_color"
        private const val KEY_QR_STATUS_VISIBLE = "qr_status_visible"

        // 余额组件
        private const val KEY_BALANCE_CUSTOM_POS_ENABLED = "balance_custom_pos_enabled"
        private const val KEY_BALANCE_CENTER_X_RATIO = "balance_center_x_ratio"
        private const val KEY_BALANCE_CENTER_Y_RATIO = "balance_center_y_ratio"
        private const val KEY_BALANCE_CARD_ALPHA = "balance_card_alpha"
        private const val KEY_BALANCE_FROSTED_GLASS = "balance_frosted_glass"
        private const val KEY_BALANCE_BG_COLOR = "balance_bg_color"
        private const val KEY_BALANCE_TEXT_COLOR = "balance_text_color"
        private const val KEY_BALANCE_VISIBLE = "balance_visible"
        private const val KEY_BALANCE_CORNER_RADIUS_DP = "balance_corner_radius_dp"
        private const val KEY_BALANCE_STROKE_COLOR = "balance_stroke_color"

        // 悬浮编辑卡
        private const val KEY_PANEL_DOCK = "panel_dock"
        private const val KEY_PANEL_Y_RATIO = "panel_y_ratio"
        private const val KEY_PANEL_MINIMIZED = "panel_minimized"

        /** 磨砂底板上那层白纱的浓淡区间。下限保证码点在任何壁纸上都有对比度,上限留一线玻璃 */
        private const val FROST_PLATE_MIN_ALPHA = 0.5f
        private const val FROST_PLATE_MAX_ALPHA = 0.92f

        /** 清晰度滑块的下限(滑块本身是 30%–100%,语义在磨砂时变成清晰度) */
        private const val FROST_CLARITY_MIN = 0.3f

        /** 白色遮罩留白的取值范围(模块)。1 是扫码器还能认的极限,4 约等于 ZXing 的默认值 */
        const val QR_PLATE_MARGIN_MIN = 1
        const val QR_PLATE_MARGIN_MAX = 4
        const val QR_PLATE_MARGIN_DEFAULT = 2

        /** [resetLayoutDefaults] 要清掉的全部键 —— 新增外观偏好请加在这里 */
        private val LAYOUT_KEYS = listOf(
            KEY_CUSTOM_BG_ENABLED, KEY_BG_DIM_ALPHA, KEY_BG_SCALE, KEY_BG_TRANS_X, KEY_BG_TRANS_Y,
            KEY_QR_CUSTOM_POS_ENABLED, KEY_QR_CENTER_X_RATIO, KEY_QR_CENTER_Y_RATIO, KEY_QR_SIZE_DP,
            KEY_QR_CARD_ALPHA, KEY_QR_CARD_RADIUS_DP, KEY_QR_FROSTED_GLASS, KEY_QR_DOT_STYLE,
            KEY_QR_DOT_COLOR, KEY_QR_CARD_BG_COLOR, KEY_QR_PADDING_DP, KEY_QR_PLATE_MARGIN,
            KEY_QR_STROKE_COLOR, KEY_QR_STATUS_VISIBLE,
            KEY_BALANCE_CUSTOM_POS_ENABLED, KEY_BALANCE_CENTER_X_RATIO, KEY_BALANCE_CENTER_Y_RATIO,
            KEY_BALANCE_CARD_ALPHA, KEY_BALANCE_FROSTED_GLASS, KEY_BALANCE_BG_COLOR,
            KEY_BALANCE_TEXT_COLOR, KEY_BALANCE_VISIBLE, KEY_BALANCE_CORNER_RADIUS_DP,
            KEY_BALANCE_STROKE_COLOR,
            KEY_PANEL_DOCK, KEY_PANEL_Y_RATIO, KEY_PANEL_MINIMIZED,
        )
    }
}
