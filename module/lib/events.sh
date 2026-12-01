#!/system/bin/sh
# NightJar Mast event waits. POSIX sh, for the Magisk busybox ash, the KernelSU shell and the
# APatch shell.
#
# The other helpers wait for a change with nj_ev_wait. It blocks until one of its sources reports
# an event. No timer and no polling: the shell reads from a descriptor, and the kernel wakes it.
#
# Usage: nj_ev_wait SOURCE...
#   inotify:PATH:EVENTS   a change in the file or folder PATH. EVENTS are inotifyd letters, for
#                         example "ny" for created or moved in. Set NJ_EV_NAMES to a list of file
#                         names (space separated) to ignore events of other files in a folder.
#   prop:NAME:VALUE       the Android property NAME changes from VALUE (resetprop -w).
#   propup:NAME:VALUE     the property NAME leaves VALUE and is back at VALUE (a service that
#                         stopped and started again). Each step blocks in resetprop -w.
#   until:FUNCTION        a shell function that answers true when the wait is already over. It runs
#                         once, after the other sources are armed, so a change that came between
#                         the caller's own check and the arming ends the wait at once.
#   timeout:SECONDS      a one-shot limit for the whole wait. It starts only when at least one
#                         of the other sources runs, so a wait that cannot watch anything returns
#                         at once and does not sit out the limit.
# Returns 0 after an event, 2 when the timeout fired first and 1 when no source can be watched (a
# tool is missing, or every source has ended with an error), so that the caller can stop, not
# spin. A source that fails while the others run is dropped and the wait goes on with the rest.
# Each wait uses its own pipe name, so waits in background subshells of one shell do not clash.
#
# Helper processes that the wait starts are stopped before it returns.

NJ_DATA_DIR="${NJ_DATA_DIR:-/data/adb/nightjar-mast}"

nj_ev_tab="$(printf '\t')"

# Sends the system property change notice (SYSPROPS_TRANSACTION to the activity service, as
# `service call activity 1599295570` does), so that hooked processes run their property change
# callbacks at once. Call it after a setprop. A failure changes nothing else.
NJ_EV_SERVICE="${NJ_EV_SERVICE:-service}"
nj_ev_notify_props() {
  "$NJ_EV_SERVICE" call activity 1599295570 >/dev/null 2>&1
  return 0
}

# Stops the helper process $1 and its children. The helper is frozen first, so that a loop in it
# cannot start a new child between the two kills, and then ended.
nj_ev_stop() {
  kill -STOP "$1" 2>/dev/null
  pkill -P "$1" 2>/dev/null
  kill "$1" 2>/dev/null
  kill -CONT "$1" 2>/dev/null
  wait "$1" 2>/dev/null
  return 0
}

# The end of a wait that got a stop signal: stops every helper, closes the event channel and ends
# the shell. Without it the helpers would outlive the caller and keep its descriptors.
nj_ev_abort() {
  for nj_ev_pid in $nj_ev_pids; do
    nj_ev_stop "$nj_ev_pid"
  done
  exec 7<&-
  exit 143
}

nj_ev_wait() {
  [ "$#" -gt 0 ] || return 1
  nj_ev_dir="${NJ_DATA_DIR}/run"
  mkdir -p "$nj_ev_dir" 2>/dev/null
  # One name for each wait. $$ is the PID of the main shell also inside a background subshell,
  # so two waits of one boot (firewall watch, orphan check, supervisor) must not share it.
  nj_ev_fifo="$(mktemp -u "$nj_ev_dir/event.XXXXXXXX" 2>/dev/null)"
  if [ -z "$nj_ev_fifo" ]; then
    # No mktemp: the PID of a fresh shell child is the PID of this subshell, unique among the
    # processes that run now.
    nj_ev_fifo="$nj_ev_dir/event.$$.$(sh -c 'echo $PPID' 2>/dev/null)"
  fi
  rm -f "$nj_ev_fifo" 2>/dev/null
  mkfifo "$nj_ev_fifo" 2>/dev/null || return 1
  # Open for reading and writing: the open does not block, and the descriptor does not end when
  # one writer ends.
  exec 7<>"$nj_ev_fifo"
  # The name must still be the pipe that was made. Anything else means another process used the
  # name between mkfifo and the open: the wait cannot work, so it says so.
  if [ ! -p "$nj_ev_fifo" ]; then
    exec 7<&-
    rm -f "$nj_ev_fifo" 2>/dev/null
    return 1
  fi
  rm -f "$nj_ev_fifo" 2>/dev/null

  nj_ev_specs=""
  nj_ev_pids=""
  nj_ev_limit=""
  nj_ev_until=""
  nj_ev_started=0
  for nj_ev_src in "$@"; do
    case "$nj_ev_src" in
      timeout:*)
        nj_ev_limit="${nj_ev_src#timeout:}"
        ;;
      until:*)
        # A shell function that answers true when the wait is already over. It runs once, after
        # every source is armed, so a change between the caller's own check and the arming is
        # not lost.
        nj_ev_until="${nj_ev_src#until:}"
        ;;
      inotify:*)
        nj_ev_rest="${nj_ev_src#inotify:}"
        # PATH:EVENTS is what inotifyd takes.
        nj_ev_specs="$nj_ev_specs $nj_ev_rest"
        ;;
      prop:*)
        nj_ev_rest="${nj_ev_src#prop:}"
        nj_ev_pname="${nj_ev_rest%%:*}"
        nj_ev_pval="${nj_ev_rest#*:}"
        if command -v resetprop >/dev/null 2>&1; then
          (
            if resetprop -w "$nj_ev_pname" "$nj_ev_pval" >/dev/null 2>&1; then
              printf 'prop\n' >&7
            else
              printf 'end\n' >&7
            fi
          ) 8>&- &
          nj_ev_pids="$nj_ev_pids $!"
          nj_ev_started=$((nj_ev_started + 1))
        fi
        ;;
      propup:*)
        nj_ev_rest="${nj_ev_src#propup:}"
        nj_ev_pname="${nj_ev_rest%%:*}"
        nj_ev_pval="${nj_ev_rest#*:}"
        if command -v resetprop >/dev/null 2>&1; then
          (
            nj_ev_ok=1
            resetprop -w "$nj_ev_pname" "$nj_ev_pval" >/dev/null 2>&1 || nj_ev_ok=0
            # Each pass blocks until the property changes again. It ends when it is back at VALUE.
            while [ "$nj_ev_ok" -eq 1 ] && [ "$(getprop "$nj_ev_pname" 2>/dev/null)" != "$nj_ev_pval" ]; do
              resetprop -w "$nj_ev_pname" "$(getprop "$nj_ev_pname" 2>/dev/null)" >/dev/null 2>&1 || nj_ev_ok=0
            done
            if [ "$nj_ev_ok" -eq 1 ]; then
              printf 'prop\n' >&7
            else
              printf 'end\n' >&7
            fi
          ) 8>&- &
          nj_ev_pids="$nj_ev_pids $!"
          nj_ev_started=$((nj_ev_started + 1))
        fi
        ;;
    esac
  done
  if [ -n "$nj_ev_specs" ] && command -v inotifyd >/dev/null 2>&1; then
    # shellcheck disable=SC2086
    ( inotifyd - $nj_ev_specs >&7 2>/dev/null; printf 'end\n' >&7 ) 8>&- &
    nj_ev_pids="$nj_ev_pids $!"
    nj_ev_started=$((nj_ev_started + 1))
  fi

  # The one-shot limit. It runs only next to a real source.
  if [ "$nj_ev_started" -gt 0 ] && [ -n "$nj_ev_limit" ]; then
    ( sleep "$nj_ev_limit" 2>/dev/null; printf 'time\n' >&7 ) 8>&- &
    nj_ev_pids="$nj_ev_pids $!"
  fi

  nj_ev_result=1
  # The sources that still run. The one-shot limit is not a source.
  nj_ev_live="$nj_ev_started"
  # A kill of the caller must end the helpers too. The trap runs when the blocked read returns.
  trap nj_ev_abort TERM INT HUP
  if [ "$nj_ev_started" -gt 0 ] && [ -n "$nj_ev_until" ] && "$nj_ev_until"; then
    # The condition came true while the sources were armed.
    nj_ev_result=0
  elif [ "$nj_ev_started" -gt 0 ]; then
    while IFS="$nj_ev_tab" read -r nj_ev_a nj_ev_b nj_ev_c <&7; do
      case "$nj_ev_a" in
        prop)
          nj_ev_result=0
          break
          ;;
        time)
          nj_ev_result=2
          break
          ;;
        end)
          # One source ended (inotifyd, or a property wait that failed, for example when
          # SELinux refuses resetprop -w). The wait goes on with the others. It fails only when
          # every source has ended, so that the caller stops and never spins.
          nj_ev_live=$((nj_ev_live - 1))
          if [ "$nj_ev_live" -le 0 ]; then
            nj_ev_result=1
            break
          fi
          continue
          ;;
      esac
      # An inotifyd line: event, folder, file name. A line without a file name is an event of
      # the watched path itself and always counts.
      if [ -z "${NJ_EV_NAMES:-}" ] || [ -z "$nj_ev_c" ]; then
        nj_ev_result=0
        break
      fi
      case " $NJ_EV_NAMES " in
        *" $nj_ev_c "*)
          nj_ev_result=0
          break
          ;;
      esac
    done
  fi

  trap - TERM INT HUP
  for nj_ev_pid in $nj_ev_pids; do
    nj_ev_stop "$nj_ev_pid"
  done
  exec 7<&-
  return "$nj_ev_result"
}
