"""Tests for lib/events.sh and the event waits that use it.

The kernel tools (inotifyd, resetprop, getprop, flock) are small fake scripts. A fake inotifyd
prints the lines that the real one prints. Nothing here touches a device, and no test waits for a
timer except the one that proves the one-shot limit.
"""

from __future__ import annotations

import os
import subprocess
import time
from pathlib import Path

import harness


class Ev:
    """A module dir with lib/events.sh and lib/orphan.sh, and a bin dir for the fake tools."""

    def __init__(self, root: Path) -> None:
        self.root = root
        self.mod = root / "modpath"
        self.bin = root / "bin"
        self.data = root / "data"
        harness.copy_script("lib/events.sh", self.mod)
        harness.copy_script("lib/orphan.sh", self.mod)
        harness.copy_script("lib/privapp.sh", self.mod)
        self.bin.mkdir(parents=True)
        self.data.mkdir(parents=True)

    def tool(self, name: str, body: str) -> None:
        path = self.bin / name
        harness.write_lf(path, "#!/bin/sh\n" + body)
        path.chmod(0o755)

    def run(self, body: str, **extra: str) -> subprocess.CompletedProcess[str]:
        libs = "".join(f'. "{(self.mod / "lib" / n).as_posix()}"\n' for n in ("events.sh", "orphan.sh", "privapp.sh"))
        env = dict(
            os.environ,
            PATH=self.bin.as_posix() + os.pathsep + os.environ["PATH"],
            NJ_DATA_DIR=self.data.as_posix(),
            **extra,
        )
        return subprocess.run([harness.shell(), "-c", libs + body], env=env,
                              capture_output=True, text=True, timeout=120)


def test_an_inotify_event_ends_the_wait(tmp_path: Path) -> None:
    ev = Ev(tmp_path)
    ev.tool("inotifyd", 'printf "n\\t/mod\\tdisable\\n"\nexec /bin/sleep 30\n')

    proc = ev.run('nj_ev_wait "inotify:/mod:n"; echo "rc=$?"')

    assert "rc=0" in proc.stdout, proc.stdout + proc.stderr


def test_events_of_other_files_are_ignored_when_names_are_set(tmp_path: Path) -> None:
    ev = Ev(tmp_path)
    ev.tool("inotifyd", 'printf "w\\t/sys\\tother\\n"\nprintf "y\\t/sys\\tpackages.list\\n"\nexec /bin/sleep 30\n')
    marker = tmp_path / "marker"

    # The first line names another file and does not end the wait. The second one does.
    proc = ev.run(f'NJ_EV_NAMES="packages.list" nj_ev_wait "inotify:/sys:wy"; echo "rc=$?"; echo done > "{marker.as_posix()}"')

    assert "rc=0" in proc.stdout, proc.stdout + proc.stderr
    assert marker.exists()


def test_a_line_with_no_file_name_is_an_event_of_the_watched_path(tmp_path: Path) -> None:
    ev = Ev(tmp_path)
    ev.tool("inotifyd", 'printf "D\\t/mod\\t\\n"\nexec /bin/sleep 30\n')

    proc = ev.run('NJ_EV_NAMES="disable remove" nj_ev_wait "inotify:/mod:D"; echo "rc=$?"')

    assert "rc=0" in proc.stdout, proc.stdout + proc.stderr


def test_a_watcher_that_ends_at_once_is_an_error_not_an_event(tmp_path: Path) -> None:
    ev = Ev(tmp_path)
    ev.tool("inotifyd", "exit 1\n")

    proc = ev.run('nj_ev_wait "inotify:/missing:n"; echo "rc=$?"')

    assert "rc=1" in proc.stdout, proc.stdout + proc.stderr


def test_a_property_change_ends_the_wait(tmp_path: Path) -> None:
    ev = Ev(tmp_path)
    ev.tool("resetprop", "exit 0\n")

    proc = ev.run('nj_ev_wait "prop:sys.boot_completed:0"; echo "rc=$?"')

    assert "rc=0" in proc.stdout, proc.stdout + proc.stderr


def test_a_failed_property_wait_is_an_error(tmp_path: Path) -> None:
    ev = Ev(tmp_path)
    ev.tool("resetprop", "exit 1\n")

    proc = ev.run('nj_ev_wait "prop:sys.boot_completed:0"; echo "rc=$?"')

    assert "rc=1" in proc.stdout, proc.stdout + proc.stderr


def test_one_failed_source_does_not_end_the_wait_while_another_still_runs(tmp_path: Path) -> None:
    ev = Ev(tmp_path)
    # The property wait fails at once (for example SELinux refuses resetprop -w). The folder
    # watch is fine and reports an event a moment later.
    ev.tool("resetprop", "exit 1\n")
    ev.tool("inotifyd", '/bin/sleep 1\nprintf "n\\t/mod\\tdisable\\n"\nexec /bin/sleep 30\n')

    proc = ev.run('nj_ev_wait "prop:init.svc.netd:running" "inotify:/mod:n"; echo "rc=$?"')

    assert "rc=0" in proc.stdout, proc.stdout + proc.stderr


def test_the_wait_fails_only_when_every_source_has_ended(tmp_path: Path) -> None:
    ev = Ev(tmp_path)
    ev.tool("resetprop", "exit 1\n")
    ev.tool("inotifyd", "exit 1\n")

    proc = ev.run('nj_ev_wait "prop:init.svc.netd:running" "inotify:/mod:n"; echo "rc=$?"')

    assert "rc=1" in proc.stdout, proc.stdout + proc.stderr


def test_waits_in_background_subshells_do_not_share_a_pipe_name(tmp_path: Path) -> None:
    ev = Ev(tmp_path)
    ev.tool("inotifyd", '/bin/sleep 1\nprintf "n\\t/mod\\tdisable\\n"\nexec /bin/sleep 30\n')
    out = tmp_path / "rcs"

    # Four waits start together, as the firewall watch, the orphan check and the supervisor do
    # at boot. $$ is the same in each of them, so a shared name made the pipes clash.
    body = (
        f'for i in 1 2 3 4; do ( nj_ev_wait "inotify:/mod:n"; echo "rc=$?" >> "{out.as_posix()}" ) & done\n'
        "wait\n"
    )
    ev.run(body)

    assert out.read_text().split() == ["rc=0"] * 4


def test_a_service_that_stops_and_starts_again_ends_the_wait_only_when_it_is_back(tmp_path: Path) -> None:
    ev = Ev(tmp_path)
    state = tmp_path / "state"
    state.write_text("running\n")
    ev.tool("getprop", f'cat "{state.as_posix()}"\n')
    # The first wait returns when the service stops. The second one returns when it runs again.
    ev.tool("resetprop", (
        f'case "$(cat "{state.as_posix()}")" in\n'
        f'  running) echo stopped > "{state.as_posix()}" ;;\n'
        f'  *) echo running > "{state.as_posix()}" ;;\n'
        "esac\nexit 0\n"
    ))

    proc = ev.run('nj_ev_wait "propup:init.svc.netd:running"; echo "rc=$?"')

    assert "rc=0" in proc.stdout, proc.stdout + proc.stderr
    assert state.read_text().strip() == "running"


def test_nothing_to_watch_is_an_error_at_once(tmp_path: Path) -> None:
    ev = Ev(tmp_path)

    proc = ev.run('nj_ev_wait "timeout:30"; echo "rc=$?"; nj_ev_wait; echo "rc=$?"')

    # A timeout alone is no source: the wait does not sit out the limit.
    assert proc.stdout.count("rc=1") == 2, proc.stdout + proc.stderr


def test_the_one_shot_limit_ends_a_wait_with_no_event(tmp_path: Path) -> None:
    ev = Ev(tmp_path)
    ev.tool("inotifyd", "exec /bin/sleep 30\n")
    start = time.monotonic()

    proc = ev.run('nj_ev_wait "timeout:1" "inotify:/mod:n"; echo "rc=$?"')

    assert "rc=2" in proc.stdout, proc.stdout + proc.stderr
    assert time.monotonic() - start < 20


def orphan_box(ev: Ev, boot: str) -> Path:
    """Fake getprop and date for the orphan helper. Returns the file that holds the boot value."""
    boot_file = ev.root / "boot"
    boot_file.write_text(boot + "\n")
    ev.tool("getprop", f'cat "{boot_file.as_posix()}"\n')
    ev.tool("clock", 'cat "$NJ_TEST_CLOCK"\n')
    (ev.root / "now").write_text("1000\n")
    return boot_file


def orphan_env(ev: Ev, **extra: str) -> dict[str, str]:
    return dict(
        NJ_OR_GETPROP=(ev.bin / "getprop").as_posix(),
        NJ_OR_DATE=(ev.bin / "clock").as_posix(),
        NJ_TEST_CLOCK=(ev.root / "now").as_posix(),
        NJ_OR_TIMEOUT=(ev.bin / "no-such-timeout").as_posix(),
        NJ_OR_REMOTEPROC=(ev.root / "none").as_posix(),
        **extra,
    )


def test_the_job_wait_ends_when_an_event_brings_the_boot(tmp_path: Path) -> None:
    ev = Ev(tmp_path)
    boot = orphan_box(ev, "0")
    ev.tool("wait-cmd", f'echo 1 > "{boot.as_posix()}"\nexit 0\n')

    proc = ev.run('nj_or_wait_ready; echo "rc=$? wait=$NJ_OR_WAIT"',
                  **orphan_env(ev, NJ_OR_WAIT_CMD=(ev.bin / "wait-cmd").as_posix()))

    assert "rc=0 wait=ready" in proc.stdout, proc.stdout + proc.stderr


def test_the_job_wait_ends_as_a_timeout_when_the_limit_fires(tmp_path: Path) -> None:
    ev = Ev(tmp_path)
    orphan_box(ev, "0")
    ev.tool("wait-cmd", "exit 2\n")

    proc = ev.run('nj_or_wait_ready; echo "rc=$? wait=$NJ_OR_WAIT"',
                  **orphan_env(ev, NJ_OR_WAIT_CMD=(ev.bin / "wait-cmd").as_posix()))

    assert "rc=1 wait=timeout" in proc.stdout, proc.stdout + proc.stderr


def test_the_job_wait_ends_as_a_timeout_when_the_shell_cannot_wait(tmp_path: Path) -> None:
    ev = Ev(tmp_path)
    orphan_box(ev, "0")

    # No wait command at all: the default needs inotifyd and resetprop, which are not here.
    proc = ev.run('nj_or_wait_ready; echo "rc=$? wait=$NJ_OR_WAIT"', **orphan_env(ev))

    assert "rc=1 wait=timeout" in proc.stdout, proc.stdout + proc.stderr


def test_the_job_wait_gives_up_when_the_deadline_has_passed(tmp_path: Path) -> None:
    ev = Ev(tmp_path)
    orphan_box(ev, "0")
    # Every event moves the clock by 100 s and brings no boot. The wait limit is 150 s.
    ev.tool("wait-cmd", f'echo $(( $(cat "{(ev.root / "now").as_posix()}") + 100 )) > "{(ev.root / "now").as_posix()}"\nexit 0\n')

    proc = ev.run('nj_or_wait_ready; echo "rc=$? wait=$NJ_OR_WAIT"',
                  **orphan_env(ev, NJ_OR_WAIT_CMD=(ev.bin / "wait-cmd").as_posix(), NJ_OR_WAIT_S="150"))

    assert "rc=1 wait=timeout" in proc.stdout, proc.stdout + proc.stderr


def test_the_privapp_boot_wait_follows_events(tmp_path: Path) -> None:
    ev = Ev(tmp_path)
    boot = orphan_box(ev, "0")
    ev.tool("wait-cmd", f'echo 1 > "{boot.as_posix()}"\nexit 0\n')

    proc = ev.run('nj_privapp_wait_boot; echo "rc=$?"',
                  NJ_PA_GETPROP=(ev.bin / "getprop").as_posix(),
                  NJ_PA_WAIT_BOOT=(ev.bin / "wait-cmd").as_posix())

    assert "rc=0" in proc.stdout, proc.stdout + proc.stderr


def test_the_privapp_boot_wait_ends_when_the_shell_cannot_wait(tmp_path: Path) -> None:
    ev = Ev(tmp_path)
    orphan_box(ev, "0")
    ev.tool("wait-cmd", "exit 1\n")

    proc = ev.run('nj_privapp_wait_boot; echo "rc=$?"',
                  NJ_PA_GETPROP=(ev.bin / "getprop").as_posix(),
                  NJ_PA_WAIT_BOOT=(ev.bin / "wait-cmd").as_posix())

    assert "rc=1" in proc.stdout, proc.stdout + proc.stderr


def test_the_property_notice_calls_the_activity_service_with_the_fixed_code(tmp_path: Path) -> None:
    ev = Ev(tmp_path)
    log = tmp_path / "service.log"
    ev.tool("service", f'echo "$*" >> "{log.as_posix()}"\n')

    proc = ev.run("nj_ev_notify_props; echo rc=$?")

    assert "rc=0" in proc.stdout, proc.stdout + proc.stderr
    assert log.read_text().strip() == "call activity 1599295570"


def test_a_failed_property_notice_changes_nothing(tmp_path: Path) -> None:
    ev = Ev(tmp_path)
    ev.tool("service", "exit 1\n")

    proc = ev.run("nj_ev_notify_props; echo rc=$?")

    assert "rc=0" in proc.stdout, proc.stdout + proc.stderr
