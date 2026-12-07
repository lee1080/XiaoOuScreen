package com.car.xiaoouscreen.ui.slot

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import androidx.core.graphics.ColorUtils
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 极简座舱性能仪渲染器「实时车速 · 弧形机械在档阶梯」（100% 纯原生 Canvas · 零 GC）
 *
 * 核心设计规范：
 * 1. 左侧 7 阶弧形圆角变速箱在档条（自下而上 1~7 档）：
 *    - 根据当前挂入档位大小变换整体渐变色调（1档翡翠绿 → 2档极光青 → 3档天空蓝 → 4档琉璃金 → 5档琥珀橙 → 6档烈焰橙 → 7档赛道红）；
 *    - 未使用的档位呈柔和中性浅灰半透槽（避免黑沉感），若存在升/降档目标则伴随轻微呼吸提示；
 *    - R 档点亮底层红橙，P / N 档 7 阶全部熄灭归入静谧灰槽态；
 * 2. 右侧预留 3 位数字固定显示区域，实时车速在预留区域内严格水平居中显示（防位数跳变偏移），右下角对齐绘制 `km/h`。
 *
 * 坐标与安全区规范：
 * - 严格居中于小欧屏 A / C 对称 405×384 区域（Y ∈ [95, 275]），绝不侵占底部 Y >= 314 安全区。
 */
class SpeedSlotRenderer : XiaoOuSlotRenderer {

    override val type: XiaoOuSlotType = XiaoOuSlotType.SPEED

    companion object {
        private const val GEAR_COUNT = 7
        private const val SCALE = 1.15f

        // 7 阶弧形档位条几何比例 (index 0 = 底部1档 .. index 6 = 顶部7档)
        private val BAR_LEFT_OFFSETS = floatArrayOf(20f, 9f, 2f, 0f, 2f, 9f, 20f)
        private val BAR_WIDTHS = floatArrayOf(86f, 76f, 68f, 59f, 50f, 41f, 34f)

        private const val BAR_HEIGHT = 10.5f * SCALE
        private const val BAR_PITCH = 21.0f * SCALE
        private const val BAR_RADIUS = BAR_HEIGHT * 0.5f

        // 1~7 档分级色谱：[左起色, 中段色, 右止色, 高光描边色, 外晕发光色]
        private val GEAR_COLOR_STOPS = arrayOf(
            intArrayOf(Color.parseColor("#047857"), Color.parseColor("#10B981"), Color.parseColor("#34D399"), Color.parseColor("#6EE7B7"), Color.parseColor("#10B981")), // 1 档：翡翠绿
            intArrayOf(Color.parseColor("#0E7490"), Color.parseColor("#06B6D4"), Color.parseColor("#22D3EE"), Color.parseColor("#67E8F9"), Color.parseColor("#06B6D4")), // 2 档：极光青
            intArrayOf(Color.parseColor("#0369A1"), Color.parseColor("#0EA5E9"), Color.parseColor("#38BDF8"), Color.parseColor("#7DD3FC"), Color.parseColor("#0EA5E9")), // 3 档：天空蓝
            intArrayOf(Color.parseColor("#A16207"), Color.parseColor("#EAB308"), Color.parseColor("#FACC15"), Color.parseColor("#FDE047"), Color.parseColor("#EAB308")), // 4 档：琉璃金
            intArrayOf(Color.parseColor("#B27207"), Color.parseColor("#E59409"), Color.parseColor("#F7A922"), Color.parseColor("#F7AC2E"), Color.parseColor("#F59E0B")), // 5 档：琥珀橙
            intArrayOf(Color.parseColor("#C2410C"), Color.parseColor("#EA580C"), Color.parseColor("#FB923C"), Color.parseColor("#FDBA74"), Color.parseColor("#F97316")), // 6 档：烈焰橙
            intArrayOf(Color.parseColor("#B91C1C"), Color.parseColor("#DC2626"), Color.parseColor("#F87171"), Color.parseColor("#FCA5A5"), Color.parseColor("#EF4444"))  // 7 档：赛道红
        )
    }

    // 动态平滑滤波车速
    private var displayedSpeed: Float = 0f
    private var lastDrawnSpeedInt: Int = -1
    private var cachedSpeedStr: String = "0"
    private var lastAnchorLeftX: Float = 185f

    // 预分配几何与渐变缓存（仅在 region.centerX 变化时重建，draw 内零 GC）
    private var cachedCenterX: Float = Float.NaN
    private var cachedSpeedBoxLeft: Float = 0f
    private var cachedSpeedBoxWidth: Float = 168f
    private var cachedSpeedBoxCenterX: Float = 0f
    private var cachedSpeedBoxRight: Float = 0f

    private val barRects = Array(GEAR_COUNT) { RectF() }
    // [gearLevelIdx 0..6][barIdx 0..6] 预分配横向渐变着色器
    private val gearLevelShaders = Array(GEAR_COUNT) { arrayOfNulls<LinearGradient>(GEAR_COUNT) }
    private var reverseShader: LinearGradient? = null

    private val colorReverseLeft = Color.parseColor("#991B1B")
    private val colorReverseRight = Color.parseColor("#EF4444")
    private val colorReverseRim = Color.parseColor("#FCA5A5")

    // 未使用的档位颜色稍微灰一点（柔和中性浅灰半透，日夜天空皆清晰温和）
    private val colorUnlitFill = Color.parseColor("#788394")
    private val colorUnlitStroke = Color.parseColor("#CBD5E1")

    // 超大纯白车速数字画笔（预留 3 位等宽区居中显示）
    private val speedNumPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 104f
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        fontFeatureSettings = "tnum"
        letterSpacing = -0.02f
        textAlign = Paint.Align.CENTER
        color = Color.WHITE
        setShadowLayer(12f, 0f, 3f, Color.argb(105, 0, 0, 0))
    }

    // 右下角稀疏间距 km/h 单位画笔
    private val unitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 18f
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        letterSpacing = 0.16f
        textAlign = Paint.Align.RIGHT
        color = Color.parseColor("#E2E8F0")
        setShadowLayer(6f, 0f, 1.5f, Color.argb(95, 0, 0, 0))
    }

    // 档位条画笔
    private val barUnlitFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = colorUnlitFill
    }
    private val barUnlitStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.2f
        color = colorUnlitStroke
    }
    private val barLitGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val barLitFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val barLitRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.2f
    }

    private fun ensureLayoutCached(cx: Float) {
        if (cx == cachedCenterX) return
        cachedCenterX = cx

        val stackCenterY = 180f
        val barsBaseLeft = cx - 122f
        lastAnchorLeftX = barsBaseLeft

        for (i in 0 until GEAR_COUNT) {
            val barCenterY = stackCenterY + (3 - i) * BAR_PITCH
            val left = barsBaseLeft + BAR_LEFT_OFFSETS[i] * SCALE
            val width = BAR_WIDTHS[i] * SCALE
            val top = barCenterY - BAR_HEIGHT * 0.5f
            val bottom = barCenterY + BAR_HEIGHT * 0.5f
            val right = left + width
            barRects[i].set(left, top, right, bottom)

            for (gearLevel in 0 until GEAR_COUNT) {
                val stops = GEAR_COLOR_STOPS[gearLevel]
                gearLevelShaders[gearLevel][i] = LinearGradient(
                    left, barCenterY, right, barCenterY,
                    intArrayOf(stops[0], stops[1], stops[2]),
                    floatArrayOf(0f, 0.52f, 1f),
                    Shader.TileMode.CLAMP
                )
            }
            if (i == 0) {
                reverseShader = LinearGradient(
                    left, barCenterY, right, barCenterY,
                    colorReverseLeft, colorReverseRight,
                    Shader.TileMode.CLAMP
                )
            }
        }

        // 预留固定 3 位数字显示区域（以 "888" 等宽宽度为基准，数字在其内居中显示）
        cachedSpeedBoxWidth = speedNumPaint.measureText("888").coerceAtLeast(160f)
        cachedSpeedBoxLeft = barRects[3].right + 14f
        cachedSpeedBoxCenterX = cachedSpeedBoxLeft + cachedSpeedBoxWidth * 0.5f
        cachedSpeedBoxRight = cachedSpeedBoxLeft + cachedSpeedBoxWidth
    }

    override fun draw(
        canvas: Canvas,
        region: XiaoOuSlotRegion,
        ctx: XiaoOuSlotRenderContext,
        alphaFactor: Float
    ) {
        val a = alphaFactor.coerceIn(0f, 1f)
        if (a <= 0.005f) return

        val cx = region.centerX
        ensureLayoutCached(cx)

        // 1. 直接同步仪表盘表显实时车速，消除逐帧低通滤波带来的半拍显示滞后
        val targetSpeed = ctx.vehicleSpeedKmh.coerceIn(0f, 320f)
        displayedSpeed = if (targetSpeed <= 0.01f) 0f else targetSpeed
        val speedInt = displayedSpeed.roundToInt()
        if (speedInt != lastDrawnSpeedInt) {
            lastDrawnSpeedInt = speedInt
            cachedSpeedStr = speedInt.toString()
        }
        val speedText = cachedSpeedStr

        // 2. 解析当前变速箱点亮阶数与对应档位色调
        val lever = ctx.leverGearLabel.uppercase()
        val isReverse = (lever == "R")
        val litCount = when (lever) {
            "P", "N" -> 0
            "R" -> 1
            "D", "M" -> ctx.tcuActualGear?.takeIf { it in 1..GEAR_COUNT } ?: 0
            else -> ctx.tcuActualGear?.takeIf { it in 1..GEAR_COUNT } ?: 0
        }
        val activeColorLevel = (litCount - 1).coerceIn(0, GEAR_COUNT - 1)
        val activeStops = GEAR_COLOR_STOPS[activeColorLevel]
        val targetGear = ctx.tcuTargetGear?.takeIf { it in 1..GEAR_COUNT }

        // 3. 绘制左侧 7 阶弧形变速箱在档阶梯
        val targetPulse = if ((lever == "D" || lever == "M") && targetGear != null && targetGear != litCount) {
            (0.45f + 0.55f * sin(ctx.nowUptimeMs * 0.009).toFloat()).coerceIn(0f, 1f)
        } else {
            0f
        }

        for (i in 0 until GEAR_COUNT) {
            val gearIdx = i + 1
            val rect = barRects[i]
            val isLit = gearIdx <= litCount

            if (isLit) {
                // 外层柔光晕
                val glowColor = if (isReverse) colorReverseRight else activeStops[4]
                barLitGlowPaint.color = ColorUtils.setAlphaComponent(glowColor, (48 * a).roundToInt())
                canvas.drawRoundRect(
                    rect.left - 3.5f, rect.top - 3.5f,
                    rect.right + 3.5f, rect.bottom + 3.5f,
                    BAR_RADIUS + 3.5f, BAR_RADIUS + 3.5f,
                    barLitGlowPaint
                )

                // 主体横向量感渐变（按当前档位大小对应分级色谱）
                barLitFillPaint.shader = if (isReverse) reverseShader else gearLevelShaders[activeColorLevel][i]
                barLitFillPaint.alpha = (255 * a).roundToInt()
                canvas.drawRoundRect(rect, BAR_RADIUS, BAR_RADIUS, barLitFillPaint)

                // 高光描边
                barLitRimPaint.color = ColorUtils.setAlphaComponent(
                    if (isReverse) colorReverseRim else activeStops[3],
                    (235 * a).roundToInt()
                )
                canvas.drawRoundRect(rect, BAR_RADIUS, BAR_RADIUS, barLitRimPaint)
            } else {
                // 未使用档位：柔和中性灰色半透填充 + 浅灰微描边
                barUnlitFillPaint.color = ColorUtils.setAlphaComponent(colorUnlitFill, (135 * a).roundToInt())
                canvas.drawRoundRect(rect, BAR_RADIUS, BAR_RADIUS, barUnlitFillPaint)

                val isTargetBar = (targetGear == gearIdx && targetPulse > 0f)
                barUnlitStrokePaint.color = if (isTargetBar) {
                    ColorUtils.setAlphaComponent(activeStops[3], ((95 + 145 * targetPulse) * a).roundToInt())
                } else {
                    ColorUtils.setAlphaComponent(colorUnlitStroke, (150 * a).roundToInt())
                }
                canvas.drawRoundRect(rect, BAR_RADIUS, BAR_RADIUS, barUnlitStrokePaint)
            }
        }

        // 4. 在预留的 3 位数字固定区域中水平居中绘制瞬时车速（零 RenderTarget / 零 setShadowLayer）
        val speedBaselineY = 218f
        val speedAlpha = (255 * a).roundToInt()
        speedNumPaint.color = Color.WHITE
        com.car.xiaoouscreen.ui.CanvasRenderUtils.drawTextWithSoftShadow(
            canvas, speedText, cachedSpeedBoxCenterX, speedBaselineY,
            speedNumPaint, speedAlpha, shadowDx = 0f, shadowDy = 3f, baseShadowAlpha = (180 * a).roundToInt()
        )

        // 5. 右下角对齐 3 位数字区域右边界绘制简洁 `km/h`
        val unitBaselineY = 276f
        val unitAlpha = (220 * a).roundToInt()
        unitPaint.color = Color.parseColor("#E2E8F0")
        com.car.xiaoouscreen.ui.CanvasRenderUtils.drawTextWithSoftShadow(
            canvas, "km/h", cachedSpeedBoxRight, unitBaselineY,
            unitPaint, unitAlpha, shadowDx = 0f, shadowDy = 1.5f, baseShadowAlpha = (160 * a).roundToInt()
        )
    }

    override fun getLastLeftAnchorX(): Float = lastAnchorLeftX
}
