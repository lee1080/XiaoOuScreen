package com.car.xiaoouscreen.pet

import java.io.File

/**
 * 萌宠动作槽位枚举
 *
 * 所有状态均以 IDLE 第 0 帧（idle[0]）作为统一原点姿态：
 * - IDLE: 待机循环（必选）
 * - MUSIC_ENTER: 待机原点 -> 听音乐姿态
 * - MUSIC_LOOP: 听音乐循环
 * - MUSIC_EXIT: 听音乐姿态 -> 待机原点（缺省时若存在 MUSIC_ENTER 则自动倒放 MUSIC_ENTER）
 * - LISTEN_ENTER: 待机原点 -> 语音聆听姿态
 * - LISTEN_LOOP: 语音聆听循环
 * - LISTEN_EXIT: 语音聆听姿态 -> 待机原点（缺省时若存在 LISTEN_ENTER 则自动倒放 LISTEN_ENTER）
 */
enum class CutePetAnimationSlot(val standardFileName: String) {
    IDLE("idle.pag"),
    MUSIC_ENTER("music_enter.pag"),
    MUSIC_LOOP("music_loop.pag"),
    MUSIC_EXIT("music_exit.pag"),
    LISTEN_ENTER("listen_enter.pag"),
    LISTEN_LOOP("listen_loop.pag"),
    LISTEN_EXIT("listen_exit.pag");

    companion object {
        private val IDLE_VARIANT_REGEX = Regex("^(?:.+[_-])?idle(?:[_-]?(\\d+))?(?:[_-](once))?$")

        /**
         * 判断文件名是否属于待机动画变体（支持 idle.pag、idle1.pag、idle2_once.pag、xxx_idle2_once.pag 等）
         */
        fun isIdleVariantFileName(rawFileName: String): Boolean {
            val lower = rawFileName.trim().lowercase()
            if (!lower.endsWith(".pag")) return false
            val stem = lower.removeSuffix(".pag")
            return IDLE_VARIANT_REGEX.matches(stem)
        }

        /**
         * 判断待机文件是否为单向正放彩蛋动画（如 idle2_once.pag / xxx_idle_once.pag）
         */
        fun isIdleOneShotFileName(rawFileName: String): Boolean {
            val baseName = rawFileName.substringAfterLast('/').substringAfterLast('\\').trim().lowercase()
            if (!baseName.endsWith(".pag")) return false
            val stem = baseName.removeSuffix(".pag")
            val match = IDLE_VARIANT_REGEX.matchEntire(stem) ?: return false
            return match.groupValues.getOrNull(2).equals("once", ignoreCase = true)
        }

        /**
         * 提取待机动画的排序序号：普通无编号 idle 最前（-2），单向无编号 idle_once 次之（-1），
         * 带数字后缀的按序号排列且普通段排在同序号 _once 之前。非待机文件返回 null。
         */
        fun parseIdleSortIndex(rawFileName: String): Int? {
            val baseName = rawFileName.substringAfterLast('/').substringAfterLast('\\').trim().lowercase()
            if (!baseName.endsWith(".pag")) return null
            val stem = baseName.removeSuffix(".pag")
            val match = IDLE_VARIANT_REGEX.matchEntire(stem) ?: return null
            val numStr = match.groupValues.getOrNull(1).orEmpty()
            val isOnce = match.groupValues.getOrNull(2).equals("once", ignoreCase = true)
            return if (numStr.isEmpty()) {
                if (isOnce) -1 else -2
            } else {
                val n = numStr.toIntOrNull() ?: 0
                n * 2 + if (isOnce) 1 else 0
            }
        }

        fun matchFileName(rawFileName: String): CutePetAnimationSlot? {
            val lower = rawFileName.trim().lowercase()
            if (!lower.endsWith(".pag")) return null
            val stem = lower.removeSuffix(".pag")

            // 1. 精确标准命名或前缀扩展命名（如 leimu_idle.pag -> _idle, leimu_idle1.pag -> IDLE）
            return when {
                IDLE_VARIANT_REGEX.matches(stem) -> IDLE
                stem == "music_enter" || stem.endsWith("_music_enter") -> MUSIC_ENTER
                stem == "music_loop" || stem.endsWith("_music_loop") || stem == "music" || stem.endsWith("_music") -> MUSIC_LOOP
                stem == "music_exit" || stem.endsWith("_music_exit") -> MUSIC_EXIT
                stem == "listen_enter" || stem.endsWith("_listen_enter") || stem == "voice_enter" || stem.endsWith("_voice_enter") -> LISTEN_ENTER
                stem == "listen_loop" || stem.endsWith("_listen_loop") || stem == "listen" || stem.endsWith("_listen") ||
                    stem == "voice_loop" || stem.endsWith("_voice_loop") || stem == "voice" || stem.endsWith("_voice") -> LISTEN_LOOP
                stem == "listen_exit" || stem.endsWith("_listen_exit") || stem == "voice_exit" || stem.endsWith("_voice_exit") -> LISTEN_EXIT
                else -> null
            }
        }
    }
}

/**
 * 萌宠目标行为状态（优先级：LISTEN > MUSIC > IDLE）
 */
enum class CutePetTargetState {
    IDLE,
    MUSIC,
    LISTEN
}

/**
 * 待机动画分段条目
 */
data class CutePetIdleVariant(
    val isAsset: Boolean,
    val path: String,
    val isOneShot: Boolean
)

/**
 * 萌宠预设实体（本地导入或官网萌宠商店下载）
 */
data class CutePetPreset(
    val id: String,
    val name: String,
    val isBuiltIn: Boolean = false,
    val createdAtMs: Long,
    val directoryPath: String? = null,
    val previewPath: String? = null,
    val assetSlots: Map<CutePetAnimationSlot, String> = emptyMap(),
    val fileSlots: Map<CutePetAnimationSlot, String> = emptyMap(),
    val idleAssetPaths: List<String> = emptyList(),
    val idleFilePaths: List<String> = emptyList(),
    val storeItemId: Int? = null,
    val storeVersion: String? = null
) {
    val supportsMusic: Boolean
        get() = hasSlot(CutePetAnimationSlot.MUSIC_LOOP) || hasSlot(CutePetAnimationSlot.MUSIC_ENTER)

    val supportsListen: Boolean
        get() = hasSlot(CutePetAnimationSlot.LISTEN_LOOP) || hasSlot(CutePetAnimationSlot.LISTEN_ENTER)

    /**
     * 获取待机动画全量候选项列表（含是否单向正放 _once 标记）
     */
    fun idleSourceEntries(): List<CutePetIdleVariant> {
        val out = ArrayList<CutePetIdleVariant>()
        val assets = if (idleAssetPaths.isNotEmpty()) idleAssetPaths else listOfNotNull(assetSlots[CutePetAnimationSlot.IDLE])
        for (a in assets) {
            if (a.isNotBlank()) {
                out.add(CutePetIdleVariant(isAsset = true, path = a, isOneShot = CutePetAnimationSlot.isIdleOneShotFileName(a)))
            }
        }
        val files = if (idleFilePaths.isNotEmpty()) idleFilePaths else listOfNotNull(fileSlots[CutePetAnimationSlot.IDLE])
        for (f in files) {
            if (f.isNotBlank() && File(f).exists()) {
                out.add(CutePetIdleVariant(isAsset = false, path = f, isOneShot = CutePetAnimationSlot.isIdleOneShotFileName(f)))
            }
        }
        return out
    }

    val idleVariantCount: Int
        get() = idleSourceEntries().size.coerceAtLeast(if (hasSlot(CutePetAnimationSlot.IDLE)) 1 else 0)

    val onceIdleCount: Int
        get() = idleSourceEntries().count { it.isOneShot }

    fun hasSlot(slot: CutePetAnimationSlot): Boolean {
        if (slot == CutePetAnimationSlot.IDLE) {
            if (idleAssetPaths.isNotEmpty()) return true
            if (idleFilePaths.any { File(it).exists() }) return true
        }
        if (assetSlots.containsKey(slot)) return true
        val path = fileSlots[slot] ?: return false
        return File(path).exists()
    }
}
