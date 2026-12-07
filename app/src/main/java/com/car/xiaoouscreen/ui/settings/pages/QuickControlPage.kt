package com.car.xiaoouscreen.ui.settings.pages

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.car.xiaoouscreen.ui.settings.components.NeuButton
import com.car.xiaoouscreen.ui.settings.components.NeuUniformSwitchCard
import com.car.xiaoouscreen.ui.settings.model.AnnotationInfo
import com.car.xiaoouscreen.ui.settings.model.QuickControlState
import com.car.xiaoouscreen.ui.settings.theme.NeuColors
import com.car.xiaoouscreen.ui.settings.theme.neuCard
import com.car.xiaoouscreen.ui.settings.theme.neuInset
import com.carlyrics.util.PrefsManager

/**
 * 快捷控制设置页面
 * 大类：原车快捷键（对齐小欧屏设置一行双列卡片样式，仅保留必要信息）
 *   1. 兼容三方播放器上一曲/下一曲（原车方向盘接听/挂断复用键桥接标准媒体切歌）
 *   2. 加油键改开关后备箱（支持弹窗切换短按/长按；提示因权限限制无法屏蔽原车功能）
 */
@Composable
fun QuickControlPage(
    state: QuickControlState,
    notificationListenerGranted: Boolean,
    onToggleSteeringWheelMediaControl: (Boolean) -> Unit,
    onToggleOilKeyTrunkControl: (Boolean) -> Unit,
    onSelectOilKeyTriggerMode: (String) -> Unit,
    onOpenNotificationPermission: () -> Unit,
    onShowInfo: (AnnotationInfo) -> Unit,
    modifier: Modifier = Modifier
) {
    var showTriggerDialog by remember { mutableStateOf(false) }
    val isShortSelected = state.oilKeyTriggerMode != PrefsManager.OIL_KEY_TRIGGER_LONG
    val modeLabel = if (isShortSelected) "短按" else "长按"

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // 大类标题：原车快捷键
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier
                    .width(4.dp)
                    .height(16.dp)
                    .background(NeuColors.AccentBlue, RoundedCornerShape(2.dp))
            )
            Text(
                text = "原车快捷键",
                fontSize = 14.sp,
                fontWeight = FontWeight.ExtraBold,
                color = NeuColors.TextPrimary
            )
            Text(
                text = "方向盘与实体按键扩展",
                fontSize = 11.sp,
                color = NeuColors.TextMuted
            )
        }

        // 一行两个标准紧凑卡片（与小欧屏设置同款 116dp 双列规格）
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            NeuUniformSwitchCard(
                title = "兼容三方播放器切歌",
                desc = if (notificationListenerGranted) {
                    "方控上一曲/下一曲联动三方切歌，来电与原车音源自动避让"
                } else {
                    "方控上一曲/下一曲联动三方切歌（建议开启通知监听权限）"
                },
                checked = state.steeringWheelMediaControlEnabled,
                onCheckedChange = onToggleSteeringWheelMediaControl,
                info = AnnotationInfo(
                    title = "原车方向盘切歌兼容",
                    content = "长安 B561 车机方向盘上一曲/下一曲（接听/挂断）按键仅发送原厂自定义广播，QQ音乐、网易云音乐、汽水音乐等第三方播放器无法直接识别。\n\n开启后将自动桥接为标准 MediaSession 与媒体按键切歌指令：\n1. 来电振铃与通话期间自动让位，不影响接听/挂断电话；\n2. 原车酷狗、原车电台与 HiCar 投屏场景自动避让，防止按一次跳两首；\n3. 建议保持「通知监听权限」开启，以精准识别后台播放中的第三方播放器。",
                    recommend = "使用 QQ 音乐、网易云、汽水音乐等三方播放器时建议开启。"
                ),
                onShowInfo = onShowInfo,
                actionButton = if (!notificationListenerGranted) {
                    {
                        NeuButton(
                            text = "前往授权",
                            onClick = onOpenNotificationPermission,
                            isPrimary = true,
                            modifier = Modifier.height(30.dp),
                            cornerRadius = 8.dp
                        )
                    }
                } else {
                    null
                },
                modifier = Modifier.weight(1f)
            )

            NeuUniformSwitchCard(
                title = "加油键改开关后备箱",
                desc = "当前：${modeLabel}触发（P 挡生效）· 因权限原因不屏蔽原车功能",
                checked = state.oilKeyTrunkEnabled,
                onCheckedChange = onToggleOilKeyTrunkControl,
                info = AnnotationInfo(
                    title = "加油键改开关后备箱",
                    content = "通过监听车机原车「加油」实体按键事件，在 P 挡驻车状态下向电动尾门发送开/关控制指令。\n\n1. 可按习惯选择「短按触发」或「长按触发」（默认关闭）；\n2. 为保障行车安全，仅在 P 挡时响应开/关后备箱操作；\n3. 重要提示：由于系统与应用权限限制，小欧屏无法拦截或屏蔽原车系统对加油键的响应，触发后备箱的同时，原车加油弹窗（短按）或加油站导航（长按）仍会正常触发。",
                    recommend = "建议优先选用「长按触发」以减少日常误触，使用前请留意原车功能不会停用。"
                ),
                onShowInfo = onShowInfo,
                actionButton = {
                    NeuButton(
                        text = "修改触发($modeLabel)",
                        onClick = { showTriggerDialog = true },
                        modifier = Modifier.height(30.dp),
                        cornerRadius = 8.dp
                    )
                },
                modifier = Modifier.weight(1f)
            )
        }
    }

    if (showTriggerDialog) {
        OilKeyTriggerDialog(
            isShortSelected = isShortSelected,
            featureEnabled = state.oilKeyTrunkEnabled,
            onSelectMode = { mode ->
                onSelectOilKeyTriggerMode(mode)
                showTriggerDialog = false
            },
            onDismiss = { showTriggerDialog = false }
        )
    }
}

/**
 * 加油键触发方式选择弹窗（模仿微型档位修改位置弹窗样式）
 */
@Composable
private fun OilKeyTriggerDialog(
    isShortSelected: Boolean,
    featureEnabled: Boolean,
    onSelectMode: (String) -> Unit,
    onDismiss: () -> Unit
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0x99000000))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss
                ),
            contentAlignment = Alignment.Center
        ) {
            Box(
                modifier = Modifier
                    .width(560.dp)
                    .neuCard(cornerRadius = 24.dp)
                    .padding(20.dp)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { /* 阻断点击穿透 */ }
                    )
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = "选择加油键触发方式",
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = NeuColors.TextPrimary
                                )
                                Box(
                                    modifier = Modifier
                                        .background(
                                            brush = NeuColors.PrimaryBlueGradient,
                                            shape = RoundedCornerShape(6.dp)
                                        )
                                        .padding(horizontal = 8.dp, vertical = 2.dp)
                                ) {
                                    Text(
                                        text = "P 挡生效",
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = Color.White
                                    )
                                }
                            }
                            Text(
                                text = "按驾驶习惯选择短按或长按实体「加油」键触发电动后备箱",
                                fontSize = 11.sp,
                                color = NeuColors.TextSecondary
                            )
                        }

                        NeuButton(
                            text = "关闭",
                            onClick = onDismiss,
                            modifier = Modifier.height(34.dp),
                            cornerRadius = 10.dp
                        )
                    }

                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .neuInset(
                                cornerRadius = 12.dp,
                                backgroundColor = Color(0xFFFFFBEB)
                            )
                            .padding(horizontal = 12.dp, vertical = 10.dp)
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "权限提示：由于权限的原因，不能屏蔽原车功能",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color(0xFFB45309)
                            )
                            Text(
                                text = "触发开关后备箱的同时，原车加油键本身功能仍会响应（短按仍会弹出加油提示，长按仍会跳转加油站导航）。",
                                fontSize = 10.sp,
                                color = NeuColors.TextSecondary,
                                lineHeight = 14.sp
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        OilKeyTriggerOptionCard(
                            title = "短按触发",
                            subtitle = "短按加油键开关后备箱",
                            selected = isShortSelected,
                            featureEnabled = featureEnabled,
                            onClick = { onSelectMode(PrefsManager.OIL_KEY_TRIGGER_SHORT) },
                            modifier = Modifier.weight(1f)
                        )
                        OilKeyTriggerOptionCard(
                            title = "长按触发",
                            subtitle = "长按加油键开关后备箱",
                            selected = !isShortSelected,
                            featureEnabled = featureEnabled,
                            onClick = { onSelectMode(PrefsManager.OIL_KEY_TRIGGER_LONG) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun OilKeyTriggerOptionCard(
    title: String,
    subtitle: String,
    selected: Boolean,
    featureEnabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val activeHighlight = selected && featureEnabled
    Box(
        modifier = modifier
            .then(
                if (selected) {
                    Modifier.neuInset(
                        cornerRadius = 14.dp,
                        backgroundColor = if (featureEnabled) Color(0xFFF0F7FF) else Color(0xFFF1F5F9)
                    )
                } else {
                    Modifier.neuCard(
                        cornerRadius = 14.dp,
                        borderColor = Color.White.copy(alpha = 0.8f)
                    )
                }
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(
                            when {
                                activeHighlight -> Color(0xFF38BDF8)
                                selected -> NeuColors.AccentBlue
                                else -> Color(0xFF94A3B8)
                            }
                        )
                        .then(
                            if (activeHighlight) {
                                Modifier.shadow(
                                    elevation = 4.dp,
                                    shape = CircleShape,
                                    ambientColor = Color(0xFF38BDF8),
                                    spotColor = Color(0xFF38BDF8)
                                )
                            } else Modifier
                        )
                )
                Text(
                    text = title,
                    fontSize = 13.sp,
                    fontWeight = if (selected) FontWeight.ExtraBold else FontWeight.SemiBold,
                    color = if (selected) NeuColors.AccentBlue else NeuColors.TextPrimary
                )
            }
            Text(
                text = subtitle,
                fontSize = 10.sp,
                color = NeuColors.TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
