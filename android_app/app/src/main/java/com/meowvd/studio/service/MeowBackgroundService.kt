package com.meowvd.studio.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import com.meowvd.studio.MainActivity
import com.meowvd.studio.MeowApplication
import com.meowvd.studio.R

/**
 * Lightweight Foreground Service keeping the embedded MCP server, vd-daemon heartbeat,
 * and optional Cloudflare Tunnel alive cleanly on HyperOS / Android 14-17.
 */
class MeowBackgroundService : Service() {

    companion object {
        private const val CHANNEL_ID = "meow_vd_host_channel"
        private const val NOTIF_ID = 2101
        private const val EXTRA_STATUS = "status_text"
        private const val ACTION_STOP = "com.meowvd.studio.action.STOP"
        private const val ACTION_BOOT_AUTOSTART = "com.meowvd.studio.action.BOOT_AUTOSTART"
        private const val WAKELOCK_DURATION_MS = 12 * 60 * 60 * 1000L

        fun startOrUpdate(context: Context, statusText: String) {
            val intent = Intent(context, MeowBackgroundService::class.java)
                .putExtra(EXTRA_STATUS, statusText)
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }
        }

        fun startForAutoBoot(context: Context, statusText: String) {
            val intent = Intent(context, MeowBackgroundService::class.java)
                .setAction(ACTION_BOOT_AUTOSTART)
                .putExtra(EXTRA_STATUS, statusText)
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }
        }

        fun stop(context: Context) {
            runCatching {
                val stopIntent = Intent(context, MeowBackgroundService::class.java).setAction(ACTION_STOP)
                context.stopService(stopIntent)
            }
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            releaseWakeLock()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        refreshWakeLock()
        val status = intent?.getStringExtra(EXTRA_STATUS) ?: "虚拟屏与 MCP 服务保活中"
        val notif = buildNotification(status)
        val started = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        }.isSuccess
        if (!started) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent == null || intent.action == ACTION_BOOT_AUTOSTART) {
            (application as? MeowApplication)?.ensureHeadlessServicesStarted()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        releaseWakeLock()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Meow VD 后台宿主服务",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "保持虚拟屏守护进程、MCP 服务与远程隧道在后台稳定运行"
                setShowBadge(false)
            }
            mgr.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(statusText: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("Meow VD Studio")
            .setContentText(statusText)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }

    private fun refreshWakeLock() {
        runCatching {
            val pm = getSystemService(PowerManager::class.java)
            val wl = wakeLock ?: pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MeowVdStudio::HostLock").apply {
                setReferenceCounted(false)
                wakeLock = this
            }
            wl.acquire(WAKELOCK_DURATION_MS)
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
    }
}
