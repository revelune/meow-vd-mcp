package com.meowvd.studio.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.ArrowBackIosNew
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.ScreenRotation
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.ViewCarousel
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.meowvd.studio.core.PrivilegeBackend
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.overlay.OverlayDialog
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
fun ScreenTab(
    uiState: StudioUiState,
    actions: StudioActions
) {
    val metrics = uiState.display
    val isRunning = metrics.running
    val haptics = LocalHapticFeedback.current
    var pillExpanded by remember { mutableStateOf(false) }
    var showLaunchDialog by remember { mutableStateOf(false) }
    var pkgInput by remember { mutableStateOf("com.android.settings") }

    // Visual touch feedback state
    var tapRipplePos by remember { mutableStateOf<Offset?>(null) }
    var tapRippleTrigger by remember { mutableStateOf(0L) }
    val rippleProgress = remember { Animatable(1f) }
    var activeDragStart by remember { mutableStateOf<Offset?>(null) }
    var activeDragCurrent by remember { mutableStateOf<Offset?>(null) }

    LaunchedEffect(tapRippleTrigger) {
        if (tapRippleTrigger > 0L) {
            rippleProgress.snapTo(0f)
            rippleProgress.animateTo(1f, tween(340))
            tapRipplePos = null
        }
    }

    val pulseTransition = rememberInfiniteTransition(label = "vd_status_pulse")
    val pulseAlpha by pulseTransition.animateFloat(
        initialValue = 0.45f,
        targetValue = 1.0f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 950),
            repeatMode = RepeatMode.Reverse
        ),
        label = "vd_dot_alpha"
    )

    val frameAspect = remember(metrics.width, metrics.height) {
        if (metrics.width > 0 && metrics.height > 0) {
            (metrics.width.toFloat() / metrics.height.toFloat()).coerceIn(0.42f, 2.35f)
        } else {
            9f / 16f
        }
    }

    val accentColor = MiuixTheme.colorScheme.primary
    val isDark = MiuixTheme.colorScheme.surface.luminance() < 0.5f
    val latencyColor = when {
        metrics.latencyMs <= 0 -> MiuixTheme.colorScheme.onSurfaceVariantSummary
        metrics.latencyMs < 65 -> if (isDark) Color(0xFF34C759) else Color(0xFF1E8E5A)
        metrics.latencyMs < 150 -> if (isDark) Color(0xFFFBBF24) else Color(0xFFB54708)
        else -> if (isDark) Color(0xFFF87171) else Color(0xFFB42318)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    colors = if (isDark) {
                        listOf(Color(0xFF0E1016), MiuixTheme.colorScheme.surface)
                    } else {
                        listOf(Color(0xFFEEF2F8), MiuixTheme.colorScheme.surface)
                    }
                )
            )
            .statusBarsPadding()
            .padding(horizontal = 20.dp, vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // Studio telemetry header: status pill + quick 1-tap rotate chip
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(MiuixTheme.colorScheme.surfaceContainer.copy(alpha = if (isDark) 0.92f else 0.96f))
                    .border(
                        width = 0.7.dp,
                        color = if (isRunning) accentColor.copy(alpha = 0.28f)
                        else MiuixTheme.colorScheme.outline.copy(alpha = 0.22f),
                        shape = RoundedCornerShape(50)
                    )
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .alpha(if (isRunning) pulseAlpha else 1f)
                        .clip(CircleShape)
                        .background(
                            if (isRunning) Color(0xFF34C759)
                            else MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.45f)
                        )
                )
                Text(
                    text = if (isRunning) {
                        "${metrics.width}×${metrics.height} · ${metrics.fps.coerceAtLeast(uiState.settings.vdFps)}fps"
                    } else {
                        "虚拟屏待机"
                    },
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    fontFamily = if (isRunning) FontFamily.Monospace else FontFamily.Default,
                    color = MiuixTheme.colorScheme.onSurface
                )
                if (isRunning && metrics.latencyMs > 0) {
                    Text(
                        text = "${metrics.latencyMs}ms",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        fontFamily = FontFamily.Monospace,
                        color = latencyColor
                    )
                }
            }

            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(MiuixTheme.colorScheme.surfaceContainer.copy(alpha = if (isDark) 0.92f else 0.96f))
                    .border(
                        width = 0.7.dp,
                        color = MiuixTheme.colorScheme.outline.copy(alpha = 0.22f),
                        shape = CircleShape
                    )
                    .clickable { actions.onRotateVirtualDisplay() },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.ScreenRotation,
                    contentDescription = "切换横竖屏",
                    tint = if (metrics.width > metrics.height) accentColor else MiuixTheme.colorScheme.onSurface,
                    modifier = Modifier.size(16.dp)
                )
            }
        }

        // Conditional quiet Shizuku banner ONLY when privilege backend is NONE
        AnimatedVisibility(
            visible = uiState.privilege.backend == PrivilegeBackend.NONE,
            enter = fadeIn(tween(200)),
            exit = fadeOut(tween(150))
        ) {
            Row(
                modifier = Modifier
                    .padding(top = 10.dp)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(MiuixTheme.colorScheme.surfaceContainer)
                    .clickable { actions.onRequestShizuku() }
                    .padding(horizontal = 14.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Shield,
                        contentDescription = null,
                        tint = MiuixTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = when {
                            uiState.privilege.isSui && uiState.privilege.shizukuBinderAlive ->
                                "Sui 已就绪，点此授权以启动虚拟屏"
                            uiState.privilege.shizukuBinderAlive ->
                                "Shizuku 已就绪，点此授权以启动虚拟屏"
                            else ->
                                "需要 Shizuku/Sui 授权后方可拉起虚拟屏"
                        },
                        fontSize = 12.sp,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                    )
                }
                Text(
                    text = "去授权",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MiuixTheme.colorScheme.primary
                )
            }
        }

        Spacer(modifier = Modifier.height(14.dp))

        // Centered virtual phone frame
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentAlignment = Alignment.Center
        ) {
            Box(
                modifier = Modifier
                    .aspectRatio(frameAspect)
                    .clip(RoundedCornerShape(30.dp))
                    .background(
                        if (isRunning) {
                            Color(0xFF0A0C12)
                        } else {
                            MiuixTheme.colorScheme.surfaceContainer
                        }
                    )
                    .border(
                        width = if (isRunning) 1.5.dp else 1.dp,
                        brush = if (isRunning) {
                            Brush.linearGradient(
                                listOf(
                                    accentColor.copy(alpha = 0.55f),
                                    MiuixTheme.colorScheme.outline.copy(alpha = 0.22f),
                                    Color(0xFF34C759).copy(alpha = 0.35f)
                                )
                            )
                        } else {
                            Brush.linearGradient(
                                listOf(
                                    MiuixTheme.colorScheme.outline.copy(alpha = 0.28f),
                                    MiuixTheme.colorScheme.outline.copy(alpha = 0.14f)
                                )
                            )
                        },
                        shape = RoundedCornerShape(30.dp)
                    )
                    .pointerInput(isRunning, metrics.width, metrics.height, uiState.settings.vdHaptics) {
                        if (!isRunning) return@pointerInput
                        detectTapGestures { offset ->
                            val w = size.width.coerceAtLeast(1)
                            val h = size.height.coerceAtLeast(1)
                            val vx = (offset.x / w) * metrics.width
                            val vy = (offset.y / h) * metrics.height
                            tapRipplePos = offset
                            tapRippleTrigger = System.nanoTime()
                            if (uiState.settings.vdHaptics) {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            }
                            actions.onVirtualTap(vx, vy)
                        }
                    }
                    .pointerInput(isRunning, metrics.width, metrics.height) {
                        if (!isRunning) return@pointerInput
                        var dragStart = Offset.Zero
                        var dragEnd = Offset.Zero
                        var startTime = 0L
                        detectDragGestures(
                            onDragStart = { offset ->
                                dragStart = offset
                                dragEnd = offset
                                activeDragStart = offset
                                activeDragCurrent = offset
                                startTime = System.currentTimeMillis()
                            },
                            onDrag = { change, _ ->
                                dragEnd = change.position
                                activeDragCurrent = change.position
                            },
                            onDragCancel = {
                                activeDragStart = null
                                activeDragCurrent = null
                            },
                            onDragEnd = {
                                val w = size.width.coerceAtLeast(1)
                                val h = size.height.coerceAtLeast(1)
                                val dur = (System.currentTimeMillis() - startTime).toInt().coerceIn(80, 1200)
                                activeDragStart = null
                                activeDragCurrent = null
                                actions.onVirtualSwipe(
                                    startX = (dragStart.x / w) * metrics.width,
                                    startY = (dragStart.y / h) * metrics.height,
                                    endX = (dragEnd.x / w) * metrics.width,
                                    endY = (dragEnd.y / h) * metrics.height,
                                    durationMs = dur
                                )
                            }
                        )
                    },
                contentAlignment = Alignment.Center
            ) {
                val frame = uiState.previewFrame
                if (isRunning && frame != null) {
                    Image(
                        bitmap = frame,
                        contentDescription = "虚拟屏实时画面",
                        contentScale = ContentScale.FillBounds,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.padding(24.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(68.dp)
                                .clip(RoundedCornerShape(22.dp))
                                .background(accentColor.copy(alpha = if (isDark) 0.16f else 0.10f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Smartphone,
                                contentDescription = null,
                                tint = accentColor.copy(alpha = 0.85f),
                                modifier = Modifier.size(34.dp)
                            )
                        }
                        Text(
                            text = if (isRunning) "正在同步虚拟屏画面…" else "Meow VD Studio",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MiuixTheme.colorScheme.onSurface
                        )
                        Text(
                            text = if (isRunning) {
                                "等待首帧渲染完成"
                            } else {
                                "点击下方按钮启动隔离后台屏幕\n支持实时横竖屏与无损改分辨率"
                            },
                            fontSize = 12.sp,
                            lineHeight = 18.sp,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                        )
                    }
                }

                // Visual touch ripple & drag trail overlay
                if (isRunning && (tapRipplePos != null || (activeDragStart != null && activeDragCurrent != null))) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        tapRipplePos?.let { pos ->
                            val p = rippleProgress.value
                            val radius = (12f + 42f * p)
                            val alpha = (1f - p).coerceIn(0f, 1f)
                            drawCircle(
                                color = accentColor.copy(alpha = alpha * 0.25f),
                                radius = radius,
                                center = pos
                            )
                            drawCircle(
                                color = accentColor.copy(alpha = alpha * 0.85f),
                                radius = radius,
                                center = pos,
                                style = Stroke(width = 3f)
                            )
                        }
                        val ds = activeDragStart
                        val dc = activeDragCurrent
                        if (ds != null && dc != null) {
                            drawLine(
                                color = accentColor.copy(alpha = 0.75f),
                                start = ds,
                                end = dc,
                                strokeWidth = 5f,
                                cap = StrokeCap.Round
                            )
                            drawCircle(color = accentColor, radius = 8f, center = ds)
                            drawCircle(color = Color.White, radius = 10f, center = dc, style = Stroke(width = 3f))
                        }
                    }
                }

                // Dynamic-Island glassmorphic control capsule
                if (isRunning) {
                    Row(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 12.dp)
                            .clip(RoundedCornerShape(50))
                            .background(Color(0xDC141822))
                            .border(
                                width = 0.7.dp,
                                color = Color.White.copy(alpha = 0.16f),
                                shape = RoundedCornerShape(50)
                            )
                            .padding(horizontal = 8.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        PillIconAction(Icons.Rounded.ArrowBackIosNew, "返回") { actions.onSendKey("BACK") }
                        PillIconAction(Icons.Rounded.Home, "主页") { actions.onSendKey("HOME") }
                        PillIconAction(Icons.Rounded.ScreenRotation, "横竖屏") { actions.onRotateVirtualDisplay() }
                        AnimatedVisibility(
                            visible = pillExpanded,
                            enter = fadeIn() + expandHorizontally(),
                            exit = fadeOut() + shrinkHorizontally()
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                PillIconAction(Icons.Rounded.ViewCarousel, "多任务") { actions.onSendKey("APP_SWITCH") }
                                PillIconAction(Icons.Rounded.PhotoCamera, "截屏") { actions.onTakeScreenshot() }
                                PillIconAction(Icons.Rounded.Apps, "启动应用") { showLaunchDialog = true }
                            }
                        }
                        PillIconAction(
                            icon = if (pillExpanded) Icons.Rounded.ChevronLeft else Icons.Rounded.ChevronRight,
                            description = "展开更多",
                            onClick = { pillExpanded = !pillExpanded }
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        // Single primary CTA button
        Button(
            onClick = { actions.onToggleVirtualDisplay(!isRunning) },
            modifier = Modifier
                .fillMaxWidth()
                .height(50.dp),
            colors = if (isRunning) ButtonDefaults.buttonColors() else ButtonDefaults.buttonColorsPrimary()
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = if (isRunning) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                    contentDescription = null,
                    tint = if (isRunning) MiuixTheme.colorScheme.onSurface else MiuixTheme.colorScheme.onPrimary,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = if (isRunning) "停止虚拟屏" else "启动虚拟屏",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    color = if (isRunning) MiuixTheme.colorScheme.onSurface else MiuixTheme.colorScheme.onPrimary
                )
            }
        }

        Spacer(modifier = Modifier.height(6.dp))
    }

    OverlayDialog(
        show = showLaunchDialog,
        title = "在虚拟屏启动应用",
        summary = "输入目标应用包名，将在后台虚拟屏中打开。",
        onDismissRequest = { showLaunchDialog = false }
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            TextField(
                value = pkgInput,
                onValueChange = { pkgInput = it },
                label = "包名 (例如 com.android.settings)",
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                TextButton(
                    text = "取消",
                    onClick = { showLaunchDialog = false },
                    modifier = Modifier.weight(1f)
                )
                Button(
                    onClick = {
                        val pkg = pkgInput.trim()
                        if (pkg.isNotEmpty()) actions.onLaunchApp(pkg)
                        showLaunchDialog = false
                    },
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColorsPrimary()
                ) {
                    Text("启动", color = MiuixTheme.colorScheme.onPrimary)
                }
            }
        }
    }
}

@Composable
private fun PillIconAction(
    icon: ImageVector,
    description: String,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .size(34.dp)
            .clip(CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = description,
            tint = Color.White.copy(alpha = 0.92f),
            modifier = Modifier.size(17.dp)
        )
    }
}
