#!/system/bin/sh
# NightJar Mast restore helper. POSIX sh, for the Magisk busybox ash, the KernelSU shell and the
# APatch shell.
#
# nj_restore_all undoes what NightJar changed on the phone, also when the app does not work:
#   1. Modem and framework settings: it stops the bridge supervisor and the running bridge (the
#      running bridge holds the instance lock, so "restore-all" would answer busy), runs
#      "nightjar-mast-bridge restore-all" once, and starts the supervisor again. "restore-all" is
#      the one restore plan of NightJar, the same one that the app "Restore everything" and the
#      bridge uninstall watch run. It puts back each value of the mutation log (modem layer
#      first; a value that a person changed after NightJar stays; a firmware change is reported;
#      a missing SIM is skipped and reported) and then each setting of the framework revert
#      store (network types, toggles, settings, packages). It writes a restore report. The app
#      reads the report when it connects and pauses its policy. Every put-back runs at once, also
#      during a call.
#   2. Overlay flags: it removes the flag files in "$NJ_DATA_DIR/overlay" ("enabled" and
#      "<name>.enabled"), so the next boot binds no overlay file. The overlay files stay.
#   3. Firewall: it flushes every chain whose name starts with "njmast_" in the filter,
#      nat, mangle and raw tables, for IPv4 and IPv6. It touches no other chain.
#   4. Properties: it clears every persist.nightjar.mast.* property that has a value. It touches
#      no other property.
# Steps 2 to 4 run also when step 1 fails, and the script prints one short line per item.
#
# When the bridge cannot restore the modem settings (missing or damaged program, another bridge
# process, no restore step, time limit), the script writes a restore report itself, so the app
# still pauses its policy when it connects.
#
# Restoring the values that held before NightJar changed them is always allowed, also during a
# call or an emergency. Each external command has a time limit when the shell has "timeout".
#
# action.sh loads this file and calls nj_restore_all. The service stage loads every lib/*.sh by
# glob: then this file only defines the functions and does nothing.

NJ_DATA_DIR="${NJ_DATA_DIR:-/data/adb/nightjar-mast}"

NJ_RS_BRIDGE="${NJ_RS_BRIDGE:-$NJ_DATA_DIR/bin/nightjar-mast-bridge}"
NJ_RS_IPTABLES="${NJ_RS_IPTABLES:-/system/bin/iptables}"
NJ_RS_IP6TABLES="${NJ_RS_IP6TABLES:-/system/bin/ip6tables}"
NJ_RS_GETPROP="${NJ_RS_GETPROP:-getprop}"
NJ_RS_SETPROP="${NJ_RS_SETPROP:-setprop}"
NJ_RS_TIMEOUT="${NJ_RS_TIMEOUT:-timeout}"
NJ_RS_DATE="${NJ_RS_DATE:-date}"
# The longest run of the bridge restore, in seconds.
NJ_RS_BRIDGE_SECONDS="${NJ_RS_BRIDGE_SECONDS:-180}"
# The longest run of one iptables or property command, in seconds.
NJ_RS_TOOL_SECONDS="${NJ_RS_TOOL_SECONDS:-15}"
# The longest wait for the running bridge to end after TERM, and after KILL, in seconds. The
# wait blocks on the instance lock of that bridge (flock). It is a limit, not a delay.
NJ_RS_STOP_WAIT="${NJ_RS_STOP_WAIT:-10}"
NJ_RS_KILL_WAIT="${NJ_RS_KILL_WAIT:-3}"
# The signal command. Tests replace it.
NJ_RS_KILL="${NJ_RS_KILL:-kill}"
# The process folder, the instance lock and the supervisor files. Tests replace the folder.
NJ_RS_PROC_DIR="${NJ_RS_PROC_DIR:-/proc}"
NJ_RS_LOCK_FILE="${NJ_RS_LOCK_FILE:-$NJ_DATA_DIR/run/bridge.lock}"
NJ_RS_SUPERVISOR_PID_FILE="${NJ_RS_SUPERVISOR_PID_FILE:-$NJ_DATA_DIR/run/bridge-supervisor.pid}"
# The folder with events.sh and bridge.sh. The caller (action.sh or request.sh) sets it.
NJ_RS_LIB="${NJ_RS_LIB:-${NJ_RQ_LIB:-${MODDIR:+$MODDIR/lib}}}"
# 1 when this run stopped the supervisor or the bridge, so it starts the supervisor again.
NJ_RS_STOPPED=0

NJ_RS_OVERLAY_DIR="$NJ_DATA_DIR/overlay"
NJ_RS_REPORT_DIR="$NJ_DATA_DIR/restore"
NJ_RS_TABLES="filter nat mangle raw"
# Most chains flushed per table and family, most properties cleared, most report names tried.
NJ_RS_MAX_CHAINS=32
NJ_RS_MAX_PROPS=32
NJ_RS_MAX_NAME_TRIES=1000
# Most lines of the bridge output that the script prints.
NJ_RS_MAX_BRIDGE_LINES=3

# The exit codes of nightjar-bridge.
NJ_RS_EXIT_OK=0
NJ_RS_EXIT_FAILURE=1
NJ_RS_EXIT_NOT_AVAILABLE=3
NJ_RS_EXIT_BUSY=4
# The exit code of "timeout" when the time limit stops the command.
NJ_RS_EXIT_TIMEOUT=124

NJ_RS_NOT_RESTORED="modem settings not restored: open NightJar or see the restore guide"
NJ_RS_GUIDE="The restore guide is on the NightJar Mast website, on the page Backups and Restore everything."

# Runs the command in $2... with the time limit $1 (seconds) when "timeout" is available.
nj_rs_bounded() {
  nj_rs_secs="$1"
  shift
  if command -v "$NJ_RS_TIMEOUT" >/dev/null 2>&1; then
    "$NJ_RS_TIMEOUT" "$nj_rs_secs" "$@"
  else
    "$@"
  fi
}

# Prints the process IDs whose program path is exactly $1: the first word of each
# <proc>/<pid>/cmdline. A bare program name never matches, so the process of another app that
# has the same file name is never touched.
nj_rs_pids_of() {
  for nj_rs_pd in "$NJ_RS_PROC_DIR"/[0-9]*; do
    [ -r "$nj_rs_pd/cmdline" ] || continue
    nj_rs_arg0="$(tr '\0' '\n' < "$nj_rs_pd/cmdline" 2>/dev/null | head -n 1)"
    [ "$nj_rs_arg0" = "$1" ] && printf '%s\n' "${nj_rs_pd##*/}"
  done
  return 0
}

# Blocks until the instance lock of the bridge is free, at most $1 seconds. The bridge holds
# run/bridge.lock for its whole life, so a flock on that file ends when the bridge is gone.
# Returns 0 when the lock is free (also when there is no lock file or no flock to wait with, and
# the restore itself then answers busy if a bridge still runs) and 1 when the time ran out.
nj_rs_wait_lock() {
  [ -e "$NJ_RS_LOCK_FILE" ] || return 0
  command -v flock >/dev/null 2>&1 || return 0
  nj_rs_bounded "$1" flock "$NJ_RS_LOCK_FILE" true 2>/dev/null
}

# Sends the signal $1 to every process that runs the bridge program.
nj_rs_signal_bridge() {
  for nj_rs_bp in $(nj_rs_pids_of "$NJ_RS_BRIDGE"); do
    "$NJ_RS_KILL" "-$1" "$nj_rs_bp" 2>/dev/null && NJ_RS_STOPPED=1
  done
  return 0
}

# Stops the supervisor, so that it cannot start the bridge again, and then the running bridge:
# TERM, a wait on the instance lock, and KILL only when the bridge is still there after the
# wait. Sets NJ_RS_STOPPED to 1 when it stopped anything. The supervisor process ID is used only
# when its command line is the module service script, so a reused ID never makes this kill an
# unrelated process.
nj_rs_quiesce() {
  NJ_RS_STOPPED=0
  nj_rs_spid=""
  if [ -f "$NJ_RS_SUPERVISOR_PID_FILE" ]; then
    IFS= read -r nj_rs_spid < "$NJ_RS_SUPERVISOR_PID_FILE" || nj_rs_spid=""
  fi
  case "$nj_rs_spid" in
    '' | *[!0-9]*) nj_rs_spid="" ;;
  esac
  if [ -n "$nj_rs_spid" ] && [ -r "$NJ_RS_PROC_DIR/$nj_rs_spid/cmdline" ]; then
    nj_rs_scmd="$(tr '\0' ' ' < "$NJ_RS_PROC_DIR/$nj_rs_spid/cmdline" 2>/dev/null)"
    case "$nj_rs_scmd" in
      *service.sh*)
        "$NJ_RS_KILL" -TERM "$nj_rs_spid" 2>/dev/null && NJ_RS_STOPPED=1
        ;;
    esac
  fi
  nj_rs_signal_bridge TERM
  if [ "$NJ_RS_STOPPED" -eq 1 ] && ! nj_rs_wait_lock "$NJ_RS_STOP_WAIT"; then
    nj_rs_signal_bridge KILL
    nj_rs_wait_lock "$NJ_RS_KILL_WAIT"
  fi
  return 0
}

# Starts the supervisor again after the restore, when this run stopped it or the bridge. The
# supervisor loop starts the bridge. Does nothing when the helpers cannot be loaded, the module
# is disabled or the app is gone (nj_bridge_supervise decides that).
nj_rs_resume() {
  [ "$NJ_RS_STOPPED" -eq 1 ] || return 0
  if ! command -v nj_bridge_supervise >/dev/null 2>&1; then
    [ -n "$NJ_RS_LIB" ] || return 0
    [ -f "$NJ_RS_LIB/events.sh" ] && . "$NJ_RS_LIB/events.sh"
    [ -f "$NJ_RS_LIB/bridge.sh" ] && . "$NJ_RS_LIB/bridge.sh"
    command -v nj_bridge_supervise >/dev/null 2>&1 || return 0
  fi
  [ -n "${MODDIR:-}" ] || { [ -n "$NJ_RS_LIB" ] && MODDIR="${NJ_RS_LIB%/lib}"; }
  nj_bridge_supervise "$NJ_RS_BRIDGE"
  return 0
}

# Runs the bridge restore once. Prints its output. Returns its exit code.
nj_rs_run_bridge() {
  nj_rs_bounded "$NJ_RS_BRIDGE_SECONDS" "$NJ_RS_BRIDGE" --state-dir "$NJ_DATA_DIR" restore-all 2>&1
}

# Prints the last lines of the text in $1, each with two spaces in front.
nj_rs_tail() {
  [ -n "$1" ] || return 0
  printf '%s\n' "$1" | tail -n "$NJ_RS_MAX_BRIDGE_LINES" | while IFS= read -r nj_rs_l; do
    [ -n "$nj_rs_l" ] && printf '  %s\n' "$nj_rs_l"
  done
}

# Step 1. Sets NJ_RS_MODEM to restored, partial, busy, timeout, no_step or damaged, and prints
# the result. Returns 0 only when every modem setting is restored.
nj_rs_modem() {
  if [ ! -f "$NJ_RS_BRIDGE" ] || [ ! -s "$NJ_RS_BRIDGE" ] || [ ! -x "$NJ_RS_BRIDGE" ]; then
    NJ_RS_MODEM=damaged
  else
    # The running bridge holds the instance lock for its whole life, so it stops first. One run,
    # no second try: a bridge that still holds the lock gives the busy answer.
    nj_rs_quiesce
    nj_rs_out="$(nj_rs_run_bridge)"
    nj_rs_code=$?
    nj_rs_resume
    case "$nj_rs_code" in
      "$NJ_RS_EXIT_OK") NJ_RS_MODEM=restored ;;
      "$NJ_RS_EXIT_FAILURE") NJ_RS_MODEM=partial ;;
      "$NJ_RS_EXIT_BUSY") NJ_RS_MODEM=busy ;;
      "$NJ_RS_EXIT_NOT_AVAILABLE") NJ_RS_MODEM=no_step ;;
      "$NJ_RS_EXIT_TIMEOUT") NJ_RS_MODEM=timeout ;;
      # A usage error, a crash, a signal or a program that does not start: the program is damaged.
      *) NJ_RS_MODEM=damaged ;;
    esac
  fi

  case "$NJ_RS_MODEM" in
    restored)
      echo "modem settings: restored"
      nj_rs_tail "$nj_rs_out"
      return 0
      ;;
    partial)
      echo "modem settings: some items not restored: open NightJar or see the restore guide"
      nj_rs_tail "$nj_rs_out"
      return 1
      ;;
  esac
  echo "$NJ_RS_NOT_RESTORED"
  case "$NJ_RS_MODEM" in
    damaged) echo "  reason: the bridge program is missing or damaged" ;;
    busy) echo "  reason: another NightJar process uses the modem" ;;
    no_step) echo "  reason: this bridge has no restore step" ;;
    timeout) echo "  reason: the restore did not finish in $NJ_RS_BRIDGE_SECONDS seconds" ;;
  esac
  nj_rs_write_report "bridge_$NJ_RS_MODEM"
  return 1
}

# Writes a restore report of a run that did not restore the modem settings, with the reason
# key in $1. The bridge reads it like its own command line reports and sends it to the app.
# The write is atomic: a temporary file is moved to the final name. Returns 1 when it fails.
nj_rs_write_report() {
  nj_rs_secs_now="$("$NJ_RS_DATE" +%s 2>/dev/null)"
  case "$nj_rs_secs_now" in
    '' | *[!0-9]*) return 1 ;;
  esac
  mkdir -p "$NJ_RS_REPORT_DIR" 2>/dev/null || return 1
  chmod 700 "$NJ_RS_REPORT_DIR" 2>/dev/null
  nj_rs_ms=$((nj_rs_secs_now * 1000))
  nj_rs_n=0
  while [ -e "$NJ_RS_REPORT_DIR/restore-$nj_rs_ms.json" ]; do
    nj_rs_n=$((nj_rs_n + 1))
    [ "$nj_rs_n" -ge "$NJ_RS_MAX_NAME_TRIES" ] && return 1
    nj_rs_ms=$((nj_rs_ms + 1))
  done
  nj_rs_tmp="$NJ_RS_REPORT_DIR/.restore-$nj_rs_ms.tmp"
  {
    printf '{"version":1,"source":"cli","unix_ms":%s,"all_reverted":false,"exit_code":1,' "$nj_rs_ms"
    printf '"log":{"damaged_lines":0,"torn_tail":false,"quarantine":"not_needed","quarantined_lines":0,'
    printf '"quarantine_reason":null,"error":"%s"},"entries":[]}\n' "$1"
  } >"$nj_rs_tmp" 2>/dev/null || {
    rm -f "$nj_rs_tmp" 2>/dev/null
    return 1
  }
  chmod 600 "$nj_rs_tmp" 2>/dev/null
  mv -f "$nj_rs_tmp" "$NJ_RS_REPORT_DIR/restore-$nj_rs_ms.json" 2>/dev/null || {
    rm -f "$nj_rs_tmp" 2>/dev/null
    return 1
  }
  return 0
}

# Step 2. Removes the overlay flag files and prints the result. Returns 1 when a flag stays.
nj_rs_overlay() {
  nj_rs_removed=0
  nj_rs_left=0
  for nj_rs_f in "$NJ_RS_OVERLAY_DIR/enabled" "$NJ_RS_OVERLAY_DIR"/*.enabled; do
    # An unmatched pattern stays as the pattern text: it is not a file.
    [ -e "$nj_rs_f" ] || [ -L "$nj_rs_f" ] || continue
    if [ -d "$nj_rs_f" ] && [ ! -L "$nj_rs_f" ]; then
      nj_rs_left=$((nj_rs_left + 1))
      continue
    fi
    if rm -f "$nj_rs_f" 2>/dev/null && [ ! -e "$nj_rs_f" ] && [ ! -L "$nj_rs_f" ]; then
      nj_rs_removed=$((nj_rs_removed + 1))
    else
      nj_rs_left=$((nj_rs_left + 1))
    fi
  done
  if [ "$nj_rs_left" -gt 0 ]; then
    echo "overlay flags: $nj_rs_left not removed"
    return 1
  fi
  if [ "$nj_rs_removed" -gt 0 ]; then
    echo "overlay flags: removed ($nj_rs_removed), effective after the next restart"
  else
    echo "overlay flags: none set"
  fi
  return 0
}

# Prints the names of the NightJar Mast chains of table $2 for the iptables program $1, at most
# NJ_RS_MAX_CHAINS: every njmast_ chain.
# Prints nothing when the table or the program is not there.
nj_rs_list_chains() {
  nj_rs_rules="$(nj_rs_bounded "$NJ_RS_TOOL_SECONDS" "$1" -w -t "$2" -S 2>/dev/null)" || return 0
  nj_rs_count=0
  while IFS= read -r nj_rs_line; do
    case "$nj_rs_line" in
      "-N njmast_"*) ;;
      *) continue ;;
    esac
    nj_rs_chain="${nj_rs_line#-N }"
    case "$nj_rs_chain" in
      *[!A-Za-z0-9_]*) continue ;;
    esac
    [ "${#nj_rs_chain}" -le 28 ] || continue
    [ "$nj_rs_count" -lt "$NJ_RS_MAX_CHAINS" ] || break
    nj_rs_count=$((nj_rs_count + 1))
    echo "$nj_rs_chain"
  done <<EOF
$nj_rs_rules
EOF
}

# Step 3. Flushes the Mast chains and prints the result. Returns 1 when a flush fails.
nj_rs_chains() {
  nj_rs_flushed=0
  nj_rs_failed=0
  nj_rs_tools=0
  for nj_rs_tool in "$NJ_RS_IPTABLES" "$NJ_RS_IP6TABLES"; do
    [ -x "$nj_rs_tool" ] || continue
    nj_rs_tools=$((nj_rs_tools + 1))
    for nj_rs_table in $NJ_RS_TABLES; do
      for nj_rs_c in $(nj_rs_list_chains "$nj_rs_tool" "$nj_rs_table"); do
        if nj_rs_bounded "$NJ_RS_TOOL_SECONDS" "$nj_rs_tool" -w -t "$nj_rs_table" -F "$nj_rs_c" >/dev/null 2>&1; then
          nj_rs_flushed=$((nj_rs_flushed + 1))
        else
          nj_rs_failed=$((nj_rs_failed + 1))
        fi
      done
    done
  done
  if [ "$nj_rs_tools" -eq 0 ]; then
    echo "firewall chains: iptables not found"
    return 1
  fi
  if [ "$nj_rs_failed" -gt 0 ]; then
    echo "firewall chains: flushed $nj_rs_flushed, $nj_rs_failed failed"
    return 1
  fi
  if [ "$nj_rs_flushed" -gt 0 ]; then
    echo "firewall chains: flushed ($nj_rs_flushed)"
  else
    echo "firewall chains: none found"
  fi
  return 0
}

# Clears the property $1. Returns 0 when the property reads empty after the clear.
nj_rs_clear_prop() {
  nj_rs_bounded "$NJ_RS_TOOL_SECONDS" "$NJ_RS_SETPROP" "$1" "" >/dev/null 2>&1 || return 1
  # The hooked processes read the properties again only after the change notice.
  nj_rs_bounded "$NJ_RS_TOOL_SECONDS" service call activity 1599295570 >/dev/null 2>&1
  nj_rs_after="$(nj_rs_bounded "$NJ_RS_TOOL_SECONDS" "$NJ_RS_GETPROP" "$1" 2>/dev/null)"
  [ -z "$nj_rs_after" ]
}

# Step 4. Clears the NightJar Mast properties and prints the result. Returns 1 when one stays set.
# Only the exact prefix "persist.nightjar.mast." is cleared: a property of another NightJar app
# has its own prefix and stays.
nj_rs_props() {
  nj_rs_names=""
  if nj_rs_all="$(nj_rs_bounded "$NJ_RS_TOOL_SECONDS" "$NJ_RS_GETPROP" 2>/dev/null)"; then
    nj_rs_count=0
    while IFS= read -r nj_rs_line; do
      # A line is "[name]: [value]".
      case "$nj_rs_line" in
        "[persist.nightjar.mast."*"]: ["*"]") ;;
        *) continue ;;
      esac
      nj_rs_name="${nj_rs_line#\[}"
      nj_rs_name="${nj_rs_name%%\]*}"
      nj_rs_value="${nj_rs_line#*\]: \[}"
      nj_rs_value="${nj_rs_value%\]}"
      [ -n "$nj_rs_value" ] || continue
      case "$nj_rs_name" in
        *[!A-Za-z0-9._-]*) continue ;;
      esac
      [ "$nj_rs_count" -lt "$NJ_RS_MAX_PROPS" ] || break
      nj_rs_count=$((nj_rs_count + 1))
      nj_rs_names="$nj_rs_names $nj_rs_name"
    done <<EOF
$nj_rs_all
EOF
  else
    # The list cannot be read: clear the two switches that the bridge sets.
    nj_rs_names="persist.nightjar.mast.hook.disabled persist.nightjar.mast.hook.off"
  fi

  nj_rs_cleared=0
  nj_rs_stuck=0
  for nj_rs_name in $nj_rs_names; do
    if nj_rs_clear_prop "$nj_rs_name"; then
      nj_rs_cleared=$((nj_rs_cleared + 1))
    else
      nj_rs_stuck=$((nj_rs_stuck + 1))
    fi
  done
  if [ "$nj_rs_stuck" -gt 0 ]; then
    echo "properties: cleared $nj_rs_cleared, $nj_rs_stuck not cleared"
    return 1
  fi
  if [ "$nj_rs_cleared" -gt 0 ]; then
    echo "properties: cleared ($nj_rs_cleared)"
  else
    echo "properties: none set"
  fi
  return 0
}

# Runs the four steps in order and prints one line per item. Returns 0 when every item is
# restored, else 1. A failed step never stops the next one.
nj_restore_all() {
  echo "NightJar restore"
  nj_rs_status=0
  nj_rs_modem || nj_rs_status=1
  nj_rs_overlay || nj_rs_status=1
  nj_rs_chains || nj_rs_status=1
  nj_rs_props || nj_rs_status=1
  if [ "$nj_rs_status" -eq 0 ]; then
    echo "done: NightJar changes are restored"
  else
    echo "$NJ_RS_GUIDE"
  fi
  return "$nj_rs_status"
}
