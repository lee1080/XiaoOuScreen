package com.carlyrics.lyrics

/**
 * 歌词歌名/歌手匹配与清洗规则单元测试（无需 JUnit 依赖）
 */
object LyricsMatchingTest {

    private fun check(condition: Boolean, message: String) {
        if (!condition) {
            throw AssertionError("Test failed: $message")
        }
    }

    private fun testTitleMatchingCoverageAndSafety() {
        val mgr = LyricsApiManager()

        // 1. 电影副标题/括号/分隔符等价匹配
        check(mgr.evaluateTitleMatch("恰好 (电影《功夫联盟》主题曲)", "恰好 - 电影《功夫联盟》主题曲") >= 85, "Parenthesized vs hyphenated OST title should match")
        check(mgr.evaluateTitleMatch("恰好 (电影《功夫联盟》主题曲)", "恰好") == 100, "Parenthesized subtitle vs clean title should match")
        check(mgr.evaluateTitleMatch("恰好 - 电影《功夫联盟》主题曲", "恰好") >= 85, "Hyphenated subtitle vs clean title should match")

        // 2. 真正一字不落（保留括号）最高权重 120 分
        check(mgr.evaluateTitleMatch("11", "11") == 120, "Pure numeric title '11' should exact match (120)")
        check(mgr.evaluateTitleMatch("晴天", "晴天") == 120, "Exact title '晴天' should score 120")

        // 3. 文件名序号、音频扩展名、feat 后缀、嵌套括号、版本标签
        check(mgr.evaluateTitleMatch("02. 富士山下.flac", "富士山下") >= 85, "Track number and audio ext should match clean title")
        check(mgr.evaluateTitleMatch("Stay feat. Justin Bieber", "Stay") >= 85, "Inline feat. should match clean title")
        check(mgr.evaluateTitleMatch("分分钟需要你 (Live (2024))", "分分钟需要你 (Live版)") >= 75, "Nested parens and Live版 should match")
        check(mgr.evaluateTitleMatch("晴天 (Live版)", "晴天") >= 75, "Live版 suffix should match")
        check(mgr.evaluateTitleMatch("晴天", "晴天 (Live版)") in 75..85, "Exact request vs Live版 should score strictly below 120")

        // 4. 严防短词/相似不同歌与网红/伴奏/DJ/翻唱衍生版劫持原版
        check(mgr.evaluateTitleMatch("爱", "爱如潮水") == 0, "Single-char title must not fuzzy-match longer song")
        check(mgr.evaluateTitleMatch("小城故事", "小城故事多") == 0, "Distinct song title must not match")
        check(mgr.evaluateTitleMatch("晴", "晴天") == 0, "Single char must not match")
        check(mgr.evaluateTitleMatch("晴天", "晴天 (网红版)") == 0, "Original '晴天' must reject '晴天 (网红版)'")
        check(mgr.evaluateTitleMatch("晴天", "晴天 - 伴奏") == 0, "Original '晴天' must reject instrumental")
        check(mgr.evaluateTitleMatch("晴天", "晴天 (DJ版)") == 0, "Original '晴天' must reject DJ remix")
        check(mgr.evaluateTitleMatch("晴天", "晴天 (0.8x)") == 0, "Original '晴天' must reject 0.8x sped/slowed")
        check(mgr.evaluateTitleMatch("晴天 (网红版)", "晴天 (网红版)") == 120, "Exact '晴天 (网红版)' should match itself with 120")
        check(mgr.evaluateTitleMatch("晴天", "晴天") > mgr.evaluateTitleMatch("晴天", "晴天 (Live版)"), "Exact match must beat Live版")

        // 5. 英文歌曲专项匹配与误伤防护
        check(mgr.evaluateTitleMatch("Dancing With Your Ghost", "Dancing") == 0, "'With' in English title must not truncate to 'Dancing'")
        check(mgr.evaluateTitleMatch("Stay With Me", "Stay") == 0, "'Stay With Me' must not match 'Stay'")
        check(mgr.evaluateTitleMatch("Stay With Me (Acoustic)", "Stay With Me") >= 85, "English title with parenthesized suffix should match")
        check(mgr.evaluateTitleMatch("Anti-Hero", "Anti-Hero (Acoustic)") in 75..85, "Hyphenated English title must stay intact")
        check(mgr.evaluateTitleMatch("Anti-Hero", "Anti") == 0, "Hyphenated English title must not truncate at '-'")
        check(mgr.evaluateTitleMatch("Father", "Far") == 0, "Stopword softening must not corrupt words like 'Father'")
        check(mgr.evaluateTitleMatch("Feather", "Fear") == 0, "Stopword softening must not corrupt words like 'Feather'")
        check(mgr.evaluateTitleMatch("Déjà Vu", "Deja Vu") == 120, "Accented English/French titles should fold diacritics")
        check(mgr.evaluateTitleMatch("Me & You", "Me and You") == 100, "'&' and 'and' should match in English titles")
        check(mgr.evaluateTitleMatch("Yesterday - 2009 Remaster", "Yesterday") >= 85, "Remaster year suffix should match")
        check(mgr.evaluateTitleMatch("Blinding Lights", "Blinding Lights (Sped Up)") == 0, "Original 'Blinding Lights' must reject Sped Up")
        check(mgr.evaluateTitleMatch("Blinding Lights Sped Up", "Blinding Lights") >= 75, "Explicit Sped Up fallback should match")
        check(mgr.extractTitleStrippingLeadingArtist("Alan Walker - Faded", "Alan Walker") == "Faded", "Leading 'Artist - Title' should unwrap")
    }

    private fun testArtistMatching() {
        val mgr = LyricsApiManager()
        check(mgr.evaluateArtistMatch("周杰伦", "周杰伦") == 40, "Exact artist match should score 40")
        check(mgr.evaluateArtistMatch("队长/黄礼格", "队长") == 30, "Multi-artist slash list should match primary artist")
        check(mgr.evaluateArtistMatch("A-Lin", "黄丽玲") == 30, "Alias A-Lin should match 黄丽玲")
        check(mgr.evaluateArtistMatch("Celine Dion", "Céline Dion") == 40, "Accented artist names should exact match")
        check(mgr.evaluateArtistMatch("Travis Scott x Drake", "Drake") == 30, "'x' collab delimiter should match")
        check(mgr.evaluateArtistMatch("Lady Gaga and Bradley Cooper", "Lady Gaga") == 30, "'and' collab delimiter should match")
        check(mgr.evaluateArtistMatch("周杰伦", "陈奕迅") == -100, "Mismatched artist must be rejected")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        testTitleMatchingCoverageAndSafety()
        testArtistMatching()
        println("ALL LyricsMatchingTest CHECKS PASSED (2/2 groups)")
    }
}
