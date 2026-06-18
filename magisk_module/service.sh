#!/system/bin/sh
# Bind-mount the patched Google Maps APK over the stock install.
#
# Runs as a late_start service (after boot). A post-fs-data mount is NOT used
# because on Android 10+ each app gets its own mount namespace cloned from
# Zygote; a late bind mount only becomes visible to the app after it is
# force-stopped and re-forked. So we: wait for boot, mount, then force-stop
# Maps so its next launch picks up the patched files. PackageManager still
# reports the original (Google) install-time signature, so microG/GMS auth
# keeps working.

MODDIR=${0%/*}
PKG=com.google.android.apps.maps
SRC="$MODDIR/base.apk"
LOG=/data/local/tmp/maps_mount.log

log() { echo "$(date '+%H:%M:%S') $*" >> "$LOG"; }

: > "$LOG"
log "service start; SRC=$SRC"

[ -f "$SRC" ] || { log "ERROR: patched apk missing at $SRC"; exit 1; }

# Wait until the framework is up so pm/am are usable.
i=0
while [ "$(getprop sys.boot_completed)" != "1" ] && [ $i -lt 120 ]; do
    sleep 2
    i=$((i + 1))
done
log "boot_completed=$(getprop sys.boot_completed) after ${i} polls"

# Make the mounted file readable with the correct SELinux label.
chown 1000:1000 "$SRC" 2>/dev/null
chmod 644 "$SRC" 2>/dev/null
chcon u:object_r:apk_data_file:s0 "$SRC" 2>/dev/null

# Run the bind mount in the GLOBAL (init/PID 1) mount namespace so it propagates
# to Zygote-forked app processes. A plain `mount` here lands in the service's
# private namespace and never reaches Maps (app stays unpatched).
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

# Check whether the target is bind-mounted in the global namespace.
is_mounted() {
    nsenter -t 1 -m -- cat /proc/mounts 2>/dev/null | grep -q " $1 " \
        || grep -q " $1 " /proc/1/mounts 2>/dev/null
}

# Retry until the package is fully ready and the bind mount is actually active.
# Early in boot `pm path` can return empty or the mount can fail to settle, which
# is why a single attempt sometimes needs a manual second reboot.
attempt=0
while [ $attempt -lt 30 ]; do
    attempt=$((attempt + 1))

    TARGET=$(pm path "$PKG" 2>/dev/null | sed -n 's/^package://p' | grep 'base\.apk' | head -1)
    if [ -z "$TARGET" ]; then
        log "attempt $attempt: pm path not ready yet"
        sleep 2
        continue
    fi

    # Always bind the freshly installed base.apk: if a (possibly stale, e.g. from a
    # previous module version or a live remount) bind mount is present, drop every
    # stacked mount on the target first, then mount this module's current apk. This
    # prevents an old patched apk from surviving a module update.
    j=0
    while is_mounted "$TARGET" && [ $j -lt 8 ]; do
        do_umount "$TARGET"
        j=$((j + 1))
    done

    do_mount "$TARGET"
    rc=$?
    if [ $rc -eq 0 ] && is_mounted "$TARGET"; then
        log "attempt $attempt: mount verified active (global ns) on $TARGET"
        break
    fi

    log "attempt $attempt: mount rc=$rc not active, retrying"
    sleep 2
done

if [ -z "$TARGET" ] || ! is_mounted "$TARGET"; then
    log "ERROR: gave up after $attempt attempts; mount not active"
    exit 1
fi

am force-stop "$PKG"
log "force-stopped $PKG; done"
