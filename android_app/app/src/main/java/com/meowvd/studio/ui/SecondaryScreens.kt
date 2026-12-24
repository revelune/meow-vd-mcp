package com.meowvd.studio.ui

import android.graphics.Bitmap
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowBackIosNew
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.meowvd.studio.core.AppSettings
import com.meowvd.studio.tunnel.CfTokenValidator
import com.meowvd.studio.tunnel.TokenValidationResult
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.SmallTopAppBar
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.OverlayDropdownPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val TERMINAL_PRESET_COMMANDS = listOf(
    "id",
    "dumpsys display",
    "ps -A | grep meow",
    "getprop ro.mi.os.version.name"
)

fun generateQrCodeBitmap(content: String, sizePx: Int = 512): ImageBitmap? {
    return runCatching {
        val hints = mapOf(EncodeHintType.MARGIN to 1)
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
        val pixels = IntArray(sizePx * sizePx)
        for (y in 0 until sizePx) {
            val offset = y * sizePx
            for (x in 0 until sizePx) {
                pixels[offset + x] = if (matrix[x, y]) android.graphics.Color.BLACK else android.graphics.Color.WHITE
            }
        }
        Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888).apply {
            setPixels(pixels, 0, sizePx, 0, 0, sizePx, sizePx)
        }.asImageBitmap()
    }.getOrNull()
}

private fun formatFileSize(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return String.format(Locale.US, "%.1f MB", mb)
    return String.format(Locale.US, "%.2f GB", mb / 1024.0)
}

@Composable
fun CloudflareSettingsScreen(
    uiState: StudioUiState,
    actions: StudioActions,
    onBack: () -> Unit
) {
    var tokenInput by remember { mutableStateOf("") }
    var domainInput by remember(uiState.settings.cfBoundDomain) { mutableStateOf(uiState.settings.cfBoundDomain) }
    var protocol by remember(uiState.settings.cfProtocol) { mutableStateOf(uiState.settings.cfProtocol) }
    var portText by remember(uiState.settings.mcpPort) { mutableStateOf(uiState.settings.mcpPort.toString()) }
    var autoStart by remember(uiState.settings.autoStartTunnel) { mutableStateOf(uiState.settings.autoStartTunnel) }
    var showAdvanced by remember { mutableStateOf(false) }

    val isDark = MiuixTheme.colorScheme.surface.luminance() < 0.5f
    val tokenCheck = remember(tokenInput) {
        if (tokenInput.isBlank()) null else CfTokenValidator.validate(tokenInput)
    }

    Scaffold(
        topBar = {
            SmallTopAppBar(
                title = "Cloudflare 隧道",
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Rounded.ArrowBackIosNew, contentDescription = "返回")
                    }
                }
            )
        }
    ) { paddingValues ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = paddingValues.calculateTopPadding())
                .navigationBarsPadding()
                .imePadding(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                SmallTitle(text = "必填项（仅 2 项）")
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        TextField(
                            value = tokenInput,
                            onValueChange = { tokenInput = it },
                            label = if (uiState.settings.cfHasToken) {
                                "Cloudflare Token（已保存 ${uiState.settings.cfTokenShortId}，留空保持不变）"
                            } else {
                                "Cloudflare Tunnel Token（支持直接粘贴 CLI 命令）"
                            },
                            singleLine = false,
                            maxLines = 3,
                            modifier = Modifier.fillMaxWidth()
                        )

                        if (tokenCheck != null) {
                            val ok = tokenCheck is TokenValidationResult.Valid
                            val okColor = if (isDark) Color(0xFF4ADE80) else Color(0xFF157347)
                            val errColor = if (isDark) Color(0xFFF87171) else Color(0xFFB42318)
                            Text(
                                text = when (tokenCheck) {
                                    is TokenValidationResult.Valid ->
                                        "离线校验通过 · Tunnel ID: ${tokenCheck.shortTunnelId}"
                                    is TokenValidationResult.Invalid ->
                                        "格式提示：${tokenCheck.reason}"
                                },
                                fontSize = 12.sp,
                                color = if (ok) okColor else errColor
                            )
                        }

                        TextField(
                            value = domainInput,
                            onValueChange = { domainInput = it },
                            label = "Token 绑定的域名（如 vd.example.com）",
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )

                        Text(
                            text = "请在 Cloudflare Zero Trust 控制台将该域名指向 http://127.0.0.1:${uiState.settings.mcpPort}",
                            fontSize = 12.sp,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                        )
                    }
                }
            }

            item {
                SmallTitle(text = "可选微调（3 项）")
                Card(modifier = Modifier.fillMaxWidth()) {
                    ArrowPreference(
                        title = if (showAdvanced) "收起高级微调" else "展开高级微调",
                        summary = "协议：${protocol.uppercase()} · 端口：$portText · 自动启动：${if (autoStart) "开" else "关"}",
                        onClick = { showAdvanced = !showAdvanced }
                    )
                    AnimatedVisibility(visible = showAdvanced) {
                        Column {
                            HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                            OverlayDropdownPreference(
                                items = listOf("HTTP/2（移动网络稳定推荐）", "QUIC（UDP 低延迟）"),
                                selectedIndex = if (protocol == AppSettings.PROTOCOL_QUIC) 1 else 0,
                                title = "传输协议",
                                onSelectedIndexChange = { idx ->
                                    protocol = if (idx == 1) AppSettings.PROTOCOL_QUIC else AppSettings.PROTOCOL_HTTP2
                                }
                            )
                            HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                                TextField(
                                    value = portText,
                                    onValueChange = { portText = it.filter { c -> c.isDigit() }.take(5) },
                                    label = "本地转发端口",
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                            HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                            SwitchPreference(
                                checked = autoStart,
                                onCheckedChange = { autoStart = it },
                                title = "随 MCP 服务自动启动隧道",
                                summary = "开启本地 MCP 时同步拉起 cloudflared"
                            )
                        }
                    }
                }
            }

            item {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = {
                            val parsedPort = (portText.toIntOrNull() ?: uiState.settings.mcpPort).coerceIn(1024, 65535)
                            actions.onSaveCloudflareConfig(
                                rawToken = tokenInput.ifBlank { null },
                                domain = domainInput,
                                protocol = protocol,
                                localPort = parsedPort,
                                autoStart = autoStart
                            )
                            tokenInput = ""
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp),
                        colors = ButtonDefaults.buttonColorsPrimary()
                    ) {
                        Text("保存配置", color = MiuixTheme.colorScheme.onPrimary, fontWeight = FontWeight.Medium)
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        TextButton(
                            text = "三段自检",
                            onClick = { actions.onRunSelfCheck() },
                            modifier = Modifier.weight(1f)
                        )
                        if (uiState.settings.cfHasToken) {
                            TextButton(
                                text = "清除 Token",
                                onClick = { actions.onClearCloudflareToken() },
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun FilesScreen(
    uiState: StudioUiState,
    actions: StudioActions,
    onBack: () -> Unit
) {
    Scaffold(
        topBar = {
            SmallTopAppBar(
                title = "文件浏览器",
                subtitle = uiState.currentDir,
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Rounded.ArrowBackIosNew, contentDescription = "返回")
                    }
                },
                actions = {
                    IconButton(onClick = { actions.onOpenDirectory(uiState.currentDir) }) {
                        Icon(Icons.Rounded.Refresh, contentDescription = "刷新目录")
                    }
                }
            )
        }
    ) { paddingValues ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = paddingValues.calculateTopPadding())
                .navigationBarsPadding(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (!uiState.privilege.allFilesGranted) {
                item {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                text = "需要所有文件访问权限",
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MiuixTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "仅在打开文件浏览器时按需申请，日常使用虚拟屏无需开启。",
                                fontSize = 13.sp,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                            )
                            Button(
                                onClick = { actions.onRequestStoragePermission() },
                                colors = ButtonDefaults.buttonColorsPrimary(),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("前往授权", color = MiuixTheme.colorScheme.onPrimary)
                            }
                        }
                    }
                }
            }

            val parent = File(uiState.currentDir).parent
            if (parent != null) {
                item {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        ArrowPreference(
                            title = "返回上一级",
                            summary = parent,
                            onClick = { actions.onOpenDirectory(parent) }
                        )
                    }
                }
            }

            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    if (uiState.files.isEmpty()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(28.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "当前目录为空或暂无读取权限，点击右上角可刷新",
                                fontSize = 13.sp,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                            )
                        }
                    } else {
                        uiState.files.forEachIndexed { index, item ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        if (item.isDirectory) actions.onOpenDirectory(item.path)
                                        else actions.onCopyText("文件路径", item.path)
                                    }
                                    .padding(horizontal = 16.dp, vertical = 13.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Icon(
                                    imageVector = if (item.isDirectory) Icons.Rounded.Folder else Icons.Rounded.Description,
                                    contentDescription = null,
                                    tint = if (item.isDirectory) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurfaceVariantSummary
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = item.name,
                                        fontSize = 14.sp,
                                        color = MiuixTheme.colorScheme.onSurface
                                    )
                                    if (!item.isDirectory) {
                                        Text(
                                            text = formatFileSize(item.sizeBytes),
                                            fontSize = 11.sp,
                                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                                        )
                                    }
                                }
                            }
                            if (index < uiState.files.lastIndex) {
                                HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun TerminalAuditScreen(
    uiState: StudioUiState,
    actions: StudioActions,
    onBack: () -> Unit
) {
    var mode by remember { mutableIntStateOf(0) } // 0 = Shell, 1 = Audit Log
    var commandInput by remember { mutableStateOf("") }
    val fmt = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }
    val isDark = MiuixTheme.colorScheme.surface.luminance() < 0.5f

    Scaffold(
        topBar = {
            SmallTopAppBar(
                title = if (mode == 0) "特权终端" else "MCP 审计日志",
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Rounded.ArrowBackIosNew, contentDescription = "返回")
                    }
                },
                actions = {
                    if (mode == 0 && uiState.shellOutput.isNotBlank()) {
                        IconButton(onClick = { actions.onCopyText("终端输出", uiState.shellOutput) }) {
                            Icon(Icons.Rounded.ContentCopy, contentDescription = "复制输出")
                        }
                    }
                    IconButton(onClick = {
                        if (mode == 0) actions.onClearShellOutput() else actions.onClearAuditLog()
                    }) {
                        Icon(Icons.Rounded.DeleteOutline, contentDescription = "清空")
                    }
                }
            )
        }
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = paddingValues.calculateTopPadding())
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = { mode = 0 },
                    modifier = Modifier.weight(1f),
                    colors = if (mode == 0) ButtonDefaults.buttonColorsPrimary() else ButtonDefaults.buttonColors()
                ) {
                    Text(
                        "Shell 终端",
                        color = if (mode == 0) MiuixTheme.colorScheme.onPrimary else MiuixTheme.colorScheme.onSurface
                    )
                }
                Button(
                    onClick = { mode = 1 },
                    modifier = Modifier.weight(1f),
                    colors = if (mode == 1) ButtonDefaults.buttonColorsPrimary() else ButtonDefaults.buttonColors()
                ) {
                    Text(
                        "审计日志 (${uiState.auditLog.size})",
                        color = if (mode == 1) MiuixTheme.colorScheme.onPrimary else MiuixTheme.colorScheme.onSurface
                    )
                }
            }

            if (mode == 0) {
                // Quick preset command chips
                LazyRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(TERMINAL_PRESET_COMMANDS) { preset ->
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .background(MiuixTheme.colorScheme.surfaceContainer)
                                .clickable { actions.onRunShellCommand(preset) }
                                .padding(horizontal = 12.dp, vertical = 7.dp)
                        ) {
                            Text(
                                text = preset,
                                fontSize = 12.sp,
                                fontFamily = FontFamily.Monospace,
                                color = MiuixTheme.colorScheme.onSurface
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextField(
                        value = commandInput,
                        onValueChange = { commandInput = it },
                        label = "输入命令（如 id / dumpsys display）",
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(onClick = {
                        val cmd = commandInput.trim()
                        if (cmd.isNotEmpty()) {
                            actions.onRunShellCommand(cmd)
                            commandInput = ""
                        }
                    }) {
                        Icon(Icons.Rounded.PlayArrow, contentDescription = "执行")
                    }
                }

                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                ) {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(14.dp)
                    ) {
                        item {
                            Text(
                                text = uiState.shellOutput.ifBlank { "等待命令输出… 可直接点上方快捷命令" },
                                fontSize = 12.sp,
                                fontFamily = FontFamily.Monospace,
                                color = MiuixTheme.colorScheme.onSurface
                            )
                        }
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (uiState.auditLog.isEmpty()) {
                        item {
                            Card(modifier = Modifier.fillMaxWidth()) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(24.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = "暂无 MCP 调用记录",
                                        fontSize = 13.sp,
                                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                                    )
                                }
                            }
                        }
                    } else {
                        items(uiState.auditLog, key = { it.id }) { entry ->
                            val isErr = entry.status.startsWith("denied") ||
                                entry.status.startsWith("error") ||
                                entry.status.startsWith("failed")
                            val statusColor = when {
                                isErr && isDark -> Color(0xFFF87171)
                                isErr -> Color(0xFFB42318)
                                isDark -> Color(0xFF4ADE80)
                                else -> Color(0xFF157347)
                            }
                            Card(modifier = Modifier.fillMaxWidth()) {
                                Column(
                                    modifier = Modifier.padding(14.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = entry.tool,
                                            fontSize = 14.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = MiuixTheme.colorScheme.onSurface
                                        )
                                        Text(
                                            text = "${fmt.format(Date(entry.tsMs))} · ${entry.status}",
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = statusColor
                                        )
                                    }
                                    if (entry.detail.isNotBlank()) {
                                        Text(
                                            text = entry.detail,
                                            fontSize = 12.sp,
                                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary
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
fun HookLabScreen(
    uiState: StudioUiState,
    actions: StudioActions,
    onBack: () -> Unit
) {
    val s = uiState.settings
    var pkgFilter by remember(s.hookTargetPackages) { mutableStateOf(s.hookTargetPackages) }
    val fmt = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }

    Scaffold(
        topBar = {
            SmallTopAppBar(
                title = "Hook / LSPosed 测试室",
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Rounded.ArrowBackIosNew, contentDescription = "返回")
                    }
                },
                actions = {
                    IconButton(onClick = { actions.onClearHookEvents() }) {
                        Icon(Icons.Rounded.DeleteOutline, contentDescription = "清空事件")
                    }
                }
            )
        }
    ) { paddingValues ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = paddingValues.calculateTopPadding())
                .navigationBarsPadding()
                .imePadding(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                SmallTitle(text = "动态 Hook 开关（需在 LSPosed 中启用本模块）")
                Card(modifier = Modifier.fillMaxWidth()) {
                    SwitchPreference(
                        checked = s.hookEnabled,
                        onCheckedChange = {
                            actions.onUpdateHookConfig(it, s.hookLifecycle, s.hookTouch, s.hookWebView, pkgFilter)
                        },
                        title = "启用 Hook 事件采集",
                        summary = "通过 HookConfigProvider 实时下发给目标进程"
                    )
                    HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                    SwitchPreference(
                        checked = s.hookLifecycle,
                        onCheckedChange = {
                            actions.onUpdateHookConfig(s.hookEnabled, it, s.hookTouch, s.hookWebView, pkgFilter)
                        },
                        title = "Activity 生命周期追踪",
                        summary = "记录目标页面 onCreate 与所在虚拟屏 ID"
                    )
                    HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                    SwitchPreference(
                        checked = s.hookTouch,
                        onCheckedChange = {
                            actions.onUpdateHookConfig(s.hookEnabled, s.hookLifecycle, it, s.hookWebView, pkgFilter)
                        },
                        title = "触控事件采样 (120ms 限流)",
                        summary = "记录虚拟屏中应用的按下坐标"
                    )
                    HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                    SwitchPreference(
                        checked = s.hookWebView,
                        onCheckedChange = {
                            actions.onUpdateHookConfig(s.hookEnabled, s.hookLifecycle, s.hookTouch, it, pkgFilter)
                        },
                        title = "强制开启 WebView 调试",
                        summary = "自动放开 setWebContentsDebuggingEnabled(true)"
                    )
                    HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        TextField(
                            value = pkgFilter,
                            onValueChange = { pkgFilter = it },
                            label = "目标包名过滤（逗号分隔，留空表示匹配全部作用域）",
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        TextButton(
                            text = "应用包名过滤",
                            onClick = {
                                actions.onUpdateHookConfig(s.hookEnabled, s.hookLifecycle, s.hookTouch, s.hookWebView, pkgFilter)
                            },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }

            item {
                SmallTitle(text = "实时 Hook 事件流 (${uiState.hookEvents.size})")
            }

            if (uiState.hookEvents.isEmpty()) {
                item {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(24.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "暂无捕获事件，开启开关后重启目标应用即可生效",
                                fontSize = 13.sp,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                            )
                        }
                    }
                }
            } else {
                items(uiState.hookEvents) { ev ->
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = "${ev.pkg} · ${ev.kind}",
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = MiuixTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = fmt.format(Date(ev.tsMs)),
                                    fontSize = 11.sp,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                                )
                            }
                            Text(
                                text = ev.summary.ifBlank { ev.payloadJson },
                                fontSize = 12.sp,
                                fontFamily = FontFamily.Monospace,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                            )
                        }
                    }
                }
            }
        }
    }
}
