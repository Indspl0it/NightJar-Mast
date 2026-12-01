#!/system/bin/sh
# NightJar Mast request handler. POSIX sh, for the Magisk busybox ash, the KernelSU shell and the
# APatch shell.
#
# The app sends a request to the module through the root shell: it writes one request file and
# then runs ". <module>/lib/request.sh && nj_request_run <file>". The handler checks the request,
# runs it and writes one report file next to it. The app reads the report back.
#
# Request file "$NJ_DATA_DIR/requests/<id>.req", at most NJ_RQ_MAX_BYTES bytes, lines "key=value":
#   version=1       the only known version. Any other version is refused.
#   id=<digits>     1 to 18 digits. It must match the file name.
#   op=<name>       one of:
#                     status   reports the module state. It changes nothing.
#                     restore  runs nj_restore_all of lib/restore.sh (modem settings, overlay
#                              flags, firewall chains, hook switches).
#                     firewall_check  one re-check of the firewall chains (lib/firewall.sh). A running
#                              watch is woken for one full check; a watch that ended starts again.
#                              detail=recheck_requested|watch_started, or module_disabled|
#                              trigger_failed|no_firewall_helper with result=failed.
# Unknown keys are refused, so a newer app never gets a silent half answer.
#
# Report file "$NJ_DATA_DIR/requests/<id>.report", written to a temporary file and then moved, so
# the app never reads half a report. Lines "key=value":
#   version=1, id=<id>, op=<name>, result=ok|refused|failed|busy, detail=<short text>
#   restore adds: modem=<NJ_RS_MODEM of lib/restore.sh>. The restore stops the running bridge
#   first and starts it again after. result=busy only when a bridge still holds the instance
#   lock after that; the other items still ran.
#   status adds: module_version, bridge=present|missing, firewall=present|missing|unknown,
#   overlay=enabled|disabled, provider=<name or unknown>.
#
# The service stage loads this file by glob: then it only defines the functions and does nothing.
# The handler never runs caller text: the op is matched against fixed names, and the id is digits.

NJ_DATA_DIR="${NJ_DATA_DIR:-/data/adb/nightjar-mast}"

NJ_RQ_DIR="${NJ_RQ_DIR:-$NJ_DATA_DIR/requests}"
NJ_RQ_MAX_BYTES="${NJ_RQ_MAX_BYTES:-1024}"
NJ_RQ_IPTABLES="${NJ_RQ_IPTABLES:-/system/bin/iptables}"
NJ_RQ_TIMEOUT="${NJ_RQ_TIMEOUT:-timeout}"
NJ_RQ_TOOL_SECONDS="${NJ_RQ_TOOL_SECONDS:-15}"
# The folder of this file. A caller can set it; else it comes from the module folder layout.
NJ_RQ_LIB="${NJ_RQ_LIB:-${NJ_MODDIR:-/data/adb/modules/nightjar_mast}/lib}"

# Prints the value of key $2 in the request file $1, or nothing.
nj_rq_value() {
  sed -n "s/^$2=//p" "$1" 2>/dev/null | head -n 1
}

# Writes the report of request $1 (id) with op $2, result $3, detail $4 and the extra lines in
# $NJ_RQ_EXTRA, atomically.
nj_rq_report() {
  nj_rq_out="$NJ_RQ_DIR/$1.report"
  nj_rq_tmp="$nj_rq_out.tmp.$$"
  {
    echo "version=1"
    echo "id=$1"
    echo "op=$2"
    echo "result=$3"
    echo "detail=$4"
    # An if, not "&&": with no extra lines the group would end with status 1 and drop the report.
    if [ -n "$NJ_RQ_EXTRA" ]; then printf '%s\n' "$NJ_RQ_EXTRA"; fi
  } > "$nj_rq_tmp" 2>/dev/null || { rm -f "$nj_rq_tmp"; return 1; }
  chmod 0600 "$nj_rq_tmp" 2>/dev/null
  mv -f "$nj_rq_tmp" "$nj_rq_out" 2>/dev/null || { rm -f "$nj_rq_tmp"; return 1; }
  return 0
}

# Runs one tool with the time limit when the shell has "timeout".
nj_rq_tool() {
  if command -v "$NJ_RQ_TIMEOUT" >/dev/null 2>&1; then
    "$NJ_RQ_TIMEOUT" "$NJ_RQ_TOOL_SECONDS" "$@"
  else
    "$@"
  fi
}

# The status lines of the module.
nj_rq_status_lines() {
  nj_rq_version="$(sed -n 's/^version=//p' "$NJ_RQ_LIB/../module.prop" 2>/dev/null | head -n 1)"
  [ -n "$nj_rq_version" ] || nj_rq_version="unknown"
  if [ -x "$NJ_DATA_DIR/bin/nightjar-mast-bridge" ]; then nj_rq_bridge="present"; else nj_rq_bridge="missing"; fi
  if [ -x "$NJ_RQ_IPTABLES" ] || command -v "$NJ_RQ_IPTABLES" >/dev/null 2>&1; then
    if nj_rq_tool "$NJ_RQ_IPTABLES" -w -S njmast_out>/dev/null 2>&1; then nj_rq_fw="present"; else nj_rq_fw="missing"; fi
  else
    nj_rq_fw="unknown"
  fi
  if [ -f "$NJ_DATA_DIR/overlay/enabled" ]; then nj_rq_overlay="enabled"; else nj_rq_overlay="disabled"; fi
  nj_rq_provider="$(sed -n 's/^name=//p' "$NJ_DATA_DIR/provider" 2>/dev/null | head -n 1)"
  [ -n "$nj_rq_provider" ] || nj_rq_provider="unknown"
  printf 'module_version=%s\nbridge=%s\nfirewall=%s\noverlay=%s\nprovider=%s' \
    "$nj_rq_version" "$nj_rq_bridge" "$nj_rq_fw" "$nj_rq_overlay" "$nj_rq_provider"
}

# Checks and runs the request file $1. Exit 0 when a report was written, else 1.
nj_request_run() {
  NJ_RQ_EXTRA=""
  nj_rq_file="$1"
  nj_rq_name="${nj_rq_file##*/}"
  nj_rq_id="${nj_rq_name%.req}"
  # The id comes from the file name: digits only, 1 to 18 of them, and the file is in the folder.
  case "$nj_rq_id" in
    ''|*[!0-9]*) echo "NightJar request: not a request file name" >&2; return 1 ;;
  esac
  if [ "${#nj_rq_id}" -gt 18 ] || [ "$nj_rq_file" != "$NJ_RQ_DIR/$nj_rq_name" ] || [ "$nj_rq_name" = "$nj_rq_id" ]; then
    echo "NightJar request: not a request file name" >&2
    return 1
  fi
  if [ ! -f "$nj_rq_file" ] || [ -L "$nj_rq_file" ]; then
    nj_rq_report "$nj_rq_id" "unknown" "refused" "no_request_file"
    return $?
  fi
  nj_rq_size="$(wc -c < "$nj_rq_file" 2>/dev/null | tr -d ' ')"
  if [ -z "$nj_rq_size" ] || [ "$nj_rq_size" -gt "$NJ_RQ_MAX_BYTES" ]; then
    nj_rq_report "$nj_rq_id" "unknown" "refused" "request_too_large"
    return $?
  fi
  if grep -v -E '^(version|id|op)=[a-z0-9_]*$' "$nj_rq_file" | grep -q .; then
    nj_rq_report "$nj_rq_id" "unknown" "refused" "unknown_line"
    return $?
  fi
  nj_rq_op="$(nj_rq_value "$nj_rq_file" op)"
  if [ "$(nj_rq_value "$nj_rq_file" version)" != "1" ]; then
    nj_rq_report "$nj_rq_id" "${nj_rq_op:-unknown}" "refused" "unknown_version"
    return $?
  fi
  if [ "$(nj_rq_value "$nj_rq_file" id)" != "$nj_rq_id" ]; then
    nj_rq_report "$nj_rq_id" "${nj_rq_op:-unknown}" "refused" "id_mismatch"
    return $?
  fi
  case "$nj_rq_op" in
    status)
      NJ_RQ_EXTRA="$(nj_rq_status_lines)"
      nj_rq_report "$nj_rq_id" status ok none
      ;;
    restore)
      if [ -f "$NJ_RQ_LIB/restore.sh" ] && . "$NJ_RQ_LIB/restore.sh" && command -v nj_restore_all >/dev/null 2>&1; then
        NJ_RS_MODEM=""
        if nj_restore_all >/dev/null 2>&1; then nj_rq_ok=1; else nj_rq_ok=0; fi
        NJ_RQ_EXTRA="modem=${NJ_RS_MODEM:-unknown}"
        if [ "$NJ_RS_MODEM" = "busy" ]; then
          # Another bridge process holds the instance lock: not a failure, the app tries again later.
          nj_rq_report "$nj_rq_id" restore busy bridge_busy
        elif [ "$nj_rq_ok" -eq 1 ]; then
          nj_rq_report "$nj_rq_id" restore ok none
        else
          nj_rq_report "$nj_rq_id" restore failed some_items_not_restored
        fi
      else
        nj_rq_report "$nj_rq_id" restore failed no_restore_helper
      fi
      ;;
    firewall_check)
      # One firewall re-check, asked for by the app at start. A running watch checks once; a
      # watch that ended starts again with a full check. See nj_fw_request_check.
      if [ -f "$NJ_RQ_LIB/firewall.sh" ] && . "$NJ_RQ_LIB/firewall.sh" && command -v nj_fw_request_check >/dev/null 2>&1; then
        if nj_fw_request_check "${NJ_RQ_LIB%/lib}"; then
          nj_rq_report "$nj_rq_id" firewall_check ok "$NJ_FW_CHECK_RESULT"
        else
          nj_rq_report "$nj_rq_id" firewall_check failed "${NJ_FW_CHECK_RESULT:-check_failed}"
        fi
      else
        nj_rq_report "$nj_rq_id" firewall_check failed no_firewall_helper
      fi
      ;;
    *)
      nj_rq_report "$nj_rq_id" "${nj_rq_op:-unknown}" refused unknown_op
      ;;
  esac
  nj_rq_status=$?
  rm -f "$nj_rq_file" 2>/dev/null
  return "$nj_rq_status"
}
