#!/system/bin/sh
# NightJar Mast action. The root manager runs it when the user taps the action button of the
# module. It restores everything that NightJar changed (lib/restore.sh), also when the app does
# not work, and prints one short line per item. It never blocks: each step has a time limit, and
# a failed step does not stop the next one.

MODDIR="${0%/*}"
NJ_DATA_DIR="${NJ_DATA_DIR:-/data/adb/nightjar-mast}"
export NJ_DATA_DIR

if [ -f "$MODDIR/lib/restore.sh" ] && . "$MODDIR/lib/restore.sh" && command -v nj_restore_all >/dev/null 2>&1; then
  nj_restore_all
  exit $?
fi

# The module files are damaged: nothing here can restore.
echo "NightJar restore"
echo "modem settings not restored: open NightJar or see the restore guide"
echo "  reason: the restore helper of the module is missing"
echo "The restore guide is on the NightJar Mast website, on the page Backups and Restore everything."
exit 1
