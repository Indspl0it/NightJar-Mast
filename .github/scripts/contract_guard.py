#!/usr/bin/env python3
"""Contract freeze and path-ownership guard for pull requests.

Reads the pull request file list, labels and head branch, then prints every
rule that fails. Exit code 0 means pass, 1 means at least one rule failed.
Only the Python standard library and the gh command line tool are used.

Environment (set by the workflow):
  GH_TOKEN, GITHUB_REPOSITORY, PR_NUMBER, BASE_REF, HEAD_REF

Besides the freeze rules, the guard scans the pull request for the rules the
local git hooks enforce: no requirement IDs in commit messages, added lines,
new file paths or the head branch name; no internal Markdown files. The guard reads pull request data through the
API only. It never runs or checks out pull request code.
"""
import json
import os
import re
import subprocess
import sys
import urllib.parse
from pathlib import Path

CONTRACT_LABEL = "contract-change"
SCHEMA_LABEL = "schema-change"
PROTECTED_BASE = "main"
HEAD_PREFIX = "dev-"

SCHEMA_PATHS = [
    "core/store/schemas/**",
    "core/store/**/schema/**",
    "core/store/**/migrations/**",
]

MSG_ONE_AT_A_TIME = "one contract change at a time"
MSG_HEAD_BRANCH = "PRs into main come only from dev-* branches"


def glob_to_regex(pattern):
    """Translate a path glob. "**" crosses folders, "*" and "?" stay in one."""
    out = []
    i = 0
    n = len(pattern)
    while i < n:
        c = pattern[i]
        if c == "*":
            if pattern.startswith("**", i):
                i += 2
                if i < n and pattern[i] == "/":
                    i += 1
                    out.append("(?:.*/)?")
                else:
                    out.append(".*")
                continue
            out.append("[^/]*")
        elif c == "?":
            out.append("[^/]")
        else:
            out.append(re.escape(c))
        i += 1
    return re.compile("".join(out) + r"\Z")


def matches(path, patterns):
    return any(glob_to_regex(p).match(path) for p in patterns)


def parse_patterns(text):
    patterns = []
    for line in text.splitlines():
        line = line.strip()
        if line and not line.startswith("#"):
            patterns.append(line)
    return patterns


def check(files, labels, base_ref, head_ref, frozen_patterns, other_contract_prs):
    """Return a list of failure messages. An empty list means the PR passes."""
    errors = []
    label_set = set(labels)

    if base_ref == PROTECTED_BASE and not head_ref.startswith(HEAD_PREFIX):
        errors.append(MSG_HEAD_BRANCH)

    frozen_hit = sorted(f for f in files if matches(f, frozen_patterns))
    if frozen_hit and CONTRACT_LABEL not in label_set:
        errors.append(
            "Frozen paths changed without the label "
            + CONTRACT_LABEL
            + ":\n"
            + "\n".join("  " + f for f in frozen_hit)
        )

    if CONTRACT_LABEL in label_set and other_contract_prs:
        errors.append(
            MSG_ONE_AT_A_TIME
            + ". Other open pull requests with "
            + CONTRACT_LABEL
            + ": "
            + ", ".join("#" + str(n) for n in sorted(other_contract_prs))
        )

    schema_hit = sorted(f for f in files if matches(f, SCHEMA_PATHS))
    if schema_hit and SCHEMA_LABEL not in label_set:
        errors.append(
            "Store schema paths changed without the label "
            + SCHEMA_LABEL
            + ":\n"
            + "\n".join("  " + f for f in schema_hit)
        )

    return errors


# Same ID form as the commit-msg hook: a known prefix, a hyphen and a digit.
# The short prefix R counts only with two digits. The leading class stops a
# match inside a longer word. The section sign is written as an escape.
ID_PREFIXES = "ST|TK|EP|DET|ENF|SAF|EMG|LOG|DAL|PRD|US|NFR|SAC|REC|ARC|ONB|RES|ALR|SUI|POL|AC"
ID_PATTERN = re.compile(
    "(^|[^A-Za-z0-9])(("
    + ID_PREFIXES
    + ")-[0-9]|R-[0-9][0-9]([^0-9]|$)|PRD[ \t]*§|§[0-9])"
)

# Public Markdown: docs/, website/, .github/ and four root files. Same as the pre-commit hook.
PUBLIC_MD_ROOT = {"README.md", "CHANGELOG.md", "CONTRIBUTING.md", "SECURITY.md"}
MD_SUFFIXES = (".md", ".markdown", ".mdx")
SCANNED_STATUSES = {"added", "modified", "renamed", "copied", "changed"}

MAX_SHOWN = 20
MAX_LINE = 160


def _clip(text):
    text = text.strip()
    return text if len(text) <= MAX_LINE else text[:MAX_LINE] + "..."


def _lines_with(pattern, text):
    """Return (line number, clipped line) for every line that matches."""
    hits = []
    for number, line in enumerate(text.replace("\r\n", "\n").split("\n"), start=1):
        if pattern.search(line):
            hits.append((number, _clip(line)))
    return hits


def added_lines(patch):
    """Yield (new file line number, text) for each added line of a diff patch."""
    new_line = 0
    for line in patch.replace("\r\n", "\n").split("\n"):
        if line.startswith("@@"):
            m = re.search(r"\+(\d+)", line)
            new_line = int(m.group(1)) if m else 0
            continue
        if line.startswith("+"):
            yield new_line, line[1:]
            new_line += 1
        elif line.startswith("-") or line.startswith("\\"):
            continue
        else:
            new_line += 1


def is_internal_markdown(path):
    if not path.lower().endswith(MD_SUFFIXES):
        return False
    if path in PUBLIC_MD_ROOT:
        return False
    return not path.startswith(("docs/", "website/", ".github/"))


def _report(title, items):
    shown = items[:MAX_SHOWN]
    extra = len(items) - len(shown)
    body = "\n".join("  " + i for i in shown)
    if extra > 0:
        body += f"\n  ... and {extra} more"
    return title + ":\n" + body


def decode_text(data):
    """Return the text of a file, or None when the bytes are not text."""
    if data is None:
        return ""
    if b"\0" in data:
        return None
    try:
        return data.decode("utf-8")
    except UnicodeDecodeError:
        return None


def new_lines(head_text, base_text):
    """Yield (line number, text) for head lines that the base text lacks.

    Used for a file whose diff the API left out. A line that moved but still
    exists in the base counts as old. Each base line cancels one head line.
    """
    remaining = {}
    for line in base_text.replace("\r\n", "\n").split("\n"):
        remaining[line] = remaining.get(line, 0) + 1
    for number, line in enumerate(head_text.replace("\r\n", "\n").split("\n"), start=1):
        if remaining.get(line, 0) > 0:
            remaining[line] -= 1
        else:
            yield number, line


def scan(commits, entries, head_ref, pr_title="", pr_body="", fetch=None):
    """Scan commit messages, PR text, added lines, new paths and the head branch.

    commits: list of {"sha", "message"}. entries: list of pull request file
    records ("filename", "status", "previous_filename", "patch", "changes").
    fetch(side, path) returns the bytes of a file at the "head" or "base"
    commit, or None when the file does not exist there. It is used for text
    files that have no diff in the API. Returns (errors, notes). A note is
    not a failure.
    """
    errors = []
    notes = []

    pr_ids = []
    for label, text in (("title", pr_title or ""), ("description", pr_body or "")):
        pr_ids += [f"pull request {label} line {n}: {t}" for n, t in _lines_with(ID_PATTERN, text)]
    if pr_ids:
        errors.append(_report("The pull request title or description names a requirement ID. Say the requirement in words", pr_ids))

    ids = []
    for c in commits:
        sha = str(c.get("sha", ""))[:8]
        message = c.get("message", "")
        ids += [f"commit {sha} line {n}: {t}" for n, t in _lines_with(ID_PATTERN, message)]
    if ids:
        errors.append(_report("A commit message names a requirement ID. Say the requirement in words", ids))

    if ID_PATTERN.search(head_ref):
        errors.append("The head branch name names a requirement ID. Name the branch in words: " + _clip(head_ref))

    path_ids, md_bad, line_ids, unscanned = [], [], [], []
    for e in entries:
        if e.get("status", "") not in SCANNED_STATUSES:
            continue
        name = e.get("filename", "")
        if ID_PATTERN.search(name):
            path_ids.append(name)
        if is_internal_markdown(name):
            md_bad.append(name)
        patch = e.get("patch")
        if patch is not None:
            added = list(added_lines(patch))
        elif not e.get("changes", 0):
            continue
        elif fetch is None:
            unscanned.append(name)
            continue
        else:
            # The API left out the diff. Read both versions and compare lines.
            head_text = decode_text(fetch("head", name))
            old_name = e.get("previous_filename") or name
            base_text = decode_text(fetch("base", old_name)) if e.get("status") != "added" else ""
            if head_text is None or base_text is None:
                unscanned.append(name)
                continue
            added = list(new_lines(head_text, base_text))
        for number, text in added:
            if ID_PATTERN.search(text):
                line_ids.append(f"{name}:{number}: {_clip(text)}")
    if path_ids:
        errors.append(_report("New or renamed file paths name a requirement ID", path_ids))
    if md_bad:
        errors.append(
            _report(
                "Internal Markdown files must stay out of the repository."
                " Public Markdown is allowed only in docs/, in website/, in .github/ and as"
                " README.md, CHANGELOG.md, CONTRIBUTING.md and SECURITY.md at the root",
                md_bad,
            )
        )
    if line_ids:
        errors.append(_report("Added lines name a requirement ID. Say the requirement in words", line_ids))
    if unscanned:
        notes.append(
            _report(
                "These files are binary or have no diff, so their content was not scanned",
                unscanned,
            )
        )
    return errors, notes


def gh_lines(*args):
    result = subprocess.run(
        ["gh", "api", "--paginate", *args],
        check=True,
        capture_output=True,
        text=True,
    )
    return [line for line in result.stdout.splitlines() if line.strip()]


MAX_COMMITS = 250
MAX_FILES = 3000


def check_limits(pr_commits, fetched_commits, pr_files, fetched_files):
    """Fail closed when the API cannot list every commit or file of the pull request."""
    errors = []
    if pr_commits > MAX_COMMITS:
        errors.append(
            f"The pull request has {pr_commits} commits. The API lists at most {MAX_COMMITS},"
            " so the guard cannot scan them all. Split the pull request."
        )
    elif fetched_commits != pr_commits:
        errors.append(f"The guard read {fetched_commits} of {pr_commits} commits. Run the check again.")
    if pr_files > MAX_FILES:
        errors.append(
            f"The pull request changes {pr_files} files. The API lists at most {MAX_FILES},"
            " so the guard cannot scan them all. Split the pull request."
        )
    elif fetched_files != pr_files:
        errors.append(f"The guard read {fetched_files} of {pr_files} files. Run the check again.")
    return errors


def make_fetch(repo, head_repo, head_sha, base_sha):
    """Return fetch(side, path) that reads raw file bytes through the API."""

    def fetch(side, path):
        owner_repo, sha = (head_repo, head_sha) if side == "head" else (repo, base_sha)
        quoted = urllib.parse.quote(path, safe="/")
        result = subprocess.run(
            [
                "gh", "api",
                "-H", "Accept: application/vnd.github.raw+json",
                f"repos/{owner_repo}/contents/{quoted}?ref={sha}",
            ],
            capture_output=True,
        )
        if result.returncode == 0:
            return result.stdout
        err = result.stderr.decode("utf-8", "replace")
        if "404" in err or "Not Found" in err:
            return None
        raise RuntimeError(f"Could not read {path} at {sha[:8]}: {err.strip()}")

    return fetch


def main():
    repo = os.environ["GITHUB_REPOSITORY"]
    pr = int(os.environ["PR_NUMBER"])
    base_ref = os.environ.get("BASE_REF", "")
    head_ref = os.environ.get("HEAD_REF", "")

    patterns_file = Path(__file__).resolve().parent.parent / "frozen-paths.txt"
    frozen = parse_patterns(patterns_file.read_text(encoding="utf-8"))

    entries = [
        json.loads(line)
        for line in gh_lines(
            f"repos/{repo}/pulls/{pr}/files",
            "--jq",
            ".[] | {filename, status, previous_filename, patch, changes} | @json",
        )
    ]
    # A rename also touches the old path.
    files = {e["filename"] for e in entries}
    files |= {e["previous_filename"] for e in entries if e.get("previous_filename")}
    commits = [
        json.loads(line)
        for line in gh_lines(
            f"repos/{repo}/pulls/{pr}/commits",
            "--jq",
            ".[] | {sha, message: .commit.message} | @json",
        )
    ]
    info = json.loads(
        gh_lines(
            f"repos/{repo}/pulls/{pr}",
            "--jq",
            "{title, body, commits, changed_files, head_sha: .head.sha,"
            " head_repo: .head.repo.full_name, base_sha: .base.sha} | @json",
        )[0]
    )
    labels = gh_lines(f"repos/{repo}/issues/{pr}/labels", "--jq", ".[].name")

    others = []
    if CONTRACT_LABEL in labels:
        numbers = gh_lines(
            f"repos/{repo}/issues?state=open&labels={CONTRACT_LABEL}&per_page=100",
            "--jq",
            ".[] | select(.pull_request) | .number",
        )
        others = [int(n) for n in numbers if int(n) != pr]

    errors = check(sorted(files), labels, base_ref, head_ref, frozen, others)
    fetch = make_fetch(repo, info.get("head_repo") or repo, info["head_sha"], info["base_sha"])
    scan_errors, notes = scan(
        commits, entries, head_ref, info.get("title") or "", info.get("body") or "", fetch
    )
    errors += scan_errors
    errors += check_limits(info["commits"], len(commits), info["changed_files"], len(entries))
    print(
        f"contract-guard: pull request #{pr}, {len(files)} files, {len(commits)} commits,"
        f" labels: {', '.join(labels) or 'none'}"
    )
    for note in notes:
        print("NOTE: " + note)
    if errors:
        for e in errors:
            print("FAIL: " + e)
        return 1
    print("PASS")
    return 0


if __name__ == "__main__":
    sys.exit(main())
