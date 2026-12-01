# Shared helpers for the NightJar git hooks. POSIX sh. Sourced, never run alone.

NJ_MAIN_BRANCH="main"
NJ_MAIN_RULE="main changes only through a pull request from a dev-* branch"

# Print an error to standard error and stop the hook with a failure status.
nj_refuse() {
    printf 'nightjar hook: %s\n' "$1" >&2
    if [ "$#" -gt 1 ]; then
        shift
        printf '%s\n' "$@" >&2
    fi
    exit 1
}

# Print the checked-out branch name. Print nothing when HEAD is detached.
nj_current_branch() {
    git symbolic-ref --quiet --short HEAD 2>/dev/null || true
}

# Succeed when HEAD is on the main branch.
nj_on_main() {
    [ "$(nj_current_branch)" = "$NJ_MAIN_BRANCH" ]
}

# Stop the hook with the main-branch rule.
nj_refuse_main() {
    nj_refuse "$NJ_MAIN_RULE" \
        "Create a branch named dev-<short-description> and work there." \
        "Then open a pull request into main."
}
