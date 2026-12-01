"""Tests for the boot module installer, stage scripts and packaging.

Run from the repository root:  python -m pytest module/test
The Gradle packaging test runs only when NJ_GRADLE=1, because it starts a Gradle build.
"""

from __future__ import annotations

import os
import subprocess
import sys
import time
import zipfile
from pathlib import Path

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parent))

import harness  # noqa: E402

TRACE_LIB = 'echo "{name}" >> "$NJ_TRACE"\n'
SUPERVISOR_LIB = 'nj_bridge_supervise() { echo "supervise $1" >> "$NJ_TRACE"; }\n'


def wait_for_lines(trace: Path, count: int) -> list[str]:
    # The service starts the supervisor in the background, so its line can come a little later.
    deadline = time.time() + 10
    lines: list[str] = []
    while time.time() < deadline:
        lines = trace.read_text().splitlines() if trace.exists() else []
        if len(lines) >= count:
            break
        time.sleep(0.05)
    return lines


def test_install_copies_the_bridge_for_the_device_abi(tmp_path: Path) -> None:
    modpath = harness.stage(tmp_path, abis=("arm64-v8a", "x86_64"))
    data = tmp_path / "data"
    expected = harness.sha256(modpath / "bin" / "arm64-v8a" / harness.BRIDGE)

    run = harness.run_customize(modpath, "arm64", data)

    assert run.code == 0, run.output
    installed = data / "bin" / harness.BRIDGE
    assert harness.sha256(installed) == expected
    assert f"{data}/bin/{harness.BRIDGE} 0 0 0700" in run.perms
    assert f"{data}/bin 0 0 0700" in run.perms
    assert not (modpath / "bin").exists(), "the copies inside the module are removed"
    assert not (data / "bin" / f"{harness.BRIDGE}.partial").exists()


def test_install_picks_x86_64_on_an_x64_device(tmp_path: Path) -> None:
    modpath = harness.stage(tmp_path, abis=("arm64-v8a", "x86_64"))
    data = tmp_path / "data"
    expected = harness.sha256(modpath / "bin" / "x86_64" / harness.BRIDGE)

    run = harness.run_customize(modpath, "x64", data)

    assert run.code == 0, run.output
    assert harness.sha256(data / "bin" / harness.BRIDGE) == expected


def test_an_install_clears_a_stale_disable_flag_and_the_old_bridge_file(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch,
) -> None:
    modpath = harness.stage(tmp_path)
    data = tmp_path / "data"
    installed = tmp_path / "modules" / "nightjar_mast"
    installed.mkdir(parents=True)
    (installed / "disable").write_text("")
    (installed / "remove").write_text("")
    (modpath / "disable").write_text("")
    (data / "bin").mkdir(parents=True)
    (data / "bin" / "nightjar-bridge").write_text("old")
    monkeypatch.setenv("NJ_MODULES_DIR", str(tmp_path / "modules"))

    run = harness.run_customize(modpath, "arm64", data)

    assert run.code == 0, run.output
    for flag in ("disable", "remove"):
        assert not (installed / flag).exists(), flag
    assert not (modpath / "disable").exists()
    assert not (data / "bin" / "nightjar-bridge").exists()
    assert (data / "bin" / harness.BRIDGE).exists()


def test_a_checksum_mismatch_stops_the_install(tmp_path: Path) -> None:
    modpath = harness.stage(tmp_path)
    (modpath / "bin" / "arm64-v8a" / harness.BRIDGE).write_bytes(b"changed after packaging")
    data = tmp_path / "data"

    run = harness.run_customize(modpath, "arm64", data)

    assert run.code != 0
    assert "checksum does not match" in run.output
    assert not (data / "bin" / harness.BRIDGE).exists()
    assert not (data / "bin" / f"{harness.BRIDGE}.partial").exists()


def test_a_missing_checksum_entry_stops_the_install(tmp_path: Path) -> None:
    modpath = harness.stage(tmp_path)
    harness.write_lf(modpath / "SHA256SUMS", "")

    run = harness.run_customize(modpath, "arm64", tmp_path / "data")

    assert run.code != 0
    assert "SHA256SUMS has no entry" in run.output


def test_an_unsupported_abi_stops_the_install(tmp_path: Path) -> None:
    modpath = harness.stage(tmp_path)

    run = harness.run_customize(modpath, "arm", tmp_path / "data")

    assert run.code != 0
    assert "arm64-v8a and x86_64 only" in run.output
    assert not (tmp_path / "data" / "bin").exists()


def test_service_loads_lib_helpers_by_glob_in_name_order(tmp_path: Path) -> None:
    libs = {
        "b-second.sh": TRACE_LIB.format(name="b-second"),
        "a-first.sh": TRACE_LIB.format(name="a-first"),
        "pfd-early.sh": TRACE_LIB.format(name="pfd-early"),
        "z-supervisor.sh": SUPERVISOR_LIB,
        "notes.txt": TRACE_LIB.format(name="not-a-helper"),
    }
    modpath = harness.stage(tmp_path, libs=libs)
    trace = tmp_path / "trace.txt"
    data = tmp_path / "data"

    run = harness.run_stage_script(modpath, "service.sh", data, trace)

    assert run.code == 0, run.output
    lines = wait_for_lines(trace, 3)
    assert lines[:2] == ["a-first", "b-second"]
    assert lines[2] == f"supervise {data}/bin/{harness.BRIDGE}"
    assert "pfd-early" not in lines and "not-a-helper" not in lines


def test_service_without_helpers_does_nothing(tmp_path: Path) -> None:
    modpath = harness.stage(tmp_path)
    trace = tmp_path / "trace.txt"

    run = harness.run_stage_script(modpath, "service.sh", tmp_path / "data", trace)

    assert run.code == 0, run.output
    assert not trace.exists()


def test_post_fs_data_loads_only_pfd_helpers(tmp_path: Path) -> None:
    libs = {
        "pfd-b.sh": TRACE_LIB.format(name="pfd-b"),
        "pfd-a.sh": TRACE_LIB.format(name="pfd-a"),
        "bridge.sh": TRACE_LIB.format(name="bridge"),
    }
    modpath = harness.stage(tmp_path, libs=libs)
    trace = tmp_path / "trace.txt"

    run = harness.run_stage_script(modpath, "post-fs-data.sh", tmp_path / "data", trace)

    assert run.code == 0, run.output
    assert trace.read_text().splitlines() == ["pfd-a", "pfd-b"]


def test_module_prop_template_has_the_id_and_version_placeholders() -> None:
    text = (harness.MODULE_DIR / "module.prop.in").read_text(encoding="utf-8")
    fields = dict(line.split("=", 1) for line in text.splitlines() if "=" in line)
    assert fields["id"] == "nightjar_mast"
    assert fields["version"] == "@VERSION_NAME@"
    assert fields["versionCode"] == "@VERSION_CODE@"


@pytest.mark.skipif(os.environ.get("NJ_GRADLE") != "1", reason="set NJ_GRADLE=1 to run the Gradle packaging test")
def test_gradle_zip_holds_every_file_with_matching_checksums(tmp_path: Path) -> None:
    repo = harness.MODULE_DIR.parent
    bridge = tmp_path / "bridge"
    for abi in ("arm64-v8a", "x86_64"):
        (bridge / abi).mkdir(parents=True)
        (bridge / abi / "libnjbridge.so").write_bytes(f"fake {abi}".encode())
    # On Windows a bare "bash" can resolve to WSL, which has no Java; the batch wrapper avoids it.
    gradlew = [str(repo / "gradlew.bat")] if os.name == "nt" else ["sh", "./gradlew"]
    subprocess.run(
        [*gradlew, "--no-daemon", "-q", ":module:zip",
         f"-Pnightjar.module.bridgeDir={bridge.as_posix()}", "-Pnightjar.versionName=9.8.7", "-Pnightjar.versionCode=42"],
        cwd=repo, check=True, timeout=900,
    )
    out = harness.MODULE_DIR / "build" / "module" / "out"
    archive = out / "nightjar-mast-module.zip"
    assert (out / "nightjar-mast-module.zip.sha256").read_text().strip() == harness.sha256(archive)

    with zipfile.ZipFile(archive) as z:
        names = set(z.namelist())
        for name in ("module.prop", "customize.sh", "service.sh", "post-fs-data.sh", "SHA256SUMS",
                     "META-INF/com/google/android/update-binary", "META-INF/com/google/android/updater-script",
                     "bin/arm64-v8a/nightjar-mast-bridge", "bin/x86_64/nightjar-mast-bridge"):
            assert name in names, name
        prop = z.read("module.prop").decode()
        assert "id=nightjar_mast" in prop and "version=9.8.7" in prop and "versionCode=42" in prop
        for script in ("customize.sh", "service.sh", "post-fs-data.sh"):
            assert b"\r" not in z.read(script), f"{script} has LF line ends"
        import hashlib
        sums = dict(reversed(line.split("  ", 1)) for line in z.read("SHA256SUMS").decode().splitlines())
        for path, digest in sums.items():
            assert hashlib.sha256(z.read(path)).hexdigest() == digest, path
        listed = {n for n in names if not n.endswith("/") and n != "SHA256SUMS"}
        assert set(sums) == listed
