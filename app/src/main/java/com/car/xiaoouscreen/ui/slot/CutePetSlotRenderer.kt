package com.car.xiaoouscreen.ui.slot

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import com.car.xiaoouscreen.pet.CutePetAnimationSlot
import com.car.xiaoouscreen.pet.CutePetManager
import com.car.xiaoouscreen.pet.CutePetPreset
import com.car.xiaoouscreen.pet.CutePetSignalCoordinator
import com.car.xiaoouscreen.pet.CutePetTargetState
import com.carlyrics.util.AppLogger
import org.libpag.PAG
import org.libpag.PAGDecoder
import org.libpag.PAGFile
import java.io.File
import java.util.EnumMap
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 「萌宠陪伴」PAG 动画分区渲染器（支持多状态机、Ping-Pong 省内存往复循环与 1.5x 倒放归位）
 *
 * 动画状态机与内存优化规范：
 * 1. 统一原点姿态：idle[0] 为全局公共锚点；
 * 2. Ping-Pong 往复循环：IDLE / MUSIC_LOOP / LISTEN_LOOP 均采用 0 -> N-1 -> 0 往复播放；
 * 3. 状态切换归位：循环或进入动画中途被打断时，以 1.5x 速率平稳倒放回到当前动作第 0 帧，
 *    再衔接 exit（或倒放 enter）回到 idle[0]，随后进入下一状态；
 * 4. 按需懒加载与空闲自动释放：
 *    - 仅常驻当前活跃状态槽位；MUSIC_* / LISTEN_* 按需加载，回到 IDLE 15 秒后自动回收非待机解码器；
 *    - 全部视图切走萌宠或隐藏超过 15 秒后，自动释放全部 PAGDecoder 与双缓冲位图，归还 Native 内存；
 * 5. 任意分辨率 PAG 均按 405×384 等比居中缩放且不裁剪显示。
 */
class CutePetSlotRenderer(
    context: Context,
    private val onFrameReady: () -> Unit
) : XiaoOuSlotRenderer {

    override val type: XiaoOuSlotType = XiaoOuSlotType.CUTE_PET

    private val appContext = context.applicationContext
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val srcRect = Rect()
    private val dstRect = RectF()

    private var isPlayingActive = false
    private var isReleased = false

    init {
        CutePetManager.init(appContext)
        CutePetSignalCoordinator.init(appContext)
        CutePetPagSession.retain(appContext)
    }

    override fun setPlaybackActive(active: Boolean) {
        if (isReleased) return
        if (isPlayingActive == active) return
        isPlayingActive = active
        if (active) {
            CutePetPagSession.activateViewer(this, onFrameReady)
        } else {
            CutePetPagSession.deactivateViewer(this)
        }
    }

    override fun draw(
        canvas: Canvas,
        region: XiaoOuSlotRegion,
        ctx: XiaoOuSlotRenderContext,
        alphaFactor: Float
    ) {
        val a = alphaFactor.coerceIn(0f, 1f)
        if (a <= 0.005f) return

        CutePetPagSession.drawCurrentFrame(
            canvas = canvas,
            region = region,
            alpha = a,
            paint = bitmapPaint,
            srcRect = srcRect,
            dstRect = dstRect
        )
    }

    override fun release() {
        if (isReleased) return
        isReleased = true
        if (isPlayingActive) {
            isPlayingActive = false
            CutePetPagSession.deactivateViewer(this)
        }
        CutePetPagSession.releaseRef()
    }
}

/**
 * 萌宠 PAG 共享双缓冲解码与按需状态机引擎
 */
private object CutePetPagSession {

    private const val TAG = "CutePetPagSession"
    private const val LOGICAL_SLOT_WIDTH = 405f
    private const val LOGICAL_SLOT_HEIGHT = 384f
    private const val MAX_DECODE_FPS = 30f
    private const val DEFAULT_FPS = 24f
    private const val REWIND_SPEED_MULTIPLIER = 1.5
    private const val ONCE_EASTER_EGG_PROBABILITY = 0.25f
    private const val IDLE_TRIM_DELAY_MS = 15_000L
    private const val INACTIVE_RELEASE_DELAY_MS = 15_000L
    private const val MAX_CACHED_IDLE_VARIANTS = 2

    private enum class Phase {
        IDLE_LOOP,
        IDLE_REWIND,
        IDLE_FINISH_FORWARD,
        MUSIC_ENTER,
        MUSIC_ENTER_REWIND,
        MUSIC_LOOP,
        MUSIC_LOOP_REWIND,
        MUSIC_EXIT,
        LISTEN_ENTER,
        LISTEN_ENTER_REWIND,
        LISTEN_LOOP,
        LISTEN_LOOP_REWIND,
        LISTEN_EXIT
    }

    private class LoadedSlot(
        val pagFile: PAGFile,
        val decoder: PAGDecoder,
        val numFrames: Int,
        val fps: Float,
        val width: Int,
        val height: Int,
        val isOneShot: Boolean = false
    ) {
        fun release() {
            try {
                decoder.release()
            } catch (_: Throwable) {}
        }
    }

    private val stateLock = Any()
    private val swapLock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var sessionAppContext: Context? = null
    private var refCount = 0
    private var listenersRegistered = false
    private val activeViewers = LinkedHashMap<CutePetSlotRenderer, () -> Unit>()

    private var decodeThread: HandlerThread? = null
    private var decodeHandler: Handler? = null
    private var isTickScheduled = false
    private var isActiveSession = false

    // 仅在 decodeThread 访问的状态
    private var loadedPresetId: String? = null
    private var activePreset: CutePetPreset? = null
    private val loadedSlots = EnumMap<CutePetAnimationSlot, LoadedSlot>(CutePetAnimationSlot::class.java)
    private val idleVariantCache = LinkedHashMap<Int, LoadedSlot>(4, 0.75f, true)
    private val failedSlots = HashSet<CutePetAnimationSlot>()
    private val failedIdleIndices = HashSet<Int>()
    private var activeIdleIndex: Int = 0

    private var currentPhase: Phase = Phase.IDLE_LOOP
    private var currentSlot: CutePetAnimationSlot = CutePetAnimationSlot.IDLE
    private var frameFloat: Double = 0.0
    private var frameDir: Int = 1 // +1 正放, -1 倒放
    private var speedMultiplier: Double = 1.0
    private var exitUsesReversedEnter: Boolean = false
    private var lastStepUptimeMs: Long = 0L
    private var lastDecodedSlot: CutePetAnimationSlot? = null
    private var lastDecodedFrame: Int = -1

    @Volatile
    private var pendingTargetState: CutePetTargetState = CutePetTargetState.IDLE

    // 双缓冲位图：front 仅用于 draw（swapLock 保护），back 仅用于 decodeThread 写入
    private var frontBitmap: Bitmap? = null
    private var backBitmap: Bitmap? = null
    private var hasValidFrame = false

    // 空状态占位绘制缓存（零 GC 复用）
    private val emptyCardRect = RectF()
    private val emptyToeRect = RectF()
    private val emptyCardBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = android.graphics.Color.parseColor("#0F172A")
    }
    private val emptyCardBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f
        color = android.graphics.Color.parseColor("#64748B")
    }
    private val emptyPawPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = android.graphics.Color.parseColor("#38BDF8")
    }
    private val emptyTitlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 22f
        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
        textAlign = Paint.Align.CENTER
        color = android.graphics.Color.WHITE
    }
    private val emptySubPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 14.5f
        typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
        color = android.graphics.Color.parseColor("#CBD5E1")
    }

    private val presetChangedListener: (CutePetPreset?) -> Unit = { newPreset ->
        onPresetChanged(newPreset)
    }

    private val signalListener: (CutePetTargetState) -> Unit = { newState ->
        onDesiredStateChanged(newState)
    }

    private val notifyMainRunnable = Runnable {
        val callbacks: List<() -> Unit>
        synchronized(stateLock) {
            if (activeViewers.isEmpty()) return@Runnable
            callbacks = activeViewers.values.toList()
        }
        for (i in callbacks.indices) {
            callbacks[i].invoke()
        }
    }

    private val tickRunnable = object : Runnable {
        override fun run() {
            synchronized(stateLock) {
                isTickScheduled = false
                if (!isActiveSession || activeViewers.isEmpty()) return
            }
            stepStateMachineOnWorker()
        }
    }

    // 回到待机状态满 15 秒后，释放非 IDLE 动作解码器（MUSIC_* / LISTEN_*）以节省约 25~30MB Native 内存
    private val trimNonIdleSlotsRunnable = Runnable {
        synchronized(stateLock) {
            if (!isActiveSession || activeViewers.isEmpty()) return@Runnable
        }
        if (currentPhase == Phase.IDLE_LOOP && pendingTargetState == CutePetTargetState.IDLE) {
            trimNonIdleSlotsOnWorker()
        }
    }

    // 全部视图停用萌宠（如切回天气或关闭投屏）满 15 秒后，彻底释放解码器与双缓冲位图
    private val inactiveReleaseRunnable = Runnable {
        synchronized(stateLock) {
            if (isActiveSession || activeViewers.isNotEmpty()) return@Runnable
        }
        releaseAllCachedGraphicsOnWorker(reason = "非活跃超时 15s 自动回收")
    }

    fun retain(appContext: Context) {
        synchronized(stateLock) {
            sessionAppContext = appContext.applicationContext
            refCount++
            if (!listenersRegistered) {
                listenersRegistered = true
                CutePetManager.addPresetChangedListener(presetChangedListener)
                CutePetSignalCoordinator.addStateListener(signalListener)
            }
            pendingTargetState = CutePetSignalCoordinator.targetState.value
        }
    }

    fun releaseRef() {
        var shouldDestroyNative = false
        synchronized(stateLock) {
            if (refCount > 0) refCount--
            if (refCount == 0 && activeViewers.isEmpty()) {
                isActiveSession = false
                isTickScheduled = false
                decodeHandler?.removeCallbacks(tickRunnable)
                decodeHandler?.removeCallbacks(trimNonIdleSlotsRunnable)
                decodeHandler?.removeCallbacks(inactiveReleaseRunnable)
                if (listenersRegistered) {
                    listenersRegistered = false
                    CutePetManager.removePresetChangedListener(presetChangedListener)
                    CutePetSignalCoordinator.removeStateListener(signalListener)
                }
                shouldDestroyNative = true
            }
        }
        if (shouldDestroyNative) {
            mainHandler.removeCallbacks(notifyMainRunnable)
            decodeHandler?.post {
                synchronized(stateLock) {
                    if (refCount > 0 || activeViewers.isNotEmpty()) return@post
                }
                releaseAllCachedGraphicsOnWorker(reason = "全部视图引用销毁")
            }
        }
    }

    fun activateViewer(
        viewer: CutePetSlotRenderer,
        onFrameReady: () -> Unit
    ) {
        var needStartLoop = false
        synchronized(stateLock) {
            activeViewers[viewer] = onFrameReady
            pendingTargetState = CutePetSignalCoordinator.targetState.value
            decodeHandler?.removeCallbacks(inactiveReleaseRunnable)
            if (!isActiveSession) {
                isActiveSession = true
                needStartLoop = true
            }
            ensureWorkerThreadLocked()
        }
        if (needStartLoop || !hasValidFrame) {
            scheduleImmediateWakeup()
        } else {
            mainHandler.post(notifyMainRunnable)
        }
    }

    fun deactivateViewer(viewer: CutePetSlotRenderer) {
        synchronized(stateLock) {
            activeViewers.remove(viewer)
            if (activeViewers.isEmpty()) {
                isActiveSession = false
                isTickScheduled = false
                decodeHandler?.removeCallbacks(tickRunnable)
                decodeHandler?.removeCallbacks(trimNonIdleSlotsRunnable)
                decodeHandler?.removeCallbacks(inactiveReleaseRunnable)
                decodeHandler?.postDelayed(inactiveReleaseRunnable, INACTIVE_RELEASE_DELAY_MS)
            }
        }
    }

    private fun onPresetChanged(newPreset: CutePetPreset?) {
        synchronized(stateLock) {
            if (newPreset == null || !isActiveSession || activeViewers.isEmpty()) {
                // 清空缓存与旧帧标志，避免后续重新激活时闪现上一只萌宠残影
                synchronized(swapLock) {
                    hasValidFrame = false
                }
                decodeHandler?.post {
                    releaseLoadedSlotsOnWorker()
                    loadedPresetId = null
                    activePreset = null
                    lastDecodedSlot = null
                    lastDecodedFrame = -1
                }
                if (newPreset == null && isActiveSession && activeViewers.isNotEmpty()) {
                    mainHandler.removeCallbacks(notifyMainRunnable)
                    mainHandler.post(notifyMainRunnable)
                }
                return
            }
            ensureWorkerThreadLocked()
            val handler = decodeHandler ?: return
            handler.removeCallbacks(tickRunnable)
            handler.removeCallbacks(trimNonIdleSlotsRunnable)
            isTickScheduled = false
            handler.post {
                synchronized(stateLock) {
                    if (!isActiveSession || activeViewers.isEmpty()) return@post
                }
                if (loadedPresetId == newPreset.id && loadedSlots.containsKey(CutePetAnimationSlot.IDLE)) {
                    return@post
                }
                loadPresetOnWorker(newPreset)
                stepStateMachineOnWorker()
            }
        }
    }

    private fun onDesiredStateChanged(newState: CutePetTargetState) {
        pendingTargetState = newState
        synchronized(stateLock) {
            if (!isActiveSession || activeViewers.isEmpty()) return
            val handler = decodeHandler ?: return
            handler.removeCallbacks(tickRunnable)
            if (newState != CutePetTargetState.IDLE) {
                handler.removeCallbacks(trimNonIdleSlotsRunnable)
            }
            isTickScheduled = false
            handler.post {
                synchronized(stateLock) {
                    if (!isActiveSession || activeViewers.isEmpty()) return@post
                }
                lastStepUptimeMs = SystemClock.uptimeMillis()
                stepStateMachineOnWorker()
            }
        }
    }

    fun drawCurrentFrame(
        canvas: Canvas,
        region: XiaoOuSlotRegion,
        alpha: Float,
        paint: Paint,
        srcRect: Rect,
        dstRect: RectF
    ) {
        synchronized(swapLock) {
            val bmp = frontBitmap
            if (!hasValidFrame || bmp == null || bmp.isRecycled) {
                if (CutePetManager.getSelectedPreset() == null) {
                    drawEmptyPlaceholder(canvas, region, alpha)
                }
                return
            }

            val bw = bmp.width
            val bh = bmp.height
            if (bw <= 0 || bh <= 0) return

            // 任何分辨率 PAG 均按 405×384 等比居中缩放且不裁剪显示
            val scale = min(region.width / bw.toFloat(), LOGICAL_SLOT_HEIGHT / bh.toFloat())
            val drawW = bw * scale
            val drawH = bh * scale
            val left = region.centerX - drawW * 0.5f
            val top = (LOGICAL_SLOT_HEIGHT - drawH) * 0.5f

            srcRect.set(0, 0, bw, bh)
            dstRect.set(left, top, left + drawW, top + drawH)
            paint.alpha = (255f * alpha).roundToInt().coerceIn(0, 255)
            canvas.drawBitmap(bmp, srcRect, dstRect, paint)
        }
    }

    private fun drawEmptyPlaceholder(canvas: Canvas, region: XiaoOuSlotRegion, alpha: Float) {
        val a = alpha.coerceIn(0f, 1f)
        if (a <= 0.005f) return

        val cardW = min(236f, region.width - 28f)
        val cardH = 148f
        val cx = region.centerX
        val cy = 186f
        emptyCardRect.set(cx - cardW * 0.5f, cy - cardH * 0.5f, cx + cardW * 0.5f, cy + cardH * 0.5f)

        emptyCardBgPaint.alpha = (138f * a).roundToInt().coerceIn(0, 255)
        emptyCardBorderPaint.alpha = (110f * a).roundToInt().coerceIn(0, 255)
        canvas.drawRoundRect(emptyCardRect, 24f, 24f, emptyCardBgPaint)
        canvas.drawRoundRect(emptyCardRect, 24f, 24f, emptyCardBorderPaint)

        // 绘制简明猫爪图标
        emptyPawPaint.alpha = (230f * a).roundToInt().coerceIn(0, 255)
        val pawCy = cy - 26f
        emptyToeRect.set(cx - 12f, pawCy - 6f, cx + 12f, pawCy + 14f)
        canvas.drawOval(emptyToeRect, emptyPawPaint)
        canvas.drawCircle(cx - 15f, pawCy - 10f, 4.4f, emptyPawPaint)
        canvas.drawCircle(cx - 5.5f, pawCy - 17f, 4.6f, emptyPawPaint)
        canvas.drawCircle(cx + 5.5f, pawCy - 17f, 4.6f, emptyPawPaint)
        canvas.drawCircle(cx + 15f, pawCy - 10f, 4.4f, emptyPawPaint)

        emptyTitlePaint.alpha = (242f * a).roundToInt().coerceIn(0, 255)
        emptySubPaint.alpha = (204f * a).roundToInt().coerceIn(0, 255)
        canvas.drawText("暂无萌宠", cx, cy + 16f, emptyTitlePaint)
        canvas.drawText("请到萌宠商店下载", cx, cy + 44f, emptySubPaint)
    }

    private fun ensureWorkerThreadLocked() {
        if (decodeThread == null || !decodeThread!!.isAlive) {
            val thread = HandlerThread("XiaoOuCutePetPag").apply { start() }
            decodeThread = thread
            decodeHandler = Handler(thread.looper)
        }
    }

    private fun scheduleImmediateWakeup() {
        synchronized(stateLock) {
            ensureWorkerThreadLocked()
            val handler = decodeHandler ?: return
            handler.removeCallbacks(tickRunnable)
            handler.removeCallbacks(inactiveReleaseRunnable)
            isTickScheduled = false
            handler.post {
                synchronized(stateLock) {
                    if (!isActiveSession || activeViewers.isEmpty()) return@post
                }
                val targetPreset = CutePetManager.getSelectedPreset()
                if (targetPreset == null) {
                    releaseLoadedSlotsOnWorker()
                    loadedPresetId = null
                    activePreset = null
                    synchronized(swapLock) {
                        hasValidFrame = false
                    }
                    mainHandler.removeCallbacks(notifyMainRunnable)
                    mainHandler.post(notifyMainRunnable)
                    return@post
                }
                if (loadedPresetId != targetPreset.id || !loadedSlots.containsKey(CutePetAnimationSlot.IDLE)) {
                    loadPresetOnWorker(targetPreset)
                }
                lastStepUptimeMs = SystemClock.uptimeMillis()
                stepStateMachineOnWorker()
            }
        }
    }

    private fun loadPresetOnWorker(preset: CutePetPreset) {
        releaseLoadedSlotsOnWorker()
        failedSlots.clear()
        failedIdleIndices.clear()
        loadedPresetId = preset.id
        activePreset = preset
        // 冷启动优先从常规呼吸待机起播；仅当全部待机都是 _once 时才起始播放 _once
        activeIdleIndex = pickRandomIdleIndex(excludeCurrent = false, allowOneShotEasterEgg = false)

        try {
            PAG.SetDataReportEnabled(false)
        } catch (_: Throwable) {}

        // 冷启动仅立即加载 IDLE；MUSIC_* 与 LISTEN_* 在状态切换时按需加载，显著降低常驻 Native Heap
        val idleSlot = getOrLoadSlot(CutePetAnimationSlot.IDLE)

        currentPhase = Phase.IDLE_LOOP
        currentSlot = CutePetAnimationSlot.IDLE
        frameFloat = 0.0
        frameDir = 1
        speedMultiplier = 1.0
        exitUsesReversedEnter = false
        lastStepUptimeMs = SystemClock.uptimeMillis()
        lastDecodedSlot = null
        lastDecodedFrame = -1

        if (idleSlot != null) {
            AppLogger.i(
                TAG,
                "萌宠预设已就绪 [${preset.name}]: IDLE(${activeIdleIndex + 1}/${preset.idleVariantCount}):" +
                    "${idleSlot.width}x${idleSlot.height}@${idleSlot.fps.toInt()}(${idleSlot.numFrames}f), " +
                    "music=${preset.supportsMusic}, listen=${preset.supportsListen}"
            )
        }
    }

    private fun getIdleVariantCount(): Int = activePreset?.idleVariantCount?.coerceAtLeast(1) ?: 1

    private fun pickRandomIdleIndex(
        excludeCurrent: Boolean,
        allowOneShotEasterEgg: Boolean
    ): Int {
        val entries = activePreset?.idleSourceEntries() ?: return 0
        if (entries.size <= 1) return 0

        val healthyIndices = entries.indices.filter { !failedIdleIndices.contains(it) }
        if (healthyIndices.isEmpty()) return 0
        if (healthyIndices.size == 1) return healthyIndices.first()

        val normalIndices = healthyIndices.filter { !entries[it].isOneShot }
        val onceIndices = healthyIndices.filter { entries[it].isOneShot }

        // 全部为常规或全部为 _once 的均等随机兜底
        if (onceIndices.isEmpty()) {
            val pool = if (excludeCurrent && normalIndices.size > 1) normalIndices.filter { it != activeIdleIndex } else normalIndices
            return if (pool.isNotEmpty()) pool.random() else normalIndices.random()
        }
        if (normalIndices.isEmpty()) {
            val pool = if (excludeCurrent && onceIndices.size > 1) onceIndices.filter { it != activeIdleIndex } else onceIndices
            return if (pool.isNotEmpty()) pool.random() else onceIndices.random()
        }

        // 常规段与 _once 彩蛋共存：初始默认常规；循环/返回切换时 25% 概率触发 _once 彩蛋（避免连续触发同一彩蛋）
        if (allowOneShotEasterEgg) {
            val candidateOnce = onceIndices.filter { it != activeIdleIndex }
            if (candidateOnce.isNotEmpty() && kotlin.random.Random.nextFloat() < ONCE_EASTER_EGG_PROBABILITY) {
                return candidateOnce.random()
            }
        }

        val normalPool = if (excludeCurrent && normalIndices.size > 1) {
            normalIndices.filter { it != activeIdleIndex }
        } else {
            normalIndices
        }
        return if (normalPool.isNotEmpty()) normalPool.random() else normalIndices.random()
    }

    private fun cacheIdleVariantSlot(index: Int, slot: LoadedSlot) {
        idleVariantCache[index] = slot
        val iterator = idleVariantCache.entries.iterator()
        while (idleVariantCache.size > MAX_CACHED_IDLE_VARIANTS && iterator.hasNext()) {
            val eldest = iterator.next()
            if (eldest.key != index) {
                iterator.remove()
                if (eldest.value !== slot && eldest.value !== loadedSlots[CutePetAnimationSlot.IDLE]) {
                    eldest.value.release()
                }
            }
        }
    }

    private fun switchIdleVariantOnWorker(targetIndex: Int): LoadedSlot? {
        if (targetIndex == activeIdleIndex && loadedSlots.containsKey(CutePetAnimationSlot.IDLE)) {
            return loadedSlots[CutePetAnimationSlot.IDLE]
        }
        val cached = idleVariantCache[targetIndex]
        val next = cached ?: loadIdleVariantSlot(targetIndex)
        if (next != null) {
            cacheIdleVariantSlot(targetIndex, next)
            val prevIdle = loadedSlots[CutePetAnimationSlot.IDLE]
            if (prevIdle != null && prevIdle !== next && !idleVariantCache.values.any { it === prevIdle }) {
                prevIdle.release()
            }
            loadedSlots[CutePetAnimationSlot.IDLE] = next
            activeIdleIndex = targetIndex
            lastDecodedSlot = null
            lastDecodedFrame = -1
            AppLogger.d(
                TAG,
                "${if (cached != null) "复用缓存" else "随机切换"}待机动画段 [${targetIndex + 1}/${getIdleVariantCount()}, once=${next.isOneShot}]: " +
                    "${next.width}x${next.height}@${next.fps.toInt()}(${next.numFrames}f)"
            )
            return next
        }
        return loadedSlots[CutePetAnimationSlot.IDLE]
    }

    private fun loadIdleVariantSlot(index: Int): LoadedSlot? {
        val preset = activePreset ?: return null
        val entries = preset.idleSourceEntries()
        if (index !in entries.indices || failedIdleIndices.contains(index)) return null
        val variant = entries[index]
        val pagFile = loadPagFileFromSource(sessionAppContext, variant.isAsset, variant.path)
        if (pagFile == null) {
            failedIdleIndices.add(index)
            return null
        }
        val label = variant.path.substringAfterLast('/')
        val loaded = buildLoadedSlot(pagFile, label, isOneShot = variant.isOneShot)
        if (loaded == null) {
            failedIdleIndices.add(index)
            return null
        }
        return loaded
    }

    private fun getOrLoadSlot(slot: CutePetAnimationSlot): LoadedSlot? {
        loadedSlots[slot]?.let { return it }
        if (failedSlots.contains(slot)) return null
        val preset = activePreset ?: return null
        if (slot == CutePetAnimationSlot.IDLE) {
            val total = getIdleVariantCount()
            val tryOrder = buildList {
                if (activeIdleIndex in 0 until total) add(activeIdleIndex)
                for (i in 0 until total) {
                    if (i != activeIdleIndex) add(i)
                }
            }
            for (idx in tryOrder) {
                val cached = idleVariantCache[idx]
                val loaded = cached ?: loadIdleVariantSlot(idx)
                if (loaded != null) {
                    cacheIdleVariantSlot(idx, loaded)
                    activeIdleIndex = idx
                    loadedSlots[CutePetAnimationSlot.IDLE] = loaded
                    AppLogger.d(TAG, "${if (cached != null) "复用缓存" else "按需加载"}待机动作段 [${idx + 1}/$total]: ${loaded.width}x${loaded.height}@${loaded.fps.toInt()}(${loaded.numFrames}f)")
                    return loaded
                }
            }
            failedSlots.add(slot)
            return null
        }
        if (!preset.hasSlot(slot)) return null

        val pagFile = loadPagFileForSlot(sessionAppContext, preset, slot)
        if (pagFile == null) {
            failedSlots.add(slot)
            return null
        }

        val loaded = buildLoadedSlot(pagFile, slot.standardFileName)
        if (loaded == null) {
            failedSlots.add(slot)
            return null
        }
        loadedSlots[slot] = loaded
        AppLogger.d(TAG, "按需加载动作槽位 ${slot.name}: ${loaded.width}x${loaded.height}@${loaded.fps.toInt()}(${loaded.numFrames}f)")
        return loaded
    }

    private fun buildLoadedSlot(pagFile: PAGFile, label: String, isOneShot: Boolean = false): LoadedSlot? {
        val rawW = pagFile.width().coerceAtLeast(1)
        val rawH = pagFile.height().coerceAtLeast(1)
        val rawFps = pagFile.frameRate().let { if (it > 1f) it else DEFAULT_FPS }
        val targetFps = rawFps.coerceIn(1f, MAX_DECODE_FPS)
        val maxScale = min(1f, min(LOGICAL_SLOT_WIDTH / rawW.toFloat(), LOGICAL_SLOT_HEIGHT / rawH.toFloat()))
        val decoder = try {
            PAGDecoder.Make(pagFile, targetFps, maxScale)
        } catch (t: Throwable) {
            AppLogger.w(TAG, "创建 PAGDecoder 异常 ($label): ${t.message}")
            null
        }
        if (decoder == null || decoder.numFrames() <= 0 || decoder.width() <= 0 || decoder.height() <= 0) {
            decoder?.release()
            return null
        }
        return LoadedSlot(
            pagFile = pagFile,
            decoder = decoder,
            numFrames = decoder.numFrames(),
            fps = decoder.frameRate().let { if (it > 1f) it else targetFps },
            width = decoder.width(),
            height = decoder.height(),
            isOneShot = isOneShot
        )
    }

    private fun loadPagFileFromSource(appContext: Context?, isAsset: Boolean, path: String): PAGFile? {
        if (path.isBlank()) return null
        if (isAsset) {
            if (appContext == null) return null
            return try {
                PAGFile.Load(appContext.assets, path)
            } catch (t: Throwable) {
                AppLogger.e(TAG, "加载内置 PAG 失败 ($path): ${t.message}", t)
                null
            }
        }
        if (!File(path).exists()) return null
        return try {
            PAGFile.Load(path)
        } catch (t: Throwable) {
            AppLogger.e(TAG, "加载本地 PAG 失败 ($path): ${t.message}", t)
            null
        }
    }

    private fun loadPagFileForSlot(
        appContext: Context?,
        preset: CutePetPreset,
        slot: CutePetAnimationSlot
    ): PAGFile? {
        val assetPath = preset.assetSlots[slot]
        if (!assetPath.isNullOrBlank()) {
            return loadPagFileFromSource(appContext, isAsset = true, path = assetPath)
        }
        val filePath = preset.fileSlots[slot]
        if (!filePath.isNullOrBlank()) {
            return loadPagFileFromSource(appContext, isAsset = false, path = filePath)
        }
        return null
    }

    private fun hasAvailableSlot(slot: CutePetAnimationSlot): Boolean {
        if (loadedSlots.containsKey(slot)) return true
        if (failedSlots.contains(slot)) return false
        return activePreset?.hasSlot(slot) == true
    }

    private fun resolveEffectiveTargetState(): CutePetTargetState {
        return when (pendingTargetState) {
            CutePetTargetState.LISTEN -> when {
                hasAvailableSlot(CutePetAnimationSlot.LISTEN_LOOP) ||
                    hasAvailableSlot(CutePetAnimationSlot.LISTEN_ENTER) -> CutePetTargetState.LISTEN
                CutePetSignalCoordinator.targetState.value == CutePetTargetState.MUSIC &&
                    (hasAvailableSlot(CutePetAnimationSlot.MUSIC_LOOP) ||
                        hasAvailableSlot(CutePetAnimationSlot.MUSIC_ENTER)) -> CutePetTargetState.MUSIC
                else -> CutePetTargetState.IDLE
            }
            CutePetTargetState.MUSIC -> when {
                hasAvailableSlot(CutePetAnimationSlot.MUSIC_LOOP) ||
                    hasAvailableSlot(CutePetAnimationSlot.MUSIC_ENTER) -> CutePetTargetState.MUSIC
                else -> CutePetTargetState.IDLE
            }
            CutePetTargetState.IDLE -> CutePetTargetState.IDLE
        }
    }

    private fun computeRewindSpeed(): Double = REWIND_SPEED_MULTIPLIER

    private fun scheduleTrimNonIdleIfNeeded() {
        val hasExtra = loadedSlots.keys.any { it != CutePetAnimationSlot.IDLE }
        if (!hasExtra) return
        decodeHandler?.let { h ->
            h.removeCallbacks(trimNonIdleSlotsRunnable)
            h.postDelayed(trimNonIdleSlotsRunnable, IDLE_TRIM_DELAY_MS)
        }
    }

    private fun enterFromAnchor(desired: CutePetTargetState) {
        when (desired) {
            CutePetTargetState.LISTEN -> {
                decodeHandler?.removeCallbacks(trimNonIdleSlotsRunnable)
                when {
                    getOrLoadSlot(CutePetAnimationSlot.LISTEN_ENTER) != null -> {
                        currentPhase = Phase.LISTEN_ENTER
                        currentSlot = CutePetAnimationSlot.LISTEN_ENTER
                        frameFloat = 0.0
                        frameDir = 1
                        speedMultiplier = 1.0
                    }
                    getOrLoadSlot(CutePetAnimationSlot.LISTEN_LOOP) != null -> {
                        currentPhase = Phase.LISTEN_LOOP
                        currentSlot = CutePetAnimationSlot.LISTEN_LOOP
                        frameFloat = 0.0
                        frameDir = 1
                        speedMultiplier = 1.0
                    }
                    else -> enterFromAnchor(CutePetTargetState.IDLE)
                }
            }
            CutePetTargetState.MUSIC -> {
                decodeHandler?.removeCallbacks(trimNonIdleSlotsRunnable)
                when {
                    getOrLoadSlot(CutePetAnimationSlot.MUSIC_ENTER) != null -> {
                        currentPhase = Phase.MUSIC_ENTER
                        currentSlot = CutePetAnimationSlot.MUSIC_ENTER
                        frameFloat = 0.0
                        frameDir = 1
                        speedMultiplier = 1.0
                    }
                    getOrLoadSlot(CutePetAnimationSlot.MUSIC_LOOP) != null -> {
                        currentPhase = Phase.MUSIC_LOOP
                        currentSlot = CutePetAnimationSlot.MUSIC_LOOP
                        frameFloat = 0.0
                        frameDir = 1
                        speedMultiplier = 1.0
                    }
                    else -> enterFromAnchor(CutePetTargetState.IDLE)
                }
            }
            CutePetTargetState.IDLE -> {
                if (getIdleVariantCount() > 1) {
                    val nextIdleIdx = pickRandomIdleIndex(excludeCurrent = false, allowOneShotEasterEgg = true)
                    switchIdleVariantOnWorker(nextIdleIdx)
                }
                currentPhase = Phase.IDLE_LOOP
                currentSlot = CutePetAnimationSlot.IDLE
                frameFloat = 0.0
                frameDir = 1
                speedMultiplier = 1.0
                scheduleTrimNonIdleIfNeeded()
            }
        }
    }

    private fun startMusicExit(desired: CutePetTargetState) {
        val exitSlot = getOrLoadSlot(CutePetAnimationSlot.MUSIC_EXIT)
        if (exitSlot != null) {
            currentPhase = Phase.MUSIC_EXIT
            currentSlot = CutePetAnimationSlot.MUSIC_EXIT
            exitUsesReversedEnter = false
            frameFloat = 0.0
            frameDir = 1
            speedMultiplier = if (desired == CutePetTargetState.LISTEN) computeRewindSpeed() else 1.0
            return
        }
        val enterSlot = getOrLoadSlot(CutePetAnimationSlot.MUSIC_ENTER)
        if (enterSlot != null) {
            currentPhase = Phase.MUSIC_EXIT
            currentSlot = CutePetAnimationSlot.MUSIC_ENTER
            exitUsesReversedEnter = true
            frameFloat = (enterSlot.numFrames - 1).coerceAtLeast(0).toDouble()
            frameDir = -1
            speedMultiplier = if (desired == CutePetTargetState.LISTEN) computeRewindSpeed() else 1.0
            return
        }
        enterFromAnchor(desired)
    }

    private fun startListenExit(desired: CutePetTargetState) {
        val exitSlot = getOrLoadSlot(CutePetAnimationSlot.LISTEN_EXIT)
        if (exitSlot != null) {
            currentPhase = Phase.LISTEN_EXIT
            currentSlot = CutePetAnimationSlot.LISTEN_EXIT
            exitUsesReversedEnter = false
            frameFloat = 0.0
            frameDir = 1
            speedMultiplier = 1.0
            return
        }
        val enterSlot = getOrLoadSlot(CutePetAnimationSlot.LISTEN_ENTER)
        if (enterSlot != null) {
            currentPhase = Phase.LISTEN_EXIT
            currentSlot = CutePetAnimationSlot.LISTEN_ENTER
            exitUsesReversedEnter = true
            frameFloat = (enterSlot.numFrames - 1).coerceAtLeast(0).toDouble()
            frameDir = -1
            speedMultiplier = 1.0
            return
        }
        enterFromAnchor(desired)
    }

    private fun stepStateMachineOnWorker() {
        val nowMs = SystemClock.uptimeMillis()
        val dtSec = if (lastStepUptimeMs > 0L) {
            ((nowMs - lastStepUptimeMs).coerceIn(0L, 120L)) / 1000.0
        } else {
            0.0
        }
        lastStepUptimeMs = nowMs

        var slotData = getOrLoadSlot(currentSlot) ?: getOrLoadSlot(CutePetAnimationSlot.IDLE)
        if (slotData == null) {
            return
        }

        // 1. 根据目标状态评估是否需要打断当前状态或触发归位倒放
        val desired = resolveEffectiveTargetState()
        val curFrameInt = frameFloat.roundToInt().coerceIn(0, slotData.numFrames - 1)

        when (currentPhase) {
            Phase.IDLE_LOOP -> {
                if (desired != CutePetTargetState.IDLE) {
                    if (slotData.isOneShot) {
                        if (curFrameInt <= 0 || curFrameInt >= slotData.numFrames - 1) {
                            enterFromAnchor(desired)
                        } else {
                            // 单向剧情动画（_once）：不倒放，改为 1.5x 加速正放到尾帧（idle[0]）再进入下一状态
                            currentPhase = Phase.IDLE_FINISH_FORWARD
                            frameDir = 1
                            speedMultiplier = computeRewindSpeed()
                        }
                    } else {
                        if (curFrameInt <= 0) {
                            enterFromAnchor(desired)
                        } else {
                            currentPhase = Phase.IDLE_REWIND
                            frameDir = -1
                            speedMultiplier = computeRewindSpeed()
                        }
                    }
                }
            }
            Phase.IDLE_REWIND -> {
                if (desired == CutePetTargetState.IDLE) {
                    currentPhase = Phase.IDLE_LOOP
                    frameDir = 1
                    speedMultiplier = 1.0
                }
            }
            Phase.IDLE_FINISH_FORWARD -> {
                if (desired == CutePetTargetState.IDLE) {
                    currentPhase = Phase.IDLE_LOOP
                    frameDir = 1
                    speedMultiplier = 1.0
                }
            }
            Phase.MUSIC_ENTER -> {
                if (desired != CutePetTargetState.MUSIC) {
                    if (curFrameInt <= 0) {
                        enterFromAnchor(desired)
                    } else {
                        currentPhase = Phase.MUSIC_ENTER_REWIND
                        frameDir = -1
                        speedMultiplier = computeRewindSpeed()
                    }
                }
            }
            Phase.MUSIC_LOOP -> {
                if (desired != CutePetTargetState.MUSIC) {
                    if (curFrameInt <= 0) {
                        startMusicExit(desired)
                    } else {
                        currentPhase = Phase.MUSIC_LOOP_REWIND
                        frameDir = -1
                        speedMultiplier = computeRewindSpeed()
                    }
                }
            }
            Phase.MUSIC_EXIT -> {
                if (desired == CutePetTargetState.LISTEN && speedMultiplier < REWIND_SPEED_MULTIPLIER) {
                    speedMultiplier = computeRewindSpeed()
                }
            }
            Phase.LISTEN_ENTER -> {
                if (desired != CutePetTargetState.LISTEN) {
                    if (curFrameInt <= 0) {
                        enterFromAnchor(desired)
                    } else {
                        currentPhase = Phase.LISTEN_ENTER_REWIND
                        frameDir = -1
                        speedMultiplier = computeRewindSpeed()
                    }
                }
            }
            Phase.LISTEN_LOOP -> {
                if (desired != CutePetTargetState.LISTEN) {
                    if (curFrameInt <= 0) {
                        startListenExit(desired)
                    } else {
                        currentPhase = Phase.LISTEN_LOOP_REWIND
                        frameDir = -1
                        speedMultiplier = computeRewindSpeed()
                    }
                }
            }
            Phase.MUSIC_ENTER_REWIND,
            Phase.MUSIC_LOOP_REWIND,
            Phase.LISTEN_ENTER_REWIND,
            Phase.LISTEN_LOOP_REWIND,
            Phase.LISTEN_EXIT -> {
                // 等待平稳归位到第 0 帧（或 exit 完成回到 idle[0]）后统一跃迁
            }
        }

        // 重新取一次当前槽位（上述可能刚刚切换过槽位）
        slotData = getOrLoadSlot(currentSlot) ?: getOrLoadSlot(CutePetAnimationSlot.IDLE) ?: return
        val maxIdx = (slotData.numFrames - 1).coerceAtLeast(0).toDouble()

        // 2. 推进当前相位帧位置
        if (dtSec > 0.0 && maxIdx > 0.0) {
            frameFloat += frameDir.toDouble() * slotData.fps.toDouble() * speedMultiplier * dtSec
        }

        // 3. 检测边界与相位完成跃迁
        var stateTransitioned = true
        var guard = 0
        while (stateTransitioned && guard++ < 4) {
            stateTransitioned = false
            slotData = getOrLoadSlot(currentSlot) ?: getOrLoadSlot(CutePetAnimationSlot.IDLE) ?: return
            val curMax = (slotData.numFrames - 1).coerceAtLeast(0).toDouble()
            val curDesired = resolveEffectiveTargetState()

            when (currentPhase) {
                Phase.IDLE_LOOP -> {
                    if (curMax <= 0.0) {
                        frameFloat = 0.0
                    } else if (slotData.isOneShot) {
                        // 单向彩蛋待机：仅正放到末尾（idle[0]）后直接切换下一段待机，绝不倒放
                        if (frameFloat >= curMax) {
                            if (getIdleVariantCount() > 1) {
                                val nextIdx = pickRandomIdleIndex(excludeCurrent = true, allowOneShotEasterEgg = true)
                                if (nextIdx != activeIdleIndex) {
                                    switchIdleVariantOnWorker(nextIdx)
                                }
                            }
                            frameFloat = 0.0
                            frameDir = 1
                            speedMultiplier = 1.0
                        }
                    } else if (frameFloat >= curMax) {
                        val over = frameFloat - curMax
                        frameFloat = (curMax - over).coerceAtLeast(0.0)
                        frameDir = -1
                    } else if (frameFloat <= 0.0) {
                        val wasReturningToAnchor = (frameDir < 0)
                        var switched = false
                        if (wasReturningToAnchor && getIdleVariantCount() > 1) {
                            val nextIdx = pickRandomIdleIndex(excludeCurrent = true, allowOneShotEasterEgg = true)
                            if (nextIdx != activeIdleIndex) {
                                switchIdleVariantOnWorker(nextIdx)
                                switched = true
                            }
                        }
                        if (switched) {
                            frameFloat = 0.0
                        } else {
                            val over = -frameFloat
                            frameFloat = over.coerceAtMost(curMax).coerceAtLeast(0.0)
                        }
                        frameDir = 1
                    }
                }
                Phase.IDLE_REWIND -> {
                    if (frameFloat <= 0.0 || curMax <= 0.0) {
                        enterFromAnchor(curDesired)
                        stateTransitioned = true
                    }
                }
                Phase.IDLE_FINISH_FORWARD -> {
                    if (frameFloat >= curMax || curMax <= 0.0) {
                        enterFromAnchor(curDesired)
                        stateTransitioned = true
                    }
                }
                Phase.MUSIC_ENTER -> {
                    if (frameFloat >= curMax || curMax <= 0.0) {
                        if (getOrLoadSlot(CutePetAnimationSlot.MUSIC_LOOP) != null) {
                            currentPhase = Phase.MUSIC_LOOP
                            currentSlot = CutePetAnimationSlot.MUSIC_LOOP
                            frameFloat = 0.0
                            frameDir = 1
                            speedMultiplier = 1.0
                        } else {
                            frameFloat = curMax
                            frameDir = 1
                        }
                    }
                }
                Phase.MUSIC_ENTER_REWIND -> {
                    if (frameFloat <= 0.0 || curMax <= 0.0) {
                        enterFromAnchor(curDesired)
                        stateTransitioned = true
                    }
                }
                Phase.MUSIC_LOOP -> {
                    if (curMax <= 0.0) {
                        frameFloat = 0.0
                    } else if (frameFloat >= curMax) {
                        val over = frameFloat - curMax
                        frameFloat = (curMax - over).coerceAtLeast(0.0)
                        frameDir = -1
                    } else if (frameFloat <= 0.0) {
                        val over = -frameFloat
                        frameFloat = over.coerceAtMost(curMax)
                        frameDir = 1
                    }
                }
                Phase.MUSIC_LOOP_REWIND -> {
                    if (frameFloat <= 0.0 || curMax <= 0.0) {
                        startMusicExit(curDesired)
                        stateTransitioned = true
                    }
                }
                Phase.MUSIC_EXIT -> {
                    val done = if (exitUsesReversedEnter) (frameFloat <= 0.0) else (frameFloat >= curMax)
                    if (done || curMax <= 0.0) {
                        enterFromAnchor(curDesired)
                        stateTransitioned = true
                    }
                }
                Phase.LISTEN_ENTER -> {
                    if (frameFloat >= curMax || curMax <= 0.0) {
                        if (getOrLoadSlot(CutePetAnimationSlot.LISTEN_LOOP) != null) {
                            currentPhase = Phase.LISTEN_LOOP
                            currentSlot = CutePetAnimationSlot.LISTEN_LOOP
                            frameFloat = 0.0
                            frameDir = 1
                            speedMultiplier = 1.0
                        } else {
                            frameFloat = curMax
                            frameDir = 1
                        }
                    }
                }
                Phase.LISTEN_ENTER_REWIND -> {
                    if (frameFloat <= 0.0 || curMax <= 0.0) {
                        enterFromAnchor(curDesired)
                        stateTransitioned = true
                    }
                }
                Phase.LISTEN_LOOP -> {
                    if (curMax <= 0.0) {
                        frameFloat = 0.0
                    } else if (frameFloat >= curMax) {
                        val over = frameFloat - curMax
                        frameFloat = (curMax - over).coerceAtLeast(0.0)
                        frameDir = -1
                    } else if (frameFloat <= 0.0) {
                        val over = -frameFloat
                        frameFloat = over.coerceAtMost(curMax)
                        frameDir = 1
                    }
                }
                Phase.LISTEN_LOOP_REWIND -> {
                    if (frameFloat <= 0.0 || curMax <= 0.0) {
                        startListenExit(curDesired)
                        stateTransitioned = true
                    }
                }
                Phase.LISTEN_EXIT -> {
                    val done = if (exitUsesReversedEnter) (frameFloat <= 0.0) else (frameFloat >= curMax)
                    if (done || curMax <= 0.0) {
                        enterFromAnchor(curDesired)
                        stateTransitioned = true
                    }
                }
            }
        }

        // 4. 解码当前帧到双缓冲 backBitmap 并原子交换
        slotData = getOrLoadSlot(currentSlot) ?: getOrLoadSlot(CutePetAnimationSlot.IDLE) ?: return
        val targetFrame = frameFloat.roundToInt().coerceIn(0, slotData.numFrames - 1)
        val slotChanged = (currentSlot != lastDecodedSlot)
        if (!hasValidFrame || slotChanged || targetFrame != lastDecodedFrame) {
            if (!hasValidFrame || slotChanged || slotData.decoder.checkFrameChanged(targetFrame)) {
                ensureBackBitmapSize(slotData.width, slotData.height)
                val targetBmp = backBitmap
                if (targetBmp != null && !targetBmp.isRecycled) {
                    val ok = try {
                        slotData.decoder.copyFrameTo(targetBmp, targetFrame)
                    } catch (t: Throwable) {
                        AppLogger.w(TAG, "PAG copyFrameTo(${currentSlot.name}:$targetFrame) 异常: ${t.message}")
                        false
                    }
                    if (ok) {
                        synchronized(swapLock) {
                            val oldFront = frontBitmap
                            frontBitmap = targetBmp
                            backBitmap = oldFront
                            hasValidFrame = true
                        }
                        mainHandler.removeCallbacks(notifyMainRunnable)
                        mainHandler.post(notifyMainRunnable)
                    }
                }
            }
            lastDecodedSlot = currentSlot
            lastDecodedFrame = targetFrame
        }

        // 5. 若处于单帧静态等待，无需继续高频轮询；否则按 目标帧率×倍速 调度下一帧
        val isStaticHold = (slotData.numFrames <= 1) && (
            (currentPhase == Phase.IDLE_LOOP && getIdleVariantCount() <= 1) ||
                currentPhase == Phase.MUSIC_LOOP ||
                currentPhase == Phase.LISTEN_LOOP ||
                currentPhase == Phase.MUSIC_ENTER ||
                currentPhase == Phase.LISTEN_ENTER
            )
        if (isStaticHold) return

        synchronized(stateLock) {
            if (!isActiveSession || activeViewers.isEmpty() || isTickScheduled) return
            val handler = decodeHandler ?: return
            // 待机与交互阶段均按素材原生帧率推进，避免强行降频至 10fps 造成肉眼卡顿
            val effectiveFps = slotData.fps.toDouble().coerceAtLeast(15.0) * speedMultiplier.coerceAtLeast(1.0)
            val intervalMs = (1000.0 / effectiveFps).roundToInt().toLong().coerceIn(16L, 67L)
            val minNextUptime = SystemClock.uptimeMillis() + 4L
            val targetUptime = (nowMs + intervalMs).coerceAtLeast(minNextUptime)
            isTickScheduled = true
            handler.postAtTime(tickRunnable, targetUptime)
        }
    }

    private fun trimNonIdleSlotsOnWorker() {
        val toRemove = ArrayList<CutePetAnimationSlot>()
        for ((slot, loaded) in loadedSlots) {
            if (slot != CutePetAnimationSlot.IDLE) {
                loaded.release()
                toRemove.add(slot)
            }
        }
        if (toRemove.isNotEmpty()) {
            for (s in toRemove) {
                loadedSlots.remove(s)
            }
            AppLogger.i(TAG, "萌宠待机已稳态 15s，已按需释放非待机动作解码器: $toRemove")
        }
    }

    private fun ensureBackBitmapSize(reqW: Int, reqH: Int) {
        val curBack = backBitmap
        if (curBack != null && !curBack.isRecycled && curBack.width == reqW && curBack.height == reqH) {
            return
        }
        val newBack = Bitmap.createBitmap(reqW, reqH, Bitmap.Config.ARGB_8888)
        synchronized(swapLock) {
            if (backBitmap != null && backBitmap !== frontBitmap && !backBitmap!!.isRecycled) {
                backBitmap?.recycle()
            }
            backBitmap = newBack
        }
    }

    private fun releaseLoadedSlotsOnWorker() {
        val activeIdle = loadedSlots[CutePetAnimationSlot.IDLE]
        for (slot in loadedSlots.values) {
            slot.release()
        }
        for (cached in idleVariantCache.values) {
            if (cached !== activeIdle) {
                cached.release()
            }
        }
        idleVariantCache.clear()
        loadedSlots.clear()
        failedSlots.clear()
        failedIdleIndices.clear()
    }

    private fun releaseAllCachedGraphicsOnWorker(reason: String) {
        releaseLoadedSlotsOnWorker()
        synchronized(swapLock) {
            hasValidFrame = false
            frontBitmap?.takeIf { !it.isRecycled }?.recycle()
            frontBitmap = null
            backBitmap?.takeIf { !it.isRecycled }?.recycle()
            backBitmap = null
        }
        loadedPresetId = null
        activePreset = null
        lastDecodedSlot = null
        lastDecodedFrame = -1
        synchronized(stateLock) {
            if (!isActiveSession && activeViewers.isEmpty()) {
                decodeHandler?.removeCallbacksAndMessages(null)
                decodeHandler = null
                try {
                    decodeThread?.quitSafely()
                } catch (_: Throwable) {}
                decodeThread = null
            }
        }
        AppLogger.i(TAG, "萌宠 PAG 解码器与双缓冲位图已释放 ($reason)")
    }
}
