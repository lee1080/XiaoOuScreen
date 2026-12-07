package com.car.xiaoouscreen.ui.settings.pages

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.Drawable
import android.net.Uri
import android.util.LruCache
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.material.icons.filled.Hearing
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Pets
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Storefront
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.bumptech.glide.Glide
import com.bumptech.glide.load.engine.DiskCacheStrategy
import com.bumptech.glide.request.target.CustomTarget
import com.bumptech.glide.request.transition.Transition
import com.car.xiaoouscreen.data.WorkshopApiClient
import com.car.xiaoouscreen.pet.CutePetPreset
import com.car.xiaoouscreen.pet.CutePetStoreManager
import com.car.xiaoouscreen.pet.CutePetTargetState
import com.car.xiaoouscreen.ui.settings.components.NeuButton
import com.car.xiaoouscreen.ui.settings.components.NeuInfoButton
import com.car.xiaoouscreen.ui.settings.model.AnnotationInfo
import com.car.xiaoouscreen.ui.settings.model.CutePetState
import com.car.xiaoouscreen.ui.settings.theme.NeuColors
import com.car.xiaoouscreen.ui.settings.theme.neuButton
import com.car.xiaoouscreen.ui.settings.theme.neuCard
import com.car.xiaoouscreen.ui.settings.theme.neuFloatingShell
import com.car.xiaoouscreen.ui.settings.theme.neuInset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val petPreviewCache = LruCache<String, ImageBitmap>(20)

fun clearCutePetPreviewCache() {
    petPreviewCache.evictAll()
}

private fun calculateInSampleSize(rawWidth: Int, rawHeight: Int, reqSizePx: Int): Int {
    var inSampleSize = 1
    if (rawHeight > reqSizePx || rawWidth > reqSizePx) {
        val halfH = rawHeight / 2
        val halfW = rawWidth / 2
        while (halfH / inSampleSize >= reqSizePx && halfW / inSampleSize >= reqSizePx) {
            inSampleSize *= 2
        }
    }
    return inSampleSize.coerceAtLeast(1)
}

private fun decodeScaledPetPreview(path: String, targetPx: Int): ImageBitmap? {
    val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(path, boundsOpts)
    if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0) return null
    val decodeOpts = BitmapFactory.Options().apply {
        inSampleSize = calculateInSampleSize(boundsOpts.outWidth, boundsOpts.outHeight, targetPx)
    }
    return BitmapFactory.decodeFile(path, decodeOpts)?.asImageBitmap()
}

/**
 * 模块 3：萌宠设置（双 Tab：我的萌宠 + 官网萌宠商店）
 * - 我的萌宠：本地 ZIP 导入、切换当前萌宠、删除萌宠
 * - 萌宠商店：从官网 API 分页拉取萌宠包、搜索、查看进度并下载启用
 */
@Composable
fun CutePetPage(
    state: CutePetState,
    onSelectPet: (String) -> Unit,
    onImportZip: (Uri) -> Unit,
    onDeletePet: (String) -> Unit,
    onRefreshStore: (String) -> Unit,
    onLoadMoreStore: () -> Unit,
    onDownloadStorePet: (WorkshopApiClient.WorkshopItem) -> Unit,
    onShowToast: (String) -> Unit,
    onShowInfo: (AnnotationInfo) -> Unit,
    activeTab: Int? = null,
    onTabChange: ((Int) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    var internalActiveTab by remember { mutableIntStateOf(0) } // 0: 我的萌宠, 1: 萌宠商店
    val currentTab = activeTab ?: internalActiveTab
    val setTab: (Int) -> Unit = { next ->
        internalActiveTab = next
        onTabChange?.invoke(next)
    }
    var pendingDeletePreset by remember { mutableStateOf<CutePetPreset?>(null) }

    val zipPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            onImportZip(uri)
        }
    }

    val selectedPreset = remember(state.presets, state.selectedPetId) {
        state.presets.firstOrNull { it.id == state.selectedPetId } ?: state.presets.firstOrNull()
    }

    LaunchedEffect(currentTab, state.store.hasLoadedOnce) {
        if (currentTab == 1 && !state.store.hasLoadedOnce && !state.store.isLoading) {
            onRefreshStore(state.store.searchQuery)
        }
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // 顶部双 Tab 切换栏
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .neuInset(cornerRadius = 14.dp, backgroundColor = Color(0xFFE2E8F0))
                .padding(4.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                CutePetTabButton(
                    title = "我的萌宠 (${state.presets.size})",
                    icon = Icons.Default.Pets,
                    selected = currentTab == 0,
                    onClick = { setTab(0) },
                    modifier = Modifier.weight(1f)
                )
                CutePetTabButton(
                    title = if (state.store.total > 0) "萌宠商店 (${state.store.total})" else "萌宠商店",
                    icon = Icons.Default.Storefront,
                    selected = currentTab == 1,
                    onClick = { setTab(1) },
                    modifier = Modifier.weight(1f)
                )
            }
        }

        if (currentTab == 0) {
            MyCutePetsTab(
                state = state,
                selectedPreset = selectedPreset,
                onPickZip = {
                    zipPickerLauncher.launch(
                        arrayOf(
                            "application/zip",
                            "application/x-zip-compressed",
                            "application/octet-stream",
                            "*/*"
                        )
                    )
                },
                onOpenStoreTab = { setTab(1) },
                onSelectPet = onSelectPet,
                onRequestDelete = { pendingDeletePreset = it },
                onShowInfo = onShowInfo
            )
        } else {
            CutePetStoreTab(
                state = state,
                onRefreshStore = onRefreshStore,
                onLoadMoreStore = onLoadMoreStore,
                onDownloadStorePet = onDownloadStorePet,
                onSelectPet = onSelectPet,
                onShowToast = onShowToast
            )
        }
    }

    // 删除二次确认弹窗
    pendingDeletePreset?.let { target ->
        Dialog(
            onDismissRequest = { pendingDeletePreset = null },
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0x88000000))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { pendingDeletePreset = null }
                    ),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = Modifier
                        .width(400.dp)
                        .neuFloatingShell(cornerRadius = 22.dp)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = {}
                        )
                        .padding(20.dp)
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        Text(
                            text = "删除萌宠预设",
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            color = NeuColors.TextPrimary
                        )
                        Text(
                            text = "确定要删除「${target.name}」吗？本地保存的 PAG 动画文件将被一并清除。",
                            fontSize = 12.sp,
                            color = NeuColors.TextSecondary,
                            lineHeight = 18.sp
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            NeuButton(
                                text = "取消",
                                onClick = { pendingDeletePreset = null },
                                modifier = Modifier.height(36.dp),
                                cornerRadius = 10.dp
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Box(
                                modifier = Modifier
                                    .height(36.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(Color(0xFFEF4444))
                                    .clickable {
                                        onDeletePet(target.id)
                                        pendingDeletePreset = null
                                    }
                                    .padding(horizontal = 16.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "确认删除",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = Color.White
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CutePetTabButton(
    title: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .height(38.dp)
            .then(
                if (selected) {
                    Modifier.neuButton(isPressed = false, cornerRadius = 10.dp, isPrimary = true)
                } else {
                    Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(onClick = onClick)
                }
            )
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (selected) Color.White else NeuColors.TextSecondary,
                modifier = Modifier.size(16.dp)
            )
            Text(
                text = title,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                color = if (selected) Color.White else NeuColors.TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun MyCutePetsTab(
    state: CutePetState,
    selectedPreset: CutePetPreset?,
    onPickZip: () -> Unit,
    onOpenStoreTab: () -> Unit,
    onSelectPet: (String) -> Unit,
    onRequestDelete: (CutePetPreset) -> Unit,
    onShowInfo: (AnnotationInfo) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        // 1. 顶部概览与导入操作卡片
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .neuCard(cornerRadius = 18.dp)
                .padding(16.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    PetPreviewThumbnail(
                        previewPath = selectedPreset?.previewPath,
                        sizeDp = 58
                    )

                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = "当前萌宠：${selectedPreset?.name ?: "暂无萌宠"}",
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Bold,
                                color = NeuColors.TextPrimary
                            )
                            val stateLabel = when (state.currentTargetState) {
                                CutePetTargetState.LISTEN -> "语音聆听中"
                                CutePetTargetState.MUSIC -> "听音乐中"
                                CutePetTargetState.IDLE -> "待机状态"
                            }
                            val stateBg = when (state.currentTargetState) {
                                CutePetTargetState.LISTEN -> Color(0xFFEDE9FE)
                                CutePetTargetState.MUSIC -> Color(0xFFDBEAFE)
                                CutePetTargetState.IDLE -> Color(0xFFDCFCE7)
                            }
                            val stateFg = when (state.currentTargetState) {
                                CutePetTargetState.LISTEN -> Color(0xFF6D28D9)
                                CutePetTargetState.MUSIC -> NeuColors.AccentBlue
                                CutePetTargetState.IDLE -> NeuColors.AccentGreen
                            }
                            Box(
                                modifier = Modifier
                                    .background(stateBg, RoundedCornerShape(6.dp))
                                    .padding(horizontal = 7.dp, vertical = 2.dp)
                            ) {
                                Text(
                                    text = stateLabel,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = stateFg
                                )
                            }
                            NeuInfoButton(
                                info = AnnotationInfo(
                                    title = "萌宠动作状态机与省内存机制",
                                    content = "• 状态优先级：语音聆听 > 听音乐 > 待机（音乐暂停满 2 秒后平滑退出）。\n• 省内存往复循环：待机 / 听歌 / 聆听循环均采用「正放 → 倒放 → 正放」无缝往复，无需重复打包回程帧。\n• 姿态归位衔接：所有动作以待机第 0 帧为统一原点；循环中途被打断时，先加速倒放回第 0 帧再执行退出/切换动画，杜绝动作跳变。\n• 屏幕适配：任意分辨率 PAG 均按 405×384 等比居中缩放且不裁剪。",
                                    recommend = "在「小欧屏设置 → 三区显示布局」中将 A 区或 C 区滑到「萌宠陪伴」即可显示"
                                ),
                                onShowInfo = onShowInfo
                            )
                        }
                        Text(
                            text = "安装包已瘦身移除内置素材，可在「萌宠商店」一键下载或导入本地 .zip",
                            fontSize = 11.sp,
                            color = NeuColors.TextSecondary
                        )
                    }
                }

                Spacer(modifier = Modifier.width(12.dp))

                // 导入 ZIP 按钮
                Box(
                    modifier = Modifier
                        .height(42.dp)
                        .neuButton(isPressed = state.isImporting, cornerRadius = 12.dp, isPrimary = true)
                        .clickable(enabled = !state.isImporting) { onPickZip() }
                        .padding(horizontal = 16.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        if (state.isImporting) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                color = Color.White,
                                strokeWidth = 2.dp
                            )
                            Text(
                                text = "正在解析...",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color.White
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Default.FolderZip,
                                contentDescription = "导入 ZIP",
                                tint = Color.White,
                                modifier = Modifier.size(17.dp)
                            )
                            Text(
                                text = "导入萌宠包 (.zip)",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color.White
                            )
                        }
                    }
                }
            }
        }

        // 2. 已安装萌宠列表 (空状态引导或 2 列网格)
        if (state.presets.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .neuCard(cornerRadius = 18.dp)
                    .padding(vertical = 28.dp, horizontal = 20.dp),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Pets,
                        contentDescription = null,
                        tint = NeuColors.AccentBlue,
                        modifier = Modifier.size(34.dp)
                    )
                    Text(
                        text = "暂无本地萌宠预设",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        color = NeuColors.TextPrimary
                    )
                    Text(
                        text = "前往「萌宠商店」挑选喜欢的萌宠一键下载启用，或点击右上角导入本地 ZIP 包",
                        fontSize = 12.sp,
                        color = NeuColors.TextSecondary
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Box(
                        modifier = Modifier
                            .height(38.dp)
                            .neuButton(isPressed = false, cornerRadius = 11.dp, isPrimary = true)
                            .clickable(onClick = onOpenStoreTab)
                            .padding(horizontal = 18.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Storefront,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                text = "打开萌宠商店",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color.White
                            )
                        }
                    }
                }
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 2.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "已安装萌宠 (${state.presets.size})",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        color = NeuColors.TextPrimary
                    )
                    Text(
                        text = "点击卡片即可切换小欧屏当前显示的萌宠",
                        fontSize = 11.sp,
                        color = NeuColors.TextMuted
                    )
                }

                val rows = state.presets.chunked(2)
                rows.forEach { rowPresets ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        rowPresets.forEach { preset ->
                            CutePetPresetCard(
                                preset = preset,
                                isSelected = preset.id == state.selectedPetId,
                                onSelect = { onSelectPet(preset.id) },
                                onRequestDelete = { onRequestDelete(preset) },
                                modifier = Modifier.weight(1f)
                            )
                        }
                        if (rowPresets.size == 1) {
                            Spacer(modifier = Modifier.weight(1f))
                        }
                    }
                }
            }
        }

        // 3. ZIP 命名规范速查卡
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .neuCard(cornerRadius = 18.dp)
                .padding(16.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "ZIP 动画包结构与命名规范",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    color = NeuColors.TextPrimary
                )
                Text(
                    text = "• 兼容根目录直放或单层文件夹嵌套；仅含单个 xxx_idle.pag 的包自动识别为待机动画\n" +
                        "• 必选动作：idle.pag（支持 idle、idle1 等多段普通 Ping-Pong 往复待机；如为不可逆剧情可命名为 idle2_once.pag，仅正放一遍不倒放并按低权重随机触发彩蛋，第 0/末帧须同为原点姿态）\n" +
                        "• 听音乐动作（可选）：music_enter.pag · music_loop.pag · music_exit.pag（缺省 exit 自动倒放 enter）\n" +
                        "• 语音聆听动作（可选）：listen_enter.pag · listen_loop.pag · listen_exit.pag（缺省 exit 自动倒放 enter）\n" +
                        "• 可选信息文件：pet.json（{\"name\": \"萌宠名称\"}，未提供时自动取目录名/ZIP 文件名）",
                    fontSize = 11.sp,
                    lineHeight = 18.sp,
                    color = NeuColors.TextSecondary
                )
            }
        }
    }
}

@Composable
private fun CutePetStoreTab(
    state: CutePetState,
    onRefreshStore: (String) -> Unit,
    onLoadMoreStore: () -> Unit,
    onDownloadStorePet: (WorkshopApiClient.WorkshopItem) -> Unit,
    onSelectPet: (String) -> Unit,
    onShowToast: (String) -> Unit
) {
    val store = state.store
    var searchText by remember(store.searchQuery) { mutableStateOf(store.searchQuery) }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // 搜索与刷新栏
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .neuCard(cornerRadius = 18.dp)
                .padding(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(38.dp)
                        .neuInset(cornerRadius = 10.dp)
                        .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.CenterStart
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Search,
                            contentDescription = null,
                            tint = NeuColors.TextMuted,
                            modifier = Modifier.size(16.dp)
                        )
                        Box(modifier = Modifier.weight(1f)) {
                            if (searchText.isEmpty()) {
                                Text(
                                    text = "搜索萌宠名称、作者或标签...",
                                    fontSize = 12.sp,
                                    color = NeuColors.TextMuted
                                )
                            }
                            BasicTextField(
                                value = searchText,
                                onValueChange = { searchText = it },
                                singleLine = true,
                                textStyle = TextStyle(
                                    fontSize = 12.sp,
                                    color = NeuColors.TextPrimary
                                ),
                                cursorBrush = SolidColor(NeuColors.AccentBlue),
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                }

                Box(
                    modifier = Modifier
                        .height(38.dp)
                        .neuButton(isPressed = false, cornerRadius = 10.dp, isPrimary = true)
                        .clickable(enabled = !store.isLoading) { onRefreshStore(searchText) }
                        .padding(horizontal = 14.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "搜索",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White
                    )
                }

                Box(
                    modifier = Modifier
                        .height(38.dp)
                        .neuButton(isPressed = store.isLoading, cornerRadius = 10.dp)
                        .clickable(enabled = !store.isLoading) { onRefreshStore(searchText) }
                        .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = "刷新",
                            tint = NeuColors.TextPrimary,
                            modifier = Modifier.size(15.dp)
                        )
                        Text(
                            text = "刷新",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = NeuColors.TextPrimary
                        )
                    }
                }
            }
        }

        // 错误提示条（保留已有列表时可共存）
        if (!store.errorMessage.isNullOrBlank()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .neuCard(cornerRadius = 14.dp, borderColor = Color(0xFFFCA5A5))
                    .padding(14.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = store.errorMessage,
                        fontSize = 12.sp,
                        color = Color(0xFFDC2626),
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    NeuButton(
                        text = "重试",
                        onClick = { onRefreshStore(searchText) },
                        modifier = Modifier.height(32.dp),
                        cornerRadius = 8.dp
                    )
                }
            }
        }

        when {
            store.isLoading && store.items.isEmpty() -> {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .neuCard(cornerRadius = 18.dp)
                        .padding(vertical = 36.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(26.dp),
                            color = NeuColors.AccentBlue,
                            strokeWidth = 2.6.dp
                        )
                        Text(
                            text = "正在拉取官网萌宠商店...",
                            fontSize = 12.sp,
                            color = NeuColors.TextSecondary
                        )
                    }
                }
            }
            store.items.isEmpty() && store.errorMessage.isNullOrBlank() -> {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .neuCard(cornerRadius = 18.dp)
                        .padding(vertical = 32.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = if (store.searchQuery.isNotBlank()) "未找到匹配的萌宠资源" else "官网萌宠商店暂未上架资源",
                        fontSize = 13.sp,
                        color = NeuColors.TextSecondary
                    )
                }
            }
            else -> {
                val rows = store.items.chunked(2)
                rows.forEach { rowItems ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        rowItems.forEach { item ->
                            val installedPreset = state.presets.firstOrNull { preset ->
                                (preset.storeItemId != null && preset.storeItemId == item.id) ||
                                    preset.name.equals(item.title, ignoreCase = true)
                            }
                            CutePetStoreItemCard(
                                item = item,
                                installedPreset = installedPreset,
                                isSelected = installedPreset != null && installedPreset.id == state.selectedPetId,
                                activeItemId = store.activeItemId,
                                activePhase = store.activePhase,
                                downloadProgress = store.downloadProgress,
                                isAnyDownloading = store.isBusyDownloading,
                                onDownload = { onDownloadStorePet(item) },
                                onSelectInstalled = {
                                    if (installedPreset != null) {
                                        onSelectPet(installedPreset.id)
                                    }
                                },
                                onCloudNotice = {
                                    onShowToast("网盘资源请在官网下载后通过本地 ZIP 导入")
                                },
                                modifier = Modifier.weight(1f)
                            )
                        }
                        if (rowItems.size == 1) {
                            Spacer(modifier = Modifier.weight(1f))
                        }
                    }
                }

                // 分页栏
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .neuCard(cornerRadius = 14.dp)
                        .padding(horizontal = 14.dp, vertical = 10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "第 ${store.page} / ${store.totalPages} 页 · 共 ${store.total} 个萌宠",
                            fontSize = 11.sp,
                            color = NeuColors.TextSecondary
                        )
                        if (store.hasMore) {
                            Box(
                                modifier = Modifier
                                    .height(32.dp)
                                    .neuButton(isPressed = store.isLoadingMore, cornerRadius = 8.dp, isPrimary = true)
                                    .clickable(enabled = !store.isLoadingMore) { onLoadMoreStore() }
                                    .padding(horizontal = 14.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                if (store.isLoadingMore) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(13.dp),
                                            color = Color.White,
                                            strokeWidth = 2.dp
                                        )
                                        Text(
                                            text = "加载中...",
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = Color.White
                                        )
                                    }
                                } else {
                                    Text(
                                        text = "加载更多",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = Color.White
                                    )
                                }
                            }
                        } else {
                            Text(
                                text = "已加载全部内容",
                                fontSize = 11.sp,
                                color = NeuColors.TextMuted
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CutePetStoreItemCard(
    item: WorkshopApiClient.WorkshopItem,
    installedPreset: CutePetPreset?,
    isSelected: Boolean,
    activeItemId: Int?,
    activePhase: CutePetStoreManager.DownloadPhase,
    downloadProgress: Int,
    isAnyDownloading: Boolean,
    onDownload: () -> Unit,
    onSelectInstalled: () -> Unit,
    onCloudNotice: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isThisActive = activeItemId == item.id && activePhase != CutePetStoreManager.DownloadPhase.IDLE
    val hasUpdate = installedPreset != null &&
        item.version.isNotBlank() &&
        !installedPreset.storeVersion.isNullOrBlank() &&
        installedPreset.storeVersion != item.version

    Box(
        modifier = modifier
            .neuCard(
                cornerRadius = 16.dp,
                borderColor = when {
                    isSelected -> Color(0xFF60A5FA)
                    installedPreset != null -> Color(0xFF86EFAC)
                    else -> NeuColors.BorderCard
                }
            )
            .padding(12.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                NetworkPetPreviewThumbnail(
                    previewUrl = item.fullPreviewUrl,
                    sizeDp = 64
                )

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = item.title,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            color = NeuColors.TextPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        if (installedPreset != null) {
                            Box(
                                modifier = Modifier
                                    .background(Color(0xFFDCFCE7), RoundedCornerShape(4.dp))
                                    .padding(horizontal = 5.dp, vertical = 1.dp)
                            ) {
                                Text(
                                    text = "已安装",
                                    fontSize = 9.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = Color(0xFF15803D)
                                )
                            }
                        } else if (item.isCloudOnly) {
                            Box(
                                modifier = Modifier
                                    .background(Color(0xFFFEF3C7), RoundedCornerShape(4.dp))
                                    .padding(horizontal = 5.dp, vertical = 1.dp)
                            ) {
                                Text(
                                    text = item.cloudProvider.ifBlank { "网盘" },
                                    fontSize = 9.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = Color(0xFFB45309)
                                )
                            }
                        }
                    }

                    val metaParts = buildList {
                        if (item.author.isNotBlank()) add(item.author)
                        if (item.fileSize.isNotBlank()) add(item.fileSize)
                        if (item.version.isNotBlank()) add("v${item.version}")
                    }.joinToString(" · ")
                    if (metaParts.isNotBlank()) {
                        Text(
                            text = metaParts,
                            fontSize = 10.sp,
                            color = NeuColors.TextSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    if (item.description.isNotBlank()) {
                        Text(
                            text = item.description,
                            fontSize = 10.sp,
                            color = NeuColors.TextMuted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            if (isThisActive) {
                val statusLabel = when (activePhase) {
                    CutePetStoreManager.DownloadPhase.REQUESTING_TICKET -> "正在向官网申请下载凭证..."
                    CutePetStoreManager.DownloadPhase.DOWNLOADING -> "正在下载萌宠包... $downloadProgress%"
                    CutePetStoreManager.DownloadPhase.IMPORTING -> "下载完成，正在校验并导入 PAG..."
                    CutePetStoreManager.DownloadPhase.IDLE -> ""
                }
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = statusLabel,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = NeuColors.AccentBlue
                        )
                        if (activePhase == CutePetStoreManager.DownloadPhase.DOWNLOADING) {
                            Text(
                                text = "$downloadProgress%",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = NeuColors.AccentBlue
                            )
                        }
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(8.dp)
                            .neuInset(cornerRadius = 4.dp)
                            .padding(1.5.dp)
                    ) {
                        val frac = when (activePhase) {
                            CutePetStoreManager.DownloadPhase.REQUESTING_TICKET -> 0.08f
                            CutePetStoreManager.DownloadPhase.DOWNLOADING -> (downloadProgress / 100f).coerceIn(0.05f, 1f)
                            CutePetStoreManager.DownloadPhase.IMPORTING -> 1f
                            CutePetStoreManager.DownloadPhase.IDLE -> 0f
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .fillMaxWidth(frac)
                                .clip(RoundedCornerShape(3.dp))
                                .background(NeuColors.PrimaryBlueGradient)
                        )
                    }
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (item.downloads > 0) "下载 ${item.downloads} 次" else "官网精选资源",
                        fontSize = 10.sp,
                        color = NeuColors.TextMuted
                    )

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        when {
                            item.isCloudOnly -> {
                                Box(
                                    modifier = Modifier
                                        .height(30.dp)
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(Color(0xFFFEF3C7))
                                        .clickable(onClick = onCloudNotice)
                                        .padding(horizontal = 10.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = "网盘资源",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = Color(0xFFB45309)
                                    )
                                }
                            }
                            installedPreset != null -> {
                                if (hasUpdate && item.hasFile) {
                                    Box(
                                        modifier = Modifier
                                            .height(30.dp)
                                            .neuButton(isPressed = false, cornerRadius = 8.dp)
                                            .clickable(enabled = !isAnyDownloading) { onDownload() }
                                            .padding(horizontal = 10.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            text = "更新 v${item.version}",
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = NeuColors.AccentBlue
                                        )
                                    }
                                }
                                if (isSelected) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                        modifier = Modifier
                                            .height(30.dp)
                                            .background(Color(0xFFDBEAFE), RoundedCornerShape(8.dp))
                                            .padding(horizontal = 10.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.CheckCircle,
                                            contentDescription = null,
                                            tint = NeuColors.AccentBlue,
                                            modifier = Modifier.size(13.dp)
                                        )
                                        Text(
                                            text = "使用中",
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = NeuColors.AccentBlue
                                        )
                                    }
                                } else {
                                    Box(
                                        modifier = Modifier
                                            .height(30.dp)
                                            .neuButton(isPressed = false, cornerRadius = 8.dp, isPrimary = true)
                                            .clickable(onClick = onSelectInstalled)
                                            .padding(horizontal = 12.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            text = "切换启用",
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = Color.White
                                        )
                                    }
                                }
                            }
                            else -> {
                                Box(
                                    modifier = Modifier
                                        .height(30.dp)
                                        .neuButton(
                                            isPressed = false,
                                            cornerRadius = 8.dp,
                                            isPrimary = !isAnyDownloading
                                        )
                                        .clickable(enabled = !isAnyDownloading) { onDownload() }
                                        .padding(horizontal = 12.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.CloudDownload,
                                            contentDescription = null,
                                            tint = if (!isAnyDownloading) Color.White else NeuColors.TextMuted,
                                            modifier = Modifier.size(13.dp)
                                        )
                                        Text(
                                            text = "下载并启用",
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = if (!isAnyDownloading) Color.White else NeuColors.TextMuted
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CutePetPresetCard(
    preset: CutePetPreset,
    isSelected: Boolean,
    onSelect: () -> Unit,
    onRequestDelete: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .neuCard(
                cornerRadius = 16.dp,
                borderColor = if (isSelected) Color(0xFF60A5FA) else NeuColors.BorderCard
            )
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onSelect)
            .padding(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            PetPreviewThumbnail(
                previewPath = preset.previewPath,
                sizeDp = 64
            )

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = preset.name,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        color = NeuColors.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    Box(
                        modifier = Modifier
                            .background(
                                color = if (preset.storeItemId != null) Color(0xFFDCFCE7) else Color(0xFFE0F2FE),
                                shape = RoundedCornerShape(4.dp)
                            )
                            .padding(horizontal = 5.dp, vertical = 1.dp)
                    ) {
                        Text(
                            text = if (preset.storeItemId != null) "商店" else "导入",
                            fontSize = 9.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = if (preset.storeItemId != null) Color(0xFF15803D) else NeuColors.AccentBlue
                        )
                    }
                }

                // 支持动作胶囊
                Row(
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val idleCount = preset.idleVariantCount
                    ActionSupportPill(
                        label = if (idleCount > 1) "待机×$idleCount" else "待机",
                        active = true
                    )
                    ActionSupportPill(
                        label = "听歌",
                        active = preset.supportsMusic,
                        icon = Icons.Default.MusicNote
                    )
                    ActionSupportPill(
                        label = "聆听",
                        active = preset.supportsListen,
                        icon = Icons.Default.Hearing
                    )
                }

                // 选中与删除栏
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (isSelected) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.CheckCircle,
                                contentDescription = "当前使用中",
                                tint = NeuColors.AccentBlue,
                                modifier = Modifier.size(14.dp)
                            )
                            Text(
                                text = "使用中",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = NeuColors.AccentBlue
                            )
                        }
                    } else {
                        Text(
                            text = "点击切换",
                            fontSize = 11.sp,
                            color = NeuColors.TextMuted
                        )
                    }

                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(Color(0xFFFEE2E2))
                            .clickable(onClick = onRequestDelete)
                            .padding(horizontal = 8.dp, vertical = 3.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.DeleteOutline,
                                contentDescription = "删除",
                                tint = Color(0xFFDC2626),
                                modifier = Modifier.size(13.dp)
                            )
                            Text(
                                text = "删除",
                                fontSize = 10.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = Color(0xFFDC2626)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ActionSupportPill(
    label: String,
    active: Boolean,
    icon: androidx.compose.ui.graphics.vector.ImageVector? = null
) {
    val bg = if (active) Color(0xFFDCFCE7) else Color(0xFFF1F5F9)
    val fg = if (active) Color(0xFF15803D) else NeuColors.TextMuted
    Row(
        modifier = Modifier
            .background(bg, RoundedCornerShape(4.dp))
            .padding(horizontal = 5.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = fg,
                modifier = Modifier.size(10.dp)
            )
        }
        Text(
            text = label,
            fontSize = 9.sp,
            fontWeight = FontWeight.SemiBold,
            color = fg
        )
    }
}

@Composable
private fun PetPreviewThumbnail(
    previewPath: String?,
    sizeDp: Int
) {
    val targetPx = with(LocalDensity.current) { sizeDp.dp.roundToPx().coerceAtLeast(64) }
    val cacheKey = if (previewPath.isNullOrBlank()) null else "$previewPath@$targetPx"
    var imageBitmap by remember(cacheKey) {
        mutableStateOf(cacheKey?.let { petPreviewCache.get(it) })
    }

    LaunchedEffect(cacheKey) {
        if (cacheKey != null && imageBitmap == null && !previewPath.isNullOrBlank()) {
            val decoded = withContext(Dispatchers.IO) {
                try {
                    decodeScaledPetPreview(previewPath, targetPx)
                } catch (_: Throwable) {
                    null
                }
            }
            if (decoded != null) {
                petPreviewCache.put(cacheKey, decoded)
                imageBitmap = decoded
            }
        }
    }

    Box(
        modifier = Modifier
            .size(sizeDp.dp)
            .neuInset(cornerRadius = 12.dp, backgroundColor = Color(0xFF1E293B))
            .border(1.dp, Color.White.copy(alpha = 0.25f), RoundedCornerShape(12.dp))
            .clip(RoundedCornerShape(12.dp)),
        contentAlignment = Alignment.Center
    ) {
        val bmp = imageBitmap
        if (bmp != null) {
            Image(
                bitmap = bmp,
                contentDescription = "萌宠预览",
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(3.dp)
            )
        } else {
            Icon(
                imageVector = Icons.Default.Pets,
                contentDescription = "萌宠图标",
                tint = Color(0xFF94A3B8),
                modifier = Modifier.size((sizeDp * 0.45f).dp)
            )
        }
    }
}

@Composable
private fun NetworkPetPreviewThumbnail(
    previewUrl: String,
    sizeDp: Int
) {
    val context = LocalContext.current
    val targetPx = with(LocalDensity.current) { sizeDp.dp.roundToPx().coerceAtLeast(64) }
    val cacheKey = if (previewUrl.isBlank()) null else "net:$previewUrl@$targetPx"
    var imageBitmap by remember(cacheKey) {
        mutableStateOf(cacheKey?.let { petPreviewCache.get(it) })
    }

    DisposableEffect(cacheKey) {
        val appCtx = context.applicationContext
        var target: CustomTarget<Bitmap>? = null
        if (cacheKey != null && imageBitmap == null && previewUrl.isNotBlank()) {
            val newTarget = object : CustomTarget<Bitmap>() {
                override fun onResourceReady(resource: Bitmap, transition: Transition<in Bitmap>?) {
                    val img = resource.asImageBitmap()
                    petPreviewCache.put(cacheKey, img)
                    imageBitmap = img
                }

                override fun onLoadCleared(placeholder: Drawable?) {}
            }
            target = newTarget
            try {
                Glide.with(appCtx)
                    .asBitmap()
                    .load(previewUrl)
                    .override(targetPx, targetPx)
                    .diskCacheStrategy(DiskCacheStrategy.AUTOMATIC)
                    .into(newTarget)
            } catch (_: Throwable) {
                target = null
            }
        }
        onDispose {
            val pending = target
            if (pending != null) {
                try {
                    Glide.with(appCtx).clear(pending)
                } catch (_: Throwable) {}
            }
        }
    }

    Box(
        modifier = Modifier
            .size(sizeDp.dp)
            .neuInset(cornerRadius = 12.dp, backgroundColor = Color(0xFF1E293B))
            .border(1.dp, Color.White.copy(alpha = 0.25f), RoundedCornerShape(12.dp))
            .clip(RoundedCornerShape(12.dp)),
        contentAlignment = Alignment.Center
    ) {
        val bmp = imageBitmap
        if (bmp != null) {
            Image(
                bitmap = bmp,
                contentDescription = "商店萌宠预览",
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(3.dp)
            )
        } else {
            Icon(
                imageVector = Icons.Default.Pets,
                contentDescription = "萌宠图标",
                tint = Color(0xFF94A3B8),
                modifier = Modifier.size((sizeDp * 0.45f).dp)
            )
        }
    }
}
