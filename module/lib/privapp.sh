#!/system/bin/sh
# NightJar Mast priv-app helper. POSIX sh, for the Magisk busybox ash, the KernelSU shell and the
# APatch shell.
#
# It makes NightJar a privileged app. The module holds a copy of the installed base.apk in
# system/priv-app/NightJarMast/ and the permission allowlist in system/etc/permissions/. The root
# manager mounts both over /system at boot. The user can still update the app from outside: the
# update installs as an updated system app and keeps the privileged state.
#
# Trust: the installer pins the signing certificate of the installed app. A copy is placed or
# refreshed only while the installed app has the pinned certificate. On a mismatch the copy is
# removed, the module places no new copy until it is installed again, and the status file says so.
#
# Boot safety: Android stops the boot when a priv-app asks for a privileged permission that is
# not in its allowlist. Before it places or keeps a copy, this helper checks every privileged
# permission that the installed app asks for. When one is not in the allowlist, the copy is
# removed. When the check cannot run, nothing changes. The allowlist file comes only from the
# module zip. When it is not in the module dir, no copy is placed and an old copy is removed.
#
# State, all in "$NJ_DATA_DIR/privapp/" (root only):
#   cert     the pinned certificate digest list, as dumpsys prints it
#   blocked  present after a mismatch: no new copy until the module is installed again
#   status   key=value lines for the Health screen: state=, detail=
#   checked  "<sha256 of the copy> <privileged permissions it asks for>", written after each
#            passed check. The early boot guard lib/pfd-privapp.sh reads it.
#   requested_privileged  the privileged permissions from the last check, a work file
#
# The installer calls nj_privapp_install "$MODPATH". The service stage loads this file by glob,
# waits for the end of boot in the background and calls nj_privapp_boot "$MODDIR".

NJ_DATA_DIR="${NJ_DATA_DIR:-/data/adb/nightjar-mast}"

NJ_PA_PACKAGE="dev.nightjar.mast"
NJ_PA_APP_DIR="system/priv-app/NightJarMast"
NJ_PA_APK_NAME="NightJarMast.apk"
NJ_PA_XML_REL="system/etc/permissions/privapp-permissions-dev.nightjar.mast.xml"
NJ_PA_STATE_DIR="$NJ_DATA_DIR/privapp"
# The privileged permissions in the allowlist. Keep this list and the committed XML the same.
# A test checks it.
NJ_PA_ALLOWED="android.permission.MODIFY_PHONE_STATE android.permission.READ_PRIVILEGED_PHONE_STATE android.permission.READ_PRECISE_PHONE_STATE"
# Most lines of command output that this helper reads. Longer output is cut there.
NJ_PA_MAX_LINES=20000
# The longest time the service stage waits for the end of boot, in seconds. The wait blocks on the
# boot property; the limit is one deadline for the whole wait, not a poll time.
NJ_PA_BOOT_WAIT_S="${NJ_PA_BOOT_WAIT_S:-600}"
# The command that blocks until sys.boot_completed changes or until $1 seconds pass. It returns 0
# after a change and nonzero at the limit or when the shell cannot wait. Tests replace it.
NJ_PA_WAIT_BOOT="${NJ_PA_WAIT_BOOT:-nj_privapp_wait_boot_event}"

# The tools. Tests put fakes on PATH or set these names. Each one runs with fixed arguments only.
NJ_PA_DUMPSYS="${NJ_PA_DUMPSYS:-dumpsys}"
NJ_PA_PM="${NJ_PA_PM:-pm}"
NJ_PA_GETPROP="${NJ_PA_GETPROP:-getprop}"

# Prints the sha256 of a file, or nothing when no tool is available. The file goes in on
# standard input, so the output never depends on how the tool escapes a file name.
nj_privapp_sha256() {
  [ -f "$1" ] || return 0
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum < "$1" | cut -d ' ' -f 1
  elif command -v toybox >/dev/null 2>&1; then
    toybox sha256sum < "$1" | cut -d ' ' -f 1
  fi
}

# Writes the status file atomically: state in $1, detail in $2.
nj_privapp_status() {
  mkdir -p "$NJ_PA_STATE_DIR" 2>/dev/null || return 1
  chmod 0700 "$NJ_PA_STATE_DIR" 2>/dev/null
  rm -f "$NJ_PA_STATE_DIR/status.partial"
  (
    umask 077
    printf 'state=%s\ndetail=%s\n' "$1" "$2" > "$NJ_PA_STATE_DIR/status.partial"
  ) || return 1
  mv -f "$NJ_PA_STATE_DIR/status.partial" "$NJ_PA_STATE_DIR/status"
}

# Writes one value to a state file atomically: file name in $1, value in $2.
nj_privapp_put() {
  mkdir -p "$NJ_PA_STATE_DIR" 2>/dev/null || return 1
  chmod 0700 "$NJ_PA_STATE_DIR" 2>/dev/null
  rm -f "$NJ_PA_STATE_DIR/$1.partial"
  (
    umask 077
    printf '%s\n' "$2" > "$NJ_PA_STATE_DIR/$1.partial"
  ) || return 1
  mv -f "$NJ_PA_STATE_DIR/$1.partial" "$NJ_PA_STATE_DIR/$1"
}

# Prints the first line of a state file, or nothing.
nj_privapp_get() {
  [ -f "$NJ_PA_STATE_DIR/$1" ] || return 0
  IFS= read -r nj_pa_line < "$NJ_PA_STATE_DIR/$1" || [ -n "$nj_pa_line" ] || return 0
  printf '%s\n' "$nj_pa_line"
}

# Reads the dumpsys output in the file $1 and sets:
#   NJ_PA_CODE_PATH  codePath of the active package, or empty
#   NJ_PA_CERT       certificate digest list of the active package, or empty
#   NJ_PA_REQUESTED  requested permissions, one per line, or empty
# The active package is the first package block under "Packages:". The block of the hidden
# system package (the module copy) comes later, under "Hidden system packages:", and is not read.
nj_privapp_parse_dumpsys() {
  NJ_PA_CODE_PATH=""
  NJ_PA_CERT=""
  NJ_PA_REQUESTED=""
  nj_pa_mode=none
  nj_pa_count=0
  while IFS= read -r nj_pa_line || [ -n "$nj_pa_line" ]; do
    nj_pa_count=$((nj_pa_count + 1))
    [ "$nj_pa_count" -le "$NJ_PA_MAX_LINES" ] || break
    case "$nj_pa_mode" in
      none)
        [ "$nj_pa_line" = "Packages:" ] && nj_pa_mode=section
        ;;
      section)
        case "$nj_pa_line" in
          "  Package [$NJ_PA_PACKAGE]"*) nj_pa_mode=block ;;
          [!\ ]*) break ;;
        esac
        ;;
      block | perms)
        case "$nj_pa_line" in
          "  Package ["* | [!\ ]*) break ;;
        esac
        if [ "$nj_pa_mode" = perms ]; then
          case "$nj_pa_line" in
            "      "*)
              # Drop the indent, then everything after the name (": granted=true", ", ...").
              nj_pa_perm="${nj_pa_line#"${nj_pa_line%%[! ]*}"}"
              nj_pa_perm="${nj_pa_perm%%[ :,]*}"
              case "$nj_pa_perm" in
                *[!A-Za-z0-9._]* | '') ;;
                *) NJ_PA_REQUESTED="$NJ_PA_REQUESTED$nj_pa_perm
" ;;
              esac
              continue
              ;;
            *) nj_pa_mode=block ;;
          esac
        fi
        case "$nj_pa_line" in
          "    codePath="*) NJ_PA_CODE_PATH="${nj_pa_line#    codePath=}" ;;
          "    signatures="*"signatures:["*)
            nj_pa_sig="${nj_pa_line#*"signatures:["}"
            nj_pa_sig="${nj_pa_sig%%"]"*}"
            # Keep hex digits and commas only, so the pin compares a plain value.
            nj_pa_sig="$(printf '%s' "$nj_pa_sig" | tr -d ' ')"
            case "$nj_pa_sig" in
              *[!0-9a-f,]* | '') NJ_PA_CERT="" ;;
              *) NJ_PA_CERT="$nj_pa_sig" ;;
            esac
            ;;
          "    requested permissions:") nj_pa_mode=perms ;;
        esac
        ;;
    esac
  done < "$1"
}

# Reads `pm list permissions -f` output in the file $1 and prints the names of privileged
# permissions, one per line. "signatureOrSystem" is the old name of signature|privileged.
nj_privapp_parse_privileged() {
  nj_pa_name=""
  nj_pa_count=0
  while IFS= read -r nj_pa_line || [ -n "$nj_pa_line" ]; do
    nj_pa_count=$((nj_pa_count + 1))
    [ "$nj_pa_count" -le "$NJ_PA_MAX_LINES" ] || break
    case "$nj_pa_line" in
      "+ permission:"*) nj_pa_name="${nj_pa_line#+ permission:}" ;;
      *protectionLevel:*privileged* | *protectionLevel:*signatureOrSystem*)
        [ -n "$nj_pa_name" ] && printf '%s\n' "$nj_pa_name"
        nj_pa_name=""
        ;;
    esac
  done < "$1"
}

# Prints the requested privileged permissions that are not in the allowlist, space separated.
# Returns 2 when the check cannot run (no permission list from pm).
nj_privapp_unlisted() {
  # Callers run this in a command substitution. No file name expansion of names from pm output.
  set -f
  nj_pa_tmp="$NJ_PA_STATE_DIR/permissions.txt"
  rm -f "$nj_pa_tmp" "$NJ_PA_STATE_DIR/requested_privileged"
  "$NJ_PA_PM" list permissions -f > "$nj_pa_tmp" 2>/dev/null
  if [ ! -s "$nj_pa_tmp" ]; then
    rm -f "$nj_pa_tmp"
    return 2
  fi
  nj_pa_privileged="$(nj_privapp_parse_privileged "$nj_pa_tmp")"
  rm -f "$nj_pa_tmp"
  [ -n "$nj_pa_privileged" ] || return 2
  nj_pa_out=""
  nj_pa_reqpriv=""
  for nj_pa_req in $NJ_PA_REQUESTED; do
    nj_pa_is_priv=no
    for nj_pa_p in $nj_pa_privileged; do
      [ "$nj_pa_p" = "$nj_pa_req" ] && nj_pa_is_priv=yes && break
    done
    [ "$nj_pa_is_priv" = yes ] || continue
    nj_pa_reqpriv="$nj_pa_reqpriv $nj_pa_req"
    nj_pa_listed=no
    for nj_pa_a in $NJ_PA_ALLOWED; do
      [ "$nj_pa_a" = "$nj_pa_req" ] && nj_pa_listed=yes && break
    done
    [ "$nj_pa_listed" = yes ] || nj_pa_out="$nj_pa_out $nj_pa_req"
  done
  # The early boot guard (pfd-privapp.sh) has no package manager. It reads this list later,
  # through the "checked" record. This function runs in a subshell, so the list goes to a file.
  nj_privapp_put requested_privileged "${nj_pa_reqpriv# }"
  printf '%s\n' "${nj_pa_out# }"
  return 0
}

# Writes the "checked" record for the early boot guard: the sha256 of the copy in the module dir
# $1, then the privileged permissions that the copied APK asks for, on one line. Call it only
# right after nj_privapp_check_permissions returned 0 for the same APK. Without a copy it does
# nothing. Returns 1 when the record cannot be made: the guard then skips the copy at boot.
nj_privapp_record_checked() {
  nj_privapp_has_copy "$1" || return 0
  rm -f "$NJ_PA_STATE_DIR/checked"
  [ -f "$NJ_PA_STATE_DIR/requested_privileged" ] || return 1
  nj_pa_csha="$(nj_privapp_sha256 "$1/$NJ_PA_APP_DIR/$NJ_PA_APK_NAME")"
  [ -n "$nj_pa_csha" ] || return 1
  nj_pa_rp="$(nj_privapp_get requested_privileged)"
  nj_privapp_put checked "$nj_pa_csha${nj_pa_rp:+ $nj_pa_rp}"
}

# Reads the installed app. Returns 0 when the active package and its certificate are known,
# 3 when the app is not installed, 2 when dumpsys gives no usable answer.
nj_privapp_read_app() {
  mkdir -p "$NJ_PA_STATE_DIR" 2>/dev/null || return 2
  chmod 0700 "$NJ_PA_STATE_DIR" 2>/dev/null
  nj_pa_dump="$NJ_PA_STATE_DIR/dumpsys.txt"
  rm -f "$nj_pa_dump"
  "$NJ_PA_DUMPSYS" package "$NJ_PA_PACKAGE" > "$nj_pa_dump" 2>/dev/null
  if [ ! -s "$nj_pa_dump" ]; then
    rm -f "$nj_pa_dump"
    return 2
  fi
  nj_privapp_parse_dumpsys "$nj_pa_dump"
  rm -f "$nj_pa_dump"
  if [ -z "$NJ_PA_CODE_PATH" ]; then
    return 3
  fi
  case "$NJ_PA_CODE_PATH" in
    /*) ;;
    *) return 2 ;;
  esac
  [ -n "$NJ_PA_CERT" ] || return 2
  return 0
}

# Prints the base.apk of the active package. Returns 4 when the app has split APKs: a copy of
# base.apk alone does not run then. Returns 2 when there is no readable base.apk.
nj_privapp_source_apk() {
  case "$NJ_PA_CODE_PATH" in
    *.apk) nj_pa_apk="$NJ_PA_CODE_PATH" ;;
    *) nj_pa_apk="$NJ_PA_CODE_PATH/base.apk" ;;
  esac
  [ -f "$nj_pa_apk" ] || return 2
  if [ -d "$NJ_PA_CODE_PATH" ]; then
    for nj_pa_split in "$NJ_PA_CODE_PATH"/split_*.apk; do
      [ -f "$nj_pa_split" ] && return 4
    done
  fi
  printf '%s\n' "$nj_pa_apk"
}

# True when the active package runs from the module copy itself (no update from outside).
nj_privapp_runs_from_copy() {
  case "$NJ_PA_CODE_PATH" in
    "/system/priv-app/NightJarMast" | "/system/priv-app/NightJarMast/"*) return 0 ;;
    "/product/priv-app/NightJarMast" | "/product/priv-app/NightJarMast/"*) return 0 ;;
  esac
  return 1
}

# Sets the owner, mode and SELinux label of a file or folder in the module system tree.
nj_privapp_label() {
  chown 0:0 "$1" 2>/dev/null
  if [ -d "$1" ]; then
    chmod 0755 "$1" 2>/dev/null
  else
    chmod 0644 "$1" 2>/dev/null
  fi
  command -v chcon >/dev/null 2>&1 && chcon u:object_r:system_file:s0 "$1" 2>/dev/null
  return 0
}

# Checks the allowlist that the module zip put into the module dir $1 and sets its labels. The
# committed XML is the only source: this helper never writes it. Returns 1 when the file is
# missing, empty or not for NightJar. A copy of the APK must never be in place without it,
# because Android stops the boot for a priv-app with unlisted privileged permissions.
nj_privapp_place_xml() {
  nj_pa_xml="$1/$NJ_PA_XML_REL"
  [ -s "$nj_pa_xml" ] || return 1
  grep -q "package=\"$NJ_PA_PACKAGE\"" "$nj_pa_xml" 2>/dev/null || return 1
  nj_privapp_label "$1/system"
  nj_privapp_label "$1/system/etc"
  nj_privapp_label "${nj_pa_xml%/*}"
  nj_privapp_label "$nj_pa_xml"
}

# Copies the APK in $2 into the module dir $1. The copy is checked against the source before it
# replaces the old copy, so a failed copy never leaves a broken APK in place.
nj_privapp_place_apk() {
  nj_pa_dir="$1/$NJ_PA_APP_DIR"
  nj_pa_target="$nj_pa_dir/$NJ_PA_APK_NAME"
  mkdir -p "$nj_pa_dir" || return 1
  rm -f "$nj_pa_target.partial"
  cp "$2" "$nj_pa_target.partial" || {
    rm -f "$nj_pa_target.partial"
    return 1
  }
  nj_pa_want="$(nj_privapp_sha256 "$2")"
  nj_pa_got="$(nj_privapp_sha256 "$nj_pa_target.partial")"
  if [ -z "$nj_pa_want" ] || [ "$nj_pa_want" != "$nj_pa_got" ]; then
    rm -f "$nj_pa_target.partial"
    return 1
  fi
  mv -f "$nj_pa_target.partial" "$nj_pa_target" || {
    rm -f "$nj_pa_target.partial"
    return 1
  }
  nj_privapp_label "$1/system"
  nj_privapp_label "$1/system/priv-app"
  nj_privapp_label "$nj_pa_dir"
  nj_privapp_label "$nj_pa_target"
}

# Removes the priv-app copy from the module dir $1. The allowlist file stays: without the APK it
# grants nothing.
nj_privapp_remove_copy() {
  nj_pa_dir="$1/$NJ_PA_APP_DIR"
  rm -f "$nj_pa_dir/$NJ_PA_APK_NAME" "$nj_pa_dir/$NJ_PA_APK_NAME.partial"
  rmdir "$nj_pa_dir" 2>/dev/null
  [ ! -f "$nj_pa_dir/$NJ_PA_APK_NAME" ]
}

nj_privapp_has_copy() {
  [ -f "$1/$NJ_PA_APP_DIR/$NJ_PA_APK_NAME" ]
}

# Checks the requested permissions. Returns 0 when all privileged ones are in the allowlist,
# 1 when one is not (and writes the status), 2 when the check cannot run.
nj_privapp_check_permissions() {
  nj_pa_unlisted="$(nj_privapp_unlisted)"
  nj_pa_rc=$?
  [ "$nj_pa_rc" -eq 0 ] || return 2
  [ -z "$nj_pa_unlisted" ] && return 0
  return 1
}

# Places the copy for a pinned and checked app. $1 is the module dir. Writes the status.
nj_privapp_place() {
  nj_pa_src="$(nj_privapp_source_apk)"
  case $? in
    0) ;;
    4)
      nj_privapp_status split_apk "The installed app has split APKs."
      return 1
      ;;
    *)
      nj_privapp_status no_source_apk "$NJ_PA_CODE_PATH"
      return 1
      ;;
  esac
  nj_privapp_place_xml "$1" || {
    nj_privapp_status missing_allowlist "The module has no permission allowlist file."
    return 1
  }
  nj_privapp_place_apk "$1" "$nj_pa_src" || {
    nj_privapp_status failed "The APK copy failed."
    return 1
  }
  return 0
}

# Install step, from customize.sh with the module dir in $1. It pins the certificate of the
# installed app, clears an old block and places the copy. When the app is not installed yet,
# the first service stage pins and places it.
nj_privapp_install() {
  [ -n "$1" ] && [ -d "$1" ] || return 1
  rm -f "$NJ_PA_STATE_DIR/blocked" "$NJ_PA_STATE_DIR/cert"
  nj_privapp_read_app
  case $? in
    0) ;;
    3)
      nj_privapp_status no_app "The app is not installed. The first boot places the copy."
      return 0
      ;;
    *)
      nj_privapp_status unknown "The package state cannot be read. The first boot tries again."
      return 0
      ;;
  esac
  nj_privapp_check_permissions
  case $? in
    0) ;;
    1)
      nj_privapp_status unlisted_permission "$nj_pa_unlisted"
      return 0
      ;;
    *)
      nj_privapp_status unknown "The permission list cannot be read. The first boot tries again."
      return 0
      ;;
  esac
  nj_privapp_put cert "$NJ_PA_CERT" || {
    nj_privapp_status failed "The certificate pin cannot be written."
    return 1
  }
  nj_privapp_place "$1" || return 1
  nj_privapp_record_checked "$1"
  nj_privapp_status installed "The copy is placed. It is active after the next reboot."
}

# Boot step, from the service stage with the module dir in $1.
nj_privapp_boot() {
  [ -n "$1" ] && [ -d "$1" ] || return 1
  [ -e "$1/disable" ] || [ -e "$1/remove" ] && return 0

  if [ -f "$NJ_PA_STATE_DIR/blocked" ]; then
    # A mismatch was found before. No copy until the module is installed again.
    nj_privapp_has_copy "$1" && nj_privapp_remove_copy "$1"
    return 0
  fi

  if ! nj_privapp_place_xml "$1"; then
    # Without the allowlist a copy would stop the next boot. Remove it and place none.
    nj_privapp_has_copy "$1" && nj_privapp_remove_copy "$1"
    nj_privapp_status missing_allowlist "The module has no permission allowlist file."
    return 0
  fi

  nj_privapp_read_app
  case $? in
    0) ;;
    3)
      # No package at all. Keep what is there: nothing runs it.
      nj_privapp_status no_app "The app is not installed."
      return 0
      ;;
    *)
      nj_privapp_status unknown "The package state cannot be read."
      return 0
      ;;
  esac

  nj_pa_pin="$(nj_privapp_get cert)"
  if nj_privapp_has_copy "$1" && [ -z "$nj_pa_pin" ]; then
    # A copy without a pin has no known origin. Treat it as a mismatch.
    nj_privapp_remove_copy "$1"
    nj_privapp_put blocked "no_pin"
    nj_privapp_status removed_cert_mismatch "The copy had no certificate pin."
    return 0
  fi
  if [ -n "$nj_pa_pin" ] && [ "$nj_pa_pin" != "$NJ_PA_CERT" ]; then
    nj_privapp_remove_copy "$1"
    nj_privapp_put blocked "cert_mismatch"
    nj_privapp_status removed_cert_mismatch "The installed app has another signing certificate."
    return 0
  fi

  nj_privapp_check_permissions
  case $? in
    0) ;;
    1)
      # Android stops the boot for an unlisted privileged permission. Remove the copy now.
      nj_privapp_remove_copy "$1"
      nj_privapp_status unlisted_permission "$nj_pa_unlisted"
      return 0
      ;;
    *)
      nj_privapp_status unknown "The permission list cannot be read."
      return 0
      ;;
  esac

  if nj_privapp_runs_from_copy; then
    nj_privapp_place_xml "$1"
    nj_privapp_record_checked "$1"
    nj_privapp_status current "The app runs from the module copy."
    return 0
  fi

  if [ -z "$nj_pa_pin" ]; then
    # First boot after an install that could not read the app: pin it now.
    nj_privapp_put cert "$NJ_PA_CERT" || {
      nj_privapp_status failed "The certificate pin cannot be written."
      return 1
    }
  fi

  nj_pa_src="$(nj_privapp_source_apk)"
  nj_pa_src_rc=$?
  if [ "$nj_pa_src_rc" -eq 0 ] && nj_privapp_has_copy "$1"; then
    if [ "$(nj_privapp_sha256 "$nj_pa_src")" = "$(nj_privapp_sha256 "$1/$NJ_PA_APP_DIR/$NJ_PA_APK_NAME")" ]; then
      nj_privapp_place_xml "$1"
      nj_privapp_record_checked "$1"
      nj_privapp_status current "The copy is the same as the installed app."
      return 0
    fi
    nj_privapp_place "$1" || return 1
    nj_privapp_record_checked "$1"
    nj_privapp_status refreshed "The copy is updated. It is active after the next reboot."
    return 0
  fi
  nj_privapp_place "$1" || return 1
  nj_privapp_record_checked "$1"
  nj_privapp_status installed "The copy is placed. It is active after the next reboot."
}

# Blocks until sys.boot_completed changes or until $1 seconds pass (nj_ev_wait of lib/events.sh).
nj_privapp_wait_boot_event() {
  nj_ev_wait "timeout:$1" "prop:sys.boot_completed:$("$NJ_PA_GETPROP" sys.boot_completed 2>/dev/null)"
  nj_pa_rc=$?
  [ "$nj_pa_rc" -eq 0 ]
}

# The time now in seconds, or nothing when the clock cannot be read.
nj_privapp_now() {
  nj_pa_t="$(date +%s 2>/dev/null)"
  case "$nj_pa_t" in
    '' | *[!0-9]*) return 0 ;;
  esac
  printf '%s\n' "$nj_pa_t"
}

# Waits until Android reports the end of boot, at most NJ_PA_BOOT_WAIT_S seconds in all. It blocks
# on the boot property between checks. Returns 1 after the time limit, and when the shell cannot
# wait.
nj_privapp_wait_boot() {
  nj_pa_start="$(nj_privapp_now)"
  while :; do
    [ "$("$NJ_PA_GETPROP" sys.boot_completed 2>/dev/null)" = "1" ] && return 0
    nj_pa_left="$NJ_PA_BOOT_WAIT_S"
    nj_pa_cur="$(nj_privapp_now)"
    if [ -n "$nj_pa_start" ] && [ -n "$nj_pa_cur" ]; then
      nj_pa_left=$((NJ_PA_BOOT_WAIT_S - (nj_pa_cur - nj_pa_start)))
    fi
    [ "$nj_pa_left" -gt 0 ] || return 1
    "$NJ_PA_WAIT_BOOT" "$nj_pa_left" && continue
    # The limit passed or the shell cannot wait: one last check.
    [ "$("$NJ_PA_GETPROP" sys.boot_completed 2>/dev/null)" = "1" ]
    return
  done
}

# The service stage loads this file by glob. The package manager answers only after boot, so
# the boot step runs in the background and does not hold up the other helpers.
case "${0##*/}" in
  service.sh)
    if [ -n "${MODDIR:-}" ] && [ ! -e "$MODDIR/disable" ] && [ ! -e "$MODDIR/remove" ]; then
      (
        # An exec here, not a redirect of the subshell, so no copy of the caller's output stays open.
        exec </dev/null >/dev/null 2>&1
        if nj_privapp_wait_boot; then
          nj_privapp_boot "$MODDIR"
        else
          nj_privapp_status unknown "Android did not finish the boot in time."
        fi
      ) &
    fi
    ;;
esac
