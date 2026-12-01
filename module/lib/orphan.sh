#!/system/bin/sh
# NightJar Mast uninstall and orphan helper. POSIX sh, for the Magisk busybox ash, the KernelSU
# shell and the APatch shell.
#
# It leaves no NightJar change behind in two cases:
#   - uninstall: the root manager removes the module and runs uninstall.sh. That script loads
#     this file and starts nj_orphan_job uninstall in the background.
#   - orphan: the app is uninstalled while the module stays. The service stage loads this file
#     by glob; it then starts one background check (nj_orphan_check). When the package manager
#     works and does not know the app, the check marks the module for removal and runs the job.
#
# The job (nj_orphan_job):
#   1. Waits for the end of boot (sys.boot_completed=1) and for the modem to run, at most
#      NJ_OR_WAIT_S seconds. After the time limit it continues: a late restore is better than none.
#   2. Stops every bridge process, so the restore gets the modem.
#   3. Runs the steps of the Restore action (nj_restore_all of lib/restore.sh): modem settings,
#      overlay flags, firewall chains, hook switches.
#   4. Removes the NightJar firewall rules and chains, clears every persist.nightjar.mast.* property,
#      removes the priv-app copy and stops the bridge processes again.
#   5. Deletes "$NJ_DATA_DIR" except restore/ and backup/. The user keeps those; the app's
#      "delete backups" or the user removes them. When the restore is not complete, it deletes
#      everything except journal/, stock/, backup/ and restore/: they hold the change log, the
#      stock snapshot and the reports, and a new install finds them and finishes the restore. The
#      module is removed in every case; an incomplete restore never keeps it.
#   6. Writes "$NJ_DATA_DIR/restore/uninstall-<unix ms>.json" with the result of each step.
# A failed step never stops the next one. Restoring the values that held before NightJar
# changed them is always allowed, also during a call or an emergency.
#
# When the data dir holds only restore/ and backup/, an earlier job already restored and cleaned
# up (for example the orphan job, then the uninstall of the same module at the next boot). Then
# the job does not run the modem restore again, because the bridge program is gone.
#
# The modem wait reads the remote processor state in sysfs. The names of the modem processor
# are in NJ_OR_MODEM_NAMES. A phone without such a processor waits only for the end of boot.

NJ_DATA_DIR="${NJ_DATA_DIR:-/data/adb/nightjar-mast}"

NJ_OR_PACKAGE="dev.nightjar.mast"
NJ_OR_GETPROP="${NJ_OR_GETPROP:-${NJ_RS_GETPROP:-getprop}}"
NJ_OR_SETPROP="${NJ_OR_SETPROP:-${NJ_RS_SETPROP:-setprop}}"
NJ_OR_PM="${NJ_OR_PM:-pm}"
NJ_OR_KILL="${NJ_OR_KILL:-kill}"
NJ_OR_DATE="${NJ_OR_DATE:-${NJ_RS_DATE:-date}}"
NJ_OR_PROC="${NJ_OR_PROC:-/proc}"
NJ_OR_REMOTEPROC="${NJ_OR_REMOTEPROC:-/sys/class/remoteproc}"
# The remote processor names of the modem, as the kernel shows them in "name".
NJ_OR_MODEM_NAMES="${NJ_OR_MODEM_NAMES:-mpss modem}"
NJ_OR_BRIDGE="${NJ_OR_BRIDGE:-$NJ_DATA_DIR/bin/nightjar-mast-bridge}"
# The longest wait for the end of boot and the modem in the job, in seconds. The wait blocks on
# events (the boot property, the state of the modem processor). The limit is one deadline for the
# whole wait, not a poll time.
NJ_OR_WAIT_S="${NJ_OR_WAIT_S:-180}"
# The commands that block on events. Tests replace them.
#   $NJ_OR_WAIT_CMD SECONDS             blocks until the boot property or the state of a modem
#                                   processor changes, or until SECONDS pass. Returns 0 after a
#                                   change, 2 at the limit, 1 when the shell cannot wait.
#   $NJ_OR_WAIT_EXIT SECONDS        blocks until the bridge has ended or until SECONDS pass.
NJ_OR_WAIT_CMD="${NJ_OR_WAIT_CMD:-nj_or_wait_event}"
NJ_OR_WAIT_EXIT="${NJ_OR_WAIT_EXIT:-nj_or_wait_exit}"
#   $NJ_OR_WAIT_BOOT SECONDS        blocks until sys.boot_completed changes or until SECONDS pass.
NJ_OR_WAIT_BOOT="${NJ_OR_WAIT_BOOT:-nj_or_wait_boot}"
# The longest wait for the end of boot in the orphan check, in seconds.
NJ_OR_BOOT_WAIT_S="${NJ_OR_BOOT_WAIT_S:-600}"
# The longest wait for a stopped bridge process to end, in seconds.
NJ_OR_STOP_S="${NJ_OR_STOP_S:-5}"
# The longest run of one tool, in seconds.
NJ_OR_TOOL_S="${NJ_OR_TOOL_S:-15}"
NJ_OR_TIMEOUT="${NJ_OR_TIMEOUT:-${NJ_RS_TIMEOUT:-timeout}}"
# Most processes, properties, chains and data dir entries handled per run.
NJ_OR_MAX_PROCS=16
NJ_OR_MAX_PROPS=64
NJ_OR_MAX_ENTRIES=256
NJ_OR_MAX_NAME_TRIES=1000

# Runs the command in $2... with the time limit $1 (seconds) when "timeout" is available.
nj_or_bounded() {
  nj_or_secs="$1"
  shift
  if command -v "$NJ_OR_TIMEOUT" >/dev/null 2>&1; then
    "$NJ_OR_TIMEOUT" "$nj_or_secs" "$@"
  else
    "$@"
  fi
}

nj_or_prop() {
  nj_or_bounded "$NJ_OR_TOOL_S" "$NJ_OR_GETPROP" "$1" 2>/dev/null
}

nj_or_booted() {
  [ "$(nj_or_prop sys.boot_completed)" = "1" ]
}

# Prints "running" when a modem processor runs, "stopped" when one is there but does not run,
# and "absent" when the phone has no modem processor that this helper knows.
nj_or_modem_state() {
  nj_or_found=0
  for nj_or_rp in "$NJ_OR_REMOTEPROC"/*; do
    [ -f "$nj_or_rp/name" ] || continue
    IFS= read -r nj_or_name < "$nj_or_rp/name" || continue
    for nj_or_want in $NJ_OR_MODEM_NAMES; do
      case "$nj_or_name" in
        *"$nj_or_want"*)
          nj_or_found=1
          nj_or_state=""
          [ -f "$nj_or_rp/state" ] && IFS= read -r nj_or_state < "$nj_or_rp/state"
          if [ "$nj_or_state" = "running" ]; then
            echo running
            return 0
          fi
          ;;
      esac
    done
  done
  if [ "$nj_or_found" -eq 1 ]; then echo stopped; else echo absent; fi
}

# The time now in seconds, or nothing when the clock cannot be read.
nj_or_now() {
  nj_or_t="$("$NJ_OR_DATE" +%s 2>/dev/null)"
  case "$nj_or_t" in
    '' | *[!0-9]*) return 0 ;;
  esac
  printf '%s\n' "$nj_or_t"
}

# Prints the state files of the modem processors, one per line.
nj_or_modem_state_files() {
  for nj_or_rp in "$NJ_OR_REMOTEPROC"/*; do
    [ -f "$nj_or_rp/name" ] && [ -f "$nj_or_rp/state" ] || continue
    IFS= read -r nj_or_name < "$nj_or_rp/name" || continue
    for nj_or_want in $NJ_OR_MODEM_NAMES; do
      case "$nj_or_name" in
        *"$nj_or_want"*)
          printf '%s\n' "$nj_or_rp/state"
          break
          ;;
      esac
    done
  done
}

# Blocks until the boot property or the state of a modem processor changes, or until $1 seconds
# pass (nj_ev_wait of lib/events.sh). Returns 0 after a change, 2 at the limit and 1 when the
# shell cannot wait.
nj_or_wait_event() {
  nj_or_src="timeout:$1"
  nj_or_booted || nj_or_src="$nj_or_src prop:sys.boot_completed:$(nj_or_prop sys.boot_completed)"
  for nj_or_sf in $(nj_or_modem_state_files); do
    nj_or_src="$nj_or_src inotify:$nj_or_sf:c"
  done
  # shellcheck disable=SC2086
  nj_ev_wait $nj_or_src
}

# Blocks until sys.boot_completed changes or until $1 seconds pass. Returns 1 when the shell
# cannot wait.
nj_or_wait_boot() {
  nj_ev_wait "timeout:$1" "prop:sys.boot_completed:$(nj_or_prop sys.boot_completed)"
  nj_or_rc=$?
  [ "$nj_or_rc" -eq 0 ] || [ "$nj_or_rc" -eq 2 ]
}

# Blocks until the bridge has ended or until $1 seconds pass. The bridge holds the instance lock
# (run/bridge.lock) for its whole life, so a flock on that file ends when the bridge is gone.
# Returns at once when there is no lock file or no flock.
nj_or_wait_exit() {
  nj_or_lock="$NJ_DATA_DIR/run/bridge.lock"
  [ -e "$nj_or_lock" ] || return 0
  command -v flock >/dev/null 2>&1 || return 0
  nj_or_bounded "$1" flock "$nj_or_lock" true 2>/dev/null
  return 0
}

# Step 1. Waits for the end of boot and the modem, at most NJ_OR_WAIT_S seconds in all. Each pass
# checks the state, then blocks on $NJ_OR_WAIT_CMD until something changes. Sets NJ_OR_WAIT to
# ready or timeout and NJ_OR_MODEM_WAIT to running, stopped or absent. When the shell cannot
# wait, the wait ends as a timeout: a late restore is better than none.
nj_or_wait_ready() {
  nj_or_start="$(nj_or_now)"
  nj_or_last=0
  while :; do
    NJ_OR_MODEM_WAIT="$(nj_or_modem_state)"
    if nj_or_booted && [ "$NJ_OR_MODEM_WAIT" != "stopped" ]; then
      NJ_OR_WAIT=ready
      return 0
    fi
    if [ "$nj_or_last" -eq 1 ]; then
      NJ_OR_WAIT=timeout
      return 1
    fi
    nj_or_left="$NJ_OR_WAIT_S"
    nj_or_cur="$(nj_or_now)"
    if [ -n "$nj_or_start" ] && [ -n "$nj_or_cur" ]; then
      nj_or_left=$((NJ_OR_WAIT_S - (nj_or_cur - nj_or_start)))
    fi
    if [ "$nj_or_left" -le 0 ]; then
      NJ_OR_WAIT=timeout
      return 1
    fi
    "$NJ_OR_WAIT_CMD" "$nj_or_left" || nj_or_last=1
  done
}

# Prints the process IDs whose program is the bridge, at most NJ_OR_MAX_PROCS.
nj_or_bridge_pids() {
  nj_or_count=0
  for nj_or_dir in "$NJ_OR_PROC"/[0-9]*; do
    nj_or_pid="${nj_or_dir##*/}"
    case "$nj_or_pid" in
      '' | *[!0-9]*) continue ;;
    esac
    [ "$nj_or_pid" = "$$" ] && continue
    [ -r "$nj_or_dir/cmdline" ] || continue
    nj_or_arg0="$(tr '\000' '\n' < "$nj_or_dir/cmdline" 2>/dev/null | head -n 1)"
    case "$nj_or_arg0" in
      "$NJ_OR_BRIDGE") ;;
      *) continue ;;
    esac
    [ "$nj_or_count" -lt "$NJ_OR_MAX_PROCS" ] || break
    nj_or_count=$((nj_or_count + 1))
    echo "$nj_or_pid"
  done
}

# Steps 2 and 4. Stops every bridge process: TERM, a short wait, then KILL. Sets
# NJ_OR_BRIDGE_LEFT to the number of processes that still run. Returns 1 when one still runs.
nj_or_stop_bridges() {
  nj_or_pids="$(nj_or_bridge_pids)"
  NJ_OR_BRIDGE_LEFT=0
  [ -n "$nj_or_pids" ] || return 0
  for nj_or_p in $nj_or_pids; do
    "$NJ_OR_KILL" -TERM "$nj_or_p" 2>/dev/null
  done
  # Blocks until the bridge has ended or the stop limit passes. Processes that still run after
  # it get KILL.
  [ -z "$(nj_or_bridge_pids)" ] || "$NJ_OR_WAIT_EXIT" "$NJ_OR_STOP_S"
  for nj_or_p in $(nj_or_bridge_pids); do
    "$NJ_OR_KILL" -KILL "$nj_or_p" 2>/dev/null
  done
  for nj_or_p in $(nj_or_bridge_pids); do
    NJ_OR_BRIDGE_LEFT=$((NJ_OR_BRIDGE_LEFT + 1))
  done
  [ "$NJ_OR_BRIDGE_LEFT" -eq 0 ]
}

# Step 4. Clears every persist.nightjar.mast.* property that has a value. It touches no other
# property. Sets NJ_OR_PROPS_LEFT.
nj_or_clear_props() {
  NJ_OR_PROPS_LEFT=0
  nj_or_all="$(nj_or_bounded "$NJ_OR_TOOL_S" "$NJ_OR_GETPROP" 2>/dev/null)" || {
    # The list cannot be read: nothing is known to be cleared.
    NJ_OR_PROPS_LEFT=1
    return 1
  }
  nj_or_names=""
  nj_or_count=0
  while IFS= read -r nj_or_line; do
    case "$nj_or_line" in
      "[persist.nightjar.mast."*"]: ["*"]") ;;
      *) continue ;;
    esac
    nj_or_name="${nj_or_line#\[}"
    nj_or_name="${nj_or_name%%\]*}"
    nj_or_value="${nj_or_line#*\]: \[}"
    nj_or_value="${nj_or_value%\]}"
    [ -n "$nj_or_value" ] || continue
    case "$nj_or_name" in
      *[!A-Za-z0-9._-]*) continue ;;
    esac
    [ "$nj_or_count" -lt "$NJ_OR_MAX_PROPS" ] || break
    nj_or_count=$((nj_or_count + 1))
    nj_or_names="$nj_or_names $nj_or_name"
  done <<EOF
$nj_or_all
EOF
  for nj_or_name in $nj_or_names; do
    nj_or_bounded "$NJ_OR_TOOL_S" "$NJ_OR_SETPROP" "$nj_or_name" "" >/dev/null 2>&1
    # The hooked processes read the properties again only after the change notice.
    nj_or_bounded "$NJ_OR_TOOL_S" service call activity 1599295570 >/dev/null 2>&1
    [ -z "$(nj_or_prop "$nj_or_name")" ] || NJ_OR_PROPS_LEFT=$((NJ_OR_PROPS_LEFT + 1))
  done
  # Hooked processes read the cleared values at once.
  [ -z "$nj_or_names" ] || ! command -v nj_ev_notify_props >/dev/null 2>&1 || nj_ev_notify_props
  [ "$NJ_OR_PROPS_LEFT" -eq 0 ]
}

# Step 4. Removes the NightJar firewall rules and chains. The firewall helper deletes its own
# chains and the jump from oem_out; then each nj_ chain that is left and empty is deleted. Sets
# NJ_OR_CHAINS_LEFT to the nj_ chains that stay.
nj_or_remove_chains() {
  command -v nj_fw_teardown_all >/dev/null 2>&1 && nj_fw_teardown_all >/dev/null 2>&1
  NJ_OR_CHAINS_LEFT=0
  command -v nj_rs_list_chains >/dev/null 2>&1 || return 0
  for nj_or_tool in "$NJ_RS_IPTABLES" "$NJ_RS_IP6TABLES"; do
    [ -x "$nj_or_tool" ] || continue
    for nj_or_table in $NJ_RS_TABLES; do
      nj_or_drop_jumps "$nj_or_tool" "$nj_or_table"
      for nj_or_c in $(nj_rs_list_chains "$nj_or_tool" "$nj_or_table"); do
        nj_or_bounded "$NJ_OR_TOOL_S" "$nj_or_tool" -w -t "$nj_or_table" -F "$nj_or_c" >/dev/null 2>&1
        nj_or_bounded "$NJ_OR_TOOL_S" "$nj_or_tool" -w -t "$nj_or_table" -X "$nj_or_c" >/dev/null 2>&1 ||
          NJ_OR_CHAINS_LEFT=$((NJ_OR_CHAINS_LEFT + 1))
      done
    done
  done
  [ "$NJ_OR_CHAINS_LEFT" -eq 0 ]
}

# Deletes each rule of table $2 (iptables program $1) in a chain that is not an nj_ chain and
# that jumps to an nj_ chain. Without these jumps the nj_ chains can be deleted. It changes no
# other rule. At most NJ_OR_MAX_PROPS rules per table.
nj_or_drop_jumps() {
  nj_or_rules="$(nj_or_bounded "$NJ_OR_TOOL_S" "$1" -w -t "$2" -S 2>/dev/null)" || return 0
  nj_or_count=0
  while IFS= read -r nj_or_line; do
    case "$nj_or_line" in
      "-A njmast_"*) continue ;;
      "-A "*" -j njmast_"* | "-A "*" -g njmast_"*) ;;
      *) continue ;;
    esac
    # Only plain rule text: no quotes or shell characters, so word splitting gives the rule.
    case "$nj_or_line" in
      *[!A-Za-z0-9_./:,=!\ -]*) continue ;;
    esac
    [ "$nj_or_count" -lt "$NJ_OR_MAX_PROPS" ] || break
    nj_or_count=$((nj_or_count + 1))
    nj_or_spec="${nj_or_line#-A }"
    # shellcheck disable=SC2086
    nj_or_bounded "$NJ_OR_TOOL_S" "$1" -w -t "$2" -D $nj_or_spec >/dev/null 2>&1
  done <<EOF
$nj_or_rules
EOF
}

# True when the data dir $1 holds nothing but restore/ and backup/.
nj_or_only_kept() {
  for nj_or_e in "$1"/* "$1"/.[!.]* "$1"/..?*; do
    [ -e "$nj_or_e" ] || [ -L "$nj_or_e" ] || continue
    case "${nj_or_e##*/}" in
      restore | backup) ;;
      *) return 1 ;;
    esac
  done
  return 0
}

# True when $1 is a data dir that this helper may clean: an absolute path whose last part is
# "nightjar-mast", with no "..", that is a real dir and not a link.
nj_or_safe_data_dir() {
  case "$1" in
    /*/nightjar-mast) ;;
    *) return 1 ;;
  esac
  case "$1" in
    *//* | */../* | */./*) return 1 ;;
  esac
  [ -d "$1" ] && [ ! -L "$1" ]
}

# True when the name $1 is in the space separated keep list $2.
nj_or_is_kept() {
  for nj_or_k in $2; do
    [ "$1" = "$nj_or_k" ] && return 0
  done
  return 1
}

# Step 5. Deletes every entry of the data dir except the names in the keep list $1 (default:
# "restore backup"). A complete restore keeps the reports and the backups. An incomplete restore
# also keeps journal and stock, so that a new install finishes it. Sets NJ_OR_CLEANUP to done,
# partial or refused.
nj_or_cleanup() {
  nj_or_keep="${1:-restore backup}"
  if ! nj_or_safe_data_dir "$NJ_DATA_DIR"; then
    NJ_OR_CLEANUP=refused
    return 1
  fi
  NJ_OR_CLEANUP=done
  nj_or_count=0
  for nj_or_e in "$NJ_DATA_DIR"/* "$NJ_DATA_DIR"/.[!.]* "$NJ_DATA_DIR"/..?*; do
    [ -e "$nj_or_e" ] || [ -L "$nj_or_e" ] || continue
    nj_or_is_kept "${nj_or_e##*/}" "$nj_or_keep" && continue
    [ "$nj_or_count" -lt "$NJ_OR_MAX_ENTRIES" ] || {
      NJ_OR_CLEANUP=partial
      break
    }
    nj_or_count=$((nj_or_count + 1))
    # rm on a link removes the link only, never its target.
    rm -rf "$nj_or_e" 2>/dev/null
    if [ -e "$nj_or_e" ] || [ -L "$nj_or_e" ]; then
      NJ_OR_CLEANUP=partial
    fi
  done
  [ "$NJ_OR_CLEANUP" = "done" ]
}

nj_or_bool() {
  if [ "$1" -eq 0 ]; then printf true; else printf false; fi
}

# Step 6. Writes the report "$NJ_DATA_DIR/restore/uninstall-<unix ms>.json" atomically. The
# values are fixed keys and numbers, so they need no JSON escape. Returns 1 when it fails.
nj_or_write_report() {
  nj_or_now="$("$NJ_OR_DATE" +%s 2>/dev/null)"
  case "$nj_or_now" in
    '' | *[!0-9]*) return 1 ;;
  esac
  nj_or_dir="$NJ_DATA_DIR/restore"
  mkdir -p "$nj_or_dir" 2>/dev/null || return 1
  chmod 700 "$nj_or_dir" 2>/dev/null
  nj_or_ms=$((nj_or_now * 1000))
  nj_or_n=0
  while [ -e "$nj_or_dir/uninstall-$nj_or_ms.json" ]; do
    nj_or_n=$((nj_or_n + 1))
    [ "$nj_or_n" -ge "$NJ_OR_MAX_NAME_TRIES" ] && return 1
    nj_or_ms=$((nj_or_ms + 1))
  done
  nj_or_tmp="$nj_or_dir/.uninstall-$nj_or_ms.tmp"
  {
    printf '{"version":1,"trigger":"%s","unix_ms":%s,' "$NJ_OR_TRIGGER" "$nj_or_ms"
    printf '"wait":"%s","modem_wait":"%s",' "$NJ_OR_WAIT" "$NJ_OR_MODEM_WAIT"
    printf '"restore":"%s","modem":"%s",' "$NJ_OR_RESTORE" "${NJ_RS_MODEM:-not_run}"
    printf '"chains_left":%s,"props_left":%s,"bridges_left":%s,' \
      "$NJ_OR_CHAINS_LEFT" "$NJ_OR_PROPS_LEFT" "$NJ_OR_BRIDGE_LEFT"
    printf '"privapp_copy":"%s","data":"%s","all_restored":%s}\n' \
      "$NJ_OR_PRIVAPP" "$NJ_OR_CLEANUP" "$(nj_or_bool "$NJ_OR_STATUS")"
  } >"$nj_or_tmp" 2>/dev/null || {
    rm -f "$nj_or_tmp" 2>/dev/null
    return 1
  }
  chmod 600 "$nj_or_tmp" 2>/dev/null
  mv -f "$nj_or_tmp" "$nj_or_dir/uninstall-$nj_or_ms.json" 2>/dev/null || {
    rm -f "$nj_or_tmp" 2>/dev/null
    return 1
  }
  return 0
}

# The job. $1 is the trigger, uninstall or orphan; $2 is the module dir, which can be gone.
# Prints one short line per step. Returns 0 when every item is restored.
nj_orphan_job() {
  NJ_OR_TRIGGER="$1"
  case "$NJ_OR_TRIGGER" in
    uninstall | orphan) ;;
    *) NJ_OR_TRIGGER=uninstall ;;
  esac
  nj_or_mod="$2"
  NJ_OR_STATUS=0
  NJ_RS_MODEM=""

  nj_or_wait_ready || NJ_OR_STATUS=1
  echo "wait: $NJ_OR_WAIT, modem $NJ_OR_MODEM_WAIT"
  nj_or_stop_bridges

  if nj_or_only_kept "$NJ_DATA_DIR"; then
    # An earlier job restored and cleaned up. The bridge program is gone with the data dir.
    NJ_OR_RESTORE=already_done
    NJ_RS_MODEM=already_restored
    echo "restore: done by an earlier run"
  elif command -v nj_restore_all >/dev/null 2>&1; then
    if nj_restore_all; then NJ_OR_RESTORE=restored; else NJ_OR_RESTORE=partial; NJ_OR_STATUS=1; fi
  else
    NJ_OR_RESTORE=helper_missing
    NJ_OR_STATUS=1
    echo "restore: the restore helper of the module is missing"
  fi

  nj_or_remove_chains || NJ_OR_STATUS=1
  nj_or_clear_props || NJ_OR_STATUS=1
  NJ_OR_PRIVAPP=gone
  if [ -n "$nj_or_mod" ] && [ -d "$nj_or_mod" ] && command -v nj_privapp_remove_copy >/dev/null 2>&1; then
    if nj_privapp_remove_copy "$nj_or_mod"; then NJ_OR_PRIVAPP=removed; else NJ_OR_PRIVAPP=left; NJ_OR_STATUS=1; fi
  fi
  nj_or_stop_bridges || NJ_OR_STATUS=1
  echo "cleanup: chains left $NJ_OR_CHAINS_LEFT, properties left $NJ_OR_PROPS_LEFT, bridge processes left $NJ_OR_BRIDGE_LEFT"

  case "$NJ_RS_MODEM" in
    restored | already_restored) nj_or_cleanup "restore backup" || NJ_OR_STATUS=1 ;;
    *)
      # The restore is not complete. The journal, the stock snapshot, the backups and the
      # reports stay for a new install; everything else is deleted, and the module goes anyway.
      NJ_OR_STATUS=1
      if nj_or_cleanup "restore backup journal stock"; then
        NJ_OR_CLEANUP=kept_for_restore
        # A new install takes the snapshot as carried over.
        if [ -d "$NJ_DATA_DIR/stock" ]; then
          : > "$NJ_DATA_DIR/stock/kept-after-uninstall" 2>/dev/null
        fi
      fi
      ;;
  esac
  echo "data: $NJ_OR_CLEANUP"
  nj_or_write_report || echo "report: not written"
  return "$NJ_OR_STATUS"
}

# True only when the package manager answers and does not know the app. A package manager that
# does not answer, or that does not know the framework package, gives false: unknown is never
# read as "the app is gone".
nj_or_app_gone() {
  nj_or_bounded "$NJ_OR_TOOL_S" "$NJ_OR_PM" path android 2>/dev/null | grep -q '^package:' || return 1
  nj_or_out="$(nj_or_bounded "$NJ_OR_TOOL_S" "$NJ_OR_PM" path "$NJ_OR_PACKAGE" 2>/dev/null)"
  nj_or_code=$?
  printf '%s\n' "$nj_or_out" | grep -q '^package:' && return 1
  # pm prints nothing and exits 1 for an unknown package. A time limit or a crash is unknown.
  [ "$nj_or_code" -eq 0 ] || [ "$nj_or_code" -eq 1 ]
}

# The orphan check for the module dir $1. Waits for the end of boot, then reads the app once.
# When that read misses the app, it marks the module for removal and runs the job. Returns 0
# when the app is there or the check cannot decide.
nj_orphan_check() {
  [ -n "$1" ] && [ -d "$1" ] || return 0
  [ -e "$1/disable" ] || [ -e "$1/remove" ] && return 0
  # Blocks on the boot property, at most NJ_OR_BOOT_WAIT_S seconds in all. A shell that cannot
  # wait decides nothing.
  nj_or_start="$(nj_or_now)"
  until nj_or_booted; do
    nj_or_left="$NJ_OR_BOOT_WAIT_S"
    nj_or_cur="$(nj_or_now)"
    if [ -n "$nj_or_start" ] && [ -n "$nj_or_cur" ]; then
      nj_or_left=$((NJ_OR_BOOT_WAIT_S - (nj_or_cur - nj_or_start)))
    fi
    [ "$nj_or_left" -gt 0 ] || return 0
    "$NJ_OR_WAIT_BOOT" "$nj_or_left" || return 0
  done
  nj_or_app_gone || return 0
  # Mark the module first: the firewall watch and the priv-app step stop at this flag.
  touch "$1/remove" 2>/dev/null
  nj_or_load_helpers "$1"
  nj_orphan_job orphan "$1"
}

# Loads the restore and priv-app helpers of the module dir $1 when they are not loaded. The
# service stage loads the helpers in name order, so this background check started before them.
# Call it only after the module is marked for removal: the priv-app helper then starts nothing.
nj_or_load_helpers() {
  if ! command -v nj_ev_wait >/dev/null 2>&1 && [ -f "$1/lib/events.sh" ]; then
    . "$1/lib/events.sh"
  fi
  if ! command -v nj_restore_all >/dev/null 2>&1 && [ -f "$1/lib/restore.sh" ]; then
    . "$1/lib/restore.sh"
  fi
  if ! command -v nj_privapp_remove_copy >/dev/null 2>&1 && [ -f "$1/lib/privapp.sh" ]; then
    . "$1/lib/privapp.sh"
  fi
}

# The service stage loads this file by glob. Start one orphan check in the background.
case "${0##*/}" in
  service.sh)
    if [ -n "${MODDIR:-}" ]; then
      # An exec in a subshell, so the background check holds no copy of the caller's output.
      (
        exec </dev/null >/dev/null 2>&1
        nj_orphan_check "$MODDIR"
      ) &
    fi
    ;;
esac
