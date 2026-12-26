package com.meowvd.studio.ui

import androidx.compose.ui.graphics.ImageBitmap
import com.meowvd.studio.core.AppSettings
import com.meowvd.studio.core.PrivilegeSnapshot
import com.meowvd.studio.model.AuditEntry
import com.meowvd.studio.model.DisplayMetrics
import com.meowvd.studio.model.HookEvent
import com.meowvd.studio.model.PendingApproval
import com.meowvd.studio.tunnel.TunnelState

enum class SubRoute {
    NONE,
    CLOUDFLARE,
    FILES,
    TERMINAL,
    HOOK_LAB
}

enum class ClientPreset(val label: String, val configFileHint: String) {
    CURSOR("Cursor", "~/.cursor/mcp.json"),
    OPENCODE("OpenCode", "opencode.json"),
    GEMINI("Gemini CLI", "~/.gemini/settings.json"),
    CLAUDE("Claude Desktop", "claude_desktop_config.json")
}

data class FileItem(
    val name: String,
    val path: String,
    val isDirectory: Boolean,
    val sizeBytes: Long = 0L
)

data class StudioUiState(
    val settings: AppSettings = AppSettings(),
    val privilege: PrivilegeSnapshot = PrivilegeSnapshot(),
    val display: DisplayMetrics = DisplayMetrics(),
    val previewFrame: ImageBitmap? = null,
    val mcpRunning: Boolean = false,
    val lanIp: String = "127.0.0.1",
    val tunnel: TunnelState = TunnelState(),
    val pendingApprovals: List<PendingApproval> = emptyList(),
    val auditLog: List<AuditEntry> = emptyList(),
    val hookEvents: List<HookEvent> = emptyList(),
    val shellOutput: String = "",
    val currentDir: String = "/sdcard",
    val files: List<FileItem> = emptyList(),
    val toastMessage: String? = null,
    val appVersion: String = "2.1.0"
)

interface StudioActions {
    fun onToggleVirtualDisplay(start: Boolean)
    fun onVirtualTap(x: Float, y: Float)
    fun onVirtualSwipe(startX: Float, startY: Float, endX: Float, endY: Float, durationMs: Int)
    fun onSendKey(keyName: String)
    fun onTakeScreenshot()
    fun onLaunchApp(packageName: String)

    fun onToggleMcpServer(enabled: Boolean)
    fun onToggleTunnel(enabled: Boolean)
    fun onRunSelfCheck()
    fun onCopyText(label: String, text: String)
    fun onCopyClientConfig(preset: ClientPreset)

    fun onSaveCloudflareConfig(
        rawToken: String?,
        domain: String,
        protocol: String,
        localPort: Int,
        autoStart: Boolean
    )
    fun onClearCloudflareToken()

    fun onRequestShizuku()
    fun onAutoRequestShizukuChange(enabled: Boolean)
    fun onAutoStartOnBootChange(enabled: Boolean)
    fun onAutoStartMcpChange(enabled: Boolean)
    fun onApplyKeepAliveWhitelist()
    fun onOpenBatterySettings()
    fun onOpenHyperOsAutostartSettings()
    fun onOpenOverlayPermissionSettings()

    fun onUpdateMcpPort(port: Int)
    fun onRotateBearerToken()

    fun onUpdateResolution(width: Int, height: Int, dpi: Int)
    fun onRotateVirtualDisplay()
    fun onUpdateTargetFps(fps: Int)
    fun onUpdateKeepScreenAwake(enabled: Boolean)
    fun onUpdateTouchHaptics(enabled: Boolean)

    fun onUpdateThemeMode(mode: String)
    fun onExportDiagnostics()

    fun onRequestStoragePermission()
    fun onOpenDirectory(path: String)

    fun onRunShellCommand(command: String)
    fun onClearShellOutput()
    fun onClearAuditLog()

    fun onUpdateHookConfig(
        enabled: Boolean,
        lifecycle: Boolean,
        touch: Boolean,
        webView: Boolean,
        targetPackages: String
    )
    fun onClearHookEvents()

    fun onApproveOnce(approvalId: String)
    fun onApproveSession(approvalId: String)
    fun onDenyApproval(approvalId: String)
    fun onDismissToast()
}
