package com.meowvd.studio.hook

import android.app.Activity
import android.app.AndroidAppHelper
import android.os.Bundle
import android.view.MotionEvent
import android.webkit.WebView
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Optional compile-only Xposed/LSPosed hook entry.
 * Zero runtime impact when LSPosed is absent.
 */
class HookBridge : IXposedHookLoadPackage {

    private val io = Executors.newSingleThreadExecutor()
    private val lastTouchEmitMs = AtomicLong(0L)

    @Volatile
    private var mcpPort: Int = 8765

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName == "com.meowvd.studio") return

        try {
            val cfg = queryConfig(lpparam.packageName)
            if (!cfg.enabled) return
            mcpPort = cfg.mcpPort

            if (cfg.lifecycle) {
                runCatching { hookActivityLifecycle(lpparam) }
            }
            if (cfg.touch) {
                runCatching { hookTouchDispatch(lpparam) }
            }
            if (cfg.webview) {
                runCatching { hookWebViewDebug() }
            }
        } catch (t: Throwable) {
            XposedBridge.log("[meow-vd-hook] init skipped for ${lpparam.packageName}: ${t.message}")
        }
    }

    private data class HookCfg(
        val enabled: Boolean,
        val lifecycle: Boolean,
        val touch: Boolean,
        val webview: Boolean,
        val mcpPort: Int
    )

    private fun queryConfig(targetPkg: String): HookCfg {
        val app = AndroidAppHelper.currentApplication()
        if (app != null) {
            runCatching {
                app.contentResolver.query(HookConfigProvider.CONTENT_URI, null, null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        val enabled = c.getInt(0) == 1
                        val lifecycle = c.getInt(1) == 1
                        val touch = c.getInt(2) == 1
                        val webview = c.getInt(3) == 1
                        val port = c.getInt(4).coerceIn(1024, 65535)
                        val filter = c.getString(5)?.trim().orEmpty()
                        val allowed = filter.isEmpty() || filter.split(",").map { it.trim() }.contains(targetPkg)
                        return HookCfg(enabled && allowed, lifecycle, touch, webview, port)
                    }
                }
            }
        }
        return HookCfg(enabled = false, lifecycle = false, touch = false, webview = false, mcpPort = 8765)
    }

    private fun hookActivityLifecycle(lpparam: XC_LoadPackage.LoadPackageParam) {
        XposedHelpers.findAndHookMethod(
            Activity::class.java,
            "onCreate",
            Bundle::class.java,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val act = param.thisObject as? Activity ?: return
                    val displayId = runCatching { act.display?.displayId ?: -1 }.getOrDefault(-1)
                    emit(
                        pkg = lpparam.packageName,
                        kind = "lifecycle",
                        summary = "onCreate ${act.javaClass.simpleName} (display=$displayId)",
                        payload = JSONObject().apply {
                            put("event", "onCreate")
                            put("activity", act.javaClass.name)
                            put("displayId", displayId)
                        }
                    )
                }
            }
        )
    }

    private fun hookTouchDispatch(lpparam: XC_LoadPackage.LoadPackageParam) {
        XposedHelpers.findAndHookMethod(
            Activity::class.java,
            "dispatchTouchEvent",
            MotionEvent::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val ev = param.args[0] as? MotionEvent ?: return
                    if (ev.actionMasked != MotionEvent.ACTION_DOWN) return
                    val now = System.currentTimeMillis()
                    val prev = lastTouchEmitMs.get()
                    if (now - prev < 120L || !lastTouchEmitMs.compareAndSet(prev, now)) return
                    emit(
                        pkg = lpparam.packageName,
                        kind = "touch",
                        summary = "DOWN (${ev.rawX.toInt()}, ${ev.rawY.toInt()})",
                        payload = JSONObject().apply {
                            put("action", "DOWN")
                            put("x", ev.rawX.toDouble())
                            put("y", ev.rawY.toDouble())
                        }
                    )
                }
            }
        )
    }

    private fun hookWebViewDebug() {
        XposedHelpers.findAndHookMethod(
            WebView::class.java,
            "setWebContentsDebuggingEnabled",
            Boolean::class.javaPrimitiveType,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    param.args[0] = true
                }
            }
        )
    }

    private fun emit(pkg: String, kind: String, summary: String, payload: JSONObject) {
        val port = mcpPort
        io.execute {
            runCatching {
                val body = JSONObject().apply {
                    put("ts", System.currentTimeMillis())
                    put("package", pkg)
                    put("kind", kind)
                    put("summary", summary)
                    put("data", payload)
                }.toString().toByteArray(Charsets.UTF_8)
                val conn = URL("http://127.0.0.1:$port/api/hooks/events").openConnection() as HttpURLConnection
                try {
                    conn.requestMethod = "POST"
                    conn.connectTimeout = 400
                    conn.readTimeout = 400
                    conn.doOutput = true
                    conn.setRequestProperty("Content-Type", "application/json")
                    conn.outputStream.use { it.write(body) }
                    conn.responseCode
                } finally {
                    conn.disconnect()
                }
            }
        }
    }
}
