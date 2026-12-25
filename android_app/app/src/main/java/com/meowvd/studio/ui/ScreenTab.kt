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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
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

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MiuixTheme.colorScheme.surface)
            .statusBarsPadding()
            .padding(horizontal = 24.dp, vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // Single quiet status capsule with pulsing dot + live latency
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(50))
                .background(MiuixTheme.colorScheme.surfaceContainer)
                .border(
                    width = 0.6.dp,
                    color = MiuixTheme.colorScheme.outline.copy(alpha = 0.25f),
                    shape = RoundedCornerShape(50)
                )
                .padding(horizontal = 14.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .alpha(if (isRunning) pulseAlpha else 1f)
                    .clip(CircleShape)
                    .background(
                        if (isRunning) Color(0xFF1DB954)
                        else MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.45f)
                    )
            )
            Text(
                text = if (isRunning) {
                    val latencyPart = if (metrics.latencyMs > 0) " · ${metrics.latencyMs}ms" else ""
                    "运行中 · ${metrics.width}×${metrics.height} · ${metrics.fps.coerceAtLeast(uiState.settings.vdFps)}fps$latencyPart"
                } else {
                    "虚拟屏未启动"
                },
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                color = MiuixTheme.colorScheme.onSurface
            )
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
                        text = if (uiState.privilege.shizukuBinderAlive) {
                            "Shizuku 已就绪，点此授权以启动虚拟屏"
                        } else {
                            "需要 Shizuku 授权后方可拉起虚拟屏"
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
                    .clip(RoundedCornerShape(28.dp))
                    .background(MiuixTheme.colorScheme.surfaceContainer)
                    .border(
                        width = 1.dp,
                        color = MiuixTheme.colorScheme.outline.copy(alpha = 0.30f),
                        shape = RoundedCornerShape(28.dp)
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
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.padding(24.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Smartphone,
                            contentDescription = null,
                            tint = MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.45f),
                            modifier = Modifier.size(40.dp)
                        )
                        Text(
                            text = if (isRunning) "正在同步虚拟屏画面…" else "点击下方按钮启动虚拟屏",
                            fontSize = 13.sp,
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

                // Collapsible floating pill nav bar
                if (isRunning) {
                    Row(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 12.dp)
                            .clip(RoundedCornerShape(50))
                            .background(Color(0xCC181B22))
                            .padding(horizontal = 6.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        PillIconAction(
                            icon = if (pillExpanded) Icons.Rounded.ChevronLeft else Icons.Rounded.ChevronRight,
                            description = "展开导航",
                            onClick = { pillExpanded = !pillExpanded }
                        )
                        AnimatedVisibility(
                            visible = pillExpanded,
                            enter = fadeIn() + expandHorizontally(),
                            exit = fadeOut() + shrinkHorizontally()
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                PillIconAction(Icons.Rounded.ArrowBackIosNew, "返回") { actions.onSendKey("BACK") }
                                PillIconAction(Icons.Rounded.Home, "主页") { actions.onSendKey("HOME") }
                                PillIconAction(Icons.Rounded.ViewCarousel, "多任务") { actions.onSendKey("APP_SWITCH") }
                                PillIconAction(Icons.Rounded.ScreenRotation, "横竖屏") { actions.onRotateVirtualDisplay() }
                                PillIconAction(Icons.Rounded.PhotoCamera, "截屏") { actions.onTakeScreenshot() }
                                PillIconAction(Icons.Rounded.Apps, "启动应用") { showLaunchDialog = true }
                            }
                        }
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
