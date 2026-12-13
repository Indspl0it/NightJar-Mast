#!/system/bin/sh
# NightJar Mast bridge starter. POSIX sh, for the Magisk busybox ash, the KernelSU shell and the
# APatch shell.
#
# The service stage calls nj_bridge_supervise with the path of the installed bridge. It starts one
# background run and records its process ID, so a second call while the run lasts does nothing.
#
# The run starts the bridge as the level 2 daemon, once, with --boot, because it runs at boot. It
# waits for the process, it does not look at it. When the bridge ends, the run writes the exit
# code to the status file and ends. It does not start the bridge again: a bridge that ended is
# started again by the next event that can change the outcome, which is the next boot, the app,
# or the module action. There is no loop, no timer and no backoff.
#   - Exit code 4 means a bridge already runs, for example one that the app started through su.
#     That is healthy. The run writes the state `busy` and ends.
#
# When the bridge file is missing or not executable, the run blocks on a change in the folder
# of the bridge (inotifyd): the app can install the bridge later. When the module is disabled,
# marked for removal or gone, the run does not start the bridge and ends.
#
# When the app is not installed, the run does not start the bridge and ends. The package list of
# Android (/data/system/packages.list) tells: a list that can be read and has no line for the app
# means the app is gone. A list that is missing or cannot be read is unknown, and unknown never
# stops the bridge. The orphan check of lib/orphan.sh then removes the module.

# The supervisor and the bridge it starts keep files and folders for root only (see service.sh).
umask 077

NJ_DATA_DIR="${NJ_DATA_DIR:-/data/adb/nightjar-mast}"

# The package of the app and the package list of Android. Tests replace the list.
NJ_BR_PACKAGE="${NJ_BR_PACKAGE:-dev.nightjar.mast}"
NJ_BR_PACKAGES_LIST="${NJ_BR_PACKAGES_LIST:-/data/system/packages.list}"
# The command for the event wait and the clock. Tests replace them.
# NJ_BR_WAIT_BIN blocks until something in the folder $1 is created or changed. $2 is the bridge
# file that the run waits for.
NJ_BR_WAIT_BIN="${NJ_BR_WAIT_BIN:-nj_br_wait_bin}"
NJ_BR_DATE="${NJ_BR_DATE:-date}"

# The exit code of nightjar-mast-bridge that means another bridge holds the instance lock.
NJ_BR_EXIT_BUSY=4

NJ_BR_PID_FILE="$NJ_DATA_DIR/run/bridge-supervisor.pid"
NJ_BR_STATUS_FILE="$NJ_DATA_DIR/run/bridge-supervisor.status"
NJ_BR_LOG_FILE="$NJ_DATA_DIR/log/supervisor.log"
# Largest log file in bytes. A larger log starts again from empty.
NJ_BR_MAX_LOG_BYTES=16384

# The time now in seconds, or nothing when the clock cannot be read.
nj_br_now() {
  nj_br_t="$("$NJ_BR_DATE" +%s 2>/dev/null)"
  case "$nj_br_t" in
    '' | *[!0-9]*) return 0 ;;
  esac
  printf '%s\n' "$nj_br_t"
}

# True when the module in $1 is disabled, marked for removal or gone. An empty $1 never stops.
nj_br_should_stop() {
  [ -n "$1" ] || return 1
  [ ! -d "$1" ] || [ -e "$1/disable" ] || [ -e "$1/remove" ]
}

# True only when the package list can be read and has no line for the app. The first field of
# each line is the package name, followed by a space.
nj_br_app_missing() {
  [ -f "$NJ_BR_PACKAGES_LIST" ] && [ -r "$NJ_BR_PACKAGES_LIST" ] || return 1
  # An empty list is a list that Android has not written yet: unknown.
  [ -s "$NJ_BR_PACKAGES_LIST" ] || return 1
  nj_br_pkg_re="$(printf '%s' "$NJ_BR_PACKAGE" | sed 's/\./\\./g')"
  grep -q "^$nj_br_pkg_re " "$NJ_BR_PACKAGES_LIST" 2>/dev/null
  # grep exits 0 for a match, 1 for no match and 2 for an error. Only no match counts as missing.
  [ "$?" -eq 1 ]
}

# Prints the nearest folder at or above $1 that exists.
nj_br_nearest_dir() {
  nj_br_nd="$1"
  while [ -n "$nj_br_nd" ] && [ ! -d "$nj_br_nd" ]; do
    nj_br_nd="${nj_br_nd%/*}"
  done
  printf '%s\n' "${nj_br_nd:-/}"
}

# True when the bridge file is there, or when the folder that the wait watches is no longer the
# nearest one that exists (the folder of the bridge appeared). It runs after the watch is armed.
nj_br_wait_over() {
  [ -f "$nj_br_wait_file" ] && [ -x "$nj_br_wait_file" ] && return 0
  [ "$(nj_br_nearest_dir "${nj_br_wait_file%/*}")" != "$nj_br_wait_armed" ]
}

# Blocks until the bridge file $2 can exist: something in its folder $1 is created, written or
# moved in (inotifyd, through nj_ev_wait of lib/events.sh). When the folder $1 is not there yet,
# it watches the nearest folder above it, so a bridge folder that comes later still wakes the
# wait. The file is checked again after the watch is armed, so a file that comes in between is not
# missed. Returns 1 when the shell cannot wait, and the run ends (see nj_br_run).
nj_br_wait_bin() {
  nj_br_wait_file="${2:-$1/bridge}"
  nj_br_wait_armed="$(nj_br_nearest_dir "$1")"
  [ -d "$nj_br_wait_armed" ] || return 1
  nj_ev_wait "inotify:$nj_br_wait_armed:nwy" "until:nj_br_wait_over"
}

# Writes the status file: the state and the last exit code.
nj_br_write_status() {
  mkdir -p "${NJ_BR_STATUS_FILE%/*}" 2>/dev/null
  {
    printf 'state=%s\n' "$1"
    printf 'last_exit=%s\n' "$2"
  } > "$NJ_BR_STATUS_FILE.tmp" 2>/dev/null && mv -f "$NJ_BR_STATUS_FILE.tmp" "$NJ_BR_STATUS_FILE" 2>/dev/null
}

# Appends the line $1 to log/supervisor.log with the time. A failed write changes nothing else.
nj_br_log() {
  mkdir -p "${NJ_BR_LOG_FILE%/*}" 2>/dev/null || return 0
  if [ -f "$NJ_BR_LOG_FILE" ]; then
    nj_br_size="$(wc -c < "$NJ_BR_LOG_FILE" 2>/dev/null | tr -d ' ')"
    case "$nj_br_size" in
      '' | *[!0-9]*) ;;
      *) [ "$nj_br_size" -gt "$NJ_BR_MAX_LOG_BYTES" ] && : > "$NJ_BR_LOG_FILE" 2>/dev/null ;;
    esac
  fi
  nj_br_stamp="$(nj_br_now)"
  printf '%s %s\n' "${nj_br_stamp:-0}" "$1" >> "$NJ_BR_LOG_FILE" 2>/dev/null
  return 0
}

# The run for the bridge in $1 and the module dir in $2 (may be empty): one start, no restart.
nj_br_run() {
  nj_br_bin="$1"
  nj_br_mod="$2"
  if nj_br_should_stop "$nj_br_mod"; then
    :
  elif nj_br_app_missing; then
    nj_br_log "bridge not started: the app $NJ_BR_PACKAGE is not installed"
    nj_br_write_status no_app none
  else
    nj_br_ready=1
    if [ ! -f "$nj_br_bin" ] || [ ! -x "$nj_br_bin" ]; then
      nj_br_write_status missing none
      # Blocks until the app installs the bridge (a change in its folder). When the shell has no
      # way to wait for it, the run ends and says why.
      if ! "$NJ_BR_WAIT_BIN" "${nj_br_bin%/*}" "$nj_br_bin"; then
        nj_br_log "bridge not started: the bridge file is missing and no change can be awaited"
        nj_br_ready=0
      fi
    fi
    if [ "$nj_br_ready" -eq 1 ] && ! nj_br_should_stop "$nj_br_mod"; then
      nj_br_write_status running none
      "$nj_br_bin" daemon --level l2 --boot </dev/null >/dev/null 2>&1
      nj_br_exit=$?
      if [ "$nj_br_exit" -eq "$NJ_BR_EXIT_BUSY" ]; then
        nj_br_write_status busy "$nj_br_exit"
      else
        nj_br_log "bridge exited with code $nj_br_exit"
        nj_br_write_status exited "$nj_br_exit"
      fi
    fi
  fi
  rm -f "$NJ_BR_PID_FILE"
  return 0
}

# True when a run from an earlier call still runs.
nj_br_running() {
  [ -f "$NJ_BR_PID_FILE" ] || return 1
  IFS= read -r nj_br_pid < "$NJ_BR_PID_FILE" || return 1
  case "$nj_br_pid" in
    '' | *[!0-9]*) return 1 ;;
  esac
  [ -d "/proc/$nj_br_pid" ] && kill -0 "$nj_br_pid" 2>/dev/null
}

# Starts one run in the background for the bridge in $1. The module dir is $MODDIR when the
# service stage sets it. Does nothing when a run already runs or the module must stop.
nj_bridge_supervise() {
  [ -n "$1" ] || return 1
  nj_br_should_stop "${MODDIR:-}" && return 0
  nj_br_running && return 0
  if nj_br_app_missing; then
    nj_br_log "bridge not started: the app $NJ_BR_PACKAGE is not installed"
    nj_br_write_status no_app none
    return 0
  fi
  # The run lasts as long as the bridge, so it must not hold the output of the stage script.
  # The redirect is an exec in a subshell: a redirect of the call would leave copies of the old
  # output files open in the background shell, and the caller would never see its output end.
  (
    exec </dev/null >/dev/null 2>&1
    nj_br_run "$1" "${MODDIR:-}"
  ) &
  mkdir -p "${NJ_BR_PID_FILE%/*}" 2>/dev/null && chmod 0700 "${NJ_BR_PID_FILE%/*}" 2>/dev/null
  printf '%s\n' "$!" > "$NJ_BR_PID_FILE"
  return 0
}

# True when no run from an earlier call runs any more.
nj_br_run_gone() {
  ! nj_br_running
}

# Starts the bridge in $1 again after the app installed a new bridge file and stopped the old
# bridge. The run of the old bridge ends just after its bridge: it writes the status and removes
# its PID file. This call waits for that removal (an event), with a one-shot limit of 5 seconds as
# a request timeout, and then starts a new run with nj_bridge_supervise. Returns 3 when the old run
# is still there after the limit: nothing is started then, and the app starts the bridge itself.
nj_bridge_restart() {
  [ -n "$1" ] || return 1
  if nj_br_running; then
    NJ_EV_NAMES="${NJ_BR_PID_FILE##*/}"
    nj_ev_wait "inotify:${NJ_BR_PID_FILE%/*}:d" "until:nj_br_run_gone" "timeout:5"
    unset NJ_EV_NAMES
    nj_br_running && return 3
  fi
  nj_br_log "bridge started again by the app after an update of the bridge file"
  nj_bridge_supervise "$1"
}
