package com.meowvd.studio

import android.os.Build
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel
import java.io.File

class MainActivity : FlutterActivity() {
    private val channelName = "com.meowvd.studio/native"

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, channelName)
            .setMethodCallHandler { call, result ->
                when (call.method) {
                    "getDeviceEnv" -> {
                        val hasDex = File("/data/local/tmp/vd-daemon.dex").exists()
                        val hasLauncher = File("/data/local/tmp/vd-launcher-arm64").exists()
                        val hasSu = listOf("/system/bin/su", "/system/xbin/su", "/sbin/su", "/data/adb/ksu/bin/su")
                            .any { File(it).exists() }
                        result.success(
                            mapOf(
                                "platform" to "android",
                                "sdkInt" to Build.VERSION.SDK_INT,
                                "model" to "${Build.MANUFACTURER} ${Build.MODEL}",
                                "hasDaemonDex" to hasDex,
                                "hasLauncherBin" to hasLauncher,
                                "hasSu" to hasSu,
                            )
                        )
                    }
                    "startDaemonViaRoot" -> {
                        val listen = call.argument<String>("listen") ?: "127.0.0.1:18765"
                        try {
                            val launcher = "/data/local/tmp/vd-launcher-arm64"
                            val dex = "/data/local/tmp/vd-daemon.dex"
                            val appProc = "CLASSPATH=$dex app_process / com.meowvd.daemon.Main --listen $listen"
                            val cmd = if (File(launcher).exists()) {
                                "chmod 755 $launcher && nohup $launcher /system/bin/sh -c '$appProc' >/data/local/tmp/meow-vd.log 2>&1 &"
                            } else {
                                "su 2000 -c \"nohup sh -c '$appProc' >/data/local/tmp/meow-vd.log 2>&1 &\""
                            }
                            val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
                            val code = p.waitFor()
                            result.success(mapOf("ok" to (code == 0), "exitCode" to code))
                        } catch (e: Exception) {
                            result.error("LAUNCH_FAILED", e.message, null)
                        }
                    }
                    else -> result.notImplemented()
                }
            }
    }
}
