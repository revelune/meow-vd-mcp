package com.meowvd.studio.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.meowvd.studio.core.AppSettings
import com.meowvd.studio.core.PrivilegeBackend
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.overlay.OverlayDialog
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.OverlayDropdownPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
fun SettingsTab(
    uiState: StudioUiState,
    actions: StudioActions,
    onNavigate: (SubRoute) -> Unit
) {
    val scrollBehavior = MiuixScrollBehavior()
    var showPortDialog by remember { mutableStateOf(false) }
    var portDraft by remember(uiState.settings.mcpPort) { mutableStateOf(uiState.settings.mcpPort.toString()) }
    var showRotateDialog by remember { mutableStateOf(false) }
    val isDark = MiuixTheme.colorScheme.surface.luminance() < 0.5f

    val priv = uiState.privilege
    val privilegeSummary = when (priv.backend) {
        PrivilegeBackend.SHIZUKU_ROOT -> if (priv.isSui) "Sui 已授权 (Root UID 0)" else "Shizuku 已授权 (Root UID 0)"
        PrivilegeBackend.SHIZUKU_SHELL -> if (priv.isSui) "Sui 已授权 (UID ${priv.shizukuUid})" else "Shizuku 已授权 (Shell UID ${priv.shizukuUid})"
        PrivilegeBackend.NONE -> when {
            priv.isSui && priv.shizukuBinderAlive -> "Sui 运行中 · 点击立即授权"
            priv.shizukuBinderAlive -> "Shizuku 运行中 · 点击立即授权"
            priv.shizukuInstalled -> "已安装 Shizuku 但未启动 · 点击打开"
            priv.suBinaryPresent -> "检测到 Root (su) · 请检查 Sui/Shizuku"
            else -> "未检测到 Shizuku/Sui · 点击查看或授权"
        }
    }

    val resPresets = listOf("720 × 1280 (竖屏均衡)", "1080 × 2400 (竖屏高清)", "540 × 960 (竖屏轻量)", "1280 × 720 (横屏均衡)")
    val resSelectedIdx = when {
        uiState.settings.vdWidth > uiState.settings.vdHeight -> 3
        uiState.settings.vdWidth == 1080 -> 1
        uiState.settings.vdWidth == 540 -> 2
        else -> 0
    }

    val fpsPresets = listOf("10 fps (省电)", "15 fps (推荐)", "30 fps (流畅)")
    val fpsSelectedIdx = when (uiState.settings.vdFps) {
        10 -> 0
        30 -> 2
        else -> 1
    }

    val themePresets = listOf("跟随系统", "浅色", "深色")
    val themeSelectedIdx = when (uiState.settings.themeMode) {
        AppSettings.THEME_LIGHT -> 1
        AppSettings.THEME_DARK -> 2
        else -> 0
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = "设置",
                scrollBehavior = scrollBehavior
            )
        }
    ) { paddingValues ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .nestedScroll(scrollBehavior.nestedScrollConnection)
                .padding(top = paddingValues.calculateTopPadding()),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Group 1: 权限与保活
            item {
                SmallTitle(text = "权限与保活")
                Card(modifier = Modifier.fillMaxWidth()) {
                    ArrowPreference(
                        title = "Shizuku / 特权后端",
                        summary = privilegeSummary,
                        onClick = { actions.onRequestShizuku() }
                    )
                    HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                    SwitchPreference(
                        checked = uiState.settings.autoRequestShizuku,
                        onCheckedChange = { actions.onAutoRequestShizukuChange(it) },
                        title = "启动时自动请求 Shizuku 授权",
                        summary = "内置防弹窗循环保护，拒绝后不会反复打扰"
                    )
                    HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                    SwitchPreference(
                        checked = uiState.settings.autoStartOnBoot,
                        onCheckedChange = { actions.onAutoStartOnBootChange(it) },
                        title = "开机无头自启 MCP 与保活服务",
                        summary = "重启后无需点开 App 即可自动拉起 MCP 与隧道（划掉后台不断线）"
                    )
                    HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                    SwitchPreference(
                        checked = uiState.settings.autoStartMcp,
                        onCheckedChange = { actions.onAutoStartMcpChange(it) },
                        title = "打开应用时自动启动 MCP 服务",
                        summary = "若同时开启隧道自动启动，启动后将一键恢复公网接入"
                    )
                    HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                    ArrowPreference(
                        title = "一键配置全套保活白名单",
                        summary = "通过 Shizuku 自动放行 Doze、自启动、后台弹出与幻影进程限制",
                        onClick = { actions.onApplyKeepAliveWhitelist() }
                    )
                    HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                    ArrowPreference(
                        title = "悬浮标注权限（display_annotate）",
                        summary = "允许在屏幕上叠加画圈、框选、箭头与文字提示气泡",
                        onClick = { actions.onOpenOverlayPermissionSettings() }
                    )
                    HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                    ArrowPreference(
                        title = if (priv.isXiaomi) "HyperOS 自启动与省电策略" else "系统电池优化设置",
                        summary = buildString {
                            append(if (priv.batteryIgnored) "电池无限制：已开启" else "电池无限制：未开启")
                            if (priv.isXiaomi && priv.hyperOsAutoStartAllowed != null) {
                                append(if (priv.hyperOsAutoStartAllowed) " · 自启动已开" else " · 自启动未开")
                            }
                        },
                        onClick = {
                            if (priv.isXiaomi) actions.onOpenHyperOsAutostartSettings()
                            else actions.onOpenBatterySettings()
                        }
                    )
                }
            }

            // Group 2: 远程连接与隧道
            item {
                SmallTitle(text = "远程连接与隧道")
                Card(modifier = Modifier.fillMaxWidth()) {
                    ArrowPreference(
                        title = "Cloudflare Tunnel 配置",
                        summary = if (uiState.settings.cfHasToken) {
                            "Token ${uiState.settings.cfTokenShortId} · ${uiState.settings.cfBoundDomain.ifBlank { "未填绑定域名" }}"
                        } else {
                            "未配置 Token 与绑定域名"
                        },
                        onClick = { onNavigate(SubRoute.CLOUDFLARE) }
                    )
                    HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                    ArrowPreference(
                        title = "本地 MCP 监听端口",
                        summary = "127.0.0.1:${uiState.settings.mcpPort}",
                        onClick = {
                            portDraft = uiState.settings.mcpPort.toString()
                            showPortDialog = true
                        }
                    )
                    HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                    ArrowPreference(
                        title = "轮换 MCP Bearer Token",
                        summary = "当前尾号：…${uiState.settings.mcpBearerToken.takeLast(8)}（点击轮换并复制）",
                        onClick = { showRotateDialog = true }
                    )
                }
            }

            // Group 3: 虚拟屏偏好
            item {
                SmallTitle(text = "虚拟屏偏好")
                Card(modifier = Modifier.fillMaxWidth()) {
                    OverlayDropdownPreference(
                        items = resPresets,
                        selectedIndex = resSelectedIdx,
                        title = "分辨率预设（运行中实时生效）",
                        onSelectedIndexChange = { idx ->
                            when (idx) {
                                1 -> actions.onUpdateResolution(1080, 2400, 400)
                                2 -> actions.onUpdateResolution(540, 960, 200)
                                3 -> actions.onUpdateResolution(1280, 720, 240)
                                else -> actions.onUpdateResolution(720, 1280, 240)
                            }
                        }
                    )
                    HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                    ArrowPreference(
                        title = "切换横竖屏方向",
                        summary = if (uiState.display.width > uiState.display.height) "当前：横屏 (${uiState.display.width}×${uiState.display.height})" else "当前：竖屏 (${uiState.display.width}×${uiState.display.height})",
                        onClick = { actions.onRotateVirtualDisplay() }
                    )
                    HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                    OverlayDropdownPreference(
                        items = fpsPresets,
                        selectedIndex = fpsSelectedIdx,
                        title = "预览目标帧率",
                        onSelectedIndexChange = { idx ->
                            val fps = when (idx) {
                                0 -> 10
                                2 -> 30
                                else -> 15
                            }
                            actions.onUpdateTargetFps(fps)
                        }
                    )
                    HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                    SwitchPreference(
                        checked = uiState.settings.vdKeepAwake,
                        onCheckedChange = { actions.onUpdateKeepScreenAwake(it) },
                        title = "虚拟屏息屏保活",
                        summary = "主屏熄灭后继续保持后台虚拟屏渲染与交互"
                    )
                    HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                    SwitchPreference(
                        checked = uiState.settings.vdHaptics,
                        onCheckedChange = { actions.onUpdateTouchHaptics(it) },
                        title = "触控微震反馈",
                        summary = "点击虚拟屏画面时提供轻微触觉反馈"
                    )
                }
            }

            // Group 4: 高级实验室 (on-demand secondary screens)
            item {
                SmallTitle(text = "高级实验室")
                Card(modifier = Modifier.fillMaxWidth()) {
                    ArrowPreference(
                        title = "文件浏览器",
                        summary = "浏览设备与沙盒目录（按需申请存储权限）",
                        onClick = { onNavigate(SubRoute.FILES) }
                    )
                    HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                    ArrowPreference(
                        title = "终端与 MCP 审计日志",
                        summary = "已记录 ${uiState.auditLog.size} 条工具调用",
                        onClick = { onNavigate(SubRoute.TERMINAL) }
                    )
                    HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                    ArrowPreference(
                        title = "Hook / LSPosed 测试室",
                        summary = if (uiState.settings.hookEnabled) {
                            "已启用 · 捕获 ${uiState.hookEvents.size} 条事件"
                        } else {
                            "可选测试模块，未启用时零开销"
                        },
                        onClick = { onNavigate(SubRoute.HOOK_LAB) }
                    )
                }
            }

            // Group 5: 外观与关于
            item {
                SmallTitle(text = "外观与关于")
                Card(modifier = Modifier.fillMaxWidth()) {
                    OverlayDropdownPreference(
                        items = themePresets,
                        selectedIndex = themeSelectedIdx,
                        title = "深浅色主题",
                        onSelectedIndexChange = { idx ->
                            val mode = when (idx) {
                                1 -> AppSettings.THEME_LIGHT
                                2 -> AppSettings.THEME_DARK
                                else -> AppSettings.THEME_SYSTEM
                            }
                            actions.onUpdateThemeMode(mode)
                        }
                    )
                    HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                    ArrowPreference(
                        title = "复制诊断摘要",
                        summary = "包含权限状态、守护进程指标与网络配置（不含密钥）",
                        onClick = { actions.onExportDiagnostics() }
                    )
                    HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                    ArrowPreference(
                        title = "Meow VD Studio",
                        summary = "v${uiState.appVersion} · Pure Kotlin + Miuix (HyperOS Native) · Apache-2.0",
                        onClick = { actions.onCopyText("版本信息", "Meow VD Studio v${uiState.appVersion}") }
                    )
                }
            }
        }
    }

    val parsedPort = portDraft.toIntOrNull()
    val portValid = parsedPort != null && parsedPort in 1024..65535

    OverlayDialog(
        show = showPortDialog,
        title = "修改 MCP 本地端口",
        summary = "范围 1024–65535，修改后请同步更新隧道或客户端配置。",
        onDismissRequest = { showPortDialog = false }
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            TextField(
                value = portDraft,
                onValueChange = { portDraft = it.filter { ch -> ch.isDigit() }.take(5) },
                label = "端口号",
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            if (portDraft.isNotEmpty() && !portValid) {
                Text(
                    text = "请输入 1024 到 65535 之间的有效端口号",
                    fontSize = 12.sp,
                    color = if (isDark) Color(0xFFF87171) else Color(0xFFB42318)
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                TextButton(
                    text = "取消",
                    onClick = { showPortDialog = false },
                    modifier = Modifier.weight(1f)
                )
                Button(
                    onClick = {
                        if (portValid && parsedPort != null) {
                            actions.onUpdateMcpPort(parsedPort)
                            showPortDialog = false
                        }
                    },
                    enabled = portValid,
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColorsPrimary()
                ) {
                    Text("保存", color = MiuixTheme.colorScheme.onPrimary)
                }
            }
        }
    }

    OverlayDialog(
        show = showRotateDialog,
        title = "轮换 Bearer Token",
        summary = "轮换后旧 Token 将立即失效，新 Token 会自动复制到剪贴板。",
        onDismissRequest = { showRotateDialog = false }
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            TextButton(
                text = "取消",
                onClick = { showRotateDialog = false },
                modifier = Modifier.weight(1f)
            )
            Button(
                onClick = {
                    actions.onRotateBearerToken()
                    showRotateDialog = false
                },
                modifier = Modifier.weight(1f),
                colors = ButtonDefaults.buttonColorsPrimary()
            ) {
                Text("确认轮换", color = MiuixTheme.colorScheme.onPrimary)
            }
        }
    }
}
