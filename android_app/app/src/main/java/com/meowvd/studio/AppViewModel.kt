package com.meowvd.studio

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.graphics.BitmapFactory
import android.os.Environment
import android.os.IBinder
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.meowvd.studio.core.PrivilegeBackend
import com.meowvd.studio.core.PrivilegeManager
import com.meowvd.studio.core.SettingsStore
import com.meowvd.studio.model.DisplayMetrics
import com.meowvd.studio.net.McpServerEngine
import com.meowvd.studio.net.VdDaemonClient
import com.meowvd.studio.service.MeowBackgroundService
import com.meowvd.studio.service.MeowShellService
import com.meowvd.studio.tunnel.CfTokenValidator
import com.meowvd.studio.tunnel.CloudflaredManager
import com.meowvd.studio.tunnel.McpClientConfigGenerator
import com.meowvd.studio.tunnel.TokenValidationResult
import com.meowvd.studio.ui.ClientPreset
import com.meowvd.studio.ui.FileItem
import com.meowvd.studio.ui.StudioUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import rikka.shizuku.Shizuku
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface

class AppViewModel(application: Application) : AndroidViewModel(application) {

    private val appCtx = application.applicationContext
    val settingsStore = SettingsStore(appCtx)
    val daemonClient = VdDaemonClient()
    val cloudflaredManager = CloudflaredManager(appCtx)

    @Volatile
    private var shellService: IMeowShellService? = null

    @Volatile
    private var boundUserServiceArgs: Shizuku.UserServiceArgs? = null

    private val userServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            shellService = IMeowShellService.Stub.asInterface(service)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            shellService = null
        }
    }

    val privilegeManager = PrivilegeManager(
        context = appCtx,
        autoRequestShizukuProvider = { settingsStore.settings.value.autoRequestShizuku },
        onPrivilegeGranted = { bindShellUserService() }
    )

    val mcpEngine = McpServerEngine(
        daemon = daemonClient,
        sandboxRootProvider = {
            File(Environment.getExternalStorageDirectory(), "MeowVD").apply { mkdirs() }
        },
        bearerTokenProvider = { settingsStore.settings.value.mcpBearerToken },
        allowProxiedProvider = { cloudflaredManager.state.value.running },
        targetFpsProvider = { settingsStore.settings.value.vdFps },
        targetQualityProvider = { settingsStore.settings.value.vdQuality },
        shellExecutor = { cmd -> execPrivilegedShell(cmd) }
    )

    private val _displayMetrics = MutableStateFlow(DisplayMetrics())
    private val _previewFrame = MutableStateFlow<ImageBitmap?>(null)
    private val _shellOutput = MutableStateFlow("")
    private val _currentDir = MutableStateFlow(Environment.getExternalStorageDirectory().absolutePath)
    private val _files = MutableStateFlow<List<FileItem>>(emptyList())
    private val _toastMessage = MutableStateFlow<String?>(null)
    private val _lanIp = MutableStateFlow(detectLanIpv4())

    private val _uiState = MutableStateFlow(
        StudioUiState(
            lanIp = _lanIp.value,
            appVersion = BuildConfig.VERSION_NAME
        )
    )
    val uiState: StateFlow<StudioUiState> = _uiState.asStateFlow()

    private var previewJob: Job? = null

    init {
        privilegeManager.registerShizukuListeners()
        observeStateFlows()
        loadDirectory(_currentDir.value)
        if (settingsStore.settings.value.autoStartMcp) {
            toggleMcpServer(true)
        }
    }

    private fun observeStateFlows() {
        viewModelScope.launch {
            combine(
                settingsStore.settings,
                privilegeManager.snapshot,
                _displayMetrics,
                _previewFrame,
                mcpEngine.running
            ) { s, p, d, frame, mcp ->
                CoreSlice(s, p, d, frame, mcp)
            }.collect { slice ->
                _uiState.update { current ->
                    current.copy(
                        settings = slice.settings,
                        privilege = slice.privilege,
                        display = slice.display,
                        previewFrame = slice.previewFrame,
                        mcpRunning = slice.mcpRunning
                    )
                }
            }
        }

        viewModelScope.launch {
            combine(
                cloudflaredManager.state,
                mcpEngine.pendingApprovals,
                mcpEngine.auditLog,
                mcpEngine.hookEvents,
                _lanIp
            ) { tunnel, approvals, audit, hooks, ip ->
                OpsSlice(tunnel, approvals, audit, hooks, ip)
            }.collect { slice ->
                _uiState.update { current ->
                    current.copy(
                        tunnel = slice.tunnel,
                        pendingApprovals = slice.approvals,
                        auditLog = slice.audit,
                        hookEvents = slice.hooks,
                        lanIp = slice.lanIp
                    )
                }
            }
        }

        viewModelScope.launch {
            combine(
                _shellOutput,
                _currentDir,
                _files,
                _toastMessage
            ) { shell, dir, files, toast ->
                ToolSlice(shell, dir, files, toast)
            }.collect { slice ->
                _uiState.update { current ->
                    current.copy(
                        shellOutput = slice.shell,
                        currentDir = slice.dir,
                        files = slice.files,
                        toastMessage = slice.toast
                    )
                }
            }
        }
    }

    fun onResumeRefresh() {
        privilegeManager.refresh()
        viewModelScope.launch(Dispatchers.IO) {
            _lanIp.value = detectLanIpv4()
        }
        if (privilegeManager.snapshot.value.backend != PrivilegeBackend.NONE && shellService == null) {
            bindShellUserService()
        }
    }

    private fun bindShellUserService() {
        runCatching {
            val args = Shizuku.UserServiceArgs(
                ComponentName(BuildConfig.APPLICATION_ID, MeowShellService::class.java.name)
            )
                .daemon(false)
                .processNameSuffix("meowvd_privileged")
                .debuggable(BuildConfig.DEBUG)
                .version(BuildConfig.VERSION_CODE)
                .tag("meowvd_shell_service")
            boundUserServiceArgs = args
            Shizuku.bindUserService(args, userServiceConnection)
        }
    }

    fun toggleVirtualDisplay(start: Boolean) {
        viewModelScope.launch {
            if (start) {
                val s = settingsStore.settings.value
                val dexPath = stageDaemonDex()
                val svc = shellService
                if (svc != null) {
                    withContext(Dispatchers.IO) {
                        runCatching { svc.startDaemon(dexPath, "127.0.0.1:18765") }
                    }
                    delay(600L)
                }
                val res = runCatching {
                    daemonClient.createOrGetDisplay(
                        width = s.vdWidth,
                        height = s.vdHeight,
                        dpi = s.vdDpi
                    )
                }
                if (res.isSuccess) {
                    val obj = res.getOrThrow()
                    val dw = obj["width"]?.jsonPrimitive?.intOrNull ?: s.vdWidth
                    val dh = obj["height"]?.jsonPrimitive?.intOrNull ?: s.vdHeight
                    val ddpi = obj["dpi"]?.jsonPrimitive?.intOrNull ?: s.vdDpi
                    val rot = obj["rotation"]?.jsonPrimitive?.intOrNull ?: 0
                    runCatching { daemonClient.setDisplayMode(keepAwake = s.vdKeepAwake) }
                    _displayMetrics.value = DisplayMetrics(
                        running = true,
                        displayId = obj["android_display_id"]?.jsonPrimitive?.intOrNull ?: 1,
                        width = dw,
                        height = dh,
                        dpi = ddpi,
                        rotation = rot,
                        fps = s.vdFps,
                        backend = "vd-daemon"
                    )
                    MeowBackgroundService.startOrUpdate(appCtx, "虚拟屏运行中 · ${dw}×${dh}")
                    startPreviewLoop()
                    showToast("虚拟屏已启动 (${dw}×${dh})")
                } else {
                    showToast("启动失败：请先授权 Shizuku 并确保守护进程可用")
                }
            } else {
                previewJob?.cancel()
                previewJob = null
                _previewFrame.value = null
                _displayMetrics.update { it.copy(running = false, fps = 0, backend = "stopped") }
                withContext(Dispatchers.IO) {
                    runCatching { shellService?.stopDaemon() }
                }
                if (!mcpEngine.running.value) MeowBackgroundService.stop(appCtx)
                showToast("虚拟屏已停止")
            }
        }
    }

    private fun startPreviewLoop() {
        previewJob?.cancel()
        previewJob = viewModelScope.launch(Dispatchers.IO) {
            while (isActive && _displayMetrics.value.running) {
                val s = settingsStore.settings.value
                val intervalMs = (1000L / s.vdFps.coerceIn(1, 30)).coerceAtLeast(33L)
                val t0 = System.currentTimeMillis()
                runCatching {
                    val shot = daemonClient.captureScreenshot(
                        format = "jpeg",
                        quality = s.vdQuality,
                        maxDimension = 960
                    )
                    val bmp = BitmapFactory.decodeByteArray(shot.jpegBytes, 0, shot.jpegBytes.size)
                    if (bmp != null) {
                        _previewFrame.value = bmp.asImageBitmap()
                        val latency = System.currentTimeMillis() - t0
                        _displayMetrics.update {
                            it.copy(
                                width = if (shot.displayWidth > 0) shot.displayWidth else it.width,
                                height = if (shot.displayHeight > 0) shot.displayHeight else it.height,
                                rotation = shot.rotation,
                                latencyMs = latency
                            )
                        }
                    }
                }
                val elapsed = System.currentTimeMillis() - t0
                delay((intervalMs - elapsed).coerceAtLeast(16L))
            }
        }
    }

    fun virtualTap(x: Float, y: Float) {
        viewModelScope.launch { runCatching { daemonClient.tap(x, y) } }
    }

    fun virtualSwipe(sx: Float, sy: Float, ex: Float, ey: Float, dur: Int) {
        viewModelScope.launch { runCatching { daemonClient.swipe(sx, sy, ex, ey, dur) } }
    }

    fun updateResolutionLive(width: Int, height: Int, dpi: Int) {
        settingsStore.updateVirtualDisplay(width = width, height = height, dpi = dpi)
        if (!_displayMetrics.value.running) {
            showToast("已保存分辨率预设 ${width}×${height}（启动后生效）")
            return
        }
        viewModelScope.launch {
            val res = runCatching {
                daemonClient.setDisplayMode(width = width, height = height, dpi = dpi)
            }
            if (res.isSuccess) {
                val obj = res.getOrThrow()
                val nw = obj["width"]?.jsonPrimitive?.intOrNull ?: width
                val nh = obj["height"]?.jsonPrimitive?.intOrNull ?: height
                val nd = obj["dpi"]?.jsonPrimitive?.intOrNull ?: dpi
                val rot = obj["rotation"]?.jsonPrimitive?.intOrNull ?: _displayMetrics.value.rotation
                _displayMetrics.update { it.copy(width = nw, height = nh, dpi = nd, rotation = rot) }
                MeowBackgroundService.startOrUpdate(appCtx, "虚拟屏运行中 · ${nw}×${nh}")
                showToast("已实时切换为 ${nw}×${nh} (${nd}dpi)")
            } else {
                showToast("实时修改分辨率失败：${res.exceptionOrNull()?.message ?: "守护进程未响应"}")
            }
        }
    }

    fun rotateVirtualDisplay() {
        val cur = _displayMetrics.value
        val s = settingsStore.settings.value
        val baseW = if (cur.running) cur.width else s.vdWidth
        val baseH = if (cur.running) cur.height else s.vdHeight
        val nextW = baseH
        val nextH = baseW
        val nextRot = if (cur.rotation == 90 || cur.rotation == 270) 0 else 90
        settingsStore.updateVirtualDisplay(width = nextW, height = nextH)
        if (!cur.running) {
            showToast("已切换默认方向为 ${nextW}×${nextH}")
            return
        }
        viewModelScope.launch {
            val res = runCatching { daemonClient.setDisplayMode(rotation = nextRot) }
            if (res.isSuccess) {
                val obj = res.getOrThrow()
                val nw = obj["width"]?.jsonPrimitive?.intOrNull ?: nextW
                val nh = obj["height"]?.jsonPrimitive?.intOrNull ?: nextH
                val rot = obj["rotation"]?.jsonPrimitive?.intOrNull ?: nextRot
                _displayMetrics.update { it.copy(width = nw, height = nh, rotation = rot) }
                MeowBackgroundService.startOrUpdate(appCtx, "虚拟屏运行中 · ${nw}×${nh}")
                showToast(if (nw > nh) "已实时切换横屏 (${nw}×${nh})" else "已实时切换竖屏 (${nw}×${nh})")
            } else {
                showToast("横竖屏切换失败：${res.exceptionOrNull()?.message ?: "守护进程未响应"}")
            }
        }
    }

    fun updateKeepAwakeLive(enabled: Boolean) {
        settingsStore.updateVirtualDisplay(keepAwake = enabled)
        if (_displayMetrics.value.running) {
            viewModelScope.launch { runCatching { daemonClient.setDisplayMode(keepAwake = enabled) } }
        }
    }

    fun sendKey(keyName: String) {
        viewModelScope.launch { runCatching { daemonClient.sendKeys(listOf(keyName)) } }
    }

    fun takeScreenshot() {
        viewModelScope.launch(Dispatchers.IO) {
            val res = runCatching {
                val shot = daemonClient.captureScreenshot(format = "jpeg", quality = 90, maxDimension = 1280)
                val outDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "MeowVD")
                outDir.mkdirs()
                val f = File(outDir, "vd_${System.currentTimeMillis()}.jpg")
                f.writeBytes(shot.jpegBytes)
                f.name
            }
            if (res.isSuccess) showToast("截图已保存：${res.getOrThrow()}")
            else showToast("截屏失败：${res.exceptionOrNull()?.message ?: "未知错误"}")
        }
    }

    fun launchAppOnVd(packageName: String) {
        viewModelScope.launch {
            val ok = runCatching { daemonClient.launchApp(packageName) }.isSuccess
            showToast(if (ok) "已在虚拟屏启动 $packageName" else "启动失败：$packageName")
        }
    }

    fun toggleMcpServer(enabled: Boolean) {
        viewModelScope.launch {
            val s = settingsStore.settings.value
            if (enabled) {
                val started = runCatching { mcpEngine.start(s.mcpPort) }.isSuccess
                if (started) {
                    MeowBackgroundService.startOrUpdate(appCtx, "MCP 服务运行中 · :${s.mcpPort}")
                    showToast("本地 MCP 服务已启动 (:${s.mcpPort})")
                    if (s.autoStartTunnel && s.cfHasToken) {
                        toggleTunnel(true)
                    }
                } else {
                    showToast("MCP 服务启动失败，端口 ${s.mcpPort} 可能被占用")
                }
            } else {
                mcpEngine.stop()
                if (!_displayMetrics.value.running) MeowBackgroundService.stop(appCtx)
                showToast("本地 MCP 服务已停止")
            }
        }
    }

    fun toggleTunnel(enabled: Boolean) {
        viewModelScope.launch {
            if (enabled) {
                val token = settingsStore.readCfToken()
                if (token.isBlank()) {
                    showToast("请先在设置中填写 Cloudflare Tunnel Token")
                    return@launch
                }
                val s = settingsStore.settings.value
                val ok = cloudflaredManager.start(token, s.cfProtocol)
                showToast(if (ok) "Cloudflare 隧道已拉起" else "隧道启动失败：${cloudflaredManager.state.value.lastError}")
            } else {
                cloudflaredManager.stop()
                showToast("Cloudflare 隧道已停止")
            }
        }
    }

    fun runSelfCheck() {
        viewModelScope.launch {
            val s = settingsStore.settings.value
            val result = cloudflaredManager.runSelfCheck(s.mcpPort, s.cfBoundDomain)
            showToast(result.detail)
        }
    }

    fun saveCloudflareConfig(
        rawToken: String?,
        domain: String,
        protocol: String,
        localPort: Int,
        autoStart: Boolean
    ) {
        if (!rawToken.isNullOrBlank()) {
            when (val res = CfTokenValidator.validate(rawToken)) {
                is TokenValidationResult.Valid -> {
                    settingsStore.saveCfToken(res.cleanToken, res.shortTunnelId)
                }
                is TokenValidationResult.Invalid -> {
                    showToast("Token 校验未通过：${res.reason}")
                    return
                }
            }
        }
        settingsStore.updateCfBoundDomain(domain)
        settingsStore.updateCfProtocol(protocol)
        settingsStore.updateMcpPort(localPort)
        settingsStore.updateAutoStartTunnel(autoStart)
        showToast("Cloudflare 隧道配置已保存")
    }

    fun clearCloudflareToken() {
        viewModelScope.launch {
            cloudflaredManager.stop()
            settingsStore.clearCfToken()
            showToast("已清除本地保存的 Cloudflare Token")
        }
    }

    fun copyText(label: String, text: String) {
        val cm = appCtx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        showToast("已复制 $label")
    }

    fun copyClientConfig(preset: ClientPreset) {
        val s = settingsStore.settings.value
        val endpoint = if (s.cfBoundDomain.isNotBlank()) {
            "https://${s.cfBoundDomain}/mcp"
        } else {
            "http://${_lanIp.value}:${s.mcpPort}/mcp"
        }
        val json = when (preset) {
            ClientPreset.CURSOR -> McpClientConfigGenerator.buildCursorConfig(endpoint, s.mcpBearerToken)
            ClientPreset.OPENCODE -> McpClientConfigGenerator.buildOpenCodeConfig(endpoint, s.mcpBearerToken)
            ClientPreset.GEMINI -> McpClientConfigGenerator.buildGeminiCliConfig(endpoint, s.mcpBearerToken)
            ClientPreset.CLAUDE -> McpClientConfigGenerator.buildClaudeDesktopConfig(endpoint, s.mcpBearerToken)
        }
        copyText("${preset.label} 配置", json)
    }

    fun applyKeepAliveWhitelist() {
        viewModelScope.launch {
            if (privilegeManager.snapshot.value.backend == PrivilegeBackend.NONE) {
                showToast("请先授权 Shizuku 后再执行一键保活")
                return@launch
            }
            val result = privilegeManager.grantAllKeepAlive { cmd -> execPrivilegedShell(cmd) }
            showToast("一键保活完成：${result.succeededCount}/${result.totalCount} 项已放行")
        }
    }

    fun rotateBearerToken() {
        val token = settingsStore.rotateBearerToken()
        copyText("新 Bearer Token", token)
    }

    fun exportDiagnostics() {
        val s = settingsStore.settings.value
        val p = privilegeManager.snapshot.value
        val d = _displayMetrics.value
        val summary = buildString {
            appendLine("Meow VD Studio v${BuildConfig.VERSION_NAME}")
            appendLine("Privilege: ${p.backend} (uid=${p.shizukuUid}, binder=${p.shizukuBinderAlive})")
            appendLine("BatteryIgnored: ${p.batteryIgnored}, Xiaomi: ${p.isXiaomi}, AutoStart: ${p.hyperOsAutoStartAllowed}")
            appendLine("VirtualDisplay: running=${d.running}, ${d.width}x${d.height}@${d.dpi}dpi, latency=${d.latencyMs}ms")
            appendLine("MCP: running=${mcpEngine.running.value}, port=${s.mcpPort}")
            appendLine("Tunnel: running=${cloudflaredManager.state.value.running}, domain=${s.cfBoundDomain.ifBlank { "<unset>" }}, proto=${s.cfProtocol}")
        }
        copyText("诊断摘要", summary)
    }

    fun loadDirectory(path: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val dir = File(path)
            if (dir.exists() && dir.isDirectory) {
                val list = dir.listFiles()
                    ?.sortedWith(compareByDescending<File> { it.isDirectory }.thenBy { it.name.lowercase() })
                    ?.map { FileItem(it.name, it.absolutePath, it.isDirectory, if (it.isFile) it.length() else 0L) }
                    .orEmpty()
                _currentDir.value = dir.absolutePath
                _files.value = list
            }
        }
    }

    fun runShellCommand(command: String) {
        viewModelScope.launch {
            val (code, out) = execPrivilegedShell(command)
            _shellOutput.update { prev ->
                val block = "$ $command\n[exit=$code]\n$out\n"
                (prev + block).takeLast(16_000)
            }
        }
    }

    fun clearShellOutput() {
        _shellOutput.value = ""
    }

    fun showToast(msg: String) {
        _toastMessage.value = msg
    }

    fun dismissToast() {
        _toastMessage.value = null
    }

    private suspend fun execPrivilegedShell(command: String): Pair<Int, String> = withContext(Dispatchers.IO) {
        val svc = shellService
        if (svc != null) {
            val raw = runCatching { svc.execCommand(command) }.getOrDefault("EXIT=-1\nUserService IPC failed")
            val firstLine = raw.substringBefore("\n")
            val exitCode = firstLine.removePrefix("EXIT=").toIntOrNull() ?: -1
            val body = raw.substringAfter("\n", "")
            return@withContext exitCode to body
        }
        runCatching {
            val proc = ProcessBuilder("/system/bin/sh", "-c", command).redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().readText()
            val code = proc.waitFor()
            code to out
        }.getOrElse { t -> -1 to (t.message ?: t.javaClass.simpleName) }
    }

    private suspend fun stageDaemonDex(): String = withContext(Dispatchers.IO) {
        val target = File(appCtx.filesDir, "vd-daemon.dex")
        runCatching {
            appCtx.assets.open("vd-daemon.dex").use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
            target.setReadable(true, false)
        }
        target.absolutePath
    }

    private fun detectLanIpv4(): String {
        return runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback) continue
                for (addr in iface.inetAddresses.toList()) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress
                        if (!ip.isNullOrBlank()) return ip
                    }
                }
            }
            "127.0.0.1"
        }.getOrDefault("127.0.0.1")
    }

    override fun onCleared() {
        previewJob?.cancel()
        mcpEngine.stop()
        cloudflaredManager.stopSync()
        daemonClient.close()
        boundUserServiceArgs?.let { args ->
            runCatching { Shizuku.unbindUserService(args, userServiceConnection, true) }
        }
        boundUserServiceArgs = null
        privilegeManager.unregisterShizukuListeners()
        super.onCleared()
    }

    private data class CoreSlice(
        val settings: com.meowvd.studio.core.AppSettings,
        val privilege: com.meowvd.studio.core.PrivilegeSnapshot,
        val display: DisplayMetrics,
        val previewFrame: ImageBitmap?,
        val mcpRunning: Boolean
    )

    private data class OpsSlice(
        val tunnel: com.meowvd.studio.tunnel.TunnelState,
        val approvals: List<com.meowvd.studio.model.PendingApproval>,
        val audit: List<com.meowvd.studio.model.AuditEntry>,
        val hooks: List<com.meowvd.studio.model.HookEvent>,
        val lanIp: String
    )

    private data class ToolSlice(
        val shell: String,
        val dir: String,
        val files: List<FileItem>,
        val toast: String?
    )
}
