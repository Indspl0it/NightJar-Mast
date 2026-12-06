#!/system/bin/sh
# NightJar Mast egress firewall. POSIX sh, for the Magisk busybox ash, the KernelSU shell and the
# APatch shell.
#
# It creates two chains in the filter table, for IPv4 and IPv6:
#   njmast_out   the entry chain. The only rule outside NightJar chains is "-A oem_out -j njmast_out".
#                oem_out is the hook chain that netd keeps for OEM rules. This file never flushes,
#                deletes or edits any other netd chain, and never creates oem_out.
#   njmast_tel   telemetry block rules. Empty here. Only the bridge adds rules.
#
# njmast_out has two rules. The first returns every core system user (uid 0 to 9999) at once:
# phone, IMS and emergency traffic runs as those users, so no telemetry rule can ever block an
# emergency call. The second sends all other traffic to njmast_tel.
#
# Older versions of this module also made the chains njmast_app_allow (downloader exceptions) and
# njmast_obs (traffic log). This version never uses them. Each full check deletes them where it
# finds them, and so does the teardown.
#
# Rules here return with RETURN or by the end of the chain, never with ACCEPT. oem_out comes
# before the netd accounting and firewall chains, so an ACCEPT here would skip them.
#
# The service stage loads this file by glob and starts nj_fw_watch in the background. The watch
# does one full check at start and then blocks until an event: netd stopped and started again (it
# rebuilds its chains and drops the jump), a re-check request of the app, or the module was
# disabled or removed. It has no timer. After each event it re-attaches the jump and builds the
# rules again when they are missing. When the module is disabled or removed, the watch removes
# every NightJar rule and chain and stops. nj_fw_teardown_all removes them at once, for
# uninstall.sh. A reboot also clears them: the rules live in the kernel only.

NJ_DATA_DIR="${NJ_DATA_DIR:-/data/adb/nightjar-mast}"

NJ_FW_IPTABLES="${NJ_FW_IPTABLES:-/system/bin/iptables}"
NJ_FW_IP6TABLES="${NJ_FW_IP6TABLES:-/system/bin/ip6tables}"
# The command that blocks until the watch has a reason to check again. It gets the module dir in
# $1 and returns 0 after an event and 1 when it cannot wait. Tests replace it.
NJ_FW_WAIT="${NJ_FW_WAIT:-nj_fw_wait_event}"
# The lock that the watch holds for its whole life. uninstall.sh blocks on it until the watch
# has ended.
NJ_FW_LOCK_FILE="${NJ_FW_LOCK_FILE:-$NJ_DATA_DIR/run/firewall.lock}"
# The service property of netd, which the watch follows.
NJ_FW_NETD_PROP="${NJ_FW_NETD_PROP:-init.svc.netd}"

NJ_FW_STATE_DIR="$NJ_DATA_DIR/firewall"
NJ_FW_PID_FILE="$NJ_DATA_DIR/run/firewall.pid"
# A write to this file wakes the watch for one full check. It sits in the state folder, which the
# watch already follows. The firewall_check request writes it.
NJ_FW_RECHECK_FILE="${NJ_FW_RECHECK_FILE:-$NJ_FW_STATE_DIR/recheck}"
# The chains that this version makes.
NJ_FW_CHAINS="njmast_out njmast_tel"
# The chains of older versions. They are deleted where they exist and never made again.
NJ_FW_LEGACY_CHAINS="njmast_app_allow njmast_obs"
# Most copies of the jump removed in one teardown.
NJ_FW_MAX_DETACH=8

NJ_FW_REATTACH=0
# The count of older chains that a check could not delete, for the status file.
NJ_FW_LEGACY_LEFT=0

# Runs iptables for the family in $1 (v4 or v6) with the other arguments. -w waits for the
# xtables lock, so a netd change at the same time does not make the command fail.
nj_fw_ipt() {
  nj_fw_fam="$1"
  shift
  if [ "$nj_fw_fam" = "v6" ]; then
    "$NJ_FW_IP6TABLES" -w "$@"
  else
    "$NJ_FW_IPTABLES" -w "$@"
  fi
}

nj_fw_available() {
  if [ "$1" = "v6" ]; then
    [ -x "$NJ_FW_IP6TABLES" ]
  else
    [ -x "$NJ_FW_IPTABLES" ]
  fi
}

nj_fw_chain_exists() {
  nj_fw_ipt "$1" -S "$2" >/dev/null 2>&1
}

nj_fw_ensure_chain() {
  nj_fw_chain_exists "$1" "$2" || nj_fw_ipt "$1" -N "$2"
}

# Rebuilds njmast_out. It is NightJar's own chain, so a flush here touches nothing else. The
# flush also removes any jump to a chain of an older version.
nj_fw_build_out() {
  nj_fw_ipt "$1" -F njmast_out || return 1
  nj_fw_ipt "$1" -A njmast_out -m owner --uid-owner 0-9999 -j RETURN || return 1
  nj_fw_ipt "$1" -A njmast_out -j njmast_tel || return 1
  return 0
}

nj_fw_attach() {
  nj_fw_ipt "$1" -C oem_out -j njmast_out >/dev/null 2>&1 && return 0
  nj_fw_ipt "$1" -A oem_out -j njmast_out
}

# Prints the chains of older versions that exist for the family in $1, space separated.
nj_fw_legacy_present() {
  nj_fw_lp=""
  for nj_fw_lc in $NJ_FW_LEGACY_CHAINS; do
    nj_fw_chain_exists "$1" "$nj_fw_lc" && nj_fw_lp="$nj_fw_lp $nj_fw_lc"
  done
  printf '%s\n' "${nj_fw_lp# }"
}

# Deletes the chains of older versions for the family in $1. A chain that another rule still
# points to stays: it is empty after the flush and does no harm. The status file counts it.
nj_fw_drop_legacy() {
  for nj_fw_dc in $NJ_FW_LEGACY_CHAINS; do
    nj_fw_chain_exists "$1" "$nj_fw_dc" || continue
    nj_fw_ipt "$1" -F "$nj_fw_dc" >/dev/null 2>&1
    nj_fw_ipt "$1" -X "$nj_fw_dc" >/dev/null 2>&1
  done
  return 0
}

# Builds every chain for one family and attaches the jump last, so that traffic meets complete
# chains only. njmast_tel keeps the rules that the bridge added. The chains of older versions go
# when the new njmast_out no longer points to them. Returns 3 when oem_out is not there yet.
nj_fw_setup() {
  nj_fw_chain_exists "$1" oem_out || return 3
  for nj_fw_c in $NJ_FW_CHAINS; do
    nj_fw_ensure_chain "$1" "$nj_fw_c" || return 1
  done
  nj_fw_build_out "$1" || return 1
  nj_fw_attach "$1" || return 1
  nj_fw_drop_legacy "$1"
  return 0
}

# Removes the jump and every NightJar chain, also the chains of older versions, for one family.
# It touches no other rule.
nj_fw_teardown() {
  nj_fw_available "$1" || return 0
  nj_fw_i=0
  while [ "$nj_fw_i" -lt "$NJ_FW_MAX_DETACH" ] &&
    nj_fw_ipt "$1" -C oem_out -j njmast_out >/dev/null 2>&1; do
    nj_fw_ipt "$1" -D oem_out -j njmast_out >/dev/null 2>&1 || break
    nj_fw_i=$((nj_fw_i + 1))
  done
  for nj_fw_c in $NJ_FW_CHAINS $NJ_FW_LEGACY_CHAINS; do
    nj_fw_chain_exists "$1" "$nj_fw_c" && nj_fw_ipt "$1" -F "$nj_fw_c" >/dev/null 2>&1
  done
  for nj_fw_c in $NJ_FW_CHAINS $NJ_FW_LEGACY_CHAINS; do
    nj_fw_chain_exists "$1" "$nj_fw_c" && nj_fw_ipt "$1" -X "$nj_fw_c" >/dev/null 2>&1
  done
  return 0
}

nj_fw_teardown_all() {
  nj_fw_teardown v4
  nj_fw_teardown v6
  NJ_FW_LEGACY_LEFT=0
  nj_fw_write_status removed removed removed
}

# Writes the status file atomically: overall state, IPv4 state, IPv6 state.
nj_fw_write_status() {
  mkdir -p "$NJ_FW_STATE_DIR" 2>/dev/null || return 1
  chmod 0700 "$NJ_FW_STATE_DIR" 2>/dev/null
  rm -f "$NJ_FW_STATE_DIR/status.partial"
  (
    umask 077
    printf 'state=%s\nv4=%s\nv6=%s\nreattach=%s\nlegacy_left=%s\n' \
      "$1" "$2" "$3" "$NJ_FW_REATTACH" "$NJ_FW_LEGACY_LEFT" \
      > "$NJ_FW_STATE_DIR/status.partial"
  ) || return 1
  mv -f "$NJ_FW_STATE_DIR/status.partial" "$NJ_FW_STATE_DIR/status"
}

# Checks one family and repairs it. $2 is 1 for the first check of the watch: it builds the rules
# again even when the chains are complete. Prints the family state: ok, reattached, no_oem_out,
# unavailable or failed.
nj_fw_check_family() {
  if ! nj_fw_available "$1"; then
    echo unavailable
    return 0
  fi
  if ! nj_fw_chain_exists "$1" oem_out; then
    echo no_oem_out
    return 0
  fi
  nj_fw_attached=no
  nj_fw_ipt "$1" -C oem_out -j njmast_out >/dev/null 2>&1 && nj_fw_attached=yes

  nj_fw_complete=yes
  for nj_fw_c in $NJ_FW_CHAINS; do
    nj_fw_chain_exists "$1" "$nj_fw_c" || nj_fw_complete=no
  done

  if [ "$nj_fw_complete" = no ] || [ "$2" = 1 ] || [ -n "$(nj_fw_legacy_present "$1")" ]; then
    if nj_fw_setup "$1"; then
      echo ok
    else
      echo failed
    fi
    return 0
  fi
  if [ "$nj_fw_attached" = no ]; then
    if nj_fw_attach "$1"; then
      echo reattached
    else
      echo failed
    fi
    return 0
  fi
  echo ok
}

# Counts the chains of older versions that still exist in both families.
nj_fw_count_legacy() {
  nj_fw_cl=0
  for nj_fw_cf in v4 v6; do
    nj_fw_available "$nj_fw_cf" || continue
    for nj_fw_cc in $(nj_fw_legacy_present "$nj_fw_cf"); do
      nj_fw_cl=$((nj_fw_cl + 1))
    done
  done
  printf '%s\n' "$nj_fw_cl"
}

# One watch step. $1 is 1 for the first step of the watch.
nj_fw_tick() {
  nj_fw_v4="$(nj_fw_check_family v4 "$1")"
  nj_fw_v6="$(nj_fw_check_family v6 "$1")"
  for nj_fw_s in "$nj_fw_v4" "$nj_fw_v6"; do
    [ "$nj_fw_s" = reattached ] && NJ_FW_REATTACH=$((NJ_FW_REATTACH + 1))
  done
  [ "$nj_fw_v4" = reattached ] && nj_fw_v4=ok
  [ "$nj_fw_v6" = reattached ] && nj_fw_v6=ok
  NJ_FW_LEGACY_LEFT="$(nj_fw_count_legacy)"
  if [ "$nj_fw_v4" = ok ] && { [ "$nj_fw_v6" = ok ] || [ "$nj_fw_v6" = unavailable ]; }; then
    nj_fw_state=ok
  elif [ "$nj_fw_v4" = ok ] || [ "$nj_fw_v6" = ok ]; then
    nj_fw_state=partial
  elif [ "$nj_fw_v4" = no_oem_out ] || [ "$nj_fw_v6" = no_oem_out ]; then
    nj_fw_state=waiting
  else
    nj_fw_state=failed
  fi
  nj_fw_write_status "$nj_fw_state" "$nj_fw_v4" "$nj_fw_v6"
}

# True when the module in $1 is disabled, marked for removal or gone.
nj_fw_should_stop() {
  [ ! -d "$1" ] || [ -e "$1/disable" ] || [ -e "$1/remove" ]
}

# Blocks until netd stopped and started again, the re-check file was written, or the module dir
# got a disable or remove file or went away. Returns 1 when the shell cannot wait.
nj_fw_wait_event() {
  mkdir -p "$NJ_FW_STATE_DIR" 2>/dev/null
  NJ_EV_NAMES="disable remove ${NJ_FW_RECHECK_FILE##*/}" \
    nj_ev_wait "inotify:$1:nyDM" "inotify:$NJ_FW_STATE_DIR:wy" \
    "propup:$NJ_FW_NETD_PROP:running"
}

# Takes the watch lock and keeps it until the process ends. Does nothing when flock is missing.
nj_fw_hold_lock() {
  command -v flock >/dev/null 2>&1 || return 0
  mkdir -p "${NJ_FW_LOCK_FILE%/*}" 2>/dev/null
  exec 8>"$NJ_FW_LOCK_FILE" 2>/dev/null || return 0
  flock 8 2>/dev/null
  return 0
}

# Blocks until no watch holds the lock, at most $1 seconds. A watch that was told to stop gives
# the lock up when it ends. Returns at once when there is no lock file or no flock.
nj_fw_wait_gone() {
  [ -e "$NJ_FW_LOCK_FILE" ] || return 0
  command -v flock >/dev/null 2>&1 || return 0
  if command -v timeout >/dev/null 2>&1; then
    timeout "$1" flock "$NJ_FW_LOCK_FILE" true 2>/dev/null
  else
    flock "$NJ_FW_LOCK_FILE" true 2>/dev/null
  fi
  return 0
}

# The watch loop for the module dir in $1. It runs until the module is disabled or removed, then
# removes every NightJar rule and stops. Each pass is a full check. Between passes the loop
# blocks on an event ($NJ_FW_WAIT). When the shell cannot wait, the watch says so in the status
# file and stops, so that it never spins.
nj_fw_watch() {
  nj_fw_hold_lock
  nj_fw_first=1
  while :; do
    if nj_fw_should_stop "$1"; then
      nj_fw_teardown_all
      rm -f "$NJ_FW_PID_FILE"
      return 0
    fi
    nj_fw_tick "$nj_fw_first"
    nj_fw_first=0
    if ! "$NJ_FW_WAIT" "$1"; then
      nj_fw_write_status no_events "$nj_fw_v4" "$nj_fw_v6"
      rm -f "$NJ_FW_PID_FILE"
      return 0
    fi
  done
}

# Prints the start time (clock ticks after boot) of process $1, or nothing when it is not known.
# A reused process id has another start time, so the pid file holds both values.
nj_fw_starttime() {
  nj_fw_stat=
  IFS= read -r nj_fw_stat < "/proc/$1/stat" 2>/dev/null || return 1
  # The name of the process is in brackets and can hold spaces: cut everything up to the last ")".
  nj_fw_stat=${nj_fw_stat##*) }
  # Field 22 of the file is field 20 of what is left (the state is the first).
  set -- $nj_fw_stat
  [ "$#" -ge 20 ] || return 1
  eval "nj_fw_start=\${20}"
  case "$nj_fw_start" in
    '' | *[!0-9]*) return 1 ;;
  esac
  printf '%s\n' "$nj_fw_start"
}
# True when a watch from an earlier start of the service stage still runs. The process id must
# have the start time that was recorded with it: a process id that the system gave to another
# process after the watch ended does not count.
nj_fw_running() {
  [ -f "$NJ_FW_PID_FILE" ] || return 1
  nj_fw_pid=
  nj_fw_recorded=
  IFS=' ' read -r nj_fw_pid nj_fw_recorded < "$NJ_FW_PID_FILE" || return 1
  case "$nj_fw_pid" in
    '' | *[!0-9]*) return 1 ;;
  esac
  case "$nj_fw_recorded" in
    '' | *[!0-9]*) return 1 ;;
  esac
  [ -d "/proc/$nj_fw_pid" ] || return 1
  nj_fw_now=$(nj_fw_starttime "$nj_fw_pid") || return 1
  [ "$nj_fw_now" = "$nj_fw_recorded" ]
}

# Starts one watch for the module dir in $1 in the background and records its process id.
nj_fw_start_watch() {
  # The watch runs for the whole boot, so it must not hold the output of the caller.
  # The redirect is an exec inside a subshell, not a redirect of the call: a shell that
  # redirects a call keeps a copy of the old output files open, and the caller would then never
  # see the end of its output. The watch ignores the hang-up of a root shell that ends.
  (
    exec </dev/null >/dev/null 2>&1
    trap '' HUP
    nj_fw_watch "$1"
  ) &
  mkdir -p "${NJ_FW_PID_FILE%/*}" 2>/dev/null && chmod 0700 "${NJ_FW_PID_FILE%/*}" 2>/dev/null
  nj_fw_new=$!
  nj_fw_new_start=$(nj_fw_starttime "$nj_fw_new") || nj_fw_new_start=0
  printf '%s %s\n' "$nj_fw_new" "$nj_fw_new_start" > "$NJ_FW_PID_FILE"
}

# One firewall re-check on request of the app (the firewall_check request, at app start). The
# module dir is in $1. It sets NJ_FW_CHECK_RESULT and returns 0 when the check is under way:
#   recheck_requested  a watch runs. The trigger file is written, which wakes the watch for one
#                      full check. It is an event, not a timer, and one request is one check.
#   watch_started      no watch ran (it ended or never started). One new watch starts, and a new
#                      watch begins with a full check.
# It returns 1 with module_disabled when the module is disabled or marked for removal, and with
# trigger_failed when the trigger file cannot be written. The firewall is then left as it is.
nj_fw_request_check() {
  NJ_FW_CHECK_RESULT=""
  if nj_fw_should_stop "$1"; then
    NJ_FW_CHECK_RESULT=module_disabled
    return 1
  fi
  if nj_fw_running; then
    if mkdir -p "$NJ_FW_STATE_DIR" 2>/dev/null && : > "$NJ_FW_RECHECK_FILE" 2>/dev/null; then
      NJ_FW_CHECK_RESULT=recheck_requested
      return 0
    fi
    NJ_FW_CHECK_RESULT=trigger_failed
    return 1
  fi
  nj_fw_start_watch "$1"
  NJ_FW_CHECK_RESULT=watch_started
  return 0
}

# Install step, run by customize.sh for an install or an update. It removes the chains of older
# versions (njmast_app_allow and njmast_obs) from a phone that still has them, so that the update
# leaves nothing of the traffic log or the download lock. It does nothing on a phone that has none.
# A watch of the older version would make the chains again after a netd restart, so the step stops
# that watch first. It then builds njmast_out in the new form, which removes the jumps to the older
# chains, and deletes them. The new watch starts at the next boot. Returns 1 when an older chain
# stays.
nj_fw_install() {
  nj_fw_old=""
  for nj_fw_if in v4 v6; do
    nj_fw_available "$nj_fw_if" || continue
    nj_fw_chain_exists "$nj_fw_if" oem_out || continue
    [ -n "$(nj_fw_legacy_present "$nj_fw_if")" ] && nj_fw_old="$nj_fw_old $nj_fw_if"
  done
  [ -n "$nj_fw_old" ] || return 0
  if nj_fw_running; then
    kill "$nj_fw_pid" 2>/dev/null
    nj_fw_wait_gone 10
  fi
  rm -f "$NJ_FW_PID_FILE" 2>/dev/null
  for nj_fw_if in $nj_fw_old; do
    nj_fw_setup "$nj_fw_if"
  done
  [ "$(nj_fw_count_legacy)" = 0 ]
}

# The service stage loads this file by glob. Start one watch in the background.
case "${0##*/}" in
  service.sh)
    if [ -n "${MODDIR:-}" ] && ! nj_fw_should_stop "$MODDIR" && ! nj_fw_running; then
      nj_fw_start_watch "$MODDIR"
    fi
    ;;
esac
