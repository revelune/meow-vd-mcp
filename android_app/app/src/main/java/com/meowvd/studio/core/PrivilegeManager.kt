package com.meowvd.studio.core

import android.Manifest
import android.app.Activity
import android.app.AppOpsManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import rikka.shizuku.Shizuku
import rikka.sui.Sui
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

enum class PrivilegeBackend {
    NONE,
    SHIZUKU_SHELL,
    SHIZUKU_ROOT
}

data class PrivilegeSnapshot(
    val backend: PrivilegeBackend = PrivilegeBackend.NONE,
    val shizukuInstalled: Boolean = false,
    val shizukuBinderAlive: Boolean = false,
    val isSui: Boolean = false,
    val shizukuUid: Int = -1,
    val shizukuDeniedForever: Boolean = false,
    val notificationsGranted: Boolean = false,
    val batteryIgnored: Boolean = false,
    val allFilesGranted: Boolean = false,
    val isXiaomi: Boolean = false,
    val hyperOsAutoStartAllowed: Boolean? = null,
    val hyperOsBgPopupAllowed: Boolean? = null,
    val suBinaryPresent: Boolean = false
)

data class KeepAliveStepResult(
    val command: String,
    val exitCode: Int,
    val output: String
)

data class KeepAliveResult(
    val allSucceeded: Boolean,
    val succeededCount: Int,
    val totalCount: Int,
    val steps: List<KeepAliveStepResult>
)

class PrivilegeManager(
    context: Context,
    private val autoRequestShizukuProvider: () -> Boolean = { true },
    private val onPrivilegeGranted: () -> Unit = {}
) {
    private val appContext: Context = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val mainHandler = Handler(Looper.getMainLooper())
    private val askedThisSession = AtomicBoolean(false)
    private val listenersRegistered = AtomicBoolean(false)

    private val _snapshot = MutableStateFlow(readCurrentSnapshot())
    val snapshot: StateFlow<PrivilegeSnapshot> = _snapshot.asStateFlow()

    private val requestPermissionResultListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == SHIZUKU_PERMISSION_REQUEST_CODE) {
                if (grantResult == PackageManager.PERMISSION_GRANTED) {
                    prefs.edit().putBoolean(KEY_SHIZUKU_DENIED_FOREVER, false).apply()
                    refresh()
                    onPrivilegeGranted()
                } else {
                    val deniedForever = runCatching {
                        Shizuku.shouldShowRequestPermissionRationale()
                    }.getOrDefault(false)
                    prefs.edit()
                        .putBoolean(KEY_SHIZUKU_DENIED_FOREVER, deniedForever)
                        .putLong(KEY_SHIZUKU_LAST_PROMPT_MS, System.currentTimeMillis())
                        .apply()
                    refresh()
                }
            }
        }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        refresh()
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        val snap = refresh()
        if (snap.backend != PrivilegeBackend.NONE) {
            onPrivilegeGranted()
        } else {
            maybeAutoRequestShizukuPermission()
        }
    }

    fun registerShizukuListeners() {
        if (!listenersRegistered.compareAndSet(false, true)) {
            refresh()
            return
        }
        // Strict registration order required by Shizuku 13.1.5
        Shizuku.addRequestPermissionResultListener(requestPermissionResultListener)
        Shizuku.addBinderDeadListener(binderDeadListener)
        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        refresh()
    }

    fun unregisterShizukuListeners() {
        if (!listenersRegistered.compareAndSet(true, false)) return
        runCatching { Shizuku.removeBinderReceivedListener(binderReceivedListener) }
        runCatching { Shizuku.removeBinderDeadListener(binderDeadListener) }
        runCatching { Shizuku.removeRequestPermissionResultListener(requestPermissionResultListener) }
    }

    fun refresh(): PrivilegeSnapshot {
        val updated = readCurrentSnapshot()
        _snapshot.value = updated
        return updated
    }

    fun ensureSuiInitialized(): Boolean {
        if (runCatching { Shizuku.pingBinder() }.getOrDefault(false)) return true
        return runCatching { Sui.init(appContext.packageName) }.getOrDefault(false)
    }

    fun requestShizukuPermissionManually(activity: Activity? = null): String {
        ensureSuiInitialized()
        val binderAlive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        val suiActive = runCatching { Sui.isSui() }.getOrDefault(false)
        val shizukuInstalled = isPackageInstalled(SHIZUKU_PACKAGE_NAME)

        if (!binderAlive) {
            refresh()
            return if (shizukuInstalled && activity != null && openShizukuApp(activity)) {
                "正在打开 Shizuku，请启动服务后重试"
            } else {
                "未检测到 Shizuku/Sui 服务：请确认 Sui 模块已激活，且未在 Magisk/KSU 中隐藏本应用"
            }
        }
        if (runCatching { Shizuku.isPreV11() }.getOrDefault(true)) {
            refresh()
            return "当前 Shizuku/Sui 版本过旧（需 v11+）"
        }
        val alreadyGranted = runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        if (alreadyGranted) {
            prefs.edit().putBoolean(KEY_SHIZUKU_DENIED_FOREVER, false).apply()
            refresh()
            onPrivilegeGranted()
            return if (suiActive) "Sui 已授权就绪" else "Shizuku 已授权就绪"
        }

        val permanent = runCatching { Shizuku.shouldShowRequestPermissionRationale() }.getOrDefault(false)
        if (permanent) {
            if (!suiActive && shizukuInstalled && activity != null && openShizukuApp(activity)) {
                return "授权曾被拒绝，请在 Shizuku 应用中手动允许 Meow VD"
            }
            // On Sui (or when Shizuku Manager app is absent), still attempt requestPermission
            // once in case Sui cleared state, and guide user explicitly to Sui's panel.
            val dispatched = dispatchRequestPermissionOnMain()
            return if (dispatched && suiActive) {
                "已向 Sui 发起授权；若无弹窗，请在 Sui 面板（KSU/Magisk 模块 Action）中将本应用设为允许"
            } else {
                "授权曾被拒绝：请在 Sui 管理界面中手动允许 Meow VD"
            }
        }

        val dispatched = dispatchRequestPermissionOnMain()
        return if (dispatched) {
            if (suiActive) "已向 Sui 发起授权请求" else "已向 Shizuku 发起授权请求"
        } else {
            "发起授权失败，请重试或前往 Shizuku/Sui 手动允许"
        }
    }

    private fun dispatchRequestPermissionOnMain(): Boolean {
        prefs.edit()
            .putBoolean(KEY_SHIZUKU_DENIED_FOREVER, false)
            .putLong(KEY_SHIZUKU_LAST_PROMPT_MS, System.currentTimeMillis())
            .apply()
        askedThisSession.set(true)
        return if (Looper.myLooper() == Looper.getMainLooper()) {
            runCatching { Shizuku.requestPermission(SHIZUKU_PERMISSION_REQUEST_CODE) }.isSuccess
        } else {
            mainHandler.post {
                runCatching { Shizuku.requestPermission(SHIZUKU_PERMISSION_REQUEST_CODE) }
            }
            true
        }
    }

    fun maybeRequestNotificationsOnce(activity: Activity) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (isNotificationsGranted()) return
        if (prefs.getBoolean(KEY_NOTIF_AUTO_ASKED, false)) return
        prefs.edit().putBoolean(KEY_NOTIF_AUTO_ASKED, true).apply()
        runCatching {
            activity.requestPermissions(
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                NOTIF_PERMISSION_REQUEST_CODE
            )
        }
    }

    private fun maybeAutoRequestShizukuPermission() {
        if (!autoRequestShizukuProvider()) return
        val binderAlive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!binderAlive) return
        if (runCatching { Shizuku.isPreV11() }.getOrDefault(true)) return
        val alreadyGranted = runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        if (alreadyGranted) return
        if (prefs.getBoolean(KEY_SHIZUKU_DENIED_FOREVER, false)) return

        val permanentNow = runCatching { Shizuku.shouldShowRequestPermissionRationale() }.getOrDefault(false)
        if (permanentNow) {
            prefs.edit().putBoolean(KEY_SHIZUKU_DENIED_FOREVER, true).apply()
            refresh()
            return
        }

        val nowMs = System.currentTimeMillis()
        val lastPromptMs = prefs.getLong(KEY_SHIZUKU_LAST_PROMPT_MS, 0L)
        if (nowMs - lastPromptMs < PROMPT_COOLDOWN_MS) return
        if (!askedThisSession.compareAndSet(false, true)) return

        prefs.edit().putLong(KEY_SHIZUKU_LAST_PROMPT_MS, nowMs).apply()
        mainHandler.post {
            runCatching { Shizuku.requestPermission(SHIZUKU_PERMISSION_REQUEST_CODE) }
        }
    }

    suspend fun grantAllKeepAlive(
        shellExecutor: suspend (String) -> Pair<Int, String>
    ): KeepAliveResult {
        val pkg = appContext.packageName
        val commands = buildList {
            add("dumpsys deviceidle whitelist +$pkg")
            add("appops set $pkg RUN_IN_BACKGROUND allow")
            add("appops set $pkg RUN_ANY_IN_BACKGROUND allow")
            add("appops set $pkg $OP_AUTO_START allow")
            add("appops set $pkg $OP_BACKGROUND_START_ACTIVITY allow")
            add("am set-standby-bucket $pkg active")
            add("am set-inactive $pkg false")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                add("am set-bg-restriction-level $pkg unrestricted")
            }
            add("pm grant $pkg android.permission.POST_NOTIFICATIONS")
            add("device_config put activity_manager max_phantom_processes 2147483647")
            add("settings put global settings_enable_monitor_phantom_procs false")
        }

        val steps = ArrayList<KeepAliveStepResult>(commands.size)
        var okCount = 0
        for (cmd in commands) {
            val (exitCode, output) = try {
                shellExecutor(cmd)
            } catch (t: Throwable) {
                -1 to (t.message ?: t.javaClass.simpleName)
            }
            if (exitCode == 0) okCount++
            steps.add(KeepAliveStepResult(cmd, exitCode, output.trim()))
        }
        refresh()
        return KeepAliveResult(
            allSucceeded = okCount == commands.size,
            succeededCount = okCount,
            totalCount = commands.size,
            steps = steps
        )
    }

    fun openShizukuApp(activity: Activity): Boolean {
        val launch = appContext.packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE_NAME)
        return if (launch != null) {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { activity.startActivity(launch) }.isSuccess
        } else {
            false
        }
    }

    fun openBatteryOptimizationSettings(activity: Activity): Boolean {
        val pkg = appContext.packageName
        return launchFirstResolvable(
            activity,
            listOf(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$pkg")),
                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            )
        )
    }

    fun openHyperOsKeepAliveSettings(activity: Activity): Boolean {
        val pkg = appContext.packageName
        return launchFirstResolvable(
            activity,
            listOf(
                Intent().setComponent(
                    ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")
                ),
                Intent().setComponent(
                    ComponentName("com.miui.powerkeeper", "com.miui.powerkeeper.ui.HiddenAppsConfigActivity")
                ).putExtra("package_name", pkg).putExtra("package_label", "Meow VD"),
                Intent("miui.intent.action.APP_PERM_EDITOR").setComponent(
                    ComponentName("com.miui.securitycenter", "com.miui.permcenter.permissions.PermissionsEditorActivity")
                ).putExtra("extra_pkgname", pkg)
            )
        )
    }

    fun openAllFilesAccessSettings(activity: Activity): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return true
        val pkg = appContext.packageName
        return launchFirstResolvable(
            activity,
            listOf(
                Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$pkg")),
                Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
            )
        )
    }

    private fun launchFirstResolvable(activity: Activity, intents: List<Intent>): Boolean {
        for (intent in intents) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (intent.resolveActivity(activity.packageManager) == null) continue
            if (runCatching { activity.startActivity(intent) }.isSuccess) return true
        }
        return runCatching {
            activity.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${activity.packageName}"))
            )
        }.isSuccess
    }

    private fun readCurrentSnapshot(): PrivilegeSnapshot {
        val shizukuInstalled = isPackageInstalled(SHIZUKU_PACKAGE_NAME)
        val binderAlive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        val suiActive = runCatching { Sui.isSui() }.getOrDefault(false)
        val isPreV11 = if (binderAlive) runCatching { Shizuku.isPreV11() }.getOrDefault(true) else true
        val shizukuGranted = binderAlive && !isPreV11 && runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)

        var deniedForever = prefs.getBoolean(KEY_SHIZUKU_DENIED_FOREVER, false)
        if (deniedForever) {
            val rationaleNow = if (binderAlive && !isPreV11) {
                runCatching { Shizuku.shouldShowRequestPermissionRationale() }.getOrDefault(true)
            } else {
                true
            }
            if (shizukuGranted || !rationaleNow) {
                prefs.edit().putBoolean(KEY_SHIZUKU_DENIED_FOREVER, false).apply()
                deniedForever = false
            }
        }

        val uid = if (binderAlive) runCatching { Shizuku.getUid() }.getOrDefault(-1) else -1
        val backend = when {
            !shizukuGranted -> PrivilegeBackend.NONE
            uid == 0 -> PrivilegeBackend.SHIZUKU_ROOT
            else -> PrivilegeBackend.SHIZUKU_SHELL
        }
        val isXiaomi = isXiaomiDevice()
        return PrivilegeSnapshot(
            backend = backend,
            shizukuInstalled = shizukuInstalled,
            shizukuBinderAlive = binderAlive,
            isSui = suiActive,
            shizukuUid = uid,
            shizukuDeniedForever = deniedForever,
            notificationsGranted = isNotificationsGranted(),
            batteryIgnored = isBatteryOptimizationIgnored(),
            allFilesGranted = isAllFilesAccessGranted(),
            isXiaomi = isXiaomi,
            hyperOsAutoStartAllowed = if (isXiaomi) checkHiddenAppOp(OP_AUTO_START) else null,
            hyperOsBgPopupAllowed = if (isXiaomi) checkHiddenAppOp(OP_BACKGROUND_START_ACTIVITY) else null,
            suBinaryPresent = hasSuBinary()
        )
    }

    private fun checkHiddenAppOp(op: Int): Boolean? = try {
        val appOps = appContext.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager
            ?: return null
        val method = AppOpsManager::class.java.getMethod(
            "checkOpNoThrow",
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            String::class.java
        )
        val mode = method.invoke(appOps, op, Process.myUid(), appContext.packageName) as Int
        mode == AppOpsManager.MODE_ALLOWED
    } catch (_: Throwable) {
        null
    }

    private fun isNotificationsGranted(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return appContext.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    }

    private fun isBatteryOptimizationIgnored(): Boolean {
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return pm.isIgnoringBatteryOptimizations(appContext.packageName)
    }

    private fun isAllFilesAccessGranted(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            true
        }
    }

    private fun isXiaomiDevice(): Boolean {
        val brand = "${Build.BRAND} ${Build.MANUFACTURER}".lowercase()
        return brand.contains("xiaomi") || brand.contains("redmi") || brand.contains("poco")
    }

    private fun isPackageInstalled(pkg: String): Boolean = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            appContext.packageManager.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            appContext.packageManager.getPackageInfo(pkg, 0)
        }
        true
    } catch (_: Throwable) {
        false
    }

    private fun hasSuBinary(): Boolean {
        val paths = arrayOf("/system/bin/su", "/system/xbin/su", "/sbin/su", "/vendor/bin/su", "/debug_ramdisk/su")
        return paths.any { runCatching { File(it).exists() }.getOrDefault(false) }
    }

    companion object {
        const val SHIZUKU_PACKAGE_NAME = "moe.shizuku.privileged.api"
        const val SHIZUKU_PERMISSION_REQUEST_CODE = 0x5A10
        const val NOTIF_PERMISSION_REQUEST_CODE = 0x5A11
        private const val OP_AUTO_START = 10008
        private const val OP_BACKGROUND_START_ACTIVITY = 10021
        private const val PREFS_NAME = "meowvd_onboarding"
        private const val KEY_SHIZUKU_DENIED_FOREVER = "shizuku_perm_denied_forever"
        private const val KEY_SHIZUKU_LAST_PROMPT_MS = "shizuku_last_prompt_ms"
        private const val KEY_NOTIF_AUTO_ASKED = "notif_auto_asked"
        private const val PROMPT_COOLDOWN_MS = 24L * 60 * 60 * 1000
    }
}
