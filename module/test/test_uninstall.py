"""Tests for uninstall.sh and lib/orphan.sh: uninstall and orphan handling of the boot module.

The scripts run with a POSIX shell on the host. The bridge, iptables, getprop, setprop, pm,
kill, date, /proc and the remote processor folder are fakes in the test's temporary folder.
Nothing touches a device, the host firewall, a host property or a host process.
"""

from __future__ import annotations

import json
import subprocess
import sys
import time
from pathlib import Path

import harness
import test_restore
from test_restore import Box

# The fake iptables of the restore tests, plus -D (delete one rule) and -X (delete an empty chain
# that no rule jumps to).
FAKE_IPTABLES_EXT = test_restore.FAKE_IPTABLES.replace("sys.exit(2)\n", r'''
def save():
    with open(state_path, "w") as f:
        json.dump(state, f)
if len(args) >= 2 and args[0] == "-D":
    name, rule = args[1], " ".join(args[2:])
    if name not in chains or rule not in chains[name]:
        sys.exit(1)
    chains[name].remove(rule)
    save()
    sys.exit(0)
if len(args) == 2 and args[0] == "-X":
    name = args[1]
    referenced = any(r.endswith("-j " + name) or r.endswith("-g " + name)
                     for rules in chains.values() for r in rules)
    if name not in chains or chains[name] or referenced:
        sys.exit(1)
    del chains[name]
    save()
    sys.exit(0)
sys.exit(2)
''')

BRIDGE_PID = "4242"
OTHER_PID = "77"


class UBox(Box):
    """The restore test box with a data dir named nightjar-mast, a module dir with the uninstall
    helpers and fakes for pm, kill, /proc and the remote processors."""

    def __init__(self, root: Path, data_name: str = "nightjar-mast") -> None:
        super().__init__(root)
        if data_name != self.data.name:
            target = root / data_name
            self.data.rename(target)
            self.data = target
        harness.write_lf(root / "fake_iptables.py", FAKE_IPTABLES_EXT)
        for name in ("uninstall.sh", "service.sh", "lib/orphan.sh", "lib/privapp.sh"):
            harness.copy_script(name, self.mod)
        self.proc = root / "proc"
        self.remoteproc = root / "remoteproc"
        self.add_process(BRIDGE_PID, self.bridge.as_posix(), "--state-dir", self.data.as_posix(), "serve")
        self.add_process(OTHER_PID, "/system/bin/other")
        self.modem("running")
        props = self.props()
        props.update({
            "sys.boot_completed": "1",
            "persist.nightjar.mast.mode": "strict",
            "persist.nightjar.mast.bridge.api": "3",
        })
        self.save_props(props)
        self.tool("kill", (
            f'echo "$*" >> "{(root / "kill.log").as_posix()}"\n'
            f'rm -rf "{self.proc.as_posix()}/$2"\n'
        ))
        self.app_present(False)
        self.tool("pm", (
            f'n=$(cat "{(root / "pm.count").as_posix()}" 2>/dev/null || echo 0)\n'
            f'echo $((n + 1)) > "{(root / "pm.count").as_posix()}"\n'
            f'[ -f "{(root / "pm.down").as_posix()}" ] && exit 255\n'
            'if [ "$2" = "android" ]; then echo "package:/system/framework/framework-res.apk"; exit 0; fi\n'
            f'if [ -f "{(root / "app.present").as_posix()}" ]; then echo "package:/data/app/x/base.apk"; exit 0; fi\n'
            'exit 1\n'
        ))

    def add_process(self, pid: str, *argv: str) -> None:
        folder = self.proc / pid
        folder.mkdir(parents=True, exist_ok=True)
        (folder / "cmdline").write_bytes(b"\0".join(a.encode() for a in argv) + b"\0")

    def modem(self, state: str | None) -> None:
        folder = self.remoteproc / "remoteproc0"
        if state is None:
            if folder.exists():
                for f in folder.iterdir():
                    f.unlink()
                folder.rmdir()
            return
        folder.mkdir(parents=True, exist_ok=True)
        harness.write_lf(folder / "name", "mpss\n")
        harness.write_lf(folder / "state", state + "\n")

    def app_present(self, present: bool) -> None:
        flag = self.root / "app.present"
        if present:
            flag.write_text("")
        elif flag.exists():
            flag.unlink()

    def seed_data(self) -> None:
        for rel in ("overlay/enabled", "run/firewall.pid", "privapp/status", ".hidden",
                    "restore/restore-1.json", "backup/nv/item.bin"):
            path = self.data / rel
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text("x")

    def privapp_copy(self) -> Path:
        apk = self.mod / "system" / "priv-app" / "NightJarMast" / "NightJarMast.apk"
        apk.parent.mkdir(parents=True, exist_ok=True)
        apk.write_bytes(b"apk")
        return apk

    def uenv(self, **extra: str) -> dict[str, str]:
        env = self.env(
            NJ_OR_PM=(self.bin / "pm").as_posix(),
            NJ_OR_KILL=(self.bin / "kill").as_posix(),
            NJ_OR_PROC=self.proc.as_posix(),
            NJ_OR_REMOTEPROC=self.remoteproc.as_posix(),
            NJ_OR_TIMEOUT=(self.bin / "no-such-timeout").as_posix(),
            NJ_OR_POLL_S="0",
            NJ_OR_STOP_S="1",
            NJ_OR_WAIT_S="3",
            NJ_OR_BOOT_WAIT_S="3",
            # The priv-app helper, when a test loads it in the service stage, ends at once.
            NJ_PA_GETPROP=(self.bin / "getprop").as_posix(),
            NJ_PA_PM=(self.bin / "pm").as_posix(),
            NJ_PA_BOOT_WAIT_S="1",
            NJ_PA_BOOT_POLL_S="1",
        )
        env.update(extra)
        return env

    def run(self, body: str, **extra: str) -> subprocess.CompletedProcess[str]:
        libs = "".join(f'. "{(self.mod / "lib" / n).as_posix()}"\n' for n in ("restore.sh", "orphan.sh"))
        return subprocess.run([harness.shell(), "-c", libs + body], env=self.uenv(**extra),
                              capture_output=True, text=True, timeout=120)

    def job(self, trigger: str = "uninstall", **extra: str) -> subprocess.CompletedProcess[str]:
        return self.run(f'nj_orphan_job {trigger} "{self.mod.as_posix()}"\necho "rc=$?"\n', **extra)

    def uninstall_reports(self) -> list[Path]:
        folder = self.data / "restore"
        return sorted(folder.glob("uninstall-*.json")) if folder.exists() else []

    def report(self) -> dict:
        reports = self.uninstall_reports()
        assert len(reports) == 1, reports
        return json.loads(reports[0].read_text())

    def nj_chains(self) -> list[str]:
        return [name for fam in ("v4", "v6") for table in self.tables(fam).values()
                for name in table
                if name.startswith("njmast_")]


def wait_until(check, timeout: float) -> bool:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if check():
            return True
        time.sleep(0.2)
    return check()


def test_the_job_restores_everything_writes_the_report_and_keeps_only_restore_and_backup(tmp_path: Path) -> None:
    box = UBox(tmp_path)
    box.seed_data()

    proc = box.job()

    assert "rc=0" in proc.stdout, proc.stdout + proc.stderr
    assert box.bridge_calls() == [f"--state-dir {box.data.as_posix()} restore-all"]
    report = box.report()
    assert report["trigger"] == "uninstall"
    assert report["wait"] == "ready" and report["modem_wait"] == "running"
    assert report["restore"] == "restored" and report["modem"] == "restored"
    assert report["chains_left"] == 0 and report["props_left"] == 0 and report["bridges_left"] == 0
    assert report["data"] == "done" and report["all_restored"] is True
    assert report["unix_ms"] == test_restore.NOW_S * 1000
    assert sorted(p.name for p in box.data.iterdir()) == ["backup", "restore"]
    assert (box.data / "restore" / "restore-1.json").exists()
    assert (box.data / "backup" / "nv" / "item.bin").exists()


def test_no_nightjar_chain_property_or_bridge_process_remains(tmp_path: Path) -> None:
    box = UBox(tmp_path)

    box.job()

    assert box.nj_chains() == []
    for fam in ("v4", "v6"):
        assert box.tables(fam)["filter"]["oem_out"] == ["-m owner --uid-owner 1073 -j RETURN"]
        assert box.tables(fam)["mangle"]["other"] == ["-j RETURN"]
    props = box.props()
    assert not [k for k, v in props.items() if k.startswith("persist.nightjar.mast.") and v]
    assert props["persist.sys.other"] == "keep"
    assert props["sys.boot_completed"] == "1"
    assert not (box.proc / BRIDGE_PID).exists()
    assert (box.proc / OTHER_PID).exists(), "only bridge processes are stopped"
    kills = (tmp_path / "kill.log").read_text().splitlines()
    assert kills == [f"-TERM {BRIDGE_PID}"]


def test_the_orphan_job_clears_only_exact_mast_names_and_leaves_postmark_alone(tmp_path: Path) -> None:
    box = UBox(tmp_path)
    props = box.props()
    props.update({
        "persist.nightjar.mast.other": "x",
        "persist.nightjar.hook.off": "1",
        "persist.nightjar.sms.mode": "1",
    })
    box.save_props(props)

    box.job("orphan")

    after = box.props()
    assert not [k for k, v in after.items() if k.startswith("persist.nightjar.mast.") and v]
    assert after["persist.nightjar.hook.off"] == "1"
    assert after["persist.nightjar.sms.mode"] == "1"
    assert after["persist.sys.other"] == "keep"


def test_a_modem_that_does_not_run_is_waited_for_until_the_time_limit_and_the_restore_still_runs(tmp_path: Path) -> None:
    box = UBox(tmp_path)
    box.modem("offline")

    proc = box.job(NJ_OR_WAIT_S="2", NJ_OR_POLL_S="1")

    assert "rc=1" in proc.stdout
    report = box.report()
    assert report["wait"] == "timeout" and report["modem_wait"] == "stopped"
    assert report["restore"] == "restored"
    assert report["all_restored"] is False
    assert box.nj_chains() == []


def test_a_boot_that_does_not_end_is_waited_for_until_the_time_limit(tmp_path: Path) -> None:
    box = UBox(tmp_path)
    props = box.props()
    props["sys.boot_completed"] = "0"
    box.save_props(props)

    box.job(NJ_OR_WAIT_S="1", NJ_OR_POLL_S="1")

    assert box.report()["wait"] == "timeout"
    assert box.bridge_calls(), "the restore runs after the time limit"


def test_a_phone_without_a_known_modem_processor_waits_only_for_the_boot(tmp_path: Path) -> None:
    box = UBox(tmp_path)
    box.modem(None)

    box.job()

    report = box.report()
    assert report["wait"] == "ready" and report["modem_wait"] == "absent"


def test_a_second_run_after_the_cleanup_does_not_restore_again(tmp_path: Path) -> None:
    box = UBox(tmp_path)
    box.job()
    first = box.uninstall_reports()
    restore_reports = box.reports()

    proc = box.job()

    assert "rc=0" in proc.stdout, proc.stdout
    assert len(box.bridge_calls()) == 1, "the bridge program is gone; no second restore"
    assert box.reports() == restore_reports, "no extra 'not restored' report"
    second = [p for p in box.uninstall_reports() if p not in first]
    assert len(second) == 1
    report = json.loads(second[0].read_text())
    assert report["restore"] == "already_done" and report["modem"] == "already_restored"


def test_a_failed_bridge_restore_is_reported_and_the_other_steps_still_run(tmp_path: Path) -> None:
    box = UBox(tmp_path)
    box.seed_data()
    for rel in ("journal/mutations.jsonl", "stock/snapshot.json"):
        (box.data / rel).parent.mkdir(parents=True, exist_ok=True)
        (box.data / rel).write_text("x")
    box.bridge_code(1, "restore: 1 of 3 steps failed")

    proc = box.job()

    assert "rc=1" in proc.stdout
    report = box.report()
    assert report["restore"] == "partial" and report["modem"] == "partial"
    assert report["all_restored"] is False
    assert box.nj_chains() == []
    assert report["data"] == "kept_for_restore"
    # The module is removed anyway. The journal, the stock snapshot, the backups and the
    # reports stay for a new install; the rest of the data dir is deleted.
    assert sorted(p.name for p in box.data.iterdir()) == ["backup", "journal", "restore", "stock"]
    assert (box.data / "stock" / "kept-after-uninstall").exists()
    assert (box.data / "journal" / "mutations.jsonl").exists()
    assert (box.data / "stock" / "snapshot.json").exists()


def test_a_data_dir_with_another_name_is_never_cleaned(tmp_path: Path) -> None:
    box = UBox(tmp_path, data_name="data")
    box.seed_data()

    box.job()

    report = box.report()
    assert report["data"] == "refused" and report["all_restored"] is False
    assert (box.data / "privapp" / "status").exists()
    assert (box.data / ".hidden").exists()


def test_a_link_in_the_data_dir_is_removed_but_its_target_stays(tmp_path: Path) -> None:
    box = UBox(tmp_path)
    outside = tmp_path / "outside"
    outside.mkdir()
    (outside / "keep.txt").write_text("x")
    try:
        (box.data / "link").symlink_to(outside, target_is_directory=True)
    except OSError:
        return  # The host does not allow links; the shell check is the same as for a file.

    box.job()

    assert not (box.data / "link").exists()
    assert (outside / "keep.txt").exists()


def test_uninstall_script_starts_the_job_in_the_background_and_it_outlives_the_module_dir(tmp_path: Path) -> None:
    box = UBox(tmp_path)
    box.seed_data()

    proc = subprocess.run([harness.shell(), (box.mod / "uninstall.sh").as_posix()], env=box.uenv(),
                          capture_output=True, text=True, timeout=60)
    # The root manager deletes the module dir right after the script.
    for path in sorted(box.mod.rglob("*"), reverse=True):
        path.unlink() if path.is_file() else path.rmdir()

    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert wait_until(lambda: (box.data / ".hidden").exists() is False and box.uninstall_reports(), 60)
    assert box.report()["trigger"] == "uninstall"
    assert box.nj_chains() == []


def test_the_orphan_check_marks_the_module_for_removal_and_restores_when_the_app_is_gone(tmp_path: Path) -> None:
    box = UBox(tmp_path)
    apk = box.privapp_copy()
    box.seed_data()

    # Only orphan.sh is loaded, as in the service stage: the check loads the other helpers.
    proc = subprocess.run(
        [harness.shell(), "-c", f'. "{(box.mod / "lib" / "orphan.sh").as_posix()}"\n'
                                f'nj_orphan_check "{box.mod.as_posix()}"\necho "rc=$?"\n'],
        env=box.uenv(), capture_output=True, text=True, timeout=120)

    assert "rc=0" in proc.stdout, proc.stdout + proc.stderr
    assert (box.mod / "remove").exists()
    report = box.report()
    assert report["trigger"] == "orphan"
    assert report["privapp_copy"] == "removed"
    assert not apk.exists()
    assert sorted(p.name for p in box.data.iterdir()) == ["backup", "restore"]


def test_the_orphan_check_does_nothing_while_the_app_is_installed(tmp_path: Path) -> None:
    box = UBox(tmp_path)
    box.app_present(True)

    box.run(f'nj_orphan_check "{box.mod.as_posix()}"\n')

    assert not (box.mod / "remove").exists()
    assert box.bridge_calls() == []
    assert box.uninstall_reports() == []


def test_the_orphan_check_does_nothing_when_the_package_manager_does_not_answer(tmp_path: Path) -> None:
    box = UBox(tmp_path)
    (tmp_path / "pm.down").write_text("")

    box.run(f'nj_orphan_check "{box.mod.as_posix()}"\n')

    assert not (box.mod / "remove").exists()
    assert box.bridge_calls() == []


def test_the_orphan_check_decides_on_one_read_of_the_package_manager(tmp_path: Path) -> None:
    box = UBox(tmp_path)

    box.run(f'nj_orphan_check "{box.mod.as_posix()}"\n')

    assert (box.mod / "remove").exists()


def test_the_orphan_check_does_nothing_before_the_boot_ends_or_for_a_disabled_module(tmp_path: Path) -> None:
    box = UBox(tmp_path)
    props = box.props()
    props["sys.boot_completed"] = ""
    box.save_props(props)

    box.run(f'nj_orphan_check "{box.mod.as_posix()}"\n', NJ_OR_BOOT_WAIT_S="1", NJ_OR_POLL_S="1")
    assert not (box.mod / "remove").exists()

    props["sys.boot_completed"] = "1"
    box.save_props(props)
    (box.mod / "disable").write_text("")
    box.run(f'nj_orphan_check "{box.mod.as_posix()}"\n')
    assert not (box.mod / "remove").exists()
    assert box.bridge_calls() == []


def test_the_service_stage_starts_the_orphan_check(tmp_path: Path) -> None:
    box = UBox(tmp_path)
    # The priv-app helper has its own tests; here it would only start its own boot job.
    (box.mod / "lib" / "privapp.sh").unlink()

    proc = subprocess.run([harness.shell(), (box.mod / "service.sh").as_posix()], env=box.uenv(),
                          capture_output=True, text=True, timeout=60)

    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert wait_until(lambda: bool(box.uninstall_reports()), 60)
    assert (box.mod / "remove").exists()
    assert box.report()["trigger"] == "orphan"


if __name__ == "__main__":
    sys.exit(subprocess.call([sys.executable, "-m", "pytest", __file__]))
