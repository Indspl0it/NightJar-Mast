#!/system/bin/sh
# NightJar Mast uninstall stage. The root manager runs it once when it removes the module.
#
# 1. At once: it stops the firewall watch and removes every NightJar firewall rule and chain. It
#    touches no rule outside the NightJar chains.
# 2. It starts the uninstall job of lib/orphan.sh in the background. The job waits for the end of
#    boot and for the modem, runs the steps of the Restore action, removes what is left (chains,
#    persist.nightjar.mast.* properties, bridge processes), writes restore/uninstall-<ts>.json and
#    deletes the data dir except restore/ and backup/.
# The root manager can delete the module dir right after this script, so the job loads every
# helper it needs before it starts. This script must never block: each step has a fixed bound,
# and a failed step does not stop the next one.

MODDIR="${0%/*}"
NJ_DATA_DIR="${NJ_DATA_DIR:-/data/adb/nightjar-mast}"
export NJ_DATA_DIR

if [ -f "$MODDIR/lib/firewall.sh" ]; then
  # The firewall helper starts its watch only when $0 is service.sh, so loading it here only
  # defines the functions.
  . "$MODDIR/lib/firewall.sh"

  # Stop a watch that still runs, so it cannot add the rules again after the teardown.
  if command -v nj_fw_running >/dev/null 2>&1 && nj_fw_running; then
    kill "$nj_fw_pid" 2>/dev/null
    # Block until the watch has ended and let go of its lock (at most 10 s). No timer checks it.
    if command -v nj_fw_wait_gone >/dev/null 2>&1; then
      nj_fw_wait_gone 10
    fi
  fi
  rm -f "$NJ_FW_PID_FILE" 2>/dev/null

  if command -v nj_fw_teardown_all >/dev/null 2>&1; then
    nj_fw_teardown_all
  fi
fi

if [ -f "$MODDIR/lib/orphan.sh" ]; then
  # These helpers start nothing when $0 is not service.sh. The event helper comes first: the
  # background job waits with nj_ev_wait, and the module dir can be gone when the job runs.
  for nj_un_lib in events.sh restore.sh privapp.sh orphan.sh; do
    [ -f "$MODDIR/lib/$nj_un_lib" ] && . "$MODDIR/lib/$nj_un_lib"
  done
  if command -v nj_orphan_job >/dev/null 2>&1; then
    # Detached from this script (a background job in a subshell, so init adopts it): the root
    # manager does not wait for it, and it keeps running after the module dir is gone.
    (nj_orphan_job uninstall "$MODDIR" </dev/null >/dev/null 2>&1 &)
  fi
fi
exit 0
