"""Tests for lib/firewall.sh, the egress firewall chains.

The helper runs with a POSIX shell on the host against a fake iptables: a small Python model of
the filter table that keeps its chains in a JSON file. stat is a fake that prints the uid of an
app data folder from a file. Nothing touches a device or the host firewall.
"""

from __future__ import annotations

import json
import os
import subprocess
import sys
import time
from pathlib import Path

import harness

APP_UID = "10234"

# The fake iptables. Arguments: <state.json> <log> [-w] <command> <chain> [rule...]
FAKE_IPTABLES = r'''
import json, os, sys, time

state_path, log_path = sys.argv[1], sys.argv[2]
args = [a for a in sys.argv[3:] if a != "-w"]
BUILTIN = {"ACCEPT", "DROP", "REJECT", "RETURN", "NFLOG", "LOG"}

lock = state_path + ".lock"
deadline = time.time() + 20
while True:
    try:
        fd = os.open(lock, os.O_CREAT | os.O_EXCL | os.O_WRONLY)
        os.close(fd)
        break
    except FileExistsError:
        if time.time() > deadline:
            sys.exit(4)
        time.sleep(0.01)

def done(code, state=None):
    if state is not None:
        tmp = state_path + ".tmp"
        with open(tmp, "w") as f:
            json.dump(state, f)
        os.replace(tmp, state_path)
    os.remove(lock)
    sys.exit(code)

with open(state_path) as f:
    state = json.load(f)
with open(log_path, "a") as f:
    f.write(" ".join(args) + "\n")
chains = state["chains"]

def target_ok(rule):
    for flag in ("-j", "-g"):
        if flag in rule:
            i = rule.index(flag)
            if i + 1 >= len(rule):
                return False
            t = rule[i + 1]
            if t not in BUILTIN and t not in chains:
                return False
    return True

if not args:
    done(2)
op, rest = args[0], args[1:]
if op == "-S":
    names = rest[:1] or list(chains)
    for n in names:
        if n not in chains:
            print("iptables: No chain/target/match by that name.", file=sys.stderr)
            done(1)
        print("-N " + n)
        for r in chains[n]:
            print("-A " + n + " " + " ".join(r))
    done(0)
if not rest:
    done(2)
chain, rule = rest[0], rest[1:]
if op == "-N":
    if chain in chains:
        done(1)
    chains[chain] = []
    done(0, state)
if chain not in chains:
    print("iptables: No chain/target/match by that name.", file=sys.stderr)
    done(1)
if op == "-F":
    chains[chain] = []
    done(0, state)
if op == "-X":
    referenced = any(chain in r for rules in chains.values() for r in rules)
    if chains[chain] or referenced:
        done(1)
    del chains[chain]
    done(0, state)
if op == "-I":
    pos = 0
    if rule and rule[0].isdigit():
        pos = int(rule[0]) - 1
        rule = rule[1:]
    if not target_ok(rule):
        done(2)
    chains[chain].insert(pos, rule)
    done(0, state)
if not target_ok(rule):
    done(2)
if op == "-A":
    chains[chain].append(rule)
    done(0, state)
if op == "-C":
    done(0 if rule in chains[chain] else 1)
if op == "-D":
    if rule not in chains[chain]:
        done(1)
    chains[chain].remove(rule)
    done(0, state)
done(2)
'''

NETD_RULE = ["-m", "owner", "--uid-owner", "1073", "-j", "RETURN"]


class Fw:
    """A fake filter table per family, fake stat, user folders and a module dir."""

    def __init__(self, root: Path, ipv6: bool = True, oem_out: bool = True) -> None:
        self.root = root
        self.mod = root / "modpath"
        self.data = root / "data"
        self.users = root / "user"
        self.bin = root / "bin"
        harness.copy_script("lib/firewall.sh", self.mod)
        self.bin.mkdir(parents=True)
        self.data.mkdir(parents=True)
        self.users.mkdir(parents=True)
        harness.write_lf(root / "fake_iptables.py", FAKE_IPTABLES)
        families = ("v4", "v6") if ipv6 else ("v4",)
        for fam in families:
            chains = {"OUTPUT": [["-j", "oem_out"]]} if oem_out else {"OUTPUT": []}
            if oem_out:
                chains["oem_out"] = [list(NETD_RULE)]
            chains["fw_OUTPUT"] = []
            self.save(fam, {"chains": chains})
            self._tool(f"iptables-{fam}", (
                f'exec "{Path(sys.executable).as_posix()}" "{(root / "fake_iptables.py").as_posix()}" '
                f'"{self.state_file(fam).as_posix()}" "{(root / f"log-{fam}.txt").as_posix()}" "$@"\n'
            ))
        self._tool("stat", 'cat "$3/.uid" 2>/dev/null\n')
        self.ipv6 = ipv6
        # The fake event wait of the watch: it blocks on a fifo. A line "event" is an event, any
        # other line (or no writer) means that the shell cannot wait.
        self.fifo = root / "events.fifo"
        subprocess.run([harness.shell(), "-c", f'mkfifo "{self.fifo.as_posix()}"'], check=True, timeout=30)
        self._tool("wait-event", (
            f'read -r line < "{self.fifo.as_posix()}" || exit 1\n'
            '[ "$line" = event ]\n'
        ))

    def _tool(self, name: str, body: str) -> None:
        path = self.bin / name
        harness.write_lf(path, "#!/bin/sh\n" + body)
        path.chmod(0o755)

    def state_file(self, fam: str) -> Path:
        return self.root / f"state-{fam}.json"

    def save(self, fam: str, state: dict) -> None:
        self.state_file(fam).write_text(json.dumps(state))

    def chains(self, fam: str = "v4") -> dict[str, list[list[str]]]:
        return json.loads(self.state_file(fam).read_text())["chains"]

    def add_package(self, package: str, uid: str, user: int = 0) -> None:
        folder = self.users / str(user) / package
        folder.mkdir(parents=True, exist_ok=True)
        (folder / ".uid").write_text(uid)

    def env(self, **extra: str) -> dict[str, str]:
        v6 = (self.bin / "iptables-v6").as_posix() if self.ipv6 else (self.bin / "missing").as_posix()
        return dict(
            os.environ,
            NJ_DATA_DIR=self.data.as_posix(),
            NJ_FW_IPTABLES=(self.bin / "iptables-v4").as_posix(),
            NJ_FW_IP6TABLES=v6,
            NJ_FW_STAT=(self.bin / "stat").as_posix(),
            NJ_FW_USER_ROOT=self.users.as_posix(),
            NJ_FW_WAIT=(self.bin / "wait-event").as_posix(),
            **extra,
        )

    def wake(self, line: str = "event") -> None:
        """Sends one event to the watch, as the kernel would. Blocks until the watch reads it."""
        subprocess.run([harness.shell(), "-c", f'echo {line} > "{self.fifo.as_posix()}"'],
                       check=True, timeout=60)

    def run(self, body: str, **extra: str) -> subprocess.CompletedProcess[str]:
        script = f'. "{(self.mod / "lib" / "firewall.sh").as_posix()}"\n{body}\n'
        return subprocess.run([harness.shell(), "-c", script], env=self.env(**extra),
                              capture_output=True, text=True, timeout=120)

    def ipt(self, fam: str, *args: str) -> str:
        """A shell line that runs the fake iptables, as the bridge or netd would."""
        return f'"{(self.bin / f"iptables-{fam}").as_posix()}" -w ' + " ".join(args)

    def status(self) -> dict[str, str]:
        text = (self.data / "firewall" / "status").read_text()
        return dict(line.split("=", 1) for line in text.splitlines())


def all_rules(chains: dict[str, list[list[str]]], names: tuple[str, ...]) -> list[list[str]]:
    return [r for n in names if n in chains for r in chains[n]]


NJ = ("njmast_out", "njmast_app_allow", "njmast_tel", "njmast_obs")


def tail(uid: str, group: str = "42") -> list[list[str]]:
    """The tail of njmast_app_allow for one app uid: log to the reject group (default 42), then reject."""
    owner = ["-m", "owner", "--uid-owner", uid]
    return [[*owner, "-j", "NFLOG", "--nflog-group", group], [*owner, "-j", "REJECT"]]


def obs_rules(group: str = "41") -> list[list[str]]:
    return [
        ["-m", "owner", "--uid-owner", uid, "-m", "conntrack", "--ctstate", "NEW", "-j", "NFLOG",
         "--nflog-group", group]
        for uid in ("1000", "1001", "1021")
    ]


def write_groups(fw: "Fw", text: str) -> None:
    (fw.data / "firewall").mkdir(exist_ok=True)
    harness.write_lf(fw.data / "firewall" / "nflog-groups", text)


def allow_rule(uid: str, ip: str, host: str) -> list[str]:
    """An allow rule in the form the bridge adds and the L2 egress check reads."""
    return ["-m", "owner", "--uid-owner", uid, "-d", ip, "-p", "tcp", "--dport", "443",
            "-m", "comment", "--comment", f"nj-allow:{host}", "-j", "RETURN"]


def test_tick_creates_the_four_chains_for_both_families(tmp_path: Path) -> None:
    fw = Fw(tmp_path)
    fw.add_package("dev.nightjar.mast", APP_UID)

    proc = fw.run("nj_fw_tick 1")

    assert proc.returncode == 0, proc.stderr
    for fam in ("v4", "v6"):
        chains = fw.chains(fam)
        for name in NJ:
            assert name in chains, (fam, name)
    assert fw.status()["state"] == "ok"


def test_only_one_jump_is_added_to_netd_chains(tmp_path: Path) -> None:
    fw = Fw(tmp_path)
    fw.add_package("dev.nightjar.mast", APP_UID)

    fw.run("nj_fw_tick 1; nj_fw_tick 1; nj_fw_tick 0")

    for fam in ("v4", "v6"):
        chains = fw.chains(fam)
        assert chains["oem_out"] == [NETD_RULE, ["-j", "njmast_out"]], "netd rule kept, one jump appended"
        assert chains["OUTPUT"] == [["-j", "oem_out"]]
        assert chains["fw_OUTPUT"] == []


def test_njmast_out_sends_app_to_allow_core_users_to_obs_then_tel_then_obs(tmp_path: Path) -> None:
    fw = Fw(tmp_path)
    fw.add_package("dev.nightjar.mast", APP_UID)

    fw.run("nj_fw_tick 1")

    assert fw.chains()["njmast_out"] == [
        ["-m", "owner", "--uid-owner", APP_UID, "-j", "njmast_app_allow"],
        ["-m", "owner", "--uid-owner", "0-9999", "-g", "njmast_obs"],
        ["-j", "njmast_tel"],
        ["-j", "njmast_obs"],
    ]


def test_app_allow_ends_with_log_group_42_and_reject(tmp_path: Path) -> None:
    fw = Fw(tmp_path)
    fw.add_package("dev.nightjar.mast", APP_UID)

    fw.run("nj_fw_tick 1")

    assert fw.chains()["njmast_app_allow"] == tail(APP_UID)


def test_bridge_allow_rules_stay_above_the_tail_across_ticks(tmp_path: Path) -> None:
    fw = Fw(tmp_path)
    fw.add_package("dev.nightjar.mast", APP_UID)
    allow = allow_rule(APP_UID, "192.0.2.10", "tiles.example.org")

    fw.run("nj_fw_tick 1\n" + fw.ipt("v4", "-I", "njmast_app_allow", "1", *allow) + "\nnj_fw_tick 1")

    assert fw.chains()["njmast_app_allow"] == [allow, *tail(APP_UID)]


def test_every_app_chain_rule_has_the_owner_match_the_egress_check_reads(tmp_path: Path) -> None:
    fw = Fw(tmp_path)
    fw.add_package("dev.nightjar.mast", APP_UID)
    fw.add_package("dev.nightjar.mast", "1010234", user=10)
    allow = allow_rule(APP_UID, "192.0.2.10", "tiles.example.org")

    fw.run("nj_fw_tick 1\n" + fw.ipt("v4", "-I", "njmast_app_allow", "1", *allow) + "\nnj_fw_tick 1")

    rules = fw.chains()["njmast_app_allow"]
    assert rules == [allow, *tail(APP_UID), *tail("1010234")]
    for rule in rules:
        assert rule[:3] == ["-m", "owner", "--uid-owner"] and rule[3] in (APP_UID, "1010234"), rule
    allows = [r for r in rules if r[-1] == "RETURN"]
    assert all("--comment" in r and r[r.index("--comment") + 1].startswith("nj-allow:") for r in allows)


def test_a_gone_app_uid_loses_its_tail_and_bridge_rules_stay(tmp_path: Path) -> None:
    fw = Fw(tmp_path)
    fw.add_package("dev.nightjar.mast", APP_UID)
    allow = allow_rule(APP_UID, "192.0.2.10", "tiles.example.org")
    uid_file = (fw.users / "0" / "dev.nightjar.mast" / ".uid").as_posix()

    fw.run("nj_fw_tick 1\n" + fw.ipt("v4", "-I", "njmast_app_allow", "1", *allow)
           + f"\necho 10999 > '{uid_file}'\nnj_fw_tick 1")

    rules = fw.chains()["njmast_app_allow"]
    assert rules == [allow, *tail("10999")]
    assert fw.chains()["njmast_out"][0] == ["-m", "owner", "--uid-owner", "10999", "-j", "njmast_app_allow"]


def test_no_app_uid_means_no_tail(tmp_path: Path) -> None:
    fw = Fw(tmp_path)

    fw.run("nj_fw_tick 1")

    assert fw.chains()["njmast_app_allow"] == []


def test_a_lost_log_rule_is_restored_above_the_reject(tmp_path: Path) -> None:
    fw = Fw(tmp_path)
    fw.add_package("dev.nightjar.mast", APP_UID)

    fw.run("nj_fw_tick 1\n" + fw.ipt("v4", "-D", "njmast_app_allow", *tail(APP_UID)[0])
           + "\nnj_fw_tick 1")

    assert fw.chains()["njmast_app_allow"] == tail(APP_UID)


def test_a_flushed_app_chain_gets_its_tail_back_on_the_full_tick(tmp_path: Path) -> None:
    fw = Fw(tmp_path)
    fw.add_package("dev.nightjar.mast", APP_UID)

    fw.run("nj_fw_tick 1\n" + fw.ipt("v4", "-F", "njmast_app_allow") + "\nnj_fw_tick 1")

    assert fw.chains()["njmast_app_allow"] == tail(APP_UID)


def test_obs_logs_new_connections_of_system_radio_and_gps(tmp_path: Path) -> None:
    fw = Fw(tmp_path)

    fw.run("nj_fw_tick 1")

    assert fw.chains()["njmast_obs"] == [
        ["-m", "owner", "--uid-owner", uid, "-m", "conntrack", "--ctstate", "NEW", "-j", "NFLOG", "--nflog-group", "41"]
        for uid in ("1000", "1001", "1021")
    ]


def test_the_groups_file_sets_both_groups(tmp_path: Path) -> None:
    fw = Fw(tmp_path)
    fw.add_package("dev.nightjar.mast", APP_UID)
    write_groups(fw, "51 52\n")

    fw.run("nj_fw_tick 1")

    assert fw.chains()["njmast_app_allow"] == tail(APP_UID, "52")
    assert fw.chains()["njmast_obs"] == obs_rules("51")


def test_the_watch_arguments_are_used_when_there_is_no_groups_file(tmp_path: Path) -> None:
    fw = Fw(tmp_path)
    fw.add_package("dev.nightjar.mast", APP_UID)

    fw.run("NJ_FW_ARG_OBS=61\nNJ_FW_ARG_APP=62\nnj_fw_tick 1")

    assert fw.chains()["njmast_app_allow"] == tail(APP_UID, "62")
    assert fw.chains()["njmast_obs"] == obs_rules("61")


def test_a_bad_groups_file_falls_back_to_the_generic_groups(tmp_path: Path) -> None:
    for text in ("41\n", "7 7\n", "0 9\n", "70000 9\n", "a b\n", "1 2 3\n", ""):
        fw = Fw(tmp_path / f"case-{abs(hash(text))}")
        fw.add_package("dev.nightjar.mast", APP_UID)
        write_groups(fw, text)

        fw.run("nj_fw_tick 1")

        assert fw.chains()["njmast_app_allow"] == tail(APP_UID), text
        assert fw.chains()["njmast_obs"] == obs_rules(), text


def test_a_changed_groups_file_moves_the_rules_and_drops_the_old_log_rule(tmp_path: Path) -> None:
    fw = Fw(tmp_path)
    fw.add_package("dev.nightjar.mast", APP_UID)
    allow = allow_rule(APP_UID, "192.0.2.10", "tiles.example.org")

    fw.run("nj_fw_tick 1\n" + fw.ipt("v4", "-I", "njmast_app_allow", "1", *allow)
           + "\nprintf '51 52\\n' > \"" + (fw.data / "firewall" / "nflog-groups").as_posix()
           + "\"\nnj_fw_tick 1")

    # The bridge allow rule stays on top. The old log rule is gone and the new one is in place.
    assert fw.chains()["njmast_app_allow"] == [allow, *tail(APP_UID, "52")]
    assert fw.chains()["njmast_obs"] == obs_rules("51")
    assert fw.chains("v6")["njmast_app_allow"] == tail(APP_UID, "52")


def test_obs_adds_the_listed_analytics_packages(tmp_path: Path) -> None:
    fw = Fw(tmp_path)
    fw.add_package("com.example.analytics", "10500")
    fw.add_package("com.example.analytics", "1010500", user=10)
    (fw.data / "firewall").mkdir()
    harness.write_lf(fw.data / "firewall" / "obs-packages",
                     "com.example.analytics\nbad name\n../escape\ncom.example.missing\n\n")

    fw.run("nj_fw_tick 1")

    uids = [r[3] for r in fw.chains()["njmast_obs"]]
    assert uids == ["1000", "1001", "1021", "10500", "1010500"]
    assert fw.status()["obs_dropped"] == "2"


def test_obs_list_is_capped(tmp_path: Path) -> None:
    fw = Fw(tmp_path)
    (fw.data / "firewall").mkdir()
    names = [f"com.example.p{i}" for i in range(70)]
    for i, name in enumerate(names):
        fw.add_package(name, str(20000 + i))
    harness.write_lf(fw.data / "firewall" / "obs-packages", "\n".join(names) + "\n")

    fw.run("nj_fw_tick 1")

    assert len(fw.chains()["njmast_obs"]) == 3 + 64
    assert fw.status()["obs_dropped"] == "6"


def test_no_module_rule_accepts_or_drops(tmp_path: Path) -> None:
    fw = Fw(tmp_path)
    fw.add_package("dev.nightjar.mast", APP_UID)

    fw.run("nj_fw_tick 1")

    for fam in ("v4", "v6"):
        for rule in all_rules(fw.chains(fam), NJ):
            assert "ACCEPT" not in rule and "DROP" not in rule, rule


def test_tel_is_empty_by_default_and_keeps_bridge_rules(tmp_path: Path) -> None:
    fw = Fw(tmp_path)
    fw.add_package("dev.nightjar.mast", APP_UID)
    drop = ["-m", "owner", "--uid-owner", "10500", "-j", "DROP"]

    first = fw.run("nj_fw_tick 1")
    assert first.returncode == 0
    assert fw.chains()["njmast_tel"] == []

    fw.run("nj_fw_tick 1\n" + fw.ipt("v4", "-A", "njmast_tel", *drop) + "\nnj_fw_tick 1\nnj_fw_tick 0")

    assert fw.chains()["njmast_tel"] == [drop]


def test_core_system_users_never_reach_the_tel_chain(tmp_path: Path) -> None:
    fw = Fw(tmp_path)
    fw.add_package("dev.nightjar.mast", APP_UID)

    fw.run("nj_fw_tick 1")

    out = fw.chains()["njmast_out"]
    goto = out.index(["-m", "owner", "--uid-owner", "0-9999", "-g", "njmast_obs"])
    tel = out.index(["-j", "njmast_tel"])
    assert goto < tel, "phone, IMS and emergency traffic (uid below 10000) goes to njmast_obs first and never to njmast_tel"


def test_app_in_two_users_gets_two_rules(tmp_path: Path) -> None:
    fw = Fw(tmp_path)
    fw.add_package("dev.nightjar.mast", APP_UID)
    fw.add_package("dev.nightjar.mast", "1010234", user=10)

    fw.run("nj_fw_tick 1")

    jumps = [r for r in fw.chains()["njmast_out"] if r[-1] == "njmast_app_allow"]
    assert [r[3] for r in jumps] == [APP_UID, "1010234"]


def test_unknown_app_uid_leaves_the_app_rule_out_and_says_so(tmp_path: Path) -> None:
    fw = Fw(tmp_path)
    fw.add_package("dev.nightjar.mast", "1000")  # not an app uid: ignored

    fw.run("nj_fw_tick 1")

    assert all(r[-1] != "njmast_app_allow" for r in fw.chains()["njmast_out"])
    assert fw.status()["app_uids"] == "none"


def test_a_new_app_uid_rebuilds_njmast_out_on_the_full_tick(tmp_path: Path) -> None:
    fw = Fw(tmp_path)

    fw.run(f"nj_fw_tick 1\nmkdir -p '{(fw.users / '0' / 'dev.nightjar.mast').as_posix()}'\n"
           f"echo {APP_UID} > '{(fw.users / '0' / 'dev.nightjar.mast' / '.uid').as_posix()}'\nnj_fw_tick 1")

    assert fw.chains()["njmast_out"][0] == ["-m", "owner", "--uid-owner", APP_UID, "-j", "njmast_app_allow"]
    assert fw.status()["app_uids"] == APP_UID


def test_without_oem_out_nothing_is_created_and_the_state_is_waiting(tmp_path: Path) -> None:
    fw = Fw(tmp_path, oem_out=False)

    fw.run("nj_fw_tick 1")

    assert set(fw.chains()) == {"OUTPUT", "fw_OUTPUT"}
    assert fw.status()["state"] == "waiting"


def test_chains_are_built_when_oem_out_appears(tmp_path: Path) -> None:
    fw = Fw(tmp_path, oem_out=False)

    fw.run("nj_fw_tick 1\n" + fw.ipt("v4", "-N", "oem_out") + "\n" + fw.ipt("v6", "-N", "oem_out") + "\nnj_fw_tick 0")

    assert fw.chains()["oem_out"] == [["-j", "njmast_out"]]
    assert fw.status()["state"] == "ok"


def test_netd_rebuild_is_repaired_on_a_quick_tick(tmp_path: Path) -> None:
    fw = Fw(tmp_path)
    fw.add_package("dev.nightjar.mast", APP_UID)

    fw.run("nj_fw_tick 1\n" + fw.ipt("v4", "-F", "oem_out") + "\n" + fw.ipt("v4", "-A", "oem_out", *NETD_RULE)
           + "\nnj_fw_tick 0")

    assert fw.chains()["oem_out"] == [NETD_RULE, ["-j", "njmast_out"]]
    assert fw.status()["reattach"] == "1"


def test_lost_chains_are_rebuilt_on_a_quick_tick(tmp_path: Path) -> None:
    fw = Fw(tmp_path)
    fw.add_package("dev.nightjar.mast", APP_UID)
    teardown_v4 = "\n".join(
        [fw.ipt("v4", "-D", "oem_out", "-j", "njmast_out")]
        + [fw.ipt("v4", "-F", c) for c in NJ] + [fw.ipt("v4", "-X", c) for c in NJ]
    )

    fw.run("nj_fw_tick 1\n" + teardown_v4 + "\nnj_fw_tick 0")

    chains = fw.chains()
    assert chains["oem_out"] == [NETD_RULE, ["-j", "njmast_out"]]
    assert chains["njmast_out"][0][3] == APP_UID
    assert chains["njmast_app_allow"] == tail(APP_UID)


def test_missing_ip6tables_still_protects_ipv4(tmp_path: Path) -> None:
    fw = Fw(tmp_path, ipv6=False)
    fw.add_package("dev.nightjar.mast", APP_UID)

    fw.run("nj_fw_tick 1")

    status = fw.status()
    assert status["state"] == "ok"
    assert status["v6"] == "unavailable"
    assert fw.chains()["oem_out"][-1] == ["-j", "njmast_out"]


def test_teardown_removes_every_nightjar_rule_and_nothing_else(tmp_path: Path) -> None:
    fw = Fw(tmp_path)
    fw.add_package("dev.nightjar.mast", APP_UID)

    fw.run("nj_fw_tick 1\n" + fw.ipt("v4", "-A", "oem_out", "-j", "njmast_out") + "\nnj_fw_teardown_all")

    for fam in ("v4", "v6"):
        chains = fw.chains(fam)
        assert not any(name in chains for name in NJ), fam
        assert chains["oem_out"] == [NETD_RULE], "duplicate jumps removed, netd rule kept"
        assert chains["OUTPUT"] == [["-j", "oem_out"]]
    assert fw.status()["state"] == "removed"


OTHER = ("nj_out", "nj_app_allow", "nj_tel", "nj_obs", "nj_postmark")


def add_other_app_chains(fw: Fw) -> None:
    """Chains under the shared nj_ prefix, which Mast did not make."""
    for fam in ("v4", "v6"):
        state = fw.state_file(fam)
        data = json.loads(state.read_text())
        chains = data["chains"]
        for name in OTHER:
            chains[name] = [["-j", "RETURN"]]
        chains["oem_out"].append(["-j", "nj_out"])
        state.write_text(json.dumps(data))


def test_a_tick_never_touches_chains_with_the_shared_nj_prefix(tmp_path: Path) -> None:
    fw = Fw(tmp_path)
    fw.add_package("dev.nightjar.mast", APP_UID)
    add_other_app_chains(fw)

    fw.run("nj_fw_tick 1")

    for fam in ("v4", "v6"):
        chains = fw.chains(fam)
        for name in OTHER:
            assert chains[name] == [["-j", "RETURN"]], (fam, name)
        assert chains["oem_out"] == [NETD_RULE, ["-j", "nj_out"], ["-j", "njmast_out"]]
        for name in NJ:
            assert name in chains, (fam, name)


def test_teardown_never_touches_chains_with_the_shared_nj_prefix(tmp_path: Path) -> None:
    fw = Fw(tmp_path)
    add_other_app_chains(fw)

    fw.run("nj_fw_teardown_all")

    for fam in ("v4", "v6"):
        chains = fw.chains(fam)
        for name in OTHER:
            assert name in chains, (fam, name)
        assert chains["oem_out"] == [NETD_RULE, ["-j", "nj_out"]]


def test_teardown_without_chains_is_harmless(tmp_path: Path) -> None:
    fw = Fw(tmp_path)

    proc = fw.run("nj_fw_teardown_all; echo rc=$?")

    assert "rc=0" in proc.stdout
    assert fw.chains()["oem_out"] == [NETD_RULE]


def test_uninstall_script_removes_every_nightjar_rule_and_keeps_netd_rules(tmp_path: Path) -> None:
    fw = Fw(tmp_path)
    fw.add_package("dev.nightjar.mast", APP_UID)
    fw.run("nj_fw_tick 1")
    assert fw.chains()["oem_out"][-1] == ["-j", "njmast_out"]
    harness.copy_script("uninstall.sh", fw.mod)

    proc = subprocess.run([harness.shell(), (fw.mod / "uninstall.sh").as_posix()], env=fw.env(),
                          capture_output=True, text=True, timeout=120)

    assert proc.returncode == 0, proc.stdout + proc.stderr
    for fam in ("v4", "v6"):
        chains = fw.chains(fam)
        assert not any(name in chains for name in NJ), fam
        assert chains["oem_out"] == [NETD_RULE]
    assert fw.status()["state"] == "removed"


def test_uninstall_script_stops_a_running_watch(tmp_path: Path) -> None:
    fw = Fw(tmp_path)
    fw.add_package("dev.nightjar.mast", APP_UID)
    harness.copy_script("uninstall.sh", fw.mod)
    pid_file = fw.data / "run" / "firewall.pid"
    # The watch writes its own shell pid, as the service stage does, so kill and /proc agree.
    script = (f'. "{(fw.mod / "lib" / "firewall.sh").as_posix()}"\n'
              f'mkdir -p "{pid_file.parent.as_posix()}"\necho "$$ $(nj_fw_starttime $$)" > "{pid_file.as_posix()}"\n'
              f'nj_fw_watch "{fw.mod.as_posix()}"\n')
    watch = subprocess.Popen([harness.shell(), "-c", script], env=fw.env(),
                             stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    try:
        assert wait_until(lambda: fw.chains()["oem_out"][-1] == ["-j", "njmast_out"], 30)

        proc = subprocess.run([harness.shell(), (fw.mod / "uninstall.sh").as_posix()], env=fw.env(),
                              capture_output=True, text=True, timeout=120)

        assert proc.returncode == 0, proc.stdout + proc.stderr
        assert not pid_file.exists()
        time.sleep(1.5)
        assert not any(name in fw.chains() for name in NJ), "no rule comes back after the uninstall"
    finally:
        watch.kill()
        watch.wait(timeout=30)


def test_uninstall_script_without_the_firewall_helper_exits_cleanly(tmp_path: Path) -> None:
    mod = tmp_path / "mod"
    harness.copy_script("uninstall.sh", mod)

    proc = subprocess.run([harness.shell(), (mod / "uninstall.sh").as_posix()],
                          env=dict(os.environ, NJ_DATA_DIR=(tmp_path / "data").as_posix()),
                          capture_output=True, text=True, timeout=60)

    assert proc.returncode == 0, proc.stdout + proc.stderr


def wait_until(check, timeout: float) -> bool:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            if check():
                return True
        except (OSError, ValueError, KeyError):
            pass
        time.sleep(0.1)
    return False


def test_watch_reattaches_after_an_event_and_tears_down_on_disable(tmp_path: Path) -> None:
    fw = Fw(tmp_path)
    fw.add_package("dev.nightjar.mast", APP_UID)
    script = f'. "{(fw.mod / "lib" / "firewall.sh").as_posix()}"\nnj_fw_watch "{fw.mod.as_posix()}"\n'
    proc = subprocess.Popen([harness.shell(), "-c", script], env=fw.env(),
                            stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    try:
        assert wait_until(lambda: fw.chains()["oem_out"][-1] == ["-j", "njmast_out"], 30)

        # netd restarts and rebuilds oem_out without the jump.
        subprocess.run([harness.shell(), "-c", fw.ipt("v4", "-F", "oem_out") + "\n"
                        + fw.ipt("v4", "-A", "oem_out", *NETD_RULE)], check=True, timeout=30)
        # The watch blocks until netd comes back. Without an event it does not look again.
        time.sleep(0.5)
        assert fw.chains()["oem_out"] == [NETD_RULE]
        fw.wake()
        assert wait_until(lambda: fw.chains()["oem_out"] == [NETD_RULE, ["-j", "njmast_out"]], 10)

        (fw.mod / "disable").write_text("")
        fw.wake()
        proc.wait(timeout=30)
    finally:
        if proc.poll() is None:
            proc.kill()
            proc.wait(timeout=10)
    assert proc.returncode == 0
    for fam in ("v4", "v6"):
        chains = fw.chains(fam)
        assert not any(name in chains for name in NJ)
        assert chains["oem_out"] == [NETD_RULE]


def test_service_stage_starts_one_watch(tmp_path: Path) -> None:
    fw = Fw(tmp_path)
    fw.add_package("dev.nightjar.mast", APP_UID)
    harness.copy_script("service.sh", fw.mod)
    env = fw.env()
    try:
        proc = subprocess.run([harness.shell(), (fw.mod / "service.sh").as_posix()], env=env,
                              capture_output=True, text=True, timeout=60)
        assert proc.returncode == 0, proc.stderr
        assert wait_until(lambda: fw.chains()["oem_out"][-1] == ["-j", "njmast_out"], 30)
        pid_file = fw.data / "run" / "firewall.pid"
        assert pid_file.read_text().split()[0].isdigit()
    finally:
        (fw.mod / "disable").write_text("")
        fw.wake()
    assert wait_until(lambda: "njmast_out" not in fw.chains(), 30), "the watch stops and tears down"


def test_service_stage_of_a_disabled_module_starts_nothing(tmp_path: Path) -> None:
    fw = Fw(tmp_path)
    harness.copy_script("service.sh", fw.mod)
    (fw.mod / "disable").write_text("")

    proc = subprocess.run([harness.shell(), (fw.mod / "service.sh").as_posix()], env=fw.env(),
                          capture_output=True, text=True, timeout=60)

    assert proc.returncode == 0
    assert "njmast_out" not in fw.chains()
    assert not (fw.data / "run" / "firewall.pid").exists()


def test_watch_stops_and_says_so_when_the_shell_cannot_wait(tmp_path: Path) -> None:
    fw = Fw(tmp_path)
    fw.add_package("dev.nightjar.mast", APP_UID)
    script = f'. "{(fw.mod / "lib" / "firewall.sh").as_posix()}"\nnj_fw_watch "{fw.mod.as_posix()}"\n'
    proc = subprocess.Popen([harness.shell(), "-c", script], env=fw.env(),
                            stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    try:
        assert wait_until(lambda: fw.chains()["oem_out"][-1] == ["-j", "njmast_out"], 30)

        fw.wake("stop")
        proc.wait(timeout=30)
    finally:
        if proc.poll() is None:
            proc.kill()
            proc.wait(timeout=10)

    assert proc.returncode == 0
    assert fw.status()["state"] == "no_events"
    assert not (fw.data / "run" / "firewall.pid").exists()
