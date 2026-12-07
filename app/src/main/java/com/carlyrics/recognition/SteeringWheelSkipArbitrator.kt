package com.carlyrics.recognition

import com.carlyrics.model.MusicSource

/**
 * 方向盘上一曲/下一曲转发仲裁器（纯逻辑，无 Android 运行时依赖，便于单元测试）。
 *
 * 核心目标：
 * 1. 蓝牙或原厂音源正在播放时，即使系统 AudioFocus 仍残留第三方包名，也绝不唤醒后台暂停的第三方播放器；
 * 2. 当 AudioManager 当前活跃包名为空 (null) 且无第三方播放器在播时，让位给原厂响应，禁止兜底唤醒暂停态第三方应用；
 * 3. 仅在明确确认第三方正在播放，或系统焦点仍明确归属该第三方且当前无原厂/蓝牙活动时，才转发给对应第三方会话。
 */
internal object SteeringWheelSkipArbitrator {

    data class SessionSnapshot(
        val packageName: String,
        val isNativeHandled: Boolean,
        val isBluetooth: Boolean,
        val isPlaying: Boolean,
        val isPaused: Boolean,
        val score: Long
    )

    data class SkipContext(
        val activeAudioPkg: String?,
        val currentTrackSource: MusicSource?,
        val currentTrackPkg: String?,
        val currentTrackIsPlaying: Boolean,
        val isBtA2dpStreaming: Boolean,
        val btPausedOrSuppressed: Boolean,
        val isMusicActive: Boolean,
        val sessions: List<SessionSnapshot>
    )

    sealed class SkipDecision {
        data class TargetSession(val packageName: String, val isBluetooth: Boolean) : SkipDecision()
        data class GlobalMediaKeyFallback(val targetLabel: String) : SkipDecision()
        data class YieldToNative(val reason: String) : SkipDecision()
    }

    fun decide(
        ctx: SkipContext,
        isNativePackage: (String?) -> Boolean
    ): SkipDecision {
        val activePkg = ctx.activeAudioPkg?.trim()?.takeIf { it.isNotEmpty() }
        return decideInternal(
            ctx = ctx,
            activePkg = activePkg,
            isNativeActiveAudioPkg = isNativePackage(activePkg),
            isNativePackage = isNativePackage
        )
    }

    private fun decideInternal(
        ctx: SkipContext,
        activePkg: String?,
        isNativeActiveAudioPkg: Boolean,
        isNativePackage: (String?) -> Boolean
    ): SkipDecision {
        val thirdPartySessions = ctx.sessions.filter { !it.isNativeHandled }
        val playingThirdParty = thirdPartySessions.filter { it.isPlaying }
        val btSessions = ctx.sessions.filter { it.isBluetooth }

        val isBtPlaying = (ctx.currentTrackSource == MusicSource.BLUETOOTH && ctx.currentTrackIsPlaying) ||
            (ctx.isBtA2dpStreaming && !ctx.btPausedOrSuppressed) ||
            btSessions.any { it.isPlaying }

        val isOtherNativePlaying = ctx.currentTrackIsPlaying && (
            ctx.currentTrackSource == MusicSource.KUGOU_NATIVE ||
                (ctx.currentTrackSource != MusicSource.BLUETOOTH && isNativePackage(ctx.currentTrackPkg))
            )

        val currentIsThirdPartyPlaying = ctx.currentTrackIsPlaying &&
            ctx.currentTrackSource == MusicSource.MEDIA_SESSION &&
            !ctx.currentTrackPkg.isNullOrBlank() &&
            playingThirdParty.any { it.packageName == ctx.currentTrackPkg }

        // 1. 蓝牙正在播放且并非三方音源为主控时：严禁转发给后台第三方，若原厂因残留三方焦点而拒收，则直接补偿蓝牙会话
        if (isBtPlaying && !currentIsThirdPartyPlaying) {
            if (activePkg != null && !isNativeActiveAudioPkg) {
                val btTarget = btSessions.maxByOrNull { it.score }
                if (btTarget != null) {
                    return SkipDecision.TargetSession(btTarget.packageName, isBluetooth = true)
                }
            }
            return SkipDecision.YieldToNative("当前蓝牙正在播放，禁止转发至后台第三方播放器")
        }

        // 2. 原厂内置音源正在播放且无在播第三方会话：直接让位原厂
        if (isOtherNativePlaying && playingThirdParty.isEmpty()) {
            return SkipDecision.YieldToNative("当前原厂音源正在播放")
        }

        // 3. 明确存在正在播放/缓冲的三方播放器：优先发给正在播放的三方，绝不误发给暂停态会话
        if (playingThirdParty.isNotEmpty()) {
            val chosen = selectFromPlaying(
                playing = playingThirdParty,
                activePkg = activePkg,
                isNativeActiveAudioPkg = isNativeActiveAudioPkg,
                currentTrackPkg = ctx.currentTrackPkg
            )
            return SkipDecision.TargetSession(chosen.packageName, isBluetooth = false)
        }

        // 4. 所有音源均未在播：
        // 4a. activePkg 为空或原厂包名时，车机原厂 MusicController.responseWheelControl() 会响应方控，小欧屏必须让位，避免双唤醒
        if (activePkg == null || isNativeActiveAudioPkg) {
            return SkipDecision.YieldToNative("无在播三方播放器且焦点归属原厂或为空")
        }

        // 4b. activePkg 明确归属第三方（例如先停蓝牙、再开网易云、随后网易云也暂停），但若最近一次真实在播轨迹已是蓝牙/原厂，则不唤醒旧三方
        if (ctx.currentTrackSource == MusicSource.BLUETOOTH) {
            val btTarget = btSessions.maxByOrNull { it.score }
            if (btTarget != null) {
                return SkipDecision.TargetSession(btTarget.packageName, isBluetooth = true)
            }
            return SkipDecision.YieldToNative("最近活跃音轨为蓝牙，不唤醒残留焦点的第三方播放器")
        }
        if (ctx.currentTrackSource == MusicSource.KUGOU_NATIVE) {
            return SkipDecision.YieldToNative("最近活跃音轨为原厂酷狗，不唤醒残留焦点的第三方播放器")
        }

        // 4c. 仅精确匹配 activePkg 对应的第三方会话（不向任意其他后台暂停会话兜底）
        thirdPartySessions.firstOrNull { it.packageName == activePkg }?.let { matched ->
            return SkipDecision.TargetSession(matched.packageName, isBluetooth = false)
        }

        // 5. 无对应 MediaSession 时的全局媒体键兜底：仅当确认焦点在第三方且无蓝牙/原厂主导时允许
        return SkipDecision.GlobalMediaKeyFallback(activePkg)
    }

    private fun selectFromPlaying(
        playing: List<SessionSnapshot>,
        activePkg: String?,
        isNativeActiveAudioPkg: Boolean,
        currentTrackPkg: String?
    ): SessionSnapshot {
        if (activePkg != null && !isNativeActiveAudioPkg) {
            playing.firstOrNull { it.packageName == activePkg }?.let { return it }
        }
        if (!currentTrackPkg.isNullOrBlank()) {
            playing.firstOrNull { it.packageName == currentTrackPkg }?.let { return it }
        }
        return playing.maxByOrNull { it.score }!!
    }
}
