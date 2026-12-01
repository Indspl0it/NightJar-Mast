#!/system/bin/sh
# NightJar Mast SELinux rule generator. POSIX sh, for the Magisk busybox ash, the KernelSU shell
# and the APatch shell.
#
# The bridge runs in the SELinux domain of the root manager. Its extra rules, if any, come from
# the templates in "$MODPATH/sepolicy/*.rule.in". This helper replaces @BRIDGE_DOMAIN@ in them
# with that domain and writes:
#   $MODPATH/sepolicy.rule        every rule, which Magisk, KernelSU and APatch load once at each
#                                 boot. No live patch is needed then.
#   $MODPATH/sepolicy/<id>.rule   the rules of one template, for a live load by the bridge when
#                                 the module is not active yet.
#   $NJ_DATA_DIR/sepolicy         the result as key=value lines, for the bridge and Health:
#                                 state=written|custom_domain|unknown_provider|invalid_template,
#                                 domain=<domain or empty>, rules=<count>, detail=<text>.
#
# The domain: the type of /proc/self/attr/current when it is a domain of the detected root
# manager (Magisk and APatch: magisk; KernelSU: ksu, older releases su). When that file cannot be
# read, the first domain of the root manager. When the process runs in another domain (a custom
# domain), no rule is written: NightJar cannot know what that domain lacks.
#
# Each rule line must be "allow" with @BRIDGE_DOMAIN@, plain characters only, no "*" and no
# "permissive". One bad line stops the whole write, and any old sepolicy.rule is removed, so the
# root manager never loads a rule that was not checked.
#
# customize.sh calls nj_sepolicy_install "$MODPATH" at install. The post-fs-data stage loads this
# file by glob and writes the rules again when the domain changed (for example after a move from
# Magisk to KernelSU). The new rules then load at the next boot.

NJ_DATA_DIR="${NJ_DATA_DIR:-/data/adb/nightjar-mast}"

NJ_SEPOLICY_ATTR="${NJ_SEPOLICY_ATTR:-/proc/self/attr/current}"
NJ_SEPOLICY_PLACEHOLDER="@BRIDGE_DOMAIN@"
# Most templates, most lines per template, longest line.
NJ_SEPOLICY_MAX_TEMPLATES=16
NJ_SEPOLICY_MAX_LINES=256
NJ_SEPOLICY_MAX_LINE=512

# Prints a message through ui_print during install, else nothing.
nj_sepolicy_say() {
  if command -v ui_print >/dev/null 2>&1; then
    ui_print "$1"
  fi
}

# Prints the root manager name: magisk, kernelsu, apatch, or nothing.
nj_sepolicy_provider() {
  if command -v nj_provider_detect >/dev/null 2>&1; then
    set -- $(nj_provider_detect)
    case "$1" in
      magisk | kernelsu | apatch) echo "$1" ;;
    esac
    return 0
  fi
  if [ "${APATCH:-}" = "true" ]; then
    echo apatch
  elif [ "${KSU:-}" = "true" ]; then
    echo kernelsu
  elif [ -n "${MAGISK_VER_CODE:-}" ]; then
    echo magisk
  elif [ -f "$NJ_DATA_DIR/provider" ]; then
    while IFS='=' read -r nj_sp_key nj_sp_value; do
      if [ "$nj_sp_key" = "name" ]; then
        case "$nj_sp_value" in
          magisk | kernelsu | apatch) echo "$nj_sp_value" ;;
        esac
        return 0
      fi
    done < "$NJ_DATA_DIR/provider"
  fi
}

# Prints the domains of the root manager $1, the usual one first.
nj_sepolicy_domains_of() {
  case "$1" in
    magisk | apatch) echo "magisk" ;;
    kernelsu) echo "ksu su" ;;
  esac
}

# Prints the type of the current process context, or nothing when it cannot be read.
nj_sepolicy_current_type() {
  [ -r "$NJ_SEPOLICY_ATTR" ] || return 0
  nj_sp_ctx=""
  IFS= read -r nj_sp_ctx < "$NJ_SEPOLICY_ATTR" || [ -n "$nj_sp_ctx" ] || return 0
  # The kernel may end the context with a NUL byte. Keep only plain characters.
  nj_sp_ctx="$(printf '%s' "$nj_sp_ctx" | tr -cd 'a-z0-9_:')"
  case "$nj_sp_ctx" in
    u:r:*:*) ;;
    *) return 0 ;;
  esac
  nj_sp_type="${nj_sp_ctx#u:r:}"
  printf '%s\n' "${nj_sp_type%%:*}"
}

# Sets NJ_SP_DOMAIN and NJ_SP_STATE. Returns 0 when a domain is known.
nj_sepolicy_domain() {
  NJ_SP_DOMAIN=""
  nj_sp_provider="$(nj_sepolicy_provider)"
  if [ -z "$nj_sp_provider" ]; then
    NJ_SP_STATE=unknown_provider
    NJ_SP_DETAIL="The root manager is not known."
    return 1
  fi
  nj_sp_domains="$(nj_sepolicy_domains_of "$nj_sp_provider")"
  nj_sp_current="$(nj_sepolicy_current_type)"
  if [ -z "$nj_sp_current" ]; then
    NJ_SP_DOMAIN="${nj_sp_domains%% *}"
    return 0
  fi
  for nj_sp_d in $nj_sp_domains; do
    if [ "$nj_sp_d" = "$nj_sp_current" ]; then
      NJ_SP_DOMAIN="$nj_sp_d"
      return 0
    fi
  done
  NJ_SP_STATE=custom_domain
  NJ_SP_DETAIL="The root shell runs in the domain $nj_sp_current, not in a domain of $nj_sp_provider."
  return 1
}

# Checks one rule: $1 is the trimmed template line, $2 the same line with the domain in place.
# Returns 0 when it may be loaded.
nj_sepolicy_valid_rule() {
  [ "${#1}" -le "$NJ_SEPOLICY_MAX_LINE" ] || return 1
  case "$1" in
    *"$NJ_SEPOLICY_PLACEHOLDER"*) ;;
    *) return 1 ;;
  esac
  case "$2" in
    "allow "*) ;;
    *) return 1 ;;
  esac
  case "$2" in
    *[!a-z0-9_{}[:blank:]]* | *permissive* | *"*"*) return 1 ;;
  esac
  return 0
}

# Prints the rules of the template $1 with the domain $2, one per line. Returns 1 at the first
# line that is not a valid rule, with NJ_SP_DETAIL set.
nj_sepolicy_render() {
  nj_sp_n=0
  while IFS= read -r nj_sp_line || [ -n "$nj_sp_line" ]; do
    nj_sp_n=$((nj_sp_n + 1))
    if [ "$nj_sp_n" -gt "$NJ_SEPOLICY_MAX_LINES" ]; then
      echo "too many lines" >&2
      return 1
    fi
    nj_sp_t="${nj_sp_line#"${nj_sp_line%%[![:space:]]*}"}"
    nj_sp_t="${nj_sp_t%"${nj_sp_t##*[![:space:]]}"}"
    case "$nj_sp_t" in
      '' | '#'*) continue ;;
    esac
    # Replace every placeholder. The domain is a fixed name of plain characters.
    nj_sp_out=""
    nj_sp_rest="$nj_sp_t"
    while :; do
      case "$nj_sp_rest" in
        *"$NJ_SEPOLICY_PLACEHOLDER"*)
          nj_sp_out="$nj_sp_out${nj_sp_rest%%"$NJ_SEPOLICY_PLACEHOLDER"*}$2"
          nj_sp_rest="${nj_sp_rest#*"$NJ_SEPOLICY_PLACEHOLDER"}"
          ;;
        *)
          nj_sp_out="$nj_sp_out$nj_sp_rest"
          break
          ;;
      esac
    done
    if ! nj_sepolicy_valid_rule "$nj_sp_t" "$nj_sp_out"; then
      echo "line $nj_sp_n is not a permitted rule" >&2
      return 1
    fi
    printf '%s\n' "$nj_sp_out"
  done < "$1"
  return 0
}

# Writes the text $2 to the file $1 atomically. Returns 1 when it fails.
nj_sepolicy_write() {
  rm -f "$1.partial"
  printf '%s' "$2" > "$1.partial" 2>/dev/null || {
    rm -f "$1.partial"
    return 1
  }
  chmod 0644 "$1.partial" 2>/dev/null
  mv -f "$1.partial" "$1" || {
    rm -f "$1.partial"
    return 1
  }
  return 0
}

# Writes the status file. A failed write changes nothing else.
nj_sepolicy_report() {
  mkdir -p "$NJ_DATA_DIR" 2>/dev/null || return 0
  rm -f "$NJ_DATA_DIR/sepolicy.partial"
  (
    umask 077
    printf 'state=%s\ndomain=%s\nrules=%s\ndetail=%s\n' \
      "$NJ_SP_STATE" "$NJ_SP_DOMAIN" "$NJ_SP_RULES" "$NJ_SP_DETAIL" > "$NJ_DATA_DIR/sepolicy.partial"
  ) 2>/dev/null && mv -f "$NJ_DATA_DIR/sepolicy.partial" "$NJ_DATA_DIR/sepolicy"
  return 0
}

# Generates the rule files for the module dir $1. Returns 0 when they are written.
nj_sepolicy_install() {
  NJ_SP_STATE=written
  NJ_SP_DOMAIN=""
  NJ_SP_RULES=0
  NJ_SP_DETAIL=""
  if [ -z "$1" ] || [ ! -d "$1" ]; then
    return 1
  fi
  if ! nj_sepolicy_domain; then
    rm -f "$1/sepolicy.rule"
    nj_sepolicy_report
    nj_sepolicy_say "- No SELinux rules written: $NJ_SP_DETAIL"
    return 1
  fi

  nj_sp_all="# Generated by NightJar Mast for the domain $NJ_SP_DOMAIN. Do not edit.
"
  nj_sp_count=0
  nj_sp_templates=0
  nj_sp_ids=""
  for nj_sp_tpl in "$1"/sepolicy/*.rule.in; do
    [ -f "$nj_sp_tpl" ] || continue
    nj_sp_templates=$((nj_sp_templates + 1))
    nj_sp_id="${nj_sp_tpl##*/}"
    nj_sp_id="${nj_sp_id%.rule.in}"
    case "$nj_sp_id" in
      '' | *[!a-z0-9_]*) nj_sp_bad="the template name $nj_sp_id is not valid" ;;
      *) nj_sp_bad="" ;;
    esac
    if [ -z "$nj_sp_bad" ] && [ "${#nj_sp_id}" -gt 32 ]; then
      nj_sp_bad="the template name $nj_sp_id is too long"
    fi
    if [ -z "$nj_sp_bad" ] && [ "$nj_sp_templates" -gt "$NJ_SEPOLICY_MAX_TEMPLATES" ]; then
      nj_sp_bad="there are too many templates"
    fi
    if [ -z "$nj_sp_bad" ]; then
      if nj_sp_rules="$(nj_sepolicy_render "$nj_sp_tpl" "$NJ_SP_DOMAIN" 2>"$1/.nj_sepolicy_err")"; then
        :
      else
        nj_sp_bad="$nj_sp_id: $(head -n 1 "$1/.nj_sepolicy_err" 2>/dev/null)"
      fi
      rm -f "$1/.nj_sepolicy_err"
    fi
    if [ -n "$nj_sp_bad" ]; then
      rm -f "$1/sepolicy.rule"
      NJ_SP_STATE=invalid_template
      NJ_SP_DETAIL="$nj_sp_bad"
      nj_sepolicy_report
      nj_sepolicy_say "- No SELinux rules written: $nj_sp_bad"
      return 1
    fi
    if [ -n "$nj_sp_rules" ]; then
      nj_sp_all="$nj_sp_all$nj_sp_rules
"
      nj_sp_count=$((nj_sp_count + $(printf '%s\n' "$nj_sp_rules" | wc -l)))
    fi
    nj_sp_ids="$nj_sp_ids $nj_sp_id"
    nj_sp_rules_by_id="$nj_sp_rules"
    if ! nj_sepolicy_write "$1/sepolicy/$nj_sp_id.rule" "# $nj_sp_id rules for the domain $NJ_SP_DOMAIN.
${nj_sp_rules_by_id:+$nj_sp_rules_by_id
}"; then
      rm -f "$1/sepolicy.rule"
      NJ_SP_STATE=invalid_template
      NJ_SP_DETAIL="$nj_sp_id.rule cannot be written"
      nj_sepolicy_report
      return 1
    fi
  done

  if ! nj_sepolicy_write "$1/sepolicy.rule" "$nj_sp_all"; then
    rm -f "$1/sepolicy.rule"
    NJ_SP_STATE=invalid_template
    NJ_SP_DETAIL="sepolicy.rule cannot be written"
    nj_sepolicy_report
    return 1
  fi
  NJ_SP_RULES="$nj_sp_count"
  NJ_SP_DETAIL="templates:${nj_sp_ids:- none}"
  nj_sepolicy_report
  return 0
}

# Prints the domain in the status file, or nothing.
nj_sepolicy_recorded_domain() {
  [ -f "$NJ_DATA_DIR/sepolicy" ] || return 0
  while IFS='=' read -r nj_sp_key nj_sp_value; do
    if [ "$nj_sp_key" = "domain" ]; then
      printf '%s\n' "$nj_sp_value"
      return 0
    fi
  done < "$NJ_DATA_DIR/sepolicy"
}

# Post-fs-data: writes the rules again only when the domain changed or no rule file exists.
nj_sepolicy_boot() {
  [ -n "$1" ] && [ -d "$1" ] || return 0
  [ -e "$1/disable" ] || [ -e "$1/remove" ] && return 0
  if nj_sepolicy_domain; then
    if [ -f "$1/sepolicy.rule" ] && [ "$(nj_sepolicy_recorded_domain)" = "$NJ_SP_DOMAIN" ]; then
      return 0
    fi
  fi
  nj_sepolicy_install "$1" >/dev/null 2>&1
  return 0
}

case "${0##*/}" in
  post-fs-data.sh) nj_sepolicy_boot "${MODDIR:-}" ;;
esac
