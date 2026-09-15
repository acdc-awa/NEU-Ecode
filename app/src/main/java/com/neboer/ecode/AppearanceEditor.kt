package com.neboer.ecode

import android.annotation.SuppressLint
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.util.Log
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.graphics.ColorUtils
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 主界面的"外观与布局"编辑器:自定义壁纸 + 二维码卡片与余额胶囊的自由摆放与样式定制。
 *
 * 从 [MainActivity] 抽出来的理由很实际:面板三栏、四套手势、吸附、定位、色板、磨砂底板
 * 合起来是上千行,留在 Activity 里会把登录/会话/刷新那条主线淹没。
 *
 * ## 位置是怎么算的(本类最容易踩坏的地方)
 *
 * 卡片在 XML 里由 ConstraintLayout 约束定位,**绝不能**把 `.x/.y` 当绝对坐标用:
 * `View.setX` 的语义是"相对当前 left 的 translationX",而 left 在第一次 layout 之前是 0。
 * 旧实现因此在冷启动时把偏移算了两遍(比例 0.5 时卡片会被推到接近右边缘)。
 *
 * 因此这里有两条规则:
 * 1. **位置 = 工作比例 + 约束基准 + translation**。拖动只更新比例,真正的落位永远由
 *    [applyGeometry] 在布局稳定后算:`translationX = 目标左边 - 当前 left`。每来一次
 *    布局变化就重算一遍,所以切栏目、旋转、insets 变化都不会让卡片飘走。
 * 2. **尺寸只有一个来源**。一旦启用自定义定位/缩放,卡片的 LayoutParams 换成固定 dp
 *    并清掉 dimensionRatio(百分比只在 width==0 时生效,留着会让人以为它还在起作用);
 *    恢复默认时整份换回进入前备份的 [originalQrLp]。
 *
 * ## 落盘规则
 *
 * 退出时**只写真正动过的组件**(见 [persistGeometry])。旧实现无条件把两个 customPos 置 true,
 * 于是"进编辑模式什么都不动直接点完成"也会把布局从"约束+百分比"永久切成绝对坐标。
 * 位置以"中心占屏幕的比例"持久化,与分辨率无关。
 */
class AppearanceEditor(
    private val activity: MainActivity,
    private val settings: AppSettings,
) {

    companion object {
        private const val TAG = "AppearanceEditor"

        /** 壁纸落盘位置(与"清除背景"、设置页"恢复默认"共用一个路径) */
        const val WALLPAPER_FILE = "custom_bg.jpg"

        /**
         * 壁纸长边上限。旧值 1920 在 1080×2400 的屏幕上会被"居中填满"再放大 1.25 倍,
         * 肉眼看就是糊的;提到 2560 之后竖图基本是 1:1 铺满,同时 2560×2560×4B ≈ 26 MB
         * 是位图内存的上限,不会到 OOM 那一步。
         */
        private const val WALLPAPER_MAX_DIM = 2560

        /** 壁纸 JPEG 质量。92 之后肉眼已看不出压缩痕迹,体积仍在 1 MB 上下 */
        private const val WALLPAPER_JPEG_QUALITY = 92

        private const val PANEL_WIDTH_DP = 300
        private const val PANEL_MARGIN_DP = 8f
        private const val PANEL_BODY_MAX_HEIGHT_RATIO = 0.55f

        /** 背景缩放范围:1.0 = 恰好铺满(居中填充),上限 3.0 */
        private const val BG_MIN_SCALE = 1.0f
        private const val BG_MAX_SCALE = 3.0f

        private const val QR_MIN_SIZE_DP = 160
        private const val QR_MAX_SIZE_DP = 320

        /** 贴合/对齐的吸附距离 */
        private const val SNAP_DP = 16f

        /** 二维码默认停在屏幕高度的 38% 处(与 XML 里 guidelineQrCenter 的 0.38 一致) */
        private const val GOLDEN_RATIO = 0.38f

        /** 余额胶囊落在二维码下方时的推荐间距(与 XML 里的 24dp 一致) */
        private const val BALANCE_GAP_DP = 24

        /** 码点与卡色对比度低于此值就提示可能扫不出来 */
        private const val CONTRAST_MIN = 3.0

        private const val SNAP_TOAST_MS = 900L

        /** 拖动超过这个距离才算"真的动过" */
        private const val MOVED_EPSILON_PX = 2f

        /** 编辑四周留白的边距(卡片不允许贴出屏幕) */
        private const val EDGE_MARGIN_DP = 8f

        /**
         * 二维码选中框比卡片四周放宽多少。右下角那颗缩放手柄要落在这个框里才算"框内的孩子",
         * 否则它探出去的那一半永远收不到触摸 —— 手柄做成 48dp 也点不中。
         */
        private const val SELECTION_SLACK_DP = 26f

        /** 磨砂时卡色在玻璃上的浓度:全用上就是一块不透明的色板,不是玻璃了 */
        private const val FROST_TINT_ALPHA = 0.30f

        /** 玻璃里的颜色比外面的壁纸更"活":一点饱和度,是"液态玻璃"最容易认出来的那条特征 */
        private const val GLASS_SATURATION = 1.45f

        /** 玻璃边缘的高光描边(白,半透)。没有它,模糊图与卡片轮廓会糊在一起分不出边界 */
        private const val GLASS_STROKE_ALPHA = 78

        /** 壁纸亮度低于这个值就算"暗背景",文字/图标转白 */
        private const val BACKDROP_DARK_THRESHOLD = 0.46f

        /** 玻璃模糊半径区间(dp):清晰度 1.0 时几乎不糊,0.3 时是厚磨砂 */
        private const val GLASS_BLUR_MIN_DP = 1.5f
        private const val GLASS_BLUR_RANGE_DP = 18f

        /** 余额胶囊的默认投影高度(与 XML 的 cardElevation 一致)。半透明时必须归零,见 [applyBalanceCard] */
        private const val BALANCE_CARD_ELEVATION_DP = 1f
    }

    // ==================================================================================
    // 视图
    // ==================================================================================

    private val root: View = activity.findViewById(R.id.rootLayout)
    private val ivBg: ImageView = activity.findViewById(R.id.ivCustomBackground)
    private val vDim: View = activity.findViewById(R.id.vBackgroundDim)
    private val ivFrostedQr: ImageView = activity.findViewById(R.id.ivFrostedQr)
    private val ivFrostedBalance: ImageView = activity.findViewById(R.id.ivFrostedBalance)

    private val cardQr: MaterialCardView = activity.findViewById(R.id.cardQRCode)
    private val ivQr: ImageView = activity.findViewById(R.id.ivQRCode)
    private val pill: MaterialCardView = activity.findViewById(R.id.cardStatusPill)
    private val cardBalance: MaterialCardView = activity.findViewById(R.id.cardBalance)
    private val tvBalance: TextView = activity.findViewById(R.id.tvBalance)

    /** 壁纸会盖住标题与两个顶栏图标,它们的颜色要跟着背景的明暗走(见 [applyAdaptiveForeground]) */
    private val tvTitle: TextView = activity.findViewById(R.id.tvUsername)
    private val btnHelp: ImageButton = activity.findViewById(R.id.btnHelp)
    private val btnSettings: ImageButton = activity.findViewById(R.id.btnSettings)

    /** 卡片空态里的文字与图标:卡片本身是玻璃时,它们同样得跟着背景走 */
    private val tvPlaceholder: TextView = activity.findViewById(R.id.tvPlaceholderText)
    private val ivPlaceholderIcon: ImageView = activity.findViewById(R.id.ivPlaceholderIcon)

    private val overlay: View = activity.findViewById(R.id.layoutEditOverlay)
    private val guideLineX: View = activity.findViewById(R.id.guideLineX)
    private val guideLineY: View = activity.findViewById(R.id.guideLineY)
    private val tvSnapToast: TextView = activity.findViewById(R.id.tvSnapToast)
    private val frameQrSelection: FrameLayout = activity.findViewById(R.id.frameQrSelection)
    private val viewBalanceSelectionBox: View = activity.findViewById(R.id.viewBalanceSelectionBox)
    private val handleResize: View = activity.findViewById(R.id.viewQrResizeHandle)

    private val panel: View = activity.findViewById(R.id.cardFloatingEditor)
    private val panelHeader: View = activity.findViewById(R.id.panelEditorHeader)
    private val btnPanelToggle: ImageButton = activity.findViewById(R.id.btnEditorToggle)
    private val tvPanelTitle: TextView = activity.findViewById(R.id.tvEditorTitle)
    private val dividerEditor: View = activity.findViewById(R.id.dividerEditor)
    private val btnPanelDone: MaterialButton = activity.findViewById(R.id.btnEditorDone)
    private val panelBody: View = activity.findViewById(R.id.layoutEditorBody)
    private val scrollBody: ScrollView = activity.findViewById(R.id.scrollEditorBody)

    private val btnTabBg: MaterialButton = activity.findViewById(R.id.btnTabBg)
    private val btnTabQr: MaterialButton = activity.findViewById(R.id.btnTabQr)
    private val btnTabBalance: MaterialButton = activity.findViewById(R.id.btnTabBalance)
    private val tabBg: View = activity.findViewById(R.id.layoutTabBg)
    private val tabQr: View = activity.findViewById(R.id.layoutTabQr)
    private val tabBalance: View = activity.findViewById(R.id.layoutTabBalance)

    private val btnPickBg: MaterialButton = activity.findViewById(R.id.btnPickBg)
    private val btnClearBg: MaterialButton = activity.findViewById(R.id.btnClearBg)
    private val sliderBgDim: SeekBar = activity.findViewById(R.id.sliderBgDim)
    private val tvBgDimValue: TextView = activity.findViewById(R.id.tvBgDimValue)
    private val sliderBgScale: SeekBar = activity.findViewById(R.id.sliderBgScale)
    private val tvBgScaleValue: TextView = activity.findViewById(R.id.tvBgScaleValue)

    private val sliderQrAlpha: SeekBar = activity.findViewById(R.id.sliderQrAlpha)
    private val tvQrAlphaLabel: TextView = activity.findViewById(R.id.tvQrAlphaLabel)
    private val tvQrAlphaValue: TextView = activity.findViewById(R.id.tvQrAlphaValue)
    private val sliderQrRadius: SeekBar = activity.findViewById(R.id.sliderQrRadius)
    private val tvQrRadiusValue: TextView = activity.findViewById(R.id.tvQrRadiusValue)
    private val sliderQrPadding: SeekBar = activity.findViewById(R.id.sliderQrPadding)
    private val tvQrPaddingValue: TextView = activity.findViewById(R.id.tvQrPaddingValue)
    private val sliderQrPlateMargin: SeekBar = activity.findViewById(R.id.sliderQrPlateMargin)
    private val tvQrPlateMarginValue: TextView = activity.findViewById(R.id.tvQrPlateMarginValue)
    private val switchQrFrosted: MaterialSwitch = activity.findViewById(R.id.switchQrFrosted)
    private val switchQrStatus: MaterialSwitch = activity.findViewById(R.id.switchQrStatus)
    private val btnQrStyleSquare: MaterialButton = activity.findViewById(R.id.btnQrStyleSquare)
    private val btnQrStyleRound: MaterialButton = activity.findViewById(R.id.btnQrStyleRound)
    private val btnQrStyleRounded: MaterialButton = activity.findViewById(R.id.btnQrStyleRounded)
    private val btnQrStyleLiquid: MaterialButton = activity.findViewById(R.id.btnQrStyleLiquid)
    private val btnResetQrPos: MaterialButton = activity.findViewById(R.id.btnResetQrPos)
    private val tvQrContrast: TextView = activity.findViewById(R.id.tvQrContrast)

    private val sliderBalAlpha: SeekBar = activity.findViewById(R.id.sliderBalAlpha)
    private val tvBalAlphaValue: TextView = activity.findViewById(R.id.tvBalAlphaValue)
    private val sliderBalRadius: SeekBar = activity.findViewById(R.id.sliderBalRadius)
    private val tvBalRadiusValue: TextView = activity.findViewById(R.id.tvBalRadiusValue)
    private val switchBalFrosted: MaterialSwitch = activity.findViewById(R.id.switchBalFrosted)
    private val switchBalVisible: MaterialSwitch = activity.findViewById(R.id.switchBalVisible)
    private val btnBalBgTheme: MaterialButton = activity.findViewById(R.id.btnBalBgTheme)
    private val btnBalTextTheme: MaterialButton = activity.findViewById(R.id.btnBalTextTheme)
    private val btnResetBalPos: MaterialButton = activity.findViewById(R.id.btnResetBalPos)

    private val rowQrDotColors: LinearLayout = activity.findViewById(R.id.rowQrDotColors)
    private val rowQrCardColors: LinearLayout = activity.findViewById(R.id.rowQrCardColors)
    private val rowQrStrokeColors: LinearLayout = activity.findViewById(R.id.rowQrStrokeColors)
    private val rowBalBgColors: LinearLayout = activity.findViewById(R.id.rowBalBgColors)
    private val rowBalTextColors: LinearLayout = activity.findViewById(R.id.rowBalTextColors)
    private val rowBalStrokeColors: LinearLayout = activity.findViewById(R.id.rowBalStrokeColors)
    private val btnQrStrokeTheme: MaterialButton = activity.findViewById(R.id.btnQrStrokeTheme)
    private val btnBalStrokeTheme: MaterialButton = activity.findViewById(R.id.btnBalStrokeTheme)
    private val btnQrDotCustom: MaterialButton = activity.findViewById(R.id.btnQrDotCustom)
    private val btnQrCardCustom: MaterialButton = activity.findViewById(R.id.btnQrCardCustom)
    private val btnQrStrokeCustom: MaterialButton = activity.findViewById(R.id.btnQrStrokeCustom)
    private val btnBalBgCustom: MaterialButton = activity.findViewById(R.id.btnBalBgCustom)
    private val btnBalTextCustom: MaterialButton = activity.findViewById(R.id.btnBalTextCustom)
    private val btnBalStrokeCustom: MaterialButton = activity.findViewById(R.id.btnBalStrokeCustom)

    // ==================================================================================
    // 进入编辑模式前的主界面外观(恢复默认与"跟随主题"都要用)
    // ==================================================================================

    /** 二维码卡片在 XML 里的原始 LayoutParams,启用/停用自定义尺寸时整份换入换出 */
    private val originalQrLp = ConstraintLayout.LayoutParams(
        cardQr.layoutParams as ConstraintLayout.LayoutParams
    )
    private val originalBalanceBg: Int = cardBalance.cardBackgroundColor.defaultColor
    private val originalBalanceText: Int = tvBalance.currentTextColor

    private val primaryColor: Int =
        MaterialColors.getColor(root, com.google.android.material.R.attr.colorPrimary)
    private val onPrimaryColor: Int =
        MaterialColors.getColor(root, com.google.android.material.R.attr.colorOnPrimary)
    private val onSurfaceColor: Int =
        MaterialColors.getColor(root, com.google.android.material.R.attr.colorOnSurface)
    private val onSurfaceVariantColor: Int =
        MaterialColors.getColor(root, com.google.android.material.R.attr.colorOnSurfaceVariant)
    private val outlineVariantColor: Int =
        MaterialColors.getColor(root, com.google.android.material.R.attr.colorOutlineVariant)

    // ==================================================================================
    // 状态
    // ==================================================================================

    /** 编辑模式是否激活(主界面据此拦截返回键与组件点击) */
    var isActive: Boolean = false
        private set

    private var tab: EditTab = EditTab.BG

    private var bgBitmap: Bitmap? = null

    /** 壁纸的模糊副本(已把暗化合成进去):磨砂底板用它,于是卡片是"透出壁纸"而不是被糊掉 */
    private var frostedSource: Bitmap? = null
    private var frostedCacheKeySrc: Bitmap? = null
    private var frostedCacheKeyDim = -1f
    private var frostedCacheKeyDownsample = -1

    private var bgScale = 1.0f
    private var bgTransX = 0f
    private var bgTransY = 0f
    private var bgMatrix: Matrix? = null
    private var bgZoomHintShown = false

    /** 工作位置(占屏比)。编辑期间以它为准,退出时落盘 */
    private var qrRatioX = 0.5f
    private var qrRatioY = GOLDEN_RATIO
    private var balanceRatioX = 0.5f
    private var balanceRatioY = 0.58f

    /** 二维码尺寸被临时换成固定 dp 了(用户缩放过,但还没退出) */
    private var qrSizeForced = false

    /** 真正被用户动过的组件 —— 只有它们才在退出时写入"自定义定位/尺寸" */
    private var qrMoved = false
    private var qrResized = false
    private var balanceMoved = false

    private var panelDock = PanelDock.LEFT
    private var panelYRatio = 0.62f

    /** 底板圆角已经应用过的值,避免每次布局都重建 drawable */
    private var frostedQrRadius = -1
    private var frostedBalanceRadius = -1

    /** 已经挂在两块玻璃底板上的模糊半径(px),同样是"变了才重建 RenderEffect" */
    private var frostedQrBlur = -1
    private var frostedBalanceBlur = -1

    /** 二维码白底板当前裁出来的圆角(px),同样只在变了才重建 */
    private var qrPlateClipRadius = -1f

    private var loggedIn = false
    private var qrVisible = true

    private var scaleDetector: ScaleGestureDetector? = null
    private var gestureDetector: GestureDetector? = null

    private val swatchRows = mutableListOf<SwatchRow>()
    private val tabButtons by lazy { listOf(btnTabBg, btnTabQr, btnTabBalance) }
    private val dotStyleButtons by lazy {
        listOf(btnQrStyleSquare, btnQrStyleRound, btnQrStyleRounded, btnQrStyleLiquid)
    }
    private val dotStyles by lazy {
        listOf(QrDotStyle.SQUARE, QrDotStyle.ROUND, QrDotStyle.ROUNDED, QrDotStyle.LIQUID)
    }

    private val pickWallpaper = activity.registerForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri: Uri? -> if (uri != null) importWallpaper(uri) }

    init {
        installPanelListeners()
        installTabListeners()
        installBackgroundListeners()
        installQrListeners()
        installBalanceListeners()
        installBackgroundGestures()
        installQrGestures()
        installBalanceGestures()
        buildSwatchRows()
        // 约束基准会随布局变化(切栏目、旋转、insets),所以每次布局都要重算 translation
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> applyGeometry() }
    }
    // ==================================================================================
    // 对外接口
    // ==================================================================================

    /**
     * 把当前偏好应用到主界面。登录态与二维码可见性必须由调用方传入 ——
     * 二维码卡片在空态/隐藏态下的样子与"已登录且显示"时不同,这一步依赖会话状态。
     */
    fun applyAppearance(loggedIn: Boolean, qrVisible: Boolean) {
        this.loggedIn = loggedIn
        this.qrVisible = qrVisible
        if (!isActive) {
            // 不在编辑态时,工作值就是持久化的值
            qrRatioX = settings.qrCenterXRatio
            qrRatioY = settings.qrCenterYRatio
            balanceRatioX = settings.balanceCenterXRatio
            balanceRatioY = settings.balanceCenterYRatio
            qrSizeForced = false
        }
        applyWallpaperLayer()
        applyQrCard()
        applyBalanceCard()
        applyFrostedLayers()
        // 底板白纱(磨砂清晰度)是画在位图里的:偏好被设置页改过就得补画一张
        activity.rebuildQrBitmapIfPlateChanged()
        root.post { applyGeometry() }
    }

    /** 进入编辑模式 */
    fun enter() {
        if (isActive) return
        isActive = true
        qrMoved = false
        qrResized = false
        balanceMoved = false
        bgZoomHintShown = false
        overlay.isVisible = true
        panel.isVisible = true
        loadWallpaperBitmap()
        applyAppearance(loggedIn, qrVisible)
        // 捕获当前实际位置作为工作值:从"约束布局"切到"自由摆放"时不该跳一下
        root.post { captureCurrentGeometry() }
        syncControlsFromSettings()
        selectTab(tab)
        applyPanelCollapsed(settings.panelMinimized)
        Toast.makeText(activity, R.string.edit_entered, Toast.LENGTH_SHORT).show()
    }

    /** 退出编辑模式并落盘(只写真正动过的组件) */
    fun exit() {
        if (!isActive) return
        persistGeometry()
        isActive = false
        qrMoved = false
        qrResized = false
        balanceMoved = false
        qrSizeForced = false
        overlay.isVisible = false
        panel.isVisible = false
        hideHelpers()
        applyAppearance(loggedIn, qrVisible)
        Toast.makeText(activity, R.string.edit_saved, Toast.LENGTH_SHORT).show()
    }

    /** 主界面上的组件被点击:编辑模式下切到对应栏目并吞掉这次点击。返回 true = 已消费 */
    fun onComponentTapped(target: EditTab): Boolean {
        if (!isActive) return false
        selectTab(target)
        return true
    }

    /** Activity 销毁:手里的位图不留 */
    fun release() {
        releaseWallpaper()
    }

    /** 捕获当前实际位置为工作值(进入编辑模式时用,避免切换瞬间跳位) */
    private fun captureCurrentGeometry() {
        if (root.width == 0 || root.height == 0) return
        if (!settings.qrCustomPosEnabled) {
            qrRatioX = (absLeft(cardQr) + cardQr.width / 2f) / root.width
            qrRatioY = (absTop(cardQr) + cardQr.height / 2f) / root.height
        }
        if (!settings.balanceCustomPosEnabled) {
            balanceRatioX = (absLeft(cardBalance) + cardBalance.width / 2f) / root.width
            balanceRatioY = (absTop(cardBalance) + cardBalance.height / 2f) / root.height
        }
    }

    // ==================================================================================
    // 应用外观
    // ==================================================================================

    private fun applyWallpaperLayer() {
        // 以"文件在不在"为准,而不是 customBgEnabled:导入是"后台线程写盘 + 主线程接着刷界面"
        // 两段,后一段可能因为 Activity 被回收而整个不执行(相册是个独立页面,回来时我们可能
        // 已经被重建)。这时偏好可能还没写、位图也还没加载,只看偏好就会停在"导入成功却看不见";
        // 看文件则下一次 onResume 自己就补上了。
        if (!wallpaperFile().exists()) {
            releaseWallpaper()
            return
        }
        if (bgBitmap == null) loadWallpaperBitmap()
        val bmp = bgBitmap
        if (bmp == null) {
            ivBg.isVisible = false
            vDim.isVisible = false
            return
        }
        // 必须比对位图本身。"只在 drawable == null 时才 setImageBitmap"是错的:第一张图设进去
        // 之后 drawable 就再也不为 null,于是再导入一张时 ImageView 还挂着旧图,而磨砂底板已经
        // 换成新图 —— 看起来正是"旧图当背景、新图被塞进二维码卡片里"。
        if ((ivBg.drawable as? BitmapDrawable)?.bitmap !== bmp) ivBg.setImageBitmap(bmp)
        ivBg.isVisible = true
        vDim.isVisible = true
        vDim.alpha = settings.bgDimAlpha
        if (!isActive) {
            bgScale = settings.bgScale.coerceIn(BG_MIN_SCALE, BG_MAX_SCALE)
            bgTransX = settings.bgTranslateX
            bgTransY = settings.bgTranslateY
        }
    }

    private fun wallpaperFile(): File = File(activity.filesDir, WALLPAPER_FILE)

    /** 放开手里的壁纸位图(偏好被外部清掉、或文件已经不在了) */
    private fun releaseWallpaper() {
        if (bgBitmap == null && frostedSource == null) return
        frostedSource?.recycle()
        frostedSource = null
        frostedCacheKeySrc = null
        bgBitmap?.recycle()
        bgBitmap = null
        ivBg.setImageBitmap(null)
    }

    private fun applyQrCard() {
        cardQr.radius = dp(settings.qrCardRadiusDp)
        // 描边优先级:用户挑的颜色 > 磨砂时的白色高光 > 主题描边。
        // 磨砂时那道白边是玻璃的"边缘反光",但它不该盖掉用户明确选过的颜色
        cardQr.strokeColor = when {
            settings.qrCardStrokeColor != 0 -> settings.qrCardStrokeColor
            settings.qrFrostedGlass && canFrost() -> Color.argb(GLASS_STROKE_ALPHA, 255, 255, 255)
            else -> outlineVariantColor
        }
        applyQrPlateInset()
        cardQr.setCardBackgroundColor(qrCardPlateColor())
        applyQrCardSize()
        applyQrPlateClip()
        // 二维码上方那颗"二维码有效"药丸由这里统一管可见性:它在别处只被改过颜色与文案,
        // 可见性只此一处,免得两处各写一半(旧版就是没人管,开关关不掉)
        pill.isVisible = settings.qrStatusVisible
    }

    /**
     * 白底板离卡片边缘的距离 = 卡片边距。
     *
     * 用 **layout margin** 而不是 ImageView 的 padding:背景(也就是圆角裁剪用的轮廓)画在
     * 整个 View 的边界上,而 padding 只推图片、不推背景 —— 于是轮廓框住的是整张卡片,白底板
     * 却缩在里面,两者的圆角根本对不上(遮罩是直角、卡片是圆角,这就是"白色遮罩和外框圆角
     * 不一致")。改成 margin 之后 View 的边界本身就是白底板:轮廓 = 白底板 = 图片,三个矩形
     * 重合,圆角自然同心。
     */
    private fun applyQrPlateInset() {
        val pad = dp(settings.qrPaddingDp).roundToInt()
        val lp = ivQr.layoutParams as? FrameLayout.LayoutParams ?: return
        if (lp.leftMargin == pad && lp.topMargin == pad &&
            lp.rightMargin == pad && lp.bottomMargin == pad
        ) {
            return
        }
        lp.setMargins(pad, pad, pad, pad)
        ivQr.layoutParams = lp
        // 白底板尺寸变了,半径要按新的宽度重算
        qrPlateClipRadius = -1f
    }

    /**
     * 位图那层白底的圆角裁剪。
     *
     * 白底板是位图自带的(扫码静区 + HDR 基图),它天生是个方块,嵌在圆角卡片里就是
     * "一块直角的白色浮在圆角卡片上"。这里把 ImageView 裁成圆角,视觉上两者才是一体。
     *
     * 半径取**卡片圆角**,只受一个上限约束:**圆角弧不能吃进定位角**。弧在每条轴上最多
     * 吃进 (1 − 1/√2)·r ≈ 0.29r,所以 r ≤ 3 × 白边宽 —— 留白越小、圆角上限越小。
     *
     * 这里**不再减掉"卡片边距"**。旧版按"同心圆弧"算 r = 卡片圆角 − 边距,于是边距一旦
     * ≥ 卡片圆角(比如 48dp 边距配 48dp 圆角,这是很自然的调法)半径就归零,白底板当场
     * 变回直角 —— 那正是"边距拉大之后白色遮罩又变直角"的来路。同心只是"看起来像同一套
     * 圆角"的一种写法,而"半径归零"是它算不出来时的崩坏,不如老老实实让两者同半径:
     * 内嵌圆角矩形同半径是 Material 卡片里的常规做法,视觉上并不别扭。
     */
    private fun applyQrPlateClip() {
        val limitByMargin = activity.qrQuietPx * 3f
        // 半径再大也不能超过底板短边的一半,否则圆角会自己叠成怪形状
        val limitBySize = min(ivQr.width, ivQr.height) / 2f
        val radius = min(dp(settings.qrCardRadiusDp), min(limitByMargin, limitBySize))
            .coerceAtLeast(0f)
        ivQr.clipToOutline = true
        if (qrPlateClipRadius == radius) return
        qrPlateClipRadius = radius
        ivQr.background = GradientDrawable().apply {
            setColor(Color.TRANSPARENT)
            cornerRadius = radius
        }
    }

    /**
     * 新位图上屏了。**必须重算白底板的圆角**:半径上限取决于白边有多宽,而白边只有在位图
     * 生成之后才知道;不重算的话新位图会一直用首帧那个半径(冷启动时白边未知,算出来是 0),
     * 白底板就带着直角浮在圆角卡片上。
     */
    fun onQrBitmapChanged() {
        applyQrPlateClip()
        // 白边在屏幕上的宽度也会随卡片尺寸变,值显示跟着更新
        renderQrPlateMarginValue()
    }

    /**
     * 卡片底色(留白那一圈的颜色)。
     *
     * 磨砂开着时不再是一块纯色,而是"有色玻璃":卡色按固定浓度压成一层淡彩,叠在模糊壁纸底板上。
     * 旧版这里直接给 TRANSPARENT,于是"卡片颜色"在磨砂下就变成了一个按了没反应的控件 ——
     * 现在它调的是玻璃的色偏(选"透明"就是无色玻璃)。
     *
     * 磨砂的判断**不看登录态与二维码可见性**:把二维码藏起来(=防窥)之后卡片不该突然变回
     * 一块灰色实心板,玻璃质感和背景是连续的。
     */
    private fun qrCardPlateColor(): Int {
        if (settings.qrFrostedGlass && canFrost()) {
            val tint = FROST_TINT_ALPHA * (Color.alpha(settings.qrCardBgColor) / 255f)
            return setAlpha(settings.qrCardBgColor, tint)
        }
        if (!loggedIn || !qrVisible) {
            // 空态/隐藏态且不是玻璃时,沿用原生观感(与 renderSessionState 的既有行为一致)
            return activity.getColor(R.color.md_theme_surface_container)
        }
        val alpha = (settings.qrCardAlpha * 255).roundToInt().coerceIn(0, 255)
        return ColorUtils.setAlphaComponent(settings.qrCardBgColor, alpha)
    }

    /** 自定义定位/缩放期间,尺寸用固定 dp;否则整份换回 XML 的约束 */
    private fun applyQrCardSize() {
        val custom = settings.qrCustomPosEnabled || qrSizeForced
        val lp = cardQr.layoutParams as ConstraintLayout.LayoutParams
        if (custom) {
            val px = dp(settings.qrSizeDp).roundToInt()
            if (lp.width != px || lp.height != px || lp.dimensionRatio != null) {
                lp.width = px
                lp.height = px
                lp.dimensionRatio = null
                cardQr.layoutParams = lp
            }
        } else if (lp.width != originalQrLp.width || lp.dimensionRatio != originalQrLp.dimensionRatio) {
            cardQr.layoutParams = ConstraintLayout.LayoutParams(originalQrLp)
        }
    }

    private fun applyBalanceCard() {
        cardBalance.isVisible = settings.balanceVisible
        cardBalance.radius = dp(settings.balanceCornerRadiusDp)
        cardBalance.strokeColor =
            if (settings.balanceCardStrokeColor != 0) settings.balanceCardStrokeColor
            else outlineVariantColor
        val base = if (settings.balanceBgColor != 0) settings.balanceBgColor else originalBalanceBg
        val fill: Int
        if (settings.balanceFrostedGlass && canFrost()) {
            // 玻璃是"有色的":卡色按不透明度做一层薄纱压在模糊底上,所以那个滑块在磨砂下
            // 依然有意义(旧版这里直接给 TRANSPARENT,滑块就悄悄失效了)
            fill = setAlpha(base, settings.balanceCardAlpha)
        } else {
            val alpha = settings.balanceCardAlpha * (Color.alpha(base) / 255f)
            fill = ColorUtils.setAlphaComponent(base, (alpha * 255).roundToInt().coerceIn(0, 255))
        }
        cardBalance.setCardBackgroundColor(fill)
        // **半透明的卡片必须把 cardElevation 归零**,否则系统画阴影时会在卡片中间挖掉一块:
        // 圆角半径是多少,那块直角镂空就内缩多少(真机 MIUI/Android 16 实测:r=11dp 时缺口
        // 比卡片每边小 27px,半透明卡色下透出的是页面底色,看着正是"遮罩没搞好")。
        // 不透明时阴影是正常的,所以只在真的透光时才放弃它 —— 1dp 的阴影本来也几乎看不见。
        cardBalance.cardElevation =
            if (Color.alpha(fill) == 255) dp(BALANCE_CARD_ELEVATION_DP) else 0f
        tvBalance.setTextColor(
            if (settings.balanceTextColor != 0) settings.balanceTextColor else originalBalanceText
        )
    }

    private fun setAlpha(color: Int, alpha: Float): Int =
        ColorUtils.setAlphaComponent(color, (alpha.coerceIn(0f, 1f) * 255).roundToInt())

    /** 磨砂要有壁纸可模糊 */
    private fun canFrost(): Boolean = bgBitmap != null

    /** 磨砂底板:尺寸与位置在 [updateFrostedLayer] 里跟随卡片 */
    private fun applyFrostedLayers() {
        val src = frostedSource()
        ivFrostedQr.isVisible = settings.qrFrostedGlass && src != null
        ivFrostedBalance.isVisible = settings.balanceFrostedGlass && src != null
        if (src != null) {
            setLayerSource(ivFrostedQr, src)
            setLayerSource(ivFrostedBalance, src)
        }
        // 清晰度(模糊半径)也会变:面板上拖动时走的是这条路,不能等下一次布局
        applyGlassBlur(ivFrostedQr)
        applyGlassBlur(ivFrostedBalance)
    }

    /** 图片身份没变就不重设,免得每次布局都让 ImageView 重建一遍 drawable */
    private fun setLayerSource(layer: ImageView, src: Bitmap) {
        if (!layer.isVisible) return
        if ((layer.drawable as? BitmapDrawable)?.bitmap !== src) layer.setImageBitmap(src)
    }

    /**
     * 玻璃底板要画的位图。
     *
     * API 31+ 直接把原图交给 RenderEffect 去糊(见 [updateFrostedLayer]):硬件高斯模糊,
     * 比"降采样再升采样"干净得多,也不用为磨砂另存一张整屏位图。低版本退回 CPU 那条老路。
     */
    private fun frostedSource(): Bitmap? =
        if (canBlurByGpu()) bgBitmap else buildFrostedSource()

    /** 真模糊要 API 31 的 RenderEffect(挂在底板上,不会糊到二维码本身) */
    private fun canBlurByGpu(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    /** 清晰度 → 模糊半径(px):1.0 几乎不糊,0.3 是一块厚磨砂玻璃 */
    private fun glassBlurRadiusPx(): Float =
        dp(GLASS_BLUR_MIN_DP + (1f - settings.qrFrostClarity) * GLASS_BLUR_RANGE_DP)

    /**
     * 玻璃的渲染效果:先按暗化度压暗、顺手提一点饱和度(玻璃里的颜色总是更"活"),
     * 再高斯模糊。压暗用颜色矩阵的乘法实现,与壁纸外面那层黑色遮罩等价 ——
     * 底板画在遮罩之上,不自己压暗的话玻璃会比周围的壁纸亮一截。
     */
    @RequiresApi(Build.VERSION_CODES.S)
    private fun glassBlurEffect(radiusPx: Float): RenderEffect {
        val dim = 1f - settings.bgDimAlpha.coerceIn(0f, 1f)
        val matrix = ColorMatrix().apply { setSaturation(GLASS_SATURATION) }
        matrix.postConcat(
            ColorMatrix(
                floatArrayOf(
                    dim, 0f, 0f, 0f, 0f,
                    0f, dim, 0f, 0f, 0f,
                    0f, 0f, dim, 0f, 0f,
                    0f, 0f, 0f, 1f, 0f,
                )
            )
        )
        return RenderEffect.createChainEffect(
            RenderEffect.createBlurEffect(radiusPx, radiusPx, Shader.TileMode.CLAMP),
            RenderEffect.createColorFilterEffect(ColorMatrixColorFilter(matrix)),
        )
    }

    /**
     * 玻璃表面的高光:一道左上亮、右下暗的斜向渐变,加一圈半透白描边。
     * 这是"液态玻璃"最容易被眼睛认出来的部分 —— 没有它,模糊图只是"糊",看不出是块玻璃。
     */
    private fun glassSheen(radiusDp: Int): Drawable = GradientDrawable(
        GradientDrawable.Orientation.TL_BR,
        intArrayOf(
            Color.argb(58, 255, 255, 255),
            Color.argb(16, 255, 255, 255),
            Color.argb(0, 255, 255, 255),
            Color.argb(34, 255, 255, 255),
        ),
    ).apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(radiusDp)
        setStroke(dp(1f).roundToInt().coerceAtLeast(1), Color.argb(GLASS_STROKE_ALPHA, 255, 255, 255))
    }

    /**
     * 模糊源 = 壁纸的模糊副本 + 暗化层合成。
     *
     * 用"降采样再升采样"而不是 RenderEffect:后者要 API 31,而且挂在卡片上会把二维码本身
     * 糊掉 —— 这里要糊的始终是卡片背后的壁纸,所以它必须是一张独立的底板视图。
     *
     * 糊到什么程度由磨砂清晰度决定(见 [AppSettings.qrFrostDownsample]):清晰度就是二维码
     * 那一栏里、开着磨砂时的"卡片透明度"滑块 —— 同一个滑块,两种含义。
     */
    private fun buildFrostedSource(): Bitmap? {
        val src = bgBitmap ?: return null
        val dim = settings.bgDimAlpha
        val downsample = settings.qrFrostDownsample
        if (frostedCacheKeySrc === src && frostedCacheKeyDim == dim &&
            frostedCacheKeyDownsample == downsample
        ) {
            return frostedSource
        }
        val small = Bitmap.createScaledBitmap(
            src,
            max(1, src.width / downsample),
            max(1, src.height / downsample),
            true,
        )
        val blurred = Bitmap.createScaledBitmap(small, src.width, src.height, true)
        if (small !== blurred) small.recycle()
        if (dim > 0f) {
            Canvas(blurred).drawColor(Color.argb((dim * 255).roundToInt().coerceIn(0, 255), 0, 0, 0))
        }
        frostedSource?.recycle()
        frostedSource = blurred
        frostedCacheKeySrc = src
        frostedCacheKeyDim = dim
        frostedCacheKeyDownsample = downsample
        return blurred
    }

    // ==================================================================================
    // 定位:约束基准 + translation(每次布局都重算)
    // ==================================================================================

    private fun applyGeometry() {
        if (root.width == 0 || root.height == 0) return

        if (ivBg.isVisible) applyWallpaperMatrix()

        if (qrCustomPosition()) {
            placeCentered(cardQr, root.width * qrRatioX, root.height * qrRatioY)
            // 状态药丸在 XML 里就锚在卡片上方 16dp,跟着卡片平移即可保持这个关系
            pill.translationX = cardQr.translationX
            pill.translationY = cardQr.translationY
        } else {
            resetPlacement(cardQr)
            resetPlacement(pill)
        }

        if (balanceCustomPosition()) {
            placeCentered(cardBalance, root.width * balanceRatioX, root.height * balanceRatioY)
        } else if (qrCustomPosition()) {
            // 二维码被挪走后,余额的约束基准还停在原处会显得"掉队"。
            // 没单独动过就维持设计关系:居中挂在二维码下方
            val left = absLeft(cardQr) + cardQr.width / 2f - cardBalance.width / 2f
            placeClamped(cardBalance, left, absTop(cardQr) + cardQr.height + dp(BALANCE_GAP_DP))
        } else {
            resetPlacement(cardBalance)
        }

        updateFrostedLayer(ivFrostedQr, cardQr, settings.qrCardRadiusDp)
        updateFrostedLayer(ivFrostedBalance, cardBalance, settings.balanceCornerRadiusDp)
        // 白底板的圆角依赖 ImageView 的实际宽度(以及白边有多宽),布局稳定后要再算一次
        applyQrPlateClip()
        // 壁纸的平移/缩放会让标题背后的明暗变化,文字颜色每次都要重判
        applyAdaptiveForeground()

        updateSelectionBoxes()
        applyPanelGeometry()
    }

    /**
     * 位置是否算"自定义"。编辑期间动过就算,于是拖动与 [applyGeometry] 不会互相打架:
     * 拖动只更新比例,落位统一由 geometry 负责。
     */
    private fun qrCustomPosition(): Boolean =
        settings.qrCustomPosEnabled || qrMoved || qrResized

    private fun balanceCustomPosition(): Boolean =
        settings.balanceCustomPosEnabled || balanceMoved

    private fun placeCentered(view: View, centerX: Float, centerY: Float) {
        placeClamped(view, centerX - view.width / 2f, centerY - view.height / 2f)
    }

    /** 位置一律夹在屏幕内:拖不出屏幕,也保证恢复默认后不会落在可视区外 */
    private fun placeClamped(view: View, left: Float, top: Float) {
        val margin = dp(EDGE_MARGIN_DP)
        place(
            view,
            left.coerceIn(margin, max(margin, root.width - view.width - margin)),
            top.coerceIn(margin, max(margin, root.height - view.height - margin)),
        )
    }

    /** translation 的正确算法:目标绝对位置 - 当前约束基准位置 */
    private fun place(view: View, left: Float, top: Float) {
        view.translationX = left - view.left
        view.translationY = top - view.top
    }

    private fun resetPlacement(view: View) {
        view.translationX = 0f
        view.translationY = 0f
    }

    private fun absLeft(view: View): Float = view.left + view.translationX
    private fun absTop(view: View): Float = view.top + view.translationY

    private fun updateFrostedLayer(layer: ImageView, card: View, radiusDp: Int) {
        if (!layer.isVisible) return
        val matrix = bgMatrix ?: return
        if (layer.layoutParams.width != card.width || layer.layoutParams.height != card.height) {
            layer.layoutParams = layer.layoutParams.apply {
                width = card.width
                height = card.height
            }
        }
        // 圆角与高光只在真的变了才重建 drawable:本方法每次布局都会跑,别在这里每帧分配对象
        val applied = if (layer === ivFrostedQr) frostedQrRadius else frostedBalanceRadius
        if (applied != radiusDp) {
            layer.clipToOutline = true
            layer.background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                cornerRadius = dp(radiusDp)
            }
            layer.foreground = glassSheen(radiusDp)
            if (layer === ivFrostedQr) frostedQrRadius = radiusDp else frostedBalanceRadius = radiusDp
        }
        applyGlassBlur(layer)
        val left = absLeft(card)
        val top = absTop(card)
        place(layer, left, top)
        // 底板铺的是整屏壁纸,按 -left/-top 平移,于是它那一格里正是卡片背后的那块壁纸
        layer.imageMatrix = Matrix(matrix).apply { postTranslate(-left, -top) }
    }

    /**
     * 把真正的模糊挂上玻璃底板。
     *
     * 挂在**底板**而不是卡片上是有讲究的:RenderEffect 会把整个 View 的绘制结果糊掉,
     * 挂在卡片上等于把二维码本身也糊了 —— 要糊的始终只是卡片背后的那层壁纸。
     * 半径只在与上次不同时才重建 RenderEffect,否则每次布局都会新分配一个。
     */
    private fun applyGlassBlur(layer: ImageView) {
        if (!canBlurByGpu()) return
        val radius = glassBlurRadiusPx()
        val key = radius.roundToInt()
        val applied = if (layer === ivFrostedQr) frostedQrBlur else frostedBalanceBlur
        if (applied == key) return
        if (layer === ivFrostedQr) frostedQrBlur = key else frostedBalanceBlur = key
        layer.setRenderEffect(glassBlurEffect(radius))
    }

    // ==================================================================================
    // 文字/图标随背景明暗反色
    // ==================================================================================

    /**
     * 壁纸会不会把这几处文字"吃"掉:暗背景上转白、亮背景上转黑。
     *
     * 判据是那块区域背后的**壁纸平均亮度**(已经计入暗化层),采样失败(没有壁纸、或那块
     * 区域根本没被图片盖住)就退回主题色 —— 猜错黑白比用主题色更难看。
     */
    private fun applyAdaptiveForeground() {
        val titleDark = backdropIsDark(tvTitle)
        tvTitle.setTextColor(
            when (titleDark) {
                true -> Color.WHITE
                false -> Color.BLACK
                null -> onSurfaceColor
            }
        )
        val iconColor = when (titleDark) {
            true -> Color.WHITE
            false -> Color.BLACK
            null -> onSurfaceVariantColor
        }
        btnHelp.imageTintList = ColorStateList.valueOf(iconColor)
        btnSettings.imageTintList = ColorStateList.valueOf(iconColor)

        // 卡片里的空态文字与图标跟着卡片背后走:卡片是玻璃时它们正是"浮在壁纸上"的
        val cardFg = when (backdropIsDark(cardQr)) {
            true -> Color.WHITE
            false -> Color.BLACK
            null -> activity.getColor(R.color.md_theme_on_surface_variant)
        }
        tvPlaceholder.setTextColor(cardFg)
        ivPlaceholderIcon.imageTintList = ColorStateList.valueOf(cardFg)
    }

    /** null = 这块视图背后没有壁纸(或视图还没排好),调用方按主题色处理 */
    private fun backdropIsDark(view: View): Boolean? =
        backdropLuminance(view)?.let { it < BACKDROP_DARK_THRESHOLD }

    /**
     * 视图背后那块壁纸的平均亮度(0..1,含暗化)。斜着取 27 个点就够代表"这一片有多亮",
     * 而且 getPixel 只跑 27 次,放在布局回调里也不心疼。
     */
    private fun backdropLuminance(view: View): Float? {
        val bmp = bgBitmap ?: return null
        val matrix = bgMatrix ?: return null
        if (view.width <= 0 || view.height <= 0) return null
        val inverse = Matrix()
        if (!matrix.invert(inverse)) return null

        val left = absLeft(view)
        val top = absTop(view)
        val point = FloatArray(2)
        var sum = 0f
        var count = 0
        val cols = 9
        val rows = 3
        for (i in 0 until cols) {
            for (j in 0 until rows) {
                point[0] = left + view.width * (i + 0.5f) / cols
                point[1] = top + view.height * (j + 0.5f) / rows
                inverse.mapPoints(point)
                val x = point[0].toInt()
                val y = point[1].toInt()
                if (x < 0 || y < 0 || x >= bmp.width || y >= bmp.height) continue
                val color = bmp.getPixel(x, y)
                sum += (
                    0.2126f * Color.red(color) +
                        0.7152f * Color.green(color) +
                        0.0722f * Color.blue(color)
                    ) / 255f
                count++
            }
        }
        if (count == 0) return null
        val dim = 1f - settings.bgDimAlpha.coerceIn(0f, 1f)
        return sum / count * dim
    }

    private fun hideHelpers() {
        guideLineX.isVisible = false
        guideLineY.isVisible = false
        tvSnapToast.isVisible = false
        frameQrSelection.isVisible = false
        viewBalanceSelectionBox.isVisible = false
    }

    // ==================================================================================
    // 壁纸与背景手势
    // ==================================================================================

    private fun loadWallpaperBitmap() {
        val file = wallpaperFile()
        if (!file.exists()) {
            bgBitmap = null
            return
        }
        try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            // 上限就是 WALLPAPER_MAX_DIM,与导入时同一个数。
            // 旧版这里按"屏幕长边"降采样,于是 1920 的图在 1080×2400 的机器上再被砍一半 ——
            // "导进去就糊"有一半是这一步砍出来的
            val sample = decodeSample(bounds.outWidth, bounds.outHeight)
            bgBitmap = BitmapFactory.decodeFile(
                file.absolutePath,
                BitmapFactory.Options().apply { inSampleSize = sample }
            )
        } catch (e: Exception) {
            Log.e(TAG, "加载自定义背景图失败", e)
            bgBitmap = null
        }
    }

    /** 按 2 的幂降采样到长边不超过 [WALLPAPER_MAX_DIM] */
    private fun decodeSample(width: Int, height: Int): Int {
        var sample = 1
        while (width / sample > WALLPAPER_MAX_DIM || height / sample > WALLPAPER_MAX_DIM) {
            sample *= 2
        }
        return sample
    }

    /** 居中填充(cover)+ 用户缩放/平移,并按轴夹紧 —— 图片永远盖住视口,不露底色 */
    private fun applyWallpaperMatrix() {
        val bmp = bgBitmap ?: return
        val w = root.width.toFloat()
        val h = root.height.toFloat()
        if (w <= 0f || h <= 0f) return

        val cover = max(w / bmp.width, h / bmp.height)
        val scale = cover * bgScale
        val maxX = max(0f, (bmp.width * scale - w) / 2f)
        val maxY = max(0f, (bmp.height * scale - h) / 2f)
        bgTransX = bgTransX.coerceIn(-maxX, maxX)
        bgTransY = bgTransY.coerceIn(-maxY, maxY)

        val matrix = Matrix()
        matrix.postScale(scale, scale)
        matrix.postTranslate(
            (w - bmp.width * scale) / 2f + bgTransX,
            (h - bmp.height * scale) / 2f + bgTransY,
        )
        ivBg.imageMatrix = matrix
        bgMatrix = matrix
    }

    /** 某个缩放倍数下可平移的范围 */
    private fun bgPanRange(scale: Float): Pair<Float, Float> {
        val bmp = bgBitmap ?: return 0f to 0f
        val cover = max(root.width / bmp.width.toFloat(), root.height / bmp.height.toFloat())
        val s = cover * scale
        return max(0f, (bmp.width * s - root.width) / 2f) to max(0f, (bmp.height * s - root.height) / 2f)
    }

    /**
     * 以捏合焦点为中心缩放:焦点下的那个图像点按住不动。
     * t(s) = (w - bw·s)/2 + u,于是 u' = f − (s'/s)(f − t(s)) − t(s')。
     */
    private fun zoomAbout(focusX: Float, focusY: Float, targetScale: Float) {
        val bmp = bgBitmap ?: return
        val next = targetScale.coerceIn(BG_MIN_SCALE, BG_MAX_SCALE)
        if (next == bgScale) return
        val k = next / bgScale
        val w = root.width.toFloat()
        val h = root.height.toFloat()
        val tOldX = (w - bmp.width * bgScale) / 2f
        val tOldY = (h - bmp.height * bgScale) / 2f
        val ax = focusX - tOldX - bgTransX
        val ay = focusY - tOldY - bgTransY
        bgScale = next
        bgTransX = focusX - k * ax - (w - bmp.width * next) / 2f
        bgTransY = focusY - k * ay - (h - bmp.height * next) / 2f
        updateScaleSlider()
        applyWallpaperMatrix()
    }

    private fun panBackground(dx: Float, dy: Float) {
        if (bgBitmap == null) return
        if (bgScale <= BG_MIN_SCALE + 0.001f) {
            if (!bgZoomHintShown) {
                bgZoomHintShown = true
                Toast.makeText(activity, R.string.edit_bg_zoom_first, Toast.LENGTH_SHORT).show()
            }
            return
        }
        bgTransX -= dx
        bgTransY -= dy
        applyWallpaperMatrix()

        // 边界吸附:贴到极限时提示一下,顺手把"居中"也做成磁性点
        val (maxX, maxY) = bgPanRange(bgScale)
        val snap = dp(SNAP_DP)
        if (maxX > 0f) {
            bgTransX = snapAxis(bgTransX, maxX, snap, R.string.edit_snap_bg_horizontal)
        }
        if (maxY > 0f) {
            bgTransY = snapAxis(bgTransY, maxY, snap, R.string.edit_snap_bg_vertical)
        }
        applyWallpaperMatrix()
    }

    /** 轴向上的吸附:贴边、贴另一边、回正中 */
    private fun snapAxis(value: Float, limit: Float, snap: Float, edgeMessage: Int): Float {
        // 可平移范围还没有吸附距离大:没有"挪一点"的余地,直接回正中,
        // 否则任何位置都落在吸附区里,图片会被死死吸在某一边
        if (limit <= snap) return 0f
        return when {
            value > limit - snap -> {
                showSnapToast(edgeMessage)
                limit
            }
            value < -limit + snap -> {
                showSnapToast(edgeMessage)
                -limit
            }
            abs(value) < snap -> {
                showSnapToast(R.string.edit_snap_bg_center)
                0f
            }
            else -> value
        }
    }

    private fun importWallpaper(uri: Uri) {
        activity.lifecycleScope.launch(Dispatchers.IO) {
            val ok = try {
                val bytes = activity.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                if (bytes == null) {
                    false
                } else {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                    val sample = decodeSample(bounds.outWidth, bounds.outHeight)
                    val decoded = BitmapFactory.decodeByteArray(
                        bytes, 0, bytes.size,
                        BitmapFactory.Options().apply { inSampleSize = sample },
                    )
                    FileOutputStream(wallpaperFile()).use {
                        decoded.compress(Bitmap.CompressFormat.JPEG, WALLPAPER_JPEG_QUALITY, it)
                    }
                    decoded.recycle()
                    // 新图从"居中填满"开始,不继承上一张的位移。偏好也在 IO 线程里写完:
                    // 写盘成功与"界面知道有这么一张壁纸"必须是同一件事,否则界面那一半被取消
                    // 就会留下"文件在、偏好没写"的中间态
                    settings.customBgEnabled = true
                    settings.bgScale = BG_MIN_SCALE
                    settings.bgTranslateX = 0f
                    settings.bgTranslateY = 0f
                    true
                }
            } catch (e: Exception) {
                Log.e(TAG, "保存背景图失败", e)
                false
            }
            withContext(Dispatchers.Main) {
                if (!ok) {
                    Toast.makeText(activity, R.string.edit_bg_failed, Toast.LENGTH_SHORT).show()
                    return@withContext
                }
                bgScale = BG_MIN_SCALE
                bgTransX = 0f
                bgTransY = 0f
                loadWallpaperBitmap()
                updateScaleSlider()
                applyAppearance(loggedIn, qrVisible)
                Toast.makeText(activity, R.string.edit_bg_applied, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun clearWallpaper() {
        settings.customBgEnabled = false
        wallpaperFile().delete()
        releaseWallpaper()
        // 壁纸没了,磨砂就没有可模糊的东西:开关一并关掉,免得留个"开着却没效果"的状态
        settings.qrFrostedGlass = false
        settings.balanceFrostedGlass = false
        syncControlsFromSettings()
        applyAppearance(loggedIn, qrVisible)
        Toast.makeText(activity, R.string.edit_bg_cleared, Toast.LENGTH_SHORT).show()
    }

    // ==================================================================================
    // 编辑面板
    // ==================================================================================

    /**
     * 拖动/缩放的 onTouch 不调 performClick:这些视图在编辑模式下是拖拽面,不是点击目标。
     * 卡片真正的点击(选中该组件)仍由各自的 setOnClickListener 承担,TalkBack 也走那条路 ——
     * 所以 lint 的 ClickableViewAccessibility 在这里是不适用的,明确抑制而不是补一个语义不对的调用。
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun installPanelListeners() {
        btnPanelDone.setOnClickListener { exit() }
        // 展开与收起是同一个按键:它就是栏首那一颗,收起后仍停在原地(见 applyPanelGeometry)
        btnPanelToggle.setOnClickListener { applyPanelCollapsed(!settings.panelMinimized) }

        var startX = 0f
        var startY = 0f
        var origX = 0f
        var origY = 0f
        panelHeader.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = event.rawX
                    startY = event.rawY
                    origX = panel.x
                    origY = panel.y
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    movePanel(origX + (event.rawX - startX), origY + (event.rawY - startY))
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    // 松手才决定停靠哪边:拖到哪半屏就贴哪边,屏幕中轴留给被编辑的组件
                    panelDock =
                        if (panel.x + panel.width / 2f < root.width / 2f) PanelDock.LEFT else PanelDock.RIGHT
                    settings.panelDock = panelDock
                    panelYRatio = (panel.y / max(1f, root.height.toFloat())).coerceIn(0f, 1f)
                    settings.panelYRatio = panelYRatio
                    applyPanelGeometry()
                    true
                }
                else -> false
            }
        }
    }

    private fun applyPanelCollapsed(collapsed: Boolean) {
        settings.panelMinimized = collapsed
        panelBody.isVisible = !collapsed
        dividerEditor.isVisible = !collapsed
        // 收起后只剩标题栏,宽度由 wrap_content 决定;那颗按钮本身还在原位
        tvPanelTitle.setText(if (collapsed) R.string.edit_panel_minimized_title else R.string.edit_panel_title)
        btnPanelToggle.rotation = if (collapsed) 0f else 180f
        btnPanelToggle.contentDescription = activity.getString(
            if (collapsed) R.string.edit_panel_expand_desc else R.string.edit_panel_minimize_desc
        )
        if (!collapsed) capBodyHeight()
        root.post { applyPanelGeometry() }
    }

    private fun movePanel(x: Float, y: Float) {
        val margin = dp(PANEL_MARGIN_DP)
        place(
            panel,
            x.coerceIn(margin, max(margin, root.width - panel.width - margin)),
            y.coerceIn(margin, max(margin, root.height - panel.height - margin)),
        )
    }

    private fun applyPanelGeometry() {
        if (!panel.isVisible) return
        val collapsed = settings.panelMinimized
        val width = if (collapsed) {
            ViewGroup.LayoutParams.WRAP_CONTENT
        } else {
            min(
                dp(PANEL_WIDTH_DP.toFloat()).roundToInt(),
                root.width - dp(2 * PANEL_MARGIN_DP).roundToInt(),
            )
        }
        if (width != ViewGroup.LayoutParams.WRAP_CONTENT && width > 0 &&
            panel.layoutParams.width != width
        ) {
            panel.layoutParams = panel.layoutParams.apply { this.width = width }
        } else if (collapsed && panel.layoutParams.width != ViewGroup.LayoutParams.WRAP_CONTENT) {
            panel.layoutParams = panel.layoutParams.apply { this.width = ViewGroup.LayoutParams.WRAP_CONTENT }
        }
        // 贴边方向决定栏首的镜像:那颗展开/收起按钮要贴着"贴的那条边",
        // 于是收起(变窄)时它也待在原地 —— 用户看到的就是同一颗按钮
        panelHeader.layoutDirection = if (settings.panelDock == PanelDock.RIGHT) {
            View.LAYOUT_DIRECTION_RTL
        } else {
            View.LAYOUT_DIRECTION_LTR
        }
        val margin = dp(PANEL_MARGIN_DP)
        val left = when (settings.panelDock) {
            PanelDock.LEFT -> margin
            PanelDock.RIGHT -> root.width - panel.width - margin
        }
        val top = (root.height * settings.panelYRatio)
            .coerceIn(margin, max(margin, root.height - panel.height - margin))
        place(panel, left, top)
    }

    /** ScrollView 不认 android:maxHeight,内容高度得在这里封顶,否则面板会长到屏幕外 */
    private fun capBodyHeight() {
        scrollBody.post {
            val cap = (root.height * PANEL_BODY_MAX_HEIGHT_RATIO).roundToInt()
            val content = scrollBody.getChildAt(0)?.height ?: 0
            val target = if (content > cap) cap else ViewGroup.LayoutParams.WRAP_CONTENT
            if (scrollBody.layoutParams.height != target) {
                scrollBody.layoutParams = scrollBody.layoutParams.apply { height = target }
            }
        }
    }

    private fun installTabListeners() {
        btnTabBg.setOnClickListener { selectTab(EditTab.BG) }
        btnTabQr.setOnClickListener { selectTab(EditTab.QR) }
        btnTabBalance.setOnClickListener { selectTab(EditTab.BALANCE) }
    }

    private fun selectTab(target: EditTab) {
        tab = target
        tabBg.isVisible = target == EditTab.BG
        tabQr.isVisible = target == EditTab.QR
        tabBalance.isVisible = target == EditTab.BALANCE
        tabButtons.forEachIndexed { index, button ->
            renderSegment(button, tabIndex(target) == index)
        }
        updateSelectionBoxes()
        capBodyHeight()
        root.post { applyPanelGeometry() }
    }

    private fun tabIndex(target: EditTab): Int = when (target) {
        EditTab.BG -> 0
        EditTab.QR -> 1
        EditTab.BALANCE -> 2
    }

    /** 选中态统一走 backgroundTint(而不是 setBackgroundColor),别跟 XML 里的 tint 打两套 */
    private fun renderSegment(button: MaterialButton, selected: Boolean) {
        button.backgroundTintList =
            ColorStateList.valueOf(if (selected) primaryColor else Color.TRANSPARENT)
        button.setTextColor(if (selected) onPrimaryColor else onSurfaceVariantColor)
    }

    private fun updateSelectionBoxes() {
        if (!isActive) {
            frameQrSelection.isVisible = false
            viewBalanceSelectionBox.isVisible = false
            return
        }
        if (tab == EditTab.QR) {
            frameQrSelection.isVisible = true
            // 选中框比卡片四周各宽出 [SELECTION_SLACK_DP]:右下角手柄的触摸区必须落在
            // 父视图的范围内,否则超出父边界的部分收不到触摸事件(手柄就变得极难点中)
            val slack = dp(SELECTION_SLACK_DP.toFloat()).roundToInt()
            val width = cardQr.width + slack * 2
            val height = cardQr.height + slack * 2
            if (frameQrSelection.layoutParams.width != width ||
                frameQrSelection.layoutParams.height != height
            ) {
                frameQrSelection.layoutParams = frameQrSelection.layoutParams.apply {
                    this.width = width
                    this.height = height
                }
            }
            place(frameQrSelection, absLeft(cardQr) - slack, absTop(cardQr) - slack)
        } else {
            frameQrSelection.isVisible = false
        }
        if (tab == EditTab.BALANCE && settings.balanceVisible) {
            viewBalanceSelectionBox.isVisible = true
            if (viewBalanceSelectionBox.layoutParams.width != cardBalance.width ||
                viewBalanceSelectionBox.layoutParams.height != cardBalance.height
            ) {
                viewBalanceSelectionBox.layoutParams = viewBalanceSelectionBox.layoutParams.apply {
                    width = cardBalance.width
                    height = cardBalance.height
                }
            }
            place(viewBalanceSelectionBox, absLeft(cardBalance), absTop(cardBalance))
        } else {
            viewBalanceSelectionBox.isVisible = false
        }
    }

    private fun showSnapToast(res: Int) {
        tvSnapToast.text = activity.getString(res)
        tvSnapToast.animate().cancel()
        tvSnapToast.isVisible = true
        tvSnapToast.alpha = 1f
        tvSnapToast.animate().alpha(0f).setStartDelay(SNAP_TOAST_MS).setDuration(220L)
            .withEndAction {
                tvSnapToast.isVisible = false
                tvSnapToast.alpha = 1f
            }
            .start()
    }

    // ==================================================================================
    // 背景栏
    // ==================================================================================

    private fun installBackgroundListeners() {
        btnPickBg.setOnClickListener {
            pickWallpaper.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
            )
        }
        btnClearBg.setOnClickListener { clearWallpaper() }

        sliderBgDim.onProgress { progress, fromUser ->
            if (!fromUser) return@onProgress
            val alpha = progress / 100f
            settings.bgDimAlpha = alpha
            vDim.alpha = alpha
            tvBgDimValue.text = activity.getString(R.string.edit_value_percent, progress)
            // 暗化合成在模糊源里,所以要重建磨砂底板
            applyFrostedLayers()
        }
        sliderBgScale.onProgress { progress, fromUser ->
            if (!fromUser) return@onProgress
            // 滑块以视口中心为焦点:缩放时保持画面中心不动
            val target = (BG_MIN_SCALE + progress / 100f).coerceIn(BG_MIN_SCALE, BG_MAX_SCALE)
            val k = target / bgScale
            bgScale = target
            bgTransX *= k
            bgTransY *= k
            settings.bgScale = bgScale
            settings.bgTranslateX = bgTransX
            settings.bgTranslateY = bgTransY
            tvBgScaleValue.text = activity.getString(R.string.edit_value_scale, bgScale)
            applyWallpaperMatrix()
            applyFrostedLayers()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun installBackgroundGestures() {
        scaleDetector = ScaleGestureDetector(
            activity,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    if (!isActive || tab != EditTab.BG) return false
                    zoomAbout(detector.focusX, detector.focusY, bgScale * detector.scaleFactor)
                    applyFrostedLayers()
                    return true
                }
            },
        )
        gestureDetector = GestureDetector(
            activity,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onScroll(
                    e1: MotionEvent?,
                    e2: MotionEvent,
                    distanceX: Float,
                    distanceY: Float,
                ): Boolean {
                    if (!isActive || tab != EditTab.BG) return false
                    panBackground(distanceX, distanceY)
                    applyFrostedLayers()
                    return true
                }
            },
        )
        root.setOnTouchListener { _, event ->
            if (!isActive) return@setOnTouchListener false
            if (tab != EditTab.BG) {
                // 空白处轻点回到背景栏(组件自己会先把手势消费掉)
                if (event.actionMasked == MotionEvent.ACTION_UP) selectTab(EditTab.BG)
                return@setOnTouchListener true
            }
            scaleDetector?.onTouchEvent(event)
            gestureDetector?.onTouchEvent(event)
            true
        }
    }

    // ==================================================================================
    // 二维码栏
    // ==================================================================================

    private fun installQrListeners() {
        sliderQrAlpha.onProgress { progress, fromUser ->
            if (!fromUser) return@onProgress
            val value = (30 + progress) / 100f
            settings.qrCardAlpha = value
            tvQrAlphaValue.text =
                activity.getString(R.string.edit_value_percent, (value * 100).roundToInt())
            applyQrCard()
            if (settings.qrFrostedGlass) {
                // 磨砂时这个滑块是清晰度:白纱浓淡写在位图里,模糊量写在底板里,两边都要重做
                activity.rebuildQrBitmap()
                applyFrostedLayers()
            }
        }
        sliderQrRadius.onProgress { progress, fromUser ->
            if (!fromUser) return@onProgress
            settings.qrCardRadiusDp = progress
            tvQrRadiusValue.text = activity.getString(R.string.edit_value_dp, progress)
            applyQrCard()
            updateSelectionBoxes()
        }
        sliderQrPadding.onProgress { progress, fromUser ->
            if (!fromUser) return@onProgress
            settings.qrPaddingDp = progress
            tvQrPaddingValue.text = activity.getString(R.string.edit_value_dp, progress)
            applyQrCard()
        }
        sliderQrPlateMargin.onProgress { progress, fromUser ->
            if (!fromUser) return@onProgress
            settings.qrPlateMargin = AppSettings.QR_PLATE_MARGIN_MIN + progress
            // 白边宽度就是位图里的静区,所以改它必须重画位图(重画完圆角半径也会跟着重算)
            activity.rebuildQrBitmap()
            renderQrPlateMarginValue()
        }
        switchQrFrosted.setOnCheckedChangeListener { _, checked ->
            if (checked && !canFrost()) {
                // 没壁纸时磨砂无从谈起:把开关退回去并说明,而不是留个静默无效的开关
                switchQrFrosted.isChecked = false
                Toast.makeText(activity, R.string.edit_qr_frosted_no_wallpaper, Toast.LENGTH_SHORT).show()
                return@setOnCheckedChangeListener
            }
            settings.qrFrostedGlass = checked
            renderQrAlphaRow()
            applyQrCard()
            applyFrostedLayers()
            // 底板的白纱浓淡是画在位图里的:开关一变,位图也得重画一张
            activity.rebuildQrBitmap()
        }
        dotStyleButtons.forEachIndexed { index, button ->
            button.setOnClickListener { selectDotStyle(dotStyles[index]) }
        }
        btnQrStrokeTheme.setOnClickListener {
            settings.qrCardStrokeColor = 0
            refreshSwatches()
            applyQrCard()
        }
        switchQrStatus.setOnCheckedChangeListener { _, checked ->
            settings.qrStatusVisible = checked
            applyQrCard()
        }
        btnResetQrPos.setOnClickListener {
            settings.qrCustomPosEnabled = false
            settings.qrCenterXRatio = 0.5f
            settings.qrCenterYRatio = GOLDEN_RATIO
            settings.qrSizeDp = 240
            qrMoved = false
            qrResized = false
            qrSizeForced = false
            qrRatioX = 0.5f
            qrRatioY = GOLDEN_RATIO
            applyAppearance(loggedIn, qrVisible)
            root.post { captureCurrentGeometry() }
        }
    }

    /**
     * 那一行滑块在两个栏目里是同一件事的两个说法:不磨砂时调卡片不透明度,磨砂时调清晰度
     * (清晰度越低,背后那张壁纸糊得越狠、白纱越透)。标签跟着状态走,免得滑块"看着在调透明度,
     * 实际在调糊".
     */
    private fun renderQrAlphaRow() {
        val frosted = settings.qrFrostedGlass
        tvQrAlphaLabel.setText(if (frosted) R.string.edit_qr_clarity else R.string.edit_qr_alpha)
        sliderQrAlpha.contentDescription = activity.getString(
            if (frosted) R.string.edit_qr_clarity else R.string.edit_qr_alpha
        )
    }

    /**
     * 白边那一条滑块的值显示成**屏幕上的 dp** —— "几个模块"对用户没有意义,他看到的是
     * 那圈白有多宽。宽度按当前卡片尺寸实时换算,所以卡片被缩放之后它也跟着变。
     */
    private fun renderQrPlateMarginValue() {
        tvQrPlateMarginValue.text = activity.getString(R.string.edit_value_dp, activity.qrQuietDp)
        sliderQrPlateMargin.contentDescription = activity.getString(R.string.edit_qr_plate_margin)
    }

    private fun selectDotStyle(style: QrDotStyle) {
        if (settings.qrDotStyle == style) return
        settings.qrDotStyle = style
        renderDotStyleButtons()
        // 码点造型变了要重画位图;位图属于会话流程,重画交给 Activity
        activity.rebuildQrBitmap()
    }

    /** 二维码卡片拖拽:吸附屏幕中轴与黄金分割线 */
    @SuppressLint("ClickableViewAccessibility")
    private fun installQrGestures() {
        var startX = 0f
        var startY = 0f
        var origLeft = 0f
        var origTop = 0f
        cardQr.setOnTouchListener { view, event ->
            if (!isActive || tab != EditTab.QR) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = event.rawX
                    startY = event.rawY
                    origLeft = absLeft(cardQr)
                    origTop = absTop(cardQr)
                    view.parent?.requestDisallowInterceptTouchEvent(true)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    var left = origLeft + (event.rawX - startX)
                    var top = origTop + (event.rawY - startY)
                    val snap = dp(SNAP_DP)

                    val centerX = left + cardQr.width / 2f
                    if (abs(centerX - root.width / 2f) < snap) {
                        left = root.width / 2f - cardQr.width / 2f
                        guideLineX.x = root.width / 2f
                        guideLineX.isVisible = true
                        showSnapToast(R.string.edit_snap_screen_center)
                    } else {
                        guideLineX.isVisible = false
                    }

                    val goldenY = root.height * GOLDEN_RATIO
                    val centerY = top + cardQr.height / 2f
                    if (abs(centerY - goldenY) < snap) {
                        top = goldenY - cardQr.height / 2f
                        guideLineY.y = goldenY
                        guideLineY.isVisible = true
                        showSnapToast(R.string.edit_snap_golden)
                    } else {
                        guideLineY.isVisible = false
                    }

                    if (!qrMoved) {
                        // 从约束布局切到自由摆放:先记住当前尺寸,切换时不会跳一下
                        if (!settings.qrCustomPosEnabled) settings.qrSizeDp = px2dp(cardQr.width)
                        qrMoved = true
                    }
                    updateRatiosFrom(cardQr, left, top) { x, y ->
                        qrRatioX = x
                        qrRatioY = y
                    }
                    applyGeometry()
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    guideLineX.isVisible = false
                    guideLineY.isVisible = false
                    true
                }
                else -> false
            }
        }

        // 右下角手柄:等比缩放,中心不动。手柄本身 48dp 的可点区(见 layout_edit_overlay),
        // 视觉圆点仍只有 22dp —— 旧版它就是 24dp 大小、还一半探出选中框外面,几乎点不中
        var resizeStartX = 0f
        var resizeStartY = 0f
        var resizeStartSize = 0
        handleResize.setOnTouchListener { _, event ->
            if (!isActive || tab != EditTab.QR) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    resizeStartX = event.rawX
                    resizeStartY = event.rawY
                    resizeStartSize = cardQr.width
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - resizeStartX
                    val dy = event.rawY - resizeStartY
                    // 斜着拖要跟手:取两个方向上位移更大的那个,而不是只看横轴
                    val delta = if (abs(dx) >= abs(dy)) dx else dy
                    val target = resizeStartSize + delta * 2f
                    val size = target
                        .coerceIn(dp(QR_MIN_SIZE_DP.toFloat()), dp(QR_MAX_SIZE_DP.toFloat()))
                        .roundToInt()
                    if (size != cardQr.width) {
                        if (!qrResized) {
                            if (!settings.qrCustomPosEnabled) settings.qrSizeDp = px2dp(cardQr.width)
                            qrResized = true
                            qrSizeForced = true
                        }
                        settings.qrSizeDp = px2dp(size)
                        applyQrCardSize()
                        applyQrPlateClip()
                    }
                    true
                }
                else -> false
            }
        }
    }

    /** 把视图的目标位置换算回"占屏比"工作值 */
    private fun updateRatiosFrom(view: View, left: Float, top: Float, assign: (Float, Float) -> Unit) {
        val cx = left + view.width / 2f
        val cy = top + view.height / 2f
        assign(
            (cx / max(1f, root.width.toFloat())).coerceIn(0f, 1f),
            (cy / max(1f, root.height.toFloat())).coerceIn(0f, 1f),
        )
    }

    // ==================================================================================
    // 余额栏
    // ==================================================================================

    private fun installBalanceListeners() {
        sliderBalAlpha.onProgress { progress, fromUser ->
            if (!fromUser) return@onProgress
            val alpha = (20 + progress) / 100f
            settings.balanceCardAlpha = alpha
            tvBalAlphaValue.text =
                activity.getString(R.string.edit_value_percent, (alpha * 100).roundToInt())
            applyBalanceCard()
        }
        sliderBalRadius.onProgress { progress, fromUser ->
            if (!fromUser) return@onProgress
            settings.balanceCornerRadiusDp = progress
            tvBalRadiusValue.text = activity.getString(R.string.edit_value_dp, progress)
            applyBalanceCard()
            updateSelectionBoxes()
        }
        switchBalFrosted.setOnCheckedChangeListener { _, checked ->
            if (checked && !canFrost()) {
                switchBalFrosted.isChecked = false
                Toast.makeText(activity, R.string.edit_qr_frosted_no_wallpaper, Toast.LENGTH_SHORT).show()
                return@setOnCheckedChangeListener
            }
            settings.balanceFrostedGlass = checked
            applyBalanceCard()
            applyFrostedLayers()
        }
        switchBalVisible.setOnCheckedChangeListener { _, checked ->
            settings.balanceVisible = checked
            applyBalanceCard()
            root.post { applyGeometry() }
        }
        btnBalBgTheme.setOnClickListener {
            settings.balanceBgColor = 0
            refreshSwatches()
            applyBalanceCard()
        }
        btnBalTextTheme.setOnClickListener {
            settings.balanceTextColor = 0
            refreshSwatches()
            applyBalanceCard()
        }
        btnBalStrokeTheme.setOnClickListener {
            settings.balanceCardStrokeColor = 0
            refreshSwatches()
            applyBalanceCard()
        }
        btnResetBalPos.setOnClickListener {
            settings.balanceCustomPosEnabled = false
            settings.balanceCenterXRatio = 0.5f
            settings.balanceCenterYRatio = 0.58f
            balanceMoved = false
            balanceRatioX = 0.5f
            balanceRatioY = 0.58f
            applyAppearance(loggedIn, qrVisible)
            root.post { captureCurrentGeometry() }
        }
    }

    /** 余额胶囊拖拽:吸附二维码中轴、屏幕中轴与"二维码下方推荐间距" */
    @SuppressLint("ClickableViewAccessibility")
    private fun installBalanceGestures() {
        var startX = 0f
        var startY = 0f
        var origLeft = 0f
        var origTop = 0f
        cardBalance.setOnTouchListener { view, event ->
            if (!isActive || tab != EditTab.BALANCE) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = event.rawX
                    startY = event.rawY
                    origLeft = absLeft(cardBalance)
                    origTop = absTop(cardBalance)
                    view.parent?.requestDisallowInterceptTouchEvent(true)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    var left = origLeft + (event.rawX - startX)
                    var top = origTop + (event.rawY - startY)
                    val snap = dp(SNAP_DP)
                    val qrCenterX = absLeft(cardQr) + cardQr.width / 2f
                    val centerX = left + cardBalance.width / 2f
                    when {
                        abs(centerX - qrCenterX) < snap -> {
                            left = qrCenterX - cardBalance.width / 2f
                            guideLineX.x = qrCenterX
                            guideLineX.isVisible = true
                            showSnapToast(R.string.edit_snap_qr_center)
                        }
                        abs(centerX - root.width / 2f) < snap -> {
                            left = root.width / 2f - cardBalance.width / 2f
                            guideLineX.x = root.width / 2f
                            guideLineX.isVisible = true
                            showSnapToast(R.string.edit_snap_screen_center)
                        }
                        else -> guideLineX.isVisible = false
                    }
                    val recommendedTop = absTop(cardQr) + cardQr.height + dp(BALANCE_GAP_DP)
                    if (abs(top - recommendedTop) < snap) {
                        top = recommendedTop
                        guideLineY.y = recommendedTop
                        guideLineY.isVisible = true
                        showSnapToast(R.string.edit_snap_recommended_gap)
                    } else {
                        guideLineY.isVisible = false
                    }
                    balanceMoved = true
                    updateRatiosFrom(cardBalance, left, top) { x, y ->
                        balanceRatioX = x
                        balanceRatioY = y
                    }
                    applyGeometry()
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    guideLineX.isVisible = false
                    guideLineY.isVisible = false
                    true
                }
                else -> false
            }
        }
    }

    // ==================================================================================
    // 色板
    // ==================================================================================

    private fun buildSwatchRows() {
        swatchRows += SwatchRow(rowQrDotColors, R.array.edit_qr_dot_colors, { settings.qrDotColor }) { picked ->
            settings.qrDotColor = picked
            refreshContrast()
            // 码点颜色变了要重画位图
            activity.rebuildQrBitmap()
        }
        swatchRows += SwatchRow(rowQrCardColors, R.array.edit_qr_card_colors, { settings.qrCardBgColor }) { picked ->
            settings.qrCardBgColor = picked
            refreshContrast()
            applyQrCard()
        }
        swatchRows += SwatchRow(rowQrStrokeColors, R.array.edit_stroke_colors, { settings.qrCardStrokeColor }) { picked ->
            settings.qrCardStrokeColor = picked
            refreshSwatchSelection()
            applyQrCard()
        }
        swatchRows += SwatchRow(rowBalBgColors, R.array.edit_balance_bg_colors, { settings.balanceBgColor }) { picked ->
            settings.balanceBgColor = picked
            refreshSwatchSelection()
            applyBalanceCard()
        }
        swatchRows += SwatchRow(rowBalTextColors, R.array.edit_balance_text_colors, { settings.balanceTextColor }) { picked ->
            settings.balanceTextColor = picked
            refreshSwatchSelection()
            applyBalanceCard()
        }
        swatchRows += SwatchRow(rowBalStrokeColors, R.array.edit_stroke_colors, { settings.balanceCardStrokeColor }) { picked ->
            settings.balanceCardStrokeColor = picked
            refreshSwatchSelection()
            applyBalanceCard()
        }

        // 每排色点右边那颗"自定义":色板里的常用色仍然一步可达,这里只是把范围放开
        // 每排色点右边那颗"自定义":色板里的常用色仍然一步可达,这里只是把范围放开
        bindCustomColor(
            btnQrDotCustom,
            R.string.edit_qr_dot_color,
            R.array.edit_qr_dot_colors,
            initial = { settings.qrDotColor },
        ) { picked ->
            settings.qrDotColor = picked
            refreshContrast()
            activity.rebuildQrBitmap()
        }
        bindCustomColor(
            btnQrCardCustom,
            R.string.edit_qr_card_color,
            R.array.edit_qr_card_colors,
            initial = { settings.qrCardBgColor },
        ) { picked ->
            settings.qrCardBgColor = picked
            refreshContrast()
            applyQrCard()
        }
        // 后面几排的"跟随主题"值(0)不是颜色,给选色卡一个能看见的起点,不然它会从黑色开始
        bindCustomColor(
            btnQrStrokeCustom,
            R.string.edit_qr_stroke_color,
            R.array.edit_stroke_colors,
            initial = { settings.qrCardStrokeColor.takeIf { it != 0 } ?: outlineVariantColor },
        ) { picked ->
            settings.qrCardStrokeColor = picked
            applyQrCard()
        }
        bindCustomColor(
            btnBalBgCustom,
            R.string.edit_balance_bg_color,
            R.array.edit_balance_bg_colors,
            initial = { settings.balanceBgColor.takeIf { it != 0 } ?: originalBalanceBg },
        ) { picked ->
            settings.balanceBgColor = picked
            applyBalanceCard()
        }
        bindCustomColor(
            btnBalTextCustom,
            R.string.edit_balance_text_color,
            R.array.edit_balance_text_colors,
            initial = { settings.balanceTextColor.takeIf { it != 0 } ?: originalBalanceText },
        ) { picked ->
            settings.balanceTextColor = picked
            applyBalanceCard()
        }
        bindCustomColor(
            btnBalStrokeCustom,
            R.string.edit_balance_stroke_color,
            R.array.edit_stroke_colors,
            initial = { settings.balanceCardStrokeColor.takeIf { it != 0 } ?: outlineVariantColor },
        ) { picked ->
            settings.balanceCardStrokeColor = picked
            applyBalanceCard()
        }
    }

    /**
     * 把一个"自定义"按钮接到选色卡上。
     *
     * 选完统一走 [refreshSwatches]:色点行自己的点击回调里会 refresh 那一排,而选色卡是外部入口,
     * 得让所有排的选中环一起重画,否则色点改成了自定义色、环却还留在原来的预设色上。
     */
    private fun bindCustomColor(
        button: MaterialButton,
        titleRes: Int,
        paletteRes: Int,
        initial: () -> Int,
        onPicked: (Int) -> Unit,
    ) {
        button.setOnClickListener {
            ColorPickerDialog.show(activity, titleRes, initial(), paletteRes) { picked ->
                onPicked(picked)
                refreshSwatches()
            }
        }
    }

    private fun refreshSwatches() {
        refreshSwatchSelection()
        refreshContrast()
    }

    private fun refreshSwatchSelection() {
        swatchRows.forEach { it.refresh() }
        // "跟随主题"按钮的选中态 = 该偏好回到 0(哨兵值)
        renderSegment(btnBalBgTheme, settings.balanceBgColor == 0)
        renderSegment(btnBalTextTheme, settings.balanceTextColor == 0)
        renderSegment(btnQrStrokeTheme, settings.qrCardStrokeColor == 0)
        renderSegment(btnBalStrokeTheme, settings.balanceCardStrokeColor == 0)
    }

    /** 码点与卡色太接近就提示可能扫不出来(只提示,不阻止 —— 反相码是合法玩法) */
    private fun refreshContrast() {
        val dot = settings.qrDotColor
        val card = ColorUtils.setAlphaComponent(settings.qrCardBgColor, 255)
        tvQrContrast.isVisible = ColorUtils.calculateContrast(dot, card) < CONTRAST_MIN
    }

    private fun renderDotStyleButtons() {
        val selectedIndex = dotStyles.indexOf(settings.qrDotStyle).coerceAtLeast(0)
        dotStyleButtons.forEachIndexed { index, button ->
            renderSegment(button, index == selectedIndex)
        }
    }

    /** 一行可选颜色:一个圆点一个色,选中项加主题色环 */
    private inner class SwatchRow(
        container: LinearLayout,
        colorsRes: Int,
        private val current: () -> Int,
        private val onPick: (Int) -> Unit,
    ) {
        /**
         * 用 obtainTypedArray + getColor 而不是 getIntArray:色板项在编译后是"颜色引用"
         * (aapt2 不把它折成字面量),而 getIntArray 只认整型条目,遇到引用会读出 0。
         * getColor 会把引用解析掉,两种编码都对。
         */
        private val colors: IntArray = activity.resources.obtainTypedArray(colorsRes).let { array ->
            IntArray(array.length()) { index -> array.getColor(index, Color.TRANSPARENT) }
                .also { array.recycle() }
        }
        private val swatches = mutableListOf<View>()

        init {
            colors.forEach { color ->
                val swatch = View(activity).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        dp(26f).roundToInt(),
                        dp(26f).roundToInt(),
                    ).apply { marginEnd = dp(6f).roundToInt() }
                    contentDescription = colorDescription(color)
                    setOnClickListener {
                        onPick(color)
                        refresh()
                    }
                }
                container.addView(swatch)
                swatches += swatch
            }
            refresh()
        }

        fun refresh() {
            val selected = current()
            swatches.forEachIndexed { index, view ->
                val color = colors.getOrElse(index) { Color.TRANSPARENT }
                view.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(color)
                    // 选中的环用主题色;未选中的用细描边,让浅色圆点在浅色面板上也看得见
                    setStroke(
                        dp(if (color == selected) 2f else 1f).roundToInt(),
                        if (color == selected) primaryColor else onSurfaceVariantColor,
                    )
                }
            }
        }

        private fun colorDescription(color: Int): String = when (color) {
            Color.TRANSPARENT -> activity.getString(R.string.edit_color_transparent)
            else -> String.format(Locale.US, "#%06X", 0xFFFFFF and color)
        }
    }

    // ==================================================================================
    // 状态同步与落盘
    // ==================================================================================

    /** 打开面板时把控件拨到当前偏好,避免滑块停在旧位置却显示新值 */
    private fun syncControlsFromSettings() {
        sliderBgDim.progress = (settings.bgDimAlpha * 100).roundToInt().coerceIn(0, 80)
        tvBgDimValue.text = activity.getString(R.string.edit_value_percent, sliderBgDim.progress)
        updateScaleSlider()

        sliderQrAlpha.progress = ((settings.qrCardAlpha * 100).roundToInt() - 30).coerceIn(0, 70)
        tvQrAlphaValue.text =
            activity.getString(R.string.edit_value_percent, (settings.qrCardAlpha * 100).roundToInt())
        sliderQrRadius.progress = settings.qrCardRadiusDp.coerceIn(0, 48)
        tvQrRadiusValue.text = activity.getString(R.string.edit_value_dp, settings.qrCardRadiusDp)
        sliderQrPadding.progress = settings.qrPaddingDp.coerceIn(0, 48)
        tvQrPaddingValue.text = activity.getString(R.string.edit_value_dp, settings.qrPaddingDp)
        sliderQrPlateMargin.progress = (settings.qrPlateMargin - AppSettings.QR_PLATE_MARGIN_MIN)
            .coerceIn(0, AppSettings.QR_PLATE_MARGIN_MAX - AppSettings.QR_PLATE_MARGIN_MIN)
        renderQrPlateMarginValue()
        setCheckedIfChanged(switchQrFrosted, settings.qrFrostedGlass)
        setCheckedIfChanged(switchQrStatus, settings.qrStatusVisible)
        renderQrAlphaRow()
        renderDotStyleButtons()

        sliderBalAlpha.progress = ((settings.balanceCardAlpha * 100).roundToInt() - 20).coerceIn(0, 80)
        tvBalAlphaValue.text =
            activity.getString(R.string.edit_value_percent, (settings.balanceCardAlpha * 100).roundToInt())
        sliderBalRadius.progress = settings.balanceCornerRadiusDp.coerceIn(0, 40)
        tvBalRadiusValue.text = activity.getString(R.string.edit_value_dp, settings.balanceCornerRadiusDp)
        setCheckedIfChanged(switchBalFrosted, settings.balanceFrostedGlass)
        setCheckedIfChanged(switchBalVisible, settings.balanceVisible)

        refreshSwatches()
    }

    /** 只在真的不同时才赋值,免得触发监听器(以及"磨砂没壁纸"那条回退提示) */
    private fun setCheckedIfChanged(switch: MaterialSwitch, checked: Boolean) {
        if (switch.isChecked != checked) switch.isChecked = checked
    }

    private fun updateScaleSlider() {
        sliderBgScale.progress = ((bgScale - BG_MIN_SCALE) * 100).roundToInt().coerceIn(0, 200)
        tvBgScaleValue.text = activity.getString(R.string.edit_value_scale, bgScale)
    }

    /**
     * 退出时落盘。关键:**只写真正动过的组件**。
     *
     * 旧实现无条件把两个 customPos 置 true,于是"进编辑模式什么都不动直接点完成"也会
     * 把布局从"约束+百分比"永久切成绝对坐标,只能靠"恢复默认"回去。
     */
    private fun persistGeometry() {
        if (qrMoved || qrResized) {
            // customPosEnabled 在这里同时表示"尺寸与位置都别再用 XML 约束"
            settings.qrCustomPosEnabled = true
            settings.qrCenterXRatio = qrRatioX
            settings.qrCenterYRatio = qrRatioY
            settings.qrSizeDp = px2dp(cardQr.width)
        }
        if (balanceMoved) {
            settings.balanceCustomPosEnabled = true
            settings.balanceCenterXRatio = balanceRatioX
            settings.balanceCenterYRatio = balanceRatioY
        }
        if (bgBitmap != null) {
            settings.bgScale = bgScale
            settings.bgTranslateX = bgTransX
            settings.bgTranslateY = bgTransY
        }
    }

    // ==================================================================================
    // 小工具
    // ==================================================================================

    private fun dp(value: Float): Float = value * activity.resources.displayMetrics.density
    private fun dp(value: Int): Float = dp(value.toFloat())
    private fun px2dp(px: Int): Int = (px / activity.resources.displayMetrics.density).roundToInt()

    /** 只关心"用户拖动"时的回调,省掉每个滑块都要写的三个空方法 */
    private fun SeekBar.onProgress(handler: (progress: Int, fromUser: Boolean) -> Unit) {
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) =
                handler(progress, fromUser)

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
    }
}
