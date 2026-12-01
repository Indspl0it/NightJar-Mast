#!/system/bin/sh
# NightJar Mast early boot guard for the priv-app copy. POSIX sh, for the Magisk busybox ash, the
# KernelSU shell and the APatch shell.
#
# Android stops the boot (a boot loop) when a priv-app asks for a privileged permission that is
# not in its allowlist XML. lib/privapp.sh checks this with the package manager before it places
# a copy, but the package manager is not there yet in post-fs-data. This guard checks again at
# each boot, before the root manager mounts the module system tree:
#   1. It reads the "checked" record that lib/privapp.sh wrote after its last passed check: the
#      sha256 of the copy and the privileged permissions that the copy asks for.
#   2. It compares the sha256 of the copy in the module dir with the record.
#   3. It compares each recorded privileged permission with the permissions in the allowlist XML.
# When a step fails or cannot run (no record, an APK that cannot be read, no sha256 tool, an
# unlisted permission), it fails open: the module system tree is not mounted for this boot. The
# guard then creates the standard "skip_mount" flag that Magisk, KernelSU and APatch obey, and a
# marker that says the guard made it. The XML is never mounted alone without the APK, and the
# APK is never mounted alone without the XML. Android then boots with the normal app.
# At the next boot that passes, the guard removes only a skip_mount flag that it made itself.
#
# It never blocks or delays the boot: no wait, no network, no package manager, bounded reads.
# The only slow step is one sha256 of the copy, and copies above NJ_PFD_PA_MAX_APK_BYTES are
# not read (the guard skips the mount then). Every result goes to the status file and the log.
#
# Note: the root manager must read skip_mount after the post-fs-data scripts. Magisk does. If a
# root manager reads it earlier, the flag takes effect at the next boot.
#
# post-fs-data.sh loads this file by glob with $0 = post-fs-data.sh and MODDIR set.

NJ_DATA_DIR="${NJ_DATA_DIR:-/data/adb/nightjar-mast}"

NJ_PFD_PA_PACKAGE="dev.nightjar.mast"
NJ_PFD_PA_APK_REL="system/priv-app/NightJarMast/NightJarMast.apk"
NJ_PFD_PA_XML_REL="system/etc/permissions/privapp-permissions-dev.nightjar.mast.xml"
NJ_PFD_PA_STATE_DIR="$NJ_DATA_DIR/privapp"
# The marker in the module dir that says this guard made skip_mount.
NJ_PFD_PA_MARKER=".nj_guard_skip_mount"
# Largest copy that the guard reads, in bytes (256 MiB).
NJ_PFD_PA_MAX_APK_BYTES="${NJ_PFD_PA_MAX_APK_BYTES:-268435456}"
# Most lines read from the XML and the record.
NJ_PFD_PA_MAX_LINES=2000
# Largest log file in bytes. A larger log starts again from empty.
NJ_PFD_PA_MAX_LOG_BYTES=16384
# The kernel log. The guard writes to it only when it is a character device.
NJ_PFD_PA_KMSG="${NJ_PFD_PA_KMSG:-/dev/kmsg}"

# Prints the sha256 of a file, or nothing when no tool is available or the file cannot be read.
nj_pfd_pa_sha256() {
  [ -f "$1" ] && [ -r "$1" ] || return 0
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum < "$1" 2>/dev/null | cut -d ' ' -f 1
  elif command -v toybox >/dev/null 2>&1; then
    toybox sha256sum < "$1" 2>/dev/null | cut -d ' ' -f 1
  fi
}

# Prints the size of a file in bytes, or nothing when it is unknown.
nj_pfd_pa_size() {
  if command -v stat >/dev/null 2>&1; then
    nj_pfd_pa_sz="$(stat -c %s "$1" 2>/dev/null)"
    case "$nj_pfd_pa_sz" in
      '' | *[!0-9]*) ;;
      *) printf '%s\n' "$nj_pfd_pa_sz" ;;
    esac
  fi
}

# Prints the permission names in the allowlist XML $1, one per line. Only lines of the form
# <permission name="..."/> count. Prints nothing when the file is not for NightJar.
nj_pfd_pa_allowlist() {
  [ -f "$1" ] && [ -r "$1" ] || return 0
  grep -q "package=\"$NJ_PFD_PA_PACKAGE\"" "$1" 2>/dev/null || return 0
  nj_pfd_pa_n=0
  while IFS= read -r nj_pfd_pa_line || [ -n "$nj_pfd_pa_line" ]; do
    nj_pfd_pa_n=$((nj_pfd_pa_n + 1))
    [ "$nj_pfd_pa_n" -le "$NJ_PFD_PA_MAX_LINES" ] || break
    case "$nj_pfd_pa_line" in
      *"<permission name=\""*)
        nj_pfd_pa_name="${nj_pfd_pa_line#*"<permission name=\""}"
        nj_pfd_pa_name="${nj_pfd_pa_name%%\"*}"
        case "$nj_pfd_pa_name" in
          '' | *[!A-Za-z0-9._]*) ;;
          *) printf '%s\n' "$nj_pfd_pa_name" ;;
        esac
        ;;
    esac
  done < "$1"
}

# Checks the copy in the module dir $1. Returns 0 when the module system tree is safe to mount
# and 1 when it is not. Sets NJ_PFD_PA_STATE and NJ_PFD_PA_DETAIL.
nj_pfd_pa_check() {
  nj_pfd_pa_apk="$1/$NJ_PFD_PA_APK_REL"
  nj_pfd_pa_xml="$1/$NJ_PFD_PA_XML_REL"
  if [ ! -e "$nj_pfd_pa_apk" ]; then
    # No copy: the XML alone grants nothing and cannot stop the boot.
    NJ_PFD_PA_STATE=no_copy
    NJ_PFD_PA_DETAIL="The module has no priv-app copy."
    return 0
  fi
  if [ ! -f "$nj_pfd_pa_apk" ] || [ ! -r "$nj_pfd_pa_apk" ]; then
    NJ_PFD_PA_STATE=skipped_unreadable
    NJ_PFD_PA_DETAIL="The priv-app copy cannot be read."
    return 1
  fi

  # Names from files are compared as text only. No file name expansion.
  set -f
  nj_pfd_pa_allowed="$(nj_pfd_pa_allowlist "$nj_pfd_pa_xml")"
  if [ -z "$nj_pfd_pa_allowed" ]; then
    set +f
    NJ_PFD_PA_STATE=skipped_no_allowlist
    NJ_PFD_PA_DETAIL="The allowlist file is missing, empty or not for NightJar."
    return 1
  fi

  nj_pfd_pa_record=""
  if [ -f "$NJ_PFD_PA_STATE_DIR/checked" ]; then
    IFS= read -r nj_pfd_pa_record < "$NJ_PFD_PA_STATE_DIR/checked" || [ -n "$nj_pfd_pa_record" ] ||
      nj_pfd_pa_record=""
  fi
  if [ -z "$nj_pfd_pa_record" ]; then
    set +f
    NJ_PFD_PA_STATE=skipped_no_record
    NJ_PFD_PA_DETAIL="No passed permission check is recorded for the copy."
    return 1
  fi
  nj_pfd_pa_want="${nj_pfd_pa_record%% *}"
  nj_pfd_pa_perms=""
  case "$nj_pfd_pa_record" in
    *" "*) nj_pfd_pa_perms="${nj_pfd_pa_record#* }" ;;
  esac
  case "$nj_pfd_pa_want" in
    '' | *[!0-9a-f]*)
      set +f
      NJ_PFD_PA_STATE=skipped_no_record
      NJ_PFD_PA_DETAIL="The check record is not valid."
      return 1
      ;;
  esac

  nj_pfd_pa_bytes="$(nj_pfd_pa_size "$nj_pfd_pa_apk")"
  if [ -n "$nj_pfd_pa_bytes" ] && [ "$nj_pfd_pa_bytes" -gt "$NJ_PFD_PA_MAX_APK_BYTES" ]; then
    set +f
    NJ_PFD_PA_STATE=skipped_too_large
    NJ_PFD_PA_DETAIL="The priv-app copy is larger than $NJ_PFD_PA_MAX_APK_BYTES bytes."
    return 1
  fi
  nj_pfd_pa_got="$(nj_pfd_pa_sha256 "$nj_pfd_pa_apk")"
  if [ -z "$nj_pfd_pa_got" ]; then
    set +f
    NJ_PFD_PA_STATE=skipped_unreadable
    NJ_PFD_PA_DETAIL="The sha256 of the priv-app copy cannot be made."
    return 1
  fi
  if [ "$nj_pfd_pa_got" != "$nj_pfd_pa_want" ]; then
    set +f
    NJ_PFD_PA_STATE=skipped_changed
    NJ_PFD_PA_DETAIL="The priv-app copy changed after the last permission check."
    return 1
  fi

  nj_pfd_pa_unlisted=""
  for nj_pfd_pa_p in $nj_pfd_pa_perms; do
    nj_pfd_pa_ok=no
    for nj_pfd_pa_a in $nj_pfd_pa_allowed; do
      [ "$nj_pfd_pa_a" = "$nj_pfd_pa_p" ] && nj_pfd_pa_ok=yes && break
    done
    [ "$nj_pfd_pa_ok" = yes ] || nj_pfd_pa_unlisted="$nj_pfd_pa_unlisted $nj_pfd_pa_p"
  done
  set +f
  if [ -n "$nj_pfd_pa_unlisted" ]; then
    NJ_PFD_PA_STATE=skipped_unlisted
    NJ_PFD_PA_DETAIL="Not in the allowlist:$nj_pfd_pa_unlisted"
    return 1
  fi
  NJ_PFD_PA_STATE=ok
  NJ_PFD_PA_DETAIL="Every privileged permission of the copy is in the allowlist."
  return 0
}

# Writes the status file atomically and appends one log line. A failed write changes nothing
# else: the guard result does not depend on it.
nj_pfd_pa_report() {
  mkdir -p "$NJ_PFD_PA_STATE_DIR" 2>/dev/null || return 0
  chmod 0700 "$NJ_PFD_PA_STATE_DIR" 2>/dev/null
  rm -f "$NJ_PFD_PA_STATE_DIR/boot_guard.partial"
  (
    umask 077
    printf 'state=%s\nmount=%s\ndetail=%s\n' "$NJ_PFD_PA_STATE" "$1" "$NJ_PFD_PA_DETAIL" \
      > "$NJ_PFD_PA_STATE_DIR/boot_guard.partial"
  ) 2>/dev/null && mv -f "$NJ_PFD_PA_STATE_DIR/boot_guard.partial" "$NJ_PFD_PA_STATE_DIR/boot_guard"

  nj_pfd_pa_log="$NJ_PFD_PA_STATE_DIR/boot_guard.log"
  nj_pfd_pa_logsize="$(nj_pfd_pa_size "$nj_pfd_pa_log")"
  if [ -n "$nj_pfd_pa_logsize" ] && [ "$nj_pfd_pa_logsize" -gt "$NJ_PFD_PA_MAX_LOG_BYTES" ]; then
    : > "$nj_pfd_pa_log" 2>/dev/null
  fi
  nj_pfd_pa_now="$(date +%s 2>/dev/null)"
  (
    umask 077
    printf '%s state=%s mount=%s %s\n' "${nj_pfd_pa_now:-0}" "$NJ_PFD_PA_STATE" "$1" "$NJ_PFD_PA_DETAIL" \
      >> "$nj_pfd_pa_log"
  ) 2>/dev/null
  if [ "$1" = no ] && [ -c "$NJ_PFD_PA_KMSG" ]; then
    printf 'nightjar: priv-app copy not mounted this boot: %s\n' "$NJ_PFD_PA_STATE" \
      > "$NJ_PFD_PA_KMSG" 2>/dev/null
  fi
  return 0
}

# The guard for the module dir $1. It always returns 0.
nj_pfd_pa_guard() {
  [ -n "$1" ] && [ -d "$1" ] || return 0
  [ -e "$1/disable" ] || [ -e "$1/remove" ] && return 0
  if nj_pfd_pa_check "$1"; then
    if [ -e "$1/$NJ_PFD_PA_MARKER" ]; then
      # The guard made skip_mount at an earlier boot. Mount again from this boot on.
      rm -f "$1/skip_mount" 2>/dev/null
      rm -f "$1/$NJ_PFD_PA_MARKER" 2>/dev/null
    fi
    if [ -e "$1/skip_mount" ]; then
      # The person or another tool made skip_mount. Keep it.
      nj_pfd_pa_report no
    else
      nj_pfd_pa_report yes
    fi
    return 0
  fi
  if [ ! -e "$1/skip_mount" ]; then
    # Marker first: if the flag write fails, a stale marker alone does nothing.
    : > "$1/$NJ_PFD_PA_MARKER" 2>/dev/null
    : > "$1/skip_mount" 2>/dev/null
  fi
  nj_pfd_pa_report no
  return 0
}

case "${0##*/}" in
  post-fs-data.sh) nj_pfd_pa_guard "${MODDIR:-}" ;;
esac
