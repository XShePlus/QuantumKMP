package com.xshe.quantum.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.Image
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MenuDefaults
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.Dp
import com.xshe.quantum.getPlatform
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.xshe.quantum.api.SseConnectionState
import com.xshe.quantum.api.currentTimeMillis
import com.xshe.quantum.model.activeLyricIndex
import com.xshe.quantum.model.formatTime
import com.xshe.quantum.model.parseVoiceMessage
import com.xshe.quantum.model.PlaybackMode
import com.xshe.quantum.model.PlaylistEntry
import com.xshe.quantum.viewmodel.QuantumViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.*
import top.yukonga.miuix.kmp.theme.MiuixTheme
import androidx.compose.material3.LinearProgressIndicator

// ─────────────────────────────────────────────
// Breakpoint for adaptive layout
// ─────────────────────────────────────────────
private val DESKTOP_BREAKPOINT = 840.dp

/** 当前主题是否为暗色（按 background 亮度判定，与具体 dark 判定来源解耦）。 */
private val isDarkColors: Boolean
    @Composable get() = MiuixTheme.colorScheme.background.luminance() < 0.5f

/**
 * 顶栏 / 播放条等「贯穿整屏的 bar」应使用的背景色。
 *
 * Miuix 暗色主题里 `surface` 是纯黑 (#000000)，而内容区背景是 `#242424`。
 * 直接用 surface 会让顶栏和底部播放条变成两条刺眼的纯黑带，在大屏横屏下尤其像
 * 丑陋的黑边框。改为在暗色下用「背景色 + 少量白」抬升出一个比内容区略亮的表面
 * （类 Material 3 elevation tint），既有层次又不割裂。亮色下 surface(#F7F7F7)
 * 本就比白背景略深、观感良好，保持原样。
 */
private val barSurfaceColor: Color
    @Composable get() = if (isDarkColors) {
        Color.White.copy(alpha = 0.06f).compositeOver(MiuixTheme.colorScheme.background)
    } else {
        MiuixTheme.colorScheme.surface
    }

/** 在组件底部画一条 1px 分隔线（替代重色块 / 阴影，用于暗色下的 bar 边界）。 */
private fun Modifier.drawBottomHairline(): Modifier = composed {
    val lineColor = MiuixTheme.colorScheme.outline.copy(alpha = 0.4f)
    drawBehind {
        val h = 1.dp.toPx()
        drawRect(
            color = lineColor,
            topLeft = androidx.compose.ui.geometry.Offset(0f, size.height - h),
            size = androidx.compose.ui.geometry.Size(size.width, h)
        )
    }
}

/** Web/Desktop 平台（非 Android）才需要拦截 Enter 发送消息。*/
private val isWebOrDesktop: Boolean get() = !getPlatform().name.startsWith("Android")

/**
 * 为聊天输入框添加键盘快捷键：
 *  - Enter（无修饰键）→ 触发 onSend
 *  - Ctrl+Enter 或 Ctrl+N → 插入换行
 * 仅在 Web / Desktop 生效；Android 物理键盘 Enter 行为不变。
 */
private fun Modifier.chatKeyEvents(
    inputMessage: () -> String,
    onInputChange: (String) -> Unit,
    onSend: () -> Unit
): Modifier = if (!isWebOrDesktop) this else this.onPreviewKeyEvent { event ->
    if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
    when {
        event.key == Key.Enter && !event.isCtrlPressed -> {
            if (inputMessage().isNotBlank()) onSend()
            true
        }
        (event.key == Key.Enter || event.key == Key.N) && event.isCtrlPressed -> {
            onInputChange(inputMessage() + "\n")
            true
        }
        else -> false
    }
}

// ─────────────────────────────────────────────
// ChatMessageBubble (common)
//  - 形状/配色与 Android ChatView 一致
//  - 自己右对齐主色、他人左对齐 surfaceVariant
//  - 入场动画：弹性缩放 + 滑入（与 Android 同步）
//  - 桌面端：hover 高亮 + 点击用户名 @-mention
//  - 移动端 hover/clickableUsername 传 null 即可禁用
// ─────────────────────────────────────────────

@Composable
fun ChatMessageBubble(
    msg: String,
    currentUserName: String,
    modifier: Modifier = Modifier,
    maxBubbleWidth: Dp = 320.dp,
    bubblePadding: Dp = 10.dp,
    onMentionUser: ((String) -> Unit)? = null,
    onPlayVoice: ((String) -> Unit)? = null,
    playingVoiceId: String? = null,
) {
    val isMe = msg.startsWith("$currentUserName:")
    val sender = msg.substringBefore(":", "未知用户")
    val content = if (msg.contains(":")) msg.substringAfter(":") else msg
    val voiceInfo = remember(content) { parseVoiceMessage(content) }

    // 入场动画：与 Android 端一致（弹性缩放 + 横向滑入）
    val animatedProgress = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        animatedProgress.animateTo(
            targetValue = 1f,
            animationSpec = spring(
                dampingRatio = Spring.DampingRatioMediumBouncy,
                stiffness = Spring.StiffnessMedium
            )
        )
    }

    val interactionSource = remember { MutableInteractionSource() }
    val isHovered by interactionSource.collectIsHoveredAsState()

    val baseColor = if (isMe) MiuixTheme.colorScheme.primary
    else MiuixTheme.colorScheme.surfaceVariant
    val contentColor = if (isMe) MiuixTheme.colorScheme.onPrimary
    else MiuixTheme.colorScheme.onSurfaceContainer
    val bubbleShape = RoundedCornerShape(
        topStart = 12.dp, topEnd = 12.dp,
        bottomStart = if (isMe) 12.dp else 2.dp,
        bottomEnd = if (isMe) 2.dp else 12.dp
    )

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp)
            .graphicsLayer {
                alpha = animatedProgress.value
                val offsetX = if (isMe) 30f else -30f
                translationX = offsetX * (1 - animatedProgress.value)
                scaleX = 0.8f + (0.2f * animatedProgress.value)
                scaleY = 0.8f + (0.2f * animatedProgress.value)
            },
        horizontalArrangement = if (isMe) Arrangement.End else Arrangement.Start
    ) {
        val borderColor = if (!isMe && isHovered)
            MiuixTheme.colorScheme.primary.copy(alpha = 0.4f)
        else Color.Transparent

        Surface(
            modifier = Modifier
                .widthIn(max = maxBubbleWidth)
                .hoverable(interactionSource = interactionSource)
                .border(width = 1.dp, color = borderColor, shape = bubbleShape),
            color = baseColor,
            shape = bubbleShape
        ) {
            Column(modifier = Modifier.padding(bubblePadding)) {
                if (!isMe) {
                    Text(
                        text = sender,
                        style = MiuixTheme.textStyles.body2.copy(
                            fontWeight = FontWeight.Bold, fontSize = 11.sp
                        ),
                        color = MiuixTheme.colorScheme.primary,
                        modifier = if (onMentionUser != null) {
                            Modifier.clickable { onMentionUser(sender) }
                        } else Modifier
                    )
                    Spacer(Modifier.height(3.dp))
                }
                if (voiceInfo != null) {
                    VoiceMessageBubble(
                        voiceId = voiceInfo.voiceId,
                        durationMs = voiceInfo.durationMs,
                        isPlaying = playingVoiceId == voiceInfo.voiceId,
                        contentColor = contentColor,
                        onPlay = { onPlayVoice?.invoke(voiceInfo.voiceId) }
                    )
                } else {
                    Text(
                        text = content,
                        color = contentColor,
                        style = MiuixTheme.textStyles.body2
                    )
                }
            }
        }
    }
}

// ─────────────────────────────────────────────
// VoiceMessageBubble
//  - 宽度按语音时长比例缩放（80dp ~ 240dp，对应 0 ~ 30s）
//  - 点击播放/停止，播放时图标变更并有脉动动画
// ─────────────────────────────────────────────

@Composable
private fun VoiceMessageBubble(
    voiceId: String,
    durationMs: Int,
    isPlaying: Boolean,
    contentColor: Color,
    onPlay: () -> Unit
) {
    val durationSec = durationMs / 1000f
    // 80dp + 最多 160dp，按 0~30s 线性插值
    val barWidth = (80 + (durationSec / 30f).coerceIn(0f, 1f) * 160).dp
    val durationLabel = when {
        durationMs < 1000 -> "<1\""
        else -> "${(durationMs / 1000)}″"
    }

    val pulseAnim = remember { Animatable(1f) }
    LaunchedEffect(isPlaying) {
        if (isPlaying) {
            pulseAnim.animateTo(1f)
            while (true) {
                pulseAnim.animateTo(0.85f, spring(Spring.DampingRatioMediumBouncy, Spring.StiffnessLow))
                pulseAnim.animateTo(1f, spring(Spring.DampingRatioMediumBouncy, Spring.StiffnessLow))
            }
        } else {
            pulseAnim.animateTo(1f)
        }
    }

    Row(
        modifier = Modifier
            .width(barWidth)
            .clickable(onClick = onPlay)
            .graphicsLayer { scaleX = pulseAnim.value; scaleY = pulseAnim.value },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Icon(
            imageVector = if (isPlaying) MiuixIcons.Pause else MiuixIcons.Play,
            contentDescription = if (isPlaying) "停止" else "播放",
            tint = contentColor,
            modifier = Modifier.size(20.dp)
        )
        // 波形示意线段（3条高度不同的竖线）
        Row(
            modifier = Modifier.weight(1f),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val heights = listOf(8, 14, 10, 18, 12, 16, 8)
            heights.forEach { h ->
                Box(
                    Modifier
                        .width(2.dp)
                        .height(h.dp)
                        .background(contentColor.copy(alpha = if (isPlaying) 0.9f else 0.55f), RoundedCornerShape(1.dp))
                )
            }
        }
        Text(
            text = durationLabel,
            color = contentColor.copy(alpha = 0.75f),
            style = MiuixTheme.textStyles.body2.copy(fontSize = 11.sp)
        )
    }
}

// ─────────────────────────────────────────────
// FirstComposeView - Onboarding
// ─────────────────────────────────────────────

@Composable
fun FirstComposeView(
    modifier: Modifier,
    onConfirm: (String) -> Unit
) {
    var name by remember { mutableStateOf("") }

    Column(
        modifier = modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        TextField(
            value = name,
            onValueChange = { name = it },
            label = "来个名头",
            modifier = Modifier.fillMaxWidth().padding(bottom = 24.dp),
        )

        Button(
            onClick = { onConfirm(name) },
            modifier = Modifier.fillMaxWidth().padding(5.dp),
            enabled = name.isNotBlank()
        ) {
            Text("确认", fontSize = 16.sp)
        }
    }
}

// ─────────────────────────────────────────────
// MainComposeView - Adaptive layout
// ─────────────────────────────────────────────

@Composable
fun MainComposeView(
    modifier: Modifier,
    viewModel: QuantumViewModel
) {
    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        if (maxWidth >= DESKTOP_BREAKPOINT) {
            DesktopLayout(viewModel)
        } else {
            MobileLayout(viewModel)
        }
    }
}

// ─────────────────────────────────────────────
// Desktop Layout - Side panel + content area
// ─────────────────────────────────────────────

@Composable
private fun DesktopLayout(viewModel: QuantumViewModel) {
    Row(modifier = Modifier.fillMaxSize()) {
        // Left sidebar - Room management (always visible)
        DesktopSidebar(
            viewModel = viewModel,
            modifier = Modifier.width(320.dp).fillMaxHeight()
        )

        // Vertical divider
        Box(
            modifier = Modifier
                .width(1.dp)
                .fillMaxHeight()
                .background(MiuixTheme.colorScheme.outline.copy(alpha = 0.15f))
        )

        // Main content area
        Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
            // Top bar with connection status
            DesktopTopBar(viewModel)

            // Content: Chat + Music side by side when in room
            if (viewModel.isInRoom) {
                Row(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    // Chat panel
                    DesktopChatPanel(
                        viewModel = viewModel,
                        modifier = Modifier.weight(1f).fillMaxHeight()
                    )

                    // Vertical divider
                    Box(
                        modifier = Modifier
                            .width(1.dp)
                            .fillMaxHeight()
                            .background(MiuixTheme.colorScheme.outline.copy(alpha = 0.3f))
                    )

                    // Music panel
                    DesktopMusicAndLyricsPanel(
                        viewModel = viewModel,
                        modifier = Modifier.weight(1f).fillMaxHeight()
                    )
                }

                // Player control bar at bottom
                PlayerControlBar(viewModel)
            } else {
                // Not in room - show placeholder
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(
                            imageVector = MiuixIcons.Music,
                            contentDescription = null,
                            modifier = Modifier.size(64.dp),
                            tint = MiuixTheme.colorScheme.outline.copy(alpha = 0.4f)
                        )
                        Spacer(Modifier.height(16.dp))
                        Text(
                            text = "加入一个房间开始听歌",
                            style = MiuixTheme.textStyles.body1,
                            color = MiuixTheme.colorScheme.outline
                        )
                    }
                }
            }
        }
    }
}

// ─────────────────────────────────────────────
// Desktop Sidebar
// ─────────────────────────────────────────────

@Composable
private fun DesktopSidebar(
    viewModel: QuantumViewModel,
    modifier: Modifier
) {
    var showPlusRoomDialog by remember { mutableStateOf(false) }
    var showPasswordDialog by remember { mutableStateOf(false) }
    var pendingRoomName by remember { mutableStateOf("") }
    var showHostDropdown by remember { mutableStateOf(false) }
    var showEditNameDialog by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(viewModel.savedHost) {
        if (viewModel.savedHost.isNotBlank()) viewModel.refreshRooms()
    }

    LaunchedEffect(Unit) {
        viewModel.checkVersion(254)
    }

    if (showPlusRoomDialog) {
        PlusRoomDialog(
            onDismissRequest = { showPlusRoomDialog = false },
            isRoomNameTaken = viewModel::roomNameExists,
            onConfirmation = { name, maxNumber, cancelTime, password ->
                if (viewModel.createRoom(name, maxNumber, cancelTime, password)) {
                    showPlusRoomDialog = false
                }
            }
        )
    }

    if (showPasswordDialog && pendingRoomName.isNotBlank()) {
        RoomPasswordDialog(
            roomName = pendingRoomName,
            onDismissRequest = { showPasswordDialog = false; pendingRoomName = "" },
            onConfirmation = { name, password ->
                showPasswordDialog = false
                viewModel.enterRoom(name, password)
                pendingRoomName = ""
            }
        )
    }

    if (showEditNameDialog) {
        EditNameDialog(
            currentName = viewModel.userName,
            onDismissRequest = { showEditNameDialog = false },
            onConfirmation = { newName ->
                showEditNameDialog = false
                viewModel.saveUserName(newName)
            }
        )
    }

    Column(
        modifier = modifier
            .background(MiuixTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f))
            .padding(12.dp)
    ) {
        // Header
        Text(
            text = "Hi, ${viewModel.userName}",
            style = MiuixTheme.textStyles.body1.copy(fontWeight = FontWeight.ExtraBold),
            modifier = Modifier
                .padding(bottom = 12.dp, start = 4.dp)
                .clickable {
                    if (viewModel.isInRoom) {
                        scope.launch { viewModel.toast("修改名头需先退出房间") }
                    } else {
                        showEditNameDialog = true
                    }
                }
        )

        // Version update
        if (viewModel.updateVersionName.isNotBlank()) {
            val uriHandler = LocalUriHandler.current
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 8.dp)
                    .clickable { uriHandler.openUri(viewModel.updateUrl) },
                cornerRadius = 10.dp,
                colors = CardDefaults.defaultColors(
                    color = MiuixTheme.colorScheme.primaryContainer
                )
            ) {
                Row(
                    modifier = Modifier.padding(12.dp).fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = MiuixIcons.Update,
                        contentDescription = null,
                        tint = MiuixTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = "新版本(${viewModel.updateVersionName})",
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.primary,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }

        // Host connection
        Column(modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                TextField(
                    value = viewModel.hostName,
                    onValueChange = { viewModel.setHostNameInput(it) },
                    label = "主机地址",
                    modifier = Modifier.weight(1f),
                )

                Box {
                    IconButton(onClick = { showHostDropdown = !showHostDropdown }, modifier = Modifier.size(36.dp)) {
                        Icon(MiuixIcons.ExpandMore, "历史", tint = MiuixTheme.colorScheme.onSurface)
                    }

                    DropdownMenu(
                        expanded = showHostDropdown,
                        onDismissRequest = { showHostDropdown = false },
                        containerColor = MiuixTheme.colorScheme.surface,
                    ) {
                        LaunchedEffect(showHostDropdown) {
                            if (showHostDropdown) viewModel.checkOfficialServerReachability()
                        }
                        DropdownMenuItem(
                            text = {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    val dotColor = when (viewModel.officialServerStatus) {
                                        QuantumViewModel.OfficialServerStatus.UNKNOWN -> Color.Gray
                                        QuantumViewModel.OfficialServerStatus.CHECKING -> Color(0xFFFFC107)
                                        QuantumViewModel.OfficialServerStatus.REACHABLE -> Color(0xFF4CAF50)
                                        QuantumViewModel.OfficialServerStatus.UNREACHABLE -> Color(0xFFF44336)
                                    }
                                    Box(Modifier.size(8.dp).background(dotColor, CircleShape))
                                    Text("Quantum-Official")
                                }
                            },
                            onClick = { showHostDropdown = false; viewModel.connectOfficial() },
                            colors = MenuDefaults.itemColors(textColor = MiuixTheme.colorScheme.onSurface),
                        )
                        if (viewModel.hostHistory.isNotEmpty()) {
                            HorizontalDivider(color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.15f))
                            viewModel.hostHistory.forEach { host ->
                                DropdownMenuItem(
                                    text = { Text(host, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                    onClick = { showHostDropdown = false; viewModel.setHostNameInput(host); viewModel.connect(host) },
                                    colors = MenuDefaults.itemColors(textColor = MiuixTheme.colorScheme.onSurface),
                                )
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(6.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Button(
                    onClick = { viewModel.connect(viewModel.hostName) },
                    modifier = Modifier.weight(1f)
                ) { Text("连接") }
                IconButton(onClick = { showPlusRoomDialog = true }, modifier = Modifier.size(36.dp)) {
                    Icon(MiuixIcons.Add, "添加房间", tint = MiuixTheme.colorScheme.primary)
                }
                IconButton(onClick = { viewModel.refreshRooms() }, modifier = Modifier.size(36.dp)) {
                    Icon(MiuixIcons.Refresh, "刷新", tint = MiuixTheme.colorScheme.secondary)
                }
            }
        }

        // Connection status
        if (viewModel.isInRoom) {
            ConnectionStatusChip(viewModel)
            Spacer(Modifier.height(8.dp))
        }

        // Room list
        if (viewModel.roomList.isEmpty() && viewModel.savedHost.isNotBlank()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("暂无房间", style = MiuixTheme.textStyles.body2, color = MiuixTheme.colorScheme.outline)
            }
        } else {
            LazyColumn(modifier = Modifier.weight(1f)) {
                items(items = viewModel.roomList, key = { it.itemHost }) { item ->
                    ConnectListItem(
                        listItem = item,
                        onSelectClick = {
                            if (viewModel.isCanSelected && !item.isSelected) {
                                pendingRoomName = item.itemHost
                                showPasswordDialog = true
                            } else if (!viewModel.isCanSelected && item.isSelected) {
                                viewModel.exitRoom()
                            }
                        }
                    )
                }
            }
        }
    }
}

// ─────────────────────────────────────────────
// Connection Status Chip
// ─────────────────────────────────────────────

@Composable
private fun ConnectionStatusChip(viewModel: QuantumViewModel) {
    val state = viewModel.sseConnectionState
    if (state == SseConnectionState.CONNECTING) return
    val (text, color) = when (state) {
        SseConnectionState.CONNECTED -> "已同步" to Color(0xFF4CAF50)
        SseConnectionState.RECONNECTING -> "重连中..." to Color(0xFFFF9800)
        SseConnectionState.DISCONNECTED -> "未连接" to Color.Gray
        SseConnectionState.CONNECTING -> "" to Color.Transparent
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(color.copy(alpha = 0.1f), RoundedCornerShape(8.dp))
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Box(Modifier.size(8.dp).background(color, CircleShape))
        Text(text, style = MiuixTheme.textStyles.body2, color = color)
    }
}

// ─────────────────────────────────────────────
// Desktop Top Bar
// ─────────────────────────────────────────────

@Composable
private fun DesktopTopBar(viewModel: QuantumViewModel) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
            .background(barSurfaceColor)
            .drawBottomHairline()
            .padding(horizontal = 16.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxSize(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = if (viewModel.isInRoom) {
                    "${viewModel.roomName}  (${viewModel.roomNumbers.present_number}/${viewModel.roomNumbers.max_number})"
                } else "QuantumKMP",
                style = MiuixTheme.textStyles.body1.copy(fontWeight = FontWeight.Bold),
                color = MiuixTheme.colorScheme.onSurface
            )

            if (viewModel.isInRoom && viewModel.sseConnectionState != SseConnectionState.CONNECTING) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val state = viewModel.sseConnectionState
                    val dotColor = when (state) {
                        SseConnectionState.CONNECTED -> Color(0xFF4CAF50)
                        SseConnectionState.RECONNECTING -> Color(0xFFFF9800)
                        SseConnectionState.DISCONNECTED -> Color.Gray
                        SseConnectionState.CONNECTING -> Color.Transparent
                    }
                    Box(Modifier.size(8.dp).background(dotColor, CircleShape))
                    Text(
                        text = when (state) {
                            SseConnectionState.CONNECTED -> "已同步"
                            SseConnectionState.RECONNECTING -> "重连中"
                            SseConnectionState.DISCONNECTED -> "离线"
                            SseConnectionState.CONNECTING -> ""
                        },
                        style = MiuixTheme.textStyles.body2,
                        color = dotColor
                    )
                }
            }
        }
    }
}

// ─────────────────────────────────────────────
// Desktop Chat Panel
// ─────────────────────────────────────────────

@Composable
private fun DesktopChatPanel(
    viewModel: QuantumViewModel,
    modifier: Modifier
) {
    var inputMessage by remember { mutableStateOf("") }
    val userName = viewModel.userName
    val lazyListState = rememberLazyListState()
    val messageCount = viewModel.messageList.size

    LaunchedEffect(messageCount) {
        if (messageCount > 0) lazyListState.animateScrollToItem(0)
    }

    Column(modifier = modifier.padding(horizontal = 12.dp)) {
        // Header
        Text(
            text = "聊天",
            modifier = Modifier.padding(vertical = 8.dp, horizontal = 4.dp),
            style = MiuixTheme.textStyles.body1.copy(fontWeight = FontWeight.Bold),
        )

        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            state = lazyListState,
            verticalArrangement = Arrangement.spacedBy(8.dp),
            reverseLayout = true,
        ) {
            itemsIndexed(
                items = viewModel.messageList.reversed(),
                key = { index, msg -> "${viewModel.messageList.size - 1 - index}-${msg.hashCode()}" }
            ) { _, msg ->
                ChatMessageBubble(
                    msg = msg,
                    currentUserName = userName,
                    maxBubbleWidth = 320.dp,
                    bubblePadding = 10.dp,
                    onMentionUser = { mentioned ->
                        val cur = inputMessage
                        val mention = "@$mentioned "
                        inputMessage = if (cur.isBlank()) mention else "$cur $mention"
                    },
                    onPlayVoice = { viewModel.playVoiceMessage(it) },
                    playingVoiceId = viewModel.playingVoiceId,
                )
            }
        }

        // Input
        Row(
            modifier = Modifier.padding(vertical = 8.dp).fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextField(
                value = inputMessage,
                onValueChange = { inputMessage = it },
                label = "说点什么...",
                useLabelAsPlaceholder = true,
                modifier = Modifier.weight(1f).chatKeyEvents(
                    inputMessage = { inputMessage },
                    onInputChange = { inputMessage = it },
                    onSend = {
                        if (inputMessage.isNotBlank()) {
                            viewModel.sendMessage(inputMessage); inputMessage = ""
                        }
                    }
                )
            )
            Spacer(Modifier.width(8.dp))
            // 麦克风按钮
            VoiceRecordButton(viewModel)
            Spacer(Modifier.width(6.dp))
            IconButton(
                onClick = {
                    if (inputMessage.isNotBlank()) {
                        viewModel.sendMessage(inputMessage)
                        inputMessage = ""
                    }
                },
                modifier = Modifier.background(MiuixTheme.colorScheme.primary, CircleShape)
            ) {
                Icon(MiuixIcons.Send, "发送", tint = MiuixTheme.colorScheme.onPrimary)
            }
        }
    }
}

// ─────────────────────────────────────────────
// Desktop Music Panel
// ─────────────────────────────────────────────

@Composable
private fun DesktopMusicAndLyricsPanel(
    viewModel: QuantumViewModel,
    modifier: Modifier
) {
    var selectedSection by remember { mutableIntStateOf(0) }
    Column(modifier) {
        Row(
            modifier = Modifier.fillMaxWidth().height(44.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            listOf("音乐", "歌词").forEachIndexed { index, label ->
                val selected = selectedSection == index
                val indicatorColor = MiuixTheme.colorScheme.primary
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clickable { selectedSection = index }
                        .drawBehind {
                            if (selected) {
                                drawRect(
                                    color = indicatorColor,
                                    topLeft = androidx.compose.ui.geometry.Offset(0f, size.height - 2.dp.toPx()),
                                    size = androidx.compose.ui.geometry.Size(size.width, 2.dp.toPx())
                                )
                            }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = label,
                        style = MiuixTheme.textStyles.body2,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                        color = if (selected) MiuixTheme.colorScheme.primary
                        else MiuixTheme.colorScheme.onSurface.copy(alpha = 0.65f)
                    )
                }
            }
        }
        HorizontalDivider(color = MiuixTheme.colorScheme.outline.copy(alpha = 0.2f))
        if (selectedSection == 0) {
            DesktopMusicPanel(viewModel, Modifier.weight(1f).fillMaxWidth())
        } else {
            LyricsPanel(viewModel, Modifier.weight(1f).fillMaxWidth())
        }
    }
}

@Composable
private fun DesktopMusicPanel(
    viewModel: QuantumViewModel,
    modifier: Modifier
) {
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val currentDisplayList = viewModel.currentDisplayList()

    LaunchedEffect(viewModel.isExampleMode, viewModel.roomName, viewModel.savedHost) {
        if (viewModel.isExampleMode) {
            if (viewModel.exampleMusicList.isEmpty()) viewModel.loadExampleMusicList(1)
        } else {
            viewModel.loadRoomMusicList()
        }
    }

    LaunchedEffect(listState) {
        snapshotFlow { listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index }
            .collect { lastVisibleIndex ->
                if (lastVisibleIndex == null) return@collect
                if (viewModel.isExampleMode && viewModel.searchQuery.isNotBlank()) {
                    if (!viewModel.searchIsLoading && viewModel.searchHasMore &&
                        lastVisibleIndex >= viewModel.searchResultList.size - 1
                    ) viewModel.loadMoreSearch()
                } else if (viewModel.isExampleMode && viewModel.searchQuery.isBlank()) {
                    if (!viewModel.isLoadingMusic && viewModel.exampleHasMore &&
                        lastVisibleIndex >= viewModel.exampleMusicList.size - 1
                    ) viewModel.loadMoreExample()
                }
            }
    }

    Column(modifier = modifier.padding(horizontal = 12.dp)) {
        // Header with controls
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = if (viewModel.isExampleMode) "模板音乐库" else "房间音乐",
                style = MiuixTheme.textStyles.body1.copy(fontWeight = FontWeight.Bold)
            )

            Row(verticalAlignment = Alignment.CenterVertically) {
                if (!viewModel.isExampleMode) {
                    var isPicking by remember { mutableStateOf(false) }
                    IconButton(
                        onClick = {
                            isPicking = true
                            // Web 要求 input.click() 仍在用户点击的同步调用栈中执行，
                            // UNDISPATCHED 保证协程立即进入 pickFiles() 直到它挂起。
                            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                try {
                                    val files = viewModel.filePicker.pickFiles()
                                    if (files.isNotEmpty()) viewModel.uploadFiles(files)
                                } catch (error: CancellationException) {
                                    throw error
                                } catch (error: Throwable) {
                                    viewModel.toast("无法打开文件选择器: ${error.message ?: "未知错误"}")
                                } finally {
                                    isPicking = false
                                }
                            }
                        },
                        enabled = !isPicking && !viewModel.isUploading,
                        modifier = Modifier.size(32.dp)
                    ) {
                        Icon(MiuixIcons.Add, "上传", tint = MiuixTheme.colorScheme.primary)
                    }
                }

                Row(
                    modifier = Modifier.combinedClickable(
                        onClick = { viewModel.toggleExampleMode(!viewModel.isExampleMode) },
                        indication = LocalIndication.current,
                        interactionSource = remember { MutableInteractionSource() }
                    ),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("模板", style = MiuixTheme.textStyles.body2, modifier = Modifier.padding(end = 4.dp))
                    Switch(
                        checked = viewModel.isExampleMode,
                        onCheckedChange = { viewModel.toggleExampleMode(it) },
                        modifier = Modifier.scale(0.85f)
                    )
                }
            }
        }

        // Upload progress
        if (viewModel.isUploading) {
            Card(
                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                cornerRadius = 8.dp,
                colors = CardDefaults.defaultColors(color = MiuixTheme.colorScheme.surfaceVariant)
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(
                        text = "正在上传: ${viewModel.uploadFileName}",
                        style = MiuixTheme.textStyles.body2,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.height(6.dp))
                    LinearProgressIndicator(progress = { viewModel.uploadProgress }, modifier = Modifier.fillMaxWidth())
                }
            }
        }

        // Search (example mode)
        if (viewModel.isExampleMode) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = {
                    scope.launch {
                        viewModel.clearExampleMusicCache()
                        viewModel.loadExampleMusicList(1)
                    }
                }, modifier = Modifier.size(32.dp)) {
                    Icon(MiuixIcons.Refresh, "刷新")
                }
                TextField(
                    value = viewModel.searchQuery,
                    onValueChange = { viewModel.updateSearchQuery(it) },
                    label = "搜索...",
                    useLabelAsPlaceholder = true,
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                )
            }
        }

        // Music list
        LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth(), state = listState) {
            items(items = currentDisplayList, key = { it }) { fileName ->
                MusicItem(
                    fileName = fileName,
                    coverUrl = viewModel.getCoverUrl(fileName),
                    isThisTrack = viewModel.currentPlayingTrack == fileName,
                    isPlaying = viewModel.isPlaying,
                    isInPlaylist = viewModel.isInPlaylist(fileName, viewModel.isExampleMode),
                    onPlayClick = { viewModel.playTrack(fileName, viewModel.isExampleMode) },
                    onPlayNext = { viewModel.playNextLater(fileName, viewModel.isExampleMode) },
                    onAddToPlaylist = { viewModel.addToPlaylist(fileName, viewModel.isExampleMode) },
                    onRemoveFromPlaylist = {
                        viewModel.removeFromPlaylist(PlaylistEntry(fileName, viewModel.isExampleMode))
                    }
                )
            }

            if (viewModel.isExampleMode && viewModel.searchQuery.isNotBlank() && viewModel.searchHasMore) {
                item(key = "search_load_more") {
                    LoadMoreItem(isLoading = viewModel.searchIsLoading, onLoadMore = { viewModel.loadMoreSearch() })
                }
            } else if (viewModel.isExampleMode && viewModel.searchQuery.isBlank() && viewModel.exampleHasMore) {
                item(key = "load_more") {
                    LoadMoreItem(isLoading = viewModel.isLoadingMusic, onLoadMore = { viewModel.loadMoreExample() })
                }
            }
        }
    }
}

// ─────────────────────────────────────────────
// Mobile Layout - Tab-based navigation
// ─────────────────────────────────────────────

@Composable
private fun MobileLayout(viewModel: QuantumViewModel) {
    val savedHost = viewModel.savedHost
    val roomNumbers = viewModel.roomNumbers
    val isCanSelected = viewModel.isCanSelected
    val roomName = viewModel.roomName
    var showEditNameDialog by remember { mutableStateOf(false) }

    if (showEditNameDialog) {
        EditNameDialog(
            currentName = viewModel.userName,
            onDismissRequest = { showEditNameDialog = false },
            onConfirmation = { newName ->
                showEditNameDialog = false
                viewModel.saveUserName(newName)
            }
        )
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        bottomBar = {
            key(isCanSelected) {
                NavigationBar {
                    NavigationBarItem(
                        selected = viewModel.selectedTab == 0,
                        onClick = { viewModel.selectTab(0) },
                        icon = MiuixIcons.Store,
                        label = "主机"
                    )
                    NavigationBarItem(
                        selected = viewModel.selectedTab == 1,
                        onClick = { viewModel.selectTab(1) },
                        icon = MiuixIcons.Messages,
                        label = "聊天",
                        enabled = !isCanSelected
                    )
                    NavigationBarItem(
                        selected = viewModel.selectedTab == 2,
                        onClick = { viewModel.selectTab(2) },
                        icon = MiuixIcons.Music,
                        label = "音乐",
                        enabled = !isCanSelected
                    )
                    NavigationBarItem(
                        selected = viewModel.selectedTab == 3,
                        onClick = { viewModel.selectTab(3) },
                        icon = MiuixIcons.Notes,
                        label = "歌词",
                        enabled = !isCanSelected
                    )
                }
            }
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .padding(bottom = innerPadding.calculateBottomPadding())
                .fillMaxSize()
        ) {
            // Top bar
            Box(
                modifier = Modifier.fillMaxWidth().background(barSurfaceColor)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = if (viewModel.selectedTab == 0) "Hi, ${viewModel.userName}" else {
                            if (roomName.isBlank()) "未连接"
                            else "$roomName(${roomNumbers.present_number}/${roomNumbers.max_number})"
                        },
                        style = MiuixTheme.textStyles.body1.copy(fontWeight = FontWeight.ExtraBold),
                        color = MiuixTheme.colorScheme.onSurface,
                        modifier = if (viewModel.selectedTab == 0)
                            Modifier.clickable {
                                if (viewModel.isInRoom) {
                                    viewModel.toast("修改名头需先退出房间")
                                } else {
                                    showEditNameDialog = true
                                }
                            }
                        else Modifier
                    )

                    // Connection status indicator
                    if (viewModel.isInRoom && viewModel.sseConnectionState != SseConnectionState.CONNECTING) {
                        val state = viewModel.sseConnectionState
                        val dotColor = when (state) {
                            SseConnectionState.CONNECTED -> Color(0xFF4CAF50)
                            SseConnectionState.RECONNECTING -> Color(0xFFFF9800)
                            SseConnectionState.DISCONNECTED -> Color.Gray
                            SseConnectionState.CONNECTING -> Color.Transparent
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Box(Modifier.size(6.dp).background(dotColor, CircleShape))
                            Text(
                                text = when (state) {
                                    SseConnectionState.CONNECTED -> "同步"
                                    SseConnectionState.RECONNECTING -> "重连"
                                    SseConnectionState.DISCONNECTED -> "离线"
                                    SseConnectionState.CONNECTING -> ""
                                },
                                style = MiuixTheme.textStyles.body2.copy(fontSize = 11.sp),
                                color = dotColor
                            )
                        }
                    }
                }
            }

            key(savedHost) {
                AnimatedContent(
                    targetState = viewModel.selectedTab,
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    transitionSpec = {
                        val direction = if (targetState > initialState) 1 else -1
                        (slideInHorizontally(
                            animationSpec = spring(
                                dampingRatio = Spring.DampingRatioMediumBouncy,
                                stiffness = Spring.StiffnessLow
                            ),
                            initialOffsetX = { fullWidth -> direction * fullWidth / 3 }
                        ) + fadeIn(animationSpec = tween(200, delayMillis = 30)))
                            .togetherWith(
                                slideOutHorizontally(
                                    animationSpec = tween(180, easing = FastOutSlowInEasing),
                                    targetOffsetX = { fullWidth -> -direction * fullWidth / 3 }
                                ) + fadeOut(animationSpec = tween(120))
                            )
                    },
                    label = "TabAnimation"
                ) { targetTab ->
                    when (targetTab) {
                        0 -> HostList(viewModel)
                        1 -> ChatView(viewModel)
                        2 -> MusicView(viewModel)
                        3 -> LyricsView(viewModel)
                    }
                }
            }
        }
    }
}

// ─────────────────────────────────────────────
// Lyrics - synced scrolling view
// ─────────────────────────────────────────────

@Composable
private fun LyricsView(viewModel: QuantumViewModel) {
    Column(Modifier.fillMaxSize()) {
        LyricsPanel(viewModel, Modifier.weight(1f).fillMaxWidth())
        PlayerControlBar(viewModel)
    }
}

@Composable
private fun LyricsPanel(
    viewModel: QuantumViewModel,
    modifier: Modifier = Modifier
) {
    val player = viewModel.audioPlayer
    val lines = viewModel.lyricLines
    val track = viewModel.currentPlayingTrack
    val listState = rememberLazyListState()
    var positionMs by remember(track, player) {
        mutableIntStateOf(player?.currentPosition ?: 0)
    }

    LaunchedEffect(track, player) {
        while (isActive) {
            positionMs = player?.currentPosition ?: 0
            delay(if (viewModel.isPlaying) 120 else 400)
        }
    }

    val activeIndex = remember(lines, positionMs) {
        activeLyricIndex(lines, positionMs)
    }
    LaunchedEffect(activeIndex, lines) {
        if (activeIndex >= 0 && activeIndex < lines.size) {
            // Keep two preceding lyric rows visible so the active row stays at the third row.
            listState.animateScrollToItem((activeIndex - 2).coerceAtLeast(0))
        }
    }

    Column(modifier = modifier.padding(horizontal = 20.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            PlayerArtwork(
                coverUrl = viewModel.getCurrentCoverUrl(),
                isPlaying = viewModel.isPlaying,
                modifier = Modifier.size(72.dp)
            )
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = if (track.isBlank()) "未选择曲目" else track,
                    style = MiuixTheme.textStyles.body1.copy(fontWeight = FontWeight.ExtraBold),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                if (viewModel.lyricsSource.isNotBlank()) {
                    Spacer(Modifier.height(3.dp))
                    Text(
                        text = viewModel.lyricsSource,
                        style = MiuixTheme.textStyles.body2.copy(fontSize = 11.sp),
                        color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        when {
            viewModel.isLyricsLoading -> Box(
                modifier = Modifier.fillMaxWidth().weight(1f),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator(modifier = Modifier.size(28.dp))
            }

            lines.isEmpty() -> Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .clickable(enabled = track.isNotBlank()) { viewModel.retryLyrics() },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = viewModel.lyricsMessage,
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.55f)
                )
            }

            else -> LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f),
                state = listState,
                // The scroll target already keeps two preceding rows visible. Extra top
                // padding would push the active lyric below its intended third-row slot.
                contentPadding = PaddingValues(bottom = 72.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                itemsIndexed(
                    items = lines,
                    key = { index, line -> "${line.timeMs ?: -1}-$index" }
                ) { index, line ->
                    val isActive = index == activeIndex
                    val focusProgress by animateFloatAsState(
                        targetValue = if (isActive) 1f else 0f,
                        animationSpec = spring(
                            dampingRatio = Spring.DampingRatioNoBouncy,
                            stiffness = Spring.StiffnessMediumLow
                        ),
                        label = "lyricFocus"
                    )
                    val rowColor by animateColorAsState(
                        targetValue = if (isActive) {
                            MiuixTheme.colorScheme.primary.copy(alpha = 0.09f)
                        } else {
                            Color.Transparent
                        },
                        animationSpec = tween(220),
                        label = "lyricBackground"
                    )
                    val primaryColor by animateColorAsState(
                        targetValue = if (isActive) MiuixTheme.colorScheme.primary
                        else MiuixTheme.colorScheme.onSurface.copy(alpha = 0.68f),
                        animationSpec = tween(220),
                        label = "lyricPrimaryColor"
                    )
                    val secondaryColor by animateColorAsState(
                        targetValue = if (isActive) {
                            MiuixTheme.colorScheme.onSurface.copy(alpha = 0.82f)
                        } else {
                            MiuixTheme.colorScheme.onSurface.copy(alpha = 0.48f)
                        },
                        animationSpec = tween(220),
                        label = "lyricTranslationColor"
                    )
                    val timeColor by animateColorAsState(
                        targetValue = if (isActive) MiuixTheme.colorScheme.primary.copy(alpha = 0.9f)
                        else MiuixTheme.colorScheme.onSurface.copy(alpha = 0.38f),
                        animationSpec = tween(220),
                        label = "lyricTimeColor"
                    )

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(6.dp))
                            .background(rowColor)
                            .clickable(enabled = line.timeMs != null) {
                                line.timeMs?.let(viewModel::seekTo)
                            }
                            .animateContentSize(
                                animationSpec = spring(
                                    dampingRatio = Spring.DampingRatioNoBouncy,
                                    stiffness = Spring.StiffnessMediumLow
                                )
                            )
                            .padding(horizontal = 8.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .graphicsLayer {
                                    alpha = 0.78f + focusProgress * 0.22f
                                    translationX = focusProgress * 4.dp.toPx()
                                    scaleX = 0.985f + focusProgress * 0.015f
                                    scaleY = 0.985f + focusProgress * 0.015f
                                    transformOrigin = TransformOrigin(0f, 0.5f)
                                }
                        ) {
                            Text(
                                text = line.text,
                                style = MiuixTheme.textStyles.body1.copy(
                                    fontSize = (16f + focusProgress * 2f).sp,
                                    fontWeight = if (isActive) FontWeight.ExtraBold else FontWeight.Medium,
                                    lineHeight = (23f + focusProgress).sp
                                ),
                                color = primaryColor
                            )
                            line.translation?.takeIf(String::isNotBlank)?.let { translation ->
                                Spacer(Modifier.height(3.dp))
                                Text(
                                    text = translation,
                                    style = MiuixTheme.textStyles.body2.copy(
                                        fontSize = (13f + focusProgress).sp,
                                        lineHeight = (19f + focusProgress).sp
                                    ),
                                    color = secondaryColor
                                )
                            }
                        }

                        line.timeMs?.let { timeMs ->
                            Spacer(Modifier.width(12.dp))
                            Text(
                                text = formatTime(timeMs),
                                modifier = Modifier.width(44.dp),
                                style = MiuixTheme.textStyles.body2.copy(
                                    fontSize = 11.sp,
                                    fontWeight = if (isActive) FontWeight.Bold else FontWeight.Normal
                                ),
                                color = timeColor,
                                textAlign = TextAlign.End,
                                maxLines = 1
                            )
                        }
                    }
                }
                item(key = "lyrics-bottom-scroll-space") {
                    // Let the final lyric rows reach the same third-row anchor position.
                    Spacer(Modifier.fillParentMaxHeight(0.72f))
                }
            }
        }
    }
}

// ─────────────────────────────────────────────
// HostList - Server & room management (mobile)
// ─────────────────────────────────────────────

@Composable
fun HostList(viewModel: QuantumViewModel) {
    var showPlusRoomDialog by remember { mutableStateOf(false) }
    var showPasswordDialog by remember { mutableStateOf(false) }
    var pendingRoomName by remember { mutableStateOf("") }
    var showHostDropdown by remember { mutableStateOf(false) }
    var showEditNameDialog by remember { mutableStateOf(false) }
    val uriHandler = LocalUriHandler.current

    LaunchedEffect(viewModel.savedHost) {
        if (viewModel.savedHost.isNotBlank()) {
            viewModel.refreshRooms()
        }
    }

    LaunchedEffect(Unit) {
        viewModel.checkVersion(254)
    }

    if (showPlusRoomDialog) {
        PlusRoomDialog(
            onDismissRequest = { showPlusRoomDialog = false },
            isRoomNameTaken = viewModel::roomNameExists,
            onConfirmation = { name, maxNumber, cancelTime, password ->
                if (viewModel.createRoom(name, maxNumber, cancelTime, password)) {
                    showPlusRoomDialog = false
                }
            }
        )
    }

    if (showPasswordDialog && pendingRoomName.isNotBlank()) {
        RoomPasswordDialog(
            roomName = pendingRoomName,
            onDismissRequest = {
                showPasswordDialog = false
                pendingRoomName = ""
            },
            onConfirmation = { name, password ->
                showPasswordDialog = false
                viewModel.enterRoom(name, password)
                pendingRoomName = ""
            }
        )
    }

    if (showEditNameDialog) {
        EditNameDialog(
            currentName = viewModel.userName,
            onDismissRequest = { showEditNameDialog = false },
            onConfirmation = { newName ->
                showEditNameDialog = false
                viewModel.saveUserName(newName)
            }
        )
    }

    Column {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, top = 15.dp, bottom = 0.dp, end = 12.dp)
                .height(IntrinsicSize.Min),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Column(
                modifier = Modifier.fillMaxHeight(),
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                IconButton(
                    onClick = { showPlusRoomDialog = true },
                    modifier = Modifier.size(24.dp).weight(1f)
                ) {
                    Icon(
                        imageVector = MiuixIcons.Add,
                        contentDescription = "添加",
                        tint = MiuixTheme.colorScheme.primary
                    )
                }
                IconButton(
                    onClick = { viewModel.refreshRooms() },
                    modifier = Modifier.size(24.dp).weight(1f)
                ) {
                    Icon(
                        imageVector = MiuixIcons.Refresh,
                        contentDescription = "刷新",
                        tint = MiuixTheme.colorScheme.secondary
                    )
                }
            }

            Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                TextField(
                    value = viewModel.hostName,
                    onValueChange = { viewModel.setHostNameInput(it) },
                    label = "主机地址",
                    modifier = Modifier.fillMaxSize(),
                )

                DropdownMenu(
                    expanded = showHostDropdown,
                    onDismissRequest = { showHostDropdown = false },
                    containerColor = MiuixTheme.colorScheme.surface,
                ) {
                    LaunchedEffect(showHostDropdown) {
                        if (showHostDropdown) {
                            viewModel.checkOfficialServerReachability()
                        }
                    }

                    DropdownMenuItem(
                        text = {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                val dotColor = when (viewModel.officialServerStatus) {
                                    QuantumViewModel.OfficialServerStatus.UNKNOWN -> Color.Gray
                                    QuantumViewModel.OfficialServerStatus.CHECKING -> Color(0xFFFFC107)
                                    QuantumViewModel.OfficialServerStatus.REACHABLE -> Color(0xFF4CAF50)
                                    QuantumViewModel.OfficialServerStatus.UNREACHABLE -> Color(0xFFF44336)
                                }
                                Box(
                                    modifier = Modifier
                                        .size(8.dp)
                                        .background(dotColor, CircleShape)
                                )
                                Text("Quantum-Official")
                            }
                        },
                        onClick = {
                            showHostDropdown = false
                            viewModel.connectOfficial()
                        },
                        colors = MenuDefaults.itemColors(textColor = MiuixTheme.colorScheme.onSurface),
                    )
                    if (viewModel.hostHistory.isNotEmpty()) {
                        HorizontalDivider(color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.15f))
                        viewModel.hostHistory.forEach { host ->
                            DropdownMenuItem(
                                text = { Text(host) },
                                onClick = {
                                    showHostDropdown = false
                                    viewModel.setHostNameInput(host)
                                    viewModel.connect(host)
                                },
                                colors = MenuDefaults.itemColors(textColor = MiuixTheme.colorScheme.onSurface),
                            )
                        }
                    }
                }
            }

            IconButton(
                onClick = { showHostDropdown = !showHostDropdown },
                modifier = Modifier.fillMaxHeight()
            ) {
                Icon(
                    imageVector = MiuixIcons.ExpandMore,
                    contentDescription = "历史记录",
                    tint = MiuixTheme.colorScheme.onSurface
                )
            }

            Button(
                onClick = { viewModel.connect(viewModel.hostName) },
                modifier = Modifier.fillMaxHeight(),
            ) {
                Text("连接")
            }
        }

        if (viewModel.updateVersionName.isNotBlank()) {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp)
                    .clickable { uriHandler.openUri(viewModel.updateUrl) },
                cornerRadius = 12.dp,
                colors = CardDefaults.defaultColors(
                    color = MiuixTheme.colorScheme.primaryContainer
                )
            ) {
                Row(
                    modifier = Modifier.padding(16.dp).fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = MiuixIcons.Update,
                        contentDescription = null,
                        tint = MiuixTheme.colorScheme.primary
                    )
                    Text(
                        text = "新版本(${viewModel.updateVersionName})",
                        style = MiuixTheme.textStyles.body1,
                        color = MiuixTheme.colorScheme.primary,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }

        if (viewModel.roomList.isEmpty() && viewModel.savedHost.isNotBlank()) {
            Box(
                modifier = Modifier.fillMaxSize().padding(top = 40.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "主机内暂无房间",
                    style = MiuixTheme.textStyles.body1,
                    color = MiuixTheme.colorScheme.outline
                )
            }
        } else {
            LazyColumn(Modifier.padding(horizontal = 17.dp, vertical = 8.dp)) {
                items(
                    items = viewModel.roomList,
                    key = { it.itemHost }
                ) { item ->
                    ConnectListItem(
                        listItem = item,
                        onSelectClick = {
                            if (viewModel.isCanSelected && !item.isSelected) {
                                pendingRoomName = item.itemHost
                                showPasswordDialog = true
                            } else if (!viewModel.isCanSelected && item.isSelected) {
                                viewModel.exitRoom()
                            }
                        }
                    )
                }
            }
        }
    }
}

// ─────────────────────────────────────────────
// ConnectListItem
// ─────────────────────────────────────────────

@Composable
fun ConnectListItem(
    listItem: com.xshe.quantum.model.ListItem,
    onSelectClick: () -> Unit
) {
    val isSelected = listItem.isSelected
    val borderColor = if (isSelected) MiuixTheme.colorScheme.primary
    else MiuixTheme.colorScheme.outline.copy(alpha = 0.3f)

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp, horizontal = 4.dp)
            .border(1.dp, borderColor, RoundedCornerShape(12.dp)),
        cornerRadius = 12.dp,
        colors = CardDefaults.defaultColors(
            color = if (isSelected) MiuixTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)
            else MiuixTheme.colorScheme.surface
        ),
        onClick = onSelectClick
    ) {
        Row(
            modifier = Modifier.padding(16.dp).fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(text = listItem.itemHost, style = MiuixTheme.textStyles.body1)
                if (isSelected) {
                    Text(
                        text = "已加入此房间",
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.primary
                    )
                }
            }
            if (!isSelected) {
                RoomAvailabilityIndicator(statusText = listItem.itemStatus)
            }
        }
    }
}

@Composable
private fun RoomAvailabilityIndicator(statusText: String) {
    val isAvailable = statusText == "√" || statusText == "✔"
    val indicatorColor = if (isAvailable) Color(0xFF4CAF50) else Color.Gray

    Box(
        modifier = Modifier.size(20.dp),
        contentAlignment = Alignment.Center
    ) {
        if (isAvailable) {
            Box(
                modifier = Modifier
                    .offset(x = (-4).dp, y = 2.dp)
                    .size(width = 8.dp, height = 2.5.dp)
                    .rotate(45f)
                    .background(indicatorColor, RoundedCornerShape(2.dp))
            )
            Box(
                modifier = Modifier
                    .offset(x = 3.dp, y = (-1).dp)
                    .size(width = 14.dp, height = 2.5.dp)
                    .rotate(-45f)
                    .background(indicatorColor, RoundedCornerShape(2.dp))
            )
        } else {
            Box(
                modifier = Modifier
                    .size(width = 14.dp, height = 2.5.dp)
                    .rotate(45f)
                    .background(indicatorColor, RoundedCornerShape(2.dp))
            )
            Box(
                modifier = Modifier
                    .size(width = 14.dp, height = 2.5.dp)
                    .rotate(-45f)
                    .background(indicatorColor, RoundedCornerShape(2.dp))
            )
        }
    }
}

// ─────────────────────────────────────────────
// PlusRoomDialog
// ─────────────────────────────────────────────

@Composable
fun PlusRoomDialog(
    onDismissRequest: () -> Unit,
    isRoomNameTaken: (String) -> Boolean = { false },
    onConfirmation: (String, Int, Int, String) -> Unit,
) {
    var roomName by remember { mutableStateOf("") }
    var maxNumber by remember { mutableStateOf(2f) }
    var cancelTime by remember { mutableStateOf(60f) }
    var password by remember { mutableStateOf("") }
    val trimmedRoomName = roomName.trim()
    val isDuplicateRoomName = trimmedRoomName.isNotBlank() && isRoomNameTaken(trimmedRoomName)

    Dialog(onDismissRequest = onDismissRequest) {
        Card(
            modifier = Modifier.fillMaxWidth(0.9f).height(450.dp).padding(16.dp),
            cornerRadius = 16.dp,
        ) {
            Column(
                modifier = Modifier.fillMaxSize().padding(20.dp)
            ) {
                Column(
                    modifier = Modifier.weight(1f).fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text("添加房间", fontSize = 23.sp, modifier = Modifier.padding(bottom = 24.dp))

                    TextField(
                        value = roomName,
                        onValueChange = { roomName = it },
                        label = "房间名称",
                        modifier = Modifier.fillMaxWidth().padding(bottom = if (isDuplicateRoomName) 4.dp else 16.dp),
                    )
                    if (isDuplicateRoomName) {
                        Text(
                            text = "已存在同名房间",
                            style = MiuixTheme.textStyles.body2,
                            color = Color(0xFFD32F2F),
                            modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)
                        )
                    }

                    TextField(
                        value = password,
                        onValueChange = { password = it },
                        label = "房间密码",
                        modifier = Modifier.fillMaxWidth().padding(bottom = 16.dp),
                    )

                    Text("最大人数 (${maxNumber.toInt()})", fontSize = 15.sp)
                    Slider(
                        value = maxNumber,
                        valueRange = 1f..16f,
                        onValueChange = { maxNumber = it },
                        modifier = Modifier.fillMaxWidth(0.9f)
                    )

                    Text("取消时间 (${cancelTime.toInt()}分钟)", fontSize = 15.sp)
                    Slider(
                        value = cancelTime,
                        valueRange = 10f..240f,
                        onValueChange = { cancelTime = it },
                        modifier = Modifier.fillMaxWidth(0.9f)
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(onClick = onDismissRequest, text = "取消")
                    TextButton(
                        onClick = { onConfirmation(trimmedRoomName, maxNumber.toInt(), cancelTime.toInt(), password) },
                        text = "确认添加",
                        enabled = trimmedRoomName.isNotBlank() && !isDuplicateRoomName
                    )
                }
            }
        }
    }
}

// ─────────────────────────────────────────────
// EditNameDialog
// ─────────────────────────────────────────────

@Composable
fun EditNameDialog(
    currentName: String,
    onDismissRequest: () -> Unit,
    onConfirmation: (String) -> Unit,
) {
    var name by remember { mutableStateOf(currentName) }

    Dialog(onDismissRequest = onDismissRequest) {
        Card(
            modifier = Modifier.fillMaxWidth(0.9f).padding(16.dp),
            cornerRadius = 16.dp,
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(20.dp)
            ) {
                Text("修改名头", fontSize = 23.sp, modifier = Modifier.padding(bottom = 16.dp))
                TextField(
                    value = name,
                    onValueChange = { name = it },
                    label = "名头",
                    modifier = Modifier.fillMaxWidth().padding(bottom = 16.dp),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    TextButton(onClick = onDismissRequest, text = "取消")
                    TextButton(
                        onClick = { onConfirmation(name.trim()) },
                        text = "确认",
                        enabled = name.isNotBlank()
                    )
                }
            }
        }
    }
}

// ─────────────────────────────────────────────
// RoomPasswordDialog
// ─────────────────────────────────────────────

@Composable
fun RoomPasswordDialog(
    roomName: String,
    onDismissRequest: () -> Unit,
    onConfirmation: (String, String) -> Unit,
) {
    var password by remember { mutableStateOf("") }
    Dialog(onDismissRequest = onDismissRequest) {
        Card(
            modifier = Modifier.fillMaxWidth(0.9f).height(280.dp).padding(16.dp),
            cornerRadius = 16.dp,
        ) {
            Column(
                modifier = Modifier.fillMaxSize().padding(24.dp)
            ) {
                Column(
                    modifier = Modifier.weight(1f).fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Text("加入房间: $roomName", fontSize = 20.sp, modifier = Modifier.padding(bottom = 16.dp))
                    TextField(
                        value = password,
                        onValueChange = { password = it },
                        label = "房间密码",
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(onClick = onDismissRequest, text = "取消")
                    TextButton(onClick = { onConfirmation(roomName, password) }, text = "加入")
                }
            }
        }
    }
}

// ─────────────────────────────────────────────
// VoiceRecordButton — 点击开始/停止录音，录音中显示红色脉动
// ─────────────────────────────────────────────

@Composable
private fun VoiceRecordButton(viewModel: QuantumViewModel) {
    val isRecording = viewModel.isRecordingVoice
    val bgColor = if (isRecording) Color(0xFFE53935) else MiuixTheme.colorScheme.surfaceVariant
    val iconTint = if (isRecording) Color.White else MiuixTheme.colorScheme.onSurfaceContainer

    val pulseScale = remember { Animatable(1f) }
    LaunchedEffect(isRecording) {
        if (isRecording) {
            while (true) {
                pulseScale.animateTo(1.2f, spring(Spring.DampingRatioMediumBouncy, Spring.StiffnessLow))
                pulseScale.animateTo(1f, spring(Spring.DampingRatioMediumBouncy, Spring.StiffnessLow))
            }
        } else {
            pulseScale.snapTo(1f)
        }
    }

    IconButton(
        onClick = { if (isRecording) viewModel.stopAndSendVoice() else viewModel.startVoiceRecording() },
        modifier = Modifier
            .graphicsLayer { scaleX = pulseScale.value; scaleY = pulseScale.value }
            .background(bgColor, CircleShape)
    ) {
        Icon(
            imageVector = if (isRecording) MiuixIcons.Pause else MiuixIcons.Mic,
            contentDescription = if (isRecording) "停止录音" else "录音",
            tint = iconTint
        )
    }
}

// ─────────────────────────────────────────────
// ChatView (mobile)
// ─────────────────────────────────────────────

@Composable
fun ChatView(viewModel: QuantumViewModel) {
    var inputMessage by remember { mutableStateOf("") }
    val userName = viewModel.userName
    val lazyListState = rememberLazyListState()
    val messageCount = viewModel.messageList.size

    LaunchedEffect(messageCount) {
        if (messageCount > 0) lazyListState.animateScrollToItem(0)
    }

    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp)
    ) {
        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            state = lazyListState,
            verticalArrangement = Arrangement.spacedBy(12.dp),
            reverseLayout = true,
        ) {
            itemsIndexed(
                items = viewModel.messageList.reversed(),
                key = { index, msg -> "${viewModel.messageList.size - 1 - index}-${msg.hashCode()}" }
            ) { _, msg ->
                ChatMessageBubble(
                    msg = msg,
                    currentUserName = userName,
                    maxBubbleWidth = 280.dp,
                    bubblePadding = 12.dp,
                    onPlayVoice = { viewModel.playVoiceMessage(it) },
                    playingVoiceId = viewModel.playingVoiceId,
                )
            }
        }

        Row(
            modifier = Modifier.navigationBarsPadding().padding(vertical = 12.dp).fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextField(
                value = inputMessage,
                onValueChange = { inputMessage = it },
                label = "说点什么...",
                useLabelAsPlaceholder = true,
                modifier = Modifier.weight(1f).chatKeyEvents(
                    inputMessage = { inputMessage },
                    onInputChange = { inputMessage = it },
                    onSend = {
                        if (inputMessage.isNotBlank()) {
                            viewModel.sendMessage(inputMessage); inputMessage = ""
                        }
                    }
                )
            )
            Spacer(Modifier.width(8.dp))
            VoiceRecordButton(viewModel)
            Spacer(Modifier.width(6.dp))
            var isSendPressed by remember { mutableStateOf(false) }
            val sendScaleF by animateFloatAsState(
                targetValue = if (isSendPressed) 0.85f else 1f,
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioMediumBouncy,
                    stiffness = Spring.StiffnessHigh
                ),
                label = "sendScaleAnim"
            )
            val coroutineScope = rememberCoroutineScope()
            IconButton(
                onClick = {
                    if (inputMessage.isNotBlank()) {
                        isSendPressed = true
                        coroutineScope.launch {
                            delay(120)
                            isSendPressed = false
                        }
                        viewModel.sendMessage(inputMessage)
                        inputMessage = ""
                    }
                },
                modifier = Modifier
                    .graphicsLayer { scaleX = sendScaleF; scaleY = sendScaleF }
                    .background(MiuixTheme.colorScheme.primary, CircleShape)
            ) {
                Icon(
                    imageVector = MiuixIcons.Send,
                    contentDescription = "发送",
                    tint = MiuixTheme.colorScheme.onPrimary
                )
            }
        }
    }
}

// ─────────────────────────────────────────────
// MusicView (mobile)
// ─────────────────────────────────────────────

@Composable
fun MusicView(viewModel: QuantumViewModel) {
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val currentDisplayList = viewModel.currentDisplayList()

    // 竖屏「诡异空白」修复：LazyColumn 的 listState 在 房间列表 / 模板库 / 搜索结果 三种列表
    // 之间共享。从滚动到中部的房间列表翻开模板库开关时，listState 保留的
    // firstVisibleItemIndex 会被套用到新列表上——模板库因此从中部开始显示，顶部一片空白
    // （新列表更短时甚至整屏空白）。列表「身份」切换时把滚动复位到顶部即可。
    // activeListId 的分支必须与 currentDisplayList() 完全对应。
    val activeListId = when {
        viewModel.isExampleMode && viewModel.searchQuery.isNotBlank() -> 2
        viewModel.isExampleMode -> 1
        else -> 0
    }
    LaunchedEffect(activeListId) {
        listState.scrollToItem(0)
    }

    LaunchedEffect(viewModel.isExampleMode, viewModel.roomName, viewModel.savedHost) {
        if (viewModel.isExampleMode) {
            if (viewModel.exampleMusicList.isEmpty()) {
                viewModel.loadExampleMusicList(1)
            }
        } else {
            viewModel.loadRoomMusicList()
        }
    }

    LaunchedEffect(listState) {
        snapshotFlow { listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index }
            .collect { lastVisibleIndex ->
                if (lastVisibleIndex == null) return@collect
                if (viewModel.isExampleMode && viewModel.searchQuery.isNotBlank()) {
                    if (!viewModel.searchIsLoading && viewModel.searchHasMore &&
                        lastVisibleIndex >= viewModel.searchResultList.size - 1
                    ) {
                        viewModel.loadMoreSearch()
                    }
                } else if (viewModel.isExampleMode && viewModel.searchQuery.isBlank()) {
                    if (!viewModel.isLoadingMusic && viewModel.exampleHasMore &&
                        lastVisibleIndex >= viewModel.exampleMusicList.size - 1
                    ) {
                        viewModel.loadMoreExample()
                    }
                }
            }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // 竖屏「诡异空白」修复：原布局是 [上传按钮48dp][weight弹簧][模板开关]，
        // 一进模板库上传按钮被隐藏 → 左侧留一个空盒子 + 一大段弹簧空白，开关孤零零飘在右上角。
        // 改成与 DesktopMusicPanel 一致的「左标题 + 右控件」结构，标题填补左侧空白。
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 16.dp, start = 16.dp, end = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = if (viewModel.isExampleMode) "模板音乐库" else "房间音乐",
                style = MiuixTheme.textStyles.body1.copy(fontWeight = FontWeight.Bold)
            )

            Row(verticalAlignment = Alignment.CenterVertically) {
                if (!viewModel.isExampleMode) {
                    var isPicking by remember { mutableStateOf(false) }

                    IconButton(
                        onClick = {
                            isPicking = true
                            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                try {
                                    val files = viewModel.filePicker.pickFiles()
                                    if (files.isNotEmpty()) {
                                        viewModel.uploadFiles(files)
                                    }
                                } catch (error: CancellationException) {
                                    throw error
                                } catch (error: Throwable) {
                                    viewModel.toast("无法打开文件选择器: ${error.message ?: "未知错误"}")
                                } finally {
                                    isPicking = false
                                }
                            }
                        },
                        enabled = !isPicking && !viewModel.isUploading,
                        modifier = Modifier.size(40.dp)
                    ) {
                        Icon(
                            imageVector = MiuixIcons.Add,
                            contentDescription = "上传音乐",
                            tint = MiuixTheme.colorScheme.primary
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                }

                Row(
                    modifier = Modifier.combinedClickable(
                        onClick = { viewModel.toggleExampleMode(!viewModel.isExampleMode) },
                        indication = LocalIndication.current,
                        interactionSource = remember { MutableInteractionSource() }
                    ),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("模板", modifier = Modifier.padding(end = 8.dp))
                    Switch(
                        checked = viewModel.isExampleMode,
                        onCheckedChange = { viewModel.toggleExampleMode(it) },
                    )
                }
            }
        }

        if (viewModel.isUploading) {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                cornerRadius = 12.dp,
                colors = CardDefaults.defaultColors(
                    color = MiuixTheme.colorScheme.surfaceVariant
                )
            ) {
                Column(
                    modifier = Modifier.padding(16.dp)
                ) {
                    Text(
                        text = "正在上传: ${viewModel.uploadFileName}",
                        style = MiuixTheme.textStyles.body2,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    LinearProgressIndicator(
                        progress = { viewModel.uploadProgress },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }

        if (viewModel.isExampleMode) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = {
                    scope.launch {
                        viewModel.clearExampleMusicCache()
                        viewModel.loadExampleMusicList(1)
                    }
                }) {
                    Icon(
                        imageVector = MiuixIcons.Refresh,
                        contentDescription = "刷新"
                    )
                }
                TextField(
                    value = viewModel.searchQuery,
                    onValueChange = { viewModel.updateSearchQuery(it) },
                    label = "搜索模板歌曲...",
                    useLabelAsPlaceholder = true,
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                )
            }

            if (viewModel.isSearching && viewModel.searchResultList.isEmpty()) {
                Box(
                    modifier = Modifier.fillMaxWidth().padding(top = 32.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "未找到「${viewModel.searchQuery}」相关歌曲",
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.outline
                    )
                }
            }
        }

        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            state = listState,
        ) {
            items(
                items = currentDisplayList,
                key = { it }
            ) { fileName ->
                MusicItem(
                    fileName = fileName,
                    coverUrl = viewModel.getCoverUrl(fileName),
                    isThisTrack = viewModel.currentPlayingTrack == fileName,
                    isPlaying = viewModel.isPlaying,
                    isInPlaylist = viewModel.isInPlaylist(fileName, viewModel.isExampleMode),
                    onPlayClick = { viewModel.playTrack(fileName, viewModel.isExampleMode) },
                    onPlayNext = { viewModel.playNextLater(fileName, viewModel.isExampleMode) },
                    onAddToPlaylist = { viewModel.addToPlaylist(fileName, viewModel.isExampleMode) },
                    onRemoveFromPlaylist = {
                        viewModel.removeFromPlaylist(PlaylistEntry(fileName, viewModel.isExampleMode))
                    }
                )
            }

            if (viewModel.isExampleMode && viewModel.searchQuery.isNotBlank() && viewModel.searchHasMore) {
                item(key = "search_load_more") {
                    LoadMoreItem(
                        isLoading = viewModel.searchIsLoading,
                        onLoadMore = { viewModel.loadMoreSearch() }
                    )
                }
            } else if (viewModel.isExampleMode && viewModel.searchQuery.isBlank() && viewModel.exampleHasMore) {
                item(key = "load_more") {
                    LoadMoreItem(
                        isLoading = viewModel.isLoadingMusic,
                        onLoadMore = { viewModel.loadMoreExample() }
                    )
                }
            }
        }

        PlayerControlBar(viewModel)
    }
}

@Composable
private fun LoadMoreItem(isLoading: Boolean, onLoadMore: () -> Unit) {
    Box(
        modifier = Modifier.fillMaxWidth().padding(16.dp),
        contentAlignment = Alignment.Center
    ) {
        if (isLoading) {
            CircularProgressIndicator(modifier = Modifier.size(24.dp))
        } else {
            TextButton(onClick = onLoadMore, text = "加载更多")
        }
    }
}

// ─────────────────────────────────────────────
// MusicItem
// ─────────────────────────────────────────────

@Composable
fun MusicItem(
    fileName: String,
    coverUrl: String?,
    isThisTrack: Boolean,
    isPlaying: Boolean,
    isInPlaylist: Boolean,
    onPlayClick: () -> Unit,
    onPlayNext: () -> Unit,
    onAddToPlaylist: () -> Unit,
    onRemoveFromPlaylist: () -> Unit
) {
    var showMenu by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .background(
                if (isThisTrack) MiuixTheme.colorScheme.primaryContainer.copy(alpha = 0.3f)
                else Color.Transparent,
                RoundedCornerShape(8.dp)
            )
            .clickable { onPlayClick() }
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        val coverState = coverUrl?.let { CoverImageLoader.rememberCoverImage(it) }
        val coverBitmap = coverState?.bitmap

        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(MiuixTheme.colorScheme.surface),
            contentAlignment = Alignment.Center
        ) {
            if (coverBitmap != null) {
                Image(
                    bitmap = coverBitmap,
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop
                )
            } else if (coverState?.isLoading == true) {
                CircularProgressIndicator(modifier = Modifier.size(24.dp))
            } else {
                Icon(
                    imageVector = MiuixIcons.Music,
                    contentDescription = null,
                    tint = MiuixTheme.colorScheme.primary
                )
            }
        }

        Spacer(modifier = Modifier.width(16.dp))

        Text(
            text = fileName,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = MiuixTheme.textStyles.body1,
            fontWeight = if (isThisTrack) FontWeight.Bold else FontWeight.Normal
        )

        if (isThisTrack && isPlaying) {
            // 正在播放当前曲目：显示动态均衡器条，代替原先会误导的"暂停"图标
            // （点击列表项实际是重新播放，不是暂停）。
            EqualizerBars(
                color = MiuixTheme.colorScheme.primary,
                modifier = Modifier.padding(horizontal = 12.dp)
            )
        } else {
            IconButton(onClick = onPlayClick) {
                Icon(
                    imageVector = MiuixIcons.Play,
                    contentDescription = "播放",
                    tint = if (isThisTrack) MiuixTheme.colorScheme.primary
                    else MiuixTheme.colorScheme.onSurface
                )
            }
        }

        Box {
            IconButton(onClick = { showMenu = true }) {
                Icon(MiuixIcons.More, contentDescription = "歌曲操作")
            }
            DropdownMenu(
                expanded = showMenu,
                onDismissRequest = { showMenu = false },
                containerColor = MiuixTheme.colorScheme.surface
            ) {
                DropdownMenuItem(
                    text = { Text("下一首播放") },
                    leadingIcon = { Icon(MiuixIcons.ChevronForward, null) },
                    onClick = { showMenu = false; onPlayNext() }
                )
                DropdownMenuItem(
                    text = { Text(if (isInPlaylist) "从歌单移除" else "加入歌单") },
                    leadingIcon = {
                        Icon(if (isInPlaylist) MiuixIcons.Delete else MiuixIcons.Playlist, null)
                    },
                    enabled = !isThisTrack || !isInPlaylist,
                    onClick = {
                        showMenu = false
                        if (isInPlaylist) onRemoveFromPlaylist() else onAddToPlaylist()
                    }
                )
            }
        }
    }
}

// ─────────────────────────────────────────────
// EqualizerBars — 播放中动态均衡器指示条
//  - 3~4 条竖线以不同相位循环起伏，是现代音乐 App 通用的"正在播放"视觉语言
//  - 纯指示用途，不接收点击
// ─────────────────────────────────────────────

@Composable
fun EqualizerBars(
    color: Color,
    modifier: Modifier = Modifier,
    barCount: Int = 4,
    maxHeight: Dp = 18.dp,
) {
    val transition = rememberInfiniteTransition(label = "equalizer")
    // 每条竖线用不同的动画时长和相位，形成错落起伏
    val durations = remember(barCount) { listOf(520, 700, 610, 780) }
    val minFraction = 0.28f

    Row(
        modifier = modifier.height(maxHeight),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        repeat(barCount) { index ->
            val fraction by transition.animateFloat(
                initialValue = minFraction,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(
                    animation = tween(
                        durationMillis = durations[index % durations.size],
                        easing = FastOutSlowInEasing
                    ),
                    repeatMode = RepeatMode.Reverse,
                    initialStartOffset = StartOffset(index * 130)
                ),
                label = "bar$index"
            )
            Box(
                Modifier
                    .width(3.dp)
                    .fillMaxHeight(fraction)
                    .background(color, RoundedCornerShape(2.dp))
            )
        }
    }
}

// ─────────────────────────────────────────────
// LoadingDialog
// ─────────────────────────────────────────────

@Composable
fun LoadingDialog() {
    Dialog(
        onDismissRequest = { },
        properties = DialogProperties(
            dismissOnBackPress = false,
            dismissOnClickOutside = false
        )
    ) {
        Box(
            modifier = Modifier
                .background(MiuixTheme.colorScheme.surface, RoundedCornerShape(16.dp))
                .padding(24.dp)
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                CircularProgressIndicator()
                Spacer(modifier = Modifier.height(16.dp))
                Text("正在上传，请稍候...", style = MiuixTheme.textStyles.body2)
            }
        }
    }
}

// ─────────────────────────────────────────────
// PlayerControlBar
// ─────────────────────────────────────────────

private val PlaybackMode.displayName: String
    get() = when (this) {
        PlaybackMode.SEQUENTIAL -> "顺序播放"
        PlaybackMode.REPEAT_ONE -> "单曲循环"
        PlaybackMode.SHUFFLE -> "随机播放"
    }

private val PlaybackMode.icon: ImageVector
    get() = when (this) {
        PlaybackMode.SEQUENTIAL -> MiuixIcons.All
        PlaybackMode.REPEAT_ONE -> MiuixIcons.Refresh
        PlaybackMode.SHUFFLE -> MiuixIcons.Sort
    }

@Composable
private fun PlaylistDialog(
    viewModel: QuantumViewModel,
    onDismiss: () -> Unit
) {
    val queue = viewModel.playQueue.toList()
    val current = PlaylistEntry(viewModel.currentPlayingTrack, viewModel.isPlayingExample)
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth(0.92f)
                .fillMaxHeight(0.78f)
                .widthIn(max = 560.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(MiuixTheme.colorScheme.surface)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 18.dp, end = 8.dp, top = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("播放列表", style = MiuixTheme.textStyles.title3, fontWeight = FontWeight.Bold)
                    Text(
                        "${queue.size} 首",
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.55f)
                    )
                }
                IconButton(
                    onClick = viewModel::clearPlaylist,
                    enabled = queue.any { it != current }
                ) {
                    Icon(MiuixIcons.Delete, contentDescription = "清空待播歌曲")
                }
                IconButton(onClick = onDismiss) {
                    Icon(MiuixIcons.Close, contentDescription = "关闭播放列表")
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(MiuixTheme.colorScheme.surfaceVariant)
                    .padding(3.dp)
            ) {
                PlaybackMode.entries.forEach { mode ->
                    val selected = viewModel.playbackMode == mode
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .height(38.dp)
                            .clip(RoundedCornerShape(5.dp))
                            .background(
                                if (selected) MiuixTheme.colorScheme.primaryContainer
                                else Color.Transparent
                            )
                            .clickable { viewModel.changePlaybackMode(mode) },
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            mode.icon,
                            contentDescription = null,
                            modifier = Modifier.size(17.dp),
                            tint = if (selected) MiuixTheme.colorScheme.onPrimaryContainer
                            else MiuixTheme.colorScheme.onSurface.copy(alpha = 0.65f)
                        )
                        Spacer(Modifier.width(5.dp))
                        Text(
                            mode.displayName.removeSuffix("播放").removeSuffix("循环"),
                            style = MiuixTheme.textStyles.body2,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                            color = if (selected) MiuixTheme.colorScheme.onPrimaryContainer
                            else MiuixTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                            maxLines = 1
                        )
                    }
                }
            }

            HorizontalDivider(color = MiuixTheme.colorScheme.outline.copy(alpha = 0.2f))

            if (queue.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        "歌单为空",
                        color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                    )
                }
            } else {
                LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                    itemsIndexed(
                        queue,
                        key = { _, entry -> "${entry.is_example}-${entry.name}" }
                    ) { index, entry ->
                        val isCurrent = entry == current
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(
                                    if (isCurrent) MiuixTheme.colorScheme.primary.copy(alpha = 0.08f)
                                    else Color.Transparent
                                )
                                .clickable {
                                    viewModel.playTrack(entry.name, entry.is_example)
                                    onDismiss()
                                }
                                .padding(start = 18.dp, end = 8.dp, top = 9.dp, bottom = 9.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = (index + 1).toString(),
                                modifier = Modifier.width(30.dp),
                                textAlign = TextAlign.Center,
                                color = if (isCurrent) MiuixTheme.colorScheme.primary
                                else MiuixTheme.colorScheme.onSurface.copy(alpha = 0.45f),
                                fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Normal
                            )
                            Column(Modifier.weight(1f)) {
                                Text(
                                    entry.name,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Normal
                                )
                                Text(
                                    if (entry.is_example) "模板音乐" else "房间音乐",
                                    style = MiuixTheme.textStyles.body2,
                                    color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                                )
                            }
                            if (isCurrent && viewModel.isPlaying) {
                                EqualizerBars(
                                    color = MiuixTheme.colorScheme.primary,
                                    modifier = Modifier.padding(horizontal = 10.dp),
                                    maxHeight = 16.dp
                                )
                            }
                            IconButton(
                                onClick = { viewModel.removeFromPlaylist(entry) },
                                enabled = !isCurrent
                            ) {
                                Icon(MiuixIcons.Close, contentDescription = "从歌单移除")
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun PlayerControlBar(viewModel: QuantumViewModel) {
    var showPlaylist by remember { mutableStateOf(false) }
    if (showPlaylist) {
        PlaylistDialog(viewModel, onDismiss = { showPlaylist = false })
    }
    var currentPos by remember { mutableFloatStateOf(0f) }
    var isDragging by remember { mutableStateOf(false) }
    // 同步 bug 修复:用户刚松开滑动条时,HTML5 audio 的 currentTime setter 是异步的——
    // 调完 audio.currentTime=X 后立即读 audio.currentTime 仍返回旧值,直到 'seeked' 事件
    // 触发后才更新。200ms 轮询在 seek 期间会读到旧值,Slider 视觉上"反弹"一下回到拖动前
    // 位置才追上目标。记录最近一次手动 seek 的时间戳,SeekGuard 期间（300ms）轮询跳过
    // currentPosition 读取,Slider 保持用户拖到的位置;超过 300ms 后下一轮再同步实际位置
    // (此时 audio 已经 seeked 到目标,currentTime 准确)。
    var lastSeekMs by remember { mutableLongStateOf(0L) }
    val player = viewModel.audioPlayer
    val duration = remember(player?.duration) {
        (player?.duration ?: 0).toFloat().coerceAtLeast(1f)
    }
    val hasTrack = viewModel.currentPlayingTrack.isNotBlank()

    LaunchedEffect(viewModel.isPlaying, player) {
        // 同步 bug 修复：原版 1s 轮询导致 Web→Web/Mobile→Web 同步时滑动条视觉滞后 0-1s。
        // 混合房间场景（手机端 5s 周期上报后服务端推回 Web）下,1s 轮询让用户看到的是
        // "滑动条追了 1 秒才到位"。200ms 在 5Hz 刷新率和 CPU 之间取平衡,既快又不会让
        // 低端 wasmJs 跑 60fps 的 player.currentPosition getter 拖累渲染。
        if (viewModel.isPlaying && player != null) {
            while (viewModel.isPlaying) {
                if (!isDragging) {
                    val now = currentTimeMillis()
                    // SeekGuard 期间跳过读取 — audio.currentTime 还在异步 settle
                    if (now - lastSeekMs < 300L) {
                        delay(50)
                        continue
                    }
                    currentPos = player.currentPosition.toFloat()
                }
                delay(200)
            }
        } else {
            player?.let { currentPos = it.currentPosition.toFloat() }
        }
    }

    val barShape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    val dark = isDarkColors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            // 亮色：柔和浮起阴影。暗色：阴影在深色背景上是一圈发黑的光晕，只会更脏——
            // 改用顶部 1px 描边勾出播放条边界，视觉更干净。
            .then(
                if (dark) Modifier
                else Modifier.shadow(elevation = 14.dp, shape = barShape, clip = false)
            )
            .clip(barShape)
            .background(barSurfaceColor)
            .then(
                if (dark) Modifier.border(
                    width = 1.dp,
                    color = MiuixTheme.colorScheme.outline.copy(alpha = 0.4f),
                    shape = barShape
                ) else Modifier
            )
            .padding(horizontal = 20.dp)
            .padding(top = 16.dp, bottom = 28.dp)
    ) {
        // ── 顶部行：封面 + 曲目信息 + 控制键 ──────────────────────────────
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            PlayerArtwork(
                coverUrl = viewModel.getCurrentCoverUrl(),
                isPlaying = viewModel.isPlaying
            )

            Spacer(Modifier.width(14.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (hasTrack) viewModel.currentPlayingTrack else "未选择曲目",
                    style = MiuixTheme.textStyles.body1.copy(fontWeight = FontWeight.ExtraBold),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = if (hasTrack) MiuixTheme.colorScheme.onSurface
                    else MiuixTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = when {
                        viewModel.needsUserGestureToStart -> "点击播放按钮开始"
                        !hasTrack -> "从列表挑一首歌"
                        viewModel.isPlaying -> "正在播放"
                        else -> "已暂停"
                    },
                    style = MiuixTheme.textStyles.body2,
                    color = if (viewModel.isPlaying || viewModel.needsUserGestureToStart)
                        MiuixTheme.colorScheme.primary
                    else MiuixTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Spacer(Modifier.width(8.dp))

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                IconButton(
                    onClick = { viewModel.playPrevious() },
                    enabled = viewModel.canPlayPrevious()
                ) {
                    Icon(
                        imageVector = MiuixIcons.ChevronBackward,
                        contentDescription = "上一首",
                        modifier = Modifier.size(28.dp),
                        tint = if (viewModel.canPlayPrevious()) MiuixTheme.colorScheme.onSurface
                        else MiuixTheme.colorScheme.onSurface.copy(alpha = 0.3f)
                    )
                }

                PlayPauseButton(
                    isPlaying = viewModel.isPlaying,
                    needsGesture = viewModel.needsUserGestureToStart,
                    enabled = hasTrack,
                    onClick = {
                        if (viewModel.currentPlayingTrack.isBlank()) return@PlayPauseButton
                        // 同步 bug 修复：Web 端首次进入房间被 SSE 推送触发播放时,
                        // 浏览器 autoplay policy 拦截 Audio.play()。此时 audioPlayer
                        // 会把播放延后到 markUserGestureConsumed,UI 显示 "isPlaying=true"
                        // 但实际没声。改用 requestRemotePlayback 路径：消费手势后
                        // 主动 play(URL),让 canplay 监听器里的 .play() 真正响。
                        if (viewModel.needsUserGestureToStart) {
                            viewModel.requestRemotePlayback()
                        } else {
                            viewModel.togglePlayPause()
                        }
                    }
                )

                IconButton(
                    onClick = { viewModel.playNext() },
                    enabled = viewModel.canPlayNext()
                ) {
                    Icon(
                        imageVector = MiuixIcons.ChevronForward,
                        contentDescription = "下一首",
                        modifier = Modifier.size(28.dp),
                        tint = if (viewModel.canPlayNext())
                            MiuixTheme.colorScheme.onSurface
                        else MiuixTheme.colorScheme.onSurface.copy(alpha = 0.3f)
                    )
                }
            }
        }

        Spacer(Modifier.height(10.dp))

        // ── 进度条 + 时间 ─────────────────────────────────────────────────
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(
                onClick = viewModel::cyclePlaybackMode,
                modifier = Modifier.size(38.dp)
            ) {
                Icon(
                    viewModel.playbackMode.icon,
                    contentDescription = viewModel.playbackMode.displayName,
                    tint = if (viewModel.playbackMode == PlaybackMode.SEQUENTIAL)
                        MiuixTheme.colorScheme.onSurface.copy(alpha = 0.65f)
                    else MiuixTheme.colorScheme.primary
                )
            }
            Column(Modifier.weight(1f)) {
                Slider(
                    value = currentPos.coerceIn(0f, duration),
                    onValueChange = {
                        isDragging = true
                        currentPos = it
                    },
                    onValueChangeFinished = {
                        isDragging = false
                        lastSeekMs = currentTimeMillis()
                        viewModel.seekTo(currentPos.toInt())
                    },
                    valueRange = 0f..duration,
                    modifier = Modifier.height(28.dp)
                )
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        formatTime(currentPos.toInt()),
                        style = MiuixTheme.textStyles.body2.copy(fontSize = 11.sp),
                        color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                    )
                    Text(
                        formatTime(duration.toInt()),
                        style = MiuixTheme.textStyles.body2.copy(fontSize = 11.sp),
                        color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                    )
                }
            }
            IconButton(
                onClick = { showPlaylist = true },
                modifier = Modifier.size(38.dp)
            ) {
                Icon(
                    MiuixIcons.Playlist,
                    contentDescription = "播放列表，共 ${viewModel.playQueue.size} 首"
                )
            }
        }
    }
}

// ─────────────────────────────────────────────
// PlayerArtwork — 播放条封面缩略图（带占位符）
// ─────────────────────────────────────────────

@Composable
private fun PlayerArtwork(
    coverUrl: String?,
    isPlaying: Boolean,
    modifier: Modifier = Modifier.size(52.dp)
) {
    val coverState = coverUrl?.let { CoverImageLoader.rememberCoverImage(it) }
    val coverBitmap = coverState?.bitmap

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(MiuixTheme.colorScheme.surfaceVariant),
        contentAlignment = Alignment.Center
    ) {
        if (coverBitmap != null) {
            Image(
                bitmap = coverBitmap,
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop
            )
        } else {
            Icon(
                imageVector = MiuixIcons.Music,
                contentDescription = null,
                tint = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.4f),
                modifier = Modifier.size(24.dp)
            )
        }
        // 播放中：封面上叠一层半透明遮罩 + 均衡器，强化"当前正在播放"的视觉焦点
        if (isPlaying && coverBitmap != null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.35f)),
                contentAlignment = Alignment.Center
            ) {
                EqualizerBars(color = Color.White, maxHeight = 16.dp)
            }
        }
    }
}

// ─────────────────────────────────────────────
// PlayPauseButton — 主播放/暂停按钮
//  - 按下时轻微缩小回弹（现代触感反馈），取代原先持续脉动的分心动画
// ─────────────────────────────────────────────

@Composable
private fun PlayPauseButton(
    isPlaying: Boolean,
    needsGesture: Boolean,
    enabled: Boolean,
    onClick: () -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (isPressed) 0.88f else 1f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMedium
        ),
        label = "playPauseScale"
    )

    Box(
        modifier = Modifier
            .size(56.dp)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                alpha = if (enabled) 1f else 0.4f
            }
            .background(MiuixTheme.colorScheme.primary, CircleShape)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                onClick = onClick
            ),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = if (isPlaying && !needsGesture) MiuixIcons.Pause else MiuixIcons.Play,
            contentDescription = if (needsGesture) "点击开始播放(解锁浏览器自动播放限制)"
            else if (isPlaying) "暂停" else "播放",
            tint = MiuixTheme.colorScheme.onPrimary,
            modifier = Modifier.size(30.dp)
        )
    }
}
