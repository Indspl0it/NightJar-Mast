#!/system/bin/sh
# NightJar Mast system update check. POSIX sh, for the Magisk busybox ash, the KernelSU shell and
# the APatch shell.
#
# The service stage runs nj_ota_check before it starts the bridge. It compares the build
# fingerprint (ro.build.fingerprint) with the value of the last boot, in $NJ_DATA_DIR/ota/fingerprint.
#   - First boot with the module: the fingerprint is recorded. Nothing else happens.
#   - Same fingerprint: nothing happens.
#   - Other fingerprint: a system update ran. The helper writes $NJ_DATA_DIR/ota-detected with
#     the old and the new fingerprint and the time, then records the new fingerprint. The bridge
#     reads ota-detected at start, reports the drift and refuses writes until the app checks
#     every setting again. The bridge or the app removes the file after that check.
#   - Two updates before that check: the file keeps the oldest fingerprint as "old" and gets the
#     newest as "new", so the check compares against the state that the app last verified.
#   - No fingerprint, or one with characters outside the printable ASCII set or longer than 256
#     characters: nothing is recorded and nothing is changed.

NJ_DATA_DIR="${NJ_DATA_DIR:-/data/adb/nightjar-mast}"

# The command for system properties and the clock. Tests replace them.
NJ_OTA_GETPROP="${NJ_OTA_GETPROP:-getprop}"
NJ_OTA_DATE="${NJ_OTA_DATE:-date}"

NJ_OTA_DIR="$NJ_DATA_DIR/ota"
NJ_OTA_LAST="$NJ_OTA_DIR/fingerprint"
NJ_OTA_FLAG="$NJ_DATA_DIR/ota-detected"
NJ_OTA_MAX_LEN=256

# Prints the fingerprint of this build, or nothing when it is missing or not valid.
nj_ota_current() {
  nj_ota_fp="$("$NJ_OTA_GETPROP" ro.build.fingerprint 2>/dev/null)"
  nj_ota_valid "$nj_ota_fp" && printf '%s\n' "$nj_ota_fp"
  return 0
}

# True when $1 is a fingerprint that the helper can store: 1 to 256 printable ASCII characters,
# with no space and no "=".
nj_ota_valid() {
  [ -n "$1" ] || return 1
  [ "${#1}" -le "$NJ_OTA_MAX_LEN" ] || return 1
  case "$1" in
    *[!A-Za-z0-9._:/,+@~-]*) return 1 ;;
  esac
  return 0
}

# Prints the value of key $2 in the key=value file $1, or nothing.
nj_ota_field() {
  [ -f "$1" ] || return 0
  while IFS= read -r nj_ota_line || [ -n "$nj_ota_line" ]; do
    case "$nj_ota_line" in
      "$2="*) printf '%s\n' "${nj_ota_line#*=}"; return 0 ;;
    esac
  done < "$1"
  return 0
}

# Writes the text $2 to the file $1 through a temporary file, so a reader never sees half a file.
nj_ota_write() {
  mkdir -p "${1%/*}" 2>/dev/null || return 1
  printf '%s' "$2" > "$1.tmp" 2>/dev/null || { rm -f "$1.tmp"; return 1; }
  chmod 0600 "$1.tmp" 2>/dev/null
  mv -f "$1.tmp" "$1" 2>/dev/null || { rm -f "$1.tmp"; return 1; }
}

# Compares this build with the last boot and writes ota-detected after a system update.
# Returns 0 when nothing changed or the change is recorded, 1 when a write failed.
nj_ota_check() {
  nj_ota_new="$(nj_ota_current)"
  [ -n "$nj_ota_new" ] || return 0
  nj_ota_last=""
  if [ -f "$NJ_OTA_LAST" ]; then
    # read fails on a last line without a newline but still sets the value.
    IFS= read -r nj_ota_last < "$NJ_OTA_LAST" || :
    nj_ota_valid "$nj_ota_last" || nj_ota_last=""
  fi
  if [ -z "$nj_ota_last" ]; then
    # First boot, or the stored value was damaged: record the build. No update is reported,
    # because nothing tells what ran before.
    nj_ota_write "$NJ_OTA_LAST" "$nj_ota_new
" || return 1
    return 0
  fi
  [ "$nj_ota_last" = "$nj_ota_new" ] && return 0

  # A system update ran. Keep the oldest unchecked fingerprint when the flag is still there.
  nj_ota_old="$(nj_ota_field "$NJ_OTA_FLAG" old)"
  nj_ota_valid "$nj_ota_old" || nj_ota_old="$nj_ota_last"
  nj_ota_time="$("$NJ_OTA_DATE" +%s 2>/dev/null)"
  case "$nj_ota_time" in
    '' | *[!0-9]*) nj_ota_time=0 ;;
  esac
  nj_ota_write "$NJ_OTA_FLAG" "old=$nj_ota_old
new=$nj_ota_new
detected_at=$nj_ota_time
" || return 1
  # The new fingerprint is recorded only after the flag is in place, so a failed flag write is
  # tried again at the next boot.
  nj_ota_write "$NJ_OTA_LAST" "$nj_ota_new
" || return 1
  return 0
}

case "${0##*/}" in
  service.sh)
    if [ -n "${MODDIR:-}" ] && [ ! -e "$MODDIR/disable" ] && [ ! -e "$MODDIR/remove" ]; then
      nj_ota_check
    fi
    ;;
esac
