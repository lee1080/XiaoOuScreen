package com.car.xiaoouscreen.remote

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.car.xiaoouscreen.BuildConfig
import com.car.xiaoouscreen.car.AmbientLightManager
import com.car.xiaoouscreen.data.QWeatherConfigManager
import com.car.xiaoouscreen.data.QWeatherRepository
import com.car.xiaoouscreen.location.CarGpsManager
import com.car.xiaoouscreen.pet.CutePetManager
import com.car.xiaoouscreen.pet.CutePetPreset
import com.car.xiaoouscreen.pet.CutePetStoreManager
import com.car.xiaoouscreen.service.WeatherOverlayService
import com.car.xiaoouscreen.ui.MiniGearPosition
import com.car.xiaoouscreen.ui.settings.model.MenuItemId
import com.car.xiaoouscreen.ui.settings.model.SettingsState
import com.car.xiaoouscreen.ui.settings.viewmodel.SettingsViewModel
import com.car.xiaoouscreen.ui.slot.XiaoOuSlotType
import com.carlyrics.lyrics.LyricsSource
import com.carlyrics.lyrics.LyricsSourceItem
import com.carlyrics.lyrics.LyricsSourceManager
import com.carlyrics.lyrics.LyricsSourceRunner
import com.carlyrics.skin.SkinType
import com.carlyrics.util.AppLogger
import com.carlyrics.util.LyricsCacheManager
import com.carlyrics.util.PrefsManager
import com.carlyrics.util.PrivacyUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.lang.ref.WeakReference
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * 手机端远程设置总线与生命周期管理器
 *
 * 职责：
 * 1. 管理本地局域网 HTTP + SSE 服务的启停与本机 IP 监听地址刷新；
 * 2. 桥接 [SettingsViewModel] 与底层业务管理器（萌宠、天气、歌词源、日志、智能场景），
 *    保证手机端上传文件、填写 API/Key、切换开关后车机设置中心与小欧副屏实时同步更新；
 * 3. 当车机端设置变化时，通过 SSE 推送修订号通知手机浏览器实时刷新。
 */
object RemoteSettingsManager : RemoteSettingsServer.RequestHandler {

    private const val TAG = "RemoteSettingsManager"

    data class RemoteServerState(
        val isRunning: Boolean = false,
        val port: Int = 8088,
        val primaryUrl: String = "",
        val primaryInterfaceLabel: String = "",
        val alternateUrls: List<String> = emptyList(),
        val connectedClients: Int = 0,
        val errorMessage: String? = null
    )

    private val _serverState = MutableStateFlow(RemoteServerState())
    val serverState: StateFlow<RemoteServerState> = _serverState.asStateFlow()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val stateRevision = AtomicLong(1L)
    @Volatile
    private var lastSseBroadcastMs = 0L
    private val sseBroadcastRunnable = Runnable {
        lastSseBroadcastMs = android.os.SystemClock.elapsedRealtime()
        server?.broadcastStateRevision(stateRevision.get())
    }

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var server: RemoteSettingsServer? = null

    @Volatile
    private var viewModelRef: WeakReference<SettingsViewModel>? = null

    fun init(context: Context) {
        if (appContext == null) {
            appContext = context.applicationContext
        }
    }

    fun attachViewModel(vm: SettingsViewModel) {
        init(vm.getApplication())
        viewModelRef = WeakReference(vm)
    }

    fun detachViewModel(vm: SettingsViewModel) {
        if (viewModelRef?.get() === vm) {
            viewModelRef = null
        }
    }

    fun notifyStateChanged() {
        val rev = stateRevision.incrementAndGet()
        val srv = server ?: return
        if (!srv.isRunning()) return
        val now = android.os.SystemClock.elapsedRealtime()
        val elapsed = now - lastSseBroadcastMs
        if (elapsed >= 120L) {
            mainHandler.removeCallbacks(sseBroadcastRunnable)
            lastSseBroadcastMs = now
            srv.broadcastStateRevision(rev)
        } else {
            mainHandler.removeCallbacks(sseBroadcastRunnable)
            mainHandler.postDelayed(sseBroadcastRunnable, (120L - elapsed).coerceAtLeast(16L))
        }
    }

    @Synchronized
    fun startServer(context: Context): RemoteServerState {
        init(context)
        val ctx = context.applicationContext
        val currentServer = server ?: RemoteSettingsServer(ctx, this).also { server = it }
        return try {
            val port = if (currentServer.isRunning()) currentServer.boundPort else currentServer.start()
            val token = currentServer.sessionToken
            val tokenSuffix = if (token.isNotBlank()) "/?token=$token" else ""
            val candidates = LanNetworkHelper.discoverLanIps()
            val primary = candidates.firstOrNull()
            val primaryUrl = if (primary != null) "http://${primary.ipAddress}:$port$tokenSuffix" else ""
            val alternateUrls = candidates.drop(1).map { "http://${it.ipAddress}:$port$tokenSuffix (${it.label})" }
            val next = RemoteServerState(
                isRunning = true,
                port = port,
                primaryUrl = primaryUrl,
                primaryInterfaceLabel = primary?.label ?: "",
                alternateUrls = alternateUrls,
                connectedClients = _serverState.value.connectedClients,
                errorMessage = if (primary == null) "未检测到 Wi-Fi 或热点局域网 IP，请先连接同一网络" else null
            )
            _serverState.value = next
            next
        } catch (t: Throwable) {
            AppLogger.e(TAG, "启动手机端设置服务失败: ${t.message}", t)
            val errState = RemoteServerState(
                isRunning = false,
                errorMessage = "启动监听失败: ${t.message ?: "未知错误"}"
            )
            _serverState.value = errState
            errState
        }
    }

    @Synchronized
    fun stopServer() {
        mainHandler.removeCallbacks(sseBroadcastRunnable)
        try {
            server?.stop()
        } catch (_: Throwable) {}
        _serverState.value = RemoteServerState(isRunning = false)
    }

    @Synchronized
    fun refreshNetworkAddress(): RemoteServerState {
        val cur = _serverState.value
        if (!cur.isRunning) return cur
        val port = server?.boundPort ?: cur.port
        val token = server?.sessionToken.orEmpty()
        val tokenSuffix = if (token.isNotBlank()) "/?token=$token" else ""
        val candidates = LanNetworkHelper.discoverLanIps()
        val primary = candidates.firstOrNull()
        val primaryUrl = if (primary != null) "http://${primary.ipAddress}:$port$tokenSuffix" else ""
        val alternateUrls = candidates.drop(1).map { "http://${it.ipAddress}:$port$tokenSuffix (${it.label})" }
        val updated = cur.copy(
            port = port,
            primaryUrl = primaryUrl,
            primaryInterfaceLabel = primary?.label ?: "",
            alternateUrls = alternateUrls,
            errorMessage = if (primary == null) "未检测到 Wi-Fi 或热点局域网 IP，请先连接同一网络" else null
        )
        _serverState.value = updated
        return updated
    }

    override fun onClientCountChanged(count: Int) {
        _serverState.value = _serverState.value.copy(connectedClients = count)
    }

    // ==================== 状态序列化 (严格与车机 8 大主分级一致) ====================

    override fun getStateJson(): String {
        val ctx = appContext
        val vm = viewModelRef?.get()
        val state = vm?.uiState?.value ?: buildFallbackState(ctx)

        val root = JSONObject()
        root.put("rev", stateRevision.get())
        root.put("appVersion", state.service.appVersion)

        val srv = _serverState.value
        root.put("server", JSONObject().apply {
            put("url", srv.primaryUrl)
            put("clients", srv.connectedClients)
        })

        val isQWeatherValid = state.weather.enableQWeather && state.weather.apiKey.isNotBlank()
        root.put("status", JSONObject().apply {
            put("isProjecting", state.xiaoou.isProjecting)
            put("enabledSourcesCount", state.sources.count { it.enabled })
            put("totalSourcesCount", state.sources.size)
            put("weatherProvider", if (isQWeatherValid) "qweather" else "open_meteo")
            put("currentMusicTitle", state.currentMusicTitle ?: JSONObject.NULL)
        })

        // 8 大主分级菜单（与车机 MenuItemId 1:1 保持一致）
        root.put("menus", JSONArray().apply {
            MenuItemId.values().forEach { item ->
                put(JSONObject().apply {
                    put("id", item.name)
                    put("index", item.indexStr)
                    put("title", item.title)
                    put("subtitle", item.subtitle)
                    put("hasQuickSwitch", item.hasQuickSwitch)
                })
            }
        })

        // 1. 欢迎页权限状态
        root.put("welcome", JSONObject().apply {
            put("permissions", JSONArray().apply {
                state.welcome.permissions.forEach { perm ->
                    put(JSONObject().apply {
                        put("id", perm.id)
                        put("name", perm.name)
                        put("badge", perm.badge)
                        put("desc", perm.desc)
                        put("granted", perm.granted)
                    })
                }
            })
        })

        // 2. 小欧屏设置
        val modelType = state.xiaoou.vehicleModelType
        root.put("xiaoou", JSONObject().apply {
            put("isProjecting", state.xiaoou.isProjecting)
            put("showAvatar", state.xiaoou.showAvatar)
            put("liquidGlassClock", state.xiaoou.liquidGlassClock)
            put("miniGearFloat", state.xiaoou.miniGearFloat)
            put("miniGearPosition", state.xiaoou.miniGearPosition)
            put("miniGearRealtimeColorCalc", state.xiaoou.miniGearRealtimeColorCalc)
            put("vehicleModelType", modelType.name)
            put("vehicleModelLabel", modelType.displayLabel)
            put("isIceVehicle", modelType == com.car.xiaoouscreen.car.VehicleModelType.ICE)
            put("slotA", state.xiaoou.slotA.id)
            put("slotC", state.xiaoou.slotC.id)
            put("miniGearPositions", JSONArray().apply {
                MiniGearPosition.values().forEach { pos ->
                    put(JSONObject().apply {
                        put("id", pos.id)
                        put("title", pos.title)
                        put("shortName", pos.shortName)
                        put("description", pos.description)
                    })
                }
            })
            put("slotOptions", JSONArray().apply {
                XiaoOuSlotType.selectableModulesFor(modelType).forEach { slot ->
                    put(JSONObject().apply {
                        put("id", slot.id)
                        put("title", slot.title)
                        put("subtitle", slot.displaySubtitleFor(modelType))
                    })
                }
            })
        })

        // 3. 萌宠设置
        val presets = CutePetManager.presets.value.ifEmpty { state.cutePet.presets }
        val selectedPetId = CutePetManager.selectedPetId.value.ifBlank { state.cutePet.selectedPetId }
        val storeState = CutePetStoreManager.state.value
        root.put("cutePet", JSONObject().apply {
            put("selectedPetId", selectedPetId)
            put("currentTargetState", state.cutePet.currentTargetState.name)
            put("isImporting", state.cutePet.isImporting)
            put("presets", JSONArray().apply {
                presets.forEach { pet ->
                    put(presetToJson(pet))
                }
            })
            put("store", JSONObject().apply {
                put("page", storeState.page)
                put("totalPages", storeState.totalPages)
                put("total", storeState.total)
                put("hasMore", storeState.hasMore)
                put("searchQuery", storeState.searchQuery)
                put("isLoading", storeState.isLoading)
                put("isLoadingMore", storeState.isLoadingMore)
                put("errorMessage", storeState.errorMessage ?: "")
                put("hasLoadedOnce", storeState.hasLoadedOnce)
                put("activeItemId", storeState.activeItemId ?: JSONObject.NULL)
                put("activePhase", storeState.activePhase.name)
                put("downloadProgress", storeState.downloadProgress)
                put("items", JSONArray().apply {
                    storeState.items.forEach { item ->
                        put(JSONObject().apply {
                            put("id", item.id)
                            put("title", item.title)
                            put("author", item.author)
                            put("description", item.description)
                            put("previewUrl", item.fullPreviewUrl)
                            put("fileName", item.fileName)
                            put("fileSize", item.fileSize)
                            put("version", item.version)
                            put("downloads", item.downloads)
                            put("hasFile", item.hasFile)
                            put("hasCloud", item.hasCloud)
                            put("isCloudOnly", item.isCloudOnly)
                            put("cloudProvider", item.cloudProvider)
                        })
                    }
                })
            })
        })

        // 4. 天气服务设置（API Key 仅脱敏下发，杜绝明文密钥通过局域网 JSON 暴露）
        val hasQwKey = state.weather.apiKey.isNotBlank()
        root.put("weather", JSONObject().apply {
            put("useCarOutsideTemp", state.weather.useCarOutsideTemp)
            put("carOutsideTempC", state.weather.carOutsideTempC?.toDouble() ?: JSONObject.NULL)
            put("enableQWeather", state.weather.enableQWeather)
            put("apiHost", state.weather.apiHost)
            put("apiKey", "")
            put("hasApiKey", hasQwKey)
            put("apiKeyMasked", if (hasQwKey) PrivacyUtil.maskApiKey(state.weather.apiKey) else "")
            put("lastTestResult", state.weather.lastTestResult)
            put("isQWeatherConnected", state.weather.isQWeatherConnected)
            put("isTesting", state.weather.isTesting)
        })

        // 5. 歌词设置 & 6. 全屏歌词设置
        root.put("lyrics", JSONObject().apply {
            put("masterEnabled", state.lyrics.masterEnabled)
            put("skinTheme", state.lyrics.skinTheme)
            put("splitRatio", state.lyrics.splitRatio)
            put("coverScale", state.lyrics.coverScale)
            put("titleFontSize", state.lyrics.titleFontSize)
            put("lyricFontSize", state.lyrics.lyricFontSize)
            put("preferTranslationLyrics", state.lyrics.preferTranslationLyrics)
            put("showDefaultClockWhenNoLyrics", state.lyrics.showDefaultClockWhenNoLyrics)
            put("timeOffset", state.lyrics.timeOffset)
            put("customLyricUrl", state.lyrics.customLyricUrl)
            put("customCoverUrl", state.lyrics.customCoverUrl)
            put("customApiKey", state.lyrics.customApiKey)
            put("savedSourceUrl", state.lyrics.savedSourceUrl)
            put("isUpdatingSources", state.lyrics.isUpdatingSources)
            put("skins", JSONArray().apply {
                SkinType.values().forEach { skin ->
                    put(JSONObject().apply {
                        put("id", skin.name)
                        put("label", skin.label)
                    })
                }
            })
            put("sources", JSONArray().apply {
                state.sources.forEach { src ->
                    put(JSONObject().apply {
                        put("id", src.id)
                        put("name", src.name)
                        put("version", src.version)
                        put("category", src.category)
                        put("url", src.url)
                        put("enabled", src.enabled)
                        put("official", src.official)
                    })
                }
            })
        })

        // 7. 智能场景联动
        root.put("smartScene", JSONObject().apply {
            put("turnSignalSyncEnabled", state.smartScene.turnSignalSyncEnabled)
            put("laneChangeAssistEnabled", state.smartScene.laneChangeAssistEnabled)
            put("ambientSyncMasterEnabled", state.smartScene.ambientSyncMasterEnabled)
            put("colorFollowsCover", state.smartScene.colorFollowsCover)
            put("customBrightnessPercent", state.smartScene.customBrightnessPercent)
            put("effectiveBaseBrightnessPercent", state.smartScene.effectiveBaseBrightnessPercent)
            put("isNightMode", state.smartScene.isNightMode)
            put("effectiveScale", state.smartScene.effectiveScale.toDouble())
            put("isServiceConnected", state.smartScene.isServiceConnected)
        })

        // 8. 快捷控制 · 原车快捷键
        root.put("quickControl", JSONObject().apply {
            put("steeringWheelMediaControlEnabled", state.quickControl.steeringWheelMediaControlEnabled)
            put("oilKeyTrunkEnabled", state.quickControl.oilKeyTrunkEnabled)
            put("oilKeyTriggerMode", state.quickControl.oilKeyTriggerMode)
        })

        // 9. 服务设置
        val logFileSize = AppLogger.getAppLogPath()?.let { File(it).takeIf { f -> f.exists() }?.length() } ?: 0L
        root.put("service", JSONObject().apply {
            put("bootAutoStart", state.service.bootAutoStart)
            put("debugLogEnabled", state.service.debugLogEnabled)
            put("cacheTotalMB", state.service.cacheTotalMB.toDouble())
            put("cacheLimitMB", state.service.cacheLimitMB)
            put("appVersion", state.service.appVersion)
            put("logFileSizeBytes", logFileSize)
        })

        return root.toString()
    }

    private fun presetToJson(pet: CutePetPreset): JSONObject {
        return JSONObject().apply {
            put("id", pet.id)
            put("name", pet.name)
            put("isBuiltIn", pet.isBuiltIn)
            put("idleCount", pet.idleVariantCount)
            put("onceIdleCount", pet.onceIdleCount)
            put("supportsMusic", pet.supportsMusic)
            put("supportsListen", pet.supportsListen)
            put("hasPreview", !pet.previewPath.isNullOrBlank() && File(pet.previewPath).exists())
            put("storeItemId", pet.storeItemId ?: JSONObject.NULL)
            put("storeVersion", pet.storeVersion ?: "")
        }
    }

    private fun buildFallbackState(ctx: Context?): SettingsState {
        if (ctx == null) return SettingsState()
        val qw = QWeatherConfigManager(ctx)
        val base = SettingsState()
        return base.copy(
            weather = base.weather.copy(
                useCarOutsideTemp = PrefsManager.isUseCarOutsideTempEnabled(),
                enableQWeather = qw.isEnabled,
                apiHost = qw.apiHost.ifBlank { "devapi.qweather.com" },
                apiKey = qw.apiKey,
                lastTestResult = qw.lastTestResult,
                isQWeatherConnected = qw.isEnabled && qw.apiKey.isNotBlank()
            ),
            quickControl = base.quickControl.copy(
                steeringWheelMediaControlEnabled = PrefsManager.isSteeringWheelMediaControlEnabled(),
                oilKeyTrunkEnabled = PrefsManager.isOilKeyTrunkEnabled(),
                oilKeyTriggerMode = PrefsManager.getOilKeyTriggerMode()
            ),
            service = base.service.copy(
                bootAutoStart = PrefsManager.isAutoStartBoot(),
                debugLogEnabled = PrefsManager.isLogEnabled(),
                cacheLimitMB = PrefsManager.getCacheMaxSizeMb().coerceIn(8, 128),
                appVersion = "v${BuildConfig.VERSION_NAME} (Build ${BuildConfig.VERSION_CODE})"
            )
        )
    }

    // ==================== 萌宠包 ZIP 上传导入 ====================

    override fun importCutePetFile(file: File, originalFileName: String): RemoteSettingsServer.ActionResponse {
        val ctx = appContext ?: return errorResponse("服务尚未初始化")
        val vm = viewModelRef?.get()
        val result = CutePetManager.importFromZipFile(ctx, file, originalFileName)
        return result.fold(
            onSuccess = { preset ->
                runOnMainSync {
                    vm?.showToast("手机端已成功导入萌宠「${preset.name}」并自动启用")
                }
                notifyStateChanged()
                okResponse(
                    message = "成功导入萌宠「${preset.name}」并已设为当前展示",
                    extra = mapOf("pet" to presetToJson(preset))
                )
            },
            onFailure = { err ->
                errorResponse("导入萌宠包失败：${err.message ?: "格式不支持"}")
            }
        )
    }

    override fun getPetPreviewFile(petId: String): File? {
        if (petId.isBlank()) return null
        val pet = CutePetManager.presets.value.firstOrNull { it.id == petId } ?: return null
        val path = pet.previewPath ?: return null
        return File(path).takeIf { it.exists() && it.isFile }
    }

    // ==================== 歌词源文件解析与导入 ====================

    override fun parseLyricsSourceFile(file: File, originalFileName: String): RemoteSettingsServer.ActionResponse {
        return try {
            val lower = originalFileName.lowercase(Locale.US)
            val parsedItems: List<LyricsSourceItem> = when {
                lower.endsWith(".zip") -> {
                    FileInputStream(file).use { fis ->
                        val res = LyricsSourceManager.parseCollectionFromZip(fis, originalFileName)
                        res.getOrElse { throw it }.sources ?: emptyList()
                    }
                }
                lower.endsWith(".json") -> {
                    val jsonStr = file.readText(Charsets.UTF_8)
                    val res = LyricsSourceManager.parseCollectionJson(jsonStr)
                    res.getOrElse { throw it }.sources ?: emptyList()
                }
                else -> {
                    val scriptStr = file.readText(Charsets.UTF_8)
                    val defaultId = originalFileName.substringBeforeLast('.')
                    val meta = LyricsSourceRunner.parseMetadata(scriptStr, defaultId)
                    listOf(
                        LyricsSourceItem(
                            id = meta.id,
                            name = meta.name,
                            version = meta.version,
                            author = meta.author,
                            description = meta.description,
                            url = null,
                            script = scriptStr
                        )
                    )
                }
            }

            if (parsedItems.isEmpty()) {
                return errorResponse("文件中未识别到有效歌词源")
            }

            val arr = JSONArray()
            for (item in parsedItems) {
                arr.put(sourceItemToJson(item))
            }
            okResponse(
                message = "已从文件解析出 ${parsedItems.size} 个歌词源",
                extra = mapOf("items" to arr)
            )
        } catch (t: Throwable) {
            errorResponse("解析歌词源文件失败：${t.message ?: "格式无效"}")
        }
    }

    private fun sourceItemToJson(item: LyricsSourceItem): JSONObject {
        return JSONObject().apply {
            put("id", item.id ?: "")
            put("name", item.name ?: item.id ?: "")
            put("version", item.version ?: "1.0.0")
            put("author", item.author ?: "")
            put("description", item.description ?: "")
            put("url", item.url ?: "")
            put("script", item.script ?: "")
        }
    }

    // ==================== 调试日志预览与下载 ====================

    override fun getLogPreviewJson(): String {
        AppLogger.flushSync()
        val appLog = AppLogger.readAppLog()
        val crashLog = AppLogger.readCrashLog()
        val enabled = PrefsManager.isLogEnabled()
        val fileSize = AppLogger.getAppLogPath()?.let { File(it).takeIf { f -> f.exists() }?.length() } ?: 0L
        // 移动端预览只截取尾部 48KB 避免手机浏览器 DOM 过大卡顿，完整文件请点击下载
        val previewText = if (appLog.length > 48 * 1024) {
            "... (日志较长，仅预览最近内容；点击「下载日志到手机」获取完整文件) ...\n\n" +
                appLog.substring(appLog.length - 48 * 1024)
        } else {
            appLog
        }
        return JSONObject().apply {
            put("ok", true)
            put("enabled", enabled)
            put("sizeBytes", fileSize)
            put("appLog", previewText)
            put("crashLog", crashLog)
        }.toString()
    }

    override fun getLogDownloadBytes(): ByteArray {
        AppLogger.flushSync()
        val appLog = AppLogger.readAppLog()
        val crashLog = AppLogger.readCrashLog()
        val combined = buildString {
            append("=== 小欧屏车载调试日志导出 (")
            append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date()))
            append(") ===\n")
            append("版本: v").append(BuildConfig.VERSION_NAME).append(" (Build ").append(BuildConfig.VERSION_CODE).append(")\n")
            append("日志开关状态: ").append(if (PrefsManager.isLogEnabled()) "已开启" else "已关闭").append("\n\n")
            append(appLog)
            if (crashLog.isNotBlank() && !crashLog.startsWith("(")) {
                append("\n\n=== 崩溃异常快照 (crash_log.txt) ===\n")
                append(crashLog)
            }
        }
        return combined.toByteArray(Charsets.UTF_8)
    }

    // ==================== 动作调度 (/api/action) ====================

    override fun handleAction(bodyJson: String): RemoteSettingsServer.ActionResponse {
        val ctx = appContext ?: return errorResponse("服务尚未初始化")
        val req = try {
            JSONObject(bodyJson)
        } catch (t: Throwable) {
            return errorResponse("无效的 JSON 请求: ${t.message}")
        }

        val action = req.optString("action", "").trim()
        if (action.isBlank()) return errorResponse("缺少 action 参数")
        val vm = viewModelRef?.get()

        return try {
            when (action) {
                // ---------- 小欧屏设置 ----------
                "toggleProjection" -> {
                    val enabled = req.optBoolean("enabled", false)
                    runOnMainSync { vm?.toggleProjection(enabled) }
                    notifyStateChanged()
                    okResponse("小欧屏投屏已${if (enabled) "开启" else "关闭"}")
                }
                "toggleShowAvatar" -> {
                    val enabled = req.optBoolean("enabled", true)
                    runOnMainSync { vm?.toggleShowAvatar(enabled) }
                    notifyStateChanged()
                    okResponse("小欧形象已${if (enabled) "开启" else "关闭"}")
                }
                "toggleLiquidGlass" -> {
                    val enabled = req.optBoolean("enabled", true)
                    runOnMainSync { vm?.toggleLiquidGlassClock(enabled) }
                    notifyStateChanged()
                    okResponse("时钟液态玻璃已${if (enabled) "开启" else "关闭"}")
                }
                "toggleMiniGear" -> {
                    val enabled = req.optBoolean("enabled", true)
                    runOnMainSync { vm?.toggleMiniGearFloat(enabled) }
                    notifyStateChanged()
                    okResponse("微型档位悬浮已${if (enabled) "开启" else "关闭"}")
                }
                "setMiniGearPosition" -> {
                    val pos = req.optInt("position", 0).coerceIn(0, 4)
                    runOnMainSync { vm?.setMiniGearPosition(pos) }
                    notifyStateChanged()
                    okResponse("微型档位位置已切换为「${MiniGearPosition.fromId(pos).shortName}」")
                }
                "setSlotA" -> {
                    val slotId = req.optString("slotId", "weather")
                    val rawSlot = XiaoOuSlotType.fromId(slotId, XiaoOuSlotType.WEATHER)
                    val modelType = vm?.uiState?.value?.xiaoou?.vehicleModelType
                        ?: com.car.xiaoouscreen.car.VehicleModelType.UNKNOWN
                    val slot = XiaoOuSlotType.fallbackIfUnsupported(
                        rawSlot, modelType, vm?.uiState?.value?.xiaoou?.slotC
                    )
                    runOnMainSync { vm?.updateSlotA(slot) }
                    notifyStateChanged()
                    okResponse("A 区域已切换为「${slot.title}」")
                }
                "setSlotC" -> {
                    val slotId = req.optString("slotId", "album_cover")
                    val rawSlot = XiaoOuSlotType.fromId(slotId, XiaoOuSlotType.ALBUM_COVER)
                    if (vm?.uiState?.value?.xiaoou?.showAvatar == true) {
                        return errorResponse("显示小欧形象已开启，C 区当前已锁定给 3D 小欧")
                    }
                    val modelType = vm?.uiState?.value?.xiaoou?.vehicleModelType
                        ?: com.car.xiaoouscreen.car.VehicleModelType.UNKNOWN
                    val slot = XiaoOuSlotType.fallbackIfUnsupported(
                        rawSlot, modelType, vm?.uiState?.value?.xiaoou?.slotA
                    )
                    runOnMainSync { vm?.updateSlotC(slot) }
                    notifyStateChanged()
                    okResponse("C 区域已切换为「${slot.title}」")
                }
                "toggleMiniGearRealtimeColorCalc" -> {
                    val enabled = req.optBoolean("enabled", false)
                    runOnMainSync { vm?.toggleMiniGearRealtimeColorCalc(enabled) }
                    notifyStateChanged()
                    okResponse("微型档位实时背景自适应已${if (enabled) "开启" else "关闭"}")
                }

                // ---------- 萌宠设置 ----------
                "selectCutePet" -> {
                    val petId = req.optString("petId", "")
                    if (petId.isBlank()) return errorResponse("petId 不能为空")
                    var ok = false
                    runOnMainSync {
                        if (vm != null) {
                            vm.selectCutePet(petId)
                            ok = true
                        } else {
                            ok = CutePetManager.selectPreset(petId)
                        }
                    }
                    notifyStateChanged()
                    if (ok) okResponse("已切换萌宠预设") else errorResponse("未找到指定萌宠预设")
                }
                "deleteCutePet" -> {
                    val petId = req.optString("petId", "")
                    val targetName = CutePetManager.presets.value.firstOrNull { it.id == petId }?.name ?: "该萌宠"
                    val res = CutePetManager.deletePreset(petId)
                    res.fold(
                        onSuccess = {
                            runOnMainSync { vm?.showToast("手机端已删除萌宠预设「$targetName」") }
                            notifyStateChanged()
                            okResponse("已删除萌宠预设「$targetName」")
                        },
                        onFailure = { err ->
                            errorResponse(err.message ?: "删除失败")
                        }
                    )
                }
                "refreshCutePetStore" -> {
                    val query = req.optString("query", "")
                    CutePetStoreManager.loadFirstPage(ctx, query) {
                        notifyStateChanged()
                    }
                    notifyStateChanged()
                    okResponse("正在刷新萌宠商店...")
                }
                "loadMoreCutePetStore" -> {
                    CutePetStoreManager.loadNextPage(ctx) {
                        notifyStateChanged()
                    }
                    notifyStateChanged()
                    okResponse("正在加载下一页...")
                }
                "downloadStoreCutePet" -> {
                    val itemId = req.optInt("itemId", 0)
                    val item = CutePetStoreManager.state.value.items.firstOrNull { it.id == itemId }
                        ?: return errorResponse("未找到对应商店萌宠条目，请先刷新商店")
                    if (item.isCloudOnly || (!item.hasFile && item.hasCloud)) {
                        return errorResponse("网盘资源请在官网下载后通过本地 ZIP 导入")
                    }
                    if (CutePetStoreManager.state.value.isBusyDownloading) {
                        return errorResponse("当前正在下载其他萌宠，请稍候")
                    }
                    CutePetStoreManager.downloadAndInstall(
                        context = ctx,
                        item = item,
                        onProgressNotify = { notifyStateChanged() }
                    ) { result ->
                        result.fold(
                            onSuccess = { preset ->
                                runOnMainSync {
                                    vm?.showToast("手机端已下载并启用萌宠「${preset.name}」")
                                }
                                notifyStateChanged()
                            },
                            onFailure = { err ->
                                runOnMainSync {
                                    vm?.showToast(err.message ?: "萌宠下载失败")
                                }
                                notifyStateChanged()
                            }
                        )
                    }
                    notifyStateChanged()
                    okResponse("已开始下载「${item.title}」...")
                }

                // ---------- 天气服务设置 ----------
                "toggleUseCarOutsideTemp" -> {
                    val enabled = req.optBoolean("enabled", true)
                    runOnMainSync { vm?.toggleUseCarOutsideTemp(enabled) }
                    notifyStateChanged()
                    okResponse("优先使用实车车外温度已${if (enabled) "开启" else "关闭"}")
                }
                "toggleEnableQWeather" -> {
                    val enabled = req.optBoolean("enabled", false)
                    runOnMainSync { vm?.toggleEnableQWeather(enabled) }
                    notifyStateChanged()
                    okResponse(if (enabled) "已开启和风高精度天气" else "已关闭和风高精度天气，回落 Open-Meteo")
                }
                "saveQWeatherConfig" -> {
                    val host = req.optString("host", "")
                    val incomingKey = req.optString("key", "").trim()
                    val existingKey = QWeatherConfigManager(ctx).apiKey
                    val effectiveKey = if (incomingKey.isNotEmpty()) incomingKey else existingKey
                    runOnMainSync {
                        if (vm != null) {
                            vm.saveQWeatherHost(host, silent = true)
                            if (incomingKey.isNotEmpty()) {
                                vm.saveQWeatherKey(effectiveKey, silent = true)
                            }
                            vm.showToast("手机端已实时同步和风天气 API 配置")
                        } else {
                            val qw = QWeatherConfigManager(ctx)
                            qw.saveConfig(effectiveKey, host)
                        }
                    }
                    try {
                        WeatherOverlayService.send(ctx, WeatherOverlayService.ACTION_RESET_LIVE)
                    } catch (_: Throwable) {}
                    notifyStateChanged()
                    okResponse("已保存并实时应用和风天气 API 配置")
                }
                "testQWeatherConnection" -> {
                    val qwConfig = QWeatherConfigManager(ctx)
                    val rawHost = req.optString("host", qwConfig.apiHost)
                    val incomingKey = req.optString("key", "").trim()
                    val trimmedKey = if (incomingKey.isNotEmpty()) incomingKey else qwConfig.apiKey.trim()
                    val cleanedHost = qwConfig.cleanHost(rawHost).ifBlank { QWeatherConfigManager.DEFAULT_HOST }

                    if (trimmedKey.isBlank()) {
                        return errorResponse("请先填写和风天气 API Key")
                    }

                    runOnMainSync {
                        vm?.saveQWeatherHost(cleanedHost, silent = true)
                        vm?.saveQWeatherKey(trimmedKey, silent = true)
                    }

                    val repo = QWeatherRepository(ctx)
                    val gps = CarGpsManager.getInstance(ctx)
                    val result = runBlocking(Dispatchers.IO) {
                        repo.testConnection(
                            key = trimmedKey,
                            host = cleanedHost,
                            lat = gps.currentLatitude,
                            lon = gps.currentLongitude
                        )
                    }

                    result.fold(
                        onSuccess = { msg ->
                            repo.resetCircuitBreaker()
                            qwConfig.saveConfig(trimmedKey, cleanedHost)
                            qwConfig.isEnabled = true
                            qwConfig.isConnected = true
                            qwConfig.lastTestResult = msg
                            runOnMainSync {
                                vm?.loadPersistedSettings()
                                vm?.showToast("手机端测试和风天气连接成功")
                            }
                            try {
                                WeatherOverlayService.send(ctx, WeatherOverlayService.ACTION_RESET_LIVE)
                            } catch (_: Throwable) {}
                            notifyStateChanged()
                            okResponse(msg)
                        },
                        onFailure = { err ->
                            val failMsg = "连接失败: ${err.message ?: "网络异常"}"
                            qwConfig.isConnected = false
                            qwConfig.lastTestResult = failMsg
                            runOnMainSync {
                                vm?.loadPersistedSettings()
                            }
                            notifyStateChanged()
                            errorResponse(failMsg)
                        }
                    )
                }
                "clearQWeatherCredentials" -> {
                    runOnMainSync { vm?.clearQWeatherCredentials() }
                    notifyStateChanged()
                    okResponse("已清空和风天气 API Host 与 Key 凭据")
                }
                "refreshWeather" -> {
                    runOnMainSync { vm?.refreshWeatherNow() }
                    notifyStateChanged()
                    okResponse("已向车机发送即时天气刷新指令")
                }

                // ---------- 歌词设置 ----------
                "toggleSourceEnabled" -> {
                    val sourceId = req.optString("sourceId", "")
                    if (sourceId.isBlank()) return errorResponse("sourceId 不能为空")
                    runOnMainSync { vm?.toggleSourceEnabled(sourceId) }
                    notifyStateChanged()
                    okResponse("已更新歌词源启用状态")
                }
                "moveSource" -> {
                    val sourceId = req.optString("sourceId", "")
                    val direction = req.optInt("direction", 0) // -1 上移, +1 下移
                    val currentIds = (vm?.uiState?.value?.sources?.map { it.id }
                        ?: LyricsSourceManager.getAllSources().map { it.id }).toMutableList()
                    val idx = currentIds.indexOf(sourceId)
                    if (idx < 0) return errorResponse("未找到指定歌词源")
                    val targetIdx = (idx + direction).coerceIn(0, currentIds.lastIndex)
                    if (targetIdx != idx) {
                        val item = currentIds.removeAt(idx)
                        currentIds.add(targetIdx, item)
                        runOnMainSync { vm?.reorderSources(currentIds) }
                        notifyStateChanged()
                    }
                    okResponse("已更新歌词源优先级排序")
                }
                "reorderSources" -> {
                    val arr = req.optJSONArray("orderedIds") ?: return errorResponse("缺少 orderedIds")
                    val ids = (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotBlank() }
                    runOnMainSync { vm?.reorderSources(ids) }
                    notifyStateChanged()
                    okResponse("已更新歌词源优先级排序")
                }
                "deleteSource" -> {
                    val sourceId = req.optString("sourceId", "")
                    if (sourceId.contains("gdstudio", ignoreCase = true)) {
                        return errorResponse("默认源 GD Studio 不可删除")
                    }
                    runOnMainSync { vm?.deleteSource(sourceId) }
                    notifyStateChanged()
                    okResponse("已删除歌词源")
                }
                "parseSourceUrl" -> {
                    val url = req.optString("url", "").trim()
                    if (url.isBlank() || (!url.startsWith("http://") && !url.startsWith("https://"))) {
                        return errorResponse("请输入以 http:// 或 https:// 开头的有效 URL")
                    }
                    val items = runBlocking(Dispatchers.IO) {
                        LyricsSourceManager.parseSourcesFromUrl(url)
                    }.getOrElse { throw it }
                    if (items.isEmpty()) return errorResponse("未从 URL 中解析出歌词源")
                    val arr = JSONArray()
                    items.forEach { arr.put(sourceItemToJson(it)) }
                    okResponse("已解析出 ${items.size} 个歌词源", mapOf("items" to arr))
                }
                "importSourceItems" -> {
                    val arr = req.optJSONArray("items") ?: return errorResponse("缺少待导入源列表")
                    val collectionUrl = req.optString("collectionUrl", "").ifBlank { null }
                    val itemsToImport = mutableListOf<LyricsSourceItem>()
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        itemsToImport.add(
                            LyricsSourceItem(
                                id = obj.optString("id", "").ifBlank { null },
                                name = obj.optString("name", "").ifBlank { null },
                                version = obj.optString("version", "").ifBlank { null },
                                author = obj.optString("author", "").ifBlank { null },
                                description = obj.optString("description", "").ifBlank { null },
                                url = obj.optString("url", "").ifBlank { null },
                                script = obj.optString("script", "").ifBlank { null }
                            )
                        )
                    }
                    if (itemsToImport.isEmpty()) return errorResponse("请至少选择一个歌词源")

                    val imported = runBlocking(Dispatchers.IO) {
                        LyricsSourceManager.importItems(itemsToImport, collectionUrl = collectionUrl)
                    }

                    runOnMainSync { vm?.onSourcesImported(imported, collectionUrl) }
                    notifyStateChanged()
                    okResponse("已成功导入并启用 ${imported.size} 个歌词源")
                }
                "updateSourcesFromUrl" -> {
                    val url = req.optString("url", "").trim()
                        .ifBlank { LyricsSourceManager.getSavedSubscriptionUrl() }
                    if (url.isBlank()) {
                        return errorResponse("尚未记录歌词源订阅链接")
                    }
                    val updated = runBlocking(Dispatchers.IO) {
                        LyricsSourceManager.updateFromSubscriptionUrl(url)
                    }.getOrElse { throw it }
                    runOnMainSync { vm?.onSourcesImported(updated, url) }
                    notifyStateChanged()
                    okResponse("已手动更新 ${updated.size} 个歌词源至最新版")
                }
                "setPreferTranslationLyrics" -> {
                    val preferTranslation = req.optBoolean("preferTranslation", false)
                    runOnMainSync { vm?.setPreferTranslationLyrics(preferTranslation) }
                    notifyStateChanged()
                    okResponse("外语歌词显示已切换为「${if (preferTranslation) "翻译" else "原文"}」")
                }
                "toggleShowDefaultClockWhenNoLyrics" -> {
                    val enabled = req.optBoolean("enabled", true)
                    runOnMainSync { vm?.toggleShowDefaultClockWhenNoLyrics(enabled) }
                    notifyStateChanged()
                    okResponse("未匹配歌词时显示默认时钟已${if (enabled) "开启" else "关闭"}")
                }
                "setLyricsTimeOffset" -> {
                    val offsetMs = req.optInt("offsetMs", 0).coerceIn(-2000, 2000)
                    runOnMainSync { vm?.setTimeOffset(offsetMs) }
                    notifyStateChanged()
                    okResponse("歌词时间偏移已设为 ${offsetMs}ms")
                }
                "saveCustomLyricsUrls" -> {
                    val lyricUrl = req.optString("customLyricUrl", "")
                    val coverUrl = req.optString("customCoverUrl", "")
                    val apiKey = req.optString("customApiKey", "")
                    runOnMainSync {
                        vm?.saveCustomLyricUrl(lyricUrl)
                        vm?.saveCustomCoverUrl(coverUrl)
                        vm?.saveCustomApiKey(apiKey)
                    }
                    notifyStateChanged()
                    okResponse("已保存自定义歌词与封面接口凭据")
                }

                // ---------- 全屏歌词设置 ----------
                "toggleMasterLyrics" -> {
                    val enabled = req.optBoolean("enabled", false)
                    runOnMainSync { vm?.toggleMasterLyrics(enabled) }
                    notifyStateChanged()
                    okResponse("全屏歌词已${if (enabled) "启用" else "关闭"}")
                }
                "setSkinTheme" -> {
                    val theme = req.optString("skinTheme", SkinType.DEFAULT.name)
                    runOnMainSync { vm?.setSkinTheme(theme) }
                    notifyStateChanged()
                    okResponse("全屏歌词皮肤已切换")
                }
                "setSplitRatio" -> {
                    val ratio = req.optInt("value", 25).coerceIn(15, 80)
                    runOnMainSync { vm?.setSplitRatio(ratio) }
                    notifyStateChanged()
                    okResponse("左右风格比已设为 $ratio%")
                }
                "setCoverScale" -> {
                    val scale = req.optInt("value", 85).coerceIn(50, 150)
                    runOnMainSync { vm?.setCoverScale(scale) }
                    notifyStateChanged()
                    okResponse("封面缩放已设为 $scale%")
                }
                "setTitleFontSize" -> {
                    val size = req.optInt("value", 27).coerceIn(14, 36)
                    runOnMainSync { vm?.setTitleFontSize(size) }
                    notifyStateChanged()
                    okResponse("歌名字号已设为 ${size}px")
                }
                "setLyricFontSize" -> {
                    val size = req.optInt("value", 88).coerceIn(50, 130)
                    runOnMainSync { vm?.setLyricFontSize(size) }
                    notifyStateChanged()
                    okResponse("歌词字号已设为 ${size}px")
                }
                "resetLyricsSliders" -> {
                    runOnMainSync { vm?.resetSlidersToCenter() }
                    notifyStateChanged()
                    okResponse("已恢复默认排版参数")
                }

                // ---------- 智能场景联动 ----------
                "toggleTurnSignalSync" -> {
                    val enabled = req.optBoolean("enabled", true)
                    runOnMainSync { vm?.toggleTurnSignalSync(enabled) }
                    notifyStateChanged()
                    okResponse("转向灯联动已${if (enabled) "开启" else "关闭"}")
                }
                "toggleLaneChangeAssist" -> {
                    val enabled = req.optBoolean("enabled", true)
                    runOnMainSync { vm?.toggleLaneChangeAssist(enabled) }
                    notifyStateChanged()
                    okResponse("变道辅助联动已${if (enabled) "开启" else "关闭"}")
                }
                "toggleAmbientSync" -> {
                    val enabled = req.optBoolean("enabled", false)
                    runOnMainSync { vm?.toggleAmbientSync(enabled) }
                    notifyStateChanged()
                    okResponse("座舱氛围灯音乐同步已${if (enabled) "开启" else "关闭"}")
                }
                "selectAmbientColorMode" -> {
                    val isCoverMode = req.optBoolean("isCoverMode", true)
                    runOnMainSync { vm?.selectAmbientColorMode(isCoverMode) }
                    notifyStateChanged()
                    okResponse(if (isCoverMode) "已切换为根据封面颜色变换" else "已切换为使用系统设置颜色")
                }
                "setAmbientCustomBrightness" -> {
                    val percent = req.optInt("percent", 80).coerceIn(10, 100)
                    runOnMainSync { vm?.setAmbientCustomBrightness(percent) }
                    notifyStateChanged()
                    okResponse("氛围灯基准亮度已设为 $percent%")
                }

                // ---------- 快捷控制 ----------
                "toggleSteeringWheelMediaControl" -> {
                    val enabled = req.optBoolean("enabled", false)
                    runOnMainSync {
                        if (vm != null) {
                            vm.toggleSteeringWheelMediaControl(enabled)
                        } else {
                            com.car.xiaoouscreen.car.SteeringWheelKeyManager.getInstance(ctx).setEnabled(enabled)
                        }
                    }
                    notifyStateChanged()
                    okResponse("方向盘上一曲/下一曲兼容三方播放器已${if (enabled) "开启" else "关闭"}")
                }
                "toggleOilKeyTrunkControl" -> {
                    val enabled = req.optBoolean("enabled", false)
                    runOnMainSync {
                        if (vm != null) {
                            vm.toggleOilKeyTrunkControl(enabled)
                        } else {
                            com.car.xiaoouscreen.car.OilKeyTrunkManager.getInstance(ctx).setEnabled(enabled)
                        }
                    }
                    notifyStateChanged()
                    okResponse("加油键改开关后备箱已${if (enabled) "开启" else "关闭"}")
                }
                "setOilKeyTriggerMode" -> {
                    val mode = req.optString("mode", PrefsManager.OIL_KEY_TRIGGER_SHORT)
                    val normalized = if (mode == PrefsManager.OIL_KEY_TRIGGER_LONG) {
                        PrefsManager.OIL_KEY_TRIGGER_LONG
                    } else {
                        PrefsManager.OIL_KEY_TRIGGER_SHORT
                    }
                    runOnMainSync {
                        if (vm != null) {
                            vm.setOilKeyTriggerMode(normalized)
                        } else {
                            com.car.xiaoouscreen.car.OilKeyTrunkManager.getInstance(ctx).setTriggerMode(normalized)
                        }
                    }
                    notifyStateChanged()
                    okResponse("已设为${if (normalized == PrefsManager.OIL_KEY_TRIGGER_LONG) "长按" else "短按"}加油键开关后备箱")
                }

                // ---------- 服务设置 & 调试日志 ----------
                "toggleBootAutoStart" -> {
                    val enabled = req.optBoolean("enabled", true)
                    runOnMainSync { vm?.toggleBootAutoStart(enabled) }
                    notifyStateChanged()
                    okResponse("开机启动已${if (enabled) "开启" else "关闭"}")
                }
                "toggleDebugLog" -> {
                    val enabled = req.optBoolean("enabled", false)
                    runOnMainSync {
                        if (vm != null) {
                            vm.toggleDebugLog(enabled)
                        } else {
                            PrefsManager.setLogEnabled(enabled)
                        }
                    }
                    notifyStateChanged()
                    okResponse("调试日志记录已${if (enabled) "开启" else "关闭"}")
                }
                "clearDebugLog" -> {
                    AppLogger.clearAppLog()
                    runOnMainSync { vm?.showToast("手机端已清空调试日志内容") }
                    notifyStateChanged()
                    okResponse("调试日志内容已全部清空")
                }
                "cleanCache" -> {
                    runOnMainSync { vm?.cleanCache() }
                    notifyStateChanged()
                    okResponse("已清理本地歌词与专辑封面缓存")
                }
                "setCacheLimitMB" -> {
                    val limitMB = req.optInt("limitMB", 64).coerceIn(8, 128)
                    runOnMainSync { vm?.setCacheLimitMB(limitMB) }
                    notifyStateChanged()
                    okResponse("缓存空间上限已设为 $limitMB MB")
                }

                else -> errorResponse("未知操作: $action")
            }
        } catch (t: Throwable) {
            AppLogger.e(TAG, "执行手机端指令 $action 失败: ${t.message}", t)
            errorResponse("操作失败: ${t.message ?: "未知异常"}")
        }
    }

    private fun runOnMainSync(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
            return
        }
        val latch = CountDownLatch(1)
        mainHandler.post {
            try {
                block()
            } finally {
                latch.countDown()
            }
        }
        try {
            latch.await(5, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {}
    }

    private fun okResponse(
        message: String,
        extra: Map<String, Any> = emptyMap()
    ): RemoteSettingsServer.ActionResponse {
        val json = JSONObject().apply {
            put("ok", true)
            put("message", message)
            put("rev", stateRevision.get())
            for ((k, v) in extra) {
                put(k, v)
            }
        }.toString()
        return RemoteSettingsServer.ActionResponse(200, json)
    }

    private fun errorResponse(message: String): RemoteSettingsServer.ActionResponse {
        val json = JSONObject().apply {
            put("ok", false)
            put("message", message)
        }.toString()
        return RemoteSettingsServer.ActionResponse(200, json)
    }
}
