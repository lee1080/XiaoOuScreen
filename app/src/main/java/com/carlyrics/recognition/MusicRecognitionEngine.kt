package com.carlyrics.recognition

import android.app.Notification
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.browse.MediaBrowser
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import android.util.Log
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import com.carlyrics.model.CurrentTrack
import com.carlyrics.model.MusicSource
import com.carlyrics.model.NotificationLyric
import com.carlyrics.util.AppLogger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.ConcurrentHashMap

class MusicRecognitionEngine(private val context: Context) {

    companion object {
        private const val TAG = "MusicRecognition"
        private const val POLL_INTERVAL_MS = 2000L

        private val appLabelCache = ConcurrentHashMap<String, String>()

        /** 解析并缓存播放器应用名，避免每次通知/歌单变更触发 PackageManager Binder IPC */
        fun getCachedAppDisplayName(context: Context, packageName: String): String {
            if (packageName.isBlank() || packageName == "unknown") return "未知播放器"
            appLabelCache[packageName]?.let { return it }
            val resolved = try {
                val pm = context.packageManager
                val appInfo = pm.getApplicationInfo(packageName, 0)
                pm.getApplicationLabel(appInfo).toString()
            } catch (_: Exception) {
                val lower = packageName.lowercase()
                when {
                    lower.contains("zlink") -> "Zlink (CarPlay)"
                    lower.contains("phonemirror") || lower.contains("autokit") -> "AutoKit (CarPlay)"
                    lower.contains("speedplay") -> "SpeedPlay (CarPlay)"
                    lower.contains("carlife") -> "CarLife"
                    lower.contains("gearhead") -> "Android Auto"
                    lower.contains("bluetooth") -> "蓝牙音乐"
                    lower.contains("cloudmusic") || lower.contains("netease") -> "网易云音乐"
                    lower.contains("qqmusic") || lower.contains("tencent") -> "QQ音乐"
                    lower.contains("kugou") -> "酷狗音乐"
                    lower.contains("kuwo") -> "酷我音乐"
                    lower.contains("luna.music") || lower.contains("qishui") -> "汽水音乐"
                    lower.contains("spotify") -> "Spotify"
                    lower.contains("apple.android.music") -> "Apple Music"
                    else -> packageName
                }
            }
            if (appLabelCache.size > 64) {
                appLabelCache.clear()
            }
            appLabelCache[packageName] = resolved
            return resolved
        }

        // Android 原生 / 车载 A2DP Sink 与 AVRCP Controller 广播 Action
        private const val ACTION_AVRCP_TRACK_EVENT = "android.bluetooth.avrcp-controller.profile.action.TRACK_EVENT"
        private const val ACTION_AVRCP_CONNECTION_STATE_CHANGED = "android.bluetooth.avrcp-controller.profile.action.CONNECTION_STATE_CHANGED"
        private const val ACTION_A2DP_SINK_PLAYING_STATE_CHANGED = "android.bluetooth.a2dp-sink.profile.action.PLAYING_STATE_CHANGED"
        private const val ACTION_A2DP_SINK_CONNECTION_STATE_CHANGED = "android.bluetooth.a2dp-sink.profile.action.CONNECTION_STATE_CHANGED"
        private const val ACTION_A2DP_PLAYING_STATE_CHANGED = "android.bluetooth.a2dp.profile.action.PLAYING_STATE_CHANGED"
        private const val ACTION_A2DP_CONNECTION_STATE_CHANGED = "android.bluetooth.a2dp.profile.action.CONNECTION_STATE_CHANGED"

        // AVRCP Controller 广播 Extras
        private const val EXTRA_AVRCP_METADATA = "android.bluetooth.avrcp-controller.profile.extra.METADATA"
        private const val EXTRA_AVRCP_PLAYBACK = "android.bluetooth.avrcp-controller.profile.extra.PLAYBACK"
        private const val EXTRA_AVRCP_SONGLEN = "android.bluetooth.avrcp-controller.profile.extra.SONGLEN"

        // 蓝牙状态码 (Android BluetoothProfile)
        private const val BT_STATE_PLAYING = 10
        private const val BT_STATE_NOT_PLAYING = 11
        private const val BT_PROFILE_STATE_CONNECTED = 2
        private const val BT_PROFILE_STATE_DISCONNECTED = 0

        /**
         * 校验曲名/歌手是否属于前台保活、系统通知等无效占位符
         */
        fun isInvalidPlaceholderTrack(title: String?, artist: String?): Boolean {
            return TrackIdentityAnchor.isInvalidPlaceholderTrack(title, artist)
        }

        fun isBlacklistedPackage(packageName: String): Boolean {
            val lower = packageName.lowercase()
            return lower == "android" ||
                lower == "com.android.systemui" ||
                lower == "com.android.welcome" ||
                lower.startsWith("com.mediatek.") ||
                lower.startsWith("com.car.xiaoouscreen") ||
                lower.startsWith("com.changan.oushang") ||
                lower == "com.chinatsp.automate" ||
                lower == "com.chinatsp.etc" ||
                lower == "com.chinatsp.gesturerecognition" ||
                lower == "com.chinatsp.onecall" ||
                lower == "com.mojoxing.light" ||
                lower == "com.oushang.radio" ||
                lower.startsWith("com.oushang.radio") ||
                lower.contains("ximalaya")
        }
    }

    private val _currentTrack = MutableStateFlow<CurrentTrack?>(null)
    val currentTrack: StateFlow<CurrentTrack?> = _currentTrack

    /** 蓝牙歌词占坑标题防护与真实曲目身份锚定器 */
    private val trackIdentityAnchor = TrackIdentityAnchor()

    /** 通知栏实时反射嗅探提取到的实时歌词 */
    private val _liveNotificationLyric = MutableStateFlow<NotificationLyric?>(null)
    val liveNotificationLyric: StateFlow<NotificationLyric?> = _liveNotificationLyric

    /** 双向校准原车酷狗：切歌/起播切换或停播收敛时也能及时捕获，不会因状态暂落为 false 而失明 */
    private fun verifyKuGouSyncIfNeeded(track: CurrentTrack?) {
        if (track?.source == MusicSource.KUGOU_NATIVE) {
            kuGouClient.verifyPlaybackAsync(
                expectedPlaying = track.isPlaying,
                expectedTitle = track.title,
                needsLyrics = track.isPlaying && track.nativeLyrics.isNullOrEmpty()
            )
        } else if (track == null || !track.isPlaying) {
            // 若当前无音源在播（如用户从网易云/蓝牙切去原车酷狗播放首首歌），顺便检查酷狗是否已静音/直出起播
            val btMirroredTitle = track?.takeIf { it.source == MusicSource.BLUETOOTH }?.title ?: ""
            kuGouClient.verifyPlaybackAsync(
                expectedPlaying = false,
                expectedTitle = btMirroredTitle,
                needsLyrics = false
            )
        }
    }

    /** 原车酷狗音乐专属 AIDL 客户端 (优先读取原车/U盘歌词与封面，无权限门槛) */
    val kuGouClient = KuGouNativeClient(context, object : KuGouNativeClient.KuGouListener {
        override fun onTrackChanged(track: CurrentTrack) {
            updateCurrentTrack(track, "KuGouNative")
        }

        override fun onProgressChanged(positionMs: Long, durationMs: Long) {
            val current = _currentTrack.value
            if (current != null && current.source == MusicSource.KUGOU_NATIVE && current.isPlaying) {
                val dur = if (durationMs > 0) durationMs else current.duration
                val pos = positionMs.coerceAtLeast(0L)
                if (current.position != pos || current.duration != dur) {
                    _currentTrack.value = current.copy(position = pos, duration = dur, isPlaying = current.isPlaying)
                }
            }
        }

        override fun onPlaybackStateChanged(isPlaying: Boolean) {
            val current = _currentTrack.value
            if (current != null && current.source == MusicSource.KUGOU_NATIVE) {
                if (current.isPlaying != isPlaying) {
                    updateCurrentTrack(current.copy(isPlaying = isPlaying), "KuGouNativeStateChanged")
                }
            }
        }
    })

    // 动态进度推导与切歌脏数据防护状态
    @Volatile private var trackedTitle: String = ""
    @Volatile private var trackedArtist: String = ""
    @Volatile private var trackedPackageName: String = ""
    @Volatile private var lastSamplePos: Long = -1L
    @Volatile private var lastSampleTime: Long = 0L
    @Volatile private var lastPosAdvanceTime: Long = 0L
    @Volatile private var lastTrackEndPos: Long = 0L
    @Volatile private var trackSwitchTime: Long = 0L
    @Volatile private var isDynamicPlayingConfirmed: Boolean? = null

    private val mediaSessionManager: MediaSessionManager =
        context.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager

    private val audioManager: AudioManager =
        context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    /** 改为 ConcurrentHashMap 解决多线程并发读写问题 */
    private val activeControllers = ConcurrentHashMap<String, MediaController>()
    /** 每个 controller 持有独立 callback 实例，onMetadataChanged 中直接引用对应 controller */
    private val activeCallbacks = ConcurrentHashMap<String, MediaController.Callback>()

    /** 记录最近一次识别到的蓝牙音轨信息，供切歌/断连或轮询兜底复用 */
    @Volatile
    private var lastBluetoothTrack: CurrentTrack? = null

    /** 记录蓝牙 A2DP 音频流是否处于真实发声推流状态 (STATE_PLAYING = 10) */
    @Volatile
    private var isBtA2dpStreaming: Boolean = false

    /** 蓝牙已显式暂停或被其它切入的播放器压制，禁止后台残留 PLAYING 抢回焦点 */
    @Volatile
    private var btPausedOrSuppressed: Boolean = false

    @Volatile
    private var lastBtPauseMs: Long = 0L

    /** 第三方 MediaSession 音频静默连续监测起始时间 (用于捕获停播未刷新 PlaybackState 的异常播放器) */
    @Volatile
    private var lastAudioInactiveMs: Long = 0L

    private fun isBluetoothExplicitPaused(state: PlaybackState?): Boolean {
        val code = state?.state ?: PlaybackState.STATE_NONE
        // 标准 MediaSession PlaybackState 中 STATE_PAUSED == 2、STATE_PLAYING == 3；绝不能把 3 当作暂停
        return code == PlaybackState.STATE_PAUSED ||
            code == PlaybackState.STATE_STOPPED || code == PlaybackState.STATE_NONE || code == PlaybackState.STATE_ERROR
    }

    private fun isBluetoothPlaying(state: PlaybackState?): Boolean {
        if (btPausedOrSuppressed && !isBtA2dpStreaming) return false
        val code = state?.state ?: PlaybackState.STATE_NONE
        if (code == PlaybackState.STATE_STOPPED || code == PlaybackState.STATE_NONE || code == PlaybackState.STATE_ERROR) {
            return false
        }
        if (isBtA2dpStreaming) return true
        return isDynamicPlayingConfirmed == true && lastPosAdvanceTime > lastBtPauseMs
    }

    /** 车载 Android 9 A2DP Sink 官方媒体浏览器连接对象 */
    private var a2dpMediaBrowser: MediaBrowser? = null

    @Volatile
    private var isBtReceiverRegistered: Boolean = false

    @Volatile
    private var pollingThread: HandlerThread? = null
    @Volatile
    private var pollingHandler: Handler? = null
    private val pollingRunnable = Runnable { scanAllSessions() }

    private fun registerControllerCallback(controller: MediaController, callback: MediaController.Callback) {
        val handler = pollingHandler
        try {
            if (handler != null) {
                controller.registerCallback(callback, handler)
            } else {
                controller.registerCallback(callback)
            }
        } catch (_: Exception) {}
    }

    /** SecurityException 标志：MediaSession 注册失败时设为 true，供外部查询 */
    @Volatile
    var hasMediaSessionError: Boolean = false
        private set

    /** 记录最近一次识别来源，供 UI 展示调试信息 */
    @Volatile
    var lastDetectionSource: String = "none"
        private set

    /** 记录最后一次 forceRefresh 的结果信息 */
    @Volatile
    var lastRefreshInfo: String = ""
        private set

    /**
     * 多音源集中焦点仲裁调度器：
     * 1. 严格过滤无效占位通知 (正在运行、点击进入、MTKLogger、0 等)
     * 2. 仲裁规则：
     *    - 正在发声且推进的音源 (AVRCP / MediaSession) 为第一优先级
     *    - 通知源 (NOTIFICATION) 仅在当前无有效/播放音源时作为最低兜底，绝不能覆盖正在发声或具备有效元数据的音源
     */
    @Synchronized
    private fun updateCurrentTrack(candidate: CurrentTrack?, reason: String) {
        if (candidate == null) {
            _currentTrack.value = null
            _liveNotificationLyric.value = null
            trackIdentityAnchor.reset()
            return
        }

        // 1. 拦截无效文本与前台保活通知
        if (isInvalidPlaceholderTrack(candidate.title, candidate.artist)) {
            AppLogger.d(TAG, "[$reason] 拦截占位/无效音轨: title=${candidate.title}, artist=${candidate.artist}, pkg=${candidate.packageName}")
            return
        }

        val current = _currentTrack.value
        if (current != null) {
            // 2. 通知源降权：NOTIFICATION 绝对无法抢占正在播放或具备有效时长/进度的音源
            if (candidate.source == MusicSource.NOTIFICATION) {
                if (current.isPlaying || current.position > 0 || current.duration > 0 || current.source != MusicSource.NOTIFICATION) {
                    AppLogger.d(TAG, "[$reason] 通知源拦截: 维持活跃主音源 (${current.source}, title=${current.title})")
                    return
                }
            }

            // 2.5 长安车机特性防护：原车酷狗通道 (com.chinatsp.music) 在蓝牙播放期间会镜像同歌名元数据（且无原生歌词/封面）。
            // 严禁镜像帧把活跃音源从 BLUETOOTH 劫持为 KUGOU_NATIVE（否则后续蓝牙暂停会被当成“不同包名”拦截）；
            // 若蓝牙仍在播放而车载镜像帧先行收到车机静音/暂停信号(isPlaying=false)，转交为当前 BLUETOOTH 音轨的暂停状态。
            if (current.source == MusicSource.BLUETOOTH &&
                candidate.source == MusicSource.KUGOU_NATIVE &&
                trackIdentityAnchor.matchesBluetoothMirror(current.title, candidate.title) &&
                candidate.nativeLyrics.isNullOrEmpty() &&
                candidate.nativeCoverUrl.isNullOrBlank()
            ) {
                if (!candidate.isPlaying && current.isPlaying) {
                    val nowMs = android.os.SystemClock.elapsedRealtime()
                    if (nowMs - lastPosAdvanceTime >= 200L) {
                        AppLogger.i(TAG, "[$reason] ⏸️ 检测到原车镜像同步蓝牙静音/暂停 (${current.title})，同步冻结当前蓝牙音轨并维持 BLUETOOTH 归属")
                        isBtA2dpStreaming = false
                        btPausedOrSuppressed = true
                        lastBtPauseMs = nowMs
                        isDynamicPlayingConfirmed = false
                        _currentTrack.value = current.copy(isPlaying = false)
                        lastDetectionSource = "$reason-BtMirrorPaused"
                    }
                } else {
                    AppLogger.d(TAG, "[$reason] 拦截原车酷狗镜像帧抢占蓝牙焦点: ${candidate.title}")
                }
                return
            }

            // 2.6 若此前因某种时序让仅作蓝牙镜像且无原生词/封面的 KUGOU_NATIVE 暂居高位，蓝牙真实通道到达同名歌时允许夺回焦点
            val isBtReclaimingMirror = (candidate.source == MusicSource.BLUETOOTH &&
                current.source == MusicSource.KUGOU_NATIVE &&
                trackIdentityAnchor.matchesBluetoothMirror(candidate.title, current.title) &&
                current.nativeLyrics.isNullOrEmpty() &&
                current.nativeCoverUrl.isNullOrBlank())

            // 3. 正在发声/最近在播的音源防抢占：
            // 如果候选音源并未在播放 (candidate.isPlaying == false)，且来自另一个不同的应用包名 (如后台残留的暂停态蓝牙音源)，
            // 绝不能在当前主播放器 (如汽水音乐) 切歌缓冲的数百毫秒假暂停间隙被虚假抢占！
            // 仅当候选音源真实起播发声 (candidate.isPlaying == true) 时，才允许跨应用通道接管。
            if (!candidate.isPlaying && candidate.packageName != current.packageName && !isBtReclaimingMirror) {
                AppLogger.d(TAG, "[$reason] 候选音源未在播放，拒绝抢占当前音轨: ${current.title} (${current.packageName}) -> 候选: ${candidate.title} (${candidate.packageName})")
                return
            }

            // 4. 重复微小抖动过滤：同一音轨相同播放状态下，若进度微小抖动(<500ms)且原生词/封面未新到，避免高频轰炸 StateFlow 与日志
            if (current.title == candidate.title &&
                current.artist == candidate.artist &&
                current.isPlaying == candidate.isPlaying &&
                current.duration == candidate.duration &&
                current.packageName == candidate.packageName &&
                current.source == candidate.source &&
                current.nativeCoverUrl == candidate.nativeCoverUrl &&
                (current.nativeLyrics?.size ?: 0) == (candidate.nativeLyrics?.size ?: 0) &&
                kotlin.math.abs(current.position - candidate.position) < 500L
            ) {
                return
            }
        }

        val isNewTrack = (current?.title != candidate.title || current?.artist != candidate.artist)
        if (isNewTrack) {
            _liveNotificationLyric.value = null
        }

        val isSourceChanged = (current?.source != candidate.source || current?.packageName != candidate.packageName)
        val isStateChanged = (current?.isPlaying != candidate.isPlaying)
        val isSeekJump = current != null && kotlin.math.abs(candidate.position - current.position) > 3000L

        // 核心优化：仅在首次注入、切歌、音源通道切换、在播状态改变或手动拖动进度(Seek)时，才判定为真正的“仲裁与状态变更事件”
        val isRealArbitration = (current == null || isNewTrack || isSourceChanged || isStateChanged || isSeekJump)

        _currentTrack.value = candidate
        if (candidate.source == MusicSource.BLUETOOTH) {
            lastBluetoothTrack = candidate
            if (candidate.isPlaying) {
                btPausedOrSuppressed = false
            } else {
                isBtA2dpStreaming = false
                btPausedOrSuppressed = true
                lastBtPauseMs = android.os.SystemClock.elapsedRealtime()
            }
        } else if (candidate.isPlaying) {
            // 切换到其它本地/三方/酷狗播放器在播时，立即压制后台蓝牙残留状态，防止后续暂停时蓝牙反抢焦点
            isBtA2dpStreaming = false
            btPausedOrSuppressed = true
            lastBtPauseMs = android.os.SystemClock.elapsedRealtime()
            if (candidate.source == MusicSource.KUGOU_NATIVE || candidate.source == MusicSource.NOTIFICATION) {
                trackIdentityAnchor.reset()
            }
        }
        if (candidate.isPlaying) {
            lastAudioInactiveMs = 0L
        }
        lastDetectionSource = if (candidate.isPlaying) "$reason-Active" else "$reason-Paused"

        if (isRealArbitration) {
            AppLogger.i(TAG, "[$reason] 🎵 音源仲裁生效: title=${candidate.title}, artist=${candidate.artist}, isPlaying=${candidate.isPlaying}, pos=${candidate.position}, dur=${candidate.duration}, src=${candidate.source}, pkg=${candidate.packageName}")
        } else {
            // 平稳在播期间常规的秒级时间戳对齐，仅记录 Verbose Logcat，彻底消灭控制台与磁盘日志的高频刷屏
            AppLogger.v(TAG, "[$reason] 进度对齐: pos=${candidate.position}/${candidate.duration}")
        }
    }

    /**
     * 动态播放状态推导与切歌脏数据防护：
     * 1. 切歌瞬时防护：在新歌开始的前 2.5 秒内，如果收到接近上一首歌结束位置的残留脏进度，强制丢弃并归零，杜绝歌词进度条闪回。
     * 2. 动态播放推导：对于同一首歌，若检测到 pos 稳定正向递增 (增量在 250ms ~ 4000ms)，即使底层报 isPlaying=false 也强制修正为 true；
     *    反之若同一首歌 pos 停滞超过 2.8 秒，修正为 isPlaying=false。
     */
    private fun resolveDynamicStateAndPos(
        title: String,
        artist: String,
        rawPos: Long,
        rawIsPlaying: Boolean,
        source: MusicSource,
        packageName: String = ""
    ): Pair<Long, Boolean> {
        val now = android.os.SystemClock.elapsedRealtime()
        var pos = if (rawPos != PlaybackState.PLAYBACK_POSITION_UNKNOWN && rawPos >= 0L) rawPos else 0L

        // 1. 切歌检测与脏进度瞬移过滤（严格限定在同一播放器包名内部，绝不把别的暂停App进度当成当前App切歌脏进度）
        val isNewTrack = (title != trackedTitle || artist != trackedArtist ||
            (packageName.isNotBlank() && trackedPackageName.isNotBlank() && packageName != trackedPackageName))
        val isSamePackageSwitch = packageName.isBlank() || trackedPackageName.isBlank() || packageName == trackedPackageName
        if (isNewTrack) {
            if (trackedTitle.isNotBlank() && isSamePackageSwitch) {
                lastTrackEndPos = lastSamplePos.coerceAtLeast(0L)
                trackSwitchTime = now
            } else if (!isSamePackageSwitch) {
                // 跨播放器切换（如 汽水 -> 网易云 / 网易云 -> 蓝牙）不继承上一款App的进度历史，防止刚起播时被清零
                lastTrackEndPos = 0L
                trackSwitchTime = 0L
            }
            trackedTitle = title
            trackedArtist = artist
            if (packageName.isNotBlank()) trackedPackageName = packageName
            lastSamplePos = pos
            lastSampleTime = now
            lastPosAdvanceTime = now
            isDynamicPlayingConfirmed = null
        }

        // 新歌开始的前 2500ms 内，如果收到接近同款播放器上一首歌结尾的残留脏进度，强制丢弃并置零
        if (trackSwitchTime > 0L && now - trackSwitchTime <= 2500L && lastTrackEndPos > 5000L && isSamePackageSwitch) {
            if (kotlin.math.abs(pos - lastTrackEndPos) < 6000L || pos > lastTrackEndPos - 2000L) {
                AppLogger.d(TAG, "切歌脏进度拦截: 丢弃残留进度 $pos (上一首结束于 $lastTrackEndPos)")
                pos = 0L
            }
        }

        // 2. 基于同一首歌进度递增/停滞的动态状态判定
        val timeDelta = now - lastSampleTime
        val posDelta = pos - lastSamplePos
        var isBtStalledConfirmed = false

        if (!isNewTrack && pos > 0L) {
            if (posDelta < -1500L) {
                // 进度发生大幅回退（如单曲重播归零、用户拖动后退、或脏进度被真实进度纠偏）：
                // 立即刷新采样基准，防止 lastSamplePos 卡死在高位长达 3.5 秒导致持续误判暂停
                lastSamplePos = pos
                lastSampleTime = now
                lastPosAdvanceTime = now
                if (!rawIsPlaying) {
                    isDynamicPlayingConfirmed = false
                }
            } else if (timeDelta in 0..399) {
                // 多通道毫秒级回声窗口 (<400ms)：
                // 若进度明确向前推进 (>0)，记录最新进度并刷新推进时间戳；
                // 若 posDelta == 0（典型如 AVRCP 刚推进后 16ms 内 PlaybackState 携带同进度回声），保持原采样基准不动，绝不误判停滞
                if (posDelta > 0L) {
                    if (posDelta >= 100L) {
                        isDynamicPlayingConfirmed = true
                    }
                    lastPosAdvanceTime = now
                    lastSamplePos = pos
                    lastSampleTime = now
                } else if (posDelta in -1500L..-1L && source == MusicSource.BLUETOOTH && isDynamicPlayingConfirmed == true && lastSamplePos > 0L) {
                    // 另一蓝牙通道缓存进度略微滞后 (<1.5s) 时，对齐至当前最新已推进进度，防止歌词倒退回跳
                    pos = lastSamplePos
                } else if (posDelta == 0L && source == MusicSource.BLUETOOTH && lastSamplePos > 0L && now - lastPosAdvanceTime >= 2200L) {
                    isDynamicPlayingConfirmed = false
                    isBtA2dpStreaming = false
                    isBtStalledConfirmed = true
                }
            } else if (timeDelta in 400..3500) {
                if (posDelta in 250..4000) {
                    // 进度正在以真实物理速率稳定递增！确认正在播放
                    isDynamicPlayingConfirmed = true
                    lastPosAdvanceTime = now
                    lastSamplePos = pos
                    lastSampleTime = now
                } else if (posDelta == 0L) {
                    // 进度完全未推进
                    if (now - lastPosAdvanceTime >= 2000L || !rawIsPlaying) {
                        // 停滞时间超过 2 秒，或者底层明确指示暂停，确认暂停
                        isDynamicPlayingConfirmed = false
                        if (source == MusicSource.BLUETOOTH && lastSamplePos > 0L && now - lastPosAdvanceTime >= 2000L) {
                            isBtA2dpStreaming = false
                            isBtStalledConfirmed = true
                        }
                    }
                } else if (posDelta > 0) {
                    lastSamplePos = pos
                    lastSampleTime = now
                    lastPosAdvanceTime = now
                }
            } else if (timeDelta >= 3500) {
                if (posDelta > 0L) {
                    lastPosAdvanceTime = now
                    isDynamicPlayingConfirmed = true
                } else if (posDelta == 0L && lastSamplePos > 0L) {
                    isDynamicPlayingConfirmed = false
                    if (source == MusicSource.BLUETOOTH && now - lastPosAdvanceTime >= 2200L) {
                        isBtA2dpStreaming = false
                        isBtStalledConfirmed = true
                    }
                }
                lastSamplePos = pos
                lastSampleTime = now
            }
        } else if (isNewTrack) {
            lastSamplePos = pos
            lastSampleTime = now
            lastPosAdvanceTime = now
        }

        // 3. 动态状态最终仲裁 (严格遵循真实物理状态)：
        val finalPlaying = if (!rawIsPlaying) {
            // 底层指示未播放 (PAUSED / NOT_PLAYING / rawIsPlaying == false)
            if (source != MusicSource.BLUETOOTH) {
                // 非蓝牙源 (网易云音乐、汽水音乐、QQ音乐、酷狗等应用内 MediaSession)：
                // 底层回调 STATE_PAUSED/STOPPED 时为绝对真实暂停，立即确认暂停，0 延迟冻结歌词！
                isDynamicPlayingConfirmed = false
                false
            } else if (isDynamicPlayingConfirmed == true &&
                ((timeDelta in 400..3500 && posDelta in 250..4000) ||
                 (timeDelta < 400L && now - lastPosAdvanceTime < 1500L && posDelta >= -1500L))
            ) {
                // 兼容车载蓝牙 AVRCP 与多通道毫秒级回声：已确认持续播放且仍在推进窗内时保持播放，一旦停滞立即冻结
                true
            } else {
                isDynamicPlayingConfirmed = false
                false
            }
        } else {
            // 底层指示正在播放 (rawIsPlaying == true)
            if (isBtStalledConfirmed) {
                // 蓝牙在已有递增进度前提下停滞超过 2s（典型如静音按钮只暂停手机但未发 AVRCP PAUSED），强制收敛为暂停
                false
            } else if (isDynamicPlayingConfirmed == false) {
                // 虽报播放，但采样发现进度长期停滞不动：检测音频流是否仍在响；
                // 若此前已收敛为暂停态 (current?.isPlaying != true)，绝不再给陈旧 STATE_PLAYING 授予 3s 假复苏窗口
                val isAudioReallyActive = isBtA2dpStreaming || try { audioManager.isMusicActive } catch (_: Exception) { false }
                if (isAudioReallyActive) {
                    lastAudioInactiveMs = 0L
                    true
                } else if (source != MusicSource.BLUETOOTH) {
                    val wasPlaying = _currentTrack.value?.isPlaying == true
                    if (!wasPlaying) {
                        false
                    } else {
                        if (lastAudioInactiveMs == 0L) {
                            lastAudioInactiveMs = now
                        }
                        // 非蓝牙播放器正在播期间允许短暂 (<3s) 音频闪断不立刻判暂停
                        (now - lastAudioInactiveMs) < 3000L
                    }
                } else {
                    false
                }
            } else {
                true
            }
        }

        return Pair(pos, finalPlaying)
    }

    // ==========================================
    // 蓝牙广播接收器：直接捕获 AVRCP Controller / A2DP Sink 信号
    // ==========================================
    private val btMusicReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            intent ?: return
            val action = intent.action ?: return
            handleBluetoothBroadcast(action, intent)
        }
    }

    private fun handleBluetoothBroadcast(action: String, intent: Intent) {
        try {
            when (action) {
                ACTION_AVRCP_TRACK_EVENT -> {
                    handleAvrcpTrackEvent(intent)
                }
                ACTION_A2DP_SINK_PLAYING_STATE_CHANGED,
                ACTION_A2DP_PLAYING_STATE_CHANGED -> {
                    handleA2dpPlayingStateChanged(intent)
                }
                ACTION_A2DP_SINK_CONNECTION_STATE_CHANGED,
                ACTION_A2DP_CONNECTION_STATE_CHANGED,
                ACTION_AVRCP_CONNECTION_STATE_CHANGED,
                BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                    handleBtConnectionStateChanged(action, intent)
                }
                "com.android.music.metachanged",
                "com.android.music.playstatechanged",
                "com.android.music.playbackcomplete",
                "com.chinatsp.music.action.METADATA_CHANGED",
                "com.chinatsp.music.action.PLAY_STATE_CHANGED",
                "com.chinatsp.music.metachanged",
                "com.chinatsp.music.playstatechanged" -> {
                    handleGeneralMusicBroadcast(intent)
                }
                "com.media.radio",
                "com.media.tuner",
                "com.chinatsp.music.remote.local.radio",
                "com.chinatsp.music.remote.ol.radio" -> {
                    AppLogger.d(TAG, "捕获欧尚收音机/喜马拉雅电台激活广播: $action，排除电台并回退默认天气时钟")
                    updateCurrentTrack(null, "RadioActivated")
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "handleBluetoothBroadcast error: ${e.message}", e)
        }
    }

    /**
     * 处理 AVRCP Controller 核心 Track 事件 (包含 MediaMetadata 和 PlaybackState)
     */
    private fun handleAvrcpTrackEvent(intent: Intent) {
        try {
            val meta = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(EXTRA_AVRCP_METADATA, MediaMetadata::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra<MediaMetadata>(EXTRA_AVRCP_METADATA)
            }

            val pbState = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(EXTRA_AVRCP_PLAYBACK, PlaybackState::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra<PlaybackState>(EXTRA_AVRCP_PLAYBACK)
            }
            val songLen = intent.getLongExtra(EXTRA_AVRCP_SONGLEN, 0L)

            var title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE)
                ?: intent.getStringExtra("title")
                ?: intent.getStringExtra("track")
            var artist = meta?.getString(MediaMetadata.METADATA_KEY_ARTIST)
                ?: intent.getStringExtra("artist") ?: ""
            var album = meta?.getString(MediaMetadata.METADATA_KEY_ALBUM)
                ?: intent.getStringExtra("album") ?: ""
            var duration = meta?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
            if (duration <= 0L && songLen > 0L) {
                duration = songLen
            }
            if (duration <= 0L) {
                duration = intent.getLongExtra("duration", 0L)
            }

            // 如果本事件只携带了播放状态变更(pbState)，未重新下发 metadata，则复用上一次记录的歌曲信息
            if (title.isNullOrBlank() && lastBluetoothTrack != null) {
                title = lastBluetoothTrack?.title
                if (artist.isBlank()) artist = lastBluetoothTrack?.artist ?: ""
                if (album.isBlank()) album = lastBluetoothTrack?.album ?: ""
                if (duration <= 0L) duration = lastBluetoothTrack?.duration ?: 0L
            }

            if (title.isNullOrBlank()) {
                AppLogger.d(TAG, "AVRCP TRACK_EVENT: title is empty, state=${pbState?.state}")
                return
            }

            val stateCode = pbState?.state ?: -1
            val rawPos = pbState?.position ?: intent.getLongExtra("position", PlaybackState.PLAYBACK_POSITION_UNKNOWN)
            val current = _currentTrack.value

            // NforeBluetooth AVRCP TRACK_EVENT 底层实现中，mPlayStatus==2 为 PLAYING，3 为 PAUSED
            // 注意不要与标准 PlaybackState.STATE_PAUSED(2) 混用；且暂停前需交由 resolveDynamicStateAndPos 仲裁
            val isExplicitPaused = (stateCode == 3 ||
                stateCode == PlaybackState.STATE_STOPPED ||
                stateCode == PlaybackState.STATE_NONE ||
                stateCode == PlaybackState.STATE_ERROR)
            if (!isExplicitPaused && stateCode == 2) {
                isBtA2dpStreaming = true
            }

            val rawIsPlaying = if (isExplicitPaused) {
                false
            } else {
                isBtA2dpStreaming || stateCode == 2
            }

            // 前置避让：若当前已有其它本地/三方播放器正在发声且 A2DP 未激活，后台残留蓝牙心跳直接让位，绝不污染当前音轨的动态进度机
            val otherSongPlaying = current != null && current.isPlaying &&
                current.source != MusicSource.BLUETOOTH &&
                (current.title != title || current.artist != artist)
            if (otherSongPlaying && !isBtA2dpStreaming && (!rawIsPlaying || stateCode != 2)) {
                AppLogger.d(TAG, "AVRCP 后台曲目心跳让位: 当前正在播放 ${current?.title} (${current?.packageName})")
                return
            }

            // 蓝牙歌词占坑标题防护与真实曲目身份锚定
            val resolution = trackIdentityAnchor.resolve(
                rawTitle = title,
                rawArtist = artist,
                durationMs = duration,
                positionMs = rawPos,
                mediaId = "",
                source = MusicSource.BLUETOOTH,
                packageName = "com.android.bluetooth"
            )
            val resolvedTitle = resolution.title
            val resolvedArtist = resolution.artist

            val initialPos = if (rawPos != PlaybackState.PLAYBACK_POSITION_UNKNOWN && rawPos > 0L) {
                rawPos
            } else if (current != null && current.title == resolvedTitle && current.position > 0L) {
                current.position
            } else {
                0L
            }

            // 基于进度递增/停滞的动态状态判定与切歌脏进度拦截
            val (resolvedPos, resolvedPlaying) = resolveDynamicStateAndPos(
                title = resolvedTitle,
                artist = resolvedArtist,
                rawPos = initialPos,
                rawIsPlaying = rawIsPlaying,
                source = MusicSource.BLUETOOTH,
                packageName = "com.android.bluetooth"
            )

            if (!resolvedPlaying) {
                isBtA2dpStreaming = false
                btPausedOrSuppressed = true
                lastBtPauseMs = android.os.SystemClock.elapsedRealtime()
            } else {
                if (otherSongPlaying && !isBtA2dpStreaming) {
                    AppLogger.d(TAG, "AVRCP 后台曲目心跳让位: 当前正在播放 ${current?.title} (${current?.packageName})")
                    return
                }
                btPausedOrSuppressed = false
            }

            val track = CurrentTrack(
                title = resolvedTitle,
                artist = resolvedArtist,
                album = album,
                duration = duration,
                position = resolvedPos,
                source = MusicSource.BLUETOOTH,
                packageName = "com.android.bluetooth",
                isPlaying = resolvedPlaying
            )
            updateCurrentTrack(track, "Bluetooth-AVRCP")
            dispatchLiveTitleLyricIfNeeded(resolution, "com.android.bluetooth")
            AppLogger.d(TAG, "AVRCP track resolved: title=$resolvedTitle (raw=$title), artist=$resolvedArtist, isPlaying=$resolvedPlaying (raw=$rawIsPlaying), pos=$resolvedPos, dur=$duration, liveLyric=${resolution.liveLyricText != null}")
        } catch (e: Exception) {
            Log.w(TAG, "handleAvrcpTrackEvent failed: ${e.message}", e)
        }
    }

    /**
     * 处理 A2DP Sink 音频流播放状态变化 (STATE_PLAYING = 10, STATE_NOT_PLAYING = 11)
     */
    private fun handleA2dpPlayingStateChanged(intent: Intent) {
        try {
            val state = intent.getIntExtra("android.bluetooth.profile.extra.STATE", -1)
            val isPlaying = (state == BT_STATE_PLAYING)
            isBtA2dpStreaming = isPlaying
            if (isPlaying) {
                btPausedOrSuppressed = false
            } else {
                btPausedOrSuppressed = true
                lastBtPauseMs = android.os.SystemClock.elapsedRealtime()
                isDynamicPlayingConfirmed = false
            }
            AppLogger.d(TAG, "A2DP playing state changed: state=$state, isPlaying=$isPlaying")

            val current = _currentTrack.value
            if (current != null && (current.source == MusicSource.BLUETOOTH || current.packageName.contains("bluetooth"))) {
                updateCurrentTrack(current.copy(isPlaying = isPlaying), if (isPlaying) "Bluetooth-A2DP-Active" else "Bluetooth-A2DP-Paused")
            } else if (isPlaying && lastBluetoothTrack != null) {
                updateCurrentTrack(lastBluetoothTrack?.copy(isPlaying = true), "Bluetooth-A2DP-Resumed")
            }

            if (isPlaying) {
                forceRefresh()
            }
        } catch (e: Exception) {
            Log.w(TAG, "handleA2dpPlayingStateChanged error: ${e.message}", e)
        }
    }

    /**
     * 处理蓝牙设备断开
     */
    private fun handleBtConnectionStateChanged(action: String, intent: Intent) {
        try {
            val state = intent.getIntExtra("android.bluetooth.profile.extra.STATE", -1)
            val isDisconnected = (state == BT_PROFILE_STATE_DISCONNECTED) || (action == BluetoothDevice.ACTION_ACL_DISCONNECTED)
            if (isDisconnected) {
                isBtA2dpStreaming = false
                AppLogger.d(TAG, "Bluetooth disconnected: action=$action, state=$state")
                val current = _currentTrack.value
                if (current != null && (current.source == MusicSource.BLUETOOTH || current.packageName.contains("bluetooth"))) {
                    _currentTrack.value = null
                    _liveNotificationLyric.value = null
                    lastBluetoothTrack = null
                    trackIdentityAnchor.reset()
                    lastDetectionSource = "Bluetooth-Disconnected"
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "handleBtConnectionStateChanged error: ${e.message}", e)
        }
    }

    /**
     * 处理系统通用或长安车机定制音乐广播兜底 (com.android.music / com.chinatsp.music)
     */
    private fun handleGeneralMusicBroadcast(intent: Intent) {
        try {
            val extras = intent.extras
            val title = intent.getStringExtra("track")
                ?: intent.getStringExtra("title")
                ?: intent.getStringExtra("song")
                ?: extras?.getCharSequence("track")?.toString()
                ?: extras?.getCharSequence("title")?.toString()
                ?: return

            val artist = intent.getStringExtra("artist")
                ?: extras?.getCharSequence("artist")?.toString()
                ?: ""
            val album = intent.getStringExtra("album")
                ?: extras?.getCharSequence("album")?.toString()
                ?: ""

            val durObj = extras?.get("duration")
            val duration = when (durObj) {
                is Number -> durObj.toLong()
                is String -> durObj.toLongOrNull() ?: 0L
                else -> 0L
            }

            val posObj = extras?.get("position")
            val rawPosition = when (posObj) {
                is Number -> posObj.toLong()
                is String -> posObj.toLongOrNull() ?: PlaybackState.PLAYBACK_POSITION_UNKNOWN
                else -> PlaybackState.PLAYBACK_POSITION_UNKNOWN
            }

            val playingObj = extras?.get("playing")
            val isPlayingIntent = when (playingObj) {
                is Boolean -> playingObj
                is Number -> playingObj.toInt() == 1
                is String -> playingObj.equals("true", ignoreCase = true) || playingObj == "1"
                else -> false
            }
            val isPlaying = isPlayingIntent

            val pkg = intent.getStringExtra("package") ?: "system.media.broadcast"
            if (isBlacklistedPackage(pkg) || isInvalidPlaceholderTrack(title, artist)) {
                return
            }

            // 前置避让：非当前活跃包名的暂停广播直接忽略，防止后台残留广播污染 resolveDynamicStateAndPos 状态机
            val current = _currentTrack.value
            if (!isPlaying && current != null && pkg != current.packageName) {
                return
            }

            val resolution = trackIdentityAnchor.resolve(
                rawTitle = title,
                rawArtist = artist,
                durationMs = duration,
                positionMs = rawPosition,
                mediaId = "",
                source = MusicSource.BROADCAST,
                packageName = pkg
            )

            val (resolvedPos, resolvedPlaying) = resolveDynamicStateAndPos(
                title = resolution.title,
                artist = resolution.artist,
                rawPos = rawPosition.coerceAtLeast(0L),
                rawIsPlaying = isPlaying,
                source = MusicSource.BROADCAST,
                packageName = pkg
            )

            val track = CurrentTrack(
                title = resolution.title,
                artist = resolution.artist,
                album = album,
                duration = duration,
                position = resolvedPos,
                source = MusicSource.BROADCAST,
                packageName = pkg,
                isPlaying = resolvedPlaying
            )

            updateCurrentTrack(track, "Broadcast($pkg)")
            dispatchLiveTitleLyricIfNeeded(resolution, pkg)
        } catch (e: Exception) {
            Log.w(TAG, "handleGeneralMusicBroadcast error: ${e.message}", e)
        }
    }

    private fun registerBluetoothReceiver() {
        if (isBtReceiverRegistered) return
        try {
            val filter = IntentFilter().apply {
                // 原生 / 车载 A2DP Sink 与 AVRCP 广播
                addAction(ACTION_AVRCP_TRACK_EVENT)
                addAction(ACTION_AVRCP_CONNECTION_STATE_CHANGED)
                addAction(ACTION_A2DP_SINK_PLAYING_STATE_CHANGED)
                addAction(ACTION_A2DP_SINK_CONNECTION_STATE_CHANGED)
                addAction(ACTION_A2DP_PLAYING_STATE_CHANGED)
                addAction(ACTION_A2DP_CONNECTION_STATE_CHANGED)
                addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)

                // 通用与车机定制音乐广播
                addAction("com.android.music.metachanged")
                addAction("com.android.music.playstatechanged")
                addAction("com.android.music.playbackcomplete")
                addAction("com.chinatsp.music.action.METADATA_CHANGED")
                addAction("com.chinatsp.music.action.PLAY_STATE_CHANGED")
                addAction("com.chinatsp.music.metachanged")
                addAction("com.chinatsp.music.playstatechanged")

                // 欧尚收音机与喜马拉雅电台广播 (捕获后主动回退默认天气时钟)
                addAction("com.media.radio")
                addAction("com.media.tuner")
                addAction("com.chinatsp.music.remote.local.radio")
                addAction("com.chinatsp.music.remote.ol.radio")
            }
            ContextCompat.registerReceiver(
                context,
                btMusicReceiver,
                filter,
                ContextCompat.RECEIVER_EXPORTED
            )
            isBtReceiverRegistered = true
            AppLogger.d(TAG, "Bluetooth music broadcast receiver registered OK")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to register Bluetooth receiver: ${e.message}", e)
        }
    }

    private fun unregisterBluetoothReceiver() {
        if (!isBtReceiverRegistered) return
        try {
            context.unregisterReceiver(btMusicReceiver)
            isBtReceiverRegistered = false
            AppLogger.d(TAG, "Bluetooth music broadcast receiver unregistered")
        } catch (_: Exception) {}
    }

    /**
     * 连接车载 A2dpMediaBrowserService 以唤醒并直接绑定 com.android.bluetooth MediaSession
     */
    private fun connectA2dpMediaBrowser() {
        try {
            if (a2dpMediaBrowser != null && a2dpMediaBrowser?.isConnected == true) return
            val component = ComponentName(
                "com.android.bluetooth",
                "com.android.bluetooth.a2dpsink.mbs.A2dpMediaBrowserService"
            )
            a2dpMediaBrowser = MediaBrowser(
                context,
                component,
                object : MediaBrowser.ConnectionCallback() {
                    override fun onConnected() {
                        try {
                            val token = a2dpMediaBrowser?.sessionToken ?: return
                            AppLogger.d(TAG, "A2dpMediaBrowser connected OK! token=$token")
                            val controller = MediaController(context, token)
                            val callback = createMediaCallback(controller)
                            registerControllerCallback(controller, callback)
                            activeControllers[controller.packageName] = controller
                            activeCallbacks[controller.packageName] = callback
                            controller.metadata?.let { md ->
                                onMetadataFrom(controller, md)
                            }
                        } catch (e: Exception) {
                            AppLogger.d(TAG, "A2dpMediaBrowser onConnected controller error: ${e.message}")
                        }
                    }

                    override fun onConnectionSuspended() {
                        AppLogger.d(TAG, "A2dpMediaBrowser connection suspended")
                    }

                    override fun onConnectionFailed() {
                        AppLogger.d(TAG, "A2dpMediaBrowser connection failed (service may not be enabled on this device)")
                    }
                },
                null
            )
            a2dpMediaBrowser?.connect()
            AppLogger.d(TAG, "A2dpMediaBrowser connect() initiated")
        } catch (e: Exception) {
            AppLogger.d(TAG, "connectA2dpMediaBrowser error: ${e.message}")
        }
    }

    private fun disconnectA2dpMediaBrowser() {
        try {
            a2dpMediaBrowser?.disconnect()
            a2dpMediaBrowser = null
        } catch (_: Exception) {}
    }

    // ==========================================
    // MediaSession 监听与解析逻辑
    // ==========================================

    private val sessionCallback = object : MediaSessionManager.OnActiveSessionsChangedListener {
        override fun onActiveSessionsChanged(controllers: MutableList<MediaController>?) {
            controllers ?: return
            AppLogger.d(TAG, "onActiveSessionsChanged: ${controllers.size} sessions")
            try {
                val currentPkgs = controllers.mapNotNull { c ->
                    try { c.packageName } catch (_: Exception) { null }
                }.toSet()

                // 清理已退出的 session
                activeControllers.keys.toList().forEach { pkg ->
                    if (pkg !in currentPkgs) {
                        activeControllers[pkg]?.let { controller ->
                            activeCallbacks[pkg]?.let { cb ->
                                try { controller.unregisterCallback(cb) } catch (_: Exception) {}
                            }
                        }
                        activeControllers.remove(pkg)
                        activeCallbacks.remove(pkg)
                    }
                }

                // 注册新 session
                controllers.forEach { controller ->
                    val pkg = try { controller.packageName } catch (_: Exception) { return@forEach }
                    if (!activeControllers.containsKey(pkg)) {
                        AppLogger.d(TAG, "New media session: $pkg")
                        val callback = createMediaCallback(controller)
                        registerControllerCallback(controller, callback)
                        activeControllers[pkg] = controller
                        activeCallbacks[pkg] = callback
                    }
                }

                extractBestTrack(controllers)
            } catch (e: Exception) {
                Log.w(TAG, "onActiveSessionsChanged error: ${e.message}", e)
            }
        }
    }

    private fun extractBestTrack(controllers: List<MediaController>) {
        val isMusicActive = try { audioManager.isMusicActive } catch (_: Exception) { false }

        if (controllers.isEmpty()) {
            if (!isMusicActive) {
                _currentTrack.value = null
            } else if (isBtA2dpStreaming && lastBluetoothTrack != null) {
                // 无 MediaSession 但底层蓝牙音频流真实推流中，且有历史记录的蓝牙音轨，保持播放
                _currentTrack.value = lastBluetoothTrack?.copy(isPlaying = true)
                lastDetectionSource = "Bluetooth-AudioManagerFallback"
            }
            return
        }

        // 综合评分选出最佳 Controller
        val best = controllers.maxByOrNull { c -> scoreController(c) } ?: controllers.first()
        val bestState = best.playbackState
        val pkg = try { best.packageName } catch (_: Exception) { "unknown" }
        val isBt = pkg.contains("bluetooth")
        val current = _currentTrack.value

        if (isMusicActive || isBtA2dpStreaming) {
            lastAudioInactiveMs = 0L
        }

        val isBestPlaying = if (isBt) {
            isBluetoothPlaying(bestState)
        } else {
            bestState != null && (bestState.state == PlaybackState.STATE_PLAYING || bestState.state == PlaybackState.STATE_BUFFERING)
        }

        val isBestPaused = if (isBt) {
            !isBestPlaying && (isBluetoothExplicitPaused(bestState) || (btPausedOrSuppressed && current?.source == MusicSource.BLUETOOTH))
        } else {
            bestState?.state == PlaybackState.STATE_PAUSED
        }

        if (isBestPlaying || isBestPaused) {
            // 保护原车酷狗 AIDL 专线：在 KUGOU_NATIVE 活跃且已绑定时，不被其自身的滞后 MediaSession 覆盖降级
            if (current != null &&
                current.source == MusicSource.KUGOU_NATIVE &&
                current.isPlaying &&
                pkg == KuGouNativeClient.KUGOU_PACKAGE &&
                kuGouClient.isBound
            ) {
                verifyKuGouSyncIfNeeded(current)
                return
            }
            // 前置避让：如果选出的最佳会话并未在播且属于另一款播放器，绝不能调用 buildTrack 污染当前活跃音轨的状态机
            if (!isBestPlaying && current != null && pkg != current.packageName) {
                if (current.isPlaying) {
                    // 当前正在播放的音源仍在播，直接交由下方的存活与静默检验处理
                } else {
                    // 双方都处于暂停态：维持当前主音轨，不被后台暂停 App 抢跑
                    return
                }
            } else {
                best.metadata?.let { metadata ->
                    val title = metadata.getString(MediaMetadata.METADATA_KEY_TITLE)
                    if (!title.isNullOrBlank()) {
                        val appName = getAppDisplayName(pkg)
                        val (track, resolution) = buildTrackWithResolution(best, metadata, bestState)
                        updateCurrentTrack(track, "MediaSession($appName)")
                        dispatchLiveTitleLyricIfNeeded(resolution, pkg)
                        return
                    }
                }
            }
        }

        // 若选出的控制器无 metadata 但当前音源仍在播放，保持当前状态避免抖动清空；
        // 但若原在播媒体会话已退出/停播，或系统音频流持续静默停滞，必须收敛为暂停状态以免卡死在歌词页
        if (current != null && current.isPlaying) {
            if (current.source == MusicSource.KUGOU_NATIVE) {
                verifyKuGouSyncIfNeeded(current)
                return
            }
            val currentSessionAlive = current.packageName.isNotBlank() && controllers.any {
                try { it.packageName == current.packageName } catch (_: Exception) { false }
            }
            if (current.source == MusicSource.MEDIA_SESSION && !currentSessionAlive && !isMusicActive) {
                AppLogger.i(TAG, "🎵 检测到原在播媒体会话已退出 (${current.packageName}) 且音频停播，自动收敛为暂停状态")
                _currentTrack.value = current.copy(isPlaying = false)
                lastDetectionSource = "MediaSession-Exited"
                return
            }
            if (!isMusicActive && current.source != MusicSource.BLUETOOTH) {
                val ctrl = controllers.firstOrNull {
                    try { it.packageName == current.packageName } catch (_: Exception) { false }
                }
                val st = ctrl?.playbackState?.state
                if (st == PlaybackState.STATE_STOPPED || st == PlaybackState.STATE_NONE || st == PlaybackState.STATE_ERROR) {
                    _currentTrack.value = current.copy(isPlaying = false)
                    lastDetectionSource = "MediaSession-Stopped"
                    return
                }
                val now = android.os.SystemClock.elapsedRealtime()
                val inactiveThreshold = if (st == PlaybackState.STATE_PLAYING || st == PlaybackState.STATE_BUFFERING) 3000L else 1500L
                if (lastAudioInactiveMs == 0L) {
                    lastAudioInactiveMs = now
                } else if (now - lastAudioInactiveMs >= inactiveThreshold && now - lastPosAdvanceTime >= 1500L) {
                    AppLogger.i(TAG, "🎵 检测到三方播放器(${current.packageName})音频流静默且进度停滞(${now - lastAudioInactiveMs}ms)，自动收敛为暂停状态")
                    _currentTrack.value = current.copy(isPlaying = false)
                    lastDetectionSource = "MediaSession-AudioInactive"
                    return
                }
            }
            return
        }

        // 蓝牙音轨兜底：仅当蓝牙音频流确实在推流发声且未被暂停压制时才兜底恢复
        if (isBtA2dpStreaming && !btPausedOrSuppressed && lastBluetoothTrack != null) {
            updateCurrentTrack(lastBluetoothTrack?.copy(isPlaying = true), "Bluetooth-Broadcast")
            return
        }

        _currentTrack.value = null
    }

    private fun buildTrackWithResolution(
        controller: MediaController,
        metadata: MediaMetadata,
        state: PlaybackState?,
        checkPreempt: Boolean = false
    ): Pair<CurrentTrack, TrackIdentityResolution>? {
        val rawTitle = metadata.getString(MediaMetadata.METADATA_KEY_TITLE) ?: ""
        if (checkPreempt && rawTitle.isEmpty()) return null

        val rawArtist = metadata.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: ""
        val album = metadata.getString(MediaMetadata.METADATA_KEY_ALBUM) ?: ""
        val duration = metadata.getLong(MediaMetadata.METADATA_KEY_DURATION)
        val mediaId = (metadata.getString(MediaMetadata.METADATA_KEY_MEDIA_ID)
            ?: metadata.getString(MediaMetadata.METADATA_KEY_MEDIA_URI)
            ?: metadata.description?.mediaId
            ?: metadata.description?.mediaUri?.toString()
            ?: try { controller.extras?.getString("media_id") ?: controller.extras?.getString("track_id") } catch (_: Exception) { null }
            ?: "").trim()
        val pkg = try { controller.packageName } catch (_: Exception) { if (checkPreempt) "unknown" else "" }
        val wholeLyrics = metadata.getString("android.honor.media.metadata.LYRICS_WHOLE")
            ?: metadata.getString("hicar.media.metadata.LYRICS")
            ?: metadata.getString("android.media.metadata.LYRICS")
            ?: metadata.getString("android.media.metadata.EXTRA_LYRICS")
        val nativeLyrics = if (!wholeLyrics.isNullOrBlank()) {
            val parsed = com.carlyrics.lyrics.LyricsApiManager.parseLrcText(wholeLyrics)
            if (parsed.isNotEmpty()) {
                Log.i(TAG, "从播放器($pkg) 成功捕获原生透传整首歌词! 行数: ${parsed.size}")
                parsed
            } else null
        } else null

        val isBt = pkg.contains("bluetooth")
        val isPlaying = if (isBt) {
            isBluetoothPlaying(state)
        } else {
            state?.state == PlaybackState.STATE_PLAYING || state?.state == PlaybackState.STATE_BUFFERING
        }

        val rawPos = state?.position ?: PlaybackState.PLAYBACK_POSITION_UNKNOWN
        val current = _currentTrack.value
        if (checkPreempt) {
            val isSameBtMirror = (isBt && current != null && current.source == MusicSource.KUGOU_NATIVE &&
                trackIdentityAnchor.matchesBluetoothMirror(rawTitle, current.title) &&
                current.nativeLyrics.isNullOrEmpty() && current.nativeCoverUrl.isNullOrBlank())
            if (!isPlaying && current != null && pkg != current.packageName && !isBt && !isSameBtMirror) {
                // 后台暂停音轨不得重置当前活跃音轨的动态进度跟踪状态
                return null
            }
            if (!isPlaying && isBt && current != null && current.isPlaying &&
                current.source != MusicSource.BLUETOOTH && !isBtA2dpStreaming && !isSameBtMirror
            ) {
                return null
            }
        }

        val source = if (isBt) MusicSource.BLUETOOTH else MusicSource.MEDIA_SESSION
        val resolution = trackIdentityAnchor.resolve(
            rawTitle = rawTitle,
            rawArtist = rawArtist,
            durationMs = duration,
            positionMs = rawPos,
            mediaId = mediaId,
            source = source,
            packageName = pkg,
            hasNativeLyrics = !nativeLyrics.isNullOrEmpty()
        )
        val title = resolution.title
        val artist = resolution.artist

        val position = if (rawPos != PlaybackState.PLAYBACK_POSITION_UNKNOWN && rawPos > 0L) {
            rawPos
        } else if (current != null && current.title == title && current.position > 0L) {
            current.position
        } else {
            0L
        }

        val (resolvedPos, resolvedPlaying) = resolveDynamicStateAndPos(
            title = title,
            artist = artist,
            rawPos = position,
            rawIsPlaying = isPlaying,
            source = source,
            packageName = pkg
        )

        // 不直接使用未上屏显示的 MediaMetadata 位图抢锁氛围灯取色，避免陈旧缩略图/应用图标与实际展示封面不一致
        val artUri = try {
            metadata.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI)
                ?: metadata.getString(MediaMetadata.METADATA_KEY_ART_URI)
        } catch (_: Exception) { null }

        val track = CurrentTrack(
            title = title,
            artist = artist,
            album = album,
            duration = duration,
            position = resolvedPos,
            source = source,
            packageName = pkg,
            isPlaying = resolvedPlaying,
            mediaId = mediaId,
            nativeLyrics = nativeLyrics,
            nativeCoverUrl = artUri ?: if (current != null && current.title == title && current.artist == artist) current.nativeCoverUrl else null
        )
        if (!checkPreempt && isBt) {
            lastBluetoothTrack = track
        }
        return Pair(track, resolution)
    }

    private fun buildTrackWithResolution(
        controller: MediaController,
        metadata: MediaMetadata,
        state: PlaybackState?
    ): Pair<CurrentTrack, TrackIdentityResolution> {
        return buildTrackWithResolution(controller, metadata, state, checkPreempt = false)!!
    }

    /**
     * metadata 更新回调
     */
    private fun onMetadataFrom(controller: MediaController, metadata: MediaMetadata) {
        try {
            val (track, resolution) = buildTrackWithResolution(
                controller = controller,
                metadata = metadata,
                state = controller.playbackState,
                checkPreempt = true
            ) ?: return
            val pkg = track.packageName.ifBlank { "unknown" }
            val appName = getAppDisplayName(pkg)
            updateCurrentTrack(track, "MediaSession($appName)")
            dispatchLiveTitleLyricIfNeeded(resolution, pkg)
        } catch (e: Exception) {
            Log.w(TAG, "onMetadataFrom error: ${e.message}", e)
        }
    }

    /**
     * 换播放器起播仲裁：判断新切入的 MediaController 是否有权抢占当前正在播放的音轨。
     * 核心原则：当用户打开网易云/酷狗/汽水播放第一首歌 (pos 往往为 0) 时，旧播放器可能在等待音频焦点回调延迟暂停，
     * 不能因为旧播放器 pos > 0 或带粘性加分而把新播放器的第一首歌直接丢弃！
     */
    private fun canPreemptCurrentPlaying(controller: MediaController, current: CurrentTrack): Boolean {
        val pkg = try { controller.packageName } catch (_: Exception) { "" }
        val isBt = pkg.contains("bluetooth")
        val state = try { controller.playbackState } catch (_: Exception) { null }
        val incomingPlaying = if (isBt) {
            isBluetoothPlaying(state)
        } else {
            state != null && (state.state == PlaybackState.STATE_PLAYING || state.state == PlaybackState.STATE_BUFFERING)
        }
        if (!incomingPlaying) return false

        // 若新来的是非蓝牙正规播放器且正在发声/缓冲：
        if (!isBt) {
            if (current.source == MusicSource.BLUETOOTH && btPausedOrSuppressed) return true
            val currentCtrl = activeControllers[current.packageName] ?: return true
            val currentState = try { currentCtrl.playbackState } catch (_: Exception) { null }
            val currentPlaying = if (current.source == MusicSource.BLUETOOTH) {
                isBluetoothPlaying(currentState)
            } else {
                currentState != null && (currentState.state == PlaybackState.STATE_PLAYING || currentState.state == PlaybackState.STATE_BUFFERING)
            }
            if (!currentPlaying) return true
            val incomingTime = state?.lastPositionUpdateTime ?: 0L
            val currentTime = currentState?.lastPositionUpdateTime ?: 0L
            if (incomingTime > 0L && incomingTime >= currentTime) return true
            return scoreController(controller) > scoreController(currentCtrl)
        }

        // 若新来的是蓝牙：只有蓝牙确实正在输出或积分严格反超时才允许接管
        val currentCtrl = activeControllers[current.packageName] ?: return isBtA2dpStreaming || isDynamicPlayingConfirmed == true
        return scoreController(controller) > scoreController(currentCtrl)
    }

    private fun findOtherActiveController(excludedPkg: String): MediaController? {
        return activeControllers.values.firstOrNull { c ->
            val cp = try { c.packageName } catch (_: Exception) { "" }
            if (cp == excludedPkg) return@firstOrNull false
            val cBt = cp.contains("bluetooth")
            if (cBt) isBluetoothPlaying(c.playbackState)
            else (c.playbackState?.state == PlaybackState.STATE_PLAYING || c.playbackState?.state == PlaybackState.STATE_BUFFERING)
        }
    }

    private fun createMediaCallback(controller: MediaController): MediaController.Callback {
        return object : MediaController.Callback() {
            override fun onSessionDestroyed() {
                try {
                    val pkg = try { controller.packageName } catch (_: Exception) { "" }
                    if (pkg.isNotBlank() && _currentTrack.value?.packageName == pkg) {
                        _currentTrack.value = null
                    }
                } catch (_: Exception) {}
            }

            override fun onMetadataChanged(metadata: MediaMetadata?) {
                try {
                    metadata ?: return
                    val pkg = try { controller.packageName } catch (_: Exception) { "" }
                    val current = _currentTrack.value
                    if (current != null &&
                        current.source == MusicSource.KUGOU_NATIVE &&
                        current.isPlaying &&
                        pkg == KuGouNativeClient.KUGOU_PACKAGE &&
                        kuGouClient.isBound
                    ) {
                        return
                    }

                    // 多播放器防抢占锁：如果当前已有正在播放的音源，且来自于另一个包名
                    if (current != null && current.isPlaying && current.packageName != pkg) {
                        if (!canPreemptCurrentPlaying(controller, current)) {
                            return
                        }
                    }

                    onMetadataFrom(controller, metadata)
                } catch (e: Exception) {
                    Log.w(TAG, "onMetadataChanged error: ${e.message}", e)
                }
            }

            override fun onPlaybackStateChanged(state: PlaybackState?) {
                try {
                    state ?: return
                    val stateCode = state.state
                    val pkg = try { controller.packageName } catch (_: Exception) { "" }
                    val isBt = pkg.contains("bluetooth")
                    val current = _currentTrack.value
                    if (current != null &&
                        current.source == MusicSource.KUGOU_NATIVE &&
                        current.isPlaying &&
                        pkg == KuGouNativeClient.KUGOU_PACKAGE &&
                        kuGouClient.isBound
                    ) {
                        return
                    }

                    val nowMs = android.os.SystemClock.elapsedRealtime()
                    // 标准 MediaController PlaybackState 中：STATE_PLAYING == 3, STATE_PAUSED == 2
                    val isBtExplicitPaused = isBt && (stateCode == PlaybackState.STATE_PAUSED)
                    val statePos = state.position
                    val isBtPosActuallyMovingOrFresh = (statePos != PlaybackState.PLAYBACK_POSITION_UNKNOWN &&
                        (statePos > lastSamplePos || lastSamplePos <= 0L))
                    if (isBt && stateCode == PlaybackState.STATE_PLAYING) {
                        if (nowMs - lastBtPauseMs > 800L && isBtPosActuallyMovingOrFresh) {
                            isBtA2dpStreaming = true
                            btPausedOrSuppressed = false
                        }
                    }

                    // 如果明确处于 STOPPED / NONE / ERROR 状态
                    if (stateCode == PlaybackState.STATE_STOPPED || stateCode == PlaybackState.STATE_NONE || stateCode == PlaybackState.STATE_ERROR) {
                        // 蓝牙特性：切歌时可能短暂下发 NONE/STOPPED，但若底层蓝牙音频流仍在真实推流发声，暂不彻底清空
                        if (isBt && isBtA2dpStreaming && !btPausedOrSuppressed) {
                            return
                        }
                        if (isBt) {
                            isBtA2dpStreaming = false
                            btPausedOrSuppressed = true
                            lastBtPauseMs = nowMs
                        }
                        if (current != null && current.packageName == pkg) {
                            val otherPlaying = findOtherActiveController(pkg)
                            if (otherPlaying != null) {
                                extractBestTrack(activeControllers.values.toList())
                            } else {
                                _currentTrack.value = null
                            }
                        }
                        return
                    }

                    val isNowPlaying = if (isBt) {
                        !isBtExplicitPaused && (isBtA2dpStreaming || (!btPausedOrSuppressed && stateCode == PlaybackState.STATE_PLAYING))
                    } else {
                        (stateCode == PlaybackState.STATE_PLAYING || stateCode == PlaybackState.STATE_BUFFERING)
                    }

                    // 多播放器防抢占锁：当已有音源正在播放且来自另一个包名
                    if (current != null && current.isPlaying && current.packageName != pkg) {
                        if (!isNowPlaying) return
                        if (!canPreemptCurrentPlaying(controller, current)) {
                            return
                        }
                    }

                    val rawPosition = state.position
                    val validPosition = if (rawPosition != PlaybackState.PLAYBACK_POSITION_UNKNOWN) rawPosition else 0L

                    if (current != null && current.packageName == pkg) {
                        val targetPos = if (validPosition > 0L) {
                            validPosition
                        } else if (current.position > 2000L) {
                            current.position
                        } else {
                            validPosition
                        }
                        val (resolvedPos, resolvedPlaying) = resolveDynamicStateAndPos(
                            title = current.title,
                            artist = current.artist,
                            rawPos = targetPos,
                            rawIsPlaying = isNowPlaying,
                            source = current.source,
                            packageName = pkg
                        )
                        if (!resolvedPlaying && isBt) {
                            isBtA2dpStreaming = false
                            btPausedOrSuppressed = true
                            lastBtPauseMs = android.os.SystemClock.elapsedRealtime()
                        } else if (resolvedPlaying && isBt) {
                            btPausedOrSuppressed = false
                        }
                        val updated = current.copy(
                            position = resolvedPos,
                            isPlaying = resolvedPlaying
                        )
                        updateCurrentTrack(updated, "PlaybackState(${getAppDisplayName(pkg)})")
                        // 若旧播放器刚刚暂停，立即检查是否已有另一款切换过来的播放器正在发声，立刻接管避免等待 2s 轮询
                        if (!resolvedPlaying) {
                            val otherPlaying = findOtherActiveController(pkg)
                            if (otherPlaying != null) {
                                extractBestTrack(activeControllers.values.toList())
                            }
                        }
                    } else if (isNowPlaying) {
                        controller.metadata?.let { md ->
                            onMetadataFrom(controller, md)
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "onPlaybackStateChanged error: ${e.message}", e)
                }
            }
        }
    }

    fun onNotificationRemoved(pkg: String) {
        val current = _currentTrack.value
        if (current != null && current.packageName == pkg && current.source == MusicSource.NOTIFICATION) {
            _currentTrack.value = null
        }
    }

    fun processNotification(sbn: StatusBarNotification) {
        try {
            // 1. 核心前置：执行 RemoteViews 动态反射实时嗅探歌词 (无论是否已有活跃 MediaSession，通知栏歌词始终持续嗅探)
            sniffAndDispatchNotificationLyrics(sbn)

            // 2. 音轨元数据识别与仲裁
            processNotificationInternal(sbn)
        } catch (e: Exception) {
            Log.w(TAG, "processNotification error: ${e.message}", e)
        }
    }

    private fun dispatchLiveTitleLyricIfNeeded(resolution: TrackIdentityResolution, packageName: String) {
        if (!resolution.isLiveLyricTitle) return
        val lyricText = resolution.liveLyricText?.takeIf { it.isNotBlank() } ?: return
        val active = _currentTrack.value ?: return
        if (!TrackIdentityAnchor.sameIdentity(active.title, resolution.title)) return
        if (_liveNotificationLyric.value?.text == lyricText) return

        emitLiveLyricUpdate(
            NotificationLyric(
                text = lyricText,
                packageName = packageName,
                timestamp = System.currentTimeMillis()
            )
        )
    }

    private fun sniffAndDispatchNotificationLyrics(sbn: StatusBarNotification) {
        val notifLyric = NotificationLyricsSniffer.extractLyrics(context, sbn) ?: return
        emitLiveLyricUpdate(notifLyric)
    }

    private fun emitLiveLyricUpdate(notifLyric: NotificationLyric) {
        _liveNotificationLyric.value = notifLyric

        // 对外发送双兼容歌词广播 (方便其它桌面小组件或服务独立接收)
        try {
            val intent = Intent("com.carlyrics.ACTION_LYRIC_UPDATE").apply {
                putExtra("extra_lyric_text", notifLyric.text)
                putExtra("extra_source_package", notifLyric.packageName)
                putExtra("extra_timestamp", notifLyric.timestamp)
            }
            context.sendBroadcast(intent)

            val changanIntent = Intent("com.changan.launcher.ACTION_LYRIC_UPDATE").apply {
                putExtra("extra_lyric_text", notifLyric.text)
                putExtra("extra_source_package", notifLyric.packageName)
                putExtra("extra_timestamp", notifLyric.timestamp)
            }
            context.sendBroadcast(changanIntent)
        } catch (_: Exception) {}
    }

    private fun processNotificationInternal(sbn: StatusBarNotification) {
        // 核心仲裁法则：如果当前已有真实在播或具备有效时长/进度的音源 (MediaSession 或 Bluetooth)，通知绝对禁止抢占！
        val current = _currentTrack.value
        if (current != null && (current.isPlaying || current.position > 0 || current.duration > 0) &&
            (current.source == MusicSource.MEDIA_SESSION || current.source == MusicSource.BLUETOOTH)) {
            return
        }

        if (!isMusicNotification(sbn)) return

        val extras = sbn.notification.extras ?: return
        val title = findNotificationTitle(sbn) ?: return
        val artist = extras.getString(Notification.EXTRA_TEXT)
            ?: extras.getString(Notification.EXTRA_SUB_TEXT)
            ?: extras.getString(Notification.EXTRA_SUMMARY_TEXT)
            ?: ""

        // 拦截无效文本与前台保活通知
        if (isInvalidPlaceholderTrack(title, artist)) {
            AppLogger.d(TAG, "Notification from ${sbn.packageName} rejected as placeholder: title=$title, artist=$artist")
            return
        }

        var notifMediaId = ""
        var notifDuration = 0L
        var tokenPlaybackState: Int? = null
        try {
            val token = extras.getParcelable<android.media.session.MediaSession.Token>(Notification.EXTRA_MEDIA_SESSION)
            if (token != null) {
                val controller = MediaController(context, token)
                tokenPlaybackState = controller.playbackState?.state
                val meta = controller.metadata
                if (meta != null) {
                    notifMediaId = (meta.getString(MediaMetadata.METADATA_KEY_MEDIA_ID)
                        ?: meta.getString(MediaMetadata.METADATA_KEY_MEDIA_URI)
                        ?: meta.description?.mediaId
                        ?: meta.description?.mediaUri?.toString()
                        ?: "").trim()
                    notifDuration = meta.getLong(MediaMetadata.METADATA_KEY_DURATION)
                }
            }
        } catch (_: Exception) {}

        // 若该通知携带或对应的 MediaController 明确处于非播放态（暂停/停止），绝不伪造 isPlaying=true
        val activeCtrlState = try { activeControllers[sbn.packageName]?.playbackState?.state } catch (_: Exception) { null }
        val authoritativeState = tokenPlaybackState ?: activeCtrlState
        val isExplicitNotPlaying = authoritativeState != null &&
            authoritativeState != PlaybackState.STATE_PLAYING &&
            authoritativeState != PlaybackState.STATE_BUFFERING
        val isAudioActive = try { audioManager.isMusicActive } catch (_: Exception) { true }

        if (isExplicitNotPlaying && !isAudioActive) {
            return
        }
        val notifIsPlaying = !isExplicitNotPlaying && isAudioActive

        if (notifMediaId.isBlank()) {
            for (key in extras.keySet()) {
                val lk = key.lowercase()
                if (lk == "media_id" || lk == "track_id" || lk == "song_id" || lk == "item_id" || lk == "android.mediaid") {
                    val v = extras.getString(key)?.trim()
                    if (!v.isNullOrBlank()) {
                        notifMediaId = v
                        break
                    }
                }
            }
        }

        val track = CurrentTrack(
            title = title,
            artist = artist,
            duration = notifDuration,
            source = MusicSource.NOTIFICATION,
            packageName = sbn.packageName,
            isPlaying = notifIsPlaying,
            mediaId = notifMediaId
        )
        val appName = getAppDisplayName(sbn.packageName)
        updateCurrentTrack(track, "Notification($appName)")
    }

    private fun findNotificationTitle(sbn: StatusBarNotification): String? {
        val extras = sbn.notification.extras ?: return null
        extras.getString(Notification.EXTRA_TITLE)?.let { if (it.isNotBlank()) return it }
        sbn.notification.tickerText?.toString()?.let { if (it.isNotBlank()) return it }
        extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.let { if (it.isNotBlank()) return it }
        for (key in extras.keySet()) {
            if (key.lowercase().contains("title") || key.lowercase().contains("track")) {
                extras.getString(key)?.let { if (it.isNotBlank()) return it }
            }
        }
        return null
    }

    private fun isMusicNotification(sbn: StatusBarNotification): Boolean {
        val pkg = sbn.packageName.lowercase()
        if (isBlacklistedPackage(pkg)) {
            return false
        }

        val n = sbn.notification
        val extras = n.extras ?: return false

        // 必须具备媒体通知特征 (MediaSession Token 或 MediaStyle 或 CATEGORY_TRANSPORT)
        val hasMediaToken = extras.containsKey(Notification.EXTRA_MEDIA_SESSION)
        val isTransport = n.category == Notification.CATEGORY_TRANSPORT
        val hasMediaPlayback = extras.getBoolean("android.media.playback", false)
        val hasAlbumArt = extras.containsKey("android.media.metadata.ALBUM_ART_URI")

        val isMediaNotification = hasMediaToken || isTransport || hasMediaPlayback || hasAlbumArt
        if (!isMediaNotification) {
            return false
        }

        // 知名音乐 App 白名单校验 (如果具有媒体特征)
        val isKnownMusicApp = (
            pkg.contains("netease") || pkg.contains("cloudmusic") ||
            pkg.contains("qqmusic") || pkg.contains("tencent") ||
            pkg.contains("kugou") || pkg.contains("kuwo") ||
            pkg.contains("spotify") || pkg.contains("apple.android.music") ||
            pkg.contains("luna.music") || pkg.contains("qishui") ||
            pkg.contains("yinyue") || pkg == "com.chinatsp.music"
        )
        return isKnownMusicApp || hasMediaToken
    }

    private fun scanAllSessions() {
        try {
            val currentTrack = _currentTrack.value
            verifyKuGouSyncIfNeeded(currentTrack)
            val comp = ComponentName(context, NotificationListenerService::class.java)
            val listenerEnabled = try {
                androidx.core.app.NotificationManagerCompat
                    .getEnabledListenerPackages(context)
                    .contains(context.packageName)
            } catch (_: Exception) {
                !hasMediaSessionError
            }
            val controllers = if (listenerEnabled) {
                if (hasMediaSessionError) {
                    hasMediaSessionError = false
                    try {
                        pollingHandler?.let { mediaSessionManager.addOnActiveSessionsChangedListener(sessionCallback, comp, it) }
                    } catch (_: Exception) {}
                }
                mediaSessionManager.getActiveSessions(comp)
            } else {
                if (!hasMediaSessionError) {
                    AppLogger.throttledW(TAG, "未开启通知读取使用权，已平滑回退至底层媒体广播与音频流监测兜底", 60_000L)
                    hasMediaSessionError = true
                }
                emptyList()
            }
            if (controllers.isNotEmpty()) {
                extractBestTrack(controllers)
                if (_currentTrack.value == null) {
                    lastRefreshInfo = "轮询: ${controllers.size} 个session 但无有效 metadata"
                } else {
                    lastRefreshInfo = ""
                }
            } else {
                val musicActive = audioManager.isMusicActive
                if (musicActive) {
                    lastAudioInactiveMs = 0L
                    // 若 AudioManager 活跃且蓝牙 A2DP 确实在推流发声，且有已缓存的蓝牙音轨，主动恢复播放
                    if (_currentTrack.value == null && isBtA2dpStreaming && !btPausedOrSuppressed && lastBluetoothTrack != null) {
                        _currentTrack.value = lastBluetoothTrack?.copy(isPlaying = true)
                        lastDetectionSource = "Bluetooth-AudioManagerFallback"
                    }
                    AppLogger.recordBreadcrumb("MEDIA", "AudioManager.isMusicActive=true, no MediaSession")
                    lastRefreshInfo = "轮询: AudioManager 检测到音乐播放中"
                } else {
                    if (currentTrack != null && currentTrack.isPlaying && currentTrack.source == MusicSource.MEDIA_SESSION) {
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (lastAudioInactiveMs == 0L) {
                            lastAudioInactiveMs = now
                        } else if (now - lastAudioInactiveMs >= 3000L) {
                            AppLogger.i(TAG, "🎵 无活跃 MediaSession 且音频流停播(${now - lastAudioInactiveMs}ms)，自动收敛为暂停状态")
                            _currentTrack.value = currentTrack.copy(isPlaying = false)
                            lastDetectionSource = "MediaSession-NoSessionAudioInactive"
                        }
                    }
                    lastRefreshInfo = "轮询: 无活跃 MediaSession, AudioManager 也未检测到音乐播放"
                }
            }
        } catch (e: SecurityException) {
            AppLogger.recordBreadcrumb("MEDIA", "SecurityException (NotificationListener missing)")
            if (!hasMediaSessionError) {
                AppLogger.throttledW(TAG, "未开启通知读取使用权，已平滑回退至底层媒体广播与音频流监测兜底", 60_000L)
            }
            hasMediaSessionError = true
            val musicActive = audioManager.isMusicActive
            if (musicActive) {
                lastAudioInactiveMs = 0L
                if (_currentTrack.value == null && isBtA2dpStreaming && !btPausedOrSuppressed && lastBluetoothTrack != null) {
                    _currentTrack.value = lastBluetoothTrack?.copy(isPlaying = true)
                    lastDetectionSource = "Bluetooth-AudioManagerFallback"
                }
                lastRefreshInfo = "轮询 SecurityException, 但 AudioManager 检测到音乐播放中"
            } else {
                lastRefreshInfo = "轮询 SecurityException: 通知监听权限可能未开启"
            }
        } catch (e: Exception) {
            AppLogger.recordBreadcrumb("MEDIA", "scanFailed: ${e.message}")
            AppLogger.throttledW(TAG, "scanAllSessions 异常: ${e.message}", 60_000L)
            lastRefreshInfo = "轮询异常: ${e.message}"
        }
        // 蓝牙停滞主动兜底收敛：只要该蓝牙连接上报过真实非零进度(>0)且超过 2.2 秒进度完全未再前进，强制冻结为暂停态（防御静音只停手机不发 AVRCP PAUSED）
        val postScanTrack = _currentTrack.value
        if (postScanTrack != null && postScanTrack.source == MusicSource.BLUETOOTH && postScanTrack.isPlaying &&
            lastSamplePos > 0L && trackedTitle == postScanTrack.title
        ) {
            val nowMs = android.os.SystemClock.elapsedRealtime()
            if (nowMs - lastPosAdvanceTime >= 2200L) {
                AppLogger.i(TAG, "⏸️ [蓝牙停滞兜底] 蓝牙曲目 ${postScanTrack.title} 进度停滞在 $lastSamplePos 已达 ${nowMs - lastPosAdvanceTime}ms，强制收敛为暂停态")
                isBtA2dpStreaming = false
                btPausedOrSuppressed = true
                lastBtPauseMs = nowMs
                isDynamicPlayingConfirmed = false
                updateCurrentTrack(postScanTrack.copy(position = lastSamplePos, isPlaying = false), "Bluetooth-PosStalled")
            }
        }
        // 动态自适应轮询：播放中保持 2s 灵敏追踪，空闲静默期平缓退避至 10s，大幅降低车机 Binder IPC 开销与 CPU 唤醒
        val isPlaying = _currentTrack.value?.isPlaying == true || isBtA2dpStreaming
        val nextInterval = if (isPlaying) POLL_INTERVAL_MS else (POLL_INTERVAL_MS * 5)
        pollingHandler?.postDelayed(pollingRunnable, nextInterval)
    }

    fun startMediaSessionListening() {
        if (pollingHandler != null) {
            AppLogger.d(TAG, "MediaSession listening 处于活跃中，执行即时刷新")
            forceRefresh()
            return
        }
        AppLogger.d(TAG, "=== startMediaSessionListening ===")
        val comp = ComponentName(context, NotificationListenerService::class.java)

        // 0. 启动原车酷狗音乐专属 AIDL 专线监听 (直出歌词与封面，支持U盘/离线)
        kuGouClient.startListening()

        // 1. 注册蓝牙专用广播接收器 (AVRCP / A2DP Sink)
        registerBluetoothReceiver()

        // 2. 尝试唤醒并连接 Android Automotive A2DP MediaBrowser
        connectA2dpMediaBrowser()

        val thread = pollingThread?.takeIf { it.isAlive } ?: HandlerThread(
            "MusicRecognition_Poller",
            Process.THREAD_PRIORITY_BACKGROUND
        ).apply {
            start()
            pollingThread = this
        }
        val bgHandler = Handler(thread.looper)
        pollingHandler = bgHandler

        // 3. 注册系统 MediaSession 回调 (在后台轮询线程接收 Binder 回调，避免阻塞主线程 UI)
        try {
            mediaSessionManager.addOnActiveSessionsChangedListener(sessionCallback, comp, bgHandler)
            AppLogger.d(TAG, "MediaSession listener registered OK (bg looper)")
            hasMediaSessionError = false
        } catch (e: SecurityException) {
            Log.w(TAG, "MediaSession listener registration FAILED (SecurityException). App will rely on polling + Bluetooth broadcasts + notifications.", e)
            hasMediaSessionError = true
            lastRefreshInfo = "MediaSession listener 注册失败(SecurityException)，依赖广播+通知"
        } catch (e: Exception) {
            Log.w(TAG, "MediaSession listener registration FAILED (${e.javaClass.simpleName}). App will rely on polling + Bluetooth broadcasts + notifications.", e)
            hasMediaSessionError = true
            lastRefreshInfo = "MediaSession listener 注册失败(${e.javaClass.simpleName})，依赖广播+通知"
        }

        // 启动时不阻塞主线程，延时 300ms 异步初次扫描
        pollingHandler?.postDelayed({
            forceRefresh()
        }, 300L)
        pollingHandler?.postDelayed({
            if (activeControllers.isEmpty()) {
                forceRefresh()
            }
        }, 800L)
        // 之后进入 2s 轮询
        pollingHandler?.postDelayed(pollingRunnable, 2500L)
        AppLogger.d(TAG, "Polling started, interval=${POLL_INTERVAL_MS}ms")
    }

    fun stopMediaSessionListening() {
        try {
            mediaSessionManager.removeOnActiveSessionsChangedListener(sessionCallback)
        } catch (_: Exception) {}

        kuGouClient.stopListening()
        unregisterBluetoothReceiver()
        disconnectA2dpMediaBrowser()

        activeControllers.forEach { (pkg, controller) ->
            activeCallbacks[pkg]?.let { cb ->
                try { controller.unregisterCallback(cb) } catch (_: Exception) {}
            }
        }
        activeControllers.clear()
        activeCallbacks.clear()
        pollingHandler?.removeCallbacksAndMessages(null)
        pollingHandler = null
        pollingThread?.quitSafely()
        pollingThread = null
        hasMediaSessionError = false
        trackIdentityAnchor.reset()
    }

    fun refreshPosition() {
        try {
            val current = _currentTrack.value ?: return
            if (!current.isPlaying) return

            // 0. 原车酷狗专线：直接从硬件 IPC 获取高保真物理进度
            if (current.source == MusicSource.KUGOU_NATIVE) {
                val nativePos = kuGouClient.getPosition()
                if (nativePos > 0L && nativePos != current.position) {
                    _currentTrack.value = current.copy(position = nativePos)
                }
                return
            }

            // 1. 优先从当前主 Controller 读取进度
            val activeController = activeControllers[current.packageName]
            val activeState = activeController?.playbackState
            val activePos = activeState?.position ?: PlaybackState.PLAYBACK_POSITION_UNKNOWN

            if (activePos != PlaybackState.PLAYBACK_POSITION_UNKNOWN && activePos > 0L) {
                if (activePos != current.position) {
                    _currentTrack.value = current.copy(position = activePos)
                }
                return
            }

            // 2. 如果主 Controller 未提供有效进度 (>0)，寻找其它正在播放且有有效进度的 Controller (借用真实进度)
            for ((pkg, controller) in activeControllers) {
                if (pkg == current.packageName) continue
                val state = controller.playbackState ?: continue
                val isBt = pkg.contains("bluetooth")
                val isPlaying = if (isBt) {
                    isBluetoothPlaying(state)
                } else {
                    state.state == PlaybackState.STATE_PLAYING || state.state == PlaybackState.STATE_BUFFERING
                }
                if (!isPlaying) continue

                val pos = state.position
                if (pos != PlaybackState.PLAYBACK_POSITION_UNKNOWN && pos > 0L) {
                    val meta = controller.metadata
                    val title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE)
                    if (title.isNullOrBlank() || title == current.title || current.title.contains(title) || title.contains(current.title)) {
                        _currentTrack.value = current.copy(position = pos)
                        return
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "refreshPosition error: ${e.message}", e)
        }
    }

    fun getNextTrackInQueue(): Pair<String, String>? {
        try {
            for (controller in activeControllers.values) {
                try {
                    val state = controller.playbackState ?: continue
                    if (state.state != PlaybackState.STATE_PLAYING) continue

                    val currentTitle = controller.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: continue
                    val queue = controller.queue ?: continue
                    if (queue.isEmpty()) continue

                    for (i in queue.indices) {
                        val item = queue[i]
                        val itemTitle = item.description?.title?.toString() ?: continue
                        if (itemTitle == currentTitle && i + 1 < queue.size) {
                            val next = queue[i + 1]
                            val nextTitle = next.description?.title?.toString() ?: continue
                            val nextArtist = next.description?.subtitle?.toString() ?: ""
                            return Pair(nextTitle, nextArtist)
                        }
                    }
                } catch (_: Exception) { continue }
            }
        } catch (_: Exception) {}
        return null
    }

    @Volatile
    private var lastForceRefreshTime = 0L

    fun forceRefresh() {
        val bgHandler = pollingHandler
        if (bgHandler != null && Looper.myLooper() != bgHandler.looper) {
            bgHandler.post { forceRefreshInternal() }
            return
        }
        forceRefreshInternal()
    }

    private fun forceRefreshInternal() {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastForceRefreshTime < 600L) {
            return
        }
        lastForceRefreshTime = now
        // 尝试刷新原车酷狗状态
        kuGouClient.refreshTrackAsync("forceRefresh")
        try {
            val comp = ComponentName(context, NotificationListenerService::class.java)
            val controllers = mediaSessionManager.getActiveSessions(comp)
            val isMusicActive = try { audioManager.isMusicActive } catch (_: Exception) { false }

            if (controllers.isNullOrEmpty()) {
                if (isMusicActive && isBtA2dpStreaming && lastBluetoothTrack != null) {
                    _currentTrack.value = lastBluetoothTrack?.copy(isPlaying = true)
                    lastDetectionSource = "Bluetooth-AudioManagerFallback"
                    lastRefreshInfo = "forceRefresh: 无MediaSession, 恢复蓝牙音轨"
                } else {
                    AppLogger.d(TAG, "forceRefresh: no active sessions")
                    lastRefreshInfo = "forceRefresh: 无活跃 MediaSession"
                }
                return
            }
            AppLogger.d(TAG, "forceRefresh: ${controllers.size} sessions, pkgs=${controllers.mapNotNull { c -> try { c.packageName } catch (_: Exception) { null } }}")

            // 注册缺失的 session
            controllers.forEach { controller ->
                val pkg = try { controller.packageName } catch (_: Exception) { return@forEach }
                if (!activeControllers.containsKey(pkg)) {
                    AppLogger.d(TAG, "forceRefresh: registering new controller for $pkg")
                    val callback = createMediaCallback(controller)
                    registerControllerCallback(controller, callback)
                    activeControllers[pkg] = controller
                    activeCallbacks[pkg] = callback
                }
            }

            // 提取最佳 track
            extractBestTrack(controllers)
            if (_currentTrack.value != null) {
                lastRefreshInfo = ""
            } else {
                lastRefreshInfo = "forceRefresh: ${controllers.size} 个session 但无有效 metadata"
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "forceRefresh SecurityException — 通知监听权限可能未开启", e)
            hasMediaSessionError = true
            lastRefreshInfo = "forceRefresh SecurityException: 通知监听权限可能未开启"
        } catch (e: Exception) {
            Log.w(TAG, "forceRefresh failed: ${e.javaClass.simpleName} ${e.message}", e)
            lastRefreshInfo = "forceRefresh异常: ${e.message}"
        }
    }

    fun getAppDisplayName(packageName: String): String {
        return getCachedAppDisplayName(context, packageName)
    }

    /**
     * 判断包名是否属于车机原厂已内置监听方控广播 (com.coagent.intent.action.KEY_CHANGED) 的音源或自身
     */
    fun isNativeKeyHandledPackage(packageName: String?): Boolean {
        val pkg = packageName?.trim()?.lowercase().orEmpty()
        if (pkg.isEmpty()) return false
        return pkg == context.packageName.lowercase() ||
            pkg == "com.chinatsp.music" ||
            pkg == "com.oushang.radio" ||
            pkg.startsWith("com.oushang.radio.") ||
            pkg == "com.chinatsp.phone" ||
            pkg == "com.chinatsp.hicar" ||
            pkg == "com.huawei.hicar" ||
            pkg == "com.chinatsp.iqiyi" ||
            pkg == "com.qiyi.video.iv" ||
            pkg == "com.chinatsp.kugoucc" ||
            pkg == "com.chinatsp.localmedia" ||
            pkg == "com.android.car.media" ||
            pkg.contains("bluetooth")
    }

    /**
     * 将方向盘上一曲/下一曲指令转发给当前活跃的第三方播放器（并在蓝牙被残留三方焦点遮蔽时补偿转发至蓝牙会话）
     *
     * @return 成功触发的目标标识（目标包名或 AudioManagerKeyEvent）；若当前由原厂处理或无可用目标则返回 null
     */
    fun dispatchThirdPartyMediaSkip(isNext: Boolean, activeAudioPkg: String? = null): String? {
        val systemControllers: List<MediaController> = try {
            mediaSessionManager.getActiveSessions(
                ComponentName(context, NotificationListenerService::class.java)
            )
        } catch (_: SecurityException) {
            hasMediaSessionError = true
            activeControllers.values.toList()
        } catch (_: Exception) {
            activeControllers.values.toList()
        }

        // 合并通过 A2dpMediaBrowserService 持有的蓝牙会话等本地已连接控制器（去重，优先系统最新列表）
        val mergedByPkg = LinkedHashMap<String, MediaController>()
        (systemControllers + activeControllers.values).forEach { ctrl ->
            val pkg = try { ctrl.packageName } catch (_: Exception) { "" }
            if (pkg.isNotBlank() && !mergedByPkg.containsKey(pkg)) {
                mergedByPkg[pkg] = ctrl
            }
        }

        val snapshots = mergedByPkg.values.map { ctrl ->
            val pkg = try { ctrl.packageName } catch (_: Exception) { "" }
            val state = try { ctrl.playbackState } catch (_: Exception) { null }
            val isBt = pkg.contains("bluetooth")
            val stateCode = state?.state ?: PlaybackState.STATE_NONE
            val isPlaying = if (isBt) {
                isBluetoothPlaying(state)
            } else {
                stateCode == PlaybackState.STATE_PLAYING || stateCode == PlaybackState.STATE_BUFFERING
            }
            val isPaused = if (isBt) {
                !isPlaying && (isBluetoothExplicitPaused(state) || btPausedOrSuppressed)
            } else {
                stateCode == PlaybackState.STATE_PAUSED
            }
            SteeringWheelSkipArbitrator.SessionSnapshot(
                packageName = pkg,
                isNativeHandled = isNativeKeyHandledPackage(pkg),
                isBluetooth = isBt,
                isPlaying = isPlaying,
                isPaused = isPaused,
                score = scoreController(ctrl)
            )
        }

        val currentTrack = _currentTrack.value
        val musicActive = try { audioManager.isMusicActive } catch (_: Exception) { false }
        val decision = SteeringWheelSkipArbitrator.decide(
            ctx = SteeringWheelSkipArbitrator.SkipContext(
                activeAudioPkg = activeAudioPkg,
                currentTrackSource = currentTrack?.source,
                currentTrackPkg = currentTrack?.packageName,
                currentTrackIsPlaying = currentTrack?.isPlaying == true,
                isBtA2dpStreaming = isBtA2dpStreaming,
                btPausedOrSuppressed = btPausedOrSuppressed,
                isMusicActive = musicActive,
                sessions = snapshots
            ),
            isNativePackage = ::isNativeKeyHandledPackage
        )

        val keyCode = if (isNext) KeyEvent.KEYCODE_MEDIA_NEXT else KeyEvent.KEYCODE_MEDIA_PREVIOUS
        return when (decision) {
            is SteeringWheelSkipArbitrator.SkipDecision.YieldToNative -> {
                AppLogger.d(TAG, "方控避让: ${decision.reason} (activeAudioPkg=${activeAudioPkg ?: "none"})")
                null
            }
            is SteeringWheelSkipArbitrator.SkipDecision.TargetSession -> {
                val targetController = mergedByPkg[decision.packageName] ?: return null
                val actions = try { targetController.playbackState?.actions ?: 0L } catch (_: Exception) { 0L }
                val requiredAction = if (isNext) {
                    PlaybackState.ACTION_SKIP_TO_NEXT
                } else {
                    PlaybackState.ACTION_SKIP_TO_PREVIOUS
                }

                var handledByTransport = false
                try {
                    if (isNext) {
                        targetController.transportControls.skipToNext()
                    } else {
                        targetController.transportControls.skipToPrevious()
                    }
                    handledByTransport = true
                } catch (e: Exception) {
                    AppLogger.w(TAG, "transportControls 切歌失败 (${decision.packageName}): ${e.message}")
                }

                // 定向往目标 MediaController 补发媒体按键事件，避免调用全局 dispatchMediaKeyEvent 误唤醒蓝牙/其他音源
                if (!handledByTransport || (actions != 0L && (actions and requiredAction) == 0L)) {
                    dispatchMediaButtonToController(targetController, keyCode)
                }
                decision.packageName
            }
            is SteeringWheelSkipArbitrator.SkipDecision.GlobalMediaKeyFallback -> {
                dispatchStandardMediaKeyEvent(keyCode)
                decision.targetLabel
            }
        }
    }

    private fun dispatchMediaButtonToController(controller: MediaController, keyCode: Int) {
        val now = SystemClock.uptimeMillis()
        try {
            controller.dispatchMediaButtonEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
            controller.dispatchMediaButtonEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
        } catch (e: Exception) {
            AppLogger.w(TAG, "controller.dispatchMediaButtonEvent($keyCode) 失败: ${e.message}")
        }
    }

    private fun dispatchStandardMediaKeyEvent(keyCode: Int) {
        val now = SystemClock.uptimeMillis()
        try {
            audioManager.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
            audioManager.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
        } catch (e: Exception) {
            AppLogger.w(TAG, "dispatchMediaKeyEvent($keyCode) 失败: ${e.message}")
        }
    }

    private fun scoreController(controller: MediaController): Long {
        var score = 0L
        val pkg = try { controller.packageName } catch (_: Exception) { "" }
        val state = try { controller.playbackState } catch (_: Exception) { null }
        val metadata = try { controller.metadata } catch (_: Exception) { null }
        val isBt = pkg.contains("bluetooth")
        val stateCode = state?.state ?: PlaybackState.STATE_NONE

        // 1. 播放状态得分：正在播放 (STATE_PLAYING) 必须具有绝对压倒性优势 (+50000分)，彻底杜绝暂停音源压过播放音源
        val isBtPlaying = isBt && isBluetoothPlaying(state)
        val isBtExplicitPaused = isBt && !isBtPlaying && (isBluetoothExplicitPaused(state) || btPausedOrSuppressed)
        if (isBtPlaying) {
            score += 50_000L
        } else if (isBtExplicitPaused) {
            score += 3_000L
        } else {
            when (stateCode) {
                PlaybackState.STATE_PLAYING -> score += 50_000L
                PlaybackState.STATE_BUFFERING -> score += 25_000L
                PlaybackState.STATE_PAUSED -> score += 3_000L
                else -> {}
            }
        }

        // 2. 元数据完整度得分
        val title = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
        val artist = metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST)
        val duration = metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L

        if (!title.isNullOrBlank()) score += 5_000L
        if (!artist.isNullOrBlank()) score += 2_000L
        if (duration > 0L) score += 3_000L

        // 3. 关键进度得分（轻微加权：仅在同状态下区分有效进度与空壳，避免新歌起播 pos=0 被旧播放器 15000 分死死压住）
        val pos = state?.position ?: PlaybackState.PLAYBACK_POSITION_UNKNOWN
        if (pos != PlaybackState.PLAYBACK_POSITION_UNKNOWN && pos > 0L) {
            score += 2_500L
        } else if (isBt && isBtPlaying && !title.isNullOrBlank()) {
            score += 2_000L
        }

        // 4. 当前会话粘性得分 (Session Stickiness)：轻微维持当前主音源焦点，防止后台暂停App抢夺暂停焦点
        val current = _currentTrack.value
        if (current != null && current.packageName == pkg) {
            score += if (current.isPlaying) 1_500L else 4_000L
        }

        // 5. 蓝牙活跃发声优先权加成：仅当底层明确有蓝牙推流或近期刚确认进度递增且未暂停时加成
        if (isBt && (isBtA2dpStreaming || isDynamicPlayingConfirmed == true) && isBtPlaying && !title.isNullOrBlank()) {
            score += 6_000L
        }

        // 6. 常见音乐 App / 互联协议包名优先级加成
        score += musicAppPriority(pkg) * 10L

        // 7. 新近活跃时间戳加权：刚操作起播/更新状态的音源获得合理优先权
        val updateTime = state?.lastPositionUpdateTime ?: 0L
        if (updateTime > 0L) {
            val ageMs = (android.os.SystemClock.elapsedRealtime() - updateTime).coerceAtLeast(0L)
            if (ageMs < 5_000L) {
                score += (5_000L - ageMs)
            }
        }

        return score
    }

    private fun musicAppPriority(packageName: String): Int {
        val pkg = packageName.lowercase()
        return when {
            pkg.contains("netease") || pkg.contains("cloudmusic") -> 100
            pkg.contains("qqmusic") || pkg.contains("tencent") -> 99
            pkg.contains("luna") || pkg.contains("qishui") -> 98
            pkg.contains("kugou") || pkg == "com.chinatsp.music" -> 98
            pkg.contains("kuwo") -> 97
            pkg.contains("bluetooth") -> 96
            pkg.contains("spotify") -> 95
            pkg.contains("apple") || pkg.contains("apple.android.music") -> 95
            pkg.contains("zlink") || pkg.contains("phonemirror") || pkg.contains("autokit") ||
            pkg.contains("speedplay") || pkg.contains("gearhead") || pkg.contains("carlife") -> 90
            pkg.contains("music") || pkg.contains("yinyue") || pkg.contains("audio") -> 80
            pkg.contains("media") -> 50
            else -> 10
        }
    }
}
