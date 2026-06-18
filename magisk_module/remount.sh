#!/system/bin/sh
# Live re-mount of an updated patched base.apk WITHOUT a reboot.
#
# service.sh performs the bind mount at boot; this script performs the exact same
# global-namespace bind mount on demand, after the module's base.apk has been
# replaced with a freshly built one. The app picks up the new mount once it is
# force-stopped and re-forks from Zygote (which inherits the init/PID-1 mount).
#
# Run as root from the module dir so $MODDIR resolves to the installed module:
#   su -c 'sh /data/adb/modules/maps_patch_mount/remount.sh'

MODDIR=${0%/*}
PKG=com.google.android.apps.maps
SRC="$MODDIR/base.apk"
LOG=/data/local/tmp/maps_mount.log

log() { echo "$(date '+%H:%M:%S') remount: $*" >> "$LOG"; }

[ -f "$SRC" ] || { log "ERROR: $SRC missing"; echo "ERROR: $SRC missing"; exit 1; }

# Match the file's owner / perms / SELinux label to a normal installed apk so the
# app can read it through the mount.
chown 1000:1000 "$SRC" 2>/dev/null
chmod 644 "$SRC" 2>/dev/null
chcon u:object_r:apk_data_file:s0 "$SRC" 2>/dev/null

is_mounted() {
    nsenter -t 1 -m -- grep -qF " $1 " /proc/1/mounts 2>/dev/null \
        || grep -qF " $1 " /proc/1/mounts 2>/dev/null
}

do_mount() {
    if command -v nsenter >/dev/null 2>&1; then
        nsenter -t 1 -m -- mount -o bind "$SRC" "$1"
    else
        mount -o bind "$SRC" "$1"
    fi
}

do_umount() {
    if command -v nsenter >/dev/null 2>&1; then
        nsenter -t 1 -m -- umount "$1" 2>/dev/null
    else
        umount "$1" 2>/dev/null
    fi
}

TARGET=$(pm path "$PKG" 2>/dev/null | sed -n 's/^package://p' | grep 'base\.apk' | head -1)
if [ -z "$TARGET" ]; then
    log "ERROR: pm path not resolved"; echo "ERROR: pm path not resolved"; exit 1
fi
log "target=$TARGET"

# Drop any existing (possibly stacked) bind mounts on the target, then mount the
# updated apk fresh.
i=0
while is_mounted "$TARGET" && [ $i -lt 8 ]; do
    do_umount "$TARGET"
    i=$((i + 1))
done

do_mount "$TARGET"
if is_mounted "$TARGET"; then
    log "mount active on $TARGET"
    echo "mount active on $TARGET"
else
    log "ERROR: mount not active"; echo "ERROR: mount not active"; exit 1
fi

am force-stop "$PKG"
log "force-stopped $PKG; remount done (no reboot)"
log "mounted apk md5: $(md5sum "$SRC" 2>/dev/null | cut -d' ' -f1)"
echo "remount done (no reboot) - relaunch Maps"
