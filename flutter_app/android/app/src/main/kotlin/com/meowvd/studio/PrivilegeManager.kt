package com.meowvd.studio

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import rikka.shizuku.Shizuku
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class PrivilegeManager(private val context: Context) {
    @Volatile
    private var shellService: IMeowShellService? = null

    private val userServiceArgs: Shizuku.UserServiceArgs by lazy {
        Shizuku.UserServiceArgs(ComponentName(context.packageName, MeowShellService::class.java.name))
            .daemon(false)
            .processNameSuffix("meow_shell")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (service != null && service.pingBinder()) {
                shellService = IMeowShellService.Stub.asInterface(service)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            shellService = null
        }
    }

    fun hasSuBinary(): Boolean {
        return listOf("/system/bin/su", "/system/xbin/su", "/sbin/su", "/data/adb/ksu/bin/su")
            .any { File(it).exists() }
    }

    fun isShizukuAvailable(): Boolean {
        return try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }
    }

    fun hasShizukuPermission(): Boolean {
        return try {
            isShizukuAvailable() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
    }

    fun getShizukuUid(): Int {
        return try {
            if (isShizukuAvailable()) Shizuku.getUid() else -1
        } catch (_: Throwable) {
            -1
        }
    }

    fun requestShizukuPermission(requestCode: Int = 1001): Boolean {
        return try {
            if (!isShizukuAvailable()) return false
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) return true
            Shizuku.requestPermission(requestCode)
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun getStatus(): Map<String, Any?> {
        val shizukuAlive = isShizukuAvailable()
        val shizukuGranted = hasShizukuPermission()
        val shizukuUid = getShizukuUid()
        val hasSu = hasSuBinary()
        val mode = when {
            shizukuGranted && shizukuUid == 2000 -> "shizuku_shell"
            shizukuGranted && shizukuUid == 0 -> "shizuku_root"
            hasSu -> "root_su"
            else -> "none"
        }
        val bundledDex = try {
            context.assets.open("flutter_assets/assets/vd-daemon.dex").use { true }
        } catch (_: Throwable) {
            false
        }
        val adbInputProp = runCatching {
            val p = ProcessBuilder("getprop", "persist.security.adbinput").start()
            p.inputStream.bufferedReader().readText().trim()
        }.getOrDefault("")
        return mapOf(
            "mode" to mode,
            "shizukuAlive" to shizukuAlive,
            "shizukuGranted" to shizukuGranted,
            "shizukuUid" to shizukuUid,
            "hasSu" to hasSu,
            "hasBundledDex" to bundledDex,
            "hasStagedDex" to File("/data/local/tmp/vd-daemon.dex").exists(),
            "hasCloudflared" to File(context.applicationInfo.nativeLibraryDir, "libcloudflared.so").exists(),
            "adbInputEnabled" to (adbInputProp == "1"),
        )
    }

    private fun ensureUserServiceBound(timeoutSec: Long = 3): IMeowShellService? {
        shellService?.let {
            if (it.asBinder().pingBinder()) return it
        }
        if (!hasShizukuPermission()) return null
        val latch = CountDownLatch(1)
        val tempConn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                if (service != null && service.pingBinder()) {
                    shellService = IMeowShellService.Stub.asInterface(service)
                }
                latch.countDown()
            }
            override fun onServiceDisconnected(name: ComponentName?) {
                shellService = null
            }
        }
        try {
            Shizuku.bindUserService(userServiceArgs, tempConn)
            latch.await(timeoutSec, TimeUnit.SECONDS)
        } catch (_: Throwable) {
            return null
        }
        return shellService
    }

    fun stageBundledDex(): Boolean {
        val dexBytes = try {
            context.assets.open("flutter_assets/assets/vd-daemon.dex").use { it.readBytes() }
        } catch (_: Throwable) {
            return File("/data/local/tmp/vd-daemon.dex").exists()
        }

        // Prefer Shizuku UserService writeFile (UID 2000)
        if (hasShizukuPermission()) {
            val svc = ensureUserServiceBound()
            if (svc != null) {
                if (svc.writeFile("/data/local/tmp/vd-daemon.dex", dexBytes, "0644")) {
                    return true
                }
            }
        }

        // Fallback via cacheDir + su
        if (hasSuBinary()) {
            val tmp = File(context.cacheDir, "vd-daemon.dex")
            tmp.writeBytes(dexBytes)
            val p = ProcessBuilder("su", "-c", "cp '${tmp.absolutePath}' /data/local/tmp/vd-daemon.dex && chmod 644 /data/local/tmp/vd-daemon.dex")
                .redirectErrorStream(true)
                .start()
            return p.waitFor() == 0
        }
        return false
    }

    fun execPrivileged(cmd: String): Map<String, Any?> {
        if (hasShizukuPermission()) {
            val svc = ensureUserServiceBound()
            if (svc != null) {
                val out = svc.exec(cmd)
                return mapOf("ok" to true, "mode" to "shizuku", "uid" to svc.uid, "output" to out)
            }
        }
        if (hasSuBinary()) {
            return try {
                val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
                val out = p.inputStream.bufferedReader().readText()
                val code = p.waitFor()
                mapOf("ok" to (code == 0), "mode" to "root_su", "exitCode" to code, "output" to out)
            } catch (t: Throwable) {
                mapOf("ok" to false, "mode" to "root_su", "error" to (t.message ?: "exec failed"))
            }
        }
        return mapOf("ok" to false, "mode" to "none", "error" to "Neither Shizuku/Sui nor Root is authorized")
    }

    fun startDaemon(listen: String = "127.0.0.1:18765"): Map<String, Any?> {
        stageBundledDex()
        val dex = "/data/local/tmp/vd-daemon.dex"
        val launcher = "/data/local/tmp/vd-launcher-arm64"
        val appProc = "CLASSPATH=$dex app_process / com.meowvd.daemon.Main --listen $listen"

        // Critical: DisplayManagerService requires UID 2000 for com.android.shell.
        if (hasShizukuPermission() && getShizukuUid() == 2000) {
            val svc = ensureUserServiceBound()
            if (svc != null) {
                val cmd = "pkill -f com.meowvd.daemon.Main 2>/dev/null; nohup sh -c '$appProc' >/data/local/tmp/meow-vd.log 2>&1 &"
                val out = svc.exec(cmd)
                return mapOf("ok" to true, "mode" to "shizuku_uid2000", "output" to out)
            }
        }

        if (hasSuBinary()) {
            val cmd = if (File(launcher).exists()) {
                "pkill -f com.meowvd.daemon.Main 2>/dev/null; chmod 755 $launcher && nohup $launcher /system/bin/sh -c '$appProc' >/data/local/tmp/meow-vd.log 2>&1 &"
            } else {
                "pkill -f com.meowvd.daemon.Main 2>/dev/null; su 2000 -c \"nohup sh -c \'$appProc\' >/data/local/tmp/meow-vd.log 2>&1 &\""
            }
            return try {
                val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
                val code = p.waitFor()
                mapOf("ok" to (code == 0), "mode" to "root_drop_uid2000", "exitCode" to code)
            } catch (t: Throwable) {
                mapOf("ok" to false, "error" to (t.message ?: "startDaemon failed"))
            }
        }

        return mapOf("ok" to false, "error" to "请先授权 Shizuku/Sui (ADB/无线调试 UID 2000) 或 Root")
    }

    fun cleanup() {
        try {
            Shizuku.unbindUserService(userServiceArgs, serviceConnection, true)
        } catch (_: Throwable) {}
    }
}
