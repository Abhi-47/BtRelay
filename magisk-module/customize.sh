SKIPUNZIP=0

ui_print "*********************************************"
ui_print "  BtRelay Bluetooth Enabler                  "
ui_print "*********************************************"

DEVICE=$(getprop ro.product.model)
CODE=$(getprop ro.product.device)
API=$(getprop ro.build.version.sdk)
ui_print "- Detected device: $DEVICE ($CODE), API $API"

# Set standard permissions & SELinux context
set_perm_recursive "$MODPATH" 0 0 0755 0644
set_perm "$MODPATH/system/etc/permissions/privapp-permissions-btrelay.xml" 0 0 0644
chcon -R u:object_r:system_file:s0 "$MODPATH/system" 2>/dev/null || true

if [ -f "$MODPATH/system/priv-app/BtRelay/BtRelay.apk" ]; then
    ui_print "- Found bundled BtRelay.apk — preparing priv-app files"
    set_perm_recursive "$MODPATH/system/priv-app" 0 0 0755 0644
    chcon -R u:object_r:system_file:s0 "$MODPATH/system/priv-app" 2>/dev/null || true

    # Also install via pm so KernelSU 3.x / APatch users without a system-mounting
    # metamodule (e.g., meta-overlayfs / mountify) get the app installed immediately.
    if [ "$BOOTMODE" = "true" ] && command -v pm >/dev/null 2>&1; then
        TMP_APK=/data/local/tmp/btrelay_combo_install.apk
        cp -f "$MODPATH/system/priv-app/BtRelay/BtRelay.apk" "$TMP_APK"
        chmod 0644 "$TMP_APK"
        ui_print "- Installing BtRelay.apk via package manager..."
        if pm install -r -g "$TMP_APK" >/data/local/tmp/btrelay_pm_install.log 2>&1; then
            ui_print "- BtRelay.apk installed successfully (runtime perms granted)!"
        else
            ui_print "! pm install returned an error (see /data/local/tmp/btrelay_pm_install.log)"
            ui_print "  It will still mount as priv-app if your root manager mounts /system."
        fi
        rm -f "$TMP_APK"
    fi
else
    ui_print "- No bundled BtRelay.apk found (props/permissions-only zip)."
    rm -rf "$MODPATH/system/priv-app"
fi

# Ensure shell scripts are executable
for f in post-fs-data.sh service.sh action.sh uninstall.sh; do
    [ -f "$MODPATH/$f" ] && set_perm "$MODPATH/$f" 0 0 0755
done

ui_print "- Done! Reboot recommended to apply module."
ui_print "- Note: On KernelSU 3.x, granting BLUETOOTH_PRIVILEGED needs"
ui_print "  a metamodule (e.g. meta-overlayfs / mountify) to mount /system."
ui_print "- Tip: Use BtRelay -> System to toggle TV Sink / Normal Phone Mode."
