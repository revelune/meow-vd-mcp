package com.meowvd.studio

import android.app.Application
import android.content.ComponentName
import android.content.ServiceConnection
import android.os.Environment
import android.os.IBinder
import com.meowvd.studio.core.PrivilegeManager
import com.meowvd.studio.core.SettingsStore
import com.meowvd.studio.net.McpServerEngine
import com.meowvd.studio.net.VdDaemonClient
import com.meowvd.studio.service.MeowBackgroundService
import com.meowvd.studio.service.MeowShellService
import com.meowvd.studio.tunnel.CloudflaredManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import rikka.sui.Sui
import java.io.File

/**
 * Process-wide runtime host so MCP Server, Cloudflare Tunnel, Shizuku UserService,
 * and VirtualDisplay client survive Activity recreation, Recents swipe-away, and
 * headless BootReceiver startup.
 */
class MeowApplication : Application() {

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    lateinit var settingsStore: SettingsStore
        private set
    lateinit var daemonClient: VdDaemonClient
        private set
    lateinit var cloudflaredManager: CloudflaredManager
        private set
    lateinit var privilegeManager: PrivilegeManager
        private set
    lateinit var mcpEngine: McpServerEngine
        private set

    @Volatile
    var shellService: IMeowShellService? = null
        private set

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

    override fun onCreate() {
        super.onCreate()
        // Explicitly initialize Sui as fallback in case provider init raced or Sui restarted
        runCatching {
            if (!Shizuku.pingBinder()) {
                Sui.init(packageName)
            }
        }
        settingsStore = SettingsStore(this)
        daemonClient = VdDaemonClient()
        cloudflaredManager = CloudflaredManager(this)
        privilegeManager = PrivilegeManager(
            context = this,
            autoRequestShizukuProvider = { settingsStore.settings.value.autoRequestShizuku },
            onPrivilegeGranted = { bindShellUserService() }
        )
        mcpEngine = McpServerEngine(
            daemon = daemonClient,
            sandboxRootProvider = {
                File(Environment.getExternalStorageDirectory(), "MeowVD").apply { mkdirs() }
            },
            bearerTokenProvider = { settingsStore.settings.value.mcpBearerToken },
            allowProxiedProvider = { cloudflaredManager.state.value.running },
            targetFpsProvider = { settingsStore.settings.value.vdFps },
            targetQualityProvider = { settingsStore.settings.value.vdQuality },
            shellExecutor = { cmd -> execPrivilegedShell(cmd) },
            overlayContext = this
        )
    }

    fun bindShellUserService() {
        if (shellService != null) return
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

    suspend fun execPrivilegedShell(command: String): Pair<Int, String> = withContext(Dispatchers.IO) {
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

    /**
     * Headlessly starts MCP server and Cloudflare Tunnel (if configured & enabled).
     * Safe to invoke from BootReceiver / MeowBackgroundService without MainActivity.
     */
    fun ensureHeadlessServicesStarted(forceMcp: Boolean = false) {
        appScope.launch {
            val s = settingsStore.settings.value
            val shouldStartMcp = forceMcp || s.autoStartMcp || s.autoStartOnBoot
            if (shouldStartMcp && !mcpEngine.running.value) {
                val ok = runCatching { mcpEngine.start(s.mcpPort) }.isSuccess
                if (ok) {
                    MeowBackgroundService.startOrUpdate(
                        this@MeowApplication,
                        "MCP 运行中 · :${s.mcpPort}"
                    )
                }
            }
            if (s.autoStartTunnel && s.cfHasToken && !cloudflaredManager.state.value.running) {
                val token = settingsStore.readCfToken()
                if (token.isNotBlank()) {
                    val ok = runCatching { cloudflaredManager.start(token, s.cfProtocol) }.getOrDefault(false)
                    if (ok) {
                        val suffix = if (s.cfBoundDomain.isNotBlank()) s.cfBoundDomain else ":${s.mcpPort}"
                        MeowBackgroundService.startOrUpdate(
                            this@MeowApplication,
                            "MCP 与隧道在线 · $suffix"
                        )
                    }
                }
            }
        }
    }
}
