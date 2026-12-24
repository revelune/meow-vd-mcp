#!/system/bin/sh
SKIPUNZIP=0

[ -n "$KSU" ] || ui_print "[!] Non-KernelSU environment detected; continuing."
[ "$API" -ge 34 ] && ui_print "[*] Android 14+ (API $API) detected."

set_perm "$MODPATH/post-fs-data.sh" 0 0 0755
set_perm "$MODPATH/service.sh"      0 0 0755
set_perm "$MODPATH/uninstall.sh"    0 0 0755
set_perm "$MODPATH/config.sh"       0 0 0644

OLD_CFG="/data/adb/modules/meow_vd_enhance/config.sh"
if [ -f "$OLD_CFG" ]; then
  cp -f "$OLD_CFG" "$MODPATH/config.sh"
  ui_print "[*] Preserved existing config.sh"
fi

ui_print "[*] Edit /data/adb/modules/meow_vd_enhance/config.sh to enable boot auto-start."
