package com.car.xiaoouscreen.ui.slot

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import com.car.xiaoouscreen.car.TirePressureInfo
import com.car.xiaoouscreen.car.WheelAlertLevel
import com.car.xiaoouscreen.car.WheelTireSnapshot
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 小欧屏 A / C 区「胎压监测 · 竖直俯视车模」渲染器（100% 纯原生 Canvas · 零 GC）
 *
 * 视觉与协议规范：
 * 1. 严格居于 405×384 槽位安全区（Y ∈ [44, 296]，严禁侵入 Y >= 314 左下角微型档位胶囊区）；
 * 2. 中央竖直俯视汽车模型（车头朝上），四角伸出四只车轮与外延指示线；
 * 3. 每个车轮旁紧邻显示数值：默认显示实时胎压 (`bar`)，每 30 秒自动平滑切换一次胎温 (`℃`) 与胎压 (`bar`)。
 */
class TirePressureSlotRenderer : XiaoOuSlotRenderer {

    override val type: XiaoOuSlotType = XiaoOuSlotType.TIRE_PRESSURE

    companion object {
        const val SWAP_INTERVAL_MS = 30_000L
        private const val FADE_DURATION_MS = 360f
    }

    // 30 秒轮播时钟锚点（激活时起算，保证前 30s 优先显示胎压，之后每 30s 交替）
    private var phaseAnchorUptimeMs: Long = -1L
    private var lastAnchorLeftX: Float = 185f

    // 数据缓存（仅在 TirePressureInfo 变更时格式化字符串，draw 内零分配）
    private var cachedTireInfo: TirePressureInfo? = null
    private val pressureStrs = arrayOf("--", "--", "--", "--") // 0=FL, 1=FR, 2=RL, 3=RR
    private val tempStrs = arrayOf("--", "--", "--", "--")
    private val wheelAlerts = arrayOf(
        WheelAlertLevel.OFFLINE,
        WheelAlertLevel.OFFLINE,
        WheelAlertLevel.OFFLINE,
        WheelAlertLevel.OFFLINE
    )

    // 几何缓存（仅在 region.centerX 变化时更新）
    private var cachedCenterX: Float = Float.NaN
    private val bodyRect = RectF()
    private val bodyShadowRect = RectF()
    private val roofRect = RectF()
    private val glassPath = Path()
    private val leftMirrorRect = RectF()
    private val rightMirrorRect = RectF()
    private val drlLeftRect = RectF()
    private val drlRightRect = RectF()
    private val tailLightRect = RectF()
    private val wheelRects = Array(4) { RectF() }
    private val wheelHaloRects = Array(4) { RectF() }
    private val leaderStartsX = FloatArray(4)
    private val leaderEndsX = FloatArray(4)
    private val leaderYs = FloatArray(4)
    private val readoutXs = FloatArray(4)
    private val readoutValueYs = FloatArray(4)
    private val readoutUnitYs = FloatArray(4)
    private var hoodLineTopY = 0f
    private var hoodLineBottomY = 0f
    private var hoodLeftX1 = 0f
    private var hoodLeftX2 = 0f
    private var hoodRightX1 = 0f
    private var hoodRightX2 = 0f
    private var glassHighlightY = 0f
    private var glassHighlightX1 = 0f
    private var glassHighlightX2 = 0f

    private var bodyShader: LinearGradient? = null
    private var tireShader: LinearGradient? = null
    private var glassShader: LinearGradient? = null

    // 颜色常量
    private val colorNormal = Color.parseColor("#34D399")
    private val colorWarning = Color.parseColor("#F87171")
    private val colorWarningText = Color.parseColor("#FCA5A5")
    private val colorOffline = Color.parseColor("#94A3B8")
    private val colorUnitText = Color.parseColor("#DCE6F2")
    private val colorMutedText = Color.parseColor("#CBD5E1")
    private val colorDrl = Color.parseColor("#38BDF8")
    private val colorTailLight = Color.parseColor("#FB7185")

    // 预分配画笔（零 GC）
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.BLACK
    }
    private val bodyFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val bodyRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.6f
        color = Color.WHITE
    }
    private val mirrorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#CBD5E1")
    }
    private val hoodLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.4f
        strokeCap = Paint.Cap.ROUND
        color = Color.parseColor("#64748B")
    }
    private val glassPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val roofPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#334155")
    }
    private val glassHighlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.8f
        strokeCap = Paint.Cap.ROUND
        color = Color.WHITE
    }
    private val lightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val wheelHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val wheelFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val wheelStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.0f
    }
    private val treadPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.1f
        color = Color.WHITE
    }
    private val leaderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.8f
        strokeCap = Paint.Cap.ROUND
    }
    private val leaderDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val valueLeftPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 36f
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        fontFeatureSettings = "tnum"
        letterSpacing = -0.02f
        textAlign = Paint.Align.RIGHT
        setShadowLayer(10f, 0f, 2.5f, Color.argb(120, 0, 0, 0))
    }
    private val valueRightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 36f
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        fontFeatureSettings = "tnum"
        letterSpacing = -0.02f
        textAlign = Paint.Align.LEFT
        setShadowLayer(10f, 0f, 2.5f, Color.argb(120, 0, 0, 0))
    }
    private val unitLeftPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 15f
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        letterSpacing = 0.08f
        textAlign = Paint.Align.RIGHT
        setShadowLayer(6f, 0f, 1.5f, Color.argb(100, 0, 0, 0))
    }
    private val unitRightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 15f
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        letterSpacing = 0.08f
        textAlign = Paint.Align.LEFT
        setShadowLayer(6f, 0f, 1.5f, Color.argb(100, 0, 0, 0))
    }

    override fun invalidateData() {
        cachedTireInfo = null
    }

    override fun setPlaybackActive(active: Boolean) {
        if (!active) {
            phaseAnchorUptimeMs = -1L
        }
    }

    override fun getLastLeftAnchorX(): Float = lastAnchorLeftX

    private fun updateDataCacheIfNeeded(ctx: XiaoOuSlotRenderContext) {
        val info = ctx.tireInfo
        if (info === cachedTireInfo) return
        cachedTireInfo = info

        fun fillWheel(idx: Int, w: WheelTireSnapshot) {
            pressureStrs[idx] = if (w.pressureBar != null && (info.isSignalReady || w.alertLevel != WheelAlertLevel.OFFLINE)) {
                String.format(Locale.US, "%.2f", w.pressureBar)
            } else {
                "--"
            }
            tempStrs[idx] = if (w.temperatureC != null) {
                w.temperatureC.roundToInt().toString()
            } else {
                "--"
            }
            wheelAlerts[idx] = w.alertLevel
        }

        fillWheel(0, info.frontLeft)
        fillWheel(1, info.frontRight)
        fillWheel(2, info.rearLeft)
        fillWheel(3, info.rearRight)
    }

    private fun ensureLayoutCached(region: XiaoOuSlotRegion) {
        val cx = region.centerX
        if (cx == cachedCenterX) return
        cachedCenterX = cx
        lastAnchorLeftX = region.leftX + 26f

        val bodyW = 78f
        val bodyH = 212f
        val bodyTop = 86f
        val bodyBottom = bodyTop + bodyH
        val bodyLeft = cx - bodyW * 0.5f
        val bodyRight = cx + bodyW * 0.5f

        bodyRect.set(bodyLeft, bodyTop, bodyRight, bodyBottom)
        bodyShadowRect.set(bodyLeft + 3f, bodyTop + 6f, bodyRight + 3f, bodyBottom + 7f)

        val mirrorW = 10f
        val mirrorH = 8f
        val mirrorY = bodyTop + bodyH * 0.27f
        leftMirrorRect.set(bodyLeft - mirrorW + 2f, mirrorY, bodyLeft + 2f, mirrorY + mirrorH)
        rightMirrorRect.set(bodyRight - 2f, mirrorY, bodyRight + mirrorW - 2f, mirrorY + mirrorH)

        val glassLeft = bodyLeft + bodyW * 0.16f
        val glassRight = bodyRight - bodyW * 0.16f
        val glassTop = bodyTop + bodyH * 0.26f
        val glassBottom = bodyTop + bodyH * 0.84f
        glassPath.reset()
        glassPath.moveTo(glassLeft + 6f, glassTop)
        glassPath.lineTo(glassRight - 6f, glassTop)
        glassPath.quadTo(glassRight, glassTop, glassRight, glassTop + 12f)
        glassPath.lineTo(glassRight - 2f, glassBottom - 8f)
        glassPath.quadTo(glassRight - 3f, glassBottom, glassRight - 11f, glassBottom)
        glassPath.lineTo(glassLeft + 11f, glassBottom)
        glassPath.quadTo(glassLeft + 3f, glassBottom, glassLeft + 2f, glassBottom - 8f)
        glassPath.lineTo(glassLeft, glassTop + 12f)
        glassPath.quadTo(glassLeft, glassTop, glassLeft + 6f, glassTop)
        glassPath.close()

        roofRect.set(
            glassLeft + 4f,
            bodyTop + bodyH * 0.43f,
            glassRight - 4f,
            bodyTop + bodyH * 0.72f
        )

        hoodLineTopY = bodyTop + bodyH * 0.085f
        hoodLineBottomY = bodyTop + bodyH * 0.24f
        hoodLeftX1 = cx - bodyW * 0.21f
        hoodLeftX2 = cx - bodyW * 0.25f
        hoodRightX1 = cx + bodyW * 0.21f
        hoodRightX2 = cx + bodyW * 0.25f

        glassHighlightY = glassTop + 8f
        glassHighlightX1 = glassLeft + 7f
        glassHighlightX2 = glassRight - 7f

        val drlW = 16f
        val drlY = bodyTop + 7f
        drlLeftRect.set(bodyLeft + 8f, drlY, bodyLeft + 8f + drlW, drlY + 4f)
        drlRightRect.set(bodyRight - 8f - drlW, drlY, bodyRight - 8f, drlY + 4f)
        tailLightRect.set(bodyLeft + 10f, bodyBottom - 9f, bodyRight - 10f, bodyBottom - 5f)

        val wheelW = 14f
        val wheelH = 42f
        val frontWheelTop = bodyTop + 26f
        val rearWheelTop = bodyBottom - 26f - wheelH
        val leftWheelX = bodyLeft - wheelW * 0.58f
        val rightWheelX = bodyRight - wheelW * 0.42f

        wheelRects[0].set(leftWheelX, frontWheelTop, leftWheelX + wheelW, frontWheelTop + wheelH)
        wheelRects[1].set(rightWheelX, frontWheelTop, rightWheelX + wheelW, frontWheelTop + wheelH)
        wheelRects[2].set(leftWheelX, rearWheelTop, leftWheelX + wheelW, rearWheelTop + wheelH)
        wheelRects[3].set(rightWheelX, rearWheelTop, rightWheelX + wheelW, rearWheelTop + wheelH)

        for (i in 0..3) {
            val wr = wheelRects[i]
            wheelHaloRects[i].set(wr.left - 3f, wr.top - 3f, wr.right + 3f, wr.bottom + 3f)
            val wy = wr.centerY()
            leaderYs[i] = wy
            val isLeft = (i == 0 || i == 2)
            if (isLeft) {
                leaderStartsX[i] = wr.left - 4f
                leaderEndsX[i] = wr.left - 24f
                readoutXs[i] = wr.left - 32f
            } else {
                leaderStartsX[i] = wr.right + 4f
                leaderEndsX[i] = wr.right + 24f
                readoutXs[i] = wr.right + 32f
            }
            readoutValueYs[i] = wy + 6f
            readoutUnitYs[i] = wy + 26f
        }

        bodyShader = LinearGradient(
            cx, bodyTop, cx, bodyBottom,
            intArrayOf(Color.parseColor("#F8FAFC"), Color.parseColor("#DCE5F0"), Color.parseColor("#AEBBD0")),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )
        tireShader = LinearGradient(
            cx, frontWheelTop, cx, frontWheelTop + wheelH,
            intArrayOf(Color.parseColor("#334155"), Color.parseColor("#0F172A")),
            null,
            Shader.TileMode.CLAMP
        )
        glassShader = LinearGradient(
            cx, glassTop, cx, glassBottom,
            intArrayOf(Color.parseColor("#334155"), Color.parseColor("#0F172A"), Color.parseColor("#334155")),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    private fun statusColor(level: WheelAlertLevel): Int = when (level) {
        WheelAlertLevel.NORMAL -> colorNormal
        WheelAlertLevel.WARNING -> colorWarning
        WheelAlertLevel.OFFLINE -> colorOffline
    }

    override fun draw(
        canvas: Canvas,
        region: XiaoOuSlotRegion,
        ctx: XiaoOuSlotRenderContext,
        alphaFactor: Float
    ) {
        val a = alphaFactor.coerceIn(0f, 1f)
        if (a <= 0.005f) return

        updateDataCacheIfNeeded(ctx)
        ensureLayoutCached(region)

        if (phaseAnchorUptimeMs < 0L) {
            phaseAnchorUptimeMs = ctx.nowUptimeMs
        }
        val elapsedMs = (ctx.nowUptimeMs - phaseAnchorUptimeMs).coerceAtLeast(0L)
        val phaseIndex = elapsedMs / SWAP_INTERVAL_MS
        val inPhaseMs = (elapsedMs % SWAP_INTERVAL_MS).toFloat()
        val showTemp = (phaseIndex % 2L) == 1L
        val phaseFade = if (phaseIndex > 0L && inPhaseMs < FADE_DURATION_MS) {
            (inPhaseMs / FADE_DURATION_MS).coerceIn(0f, 1f)
        } else {
            1f
        }

        // 1. 四个车轮与指示连接线
        for (i in 0..3) {
            val wr = wheelRects[i]
            val hr = wheelHaloRects[i]
            val alert = wheelAlerts[i]
            val stCol = statusColor(alert)

            wheelHaloPaint.color = stCol
            wheelHaloPaint.alpha = ((if (alert == WheelAlertLevel.OFFLINE) 36 else 82) * a).toInt()
            canvas.drawRoundRect(hr, 7f, 7f, wheelHaloPaint)

            wheelFillPaint.shader = tireShader
            wheelFillPaint.alpha = (255 * a).toInt()
            canvas.drawRoundRect(wr, 5f, 5f, wheelFillPaint)

            wheelStrokePaint.color = stCol
            wheelStrokePaint.alpha = (235 * a).toInt()
            canvas.drawRoundRect(wr, 5f, 5f, wheelStrokePaint)

            treadPaint.alpha = (44 * a).toInt()
            val tStep = wr.height() / 4f
            for (t in 1..3) {
                val ty = wr.top + tStep * t
                canvas.drawLine(wr.left + 2.5f, ty, wr.right - 2.5f, ty, treadPaint)
            }

            leaderPaint.color = stCol
            leaderPaint.alpha = (180 * a).toInt()
            canvas.drawLine(leaderStartsX[i], leaderYs[i], leaderEndsX[i], leaderYs[i], leaderPaint)
            leaderDotPaint.color = stCol
            leaderDotPaint.alpha = (220 * a).toInt()
            canvas.drawCircle(leaderEndsX[i], leaderYs[i], 3.2f, leaderDotPaint)
        }

        // 2. 车身阴影与竖直车身轮廓（车头朝上）
        shadowPaint.alpha = (90 * a).toInt()
        canvas.drawRoundRect(bodyShadowRect, 26f, 26f, shadowPaint)

        mirrorPaint.alpha = (235 * a).toInt()
        canvas.drawRoundRect(leftMirrorRect, 3f, 3f, mirrorPaint)
        canvas.drawRoundRect(rightMirrorRect, 3f, 3f, mirrorPaint)

        bodyFillPaint.shader = bodyShader
        bodyFillPaint.alpha = (245 * a).toInt()
        canvas.drawRoundRect(bodyRect, 26f, 26f, bodyFillPaint)

        bodyRimPaint.alpha = (210 * a).toInt()
        canvas.drawRoundRect(bodyRect, 26f, 26f, bodyRimPaint)

        hoodLinePaint.alpha = (95 * a).toInt()
        canvas.drawLine(hoodLeftX1, hoodLineTopY, hoodLeftX2, hoodLineBottomY, hoodLinePaint)
        canvas.drawLine(hoodRightX1, hoodLineTopY, hoodRightX2, hoodLineBottomY, hoodLinePaint)

        glassPaint.shader = glassShader
        glassPaint.alpha = (240 * a).toInt()
        canvas.drawPath(glassPath, glassPaint)

        roofPaint.alpha = (140 * a).toInt()
        canvas.drawRoundRect(roofRect, 6f, 6f, roofPaint)

        glassHighlightPaint.alpha = (52 * a).toInt()
        canvas.drawLine(glassHighlightX1, glassHighlightY, glassHighlightX2, glassHighlightY, glassHighlightPaint)

        lightPaint.color = colorDrl
        lightPaint.alpha = (240 * a).toInt()
        canvas.drawRoundRect(drlLeftRect, 2f, 2f, lightPaint)
        canvas.drawRoundRect(drlRightRect, 2f, 2f, lightPaint)

        lightPaint.color = colorTailLight
        lightPaint.alpha = (220 * a).toInt()
        canvas.drawRoundRect(tailLightRect, 2f, 2f, lightPaint)

        // 3. 四轮旁数值展示（每 30 秒在胎压 <-> 胎温之间平滑交替）
        val metricAlpha = a * phaseFade
        val unitLabel = if (showTemp) "℃" else "bar"
        for (i in 0..3) {
            val isLeft = (i == 0 || i == 2)
            val alert = wheelAlerts[i]
            val valueStr = if (showTemp) tempStrs[i] else pressureStrs[i]
            val valueColor = when {
                valueStr == "--" -> colorMutedText
                alert == WheelAlertLevel.WARNING -> colorWarningText
                else -> Color.WHITE
            }
            val unitColor = if (alert == WheelAlertLevel.WARNING && valueStr != "--") colorWarningText else colorUnitText

            val vPaint = if (isLeft) valueLeftPaint else valueRightPaint
            val uPaint = if (isLeft) unitLeftPaint else unitRightPaint
            vPaint.color = valueColor
            vPaint.alpha = (255 * metricAlpha).toInt()
            uPaint.color = unitColor
            uPaint.alpha = (220 * metricAlpha).toInt()

            canvas.drawText(valueStr, readoutXs[i], readoutValueYs[i], vPaint)
            canvas.drawText(unitLabel, readoutXs[i], readoutUnitYs[i], uPaint)
        }
    }
}
