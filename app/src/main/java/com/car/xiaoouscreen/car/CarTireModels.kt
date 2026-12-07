package com.car.xiaoouscreen.car

/**
 * 长安欧尚 Z6 / B561 平台胎压（TPMS）与轮胎温度（TTMS）属性常量与容错解析模型
 *
 * 依据《汽车胎压与轮胎温度获取研究报告.md》与 vehicle_hal / CarService 逆向结论：
 * 1. 0x11610309 (ID_TIRE_PRESSURE): 全局 FLOAT_VEC (area=0)，单位 bar，0xFF -> -1.0f，
 *    HAL 原始顺序为 [0=FL, 1=FR, 2=RR, 3=RL]，必须互换索引 2 与 3。
 * 2. 0x2161f048 (ID_VENDOR_TIRE_TEMPERATURE): 全局 FLOAT_VEC (area=0)，单位 ℃ (raw - 40.0f)，
 *    HAL 已通过 KeyedVector 重排为 [0=FL, 1=FR, 2=RL, 3=RR]；HAL 未拦 0xFF 会算出 215.0f，需上层过滤。
 * 3. 0x2140f049 (ID_TIRE_PRESSURE_SIGNAL): 全局 INT32 (area=0)，原厂约定 == 0 时信号就绪。
 * 4. 0x21410a50 (ID_FAULT_TPMS_WARNING): HAL 未交换后轮，原始顺序为 [FL, FR, RR, RL]。
 * 5. 0x21410a51 (ID_FAULT_TTMS_WARNING): HAL 已交换后轮，顺序为 [FL, FR, RL, RR]。
 */
object TireProps {
    const val ID_TIRE_PRESSURE = 0x11610309
    const val ID_VENDOR_TIRE_TEMPERATURE = 0x2161f048
    const val ID_TIRE_PRESSURE_SIGNAL = 0x2140f049
    const val ID_FAULT_TPMS_WARNING = 0x21410a50
    const val ID_FAULT_TTMS_WARNING = 0x21410a51

    const val MIN_VALID_PRESSURE_BAR = 0.05f
    const val MAX_VALID_PRESSURE_BAR = 10.0f
    const val LOW_PRESSURE_WARN_BAR = 2.0f
    const val HIGH_PRESSURE_WARN_BAR = 3.0f

    const val MIN_VALID_TEMP_C = -40.0f
    const val MAX_VALID_TEMP_C = 150.0f
    const val HIGH_TEMP_WARN_C = 75.0f

    fun isValidPressureBar(v: Float): Boolean {
        return v.isFinite() && v in MIN_VALID_PRESSURE_BAR..MAX_VALID_PRESSURE_BAR
    }

    fun isValidTempC(v: Float): Boolean {
        return v.isFinite() && v in MIN_VALID_TEMP_C..MAX_VALID_TEMP_C
    }
}

enum class WheelAlertLevel {
    NORMAL,
    WARNING,
    OFFLINE
}

/**
 * 单轮实时快照
 */
data class WheelTireSnapshot(
    val pressureBar: Float? = null,
    val temperatureC: Float? = null,
    val pressureWarningCode: Int = 0,
    val tempWarningCode: Int = 0
) {
    val isLowPressure: Boolean
        get() = pressureBar != null && pressureBar < TireProps.LOW_PRESSURE_WARN_BAR

    val isHighPressure: Boolean
        get() = pressureBar != null && pressureBar > TireProps.HIGH_PRESSURE_WARN_BAR

    val isHighTemp: Boolean
        get() = temperatureC != null && temperatureC >= TireProps.HIGH_TEMP_WARN_C

    val hasBusWarning: Boolean
        get() = pressureWarningCode != 0 || tempWarningCode != 0

    val alertLevel: WheelAlertLevel
        get() = when {
            isLowPressure || isHighPressure || isHighTemp || hasBusWarning -> WheelAlertLevel.WARNING
            pressureBar != null || temperatureC != null -> WheelAlertLevel.NORMAL
            else -> WheelAlertLevel.OFFLINE
        }
}

/**
 * 四轮聚合快照（统一规整为 FL / FR / RL / RR）
 */
data class TirePressureInfo(
    val frontLeft: WheelTireSnapshot = WheelTireSnapshot(),
    val frontRight: WheelTireSnapshot = WheelTireSnapshot(),
    val rearLeft: WheelTireSnapshot = WheelTireSnapshot(),
    val rearRight: WheelTireSnapshot = WheelTireSnapshot(),
    val signalCode: Int? = null,
    val isHalSupported: Boolean = true,
    val isConnected: Boolean = false,
    val lastUpdatedMs: Long = 0L
) {
    val hasAnyValidData: Boolean
        get() = listOf(frontLeft, frontRight, rearLeft, rearRight).any {
            it.pressureBar != null || it.temperatureC != null
        }

    val isSignalReady: Boolean
        get() = signalCode == 0 || (signalCode == null && hasAnyValidData)
}

internal object CarTireParser {

    /**
     * 从同步返回值 (float[]) 或回调装箱值 (Float[] / Number[]) 中安全抽取 4 元浮点向量
     */
    fun extractFloatArray4(raw: Any?): FloatArray? {
        return when (raw) {
            is FloatArray -> if (raw.size >= 4) raw else null
            is Array<*> -> if (raw.size >= 4) {
                FloatArray(4) { idx -> (raw[idx] as? Number)?.toFloat() ?: Float.NaN }
            } else null
            is List<*> -> if (raw.size >= 4) {
                FloatArray(4) { idx -> (raw[idx] as? Number)?.toFloat() ?: Float.NaN }
            } else null
            else -> null
        }
    }

    /**
     * 从同步返回值 (int[]) 或回调装箱值 (Integer[] / Number[]) 中安全抽取 4 元整型向量
     */
    fun extractIntArray4(raw: Any?): IntArray? {
        return when (raw) {
            is IntArray -> if (raw.size >= 4) raw else null
            is Array<*> -> if (raw.size >= 4) {
                IntArray(4) { idx -> (raw[idx] as? Number)?.toInt() ?: 0 }
            } else null
            is List<*> -> if (raw.size >= 4) {
                IntArray(4) { idx -> (raw[idx] as? Number)?.toInt() ?: 0 }
            } else null
            else -> null
        }
    }

    /**
     * 按 HAL 真实物理序合并四轮状态：
     * - 胎压 0x11610309: [0=FL, 1=FR, 2=RR, 3=RL] -> 互换 2/3
     * - 胎温 0x2161f048: [0=FL, 1=FR, 2=RL, 3=RR] -> 直取
     * - 胎压告警 0x21410a50: [0=FL, 1=FR, 2=RR, 3=RL] -> 互换 2/3
     * - 胎温告警 0x21410a51: [0=FL, 1=FR, 2=RL, 3=RR] -> 直取
     */
    fun buildSnapshot(
        rawPressure: FloatArray?,
        rawTemp: FloatArray?,
        rawPressureWarn: IntArray?,
        rawTempWarn: IntArray?,
        signalCode: Int?,
        isHalSupported: Boolean,
        isConnected: Boolean,
        lastUpdatedMs: Long
    ): TirePressureInfo {
        fun wheel(pIdx: Int, stdIdx: Int): WheelTireSnapshot {
            val p = rawPressure?.getOrNull(pIdx)?.takeIf { TireProps.isValidPressureBar(it) }
            val t = rawTemp?.getOrNull(stdIdx)?.takeIf { TireProps.isValidTempC(it) }
            val pw = rawPressureWarn?.getOrNull(pIdx) ?: 0
            val tw = rawTempWarn?.getOrNull(stdIdx) ?: 0
            return WheelTireSnapshot(
                pressureBar = p,
                temperatureC = t,
                pressureWarningCode = pw,
                tempWarningCode = tw
            )
        }

        return TirePressureInfo(
            frontLeft = wheel(pIdx = 0, stdIdx = 0),
            frontRight = wheel(pIdx = 1, stdIdx = 1),
            rearLeft = wheel(pIdx = 3, stdIdx = 2),
            rearRight = wheel(pIdx = 2, stdIdx = 3),
            signalCode = signalCode,
            isHalSupported = isHalSupported,
            isConnected = isConnected,
            lastUpdatedMs = lastUpdatedMs
        )
    }

    /**
     * 解析来自 ADB 调试广播的胎压/胎温模拟参数并投递给 CarGearManager
     */
    fun dispatchSimulatedIntent(context: android.content.Context, intent: android.content.Intent) {
        val flP = intent.getFloatExtra("fl_p", 2.45f)
        val frP = intent.getFloatExtra("fr_p", 2.43f)
        val rlP = intent.getFloatExtra("rl_p", 2.39f)
        val rrP = intent.getFloatExtra("rr_p", 2.40f)
        val flT = intent.getFloatExtra("fl_t", 35f)
        val frT = intent.getFloatExtra("fr_t", 36f)
        val rlT = intent.getFloatExtra("rl_t", 33f)
        val rrT = intent.getFloatExtra("rr_t", 34f)
        val signal = intent.getIntExtra("signal", 0)
        CarGearManager.getInstance(context).simulateTireInfo(
            flBar = flP, frBar = frP, rlBar = rlP, rrBar = rrP,
            flTempC = flT, frTempC = frT, rlTempC = rlT, rrTempC = rrT,
            signalCode = signal
        )
    }
}
