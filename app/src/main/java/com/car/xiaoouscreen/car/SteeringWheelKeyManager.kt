package com.car.xiaoouscreen.car

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import com.carlyrics.CarLyricsApplication
import com.carlyrics.util.AppLogger
import com.carlyrics.util.PrefsManager
import java.lang.reflect.Method

/**
 * 原车方向盘快捷键桥接管理器 (长安欧尚 B561 / Android 9)
 *
 * 原理说明：
 * 1. B561 原车方向盘上一曲/下一曲（接听/挂断）按键不发送标准 Android KEYCODE_MEDIA_*，
 *    而是发出自定义全局广播 `com.coagent.intent.action.KEY_CHANGED`
 *    (Key_code = "PRE" / "NEXT", Key_state = "DOWN" / "UP" / "LONG_EVENT" / "LONG_UP")；
 * 2. 开启后在本管理器内动态监听该广播，在非来电/通话、非开机欢迎页、非原厂内置音源场景下，
 *    通过 MediaSession / AudioManager 转发标准切歌指令至当前第三方播放器。
 */
class SteeringWheelKeyManager private constructor(context: Context) {

    companion object {
        private const val TAG = "SteeringWheelKeyManager"
        private const val ACTION_KEY_CHANGED = "com.coagent.intent.action.KEY_CHANGED"
        private const val EXTRA_KEY_CODE = "Key_code"
        private const val EXTRA_KEY_STATE = "Key_state"
        private const val KEY_PRE = "PRE"
        private const val KEY_NEXT = "NEXT"
        private const val STATE_UP = "UP"
        private const val DEBOUNCE_MS = 250L

        @Volatile
        private var instance: SteeringWheelKeyManager? = null

        fun getInstance(context: Context): SteeringWheelKeyManager {
            return instance ?: synchronized(this) {
                instance ?: SteeringWheelKeyManager(context.applicationContext).also { instance = it }
            }
        }
    }

    private val appContext: Context = context.applicationContext
    private val audioManager: AudioManager =
        appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    @Volatile
    private var isReceiverRegistered: Boolean = false

    private var lastHandledKey: String = ""
    private var lastHandledTimeMs: Long = 0L

    private val topMediaAudioPkgMethod: Method? by lazy {
        try {
            AudioManager::class.java.getMethod("getTopMediaAudioPkg")
        } catch (_: Throwable) {
            null
        }
    }

    private val activeAudioPkgMethod: Method? by lazy {
        try {
            AudioManager::class.java.getMethod("getCurrentActiveAudioPkg")
        } catch (_: Throwable) {
            null
        }
    }

    private val keyChangedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != ACTION_KEY_CHANGED) return
            if (!PrefsManager.isSteeringWheelMediaControlEnabled()) return

            val keyCode = intent.getStringExtra(EXTRA_KEY_CODE) ?: return
            val keyState = intent.getStringExtra(EXTRA_KEY_STATE) ?: return
            if ((keyCode != KEY_PRE && keyCode != KEY_NEXT) || keyState != STATE_UP) return

            val now = SystemClock.elapsedRealtime()
            if (keyCode == lastHandledKey && now - lastHandledTimeMs < DEBOUNCE_MS) {
                return
            }
            lastHandledKey = keyCode
            lastHandledTimeMs = now

            if (isWelcomeShowing()) {
                AppLogger.d(TAG, "开机欢迎界面展示中，忽略方控按键: $keyCode")
                return
            }

            if (isCallBusy()) {
                AppLogger.d(TAG, "当前处于来电/通话中，方控按键让位给原车蓝牙电话: $keyCode")
                return
            }

            val isNext = keyCode == KEY_NEXT
            val activeAudioPkg = readCurrentActiveAudioPkg()
            val target = try {
                CarLyricsApplication.recognitionEngine.dispatchThirdPartyMediaSkip(
                    isNext = isNext,
                    activeAudioPkg = activeAudioPkg
                )
            } catch (e: Exception) {
                AppLogger.w(TAG, "转发方向盘切歌失败: ${e.message}")
                null
            }

            if (target != null) {
                AppLogger.i(
                    TAG,
                    "🎮 方控${if (isNext) "下一曲" else "上一曲"}已转发至目标播放器: target=$target (activePkg=${activeAudioPkg ?: "none"})"
                )
            } else {
                AppLogger.d(
                    TAG,
                    "方控${if (isNext) "下一曲" else "上一曲"}已避让原厂或无目标 (activePkg=${activeAudioPkg ?: "none"})"
                )
            }
        }
    }

    /**
     * 按持久化配置同步启用/停用状态
     */
    @Synchronized
    fun syncEnabledState() {
        if (PrefsManager.isSteeringWheelMediaControlEnabled()) {
            start()
        } else {
            stop()
        }
    }

    /**
     * 更新开关并持久化生效
     */
    fun setEnabled(enabled: Boolean) {
        PrefsManager.setSteeringWheelMediaControlEnabled(enabled)
        syncEnabledState()
    }

    @Synchronized
    fun start() {
        if (isReceiverRegistered) return
        try {
            // 确保通话状态监听已启动，防止通话时误触发切歌
            CarCallManager.getInstance(appContext).startListening()
        } catch (_: Exception) {}

        val filter = IntentFilter(ACTION_KEY_CHANGED)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appContext.registerReceiver(keyChangedReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                appContext.registerReceiver(keyChangedReceiver, filter)
            }
            isReceiverRegistered = true
            AppLogger.i(TAG, "已开启原车方向盘快捷键三方播放器兼容监听")
        } catch (e: Exception) {
            AppLogger.w(TAG, "注册方向盘快捷键监听失败: ${e.message}")
        }
    }

    @Synchronized
    fun stop() {
        if (!isReceiverRegistered) return
        try {
            appContext.unregisterReceiver(keyChangedReceiver)
        } catch (_: Exception) {}
        isReceiverRegistered = false
        AppLogger.i(TAG, "已关闭原车方向盘快捷键三方播放器兼容监听")
    }

    private fun isWelcomeShowing(): Boolean {
        return try {
            Settings.Global.getInt(appContext.contentResolver, "WELCOME_SHOWING", 0) == 1
        } catch (_: Exception) {
            false
        }
    }

    private fun isCallBusy(): Boolean {
        val carCallActive = try {
            CarCallManager.getInstance(appContext).getCurrentCallInfo().isCallActive
        } catch (_: Exception) {
            false
        }
        if (carCallActive) return true

        val btPhoneActive = try {
            Settings.System.getInt(appContext.contentResolver, "btphone_active", 0) == 1
        } catch (_: Exception) {
            false
        }
        if (btPhoneActive) return true

        val mode = try {
            audioManager.mode
        } catch (_: Exception) {
            AudioManager.MODE_NORMAL
        }
        return mode == AudioManager.MODE_RINGTONE ||
            mode == AudioManager.MODE_IN_CALL ||
            mode == AudioManager.MODE_IN_COMMUNICATION
    }

    private fun readCurrentActiveAudioPkg(): String? {
        // 优先与原厂 MusicController.responseWheelControl() 保持一致读取 getTopMediaAudioPkg()，
        // 避免语音播报/导航提示等瞬态焦点干扰，缺失时再回退 getCurrentActiveAudioPkg()
        val topPkg = topMediaAudioPkgMethod?.let { method ->
            try {
                (method.invoke(audioManager) as? String)?.trim()?.takeIf { it.isNotEmpty() }
            } catch (_: Throwable) {
                null
            }
        }
        if (topPkg != null) return topPkg

        val method = activeAudioPkgMethod ?: return null
        return try {
            (method.invoke(audioManager) as? String)?.trim()?.takeIf { it.isNotEmpty() }
        } catch (_: Throwable) {
            null
        }
    }
}
