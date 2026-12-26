package com.meowvd.studio

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.meowvd.studio.model.ApprovalDecision
import com.meowvd.studio.ui.ClientPreset
import com.meowvd.studio.ui.MeowApp
import com.meowvd.studio.ui.StudioActions
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val vm: AppViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        // Non-intrusive single cold-start notification permission request after Shizuku settles
        lifecycleScope.launch {
            delay(900L)
            vm.privilegeManager.maybeRequestNotificationsOnce(this@MainActivity)
        }

        val actions = object : StudioActions {
            override fun onToggleVirtualDisplay(start: Boolean) = vm.toggleVirtualDisplay(start)
            override fun onVirtualTap(x: Float, y: Float) = vm.virtualTap(x, y)
            override fun onVirtualSwipe(startX: Float, startY: Float, endX: Float, endY: Float, durationMs: Int) =
                vm.virtualSwipe(startX, startY, endX, endY, durationMs)
            override fun onSendKey(keyName: String) = vm.sendKey(keyName)
            override fun onTakeScreenshot() = vm.takeScreenshot()
            override fun onLaunchApp(packageName: String) = vm.launchAppOnVd(packageName)

            override fun onToggleMcpServer(enabled: Boolean) = vm.toggleMcpServer(enabled)
            override fun onToggleTunnel(enabled: Boolean) = vm.toggleTunnel(enabled)
            override fun onRunSelfCheck() = vm.runSelfCheck()
            override fun onCopyText(label: String, text: String) = vm.copyText(label, text)
            override fun onCopyClientConfig(preset: ClientPreset) = vm.copyClientConfig(preset)

            override fun onSaveCloudflareConfig(
                rawToken: String?,
                domain: String,
                protocol: String,
                localPort: Int,
                autoStart: Boolean
            ) = vm.saveCloudflareConfig(rawToken, domain, protocol, localPort, autoStart)

            override fun onClearCloudflareToken() = vm.clearCloudflareToken()

            override fun onRequestShizuku() {
                val msg = vm.privilegeManager.requestShizukuPermissionManually(this@MainActivity)
                vm.showToast(msg)
            }
            override fun onAutoRequestShizukuChange(enabled: Boolean) =
                vm.settingsStore.updateAutoRequestShizuku(enabled)
            override fun onAutoStartOnBootChange(enabled: Boolean) =
                vm.settingsStore.updateAutoStartOnBoot(enabled)
            override fun onAutoStartMcpChange(enabled: Boolean) =
                vm.settingsStore.updateAutoStartMcp(enabled)
            override fun onApplyKeepAliveWhitelist() = vm.applyKeepAliveWhitelist()
            override fun onOpenBatterySettings() {
                vm.privilegeManager.openBatteryOptimizationSettings(this@MainActivity)
            }
            override fun onOpenHyperOsAutostartSettings() {
                vm.privilegeManager.openHyperOsKeepAliveSettings(this@MainActivity)
            }
            override fun onOpenOverlayPermissionSettings() {
                com.meowvd.studio.overlay.AnnotationOverlayService.openOverlayPermissionSettings(this@MainActivity)
            }

            override fun onUpdateMcpPort(port: Int) {
                vm.settingsStore.updateMcpPort(port)
                vm.showToast("MCP 端口已更新为 $port")
            }
            override fun onRotateBearerToken() = vm.rotateBearerToken()

            override fun onUpdateResolution(width: Int, height: Int, dpi: Int) =
                vm.updateResolutionLive(width, height, dpi)
            override fun onRotateVirtualDisplay() = vm.rotateVirtualDisplay()
            override fun onUpdateTargetFps(fps: Int) = vm.settingsStore.updateVirtualDisplay(fps = fps)
            override fun onUpdateKeepScreenAwake(enabled: Boolean) =
                vm.updateKeepAwakeLive(enabled)
            override fun onUpdateTouchHaptics(enabled: Boolean) =
                vm.settingsStore.updateVirtualDisplay(haptics = enabled)

            override fun onUpdateThemeMode(mode: String) = vm.settingsStore.updateThemeMode(mode)
            override fun onExportDiagnostics() = vm.exportDiagnostics()

            override fun onRequestStoragePermission() {
                vm.privilegeManager.openAllFilesAccessSettings(this@MainActivity)
            }
            override fun onOpenDirectory(path: String) = vm.loadDirectory(path)

            override fun onRunShellCommand(command: String) = vm.runShellCommand(command)
            override fun onClearShellOutput() = vm.clearShellOutput()
            override fun onClearAuditLog() = vm.mcpEngine.clearAuditLog()

            override fun onUpdateHookConfig(
                enabled: Boolean,
                lifecycle: Boolean,
                touch: Boolean,
                webView: Boolean,
                targetPackages: String
            ) {
                vm.settingsStore.updateHookConfig(enabled, lifecycle, touch, webView, targetPackages)
                vm.showToast("Hook 配置已实时同步")
            }
            override fun onClearHookEvents() = vm.mcpEngine.clearHookEvents()

            override fun onApproveOnce(approvalId: String) =
                vm.mcpEngine.resolveApproval(approvalId, ApprovalDecision.APPROVE_ONCE)
            override fun onApproveSession(approvalId: String) =
                vm.mcpEngine.resolveApproval(approvalId, ApprovalDecision.APPROVE_SESSION)
            override fun onDenyApproval(approvalId: String) =
                vm.mcpEngine.resolveApproval(approvalId, ApprovalDecision.DENY)
            override fun onDismissToast() = vm.dismissToast()
        }

        setContent {
            val uiState by vm.uiState.collectAsStateWithLifecycle()
            MeowApp(uiState = uiState, actions = actions)
        }
    }

    override fun onResume() {
        super.onResume()
        vm.onResumeRefresh()
    }
}
