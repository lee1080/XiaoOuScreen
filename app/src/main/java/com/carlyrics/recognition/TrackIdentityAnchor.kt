package com.carlyrics.recognition

import com.carlyrics.model.MusicSource
import java.util.Locale
import kotlin.math.abs

/**
 * 曲目身份解析结果：
 * - [title] / [artist]：稳定去噪后的真实曲名与歌手
 * - [isLiveLyricTitle]：本次收到的原始标题是否被判定为“蓝牙/实时单句歌词”
 * - [liveLyricText]：若判定为实时单句歌词，提取出的单句文本（供无词/弱网兜底渲染）
 * - [isTrackIdentitySwitch]：底层曲目身份是否真正发生变化（含复合歌手栏延迟反解纠偏）
 */
data class TrackIdentityResolution(
    val title: String,
    val artist: String,
    val rawTitle: String,
    val rawArtist: String,
    val isLiveLyricTitle: Boolean,
    val liveLyricText: String?,
    val isTrackIdentitySwitch: Boolean
)

/**
 * 蓝牙歌词占坑标题防护与真实曲目身份锚定器（默认无感生效，无需用户手动开关）
 *
 * 解决痛点：
 * 部分手机播放器开启“蓝牙歌词 / 车载歌词”后，会通过 AVRCP / MediaMetadata 的 TITLE 字段
 * 每隔几秒推送当前句歌词，导致车机误判为不断切歌并高频重搜每句歌词。
 *
 * 三重识别防线：
 * 1. 前缀/片段锚定：若新 artist 包含上一帧真实歌名 + 分隔符（如 "晴天 - 周杰伦" 或 "周杰伦 - 晴天"），
 *    立即锁定真实歌名并剥离纯歌手名，将变化后的 rawTitle 分流为实时单句歌词。
 * 2. 同曲身份锁定 + 进度连续性校验：同音源下若 artist 一致（或 mediaId 一致）且 duration 误差 <= 2s，
 *    同时未发生“从歌曲中后段归零到片头”的切歌跳变，则锁定原曲身份不重搜歌词。
 * 3. 复合歌手栏延迟反解：若连接蓝牙时正处于歌曲中途（首帧就已经是歌词且 artist 为 "歌名 - 歌手"），
 *    在观测到同歌手同时长下第 2 次标题跳变时，安全反解出真歌名与真歌手并纠偏，避免误伤正常双语/合唱歌手名。
 */
class TrackIdentityAnchor {

    companion object {
        private const val DURATION_TOLERANCE_MS = 2000L
        private const val POSITION_HIGH_WATERMARK_MS = 5000L
        private const val POSITION_RESET_WINDOW_MS = 2500L
        private const val POSITION_DROP_MIN_MS = 1500L
        private const val MAX_RECENT_BT_RAW_TITLES = 6

        private val IDENTITY_STRIP_REGEX = Regex("""[\p{P}\s]+""")
        private val TIME_PROGRESS_REGEX = Regex("""^\s*\d{1,3}:\d{2}(?::\d{2})?(?:\s*[-/]\s*\d{1,3}:\d{2}(?::\d{2})?)?\s*$""")
        private val AUDIO_EXT_REGEX = Regex("""(?i)\.(?:mp3|flac|wav|aac|m4a|ogg|opus|wma|ape|alac|dsf|dff)$""")
        private val LEADING_TRACK_NUM_REGEX = Regex("""^\s*(?:(?:cd|disc)\s*\d+\s*[-_. ]+\d{1,3}\s*[-_.、．\s]+|track\s*\d{1,3}\s*[-_.、．\s]+|\d{1,2}\s*[-_.、．]+\s*)""", RegexOption.IGNORE_CASE)
        private val QUALITY_TAG_REGEX = Regex("""(?i)\s*[\[\(（【][^\]\)）】]*(?:\b(?:hi[ -]?res|lossless|sq|hq|flac|mp3|wav|\d{2,3}\s*k(?:bps)?|\d{2}\s*bit|remaster(?:ed)?|live)\b|无损|伴奏|纯音乐|dj版)[^\]\)）】]*[\]\)）】]\s*""")
        private val RADIO_FREQ_REGEX = Regex("""(^|\s)(fm|am)\s*\d+""", RegexOption.IGNORE_CASE)
        private val CREDIT_TITLE_PREFIX_REGEX = Regex(
            """^\s*(?:作词|作曲|编曲|制作人|原唱|监制|混音|母带|录音|策划|出品|发行|吉他|贝斯|鼓|键盘|钢琴|和声|弦乐|词|曲|词\s*/\s*曲|written\s+by|composed\s+by|produced\s+by|arranged\s+by)\s*[:：]""",
            RegexOption.IGNORE_CASE
        )
        private val PLACEHOLDER_EXACT_TITLES = setOf(
            "null", "unknown", "none", "loading", "正在加载", "缓冲中"
        )
        private val INVALID_TRACK_KEYWORDS = listOf(
            "正在运行", "点击进入", "点按即可", "点按了解", "了解详情",
            "已打开", "后台运行", "运行中", "service 正在运行", "服务正在运行",
            "mobilelog", "mtklogger", "手势识别", "未在播放", "暂无播放",
            "无播放内容", "未知歌曲", "喜马拉雅", "收音机", "网络电台", "车机电台",
            "fm电台", "am电台", "fm广播", "am广播"
        )

        /**
         * 判断文本是否属于演职员/制作信息行（如 "作曲: 林子祥"、"制作人: 队长/..."）
         */
        fun isCreditLikeTitle(title: String?): Boolean {
            val t = title?.trim() ?: return false
            return t.isNotEmpty() && CREDIT_TITLE_PREFIX_REGEX.containsMatchIn(t)
        }

        /**
         * 校验曲名/歌手是否属于前台保活、系统通知等无效占位符
         * 注意：保留纯数字歌名（如《11》《2002》《520》），仅拦截空标题、无歌手的 "0"/进度时间、系统常驻文案及电台频率。
         */
        fun isInvalidPlaceholderTrack(title: String?, artist: String?): Boolean {
            val t = title?.trim() ?: ""
            val a = artist?.trim() ?: ""
            if (t.isEmpty()) return true

            val tLower = t.lowercase(Locale.ROOT)
            val aLower = a.lowercase(Locale.ROOT)
            if (TIME_PROGRESS_REGEX.matches(t)) return true
            if (a.isEmpty() && (t == "0" || tLower in PLACEHOLDER_EXACT_TITLES)) return true

            for (kw in INVALID_TRACK_KEYWORDS) {
                if (tLower.contains(kw) || aLower.contains(kw)) {
                    return true
                }
            }

            return RADIO_FREQ_REGEX.containsMatchIn(t) || RADIO_FREQ_REGEX.containsMatchIn(a)
        }

        /**
         * 高置信度复合歌手栏分隔符（刻意排除 /、&、,、· 等常见多歌手合唱连接符，防止误拆正常合唱歌曲）
         */
        private val SAFE_COMPOSITE_SEPARATORS = listOf(
            " — ", " – ", " - ", " | ", "｜"
        )

        /**
         * 前缀剥离时支持的分隔符（因为已知前缀就是已锚定歌名，允许更宽泛的标点连接）
         */
        private val PREFIX_SEPARATORS = listOf(
            "—", "–", "-", "·", "•", "|", "｜", "/", ":", "：", ",", "，"
        )

        fun normalizeIdentity(text: String?): String {
            if (text.isNullOrBlank()) return ""
            return text.trim()
                .lowercase(Locale.ROOT)
                .replace(IDENTITY_STRIP_REGEX, "")
        }

        fun sameIdentity(a: String?, b: String?): Boolean {
            val na = normalizeIdentity(a)
            val nb = normalizeIdentity(b)
            return na.isNotEmpty() && na == nb
        }

        internal fun looksLikeStructuredTrackTitle(title: String?): Boolean {
            val t = title?.trim() ?: return false
            if (t.isEmpty()) return false
            return AUDIO_EXT_REGEX.containsMatchIn(t) ||
                LEADING_TRACK_NUM_REGEX.containsMatchIn(t) ||
                QUALITY_TAG_REGEX.containsMatchIn(t)
        }

        /**
         * 从复合歌手栏（如 "晴天 - 周杰伦"）安全拆出 (歌名, 歌手)；不符合高置信度特征时返回 null
         */
        internal fun splitSafeCompositeArtist(rawArtist: String): Pair<String, String>? {
            val trimmed = rawArtist.trim()
            if (trimmed.isEmpty()) return null
            for (sep in SAFE_COMPOSITE_SEPARATORS) {
                val idx = trimmed.lastIndexOf(sep)
                if (idx <= 0) continue
                val left = trimmed.substring(0, idx).trim()
                val right = trimmed.substring(idx + sep.length).trim()
                if (left.isNotEmpty() && right.isNotEmpty() && !sameIdentity(left, right)) {
                    return Pair(left, right)
                }
            }
            return null
        }

        /**
         * 当新 artist 包含已锚定的真歌名时（如 "晴天 - 周杰伦" 或 "周杰伦 - 晴天"），剥离歌名还原纯歌手名
         */
        internal fun extractArtistAroundTitle(
            anchoredTitle: String,
            anchoredArtist: String,
            rawArtist: String
        ): String? {
            val title = anchoredTitle.trim()
            val artistRaw = rawArtist.trim()
            if (title.isEmpty() || artistRaw.length <= title.length) return null

            // 1. 前缀形式："<歌名><分隔符><歌手>"
            if (artistRaw.regionMatches(0, title, 0, title.length, ignoreCase = true)) {
                val remainder = artistRaw.substring(title.length).trim()
                val stripped = stripLeadingSeparator(remainder)
                if (stripped != null) {
                    return stripped.ifEmpty { anchoredArtist }
                }
            }

            // 2. 后缀形式："<歌手><分隔符><歌名>"（仅当后段精确匹配真歌名且前段匹配或锚定歌手存在时生效）
            if (artistRaw.regionMatches(artistRaw.length - title.length, title, 0, title.length, ignoreCase = true)) {
                val prefixPart = artistRaw.substring(0, artistRaw.length - title.length).trim()
                val strippedPrefix = stripTrailingSeparator(prefixPart)
                if (!strippedPrefix.isNullOrEmpty() &&
                    (anchoredArtist.isBlank() || sameIdentity(strippedPrefix, anchoredArtist))
                ) {
                    return strippedPrefix
                }
            }

            return null
        }

        private fun stripLeadingSeparator(text: String): String? {
            val trimmed = text.trim()
            for (sep in PREFIX_SEPARATORS) {
                if (trimmed.startsWith(sep)) {
                    return trimmed.substring(sep.length).trim()
                }
            }
            return null
        }

        private fun stripTrailingSeparator(text: String): String? {
            val trimmed = text.trim()
            for (sep in PREFIX_SEPARATORS) {
                if (trimmed.endsWith(sep)) {
                    return trimmed.substring(0, trimmed.length - sep.length).trim()
                }
            }
            return null
        }
    }

    private var activeChannelKey: String = ""
    private var anchoredTitle: String = ""
    private var anchoredArtist: String = ""
    private var anchoredDurationMs: Long = 0L
    private var anchoredMediaId: String = ""
    private var compositeArtistRaw: String = ""
    private var maxPositionMs: Long = 0L
    private var lastRawTitle: String = ""
    private var liveLyricConfirmed: Boolean = false
    private val recentBtRawTitles = ArrayDeque<String>()

    @Synchronized
    fun reset() {
        activeChannelKey = ""
        anchoredTitle = ""
        anchoredArtist = ""
        anchoredDurationMs = 0L
        anchoredMediaId = ""
        compositeArtistRaw = ""
        maxPositionMs = 0L
        lastRawTitle = ""
        liveLyricConfirmed = false
        recentBtRawTitles.clear()
    }

    /**
     * 判断原车酷狗通道发来的无词无封面标题，是否属于当前蓝牙曲目的镜像（含已被识别为蓝牙歌词的原始标题）
     */
    @Synchronized
    fun matchesBluetoothMirror(btCurrentTitle: String?, mirrorCandidateTitle: String?): Boolean {
        val candidate = mirrorCandidateTitle?.trim().orEmpty()
        if (candidate.isEmpty()) return false
        if (!btCurrentTitle.isNullOrBlank() &&
            (btCurrentTitle == candidate || sameIdentity(btCurrentTitle, candidate))
        ) {
            return true
        }
        if (activeChannelKey == "BLUETOOTH") {
            if (anchoredTitle.isNotEmpty() && sameIdentity(anchoredTitle, candidate)) {
                return true
            }
            if (recentBtRawTitles.any { it == candidate || sameIdentity(it, candidate) }) {
                return true
            }
        }
        return false
    }

    @Synchronized
    fun resolve(
        rawTitle: String,
        rawArtist: String,
        durationMs: Long,
        positionMs: Long,
        mediaId: String,
        source: MusicSource,
        packageName: String,
        hasNativeLyrics: Boolean = false
    ): TrackIdentityResolution {
        val cleanTitle = rawTitle.trim()
        val cleanArtist = rawArtist.trim()
        val cleanMediaId = mediaId.trim()

        if (cleanTitle.isEmpty()) {
            return TrackIdentityResolution(
                title = "",
                artist = cleanArtist,
                rawTitle = rawTitle,
                rawArtist = rawArtist,
                isLiveLyricTitle = false,
                liveLyricText = null,
                isTrackIdentitySwitch = false
            )
        }

        if (source == MusicSource.BLUETOOTH) {
            recordRecentBtRawTitle(cleanTitle)
        }

        val channelKey = channelKeyFor(source, packageName)

        // 仅对可能出现蓝牙歌词/实时标题占坑的通道启用锚定；本地酷狗专线等带原生词通道直接重置为直通
        if (!shouldGuardSource(source) || hasNativeLyrics) {
            setNewAnchor(channelKey, cleanTitle, cleanArtist, durationMs, cleanMediaId, positionMs)
            return directResult(cleanTitle, cleanArtist, rawTitle, rawArtist, isSwitch = true)
        }

        val isSameChannel = (channelKey == activeChannelKey && anchoredTitle.isNotEmpty())
        if (!isSameChannel) {
            setNewAnchor(channelKey, cleanTitle, cleanArtist, durationMs, cleanMediaId, positionMs)
            return directResult(cleanTitle, cleanArtist, rawTitle, rawArtist, isSwitch = true)
        }

        // 1. 收到与已锚定歌名一致的元数据帧（包含正常同曲刷新，或蓝牙歌词切回真歌名）
        if (sameIdentity(cleanTitle, anchoredTitle)) {
            val isArtistCompatible = cleanArtist.isEmpty() ||
                anchoredArtist.isEmpty() ||
                sameIdentity(cleanArtist, anchoredArtist) ||
                (compositeArtistRaw.isNotEmpty() && sameIdentity(cleanArtist, compositeArtistRaw))
            val isMediaIdCompatible = cleanMediaId.isEmpty() ||
                anchoredMediaId.isEmpty() ||
                cleanMediaId == anchoredMediaId
            val isDurationCompatible = anchoredDurationMs <= 0L ||
                durationMs <= 0L ||
                abs(anchoredDurationMs - durationMs) <= DURATION_TOLERANCE_MS

            if (isArtistCompatible && isMediaIdCompatible && isDurationCompatible) {
                fillMissingMetadata(cleanArtist, durationMs, cleanMediaId)
                if (maxPositionMs > POSITION_HIGH_WATERMARK_MS && positionMs in 0L..POSITION_RESET_WINDOW_MS) {
                    maxPositionMs = positionMs
                    liveLyricConfirmed = false
                } else {
                    updatePositionProgress(positionMs)
                }
                lastRawTitle = cleanTitle
                val effectiveArtist = anchoredArtist.ifEmpty { cleanArtist }
                return TrackIdentityResolution(
                    title = anchoredTitle,
                    artist = effectiveArtist,
                    rawTitle = rawTitle,
                    rawArtist = rawArtist,
                    isLiveLyricTitle = false,
                    liveLyricText = null,
                    isTrackIdentitySwitch = false
                )
            }
            // 同名但歌手/ID/时长明确冲突（如翻唱版本切换），视为新曲目
            setNewAnchor(channelKey, cleanTitle, cleanArtist, durationMs, cleanMediaId, positionMs)
            return directResult(cleanTitle, cleanArtist, rawTitle, rawArtist, isSwitch = true)
        }

        // 2. 若当前锚点意外落在了演职员行（如 "作曲: 林子祥"、"制作人: ..."），一旦收到非演职员的真实曲目帧立即纠偏升级
        if (isCreditLikeTitle(anchoredTitle) && !isCreditLikeTitle(cleanTitle) && !looksLikeStructuredTrackTitle(anchoredTitle)) {
            val isRealTitleFromComposite = extractArtistAroundTitle(cleanTitle, cleanArtist, anchoredArtist) != null ||
                anchoredArtist.endsWith("/$cleanTitle", ignoreCase = true) ||
                anchoredArtist.endsWith("-$cleanTitle", ignoreCase = true)
            if (isRealTitleFromComposite || !sameIdentity(cleanArtist, anchoredArtist)) {
                setNewAnchor(channelKey, cleanTitle, cleanArtist, durationMs, cleanMediaId, positionMs)
                return directResult(cleanTitle, cleanArtist, rawTitle, rawArtist, isSwitch = true)
            }
        }

        // 3. 规则 A 优先拦截：复合歌手栏前缀/后缀锚定（例如上一帧是 "Starboy 🅴 / The Weeknd/Daft Punk"，本帧 artist 变成 "The Weeknd/Daft Punk/Starboy 🅴"）
        // 实车日志证实：切歌瞬间手机蓝牙常会先把 duration/pos 更新为下一首，但滞后发送一帧旧歌尾句歌词（其 artist 仍明确拼接旧歌名）。
        // 只要 artist 明确嵌入当前已锚定歌名（且非结构化音轨文件名），即确认为当前曲目的实时歌词尾帧，绝不能因新歌时长到达而误切歌。
        val extractedFromAnchor = extractArtistAroundTitle(anchoredTitle, anchoredArtist, cleanArtist)
        if (extractedFromAnchor != null && !looksLikeStructuredTrackTitle(cleanTitle)) {
            compositeArtistRaw = cleanArtist
            if (extractedFromAnchor.isNotEmpty()) {
                anchoredArtist = extractedFromAnchor
            }
            if (anchoredDurationMs <= 0L) {
                fillMissingMetadata("", durationMs, cleanMediaId)
            }
            liveLyricConfirmed = true
            lastRawTitle = cleanTitle
            return TrackIdentityResolution(
                title = anchoredTitle,
                artist = anchoredArtist,
                rawTitle = rawTitle,
                rawArtist = rawArtist,
                isLiveLyricTitle = true,
                liveLyricText = filterUsableLiveLyric(cleanTitle),
                isTrackIdentitySwitch = false
            )
        }

        // 4. 标题与已锚定歌名不同：检查硬性切歌否决条件
        if (hasHardTrackChangeEvidence(
                cleanTitle = cleanTitle,
                durationMs = durationMs,
                positionMs = positionMs,
                cleanMediaId = cleanMediaId,
                ignorePositionReset = (extractedFromAnchor != null)
            )
        ) {
            setNewAnchor(channelKey, cleanTitle, cleanArtist, durationMs, cleanMediaId, positionMs)
            return directResult(cleanTitle, cleanArtist, rawTitle, rawArtist, isSwitch = true)
        }

        // 4. 规则 B：同曲同歌手（或同 mediaId）锁定 + 复合歌手栏延迟反解
        val isArtistUnchanged = (anchoredArtist.isNotEmpty() && sameIdentity(cleanArtist, anchoredArtist)) ||
            (compositeArtistRaw.isNotEmpty() && sameIdentity(cleanArtist, compositeArtistRaw)) ||
            ((cleanArtist.isEmpty() || anchoredArtist.isEmpty()) &&
                cleanMediaId.isNotEmpty() && cleanMediaId == anchoredMediaId)

        if (isArtistUnchanged) {
            // 4.1 若尚未进入歌词模式，且先前/当前的 artist 本身就是 "真歌名 - 真歌手"（首帧连接蓝牙时已在播歌词），
            // 在确认发生标题跳变后安全反解出真歌名与真歌手，避免首帧错把歌词当歌名且永不误拆正常合唱曲！
            if (!liveLyricConfirmed && compositeArtistRaw.isEmpty() && source == MusicSource.BLUETOOTH) {
                val compositeSource = cleanArtist.ifEmpty { anchoredArtist }
                val split = splitSafeCompositeArtist(compositeSource)
                if (split != null &&
                    !sameIdentity(split.first, cleanTitle) &&
                    !sameIdentity(split.first, anchoredTitle)
                ) {
                    compositeArtistRaw = compositeSource
                    anchoredTitle = split.first
                    anchoredArtist = split.second
                    fillMissingMetadata("", durationMs, cleanMediaId)
                    updatePositionProgress(positionMs)
                    liveLyricConfirmed = true
                    lastRawTitle = cleanTitle
                    return TrackIdentityResolution(
                        title = anchoredTitle,
                        artist = anchoredArtist,
                        rawTitle = rawTitle,
                        rawArtist = rawArtist,
                        isLiveLyricTitle = true,
                        liveLyricText = filterUsableLiveLyric(cleanTitle),
                        isTrackIdentitySwitch = true
                    )
                }
            }

            // 4.2 常规锁定：保持原曲名与歌手，将跳变的 rawTitle 分流为单句实时歌词
            fillMissingMetadata(cleanArtist, durationMs, cleanMediaId)
            updatePositionProgress(positionMs)
            liveLyricConfirmed = true
            lastRawTitle = cleanTitle
            return TrackIdentityResolution(
                title = anchoredTitle,
                artist = anchoredArtist.ifEmpty { cleanArtist },
                rawTitle = rawTitle,
                rawArtist = rawArtist,
                isLiveLyricTitle = true,
                liveLyricText = filterUsableLiveLyric(cleanTitle),
                isTrackIdentitySwitch = false
            )
        }

        // 5. 不满足锁定条件，确认为真实切歌
        setNewAnchor(channelKey, cleanTitle, cleanArtist, durationMs, cleanMediaId, positionMs)
        return directResult(cleanTitle, cleanArtist, rawTitle, rawArtist, isSwitch = true)
    }

    private fun hasHardTrackChangeEvidence(
        cleanTitle: String,
        durationMs: Long,
        positionMs: Long,
        cleanMediaId: String,
        ignorePositionReset: Boolean = false
    ): Boolean {
        // 1. mediaId 明确发生变化
        if (anchoredMediaId.isNotEmpty() && cleanMediaId.isNotEmpty() && anchoredMediaId != cleanMediaId) {
            return true
        }
        // 2. 歌曲总时长发生明显变化 (> 2s)
        if (anchoredDurationMs > 0L && durationMs > 0L && abs(anchoredDurationMs - durationMs) > DURATION_TOLERANCE_MS) {
            return true
        }
        // 3. 播放进度明确从歌曲中后段 (> 5s) 跳回片头 (0..2500ms)，说明同一歌手切到了另一首时长相近的歌
        // 注：positionMs < 0L (PLAYBACK_POSITION_UNKNOWN) 表示本次广播未携带进度；
        // 若 artist 已明确包含当前锚定歌名 (ignorePositionReset=true)，则属于歌词帧附带的占位 pos=0，不可误判切歌。
        if (!ignorePositionReset &&
            maxPositionMs > POSITION_HIGH_WATERMARK_MS &&
            positionMs in 0L..POSITION_RESET_WINDOW_MS &&
            positionMs + POSITION_DROP_MIN_MS < maxPositionMs
        ) {
            return true
        }
        // 4. 标题带有典型音频文件名/曲目序号/音质标签特征
        if (looksLikeStructuredTrackTitle(cleanTitle)) {
            return true
        }
        return false
    }

    private fun setNewAnchor(
        channelKey: String,
        title: String,
        artist: String,
        durationMs: Long,
        mediaId: String,
        positionMs: Long
    ) {
        activeChannelKey = channelKey
        anchoredTitle = title
        anchoredArtist = artist
        anchoredDurationMs = if (durationMs > 0L) durationMs else 0L
        anchoredMediaId = mediaId
        compositeArtistRaw = ""
        maxPositionMs = if (positionMs > 0L) positionMs else 0L
        lastRawTitle = title
        liveLyricConfirmed = false
    }

    private fun fillMissingMetadata(artist: String, durationMs: Long, mediaId: String) {
        if (anchoredArtist.isEmpty() && artist.isNotEmpty() && compositeArtistRaw.isEmpty()) {
            anchoredArtist = artist
        }
        if (anchoredDurationMs <= 0L && durationMs > 0L) {
            anchoredDurationMs = durationMs
        }
        if (anchoredMediaId.isEmpty() && mediaId.isNotEmpty()) {
            anchoredMediaId = mediaId
        }
    }

    private fun updatePositionProgress(positionMs: Long) {
        if (positionMs > maxPositionMs) {
            maxPositionMs = positionMs
        }
    }

    private fun filterUsableLiveLyric(text: String): String? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        if (sameIdentity(trimmed, anchoredTitle) || sameIdentity(trimmed, anchoredArtist)) return null
        if (TIME_PROGRESS_REGEX.matches(trimmed)) return null
        if (isInvalidPlaceholderTrack(trimmed, null)) return null
        return trimmed
    }

    private fun directResult(
        title: String,
        artist: String,
        rawTitle: String,
        rawArtist: String,
        isSwitch: Boolean
    ): TrackIdentityResolution {
        return TrackIdentityResolution(
            title = title,
            artist = artist,
            rawTitle = rawTitle,
            rawArtist = rawArtist,
            isLiveLyricTitle = false,
            liveLyricText = null,
            isTrackIdentitySwitch = isSwitch
        )
    }

    private fun recordRecentBtRawTitle(rawTitle: String) {
        if (recentBtRawTitles.lastOrNull() == rawTitle) return
        recentBtRawTitles.addLast(rawTitle)
        while (recentBtRawTitles.size > MAX_RECENT_BT_RAW_TITLES) {
            recentBtRawTitles.removeFirst()
        }
    }

    private fun shouldGuardSource(source: MusicSource): Boolean {
        return source == MusicSource.BLUETOOTH ||
            source == MusicSource.MEDIA_SESSION ||
            source == MusicSource.BROADCAST
    }

    private fun channelKeyFor(source: MusicSource, packageName: String): String {
        return when (source) {
            MusicSource.BLUETOOTH -> "BLUETOOTH"
            MusicSource.KUGOU_NATIVE -> "KUGOU_NATIVE"
            else -> "${source.name}:$packageName"
        }
    }
}
