package com.car.xiaoouscreen.pet

import android.content.Context
import com.car.xiaoouscreen.data.WorkshopApiClient
import com.carlyrics.util.AppLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File

/**
 * 萌宠商店共享状态与下载导入调度中心
 *
 * 车机端 Compose 设置页与手机端扫码 WebUI 共享同一份商店列表与下载进度，
 * 避免重复拉取或并发下载同一萌宠包。
 */
object CutePetStoreManager {

    private const val TAG = "CutePetStoreManager"
    private const val PAGE_SIZE = 10

    enum class DownloadPhase {
        IDLE,
        REQUESTING_TICKET,
        DOWNLOADING,
        IMPORTING
    }

    data class StoreState(
        val items: List<WorkshopApiClient.WorkshopItem> = emptyList(),
        val page: Int = 1,
        val totalPages: Int = 1,
        val total: Int = 0,
        val searchQuery: String = "",
        val isLoading: Boolean = false,
        val isLoadingMore: Boolean = false,
        val errorMessage: String? = null,
        val hasLoadedOnce: Boolean = false,
        val activeItemId: Int? = null,
        val activePhase: DownloadPhase = DownloadPhase.IDLE,
        val downloadProgress: Int = 0
    ) {
        val hasMore: Boolean
            get() = page < totalPages

        val isBusyDownloading: Boolean
            get() = activeItemId != null && activePhase != DownloadPhase.IDLE
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(StoreState())
    val state: StateFlow<StoreState> = _state.asStateFlow()

    @Volatile
    private var appContext: Context? = null

    fun init(context: Context) {
        if (appContext == null) {
            appContext = context.applicationContext
        }
    }

    fun loadFirstPage(
        context: Context,
        query: String = _state.value.searchQuery,
        onComplete: ((Result<WorkshopApiClient.WorkshopPageResult>) -> Unit)? = null
    ) {
        init(context)
        val ctx = context.applicationContext ?: context
        if (_state.value.isLoading) return

        val trimmedQuery = query.trim()
        _state.update {
            it.copy(
                isLoading = true,
                errorMessage = null,
                searchQuery = trimmedQuery
            )
        }

        scope.launch {
            val res = WorkshopApiClient.fetchWorkshopItems(
                context = ctx,
                category = "pet_pack",
                page = 1,
                pageSize = PAGE_SIZE,
                query = trimmedQuery
            )
            res.fold(
                onSuccess = { pageRes ->
                    _state.update {
                        it.copy(
                            items = pageRes.items,
                            page = pageRes.page,
                            totalPages = pageRes.totalPages,
                            total = pageRes.total,
                            isLoading = false,
                            isLoadingMore = false,
                            errorMessage = null,
                            hasLoadedOnce = true
                        )
                    }
                },
                onFailure = { err ->
                    _state.update {
                        it.copy(
                            isLoading = false,
                            isLoadingMore = false,
                            errorMessage = err.message ?: "无法连接官网商店，请检查车载网络",
                            hasLoadedOnce = true
                        )
                    }
                }
            )
            onComplete?.invoke(res)
        }
    }

    fun loadNextPage(
        context: Context,
        onComplete: ((Result<WorkshopApiClient.WorkshopPageResult>) -> Unit)? = null
    ) {
        init(context)
        val ctx = context.applicationContext ?: context
        val cur = _state.value
        if (cur.isLoading || cur.isLoadingMore || !cur.hasMore) return

        val nextPage = cur.page + 1
        _state.update { it.copy(isLoadingMore = true, errorMessage = null) }

        scope.launch {
            val res = WorkshopApiClient.fetchWorkshopItems(
                context = ctx,
                category = "pet_pack",
                page = nextPage,
                pageSize = PAGE_SIZE,
                query = cur.searchQuery
            )
            res.fold(
                onSuccess = { pageRes ->
                    _state.update { latest ->
                        val merged = (latest.items + pageRes.items).distinctBy { it.id }
                        latest.copy(
                            items = merged,
                            page = pageRes.page,
                            totalPages = pageRes.totalPages,
                            total = pageRes.total,
                            isLoadingMore = false,
                            errorMessage = null
                        )
                    }
                },
                onFailure = { err ->
                    _state.update {
                        it.copy(
                            isLoadingMore = false,
                            errorMessage = err.message ?: "加载下一页失败"
                        )
                    }
                }
            )
            onComplete?.invoke(res)
        }
    }

    fun downloadAndInstall(
        context: Context,
        item: WorkshopApiClient.WorkshopItem,
        onProgressNotify: (() -> Unit)? = null,
        onFinished: (Result<CutePetPreset>) -> Unit
    ) {
        init(context)
        val ctx = context.applicationContext ?: context

        if (item.isCloudOnly || (!item.hasFile && item.hasCloud)) {
            onFinished(Result.failure(IllegalStateException("网盘资源请在官网下载后通过本地 ZIP 导入")))
            return
        }
        if (!item.hasFile) {
            onFinished(Result.failure(IllegalStateException("该萌宠暂未提供可下载压缩包")))
            return
        }
        if (_state.value.isBusyDownloading) {
            onFinished(Result.failure(IllegalStateException("当前正在下载其他萌宠，请稍候")))
            return
        }

        _state.update {
            it.copy(
                activeItemId = item.id,
                activePhase = DownloadPhase.REQUESTING_TICKET,
                downloadProgress = 0
            )
        }
        onProgressNotify?.invoke()

        scope.launch {
            val tempZip = File(ctx.cacheDir, "pet_store_${item.id}_${System.currentTimeMillis()}.zip")
            try {
                val ticketRes = WorkshopApiClient.createDownloadTicket(ctx, item.id)
                val ticket = ticketRes.getOrElse { err ->
                    resetDownloadState()
                    onProgressNotify?.invoke()
                    onFinished(Result.failure(err))
                    return@launch
                }

                if (ticket.kind == "cloud" || ticket.url.isBlank()) {
                    resetDownloadState()
                    onProgressNotify?.invoke()
                    val msg = if (ticket.kind == "cloud") {
                        "网盘资源请在官网下载后通过本地 ZIP 导入"
                    } else {
                        "未获取到有效下载链接"
                    }
                    onFinished(Result.failure(IllegalStateException(msg)))
                    return@launch
                }

                _state.update {
                    it.copy(
                        activePhase = DownloadPhase.DOWNLOADING,
                        downloadProgress = 0
                    )
                }
                onProgressNotify?.invoke()

                var lastNotifiedPct = -1
                val dlRes = WorkshopApiClient.downloadTicketFile(ticket.url, tempZip) { pct ->
                    _state.update { cur ->
                        if (cur.activeItemId == item.id) {
                            cur.copy(downloadProgress = pct)
                        } else cur
                    }
                    if (pct == 100 || pct - lastNotifiedPct >= 10) {
                        lastNotifiedPct = pct
                        onProgressNotify?.invoke()
                    }
                }
                dlRes.getOrElse { err ->
                    resetDownloadState()
                    onProgressNotify?.invoke()
                    onFinished(Result.failure(err))
                    return@launch
                }

                _state.update {
                    it.copy(
                        activePhase = DownloadPhase.IMPORTING,
                        downloadProgress = 100
                    )
                }
                onProgressNotify?.invoke()

                val importName = item.fileName.ifBlank { "${item.title}.zip" }
                val importRes = CutePetManager.importFromZipFile(
                    context = ctx,
                    file = tempZip,
                    originalDisplayName = importName,
                    storeItemId = item.id,
                    storeVersion = item.version,
                    overridePetName = item.title
                )
                resetDownloadState()
                onProgressNotify?.invoke()
                onFinished(importRes)
            } catch (t: Throwable) {
                AppLogger.e(TAG, "downloadAndInstall failed (itemId=${item.id}): ${t.message}", t)
                resetDownloadState()
                onProgressNotify?.invoke()
                onFinished(Result.failure(t))
            } finally {
                try {
                    if (tempZip.exists()) tempZip.delete()
                } catch (_: Throwable) {}
            }
        }
    }

    private fun resetDownloadState() {
        _state.update {
            it.copy(
                activeItemId = null,
                activePhase = DownloadPhase.IDLE,
                downloadProgress = 0
            )
        }
    }
}
