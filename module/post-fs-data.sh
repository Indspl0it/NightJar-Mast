#!/system/bin/sh
# NightJar Mast post-fs-data stage. The root manager runs it early in boot and waits for it, so
# it must be short and must never block. It loads only the helpers in lib/pfd-*.sh by glob, in
# name order.

# The root manager runs this script with umask 0. Make every file and folder of the module for root
# only; a file that another uid must read gets its mode from an explicit chmod.
umask 077

MODDIR="${0%/*}"
NJ_DATA_DIR="${NJ_DATA_DIR:-/data/adb/nightjar-mast}"
export NJ_DATA_DIR

if [ -d "$MODDIR/lib" ]; then
  for nj_lib in "$MODDIR"/lib/pfd-*.sh; do
    [ -f "$nj_lib" ] && . "$nj_lib"
  done
fi
