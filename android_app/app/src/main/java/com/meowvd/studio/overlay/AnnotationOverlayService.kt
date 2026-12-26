package com.meowvd.studio.overlay

import android.app.Activity
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.WindowManager

/**
 * Lightweight non-interactive overlay [Service] hosting [AnnotationOverlayView] via [WindowManager].
 *
 * All touch and focus events pass straight through to underlying apps.
 * Gracefully no-ops without crashing if `SYSTEM_ALERT_WINDOW` permission is not granted
 * or if the system rejects background service startup.
 */
class AnnotationOverlayService : Service() {

    private var windowManager: WindowManager? = null
    private var overlayView: AnnotationOverlayView? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WindowManager::class.java)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!canDrawOverlays(this)) {
            Log.w(TAG, "Overlay permission not granted; stopping AnnotationOverlayService.")
            stopSelf()
            return START_NOT_STICKY
        }
        if (overlayView == null) {
            val attached = attachOverlay()
            if (!attached) {
                stopSelf()
                return START_NOT_STICKY
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        detachOverlay()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun attachOverlay(): Boolean {
        val wm = windowManager ?: return false
        val view = AnnotationOverlayView(this)
        val windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            windowType,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            title = "MeowAnnotationOverlay"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        return runCatching {
            wm.addView(view, params)
            overlayView = view
        }.onFailure { err ->
            Log.w(TAG, "Failed to attach annotation overlay window", err)
        }.isSuccess
    }

    private fun detachOverlay() {
        val view = overlayView ?: return
        overlayView = null
        runCatching {
            windowManager?.removeViewImmediate(view)
        }.onFailure { err ->
            Log.w(TAG, "Failed to detach annotation overlay window", err)
        }
    }

    companion object {
        private const val TAG = "AnnotationOverlaySvc"

        /**
         * Returns `true` when the app holds `SYSTEM_ALERT_WINDOW` permission.
         */
        fun canDrawOverlays(context: Context): Boolean {
            return runCatching {
                Settings.canDrawOverlays(context)
            }.getOrDefault(false)
        }

        /**
         * Opens the system "Display over other apps" settings screen for this app.
         */
        fun openOverlayPermissionSettings(activity: Activity) {
            val packageIntent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:${activity.packageName}")
            )
            val opened = runCatching {
                activity.startActivity(packageIntent)
            }.isSuccess
            if (!opened) {
                runCatching {
                    activity.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
                }.onFailure { err ->
                    Log.w(TAG, "Unable to open overlay permission settings", err)
                }
            }
        }

        /**
         * Starts the overlay service if overlay permission is granted.
         * Safely no-ops (returning `false`) when permission is missing or startup is disallowed.
         */
        fun show(context: Context): Boolean {
            if (!canDrawOverlays(context)) {
                Log.w(TAG, "Skipping overlay show: SYSTEM_ALERT_WINDOW not granted.")
                return false
            }
            val intent = Intent(context, AnnotationOverlayService::class.java)
            return runCatching {
                context.startService(intent) != null
            }.onFailure { err ->
                Log.w(TAG, "Unable to start AnnotationOverlayService", err)
            }.getOrDefault(false)
        }

        /**
         * Stops the overlay service and removes the transparent overlay window if present.
         */
        fun hide(context: Context) {
            runCatching {
                context.stopService(Intent(context, AnnotationOverlayService::class.java))
            }.onFailure { err ->
                Log.w(TAG, "Unable to stop AnnotationOverlayService", err)
            }
        }
    }
}
