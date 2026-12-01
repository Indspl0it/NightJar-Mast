#!/system/bin/sh
# NightJar Mast GNSS configuration overlays at early boot. POSIX sh, for the Magisk busybox ash,
# the KernelSU shell and the APatch shell.
#
# The bridge writes the overlay files when the app asks for a GNSS change. This helper binds
# them over the phone files with a plain "mount -o bind" at the post-fs-data stage, the same way
# on Magisk, KernelSU and APatch. It never changes a phone file. The files, in
# "$NJ_DATA_DIR/overlay":
#   enabled              the flag of all overlays. Without it nothing is mounted.
#   <file>               the overlay content: gps.conf, izat.conf or gps_debug.conf.
#   <file>.enabled       the flag of this overlay.
#   <file>.target        line 1: the phone file to cover, line 2: the SELinux label.
# Restore removes the flags, so the next boot mounts nothing and the stock files are back.
#
# An overlay is mounted only when every check passes:
#   1. Both flags exist.
#   2. The target is an absolute path of plain characters, without "..", whose last part is the
#      overlay file name, and it is a regular file on the phone.
#   3. The label has the form u:object_r:<type>:s0. The overlay file gets this label, mode 0644
#      and owner root, so the location service can read it.
#   4. The overlay is a regular file of 1 to NJ_PFD_GN_MAX_BYTES bytes.
#   5. Nothing is mounted on the target yet.
# When a check fails, that overlay is not mounted for this boot and the phone file stays.
#
# It never blocks or delays the boot: no wait, no network, bounded reads. Every result goes to
# the status file "$NJ_DATA_DIR/overlay/boot_status" and one log line.
#
# post-fs-data.sh loads this file by glob with $0 = post-fs-data.sh.

NJ_DATA_DIR="${NJ_DATA_DIR:-/data/adb/nightjar-mast}"

NJ_PFD_GN_DIR="$NJ_DATA_DIR/overlay"
NJ_PFD_GN_NAMES="gps.conf izat.conf gps_debug.conf"
# The tools. Tests replace them with fakes.
NJ_PFD_GN_MOUNT="${NJ_PFD_GN_MOUNT:-mount}"
NJ_PFD_GN_CHCON="${NJ_PFD_GN_CHCON:-chcon}"
NJ_PFD_GN_MOUNTINFO="${NJ_PFD_GN_MOUNTINFO:-/proc/self/mountinfo}"
NJ_PFD_GN_KMSG="${NJ_PFD_GN_KMSG:-/dev/kmsg}"
# Largest overlay, in bytes. The bridge writes at most this much.
NJ_PFD_GN_MAX_BYTES=65536
# Longest target path, in bytes.
NJ_PFD_GN_MAX_PATH=256
# Most lines read from the mount table.
NJ_PFD_GN_MAX_MOUNT_LINES=20000
# Largest log file in bytes. A larger log starts again from empty.
NJ_PFD_GN_MAX_LOG_BYTES=16384

# Returns 0 when something is mounted on the path $1 (the fifth field of the mount table).
# An unreadable mount table counts as mounted, so nothing is mounted twice.
nj_pfd_gn_mounted() {
  [ -r "$NJ_PFD_GN_MOUNTINFO" ] || return 0
  nj_pfd_gn_m=0
  while read -r _ _ _ _ nj_pfd_gn_point _; do
    nj_pfd_gn_m=$((nj_pfd_gn_m + 1))
    [ "$nj_pfd_gn_m" -le "$NJ_PFD_GN_MAX_MOUNT_LINES" ] || return 0
    [ "$nj_pfd_gn_point" = "$1" ] && return 0
  done < "$NJ_PFD_GN_MOUNTINFO"
  return 1
}

# Returns 0 when $1 is a target path for the overlay file name $2.
nj_pfd_gn_valid_target() {
  case "$1" in
    /*) ;;
    *) return 1 ;;
  esac
  case "$1" in
    *[!A-Za-z0-9._/-]* | *//* | */../* | */./* | */.. | */.) return 1 ;;
  esac
  [ "${#1}" -le "$NJ_PFD_GN_MAX_PATH" ] || return 1
  [ "${1##*/}" = "$2" ]
}

# Returns 0 when $1 is a file label of the form u:object_r:<type>:s0.
nj_pfd_gn_valid_label() {
  nj_pfd_gn_type="${1#u:object_r:}"
  [ "$nj_pfd_gn_type" != "$1" ] || return 1
  nj_pfd_gn_type="${nj_pfd_gn_type%:s0}"
  [ "u:object_r:$nj_pfd_gn_type:s0" = "$1" ] || return 1
  case "$nj_pfd_gn_type" in
    '' | *[!a-z0-9_]*) return 1 ;;
  esac
  [ "${#nj_pfd_gn_type}" -le 64 ]
}

# Checks and mounts the overlay $1. Sets NJ_PFD_GN_STATE. Returns 0 when it is mounted.
nj_pfd_gn_one() {
  nj_pfd_gn_file="$NJ_PFD_GN_DIR/$1"
  if [ ! -e "$nj_pfd_gn_file.enabled" ]; then
    NJ_PFD_GN_STATE=off
    return 1
  fi
  nj_pfd_gn_target=""
  nj_pfd_gn_label=""
  if [ -f "$nj_pfd_gn_file.target" ]; then
    {
      IFS= read -r nj_pfd_gn_target || true
      IFS= read -r nj_pfd_gn_label || true
    } < "$nj_pfd_gn_file.target"
  fi
  if ! nj_pfd_gn_valid_target "$nj_pfd_gn_target" "$1"; then
    NJ_PFD_GN_STATE=bad_target
    return 1
  fi
  if [ ! -f "$nj_pfd_gn_target" ] || [ -L "$nj_pfd_gn_target" ]; then
    NJ_PFD_GN_STATE=target_missing
    return 1
  fi
  if ! nj_pfd_gn_valid_label "$nj_pfd_gn_label"; then
    NJ_PFD_GN_STATE=no_label
    return 1
  fi
  if [ ! -f "$nj_pfd_gn_file" ] || [ -L "$nj_pfd_gn_file" ] || [ ! -r "$nj_pfd_gn_file" ]; then
    NJ_PFD_GN_STATE=overlay_missing
    return 1
  fi
  nj_pfd_gn_size="$(wc -c < "$nj_pfd_gn_file" 2>/dev/null | tr -d ' ')"
  case "$nj_pfd_gn_size" in
    '' | *[!0-9]*)
      NJ_PFD_GN_STATE=overlay_missing
      return 1
      ;;
  esac
  if [ "$nj_pfd_gn_size" -lt 1 ] || [ "$nj_pfd_gn_size" -gt "$NJ_PFD_GN_MAX_BYTES" ]; then
    NJ_PFD_GN_STATE=bad_size
    return 1
  fi
  if nj_pfd_gn_mounted "$nj_pfd_gn_target"; then
    NJ_PFD_GN_STATE=already_mounted
    return 1
  fi
  chown 0:0 "$nj_pfd_gn_file" 2>/dev/null
  chmod 0644 "$nj_pfd_gn_file" 2>/dev/null
  if ! "$NJ_PFD_GN_CHCON" "$nj_pfd_gn_label" "$nj_pfd_gn_file" 2>/dev/null; then
    NJ_PFD_GN_STATE=label_failed
    return 1
  fi
  if ! "$NJ_PFD_GN_MOUNT" -o bind "$nj_pfd_gn_file" "$nj_pfd_gn_target" 2>/dev/null; then
    NJ_PFD_GN_STATE=mount_failed
    return 1
  fi
  NJ_PFD_GN_STATE=mounted
  return 0
}

# Writes the status file atomically and appends one log line. A failed write changes nothing
# else.
nj_pfd_gn_report() {
  [ -d "$NJ_PFD_GN_DIR" ] || return 0
  rm -f "$NJ_PFD_GN_DIR/boot_status.partial"
  (
    umask 077
    printf '%s' "$1" > "$NJ_PFD_GN_DIR/boot_status.partial"
  ) 2>/dev/null && mv -f "$NJ_PFD_GN_DIR/boot_status.partial" "$NJ_PFD_GN_DIR/boot_status"

  nj_pfd_gn_log="$NJ_PFD_GN_DIR/boot.log"
  if [ -f "$nj_pfd_gn_log" ]; then
    nj_pfd_gn_logsize="$(wc -c < "$nj_pfd_gn_log" 2>/dev/null | tr -d ' ')"
    case "$nj_pfd_gn_logsize" in
      '' | *[!0-9]*) ;;
      *) [ "$nj_pfd_gn_logsize" -gt "$NJ_PFD_GN_MAX_LOG_BYTES" ] && : > "$nj_pfd_gn_log" 2>/dev/null ;;
    esac
  fi
  nj_pfd_gn_now="$(date +%s 2>/dev/null)"
  (
    umask 077
    printf '%s %s\n' "${nj_pfd_gn_now:-0}" "$(printf '%s' "$1" | tr '\n' ' ')" >> "$nj_pfd_gn_log"
  ) 2>/dev/null
  return 0
}

# Mounts every overlay that passes the checks. It always returns 0.
nj_pfd_gn_apply() {
  [ -d "$NJ_PFD_GN_DIR" ] || return 0
  nj_pfd_gn_status=""
  nj_pfd_gn_failed=""
  for nj_pfd_gn_name in $NJ_PFD_GN_NAMES; do
    if [ -e "$NJ_PFD_GN_DIR/enabled" ]; then
      nj_pfd_gn_one "$nj_pfd_gn_name"
    else
      NJ_PFD_GN_STATE=off
    fi
    nj_pfd_gn_status="$nj_pfd_gn_status$nj_pfd_gn_name=$NJ_PFD_GN_STATE
"
    case "$NJ_PFD_GN_STATE" in
      off | mounted) ;;
      *) nj_pfd_gn_failed="$nj_pfd_gn_failed $nj_pfd_gn_name:$NJ_PFD_GN_STATE" ;;
    esac
  done
  nj_pfd_gn_report "$nj_pfd_gn_status"
  if [ -n "$nj_pfd_gn_failed" ] && [ -c "$NJ_PFD_GN_KMSG" ]; then
    printf 'nightjar: GNSS overlay not mounted this boot:%s\n' "$nj_pfd_gn_failed" \
      > "$NJ_PFD_GN_KMSG" 2>/dev/null
  fi
  return 0
}

case "${0##*/}" in
  post-fs-data.sh) nj_pfd_gn_apply ;;
esac
