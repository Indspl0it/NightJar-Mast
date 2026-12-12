"""Tests for action.sh and lib/restore.sh, the Restore action of the root manager.

The scripts run with a POSIX shell on the host. The bridge, iptables, getprop, setprop, timeout
and date are fakes in the test's temporary folder. Nothing touches a device, the host firewall
or a host property.
"""

from __future__ import annotations

import json
import os
import shutil
import subprocess
import sys
from pathlib import Path

import harness

GUIDE_LINE = "modem settings not restored: open NightJar or see the restore guide"
GUIDE_PLACE = "The restore guide is on the NightJar Mast website, on the page Backups and Restore everything."
NOW_S = 1_700_000_000

# The fake iptables. Arguments: <state.json> <log> [-w] [-t table] <command> [chain]
# The state is {table: {chain: [rule, ...]}}. A table that is not in the state fails like a
# kernel without that table. FAIL_FLUSH names a chain whose flush fails.
FAKE_IPTABLES = r'''
import json, os, sys

# A device tool ends each line with LF only, also when the test host is Windows.
sys.stdout.reconfigure(newline="\n")
state_path, log_path = sys.argv[1], sys.argv[2]
args = [a for a in sys.argv[3:] if a != "-w"]
table = "filter"
if len(args) >= 2 and args[0] == "-t":
    table, args = args[1], args[2:]
with open(log_path, "a") as f:
    f.write(table + " " + " ".join(args) + "\n")
with open(state_path) as f:
    state = json.load(f)
if table not in state:
    print("iptables: can't initialize iptables table", file=sys.stderr)
    sys.exit(3)
chains = state[table]
if args[:1] == ["-S"]:
    for name, rules in chains.items():
        print("-N " + name if name.islower() or name.startswith("nj_") else "-P " + name + " ACCEPT")
        for r in rules:
            print("-A " + name + " " + r)
    sys.exit(0)
if len(args) == 2 and args[0] == "-F":
    name = args[1]
    if name not in chains or name == os.environ.get("FAIL_FLUSH"):
        sys.exit(1)
    chains[name] = []
    with open(state_path, "w") as f:
        json.dump(state, f)
    sys.exit(0)
sys.exit(2)
'''

# The fake property tools. getprop with no name lists "[name]: [value]" lines; with a name it
# prints the value. setprop sets a value; an empty value removes the property. LIST_FAILS makes
# the list fail; STUCK names a property that setprop cannot change.
FAKE_PROPS = r'''
import json, os, sys

# A device tool ends each line with LF only, also when the test host is Windows.
sys.stdout.reconfigure(newline="\n")
tool, state_path = sys.argv[1], sys.argv[2]
args = sys.argv[3:]
with open(state_path) as f:
    props = json.load(f)
if tool == "getprop":
    if not args:
        if os.environ.get("LIST_FAILS") == "1":
            sys.exit(1)
        for k in sorted(props):
            print("[" + k + "]: [" + props[k] + "]")
        sys.exit(0)
    print(props.get(args[0], ""))
    sys.exit(0)
name, value = args[0], args[1]
if name == os.environ.get("STUCK"):
    sys.exit(0)
if value:
    props[name] = value
else:
    props.pop(name, None)
with open(state_path, "w") as f:
    json.dump(props, f)
with open(state_path + ".log", "a") as f:
    f.write(name + "\n")
'''


class Box:
    """A module dir, a data dir and the fake tools."""

    def __init__(self, root: Path) -> None:
        self.root = root
        self.mod = root / "modpath"
        self.data = root / "data"
        self.bin = root / "bin"
        self.proc = root / "proc"
        harness.copy_script("action.sh", self.mod)
        harness.copy_script("lib/restore.sh", self.mod)
        self.data.mkdir(parents=True)
        self.bin.mkdir(parents=True)
        harness.write_lf(root / "fake_iptables.py", FAKE_IPTABLES)
        harness.write_lf(root / "fake_props.py", FAKE_PROPS)
        py = Path(sys.executable).as_posix()
        for fam in ("v4", "v6"):
            self.save_tables(fam, {
                "filter": {
                    "OUTPUT": ["-j oem_out"],
                    "oem_out": ["-m owner --uid-owner 1073 -j RETURN", "-j njmast_out"],
                    "njmast_out": ["-j njmast_tel"],
                    "njmast_tel": ["-d 192.0.2.1 -j REJECT"],
                    # A chain under the shared nj_ prefix: not a Mast chain, it stays.
                    "nj_obs": ["-j RETURN"],
                },
                "mangle": {"nj_mark": ["-j MARK --set-mark 1"], "other": ["-j RETURN"]},
                "nat": {},
            })
            self.tool(f"iptables-{fam}", (
                f'exec "{py}" "{(root / "fake_iptables.py").as_posix()}" '
                f'"{self.tables_file(fam).as_posix()}" "{(root / f"ipt-{fam}.log").as_posix()}" "$@"\n'
            ))
        self.save_props({
            "persist.nightjar.mast.hook.disabled": "1",
            "persist.nightjar.mast.hook.off": "oplus_keylog,cb_watch",
            "persist.nightjar.mast.hook.empty": "",
            "persist.sys.other": "keep",
        })
        for name in ("getprop", "setprop"):
            self.tool(name, f'exec "{py}" "{(root / "fake_props.py").as_posix()}" {name} '
                            f'"{self.props_file().as_posix()}" "$@"\n')
        self.tool("date", f'echo {NOW_S}\n')
        self.tool("timeout-hit", 'exit 124\n')
        self.bridge_code(0, "restore: 3 steps done")

    def tool(self, name: str, body: str) -> Path:
        path = self.bin / name
        harness.write_lf(path, "#!/bin/sh\n" + body)
        path.chmod(0o755)
        return path

    @property
    def bridge(self) -> Path:
        return self.data / "bin" / "nightjar-mast-bridge"

    def bridge_code(self, code: int, line: str = "", busy_first: int = 0) -> None:
        """A fake bridge that logs its arguments, prints [line] and exits with [code]. The first
        [busy_first] runs exit with the busy code 4."""
        self.bridge.parent.mkdir(parents=True, exist_ok=True)
        log = (self.root / "bridge.log").as_posix()
        harness.write_lf(self.bridge, (
            "#!/bin/sh\n"
            f'echo "$*" >> "{log}"\n'
            f'n=$(wc -l < "{log}" | tr -d " ")\n'
            f'if [ "$n" -le {busy_first} ]; then echo "busy"; exit 4; fi\n'
            f'echo "{line}"\n'
            f"exit {code}\n"
        ))
        self.bridge.chmod(0o755)

    def bridge_calls(self) -> list[str]:
        log = self.root / "bridge.log"
        return log.read_text().splitlines() if log.exists() else []

    def tables_file(self, fam: str) -> Path:
        return self.root / f"tables-{fam}.json"

    def save_tables(self, fam: str, state: dict) -> None:
        self.tables_file(fam).write_text(json.dumps(state))

    def tables(self, fam: str = "v4") -> dict:
        return json.loads(self.tables_file(fam).read_text())

    def props_file(self) -> Path:
        return self.root / "props.json"

    def save_props(self, props: dict[str, str]) -> None:
        self.props_file().write_text(json.dumps(props))

    def props(self) -> dict[str, str]:
        return json.loads(self.props_file().read_text())

    def overlay(self, *names: str) -> Path:
        folder = self.data / "overlay"
        folder.mkdir(parents=True, exist_ok=True)
        for name in names:
            (folder / name).write_text("x")
        return folder

    def reports(self) -> list[Path]:
        folder = self.data / "restore"
        return sorted(folder.glob("restore-*.json")) if folder.exists() else []

    def env(self, **extra: str) -> dict[str, str]:
        env = dict(
            os.environ,
            NJ_DATA_DIR=self.data.as_posix(),
            NJ_RS_IPTABLES=(self.bin / "iptables-v4").as_posix(),
            NJ_RS_IP6TABLES=(self.bin / "iptables-v6").as_posix(),
            NJ_RS_GETPROP=(self.bin / "getprop").as_posix(),
            NJ_RS_SETPROP=(self.bin / "setprop").as_posix(),
            NJ_RS_DATE=(self.bin / "date").as_posix(),
            # No time limit in the tests, unless a test sets a fake timeout.
            NJ_RS_TIMEOUT=(self.bin / "no-such-timeout").as_posix(),
            # No process is stopped in a test unless it sets a fake process folder.
            NJ_RS_PROC_DIR=(self.root / "no-proc").as_posix(),
        )
        env.update(extra)
        return env

    def action(self, **extra: str) -> subprocess.CompletedProcess[str]:
        return subprocess.run([harness.shell(), (self.mod / "action.sh").as_posix()], env=self.env(**extra),
                              capture_output=True, text=True, timeout=120)


def lines(proc: subprocess.CompletedProcess[str]) -> list[str]:
    return proc.stdout.splitlines()


def test_restore_runs_the_bridge_and_undoes_every_item(tmp_path: Path) -> None:
    box = Box(tmp_path)
    folder = box.overlay("enabled", "gps.conf.enabled", "gps.conf")

    proc = box.action()

    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert lines(proc) == [
        "NightJar restore",
        "modem settings: restored",
        "  restore: 3 steps done",
        "overlay flags: removed (2), effective after the next restart",
        "firewall chains: flushed (4)",
        "properties: cleared (2)",
        "done: NightJar changes are restored",
    ]
    assert box.bridge_calls() == [f"--state-dir {box.data.as_posix()} restore-all"]
    # The flags are gone. The overlay file stays.
    assert sorted(p.name for p in folder.iterdir()) == ["gps.conf"]
    for fam in ("v4", "v6"):
        tables = box.tables(fam)
        assert tables["filter"]["njmast_out"] == [] and tables["filter"]["njmast_tel"] == []
        # A chain with the shared nj_ prefix may belong to another NightJar app: it stays.
        assert tables["filter"]["nj_obs"] == ["-j RETURN"]
        assert tables["mangle"]["nj_mark"] == ["-j MARK --set-mark 1"]
        # No other chain changes, also the jump in the netd chain stays.
        assert tables["filter"]["oem_out"] == ["-m owner --uid-owner 1073 -j RETURN", "-j njmast_out"]
        assert tables["filter"]["OUTPUT"] == ["-j oem_out"]
        assert tables["mangle"]["other"] == ["-j RETURN"]
    assert box.props() == {"persist.nightjar.mast.hook.empty": "", "persist.sys.other": "keep"}
    # The bridge writes its own report: the script writes none.
    assert box.reports() == []


def test_a_missing_bridge_still_restores_the_rest_and_names_the_guide(tmp_path: Path) -> None:
    box = Box(tmp_path)
    box.bridge.unlink()
    box.overlay("enabled")

    proc = box.action()

    assert proc.returncode == 1
    out = lines(proc)
    assert out[1] == GUIDE_LINE
    assert out[2] == "  reason: the bridge program is missing or damaged"
    assert "overlay flags: removed (1), effective after the next restart" in out
    assert "firewall chains: flushed (4)" in out
    assert "properties: cleared (2)" in out
    assert out[-1] == GUIDE_PLACE
    assert "http" not in proc.stdout
    assert box.tables()["filter"]["njmast_tel"] == []
    assert "persist.nightjar.mast.hook.disabled" not in box.props()


def test_a_missing_bridge_leaves_a_report_that_the_bridge_sends_to_the_app(tmp_path: Path) -> None:
    box = Box(tmp_path)
    box.bridge.unlink()
    box.action()

    [report] = box.reports()
    assert report.name == f"restore-{NOW_S * 1000}.json"
    data = json.loads(report.read_text())
    # The fields that the bridge reads from a command line report.
    assert data["version"] == 1
    assert data["source"] == "cli"
    assert data["all_reverted"] is False
    assert data["entries"] == []
    assert data["unix_ms"] == NOW_S * 1000
    assert data["log"]["error"] == "bridge_damaged"
    assert not list((box.data / "restore").glob(".restore-*.tmp"))


def test_every_mast_property_is_cleared_and_other_nightjar_properties_stay(tmp_path: Path) -> None:
    box = Box(tmp_path)
    box.save_props({
        "persist.nightjar.mast.hook.disabled": "1",
        "persist.nightjar.mast.other": "x",
        # The SMS app has its own prefix. It must never be touched.
        "persist.nightjar.hook.off": "1",
        "persist.nightjar.sms.mode": "1",
        "persist.sys.other": "keep",
    })

    proc = box.action()

    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert "properties: cleared (2)" in lines(proc)
    assert box.props() == {
        "persist.nightjar.hook.off": "1",
        "persist.nightjar.sms.mode": "1",
        "persist.sys.other": "keep",
    }


def test_the_restore_runs_the_one_bridge_plan_and_no_second_path(tmp_path: Path) -> None:
    box = Box(tmp_path)

    box.action()

    # One call of the one restore command: the journal, the framework revert store and the
    # plan checks all run inside it. The script keeps no restore logic of its own.
    assert box.bridge_calls() == [f"--state-dir {box.data.as_posix()} restore-all"]


def test_a_report_name_in_use_moves_to_the_next_millisecond(tmp_path: Path) -> None:
    box = Box(tmp_path)
    box.bridge.unlink()
    (box.data / "restore").mkdir(parents=True)
    taken = box.data / "restore" / f"restore-{NOW_S * 1000}.json"
    taken.write_text("{}")

    box.action()

    assert taken.read_text() == "{}"
    assert (box.data / "restore" / f"restore-{NOW_S * 1000 + 1}.json").exists()


def test_a_damaged_bridge_counts_as_missing(tmp_path: Path) -> None:
    for body in ("", "#!/bin/sh\nexit 126\n", "#!/bin/sh\nkill -SEGV $$\n", "#!/bin/sh\nexit 2\n"):
        box = Box(tmp_path / str(len(list(tmp_path.iterdir()))))
        harness.write_lf(box.bridge, body)
        box.bridge.chmod(0o755)
        proc = box.action()
        assert proc.returncode == 1
        assert lines(proc)[1] == GUIDE_LINE
        assert lines(proc)[2] == "  reason: the bridge program is missing or damaged"


def test_a_bridge_that_is_not_executable_counts_as_missing(tmp_path: Path) -> None:
    box = Box(tmp_path)
    box.bridge.chmod(0o644)
    if os.access(box.bridge, os.X_OK):
        # The host file system marks every script as executable. The other tests cover the case.
        return
    proc = box.action()
    assert lines(proc)[1] == GUIDE_LINE
    assert box.bridge_calls() == []


def test_a_partial_bridge_restore_points_to_the_guide_without_a_second_report(tmp_path: Path) -> None:
    box = Box(tmp_path)
    box.bridge_code(1, "restore: 1 of 3 steps failed")

    proc = box.action()

    assert proc.returncode == 1
    assert lines(proc)[1:3] == [
        "modem settings: some items not restored: open NightJar or see the restore guide",
        "  restore: 1 of 3 steps failed",
    ]
    assert "firewall chains: flushed (4)" in lines(proc)
    assert box.reports() == []


def test_a_busy_bridge_is_reported_after_one_run_with_no_second_try(tmp_path: Path) -> None:
    box = Box(tmp_path)
    box.bridge_code(0, "restore: 3 steps done", busy_first=99)

    proc = box.action()

    assert len(box.bridge_calls()) == 1
    assert lines(proc)[1:3] == [GUIDE_LINE, "  reason: another NightJar process uses the modem"]
    assert json.loads(box.reports()[0].read_text())["log"]["error"] == "bridge_busy"


def fake_process(box: "Box", pid: int, argv0: str, *args: str) -> None:
    """A /proc entry whose cmdline is argv0 and args, separated by NUL as the kernel shows it."""
    folder = box.proc / str(pid)
    folder.mkdir(parents=True, exist_ok=True)
    (folder / "cmdline").write_bytes("\0".join((argv0, *args)).encode() + b"\0")


def quiesce_env(box: "Box") -> dict[str, str]:
    """A fake kill that logs, a fake supervisor start and a fake process folder."""
    box.proc.mkdir(parents=True, exist_ok=True)
    kill = box.tool("fake-kill", f'echo "$*" >> "{(box.root / "kill.log").as_posix()}"\nexit 0\n')
    lib = box.root / "restorelib"
    harness.write_lf(lib / "events.sh", "nj_ev_wait() { return 1; }\n")
    harness.write_lf(
        lib / "bridge.sh",
        f'nj_bridge_supervise() {{ echo "$1" >> "{(box.root / "supervise.log").as_posix()}"; }}\n',
    )
    return {
        "NJ_RS_PROC_DIR": box.proc.as_posix(),
        "NJ_RS_KILL": kill.as_posix(),
        "NJ_RS_LIB": lib.as_posix(),
        "NJ_RS_STOP_WAIT": "1",
        "NJ_RS_KILL_WAIT": "1",
    }


def log_lines(path: Path) -> list[str]:
    return path.read_text().splitlines() if path.exists() else []


def test_the_running_bridge_and_its_supervisor_are_stopped_before_the_restore(tmp_path: Path) -> None:
    box = Box(tmp_path)
    env = quiesce_env(box)
    fake_process(box, 4001, "sh", "/data/adb/modules/nightjar_mast/service.sh")
    fake_process(box, 4002, box.bridge.as_posix(), "daemon", "--level", "l2")
    (box.data / "run").mkdir(parents=True)
    (box.data / "run" / "bridge-supervisor.pid").write_bytes(b"4001\n")

    proc = box.action(**env)

    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert lines(proc)[1] == "modem settings: restored"
    # The supervisor first, so it cannot start the bridge again, then the bridge. No KILL: there
    # is no lock file, so the wait ends at once.
    assert log_lines(box.root / "kill.log") == ["-TERM 4001", "-TERM 4002"]
    assert len(box.bridge_calls()) == 1
    # The supervisor starts again for the same bridge file.
    assert log_lines(box.root / "supervise.log") == [box.bridge.as_posix()]


def test_nothing_is_stopped_or_started_when_no_bridge_runs(tmp_path: Path) -> None:
    box = Box(tmp_path)
    env = quiesce_env(box)
    fake_process(box, 4003, "/system/bin/other", "x")

    box.action(**env)

    assert log_lines(box.root / "kill.log") == []
    assert log_lines(box.root / "supervise.log") == []
    assert len(box.bridge_calls()) == 1


def test_a_bare_file_name_or_another_path_is_never_taken_for_the_bridge(tmp_path: Path) -> None:
    box = Box(tmp_path)
    env = quiesce_env(box)
    fake_process(box, 4004, "nightjar-mast-bridge", "daemon")
    fake_process(box, 4005, "/data/local/tmp/nightjar-mast-bridge", "daemon")
    fake_process(box, 4006, box.bridge.as_posix() + "-test", "daemon")

    box.action(**env)

    assert log_lines(box.root / "kill.log") == []


def test_a_supervisor_pid_that_is_not_the_module_service_is_left_alone(tmp_path: Path) -> None:
    box = Box(tmp_path)
    env = quiesce_env(box)
    fake_process(box, 4007, "/system/bin/unrelated", "x")
    (box.data / "run").mkdir(parents=True)
    (box.data / "run" / "bridge-supervisor.pid").write_bytes(b"4007\n")

    box.action(**env)

    assert log_lines(box.root / "kill.log") == []


def test_a_bridge_that_ignores_term_is_killed_after_the_wait(tmp_path: Path) -> None:
    timeout = shutil.which("timeout")
    if not shutil.which("flock") or not timeout:
        return  # The wait on the instance lock needs flock and timeout, as the phone has them.
    box = Box(tmp_path)
    env = quiesce_env(box)
    env["NJ_RS_TIMEOUT"] = timeout
    fake_process(box, 4008, box.bridge.as_posix(), "daemon")
    lock = box.data / "run" / "bridge.lock"
    lock.parent.mkdir(parents=True)
    lock.write_text("")
    holder = subprocess.Popen(["flock", lock.as_posix(), "sleep", "30"])
    try:
        box.action(**env)
    finally:
        holder.kill()
        holder.wait()

    assert log_lines(box.root / "kill.log") == ["-TERM 4008", "-KILL 4008"]


def test_a_bridge_without_a_restore_step_or_over_time_is_reported(tmp_path: Path) -> None:
    box = Box(tmp_path)
    box.bridge_code(3, "restore-all: this build has no step for this command")
    proc = box.action()
    assert lines(proc)[1:3] == [GUIDE_LINE, "  reason: this bridge has no restore step"]

    late = Box(tmp_path / "late")
    proc = late.action(NJ_RS_TIMEOUT=(late.bin / "timeout-hit").as_posix(), NJ_RS_BRIDGE_SECONDS="7")
    assert lines(proc)[1:3] == [GUIDE_LINE, "  reason: the restore did not finish in 7 seconds"]


def test_without_iptables_the_other_items_still_run(tmp_path: Path) -> None:
    box = Box(tmp_path)
    missing = (box.bin / "missing").as_posix()

    proc = box.action(NJ_RS_IPTABLES=missing, NJ_RS_IP6TABLES=missing)

    assert proc.returncode == 1
    assert "firewall chains: iptables not found" in lines(proc)
    assert "properties: cleared (2)" in lines(proc)
    assert lines(proc)[-1] == GUIDE_PLACE


def test_a_failed_flush_is_counted_and_the_others_are_flushed(tmp_path: Path) -> None:
    box = Box(tmp_path)

    proc = box.action(FAIL_FLUSH="njmast_tel")

    assert proc.returncode == 1
    assert "firewall chains: flushed 2, 2 failed" in lines(proc)
    assert box.tables()["filter"]["njmast_out"] == []


def test_a_missing_table_or_ipv6_tool_is_skipped(tmp_path: Path) -> None:
    box = Box(tmp_path)
    box.save_tables("v4", {"filter": {"njmast_out": ["-j RETURN"]}})

    proc = box.action(NJ_RS_IP6TABLES=(box.bin / "missing").as_posix())

    assert "firewall chains: flushed (1)" in lines(proc)


def test_no_nj_chain_and_no_flag_and_no_switch_is_a_clean_result(tmp_path: Path) -> None:
    box = Box(tmp_path)
    for fam in ("v4", "v6"):
        box.save_tables(fam, {"filter": {"OUTPUT": [], "oem_out": []}})
    box.save_props({"persist.sys.other": "keep"})

    proc = box.action()

    assert proc.returncode == 0
    assert lines(proc)[3:6] == [
        "overlay flags: none set",
        "firewall chains: none found",
        "properties: none set",
    ]


def test_chain_names_that_are_not_plain_or_too_long_are_left_alone(tmp_path: Path) -> None:
    box = Box(tmp_path)
    long_name = "njmast_" + "a" * 30
    box.save_tables("v4", {"filter": {"njmast_ok": ["-j RETURN"], long_name: ["-j RETURN"]}})
    box.save_tables("v6", {"filter": {}})

    box.action()

    assert box.tables()["filter"]["njmast_ok"] == []
    assert box.tables()["filter"][long_name] == ["-j RETURN"]


def test_an_unreadable_property_list_clears_the_two_bridge_switches(tmp_path: Path) -> None:
    box = Box(tmp_path)

    proc = box.action(LIST_FAILS="1")

    # Only the names of Mast. Properties of another NightJar app are never cleared.
    assert "properties: cleared (2)" in lines(proc)
    assert sorted((tmp_path / "props.json.log").read_text().split()) == [
        "persist.nightjar.mast.hook.disabled",
        "persist.nightjar.mast.hook.off",
    ]


def test_a_switch_that_stays_set_is_reported(tmp_path: Path) -> None:
    box = Box(tmp_path)

    proc = box.action(STUCK="persist.nightjar.mast.hook.off")

    assert proc.returncode == 1
    assert "properties: cleared 1, 1 not cleared" in lines(proc)


def test_an_overlay_flag_that_cannot_be_removed_is_reported(tmp_path: Path) -> None:
    box = Box(tmp_path)
    (box.overlay() / "enabled").mkdir()

    proc = box.action()

    assert proc.returncode == 1
    assert "overlay flags: 1 not removed" in lines(proc)
    assert (box.data / "overlay" / "enabled").is_dir()


def test_the_service_stage_glob_only_defines_the_functions(tmp_path: Path) -> None:
    box = Box(tmp_path)
    box.overlay("enabled")
    script = f'. "{(box.mod / "lib" / "restore.sh").as_posix()}"\ncommand -v nj_restore_all\n'

    proc = subprocess.run([harness.shell(), "-c", script], env=box.env(), capture_output=True, text=True,
                          timeout=60)

    assert proc.returncode == 0
    assert proc.stdout.strip() == "nj_restore_all"
    assert box.bridge_calls() == []
    assert (box.data / "overlay" / "enabled").exists()
    assert box.props()["persist.nightjar.mast.hook.disabled"] == "1"


def test_action_without_the_helper_names_the_guide(tmp_path: Path) -> None:
    box = Box(tmp_path)
    (box.mod / "lib" / "restore.sh").unlink()

    proc = box.action()

    assert proc.returncode == 1
    assert lines(proc) == [
        "NightJar restore",
        GUIDE_LINE,
        "  reason: the restore helper of the module is missing",
        GUIDE_PLACE,
    ]
