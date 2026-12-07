package com.carlyrics.lyrics

import com.carlyrics.model.LyricLine

/**
 * 双轨歌词解析与「原文 / 翻译」展示解析单元测试（无需 JUnit 依赖）
 */
object DualTrackLrcParserTest {

    private fun check(condition: Boolean, message: String) {
        if (!condition) {
            throw AssertionError("Test failed: $message")
        }
    }

    private fun testSeparateOriginalAndTranslationTracksWithYrcAndOffset() {
        val yrcOrig = """
            [offset:200]
            [10250,3200](10250,400,0)Hello (10650,600,0)world
            [15000,2500](15000,500,0)Second (15500,500,0)line
            [20000,2000](20000,400,0)No (20400,400,0)trans
        """.trimIndent()
        // tlyric 使用标准 LRC 时间戳（略微差几十毫秒且无 [offset]），含 "//" 占位
        val tlyric = """
            [00:10.30]你好世界
            [00:15.10]第二行
            [00:20.00]//
        """.trimIndent()

        val parsed = DualTrackLrcParser.parse(yrcOrig, tlyric)
        check(parsed.size == 3, "Should keep 3 original lines without duplicating translation lines, got ${parsed.size}")
        check(parsed[0].text == "Hello world", "Original text line 0 mismatch: ${parsed[0].text}")
        check(parsed[0].words.size == 2, "Should retain original karaoke words")
        check(parsed[0].translation == "你好世界", "Line 0 translation mismatch: ${parsed[0].translation}")
        check(parsed[1].translation == "第二行", "Line 1 translation mismatch: ${parsed[1].translation}")
        check(parsed[2].translation == null, "'//' placeholder should be ignored, got ${parsed[2].translation}")

        val originalView = LyricLine.resolveDisplayList(parsed, preferTranslation = false)
        check(originalView[0].text == "Hello world" && originalView[0].words.size == 2, "原文模式应保持原文及逐字时间轴")

        val transView = LyricLine.resolveDisplayList(parsed, preferTranslation = true)
        check(transView[0].text == "你好世界", "翻译模式第0行应显示译文")
        check(transView[0].words.isEmpty(), "翻译模式切换为译文时必须清空原文逐字时间轴，避免卡拉OK错位")
        check(transView[2].text == "No trans" && transView[2].words.size == 2, "无翻译行应回退为原文并保留其逐字时间轴")
    }

    private fun testClosestNeighborAlignmentWithMissingLines() {
        val orig = """
            [00:08.00]作词：Someone
            [00:12.00]First verse
            [00:13.00]Quick follow up
        """.trimIndent()
        val tlyric = """
            [00:12.95]紧随其后
        """.trimIndent()

        val parsed = DualTrackLrcParser.parse(orig, tlyric)
        check(parsed.size == 3, "Expected 3 lines")
        check(parsed[1].translation == null, "12.95s should match 13.00s (diff 50ms) rather than 12.00s (diff 950ms)")
        check(parsed[2].translation == "紧随其后", "Line 2 should receive translation")
    }

    private fun testLegacyConcatenatedDualTrackFallback() {
        val legacyCombined = """
            [00:10.00]Line A
            [00:25.00]Line B
            [00:40.00]Line C
            [00:55.00]Line D
            [00:10.10]第一行
            [00:25.00]第二行
            [00:40.20]第三行
            [00:55.00]第四行
        """.trimIndent()

        val parsed = DualTrackLrcParser.parse(legacyCombined)
        check(parsed.size == 4, "Legacy concatenated LRC should collapse into 4 lines, got ${parsed.size}")
        check(parsed[0].text == "Line A" && parsed[0].translation == "第一行", "Row 0 mismatch")
        check(parsed[3].text == "Line D" && parsed[3].translation == "第四行", "Row 3 mismatch")
    }

    private fun testInterleavedSameTimestampBilingualAndRomajiSafety() {
        val interleaved = """
            [00:10.00]君が好き
            [00:10.00]我喜欢你
            [00:15.00]夜明け前
            [00:15.00]yoake mae
            [00:20.00]Fast one
            [00:20.15]Fast two
        """.trimIndent()

        val parsed = DualTrackLrcParser.parse(interleaved)
        check(parsed.size == 5, "Japanese+Chinese should merge, while Romaji/English consecutive lines must not merge as translation, got ${parsed.size}")
        check(parsed[0].text == "君が好き" && parsed[0].translation == "我喜欢你", "Japanese + Han Chinese should merge")
        check(parsed[1].text == "夜明け前" && parsed[1].translation == null, "Pure Latin Romaji should not be treated as Chinese translation")
        check(parsed[2].text == "yoake mae", "Romaji line remains independent if inside single LRC")
    }

    private fun testCompressedMultiTagLrcNotSplitAsConcatenated() {
        val compressed = """
            [00:15.00][01:20.00]Chorus line
            [00:20.00][01:25.00]Next chorus line
        """.trimIndent()

        val parsed = DualTrackLrcParser.parse(compressed)
        check(parsed.size == 4, "Compressed multi-tag LRC should expand cleanly to 4 lines, got ${parsed.size}")
        check(parsed[0].timestamp == 15_000L && parsed[2].timestamp == 80_000L, "Timestamps should preserve compressed chorus expansion")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        testSeparateOriginalAndTranslationTracksWithYrcAndOffset()
        testClosestNeighborAlignmentWithMissingLines()
        testLegacyConcatenatedDualTrackFallback()
        testInterleavedSameTimestampBilingualAndRomajiSafety()
        testCompressedMultiTagLrcNotSplitAsConcatenated()
        println("ALL DualTrackLrcParserTest CHECKS PASSED (5/5 groups)")
    }
}
