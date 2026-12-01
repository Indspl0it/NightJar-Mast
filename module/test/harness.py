"""Test harness for the boot module scripts.

It runs the real scripts with a POSIX shell on the host. The root manager functions (ui_print,
abort, set_perm) are replaced by small shell functions that record what they were asked to do.
Nothing here touches a device or any path outside the test's temporary folder.
"""

from __future__ import annotations

import hashlib
import os
import shutil
import subprocess
from dataclasses import dataclass
from pathlib import Path

MODULE_DIR = Path(__file__).resolve().parent.parent
SCRIPTS = ("customize.sh", "service.sh", "post-fs-data.sh")
BRIDGE = "nightjar-mast-bridge"

# The root manager functions, as the installer environment provides them.
PRELUDE = """
ui_print() { echo "$1"; }
abort() { echo "$1"; exit 1; }
set_perm() { echo "$1 $2 $3 $4" >> "$NJ_PERMS"; }
"""


def shell() -> str:
    found = shutil.which("sh") or shutil.which("bash")
    if not found:
        raise RuntimeError("A POSIX shell is needed to run the module scripts.")
    return found


def sha256(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def write_lf(path: Path, text: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with open(path, "w", encoding="utf-8", newline="\n") as f:
        f.write(text)


def copy_script(name: str, target: Path) -> None:
    text = (MODULE_DIR / name).read_text(encoding="utf-8").replace("\r\n", "\n")
    write_lf(target / name, text)


def write_sums(modpath: Path) -> None:
    lines = []
    for f in sorted(p for p in modpath.rglob("*") if p.is_file() and p.name != "SHA256SUMS"):
        lines.append(f"{sha256(f)}  {f.relative_to(modpath).as_posix()}\n")
    write_lf(modpath / "SHA256SUMS", "".join(lines))


def stage(root: Path, abis: tuple[str, ...] = ("arm64-v8a",), libs: dict[str, str] | None = None) -> Path:
    """A module tree like the packaged zip, with a fake bridge per ABI and a SHA256SUMS file."""
    modpath = root / "modpath"
    for name in SCRIPTS:
        copy_script(name, modpath)
    for abi in abis:
        binary = modpath / "bin" / abi / BRIDGE
        binary.parent.mkdir(parents=True, exist_ok=True)
        binary.write_bytes(f"fake bridge for {abi}".encode())
    for name, text in (libs or {}).items():
        write_lf(modpath / "lib" / name, text)
    write_sums(modpath)
    return modpath


@dataclass
class Run:
    code: int
    output: str
    perms: list[str]


def run_customize(modpath: Path, arch: str, data_dir: Path) -> Run:
    perms = modpath.parent / "perms.txt"
    perms.write_text("")
    script = PRELUDE + '. "$MODPATH/customize.sh"\n'
    env = dict(os.environ, MODPATH=str(modpath), ARCH=arch, NJ_DATA_DIR=str(data_dir), NJ_PERMS=str(perms))
    proc = subprocess.run([shell(), "-c", script], env=env, capture_output=True, text=True, timeout=60)
    return Run(proc.returncode, proc.stdout + proc.stderr, perms.read_text().splitlines())


def run_stage_script(modpath: Path, name: str, data_dir: Path, trace: Path) -> Run:
    env = dict(os.environ, NJ_DATA_DIR=str(data_dir), NJ_TRACE=str(trace))
    proc = subprocess.run(
        [shell(), (modpath / name).as_posix()], env=env, capture_output=True, text=True, timeout=60,
    )
    return Run(proc.returncode, proc.stdout + proc.stderr, [])
