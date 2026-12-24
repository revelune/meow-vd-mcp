#!/system/bin/sh
MODDIR="${0%/*}"
[ -f "$MODDIR/disable" ] && exit 0
[ -f "$MODDIR/remove" ] && exit 0

[ -f "$MODDIR/config.env" ] && . "$MODDIR/config.env"

while [ "$(getprop sys.boot_completed)" != "1" ]; do
  sleep 2
done
sleep 5

# 1. Disable Phantom Process Killer (protects vd-daemon & embedded cloudflared)
if [ "${DISABLE_PHANTOM_KILLER:-1}" = "1" ]; then
  /system/bin/device_config set_sync_disabled_for_tests persistent
  /system/bin/device_config put activity_manager max_phantom_processes 2147483647
  /system/bin/settings put global settings_enable_monitor_phantom_procs false
fi

# 2. AOSP Doze / Battery-optimization whitelist
if [ "${WHITELIST_DOZE:-1}" = "1" ]; then
  /system/bin/dumpsys deviceidle whitelist +com.meowvd.studio >/dev/null 2>&1 || true
fi

# 3. HyperOS Millet safe whitelist (never disables PowerKeeper)
if [ "${WHITELIST_HYPEROS_MILLET:-1}" = "1" ]; then
  CUR_MILLET="$(/system/bin/settings get system MILLET_NO_RESTRICT_APP 2>/dev/null || true)"
  case ",$CUR_MILLET," in
    *",com.meowvd.studio,"*) ;;
    *)
      if [ -z "$CUR_MILLET" ] || [ "$CUR_MILLET" = "null" ]; then
        /system/bin/settings put system MILLET_NO_RESTRICT_APP "com.meowvd.studio" 2>/dev/null || true
      else
        /system/bin/settings put system MILLET_NO_RESTRICT_APP "${CUR_MILLET},com.meowvd.studio" 2>/dev/null || true
      fi
      ;;
  esac
fi

# 4. Optional boot-time auto-start of vd-daemon (UID 2000)
if [ "${AUTO_START_DAEMON:-0}" = "1" ] && [ -f "$DEX_PATH" ]; then
  APP_PROC="CLASSPATH=$DEX_PATH app_process / com.meowvd.daemon.Main --listen ${LISTEN:-127.0.0.1:18765}"
  if [ -x "$LAUNCHER_BIN" ]; then
    nohup "$LAUNCHER_BIN" /system/bin/sh -c "$APP_PROC" >"$LOG_PATH" 2>&1 &
  else
    su 2000 -c "nohup sh -c '$APP_PROC' >'$LOG_PATH' 2>&1 &"
  fi
fi
