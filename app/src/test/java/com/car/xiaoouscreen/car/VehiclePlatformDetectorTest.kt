package com.car.xiaoouscreen.car

/**
 * 车辆平台高优先级判断与差异化策略自检测试
 */
object VehiclePlatformDetectorTest {

    private fun check(condition: Boolean, message: String) {
        if (!condition) {
            throw AssertionError("Test failed: $message")
        }
    }

    private fun testSystemBuildDetection() {
        check(
            VehiclePlatformDetector.detectFromSystemBuild("B561P_D6_20230614193400") == VehicleModelType.IDD_PHEV,
            "B561P_ displayId should map to IDD_PHEV"
        )
        check(
            VehiclePlatformDetector.detectFromSystemBuild("b561p_custom") == VehicleModelType.IDD_PHEV,
            "Case-insensitive b561p should map to IDD_PHEV"
        )
        check(
            VehiclePlatformDetector.detectFromSystemBuild("B561_D6_20240607152840") == VehicleModelType.ICE,
            "B561_ displayId should map to ICE"
        )
        check(
            VehiclePlatformDetector.detectFromSystemBuild("TP1A.220624.014") == VehicleModelType.UNKNOWN,
            "Generic Android displayId should map to UNKNOWN"
        )
        check(
            VehiclePlatformDetector.detectFromSystemBuild(null) == VehicleModelType.UNKNOWN,
            "Null displayId should map to UNKNOWN"
        )
    }

    private fun testHalDetectionAndMultiplexedIds() {
        check(
            VehiclePlatformDetector.detectFromHalProperties(emptySet()) == VehicleModelType.UNKNOWN,
            "Empty HAL properties should map to UNKNOWN"
        )
        // 油车 HAL 包含复用冲突 ID (0x2140f46a 排气阀 / 0x2140f46b DMS重启)，但不含任何 iDD 指纹
        val iceHalIds = setOf(0x2160f315, 0x11600305, 0x2140f46a, 0x2140f46b, 0x2140f47e)
        check(
            VehiclePlatformDetector.detectFromHalProperties(iceHalIds) == VehicleModelType.ICE,
            "ICE HAL with multiplexed 0x2140f46a/b must still resolve to ICE"
        )

        val iddHalIds = setOf(0x2160f315, 0x11600305, 0x2160f51f, 0x2140f10c)
        check(
            VehiclePlatformDetector.detectFromHalProperties(iddHalIds) == VehicleModelType.IDD_PHEV,
            "HAL containing 0x2160f51f should resolve to IDD_PHEV"
        )
    }

    private fun testPriorityOrder() {
        // 1. HAL 优先级高于 SYSTEM_BUILD
        val halOverridesBuild = VehiclePlatformDetector.resolveProfile(
            displayId = "B561_D6_20240607152840",
            cabinPropIds = setOf(0x2160f315, 0x2160f503)
        )
        check(halOverridesBuild.modelType == VehicleModelType.IDD_PHEV, "HAL should override SYSTEM_BUILD")
        check(halOverridesBuild.source == VehicleDetectionSource.HAL_CAPABILITY, "Source should be HAL_CAPABILITY")

        // 2. DEBUG_OVERRIDE 优先级最高
        val debugOverridesAll = VehiclePlatformDetector.resolveProfile(
            displayId = "B561P_D6_20230614193400",
            cabinPropIds = setOf(0x2160f315, 0x2160f503),
            debugOverride = VehicleModelType.ICE
        )
        check(debugOverridesAll.modelType == VehicleModelType.ICE, "DEBUG_OVERRIDE should win over HAL & build")
        check(debugOverridesAll.source == VehicleDetectionSource.DEBUG_OVERRIDE, "Source should be DEBUG_OVERRIDE")

        // 3. 无 HAL 清单时回退 SYSTEM_BUILD
        val preConnectIce = VehiclePlatformDetector.resolveProfile(
            displayId = "B561_D6_20240607152840"
        )
        check(preConnectIce.modelType == VehicleModelType.ICE, "Pre-connect should use SYSTEM_BUILD")
        check(preConnectIce.source == VehicleDetectionSource.SYSTEM_BUILD, "Source should be SYSTEM_BUILD")
    }

    private fun testDifferentiatedPropertyStrategies() {
        val iceProfile = VehiclePlatformDetector.resolveProfile(
            displayId = "B561_D6_20240607152840",
            cabinPropIds = setOf(0x2160f315, 0x11600305, 0x2140f46a, 0x2140f46b)
        )
        check(
            VehiclePlatformDetector.buildCabinBatterySubscribeIds(iceProfile).isEmpty(),
            "ICE without SOH in HAL should not subscribe Cabin battery props"
        )
        check(
            VehiclePlatformDetector.buildCabinPowerSubscribeIds(iceProfile).isEmpty(),
            "ICE must not subscribe hybrid power props"
        )
        check(
            VehiclePlatformDetector.buildCabinRpmSubscribeIds(iceProfile).contentEquals(intArrayOf(0x2160f315, 0x11600305)),
            "ICE RPM subscriptions should only include engine RPM IDs"
        )

        val iddProfile = VehiclePlatformDetector.resolveProfile(
            displayId = "B561P_D6_20230614193400",
            cabinPropIds = setOf(
                0x2160f51f, 0x2140f10c, 0x2160f315, 0x11600305,
                0x2160f47d, 0x2160f47e, 0x2140f45f, 0x2140f51d,
                0x2160f503, 0x2160f502, 0x2140f46a, 0x2140f4ad, 0x2140f46b
            )
        )
        check(
            VehiclePlatformDetector.buildCabinBatterySubscribeIds(iddProfile).contentEquals(intArrayOf(0x2160f51f, 0x2140f10c)),
            "iDD should subscribe PHEV 12V ADC & SOH"
        )
        check(
            VehiclePlatformDetector.buildCabinRpmSubscribeIds(iddProfile).size == 6,
            "iDD should subscribe engine + motor shaft + powerModeFeedback + evModSts"
        )
        check(
            VehiclePlatformDetector.buildCabinPowerSubscribeIds(iddProfile).size == 5,
            "iDD should subscribe all 5 power/energy flow props"
        )

        val unknownProfile = VehiclePlatformDetector.resolveProfile(displayId = "Emulator")
        val unknownPower = VehiclePlatformDetector.buildCabinPowerSubscribeIds(unknownProfile).toSet()
        check(
            0x2140f46a !in unknownPower && 0x2140f46b !in unknownPower,
            "Unknown profile must exclude multiplexed 0x2140f46a/0x2140f46b"
        )
    }

    private fun testSlotModuleDifferentiation() {
        val iceModules = com.car.xiaoouscreen.ui.slot.XiaoOuSlotType.selectableModulesFor(VehicleModelType.ICE)
        val iddModules = com.car.xiaoouscreen.ui.slot.XiaoOuSlotType.selectableModulesFor(VehicleModelType.IDD_PHEV)
        check(
            com.car.xiaoouscreen.ui.slot.XiaoOuSlotType.MOTOR_POWER !in iceModules,
            "ICE vehicles must exclude MOTOR_POWER slot"
        )
        check(
            com.car.xiaoouscreen.ui.slot.XiaoOuSlotType.MOTOR_POWER in iddModules,
            "iDD PHEV vehicles must keep MOTOR_POWER slot"
        )
        check(
            com.car.xiaoouscreen.ui.slot.XiaoOuSlotType.fallbackIfUnsupported(
                com.car.xiaoouscreen.ui.slot.XiaoOuSlotType.MOTOR_POWER,
                VehicleModelType.ICE,
                com.car.xiaoouscreen.ui.slot.XiaoOuSlotType.WEATHER
            ) == com.car.xiaoouscreen.ui.slot.XiaoOuSlotType.RPM,
            "ICE fallback for MOTOR_POWER should switch to RPM"
        )
        check(
            com.car.xiaoouscreen.ui.slot.XiaoOuSlotType.CABIN_TEMP !in iceModules &&
                com.car.xiaoouscreen.ui.slot.XiaoOuSlotType.CABIN_TEMP !in iddModules &&
                com.car.xiaoouscreen.ui.slot.XiaoOuSlotType.CABIN_TEMP !in com.car.xiaoouscreen.ui.slot.XiaoOuSlotType.selectableModulesFor(VehicleModelType.UNKNOWN) &&
                com.car.xiaoouscreen.ui.slot.XiaoOuSlotType.CABIN_TEMP !in com.car.xiaoouscreen.ui.slot.XiaoOuSlotType.selectableModules,
            "CABIN_TEMP should be retired from selectable modules and merged into WEATHER"
        )
        check(
            com.car.xiaoouscreen.ui.slot.XiaoOuSlotType.fallbackIfUnsupported(
                com.car.xiaoouscreen.ui.slot.XiaoOuSlotType.CABIN_TEMP,
                VehicleModelType.UNKNOWN,
                com.car.xiaoouscreen.ui.slot.XiaoOuSlotType.RPM
            ) == com.car.xiaoouscreen.ui.slot.XiaoOuSlotType.WEATHER,
            "Legacy CABIN_TEMP should migrate to WEATHER"
        )
    }

    @JvmStatic
    fun main(args: Array<String>) {
        testSystemBuildDetection()
        testHalDetectionAndMultiplexedIds()
        testPriorityOrder()
        testDifferentiatedPropertyStrategies()
        testSlotModuleDifferentiation()
        println("ALL VehiclePlatformDetectorTest CHECKS PASSED (5/5 groups)")
    }
}
