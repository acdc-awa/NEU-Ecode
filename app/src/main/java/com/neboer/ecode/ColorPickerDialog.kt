package com.neboer.ecode

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 选色卡:三个 HSV 滑块 + 一排常用颜色,任意挑一个颜色。
 *
 * 为什么要有它:面板上那排色点只能选到预设的那几种,想配一个与壁纸呼应的颜色就没辙。
 * 预设色板**保留在它里面**(点一下直接选中),所以常用色仍然一步可达,新增的只是
 * "再往右拖一拖"的自由度。
 *
 * **只调 RGB,不调透明度**:卡片/文字的不透明度各自有专门的滑块(卡片透明度、背景不透明度),
 * 选色卡再来一个 alpha 就是同一个量开两个入口,必然打架。要透明就用那些滑块,或者直接挑
 * "透明"那枚色点。
 *
 * 用 HSV 而不是 RGB 三滑块:人挑颜色是按"什么色相、多艳、多亮"想的,不是按红绿蓝分量想的。
 */
object ColorPickerDialog {

    private const val HUE_MAX = 360
    private const val PERCENT_MAX = 100

    /**
     * [paletteRes] 是色板数组资源:同一个栏目在面板上用的是哪一套,这里就用哪一套,
     * 于是"常用色"在两个地方完全一致。
     */
    fun show(
        activity: Activity,
        titleRes: Int,
        initialColor: Int,
        paletteRes: Int,
        onPicked: (Int) -> Unit,
    ) {
        val view = activity.layoutInflater.inflate(R.layout.dialog_color_picker, null)
        val rowPalette: LinearLayout = view.findViewById(R.id.rowPickerPalette)
        val preview: View = view.findViewById(R.id.viewPickerPreview)
        val tvHex: TextView = view.findViewById(R.id.tvPickerHex)
        val sliderHue: SeekBar = view.findViewById(R.id.sliderPickerHue)
        val sliderSat: SeekBar = view.findViewById(R.id.sliderPickerSat)
        val sliderValue: SeekBar = view.findViewById(R.id.sliderPickerValue)

        // 当前色。HSV 是唯一真源:滑块改它,点色板也写回它 —— 两边都只是它的视图
        val hsv = FloatArray(3)
        // 初始值可能带 alpha(色板里的"透明"),本对话框只管 RGB,所以按不透明处理
        Color.colorToHSV(initialColor or 0xFF000000.toInt(), hsv)

        fun currentColor(): Int = Color.HSVToColor(hsv)

        fun render() {
            val color = currentColor()
            preview.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(color)
                setStroke(dp(activity, 1.5f), ColorUtils.blendARGB(color, Color.BLACK, 0.3f))
            }
            tvHex.text = String.format(Locale.US, "#%06X", 0xFFFFFF and color)
        }

        /** 把 HSV 推回滑块。setProgress 会回调 fromUser=false,监听里直接忽略,不会回环 */
        fun pushSliders() {
            sliderHue.progress = hsv[0].roundToInt()
            sliderSat.progress = hsv[1].roundToInt()
            sliderValue.progress = hsv[2].roundToInt()
            render()
        }

        fun onSlider(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
            if (!fromUser) return
            when (seekBar.id) {
                R.id.sliderPickerHue -> hsv[0] = progress.toFloat()
                R.id.sliderPickerSat -> hsv[1] = progress.toFloat()
                R.id.sliderPickerValue -> hsv[2] = progress.toFloat()
            }
            render()
        }

        val listener = object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (seekBar != null) onSlider(seekBar, progress, fromUser)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}

            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        }
        sliderHue.max = HUE_MAX
        sliderSat.max = PERCENT_MAX
        sliderValue.max = PERCENT_MAX
        sliderHue.setOnSeekBarChangeListener(listener)
        sliderSat.setOnSeekBarChangeListener(listener)
        sliderValue.setOnSeekBarChangeListener(listener)

        // 常用色:与面板上那排色点同源,点一下把 HSV 换成它
        activity.resources.obtainTypedArray(paletteRes).let { array ->
            for (index in 0 until array.length()) {
                val color = array.getColor(index, Color.TRANSPARENT)
                val swatch = View(activity).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        dp(activity, 26f),
                        dp(activity, 26f),
                    ).apply { marginEnd = dp(activity, 6f) }
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(color)
                        setStroke(
                            dp(activity, 1f),
                            ColorUtils.blendARGB(Color.WHITE, Color.BLACK, 0.3f),
                        )
                    }
                    contentDescription = String.format(Locale.US, "#%06X", 0xFFFFFF and color)
                    setOnClickListener {
                        Color.colorToHSV(color or 0xFF000000.toInt(), hsv)
                        pushSliders()
                    }
                }
                rowPalette.addView(swatch)
            }
            array.recycle()
        }

        pushSliders()

        MaterialAlertDialogBuilder(activity)
            .setTitle(titleRes)
            .setView(view)
            .setNegativeButton(R.string.edit_color_cancel, null)
            .setPositiveButton(R.string.edit_color_confirm) { _, _ -> onPicked(currentColor()) }
            .show()
    }

    private fun dp(activity: Activity, value: Float): Int =
        (value * activity.resources.displayMetrics.density).roundToInt().coerceAtLeast(1)
}
