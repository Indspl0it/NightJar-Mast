"""Device test of the egress firewall: the app reaches its download hosts and nothing else.

It runs only on a lab phone with root, the boot module and a debug or release build of the app.
Set NJ_LAB_SERIAL to the adb serial of the lab phone. Without it every test is skipped, so a
personal phone is never used. The test changes no setting: it runs the app's own download jobs and
one connection attempt as the app user.

What it proves:
  1. The module chains are attached: oem_out jumps to njmast_out, and njmast_out sends the app user to
     njmast_app_allow, whose tail logs to NFLOG group 42 and rejects.
  2. A download by the app succeeds: after the app runs its download jobs, the packet counter of
     a TCP 443 allow rule in njmast_app_allow goes up.
  3. A connection from the app user to a host that is not on the allow-list fails, and the log
     rule (NFLOG group 42) of the app user counts it.
"""

from __future__ import annotations

import os
import re
import sys
import time
from dataclasses import dataclass
from pathlib import Path

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parents[3] / "quality" / "host" / "common"))
import adb  # noqa: E402  (the shared helper of the host tests)

PACKAGE = "dev.nightjar.mast"
# A host that is not on the downloader allow-list. Only the TCP handshake is tried.
BLOCKED_HOST = "example.com"
# The longest wait for the app's download, in seconds.
DOWNLOAD_WAIT_S = int(os.environ.get("NJ_EGRESS_DOWNLOAD_WAIT_S", "180"))
POLL_S = 5
NFLOG_APP_GROUP = 42


def lab_serial() -> str:
    serial = os.environ.get("NJ_LAB_SERIAL", "").strip()
    if not serial:
        pytest.skip("Set NJ_LAB_SERIAL to the lab phone serial. A personal phone is never used.")
    try:
        return adb.select_device(serial)
    except adb.AdbError as error:
        pytest.skip(f"The lab phone is not connected: {error}")


@pytest.fixture(scope="module")
def serial() -> str:
    found = lab_serial()
    if adb.root_shell("id -u", found, check=False).strip() != "0":
        pytest.skip("The lab phone has no root for adb.")
    return found


@dataclass(frozen=True)
class Rule:
    packets: int
    text: str


def chain_rules(serial: str, chain: str) -> list[Rule]:
    """The rules of an IPv4 filter chain with exact packet counters."""
    out = adb.root_shell(f"iptables -w -t filter -L {chain} -v -n -x", serial)
    rules = []
    for line in out.splitlines()[2:]:
        parts = line.split()
        if parts and parts[0].isdigit():
            rules.append(Rule(int(parts[0]), line))
    return rules


def app_uid(serial: str) -> int:
    out = adb.root_shell(f"stat -c %u /data/data/{PACKAGE}", serial, check=False).strip()
    if not out.isdigit():
        pytest.skip("The app is not installed on the lab phone.")
    return int(out)


def allow_packets(serial: str) -> int:
    """The packets of every TCP 443 allow rule in njmast_app_allow."""
    return sum(
        r.packets for r in chain_rules(serial, "njmast_app_allow")
        if "dpt:443" in r.text and ("ACCEPT" in r.text or "RETURN" in r.text)
    )


def log_packets(serial: str, uid: int) -> int:
    """The packets of the NFLOG group 42 tail rule of the app user."""
    return sum(
        r.packets for r in chain_rules(serial, "njmast_app_allow")
        if "NFLOG" in r.text and f"nflog-group {NFLOG_APP_GROUP}" in r.text and f"owner UID match {uid}" in r.text
    )


def run_app_jobs(serial: str) -> int:
    """Runs every job of the app now. The app's download jobs are among them. Returns the count."""
    dump = adb.shell(f"dumpsys jobscheduler {PACKAGE}", serial, check=False)
    ids = sorted({int(m) for m in re.findall(rf"JOB #u\d+a\d+/(\d+): \S+ {re.escape(PACKAGE)}/", dump)})
    for job in ids:
        adb.shell(f"cmd jobscheduler run -f {PACKAGE} {job}", serial, check=False)
    return len(ids)


def test_the_module_chains_send_the_app_to_its_allow_chain(serial: str) -> None:
    uid = app_uid(serial)

    oem_out = adb.root_shell("iptables -w -S oem_out", serial)
    njmast_out = adb.root_shell("iptables -w -S njmast_out", serial)
    allow = adb.root_shell("iptables -w -S njmast_app_allow", serial)

    assert "-A oem_out -j njmast_out" in oem_out
    assert f"--uid-owner {uid} -j njmast_app_allow" in njmast_out
    assert f"--uid-owner {uid} -j NFLOG --nflog-group {NFLOG_APP_GROUP}" in allow
    assert f"--uid-owner {uid} -j REJECT" in allow


def test_a_download_by_the_app_passes_the_firewall(serial: str) -> None:
    app_uid(serial)
    before = allow_packets(serial)

    jobs = run_app_jobs(serial)
    assert jobs > 0, "the app has no scheduled job; open the map once on the lab phone"

    deadline = time.monotonic() + DOWNLOAD_WAIT_S
    after = before
    while time.monotonic() < deadline:
        after = allow_packets(serial)
        if after > before:
            break
        time.sleep(POLL_S)
    assert after > before, (
        f"no packet passed an allow rule in {DOWNLOAD_WAIT_S} s; "
        "the app needs a location fix and a network for its map download"
    )


def test_a_connection_to_a_host_off_the_allow_list_fails_and_is_logged(serial: str) -> None:
    uid = app_uid(serial)
    has_curl = adb.root_shell("command -v curl", serial, check=False).strip() != ""
    probe = (
        f"curl -sS -o /dev/null -m 10 https://{BLOCKED_HOST}/"
        if has_curl
        else f"echo | toybox nc -w 10 {BLOCKED_HOST} 443"
    )
    before = log_packets(serial, uid)

    result = adb.run(["shell", f"su {uid} -c '{probe}; echo exit=$?'"], serial, timeout=60, check=False)

    match = re.search(r"exit=(\d+)", result.stdout)
    assert match is not None, result.stdout + result.stderr
    assert match.group(1) != "0", "the connection to a host off the allow-list must fail"
    assert log_packets(serial, uid) > before, "the app tail rule must log the refused packet"
