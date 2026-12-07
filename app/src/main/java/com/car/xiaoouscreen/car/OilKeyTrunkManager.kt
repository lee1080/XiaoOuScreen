package com.car.xiaoouscreen.car

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.widget.Toast
import com.carlyrics.util.AppLogger
import com.carlyrics.util.PrefsManager

/**
 * 原车「加油」实体按键改开关后备箱管理器 (长安欧尚 B561 / Android 9)
 *
 * 原理与局限说明：
 * 1. 通过 CarCabinManager.ID_IP_ADD_OILMODE (0x2140f3eb: 1=短按, 2=长按) 监听原车加油键，
 *    并兼容兜底 com.coagent.intent.action.KEY_CHANGED (Key_code="OIL") 广播；
 * 2. 命中用户选择的触发方式（短按或长按）且当前处于 P 挡时，写入 CarCabinManager.ID_HU_BACKDOORSWITCH
 *    (0x2140f1e5, area=0, value=1) 控制电动尾门开/关；
 * 3. 由于顶层应用权限与 HAL 发布-订阅机制限制，无法拦截或屏蔽原车 B561_Settings 对加油键的响应，
 *    触发开/关后备箱的同时，原车加油提示弹窗或加油站导航仍会正常触发。
 */
class OilKeyTrunkManager private constructor(context: Context) {

    companion object {
        private const val TAG = "OilKeyTrunkManager"
        private const val ACTION_KEY_CHANGED = "com.coagent.intent.action.KEY_CHANGED"
        private const val EXTRA_KEY_CODE = "Key_code"
        private const val EXTRA_KEY_STATE = "Key_state"
        private const val KEY_OIL = "OIL"
        private const val STATE_UP = "UP"
        private const val STATE_LONG_UP = "LONG_UP"
        private const val STATE_LONG_EVENT = "LONG_EVENT"

        const val PRESS_SHORT = 1
        const val PRESS_LONG = 2
        private const val DEBOUNCE_MS = 1200L

        @Volatile
        private var instance: OilKeyTrunkManager? = null

        fun getInstance(context: Context): OilKeyTrunkManager {
            return instance ?: synchronized(this) {
                instance ?: OilKeyTrunkManager(context.applicationContext).also { instance = it }
            }
        }
    }

    private val appContext: Context = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var isStarted: Boolean = false

    @Volatile
    private var lastTriggerTimeMs: Long = 0L

    private val oilKeyListener = object : CarGearManager.OilKeyListener {
        override fun onOilKeyPressed(pressType: Int) {
            handleOilKeyPress(pressType, source = "CarCabin(0x2140f3eb)")
        }
    }

    private val keyChangedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != ACTION_KEY_CHANGED) return
            if (!PrefsManager.isOilKeyTrunkEnabled()) return

            val keyCode = intent.getStringExtra(EXTRA_KEY_CODE) ?: return
            if (keyCode != KEY_OIL) return
            val keyState = intent.getStringExtra(EXTRA_KEY_STATE) ?: return

            val pressType = when (keyState) {
                STATE_UP -> PRESS_SHORT
                STATE_LONG_UP, STATE_LONG_EVENT -> PRESS_LONG
                else -> return
            }
            handleOilKeyPress(pressType, source = "KEY_CHANGED($keyState)")
        }
    }

    @Synchronized
    fun syncEnabledState() {
        if (PrefsManager.isOilKeyTrunkEnabled()) {
            start()
        } else {
            stop()
        }
    }

    fun setEnabled(enabled: Boolean) {
        PrefsManager.setOilKeyTrunkEnabled(enabled)
        syncEnabledState()
    }

    fun setTriggerMode(mode: String) {
        PrefsManager.setOilKeyTriggerMode(mode)
        AppLogger.i(TAG, "加油键控制后备箱触发方式已切换为: ${PrefsManager.getOilKeyTriggerMode()}")
    }

    @Synchronized
    fun start() {
        if (isStarted) return
        val gearMgr = CarGearManager.getInstance(appContext)
        gearMgr.init()
        gearMgr.registerOilKeyListener(oilKeyListener)

        val filter = IntentFilter(ACTION_KEY_CHANGED)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appContext.registerReceiver(keyChangedReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                appContext.registerReceiver(keyChangedReceiver, filter)
            }
        } catch (e: Exception) {
            AppLogger.w(TAG, "注册加油键广播兜底监听失败: ${e.message}")
        }
        isStarted = true
        AppLogger.i(TAG, "已开启加油键改开关后备箱监听 (触发方式=${PrefsManager.getOilKeyTriggerMode()})")
    }

    @Synchronized
    fun stop() {
        if (!isStarted) return
        try {
            CarGearManager.getInstance(appContext).unregisterOilKeyListener(oilKeyListener)
        } catch (_: Exception) {}
        try {
            appContext.unregisterReceiver(keyChangedReceiver)
        } catch (_: Exception) {}
        isStarted = false
        AppLogger.i(TAG, "已关闭加油键改开关后备箱监听")
    }

    private fun handleOilKeyPress(pressType: Int, source: String) {
        if (!PrefsManager.isOilKeyTrunkEnabled()) return

        val configuredMode = PrefsManager.getOilKeyTriggerMode()
        val expectedPress = if (configuredMode == PrefsManager.OIL_KEY_TRIGGER_LONG) PRESS_LONG else PRESS_SHORT
        if (pressType != expectedPress) {
            AppLogger.d(TAG, "忽略加油键事件 ($source, pressType=$pressType)，当前设定为 $configuredMode")
            return
        }

        if (isWelcomeShowing()) {
            AppLogger.d(TAG, "开机欢迎界面展示中，忽略加油键后备箱控制")
            return
        }

        val now = SystemClock.elapsedRealtime()
        if (now - lastTriggerTimeMs < DEBOUNCE_MS) {
            AppLogger.d(TAG, "加油键触发冷却防抖内，跳过重复执行 ($source)")
            return
        }
        lastTriggerTimeMs = now

        val gearMgr = CarGearManager.getInstance(appContext)
        if (gearMgr.isConnectedToCar() && !gearMgr.isParkingGear()) {
            val gear = gearMgr.getCurrentGear()
            AppLogger.w(TAG, "当前档位为 $gear 挡（非 P 挡），拒绝通过加油键开关后备箱")
            showToast("当前处于 $gear 挡，请挂入 P 挡后再操作后备箱")
            return
        }

        gearMgr.toggleElectricTailgate { ok ->
            if (ok) {
                showToast("已触发开/关后备箱")
            } else {
                showToast("后备箱控制指令发送失败，请检查车控服务或车辆配置")
            }
        }
    }

    private fun isWelcomeShowing(): Boolean {
        return try {
            Settings.Global.getInt(appContext.contentResolver, "WELCOME_SHOWING", 0) == 1
        } catch (_: Exception) {
            false
        }
    }

    private fun showToast(text: String) {
        mainHandler.post {
            try {
                Toast.makeText(appContext, text, Toast.LENGTH_SHORT).show()
            } catch (_: Exception) {}
        }
    }
}
