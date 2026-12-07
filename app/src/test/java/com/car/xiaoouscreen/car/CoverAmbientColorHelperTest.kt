package com.car.xiaoouscreen.car

import com.carlyrics.model.LyricLine
import com.carlyrics.model.LyricWord

/**
 * 氛围灯原词过滤与封面主色提取自检测试（无需 JUnit 依赖）
 */
object CoverAmbientColorHelperTest {

    private fun check(condition: Boolean, message: String) {
        if (!condition) {
            throw AssertionError("Test failed: $message")
        }
    }

    private fun testExtractOriginalLyricLinesForRhythm() {
        val mixed = listOf(
            LyricLine(
                timestamp = 10_000L,
                text = "你好世界",
                words = emptyList()
            ),
            LyricLine(
                timestamp = 10_050L,
                text = "Hello world",
                words = listOf(
                    LyricWord("Hello", 10_050L, 400L),
                    LyricWord("world", 10_500L, 500L)
                )
            ),
            LyricLine(
                timestamp = 15_000L,
                text = "Kimi ga suki",
                words = listOf(LyricWord("Kimi", 15_000L, 400L)),
                translation = "我喜欢你"
            ),
            LyricLine(
                timestamp = 86_400_000L,
                text = "暂无未匹配到歌词"
            )
        )

        val rhythmLines = CoverAmbientColorHelper.extractOriginalLyricLinesForRhythm(mixed)
        check(rhythmLines.size == 2, "Expected 2 original vocal lines, got ${rhythmLines.size}")
        check(rhythmLines[0].text == "Hello world" && rhythmLines[0].words.size == 2, "Should prefer original line with karaoke words on duplicate timestamps")
        check(rhythmLines[1].text == "Kimi ga suki" && rhythmLines[1].words.size == 1, "Should always keep original text & words rather than translation")
    }

    private fun makeTestGrid(width: Int, height: Int, painter: (x: Int, y: Int) -> Int): IntArray {
        val px = IntArray(width * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                px[y * width + x] = painter(x, y)
            }
        }
        return px
    }

    private fun testDominantColorResistsSmallCornerBadge() {
        // 模拟深蓝海洋专辑封面（主面积深蓝 #153E7E，左上角仅 4% 小红标 #FF1010，四边带黑框）
        val w = 64
        val h = 64
        val grid = makeTestGrid(w, h) { x, y ->
            when {
                x < 3 || x >= w - 3 || y < 3 || y >= h - 3 -> 0xFF000000.toInt()
                x in 6..14 && y in 6..14 -> 0xFFFF1010.toInt()
                else -> 0xFF153E7E.toInt()
            }
        }
        val rgb = CoverAmbientColorHelper.extractDominantAmbientRgb(grid, w, h)
        val r = (rgb ushr 16) and 0xFF
        val g = (rgb ushr 8) and 0xFF
        val b = rgb and 0xFF
        check(b > r + 40 && b > g + 20, "Deep blue cover should extract blue rather than small red corner badge: r=$r g=$g b=$b")
    }

    private fun testMonochromeCoverFallsBackNeutralInsteadOfNoise() {
        // 96% 纯黑白灰封面 + 3% 边缘绿色水印 -> 应回退到暖白中性色，而非变成刺眼绿色
        val w = 64
        val h = 64
        val grid = makeTestGrid(w, h) { x, y ->
            when {
                x in 52..57 && y in 52..57 -> 0xFF00FF20.toInt()
                (x + y) % 2 == 0 -> 0xFF202020.toInt()
                else -> 0xFFE5E5E5.toInt()
            }
        }
        val rgb = CoverAmbientColorHelper.extractDominantAmbientRgb(grid, w, h)
        check(rgb == 0xFFFBECAB.toInt(), "Monochrome cover should return warm neutral fallback instead of green watermark: ${Integer.toHexString(rgb)}")
    }

    private fun testWarmGoldAlbumCoverPreserved() {
        // 暖棕金色封面（Android Palette 易过滤的暖色区间），必须准确提取出暖金色 (R > G > B)
        val w = 64
        val h = 64
        val grid = makeTestGrid(w, h) { _, _ -> 0xFFD49238.toInt() }
        val rgb = CoverAmbientColorHelper.extractDominantAmbientRgb(grid, w, h)
        val r = (rgb ushr 16) and 0xFF
        val g = (rgb ushr 8) and 0xFF
        val b = rgb and 0xFF
        check(r > 180 && g in 110..175 && b < 80, "Warm gold cover should extract gold RGB: r=$r g=$g b=$b")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        testExtractOriginalLyricLinesForRhythm()
        testDominantColorResistsSmallCornerBadge()
        testMonochromeCoverFallsBackNeutralInsteadOfNoise()
        testWarmGoldAlbumCoverPreserved()
        println("ALL CoverAmbientColorHelperTest CHECKS PASSED (4/4 groups)")
    }
}
