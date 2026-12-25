package com.meowvd.studio.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cancel
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.QrCode2
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.meowvd.studio.tunnel.CheckStage
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.overlay.OverlayDialog
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
fun ConnectTab(
    uiState: StudioUiState,
    actions: StudioActions,
    onNavigate: (SubRoute) -> Unit
) {
    val scrollBehavior = MiuixScrollBehavior()
    var showQrDialog by remember { mutableStateOf(false) }
    var showClientDialog by remember { mutableStateOf(false) }
    var showTokenPlain by remember { mutableStateOf(false) }

    val lanEndpoint = "http://${uiState.lanIp}:${uiState.settings.mcpPort}/mcp"
    val publicEndpoint = if (uiState.settings.cfBoundDomain.isNotBlank()) {
        "https://${uiState.settings.cfBoundDomain}/mcp"
    } else {
        lanEndpoint
    }
    val token = uiState.settings.mcpBearerToken
    val maskedToken = remember(token) {
        if (token.length <= 12) "••••••••" else "${token.take(6)}••••••••${token.takeLast(6)}"
    }

    val isDark = MiuixTheme.colorScheme.surface.luminance() < 0.5f
    val accent = MiuixTheme.colorScheme.primary

    Scaffold(
        topBar = {
            TopAppBar(
                title = "连接",
                scrollBehavior = scrollBehavior
            )
        }
    ) { paddingValues ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .nestedScroll(scrollBehavior.nestedScrollConnection)
                .padding(top = paddingValues.calculateTopPadding()),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Hero Studio Connectivity Dashboard Card
            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            ServiceStatusTile(
                                title = "MCP 服务",
                                active = uiState.mcpRunning,
                                detail = if (uiState.mcpRunning) ":${uiState.settings.mcpPort} 在线" else "已停止",
                                isDark = isDark,
                                modifier = Modifier.weight(1f)
                            )
                            ServiceStatusTile(
                                title = "公网隧道",
                                active = uiState.tunnel.running,
                                detail = when {
                                    uiState.tunnel.running -> "已连接"
                                    uiState.settings.cfHasToken -> "已配置 Token"
                                    else -> "未配置"
                                },
                                isDark = isDark,
                                modifier = Modifier.weight(1f)
                            )
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(MiuixTheme.colorScheme.surface)
                                .border(
                                    width = 0.6.dp,
                                    color = MiuixTheme.colorScheme.outline.copy(alpha = 0.18f),
                                    shape = RoundedCornerShape(14.dp)
                                )
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = if (uiState.settings.cfBoundDomain.isNotBlank()) "公网 MCP 端点" else "局域网 MCP 端点",
                                    fontSize = 11.sp,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                                )
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = publicEndpoint,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    fontFamily = FontFamily.Monospace,
                                    color = accent
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                                IconButton(onClick = { actions.onCopyText("MCP 端点", publicEndpoint) }) {
                                    Icon(
                                        imageVector = Icons.Rounded.ContentCopy,
                                        contentDescription = "复制端点",
                                        tint = MiuixTheme.colorScheme.onSurface
                                    )
                                }
                                IconButton(onClick = { showQrDialog = true }) {
                                    Icon(
                                        imageVector = Icons.Rounded.QrCode2,
                                        contentDescription = "局域网二维码",
                                        tint = MiuixTheme.colorScheme.onSurface
                                    )
                                }
                            }
                        }
                    }
                }
            }

            item {
                SmallTitle(text = "服务控制与鉴权")
                Card(modifier = Modifier.fillMaxWidth()) {
                    // Masked Bearer Token Row
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Bearer 鉴权令牌",
                                fontSize = 13.sp,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = if (showTokenPlain) token else maskedToken,
                                fontSize = 13.sp,
                                fontFamily = FontFamily.Monospace,
                                color = MiuixTheme.colorScheme.onSurface
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            IconButton(onClick = { showTokenPlain = !showTokenPlain }) {
                                Icon(
                                    imageVector = if (showTokenPlain) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                    contentDescription = if (showTokenPlain) "隐藏令牌" else "显示令牌",
                                    tint = MiuixTheme.colorScheme.onSurface
                                )
                            }
                            IconButton(onClick = { actions.onCopyText("Bearer Token", token) }) {
                                Icon(
                                    imageVector = Icons.Rounded.ContentCopy,
                                    contentDescription = "复制令牌",
                                    tint = MiuixTheme.colorScheme.onSurface
                                )
                            }
                        }
                    }

                    HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))

                    SwitchPreference(
                        checked = uiState.mcpRunning,
                        onCheckedChange = { actions.onToggleMcpServer(it) },
                        title = "本地 MCP 服务",
                        summary = if (uiState.mcpRunning) {
                            "监听端口 ${uiState.settings.mcpPort} · Bearer 鉴权已启用"
                        } else {
                            "已停止，点击开启 Streamable HTTP 服务端"
                        }
                    )

                    HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))

                    SwitchPreference(
                        checked = uiState.tunnel.running,
                        onCheckedChange = { actions.onToggleTunnel(it) },
                        title = "Cloudflare 命名隧道",
                        summary = when {
                            uiState.tunnel.running && uiState.settings.cfBoundDomain.isNotBlank() ->
                                "公网域名：${uiState.settings.cfBoundDomain}"
                            uiState.tunnel.running -> uiState.tunnel.statusText
                            uiState.settings.cfHasToken -> "已配置 Token (${uiState.settings.cfTokenShortId})"
                            else -> "未配置 Token，点下方入口快速绑定"
                        }
                    )

                    HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))

                    // 3-Stage Self-Check Strip
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { actions.onRunSelfCheck() }
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "三段连通性自检",
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                                color = MiuixTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "点击检测",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                color = MiuixTheme.colorScheme.primary
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            StagePill("本地端口", uiState.tunnel.selfCheck.localPort, Modifier.weight(1f))
                            StagePill("隧道进程", uiState.tunnel.selfCheck.tunnelReady, Modifier.weight(1f))
                            StagePill("公网连通", uiState.tunnel.selfCheck.publicDomain, Modifier.weight(1f))
                        }
                        AnimatedVisibility(visible = uiState.tunnel.selfCheck.detail.isNotBlank()) {
                            Text(
                                text = uiState.tunnel.selfCheck.detail,
                                fontSize = 12.sp,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                            )
                        }
                    }
                }
            }

            item {
                SmallTitle(text = "快捷配置")
                Card(modifier = Modifier.fillMaxWidth()) {
                    ArrowPreference(
                        title = "一键复制客户端配置",
                        summary = "Cursor / OpenCode / Gemini CLI / Claude Desktop",
                        onClick = { showClientDialog = true }
                    )
                    HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                    ArrowPreference(
                        title = "配置 Cloudflare 隧道与绑定域名",
                        summary = if (uiState.settings.cfBoundDomain.isNotBlank()) {
                            uiState.settings.cfBoundDomain
                        } else {
                            "仅需输入 Token 与绑定域名两项"
                        },
                        onClick = { onNavigate(SubRoute.CLOUDFLARE) }
                    )
                }
            }
        }
    }

    // Scannable LAN QR Code Dialog
    OverlayDialog(
        show = showQrDialog,
        title = "局域网配对二维码",
        summary = "同局域网设备扫描可获取 MCP 地址与鉴权信息。",
        onDismissRequest = { showQrDialog = false }
    ) {
        val qrPayload = remember(lanEndpoint, uiState.settings.mcpBearerToken) {
            """{"url":"$lanEndpoint","token":"${uiState.settings.mcpBearerToken}"}"""
        }
        val qrBitmap = remember(qrPayload) { generateQrCodeBitmap(qrPayload, 512) }
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (qrBitmap != null) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color.White)
                        .padding(14.dp)
                ) {
                    Image(
                        bitmap = qrBitmap,
                        contentDescription = "MCP 配对二维码",
                        modifier = Modifier.size(200.dp)
                    )
                }
            }
            Text(
                text = lanEndpoint,
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary
            )
            TextButton(
                text = "关闭",
                onClick = { showQrDialog = false },
                modifier = Modifier.fillMaxWidth()
            )
        }
    }

    // 1-Tap MCP Client Config Dialog
    OverlayDialog(
        show = showClientDialog,
        title = "复制客户端配置",
        summary = "当前目标地址：$publicEndpoint",
        onDismissRequest = { showClientDialog = false }
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ClientPreset.entries.forEach { preset ->
                Button(
                    onClick = {
                        actions.onCopyClientConfig(preset)
                        showClientDialog = false
                    },
                    modifier = Modifier.fillMaxWidth(),
                    colors = if (preset == ClientPreset.CURSOR) {
                        ButtonDefaults.buttonColorsPrimary()
                    } else {
                        ButtonDefaults.buttonColors()
                    }
                ) {
                    Text(
                        text = "${preset.label}（${preset.configFileHint}）",
                        fontSize = 13.sp,
                        color = if (preset == ClientPreset.CURSOR) {
                            MiuixTheme.colorScheme.onPrimary
                        } else {
                            MiuixTheme.colorScheme.onSurface
                        }
                    )
                }
            }
            TextButton(
                text = "取消",
                onClick = { showClientDialog = false },
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

@Composable
private fun ServiceStatusTile(
    title: String,
    active: Boolean,
    detail: String,
    isDark: Boolean,
    modifier: Modifier = Modifier
) {
    val dotColor = if (active) Color(0xFF34C759) else MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.4f)
    val bgTint = if (active) {
        Color(0xFF34C759).copy(alpha = if (isDark) 0.14f else 0.08f)
    } else {
        MiuixTheme.colorScheme.surface
    }
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .background(bgTint)
            .border(
                width = 0.6.dp,
                color = if (active) Color(0xFF34C759).copy(alpha = 0.35f)
                else MiuixTheme.colorScheme.outline.copy(alpha = 0.18f),
                shape = RoundedCornerShape(16.dp)
            )
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(dotColor)
            )
            Text(
                text = title,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary
            )
        }
        Text(
            text = detail,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
            fontFamily = FontFamily.Monospace,
            color = MiuixTheme.colorScheme.onSurface
        )
    }
}

@Composable
private fun StagePill(
    label: String,
    stage: CheckStage,
    modifier: Modifier = Modifier
) {
    val targetColor = when (stage) {
        CheckStage.PASSED -> Color(0xFF1DB954)
        CheckStage.FAILED -> Color(0xFFE53935)
        CheckStage.CHECKING -> Color(0xFFF59E0B)
        CheckStage.IDLE -> MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.45f)
    }
    val indicatorColor by animateColorAsState(
        targetValue = targetColor,
        animationSpec = tween(220),
        label = "stage_pill_color"
    )
    val bgTint = if (stage == CheckStage.IDLE) {
        MiuixTheme.colorScheme.surface
    } else {
        targetColor.copy(alpha = 0.12f)
    }
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(bgTint)
            .border(
                width = 0.6.dp,
                color = if (stage == CheckStage.IDLE) MiuixTheme.colorScheme.outline.copy(alpha = 0.15f)
                else targetColor.copy(alpha = 0.30f),
                shape = RoundedCornerShape(12.dp)
            )
            .padding(horizontal = 9.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        when (stage) {
            CheckStage.PASSED -> Icon(
                imageVector = Icons.Rounded.CheckCircle,
                contentDescription = null,
                tint = indicatorColor,
                modifier = Modifier.size(13.dp)
            )
            CheckStage.FAILED -> Icon(
                imageVector = Icons.Rounded.Cancel,
                contentDescription = null,
                tint = indicatorColor,
                modifier = Modifier.size(13.dp)
            )
            else -> Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(indicatorColor)
            )
        }
        Text(
            text = label,
            fontSize = 12.sp,
            color = MiuixTheme.colorScheme.onSurface
        )
    }
}
