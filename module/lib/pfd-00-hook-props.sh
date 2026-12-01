#!/system/bin/sh
# NightJar Mast hook kill-switch properties at the earliest boot stage. POSIX sh, for the Magisk
# busybox ash, the KernelSU shell and the APatch shell.
#
# Android cuts a property value at 91 characters, so one comma list of hook ids in
# persist.nightjar.mast.hook.off does not fit more than a few hooks. The hooks read one property for
# each hook: persist.nightjar.mast.hook.off.<id> = 1. This helper moves the ids of a list that an
# older Mast build set to those properties once, then clears the list. When one property cannot be
# set, the list stays, and the hooks still read it. It touches only persist.nightjar.mast.*
# properties. It never fails the boot and never waits.

NJ_PFD_HP_GETPROP="${NJ_PFD_HP_GETPROP:-getprop}"
NJ_PFD_HP_SETPROP="${NJ_PFD_HP_SETPROP:-setprop}"

# Sends the system property change notice, so the hooked processes read the properties again.
# The activity service may not run yet at this boot stage: then the hooks read the properties when
# they start, and a failure here is fine.
nj_pfd_hp_notice() {
  command -v service >/dev/null 2>&1 || return 0
  service call activity 1599295570 >/dev/null 2>&1
  return 0
}

# Moves the ids of the list to one property for each hook, then clears the list. Returns 0 when it
# moved a list, 1 when there was nothing to move or one property could not be set.
nj_pfd_hp_split_off() {
  nj_pfd_hp_list="$("$NJ_PFD_HP_GETPROP" "persist.nightjar.mast.hook.off" 2>/dev/null)"
  [ -n "$nj_pfd_hp_list" ] || return 1
  nj_pfd_hp_ok=1
  nj_pfd_hp_old_ifs="$IFS"
  IFS=', ;	'
  set -f
  for nj_pfd_hp_id in $nj_pfd_hp_list; do
    case "$nj_pfd_hp_id" in
      "") continue ;;
      [!a-z]* | *[!a-z0-9_]*) continue ;; # Not a valid hook id: the hooks ignore it too.
    esac
    [ "${#nj_pfd_hp_id}" -le 64 ] || continue
    "$NJ_PFD_HP_SETPROP" "persist.nightjar.mast.hook.off.$nj_pfd_hp_id" "1" >/dev/null 2>&1 || nj_pfd_hp_ok=0
  done
  set +f
  IFS="$nj_pfd_hp_old_ifs"
  [ "$nj_pfd_hp_ok" -eq 1 ] || return 1
  "$NJ_PFD_HP_SETPROP" "persist.nightjar.mast.hook.off" "" >/dev/null 2>&1
  return 0
}

nj_pfd_hp_run() {
  command -v "$NJ_PFD_HP_GETPROP" >/dev/null 2>&1 || return 0
  command -v "$NJ_PFD_HP_SETPROP" >/dev/null 2>&1 || return 0
  nj_pfd_hp_split_off && nj_pfd_hp_notice
  return 0
}

case "${0##*/}" in
  post-fs-data.sh) nj_pfd_hp_run ;;
esac
