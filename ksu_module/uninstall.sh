#!/system/bin/sh
/system/bin/device_config set_sync_disabled_for_tests none 2>/dev/null || true
/system/bin/device_config put activity_manager max_phantom_processes 32 2>/dev/null || true
/system/bin/settings put global settings_enable_monitor_phantom_procs true 2>/dev/null || true
/system/bin/dumpsys deviceidle whitelist -com.meowvd.studio >/dev/null 2>&1 || true
pkill -f "com.meowvd.daemon.Main" 2>/dev/null || true
