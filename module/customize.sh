#!/system/bin/sh
# NightJar Mast boot module installer. The root manager (Magisk, KernelSU or APatch) sources this
# file during install and gives MODPATH, ARCH, ui_print, abort and set_perm.
#
# It copies the bridge for the device ABI to the private bin folder, checks its sha256 against
# SHA256SUMS and stops the install on any mismatch. It changes no system file.

SKIPUNZIP=0

NJ_DATA_DIR="${NJ_DATA_DIR:-/data/adb/nightjar-mast}"
NJ_BIN_DIR="$NJ_DATA_DIR/bin"
NJ_BRIDGE_NAME="nightjar-mast-bridge"

nj_abi() {
  case "$ARCH" in
    arm64) echo "arm64-v8a" ;;
    x64) echo "x86_64" ;;
    *) echo "" ;;
  esac
}

# Prints the sha256 of a file, or nothing when no tool is available. The file goes in on standard
# input, so the output never depends on how the tool escapes a file name.
nj_sha256() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum < "$1" | cut -d ' ' -f 1
  elif command -v toybox >/dev/null 2>&1; then
    toybox sha256sum < "$1" | cut -d ' ' -f 1
  fi
}

# Prints the expected sha256 of a path inside the module, from SHA256SUMS.
nj_expected_sha256() {
  [ -f "$MODPATH/SHA256SUMS" ] || return 0
  while read -r sum path; do
    if [ "$path" = "$1" ]; then
      echo "$sum"
      return 0
    fi
  done < "$MODPATH/SHA256SUMS"
}

NJ_ABI="$(nj_abi)"
[ -n "$NJ_ABI" ] || abort "! NightJar supports arm64-v8a and x86_64 only. This device is $ARCH."

NJ_SOURCE_REL="bin/$NJ_ABI/$NJ_BRIDGE_NAME"
NJ_SOURCE="$MODPATH/$NJ_SOURCE_REL"
[ -f "$NJ_SOURCE" ] || abort "! The module has no bridge for $NJ_ABI."

NJ_EXPECTED="$(nj_expected_sha256 "$NJ_SOURCE_REL")"
[ -n "$NJ_EXPECTED" ] || abort "! SHA256SUMS has no entry for $NJ_SOURCE_REL."

ui_print "- Installing the NightJar bridge for $NJ_ABI"
mkdir -p "$NJ_BIN_DIR" "$NJ_DATA_DIR/log" || abort "! Cannot create $NJ_BIN_DIR."
NJ_TARGET="$NJ_BIN_DIR/$NJ_BRIDGE_NAME"
NJ_PARTIAL="$NJ_TARGET.partial"
rm -f "$NJ_PARTIAL"
cp "$NJ_SOURCE" "$NJ_PARTIAL" || abort "! Cannot copy the bridge."

NJ_ACTUAL="$(nj_sha256 "$NJ_PARTIAL")"
if [ -z "$NJ_ACTUAL" ] || [ "$NJ_ACTUAL" != "$NJ_EXPECTED" ]; then
  rm -f "$NJ_PARTIAL"
  abort "! The bridge checksum does not match. The install stops and nothing is changed."
fi

mv -f "$NJ_PARTIAL" "$NJ_TARGET" || abort "! Cannot place the bridge."
# The bridge of earlier builds had another file name. Remove that file, so that no old copy stays
# beside the new one.
rm -f "$NJ_BIN_DIR/nightjar-bridge"
set_perm "$NJ_BIN_DIR" 0 0 0700
set_perm "$NJ_TARGET" 0 0 0700
set_perm "$NJ_DATA_DIR/log" 0 0 0700

# The installed copy is the only one that runs. The copies in the module are not needed.
rm -rf "$MODPATH/bin"

for nj_script in service.sh post-fs-data.sh action.sh uninstall.sh; do
  [ -f "$MODPATH/$nj_script" ] && set_perm "$MODPATH/$nj_script" 0 0 0755
done
if [ -d "$MODPATH/lib" ]; then
  for nj_lib in "$MODPATH"/lib/*.sh; do
    [ -f "$nj_lib" ] && set_perm "$nj_lib" 0 0 0644
  done
fi

# Install steps of the helpers. Load lib/*.sh (not the pfd-* helpers of the early boot stage) and
# run each install step that a helper defines. A helper step that fails does not stop the install:
# the service stage runs the same steps again at boot.
if [ -d "$MODPATH/lib" ]; then
  for nj_lib in "$MODPATH"/lib/*.sh; do
    case "${nj_lib##*/}" in
      pfd-*) continue ;;
    esac
    [ -f "$nj_lib" ] && . "$nj_lib"
  done
fi
if command -v nj_provider_record >/dev/null 2>&1; then
  nj_provider_record || ui_print "- The root manager could not be recorded. The next boot tries again."
fi
# The SELinux rules: the root manager loads sepolicy.rule at each boot, from the first boot on.
# The generator is a pfd-* helper because the early boot stage also runs it after a change of
# root manager, so it is loaded here by name.
if [ -f "$MODPATH/lib/pfd-sepolicy.sh" ]; then
  . "$MODPATH/lib/pfd-sepolicy.sh"
  nj_sepolicy_install "$MODPATH" || ui_print "- The SELinux rules are not written. The next boot tries again."
fi
if command -v nj_privapp_install >/dev/null 2>&1; then
  nj_privapp_install "$MODPATH" || ui_print "- The privileged app copy is not placed. The next boot tries again."
fi
# An update removes the chains of older versions (traffic log and download lock) from a phone that
# still has them. A fresh install finds none and changes nothing.
if command -v nj_fw_install >/dev/null 2>&1; then
  nj_fw_install || ui_print "- A firewall chain of an older version stays. The next boot removes it."
fi

# The user asked for this install or update, so the module must run after it. A "disable" or
# "remove" flag that an earlier module left (in the new folder or in the installed one) would
# keep the update off. The root manager keeps the flags of the module that it replaces.
NJ_MODULE_ID="nightjar_mast"
NJ_MODULES_DIR="${NJ_MODULES_DIR:-/data/adb/modules}"
for nj_flag in disable remove; do
  if [ -e "$NJ_MODULES_DIR/$NJ_MODULE_ID/$nj_flag" ] || [ -e "$MODPATH/$nj_flag" ]; then
    rm -f "$NJ_MODULES_DIR/$NJ_MODULE_ID/$nj_flag" "$MODPATH/$nj_flag"
    ui_print "- The module was marked \"$nj_flag\". The mark is removed."
  fi
done

ui_print "- NightJar starts at the next boot."
