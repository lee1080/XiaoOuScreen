package com.car.xiaoouscreen.ui.slot

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import androidx.annotation.ColorInt
import androidx.core.graphics.ColorUtils
import com.car.xiaoouscreen.ui.CanvasRenderUtils
import java.util.Locale
import kotlin.math.abs

/**
 * 正式版「座舱温度」渲染器（100% 纯原生 Canvas · 零 GC）
 *
 * 严格使用实车总线采集到的座舱温度（`ctx.carCabinTempC`，来自 `0x2140f1cc` 等真实传感器通道），
 * 绝不以空调设定温度或模拟假数据伪装显示：
 * - 有实测数据时：居中大字显示座舱实时温度 + `0~40℃` 体感色带指示条 + 与车外实测温度对比（温差）；
 * - 暂未收到实车温度时：清晰显示 `-- ℃`，并标明车外温度对比与通道 `0x2140f1cc` 待上报状态，便于上车实测定位。
 *
 * 布局严格位于 A / C 对称 405×384 安全区内（Y ∈ [78, 282]），完全避让左下角微型档位岛（Y = 314..374）。
 */
class CabinTempSlotRenderer : XiaoOuSlotRenderer {

    override val type: XiaoOuSlotType = XiaoOuSlotType.CABIN_TEMP

    companion object {
        private const val BAR_WIDTH = 246f
        private const val BAR_HEIGHT = 7f
        private const val TEMP_MIN_C = 0f
        private const val TEMP_MAX_C = 40f
        private const val COMFORT_LOW_C = 20f
        private const val COMFORT_HIGH_C = 26f
        private const val UNIT_GAP = 6f
    }

    private val colorCold = Color.parseColor("#38BDF8")
    private val colorCool = Color.parseColor("#60A5FA")
    private val colorComfort = Color.parseColor("#34D399")
    private val colorWarm = Color.parseColor("#FBBF24")
    private val colorHot = Color.parseColor("#FB7185")
    private val colorWaiting = Color.parseColor("#94A3B8")
    private val colorTrackBg = Color.parseColor("#0F172A")

    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E2E8F0")
        textSize = 22f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textAlign = Paint.Align.LEFT
    }

    private val valuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 78f
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        textAlign = Paint.Align.LEFT
    }

    private val unitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#CBD5E1")
        textSize = 32f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textAlign = Paint.Align.LEFT
    }

    private val comparePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E2E8F0")
        textSize = 22f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }

    private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#CBD5E1")
        textSize = 18f
        typeface = Typeface.DEFAULT
        textAlign = Paint.Align.CENTER
    }

    private val pillBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#0F172A")
    }

    private val pillBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.2f
        color = Color.WHITE
    }

    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.4f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val iconFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val trackBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.1f
        color = Color.WHITE
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val comfortZonePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = colorComfort
    }

    private val dotHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val headerPillRect = RectF()
    private val trackRect = RectF()
    private val fillRect = RectF()
    private val comfortRect = RectF()
    private val thermometerStemRect = RectF()

    private val headerTitleText = "座舱温度"
    private var cachedHeaderTitleWidth = titlePaint.measureText(headerTitleText)

    private var cachedCabinTempC: Float = Float.NaN
    private var cachedOutsideTempC: Float = Float.NaN
    private var cachedHasData = false
    private var cachedValueText = "--"
    private var cachedUnitText = "℃"
    private var cachedValueWidth = valuePaint.measureText(cachedValueText)
    private var cachedUnitWidth = unitPaint.measureText(cachedUnitText)
    private var cachedCompareText = "等待车辆温度通道上报"
    private var cachedHintText = "通道 0x2140f1cc · 可开空调触发"
    @ColorInt
    private var cachedAccentColor: Int = colorWaiting
    private var cachedProgress = 0f

    private var cachedShaderLeft = Float.NaN
    private var cachedShaderWidth = Float.NaN
    private var barGradient: LinearGradient? = null

    override fun invalidateData() {
        cachedCabinTempC = Float.NaN
        cachedOutsideTempC = Float.NaN
        cachedHasData = false
        cachedValueText = "--"
        cachedValueWidth = valuePaint.measureText(cachedValueText)
        cachedCompareText = "等待车辆温度通道上报"
        cachedHintText = "通道 0x2140f1cc · 可开空调触发"
        cachedAccentColor = colorWaiting
        cachedProgress = 0f
    }

    private fun updateCachedState(cabinTempC: Float?, outsideTempC: Float?) {
        val cabinVal = cabinTempC ?: Float.NaN
        val outsideVal = outsideTempC ?: Float.NaN
        val cabinSame = (cabinVal.isNaN() && cachedCabinTempC.isNaN()) || cabinVal == cachedCabinTempC
        val outsideSame = (outsideVal.isNaN() && cachedOutsideTempC.isNaN()) || outsideVal == cachedOutsideTempC
        if (cabinSame && outsideSame) return

        cachedCabinTempC = cabinVal
        cachedOutsideTempC = outsideVal
        cachedHasData = cabinTempC != null

        if (cabinTempC != null) {
            cachedValueText = String.format(Locale.US, "%.1f", cabinTempC)
            cachedAccentColor = accentColorFor(cabinTempC)
            cachedProgress = ((cabinTempC - TEMP_MIN_C) / (TEMP_MAX_C - TEMP_MIN_C)).coerceIn(0f, 1f)
            cachedCompareText = if (outsideTempC != null) {
                val delta = cabinTempC - outsideTempC
                val deltaAbs = abs(delta)
                val outsideStr = String.format(Locale.US, "%.1f", outsideTempC)
                val deltaStr = String.format(Locale.US, "%.1f", deltaAbs)
                when {
                    deltaAbs < 0.2f -> "车外 ${outsideStr}℃ · 内外同温"
                    delta > 0f -> "车外 ${outsideStr}℃ · 车内高 ${deltaStr}℃"
                    else -> "车外 ${outsideStr}℃ · 车内低 ${deltaStr}℃"
                }
            } else {
                "体感 ${comfortGradeFor(cabinTempC)} · 车外 --"
            }
            cachedHintText = "实车总线 0x2140f1cc · 实时监测"
        } else {
            cachedValueText = "--"
            cachedAccentColor = colorWaiting
            cachedProgress = 0f
            cachedCompareText = if (outsideTempC != null) {
                val outsideStr = String.format(Locale.US, "%.1f", outsideTempC)
                "车外实测 ${outsideStr}℃ · 车内待上报"
            } else {
                "等待车辆温度通道上报"
            }
            cachedHintText = "通道 0x2140f1cc · 可开空调触发"
        }

        cachedValueWidth = valuePaint.measureText(cachedValueText)
        cachedUnitWidth = unitPaint.measureText(cachedUnitText)
    }

    @ColorInt
    private fun accentColorFor(tempC: Float): Int = when {
        tempC < 15f -> colorCold
        tempC < 20f -> colorCool
        tempC <= 26f -> colorComfort
        tempC <= 30f -> colorWarm
        else -> colorHot
    }

    private fun comfortGradeFor(tempC: Float): String = when {
        tempC < 15f -> "偏冷"
        tempC < 20f -> "清凉"
        tempC <= 26f -> "舒适"
        tempC <= 30f -> "偏暖"
        else -> "偏热"
    }

    override fun draw(
        canvas: Canvas,
        region: XiaoOuSlotRegion,
        ctx: XiaoOuSlotRenderContext,
        alphaFactor: Float
    ) {
        val masterAlpha = (255f * alphaFactor).toInt().coerceIn(0, 255)
        if (masterAlpha <= 0) return

        updateCachedState(ctx.carCabinTempC, ctx.carOutsideTempC)

        val cx = region.centerX

        // 1. 顶部徽章胶囊（Y = 76..110）：温度计图标 + 「座舱温度」
        drawHeaderBadge(canvas, cx, 93f, masterAlpha)

        // 2. 中央大号座舱温度 + ℃ 单位（Y ≈ 184 baseline）
        val totalNumberW = cachedValueWidth + UNIT_GAP + cachedUnitWidth
        val valueStartX = cx - totalNumberW * 0.5f
        val valueBaselineY = 184f

        valuePaint.color = if (cachedHasData) Color.WHITE else Color.parseColor("#E2E8F0")
        CanvasRenderUtils.drawTextWithBrightBackdropShadow(
            canvas,
            cachedValueText,
            valueStartX,
            valueBaselineY,
            valuePaint,
            if (cachedHasData) masterAlpha else (masterAlpha * 0.92f).toInt(),
            0.78f,
            220
        )

        unitPaint.color = if (cachedHasData) {
            ColorUtils.blendARGB(Color.WHITE, cachedAccentColor, 0.32f)
        } else {
            Color.parseColor("#CBD5E1")
        }
        val unitY = if (cachedHasData) valueBaselineY - 22f else valueBaselineY - 12f
        CanvasRenderUtils.drawTextWithBrightBackdropShadow(
            canvas,
            cachedUnitText,
            valueStartX + cachedValueWidth + UNIT_GAP,
            unitY,
            unitPaint,
            (masterAlpha * 0.96f).toInt(),
            0.75f,
            205
        )

        // 3. 体感温域指示条（Y = 208..215）
        drawThermalBar(canvas, cx, 211f, masterAlpha)

        // 4. 车内外温差对比行（Y = 247）
        comparePaint.color = if (cachedHasData) Color.WHITE else Color.parseColor("#F1F5F9")
        CanvasRenderUtils.drawTextWithBrightBackdropShadow(
            canvas,
            cachedCompareText,
            cx,
            247f,
            comparePaint,
            (masterAlpha * 0.96f).toInt(),
            0.82f,
            215
        )

        // 5. 底部总线通道提示（Y = 274）
        hintPaint.color = if (cachedHasData) {
            ColorUtils.blendARGB(Color.WHITE, cachedAccentColor, 0.18f)
        } else {
            Color.parseColor("#E2E8F0")
        }
        CanvasRenderUtils.drawTextWithBrightBackdropShadow(
            canvas,
            cachedHintText,
            cx,
            274f,
            hintPaint,
            (masterAlpha * 0.92f).toInt(),
            0.85f,
            215
        )
    }

    private fun drawHeaderBadge(canvas: Canvas, cx: Float, centerY: Float, masterAlpha: Int) {
        val iconW = 18f
        val gap = 8f
        val contentW = iconW + gap + cachedHeaderTitleWidth
        val pillW = contentW + 30f
        val pillH = 34f
        headerPillRect.set(
            cx - pillW * 0.5f,
            centerY - pillH * 0.5f,
            cx + pillW * 0.5f,
            centerY + pillH * 0.5f
        )

        pillBgPaint.alpha = (masterAlpha * 0.58f).toInt()
        canvas.drawRoundRect(headerPillRect, pillH * 0.5f, pillH * 0.5f, pillBgPaint)

        pillBorderPaint.color = ColorUtils.blendARGB(Color.WHITE, cachedAccentColor, 0.35f)
        pillBorderPaint.alpha = (masterAlpha * 0.40f).toInt()
        canvas.drawRoundRect(headerPillRect, pillH * 0.5f, pillH * 0.5f, pillBorderPaint)

        // 温度计小图标
        val contentStartX = cx - contentW * 0.5f
        val thermCx = contentStartX + 7f
        val bulbY = centerY + 5f
        val topY = centerY - 8.5f

        iconPaint.color = cachedAccentColor
        iconPaint.alpha = masterAlpha
        iconFillPaint.color = cachedAccentColor
        iconFillPaint.alpha = masterAlpha

        // 外轮廓管柱 + 底部圆球
        thermometerStemRect.set(thermCx - 3f, topY, thermCx + 3f, bulbY - 1f)
        canvas.drawRoundRect(thermometerStemRect, 3f, 3f, iconPaint)
        canvas.drawCircle(thermCx, bulbY, 4.4f, iconFillPaint)
        // 右侧刻度线
        canvas.drawLine(thermCx + 5.5f, topY + 2.5f, thermCx + 8.5f, topY + 2.5f, iconPaint)
        canvas.drawLine(thermCx + 5.5f, topY + 6.5f, thermCx + 7.8f, topY + 6.5f, iconPaint)

        titlePaint.color = Color.parseColor("#F8FAFC")
        val fm = titlePaint.fontMetrics
        val textBaselineY = centerY - (fm.ascent + fm.descent) * 0.5f
        CanvasRenderUtils.drawTextWithSoftShadow(
            canvas,
            headerTitleText,
            contentStartX + iconW + gap,
            textBaselineY,
            titlePaint,
            (masterAlpha * 0.96f).toInt(),
            0f,
            1.5f,
            170
        )
    }

    private fun drawThermalBar(canvas: Canvas, cx: Float, centerY: Float, masterAlpha: Int) {
        val left = cx - BAR_WIDTH * 0.5f
        val top = centerY - BAR_HEIGHT * 0.5f
        val right = cx + BAR_WIDTH * 0.5f
        val bottom = centerY + BAR_HEIGHT * 0.5f
        val radius = BAR_HEIGHT * 0.5f

        trackRect.set(left, top, right, bottom)
        trackPaint.color = colorTrackBg
        trackPaint.alpha = (masterAlpha * 0.62f).toInt()
        canvas.drawRoundRect(trackRect, radius, radius, trackPaint)

        // 20~26°C 舒适区淡色标记带
        val comfortStartRatio = (COMFORT_LOW_C - TEMP_MIN_C) / (TEMP_MAX_C - TEMP_MIN_C)
        val comfortEndRatio = (COMFORT_HIGH_C - TEMP_MIN_C) / (TEMP_MAX_C - TEMP_MIN_C)
        comfortRect.set(
            left + BAR_WIDTH * comfortStartRatio,
            top + 1f,
            left + BAR_WIDTH * comfortEndRatio,
            bottom - 1f
        )
        comfortZonePaint.alpha = (masterAlpha * 0.34f).toInt()
        canvas.drawRoundRect(comfortRect, radius, radius, comfortZonePaint)

        if (cachedHasData) {
            if (cachedShaderLeft != left || cachedShaderWidth != BAR_WIDTH || barGradient == null) {
                cachedShaderLeft = left
                cachedShaderWidth = BAR_WIDTH
                barGradient = LinearGradient(
                    left,
                    0f,
                    right,
                    0f,
                    intArrayOf(colorCold, colorComfort, colorWarm, colorHot),
                    floatArrayOf(0f, 0.52f, 0.72f, 1f),
                    Shader.TileMode.CLAMP
                )
            }
            val fillEnd = (left + BAR_WIDTH * cachedProgress).coerceAtLeast(left + BAR_HEIGHT)
            fillRect.set(left, top, fillEnd, bottom)
            fillPaint.shader = barGradient
            fillPaint.alpha = (masterAlpha * 0.94f).toInt()
            canvas.drawRoundRect(fillRect, radius, radius, fillPaint)

            val dotX = left + BAR_WIDTH * cachedProgress
            dotHaloPaint.color = cachedAccentColor
            dotHaloPaint.alpha = (masterAlpha * 0.42f).toInt()
            canvas.drawCircle(dotX, centerY, 8.5f, dotHaloPaint)

            dotPaint.color = Color.WHITE
            dotPaint.alpha = masterAlpha
            canvas.drawCircle(dotX, centerY, 4.5f, dotPaint)
        }

        trackBorderPaint.alpha = (masterAlpha * 0.28f).toInt()
        canvas.drawRoundRect(trackRect, radius, radius, trackBorderPaint)
    }
}
