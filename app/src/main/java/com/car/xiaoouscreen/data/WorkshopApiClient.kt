package com.car.xiaoouscreen.data

import android.content.Context
import com.car.xiaoouscreen.security.XiaoOuHmacSigner
import com.carlyrics.util.AppLogger
import com.carlyrics.util.SharedNetwork
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * 小欧屏官网创意工坊 / 萌宠商店 API 客户端
 *
 * 严格遵循《官网API接入文档》：
 * - 基址：https://xiaoou.404060.xyz
 * - 列表分页：GET /api/v1/workshop/items?category=...&page=...&pageSize=...&q=...
 * - 限时下载票据：POST /api/v1/download/ticket (HMAC-SHA256 签名，禁止拼接裸直链)
 */
object WorkshopApiClient {

    private const val TAG = "WorkshopApiClient"
    const val BASE_URL = "https://xiaoou.404060.xyz"

    data class WorkshopItem(
        val id: Int,
        val category: String,
        val categoryLabel: String,
        val title: String,
        val author: String,
        val description: String,
        val mediaType: String,
        val previewUrl: String,
        val fullPreviewUrl: String,
        val fileName: String,
        val fileSize: String,
        val resolution: String,
        val version: String,
        val tags: List<String>,
        val downloads: Int,
        val isFeatured: Boolean,
        val createdAt: String,
        val updatedAt: String,
        val hasFile: Boolean,
        val hasCloud: Boolean,
        val cloudProvider: String
    ) {
        val isCloudOnly: Boolean
            get() = !hasFile && hasCloud
    }

    data class WorkshopPageResult(
        val items: List<WorkshopItem>,
        val total: Int,
        val page: Int,
        val pageSize: Int,
        val totalPages: Int
    )

    data class DownloadTicket(
        val itemId: Int,
        val kind: String,
        val url: String,
        val expiresIn: Int,
        val cdnSigned: Boolean,
        val cloudProvider: String,
        val cloudUrl: String,
        val cloudCode: String
    )

    private val apiHttpClient by lazy {
        SharedNetwork.baseOkHttpClient.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .build()
    }

    private val downloadHttpClient by lazy {
        SharedNetwork.baseOkHttpClient.newBuilder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .callTimeout(5, TimeUnit.MINUTES)
            .build()
    }

    fun resolveFullUrl(rawPathOrUrl: String): String {
        val trimmed = rawPathOrUrl.trim()
        if (trimmed.isEmpty()) return ""
        if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            return trimmed
        }
        val normalized = trimmed.trimStart('/')
        val encodedPath = normalized.split('/').joinToString("/") { seg ->
            if (seg.isEmpty() || seg.all { it.code in 0x20..0x7E && it != ' ' }) {
                seg
            } else {
                URLEncoder.encode(seg, "UTF-8").replace("+", "%20")
            }
        }
        return "$BASE_URL/$encodedPath"
    }

    fun fetchWorkshopItems(
        context: Context,
        category: String = "pet_pack",
        page: Int = 1,
        pageSize: Int = 10,
        query: String = ""
    ): Result<WorkshopPageResult> {
        return try {
            val safePage = page.coerceAtLeast(1)
            val safeSize = pageSize.coerceIn(1, 50)
            val queryParams = buildString {
                append("category=").append(URLEncoder.encode(category, "UTF-8"))
                append("&page=").append(safePage)
                append("&pageSize=").append(safeSize)
                val qTrim = query.trim()
                if (qTrim.isNotEmpty()) {
                    append("&q=").append(URLEncoder.encode(qTrim, "UTF-8"))
                }
            }
            val pathWithQuery = "/api/v1/workshop/items?$queryParams"
            val signHeaders = XiaoOuHmacSigner.signHeaders(context, "GET", pathWithQuery)

            val reqBuilder = Request.Builder()
                .url("$BASE_URL$pathWithQuery")
                .get()
                .header("Accept", "application/json")
            signHeaders.forEach { (k, v) -> reqBuilder.header(k, v) }

            apiHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
                val rawBody = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val errMsg = parseErrorMessage(rawBody, "请求商店列表失败 (HTTP ${resp.code})")
                    return Result.failure(IllegalStateException(errMsg))
                }
                val json = JSONObject(rawBody)
                if (!json.optBoolean("ok", false)) {
                    val errMsg = json.optString("error", "获取商店列表失败")
                    return Result.failure(IllegalStateException(errMsg))
                }
                val arr = json.optJSONArray("items")
                val items = ArrayList<WorkshopItem>()
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val previewRel = obj.optString("preview_url", "").trim()
                        val tagsArr = obj.optJSONArray("tags")
                        val tags = ArrayList<String>()
                        if (tagsArr != null) {
                            for (j in 0 until tagsArr.length()) {
                                val t = tagsArr.optString(j, "").trim()
                                if (t.isNotEmpty()) tags.add(t)
                            }
                        }
                        items.add(
                            WorkshopItem(
                                id = obj.optInt("id", 0),
                                category = obj.optString("category", category),
                                categoryLabel = obj.optString("category_label", ""),
                                title = obj.optString("title", "未命名资源"),
                                author = obj.optString("author", ""),
                                description = obj.optString("description", ""),
                                mediaType = obj.optString("media_type", ""),
                                previewUrl = previewRel,
                                fullPreviewUrl = resolveFullUrl(previewRel),
                                fileName = obj.optString("file_name", ""),
                                fileSize = obj.optString("file_size", ""),
                                resolution = obj.optString("resolution", ""),
                                version = obj.optString("version", "1.0"),
                                tags = tags,
                                downloads = obj.optInt("downloads", 0),
                                isFeatured = obj.optBoolean("is_featured", false),
                                createdAt = obj.optString("created_at", ""),
                                updatedAt = obj.optString("updated_at", ""),
                                hasFile = obj.optBoolean("has_file", false),
                                hasCloud = obj.optBoolean("has_cloud", false),
                                cloudProvider = obj.optString("cloud_provider", "")
                            )
                        )
                    }
                }
                Result.success(
                    WorkshopPageResult(
                        items = items,
                        total = json.optInt("total", items.size),
                        page = json.optInt("page", safePage),
                        pageSize = json.optInt("pageSize", safeSize),
                        totalPages = json.optInt("totalPages", 1).coerceAtLeast(1)
                    )
                )
            }
        } catch (t: Throwable) {
            AppLogger.w(TAG, "fetchWorkshopItems failed: ${t.message}")
            Result.failure(t)
        }
    }

    fun createDownloadTicket(context: Context, itemId: Int): Result<DownloadTicket> {
        return try {
            val pathWithQuery = "/api/v1/download/ticket"
            val bodyJson = JSONObject().put("itemId", itemId).toString()
            val bodyBytes = bodyJson.toByteArray(Charsets.UTF_8)
            val signHeaders = XiaoOuHmacSigner.signHeaders(context, "POST", pathWithQuery, bodyBytes)
            if (signHeaders.isEmpty()) {
                return Result.failure(IllegalStateException("应用签名校验未就绪，无法申请下载凭证"))
            }

            val reqBuilder = Request.Builder()
                .url("$BASE_URL$pathWithQuery")
                .post(bodyBytes.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .header("Accept", "application/json")
            signHeaders.forEach { (k, v) -> reqBuilder.header(k, v) }

            apiHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
                val rawBody = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val errMsg = parseErrorMessage(rawBody, "申请下载凭证失败 (HTTP ${resp.code})")
                    return Result.failure(IllegalStateException(errMsg))
                }
                val json = JSONObject(rawBody)
                if (!json.optBoolean("ok", false)) {
                    val errMsg = json.optString("error", "申请下载凭证失败")
                    return Result.failure(IllegalStateException(errMsg))
                }
                Result.success(
                    DownloadTicket(
                        itemId = json.optInt("itemId", itemId),
                        kind = json.optString("kind", "file"),
                        url = json.optString("url", ""),
                        expiresIn = json.optInt("expiresIn", 600),
                        cdnSigned = json.optBoolean("cdnSigned", false),
                        cloudProvider = json.optString("cloudProvider", ""),
                        cloudUrl = json.optString("cloudUrl", ""),
                        cloudCode = json.optString("cloudCode", "")
                    )
                )
            }
        } catch (t: Throwable) {
            AppLogger.w(TAG, "createDownloadTicket failed (itemId=$itemId): ${t.message}")
            Result.failure(t)
        }
    }

    /**
     * 使用限时签名 URL 流式下载资源到本地文件（注意：ticket 返回的 url 已做好 percent-encode，严禁二次编码）
     */
    fun downloadTicketFile(
        signedUrl: String,
        targetFile: File,
        onProgress: (Int) -> Unit
    ): Result<File> {
        return try {
            val request = Request.Builder()
                .url(signedUrl)
                .get()
                .build()

            downloadHttpClient.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return Result.failure(IllegalStateException("下载资源失败 (HTTP ${resp.code})，请重试"))
                }
                val body = resp.body ?: return Result.failure(IllegalStateException("下载响应内容为空"))
                val totalBytes = body.contentLength()
                targetFile.parentFile?.mkdirs()

                body.byteStream().use { input ->
                    FileOutputStream(targetFile).use { output ->
                        val buffer = ByteArray(16 * 1024)
                        var readBytes: Int
                        var downloaded = 0L
                        var lastPct = -1
                        while (input.read(buffer).also { readBytes = it } != -1) {
                            output.write(buffer, 0, readBytes)
                            downloaded += readBytes
                            if (totalBytes > 0L) {
                                val pct = ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                                if (pct != lastPct) {
                                    lastPct = pct
                                    onProgress(pct)
                                }
                            }
                        }
                        output.flush()
                    }
                }
            }
            if (!targetFile.exists() || targetFile.length() <= 0L) {
                return Result.failure(IllegalStateException("下载文件为空"))
            }
            onProgress(100)
            Result.success(targetFile)
        } catch (t: Throwable) {
            AppLogger.w(TAG, "downloadTicketFile failed: ${t.message}")
            try {
                if (targetFile.exists()) targetFile.delete()
            } catch (_: Throwable) {}
            Result.failure(t)
        }
    }

    private fun parseErrorMessage(rawBody: String, fallback: String): String {
        return try {
            val obj = JSONObject(rawBody)
            obj.optString("error", "").takeIf { it.isNotBlank() } ?: fallback
        } catch (_: Throwable) {
            fallback
        }
    }
}
