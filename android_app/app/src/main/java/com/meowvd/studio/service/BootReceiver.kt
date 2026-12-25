package com.meowvd.studio.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.meowvd.studio.core.SettingsStore

/**
 * Restores MeowBackgroundService automatically after device reboot or app upgrade
 * when the user enables auto-start options in Settings.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (
            action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_LOCKED_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            return
        }
        val settings = SettingsStore(context).settings.value
        if (!settings.autoStartOnBoot && !settings.autoStartMcp && !settings.autoStartTunnel) {
            return
        }
        MeowBackgroundService.startForAutoBoot(
            context = context,
            statusText = "开机自启已就绪 · 点击管理虚拟屏与 MCP"
        )
    }
}
