package com.car.xiaoouscreen.ui.settings.pages

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PhonelinkSetup
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.car.xiaoouscreen.remote.QrCodeGenerator
import com.car.xiaoouscreen.ui.settings.components.NeuButton
import com.car.xiaoouscreen.ui.settings.components.NeuCenteredSlider
import com.car.xiaoouscreen.ui.settings.components.NeuInfoButton
import com.car.xiaoouscreen.ui.settings.components.NeuSwitch
import com.car.xiaoouscreen.ui.settings.model.AnnotationInfo
import com.car.xiaoouscreen.ui.settings.model.ServiceState
import com.car.xiaoouscreen.ui.settings.theme.NeuColors
import com.car.xiaoouscreen.ui.settings.theme.neuCard
import com.car.xiaoouscreen.ui.settings.theme.neuInset

/**
 * 模块 6：服务设置
 *
 * 核心规范：
 * 0. 在手机上设置：开启后本地启动 HTTP/SSE 服务并生成二维码，同网络手机扫码实时设置与传输文件
 * 1. 开机启动：参照 CarLyricsApp 稳定自启广播
 * 2. 调试日志：接入 AppLogger 弹窗系统，支持清除日志、复制日志、保存日志到文件夹
 * 3. 清理缓存：卡片高度统一为 116.dp，接入实际业务，专门清理歌词与封面缓存
 * 4. 缓存空间上限：中位 64MB，最小 8MB，最大 128MB
 * 5. 版本信息：展示真实构建版本
 */
@Composable
fun ServicePage(
    state: ServiceState,
    onToggleBootAutoStart: (Boolean) -> Unit,
    onToggleDebugLog: (Boolean) -> Unit,
    onOpenDebugLogDialog: () -> Unit,
    onToggleRemoteSettings: (Boolean) -> Unit,
    onRefreshRemoteAddress: () -> Unit,
    onCleanCache: () -> Unit,
    onCacheLimitChange: (Int) -> Unit,
    onCheckUpdate: () -> Unit,
    onShowInfo: (AnnotationInfo) -> Unit,
    modifier: Modifier = Modifier
) {
    val totalCacheDisplay = String.format("%.1f", state.cacheTotalMB.coerceAtLeast(state.lyricCacheMB))

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // 第一行：开机启动 + 调试日志开关 (并排展示，统一 116.dp 高度)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // 5.1 开机启动
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(116.dp)
                    .neuCard(cornerRadius = 16.dp)
                    .padding(16.dp)
            ) {
                Column(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = "开机启动",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold,
                                color = NeuColors.TextPrimary
                            )
                            NeuInfoButton(
                                info = AnnotationInfo(
                                    title = "随车机点火开机启动",
                                    content = "监听系统开机与通电广播，通电后自动启动小欧屏服务。",
                                    recommend = "推荐开启，车辆点火通电后自动启动服务"
                                ),
                                onShowInfo = onShowInfo
                            )
                        }

                        NeuSwitch(
                            checked = state.bootAutoStart,
                            onCheckedChange = onToggleBootAutoStart
                        )
                    }

                    Text(
                        text = "车辆通电点火时自动在后台拉起核心投屏服务与悬浮窗",
                        fontSize = 11.sp,
                        color = NeuColors.TextSecondary,
                        lineHeight = 16.sp,
                        maxLines = 2
                    )
                }
            }

            // 5.2 调试日志记录开关
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(116.dp)
                    .neuCard(cornerRadius = 16.dp)
                    .padding(16.dp)
            ) {
                Column(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = "调试日志记录开关",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold,
                                color = NeuColors.TextPrimary
                            )
                            NeuInfoButton(
                                info = AnnotationInfo(
                                    title = "实车问题排查日志系统",
                                    content = "已接入 AppLogger 本地持久化与崩溃捕获。开启后自动记录歌词源匹配与网络交互，可随时打开弹窗清除、复制或导出文件。",
                                    recommend = "日常使用建议关闭以减少车机闪存写入"
                                ),
                                onShowInfo = onShowInfo
                            )
                        }

                        NeuSwitch(
                            checked = state.debugLogEnabled,
                            onCheckedChange = onToggleDebugLog
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "捕获歌词源调度与气象网络报文",
                            fontSize = 11.sp,
                            color = NeuColors.TextSecondary,
                            maxLines = 1,
                            modifier = Modifier.weight(1f)
                        )

                        NeuButton(
                            text = "管理日志",
                            onClick = onOpenDebugLogDialog,
                            textColor = NeuColors.AccentBlue
                        )
                    }
                }
            }
        }

        // 第二行：在手机上设置（开启后监听局域网地址并在旁生成二维码，位于清理缓存上方）
        MobileRemoteSettingsCard(
            state = state,
            onToggleRemoteSettings = onToggleRemoteSettings,
            onRefreshAddress = onRefreshRemoteAddress,
            onShowInfo = onShowInfo
        )

        // 第三行：清理缓存统一卡片 (高度严格规范为 116.dp)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(116.dp)
                .neuCard(cornerRadius = 16.dp)
                .padding(16.dp)
        ) {
            Column(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "清理缓存",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            color = NeuColors.TextPrimary
                        )
                        Box(
                            modifier = Modifier
                                .background(Color(0xFFDBEAFE), RoundedCornerShape(8.dp))
                                .padding(horizontal = 8.dp, vertical = 2.dp)
                        ) {
                            Text(
                                text = "已占用：$totalCacheDisplay MB",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = NeuColors.AccentBlue
                            )
                        }
                        NeuInfoButton(
                            info = AnnotationInfo(
                                title = "歌词与专辑封面缓存说明",
                                content = "自动缓存离线歌词文本与专辑封面图片，避免重复网络消耗。清理后不影响个人配置。",
                                recommend = "存储空间不足时可进行清理"
                            ),
                            onShowInfo = onShowInfo
                        )
                    }

                    NeuButton(
                        text = "清理缓存",
                        onClick = onCleanCache,
                        isPrimary = true
                    )
                }

                Text(
                    text = "清理本地离线歌词与专辑封面缓存（保留个人设置与天气密钥）",
                    fontSize = 11.sp,
                    color = NeuColors.TextSecondary,
                    lineHeight = 16.sp,
                    maxLines = 2
                )
            }
        }

        // 第四行：缓存空间上限 (滑动控制条，中位 64MB，最小 8M，最大 128M)
        NeuCenteredSlider(
            value = state.cacheLimitMB,
            onValueChange = onCacheLimitChange,
            min = 8,
            max = 128,
            step = 8,
            defaultCenter = 64,
            unit = " MB",
            label = "缓存空间上限",
            desc = "超出配额后按 LRU 策略自动淘汰最旧的封面与歌词（中位 64 MB，范围 8~128 MB）"
        )

        // 第五行：关于与版本信息 (统一 116.dp 高度卡片，集成检查更新按钮)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(116.dp)
                .neuCard(cornerRadius = 16.dp)
                .padding(16.dp)
        ) {
            Column(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "关于与版本信息",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        color = NeuColors.TextPrimary
                    )

                    Box(
                        modifier = Modifier
                            .background(Color(0xFFECFDF5), RoundedCornerShape(6.dp))
                            .padding(horizontal = 8.dp, vertical = 2.dp)
                    ) {
                        Text(
                            text = "车机正式稳定版",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = NeuColors.AccentGreen
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "当前构建版本：${state.appVersion}",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = NeuColors.TextPrimary
                        )
                        Text(
                            text = "针对 Android Automotive OS / 长安欧尚座舱深度优化适配",
                            fontSize = 11.sp,
                            color = NeuColors.TextSecondary
                        )
                    }

                    NeuButton(
                        text = if (state.isCheckingUpdate) "检查中..." else "检查更新",
                        onClick = onCheckUpdate,
                        isPrimary = true
                    )
                }
            }
        }
    }
}

/**
 * 在手机上设置卡片：
 * 点击开启后监听本机局域网地址，在旁边生成二维码并提示用户确保手机与车机在同一网络下。
 */
@Composable
private fun MobileRemoteSettingsCard(
    state: ServiceState,
    onToggleRemoteSettings: (Boolean) -> Unit,
    onRefreshAddress: () -> Unit,
    onShowInfo: (AnnotationInfo) -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .neuCard(
                cornerRadius = 18.dp,
                borderColor = if (state.remoteServerRunning) Color(0xFF93C5FD) else NeuColors.BorderCard
            )
            .padding(16.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            // 顶部开关栏
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .neuInset(
                                cornerRadius = 11.dp,
                                backgroundColor = if (state.remoteServerRunning) Color(0xFFDBEAFE) else NeuColors.InsetBg
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.PhonelinkSetup,
                            contentDescription = "在手机上设置",
                            tint = if (state.remoteServerRunning) NeuColors.AccentBlue else NeuColors.TextSecondary,
                            modifier = Modifier.size(20.dp)
                        )
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = "在手机上设置",
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold,
                                color = NeuColors.TextPrimary
                            )
                            Box(
                                modifier = Modifier
                                    .background(
                                        color = if (state.remoteServerRunning) Color(0xFFDCFCE7) else Color(0xFFE2E8F0),
                                        shape = RoundedCornerShape(6.dp)
                                    )
                                    .padding(horizontal = 7.dp, vertical = 2.dp)
                            ) {
                                Text(
                                    text = if (state.remoteServerRunning) "监听中 :${state.remoteServerPort}" else "未开启",
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = if (state.remoteServerRunning) Color(0xFF15803D) else NeuColors.TextSecondary
                                )
                            }
                            if (state.remoteServerRunning && state.remoteConnectedClients > 0) {
                                Box(
                                    modifier = Modifier
                                        .background(Color(0xFFDBEAFE), RoundedCornerShape(6.dp))
                                        .padding(horizontal = 7.dp, vertical = 2.dp)
                                ) {
                                    Text(
                                        text = "${state.remoteConnectedClients} 台设备在线",
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = NeuColors.AccentBlue
                                    )
                                }
                            }
                            NeuInfoButton(
                                info = AnnotationInfo(
                                    title = "手机扫码无线配置说明",
                                    content = "开启后将在车机本地启动自适应拟物 Web 设置服务。手机扫码后可直接上传萌宠包 (.zip)、导入与排序歌词源、便捷粘贴填写和风天气 API/Key，以及开关调试日志并下载日志到手机，所有改动实时同步。",
                                    recommend = "请确保手机与车机连接在同一 Wi-Fi 或手机热点下"
                                ),
                                onShowInfo = onShowInfo
                            )
                        }

                        Text(
                            text = "开启后生成局域网二维码，手机扫码即可远程传包、填 API Key 与下载调试日志",
                            fontSize = 11.sp,
                            color = NeuColors.TextSecondary
                        )
                    }
                }

                NeuSwitch(
                    checked = state.remoteServerRunning,
                    onCheckedChange = onToggleRemoteSettings
                )
            }

            // 展开区：左侧地址与同网络提示 + 右侧二维码
            AnimatedVisibility(
                visible = state.remoteServerRunning,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .neuInset(cornerRadius = 14.dp)
                        .padding(14.dp),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // 左侧：监听地址、网络提示、备用地址、刷新按钮
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        // 必须提示：需要手机和车机在同一个网络下
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(Color(0xFFEFF6FF), RoundedCornerShape(10.dp))
                                .border(1.dp, Color(0xFFBFDBFE), RoundedCornerShape(10.dp))
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Wifi,
                                contentDescription = "同网络提示",
                                tint = NeuColors.AccentBlue,
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                text = "请确保手机和车机连接在同一个网络下（同一 Wi-Fi 或互相开启热点），使用手机扫码即可打开设置页面",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = Color(0xFF1E40AF),
                                lineHeight = 16.sp
                            )
                        }

                        // 本机监听地址展示框
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(7.dp)
                                            .clip(CircleShape)
                                            .background(
                                                if (state.remoteServerUrl.isNotBlank()) NeuColors.AccentGreen
                                                else NeuColors.AccentAmber
                                            )
                                    )
                                    Text(
                                        text = if (state.remoteServerInterfaceLabel.isNotBlank()) {
                                            "本机监听地址（${state.remoteServerInterfaceLabel}）"
                                        } else {
                                            "本机监听地址"
                                        },
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = NeuColors.TextPrimary
                                    )
                                }

                                NeuButton(
                                    text = "刷新地址",
                                    onClick = onRefreshAddress,
                                    textColor = NeuColors.AccentBlue,
                                    cornerRadius = 8.dp
                                )
                            }

                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(Color.White.copy(alpha = 0.75f), RoundedCornerShape(10.dp))
                                    .border(1.dp, Color(0xFFCBD5E1), RoundedCornerShape(10.dp))
                                    .padding(horizontal = 12.dp, vertical = 9.dp)
                            ) {
                                Text(
                                    text = state.remoteServerUrl.ifBlank {
                                        state.remoteServerError ?: "未检测到局域网 IP，请先连接 Wi-Fi 或打开车机热点"
                                    },
                                    fontSize = 13.sp,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold,
                                    color = if (state.remoteServerUrl.isNotBlank()) NeuColors.AccentBlue else NeuColors.AccentAmber
                                )
                            }

                            if (state.remoteServerAlternateUrls.isNotEmpty()) {
                                Text(
                                    text = "备用地址：${state.remoteServerAlternateUrls.joinToString("  ·  ")}",
                                    fontSize = 10.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = NeuColors.TextSecondary
                                )
                            }
                        }

                        Text(
                            text = "支持功能：上传萌宠包、导入/管理歌词源、填写天气 API 与 Key、下载或清空调试日志（实时同步生效）",
                            fontSize = 10.sp,
                            color = NeuColors.TextSecondary,
                            lineHeight = 14.sp
                        )
                    }

                    // 右侧：生成的二维码区域
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        QrCodeView(
                            content = state.remoteServerUrl,
                            boxSize = 148.dp
                        )
                        Text(
                            text = if (state.remoteServerUrl.isNotBlank()) "手机微信 / 浏览器扫码" else "等待网络连接",
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (state.remoteServerUrl.isNotBlank()) NeuColors.TextPrimary else NeuColors.TextMuted
                        )
                    }
                }
            }
        }
    }
}

/**
 * 原生 Compose 高清矢量二维码绘制容器（自带 4 模块安全白边留白）
 */
@Composable
private fun QrCodeView(
    content: String,
    boxSize: Dp,
    modifier: Modifier = Modifier
) {
    val matrix = remember(content) {
        if (content.isNotBlank()) QrCodeGenerator.encode(content) else null
    }

    Box(
        modifier = modifier
            .size(boxSize)
            .clip(RoundedCornerShape(14.dp))
            .background(Color.White)
            .border(1.5.dp, Color(0xFFCBD5E1), RoundedCornerShape(14.dp))
            .padding(6.dp),
        contentAlignment = Alignment.Center
    ) {
        if (matrix != null) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val quiet = 3
                val total = matrix.size + quiet * 2
                val cellSize = size.minDimension / total.toFloat()
                val offsetX = (size.width - cellSize * total) / 2f
                val offsetY = (size.height - cellSize * total) / 2f
                val darkColor = Color(0xFF1E293B)

                for (my in 0 until matrix.size) {
                    for (mx in 0 until matrix.size) {
                        if (matrix.get(mx, my)) {
                            drawRect(
                                color = darkColor,
                                topLeft = Offset(
                                    x = offsetX + (mx + quiet) * cellSize,
                                    y = offsetY + (my + quiet) * cellSize
                                ),
                                size = Size(cellSize + 0.35f, cellSize + 0.35f)
                            )
                        }
                    }
                }
            }
        } else {
            Icon(
                imageVector = Icons.Default.QrCode2,
                contentDescription = "等待生成二维码",
                tint = Color(0xFF94A3B8),
                modifier = Modifier.size(56.dp)
            )
        }
    }
}
