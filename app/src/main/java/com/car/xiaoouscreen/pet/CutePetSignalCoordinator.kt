package com.car.xiaoouscreen.pet

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.carlyrics.util.AppLogger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 萌宠联动信号协调中心（音乐状态 2s 停播防抖 + 车机语音助手聆听状态）
 *
 * 优先级：语音聆听 (LISTEN) > 听音乐 (MUSIC) > 待机 (IDLE)
 */
object CutePetSignalCoordinator {

    private const val TAG = "CutePetSignal"
    private const val MUSIC_PAUSE_DEBOUNCE_MS = 2000L
    private const val VOICE_TTS_HEARTBEAT_TIMEOUT_MS = 2500L
    private const val VOICE_WATCHDOG_TIMEOUT_MS = 6_000L
    private const val MAX_VOICE_LISTEN_DURATION_MS = 20_000L
    private const val VOICE_TTS_COOLDOWN_MS = 5_000L

    private val mainHandler = Handler(Looper.getMainLooper())
    private var initialized = false
    private var voiceReceiver: BroadcastReceiver? = null

    private var engineMusicPlaying = false
    private var simulatedMusicOverride: Boolean? = null
    private var rawMusicPlaying = false
    private var debouncedMusicActive = false
    private var voiceListeningActive = false
    private var voiceListenStartedAtMs = 0L
    private var voiceWatchdogSuppressedTtsUntilMs = 0L
    private var activeVoiceSourceIsThreeScreenTts = false

    private val _targetState = MutableStateFlow(CutePetTargetState.IDLE)
    val targetState: StateFlow<CutePetTargetState> = _targetState.asStateFlow()

    private val stateListeners = LinkedHashSet<(CutePetTargetState) -> Unit>()

    private val musicStopDebounceRunnable = Runnable {
        if (!rawMusicPlaying && debouncedMusicActive) {
            debouncedMusicActive = false
            AppLogger.i(TAG, "🎵 音乐已暂停满 2 秒，萌宠退出听音乐状态")
            recomputeTargetState()
        }
    }

    private val voiceWatchdogRunnable = Runnable {
        if (voiceListeningActive) {
            if (activeVoiceSourceIsThreeScreenTts) {
                // 三屏 VOICE_TTS 仅在播报期间每秒发送 show 心跳、结束时往往不发 hide，心跳停止即视为正常结束，不进冷却期
                AppLogger.i(TAG, "🎙️ 三屏语音播报心跳结束，恢复前序状态")
            } else {
                AppLogger.i(TAG, "🎙️ 语音聆听超时未收到退出广播，自动恢复前序状态")
                voiceWatchdogSuppressedTtsUntilMs = SystemClock.elapsedRealtime() + VOICE_TTS_COOLDOWN_MS
            }
            voiceListeningActive = false
            voiceListenStartedAtMs = 0L
            activeVoiceSourceIsThreeScreenTts = false
            recomputeTargetState()
        }
    }

    fun init(context: Context) {
        if (initialized) return
        initialized = true
        registerVoiceAssistantReceiver(context.applicationContext)
    }

    fun addStateListener(listener: (CutePetTargetState) -> Unit) {
        synchronized(stateListeners) {
            stateListeners.add(listener)
        }
    }

    fun removeStateListener(listener: (CutePetTargetState) -> Unit) {
        synchronized(stateListeners) {
            stateListeners.remove(listener)
        }
    }

    /**
     * 音乐识别引擎播放状态变化（立即进入听音乐，暂停/停止后延迟 2 秒再退出）
     */
    fun onMusicPlayingChanged(playing: Boolean, source: String = "Engine") {
        mainHandler.post {
            if (engineMusicPlaying != playing) {
                AppLogger.i(TAG, "🎶 音乐状态信号变化: $engineMusicPlaying -> $playing (source=$source)")
            }
            engineMusicPlaying = playing
            applyEffectiveMusicState(source)
        }
    }

    /**
     * 模拟调试广播音乐状态（playing=true 强制模拟播放；playing=false 释放模拟覆盖，回落引擎真实状态）
     */
    fun onSimulatedMusicPlayingChanged(playing: Boolean, source: String = "Simulate") {
        mainHandler.post {
            simulatedMusicOverride = if (playing) true else null
            AppLogger.i(TAG, "🎶 模拟音乐信号: playing=$playing (source=$source, engine=$engineMusicPlaying)")
            applyEffectiveMusicState(source)
        }
    }

    private fun applyEffectiveMusicState(source: String) {
        val effective = simulatedMusicOverride ?: engineMusicPlaying
        rawMusicPlaying = effective
        if (effective) {
            mainHandler.removeCallbacks(musicStopDebounceRunnable)
            if (!debouncedMusicActive) {
                debouncedMusicActive = true
                AppLogger.i(TAG, "🎵 检测到音乐播放，萌宠进入听音乐状态 (source=$source)")
                recomputeTargetState()
            }
        } else if (debouncedMusicActive) {
            mainHandler.removeCallbacks(musicStopDebounceRunnable)
            mainHandler.postDelayed(musicStopDebounceRunnable, MUSIC_PAUSE_DEBOUNCE_MS)
        }
    }

    /**
     * 车机语音助手唤醒/聆听状态变更（高优先级，立即响应）
     */
    fun onVoiceListeningChanged(listening: Boolean, source: String = "system") {
        mainHandler.post {
            val now = SystemClock.elapsedRealtime()
            val isThreeScreenTts = source.startsWith("ThreeScreen:", ignoreCase = true)
            if (listening) {
                // 若刚刚触发看门狗兜底退出，而三屏 VOICE_TTS 仍在持续每秒心跳，必须先静默冷却，防止死循环重入聆听态
                if (isThreeScreenTts && now < voiceWatchdogSuppressedTtsUntilMs) {
                    voiceWatchdogSuppressedTtsUntilMs = now + VOICE_TTS_COOLDOWN_MS
                    return@post
                }
                if (!voiceListeningActive) {
                    voiceListeningActive = true
                    voiceListenStartedAtMs = now
                    activeVoiceSourceIsThreeScreenTts = isThreeScreenTts
                    AppLogger.i(TAG, "🎙️ 语音聆听状态变更: listening=true (source=$source)")
                    recomputeTargetState()
                } else if (!isThreeScreenTts) {
                    activeVoiceSourceIsThreeScreenTts = false
                }
                // 单次连续聆听受 MAX_VOICE_LISTEN_DURATION_MS 封顶，避免每秒重复广播无限重置看门狗
                val remainingCapMs = MAX_VOICE_LISTEN_DURATION_MS - (now - voiceListenStartedAtMs)
                if (remainingCapMs > 0L) {
                    val timeoutMs = if (activeVoiceSourceIsThreeScreenTts) {
                        VOICE_TTS_HEARTBEAT_TIMEOUT_MS
                    } else {
                        VOICE_WATCHDOG_TIMEOUT_MS
                    }
                    mainHandler.removeCallbacks(voiceWatchdogRunnable)
                    mainHandler.postDelayed(
                        voiceWatchdogRunnable,
                        minOf(timeoutMs, remainingCapMs)
                    )
                }
            } else {
                mainHandler.removeCallbacks(voiceWatchdogRunnable)
                voiceListenStartedAtMs = 0L
                voiceWatchdogSuppressedTtsUntilMs = 0L
                activeVoiceSourceIsThreeScreenTts = false
                if (voiceListeningActive) {
                    voiceListeningActive = false
                    AppLogger.i(TAG, "🎙️ 语音聆听状态变更: listening=false (source=$source)")
                    recomputeTargetState()
                }
            }
        }
    }

    private fun recomputeTargetState() {
        val next = when {
            voiceListeningActive -> CutePetTargetState.LISTEN
            debouncedMusicActive -> CutePetTargetState.MUSIC
            else -> CutePetTargetState.IDLE
        }
        if (_targetState.value != next) {
            _targetState.value = next
            val listeners = synchronized(stateListeners) { stateListeners.toList() }
            for (l in listeners) {
                l.invoke(next)
            }
        }
    }

    private fun registerVoiceAssistantReceiver(appContext: Context) {
        if (voiceReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val action = intent?.action ?: return
                when (action) {
                    "com.chinatsp.intent.action_VOICE_AWARED",
                    "com.chinatsp.ifly.SHOW_ASSISTANT",
                    "com.chinatsp.ifly.voiceadapter",
                    "action.chinatsp.ifly.wakeup" -> {
                        onVoiceListeningChanged(true, source = action)
                    }
                    "com.chinatsp.intent.action_VOICE_DISAPPEAR" -> {
                        onVoiceListeningChanged(false, source = action)
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction("com.chinatsp.intent.action_VOICE_AWARED")
            addAction("com.chinatsp.ifly.SHOW_ASSISTANT")
            addAction("com.chinatsp.ifly.voiceadapter")
            addAction("action.chinatsp.ifly.wakeup")
            addAction("com.chinatsp.intent.action_VOICE_DISAPPEAR")
        }
        try {
            appContext.registerReceiver(receiver, filter)
            voiceReceiver = receiver
            AppLogger.i(TAG, "🎙️ 已注册车机语音助手唤醒/退出监听广播")
        } catch (t: Throwable) {
            AppLogger.w(TAG, "注册车机语音广播异常: ${t.message}")
        }
    }
}
