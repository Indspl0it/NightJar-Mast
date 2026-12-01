#!/system/bin/sh
# NightJar Mast late-start service. The root manager runs it after boot, in the background.
# It loads every helper in lib/*.sh by glob, in name order, and then starts the bridge
# supervisor when a helper defines it. A helper that fails to load does not stop the others.

# The root manager runs this script with umask 0. Make every file and folder of the module for root
# only; a file that another uid must read gets its mode from an explicit chmod.
umask 077

MODDIR="${0%/*}"
NJ_DATA_DIR="${NJ_DATA_DIR:-/data/adb/nightjar-mast}"
export NJ_DATA_DIR

if [ -d "$MODDIR/lib" ]; then
  for nj_lib in "$MODDIR"/lib/*.sh; do
    case "${nj_lib##*/}" in
      pfd-*) continue ;;
    esac
    [ -f "$nj_lib" ] && . "$nj_lib"
  done
fi

# The bridge starts only while the app is installed. When the package list is readable, holds
# packages and does not name the app, the app was uninstalled: the bridge does not start, and the
# orphan check of lib/orphan.sh removes what is left. A list that cannot be read starts the bridge.
NJ_PACKAGES_LIST="${NJ_PACKAGES_LIST:-/data/system/packages.list}"
nj_app_missing() {
  [ -s "$NJ_PACKAGES_LIST" ] || return 1
  [ -r "$NJ_PACKAGES_LIST" ] || return 1
  # grep exits 0 on a match, 1 on no match and 2 on a read error. Only "no match" is missing.
  grep -q "^dev\.nightjar\.mast " "$NJ_PACKAGES_LIST" 2>/dev/null
  [ "$?" -eq 1 ]
}

if nj_app_missing; then
  echo "NightJar: the app is not installed; the bridge does not start" > /dev/kmsg 2>/dev/null
elif command -v nj_bridge_supervise >/dev/null 2>&1; then
  nj_bridge_supervise "$NJ_DATA_DIR/bin/nightjar-mast-bridge" &
fi
