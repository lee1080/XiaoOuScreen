package com.car.xiaoouscreen.remote

import android.content.Context
import android.net.Uri
import com.carlyrics.util.AppLogger
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 车规级轻量嵌入式 HTTP/1.1 + SSE 服务
 * 仅监听局域网请求（供同局域网手机浏览器扫码配置小欧屏），无任何第三方框架依赖。
 *
 * 支持：
 * - 静态资源托管 (`assets/mobile_settings/`)
 * - JSON 状态查询 & 动作执行 (`/api/state`, `/api/action`)
 * - Server-Sent Events 实时双向状态推送 (`/api/events`)
 * - 大文件流式上传 (`/api/pet/import` 支持 120MB `.zip`，`/api/lyrics/source/parse-file` 支持 15MB `.js/.json/.zip`)
 * - 调试日志预览与直连下载 (`/api/logs/preview`, `/api/logs/download`)
 */
class RemoteSettingsServer(
    private val context: Context,
    private val handler: RequestHandler
) {
    interface RequestHandler {
        fun getStateJson(): String
        fun handleAction(bodyJson: String): ActionResponse
        fun importCutePetFile(file: File, originalFileName: String): ActionResponse
        fun parseLyricsSourceFile(file: File, originalFileName: String): ActionResponse
        fun getPetPreviewFile(petId: String): File?
        fun getLogPreviewJson(): String
        fun getLogDownloadBytes(): ByteArray
        fun onClientCountChanged(count: Int)
    }

    data class ActionResponse(
        val statusCode: Int = 200,
        val jsonBody: String
    )

    companion object {
        private const val TAG = "RemoteSettingsServer"
        private const val DEFAULT_PORT = 8088
        private const val MAX_PORT_TRIES = 10
        private const val MAX_JSON_BODY_BYTES = 2L * 1024 * 1024
        private const val MAX_LYRIC_UPLOAD_BYTES = 15L * 1024 * 1024
        private const val MAX_PET_UPLOAD_BYTES = 120L * 1024 * 1024
    }

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var executor: ExecutorService? = null
    private val sseSubscribers = CopyOnWriteArrayList<LinkedBlockingQueue<String>>()

    @Volatile
    var boundPort: Int = DEFAULT_PORT
        private set

    @Volatile
    var sessionToken: String = ""
        private set

    fun isRunning(): Boolean = running.get()

    private fun generateSessionToken(): String {
        val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789"
        val rng = SecureRandom()
        return buildString(12) {
            repeat(12) {
                append(alphabet[rng.nextInt(alphabet.length)])
            }
        }
    }

    private fun isAuthorized(headers: Map<String, String>, query: Map<String, String>): Boolean {
        val expected = sessionToken
        if (expected.isBlank()) return false
        val provided = headers["x-xiaoou-token"]?.trim()?.takeIf { it.isNotEmpty() }
            ?: query["token"]?.trim().orEmpty()
        if (provided.isEmpty()) return false
        return MessageDigest.isEqual(
            expected.toByteArray(Charsets.UTF_8),
            provided.toByteArray(Charsets.UTF_8)
        )
    }

    fun start(): Int {
        if (running.get()) return boundPort

        sessionToken = generateSessionToken()

        var socket: ServerSocket? = null
        var chosenPort = DEFAULT_PORT
        for (offset in 0 until MAX_PORT_TRIES) {
            val candidate = DEFAULT_PORT + offset
            try {
                socket = ServerSocket(candidate, 50).apply {
                    reuseAddress = true
                }
                chosenPort = candidate
                break
            } catch (_: IOException) {
                // 端口占用，继续尝试下一个端口
            }
        }
        if (socket == null) {
            socket = ServerSocket(0, 50).apply { reuseAddress = true }
            chosenPort = socket.localPort
        }

        serverSocket = socket
        boundPort = chosenPort
        running.set(true)
        executor = java.util.concurrent.ThreadPoolExecutor(
            2,
            8,
            30L,
            TimeUnit.SECONDS,
            java.util.concurrent.LinkedBlockingQueue(64),
            { r -> Thread(r, "XiaoOuRemoteHttp-Worker").apply { isDaemon = true } },
            java.util.concurrent.ThreadPoolExecutor.DiscardOldestPolicy()
        )

        acceptThread = Thread({
            AppLogger.i(TAG, "手机端设置 HTTP 服务已启动，监听端口: $boundPort")
            while (running.get()) {
                try {
                    val client = socket.accept()
                    executor?.execute { handleClient(client) }
                } catch (_: SocketException) {
                    break
                } catch (e: Throwable) {
                    if (running.get()) {
                        AppLogger.w(TAG, "Accept client error: ${e.message}")
                    }
                }
            }
        }, "XiaoOuRemoteHttp-Accept").apply {
            isDaemon = true
            start()
        }
        return boundPort
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        try {
            serverSocket?.close()
        } catch (_: Throwable) {}
        serverSocket = null
        sseSubscribers.forEach { it.offer("__CLOSE__") }
        sseSubscribers.clear()
        handler.onClientCountChanged(0)
        try {
            executor?.shutdownNow()
        } catch (_: Throwable) {}
        executor = null
        acceptThread = null
        AppLogger.i(TAG, "手机端设置 HTTP 服务已停止")
    }

    fun broadcastStateRevision(revision: Long) {
        if (!running.get() || sseSubscribers.isEmpty()) return
        val payload = "event: state\ndata: {\"rev\":$revision}\n\n"
        for (queue in sseSubscribers) {
            if (queue.size > 16) {
                queue.clear()
            }
            queue.offer(payload)
        }
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = 20_000
            socket.tcpNoDelay = true
            val input = BufferedInputStream(socket.getInputStream(), 16 * 1024)
            val output = socket.getOutputStream()

            val requestLine = readAsciiLine(input) ?: return
            val parts = requestLine.trim().split(' ')
            if (parts.size < 2) {
                sendText(output, 400, "text/plain; charset=utf-8", "Bad Request")
                return
            }

            val method = parts[0].uppercase(Locale.US)
            val rawTarget = parts[1]
            val qIdx = rawTarget.indexOf('?')
            val path = if (qIdx >= 0) rawTarget.substring(0, qIdx) else rawTarget
            val query = if (qIdx >= 0) parseQuery(rawTarget.substring(qIdx + 1)) else emptyMap()

            val headers = HashMap<String, String>()
            while (true) {
                val line = readAsciiLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val key = line.substring(0, colon).trim().lowercase(Locale.US)
                    val value = line.substring(colon + 1).trim()
                    headers[key] = value
                }
            }

            if (method == "OPTIONS") {
                sendCorsPreflight(output)
                return
            }

            if (path.startsWith("/api/") && !isAuthorized(headers, query)) {
                sendJson(output, 401, errorJson("访问口令无效或已过期，请重新扫描车机二维码"))
                return
            }

            when {
                method == "GET" && (path == "/" || path == "/index.html") -> {
                    serveAsset(output, "mobile_settings/index.html", "text/html; charset=utf-8")
                }
                method == "GET" && path == "/style.css" -> {
                    serveAsset(output, "mobile_settings/style.css", "text/css; charset=utf-8")
                }
                method == "GET" && path == "/app.js" -> {
                    serveAsset(output, "mobile_settings/app.js", "application/javascript; charset=utf-8")
                }
                method == "GET" && path == "/api/state" -> {
                    sendJson(output, 200, handler.getStateJson())
                }
                method == "GET" && path == "/api/events" -> {
                    handleSseConnection(socket, output)
                }
                method == "GET" && path == "/api/pet/preview" -> {
                    val petId = query["id"].orEmpty()
                    val file = handler.getPetPreviewFile(petId)
                    if (file != null && file.exists() && file.isFile) {
                        sendFile(output, file, "image/png")
                    } else {
                        sendText(output, 404, "text/plain; charset=utf-8", "Not Found")
                    }
                }
                method == "GET" && path == "/api/logs/preview" -> {
                    sendJson(output, 200, handler.getLogPreviewJson())
                }
                method == "GET" && path == "/api/logs/download" -> {
                    val bytes = handler.getLogDownloadBytes()
                    val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
                    val header = buildString {
                        append("HTTP/1.1 200 OK\r\n")
                        append("Content-Type: text/plain; charset=utf-8\r\n")
                        append("Content-Disposition: attachment; filename=\"xiaoou_log_$ts.txt\"\r\n")
                        append("Cache-Control: no-store\r\n")
                        append("Content-Length: ").append(bytes.size).append("\r\n")
                        append("Connection: close\r\n\r\n")
                    }
                    output.write(header.toByteArray(Charsets.US_ASCII))
                    output.write(bytes)
                    output.flush()
                }
                method == "POST" && path == "/api/action" -> {
                    val bodyBytes = readBodyBytes(input, headers, MAX_JSON_BODY_BYTES)
                        ?: run {
                            sendJson(output, 413, errorJson("请求体过大或格式错误"))
                            return
                        }
                    val resp = handler.handleAction(String(bodyBytes, Charsets.UTF_8))
                    sendJson(output, resp.statusCode, resp.jsonBody)
                }
                method == "POST" && path == "/api/pet/import" -> {
                    val rawName = decodeHeaderFilename(headers["x-file-name"], "cute_pet.zip")
                    handleFileUpload(
                        input = input,
                        headers = headers,
                        output = output,
                        maxBytes = MAX_PET_UPLOAD_BYTES,
                        prefix = "pet_upload_",
                        suffix = ".zip"
                    ) { tempFile ->
                        handler.importCutePetFile(tempFile, rawName)
                    }
                }
                method == "POST" && path == "/api/lyrics/source/parse-file" -> {
                    val rawName = decodeHeaderFilename(headers["x-file-name"], "source.js")
                    val ext = when {
                        rawName.lowercase(Locale.US).endsWith(".zip") -> ".zip"
                        rawName.lowercase(Locale.US).endsWith(".json") -> ".json"
                        else -> ".js"
                    }
                    handleFileUpload(
                        input = input,
                        headers = headers,
                        output = output,
                        maxBytes = MAX_LYRIC_UPLOAD_BYTES,
                        prefix = "lyric_upload_",
                        suffix = ext
                    ) { tempFile ->
                        handler.parseLyricsSourceFile(tempFile, rawName)
                    }
                }
                else -> {
                    sendText(output, 404, "text/plain; charset=utf-8", "Not Found")
                }
            }
        } catch (e: Throwable) {
            AppLogger.d(TAG, "HTTP request closed/error: ${e.message}")
        } finally {
            try {
                socket.close()
            } catch (_: Throwable) {}
        }
    }

    private fun handleSseConnection(socket: Socket, output: OutputStream) {
        socket.soTimeout = 0
        val header = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: text/event-stream; charset=utf-8\r\n")
            append("Cache-Control: no-cache, no-transform\r\n")
            append("Connection: keep-alive\r\n\r\n")
        }
        output.write(header.toByteArray(Charsets.US_ASCII))
        output.write(": connected\n\n".toByteArray(Charsets.UTF_8))
        output.flush()

        val queue = LinkedBlockingQueue<String>()
        sseSubscribers.add(queue)
        handler.onClientCountChanged(sseSubscribers.size)

        try {
            while (running.get() && !socket.isClosed) {
                val msg = queue.poll(12, TimeUnit.SECONDS)
                if (msg == "__CLOSE__") break
                val payload = msg ?: ": ping\n\n"
                output.write(payload.toByteArray(Charsets.UTF_8))
                output.flush()
            }
        } catch (_: Throwable) {
            // 客户端断开连接
        } finally {
            sseSubscribers.remove(queue)
            handler.onClientCountChanged(sseSubscribers.size)
        }
    }

    private inline fun handleFileUpload(
        input: InputStream,
        headers: Map<String, String>,
        output: OutputStream,
        maxBytes: Long,
        prefix: String,
        suffix: String,
        onReady: (File) -> ActionResponse
    ) {
        val tempFile = File.createTempFile(prefix, suffix, context.cacheDir)
        try {
            val ok = streamBodyToFile(input, headers, tempFile, maxBytes)
            if (!ok) {
                sendJson(output, 413, errorJson("上传文件体积超出限制或传输中断"))
                return
            }
            val resp = onReady(tempFile)
            sendJson(output, resp.statusCode, resp.jsonBody)
        } finally {
            try {
                if (tempFile.exists()) tempFile.delete()
            } catch (_: Throwable) {}
        }
    }

    private fun streamBodyToFile(
        input: InputStream,
        headers: Map<String, String>,
        targetFile: File,
        maxBytes: Long
    ): Boolean {
        val transferEncoding = headers["transfer-encoding"]?.lowercase(Locale.US).orEmpty()
        val contentLength = headers["content-length"]?.toLongOrNull()
        if (contentLength != null && (contentLength < 0 || contentLength > maxBytes)) {
            return false
        }

        FileOutputStream(targetFile).use { fos ->
            if (transferEncoding.contains("chunked")) {
                var total = 0L
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val sizeLine = readAsciiLine(input) ?: return false
                    val chunkSize = sizeLine.substringBefore(';').trim().toIntOrNull(16) ?: return false
                    if (chunkSize == 0) {
                        readAsciiLine(input) // trailing CRLF
                        break
                    }
                    var remaining = chunkSize
                    while (remaining > 0) {
                        val toRead = minOf(buf.size, remaining)
                        val read = input.read(buf, 0, toRead)
                        if (read <= 0) return false
                        total += read
                        if (total > maxBytes) return false
                        fos.write(buf, 0, read)
                        remaining -= read
                    }
                    readAsciiLine(input) // chunk CRLF
                }
                fos.flush()
                return true
            } else if (contentLength != null) {
                var remaining = contentLength
                val buf = ByteArray(16 * 1024)
                while (remaining > 0) {
                    val toRead = minOf(buf.size.toLong(), remaining).toInt()
                    val read = input.read(buf, 0, toRead)
                    if (read <= 0) return false
                    fos.write(buf, 0, read)
                    remaining -= read
                }
                fos.flush()
                return true
            } else {
                return false
            }
        }
    }

    private fun readBodyBytes(
        input: InputStream,
        headers: Map<String, String>,
        maxBytes: Long
    ): ByteArray? {
        val transferEncoding = headers["transfer-encoding"]?.lowercase(Locale.US).orEmpty()
        val contentLength = headers["content-length"]?.toLongOrNull() ?: 0L
        if (!transferEncoding.contains("chunked") && contentLength <= 0L) {
            return ByteArray(0)
        }
        if (contentLength > maxBytes) return null

        val out = ByteArrayOutputStream()
        if (transferEncoding.contains("chunked")) {
            val buf = ByteArray(4096)
            var total = 0L
            while (true) {
                val sizeLine = readAsciiLine(input) ?: return null
                val chunkSize = sizeLine.substringBefore(';').trim().toIntOrNull(16) ?: return null
                if (chunkSize == 0) {
                    readAsciiLine(input)
                    break
                }
                var remaining = chunkSize
                while (remaining > 0) {
                    val read = input.read(buf, 0, minOf(buf.size, remaining))
                    if (read <= 0) return null
                    total += read
                    if (total > maxBytes) return null
                    out.write(buf, 0, read)
                    remaining -= read
                }
                readAsciiLine(input)
            }
        } else {
            var remaining = contentLength
            val buf = ByteArray(4096)
            while (remaining > 0) {
                val read = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                if (read <= 0) return null
                out.write(buf, 0, read)
                remaining -= read
            }
        }
        return out.toByteArray()
    }

    private fun readAsciiLine(input: InputStream): String? {
        val sb = StringBuilder()
        var sawAny = false
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (sawAny) sb.toString() else null
            }
            sawAny = true
            if (b == '\n'.code) break
            if (b != '\r'.code) {
                sb.append(b.toChar())
                if (sb.length > 16 * 1024) break
            }
        }
        return sb.toString()
    }

    private fun parseQuery(queryStr: String): Map<String, String> {
        if (queryStr.isBlank()) return emptyMap()
        val map = HashMap<String, String>()
        for (pair in queryStr.split('&')) {
            val eq = pair.indexOf('=')
            if (eq > 0) {
                val k = URLDecoder.decode(pair.substring(0, eq), "UTF-8")
                val v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
                map[k] = v
            }
        }
        return map
    }

    private fun decodeHeaderFilename(raw: String?, fallback: String): String {
        if (raw.isNullOrBlank()) return fallback
        return try {
            URLDecoder.decode(raw, "UTF-8").ifBlank { fallback }
        } catch (_: Throwable) {
            raw.ifBlank { fallback }
        }
    }

    private fun serveAsset(output: OutputStream, assetPath: String, contentType: String) {
        val bytes = try {
            context.assets.open(assetPath).use { it.readBytes() }
        } catch (_: Throwable) {
            sendText(output, 404, "text/plain; charset=utf-8", "Asset not found: $assetPath")
            return
        }
        val header = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Cache-Control: no-cache\r\n")
            append("Content-Length: ").append(bytes.size).append("\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(header.toByteArray(Charsets.US_ASCII))
        output.write(bytes)
        output.flush()
    }

    private fun sendFile(output: OutputStream, file: File, contentType: String) {
        val len = file.length()
        val header = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Cache-Control: public, max-age=3600\r\n")
            append("Content-Length: ").append(len).append("\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(header.toByteArray(Charsets.US_ASCII))
        FileInputStream(file).use { fis ->
            val buf = ByteArray(8192)
            while (true) {
                val r = fis.read(buf)
                if (r <= 0) break
                output.write(buf, 0, r)
            }
        }
        output.flush()
    }

    private fun sendJson(output: OutputStream, statusCode: Int, json: String) {
        sendText(output, statusCode, "application/json; charset=utf-8", json)
    }

    private fun sendText(output: OutputStream, statusCode: Int, contentType: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val statusText = when (statusCode) {
            200 -> "OK"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            413 -> "Payload Too Large"
            500 -> "Internal Server Error"
            else -> "OK"
        }
        val header = buildString {
            append("HTTP/1.1 ").append(statusCode).append(' ').append(statusText).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Cache-Control: no-store\r\n")
            append("X-Content-Type-Options: nosniff\r\n")
            append("Content-Length: ").append(bytes.size).append("\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(header.toByteArray(Charsets.US_ASCII))
        output.write(bytes)
        output.flush()
    }

    private fun sendCorsPreflight(output: OutputStream) {
        sendText(output, 403, "text/plain; charset=utf-8", "Cross-origin requests are disabled")
    }

    private fun errorJson(msg: String): String {
        return JSONObject().apply {
            put("ok", false)
            put("message", msg)
        }.toString()
    }
}
