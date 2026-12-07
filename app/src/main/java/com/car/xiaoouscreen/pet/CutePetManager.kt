package com.car.xiaoouscreen.pet

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.provider.OpenableColumns
import com.carlyrics.util.AppLogger
import com.carlyrics.util.PrefsManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import org.libpag.PAG
import org.libpag.PAGDecoder
import org.libpag.PAGFile
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.util.EnumMap
import java.util.UUID
import java.util.zip.ZipInputStream
import kotlin.math.min

/**
 * 萌宠预设资产与 ZIP 动画包导入管理器
 *
 * 存储结构：
 * - 已安装预设：filesDir/cute_pets/<petId>/
 *   - meta.json (id, name, createdAtMs, storeItemId?, storeVersion?)
 *   - preview.png (由 idle.pag 第 0 帧自动抽取)
 *   - idle.pag (必选)
 *   - music_enter.pag / music_loop.pag / music_exit.pag (可选)
 *   - listen_enter.pag / listen_loop.pag / listen_exit.pag (可选)
 */
object CutePetManager {

    private const val TAG = "CutePetManager"
    private const val PETS_DIR_NAME = "cute_pets"
    private const val META_FILE_NAME = "meta.json"
    private const val PREVIEW_FILE_NAME = "preview.png"
    private const val MAX_ZIP_TOTAL_BYTES = 120L * 1024 * 1024 // 120MB 解压上限保护
    private const val MAX_SINGLE_PAG_BYTES = 25L * 1024 * 1024

    private val lock = Any()
    private var appContext: Context? = null
    private var initialized = false

    private val _presets = MutableStateFlow<List<CutePetPreset>>(emptyList())
    val presets: StateFlow<List<CutePetPreset>> = _presets.asStateFlow()

    private val _selectedPetId = MutableStateFlow("")
    val selectedPetId: StateFlow<String> = _selectedPetId.asStateFlow()

    private val presetListeners = LinkedHashSet<(CutePetPreset?) -> Unit>()

    fun init(context: Context) {
        val ctx = context.applicationContext
        synchronized(lock) {
            appContext = ctx
            if (initialized) return
            initialized = true
        }
        cleanupLegacyBuiltinPreviewAsync(ctx)
        reloadPresets()
        getSelectedPreset()?.let { notifyPresetChanged(it) }
    }

    fun addPresetChangedListener(listener: (CutePetPreset?) -> Unit) {
        synchronized(lock) {
            presetListeners.add(listener)
        }
    }

    fun removePresetChangedListener(listener: (CutePetPreset?) -> Unit) {
        synchronized(lock) {
            presetListeners.remove(listener)
        }
    }

    fun getSelectedPreset(): CutePetPreset? {
        val list = _presets.value
        if (list.isEmpty()) return null
        val curId = _selectedPetId.value
        return list.firstOrNull { it.id == curId } ?: list.firstOrNull()
    }

    fun reloadPresets() {
        val ctx = appContext ?: return
        val list = ArrayList<CutePetPreset>()

        val rootDir = File(ctx.filesDir, PETS_DIR_NAME)
        if (rootDir.exists() && rootDir.isDirectory) {
            val dirs = rootDir.listFiles { file -> file.isDirectory }
                ?.sortedByDescending { it.lastModified() }
                ?: emptyList()
            for (dir in dirs) {
                val preset = loadImportedPresetFromDir(dir)
                if (preset != null) {
                    list.add(preset)
                }
            }
        }

        val savedId = try {
            PrefsManager.getSelectedCutePetId()
        } catch (_: Throwable) {
            ""
        }
        val resolvedId = when {
            list.any { it.id == savedId } -> savedId
            list.isNotEmpty() -> list.first().id
            else -> ""
        }
        if (resolvedId != savedId) {
            try {
                PrefsManager.setSelectedCutePetId(resolvedId)
            } catch (_: Throwable) {}
        }

        _presets.value = list
        _selectedPetId.value = resolvedId
    }

    fun selectPreset(petId: String): Boolean {
        val target = _presets.value.firstOrNull { it.id == petId } ?: return false
        _selectedPetId.value = target.id
        try {
            PrefsManager.setSelectedCutePetId(target.id)
        } catch (_: Throwable) {}
        notifyPresetChanged(target)
        return true
    }

    fun deletePreset(petId: String): Result<Unit> {
        if (appContext == null) return Result.failure(IllegalStateException("CutePetManager 未初始化"))
        val target = _presets.value.firstOrNull { it.id == petId }
            ?: return Result.failure(IllegalArgumentException("未找到对应萌宠预设"))

        val dirPath = target.directoryPath
        if (!dirPath.isNullOrBlank()) {
            try {
                File(dirPath).deleteRecursively()
            } catch (t: Throwable) {
                AppLogger.w(TAG, "删除萌宠目录失败: ${t.message}")
            }
        }

        val wasSelected = (_selectedPetId.value == petId)
        if (wasSelected) {
            try {
                PrefsManager.setSelectedCutePetId("")
            } catch (_: Throwable) {}
        }
        reloadPresets()
        if (wasSelected) {
            notifyPresetChanged(getSelectedPreset())
        }
        return Result.success(Unit)
    }

    /**
     * 导入 ZIP 萌宠动画包（兼容根目录直放 / 单层文件夹嵌套 / 单文件 xxx_idle.pag）
     */
    fun importFromZip(context: Context, uri: Uri): Result<CutePetPreset> {
        init(context)
        val ctx = context.applicationContext
        val zipDisplayName = resolveDisplayName(ctx, uri)
        val inputStream = ctx.contentResolver.openInputStream(uri)
            ?: return Result.failure(IllegalStateException("无法打开选中的 ZIP 文件"))
        return importFromZipStream(ctx, inputStream, zipDisplayName)
    }

    /**
     * 从本地临时 ZIP 文件导入萌宠动画包（供手机端 WebUI 上传 / 官网萌宠商店下载复用）
     */
    fun importFromZipFile(
        context: Context,
        file: File,
        originalDisplayName: String? = null,
        storeItemId: Int? = null,
        storeVersion: String? = null,
        overridePetName: String? = null
    ): Result<CutePetPreset> {
        init(context)
        val ctx = context.applicationContext
        if (!file.exists() || !file.isFile) {
            return Result.failure(IllegalStateException("上传的 ZIP 文件不存在"))
        }
        val inputStream = FileInputStream(file)
        return importFromZipStream(
            context = ctx,
            rawIn = inputStream,
            zipDisplayName = originalDisplayName ?: file.name,
            storeItemId = storeItemId,
            storeVersion = storeVersion,
            overridePetName = overridePetName
        )
    }

    private fun importFromZipStream(
        context: Context,
        rawIn: InputStream,
        zipDisplayName: String?,
        storeItemId: Int? = null,
        storeVersion: String? = null,
        overridePetName: String? = null
    ): Result<CutePetPreset> {
        val ctx = context.applicationContext
        val rootDir = File(ctx.filesDir, PETS_DIR_NAME).apply { mkdirs() }
        val stagingDir = File(ctx.cacheDir, "pet_import_${UUID.randomUUID().toString().take(8)}").apply {
            mkdirs()
        }

        try {
            var totalReadBytes = 0L
            val extractedFiles = ArrayList<Pair<String, File>>()

            rawIn.use { stream ->
                ZipInputStream(BufferedInputStream(stream)).use { zis ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val entry = zis.nextEntry ?: break
                        val rawEntryName = entry.name.replace('\\', '/')
                        if (entry.isDirectory || rawEntryName.isBlank()) {
                            zis.closeEntry()
                            continue
                        }
                        if (rawEntryName.contains("..") || rawEntryName.startsWith("/")) {
                            zis.closeEntry()
                            continue
                        }
                        val segments = rawEntryName.split('/').filter { it.isNotEmpty() }
                        val baseName = segments.lastOrNull() ?: ""
                        // 过滤 macOS 隐藏索引及系统目录
                        if (segments.any { it.equals("__MACOSX", ignoreCase = true) } ||
                            baseName.startsWith(".") ||
                            baseName.startsWith("._")
                        ) {
                            zis.closeEntry()
                            continue
                        }

                        val lowerBase = baseName.lowercase()
                        if (!lowerBase.endsWith(".pag") && lowerBase != "pet.json") {
                            zis.closeEntry()
                            continue
                        }

                        val outFile = File(stagingDir, "${extractedFiles.size}_$baseName")
                        var entryBytes = 0L
                        FileOutputStream(outFile).use { fos ->
                            while (true) {
                                val read = zis.read(buf)
                                if (read <= 0) break
                                entryBytes += read
                                totalReadBytes += read
                                if (entryBytes > MAX_SINGLE_PAG_BYTES || totalReadBytes > MAX_ZIP_TOTAL_BYTES) {
                                    throw IllegalStateException("ZIP 动画包体积超出安全限制")
                                }
                                fos.write(buf, 0, read)
                            }
                        }
                        extractedFiles.add(rawEntryName to outFile)
                        zis.closeEntry()
                    }
                }
            }

            if (extractedFiles.isEmpty()) {
                return Result.failure(IllegalArgumentException("ZIP 中未找到有效的 .pag 动画文件"))
            }

            // 解析嵌套目录结构（若所有文件均处于同一顶层文件夹，提取其名称作备用预设名）
            val pagEntries = extractedFiles.filter { it.first.lowercase().endsWith(".pag") }
            if (pagEntries.isEmpty()) {
                return Result.failure(IllegalArgumentException("ZIP 中缺少 .pag 动画文件"))
            }

            val topFolders = pagEntries.mapNotNull { (relPath, _) ->
                val parts = relPath.split('/').filter { it.isNotEmpty() }
                if (parts.size >= 2) parts.first() else null
            }.distinct()
            val nestedFolderName = if (topFolders.size == 1) topFolders.first() else null

            // 按命名规则匹配各槽位（支持多段待机 idle / idle1 / idle2 ... 以及其它动作单槽位）
            val idleCandidates = ArrayList<Triple<String, Int, File>>()
            val matchedFiles = EnumMap<CutePetAnimationSlot, File>(CutePetAnimationSlot::class.java)
            val unmatchedPags = ArrayList<Pair<String, File>>()

            for ((relPath, file) in pagEntries) {
                val baseName = relPath.substringAfterLast('/')
                val idleOrder = CutePetAnimationSlot.parseIdleSortIndex(baseName)
                if (idleOrder != null) {
                    idleCandidates.add(Triple(baseName, idleOrder, file))
                    continue
                }
                val slot = CutePetAnimationSlot.matchFileName(baseName)
                if (slot != null) {
                    // 若标准名与别名并存，优先保留精确标准名
                    val existing = matchedFiles[slot]
                    if (existing == null || baseName.equals(slot.standardFileName, ignoreCase = true)) {
                        matchedFiles[slot] = file
                    }
                } else {
                    unmatchedPags.add(baseName to file)
                }
            }

            // 兼容：若仅有 1 个 .pag 且未命中其它命名规则，兜底识别为 idle.pag
            if (idleCandidates.isEmpty() && pagEntries.size == 1 && unmatchedPags.size == 1) {
                val (baseName, f) = unmatchedPags.first()
                idleCandidates.add(Triple(baseName, -1, f))
            }

            if (idleCandidates.isEmpty()) {
                return Result.failure(
                    IllegalArgumentException("ZIP 中必须包含待机动画（如 idle.pag、xxx_idle.pag 或 idle1.pag）")
                )
            }

            idleCandidates.sortWith(compareBy({ it.second }, { it.first.lowercase() }))

            // 解析可选 pet.json 元数据
            var metaPetName: String? = null
            val petJsonEntry = extractedFiles.firstOrNull {
                it.first.substringAfterLast('/').equals("pet.json", ignoreCase = true)
            }
            if (petJsonEntry != null) {
                try {
                    val json = JSONObject(petJsonEntry.second.readText(Charsets.UTF_8))
                    metaPetName = json.optString("name", "").trim().takeIf { it.isNotEmpty() }
                } catch (t: Throwable) {
                    AppLogger.w(TAG, "解析 pet.json 失败，将自动回退文件名: ${t.message}")
                }
            }

            // 校验所有匹配到的 .pag 文件合法性，并从主待机动画 idle 第 0 帧抽取预览图
            try {
                PAG.SetDataReportEnabled(false)
            } catch (_: Throwable) {}

            var primaryIdlePag: PAGFile? = null
            for ((idx, candidate) in idleCandidates.withIndex()) {
                val (origName, _, f) = candidate
                val pf = PAGFile.Load(f.absolutePath)
                    ?: return Result.failure(IllegalArgumentException("$origName 解析失败，文件可能已损坏"))
                if (pf.width() <= 0 || pf.height() <= 0 || pf.duration() <= 0L) {
                    return Result.failure(IllegalArgumentException("$origName 分辨率或时长无效"))
                }
                if (idx == 0) {
                    primaryIdlePag = pf
                }
            }
            val idlePag = primaryIdlePag
                ?: return Result.failure(IllegalArgumentException("idle.pag 解析失败"))

            for ((slot, f) in matchedFiles) {
                if (slot == CutePetAnimationSlot.IDLE) continue
                val pf = PAGFile.Load(f.absolutePath)
                    ?: return Result.failure(IllegalArgumentException("${slot.standardFileName} 解析失败，请检查文件完整性"))
                if (pf.width() <= 0 || pf.height() <= 0 || pf.duration() <= 0L) {
                    return Result.failure(IllegalArgumentException("${slot.standardFileName} 分辨率或时长无效"))
                }
            }

            val petId = "pet_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}"
            val petDir = File(rootDir, petId).apply { mkdirs() }
            val savedSlots = EnumMap<CutePetAnimationSlot, String>(CutePetAnimationSlot::class.java)
            val savedIdleFiles = ArrayList<String>(idleCandidates.size)

            for ((idx, candidate) in idleCandidates.withIndex()) {
                val isOnce = CutePetAnimationSlot.isIdleOneShotFileName(candidate.first)
                val targetName = when {
                    idx == 0 && !isOnce -> CutePetAnimationSlot.IDLE.standardFileName
                    idx == 0 && isOnce -> "idle_once.pag"
                    isOnce -> "idle${idx}_once.pag"
                    else -> "idle$idx.pag"
                }
                val dst = File(petDir, targetName)
                candidate.third.copyTo(dst, overwrite = true)
                savedIdleFiles.add(dst.absolutePath)
                if (idx == 0) {
                    savedSlots[CutePetAnimationSlot.IDLE] = dst.absolutePath
                }
            }

            for ((slot, srcFile) in matchedFiles) {
                if (slot == CutePetAnimationSlot.IDLE) continue
                val dst = File(petDir, slot.standardFileName)
                srcFile.copyTo(dst, overwrite = true)
                savedSlots[slot] = dst.absolutePath
            }

            // 抽取首帧缩略图
            val previewFile = File(petDir, PREVIEW_FILE_NAME)
            val savedPreview = extractFirstFramePreview(idlePag, previewFile)

            val fallbackZipName = zipDisplayName
                ?.substringBeforeLast('.')
                ?.trim()
                ?.takeIf { it.isNotEmpty() && !it.all { ch -> ch.isDigit() } }
            val resolvedName = overridePetName?.trim()?.takeIf { it.isNotEmpty() }
                ?: metaPetName
                ?: nestedFolderName?.takeIf { it.isNotBlank() }
                ?: fallbackZipName
                ?: "自定义萌宠"

            val now = System.currentTimeMillis()
            val metaJson = JSONObject().apply {
                put("id", petId)
                put("name", resolvedName)
                put("createdAtMs", now)
                if (storeItemId != null) {
                    put("storeItemId", storeItemId)
                }
                if (!storeVersion.isNullOrBlank()) {
                    put("storeVersion", storeVersion)
                }
            }
            File(petDir, META_FILE_NAME).writeText(metaJson.toString(2), Charsets.UTF_8)

            // 若是从萌宠商店重复下载/更新同一条目，清理旧版目录避免重复卡片
            if (storeItemId != null) {
                _presets.value
                    .filter { it.storeItemId == storeItemId && it.id != petId }
                    .forEach { oldPreset ->
                        oldPreset.directoryPath?.let { oldDir ->
                            try {
                                File(oldDir).deleteRecursively()
                            } catch (_: Throwable) {}
                        }
                    }
            }

            val newPreset = CutePetPreset(
                id = petId,
                name = resolvedName,
                isBuiltIn = false,
                createdAtMs = now,
                directoryPath = petDir.absolutePath,
                previewPath = if (savedPreview) previewFile.absolutePath else null,
                fileSlots = savedSlots,
                idleFilePaths = savedIdleFiles,
                storeItemId = storeItemId,
                storeVersion = storeVersion
            )

            reloadPresets()
            selectPreset(petId)
            AppLogger.i(TAG, "萌宠包导入成功: id=$petId, name=$resolvedName, storeItemId=$storeItemId, idleCount=${savedIdleFiles.size}, slots=${savedSlots.keys}")
            return Result.success(newPreset)
        } catch (t: Throwable) {
            AppLogger.e(TAG, "导入萌宠 ZIP 失败: ${t.message}", t)
            return Result.failure(t)
        } finally {
            try {
                stagingDir.deleteRecursively()
            } catch (_: Throwable) {}
        }
    }

    private fun loadImportedPresetFromDir(dir: File): CutePetPreset? {
        val idleFiles = (dir.listFiles { f -> f.isFile && CutePetAnimationSlot.isIdleVariantFileName(f.name) } ?: emptyArray())
            .sortedWith(compareBy({ CutePetAnimationSlot.parseIdleSortIndex(it.name) ?: Int.MAX_VALUE }, { it.name.lowercase() }))
        if (idleFiles.isEmpty()) return null

        val metaFile = File(dir, META_FILE_NAME)
        var name = dir.name
        var createdAtMs = dir.lastModified()
        var storeItemId: Int? = null
        var storeVersion: String? = null
        if (metaFile.exists()) {
            try {
                val json = JSONObject(metaFile.readText(Charsets.UTF_8))
                name = json.optString("name", name).ifBlank { name }
                createdAtMs = json.optLong("createdAtMs", createdAtMs)
                if (json.has("storeItemId") && !json.isNull("storeItemId")) {
                    storeItemId = json.optInt("storeItemId").takeIf { it > 0 }
                }
                storeVersion = json.optString("storeVersion", "").takeIf { it.isNotBlank() }
            } catch (_: Throwable) {}
        }

        val slots = EnumMap<CutePetAnimationSlot, String>(CutePetAnimationSlot::class.java)
        slots[CutePetAnimationSlot.IDLE] = idleFiles.first().absolutePath
        for (slot in CutePetAnimationSlot.values()) {
            if (slot == CutePetAnimationSlot.IDLE) continue
            val f = File(dir, slot.standardFileName)
            if (f.exists() && f.isFile) {
                slots[slot] = f.absolutePath
            }
        }
        val previewFile = File(dir, PREVIEW_FILE_NAME)
        return CutePetPreset(
            id = dir.name,
            name = name,
            isBuiltIn = false,
            createdAtMs = createdAtMs,
            directoryPath = dir.absolutePath,
            previewPath = previewFile.takeIf { it.exists() }?.absolutePath,
            fileSlots = slots,
            idleFilePaths = idleFiles.map { it.absolutePath },
            storeItemId = storeItemId,
            storeVersion = storeVersion
        )
    }

    private fun cleanupLegacyBuiltinPreviewAsync(ctx: Context) {
        Thread({
            try {
                ctx.cacheDir?.listFiles { f ->
                    f.name.startsWith("pet_builtin_leimu_preview")
                }?.forEach { it.delete() }
            } catch (_: Throwable) {}
        }, "XiaoOuPetCacheCleanup").start()
    }

    private fun extractFirstFramePreview(pagFile: PAGFile, outFile: File): Boolean {
        var decoder: PAGDecoder? = null
        var bmp: Bitmap? = null
        return try {
            val maxDim = 160f
            val rawW = pagFile.width().coerceAtLeast(1)
            val rawH = pagFile.height().coerceAtLeast(1)
            val scale = min(1f, maxDim / maxOf(rawW, rawH).toFloat())
            decoder = PAGDecoder.Make(pagFile, 1f, scale) ?: return false
            val w = decoder.width().coerceAtLeast(1)
            val h = decoder.height().coerceAtLeast(1)
            bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val ok = decoder.copyFrameTo(bmp, 0)
            if (!ok) return false
            FileOutputStream(outFile).use { fos ->
                bmp.compress(Bitmap.CompressFormat.PNG, 92, fos)
            }
            true
        } catch (t: Throwable) {
            AppLogger.w(TAG, "抽取萌宠预览图失败: ${t.message}")
            false
        } finally {
            try { decoder?.release() } catch (_: Throwable) {}
            try { bmp?.takeIf { !it.isRecycled }?.recycle() } catch (_: Throwable) {}
        }
    }

    private fun resolveDisplayName(context: Context, uri: Uri): String? {
        try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) {
                            return cursor.getString(idx)
                        }
                    }
                }
        } catch (_: Throwable) {}
        return uri.lastPathSegment?.substringAfterLast('/')
    }

    private fun notifyPresetChanged(preset: CutePetPreset?) {
        val snapshot = synchronized(lock) { presetListeners.toList() }
        for (listener in snapshot) {
            listener.invoke(preset)
        }
    }
}
