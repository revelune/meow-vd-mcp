package com.meowvd.studio

import android.content.Intent
import android.os.Build
import com.meowvd.studio.hook.HookEventStore
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel
import java.io.File

class MainActivity : FlutterActivity() {
    private val channelName = "com.meowvd.studio/native"
    private lateinit var privilegeManager: PrivilegeManager
    private lateinit var cloudflaredManager: CloudflaredManager

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        privilegeManager = PrivilegeManager(this)
        cloudflaredManager = CloudflaredManager(this)

        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, channelName)
            .setMethodCallHandler { call, result ->
                when (call.method) {
                    "getDeviceEnv" -> {
                        val priv = privilegeManager.getStatus()
                        result.success(
                            mapOf(
                                "platform" to "android",
                                "sdkInt" to Build.VERSION.SDK_INT,
                                "model" to "${Build.MANUFACTURER} ${Build.MODEL}",
                                "hasDaemonDex" to (priv["hasStagedDex"] == true || priv["hasBundledDex"] == true),
                                "hasLauncherBin" to File("/data/local/tmp/vd-launcher-arm64").exists(),
                                "hasSu" to (priv["hasSu"] == true),
                                "privilege" to priv,
                                "fgsRunning" to MeowBackgroundService.isRunning,
                            )
                        )
                    }
                    "getPrivilegeStatus" -> result.success(privilegeManager.getStatus())
                    "requestShizukuPermission" -> result.success(privilegeManager.requestShizukuPermission())
                    "startDaemon" -> {
                        val listen = call.argument<String>("listen") ?: "127.0.0.1:18765"
                        result.success(privilegeManager.startDaemon(listen))
                    }
                    "startDaemonViaRoot" -> {
                        val listen = call.argument<String>("listen") ?: "127.0.0.1:18765"
                        result.success(privilegeManager.startDaemon(listen))
                    }
                    "execPrivileged" -> {
                        val cmd = call.argument<String>("cmd") ?: ""
                        result.success(privilegeManager.execPrivileged(cmd))
                    }
                    "startForegroundService" -> {
                        val status = call.argument<String>("status") ?: "内嵌 MCP 服务运行中 (127.0.0.1:8765)"
                        val intent = Intent(this, MeowBackgroundService::class.java).putExtra("status", status)
                        startForegroundService(intent)
                        result.success(true)
                    }
                    "stopForegroundService" -> {
                        stopService(Intent(this, MeowBackgroundService::class.java))
                        result.success(true)
                    }
                    "startCloudflared" -> {
                        val mode = call.argument<String>("mode") ?: "quick"
                        val targetUrl = call.argument<String>("targetUrl") ?: "http://127.0.0.1:8765"
                        val token = call.argument<String>("token") ?: ""
                        val hostname = call.argument<String>("hostname") ?: ""
                        val metricsPort = call.argument<Int>("metricsPort") ?: 49312
                        result.success(cloudflaredManager.start(mode, targetUrl, token, hostname, metricsPort))
                    }
                    "stopCloudflared" -> result.success(cloudflaredManager.stop())
                    "getCloudflaredStatus" -> result.success(cloudflaredManager.status())
                    "getHookEvents" -> {
                        val pkg = call.argument<String>("package")
                        val kind = call.argument<String>("kind")
                        val limit = call.argument<Int>("limit") ?: 80
                        result.success(HookEventStore.list(pkg, kind, limit))
                    }
                    "clearHookEvents" -> {
                        HookEventStore.clear()
                        result.success(true)
                    }
                    "probeHookEnv" -> {
                        val hasFrida = File("/data/local/tmp/frida-server").exists()
                        val hasKsu = File("/data/adb/ksu/bin/su").exists()
                        val hasKsuMod = File("/data/adb/modules/meow_vd_enhance/module.prop").exists()
                        result.success(
                            mapOf(
                                "xposedEntryReady" to true,
                                "hasFridaServer" to hasFrida,
                                "hasKernelSU" to hasKsu,
                                "hasKsuModule" to hasKsuMod,
                                "eventCount" to HookEventStore.list(limit = 500).size,
                            )
                        )
                    }
                    else -> result.notImplemented()
                }
            }
    }

    override fun onDestroy() {
        if (::privilegeManager.isInitialized) privilegeManager.cleanup()
        super.onDestroy()
    }
}
