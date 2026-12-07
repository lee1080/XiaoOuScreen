package com.car.xiaoouscreen.ui.slot

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import androidx.annotation.ColorInt
import androidx.core.graphics.ColorUtils
import com.car.xiaoouscreen.domain.WeatherSceneConfig
import com.car.xiaoouscreen.ui.CanvasRenderUtils
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 天气信息双温对比渲染器（严格零 GC，适配 A / C 对称 405×384 安全区域）
 *
 * 精简大字对比排版，提高行车场景远距离可读性：
 * - 顶行信息：左 `[云] 车外·天气 风向风级 体感温度`，右 `[车] 座舱`（`20f` 放大高对比）；
 * - 中央焦点：左右中轴对称大字温度（`86f / 78f`）+ 中央纯温差胶囊（`+12°` / `-5°` / `0°` / `--°`）；
 * - 底部感知：`日期简写 周X | 舱内 · <状态>`（按座舱实测温度判定，或分钟级降水预警）；
 * - 音乐模式顶部展示小时间（`70f`），无音乐 / 大时钟模式自动隐藏并垂直居中放大呈现。
 */
class WeatherSlotRenderer : XiaoOuSlotRenderer {

    override val type: XiaoOuSlotType = XiaoOuSlotType.WEATHER

    companion object {
        private const val CONTENT_WIDTH = 384f
        private const val HEADER_BASE_SIZE = 20f
        private const val HEADER_MID_SIZE = 18.5f
        private const val HEADER_COMPACT_SIZE = 16.5f
        private const val BOTTOM_DATE_SIZE = 23.5f
        private const val BOTTOM_STATUS_SIZE = 22.5f
        private const val BOTTOM_COMPACT_SIZE = 19.5f
    }

    private data class ThermalComfort(
        val label: String,
        @ColorInt val color: Int
    )

    private val comfortExtremeCold = ThermalComfort("极冷", Color.parseColor("#38BDF8"))
    private val comfortCold = ThermalComfort("偏冷", Color.parseColor("#60A5FA"))
    private val comfortCool = ThermalComfort("微凉", Color.parseColor("#2DD4BF"))
    private val comfortNice = ThermalComfort("适宜", Color.parseColor("#34D399"))
    private val comfortWarm = ThermalComfort("偏暖", Color.parseColor("#FBBF24"))
    private val comfortHot = ThermalComfort("偏热", Color.parseColor("#FB923C"))
    private val comfortExtremeHot = ThermalComfort("酷热", Color.parseColor("#F87171"))
    private val comfortWaiting = ThermalComfort("待接入", Color.parseColor("#94A3B8"))

    private val colorLightningGlow = Color.parseColor("#F0ABFC")
    private val colorNeutralPill = Color.parseColor("#94A3B8")
    private val colorEqualPill = Color.parseColor("#34D399")
    private val colorDividerLine = Color.WHITE
    private val colorDateSep = Color.parseColor("#94A3B8")

    private val smallTimePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 70f
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        textAlign = Paint.Align.LEFT
        color = Color.WHITE
    }

    private val headerPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = HEADER_BASE_SIZE
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textAlign = Paint.Align.LEFT
        color = Color.parseColor("#E2E8F0")
    }

    private val headerRightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = HEADER_BASE_SIZE
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textAlign = Paint.Align.LEFT
        color = Color.parseColor("#E2E8F0")
    }

    private val tempBigPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 86f
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        textAlign = Paint.Align.LEFT
        color = Color.WHITE
    }

    private val pillTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 18.5f
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        textAlign = Paint.Align.CENTER
        color = Color.WHITE
    }

    private val datePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = BOTTOM_DATE_SIZE
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        letterSpacing = 0.01f
        textAlign = Paint.Align.LEFT
        color = Color.WHITE
    }

    private val bottomSubPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = BOTTOM_STATUS_SIZE
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        letterSpacing = 0.01f
        textAlign = Paint.Align.LEFT
        color = Color.parseColor("#F1F5F9")
    }

    private val bottomComfortPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = BOTTOM_STATUS_SIZE
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        letterSpacing = 0.01f
        textAlign = Paint.Align.LEFT
        color = comfortNice.color
    }

    private val iconStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.75f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = Color.parseColor("#CBD5E1")
    }

    private val pillBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val pillBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.25f
    }

    private val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f
        color = colorDividerLine
    }

    private val pillRect = RectF()
    private val tempBounds = Rect()

    // 预构建轻量矢量图标 Path（绘制阶段仅 translate + scale，零内存分配）
    private val cloudIconPath = Path().apply {
        moveTo(3.5f, 0f)
        lineTo(13.0f, 0f)
        cubicTo(15.2f, 0f, 16.5f, -1.3f, 16.5f, -3.2f)
        cubicTo(16.5f, -4.9f, 15.2f, -6.2f, 13.4f, -6.3f)
        cubicTo(13.0f, -8.8f, 10.9f, -10.5f, 8.4f, -10.5f)
        cubicTo(6.1f, -10.5f, 4.2f, -8.9f, 3.8f, -6.6f)
        cubicTo(1.7f, -6.5f, 0.2f, -5.0f, 0.2f, -3.2f)
        cubicTo(0.2f, -1.4f, 1.6f, 0f, 3.5f, 0f)
        close()
    }

    private val carIconPath = Path().apply {
        moveTo(1.5f, -2.2f)
        lineTo(1.5f, -4.2f)
        lineTo(4.0f, -4.6f)
        lineTo(6.5f, -7.8f)
        lineTo(12.2f, -7.8f)
        lineTo(14.8f, -4.6f)
        lineTo(16.8f, -4.0f)
        lineTo(17.2f, -2.2f)
        close()
    }

    // 零 GC 字符串与测量宽度缓存
    private var lastConfig: WeatherSceneConfig? = null
    private var lastOutsideTempC = Float.NaN
    private var lastCabinTempC = Float.NaN
    private var lastDateStr = ""
    private var dataDirty = true

    private var cachedOutsideHeaderText = "车外·--"
    private var cachedOutsideHeaderSize = HEADER_BASE_SIZE
    private val cachedCabinHeaderText = "座舱"
    private var cachedCabinHeaderWidth = headerRightPaint.measureText(cachedCabinHeaderText)

    private var cachedOutsideTempText = "--°"
    private var cachedCabinTempText = "\u2013\u2013°"
    private var cachedCabinValueColor = comfortWaiting.color

    private var cachedDeltaText = "--°"
    @ColorInt
    private var cachedDeltaColor = colorNeutralPill
    private var cachedDeltaTextWidth = pillTextPaint.measureText(cachedDeltaText)

    private var cachedOutsideComfort: ThermalComfort = comfortNice
    private var cachedCabinComfort: ThermalComfort = comfortWaiting
    private var cachedHasCabinTemp = false

    private var cachedDisplayDateStr = ""
    private var cachedDateWidth = 0f
    private val cachedDateSepText = " | "
    private val cachedDateSepWidth = bottomSubPaint.measureText(cachedDateSepText)
    private val cachedBottomPrefixText = "舱内 · "
    private val cachedBottomPrefixWidth = bottomSubPaint.measureText(cachedBottomPrefixText)

    private var cachedHasValidRainAlert = false
    private var cachedRainSourceText = ""
    private var cachedRainMaxWidth = -1f
    private var cachedRainDrawText = ""
    private var cachedRainTextSize = BOTTOM_STATUS_SIZE

    private var lastLeftAnchorX = 140.5f

    override fun invalidateData() {
        dataDirty = true
    }

    override fun getLastLeftAnchorX(): Float = lastLeftAnchorX

    private fun comfortForTemp(temp: Float): ThermalComfort {
        return when {
            temp < 0f -> comfortExtremeCold
            temp < 10f -> comfortCold
            temp < 18f -> comfortCool
            temp <= 26f -> comfortNice
            temp <= 31f -> comfortWarm
            temp <= 35f -> comfortHot
            else -> comfortExtremeHot
        }
    }

    private fun updateCacheIfNeeded(ctx: XiaoOuSlotRenderContext) {
        val cfg = ctx.currentConfig
        val outsideTemp = ctx.carOutsideTempC ?: cfg.temperatureCelsius
        val cabinTemp = ctx.carCabinTempC
        val cabinVal = cabinTemp ?: Float.NaN
        val outsideChanged = !outsideTemp.isNaN() && outsideTemp != lastOutsideTempC
        val cabinChanged = (cabinVal.isNaN() != lastCabinTempC.isNaN()) ||
            (!cabinVal.isNaN() && cabinVal != lastCabinTempC)

        if (dataDirty || lastConfig !== cfg || outsideChanged || cabinChanged) {
            dataDirty = false
            lastConfig = cfg
            lastOutsideTempC = outsideTemp
            lastCabinTempC = cabinVal

            val outsideInt = outsideTemp.roundToInt()
            cachedOutsideComfort = comfortForTemp(outsideTemp)
            cachedOutsideTempText = "${outsideInt}°"

            cachedHasCabinTemp = cabinTemp != null && !cabinTemp.isNaN() && !cabinTemp.isInfinite()
            if (cachedHasCabinTemp && cabinTemp != null) {
                val cabinInt = cabinTemp.roundToInt()
                val deltaInt = cabinInt - outsideInt
                cachedCabinComfort = comfortForTemp(cabinTemp)
                cachedCabinTempText = "${cabinInt}°"
                cachedCabinValueColor = if (cachedCabinComfort == comfortNice) {
                    Color.WHITE
                } else {
                    cachedCabinComfort.color
                }
                when {
                    deltaInt > 0 -> {
                        cachedDeltaText = "+${deltaInt}°"
                        cachedDeltaColor = if (cachedCabinComfort == comfortNice) comfortWarm.color else cachedCabinComfort.color
                    }
                    deltaInt < 0 -> {
                        cachedDeltaText = "${deltaInt}°"
                        cachedDeltaColor = if (cachedCabinComfort == comfortNice) comfortCold.color else cachedCabinComfort.color
                    }
                    else -> {
                        cachedDeltaText = "0°"
                        cachedDeltaColor = colorEqualPill
                    }
                }
            } else {
                cachedCabinComfort = comfortWaiting
                cachedCabinTempText = "\u2013\u2013°"
                cachedCabinValueColor = comfortWaiting.color
                cachedDeltaText = "--°"
                cachedDeltaColor = colorNeutralPill
            }

            cachedDeltaTextWidth = pillTextPaint.measureText(cachedDeltaText)

            // 精简左侧顶行文案并尽可能维持 20f 放大字号：车外·天气 风向风级 体感X°
            val weatherDesc = cfg.weatherDescription.ifBlank { "未知" }
            val windDir = cfg.windDirectionText.trim()
            val windScale = cfg.windScaleText.trim()
            val windSummary = if (windScale.isNotBlank()) {
                "$windDir$windScale"
            } else {
                "${cfg.windSpeedKmh.roundToInt()}km/h"
            }
            val rawHeader = "车外·$weatherDesc $windSummary 体感${cfg.feelsLikeCelsius.roundToInt()}°"
            val rightTotalWidth = 26f + cachedCabinHeaderWidth
            val maxLeftWidth = (CONTENT_WIDTH - rightTotalWidth - 26f - 12f).coerceAtLeast(180f)

            headerPaint.textSize = HEADER_BASE_SIZE
            if (headerPaint.measureText(rawHeader) <= maxLeftWidth) {
                cachedOutsideHeaderText = rawHeader
                cachedOutsideHeaderSize = HEADER_BASE_SIZE
            } else {
                headerPaint.textSize = HEADER_MID_SIZE
                if (headerPaint.measureText(rawHeader) <= maxLeftWidth) {
                    cachedOutsideHeaderText = rawHeader
                    cachedOutsideHeaderSize = HEADER_MID_SIZE
                } else {
                    headerPaint.textSize = HEADER_COMPACT_SIZE
                    cachedOutsideHeaderSize = HEADER_COMPACT_SIZE
                    cachedOutsideHeaderText = if (headerPaint.measureText(rawHeader) <= maxLeftWidth) {
                        rawHeader
                    } else {
                        TextUtils.ellipsize(rawHeader, headerPaint, maxLeftWidth, TextUtils.TruncateAt.END)
                            .toString()
                    }
                }
            }
            headerPaint.textSize = HEADER_BASE_SIZE

            val rawSummary = cfg.minuteRainSummary
            cachedHasValidRainAlert = cfg.isMinuteRainActive &&
                !rawSummary.isNullOrBlank() &&
                !rawSummary.contains("无降水") &&
                !rawSummary.contains("没有降水")
            val summaryText = rawSummary.orEmpty().trim()
            cachedRainSourceText = if (cachedHasValidRainAlert) {
                if (summaryText.startsWith("🌧️") || summaryText.startsWith("🌧")) {
                    summaryText
                } else {
                    "🌧️ $summaryText"
                }
            } else {
                ""
            }
            cachedRainMaxWidth = -1f
        }

        if (ctx.dateStr != lastDateStr) {
            lastDateStr = ctx.dateStr
            cachedDisplayDateStr = ctx.dateStr.replace("星期", "周")
            cachedDateWidth = datePaint.measureText(cachedDisplayDateStr)
            cachedRainMaxWidth = -1f
        }
    }

    override fun draw(
        canvas: Canvas,
        region: XiaoOuSlotRegion,
        ctx: XiaoOuSlotRenderContext,
        alphaFactor: Float
    ) {
        val clampedAlpha = alphaFactor.coerceIn(0f, 1f)
        if (clampedAlpha <= 0.005f) return

        updateCacheIfNeeded(ctx)

        val lyricsP = if (ctx.showSmallTimeInWeatherSlot) ctx.lyricsModeProgress.coerceIn(0f, 1f) else 0f
        val contentLeft = (region.centerX - CONTENT_WIDTH * 0.5f).coerceAtLeast(region.leftX + 10f)
        val contentRight = (contentLeft + CONTENT_WIDTH).coerceAtMost(region.rightX - 10f)
        val contentCenterX = (contentLeft + contentRight) * 0.5f
        lastLeftAnchorX = contentLeft

        // 取消进度条后垂直空间大幅释放：3~4 行高对比放大排版，底部避让 Y = 314f 档位岛
        val timeBaselineY = 102f
        val headerBaselineY = lerp(114f, 142f, lyricsP)
        val tempTextSize = lerp(86f, 78f, lyricsP)
        val tempBaselineY = lerp(210f, 228f, lyricsP)
        val bottomBaselineY = lerp(274f, 286f, lyricsP)

        // 0. 音乐模式顶部小时间（大时钟模式下完全隐藏）
        if (lyricsP > 0.005f) {
            drawSmallTime(canvas, ctx, contentLeft, timeBaselineY, lyricsP, clampedAlpha)
        }

        // 1. 顶行放大精简信息：[云] 车外·阴天 东北风3级 体感15°     [车] 座舱
        drawHeaderRow(canvas, contentLeft, contentRight, headerBaselineY, clampedAlpha)

        // 2. 中轴对称大号双温 + 紧凑纯温差胶囊（+12° / --°）
        drawTemperaturesAndDelta(
            canvas = canvas,
            leftX = contentLeft,
            rightX = contentRight,
            centerX = contentCenterX,
            baselineY = tempBaselineY,
            tempSize = tempTextSize,
            lyricsP = lyricsP,
            clampedAlpha = clampedAlpha
        )

        // 3. 底部放大日期与座舱环境感知：12月07日 周一 | 舱内 · <状态>
        drawBottomRow(canvas, contentLeft, contentRight, bottomBaselineY, clampedAlpha)
    }

    private fun drawSmallTime(
        canvas: Canvas,
        ctx: XiaoOuSlotRenderContext,
        leftX: Float,
        baselineY: Float,
        lyricsP: Float,
        clampedAlpha: Float
    ) {
        val tProgress = ctx.transitionProgress.coerceIn(0f, 1f)
        val textColor = ColorUtils.blendARGB(
            ctx.previousConfig.clockTextColor,
            ctx.currentConfig.clockTextColor,
            tProgress
        )
        val glowColor = ColorUtils.blendARGB(
            ctx.previousConfig.clockGlowColor,
            ctx.currentConfig.clockGlowColor,
            tProgress
        )
        val finalTextColor = if (ctx.lightningActive && ctx.lightningIntensity > 0.35f) Color.WHITE else textColor
        val finalGlowColor = if (ctx.lightningActive) colorLightningGlow else glowColor

        val alphaInt = (lyricsP * 255f * clampedAlpha).toInt().coerceIn(0, 255)
        smallTimePaint.color = finalTextColor
        val glowAlphaInt = (Color.alpha(finalGlowColor) * lyricsP * clampedAlpha).toInt().coerceIn(0, 255)
        if (glowAlphaInt > 0 && ctx.currentConfig.clockGlowRadius > 0.5f) {
            CanvasRenderUtils.drawTextWithHaloAndShadow(
                canvas, ctx.timeStr, leftX, baselineY, smallTimePaint,
                alphaInt, finalGlowColor, glowAlphaInt, dyGlow = 2f
            )
        } else {
            CanvasRenderUtils.drawTextWithSoftShadow(
                canvas, ctx.timeStr, leftX, baselineY, smallTimePaint,
                alphaInt, 0f, 2f, 175
            )
        }
    }

    private fun drawHeaderRow(
        canvas: Canvas,
        leftX: Float,
        rightX: Float,
        baselineY: Float,
        clampedAlpha: Float
    ) {
        val iconAlpha = (224f * clampedAlpha).toInt().coerceIn(0, 255)
        val textAlpha = (242f * clampedAlpha).toInt().coerceIn(0, 255)
        iconStrokePaint.alpha = iconAlpha

        // 左侧云朵 + 车外信息
        canvas.save()
        canvas.translate(leftX + 1f, baselineY - 1.5f)
        canvas.scale(1.20f, 1.20f)
        canvas.drawPath(cloudIconPath, iconStrokePaint)
        canvas.restore()

        headerPaint.textSize = cachedOutsideHeaderSize
        CanvasRenderUtils.drawTextWithSoftShadow(
            canvas, cachedOutsideHeaderText, leftX + 25f, baselineY,
            headerPaint, textAlpha, 0f, 1.5f, 170
        )
        headerPaint.textSize = HEADER_BASE_SIZE

        // 右侧轿车 + 座舱（紧贴右侧安全边界对齐）
        val cabinTextStartX = rightX - cachedCabinHeaderWidth
        val carIconLeftX = cabinTextStartX - 26f

        canvas.save()
        canvas.translate(carIconLeftX, baselineY - 1f)
        canvas.scale(1.20f, 1.20f)
        canvas.drawPath(carIconPath, iconStrokePaint)
        canvas.drawCircle(5.0f, -1.6f, 1.4f, iconStrokePaint)
        canvas.drawCircle(13.6f, -1.6f, 1.4f, iconStrokePaint)
        canvas.restore()

        CanvasRenderUtils.drawTextWithSoftShadow(
            canvas, cachedCabinHeaderText, cabinTextStartX, baselineY,
            headerRightPaint, textAlpha, 0f, 1.5f, 170
        )
    }

    private fun drawTemperaturesAndDelta(
        canvas: Canvas,
        leftX: Float,
        rightX: Float,
        centerX: Float,
        baselineY: Float,
        tempSize: Float,
        lyricsP: Float,
        clampedAlpha: Float
    ) {
        val mainAlpha = (255f * clampedAlpha).toInt().coerceIn(0, 255)

        val pillSize = lerp(19f, 17.5f, lyricsP)
        pillTextPaint.textSize = pillSize
        val pillTextW = pillTextPaint.measureText(cachedDeltaText)
        val pillWidth = (pillTextW + 26f).coerceAtLeast(70f)
        val pillHeight = lerp(38f, 35f, lyricsP)
        val halfPillW = pillWidth * 0.5f

        // 测量大数字并与外侧边界、中央胶囊保持清晰对称防碰
        tempBigPaint.textSize = tempSize
        val sideMaxW = (centerX - halfPillW - 10f - leftX).coerceAtLeast(90f)
        val leftW = tempBigPaint.measureText(cachedOutsideTempText)
        val rightW = tempBigPaint.measureText(cachedCabinTempText)
        val maxSideW = if (leftW > rightW) leftW else rightW
        val fittedTempSize = if (maxSideW > sideMaxW && maxSideW > 1f) {
            tempSize * (sideMaxW / maxSideW)
        } else {
            tempSize
        }
        tempBigPaint.textSize = fittedTempSize

        // 左侧车外温度大字（按可见字符左缘紧贴 leftX）
        tempBigPaint.textAlign = Paint.Align.LEFT
        tempBigPaint.color = Color.WHITE
        tempBigPaint.getTextBounds(cachedOutsideTempText, 0, cachedOutsideTempText.length, tempBounds)
        val leftVisualDrawX = leftX - tempBounds.left.toFloat()
        CanvasRenderUtils.drawTextWithSoftShadow(
            canvas, cachedOutsideTempText, leftVisualDrawX, baselineY,
            tempBigPaint, mainAlpha, 0f, 2f, 175
        )

        // 右侧座舱温度大字（按可见符号右缘紧贴 rightX，保证与左侧严格以 centerX 为中轴对称）
        tempBigPaint.textAlign = Paint.Align.RIGHT
        tempBigPaint.color = cachedCabinValueColor
        val rightAdvance = tempBigPaint.measureText(cachedCabinTempText)
        tempBigPaint.getTextBounds(cachedCabinTempText, 0, cachedCabinTempText.length, tempBounds)
        val rightSideBearing = (rightAdvance - tempBounds.right.toFloat()).coerceAtLeast(0f)
        val rightVisualDrawX = rightX + rightSideBearing
        CanvasRenderUtils.drawTextWithSoftShadow(
            canvas, cachedCabinTempText, rightVisualDrawX, baselineY,
            tempBigPaint, mainAlpha, 0f, 2f, 175
        )

        // 中央纯温差胶囊与上下微弱中轴分隔短线
        val pillCenterY = baselineY - fittedTempSize * 0.36f
        val halfH = pillHeight * 0.5f
        pillRect.set(centerX - halfPillW, pillCenterY - halfH, centerX + halfPillW, pillCenterY + halfH)

        dividerPaint.alpha = (62f * clampedAlpha).toInt().coerceIn(0, 255)
        canvas.drawLine(centerX, pillRect.top - 18f, centerX, pillRect.top - 7f, dividerPaint)
        canvas.drawLine(centerX, pillRect.bottom + 7f, centerX, pillRect.bottom + 18f, dividerPaint)

        pillBgPaint.color = ColorUtils.blendARGB(Color.parseColor("#0F172A"), cachedDeltaColor, 0.16f)
        pillBgPaint.alpha = (192f * clampedAlpha).toInt().coerceIn(0, 255)
        canvas.drawRoundRect(pillRect, halfH, halfH, pillBgPaint)

        pillBorderPaint.color = cachedDeltaColor
        pillBorderPaint.alpha = (140f * clampedAlpha).toInt().coerceIn(0, 255)
        canvas.drawRoundRect(pillRect, halfH, halfH, pillBorderPaint)

        val fm = pillTextPaint.fontMetrics
        val pillTextBaseline = pillCenterY - (fm.ascent + fm.descent) * 0.5f
        pillTextPaint.color = cachedDeltaColor
        CanvasRenderUtils.drawTextWithSoftShadow(
            canvas, cachedDeltaText, centerX, pillTextBaseline,
            pillTextPaint, mainAlpha, 0f, 1.5f, 150
        )
    }

    private fun drawBottomRow(
        canvas: Canvas,
        leftX: Float,
        rightX: Float,
        baselineY: Float,
        clampedAlpha: Float
    ) {
        val dateAlpha = (252f * clampedAlpha).toInt().coerceIn(0, 255)
        CanvasRenderUtils.drawTextWithSoftShadow(
            canvas, cachedDisplayDateStr, leftX, baselineY,
            datePaint, dateAlpha, 0f, 1.5f, 175
        )

        val sepX = leftX + cachedDateWidth + 4f
        bottomSubPaint.textSize = BOTTOM_STATUS_SIZE
        bottomSubPaint.color = colorDateSep
        CanvasRenderUtils.drawTextWithSoftShadow(
            canvas, cachedDateSepText, sepX, baselineY,
            bottomSubPaint, (212f * clampedAlpha).toInt().coerceIn(0, 255), 0f, 1.5f, 160
        )

        val statusStartX = sepX + cachedDateSepWidth + 4f
        if (cachedHasValidRainAlert) {
            val maxRainWidth = (rightX - statusStartX).coerceAtLeast(80f)
            if (abs(cachedRainMaxWidth - maxRainWidth) > 1f) {
                cachedRainMaxWidth = maxRainWidth
                bottomSubPaint.textSize = BOTTOM_STATUS_SIZE
                if (bottomSubPaint.measureText(cachedRainSourceText) <= maxRainWidth) {
                    cachedRainDrawText = cachedRainSourceText
                    cachedRainTextSize = BOTTOM_STATUS_SIZE
                } else {
                    bottomSubPaint.textSize = BOTTOM_COMPACT_SIZE
                    cachedRainTextSize = BOTTOM_COMPACT_SIZE
                    cachedRainDrawText = if (bottomSubPaint.measureText(cachedRainSourceText) <= maxRainWidth) {
                        cachedRainSourceText
                    } else {
                        TextUtils.ellipsize(
                            cachedRainSourceText,
                            bottomSubPaint,
                            maxRainWidth,
                            TextUtils.TruncateAt.END
                        ).toString()
                    }
                }
            }

            bottomSubPaint.textSize = cachedRainTextSize
            bottomSubPaint.color = Color.parseColor("#E0F2FE")
            CanvasRenderUtils.drawTextWithSoftShadow(
                canvas, cachedRainDrawText, statusStartX, baselineY,
                bottomSubPaint, (248f * clampedAlpha).toInt().coerceIn(0, 255), 0f, 1.5f, 175
            )
            bottomSubPaint.textSize = BOTTOM_STATUS_SIZE
        } else {
            bottomSubPaint.textSize = BOTTOM_STATUS_SIZE
            bottomSubPaint.color = Color.parseColor("#E2E8F0")
            CanvasRenderUtils.drawTextWithSoftShadow(
                canvas, cachedBottomPrefixText, statusStartX, baselineY,
                bottomSubPaint, (244f * clampedAlpha).toInt().coerceIn(0, 255), 0f, 1.5f, 175
            )
            bottomComfortPaint.color = cachedCabinComfort.color
            CanvasRenderUtils.drawTextWithSoftShadow(
                canvas, cachedCabinComfort.label, statusStartX + cachedBottomPrefixWidth, baselineY,
                bottomComfortPaint, (255f * clampedAlpha).toInt().coerceIn(0, 255), 0f, 1.5f, 175
            )
        }
    }

    private fun lerp(start: Float, end: Float, fraction: Float): Float {
        return start + (end - start) * fraction.coerceIn(0f, 1f)
    }
}
