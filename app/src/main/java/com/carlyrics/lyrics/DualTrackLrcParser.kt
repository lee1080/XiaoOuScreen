package com.carlyrics.lyrics

import com.carlyrics.model.LyricLine
import com.carlyrics.model.LyricWord
import kotlin.math.abs

/**
 * 纯 Kotlin 双轨歌词解析器。
 *
 * 支持：
 * 1. 分离传入原文轨 [lrc] 与翻译轨 [tlyric]（优先方案：主流音源无歧义对齐）；
 * 2. 兼容单字符串双语 LRC 兜底拆分（旧版/三方插件首尾拼接双轨、或同时间戳双语并存的本地 LRC）；
 * 3. 过滤 "//" 占位翻译并自动识别 [offset] 与逐字 YRC/KRC 时间轴。
 */
object DualTrackLrcParser {

    private val OFFSET_REGEX = Regex("""\[offset:\s*([+-]?\d+)\s*\]""", RegexOption.IGNORE_CASE)
    private val TIME_REGEX = Regex("""\[(\d{1,3}):(\d{2})(?:[.:](\d{2,3}))?\]""")
    private val YRC_LINE_REGEX = Regex("""^\[(\d+),(\d+)\]""")
    private val WORD_TAG_REGEX = Regex("""(?:<|\()(\d+),(\d+)(?:,\d+)?(?:>|\))([^<>()\[\]\n\r]+)""")

    private const val TRACK_ALIGN_WINDOW_MS = 650L
    private const val SAME_LINE_TIE_WINDOW_MS = 250L
    private const val CONCAT_DROP_THRESHOLD_MS = 10_000L

    private val EMPTY_TRANS_PLACEHOLDERS = setOf(
        "//", "/", "-", "--", "—", "暂无翻译", "无翻译"
    )

    private val META_PREFIXES = arrayOf(
        "[ti:", "[ar:", "[al:", "[by:", "[offset:", "[hash:", "[sign:", "[total:"
    )

    private data class TrackParseResult(
        val entries: List<LyricLine>,
        val hasExplicitOffset: Boolean,
        val explicitOffsetMs: Long,
        val isSingleTagOrder: List<Boolean>
    )

    /**
     * 解析歌词文本。当 [tlyric] 非空时，分别解析两轨并按时间戳最近邻对齐到 [LyricLine.translation]。
     */
    fun parse(lrc: String, tlyric: String? = null): List<LyricLine> {
        if (lrc.isBlank()) return emptyList()

        val origParsed = parseTrackInternal(lrc, overrideOffsetMs = null)
        if (!tlyric.isNullOrBlank()) {
            val origSorted = origParsed.entries.sortedBy { it.timestamp }
            val transDirect = parseTrackInternal(tlyric, overrideOffsetMs = null)
            val transSorted = if (!transDirect.hasExplicitOffset && origParsed.hasExplicitOffset && origParsed.explicitOffsetMs != 0L) {
                val directMatches = countAlignedMatches(origSorted, cleanTranslationTrack(transDirect.entries.sortedBy { it.timestamp }))
                val shifted = parseTrackInternal(tlyric, overrideOffsetMs = origParsed.explicitOffsetMs)
                val shiftedMatches = countAlignedMatches(origSorted, cleanTranslationTrack(shifted.entries.sortedBy { it.timestamp }))
                if (shiftedMatches > directMatches) shifted.entries.sortedBy { it.timestamp } else transDirect.entries.sortedBy { it.timestamp }
            } else {
                transDirect.entries.sortedBy { it.timestamp }
            }
            return attachTranslationTrack(origSorted, cleanTranslationTrack(transSorted))
        }

        // 无独立翻译轨时：先检测旧版拼接双轨（原文段结尾时间突然回跳至歌曲开头且后续时间高度重合）
        val splitResult = trySplitConcatenatedTracks(origParsed.entries, origParsed.isSingleTagOrder)
        if (splitResult != null) {
            return attachTranslationTrack(
                splitResult.first.sortedBy { it.timestamp },
                cleanTranslationTrack(splitResult.second.sortedBy { it.timestamp })
            )
        }

        // 再检测同时间戳或极近时间戳交替双语行（如第三方接口/本地双语 .lrc）
        return mergeInterleavedBilingualLines(origParsed.entries.sortedBy { it.timestamp })
    }

    private fun parseTrackInternal(raw: String, overrideOffsetMs: Long?): TrackParseResult {
        val result = mutableListOf<LyricLine>()
        val isSingleTagOrder = mutableListOf<Boolean>()
        var hasExplicitOffset = false
        var explicitOffsetMs = 0L

        for (line in raw.lines()) {
            val offsetMatch = OFFSET_REGEX.find(line)
            if (offsetMatch != null) {
                hasExplicitOffset = true
                explicitOffsetMs = offsetMatch.groupValues[1].toLongOrNull() ?: 0L
                break
            }
        }

        val globalOffset = overrideOffsetMs ?: explicitOffsetMs

        for (line in raw.lines()) {
            val trimmedLine = line.trim()
            if (trimmedLine.isEmpty()) continue
            val lowerTrimmed = trimmedLine.lowercase()
            if (META_PREFIXES.any { lowerTrimmed.startsWith(it) }) continue

            val standardTimes = TIME_REGEX.findAll(trimmedLine).toList()
            if (standardTimes.isNotEmpty()) {
                val rawContent = TIME_REGEX.replace(trimmedLine, "").trim()
                if (rawContent.isEmpty()) continue

                val isSingleTag = standardTimes.size == 1
                for (match in standardTimes) {
                    val min = match.groupValues[1].toLong()
                    val sec = match.groupValues[2].toLong()
                    val ms = match.groupValues[3].takeIf { it.isNotEmpty() }?.let {
                        if (it.length == 2) it.toLong() * 10 else it.toLong()
                    } ?: 0L
                    val lineTs = (min * 60_000 + sec * 1000 + ms + globalOffset).coerceAtLeast(0L)

                    val words = mutableListOf<LyricWord>()
                    val wordMatches = wordTagRegexFindAll(rawContent)

                    val cleanText = if (wordMatches.isNotEmpty()) {
                        val sb = StringBuilder()
                        for (wm in wordMatches) {
                            val startVal = wm.groupValues[1].toLong()
                            val durVal = wm.groupValues[2].toLong()
                            val wText = wm.groupValues[3]
                            val wordStart = if (startVal < 60_000L) {
                                lineTs + startVal
                            } else {
                                (startVal + globalOffset).coerceAtLeast(0L)
                            }
                            words.add(LyricWord(text = wText, startTime = wordStart, duration = durVal))
                            sb.append(wText)
                        }
                        sb.toString().trim()
                    } else {
                        rawContent.replace(Regex("""<[^>]+>|\([0-9,]+\)"""), "").trim()
                    }

                    if (cleanText.isNotBlank()) {
                        result.add(LyricLine(timestamp = lineTs, text = cleanText, words = words))
                        isSingleTagOrder.add(isSingleTag)
                    }
                }
                continue
            }

            val yrcMatch = YRC_LINE_REGEX.find(trimmedLine)
            if (yrcMatch != null) {
                val lineTs = (yrcMatch.groupValues[1].toLong() + globalOffset).coerceAtLeast(0L)
                val rawContent = trimmedLine.substring(yrcMatch.range.last + 1).trim()
                val wordMatches = wordTagRegexFindAll(rawContent)
                val words = mutableListOf<LyricWord>()
                val sb = StringBuilder()
                for (wm in wordMatches) {
                    val startVal = wm.groupValues[1].toLong()
                    val durVal = wm.groupValues[2].toLong()
                    val wText = wm.groupValues[3]
                    val wordStart = (startVal + globalOffset).coerceAtLeast(0L)
                    words.add(LyricWord(text = wText, startTime = wordStart, duration = durVal))
                    sb.append(wText)
                }
                val cleanText = sb.toString().trim()
                if (cleanText.isNotBlank()) {
                    result.add(LyricLine(timestamp = lineTs, text = cleanText, words = words))
                    isSingleTagOrder.add(true)
                }
            }
        }

        return TrackParseResult(
            entries = result,
            hasExplicitOffset = hasExplicitOffset,
            explicitOffsetMs = explicitOffsetMs,
            isSingleTagOrder = isSingleTagOrder
        )
    }

    private fun wordTagRegexFindAll(rawContent: String): List<MatchResult> {
        return WORD_TAG_REGEX.findAll(rawContent).toList()
    }

    private fun cleanTranslationTrack(lines: List<LyricLine>): List<LyricLine> {
        return lines.filter { line ->
            val t = line.text.trim()
            t.isNotEmpty() && t !in EMPTY_TRANS_PLACEHOLDERS
        }
    }

    private fun countAlignedMatches(originals: List<LyricLine>, translations: List<LyricLine>): Int {
        if (originals.isEmpty() || translations.isEmpty()) return 0
        var matches = 0
        var j = 0
        for (i in originals.indices) {
            val o = originals[i]
            while (j < translations.size && translations[j].timestamp < o.timestamp - TRACK_ALIGN_WINDOW_MS) {
                j++
            }
            if (j >= translations.size) break
            val t = translations[j]
            val diff = abs(t.timestamp - o.timestamp)
            if (diff <= TRACK_ALIGN_WINDOW_MS) {
                val nextCloser = i + 1 < originals.size && abs(t.timestamp - originals[i + 1].timestamp) < diff
                if (!nextCloser) {
                    matches++
                    j++
                }
            }
        }
        return matches
    }

    private fun attachTranslationTrack(
        originals: List<LyricLine>,
        translations: List<LyricLine>
    ): List<LyricLine> {
        if (originals.isEmpty() || translations.isEmpty()) return originals
        val resolved = ArrayList<LyricLine>(originals.size)
        var j = 0
        for (i in originals.indices) {
            val o = originals[i]
            while (j < translations.size && translations[j].timestamp < o.timestamp - TRACK_ALIGN_WINDOW_MS) {
                j++
            }
            var attached: String? = null
            if (j < translations.size) {
                val t = translations[j]
                val diff = abs(t.timestamp - o.timestamp)
                if (diff <= TRACK_ALIGN_WINDOW_MS) {
                    val nextCloser = i + 1 < originals.size && abs(t.timestamp - originals[i + 1].timestamp) < diff
                    if (!nextCloser) {
                        val cleaned = t.text.trim()
                        if (cleaned.isNotEmpty() && cleaned !in EMPTY_TRANS_PLACEHOLDERS) {
                            attached = cleaned
                        }
                        j++
                    }
                }
            }
            resolved.add(if (attached != null) o.copy(translation = attached) else o)
        }
        return resolved
    }

    /**
     * 尝试识别旧版“原文段 + \n + 翻译段”整段拼接的 LRC：
     * 要求断点前后均为单时间戳顺序段，且后半段起始时间戳显著回跳并有足够多行能对齐前半段。
     */
    private fun trySplitConcatenatedTracks(
        entries: List<LyricLine>,
        isSingleTagOrder: List<Boolean>
    ): Pair<List<LyricLine>, List<LyricLine>>? {
        if (entries.size < 4) return null

        var splitIdx = -1
        for (i in 2 until entries.size - 1) {
            if (!isSingleTagOrder[i - 1] || !isSingleTagOrder[i]) continue
            val prevTs = entries[i - 1].timestamp
            val curTs = entries[i].timestamp
            if (prevTs - curTs >= CONCAT_DROP_THRESHOLD_MS) {
                splitIdx = i
                break
            }
        }
        if (splitIdx == -1) return null

        val prefix = entries.subList(0, splitIdx)
        val suffix = entries.subList(splitIdx, entries.size)
        if (!isMostlyChronological(prefix) || !isMostlyChronological(suffix)) return null

        val cleanedSuffix = cleanTranslationTrack(suffix)
        val matched = countAlignedMatches(prefix, cleanedSuffix)
        val minRequiredMatches = (cleanedSuffix.size * 0.4).toInt().coerceAtLeast(2)
        if (matched < minRequiredMatches) return null

        return prefix to suffix
    }

    private fun isMostlyChronological(lines: List<LyricLine>): Boolean {
        if (lines.size < 2) return true
        var backwardsCount = 0
        for (i in 1 until lines.size) {
            if (lines[i].timestamp + 1000L < lines[i - 1].timestamp) {
                backwardsCount++
            }
        }
        return backwardsCount <= (lines.size * 0.15).toInt()
    }

    /**
     * 合并同一时间戳（或 <=250ms 误差内）的交替双语行：
     * 仅在能明确分辨翻译行（如含汉字而原文为非汉外语/假名/谚文，或原文含卡拉OK字级时间轴）时配对，
     * 避免将纯拉丁罗马音或快节奏双句误合并为翻译。
     */
    private fun mergeInterleavedBilingualLines(sorted: List<LyricLine>): List<LyricLine> {
        if (sorted.size < 2) return sorted
        val merged = ArrayList<LyricLine>(sorted.size)
        var i = 0
        while (i < sorted.size) {
            val cur = sorted[i]
            if (i + 1 < sorted.size) {
                val next = sorted[i + 1]
                val diff = abs(next.timestamp - cur.timestamp)
                if (diff <= SAME_LINE_TIE_WINDOW_MS && isBilingualPair(cur, next)) {
                    val cleanTrans = next.text.trim()
                    val resolvedLine = if (cleanTrans.isNotEmpty() && cleanTrans !in EMPTY_TRANS_PLACEHOLDERS) {
                        cur.copy(translation = cleanTrans)
                    } else {
                        cur
                    }
                    merged.add(resolvedLine)
                    i += 2
                    continue
                }
            }
            merged.add(cur)
            i++
        }
        return merged
    }

    private fun isBilingualPair(original: LyricLine, candidateTrans: LyricLine): Boolean {
        val oText = original.text.trim()
        val tText = candidateTrans.text.trim()
        if (oText.isEmpty() || tText.isEmpty()) return false
        if (oText == tText) return false
        if (candidateTrans.words.isNotEmpty()) return false

        // 翻译行占位符（如 "//"）直接视为对应上一行原文的空翻译占位
        if (tText in EMPTY_TRANS_PLACEHOLDERS && abs(candidateTrans.timestamp - original.timestamp) <= 50L) {
            return true
        }

        val tHasHan = containsHan(tText)
        if (!tHasHan || containsJapaneseKana(tText) || containsKoreanHangul(tText)) {
            return false
        }

        // 原文明显为外语或自带逐字卡拉OK时，后随纯汉字行（无日文假名/韩文谚文）即为中文翻译
        val oIsForeign = !containsHan(oText) || containsJapaneseKana(oText) || containsKoreanHangul(oText)
        return oIsForeign || original.words.isNotEmpty()
    }

    private fun containsHan(text: String): Boolean {
        for (ch in text) {
            val block = Character.UnicodeBlock.of(ch)
            if (block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS ||
                block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A ||
                block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_B
            ) {
                return true
            }
        }
        return false
    }

    private fun containsJapaneseKana(text: String): Boolean {
        for (ch in text) {
            val block = Character.UnicodeBlock.of(ch)
            if (block == Character.UnicodeBlock.HIRAGANA || block == Character.UnicodeBlock.KATAKANA) {
                return true
            }
        }
        return false
    }

    private fun containsKoreanHangul(text: String): Boolean {
        for (ch in text) {
            val block = Character.UnicodeBlock.of(ch)
            if (block == Character.UnicodeBlock.HANGUL_SYLLABLES ||
                block == Character.UnicodeBlock.HANGUL_JAMO ||
                block == Character.UnicodeBlock.HANGUL_COMPATIBILITY_JAMO
            ) {
                return true
            }
        }
        return false
    }
}
