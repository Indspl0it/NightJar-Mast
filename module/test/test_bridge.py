"""Tests for lib/bridge.sh, the bridge starter of the boot module.

The helper runs with a POSIX shell on the host. The bridge is a fake script that records its
arguments and exits with a given code. The event wait and date are fakes: the wait records that it
was called and returns at once. The run has no loop and no timer, so no test sleeps. Nothing here
touches a device.
"""

from __future__ import annotations

import os
import subprocess
import time
from pathlib import Path

import harness

# The fake bridge: records its arguments and exits with $NJ_TEST_EXIT.
FAKE_BRIDGE = """#!/bin/sh
echo "$*" >> "$NJ_TEST_DIR/starts.txt"
exit "${NJ_TEST_EXIT:-1}"
"""

FAKE_WAIT_BIN = """#!/bin/sh
echo "bin" >> "$NJ_TEST_DIR/waits.txt"
"""

FAKE_DATE = """#!/bin/sh
echo 1000
"""


class Sup:
    """A module dir with lib/bridge.sh, a data dir, a fake bridge and fake tools."""

    def __init__(self, root: Path, bridge: bool = True) -> None:
        self.root = root
        self.mod = root / "modpath"
        self.data = root / "data"
        self.bin = root / "bin"
        harness.copy_script("lib/bridge.sh", self.mod)
        self.data.mkdir(parents=True)
        self.bin.mkdir(parents=True)
        self.bridge = self.data / "bin" / harness.BRIDGE
        if bridge:
            self._tool(self.bridge, FAKE_BRIDGE)
        self._tool(self.bin / "wait-bin", FAKE_WAIT_BIN)
        self._tool(self.bin / "date", FAKE_DATE)

    @staticmethod
    def _tool(path: Path, body: str) -> None:
        harness.write_lf(path, body)
        path.chmod(0o755)

    def env(self, **extra: str) -> dict[str, str]:
        return dict(
            os.environ,
            NJ_DATA_DIR=self.data.as_posix(),
            NJ_TEST_DIR=self.root.as_posix(),
            NJ_BR_WAIT_BIN=(self.bin / "wait-bin").as_posix(),
            NJ_BR_DATE=(self.bin / "date").as_posix(),
            **extra,
        )

    def run(self, body: str, **extra: str) -> subprocess.CompletedProcess[str]:
        script = f'. "{(self.mod / "lib" / "bridge.sh").as_posix()}"\n{body}\n'
        return subprocess.run([harness.shell(), "-c", script], env=self.env(**extra),
                              capture_output=True, text=True, timeout=60)

    def once(self, mod: str = "", **extra: str) -> subprocess.CompletedProcess[str]:
        return self.run(f'nj_br_run "{self.bridge.as_posix()}" "{mod}"', **extra)

    def lines(self, name: str) -> list[str]:
        path = self.root / name
        return path.read_text().splitlines() if path.exists() else []

    def status(self) -> dict[str, str]:
        text = (self.data / "run" / "bridge-supervisor.status").read_text()
        return dict(line.split("=", 1) for line in text.splitlines())


def test_the_bridge_is_started_once_as_a_level_2_boot_start(tmp_path: Path) -> None:
    sup = Sup(tmp_path)

    proc = sup.once()

    assert proc.returncode == 0, proc.stderr
    assert sup.lines("starts.txt") == ["daemon --level l2 --boot"]


def test_a_bridge_that_ends_is_not_started_again(tmp_path: Path) -> None:
    sup = Sup(tmp_path)

    sup.once(NJ_TEST_EXIT="139")

    assert len(sup.lines("starts.txt")) == 1
    assert sup.lines("waits.txt") == []
    assert sup.status() == {"state": "exited", "last_exit": "139"}
    assert "bridge exited with code 139" in (sup.data / "log" / "supervisor.log").read_text()
    assert not (sup.data / "run" / "bridge-supervisor.pid").exists()


def test_a_clean_exit_is_recorded_and_the_bridge_is_not_started_again(tmp_path: Path) -> None:
    sup = Sup(tmp_path)

    sup.once(NJ_TEST_EXIT="0")

    assert len(sup.lines("starts.txt")) == 1
    assert sup.status() == {"state": "exited", "last_exit": "0"}


def test_a_missing_bridge_waits_for_a_change_in_its_folder_then_starts_it_once(tmp_path: Path) -> None:
    sup = Sup(tmp_path, bridge=False)
    # The fake wait installs the bridge, as the app would, then the run starts it.
    install = (
        f'echo "bin $1" >> "$NJ_TEST_DIR/waits.txt"\n'
        f'mkdir -p "{sup.bridge.parent.as_posix()}"\n'
        f'cp "$NJ_TEST_DIR/bridge.src" "{sup.bridge.as_posix()}"\n'
        f'chmod 0755 "{sup.bridge.as_posix()}"\n'
    )
    harness.write_lf(tmp_path / "bridge.src", FAKE_BRIDGE)
    Sup._tool(sup.bin / "wait-bin", "#!/bin/sh\n" + install)

    sup.once()

    assert sup.lines("waits.txt") == [f"bin {sup.bridge.parent.as_posix()}"]
    assert sup.lines("starts.txt") == ["daemon --level l2 --boot"]


def test_a_missing_bridge_with_no_way_to_wait_ends_the_run_and_says_why(tmp_path: Path) -> None:
    sup = Sup(tmp_path, bridge=False)
    Sup._tool(sup.bin / "wait-bin", "#!/bin/sh\nexit 1\n")

    proc = sup.once()

    assert proc.returncode == 0, proc.stderr
    assert sup.lines("starts.txt") == []
    assert "no change can be awaited" in (sup.data / "log" / "supervisor.log").read_text()
    assert not (sup.data / "run" / "bridge-supervisor.pid").exists()


def test_a_disabled_module_starts_nothing(tmp_path: Path) -> None:
    sup = Sup(tmp_path)
    (sup.mod / "disable").write_text("")

    sup.once(mod=sup.mod.as_posix())

    assert sup.lines("starts.txt") == []


def test_a_module_disabled_while_the_bridge_waits_for_its_file_starts_nothing(tmp_path: Path) -> None:
    sup = Sup(tmp_path, bridge=False)
    # The change that wakes the wait is the module being disabled, not the bridge arriving.
    Sup._tool(sup.bin / "wait-bin", f'#!/bin/sh\necho "bin" >> "$NJ_TEST_DIR/waits.txt"\n'
                                     f'touch "{(sup.mod / "disable").as_posix()}"\n')
    sup.once(mod=sup.mod.as_posix())

    assert sup.lines("starts.txt") == []


def test_another_running_bridge_is_healthy_and_nothing_waits_for_it(tmp_path: Path) -> None:
    sup = Sup(tmp_path)

    sup.once(NJ_TEST_EXIT="4")

    assert len(sup.lines("starts.txt")) == 1
    assert sup.lines("waits.txt") == []
    assert sup.status() == {"state": "busy", "last_exit": "4"}
    assert not (sup.data / "log" / "supervisor.log").exists()


def test_supervise_starts_one_run_and_a_second_call_does_nothing(tmp_path: Path) -> None:
    sup = Sup(tmp_path)
    # The fake bridge stays alive long enough for the second call.
    Sup._tool(sup.bridge, FAKE_BRIDGE.replace('exit "${NJ_TEST_EXIT:-1}"', "/bin/sleep 3\nexit 0"))
    bridge = sup.bridge.as_posix()

    proc = sup.run(f'nj_bridge_supervise "{bridge}"; nj_bridge_supervise "{bridge}"; /bin/sleep 1')

    assert proc.returncode == 0, proc.stderr
    pid_file = sup.data / "run" / "bridge-supervisor.pid"
    deadline = time.time() + 30
    while pid_file.exists() and time.time() < deadline:
        time.sleep(0.2)
    assert not pid_file.exists(), "the run removes its process ID file when it ends"
    assert len(sup.lines("starts.txt")) == 1, "one run with one start, not two runs"


def packages_list(sup: Sup, *packages: str) -> str:
    path = sup.root / "packages.list"
    path.write_text("".join(f"{p} 10439 0 /data/user/0/{p} default:targetSdkVersion=36 3003\n"
                            for p in packages))
    return path.as_posix()


def test_without_the_app_the_bridge_is_not_started(tmp_path: Path) -> None:
    sup = Sup(tmp_path)
    plist = packages_list(sup, "com.example.other", "dev.nightjar.mastx")

    proc = sup.run(f'nj_bridge_supervise "{sup.bridge.as_posix()}"; /bin/sleep 1',
                   NJ_BR_PACKAGES_LIST=plist)

    assert proc.returncode == 0, proc.stderr
    assert sup.lines("starts.txt") == []
    assert sup.status()["state"] == "no_app"
    assert not (sup.data / "run" / "bridge-supervisor.pid").exists()
    assert "the app dev.nightjar.mast is not installed" in (sup.data / "log" / "supervisor.log").read_text()


def test_with_the_app_in_the_package_list_the_bridge_starts(tmp_path: Path) -> None:
    sup = Sup(tmp_path)
    plist = packages_list(sup, "com.example.other", "dev.nightjar.mast")

    sup.once(NJ_BR_PACKAGES_LIST=plist)

    assert len(sup.lines("starts.txt")) == 1


def test_a_missing_or_empty_package_list_never_stops_the_bridge(tmp_path: Path) -> None:
    sup = Sup(tmp_path)
    empty = sup.root / "empty.list"
    empty.write_text("")

    sup.once(NJ_BR_PACKAGES_LIST=(sup.root / "none.list").as_posix())
    sup.once(NJ_BR_PACKAGES_LIST=empty.as_posix())

    assert len(sup.lines("starts.txt")) == 2


def test_supervise_without_a_path_fails(tmp_path: Path) -> None:
    sup = Sup(tmp_path)

    proc = sup.run('nj_bridge_supervise ""; echo "code=$?"')

    assert "code=1" in proc.stdout
    assert sup.lines("starts.txt") == []


# A fake event wait for nj_bridge_restart: records its sources, then runs $NJ_TEST_ON_WAIT.
FAKE_EV_WAIT = """
nj_ev_wait() {
  echo "$*" >> "$NJ_TEST_DIR/ev.txt"
  eval "${NJ_TEST_ON_WAIT:-return 2}"
}
"""


def old_run(sup: Sup) -> str:
    """Shell lines that start a stand-in for the run of the old bridge and record its PID."""
    pid_file = (sup.data / "run" / "bridge-supervisor.pid").as_posix()
    return f'mkdir -p "{(sup.data / "run").as_posix()}"; /bin/sleep 20 & OLD=$!; echo "$OLD" > "{pid_file}"'


def test_restart_with_no_old_run_starts_one_new_level_2_run(tmp_path: Path) -> None:
    sup = Sup(tmp_path)

    proc = sup.run(FAKE_EV_WAIT + f'nj_bridge_restart "{sup.bridge.as_posix()}"; echo "code=$?"; /bin/sleep 1')

    assert "code=0" in proc.stdout, proc.stderr
    assert sup.lines("ev.txt") == [], "nothing to wait for"
    assert sup.lines("starts.txt") == ["daemon --level l2 --boot"]
    assert "started again by the app" in (sup.data / "log" / "supervisor.log").read_text()


def test_restart_waits_for_the_old_run_and_starts_nothing_while_it_stays(tmp_path: Path) -> None:
    sup = Sup(tmp_path)

    proc = sup.run(FAKE_EV_WAIT + old_run(sup) + f'\nnj_bridge_restart "{sup.bridge.as_posix()}"; '
                   'echo "code=$?"; kill "$OLD"')

    assert "code=3" in proc.stdout, proc.stderr
    waits = sup.lines("ev.txt")
    assert len(waits) == 1
    run_dir = (sup.data / "run").as_posix()
    assert f"inotify:{run_dir}:d" in waits[0] and "until:nj_br_run_gone" in waits[0] and "timeout:5" in waits[0]
    assert sup.lines("starts.txt") == [], "two runs never start"


def test_restart_starts_the_new_run_when_the_old_run_ends_during_the_wait(tmp_path: Path) -> None:
    sup = Sup(tmp_path)
    pid_file = (sup.data / "run" / "bridge-supervisor.pid").as_posix()

    proc = sup.run(FAKE_EV_WAIT + old_run(sup) + f'\nnj_bridge_restart "{sup.bridge.as_posix()}"; '
                   'echo "code=$?"; /bin/sleep 1',
                   NJ_TEST_ON_WAIT=f'kill "$OLD"; wait "$OLD" 2>/dev/null; rm -f "{pid_file}"; return 0')

    assert "code=0" in proc.stdout, proc.stderr
    assert len(sup.lines("ev.txt")) == 1
    assert sup.lines("starts.txt") == ["daemon --level l2 --boot"]


def test_restart_without_a_path_fails(tmp_path: Path) -> None:
    sup = Sup(tmp_path)

    proc = sup.run('nj_bridge_restart ""; echo "code=$?"')

    assert "code=1" in proc.stdout
    assert sup.lines("starts.txt") == []
