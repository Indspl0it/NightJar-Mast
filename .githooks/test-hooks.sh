#!/bin/sh
# Runs every hook against a temporary repository and a temporary bare remote.
# Usage: sh .githooks/test-hooks.sh
# Honours TMPDIR. Never touches the repository that holds this script.

set -u

HOOKS_DIR=$(cd "$(dirname "$0")" && pwd) || exit 2
RULE="main changes only through a pull request from a dev-* branch"
WORK=$(mktemp -d "${TMPDIR:-/tmp}/nj-hooks-test.XXXXXX") || exit 2

# Remove only the directory this script made. Check the name before the delete.
cleanup() {
    cd / || return 0
    case "$WORK" in
        */nj-hooks-test.??????) [ -d "$WORK" ] && rm -rf "$WORK" ;;
    esac
}
trap cleanup EXIT
trap 'exit 130' INT TERM

REPO="$WORK/repo"
REMOTE="$WORK/remote.git"
PASS=0
FAIL=0
OUT=""
RC=0

# Isolate git from the user's own configuration.
GIT_CONFIG_GLOBAL=/dev/null
GIT_CONFIG_NOSYSTEM=1
export GIT_CONFIG_GLOBAL GIT_CONFIG_NOSYSTEM

# Run git in the test repository with the hooks enabled and a fixed identity.
g() {
    git -C "$REPO" -c core.hooksPath="$HOOKS_DIR" -c user.name=Test \
        -c user.email=test@example.invalid -c core.autocrlf=false "$@"
}

# Run a command. Keep its output in OUT and its status in RC.
run() {
    OUT=$("$@" 2>&1)
    RC=$?
}

pass() {
    PASS=$((PASS + 1))
    printf 'ok   %s\n' "$1"
}

fail() {
    FAIL=$((FAIL + 1))
    printf 'FAIL %s\n' "$1"
    printf '     exit status %s, output: %s\n' "$RC" "$OUT"
}

# expect_refused <name> <text that must appear> <command...>
expect_refused() {
    name=$1
    needle=$2
    shift 2
    run "$@"
    if [ "$RC" -ne 0 ] && printf '%s' "$OUT" | grep -F -q -- "$needle"; then
        pass "$name"
    else
        fail "$name"
    fi
}

# expect_allowed <name> <command...>
expect_allowed() {
    name=$1
    shift
    run "$@"
    if [ "$RC" -eq 0 ]; then
        pass "$name"
    else
        fail "$name"
    fi
}

# Write a message file and run the commit-msg hook on it.
msg_hook() {
    printf '%s\n' "$1" >"$WORK/msg.txt"
    (cd "$REPO" && sh "$HOOKS_DIR/commit-msg" "$WORK/msg.txt")
}

# Build a fixture ID at run time, so no literal ID sits in this file.
mkid() {
    printf '%s-%s' "$1" "$2"
}

# A CRLF message whose scissors line is followed by text that holds an ID.
msg_hook_crlf_scissors() {
    printf 'Fix parser\r\n\r\n# ------------------------ >8 ------------------------\r\nDiff cites %s\r\n' \
        "$(mkid ST 99.99)" >"$WORK/msg.txt"
    (cd "$REPO" && sh "$HOOKS_DIR/commit-msg" "$WORK/msg.txt")
}

# A CRLF message that holds an ID above any scissors line.
msg_hook_crlf_id() {
    printf 'Fix parser\r\n\r\nCites %s\r\n' "$(mkid ST 99.99)" >"$WORK/msg.txt"
    (cd "$REPO" && sh "$HOOKS_DIR/commit-msg" "$WORK/msg.txt")
}

# Run msg_hook with core.commentChar set to a semicolon in the test repository.
msg_hook_semicolon() {
    git -C "$REPO" config core.commentChar ';'
    msg_hook "$1"
    status=$?
    git -C "$REPO" config --unset core.commentChar
    return "$status"
}

# Feed one ref line to the pre-push hook. Arguments: local ref, remote ref.
push_hook() {
    printf '%s 1111111111111111111111111111111111111111 %s 0000000000000000000000000000000000000000\n' "$1" "$2" |
        sh "$HOOKS_DIR/pre-push" origin "$REMOTE"
}

# Run the pre-push hook with no input lines.
push_hook_empty() {
    sh "$HOOKS_DIR/pre-push" origin "$REMOTE" </dev/null
}

# Run the pre-commit hook inside the test repository.
precommit_hook() {
    (cd "$REPO" && sh "$HOOKS_DIR/pre-commit")
}

# Commit with an empty tree change and a message that holds a task ID.
commit_with_id() {
    g commit -q --allow-empty -m "Do $(mkid TK 99.99)"
}

# First commit in a new repository whose unborn branch is main.
unborn_main_commit() {
    ub="$WORK/unborn"
    git init -q -b main "$ub" || return 1
    printf 'x\n' >"$ub/f.txt"
    git -C "$ub" add f.txt || return 1
    git -C "$ub" -c core.hooksPath="$HOOKS_DIR" -c user.name=Test \
        -c user.email=test@example.invalid commit -q -m "First"
}

# Stage one file and run the pre-commit hook. Then unstage and remove the file.
# Sets RC to the hook status.
stage_and_check() {
    path=$1
    mkdir -p "$(dirname "$REPO/$path")"
    printf 'text\n' >"$REPO/$path"
    git -C "$REPO" add -f -- "$path"
    run precommit_hook
    git -C "$REPO" rm -q --cached -f -- "$path"
    rm -f "$REPO/$path"
}

# expect_staged_refused <name> <path>
expect_staged_refused() {
    stage_and_check "$2"
    if [ "$RC" -ne 0 ] && printf '%s' "$OUT" | grep -F -q -- "internal"; then
        pass "$1"
    else
        fail "$1"
    fi
}

# expect_staged_allowed <name> <path>
expect_staged_allowed() {
    stage_and_check "$2"
    if [ "$RC" -eq 0 ]; then
        pass "$1"
    else
        fail "$1"
    fi
}

# ---- set up a repository with one commit on a dev branch ----
git init -q -b dev-first "$REPO" || exit 2
git init -q --bare "$REMOTE" || exit 2
git -C "$REPO" remote add origin "$REMOTE"
printf 'one\n' >"$REPO/file.txt"
git -C "$REPO" add file.txt
expect_allowed "commit on a dev branch is accepted" g commit -q -m "Add first file"
g branch -q main
g branch -q dev-feature

# ---- pre-commit: main ----
g switch -q main
printf 'two\n' >>"$REPO/file.txt"
g add file.txt
expect_refused "commit on main is refused" "$RULE" g commit -q -m "Change on main"
g reset -q --hard

# ---- pre-merge-commit: merge into main ----
# Diverge both branches so the merge is not a fast-forward.
printf 'main side\n' >"$REPO/main-side.txt"
g add main-side.txt
g commit -q --no-verify -m "Main side"
g switch -q dev-feature
printf 'feature side\n' >"$REPO/feature-side.txt"
g add feature-side.txt
expect_allowed "second commit on a dev branch is accepted" g commit -q -m "Add feature side"
g switch -q main
expect_refused "merge commit on main is refused" "$RULE" g merge --no-ff --no-edit dev-feature
g merge --abort >/dev/null 2>&1
g reset -q --hard
g switch -q dev-feature
expect_allowed "merge commit on a dev branch is accepted" g merge --no-ff --no-edit main

# ---- pre-push ----
expect_allowed "push of a dev branch is accepted" g push -q origin dev-feature
expect_refused "push of main is refused" "$RULE" g push origin main
expect_refused "push of a dev branch to remote main is refused" "$RULE" g push origin dev-feature:main
expect_refused "delete of remote main is refused" "$RULE" push_hook "(delete)" "refs/heads/main"
expect_allowed "push of a tag is accepted" push_hook "refs/tags/v1" "refs/tags/v1"
expect_allowed "empty push list is accepted" push_hook_empty

# ---- commit-msg: requirement IDs ----
# Fixture IDs are built at run time from parts.
NUM="99.99"
for prefix in ST TK EP DET ENF SAF EMG LOG DAL PRD US NFR SAC REC ARC ONB RES ALR SUI POL AC; do
    expect_refused "prefix $prefix is refused" "requirement ID" msg_hook "Add parser ($(mkid "$prefix" "$NUM"))"
done
expect_refused "two-digit decision ID is refused" "requirement ID" msg_hook "Follow $(mkid R 99) for branches"
expect_refused "two-digit decision ID with a suffix is refused" "requirement ID" msg_hook "Follow $(mkid R 99).1 for branches"
expect_allowed "one-digit R number is accepted" msg_hook "Use $(mkid R 1) as the flag name"
expect_allowed "three-digit R number is accepted" msg_hook "Use $(mkid R 123) as the flag name"
expect_refused "ID in the body is refused" "requirement ID" msg_hook "Fix parser

The body cites $(mkid ST 99.99) here."
expect_allowed "words that look like IDs are accepted" msg_hook "Use SHA-256 and UTF-8 for the FIRST-1 case"
expect_allowed "clean message is accepted" msg_hook "Fix parser length check

Reject a length above the buffer."
expect_allowed "ID in a comment line is ignored" msg_hook "Fix parser
# $(mkid ST 99.99) appears only in the template comment"
expect_allowed "ID after a scissors line is ignored" msg_hook "Fix parser

# ------------------------ >8 ------------------------
Diff cites $(mkid ST 99.99)"
expect_allowed "CRLF message with an ID after a scissors line is accepted" msg_hook_crlf_scissors
expect_refused "CRLF message with an ID is refused" "requirement ID" msg_hook_crlf_id
expect_allowed "line with the custom comment character is ignored" msg_hook_semicolon "Fix parser
; $(mkid ST 99.99) appears only in a comment"
expect_refused "hash line is content when the comment character differs" "requirement ID" msg_hook_semicolon "Fix parser
# $(mkid ST 99.99) is part of the message"

expect_refused "missing message file is refused" "message file" sh "$HOOKS_DIR/commit-msg" "$WORK/absent.txt"
expect_refused "commit with an ID is refused by git" "requirement ID" commit_with_id

# ---- pre-commit: unborn main ----
expect_refused "commit on an unborn main is refused" "$RULE" unborn_main_commit

# ---- pre-commit: internal Markdown ----
g switch -q dev-first
expect_staged_refused "root notes file is refused" "notes.md"
expect_staged_refused "root plan file is refused" "PLAN.md"
expect_staged_refused "nested README is refused" "module/README.md"
expect_staged_refused "upper-case extension is refused" "NOTES.MD"
expect_staged_refused "internal file with a space in its name is refused" "my notes.md"
expect_staged_refused "internal file with a glob character in its name is refused" "a*.md"
expect_staged_allowed "root README is accepted" "README.md"
expect_staged_allowed "root security file is accepted" "SECURITY.md"
expect_staged_allowed "docs Markdown is accepted" "docs/maintainers/guide.md"
expect_staged_allowed "website page is accepted" "website/src/content/docs/intro.md"
expect_staged_allowed "GitHub template is accepted" ".github/PULL_REQUEST_TEMPLATE.md"
expect_staged_allowed "source file is accepted" "src/code.kt"

# ---- detached HEAD ----
git -C "$REPO" checkout -q --detach dev-first
printf 'detached\n' >"$REPO/detached.txt"
g add detached.txt
expect_allowed "commit on a detached HEAD is accepted" g commit -q -m "Detached change"

printf '\n%s passed, %s failed\n' "$PASS" "$FAIL"
[ "$FAIL" -eq 0 ]
