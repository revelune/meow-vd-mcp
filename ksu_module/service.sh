#!/system/bin/sh
MODDIR="${0%/*}"
[ -f "$MODDIR/disable" ] && exit 0
[ -f "$MODDIR/remove" ] && exit 0
[ -f "$MODDIR/config.sh" ] && . "$MODDIR/config.sh"

while [ "$(getprop sys.boot_completed)" != "1" ]; do
  sleep 2
done
sleep 5

if [ "${DISABLE_PHANTOM_KILLER:-1}" = "1" ]; then
  /system/bin/device_config set_sync_disabled_for_tests persistent
  /system/bin/device_config put activity_manager max_phantom_processes 2147483647
  /system/bin/settings put global settings_enable_monitor_phantom_procs false
fi

if [ "${WHITELIST_DOZE:-1}" = "1" ]; then
  /system/bin/dumpsys deviceidle whitelist +com.meowvd.studio >/dev/null 2>&1 || true
fi

if [ "${AUTO_START_DAEMON:-0}" = "1" ] && [ -f "$DEX_PATH" ]; then
  if ! pgrep -f "[c]om.meowvd.daemon.Main" >/dev/null 2>&1; then
    APP_PROC="CLASSPATH=$DEX_PATH app_process / com.meowvd.daemon.Main --listen ${LISTEN:-127.0.0.1:18765}"
    if [ -x "$LAUNCHER_BIN" ]; then
      nohup "$LAUNCHER_BIN" /system/bin/sh -c "$APP_PROC" >"$LOG_PATH" 2>&1 &
    else
      su 2000 -c "nohup sh -c '$APP_PROC' >'$LOG_PATH' 2>&1 &"
    fi
  fi
fi

if [ "${AUTO_START_APP:-0}" = "1" ]; then
  /system/bin/am broadcast -a android.intent.action.BOOT_COMPLETED -n com.meowvd.studio/.service.BootReceiver >/dev/null 2>&1 || true
fi
