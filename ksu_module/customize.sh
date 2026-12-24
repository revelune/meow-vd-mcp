#!/system/bin/sh
SKIPUNZIP=0

[ -n "$KSU" ] || ui_print "[!] Non-KernelSU environment detected; continuing."
[ "$API" -ge 34 ] && ui_print "[*] Android 14+ (API $API) detected."

set_perm "$MODPATH/post-fs-data.sh" 0 0 0755
set_perm "$MODPATH/service.sh"      0 0 0755
set_perm "$MODPATH/uninstall.sh"    0 0 0755
set_perm "$MODPATH/config.env"      0 0 0644

OLD_CFG="/data/adb/modules/meow_vd_enhance/config.env"
if [ -f "$OLD_CFG" ]; then
  cp -f "$OLD_CFG" "$MODPATH/config.env"
  ui_print "[*] Preserved existing config.env"
fi

ui_print "[*] Meow VD Enhancement installed."
ui_print "[*] Edit /data/adb/modules/meow_vd_enhance/config.env to toggle boot auto-start."
