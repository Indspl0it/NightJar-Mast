#!/usr/bin/env python3
"""Reproducible-build check: build the unsigned release APKs twice from clean copies and compare.

Each run starts from a fresh export of one commit (git archive), in its own directory, with its
own Gradle user home, so no cache, daemon or build output is shared. The two runs also differ on
purpose in what a reproducible build must ignore: the source path, the time zone, the locale and
the umask. Both runs use the same SOURCE_DATE_EPOCH, taken from the commit time.

The APK sets of both runs must match by name and by bytes. When an APK differs, the report says
why: diffoscope output when diffoscope is installed, else a ZIP entry comparison (entries only in
one APK, entries whose content differs, and entries whose ZIP metadata differs).

Usage:
    python quality/host/repro/run.py [--ref REF] [--task TASK] [--docker IMAGE] [--work DIR]
                                     [--out DIR] [--timeout-min N]

Exit codes: 0 identical, 1 the APKs differ, 2 the check could not run (setup, build or input).
The report is written to <out>/report.txt and <out>/report.json. Standard library only.
Work directories are kept for inspection. They are under <work>, which is git-ignored.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import platform
import shutil
import subprocess
import sys
import tarfile
import time
import zipfile
from dataclasses import dataclass, field
from pathlib import Path
from typing import Sequence

HERE = Path(__file__).resolve().parent
DEFAULT_TASK = ":app:assembleRelease"
DEFAULT_TIMEOUT_MIN = 80
APK_DIR_MARKER = "/outputs/apk/"
# Bounds for the report, so a broken build cannot produce a report of unbounded size.
MAX_LISTED_ENTRIES = 200
MAX_DIFFOSCOPE_BYTES = 2 * 1024 * 1024

EXIT_SAME = 0
EXIT_DIFFERENT = 1
EXIT_ERROR = 2


class ReproError(RuntimeError):
    """The check could not run. The message says which step failed."""


@dataclass(frozen=True)
class RunVariant:
    """What changes between the two builds. A reproducible build ignores all of it."""

    name: str
    tz: str
    lang: str
    umask: int


VARIANTS = (
    RunVariant(name="run-a", tz="UTC", lang="C.UTF-8", umask=0o022),
    RunVariant(name="run-b-other-path", tz="Pacific/Kiritimati", lang="en_IN.UTF-8", umask=0o002),
)


@dataclass
class ApkDiff:
    """Why one APK differs between the runs."""

    name: str
    sha_a: str
    sha_b: str
    only_in_a: list[str] = field(default_factory=list)
    only_in_b: list[str] = field(default_factory=list)
    content_differs: list[str] = field(default_factory=list)
    metadata_differs: list[str] = field(default_factory=list)
    order_differs: bool = False
    zip_error: str | None = None
    diffoscope: str | None = None


@dataclass
class Report:
    commit: str
    epoch: int
    task: str
    mode: str
    started: str
    result: str = "error"
    detail: str = ""
    apks_a: dict[str, str] = field(default_factory=dict)
    apks_b: dict[str, str] = field(default_factory=dict)
    only_in_a: list[str] = field(default_factory=list)
    only_in_b: list[str] = field(default_factory=list)
    differing: list[ApkDiff] = field(default_factory=list)
    run_seconds: dict[str, float] = field(default_factory=dict)


# ---------------------------------------------------------------- git and source export


def git(repo: Path, *args: str) -> str:
    try:
        result = subprocess.run(
            ["git", "-C", str(repo), *args], capture_output=True, text=True, check=False, timeout=120
        )
    except (OSError, subprocess.TimeoutExpired) as error:
        raise ReproError(f"git {' '.join(args)} could not run: {error}") from error
    if result.returncode != 0:
        raise ReproError(f"git {' '.join(args)} failed: {result.stderr.strip()}")
    return result.stdout.strip()


def repo_root() -> Path:
    return Path(git(HERE, "rev-parse", "--show-toplevel"))


def resolve_commit(repo: Path, ref: str) -> tuple[str, int]:
    """Full commit hash and its commit time (seconds since 1970, UTC) for a ref."""
    commit = git(repo, "rev-parse", "--verify", f"{ref}^{{commit}}")
    epoch_text = git(repo, "show", "-s", "--format=%ct", commit)
    try:
        epoch = int(epoch_text)
    except ValueError as error:
        raise ReproError(f"commit time of {commit} is not a number: {epoch_text!r}") from error
    if epoch <= 0:
        raise ReproError(f"commit time of {commit} is not usable: {epoch}")
    return commit, epoch


def export_source(repo: Path, commit: str, target: Path) -> None:
    """Write the files of one commit into an empty directory. Untracked files never come along."""
    if target.exists():
        raise ReproError(f"work directory already exists, refusing to reuse it: {target}")
    target.mkdir(parents=True)
    archive = target.with_name(target.name + ".tar")
    if archive.exists():
        raise ReproError(f"archive path already exists: {archive}")
    git(repo, "archive", "--format=tar", f"--output={archive}", commit)
    with tarfile.open(archive) as tar:
        safe_extract(tar, target)
    archive.unlink()
    # Git LFS pointers are not real files. A build from pointers would compare the wrong thing.
    lfs = git(repo, "lfs", "ls-files", "--name-only", commit) if has_git_lfs(repo) else ""
    for name in filter(None, lfs.splitlines()):
        source = repo / name
        if source.is_file():
            destination = target / name
            destination.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(source, destination)


def has_git_lfs(repo: Path) -> bool:
    try:
        git(repo, "lfs", "version")
    except ReproError:
        return False
    return True


def safe_extract(tar: tarfile.TarFile, target: Path) -> None:
    """Extract only members that stay inside the target directory."""
    root = target.resolve()
    for member in tar.getmembers():
        destination = (root / member.name).resolve()
        if destination != root and root not in destination.parents:
            raise ReproError(f"archive member leaves the work directory: {member.name}")
        if member.issym() or member.islnk():
            link = (destination.parent / member.linkname).resolve()
            if link != root and root not in link.parents:
                raise ReproError(f"archive link leaves the work directory: {member.name}")
    if sys.version_info >= (3, 12):
        tar.extractall(target, filter="tar")
    else:
        tar.extractall(target)


# ---------------------------------------------------------------- building


def gradle_command(source: Path, task: str) -> list[str]:
    wrapper = source / ("gradlew.bat" if os.name == "nt" else "gradlew")
    if not wrapper.is_file():
        raise ReproError(f"no Gradle wrapper in the exported source: {wrapper}")
    if os.name != "nt":
        wrapper.chmod(wrapper.stat().st_mode | 0o111)
    return [
        str(wrapper),
        "--no-daemon",
        "--no-build-cache",
        "--no-configuration-cache",
        "--stacktrace",
        task,
    ]


def run_env(variant: RunVariant, epoch: int, gradle_home: Path) -> dict[str, str]:
    env = dict(os.environ)
    env.update(
        {
            "SOURCE_DATE_EPOCH": str(epoch),
            "TZ": variant.tz,
            "LANG": variant.lang,
            "LC_ALL": variant.lang,
            "GRADLE_USER_HOME": str(gradle_home),
        }
    )
    # A signing setup on the host must not sign one run: the check compares unsigned APKs.
    for key in list(env):
        if key.startswith("NJ_SIGNING") or key.startswith("ORG_GRADLE_PROJECT_signing"):
            del env[key]
    return env


def build(
    source: Path, variant: RunVariant, epoch: int, task: str, docker: str | None, timeout_s: float, log: Path
) -> float:
    """Run one clean build. Return its duration in seconds. A failed build raises ReproError."""
    gradle_home = source.parent / (source.name + "-gradle-home")
    if gradle_home.exists():
        raise ReproError(f"Gradle home already exists, refusing to reuse it: {gradle_home}")
    gradle_home.mkdir(parents=True)
    env = run_env(variant, epoch, gradle_home)
    if docker:
        command = docker_command(docker, source, gradle_home, variant, epoch, task)
    else:
        command = gradle_command(source, task)
    started = time.monotonic()
    old_umask = os.umask(variant.umask)
    try:
        with open(log, "w", encoding="utf-8", errors="replace") as sink:
            result = subprocess.run(
                command, cwd=source, env=env, stdout=sink, stderr=subprocess.STDOUT, timeout=timeout_s, check=False
            )
    except subprocess.TimeoutExpired as error:
        raise ReproError(f"{variant.name}: build timed out after {timeout_s:.0f} s. Log: {log}") from error
    except OSError as error:
        raise ReproError(f"{variant.name}: build could not start: {error}") from error
    finally:
        os.umask(old_umask)
    if result.returncode != 0:
        raise ReproError(f"{variant.name}: build failed with exit code {result.returncode}. Log: {log}")
    return time.monotonic() - started


def docker_command(
    image: str, source: Path, gradle_home: Path, variant: RunVariant, epoch: int, task: str
) -> list[str]:
    """One throw-away container per run. Each container sees only its own source copy and cache."""
    if shutil.which("docker") is None:
        raise ReproError("--docker was given, but docker is not on PATH")
    inner = " ".join(
        [
            f"umask {variant.umask:03o} &&",
            "chmod +x ./gradlew &&",
            "./gradlew --no-daemon --no-build-cache --no-configuration-cache --stacktrace",
            task,
        ]
    )
    workdir = f"/src/{variant.name}"
    return [
        "docker", "run", "--rm", "--network", "host",
        "-v", f"{source}:{workdir}",
        "-v", f"{gradle_home}:/gradle-home",
        "-w", workdir,
        "-e", f"SOURCE_DATE_EPOCH={epoch}",
        "-e", f"TZ={variant.tz}",
        "-e", f"LANG={variant.lang}",
        "-e", f"LC_ALL={variant.lang}",
        "-e", "GRADLE_USER_HOME=/gradle-home",
        image, "sh", "-c", inner,
    ]


# ---------------------------------------------------------------- comparing


def collect_apks(source: Path) -> dict[str, Path]:
    """APK files under */build/outputs/apk/, keyed by their path relative to the source root."""
    found: dict[str, Path] = {}
    for path in sorted(source.rglob("*.apk")):
        rel = path.relative_to(source).as_posix()
        if APK_DIR_MARKER in "/" + rel and path.is_file():
            found[rel] = path
    return found


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with open(path, "rb") as handle:
        for block in iter(lambda: handle.read(1 << 20), b""):
            digest.update(block)
    return digest.hexdigest()


def zip_entry_diff(name: str, a: Path, b: Path) -> ApkDiff:
    """Compare two APKs entry by entry. Content is compared by SHA-256, not by CRC alone."""
    diff = ApkDiff(name=name, sha_a=sha256(a), sha_b=sha256(b))
    try:
        with zipfile.ZipFile(a) as za, zipfile.ZipFile(b) as zb:
            infos_a = {info.filename: info for info in za.infolist()}
            infos_b = {info.filename: info for info in zb.infolist()}
            diff.only_in_a = sorted(set(infos_a) - set(infos_b))
            diff.only_in_b = sorted(set(infos_b) - set(infos_a))
            shared = [n for n in infos_a if n in infos_b]
            diff.order_differs = shared != [n for n in infos_b if n in infos_a]
            for entry in shared:
                ia, ib = infos_a[entry], infos_b[entry]
                if entry_hash(za, ia) != entry_hash(zb, ib):
                    diff.content_differs.append(entry)
                elif zip_metadata(ia) != zip_metadata(ib):
                    diff.metadata_differs.append(entry)
    except (zipfile.BadZipFile, OSError, RuntimeError) as error:
        diff.zip_error = f"{type(error).__name__}: {error}"
    return diff


def entry_hash(archive: zipfile.ZipFile, info: zipfile.ZipInfo) -> str:
    digest = hashlib.sha256()
    with archive.open(info) as handle:
        for block in iter(lambda: handle.read(1 << 20), b""):
            digest.update(block)
    return digest.hexdigest()


def zip_metadata(info: zipfile.ZipInfo) -> tuple:
    return (
        info.date_time,
        info.compress_type,
        info.external_attr,
        info.create_system,
        info.extra,
        info.comment,
        info.compress_size,
    )


def run_diffoscope(a: Path, b: Path, timeout_s: float) -> str | None:
    """diffoscope text output, or None when diffoscope is not installed. Output is bounded."""
    if shutil.which("diffoscope") is None:
        return None
    try:
        result = subprocess.run(
            ["diffoscope", "--text", "-", str(a), str(b)],
            capture_output=True,
            text=True,
            errors="replace",
            timeout=timeout_s,
            check=False,
        )
    except subprocess.TimeoutExpired:
        return f"diffoscope timed out after {timeout_s:.0f} s"
    except OSError as error:
        return f"diffoscope could not run: {error}"
    text = result.stdout or result.stderr
    if len(text) > MAX_DIFFOSCOPE_BYTES:
        text = text[:MAX_DIFFOSCOPE_BYTES] + f"\n[cut: diffoscope output longer than {MAX_DIFFOSCOPE_BYTES} bytes]"
    return text


def compare(apks_a: dict[str, Path], apks_b: dict[str, Path], report: Report, diffoscope_timeout_s: float) -> None:
    """Fill the comparison part of the report. No APK at all is an error, never a pass."""
    report.apks_a = {name: sha256(path) for name, path in apks_a.items()}
    report.apks_b = {name: sha256(path) for name, path in apks_b.items()}
    if not apks_a or not apks_b:
        report.result = "error"
        report.detail = "a build produced no APK under build/outputs/apk/"
        return
    report.only_in_a = sorted(set(apks_a) - set(apks_b))
    report.only_in_b = sorted(set(apks_b) - set(apks_a))
    for name in sorted(set(apks_a) & set(apks_b)):
        if report.apks_a[name] == report.apks_b[name]:
            continue
        diff = zip_entry_diff(name, apks_a[name], apks_b[name])
        diff.diffoscope = run_diffoscope(apks_a[name], apks_b[name], diffoscope_timeout_s)
        report.differing.append(diff)
    if report.only_in_a or report.only_in_b or report.differing:
        report.result = "different"
        report.detail = f"{len(report.differing)} APK(s) differ, APK sets match: {not (report.only_in_a or report.only_in_b)}"
    else:
        report.result = "identical"
        report.detail = f"{len(apks_a)} APK file(s) are byte-identical in both runs"


# ---------------------------------------------------------------- report


def cut(items: list[str]) -> list[str]:
    if len(items) <= MAX_LISTED_ENTRIES:
        return items
    return items[:MAX_LISTED_ENTRIES] + [f"... and {len(items) - MAX_LISTED_ENTRIES} more"]


def write_report(report: Report, out: Path) -> None:
    out.mkdir(parents=True, exist_ok=True)
    data = {
        "commit": report.commit,
        "source_date_epoch": report.epoch,
        "task": report.task,
        "mode": report.mode,
        "started": report.started,
        "result": report.result,
        "detail": report.detail,
        "run_seconds": report.run_seconds,
        "apks_a": report.apks_a,
        "apks_b": report.apks_b,
        "only_in_a": report.only_in_a,
        "only_in_b": report.only_in_b,
        "differing": [
            {
                "name": d.name,
                "sha256_a": d.sha_a,
                "sha256_b": d.sha_b,
                "only_in_a": cut(d.only_in_a),
                "only_in_b": cut(d.only_in_b),
                "content_differs": cut(d.content_differs),
                "metadata_differs": cut(d.metadata_differs),
                "order_differs": d.order_differs,
                "zip_error": d.zip_error,
                "diffoscope_available": d.diffoscope is not None,
            }
            for d in report.differing
        ],
    }
    (out / "report.json").write_text(json.dumps(data, indent=2) + "\n", encoding="utf-8")
    lines = [
        f"Reproducible build check: {report.result.upper()}",
        f"Commit: {report.commit}",
        f"SOURCE_DATE_EPOCH: {report.epoch}",
        f"Task: {report.task}  Mode: {report.mode}  Started: {report.started}",
        f"Detail: {report.detail}",
        "",
    ]
    for name, digest in sorted(report.apks_a.items()):
        other = report.apks_b.get(name, "missing")
        mark = "same" if other == digest else "DIFFERENT"
        lines.append(f"{mark:9}  {name}\n           a {digest}\n           b {other}")
    for name in report.only_in_b:
        lines.append(f"ONLY IN B  {name}")
    for d in report.differing:
        lines.append("")
        lines.append(f"== {d.name}")
        if d.zip_error:
            lines.append(f"ZIP read error: {d.zip_error}")
        if d.order_differs:
            lines.append("Entry order differs.")
        for label, items in (
            ("Only in run A", d.only_in_a),
            ("Only in run B", d.only_in_b),
            ("Content differs", d.content_differs),
            ("ZIP metadata differs", d.metadata_differs),
        ):
            if items:
                lines.append(f"{label} ({len(items)}):")
                lines.extend(f"  {item}" for item in cut(items))
        if d.diffoscope is not None:
            safe = d.name.replace("/", "_")
            (out / f"diffoscope-{safe}.txt").write_text(d.diffoscope, encoding="utf-8")
            lines.append(f"diffoscope output: diffoscope-{safe}.txt")
        else:
            lines.append("diffoscope is not installed. The ZIP entry comparison above is the evidence.")
    (out / "report.txt").write_text("\n".join(lines) + "\n", encoding="utf-8")


# ---------------------------------------------------------------- main


def parse_args(argv: Sequence[str]) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--ref", default="HEAD", help="commit to build (default HEAD)")
    parser.add_argument("--task", default=DEFAULT_TASK, help=f"Gradle task (default {DEFAULT_TASK})")
    parser.add_argument("--docker", metavar="IMAGE", help="run each build in a new container of IMAGE")
    parser.add_argument("--work", type=Path, default=HERE / "work", help="parent of the run directories")
    parser.add_argument("--out", type=Path, default=HERE / "out", help="report directory")
    parser.add_argument(
        "--timeout-min", type=float, default=DEFAULT_TIMEOUT_MIN, help="time limit for each build, in minutes"
    )
    args = parser.parse_args(argv)
    if args.timeout_min <= 0:
        parser.error("--timeout-min must be more than 0")
    if not args.task.strip() or args.task.startswith("-"):
        parser.error("--task must name a Gradle task")
    return args


def main(argv: Sequence[str]) -> int:
    args = parse_args(argv)
    started = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
    mode = f"docker:{args.docker}" if args.docker else f"host:{platform.system()}"
    report = Report(commit="unknown", epoch=0, task=args.task, mode=mode, started=started)
    try:
        repo = repo_root()
        report.commit, report.epoch = resolve_commit(repo, args.ref)
        if git(repo, "status", "--porcelain"):
            print("Note: the working tree has changes. Only the committed files are built.", file=sys.stderr)
        stamp = time.strftime("%Y%m%d-%H%M%S", time.gmtime()) + f"-{report.commit[:12]}"
        base = args.work.resolve() / stamp
        args.out.mkdir(parents=True, exist_ok=True)
        results: list[dict[str, Path]] = []
        for variant in VARIANTS:
            source = base / variant.name / "src"
            print(f"{variant.name}: exporting {report.commit[:12]} to {source}", flush=True)
            export_source(repo, report.commit, source)
            print(f"{variant.name}: building {args.task} (TZ={variant.tz}, LANG={variant.lang})", flush=True)
            log = args.out / f"build-{variant.name}.log"
            seconds = build(source, variant, report.epoch, args.task, args.docker, args.timeout_min * 60, log)
            report.run_seconds[variant.name] = round(seconds, 1)
            results.append(collect_apks(source))
        compare(results[0], results[1], report, diffoscope_timeout_s=args.timeout_min * 60)
    except ReproError as error:
        report.result = "error"
        report.detail = str(error)
    write_report(report, args.out)
    print((args.out / "report.txt").read_text(encoding="utf-8"))
    return {"identical": EXIT_SAME, "different": EXIT_DIFFERENT}.get(report.result, EXIT_ERROR)


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
