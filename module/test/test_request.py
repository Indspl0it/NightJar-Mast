"""Tests for lib/request.sh, the request handler of the boot module.

Each test runs the real helper with a POSIX shell on the host. The data folder, the module
properties and the tools are fakes in the test's temporary folder. Nothing touches a device.
"""

from __future__ import annotations

import os
import subprocess
from pathlib import Path

import harness
import pytest


def setup_module_dir(tmp_path: Path, restore_exit: int | None = 0, modem: str = "restored") -> Path:
    mod = tmp_path / "mod"
    harness.copy_script("lib/request.sh", mod)
    harness.write_lf(mod / "module.prop", "id=nightjar_mast\nversion=1.2.3\n")
    if restore_exit is not None:
        harness.write_lf(
            mod / "lib" / "restore.sh",
            f"nj_restore_all() {{ NJ_RS_MODEM={modem}; echo restored > \"$NJ_DATA_DIR/restored\"; "
            f"return {restore_exit}; }}\n",
        )
    return mod


def run(
    tmp_path: Path,
    mod: Path,
    request: str | None,
    name: str = "7.req",
    extra_env: dict[str, str] | None = None,
) -> subprocess.CompletedProcess[str]:
    data = tmp_path / "data"
    requests = data / "requests"
    requests.mkdir(parents=True, exist_ok=True)
    if request is not None:
        harness.write_lf(requests / name, request)
    lib = (mod / "lib").as_posix()
    script = f'. "{lib}/request.sh"\nnj_request_run "{(requests / name).as_posix()}"\n'
    env = dict(
        os.environ,
        NJ_DATA_DIR=data.as_posix(),
        NJ_RQ_LIB=lib,
        NJ_RQ_IPTABLES=(tmp_path / "no-iptables").as_posix(),
        **(extra_env or {}),
    )
    return subprocess.run([harness.shell(), "-c", script], env=env, capture_output=True, text=True, timeout=60)


def report(tmp_path: Path, rid: str = "7") -> dict[str, str]:
    text = (tmp_path / "data" / "requests" / f"{rid}.report").read_text()
    return dict(line.split("=", 1) for line in text.splitlines())


def test_status_reports_the_module_state(tmp_path: Path) -> None:
    mod = setup_module_dir(tmp_path)
    (tmp_path / "data" / "overlay").mkdir(parents=True)
    (tmp_path / "data" / "overlay" / "enabled").write_text("")

    proc = run(tmp_path, mod, "version=1\nid=7\nop=status\n")

    assert proc.returncode == 0, proc.stderr
    assert report(tmp_path) == {
        "version": "1",
        "id": "7",
        "op": "status",
        "result": "ok",
        "detail": "none",
        "module_version": "1.2.3",
        "bridge": "missing",
        "firewall": "unknown",
        "overlay": "enabled",
        "provider": "unknown",
    }
    assert not (tmp_path / "data" / "requests" / "7.req").exists()


def test_restore_runs_the_restore_helper(tmp_path: Path) -> None:
    mod = setup_module_dir(tmp_path)

    proc = run(tmp_path, mod, "version=1\nid=7\nop=restore\n")

    assert proc.returncode == 0, proc.stderr
    assert report(tmp_path)["result"] == "ok"
    assert (tmp_path / "data" / "restored").exists()


def test_a_failed_restore_is_reported(tmp_path: Path) -> None:
    mod = setup_module_dir(tmp_path, restore_exit=1)

    run(tmp_path, mod, "version=1\nid=7\nop=restore\n")

    assert report(tmp_path)["result"] == "failed"


def test_a_busy_bridge_is_its_own_result(tmp_path: Path) -> None:
    mod = setup_module_dir(tmp_path, restore_exit=1, modem="busy")

    run(tmp_path, mod, "version=1\nid=7\nop=restore\n")

    got = report(tmp_path)
    assert got["result"] == "busy"
    assert got["modem"] == "busy"


def test_a_missing_restore_helper_is_reported(tmp_path: Path) -> None:
    mod = setup_module_dir(tmp_path, restore_exit=None)

    run(tmp_path, mod, "version=1\nid=7\nop=restore\n")

    assert report(tmp_path)["detail"] == "no_restore_helper"


def test_unknown_version_op_line_and_id_are_refused(tmp_path: Path) -> None:
    mod = setup_module_dir(tmp_path)
    cases = {
        "version=2\nid=7\nop=status\n": "unknown_version",
        "version=1\nid=7\nop=format\n": "unknown_op",
        "version=1\nid=7\nop=status\nextra=1\n": "unknown_line",
        "version=1\nid=8\nop=status\n": "id_mismatch",
        "version=1\nid=7\nop=status; reboot\n": "unknown_line",
    }
    for request, detail in cases.items():
        run(tmp_path, mod, request)
        got = report(tmp_path)
        assert got["result"] == "refused", request
        assert got["detail"] == detail, request


def test_a_bad_file_name_writes_no_report(tmp_path: Path) -> None:
    mod = setup_module_dir(tmp_path)

    proc = run(tmp_path, mod, "version=1\nid=7\nop=status\n", name="../x.req")

    assert proc.returncode == 1
    assert list((tmp_path / "data" / "requests").glob("*.report")) == []


def test_sourcing_the_file_does_nothing(tmp_path: Path) -> None:
    mod = setup_module_dir(tmp_path)
    data = tmp_path / "data"
    script = f'. "{(mod / "lib" / "request.sh").as_posix()}"\n'

    proc = subprocess.run(
        [harness.shell(), "-c", script],
        env=dict(os.environ, NJ_DATA_DIR=data.as_posix()),
        capture_output=True,
        text=True,
        timeout=60,
    )

    assert proc.returncode == 0
    assert not data.exists()


def firewall_env(tmp_path: Path) -> dict[str, str]:
    data = tmp_path / "data"
    return {
        "NJ_FW_IPTABLES": (tmp_path / "no-iptables").as_posix(),
        "NJ_FW_PACKAGES_LIST": (tmp_path / "packages.list").as_posix(),
        # The new watch finds that the shell cannot wait, writes its status and ends.
        "NJ_FW_WAIT": "false",
        "NJ_FW_LOCK_FILE": (data / "run" / "firewall.lock").as_posix(),
    }


def test_firewall_check_wakes_a_running_watch_once(tmp_path: Path) -> None:
    if not Path("/proc/self").is_dir():
        pytest.skip("the watch check needs /proc")
    mod = setup_module_dir(tmp_path)
    harness.copy_script("lib/firewall.sh", mod)
    data = tmp_path / "data"
    (data / "run").mkdir(parents=True)
    sleeper = subprocess.Popen(["sleep", "60"])
    try:
        stat = Path(f"/proc/{sleeper.pid}/stat").read_text()
        start = stat.rsplit(") ", 1)[1].split()[19]
        (data / "run" / "firewall.pid").write_text(f"{sleeper.pid} {start}\n")

        proc = run(tmp_path, mod, "version=1\nid=7\nop=firewall_check\n", extra_env=firewall_env(tmp_path))

        assert proc.returncode == 0, proc.stderr
        got = report(tmp_path)
        assert (got["op"], got["result"], got["detail"]) == ("firewall_check", "ok", "recheck_requested")
        assert (data / "firewall" / "recheck").is_file()
        assert (data / "run" / "firewall.pid").read_text().split()[0] == str(sleeper.pid)
    finally:
        sleeper.kill()
        sleeper.wait()


def test_firewall_check_starts_one_new_watch_when_the_watch_has_ended(tmp_path: Path) -> None:
    mod = setup_module_dir(tmp_path)
    harness.copy_script("lib/firewall.sh", mod)
    (tmp_path / "data" / "run").mkdir(parents=True)
    (tmp_path / "data" / "run" / "firewall.pid").write_text("999999\n")

    proc = run(tmp_path, mod, "version=1\nid=7\nop=firewall_check\n", extra_env=firewall_env(tmp_path))

    assert proc.returncode == 0, proc.stderr
    got = report(tmp_path)
    assert (got["result"], got["detail"]) == ("ok", "watch_started")
    assert not (tmp_path / "data" / "firewall" / "recheck").exists()


def test_firewall_check_does_nothing_for_a_disabled_module(tmp_path: Path) -> None:
    mod = setup_module_dir(tmp_path)
    harness.copy_script("lib/firewall.sh", mod)
    (mod / "disable").write_text("")

    proc = run(tmp_path, mod, "version=1\nid=7\nop=firewall_check\n", extra_env=firewall_env(tmp_path))

    assert proc.returncode == 0, proc.stderr
    got = report(tmp_path)
    assert (got["result"], got["detail"]) == ("failed", "module_disabled")
    assert not (tmp_path / "data" / "run" / "firewall.pid").exists()


def test_firewall_check_without_the_firewall_helper_is_reported(tmp_path: Path) -> None:
    mod = setup_module_dir(tmp_path)

    proc = run(tmp_path, mod, "version=1\nid=7\nop=firewall_check\n")

    assert proc.returncode == 0, proc.stderr
    got = report(tmp_path)
    assert (got["result"], got["detail"]) == ("failed", "no_firewall_helper")
