package com.carlyrics.recognition

import com.carlyrics.model.MusicSource

/**
 * 蓝牙歌词占坑标题防护与真实曲目身份锚定器自检测试（无需 JUnit 依赖）
 */
object TrackIdentityAnchorTest {

    private fun check(condition: Boolean, message: String) {
        if (!condition) {
            throw AssertionError("Test failed: $message")
        }
    }

    private fun testPrefixAndSuffixCompositeAnchor() {
        val anchor = TrackIdentityAnchor()
        val f1 = anchor.resolve("晴天", "周杰伦", 269_000L, 0L, "", MusicSource.BLUETOOTH, "com.android.bluetooth")
        check(f1.title == "晴天" && f1.artist == "周杰伦" && !f1.isLiveLyricTitle, "Frame 1 should pass real title/artist")

        val f2 = anchor.resolve("故事的小黄花", "晴天 - 周杰伦", 269_000L, 12_000L, "", MusicSource.BLUETOOTH, "com.android.bluetooth")
        check(f2.title == "晴天" && f2.artist == "周杰伦", "Prefix composite artist should keep title=晴天 and artist=周杰伦")
        check(f2.isLiveLyricTitle && f2.liveLyricText == "故事的小黄花", "Frame 2 rawTitle should route to liveLyricText")
        check(!f2.isTrackIdentitySwitch, "Prefix anchor should not trigger track switch")

        val f3 = anchor.resolve("从前从前 有个人爱你很久", "周杰伦 - 晴天", 269_000L, 18_000L, "", MusicSource.BLUETOOTH, "com.android.bluetooth")
        check(f3.title == "晴天" && f3.artist == "周杰伦", "Suffix composite artist should keep title=晴天 and artist=周杰伦")
        check(f3.isLiveLyricTitle && f3.liveLyricText == "从前从前 有个人爱你很久", "Frame 3 rawTitle should route to liveLyricText")
    }

    private fun testSameArtistSameDurationPureTitleLock() {
        val anchor = TrackIdentityAnchor()
        anchor.resolve("晴天", "周杰伦", 269_000L, 1_000L, "", MusicSource.BLUETOOTH, "com.android.bluetooth")

        val f2 = anchor.resolve("故事的小黄花", "周杰伦", 269_000L, 13_000L, "", MusicSource.BLUETOOTH, "com.android.bluetooth")
        check(f2.title == "晴天" && f2.artist == "周杰伦", "Same artist + same duration should lock title=晴天")
        check(f2.isLiveLyricTitle && f2.liveLyricText == "故事的小黄花", "Lyric line should be extracted")

        val f3 = anchor.resolve("但偏偏 雨渐渐", "周杰伦", 269_500L, 22_000L, "", MusicSource.BLUETOOTH, "com.android.bluetooth")
        check(f3.title == "晴天" && f3.liveLyricText == "但偏偏 雨渐渐", "Duration within 2s tolerance should stay locked")

        val f4 = anchor.resolve("把你画在心里面", "周杰伦", 269_000L, -1L, "", MusicSource.BLUETOOTH, "com.android.bluetooth")
        check(f4.title == "晴天" && f4.liveLyricText == "把你画在心里面", "Metadata-only broadcast with unknown pos (-1) should stay locked")

        // 复现车机实测场景：歌曲中后段(155s)收到复合歌手栏 "<歌手>/<歌名>" 且 pos=0 的蓝牙歌词帧，不得误判切歌
        val starboyAnchor = TrackIdentityAnchor()
        starboyAnchor.resolve("Starboy 🅴", "The Weeknd/Daft Punk", 230_000L, 155_125L, "", MusicSource.BLUETOOTH, "com.android.bluetooth")
        val lyricZeroPos = starboyAnchor.resolve(
            "100 on the dash get me close to God",
            "The Weeknd/Daft Punk/Starboy 🅴",
            230_000L,
            0L,
            "",
            MusicSource.BLUETOOTH,
            "com.android.bluetooth"
        )
        check(
            lyricZeroPos.title == "Starboy 🅴" &&
                lyricZeroPos.artist == "The Weeknd/Daft Punk" &&
                lyricZeroPos.isLiveLyricTitle &&
                !lyricZeroPos.isTrackIdentitySwitch &&
                lyricZeroPos.liveLyricText == "100 on the dash get me close to God",
            "Composite artist containing anchored title with pos=0 must stay locked as live lyric"
        )
    }

    private fun testMidSongConnectDeferredCompositeSplitAndNoCollabFalsePositive() {
        // 1. 正常合唱与双语艺人不可误拆
        val collabAnchor = TrackIdentityAnchor()
        val collab = collabAnchor.resolve("珊瑚海", "周杰伦 / 梁心颐", 256_000L, 10_000L, "", MusicSource.BLUETOOTH, "com.android.bluetooth")
        check(collab.title == "珊瑚海" && collab.artist == "周杰伦 / 梁心颐" && !collab.isLiveLyricTitle, "Collab artist must not be split")

        val bilingual = collabAnchor.resolve("青鸟", "生物股长 - いきものがかり", 215_000L, 10_000L, "", MusicSource.BLUETOOTH, "com.android.bluetooth")
        check(bilingual.title == "青鸟" && bilingual.artist == "生物股长 - いきものがかり" && !bilingual.isLiveLyricTitle, "Bilingual artist must not be split on normal track")

        // 2. 歌曲中途连上蓝牙且首帧就是歌词，第2帧跳变时安全反解 "歌名 - 歌手"
        val btAnchor = TrackIdentityAnchor()
        val m1 = btAnchor.resolve("故事的小黄花", "晴天 - 周杰伦", 269_000L, 15_000L, "", MusicSource.BLUETOOTH, "com.android.bluetooth")
        check(m1.title == "故事的小黄花" && !m1.isLiveLyricTitle, "Frame 1 waits for jump before splitting")

        val m2 = btAnchor.resolve("从前从前 有个人爱你很久", "晴天 - 周杰伦", 269_000L, 18_000L, "", MusicSource.BLUETOOTH, "com.android.bluetooth")
        check(m2.title == "晴天" && m2.artist == "周杰伦", "Frame 2 should split real title and artist from composite artist")
        check(m2.isTrackIdentitySwitch && m2.isLiveLyricTitle && m2.liveLyricText == "从前从前 有个人爱你很久", "Frame 2 should mark identity switch and emit lyric")

        val m3 = btAnchor.resolve("但偏偏 雨渐渐", "晴天 - 周杰伦", 269_000L, 21_000L, "", MusicSource.BLUETOOTH, "com.android.bluetooth")
        check(m3.title == "晴天" && m3.artist == "周杰伦" && !m3.isTrackIdentitySwitch && m3.liveLyricText == "但偏偏 雨渐渐", "Frame 3 should stay locked on 晴天")
    }

    private fun testRealTrackSwitchBreaksLock() {
        val anchor = TrackIdentityAnchor()
        anchor.resolve("晴天", "周杰伦", 269_000L, 15_000L, "id_1", MusicSource.BLUETOOTH, "com.android.bluetooth")
        anchor.resolve("故事的小黄花", "周杰伦", 269_000L, 25_000L, "id_1", MusicSource.BLUETOOTH, "com.android.bluetooth")

        // 1. 同歌手但时长差 > 2s -> 切歌
        val diffDur = anchor.resolve("七里香", "周杰伦", 299_000L, 26_000L, "id_1", MusicSource.BLUETOOTH, "com.android.bluetooth")
        check(diffDur.title == "七里香" && !diffDur.isLiveLyricTitle && diffDur.isTrackIdentitySwitch, "Duration diff > 2s must switch track")

        // 2. 同歌手且时长恰好相近 (<= 2s)，但进度从高水位归零到片头 -> 切歌
        anchor.resolve("故事的小黄花", "周杰伦", 299_000L, 180_000L, "", MusicSource.BLUETOOTH, "com.android.bluetooth")
        val posReset = anchor.resolve("稻香", "周杰伦", 299_500L, 500L, "", MusicSource.BLUETOOTH, "com.android.bluetooth")
        check(posReset.title == "稻香" && !posReset.isLiveLyricTitle && posReset.isTrackIdentitySwitch, "Position reset from 180s to 0.5s must switch track")

        // 3. mediaId 变化 -> 切歌
        anchor.resolve("稲香歌词", "周杰伦", 223_000L, 20_000L, "id_a", MusicSource.MEDIA_SESSION, "com.luna.music")
        val diffId = anchor.resolve("夜曲", "周杰伦", 223_000L, 21_000L, "id_b", MusicSource.MEDIA_SESSION, "com.luna.music")
        check(diffId.title == "夜曲" && !diffId.isLiveLyricTitle && diffId.isTrackIdentitySwitch, "MediaId change must switch track")

        // 4. 换歌手 -> 切歌
        val diffArtist = anchor.resolve("十年", "陈奕迅", 223_000L, 22_000L, "", MusicSource.MEDIA_SESSION, "com.luna.music")
        check(diffArtist.title == "十年" && diffArtist.artist == "陈奕迅" && !diffArtist.isLiveLyricTitle, "Artist change must switch track")

        // 5. 结构化文件名 -> 切歌
        val structured = anchor.resolve("02. 富士山下.flac", "陈奕迅", 223_000L, 25_000L, "", MusicSource.MEDIA_SESSION, "com.luna.music")
        check(structured.title == "02. 富士山下.flac" && !structured.isLiveLyricTitle, "Structured filename title must switch track")
    }

    private fun testBluetoothMirrorAndPlaceholders() {
        val anchor = TrackIdentityAnchor()
        anchor.resolve("晴天", "周杰伦", 269_000L, 5_000L, "", MusicSource.BLUETOOTH, "com.android.bluetooth")
        anchor.resolve("故事的小黄花", "周杰伦", 269_000L, 15_000L, "", MusicSource.BLUETOOTH, "com.android.bluetooth")

        check(anchor.matchesBluetoothMirror("晴天", "晴天"), "Exact BT title should match mirror")
        check(anchor.matchesBluetoothMirror("晴天", "故事的小黄花"), "Raw BT lyric title should match mirror")
        check(!anchor.matchesBluetoothMirror("晴天", "七里香"), "Unrelated song must not match BT mirror")

        val timeCode = anchor.resolve("01:23 / 04:30", "周杰伦", 269_000L, 18_000L, "", MusicSource.BLUETOOTH, "com.android.bluetooth")
        check(timeCode.title == "晴天" && timeCode.liveLyricText == null, "Timecode must not be emitted as live lyric")

        // 空歌手+空mediaId时不锁死（防止未知歌手的正常歌被卡住）
        val blankArtistAnchor = TrackIdentityAnchor()
        blankArtistAnchor.resolve("Song A", "", 0L, 10_000L, "", MusicSource.BLUETOOTH, "com.android.bluetooth")
        val songB = blankArtistAnchor.resolve("Song B", "", 0L, 12_000L, "", MusicSource.BLUETOOTH, "com.android.bluetooth")
        check(songB.title == "Song B" && !songB.isLiveLyricTitle, "Blank artist + blank mediaId must not lock")

        // 纯数字歌名（如《11》《2002》）必须放行，仅无歌手的 "0"、时间轴、系统常驻文案拦截
        check(!TrackIdentityAnchor.isInvalidPlaceholderTrack("11", "队长/黄礼格"), "Numeric song title '11' must not be rejected")
        check(!TrackIdentityAnchor.isInvalidPlaceholderTrack("2002", "Anne-Marie"), "Numeric song title '2002' must not be rejected")
        check(TrackIdentityAnchor.isInvalidPlaceholderTrack("0", ""), "Placeholder '0' with blank artist must be rejected")
        check(TrackIdentityAnchor.isInvalidPlaceholderTrack("正在运行", "音乐"), "System keep-alive notification must be rejected")
        check(TrackIdentityAnchor.isInvalidPlaceholderTrack("FM 98.5", ""), "Radio frequency must be rejected")
    }

    private fun testRealLogSwitchAndCreditRecovery() {
        // 复现实车日志场景：
        // 1) 《分分钟需要你 (Live)》切歌到《11》瞬间，先收到上一首滞后尾帧 "作曲: 林子祥" + 新歌时长 234s + pos=0
        val anchor = TrackIdentityAnchor()
        anchor.resolve("分分钟需要你 (Live)", "毛不易/单依纯", 243_000L, 238_631L, "", MusicSource.BLUETOOTH, "com.android.bluetooth")
        val staleTrailing = anchor.resolve(
            "作曲: 林子祥",
            "毛不易/单依纯/分分钟需要你 (Live)",
            234_000L,
            0L,
            "",
            MusicSource.BLUETOOTH,
            "com.android.bluetooth"
        )
        check(
            staleTrailing.title == "分分钟需要你 (Live)" &&
                staleTrailing.isLiveLyricTitle &&
                !staleTrailing.isTrackIdentitySwitch,
            "Stale trailing lyric frame with old title in artist must not hijack track on duration change"
        )

        // 2) 随后《11》真实帧到达，正常切换并锁定；后续 "制作人: 队长/..." 与歌词帧不得再劫持歌名
        val song11 = anchor.resolve("11", "队长/黄礼格", 234_000L, 0L, "", MusicSource.BLUETOOTH, "com.android.bluetooth")
        check(song11.title == "11" && song11.artist == "队长/黄礼格" && song11.isTrackIdentitySwitch, "Song '11' should switch cleanly")

        val creditFrame = anchor.resolve("制作人: 队长/高孟昊/关天天", "队长/黄礼格/11", 234_000L, 0L, "", MusicSource.BLUETOOTH, "com.android.bluetooth")
        check(creditFrame.title == "11" && creditFrame.artist == "队长/黄礼格" && creditFrame.isLiveLyricTitle, "Credit line must stay anchored on '11'")

        // 3) 兜底场景：若首次接入就落在演职员行上，后续真实歌名到达时立即纠偏升级
        val midAnchor = TrackIdentityAnchor()
        midAnchor.resolve("制作人: 队长/高孟昊/关天天", "队长/黄礼格/11", 234_000L, 10_000L, "", MusicSource.BLUETOOTH, "com.android.bluetooth")
        val recovered = midAnchor.resolve("11", "队长/黄礼格", 234_000L, 11_000L, "", MusicSource.BLUETOOTH, "com.android.bluetooth")
        check(recovered.title == "11" && recovered.artist == "队长/黄礼格" && recovered.isTrackIdentitySwitch, "Credit-line anchor must yield to real title '11'")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        testPrefixAndSuffixCompositeAnchor()
        testSameArtistSameDurationPureTitleLock()
        testMidSongConnectDeferredCompositeSplitAndNoCollabFalsePositive()
        testRealTrackSwitchBreaksLock()
        testBluetoothMirrorAndPlaceholders()
        testRealLogSwitchAndCreditRecovery()
        println("ALL TrackIdentityAnchorTest CHECKS PASSED (6/6 groups)")
    }
}
