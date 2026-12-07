package com.car.xiaoouscreen.car

import android.os.Build
import java.util.Locale

/**
 * 车辆动力平台类型枚举（用于跨车型差异化接入与功能复用）
 */
enum class VehicleModelType(val displayLabel: String) {
    UNKNOWN("未知/通用车型"),
    ICE("欧尚 Z6 纯燃油 (B561)"),
    IDD_PHEV("欧尚 Z6 iDD 插电混动 (B561P)")
}

/**
 * 车型判定来源与优先级（数值越大优先级越高）
 */
enum class VehicleDetectionSource(val priority: Int, val label: String) {
    NONE(0, "未识别"),
    SYSTEM_BUILD(1, "系统固件标识"),
    HAL_CAPABILITY(2, "Vehicle HAL 属性能力"),
    DEBUG_OVERRIDE(3, "调试手动覆写")
}

/**
 * 车辆平台识别结果与支持属性画像（线程安全不可变快照）
 */
data class VehicleModelProfile(
    val modelType: VehicleModelType = VehicleModelType.UNKNOWN,
    val source: VehicleDetectionSource = VehicleDetectionSource.NONE,
    val supportedCabinPropertyIds: Set<Int> = emptySet(),
    val supportedMcuPropertyIds: Set<Int> = emptySet(),
    val displayId: String = ""
) {
    val isIddHybrid: Boolean
        get() = modelType == VehicleModelType.IDD_PHEV

    val isIceVehicle: Boolean
        get() = modelType == VehicleModelType.ICE

    val isResolved: Boolean
        get() = modelType != VehicleModelType.UNKNOWN

    /**
     * 判断 Cabin 通道是否支持指定属性；若 HAL 未暴露能力清单（空集），返回 true 以保持保守兼容。
     */
    fun supportsCabinProperty(propId: Int): Boolean {
        return supportedCabinPropertyIds.isEmpty() || propId in supportedCabinPropertyIds
    }

    /**
     * 判断 MCU 通道是否支持指定属性；若 HAL 未暴露能力清单（空集），返回 true 以保持保守兼容。
     */
    fun supportsMcuProperty(propId: Int): Boolean {
        return supportedMcuPropertyIds.isEmpty() || propId in supportedMcuPropertyIds
    }
}

/**
 * 欧尚 Z6 油车 (B561) vs iDD 混动 (B561P) 高优先级车型判定与差异化策略器
 *
 * 判定优先级（高 -> 低）：
 * 1. DEBUG_OVERRIDE：开发调试手动指定
 * 2. HAL_CAPABILITY：CarService 连通后通过 getPropertyList() 探测底层 Vehicle HAL 实际暴露的 iDD 专有指纹属性
 *    （规避油车与混动间 0x2140f4xx 扩展属性 ID 复用冲突，如 0x2140f46a/0x2140f46b）
 * 3. SYSTEM_BUILD：App 启动即刻依据 Build.DISPLAY / ro.build.display.id（"B561P" vs "B561_"）完成零延迟预判
 */
object VehiclePlatformDetector {

    /**
     * iDD 混动 Vehicle HAL 独有且油车 HAL 绝对不存在的指纹属性 ID：
     * - 0x2160f51f: ID_MCU_REPORT_AIO_BAT_ADC (PHEV 12V ADC 电压)
     * - 0x2160f503: ID_BMS_BATTU (高压母线电压)
     * - 0x2160f502: ID_BMS_BATTI (高压母线电流)
     * - 0x2140f51d: ID_PCU_EVMODSTS (EV/HEV 模式状态)
     * - 0x2160f47d: ID_TCU_INPUTSHAFTSPEED1 (蓝鲸三离合输入轴1转速)
     * - 0x2160f47e: ID_TCU_INPUTSHAFTSPEED2 (蓝鲸三离合输入轴2转速)
     */
    val IDD_FINGERPRINT_PROPERTY_IDS: Set<Int> = setOf(
        0x2160f51f,
        0x2160f503,
        0x2160f502,
        0x2140f51d,
        0x2160f47d,
        0x2160f47e
    )

    /**
     * 静态系统标识预判（对应原厂 B561_Settings Utils.isPHEVModel 与固件 build.prop）
     */
    fun detectFromSystemBuild(
        displayId: String?,
        buildId: String? = null,
        productName: String? = null
    ): VehicleModelType {
        val candidates = listOfNotNull(displayId, buildId, productName)
            .map { it.trim().uppercase(Locale.ROOT) }
            .filter { it.isNotEmpty() }

        for (candidate in candidates) {
            if (candidate.contains("B561P")) {
                return VehicleModelType.IDD_PHEV
            }
        }
        val primaryDisplay = (displayId ?: "").trim().uppercase(Locale.ROOT)
        if (primaryDisplay.startsWith("B561_") ||
            (primaryDisplay.contains("B561") && !primaryDisplay.contains("B561P"))
        ) {
            return VehicleModelType.ICE
        }
        return VehicleModelType.UNKNOWN
    }

    /**
     * 权威 HAL 能力探测：仅根据 CarCabinManager.getPropertyList() 暴露的属性 ID 集合判定。
     */
    fun detectFromHalProperties(cabinPropIds: Set<Int>): VehicleModelType {
        if (cabinPropIds.isEmpty()) return VehicleModelType.UNKNOWN
        return if (cabinPropIds.any { it in IDD_FINGERPRINT_PROPERTY_IDS }) {
            VehicleModelType.IDD_PHEV
        } else {
            VehicleModelType.ICE
        }
    }

    /**
     * 综合高优先级决策生成最新车型画像
     */
    fun resolveProfile(
        displayId: String?,
        buildId: String? = null,
        productName: String? = null,
        cabinPropIds: Set<Int> = emptySet(),
        mcuPropIds: Set<Int> = emptySet(),
        debugOverride: VehicleModelType? = null
    ): VehicleModelProfile {
        val normalizedDisplay = (displayId ?: "").trim()
        if (debugOverride != null && debugOverride != VehicleModelType.UNKNOWN) {
            return VehicleModelProfile(
                modelType = debugOverride,
                source = VehicleDetectionSource.DEBUG_OVERRIDE,
                supportedCabinPropertyIds = cabinPropIds,
                supportedMcuPropertyIds = mcuPropIds,
                displayId = normalizedDisplay
            )
        }

        val halType = detectFromHalProperties(cabinPropIds)
        if (halType != VehicleModelType.UNKNOWN) {
            return VehicleModelProfile(
                modelType = halType,
                source = VehicleDetectionSource.HAL_CAPABILITY,
                supportedCabinPropertyIds = cabinPropIds,
                supportedMcuPropertyIds = mcuPropIds,
                displayId = normalizedDisplay
            )
        }

        val buildType = detectFromSystemBuild(displayId, buildId, productName)
        if (buildType != VehicleModelType.UNKNOWN) {
            return VehicleModelProfile(
                modelType = buildType,
                source = VehicleDetectionSource.SYSTEM_BUILD,
                supportedCabinPropertyIds = cabinPropIds,
                supportedMcuPropertyIds = mcuPropIds,
                displayId = normalizedDisplay
            )
        }

        return VehicleModelProfile(
            modelType = VehicleModelType.UNKNOWN,
            source = VehicleDetectionSource.NONE,
            supportedCabinPropertyIds = cabinPropIds,
            supportedMcuPropertyIds = mcuPropIds,
            displayId = normalizedDisplay
        )
    }

    /**
     * 读取系统ro.build.display.id 与 Build.DISPLAY，保证非标准 ROM 下也能拿到最新显示版本号
     */
    fun readRuntimeSystemDisplayId(): String {
        val sysProp = runCatching {
            val spClass = Class.forName("android.os.SystemProperties")
            val getMethod = spClass.getMethod("get", String::class.java, String::class.java)
            getMethod.invoke(null, "ro.build.display.id", "") as? String
        }.getOrNull().orEmpty().trim()
        if (sysProp.isNotEmpty()) return sysProp
        return runCatching { Build.DISPLAY.orEmpty().trim() }.getOrDefault("")
    }

    /**
     * 生成当前车型对应的 Cabin 12V 蓄电池订阅属性列表（按车型与 HAL 支持清单裁剪）
     */
    fun buildCabinBatterySubscribeIds(profile: VehicleModelProfile): IntArray {
        val candidates = when (profile.modelType) {
            VehicleModelType.ICE -> intArrayOf(
                CarGearManager.ID_BCM_SOH_LIFE_PERCENT
            )
            VehicleModelType.IDD_PHEV, VehicleModelType.UNKNOWN -> intArrayOf(
                CarGearManager.ID_MCU_REPORT_AIO_BAT_ADC,
                CarGearManager.ID_BODY_BATTERY_VOLTAGE_EMS,
                CarGearManager.ID_BCM_SOH_LIFE_PERCENT,
                CarGearManager.ID_BODY_BATTERY_SOC_LOW
            )
        }
        if (profile.supportedCabinPropertyIds.isEmpty()) return candidates
        return candidates.filter { it in profile.supportedCabinPropertyIds }.toIntArray()
    }

    /**
     * 生成当前车型对应的 Cabin 转速订阅属性列表
     */
    fun buildCabinRpmSubscribeIds(profile: VehicleModelProfile): IntArray {
        val candidates = when (profile.modelType) {
            VehicleModelType.ICE -> intArrayOf(
                CarGearManager.ID_ENGINE_RPM_SPEED,
                CarGearManager.ID_ENGINE_RPM
            )
            VehicleModelType.IDD_PHEV -> intArrayOf(
                CarGearManager.ID_ENGINE_RPM_SPEED,
                CarGearManager.ID_ENGINE_RPM,
                CarGearManager.ID_TCU_INPUTSHAFTSPEED1,
                CarGearManager.ID_TCU_INPUTSHAFTSPEED2,
                CarGearManager.ID_PCU_POWERMODE_FEEDBACK,
                CarGearManager.ID_PCU_EVMODSTS
            )
            VehicleModelType.UNKNOWN -> intArrayOf(
                CarGearManager.ID_ENGINE_RPM_SPEED,
                CarGearManager.ID_ENGINE_RPM,
                CarGearManager.ID_TCU_INPUTSHAFTSPEED1,
                CarGearManager.ID_TCU_INPUTSHAFTSPEED2,
                CarGearManager.ID_PCU_EVMODSTS
            )
        }
        if (profile.supportedCabinPropertyIds.isEmpty()) return candidates
        return candidates.filter { it in profile.supportedCabinPropertyIds }.toIntArray()
    }

    /**
     * 生成当前车型对应的 Cabin 混动电机功率订阅属性列表（纯油车返回空数组）
     */
    fun buildCabinPowerSubscribeIds(profile: VehicleModelProfile): IntArray {
        if (profile.isIceVehicle) return intArrayOf()
        val candidates = intArrayOf(
            CarGearManager.ID_BMS_BATTU,
            CarGearManager.ID_BMS_BATTI,
            CarGearManager.ID_PCU_SYSEGY_FLOW,
            CarGearManager.ID_PCU_IPDRVEGY_IND,
            CarGearManager.ID_PCU_SOC_DSP
        )
        if (profile.supportedCabinPropertyIds.isEmpty()) {
            // 未知车型且无 HAL 清单时，绝不盲目订阅在油车上存在 ID 冲突的 0x2140f46a / 0x2140f46b
            return intArrayOf(
                CarGearManager.ID_BMS_BATTU,
                CarGearManager.ID_BMS_BATTI,
                CarGearManager.ID_PCU_IPDRVEGY_IND
            )
        }
        return candidates.filter { it in profile.supportedCabinPropertyIds }.toIntArray()
    }
}
