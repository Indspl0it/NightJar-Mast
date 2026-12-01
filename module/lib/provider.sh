#!/system/bin/sh
# NightJar Mast root provider helper. POSIX sh, for the Magisk busybox ash, the KernelSU shell
# and the APatch shell.
#
# It finds which root manager runs the module: Magisk, KernelSU or APatch. It records the result
# in "$NJ_DATA_DIR/provider" as key=value lines, for the bridge and the Health screen:
#
#   name=magisk|kernelsu|apatch|unknown
#   version_code=<digits, or empty when not known>
#   action=yes|no       (yes when the root manager runs action.sh)
#   source=env|tool|unknown
#
# The module uses only the features that all three root managers have: bind mounts, sepolicy.rule,
# action.sh and uninstall.sh. Magisk runs action.sh from version 28.0 (version code 28000).
# KernelSU and APatch always run it. When the root manager does not run action.sh, the app's
# Restore button is the path, and the Health screen says so from the action=no line.
#
# The installer (customize.sh) and the service stage call nj_provider_record. The service stage
# loads this file by glob and calls it at once, so the record follows a change of root manager.

NJ_DATA_DIR="${NJ_DATA_DIR:-/data/adb/nightjar-mast}"

# Magisk runs action.sh from this version code.
NJ_PROVIDER_MAGISK_ACTION_MIN=28000
# A version code longer than this is not a real version code.
NJ_PROVIDER_MAX_CODE_DIGITS=9

# Prints the argument when it is a version code: digits only, 1 to 9 of them. Else prints nothing.
nj_provider_code() {
  case "$1" in
    '' | *[!0-9]*) return 0 ;;
  esac
  [ "${#1}" -le "$NJ_PROVIDER_MAX_CODE_DIGITS" ] || return 0
  # Drop leading zeros so that the shell does not read the number as octal.
  nj_code="$1"
  while [ "${#nj_code}" -gt 1 ] && [ "${nj_code#0}" != "$nj_code" ]; do
    nj_code="${nj_code#0}"
  done
  echo "$nj_code"
}

# Prints the first version code in the output of a fixed tool command, or nothing.
# The tools print forms such as "28100", "v1.0.3 (11986)" or "28.1:MAGISK:R (28100)".
# A code in parentheses wins. Else the first word that is all digits wins.
nj_provider_code_from_text() {
  # Callers run this in a command substitution, so turning off file name expansion here does
  # not change the caller's shell. A word such as "*" in the tool output stays a plain word.
  set -f
  nj_text="$(printf '%s\n' "$1" | head -n 1)"
  nj_paren="${nj_text##*(}"
  if [ "$nj_paren" != "$nj_text" ]; then
    nj_paren="${nj_paren%%)*}"
    nj_found="$(nj_provider_code "$nj_paren")"
    if [ -n "$nj_found" ]; then
      echo "$nj_found"
      return 0
    fi
  fi
  for nj_word in $nj_text; do
    nj_found="$(nj_provider_code "$nj_word")"
    if [ -n "$nj_found" ]; then
      echo "$nj_found"
      return 0
    fi
  done
}

# Prints "<name> <code>" with the word "unknown" for a code that is empty or not valid, so that
# the two words stay two words when the line is split. $1 is the name, $2 the raw code text.
nj_provider_pair() {
  nj_pair_code="$(nj_provider_code "$2")"
  echo "$1 ${nj_pair_code:-unknown}"
}

# Finds the root manager from the variables that it sets for module scripts.
# APatch and KernelSU come first: both can also set MAGISK_VER_CODE for compatibility with Magisk
# modules, and APatch can also set KSU. Prints "<name> <code>" or nothing.
nj_provider_from_env() {
  if [ "${APATCH:-}" = "true" ]; then
    nj_provider_pair apatch "${APATCH_VER_CODE:-}"
  elif [ "${KSU:-}" = "true" ]; then
    nj_provider_pair kernelsu "${KSU_VER_CODE:-}"
  elif [ -n "$(nj_provider_code "${MAGISK_VER_CODE:-}")" ]; then
    nj_provider_pair magisk "${MAGISK_VER_CODE}"
  fi
}

# Finds the root manager from its command line tool, with fixed arguments only. The service
# stage can run without the install variables, so this is the second source.
# Prints "<name> <code>" or nothing.
nj_provider_from_tools() {
  if command -v apd >/dev/null 2>&1; then
    nj_provider_pair apatch "$(nj_provider_code_from_text "$(apd -V 2>/dev/null)")"
  elif command -v ksud >/dev/null 2>&1; then
    nj_provider_pair kernelsu "$(nj_provider_code_from_text "$(ksud -V 2>/dev/null)")"
  elif command -v magisk >/dev/null 2>&1; then
    nj_provider_pair magisk "$(nj_provider_code_from_text "$(magisk -V 2>/dev/null)")"
  fi
}

# Prints yes when the root manager runs action.sh, else no.
nj_provider_action_support() {
  case "$1" in
    kernelsu | apatch) echo yes ;;
    magisk)
      if [ -n "$2" ] && [ "$2" -ge "$NJ_PROVIDER_MAGISK_ACTION_MIN" ]; then
        echo yes
      else
        echo no
      fi
      ;;
    *) echo no ;;
  esac
}

# Prints "<name> <code> <source>". The name is unknown when no source finds a root manager.
nj_provider_detect() {
  nj_found="$(nj_provider_from_env)"
  if [ -n "$nj_found" ]; then
    echo "$nj_found env"
    return 0
  fi
  nj_found="$(nj_provider_from_tools)"
  if [ -n "$nj_found" ]; then
    echo "$nj_found tool"
    return 0
  fi
  echo "unknown unknown unknown"
}

# Prints the name in the current record, or nothing when there is no valid record.
nj_provider_recorded_name() {
  [ -f "$NJ_DATA_DIR/provider" ] || return 0
  while IFS='=' read -r nj_key nj_value; do
    if [ "$nj_key" = "name" ]; then
      case "$nj_value" in
        magisk | kernelsu | apatch | unknown) echo "$nj_value" ;;
      esac
      return 0
    fi
  done < "$NJ_DATA_DIR/provider"
}

# Detects the root manager and writes the record. The write is atomic: a partial file is written
# first and then moved over the old record, so a reader never sees half a record.
# An unknown result does not replace a known record: a missing tool at one boot does not erase
# what the installer found. Returns 0 when the record is current, 1 when it cannot be written.
nj_provider_record() {
  # The detected words are fixed names and digits, so word splitting is safe here.
  set -- $(nj_provider_detect)
  nj_pv_name="$1"
  nj_pv_code="$2"
  nj_pv_source="$3"
  [ "$nj_pv_code" = "unknown" ] && nj_pv_code=""

  if [ "$nj_pv_name" = "unknown" ]; then
    case "$(nj_provider_recorded_name)" in
      magisk | kernelsu | apatch) return 0 ;;
    esac
  fi

  nj_pv_action="$(nj_provider_action_support "$nj_pv_name" "$nj_pv_code")"
  mkdir -p "$NJ_DATA_DIR" 2>/dev/null || return 1
  chmod 0700 "$NJ_DATA_DIR" 2>/dev/null
  nj_pv_partial="$NJ_DATA_DIR/provider.partial"
  rm -f "$nj_pv_partial"
  (
    umask 077
    printf 'name=%s\nversion_code=%s\naction=%s\nsource=%s\n' \
      "$nj_pv_name" "$nj_pv_code" "$nj_pv_action" "$nj_pv_source" > "$nj_pv_partial"
  ) || {
    rm -f "$nj_pv_partial"
    return 1
  }
  chmod 0600 "$nj_pv_partial" 2>/dev/null
  mv -f "$nj_pv_partial" "$NJ_DATA_DIR/provider" || {
    rm -f "$nj_pv_partial"
    return 1
  }
  return 0
}

# The service stage loads this file by glob. Refresh the record there. The installer calls
# nj_provider_record itself.
case "${0##*/}" in
  service.sh) nj_provider_record ;;
esac
