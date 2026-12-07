package com.carlyrics.lyrics

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.carlyrics.model.LyricData
import com.carlyrics.model.LyricLine
import com.carlyrics.util.AppLogger
import com.carlyrics.util.LyricsCacheManager
import com.carlyrics.util.T2SUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.text.Normalizer
import kotlin.math.abs

/**
 * 歌词获取调度管理器 (纯净空壳调度核心)
 * 不内置任何版权音乐平台私有接口，全权委托外部安装的 JavaScript 歌词源插件执行
 */
class LyricsApiManager {

    companion object {
        private const val TAG = "LyricsApiManager"

        var LYRICS_API_URL = ""
        var COVER_API_URL = ""
        var API_KEY = ""

        private val preloadCache = object : LinkedHashMap<String, LyricData>(3, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, LyricData>?): Boolean {
                return size > 3
            }
        }
        private val cacheLock = Any()

        private val PAREN_EN_REGEX = Regex("""\([^()]*\)""")
        private val BRACKET_EN_REGEX = Regex("""\[[^\[\]]*\]""")
        private val PAREN_CN_REGEX = Regex("""（[^（）]*）""")
        private val BRACKET_CN_REGEX = Regex("""【[^【】]*】""")
        private val NON_ALNUM_REGEX = Regex("""[^\p{L}\p{N}]""")
        private val COMBINING_MARKS_REGEX = Regex("""\p{M}+""")
        private val EN_STOPWORD_REGEX = Regex("""(?i)\b(?:the|a|an|and|your|our|my)\b""")
        private val REMASTER_YEAR_REGEX = Regex("""(?:19|20)\d{2}""")
        private val AUDIO_EXT_REGEX = Regex("""(?i)\.(?:mp3|flac|wav|aac|m4a|ogg|opus|wma|ape|alac|dsf|dff)$""")
        private val LEADING_TRACK_NUM_REGEX = Regex("""^\s*(?:(?:cd|disc)\s*\d+\s*[-_. ]+\d{1,3}\s*[-_.、．\s]+|track\s*\d{1,3}\s*[-_.、．\s]+|\d{1,2}\s*[-_.、．]+\s*)""", RegexOption.IGNORE_CASE)
        private val TITLE_FEAT_REGEX = Regex("""(?i)\s+(?:feat\.?|ft\.?|featuring)\s+.*$""")
        private val EXPLICIT_BADGE_REGEX = Regex("""[\uD83C\uDD74🅴]|\bexplicit\b""", RegexOption.IGNORE_CASE)
        private val TITLE_SUFFIX_SPLIT_REGEX = Regex("""(?:\s+[-_—|｜]|[-—|｜]\s+|—|\||｜).*$""")
        private val TITLE_VERSION_REGEX = Regex("""(?i)\s*(?:[0-9.]+[xX])?\s*(?:降调|升调|变调|加速|减速|慢速|DJ|dj|微醺|热播|完整|女声|男声|烟嗓|弹唱|经典|现场|翻唱|伴奏|重置|试听|官方|演唱会|纯享|加长|电台|影视|国语|粤语|日语|英文|中文|原声|高清|MV|mv)*(?:版|片段)""")
        private val ARTIST_DELIMITER_REGEX = Regex("""(?i)\s*(?:[&、/,\+，;；×]|\b(?:feat\.?|ft\.?|featuring|with|vs\.?)\b)\s*|\s+(?:and|[xX])\s+""")
        private val LEADING_ARTIST_DASH_REGEX = Regex("""^\s*(.+?)\s*[-—–|｜]\s*(.+?)\s*$""")
        private val DERIVATIVE_VARIANT_REGEX = Regex(
            """(?i)(?:网红版|网红翻唱|网红|抖音版|快手版|热播片段|片段|翻唱|\bcover\b|伴奏|消音|纯音乐|\binstrumental\b|\bkaraoke\b|卡拉ok|\bdj\b|dj版|\bremix\b|电音版|电音|女声版|女生版|男声版|男生版|烟嗓版|弹唱版|弹唱|微醺版|微醺|清唱|\bacapella\b|钢琴版|吉他版|古筝版|二胡版|唢呐版|萨克斯版|八音盒|降调|升调|变调|加速|减速|慢速|\bsped\s*up\b|\bslowed\b|\bnightcore\b|(?:0\.[5-9]|1\.[1-9])\d*\s*[xX])"""
        )
        private val PERFORMANCE_VARIANT_REGEX = Regex("""(?i)(?:\blive\b|\bacoustic\b|\bunplugged\b|现场版|现场|演唱会版|纯享版)""")

        fun clearPreloadCache() {
            synchronized(cacheLock) {
                preloadCache.clear()
            }
        }

        /**
         * 校验封面 URL 是否为有效的歌曲/专辑封面，屏蔽歌手头像（酷狗 softhead / 酷我 artistpic）
         * 以及网易云灰碟占位图、QQ 空 albummid 等无效占位 URL。
         */
        fun isUsableAlbumCoverUrl(url: String?): Boolean {
            if (url.isNullOrBlank()) return false
            val u = url.trim()
            if (u.contains("artistpicserver.kuwo.cn", ignoreCase = true) ||
                u.contains("NO_PIC", ignoreCase = true) ||
                u.contains("singerimg.kugou.com", ignoreCase = true) ||
                u.contains("/softhead/", ignoreCase = true) ||
                u.contains("starhead", ignoreCase = true) ||
                u.contains("artistpic", ignoreCase = true) ||
                u.contains("5639395138885805.jpg") ||
                u.contains("T002R500x500M000.jpg") ||
                u.contains("T002R300x300M000.jpg") ||
                u.contains("00000000000000")
            ) {
                return false
            }
            return true
        }

        /**
         * 增强型 LRC 解析引擎 (支持毫秒级、[offset] 校准、逐字卡拉OK、YRC 与双语原文/翻译分轨对齐)
         */
        fun parseLrcText(lrc: String): List<LyricLine> = DualTrackLrcParser.parse(lrc)

        fun parseLrcText(lrc: String, tlyric: String?): List<LyricLine> =
            DualTrackLrcParser.parse(lrc, tlyric)

        /**
         * 校验歌词是否具备实质性展示内容 (彻底杜绝 "暂无歌词"、"纯音乐请欣赏"、纯演职员版权行等假歌词拦截正文搜索)
         */
        fun isSubstantiveLyrics(lines: List<LyricLine>?): Boolean {
            if (lines.isNullOrEmpty()) return false

            val placeholderKeywords = arrayOf(
                "暂无歌词", "没有歌词", "未找到歌词", "无歌词", "暂无",
                "纯音乐", "请欣赏", "没有填词", "此歌曲为没有填词的纯音乐", "此歌曲为纯音乐", "伴奏",
                "instrumental", "no lyrics", "lyrics not available"
            )

            val creditsPrefixes = arrayOf(
                "作词", "作曲", "编曲", "制作人", "监制", "混音", "母带", "录音",
                "吉他", "贝斯", "鼓", "键盘", "钢琴", "和声", "弦乐", "出品", "发行",
                "op:", "sp:", "词:", "曲:", "词/曲", "written by", "composed by", "produced by"
            )

            var substantiveCount = 0
            for (line in lines) {
                val text = line.text.trim().lowercase()
                if (text.isEmpty()) continue

                val isPlaceholder = placeholderKeywords.any { text.contains(it) }
                if (isPlaceholder) continue

                val isCredit = creditsPrefixes.any { text.startsWith(it) }
                if (isCredit) continue

                substantiveCount++
            }

            return substantiveCount >= 2
        }

        /**
         * 判定异常是否属于网络层/传输层暂时性弱网异常 (超时、DNS无法解析、连接被重置等)
         */
        fun isNetworkError(e: Throwable?): Boolean {
            var cause: Throwable? = e
            while (cause != null) {
                if (cause is java.net.SocketTimeoutException ||
                    cause is java.net.UnknownHostException ||
                    cause is java.net.ConnectException ||
                    cause is java.net.SocketException ||
                    cause is javax.net.ssl.SSLException
                ) {
                    return true
                }
                cause = cause.cause
            }
            return false
        }

        /**
         * 检查当前系统网络是否具备互联网连接能力
         */
        fun isNetworkAvailable(context: Context): Boolean {
            return try {
                val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
                val activeNetwork = cm.activeNetwork ?: return false
                val caps = cm.getNetworkCapabilities(activeNetwork) ?: return false
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            } catch (_: Exception) {
                true
            }
        }
    }

    fun cancelAllRequests() {
        LyricsSourceRunner.cancelAll()
    }

    private fun storeLyricsCache(title: String, artist: String, data: LyricData) {
        synchronized(cacheLock) {
            preloadCache["$title|$artist"] = data
        }
        LyricsCacheManager.cacheLyrics(title, artist, data)
    }

    fun getCachedLyrics(title: String, artist: String): LyricData? {
        synchronized(cacheLock) {
            preloadCache["$title|$artist"]?.let { return it }
        }
        return LyricsCacheManager.getCachedLyrics(title, artist)?.also { diskData ->
            synchronized(cacheLock) {
                preloadCache["$title|$artist"] = diskData
            }
        }
    }

    suspend fun prefetchAndCache(
        title: String,
        artist: String,
        duration: Long = 0L,
        mediaId: String? = null,
        packageName: String? = null
    ) {
        try {
            val result = fetchLyrics(title, artist, duration, mediaId, packageName)
            result.onSuccess { data ->
                storeLyricsCache(title, artist, data)
            }
        } catch (_: Exception) {}
    }

    private fun stripAllBrackets(text: String): String {
        var s = text
        repeat(4) {
            val next = s
                .replace(PAREN_CN_REGEX, "")
                .replace(PAREN_EN_REGEX, "")
                .replace(BRACKET_CN_REGEX, "")
                .replace(BRACKET_EN_REGEX, "")
            if (next == s) return s
            s = next
        }
        return s
    }

    private fun foldDiacritics(text: String): String {
        val normalized = Normalizer.normalize(text, Normalizer.Form.NFD)
        return COMBINING_MARKS_REGEX.replace(normalized, "")
    }

    /** 保留括号，仅做重音折叠、繁简转换、小写与去标点空白，用于判断“真正一字不落”的完全匹配 */
    private fun normalizeExactText(text: String): String {
        return T2SUtil.convert(
            foldDiacritics(text.trim())
                .replace(NON_ALNUM_REGEX, "")
                .lowercase()
        )
    }

    private fun extractDerivativeVariants(rawTitle: String): Set<String> {
        val matches = DERIVATIVE_VARIANT_REGEX.findAll(rawTitle)
        if (!matches.iterator().hasNext()) return emptySet()
        return matches.map { m ->
            val token = foldDiacritics(m.value).replace(NON_ALNUM_REGEX, "").lowercase()
            when {
                token.startsWith("网红") -> "网红"
                token == "翻唱" || token == "cover" -> "cover"
                token == "伴奏" || token == "消音" || token == "纯音乐" || token == "instrumental" || token == "karaoke" || token == "卡拉ok" -> "instrumental"
                token.startsWith("dj") -> "dj"
                token == "remix" || token.startsWith("电音") -> "remix"
                else -> token
            }
        }.toSet()
    }

    private fun hasLivePerformanceVariant(rawTitle: String): Boolean {
        return PERFORMANCE_VARIANT_REGEX.containsMatchIn(rawTitle)
    }

    private fun normalizeText(text: String): String {
        return foldDiacritics(stripAllBrackets(text.trim()))
            .replace(NON_ALNUM_REGEX, "")
            .lowercase()
    }

    /** 去除曲名中的修饰性括号、后缀标签、扩展名、音轨序号、feat 信息等（保留 "Dancing With Your Ghost"、"Anti-Hero" 等正常英文词结构） */
    internal fun cleanSongTitle(raw: String): String {
        val stripped = stripAllBrackets(raw.trim())
            .replace(EXPLICIT_BADGE_REGEX, "")
            .replace(AUDIO_EXT_REGEX, "")
            .replace(LEADING_TRACK_NUM_REGEX, "")
            .replace(TITLE_FEAT_REGEX, "")
            .replace(TITLE_SUFFIX_SPLIT_REGEX, "")
            .trim()
        return stripped.replace(TITLE_VERSION_REGEX, "").trim()
    }

    /** 词边界级别弱化英文虚词（避免去空格后误删单词内部字母如 Father→far、Feather→fear、Stand→st） */
    private fun softenEnglishTitle(rawText: String): String {
        val stripped = foldDiacritics(stripAllBrackets(rawText.trim()))
        if (!stripped.any { it in 'a'..'z' || it in 'A'..'Z' }) return ""
        val softened = stripped
            .replace("&", " ")
            .replace("+", " ")
            .replace(EN_STOPWORD_REGEX, " ")
            .replace(NON_ALNUM_REGEX, "")
            .lowercase()
        return if (softened.length >= 3) softened else ""
    }

    /** 若曲名形如 "Alan Walker - Faded" 且左段与歌手吻合，则提取右段真实歌名 */
    internal fun extractTitleStrippingLeadingArtist(title: String, artist: String): String? {
        if (artist.isBlank()) return null
        val m = LEADING_ARTIST_DASH_REGEX.matchEntire(title.trim()) ?: return null
        val left = m.groupValues[1].trim()
        val right = m.groupValues[2].trim()
        if (left.isEmpty() || right.isEmpty()) return null
        return if (evaluateArtistMatch(artist, left) >= 30) right else null
    }

    /** 常见歌曲版本修饰后缀词集合（按长度降序排列，防止“live版”先剥掉“live”残留“版”） */
    private val VERSION_SUFFIXES = listOf(
        "acousticversion", "deluxeedition", "taylorsversion", "slowedreverb",
        "singleversion", "albumversion", "cleanversion", "originalmix", "extendedmix",
        "radioedit", "instrumental", "remastered", "anniversary", "bonustrack",
        "soundtrack", "nightcore", "unplugged", "extended", "clubmix",
        "3d环绕版", "演唱会版", "官方版", "纯享版", "加长版", "电台版", "影视版",
        "国语版", "粤语版", "英文版", "日语版", "中文版", "高潮版", "完整版",
        "重唱版", "合唱版", "现场版", "正式版", "重置版", "试听版", "降调版",
        "升调版", "变调版", "加速版", "减速版", "慢速版", "微醺版", "dj版", "mv版",
        "主题曲", "片尾曲", "片头曲", "推广曲", "宣传曲", "原声带", "纯音乐",
        "acoustic", "explicit", "remaster", "version", "session", "spedup", "slowed", "reverb",
        "deluxe", "single", "clean", "remix", "cover", "demo", "edit",
        "原版", "新版", "翻唱", "伴奏", "片段", "微醺", "无损", "插曲", "原声",
        "live", "mix", "ost", "bgm", "dj", "mv",
        "075x", "125x", "08x", "09x", "10x", "11x", "12x", "15x", "8x", "9x"
    )

    /**
     * 严谨的歌曲标题匹配判断（严格分级：真正一字不落最高优 > 剥离常规括号/虚词 > 清洗后缀 > 仅无衍生冲突兜底）
     * 返回评分：
     * 120: 保留括号与完整词结构的“真正一字不落”完全匹配
     * 100: 剥离常规修饰性括号（如电影主题曲）/英文词边界虚词后一致
     * 85: 按标准分隔符剥离副标题/OST/feat/扩展名/曲目序号后核心标题一致
     * 80: 引入请求方未携带的 Live/Acoustic 现场后缀降权兜底（绝不与原版同分竞争）
     * 75: 标题前缀匹配且去除已知版本后缀后一致
     * 0: 不匹配或候选包含请求方未指定的衍生版（如网红版/翻唱/伴奏/DJ版/变速版）
     */
    fun evaluateTitleMatch(reqTitle: String, resTitle: String): Int {
        val exactReq = normalizeExactText(reqTitle)
        val exactRes = normalizeExactText(resTitle)
        if (exactReq.isEmpty() || exactRes.isEmpty()) return 0

        // 0. 衍生版本硬性隔离：当播放原曲（如 "晴天"）时，坚决拒绝网红版/翻唱/伴奏/DJ版/变速版截胡；
        //    当玩家明确在播 "晴天 (网红版)" 时，双方均含该标签，放行并可在第 1 档拿 120 满分。
        val extraDerivatives = extractDerivativeVariants(resTitle) - extractDerivativeVariants(reqTitle)
        if (extraDerivatives.isNotEmpty()) {
            return 0
        }

        // 1. 真正一字不落（仅忽略空格/标点/大小写/繁简/重音）
        if (exactReq == exactRes) return 120

        val req = normalizeText(reqTitle)
        val res = normalizeText(resTitle)
        if (req.isEmpty() || res.isEmpty()) return 0

        val sReq = T2SUtil.convert(req)
        val sRes = T2SUtil.convert(res)
        val extraLivePenalty = hasLivePerformanceVariant(resTitle) && !hasLivePerformanceVariant(reqTitle)

        // 2. 剥离常规括号后核心标题一致（Live/Acoustic 降权为 80，确保原版 120 绝对胜出）
        if (sReq == sRes) return if (extraLivePenalty) 80 else 100

        // 3. 弱化英文虚词后一致（按词边界处理）
        val softReq = softenEnglishTitle(reqTitle)
        val softRes = softenEnglishTitle(resTitle)
        if (softReq.isNotEmpty() && softRes.isNotEmpty() && softReq == softRes) {
            return if (extraLivePenalty) 80 else 100
        }

        // 4. 分隔符级清洗后核心标题一致（解决 "恰好 - 电影《功夫联盟》主题曲" / "02. 富士山下.flac" / "Stay feat. ..." 等）
        val cleanReq = T2SUtil.convert(normalizeText(cleanSongTitle(reqTitle)))
        val cleanRes = T2SUtil.convert(normalizeText(cleanSongTitle(resTitle)))
        if (cleanReq.isNotEmpty() && cleanRes.isNotEmpty() && cleanReq == cleanRes) {
            return if (extraLivePenalty) 75 else 85
        }

        // 5. 包含关系校验 (严防“爱”匹配“爱如潮水”等短词泛滥误匹配)
        val baseReq = if (cleanReq.isNotEmpty()) cleanReq else sReq
        val baseRes = if (cleanRes.isNotEmpty()) cleanRes else sRes
        val shorter: String
        val longer: String
        if (baseReq.length <= baseRes.length) {
            shorter = baseReq
            longer = baseRes
        } else {
            shorter = baseRes
            longer = baseReq
        }

        // 单字标题绝对禁止子串模糊包含匹配，必须一字不落相等
        if (shorter.length <= 1) {
            return 0
        }

        if (longer.contains(shorter)) {
            // 严格白名单过滤：检查 longer 去掉 shorter 之后，多出来的部分是否全属于已知的版本修饰词 (如 Live, Remaster 等)
            var remainder = longer.replace(shorter, "").trim()
            for (suffix in VERSION_SUFFIXES) {
                remainder = remainder.replace(suffix, "")
            }
            remainder = remainder.replace(REMASTER_YEAR_REGEX, "").trim()
            if (remainder.isEmpty()) {
                return 75
            }
        }

        return 0
    }

    fun isTitleMatch(reqTitle: String, resTitle: String): Boolean {
        return evaluateTitleMatch(reqTitle, resTitle) > 0
    }

    /**
     * 歌手匹配评估：
     * 40: 歌手完全一字不落匹配
     * 30: 去括号/别名映射/多歌手拆分匹配
     * 0: 歌手信息为空（中立）
     * -100: 歌手明确不匹配（彻底排除翻唱或同名歌曲）
     */
    fun evaluateArtistMatch(reqArtist: String, resArtist: String): Int {
        if (reqArtist.isBlank()) return 0 // 请求方未提供歌手，不惩罚也不加分
        if (resArtist.isBlank()) return 0 // 搜索结果未返回歌手，中立

        val exactReq = normalizeExactText(reqArtist)
        val exactRes = normalizeExactText(resArtist)
        if (exactReq.isNotEmpty() && exactReq == exactRes) return 40

        val req = normalizeText(reqArtist)
        val res = normalizeText(resArtist)

        val sReq = T2SUtil.convert(req)
        val sRes = T2SUtil.convert(res)

        // 1. 去括号后完全一致
        if (sReq.isNotEmpty() && sReq == sRes) return 30

        // 2. 知名艺名/英文名映射
        val aliases = mapOf(
            "crowdlu" to "卢广仲",
            "jaychou" to "周杰伦",
            "jjlin" to "林俊杰",
            "jj" to "林俊杰",
            "gem" to "邓紫棋",
            "gem邓紫棋" to "邓紫棋",
            "easonchan" to "陈奕迅",
            "mayday" to "五月天",
            "faye" to "王菲",
            "fayewong" to "王菲",
            "alin" to "黄丽玲",
            "khalilfong" to "方大同",
            "joeyyung" to "容祖儿",
            "jolin" to "蔡依林",
            "jolintsai" to "蔡依林",
            "ericchou" to "周兴哲",
            "davidtao" to "陶喆",
            "leehom" to "王力宏",
            "wanglihom" to "王力宏",
            "jokerxue" to "薛之谦",
            "beyond" to "beyond"
        )
        val reqAlias = aliases[sReq]
        val resAlias = aliases[sRes]
        if (reqAlias != null && (normalizeText(reqAlias) == sRes || sRes.contains(normalizeText(reqAlias)))) return 30
        if (resAlias != null && (normalizeText(resAlias) == sReq || sReq.contains(normalizeText(resAlias)))) return 30

        // 3. 多歌手拆分匹配 (支持 "YOON MIRAE, Tiger JK & Bizzy", "周杰伦 & 蔡依林", "A / B", "A feat. B")
        // 注意：必须在进行 normalizeText 去除非字母数字前，按分隔符完成多歌手拆分！
        val reqArtists = reqArtist.split(ARTIST_DELIMITER_REGEX).map { T2SUtil.convert(normalizeText(it)) }.filter { it.isNotEmpty() }
        val resArtists = resArtist.split(ARTIST_DELIMITER_REGEX).map { T2SUtil.convert(normalizeText(it)) }.filter { it.isNotEmpty() }

        val anyMatch = reqArtists.any { r ->
            resArtists.any { a ->
                r == a || (r.length >= 2 && a.length >= 2 && (r.contains(a) || a.contains(r)))
            }
        }
        if (anyMatch) return 30

        // 明确提供了歌手，但完全不匹配（如请求周杰伦，返回蓝心羽翻唱）
        return -100
    }

    fun isArtistMatch(reqArtist: String, resArtist: String): Boolean {
        return evaluateArtistMatch(reqArtist, resArtist) >= 0
    }

    /**
     * 评估歌曲时长匹配度（放宽翻唱/短视频片段/Live版容差，坚决杜绝同歌手一票否决）
     * @return 评分加减值（正数加分，负数扣分），若返回 null 表示时差过大且无翻唱/片段特征，严格拒绝匹配
     */
    fun evaluateDurationScore(
        durationSec: Long,
        candidateDurationSec: Long,
        titleScore: Int,
        artistScore: Int,
        isFallback: Boolean,
        title: String = "",
        candidateTitle: String = ""
    ): Int? {
        if (durationSec <= 0 || candidateDurationSec <= 0) return 0
        val diff = abs(candidateDurationSec - durationSec)
        if (diff <= 3) return 30
        if (diff <= 8) return 20
        if (diff <= 15) return 10
        if (diff <= 30) return -10

        // 时差 30~60 秒：允许同歌手、强标题匹配或翻唱/剪辑版通过
        val hasVersionKeyword = VERSION_SUFFIXES.any {
            title.contains(it, ignoreCase = true) || candidateTitle.contains(it, ignoreCase = true)
        }
        if (diff <= 60) {
            if (artistScore >= 20 || (titleScore >= 100 && hasVersionKeyword) || isFallback) {
                return -25
            }
            if (artistScore == 0 && titleScore >= 85) {
                return -20
            }
            return null
        }

        // 时差 > 60 秒（常见于短视频 60~90s 片段 vs 完整版 180~240s）
        // 若正在播放完整长曲，而候选曲目明显是不到原长 65% 的残缺片段且非完全精确标题（如仿冒拼接版），直接拒绝以免断词与错封面
        if (durationSec >= 120L && candidateDurationSec in 1L until (durationSec * 0.65).toLong() && titleScore < 100) {
            return null
        }
        // 若歌手完全一致且标题基本一致，歌词内容一致，允许大幅降权通过，绝不一票否决
        if (artistScore >= 30 && titleScore >= 75) {
            return -35
        }
        if (titleScore >= 100 && hasVersionKeyword) {
            return -35
        }

        return null
    }

    private fun isSourceSearchable(source: LyricsSource): Boolean {
        return !source.name.contains("暂不可用") && !source.id.contains("unavailable", ignoreCase = true)
    }

    private fun shouldRejectTrackQuery(title: String, artist: String): Boolean {
        return title.isBlank() ||
            com.carlyrics.recognition.MusicRecognitionEngine.isInvalidPlaceholderTrack(title, artist) ||
            com.carlyrics.recognition.TrackIdentityAnchor.isCreditLikeTitle(title)
    }

    private fun buildSearchQueries(title: String, artist: String): List<Triple<String, String, Boolean>> {
        val artistStrippedTitle = extractTitleStrippingLeadingArtist(title, artist)
        val cleanTitle = cleanSongTitle(title)
        val queries = mutableListOf<Triple<String, String, Boolean>>()
        val seen = HashSet<String>()
        fun addQuery(qTitle: String, qArtist: String, isFallback: Boolean) {
            val t = qTitle.trim()
            val a = qArtist.trim()
            if (t.isEmpty()) return
            val key = "$t|$a|$isFallback"
            if (seen.add(key)) {
                queries.add(Triple(t, a, isFallback))
            }
        }

        if (artistStrippedTitle != null) {
            val cleanStripped = cleanSongTitle(artistStrippedTitle).ifEmpty { artistStrippedTitle }
            addQuery(cleanStripped, artist, false)
        }
        addQuery(title, artist, false)
        if (cleanTitle.isNotEmpty() && cleanTitle != title) {
            addQuery(cleanTitle, artist, false)
        }
        val primaryArtist = artist.split(ARTIST_DELIMITER_REGEX).firstOrNull()?.trim().orEmpty()
        val effectiveClean = artistStrippedTitle?.let { cleanSongTitle(it).ifEmpty { it } } ?: cleanTitle.ifEmpty { title }
        if (primaryArtist.isNotEmpty() && primaryArtist != artist.trim()) {
            addQuery(effectiveClean, primaryArtist, false)
        }
        if (artist.isNotBlank()) {
            addQuery(effectiveClean, "", true)
        }
        return queries
    }

    /**
     * 依据【1.播放器渠道自动识别 (最高优先级) -> 2.用户偏好源 (次优先级) -> 3.其余全量已启用源 (严格兜底)】
     * 重排歌词源瀑布流调度优先级
     */
    private fun sortSourcesByPreferenceAndChannel(
        sources: MutableList<LyricsSource>,
        packageName: String?
    ) {
        val actualPkg = packageName?.ifBlank { null }
            ?: try { com.carlyrics.CarLyricsApplication.recognitionEngine.currentTrack.value?.packageName } catch (_: Exception) { null }

        // 过滤已明确标注暂不可用的占位源，避免浪费网络与 Rhino 沙箱执行槽位
        val usableSources = sources.filter { isSourceSearchable(it) }

        // 1. 最高优先级：若匹配到具体播放器渠道，默认优先选择对应的专属歌词源
        val channelMatched = LyricsSourceManager.findChannelMatchedSource(actualPkg, usableSources)

        val sortedList = mutableListOf<LyricsSource>()

        if (channelMatched != null) {
            sortedList.add(channelMatched)
            AppLogger.d(TAG, "【播放器渠道命中】[$actualPkg] 自动优先调度专属源: ${channelMatched.name} (${channelMatched.id})")
        }

        // 2. 若未匹配到播放器渠道 (如蓝牙音乐) 或其余所有源：严格按照用户在设置中手动拖拽排序的优先级顺序查询
        for (src in usableSources) {
            if (sortedList.none { it.id == src.id }) {
                sortedList.add(src)
            }
        }

        sources.clear()
        sources.addAll(sortedList)
        AppLogger.d(TAG, "歌词源瀑布流调度序列更新为: ${sources.joinToString(" -> ") { it.name }}")
    }

    /**
     * 获取歌词核心调度
     * @param primaryOnly 是否仅请求第一顺位源 (播放器专属源 / Top 1 置顶源)，用于防截胡和精准重试
     */
    suspend fun fetchLyrics(
        title: String,
        artist: String,
        duration: Long = 0L,
        mediaId: String? = null,
        packageName: String? = null,
        primaryOnly: Boolean = false,
        skipCoverLookup: Boolean = false
    ): Result<LyricData> = withContext(Dispatchers.IO) {
        coroutineContext.ensureActive()
        if (shouldRejectTrackQuery(title, artist)) {
            AppLogger.d(TAG, "fetchLyrics 忽略无效/占位符/演职员曲名: title=$title, artist=$artist")
            return@withContext Result.failure(IllegalArgumentException("无效的曲目标题"))
        }

        getCachedLyrics(title, artist)?.let {
            AppLogger.d(TAG, "从预加载缓存命中歌词: $title - $artist")
            return@withContext Result.success(it)
        }

        val actualPkg = packageName ?: try { com.carlyrics.CarLyricsApplication.recognitionEngine.currentTrack.value?.packageName } catch (_: Exception) { null }
        val durationSec = duration / 1000L

        val enabledSources = LyricsSourceManager.getEnabledSources().filter { isSourceSearchable(it) }.toMutableList()
        val channelMatched = LyricsSourceManager.findChannelMatchedSource(actualPkg, enabledSources)

        // =========================================================================
        // 阶段 1:【播放器渠道专属源优先调度 (Channel First)】
        // 若当前播放器（如汽水音乐、咪咕音乐、酷我音乐等）存在专属插件：
        // 绝不允许被网易云/QQ等偏好源硬编码截胡！第一顺位执行专属源 match 秒查 / search 匹配
        // =========================================================================
        if (channelMatched != null) {
            coroutineContext.ensureActive()
            AppLogger.d(TAG, "【渠道优先】检测到当前播放器 [$actualPkg] 专属源: ${channelMatched.name}")
            try {
                val matchedData = searchAndMatchFromSource(channelMatched, title, artist, durationSec, mediaId, skipCoverLookup = skipCoverLookup)
                if (matchedData != null) {
                    storeLyricsCache(title, artist, matchedData)
                    return@withContext Result.success(matchedData)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                AppLogger.d(TAG, "[${channelMatched.name}] 专属源调度异常: ${e.message}")
                if (isNetworkError(e)) {
                    return@withContext Result.failure(e)
                }
            }
            if (primaryOnly) {
                return@withContext Result.failure(NoSuchElementException("[${channelMatched.name}] 专属源未匹配到有效歌词"))
            }
        }

        // =========================================================================
        // 阶段 2:【调度外部/GD 插件源】
        // =========================================================================
        if (enabledSources.isNotEmpty()) {
            sortSourcesByPreferenceAndChannel(enabledSources, packageName)
            val topSource = enabledSources.firstOrNull()

            if (primaryOnly) {
                if (topSource != null && (channelMatched == null || topSource.id != channelMatched.id)) {
                    coroutineContext.ensureActive()
                    try {
                        val matchedData = searchAndMatchFromSource(topSource, title, artist, durationSec, mediaId, skipCoverLookup = skipCoverLookup)
                        if (matchedData != null) {
                            storeLyricsCache(title, artist, matchedData)
                            return@withContext Result.success(matchedData)
                        }
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        AppLogger.d(TAG, "[${topSource.name}] 检索失败: ${e.message}")
                        if (isNetworkError(e)) {
                            return@withContext Result.failure(e)
                        }
                    }
                }
                return@withContext Result.failure(NoSuchElementException("第一顺位源未检索到匹配歌词"))
            }

            for (source in enabledSources) {
                if (channelMatched != null && source.id == channelMatched.id) {
                    continue // 专属源已在阶段 1 尝试过
                }
                coroutineContext.ensureActive()
                try {
                    val matchedData = searchAndMatchFromSource(source, title, artist, durationSec, mediaId, skipCoverLookup = skipCoverLookup)
                    if (matchedData != null) {
                        storeLyricsCache(title, artist, matchedData)
                        return@withContext Result.success(matchedData)
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    AppLogger.d(TAG, "[${source.name}] 检索失败: ${e.message}")
                }
            }
        } else if (primaryOnly) {
            return@withContext Result.failure(NoSuchElementException("无可用的第一顺位源"))
        }

        Result.failure(Exception("已启用的歌词源均未检索到匹配歌词"))
    }

    /**
     * 次选瀑布流兜底检索 (仅在第一顺位源完成初试+退避重试确认无词后放行，避免截胡)
     */
    suspend fun fetchLyricsFallback(
        title: String,
        artist: String,
        duration: Long = 0L,
        mediaId: String? = null,
        packageName: String? = null,
        skipCoverLookup: Boolean = false
    ): Result<LyricData> = withContext(Dispatchers.IO) {
        coroutineContext.ensureActive()
        if (shouldRejectTrackQuery(title, artist)) {
            return@withContext Result.failure(IllegalArgumentException("无效的曲目标题"))
        }

        val actualPkg = packageName ?: try { com.carlyrics.CarLyricsApplication.recognitionEngine.currentTrack.value?.packageName } catch (_: Exception) { null }
        val durationSec = duration / 1000L

        val enabledSources = LyricsSourceManager.getEnabledSources().filter { isSourceSearchable(it) }.toMutableList()
        val channelMatched = LyricsSourceManager.findChannelMatchedSource(actualPkg, enabledSources)
        val primaryId = channelMatched?.id ?: enabledSources.firstOrNull()?.id

        if (enabledSources.isNotEmpty()) {
            sortSourcesByPreferenceAndChannel(enabledSources, packageName)
            for (source in enabledSources) {
                if (source.id == primaryId) continue // 排除已多次重试过的主源
                coroutineContext.ensureActive()
                try {
                    val matchedData = searchAndMatchFromSource(source, title, artist, durationSec, mediaId, skipCoverLookup = skipCoverLookup)
                    if (matchedData != null) {
                        storeLyricsCache(title, artist, matchedData)
                        return@withContext Result.success(matchedData)
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    AppLogger.d(TAG, "[次选兜底-${source.name}] 检索失败: ${e.message}")
                }
            }
        }

        // 仅当严格歌手校验均未命中，且确认为短视频 UGC 生态（创作者常为上传者网名而非原唱）时，才放宽歌手限制兜底
        val isShortVideoUgcPkg = actualPkg != null && (
            actualPkg.contains("aweme", ignoreCase = true) ||
                actualPkg.contains("kuaishou", ignoreCase = true) ||
                actualPkg.contains("gifshow", ignoreCase = true)
            )
        if (isShortVideoUgcPkg && artist.isNotBlank() && enabledSources.isNotEmpty()) {
            for (source in enabledSources) {
                coroutineContext.ensureActive()
                try {
                    val ugcMatched = searchAndMatchFromSource(
                        source = source,
                        title = title,
                        artist = artist,
                        durationSec = durationSec,
                        mediaId = mediaId,
                        allowWrongArtistFallback = true,
                        skipCoverLookup = skipCoverLookup
                    )
                    if (ugcMatched != null) {
                        storeLyricsCache(title, artist, ugcMatched)
                        return@withContext Result.success(ugcMatched)
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                }
            }
        }

        Result.failure(Exception("次选瀑布流与官方兜底均未检索到匹配歌词"))
    }

    /**
     * 从指定歌词源执行【mediaId 直查 -> 多级智能搜索 -> 时长自适应评分比对 -> 歌词封面提取】
     */
    private suspend fun searchAndMatchFromSource(
        source: LyricsSource,
        title: String,
        artist: String,
        durationSec: Long,
        mediaId: String?,
        allowWrongArtistFallback: Boolean = false,
        skipCoverLookup: Boolean = false
    ): LyricData? = withContext(Dispatchers.IO) {
        coroutineContext.ensureActive()

        // 1) 若支持 match 且 mediaId 存在，优先尝试直连秒查
        if (!mediaId.isNullOrBlank()) {
            try {
                coroutineContext.ensureActive()
                val directMatch = LyricsSourceRunner.match(source, title, artist, durationSec, mediaId)
                coroutineContext.ensureActive()
                    if (directMatch != null && !directMatch.lrc.isNullOrBlank()) {
                    val parsedLines = parseLrcText(directMatch.lrc, directMatch.tlyric)
                    if (isSubstantiveLyrics(parsedLines)) {
                        AppLogger.d(TAG, "[${source.name}] mediaId 直查命中有效歌词 (${parsedLines.size}行)")
                        val safeCover = directMatch.cover?.takeIf { isUsableAlbumCoverUrl(it) }
                            ?: if (skipCoverLookup) null else fetchCover(title, artist)
                        return@withContext LyricData(
                            lines = parsedLines,
                            coverUrl = safeCover,
                            sourceName = source.name,
                            rawLrc = directMatch.lrc
                        )
                    } else {
                        val sample = parsedLines.firstOrNull()?.text ?: "空白"
                        AppLogger.w(TAG, "[${source.name}] mediaId ($mediaId) 直查为占位/假歌词 (${parsedLines.size}行: \"$sample\"), 自动降级执行智能搜索")
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                AppLogger.d(TAG, "[${source.name}] mediaId 直查异常: ${e.message}")
            }
        }

        // 2) 多级智能降级搜索匹配 (解决副标题过长、多歌手斜杠分隔、短视频UGC创作者名与官方原唱差异、Artist-Title倒置等问题)
        val strippedArtistTitle = extractTitleStrippingLeadingArtist(title, artist)
        val queries = buildSearchQueries(title, artist)

        var matchedCandidate: SourceSearchItem? = null
        var matchedScore = -1

        for ((qTitle, qArtist, isFallback) in queries) {
            coroutineContext.ensureActive()
            val searchItems = LyricsSourceRunner.search(source, qTitle, qArtist, durationSec)
            coroutineContext.ensureActive()
            if (searchItems.isEmpty()) continue

            var bestCandidate: SourceSearchItem? = null
            var bestScore = -1

            for (item in searchItems) {
                val titleScore = evaluateTitleMatch(title, item.title).let { directScore ->
                    if (directScore >= 70) {
                        directScore
                    } else if (strippedArtistTitle != null) {
                        evaluateTitleMatch(strippedArtistTitle, item.title)
                    } else {
                        0
                    }
                }
                if (titleScore <= 0) continue

                val artistScore = evaluateArtistMatch(artist, item.artist)
                if (artist.isNotBlank() && artistScore < 0 && !(allowWrongArtistFallback && isFallback)) {
                    continue
                }

                val durationScore = evaluateDurationScore(
                    durationSec = durationSec,
                    candidateDurationSec = item.duration,
                    titleScore = titleScore,
                    artistScore = artistScore,
                    isFallback = isFallback,
                    title = title,
                    candidateTitle = item.title
                ) ?: continue

                val totalScore = titleScore + (if (artistScore < 0) -10 else artistScore) + durationScore
                if (totalScore > bestScore && totalScore >= 65) {
                    bestScore = totalScore
                    bestCandidate = item
                }
            }

            if (bestCandidate != null) {
                matchedCandidate = bestCandidate
                matchedScore = bestScore
                break
            }
        }

        val candidate = matchedCandidate
        if (candidate == null) {
            AppLogger.d(TAG, "[${source.name}] 搜索结果中无符合严谨匹配阈值的歌曲 (title=$title, artist=$artist)")
            return@withContext null
        }

        coroutineContext.ensureActive()
        val lyricResult = LyricsSourceRunner.getLyrics(source, candidate.id) ?: return@withContext null
        coroutineContext.ensureActive()
        if (lyricResult.lrc.isNullOrBlank()) return@withContext null

        val lines = parseLrcText(lyricResult.lrc, lyricResult.tlyric)
        if (lines.isNotEmpty() && isSubstantiveLyrics(lines)) {
            AppLogger.d(TAG, "[${source.name}] 成功匹配并获取歌词: ${candidate.title} - ${candidate.artist} (${lines.size}行, 匹配评分: $matchedScore)")
            var coverUrl = lyricResult.cover?.takeIf { isUsableAlbumCoverUrl(it) }
            if (coverUrl.isNullOrBlank() && !skipCoverLookup) {
                coroutineContext.ensureActive()
                coverUrl = fetchCover(candidate.title, candidate.artist)
            }
            return@withContext LyricData(
                lines = lines,
                coverUrl = coverUrl,
                sourceName = source.name,
                rawLrc = lyricResult.lrc
            )
        } else {
            val sample = lines.firstOrNull()?.text ?: "空白"
            AppLogger.w(TAG, "[${source.name}] 候选歌曲 (${candidate.title}) 歌词解析为占位/假歌词 (${lines.size}行: \"$sample\"), 放弃当前候选")
        }
        return@withContext null
    }

    /**
     * 单独获取封面 (同样采用严格匹配，严禁随机匹配错误封面)
     */
    suspend fun fetchCover(title: String, artist: String, packageName: String? = null): String? = withContext(Dispatchers.IO) {
        coroutineContext.ensureActive()
        if (shouldRejectTrackQuery(title, artist)) {
            return@withContext null
        }
        getCachedLyrics(title, artist)?.coverUrl?.let {
            if (isUsableAlbumCoverUrl(it)) return@withContext it
        }

        val enabledSources = LyricsSourceManager.getEnabledSources().filter { isSourceSearchable(it) }.toMutableList()
        if (enabledSources.isNotEmpty()) {
            sortSourcesByPreferenceAndChannel(enabledSources, packageName)
            val strippedArtistTitle = extractTitleStrippingLeadingArtist(title, artist)
            val queries = buildSearchQueries(title, artist)
            for (source in enabledSources) {
                try {
                    var items: List<SourceSearchItem> = emptyList()
                    for ((qTitle, qArtist, _) in queries) {
                        items = LyricsSourceRunner.search(source, qTitle, qArtist, 0L)
                        if (items.isNotEmpty()) break
                    }
                    val match = items.mapNotNull { item ->
                        val tScore = evaluateTitleMatch(title, item.title).let { s ->
                            if (s >= 70) s else strippedArtistTitle?.let { evaluateTitleMatch(it, item.title) } ?: 0
                        }
                        val aScore = evaluateArtistMatch(artist, item.artist)
                        if (tScore >= 70 && (if (artist.isNotBlank()) aScore >= 0 else true)) {
                            item to (tScore + aScore)
                        } else {
                            null
                        }
                    }.maxByOrNull { it.second }?.first
                    if (match != null) {
                        val res = LyricsSourceRunner.getLyrics(source, match.id)
                        if (isUsableAlbumCoverUrl(res?.cover)) {
                            return@withContext res?.cover
                        }
                    }
                } catch (_: Exception) {}
            }
        }
        null
    }

    /**
     * 增强型 LRC 解析引擎 (支持毫秒级、[offset] 校准、逐字卡拉OK与 YRC 解析)
     */
    fun parseLrcText(lrc: String): List<LyricLine> = Companion.parseLrcText(lrc)

    fun parseLrcText(lrc: String, tlyric: String?): List<LyricLine> =
        Companion.parseLrcText(lrc, tlyric)

    /**
     * 实质性歌词校验
     */
    fun isSubstantiveLyrics(lines: List<LyricLine>?): Boolean = Companion.isSubstantiveLyrics(lines)
}
