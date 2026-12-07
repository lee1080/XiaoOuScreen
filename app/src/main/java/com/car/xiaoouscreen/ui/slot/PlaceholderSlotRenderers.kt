package com.car.xiaoouscreen.ui.slot

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import androidx.annotation.ColorInt
import androidx.core.graphics.ColorUtils
import java.util.Locale

/**
 * 空白留白渲染器（不渲染任何前景元素）
 */
class EmptySlotRenderer : XiaoOuSlotRenderer {
    override val type: XiaoOuSlotType = XiaoOuSlotType.NONE

    override fun draw(
        canvas: Canvas,
        region: XiaoOuSlotRegion,
        ctx: XiaoOuSlotRenderContext,
        alphaFactor: Float
    ) {
        // Intentional no-op
    }
}

/**
 * 正式版「歌曲封面」模块渲染器（复用现有歌词源 / 原车酷狗 / U盘 / MediaSession 封面通道）
 *
 * 严格遵循零 GC 与 405×384 对称安全区规范：
 * - 纯粹展示专辑封面，不在下方重复绘制歌名/歌手（顶部已有常驻音乐信息岛）；
 * - 居中绘制 228×228 圆角悬浮专辑封面（Y ∈ [70, 298]，视觉居中且严格位于左下角微型档位岛 Y=314 上方，绝不重叠越界）；
 * - 与歌词保持一致的播放/停止显隐节奏：播放中展示封面，停止播放回退大时钟后平滑交叉淡出并自动由天气信息补位填充。
 */
class AlbumCoverSlotRenderer : XiaoOuSlotRenderer {

    override val type: XiaoOuSlotType = XiaoOuSlotType.ALBUM_COVER

    private val coverRect = RectF()
    private val shadowRect = RectF()
    private val srcRect = Rect()
    private val clipPath = Path()
    private var lastClipRegion: XiaoOuSlotRegion? = null

    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.BLACK
    }
    private val fallbackBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#0F172A")
    }
    private val vinylGroovePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.0f
        color = Color.parseColor("#94A3B8")
    }
    private val vinylAccentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.4f
        color = Color.parseColor("#38BDF8")
    }
    private val vinylCenterFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#0EA5E9")
    }
    private val noteGlyphPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 62f
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        textAlign = Paint.Align.CENTER
        color = Color.WHITE
    }
    private val coverBitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val coverRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.8f
        color = Color.WHITE
    }

    override fun draw(
        canvas: Canvas,
        region: XiaoOuSlotRegion,
        ctx: XiaoOuSlotRenderContext,
        alphaFactor: Float
    ) {
        // 与歌词显隐节奏完全一致：未播放音乐或停止播放超过 5 秒淡出后彻底显示空白
        val a = (alphaFactor * ctx.albumCoverSlotAlpha).coerceIn(0f, 1f)
        if (a <= 0.005f) return

        // 228×228 居中专辑封面：Y = [70, 298]，视觉居中且严格位于微型档位岛 (Y=314..374) 上方
        val coverSize = 228f
        val cornerRadius = 28f
        val left = region.centerX - coverSize * 0.5f
        val top = 70f
        coverRect.set(left, top, left + coverSize, top + coverSize)
        shadowRect.set(left + 2f, top + 6f, left + coverSize + 2f, top + coverSize + 8f)

        if (lastClipRegion != region) {
            lastClipRegion = region
            clipPath.reset()
            clipPath.addRoundRect(coverRect, cornerRadius, cornerRadius, Path.Direction.CW)
        }

        val bmp = ctx.coverBitmap?.takeIf { !it.isRecycled && it.width > 0 && it.height > 0 }
        val showBitmap = bmp != null && ctx.coverFadeAlpha > 0.005f

        // 1. 悬浮立体底影
        shadowPaint.alpha = (95 * a).toInt()
        canvas.drawRoundRect(shadowRect, cornerRadius, cornerRadius, shadowPaint)

        // 2. 圆角裁剪封面主体
        canvas.save()
        canvas.clipPath(clipPath)

        // 底层磨砂黑胶唱片底盘（仅在播放中封面尚在加载或淡入过程中可见）
        if (!showBitmap || ctx.coverFadeAlpha < 0.995f) {
            fallbackBgPaint.alpha = (145 * a).toInt()
            canvas.drawRect(coverRect, fallbackBgPaint)

            val cx = coverRect.centerX()
            val cy = coverRect.centerY()
            vinylGroovePaint.alpha = (46 * a).toInt()
            canvas.drawCircle(cx, cy, 86f, vinylGroovePaint)
            vinylGroovePaint.alpha = (34 * a).toInt()
            canvas.drawCircle(cx, cy, 67f, vinylGroovePaint)

            vinylAccentPaint.alpha = (195 * a).toInt()
            canvas.drawCircle(cx, cy, 48f, vinylAccentPaint)

            vinylCenterFillPaint.alpha = (64 * a).toInt()
            canvas.drawCircle(cx, cy, 39f, vinylCenterFillPaint)

            noteGlyphPaint.alpha = (245 * a).toInt()
            canvas.drawText("♪", cx, cy + 22f, noteGlyphPaint)
        }

        // 正式专辑封面位图（居中裁切铺满，零畸变）
        if (showBitmap && bmp != null) {
            val bw = bmp.width
            val bh = bmp.height
            val minDim = if (bw < bh) bw else bh
            val sx = (bw - minDim) / 2
            val sy = (bh - minDim) / 2
            srcRect.set(sx, sy, sx + minDim, sy + minDim)

            coverBitmapPaint.alpha = (255 * a * ctx.coverFadeAlpha.coerceIn(0f, 1f)).toInt()
            canvas.drawBitmap(bmp, srcRect, coverRect, coverBitmapPaint)
        }

        canvas.restore()

        // 3. 精致玻璃高光边框
        coverRimPaint.alpha = (if (showBitmap) 96 * a else 64 * a).toInt()
        canvas.drawRoundRect(coverRect, cornerRadius, cornerRadius, coverRimPaint)
    }
}

/**
 * 正式版「12V 蓄电池信息」模块渲染器（极简纯图标融合 · 100% 实车原值 · 零 GC）
 *
 * 设计规范：
 * - 取消所有外部辅助文字，仅保留居中的汽车 12V 蓄电池双极柱矢量图标（212×126px，居中对齐 B 区大时钟垂直中心）；
 * - 100% 使用实车真实数据（不做估算）：
 *   * 能读取电压的车型（如 iDD 高配）：图标中心主显实时电压（如 `14.2 V`）；
 *   * 不能读取电压的车型：图标中心主显实车电量百分比（如 `85 %`）；
 * - 内部液位随电量/电压分级自底向上填充并动态变色（翠绿/电青/琥珀/警示红），未填充区域保持通透半透明玻璃质感；
 * - 充电态（`v >= 13.4V`）在顶部正中亮起闪电标识。
 */
class BatteryInfoSlotRenderer : XiaoOuSlotRenderer {

    override val type: XiaoOuSlotType = XiaoOuSlotType.BATTERY_INFO

    companion object {
        private const val ICON_BODY_W = 212f
        private const val ICON_BODY_H = 126f
        private const val ICON_BODY_TOP = 132f  // 含顶部 13px 极柱整体跨越 Y=119..258，视觉居中并与大时钟上下齐平，远避让底部档位岛(Y=314)
        private const val ICON_CORNER_R = 16f

        private const val POST_W = 34f
        private const val POST_H = 13f
        private const val POST_OFFSET_X = 62f
        private const val POST_CORNER_R = 6f

        private const val INNER_INSET = 4.5f
        private const val INNER_CORNER_R = 12f
    }

    private val colorGood = Color.parseColor("#4ADE80")     // 翠绿（电量充足 / 充电正常）
    private val colorNormal = Color.parseColor("#67E8F9")   // 电青（电量正常）
    private val colorWarn = Color.parseColor("#FBBF24")     // 琥珀（电量偏低）
    private val colorDanger = Color.parseColor("#F87171")   // 警示红（亏电 / 需补电）
    private val colorMuted = Color.parseColor("#CBD5E1")    // 等待信号浅灰

    private val mainNumPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 58f
        typeface = Typeface.create("sans-serif-light", Typeface.BOLD)
        textAlign = Paint.Align.LEFT
        color = Color.WHITE
    }
    private val mainUnitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 24f
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        textAlign = Paint.Align.LEFT
        color = Color.parseColor("#F1F5F9")
    }

    private val bodyHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 7.0f
    }
    private val bodyBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#0F172A")
    }
    private val bodyBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.0f
    }
    private val postBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#0F172A")
    }
    private val postBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.6f
    }
    private val levelFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val meniscusPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.6f
    }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f
        strokeCap = Paint.Cap.ROUND
        color = Color.WHITE
    }
    private val polarityPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.0f
        strokeCap = Paint.Cap.ROUND
        color = Color.parseColor("#F8FAFC")
    }
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f
        color = Color.WHITE
    }
    private val boltHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.2f
        strokeJoin = Paint.Join.ROUND
        color = Color.parseColor("#0F172A")
    }
    private val boltFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }

    private val iconBodyRect = RectF()
    private val innerClipRect = RectF()
    private val levelFillRect = RectF()
    private val leftPostRect = RectF()
    private val rightPostRect = RectF()
    private val innerClipPath = Path()
    private val leftPostPath = Path()
    private val rightPostPath = Path()
    private val boltPath = Path()
    private val topPostRadii = floatArrayOf(
        POST_CORNER_R, POST_CORNER_R,
        POST_CORNER_R, POST_CORNER_R,
        0f, 0f,
        0f, 0f
    )

    private var lastGeometryCenterX = Float.NaN
    private var lastShaderColor = 0
    private var lastShaderTop = Float.NaN
    private var cachedLevelShader: LinearGradient? = null

    // 零 GC 字符串与宽度缓存
    private var lastVoltageV: Float? = Float.NaN
    private var lastSohPercent: Int? = Int.MIN_VALUE
    private var lastSocPercent: Int? = Int.MIN_VALUE
    private var lastLowWarning: Boolean = false

    private var cachedMainStr = "--"
    private var cachedUnitStr = ""
    private var cachedMainNumW = 0f
    @ColorInt private var cachedStatusColor: Int = colorMuted
    private var cachedFillFraction: Float = 0f
    private var cachedIsCharging: Boolean = false

    init {
        cachedMainNumW = mainNumPaint.measureText(cachedMainStr)
    }

    private fun updateCacheIfNeeded(ctx: XiaoOuSlotRenderContext) {
        val v = ctx.batteryVoltageV
        val soh = ctx.batterySohPercent
        val soc = ctx.batterySocPercent
        val low = ctx.batteryLowWarning

        if (v == lastVoltageV && soh == lastSohPercent && soc == lastSocPercent && low == lastLowWarning) {
            return
        }
        lastVoltageV = v
        lastSohPercent = soh
        lastSocPercent = soc
        lastLowWarning = low

        val validSoc = soc?.takeIf { it in 0..100 }
        val isCharging = v != null && v >= 13.4f
        cachedIsCharging = isCharging

        // 1. 主数值严格使用实车真实数据：能读到电压显示电压，读不到电压显示百分比
        when {
            v != null -> {
                cachedMainStr = String.format(Locale.US, "%.1f", v)
                cachedUnitStr = "V"
            }
            validSoc != null -> {
                cachedMainStr = validSoc.toString()
                cachedUnitStr = "%"
            }
            else -> {
                cachedMainStr = "--"
                cachedUnitStr = ""
            }
        }
        cachedMainNumW = mainNumPaint.measureText(cachedMainStr)

        // 2. 内部液位高度与分级色彩
        cachedFillFraction = when {
            validSoc != null && validSoc == 0 -> 0f
            validSoc != null -> (validSoc / 100f).coerceIn(0.10f, 1f)
            v != null && isCharging -> 0.88f
            v != null -> ((v - 11.4f) / (12.75f - 11.4f)).coerceIn(0.12f, 1f)
            else -> 0f
        }

        cachedStatusColor = when {
            low || (v != null && v < 11.6f) || (v == null && validSoc != null && validSoc < 30) -> colorDanger
            (v != null && v < 12.1f) || (v == null && validSoc != null && validSoc < 50) -> colorWarn
            (v != null && v < 12.5f) || (v == null && validSoc != null && validSoc < 75) -> colorNormal
            v != null || validSoc != null -> colorGood
            else -> colorMuted
        }
    }

    private fun ensureBatteryGeometry(cx: Float) {
        if (lastGeometryCenterX == cx) return
        lastGeometryCenterX = cx

        val bodyLeft = cx - ICON_BODY_W * 0.5f
        val bodyRight = bodyLeft + ICON_BODY_W
        val bodyBottom = ICON_BODY_TOP + ICON_BODY_H
        iconBodyRect.set(bodyLeft, ICON_BODY_TOP, bodyRight, bodyBottom)

        innerClipRect.set(
            bodyLeft + INNER_INSET,
            ICON_BODY_TOP + INNER_INSET,
            bodyRight - INNER_INSET,
            bodyBottom - INNER_INSET
        )
        innerClipPath.reset()
        innerClipPath.addRoundRect(innerClipRect, INNER_CORNER_R, INNER_CORNER_R, Path.Direction.CW)

        val postTop = ICON_BODY_TOP - POST_H
        leftPostRect.set(
            cx - POST_OFFSET_X - POST_W * 0.5f,
            postTop,
            cx - POST_OFFSET_X + POST_W * 0.5f,
            ICON_BODY_TOP + 1f
        )
        rightPostRect.set(
            cx + POST_OFFSET_X - POST_W * 0.5f,
            postTop,
            cx + POST_OFFSET_X + POST_W * 0.5f,
            ICON_BODY_TOP + 1f
        )
        leftPostPath.reset()
        leftPostPath.addRoundRect(leftPostRect, topPostRadii, Path.Direction.CW)
        rightPostPath.reset()
        rightPostPath.addRoundRect(rightPostRect, topPostRadii, Path.Direction.CW)

        // 顶部居中充电闪电（高 28px，宽 16px）
        val boltCy = ICON_BODY_TOP + 25f
        boltPath.reset()
        boltPath.moveTo(cx + 3.0f, boltCy - 14f)
        boltPath.lineTo(cx - 8.0f, boltCy + 1.5f)
        boltPath.lineTo(cx - 0.8f, boltCy + 1.5f)
        boltPath.lineTo(cx - 3.0f, boltCy + 14f)
        boltPath.lineTo(cx + 8.0f, boltCy - 1.5f)
        boltPath.lineTo(cx + 0.8f, boltCy - 1.5f)
        boltPath.close()

        lastShaderTop = Float.NaN
    }

    private fun ensureLevelShader(fillTop: Float, fillBottom: Float, @ColorInt color: Int): LinearGradient {
        val existing = cachedLevelShader
        if (existing != null && lastShaderColor == color && lastShaderTop == fillTop) {
            return existing
        }
        lastShaderColor = color
        lastShaderTop = fillTop
        return LinearGradient(
            0f,
            fillTop,
            0f,
            fillBottom,
            ColorUtils.setAlphaComponent(color, 185),
            ColorUtils.setAlphaComponent(color, 95),
            Shader.TileMode.CLAMP
        ).also { cachedLevelShader = it }
    }

    override fun draw(
        canvas: Canvas,
        region: XiaoOuSlotRegion,
        ctx: XiaoOuSlotRenderContext,
        alphaFactor: Float
    ) {
        val a = alphaFactor.coerceIn(0f, 1f)
        if (a <= 0.005f) return

        updateCacheIfNeeded(ctx)

        val cx = region.centerX
        ensureBatteryGeometry(cx)

        val borderColor = ColorUtils.blendARGB(cachedStatusColor, Color.WHITE, 0.32f)

        // ============================================================
        // 1. 顶部左右电极柱 (- / +)
        // ============================================================
        postBgPaint.alpha = (88 * a).toInt()
        postBorderPaint.color = borderColor
        postBorderPaint.alpha = (230 * a).toInt()
        canvas.drawPath(leftPostPath, postBgPaint)
        canvas.drawPath(leftPostPath, postBorderPaint)
        canvas.drawPath(rightPostPath, postBgPaint)
        canvas.drawPath(rightPostPath, postBorderPaint)

        // ============================================================
        // 2. 蓄电池外层光晕与通透半透明玻璃壳体 (Y = 132..258)
        // ============================================================
        bodyHaloPaint.color = cachedStatusColor
        bodyHaloPaint.alpha = (42 * a).toInt()
        canvas.drawRoundRect(iconBodyRect, ICON_CORNER_R, ICON_CORNER_R, bodyHaloPaint)

        // 无电量区域采用通透半透明玻璃底衬（alpha=64），让背景天色自然透出
        bodyBgPaint.alpha = (64 * a).toInt()
        canvas.drawRoundRect(iconBodyRect, ICON_CORNER_R, ICON_CORNER_R, bodyBgPaint)

        // ============================================================
        // 3. 蓄电池内部：自底向上的渐变电量液位 + 刻度线 + 液面高光
        // ============================================================
        canvas.save()
        canvas.clipPath(innerClipPath)

        val innerH = innerClipRect.height()
        if (cachedFillFraction > 0.005f) {
            val fillH = innerH * cachedFillFraction
            val fillTop = innerClipRect.bottom - fillH
            val fillBottom = innerClipRect.bottom
            levelFillRect.set(innerClipRect.left, fillTop, innerClipRect.right, fillBottom)

            levelFillPaint.shader = ensureLevelShader(fillTop, fillBottom, cachedStatusColor)
            levelFillPaint.alpha = (255 * a).toInt()
            canvas.drawRect(levelFillRect, levelFillPaint)

            if (cachedFillFraction < 0.985f) {
                meniscusPaint.color = ColorUtils.blendARGB(cachedStatusColor, Color.WHITE, 0.48f)
                meniscusPaint.alpha = (235 * a).toInt()
                canvas.drawLine(innerClipRect.left, fillTop, innerClipRect.right, fillTop, meniscusPaint)
            }
        }

        // 左右内缘 5 档分级微刻度（20% / 40% / 60% / 80%）
        tickPaint.alpha = (64 * a).toInt()
        for (step in 1..4) {
            val ty = innerClipRect.bottom - innerH * (step * 0.2f)
            canvas.drawLine(innerClipRect.left + 4f, ty, innerClipRect.left + 13f, ty, tickPaint)
            canvas.drawLine(innerClipRect.right - 13f, ty, innerClipRect.right - 4f, ty, tickPaint)
        }

        // 顶部微弱玻璃高光内描边
        sheenPaint.alpha = (48 * a).toInt()
        canvas.drawLine(
            innerClipRect.left + 12f,
            innerClipRect.top + 1.5f,
            innerClipRect.right - 12f,
            innerClipRect.top + 1.5f,
            sheenPaint
        )

        canvas.restore()

        // 外框主描边
        bodyBorderPaint.color = borderColor
        bodyBorderPaint.alpha = (240 * a).toInt()
        canvas.drawRoundRect(iconBodyRect, ICON_CORNER_R, ICON_CORNER_R, bodyBorderPaint)

        // ============================================================
        // 4. 电池内肩部正负极符号 (- / +) 与充电闪电
        // ============================================================
        val symCy = ICON_BODY_TOP + 25f
        val symHalf = 8f
        polarityPaint.alpha = (235 * a).toInt()
        // 左侧 "-"
        val minusCx = cx - POST_OFFSET_X
        canvas.drawLine(minusCx - symHalf, symCy, minusCx + symHalf, symCy, polarityPaint)
        // 右侧 "+"
        val plusCx = cx + POST_OFFSET_X
        canvas.drawLine(plusCx - symHalf, symCy, plusCx + symHalf, symCy, polarityPaint)
        canvas.drawLine(plusCx, symCy - symHalf, plusCx, symCy + symHalf, polarityPaint)

        // 充电中叠加顶部正中闪电
        if (cachedIsCharging) {
            boltHaloPaint.alpha = (180 * a).toInt()
            canvas.drawPath(boltPath, boltHaloPaint)
            boltFillPaint.alpha = (248 * a).toInt()
            canvas.drawPath(boltPath, boltFillPaint)
        }

        // ============================================================
        // 5. 蓄电池中心主文字：数字严格居中于图标，单位 (V / %) 紧贴右侧
        // ============================================================
        val unitGap = 4f
        val mainNumStartX = cx - cachedMainNumW * 0.5f
        val mainBaselineY = ICON_BODY_TOP + 98f

        com.car.xiaoouscreen.ui.CanvasRenderUtils.drawTextWithSoftShadow(
            canvas, cachedMainStr, mainNumStartX, mainBaselineY,
            mainNumPaint, (255 * a).toInt(), 0f, 3.5f, 215
        )

        if (cachedUnitStr.isNotEmpty()) {
            com.car.xiaoouscreen.ui.CanvasRenderUtils.drawTextWithSoftShadow(
                canvas, cachedUnitStr, mainNumStartX + cachedMainNumW + unitGap, mainBaselineY - 2f,
                mainUnitPaint, (240 * a).toInt(), 0f, 2.5f, 195
            )
        }
    }
}
