package com.car.xiaoouscreen.security

import android.content.Context

/**
 * 官网 API HMAC-SHA256 请求签名器（底层密钥存储、APK 签名指纹校验与摘要运算均在 Native .so 中完成）
 */
object XiaoOuHmacSigner {

    private const val KEY_ID = "xiaoou-app"

    @Volatile
    private var nativeLoaded = false

    init {
        try {
            System.loadLibrary("xiaoou_sign")
            nativeLoaded = true
        } catch (_: Throwable) {
            nativeLoaded = false
        }
    }

    private external fun nativeSignPayload(
        context: Context,
        method: String,
        pathWithQuery: String,
        timestamp: String,
        body: ByteArray
    ): String

    fun isReady(): Boolean = nativeLoaded

    fun signHeaders(
        context: Context,
        method: String,
        pathWithQuery: String,
        body: ByteArray = ByteArray(0)
    ): Map<String, String> {
        if (!nativeLoaded) return emptyMap()
        val appCtx = context.applicationContext ?: context
        val ts = (System.currentTimeMillis() / 1000L).toString()
        val sign = try {
            nativeSignPayload(appCtx, method, pathWithQuery, ts, body)
        } catch (_: Throwable) {
            ""
        }
        if (sign.isBlank()) return emptyMap()
        return mapOf(
            "X-XiaoOu-Key" to KEY_ID,
            "X-XiaoOu-Timestamp" to ts,
            "X-XiaoOu-Sign" to sign
        )
    }
}
