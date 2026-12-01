#!/usr/bin/env python3
"""Build NightJar Mast: the Rust root bridge and the Android app, in one command.

Usage, from the repository root:

    python build.py                     debug APK (app/build/outputs/apk/debug/)
    python build.py --release           release APK (needs the signing settings)
    python build.py --test              also run the JVM unit tests and the bridge tests
    python build.py --abis arm64-v8a,x86_64
    python build.py --jobs 4            limit Gradle workers and cargo jobs to 4
    python build.py --low-memory        for machines with 8-16 GB of RAM: one Gradle worker,
                                        a 2 GB Gradle heap and two cargo jobs

Gradle builds the bridge itself (task :bridge:buildBridgeBinaries runs cargo for each ABI), so
this script only checks the tools, fetches the Rust crates once (the Gradle build runs cargo
offline), and starts Gradle with the chosen limits.

Needs: JDK 17 or later, the Android SDK with an NDK, and rustup (the toolchain and the Android
targets in bridge/rust-toolchain.toml are installed on first use). The bridge tests (--test) use
Linux sockets, so they run on a Linux host only; on other hosts the script says that they did not
run. Standard library only.
"""

from __future__ import annotations

import argparse
import os
import shutil
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent
BRIDGE = ROOT / "bridge"
ABIS = ("arm64-v8a", "x86_64")
LOW_MEMORY_HEAP = "-Xmx2g -XX:MaxMetaspaceSize=768m -XX:+UseSerialGC -Dfile.encoding=UTF-8"


class BuildError(Exception):
    """A missing tool or a failed step. The message says what to do."""


def run(cmd: list[str], cwd: Path, env: dict[str, str]) -> None:
    print("+ " + " ".join(cmd), flush=True)
    result = subprocess.run(cmd, cwd=cwd, env=env)
    if result.returncode != 0:
        raise BuildError(f"'{' '.join(cmd)}' failed with exit code {result.returncode}.")


def sdk_dir(env: dict[str, str]) -> Path | None:
    for key in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        value = env.get(key)
        if value and Path(value).is_dir():
            return Path(value)
    local = ROOT / "local.properties"
    if local.is_file():
        for line in local.read_text(encoding="utf-8").splitlines():
            if line.strip().startswith("sdk.dir="):
                path = Path(line.split("=", 1)[1].strip().replace("\\:", ":").replace("\\\\", "\\"))
                if path.is_dir():
                    return path
    # The default folder of the Android Studio SDK manager on each OS.
    home = Path.home()
    defaults = {
        "win32": Path(env.get("LOCALAPPDATA", home / "AppData" / "Local")) / "Android" / "Sdk",
        "darwin": home / "Library" / "Android" / "sdk",
    }
    default = defaults.get(sys.platform, home / "Android" / "Sdk")
    return default if default.is_dir() else None


def check_tools(env: dict[str, str]) -> None:
    java_home = env.get("JAVA_HOME")
    java = shutil.which("java", path=str(Path(java_home) / "bin")) if java_home else shutil.which("java", path=env.get("PATH"))
    if java is None:
        raise BuildError("No JDK found. Install JDK 17 or later and set JAVA_HOME, or put java on PATH.")
    sdk = sdk_dir(env)
    if sdk is None:
        raise BuildError("No Android SDK found. Set ANDROID_HOME, or write sdk.dir=<path> in local.properties.")
    # Gradle and the bridge task find the SDK (and its NDK) through ANDROID_HOME.
    env.setdefault("ANDROID_HOME", str(sdk))
    has_ndk = any(env.get(k) and Path(env[k]).is_dir() for k in ("ANDROID_NDK_HOME", "ANDROID_NDK_ROOT"))
    if not has_ndk and not any((sdk / "ndk").glob("*/source.properties")):
        raise BuildError("No Android NDK found. Install one with the SDK manager (ndk;<version>) or set ANDROID_NDK_HOME.")
    for tool in ("rustup", "cargo"):
        if shutil.which(tool, path=env.get("PATH")) is None:
            raise BuildError(f"'{tool}' is not on PATH. Install Rust with rustup: https://rustup.rs")


def prepare_bridge(env: dict[str, str]) -> None:
    # In the bridge folder rustup reads rust-toolchain.toml; "show" installs the pinned toolchain,
    # components and Android targets when they are missing.
    run(["rustup", "show", "active-toolchain"], BRIDGE, env)
    run(["cargo", "fetch", "--locked"], BRIDGE, env)


def gradle_command(args: argparse.Namespace) -> list[str]:
    wrapper = ROOT / ("gradlew.bat" if os.name == "nt" else "gradlew")
    tasks = [":app:assembleRelease" if args.release else ":app:assembleDebug"]
    if args.test:
        tasks.append("testDebugUnitTest")
    cmd = [str(wrapper), *tasks, f"-Pnightjar.bridge.abis={args.abis}", "--stacktrace"]
    if args.low_memory:
        cmd += ["--max-workers=1", f"-Dorg.gradle.jvmargs={LOW_MEMORY_HEAP}", "-Dkotlin.daemon.jvmargs=-Xmx1g"]
    elif args.jobs:
        cmd.append(f"--max-workers={args.jobs}")
    return cmd


def parse(argv: list[str]) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="Build the NightJar Mast bridge and app.")
    parser.add_argument("--release", action="store_true", help="build the release APK instead of the debug APK")
    parser.add_argument("--test", action="store_true", help="also run the JVM unit tests and cargo test")
    parser.add_argument("--abis", default="arm64-v8a", help="comma list of ABIs: arm64-v8a, x86_64")
    parser.add_argument("--jobs", type=int, help="maximum Gradle workers and cargo jobs")
    parser.add_argument("--low-memory", action="store_true", help="one Gradle worker, 2 GB heap, two cargo jobs")
    args = parser.parse_args(argv)
    unknown = [abi for abi in args.abis.split(",") if abi not in ABIS]
    if unknown:
        parser.error(f"unknown ABI {', '.join(unknown)}; allowed: {', '.join(ABIS)}")
    if args.jobs is not None and args.jobs < 1:
        parser.error("--jobs must be 1 or more")
    return args


def main(argv: list[str]) -> int:
    args = parse(argv)
    env = dict(os.environ)
    jobs = 2 if args.low_memory else args.jobs
    if jobs:
        env["CARGO_BUILD_JOBS"] = str(jobs)
    try:
        check_tools(env)
        prepare_bridge(env)
        run(gradle_command(args), ROOT, env)
        if args.test:
            if sys.platform.startswith("linux"):
                run(["cargo", "test", "--workspace", "--locked", "--offline"], BRIDGE, env)
            else:
                print("build.py: the bridge tests did not run: they need a Linux host (for example CI or WSL).")
    except BuildError as error:
        print(f"build.py: {error}", file=sys.stderr)
        return 1
    except KeyboardInterrupt:
        return 130
    variant = "release" if args.release else "debug"
    print(f"Done. APK folder: {ROOT / 'app' / 'build' / 'outputs' / 'apk' / variant}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
