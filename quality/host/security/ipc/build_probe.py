#!/usr/bin/env python3
"""Build the shell-UID socket probe with the Android NDK.

Output: quality/host/security/ipc/bin/nj_sockprobe (static, arm64). The bin folder is git-ignored.
The NDK comes from ANDROID_NDK_HOME, ANDROID_NDK_ROOT, or the newest folder under <sdk>/ndk/,
where <sdk> is ANDROID_HOME, ANDROID_SDK_ROOT or the default SDK folder of this computer.

Usage: python build_probe.py [--abi arm64-v8a|x86_64] [--api 34]
Standard library only.
"""

from __future__ import annotations

import argparse
import os
import platform
import subprocess
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
SOURCE = HERE / "probe" / "nj_sockprobe.c"
BIN = HERE / "bin"
TARGETS = {"arm64-v8a": "aarch64-linux-android", "x86_64": "x86_64-linux-android"}
MIN_API = 34


class BuildError(RuntimeError):
    pass


def version_key(name: str) -> tuple:
    parts = []
    for piece in name.split("."):
        parts.append(int(piece) if piece.isdigit() else -1)
    return tuple(parts)


def sdk_candidates() -> list[Path]:
    found = []
    for key in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        if os.environ.get(key):
            found.append(Path(os.environ[key]))
    if os.name == "nt" and os.environ.get("LOCALAPPDATA"):
        found.append(Path(os.environ["LOCALAPPDATA"]) / "Android" / "Sdk")
    found.append(Path.home() / "Android" / "Sdk")
    found.append(Path.home() / "Library" / "Android" / "sdk")
    return found


def find_ndk() -> Path:
    for key in ("ANDROID_NDK_HOME", "ANDROID_NDK_ROOT"):
        value = os.environ.get(key)
        if value and Path(value).is_dir():
            return Path(value)
    for sdk in sdk_candidates():
        ndk_root = sdk / "ndk"
        if ndk_root.is_dir():
            versions = sorted((p for p in ndk_root.iterdir() if p.is_dir()), key=lambda p: version_key(p.name))
            if versions:
                return versions[-1]
    raise BuildError("Android NDK not found. Set ANDROID_NDK_HOME or install an NDK in the SDK.")


def host_tag() -> str:
    system = platform.system()
    if system == "Windows":
        return "windows-x86_64"
    if system == "Darwin":
        return "darwin-x86_64"
    if system == "Linux":
        return "linux-x86_64"
    raise BuildError(f"unsupported host system: {system}")


def clang_path(ndk: Path, abi: str, api: int) -> Path:
    bin_dir = ndk / "toolchains" / "llvm" / "prebuilt" / host_tag() / "bin"
    suffix = ".cmd" if os.name == "nt" else ""
    clang = bin_dir / f"{TARGETS[abi]}{api}-clang{suffix}"
    if not clang.is_file():
        raise BuildError(f"NDK compiler not found: {clang}")
    return clang


def build(abi: str, api: int) -> Path:
    if not SOURCE.is_file():
        raise BuildError(f"probe source missing: {SOURCE}")
    clang = clang_path(find_ndk(), abi, api)
    BIN.mkdir(exist_ok=True)
    out = BIN / ("nj_sockprobe" if abi == "arm64-v8a" else f"nj_sockprobe-{abi}")
    command = [str(clang), "-static", "-O2", "-Wall", "-Wextra", "-Werror", "-o", str(out), str(SOURCE)]
    try:
        result = subprocess.run(command, capture_output=True, text=True, timeout=300, check=False)
    except (OSError, subprocess.TimeoutExpired) as error:
        raise BuildError(f"compiler could not run: {error}") from error
    if result.returncode != 0:
        raise BuildError(f"compile failed:\n{result.stdout}{result.stderr}")
    return out


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description="Build the shell-UID socket probe.")
    parser.add_argument("--abi", choices=sorted(TARGETS), default="arm64-v8a")
    parser.add_argument("--api", type=int, default=MIN_API)
    args = parser.parse_args(argv)
    if args.api < MIN_API:
        parser.error(f"--api must be {MIN_API} or more (the app minimum)")
    try:
        print(build(args.abi, args.api))
    except BuildError as error:
        print(error, file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
