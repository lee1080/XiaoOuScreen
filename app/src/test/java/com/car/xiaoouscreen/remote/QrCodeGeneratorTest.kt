package com.car.xiaoouscreen.remote

/**
 * QR 编码器独立自检脚本（与 VehiclePlatformDetectorTest 同架构，无需 JUnit 依赖）
 */
object QrCodeGeneratorTest {

    private fun check(condition: Boolean, message: String) {
        if (!condition) {
            throw AssertionError("Test failed: $message")
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val urls = listOf(
            "http://192.168.1.105:8088",
            "http://192.168.43.1:8088",
            "http://10.0.2.15:8090",
            "http://192.168.123.234:8088"
        )
        for (url in urls) {
            val matrix = QrCodeGenerator.encode(url)
            check(matrix != null, "QR matrix should not be null for $url")
            val m = matrix!!
            check(m.size >= 21, "QR size should be >= 21")
            check(m.modules.size == m.size * m.size, "Modules array size mismatch")
            check(m.get(3, 3), "Top-left finder center must be dark")
            check(m.get(m.size - 4, 3), "Top-right finder center must be dark")
            check(m.get(3, m.size - 4), "Bottom-left finder center must be dark")
            check(m.get(8, m.size - 8), "Dark module must be dark")
            val bits = buildString(m.size * m.size) {
                for (b in m.modules) append(if (b) '1' else '0')
            }
            println("QR_CHECK|$url|${m.size}|$bits")
        }
        println("ALL QrCodeGeneratorTest CHECKS PASSED (${urls.size}/${urls.size})")
    }
}
