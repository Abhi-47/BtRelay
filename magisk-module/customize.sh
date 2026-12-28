SKIPUNZIP=0

ui_print "*********************************************"
ui_print "  BtRelay Bluetooth Enabler (Edge 50 Pro)   "
ui_print "*********************************************"

DEVICE=$(getprop ro.product.device)
MODEL=$(getprop ro.product.model)
API=$(getprop ro.build.version.sdk)
ui_print "- Detected device: $MODEL ($DEVICE), API $API"

# Set standard permissions
set_perm_recursive "$MODPATH" 0 0 0755 0644
set_perm "$MODPATH/system/etc/permissions/privapp-permissions-btrelay.xml" 0 0 0644

if [ -f "$MODPATH/system/priv-app/BtRelay/BtRelay.apk" ]; then
    ui_print "- Found bundled BtRelay.apk — installing as priv-app"
    set_perm_recursive "$MODPATH/system/priv-app" 0 0 0755 0644
    chcon -R u:object_r:system_file:s0 "$MODPATH/system/priv-app" 2>/dev/null || true
else
    ui_print "- No bundled BtRelay.apk found (optional)."
    ui_print "  Install BtRelay normally, or place BtRelay.apk in"
    ui_print "  system/priv-app/BtRelay/BtRelay.apk inside the zip"
    ui_print "  and re-flash to grant BLUETOOTH_PRIVILEGED."
    rm -rf "$MODPATH/system/priv-app"
fi

# Ensure shell scripts are executable
for f in post-fs-data.sh service.sh action.sh uninstall.sh; do
    [ -f "$MODPATH/$f" ] && set_perm "$MODPATH/$f" 0 0 0755
done

ui_print "- Done! Reboot to apply system.prop changes."
ui_print "- Tip: After reboot, tap 'Action' in Magisk/KernelSU"
ui_print "  to verify active Bluetooth profile flags."
