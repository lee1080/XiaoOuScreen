package com.car.xiaoouscreen.car

import kotlin.math.abs

/**
 * 胎压与胎温 HAL 解析器单元测试（后轮交叉重排、Float[] 拆箱、无效哨兵过滤）
 */
object CarTireParserTest {

    private fun check(condition: Boolean, message: String) {
        if (!condition) {
            throw AssertionError("Test failed: $message")
        }
    }

    private fun testRearWheelOrderAlignment() {
        // HAL 0x11610309 输出序为 [0=FL, 1=FR, 2=RR, 3=RL]
        val rawPressure = floatArrayOf(2.41f, 2.42f, 2.38f, 2.35f)
        // HAL 0x2161f048 输出序为 [0=FL, 1=FR, 2=RL, 3=RR]
        val rawTemp = floatArrayOf(31f, 32f, 35f, 38f)
        // HAL 0x21410a50 输出序为 [0=FL, 1=FR, 2=RR, 3=RL]
        val rawPressureWarn = intArrayOf(0, 0, 2, 0)
        // HAL 0x21410a51 输出序为 [0=FL, 1=FR, 2=RL, 3=RR]
        val rawTempWarn = intArrayOf(0, 0, 0, 1)

        val snap = CarTireParser.buildSnapshot(
            rawPressure = rawPressure,
            rawTemp = rawTemp,
            rawPressureWarn = rawPressureWarn,
            rawTempWarn = rawTempWarn,
            signalCode = 0,
            isHalSupported = true,
            isConnected = true,
            lastUpdatedMs = 1000L
        )

        check(abs((snap.frontLeft.pressureBar ?: 0f) - 2.41f) < 0.001f, "FL pressure mismatch")
        check(abs((snap.frontRight.pressureBar ?: 0f) - 2.42f) < 0.001f, "FR pressure mismatch")
        check(abs((snap.rearLeft.pressureBar ?: 0f) - 2.35f) < 0.001f, "RL pressure must come from raw[3]")
        check(abs((snap.rearRight.pressureBar ?: 0f) - 2.38f) < 0.001f, "RR pressure must come from raw[2]")

        check(abs((snap.rearLeft.temperatureC ?: 0f) - 35f) < 0.001f, "RL temp must come from raw[2]")
        check(abs((snap.rearRight.temperatureC ?: 0f) - 38f) < 0.001f, "RR temp must come from raw[3]")

        check(snap.rearLeft.pressureWarningCode == 0, "RL pressure warn must come from raw[3]")
        check(snap.rearRight.pressureWarningCode == 2, "RR pressure warn must come from raw[2]")
        check(snap.rearRight.tempWarningCode == 1, "RR temp warn must come from raw[3]")
        check(snap.rearRight.alertLevel == WheelAlertLevel.WARNING, "RR must be WARNING")
    }

    private fun testInvalidSentinelFilteringAndBoxedArrays() {
        val boxedPressures = arrayOf<Any>(2.45f, -1.0f, 0.0f, 2.30f)
        val boxedTemps = arrayOf<Any>(215.0f, 36.0f, -55.0f, 40.0f)
        val extractedP = CarTireParser.extractFloatArray4(boxedPressures)
        val extractedT = CarTireParser.extractFloatArray4(boxedTemps)

        check(extractedP != null && extractedT != null, "Boxed Float[] extraction should succeed")

        val snap = CarTireParser.buildSnapshot(
            rawPressure = extractedP,
            rawTemp = extractedT,
            rawPressureWarn = null,
            rawTempWarn = null,
            signalCode = 0,
            isHalSupported = true,
            isConnected = true,
            lastUpdatedMs = 2000L
        )

        check(snap.frontRight.pressureBar == null, "-1.0f sentinel pressure must be filtered out")
        check(snap.rearRight.pressureBar == null, "0.0f pressure must be filtered out")
        check(snap.frontLeft.pressureBar != null, "2.45f pressure should be valid")
        check(snap.rearLeft.pressureBar != null, "2.30f pressure should be valid")

        check(snap.frontLeft.temperatureC == null, "215.0f (0xFF-40) temp must be filtered out")
        check(snap.rearLeft.temperatureC == null, "-55.0f out-of-range temp must be filtered out")
        check(snap.frontRight.temperatureC == 36.0f, "36.0f temp should be valid")
        check(snap.rearRight.temperatureC == 40.0f, "40.0f temp should be valid")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        testRearWheelOrderAlignment()
        testInvalidSentinelFilteringAndBoxedArrays()
        println("ALL CarTireParserTest CHECKS PASSED (2/2 groups)")
    }
}
