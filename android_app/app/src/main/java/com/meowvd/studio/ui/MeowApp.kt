package com.meowvd.studio.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.meowvd.studio.core.AppSettings
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.NavigationBar
import top.yukonga.miuix.kmp.basic.NavigationBarItem
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.overlay.OverlayDialog
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController

private val HIGH_RISK_ONCE_ONLY_TOOLS = setOf("shell_exec", "fs_delete")

@Composable
fun MeowApp(
    uiState: StudioUiState,
    actions: StudioActions
) {
    val colorSchemeMode = when (uiState.settings.themeMode) {
        AppSettings.THEME_LIGHT -> ColorSchemeMode.Light
        AppSettings.THEME_DARK -> ColorSchemeMode.Dark
        else -> ColorSchemeMode.System
    }
    val themeController = remember(colorSchemeMode) {
        ThemeController(colorSchemeMode = colorSchemeMode)
    }

    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    var subRoute by rememberSaveable { mutableStateOf(SubRoute.NONE) }
    var lastToast by remember { mutableStateOf("") }

    BackHandler(enabled = subRoute != SubRoute.NONE) {
        subRoute = SubRoute.NONE
    }

    LaunchedEffect(uiState.toastMessage) {
        if (!uiState.toastMessage.isNullOrBlank()) {
            lastToast = uiState.toastMessage
            delay(2600L)
            actions.onDismissToast()
        }
    }

    MiuixTheme(controller = themeController) {
        val isDark = MiuixTheme.colorScheme.surface.luminance() < 0.5f

        Box(modifier = Modifier.fillMaxSize()) {
            AnimatedContent(
                targetState = subRoute,
                transitionSpec = { fadeIn(tween(200)) togetherWith fadeOut(tween(150)) },
                label = "meow_route_transition"
            ) { route ->
                when (route) {
                    SubRoute.NONE -> {
                        Scaffold(
                            bottomBar = {
                                NavigationBar {
                                    NavigationBarItem(
                                        selected = selectedTab == 0,
                                        onClick = { selectedTab = 0 },
                                        icon = Icons.Rounded.Smartphone,
                                        label = "虚拟屏"
                                    )
                                    NavigationBarItem(
                                        selected = selectedTab == 1,
                                        onClick = { selectedTab = 1 },
                                        icon = Icons.Rounded.Link,
                                        label = "连接"
                                    )
                                    NavigationBarItem(
                                        selected = selectedTab == 2,
                                        onClick = { selectedTab = 2 },
                                        icon = Icons.Rounded.Settings,
                                        label = "设置"
                                    )
                                }
                            }
                        ) { paddingValues ->
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(bottom = paddingValues.calculateBottomPadding())
                            ) {
                                AnimatedContent(
                                    targetState = selectedTab,
                                    transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(130)) },
                                    label = "meow_tab_crossfade"
                                ) { tab ->
                                    when (tab) {
                                        0 -> ScreenTab(uiState = uiState, actions = actions)
                                        1 -> ConnectTab(
                                            uiState = uiState,
                                            actions = actions,
                                            onNavigate = { subRoute = it }
                                        )
                                        2 -> SettingsTab(
                                            uiState = uiState,
                                            actions = actions,
                                            onNavigate = { subRoute = it }
                                        )
                                    }
                                }
                            }
                        }
                    }

                    SubRoute.CLOUDFLARE -> CloudflareSettingsScreen(
                        uiState = uiState,
                        actions = actions,
                        onBack = { subRoute = SubRoute.NONE }
                    )

                    SubRoute.FILES -> FilesScreen(
                        uiState = uiState,
                        actions = actions,
                        onBack = { subRoute = SubRoute.NONE }
                    )

                    SubRoute.TERMINAL -> TerminalAuditScreen(
                        uiState = uiState,
                        actions = actions,
                        onBack = { subRoute = SubRoute.NONE }
                    )

                    SubRoute.HOOK_LAB -> HookLabScreen(
                        uiState = uiState,
                        actions = actions,
                        onBack = { subRoute = SubRoute.NONE }
                    )
                }
            }

            // Quiet floating toast pill with status-bar inset & smooth animation
            AnimatedVisibility(
                visible = !uiState.toastMessage.isNullOrBlank(),
                enter = fadeIn(tween(180)) + slideInVertically(tween(200)) { -it / 2 },
                exit = fadeOut(tween(160)) + slideOutVertically(tween(160)) { -it / 2 },
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(top = 12.dp, start = 24.dp, end = 24.dp)
            ) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(20.dp))
                        .background(if (isDark) Color(0xF02B2F3A) else Color(0xE81C1F26))
                        .padding(horizontal = 16.dp, vertical = 10.dp)
                ) {
                    Text(
                        text = uiState.toastMessage ?: lastToast,
                        color = Color.White,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }

            // Contextual HITL approval dialog (completely hidden during normal use)
            val currentApproval = uiState.pendingApprovals.firstOrNull()
            OverlayDialog(
                show = currentApproval != null,
                title = "AI 操作审批",
                summary = if (currentApproval != null) "MCP 客户端请求执行敏感操作，请确认。" else null,
                onDismissRequest = {
                    if (currentApproval != null) actions.onDenyApproval(currentApproval.id)
                }
            ) {
                if (currentApproval != null) {
                    val (badgeBg, badgeFg, riskLabel) = when (currentApproval.riskLevel.uppercase()) {
                        "HIGH" -> if (isDark) {
                            Triple(Color(0xFF44181A), Color(0xFFFCA5A5), "高风险")
                        } else {
                            Triple(Color(0xFFFDECEC), Color(0xFFB42318), "高风险")
                        }
                        "LOW" -> if (isDark) {
                            Triple(Color(0xFF143523), Color(0xFF86EFAC), "低风险")
                        } else {
                            Triple(Color(0xFFE7F6EC), Color(0xFF157347), "低风险")
                        }
                        else -> if (isDark) {
                            Triple(Color(0xFF3E2912), Color(0xFFFCD34D), "中风险")
                        } else {
                            Triple(Color(0xFFFFF4E5), Color(0xFFB54708), "中风险")
                        }
                    }

                    val allowSessionApprove = currentApproval.toolName !in HIGH_RISK_ONCE_ONLY_TOOLS

                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = currentApproval.toolName,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MiuixTheme.colorScheme.onBackground
                            )
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(badgeBg)
                                    .padding(horizontal = 8.dp, vertical = 4.dp)
                            ) {
                                Text(
                                    text = riskLabel,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = badgeFg
                                )
                            }
                        }

                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(MiuixTheme.colorScheme.surfaceContainer)
                                .padding(12.dp)
                        ) {
                            Text(
                                text = currentApproval.summary,
                                fontSize = 13.sp,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                lineHeight = 18.sp
                            )
                        }

                        Spacer(modifier = Modifier.height(2.dp))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            TextButton(
                                text = "拒绝",
                                onClick = { actions.onDenyApproval(currentApproval.id) },
                                modifier = Modifier.weight(1f)
                            )
                            Button(
                                onClick = { actions.onApproveOnce(currentApproval.id) },
                                modifier = Modifier.weight(1f),
                                colors = ButtonDefaults.buttonColorsPrimary()
                            ) {
                                Text(
                                    text = "本次允许",
                                    color = MiuixTheme.colorScheme.onPrimary,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                        }

                        if (allowSessionApprove) {
                            TextButton(
                                text = "本次会话始终允许该工具（待审 ${uiState.pendingApprovals.size}）",
                                onClick = { actions.onApproveSession(currentApproval.id) },
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                }
            }
        }
    }
}
