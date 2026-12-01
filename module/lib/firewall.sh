#!/system/bin/sh
# NightJar Mast egress firewall. POSIX sh, for the Magisk busybox ash, the KernelSU shell and the
# APatch shell.
#
# It creates four chains in the filter table, for IPv4 and IPv6:
#   njmast_out        the entry chain. The only rule outside NightJar chains is "-A oem_out -j njmast_out".
#                 oem_out is the hook chain that netd keeps for OEM rules. This file never flushes,
#                 deletes or edits any other netd chain, and never creates oem_out.
#   njmast_app_allow  NightJar's own traffic. The bridge inserts the allowed download hosts at the top
#                 (TCP 443, with -I so they come before the tail). The tail logs everything else
#                 from the app to the NFLOG reject group and rejects it.
#                 Every rule in this chain has an owner match on the app uid, so the L2 egress
#                 check can read the counters:
#                   -p tcp --dport 443 -d <ip> -m owner --uid-owner <uid>
#                     -j RETURN                       (bridge, one per granted address, on top)
#                   -m owner --uid-owner <uid> -j NFLOG --nflog-group <reject group>  (tail, this file)
#                   -m owner --uid-owner <uid> -j REJECT                  (tail, this file)
#   njmast_tel        telemetry block rules. Empty here. Only the bridge adds rules.
#   njmast_obs        observation only. It logs new connections of the system, radio and gps users and
#                 of the profile-listed analytics packages to the NFLOG observe group. It never drops.
#
# The two NFLOG group numbers come from the device profile. The bridge writes them to the file
# $NJ_FW_GROUPS_FILE ("<observe> <reject>") and the watch reads it at each full check. The
# arguments 2 and 3 of nj_fw_watch (observe, reject) are the numbers to use while that file is
# missing or not valid. Without both, the generic groups apply (NJ_FW_NFLOG_GENERIC_OBS and
# NJ_FW_NFLOG_GENERIC_APP). A change of the numbers rebuilds the chains and removes the rules of
# the old reject group.
#
# njmast_out sends the app users to njmast_app_allow, then all other traffic to njmast_tel and then to njmast_obs.
# One more rule keeps every core system user (uid 0 to 9999) out of njmast_tel: phone, IMS and
# emergency traffic runs as those users, so no telemetry rule can ever block an emergency call.
# Those users go straight to njmast_obs, which only logs.
#
# Rules here return with RETURN or by the end of the chain, never with ACCEPT. oem_out comes
# before the netd accounting and firewall chains, so an ACCEPT here would skip them.
#
# The service stage loads this file by glob and starts nj_fw_watch in the background. The watch
# does one full check at start and then blocks until an event: netd stopped and started again (it
# rebuilds its chains and drops the jump), the package list of Android changed (the app users and
# the analytics list may differ), or the module was disabled or removed. It has no timer. After
# each event it re-attaches the jump and builds the rules again when they are missing. When the
# module is disabled or removed, the watch removes every NightJar rule and chain and stops.
# nj_fw_teardown_all removes them at once, for uninstall.sh. A reboot also clears them: the rules
# live in the kernel only.

NJ_DATA_DIR="${NJ_DATA_DIR:-/data/adb/nightjar-mast}"

NJ_FW_IPTABLES="${NJ_FW_IPTABLES:-/system/bin/iptables}"
NJ_FW_IP6TABLES="${NJ_FW_IP6TABLES:-/system/bin/ip6tables}"
NJ_FW_STAT="${NJ_FW_STAT:-stat}"
NJ_FW_USER_ROOT="${NJ_FW_USER_ROOT:-/data/user}"
# The command that blocks until the watch has a reason to check again. It gets the module dir in
# $1 and returns 0 after an event and 1 when it cannot wait. Tests replace it.
NJ_FW_WAIT="${NJ_FW_WAIT:-nj_fw_wait_event}"
# The lock that the watch holds for its whole life. uninstall.sh blocks on it until the watch
# has ended.
NJ_FW_LOCK_FILE="${NJ_FW_LOCK_FILE:-$NJ_DATA_DIR/run/firewall.lock}"
# The package list of Android and the service property of netd, which the watch follows.
NJ_FW_PACKAGES_LIST="${NJ_FW_PACKAGES_LIST:-/data/system/packages.list}"
NJ_FW_NETD_PROP="${NJ_FW_NETD_PROP:-init.svc.netd}"

NJ_FW_PACKAGE="dev.nightjar.mast"
NJ_FW_STATE_DIR="$NJ_DATA_DIR/firewall"
NJ_FW_OBS_FILE="$NJ_FW_STATE_DIR/obs-packages"
NJ_FW_PID_FILE="$NJ_DATA_DIR/run/firewall.pid"
# A write to this file wakes the watch for one full check. It sits in the state folder, which the
# watch already follows. The firewall_check request writes it.
NJ_FW_RECHECK_FILE="${NJ_FW_RECHECK_FILE:-$NJ_FW_STATE_DIR/recheck}"
NJ_FW_CHAINS="njmast_out njmast_app_allow njmast_tel njmast_obs"
# system, radio and gps.
NJ_FW_OBS_CORE_UIDS="1000 1001 1021"
NJ_FW_GROUPS_FILE="$NJ_FW_STATE_DIR/nflog-groups"
# The generic groups, used when neither the file nor the arguments give valid numbers.
NJ_FW_NFLOG_GENERIC_OBS=41
NJ_FW_NFLOG_GENERIC_APP=42
# The groups in use now.
NJ_FW_NFLOG_OBS="$NJ_FW_NFLOG_GENERIC_OBS"
NJ_FW_NFLOG_APP="$NJ_FW_NFLOG_GENERIC_APP"
# The numbers that the caller of nj_fw_watch gave, "" when none.
NJ_FW_ARG_OBS=""
NJ_FW_ARG_APP=""
# The reject group of the rules of an earlier check, set only in the check after a change.
NJ_FW_OLD_APP_GROUP=""
NJ_FW_LAST_GROUPS="unset"
# Most analytics packages read from the list. More are ignored and counted in the status.
NJ_FW_MAX_OBS_PACKAGES=64
# Most user folders read when the app users are found.
NJ_FW_MAX_USERS=32
# Most copies of the jump removed in one teardown.
NJ_FW_MAX_DETACH=8

NJ_FW_LAST_APP="unset"
NJ_FW_PREV_APP=""
NJ_FW_LAST_OBS="unset"
NJ_FW_REATTACH=0
NJ_FW_OBS_DROPPED=0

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

# True when the argument is a valid Android package name.
nj_fw_valid_package() {
  case "$1" in
    '' | .* | *. | *..* | *[!A-Za-z0-9._]*) return 1 ;;
  esac
  [ "${#1}" -le 255 ]
}

# Prints the uids of a package, one per user that has it, space separated. The uid is the owner
# of the package data folder. Only app uids (app id 10000 or more) count.
nj_fw_package_uids() {
  nj_fw_valid_package "$1" || return 0
  nj_fw_out=""
  nj_fw_n=0
  for nj_fw_udir in "$NJ_FW_USER_ROOT"/*; do
    nj_fw_user="${nj_fw_udir##*/}"
    case "$nj_fw_user" in
      '' | *[!0-9]*) continue ;;
    esac
    nj_fw_n=$((nj_fw_n + 1))
    [ "$nj_fw_n" -le "$NJ_FW_MAX_USERS" ] || break
    [ -d "$nj_fw_udir/$1" ] || continue
    nj_fw_uid="$("$NJ_FW_STAT" -c %u "$nj_fw_udir/$1" 2>/dev/null)"
    case "$nj_fw_uid" in
      '' | *[!0-9]*) continue ;;
    esac
    [ "${#nj_fw_uid}" -le 10 ] || continue
    [ $((nj_fw_uid % 100000)) -ge 10000 ] || continue
    case " $nj_fw_out " in
      *" $nj_fw_uid "*) ;;
      *) nj_fw_out="$nj_fw_out $nj_fw_uid" ;;
    esac
  done
  printf '%s\n' "${nj_fw_out# }"
}

nj_fw_app_uids() {
  nj_fw_package_uids "$NJ_FW_PACKAGE"
}

# Prints the uids that njmast_obs logs: the core users and the analytics packages from the list
# that the bridge writes from the profile. Sets NJ_FW_OBS_DROPPED to the count of ignored lines.
nj_fw_obs_uids() {
  nj_fw_obs="$NJ_FW_OBS_CORE_UIDS"
  NJ_FW_OBS_DROPPED=0
  if [ -f "$NJ_FW_OBS_FILE" ]; then
    nj_fw_k=0
    while IFS= read -r nj_fw_pkg || [ -n "$nj_fw_pkg" ]; do
      nj_fw_pkg="${nj_fw_pkg%"${nj_fw_pkg##*[! ]}"}"
      [ -n "$nj_fw_pkg" ] || continue
      if [ "$nj_fw_k" -ge "$NJ_FW_MAX_OBS_PACKAGES" ] || ! nj_fw_valid_package "$nj_fw_pkg"; then
        NJ_FW_OBS_DROPPED=$((NJ_FW_OBS_DROPPED + 1))
        continue
      fi
      nj_fw_k=$((nj_fw_k + 1))
      for nj_fw_u in $(nj_fw_package_uids "$nj_fw_pkg"); do
        case " $nj_fw_obs " in
          *" $nj_fw_u "*) ;;
          *) nj_fw_obs="$nj_fw_obs $nj_fw_u" ;;
        esac
      done
    done < "$NJ_FW_OBS_FILE"
  fi
}

# True when the argument is a valid NFLOG group number: 1 to 65535, digits only.
nj_fw_valid_group() {
  case "$1" in
    '' | *[!0-9]* | 0*) return 1 ;;
  esac
  [ "${#1}" -le 5 ] && [ "$1" -le 65535 ]
}

# Sets nj_fw_gobs and nj_fw_gapp: the groups of the file, else of the arguments, else the generic
# groups. A file or an argument pair is used only when both numbers are valid and different.
nj_fw_read_groups() {
  nj_fw_gobs="$NJ_FW_NFLOG_GENERIC_OBS"
  nj_fw_gapp="$NJ_FW_NFLOG_GENERIC_APP"
  if nj_fw_valid_group "$NJ_FW_ARG_OBS" && nj_fw_valid_group "$NJ_FW_ARG_APP" &&
    [ "$NJ_FW_ARG_OBS" != "$NJ_FW_ARG_APP" ]; then
    nj_fw_gobs="$NJ_FW_ARG_OBS"
    nj_fw_gapp="$NJ_FW_ARG_APP"
  fi
  if [ -f "$NJ_FW_GROUPS_FILE" ]; then
    nj_fw_fo=""
    nj_fw_fa=""
    nj_fw_fx=""
    IFS=' ' read -r nj_fw_fo nj_fw_fa nj_fw_fx < "$NJ_FW_GROUPS_FILE" || true
    if [ -z "$nj_fw_fx" ] && nj_fw_valid_group "$nj_fw_fo" && nj_fw_valid_group "$nj_fw_fa" &&
      [ "$nj_fw_fo" != "$nj_fw_fa" ]; then
      nj_fw_gobs="$nj_fw_fo"
      nj_fw_gapp="$nj_fw_fa"
    fi
  fi
}

nj_fw_ensure_chain() {
  nj_fw_chain_exists "$1" "$2" || nj_fw_ipt "$1" -N "$2"
}

# Makes sure the tail of njmast_app_allow is, for each app uid in $2, "log to the reject group" and then
# "reject", each with an owner match on that uid. The bridge inserts its allow rules above it.
# When a log rule is gone, the reject rule of that uid moves below a new log rule, so that every
# rejected packet is logged. The pairs of different uids match disjoint traffic, so their order
# does not matter.
nj_fw_ensure_app_tail() {
  for nj_fw_tu in $2; do
    if ! nj_fw_ipt "$1" -C njmast_app_allow -m owner --uid-owner "$nj_fw_tu" \
      -j NFLOG --nflog-group "$NJ_FW_NFLOG_APP" >/dev/null 2>&1; then
      nj_fw_delete_all "$1" njmast_app_allow -m owner --uid-owner "$nj_fw_tu" -j REJECT || return 1
      nj_fw_ipt "$1" -A njmast_app_allow -m owner --uid-owner "$nj_fw_tu" \
        -j NFLOG --nflog-group "$NJ_FW_NFLOG_APP" || return 1
    fi
    if ! nj_fw_ipt "$1" -C njmast_app_allow -m owner --uid-owner "$nj_fw_tu" -j REJECT >/dev/null 2>&1; then
      nj_fw_ipt "$1" -A njmast_app_allow -m owner --uid-owner "$nj_fw_tu" -j REJECT || return 1
    fi
  done
  return 0
}

# Removes the tail rules of the uids in $2 that are not in $3: an app uid that is gone, for
# example after a reinstall. Rules that the bridge added stay.
nj_fw_drop_app_tail() {
  for nj_fw_ou in $2; do
    case " $3 " in
      *" $nj_fw_ou "*) continue ;;
    esac
    nj_fw_delete_all "$1" njmast_app_allow -m owner --uid-owner "$nj_fw_ou" \
      -j NFLOG --nflog-group "$NJ_FW_NFLOG_APP" || return 1
    nj_fw_delete_all "$1" njmast_app_allow -m owner --uid-owner "$nj_fw_ou" -j REJECT || return 1
  done
  return 0
}

# Deletes every copy of one rule: family in $1, chain in $2, the rule in the other arguments.
# At most NJ_FW_MAX_DETACH copies, so a broken iptables can never loop forever.
nj_fw_delete_all() {
  nj_fw_dfam="$1"
  nj_fw_dchain="$2"
  shift 2
  nj_fw_i=0
  while [ "$nj_fw_i" -lt "$NJ_FW_MAX_DETACH" ] &&
    nj_fw_ipt "$nj_fw_dfam" -C "$nj_fw_dchain" "$@" >/dev/null 2>&1; do
    nj_fw_ipt "$nj_fw_dfam" -D "$nj_fw_dchain" "$@" || return 1
    nj_fw_i=$((nj_fw_i + 1))
  done
  return 0
}

# Rebuilds njmast_obs. It is NightJar's own chain, so a flush here touches nothing else.
nj_fw_build_obs() {
  nj_fw_ipt "$1" -F njmast_obs || return 1
  for nj_fw_u in $2; do
    nj_fw_ipt "$1" -A njmast_obs -m owner --uid-owner "$nj_fw_u" -m conntrack --ctstate NEW \
      -j NFLOG --nflog-group "$NJ_FW_NFLOG_OBS" || return 1
  done
  return 0
}

# Rebuilds njmast_out for the app uids in $2. With no known app uid, the app rule is left out and
# NightJar's traffic is not restricted. The status file says so.
nj_fw_build_out() {
  nj_fw_ipt "$1" -F njmast_out || return 1
  for nj_fw_u in $2; do
    nj_fw_ipt "$1" -A njmast_out -m owner --uid-owner "$nj_fw_u" -j njmast_app_allow || return 1
  done
  nj_fw_ipt "$1" -A njmast_out -m owner --uid-owner 0-9999 -g njmast_obs || return 1
  nj_fw_ipt "$1" -A njmast_out -j njmast_tel || return 1
  nj_fw_ipt "$1" -A njmast_out -j njmast_obs || return 1
  return 0
}

nj_fw_attach() {
  nj_fw_ipt "$1" -C oem_out -j njmast_out >/dev/null 2>&1 && return 0
  nj_fw_ipt "$1" -A oem_out -j njmast_out
}

# Builds every chain for one family and attaches the jump last, so that traffic meets complete
# chains only. njmast_app_allow and njmast_tel keep the rules that the bridge added. Returns 3 when
# oem_out is not there yet.
nj_fw_setup() {
  nj_fw_chain_exists "$1" oem_out || return 3
  for nj_fw_c in $NJ_FW_CHAINS; do
    nj_fw_ensure_chain "$1" "$nj_fw_c" || return 1
  done
  nj_fw_drop_old_group_tail "$1" "$NJ_FW_PREV_APP $2" || return 1
  nj_fw_drop_app_tail "$1" "$NJ_FW_PREV_APP" "$2" || return 1
  nj_fw_ensure_app_tail "$1" "$2" || return 1
  nj_fw_build_obs "$1" "$3" || return 1
  nj_fw_build_out "$1" "$2" || return 1
  nj_fw_attach "$1"
}

# Removes the log rules of the reject group of an earlier check, for the uids in $2. It does
# nothing when the group did not change. The reject rules stay: they are rebuilt below the new log
# rule.
nj_fw_drop_old_group_tail() {
  [ -n "$NJ_FW_OLD_APP_GROUP" ] || return 0
  [ "$NJ_FW_OLD_APP_GROUP" != "$NJ_FW_NFLOG_APP" ] || return 0
  for nj_fw_gu in $2; do
    nj_fw_delete_all "$1" njmast_app_allow -m owner --uid-owner "$nj_fw_gu" \
      -j NFLOG --nflog-group "$NJ_FW_OLD_APP_GROUP" || return 1
    nj_fw_delete_all "$1" njmast_app_allow -m owner --uid-owner "$nj_fw_gu" -j REJECT || return 1
  done
  return 0
}

# Removes the jump and every NightJar chain for one family. It touches no other rule.
nj_fw_teardown() {
  nj_fw_available "$1" || return 0
  nj_fw_i=0
  while [ "$nj_fw_i" -lt "$NJ_FW_MAX_DETACH" ] &&
    nj_fw_ipt "$1" -C oem_out -j njmast_out >/dev/null 2>&1; do
    nj_fw_ipt "$1" -D oem_out -j njmast_out >/dev/null 2>&1 || break
    nj_fw_i=$((nj_fw_i + 1))
  done
  for nj_fw_c in $NJ_FW_CHAINS; do
    nj_fw_chain_exists "$1" "$nj_fw_c" && nj_fw_ipt "$1" -F "$nj_fw_c" >/dev/null 2>&1
  done
  for nj_fw_c in $NJ_FW_CHAINS; do
    nj_fw_chain_exists "$1" "$nj_fw_c" && nj_fw_ipt "$1" -X "$nj_fw_c" >/dev/null 2>&1
  done
  return 0
}

nj_fw_teardown_all() {
  nj_fw_teardown v4
  nj_fw_teardown v6
  nj_fw_write_status removed removed removed
}

# Writes the status file atomically: overall state, IPv4 state, IPv6 state.
nj_fw_write_status() {
  mkdir -p "$NJ_FW_STATE_DIR" 2>/dev/null || return 1
  chmod 0700 "$NJ_FW_STATE_DIR" 2>/dev/null
  nj_fw_apps="$NJ_FW_LAST_APP"
  [ "$nj_fw_apps" = "unset" ] || [ -n "$nj_fw_apps" ] || nj_fw_apps="none"
  rm -f "$NJ_FW_STATE_DIR/status.partial"
  (
    umask 077
    printf 'state=%s\nv4=%s\nv6=%s\napp_uids=%s\nreattach=%s\nobs_dropped=%s\n' \
      "$1" "$2" "$3" "$nj_fw_apps" "$NJ_FW_REATTACH" "$NJ_FW_OBS_DROPPED" \
      > "$NJ_FW_STATE_DIR/status.partial"
  ) || return 1
  mv -f "$NJ_FW_STATE_DIR/status.partial" "$NJ_FW_STATE_DIR/status"
}

# Checks one family and repairs it. $2 is 1 when the app and analytics lists changed.
# Prints the family state: ok, no_oem_out, unavailable or failed.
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

  if [ "$nj_fw_complete" = no ] || [ "$2" = 1 ]; then
    if nj_fw_setup "$1" "$NJ_FW_LAST_APP" "$NJ_FW_LAST_OBS"; then
      echo ok
    else
      echo failed
    fi
    return 0
  fi
  if [ "$3" = 1 ]; then
    nj_fw_ensure_app_tail "$1" "$NJ_FW_LAST_APP" || {
      echo failed
      return 0
    }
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

# One watch step. $1 is 1 for a full step: read the lists again and check the app tail.
nj_fw_tick() {
  nj_fw_changed=0
  if [ "$1" = 1 ] || [ "$NJ_FW_LAST_APP" = "unset" ]; then
    nj_fw_new_app="$(nj_fw_app_uids)"
    nj_fw_obs_uids
    nj_fw_read_groups
    if [ "$NJ_FW_LAST_GROUPS" != "unset" ] && [ "$NJ_FW_LAST_GROUPS" != "$nj_fw_gobs $nj_fw_gapp" ]; then
      # The old reject group is removed from the rules in this check.
      NJ_FW_OLD_APP_GROUP="$NJ_FW_NFLOG_APP"
      nj_fw_changed=1
    fi
    NJ_FW_LAST_GROUPS="$nj_fw_gobs $nj_fw_gapp"
    NJ_FW_NFLOG_OBS="$nj_fw_gobs"
    NJ_FW_NFLOG_APP="$nj_fw_gapp"
    if [ "$nj_fw_new_app" != "$NJ_FW_LAST_APP" ] || [ "$nj_fw_obs" != "$NJ_FW_LAST_OBS" ]; then
      nj_fw_changed=1
    fi
    # The uids that the chains were built for, so that a rebuild removes the tail of a gone uid.
    NJ_FW_PREV_APP="$NJ_FW_LAST_APP"
    [ "$NJ_FW_PREV_APP" = "unset" ] && NJ_FW_PREV_APP=""
    NJ_FW_LAST_APP="$nj_fw_new_app"
    NJ_FW_LAST_OBS="$nj_fw_obs"
  fi
  nj_fw_v4="$(nj_fw_check_family v4 "$nj_fw_changed" "$1")"
  nj_fw_v6="$(nj_fw_check_family v6 "$nj_fw_changed" "$1")"
  NJ_FW_OLD_APP_GROUP=""
  for nj_fw_s in "$nj_fw_v4" "$nj_fw_v6"; do
    [ "$nj_fw_s" = reattached ] && NJ_FW_REATTACH=$((NJ_FW_REATTACH + 1))
  done
  [ "$nj_fw_v4" = reattached ] && nj_fw_v4=ok
  [ "$nj_fw_v6" = reattached ] && nj_fw_v6=ok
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

# Blocks until netd stopped and started again, the package list changed, or the module dir got a
# disable or remove file or went away. Returns 1 when the shell cannot wait.
nj_fw_wait_event() {
  nj_fw_pl_dir="${NJ_FW_PACKAGES_LIST%/*}"
  nj_fw_pl_name="${NJ_FW_PACKAGES_LIST##*/}"
  mkdir -p "$NJ_FW_STATE_DIR" 2>/dev/null
  NJ_EV_NAMES="disable remove $nj_fw_pl_name ${NJ_FW_GROUPS_FILE##*/} ${NJ_FW_RECHECK_FILE##*/}" \
    nj_ev_wait "inotify:$1:nyDM" "inotify:$nj_fw_pl_dir:wy" "inotify:$NJ_FW_STATE_DIR:wy" \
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

# The watch loop for the module dir in $1. $2 and $3 are the NFLOG observe and reject groups to
# use while the groups file is missing or not valid. It runs until the module is disabled or removed, then
# removes every NightJar rule and stops. Each pass is a full check. Between passes the loop
# blocks on an event ($NJ_FW_WAIT). When the shell cannot wait, the watch says so in the status
# file and stops, so that it never spins.
nj_fw_watch() {
  NJ_FW_ARG_OBS="${2:-}"
  NJ_FW_ARG_APP="${3:-}"
  nj_fw_hold_lock
  while :; do
    if nj_fw_should_stop "$1"; then
      nj_fw_teardown_all
      rm -f "$NJ_FW_PID_FILE"
      return 0
    fi
    nj_fw_tick 1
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

# The service stage loads this file by glob. Start one watch in the background.
case "${0##*/}" in
  service.sh)
    if [ -n "${MODDIR:-}" ] && ! nj_fw_should_stop "$MODDIR" && ! nj_fw_running; then
      nj_fw_start_watch "$MODDIR"
    fi
    ;;
esac
