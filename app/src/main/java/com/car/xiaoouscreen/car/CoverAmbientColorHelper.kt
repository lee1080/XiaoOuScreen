package com.car.xiaoouscreen.car

import com.carlyrics.model.LyricLine
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 纯 Kotlin 氛围灯歌词过滤与封面主色提取辅助器（无 Android 依赖，可直接 JVM 单测）。
 */
object CoverAmbientColorHelper {

    private const val HUE_BINS = 36
    private const val DUPLICATE_TS_WINDOW_MS = 150L
    private const val CHROMATIC_RATIO_MIN = 0.08f

    /**
     * 为氛围灯声学律动提取纯净“原文逐字/原词”轨道：
     * - 仅保留有效人声原文行，绝不采纳翻译文本；
     * - 若上游残留同时间戳双语重复行，优先保留携带逐字时间轴 (`words.isNotEmpty()`) 的原文行。
     */
    fun extractOriginalLyricLinesForRhythm(lines: List<LyricLine>): List<LyricLine> {
        if (lines.isEmpty()) return emptyList()
        val cleaned = lines.filter { line ->
            val t = line.text.trim()
            t.isNotEmpty() && t != "暂无未匹配到歌词"
        }
        if (cleaned.size <= 1) return cleaned

        val result = ArrayList<LyricLine>(cleaned.size)
        for (line in cleaned) {
            val prev = result.lastOrNull()
            if (prev != null && abs(line.timestamp - prev.timestamp) <= DUPLICATE_TS_WINDOW_MS) {
                // 若后一条带原生逐字时间轴而前一条不带，说明后者才是原唱逐字轨
                if (line.words.isNotEmpty() && prev.words.isEmpty()) {
                    result[result.lastIndex] = line
                }
            } else {
                result.add(line)
            }
        }
        return result
    }

    /**
     * 直接对缩略图 ARGB 像素阵列执行去边框、中心加权与 36 区间环形色相聚类的主色提取。
     * 规避 Android Palette 默认过滤深蓝/棕金/肤色区域导致大面积封面偏色或被角落小字抢色的缺陷。
     */
    fun extractDominantAmbientRgb(pixels: IntArray, width: Int, height: Int): Int {
        if (pixels.isEmpty() || width <= 0 || height <= 0 || pixels.size < width * height) {
            return 0xFFFBECAB.toInt()
        }

        val marginX = if (width > 16) max(1, width / 14) else 0
        val marginY = if (height > 16) max(1, height / 14) else 0
        val xStart = marginX
        val xEnd = width - marginX
        val yStart = marginY
        val yEnd = height - marginY

        val cx = width * 0.5f
        val cy = height * 0.5f
        val maxRadius = hypot(cx.toDouble(), cy.toDouble()).toFloat().coerceAtLeast(1f)

        val binWeight = FloatArray(HUE_BINS)
        val binR = FloatArray(HUE_BINS)
        val binG = FloatArray(HUE_BINS)
        val binB = FloatArray(HUE_BINS)

        var totalWeight = 0f
        var chromaticWeight = 0f
        var neutralR = 0f
        var neutralG = 0f
        var neutralB = 0f

        for (y in yStart until yEnd) {
            for (x in xStart until xEnd) {
                val argb = pixels[y * width + x]
                val alpha = (argb ushr 24) and 0xFF
                if (alpha < 128) continue

                val r = (argb ushr 16) and 0xFF
                val g = (argb ushr 8) and 0xFF
                val b = argb and 0xFF

                val rf = r / 255f
                val gf = g / 255f
                val bf = b / 255f

                val maxC = max(rf, max(gf, bf))
                val minC = min(rf, min(gf, bf))
                val delta = maxC - minC
                val v = maxC
                val l = (maxC + minC) * 0.5f
                val s = if (maxC > 0f) delta / maxC else 0f

                val distNorm = (hypot((x - cx).toDouble(), (y - cy).toDouble()).toFloat() / maxRadius).coerceIn(0f, 1f)
                val spatialWeight = 1.0f - 0.35f * distNorm
                totalWeight += spatialWeight

                neutralR += r * spatialWeight
                neutralG += g * spatialWeight
                neutralB += b * spatialWeight

                // 排除极黑噪点、低饱和灰白与刺眼纯白
                if (v < 0.08f || s < 0.14f || l > 0.94f) {
                    continue
                }

                var hue = when {
                    delta <= 1e-5f -> 0f
                    maxC == rf -> 60f * (((gf - bf) / delta) % 6f)
                    maxC == gf -> 60f * (((bf - rf) / delta) + 2f)
                    else -> 60f * (((rf - gf) / delta) + 4f)
                }
                if (hue < 0f) hue += 360f

                val pxWeight = spatialWeight * (0.45f + 0.55f * s) * (0.45f + 0.55f * v)
                val bin = ((hue / 10f).toInt()).coerceIn(0, HUE_BINS - 1)

                binWeight[bin] += pxWeight
                binR[bin] += r * pxWeight
                binG[bin] += g * pxWeight
                binB[bin] += b * pxWeight
                chromaticWeight += pxWeight
            }
        }

        if (totalWeight <= 0f || chromaticWeight <= 0f) {
            return 0xFFFBECAB.toInt()
        }

        // 若图像 92% 以上为纯粹黑白灰（仅带微弱彩色水印），避免吸到边缘噪点，返回暖白中性色
        if (chromaticWeight / totalWeight < CHROMATIC_RATIO_MIN) {
            return 0xFFFBECAB.toInt()
        }

        // 在环形色相直方图中寻找 30° 滑动窗口得分最高的视觉主色调簇
        var bestBin = 0
        var bestClusterScore = -1f
        for (i in 0 until HUE_BINS) {
            val prev = (i - 1 + HUE_BINS) % HUE_BINS
            val next = (i + 1) % HUE_BINS
            val score = binWeight[prev] * 0.65f + binWeight[i] + binWeight[next] * 0.65f
            if (score > bestClusterScore) {
                bestClusterScore = score
                bestBin = i
            }
        }

        val prev = (bestBin - 1 + HUE_BINS) % HUE_BINS
        val next = (bestBin + 1) % HUE_BINS
        val wSum = binWeight[prev] + binWeight[bestBin] + binWeight[next]
        if (wSum <= 0f) {
            return 0xFFFBECAB.toInt()
        }

        val outR = ((binR[prev] + binR[bestBin] + binR[next]) / wSum).roundToInt().coerceIn(0, 255)
        val outG = ((binG[prev] + binG[bestBin] + binG[next]) / wSum).roundToInt().coerceIn(0, 255)
        val outB = ((binB[prev] + binB[bestBin] + binB[next]) / wSum).roundToInt().coerceIn(0, 255)
        return (0xFF shl 24) or (outR shl 16) or (outG shl 8) or outB
    }
}
