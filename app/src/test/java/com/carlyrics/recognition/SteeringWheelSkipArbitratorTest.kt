package com.carlyrics.recognition

import com.carlyrics.model.MusicSource

/**
 * 方向盘切歌仲裁器自检测试（覆盖蓝牙与第三方播放器共存/交替暂停等核心场景）
 */
object SteeringWheelSkipArbitratorTest {

    private fun check(condition: Boolean, message: String) {
        if (!condition) {
            throw AssertionError("Test failed: $message")
        }
    }

    private fun isNative(pkg: String?): Boolean {
        val p = pkg?.trim()?.lowercase().orEmpty()
        if (p.isEmpty()) return false
        return p == "com.car.xiaoouscreen" ||
            p == "com.chinatsp.music" ||
            p == "com.oushang.radio" ||
            p.startsWith("com.oushang.radio.") ||
            p == "com.chinatsp.phone" ||
            p.contains("bluetooth")
    }

    private fun btSession(playing: Boolean, score: Long = 50_000L) = SteeringWheelSkipArbitrator.SessionSnapshot(
        packageName = "com.android.bluetooth",
        isNativeHandled = true,
        isBluetooth = true,
        isPlaying = playing,
        isPaused = !playing,
        score = score
    )

    private fun thirdPartySession(pkg: String, playing: Boolean, score: Long = if (playing) 55_000L else 8_000L) =
        SteeringWheelSkipArbitrator.SessionSnapshot(
            packageName = pkg,
            isNativeHandled = false,
            isBluetooth = false,
            isPlaying = playing,
            isPaused = !playing,
            score = score
        )

    private fun testBluetoothPlayingWithStaleNeteaseFocusNeverWakesNetease() {
        // 复现真实日志 09:46:06.947 场景：蓝牙正在播《奔》，网易云暂停在后台，但 activeAudioPkg 仍残留网易云
        val decision = SteeringWheelSkipArbitrator.decide(
            ctx = SteeringWheelSkipArbitrator.SkipContext(
                activeAudioPkg = "com.netease.cloudmusic.iot",
                currentTrackSource = MusicSource.BLUETOOTH,
                currentTrackPkg = "com.android.bluetooth",
                currentTrackIsPlaying = true,
                isBtA2dpStreaming = true,
                btPausedOrSuppressed = false,
                isMusicActive = true,
                sessions = listOf(
                    btSession(playing = true),
                    thirdPartySession("com.netease.cloudmusic.iot", playing = false)
                )
            ),
            isNativePackage = ::isNative
        )
        check(
            decision == SteeringWheelSkipArbitrator.SkipDecision.TargetSession("com.android.bluetooth", isBluetooth = true),
            "Should compensate Bluetooth skip when Bluetooth is playing and stale third-party holds focus, got $decision"
        )
    }

    private fun testBluetoothPlayingWithNullOrNativeFocusYieldsToFactory() {
        // 蓝牙在播且焦点为 null 或 com.chinatsp.music 时，原厂自己会处理切歌，小欧屏必须让位避免连跳两首
        for (pkg in listOf(null, "", "com.chinatsp.music")) {
            val decision = SteeringWheelSkipArbitrator.decide(
                ctx = SteeringWheelSkipArbitrator.SkipContext(
                    activeAudioPkg = pkg,
                    currentTrackSource = MusicSource.BLUETOOTH,
                    currentTrackPkg = "com.android.bluetooth",
                    currentTrackIsPlaying = true,
                    isBtA2dpStreaming = true,
                    btPausedOrSuppressed = false,
                    isMusicActive = true,
                    sessions = listOf(
                        btSession(playing = true),
                        thirdPartySession("com.netease.cloudmusic.iot", playing = false)
                    )
                ),
                isNativePackage = ::isNative
            )
            check(
                decision is SteeringWheelSkipArbitrator.SkipDecision.YieldToNative,
                "Should yield to native when Bluetooth playing and activePkg=$pkg, got $decision"
            )
        }
    }

    private fun testPausedBtThenNeteasePlayedThenPausedControlsOnlyNetease() {
        // 用户提问场景：蓝牙暂停 -> 开网易云播放 -> 网易云也暂停，此时 activePkg 归属网易云且 currentTrack 为网易云
        val decision = SteeringWheelSkipArbitrator.decide(
            ctx = SteeringWheelSkipArbitrator.SkipContext(
                activeAudioPkg = "com.netease.cloudmusic.iot",
                currentTrackSource = MusicSource.MEDIA_SESSION,
                currentTrackPkg = "com.netease.cloudmusic.iot",
                currentTrackIsPlaying = false,
                isBtA2dpStreaming = false,
                btPausedOrSuppressed = true,
                isMusicActive = false,
                sessions = listOf(
                    btSession(playing = false),
                    thirdPartySession("com.netease.cloudmusic.iot", playing = false)
                )
            ),
            isNativePackage = ::isNative
        )
        check(
            decision == SteeringWheelSkipArbitrator.SkipDecision.TargetSession("com.netease.cloudmusic.iot", isBluetooth = false),
            "Should control NetEase when NetEase was last active and still holds activePkg, got $decision"
        )
    }

    private fun testBothPausedWithNullActivePkgYieldsToNative() {
        // 两者都暂停且 activePkg 已释放为 null 时，原厂 responseWheelControl() 会响应，小欧屏绝不兜底唤醒暂停态网易云
        val decision = SteeringWheelSkipArbitrator.decide(
            ctx = SteeringWheelSkipArbitrator.SkipContext(
                activeAudioPkg = null,
                currentTrackSource = MusicSource.MEDIA_SESSION,
                currentTrackPkg = "com.netease.cloudmusic.iot",
                currentTrackIsPlaying = false,
                isBtA2dpStreaming = false,
                btPausedOrSuppressed = true,
                isMusicActive = false,
                sessions = listOf(
                    btSession(playing = false),
                    thirdPartySession("com.netease.cloudmusic.iot", playing = false)
                )
            ),
            isNativePackage = ::isNative
        )
        check(
            decision is SteeringWheelSkipArbitrator.SkipDecision.YieldToNative,
            "Must yield to native when activePkg is null and no third-party is playing, got $decision"
        )
    }

    private fun testPlayingThirdPartyWinsEvenIfFocusIsNullOrNative() {
        // 第三方播放器确凿正在播放且无蓝牙/原厂在播时，必须正常转发给该第三方播放器
        val decision = SteeringWheelSkipArbitrator.decide(
            ctx = SteeringWheelSkipArbitrator.SkipContext(
                activeAudioPkg = null,
                currentTrackSource = MusicSource.MEDIA_SESSION,
                currentTrackPkg = "com.netease.cloudmusic.iot",
                currentTrackIsPlaying = true,
                isBtA2dpStreaming = false,
                btPausedOrSuppressed = true,
                isMusicActive = true,
                sessions = listOf(
                    btSession(playing = false),
                    thirdPartySession("com.netease.cloudmusic.iot", playing = true)
                )
            ),
            isNativePackage = ::isNative
        )
        check(
            decision == SteeringWheelSkipArbitrator.SkipDecision.TargetSession("com.netease.cloudmusic.iot", isBluetooth = false),
            "Playing third-party app must receive skip even if activePkg is null, got $decision"
        )
    }

    private fun testKugouNativePlayingYieldsEvenWithStaleFocus() {
        val decision = SteeringWheelSkipArbitrator.decide(
            ctx = SteeringWheelSkipArbitrator.SkipContext(
                activeAudioPkg = "com.netease.cloudmusic.iot",
                currentTrackSource = MusicSource.KUGOU_NATIVE,
                currentTrackPkg = "com.chinatsp.music",
                currentTrackIsPlaying = true,
                isBtA2dpStreaming = false,
                btPausedOrSuppressed = true,
                isMusicActive = true,
                sessions = listOf(
                    thirdPartySession("com.netease.cloudmusic.iot", playing = false)
                )
            ),
            isNativePackage = ::isNative
        )
        check(
            decision is SteeringWheelSkipArbitrator.SkipDecision.YieldToNative,
            "Kugou native playing must yield and never wake paused third-party, got $decision"
        )
    }

    @JvmStatic
    fun main(args: Array<String>) {
        testBluetoothPlayingWithStaleNeteaseFocusNeverWakesNetease()
        testBluetoothPlayingWithNullOrNativeFocusYieldsToFactory()
        testPausedBtThenNeteasePlayedThenPausedControlsOnlyNetease()
        testBothPausedWithNullActivePkgYieldsToNative()
        testPlayingThirdPartyWinsEvenIfFocusIsNullOrNative()
        testKugouNativePlayingYieldsEvenWithStaleFocus()
        println("ALL SteeringWheelSkipArbitratorTest CHECKS PASSED (6/6 groups)")
    }
}
