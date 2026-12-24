package com.meowvd.studio.hook

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.MotionEvent
import android.webkit.WebView
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import org.json.JSONObject
import java.util.concurrent.Executors

class HookBridge : IXposedHookLoadPackage {
    private val io = Executors.newSingleThreadExecutor()
    @Volatile private var appContext: Context? = null

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName == "com.meowvd.studio") return

        runCatching { hookActivityLifecycle(lpparam) }
            .onFailure { XposedBridge.log("[meow-vd-hook] lifecycle hook err: ${it.message}") }
        runCatching { hookTouchDispatch(lpparam) }
            .onFailure { XposedBridge.log("[meow-vd-hook] touch hook err: ${it.message}") }
        runCatching { hookWebViewDebug(lpparam) }
            .onFailure { XposedBridge.log("[meow-vd-hook] webview hook err: ${it.message}") }
    }

    private fun hookActivityLifecycle(lpparam: XC_LoadPackage.LoadPackageParam) {
        XposedHelpers.findAndHookMethod(
            Activity::class.java,
            "onCreate",
            Bundle::class.java,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val act = param.thisObject as? Activity ?: return
                    if (appContext == null) {
                        appContext = act.applicationContext
                    }
                    val data = JSONObject().apply {
                        put("event", "onCreate")
                        put("activity", act.javaClass.name)
                        put("displayId", runCatching { act.display?.displayId ?: -1 }.getOrDefault(-1))
                    }
                    emit(act.applicationContext, lpparam.packageName, "lifecycle", "onCreate ${act.javaClass.simpleName}", data)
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
                    val act = param.thisObject as? Activity ?: return
                    val ev = param.args[0] as? MotionEvent ?: return
                    if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                        val data = JSONObject().apply {
                            put("x", ev.rawX.toDouble())
                            put("y", ev.rawY.toDouble())
                            put("activity", act.javaClass.simpleName)
                        }
                        emit(act.applicationContext, lpparam.packageName, "touch", "DOWN (${ev.rawX.toInt()}, ${ev.rawY.toInt()})", data)
                    }
                }
            }
        )
    }

    private fun hookWebViewDebug(lpparam: XC_LoadPackage.LoadPackageParam) {
        XposedHelpers.findAndHookMethod(
            WebView::class.java,
            "setWebContentsDebuggingEnabled",
            Boolean::class.javaPrimitiveType,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    param.args[0] = true
                    appContext?.let { ctx ->
                        emit(ctx, lpparam.packageName, "webview", "Forced WebView debugging enabled", JSONObject().put("enabled", true))
                    }
                }
            }
        )
    }

    private fun emit(ctx: Context, pkg: String, kind: String, summary: String, payload: JSONObject) {
        io.execute {
            runCatching {
                val intent = Intent("com.meowvd.studio.ACTION_HOOK_EVENT").apply {
                    setPackage("com.meowvd.studio")
                    putExtra("ts", System.currentTimeMillis())
                    putExtra("package", pkg)
                    putExtra("kind", kind)
                    putExtra("summary", summary)
                    putExtra("data", payload.toString())
                }
                ctx.sendBroadcast(intent)
            }
        }
    }
}
