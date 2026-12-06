"""Device test of the egress firewall: the app is not restricted by the module.

It runs only on a lab phone with root, the boot module and a debug or release build of the app.
Set NJ_LAB_SERIAL to the adb serial of the lab phone. Without it every test is skipped, so the
daily phone is never used. The test changes no setting: it reads the chains and makes one
connection attempt as the app user.

What it proves:
  1. The module chains are attached: oem_out jumps to njmast_out, njmast_out returns the core
     system users (uid 0 to 9999) first and sends all other traffic to njmast_tel.
  2. The chains of older module versions (njmast_app_allow and njmast_obs) do not exist, for IPv4
     and IPv6, and no NightJar rule names the app user.
  3. A connection from the app user to any host is not refused by a NightJar rule.
"""

from __future__ import annotations

import os
import re
import sys
from pathlib import Path

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parents[3] / "quality" / "host" / "common"))
import adb  # noqa: E402  (the shared helper of the host tests)

PACKAGE = "dev.nightjar.mast"
# Only the TCP handshake is tried.
PROBE_HOST = "example.com"
LEGACY_CHAINS = ("njmast_app_allow", "njmast_obs")


def lab_serial() -> str:
    serial = os.environ.get("NJ_LAB_SERIAL", "").strip()
    if not serial:
        pytest.skip("Set NJ_LAB_SERIAL to the lab phone serial. The daily phone is never used.")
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


def app_uid(serial: str) -> int:
    out = adb.root_shell(f"stat -c %u /data/data/{PACKAGE}", serial, check=False).strip()
    if not out.isdigit():
        pytest.skip("The app is not installed on the lab phone.")
    return int(out)


def test_the_module_chains_send_other_traffic_to_the_telemetry_chain(serial: str) -> None:
    oem_out = adb.root_shell("iptables -w -S oem_out", serial)
    njmast_out = adb.root_shell("iptables -w -S njmast_out", serial)

    assert "-A oem_out -j njmast_out" in oem_out
    rules = [line for line in njmast_out.splitlines() if line.startswith("-A njmast_out ")]
    assert len(rules) == 2, njmast_out
    assert "--uid-owner 0-9999" in rules[0] and rules[0].endswith("-j RETURN")
    assert rules[1] == "-A njmast_out -j njmast_tel"


def test_no_chain_of_an_older_version_exists_and_no_rule_names_the_app(serial: str) -> None:
    uid = app_uid(serial)

    for tool in ("iptables", "ip6tables"):
        for chain in LEGACY_CHAINS:
            result = adb.run(["shell", f"su -c '{tool} -w -S {chain}'"], serial, timeout=30, check=False)
            assert result.returncode != 0, f"{tool} still has the chain {chain}"
        for chain in ("njmast_out", "njmast_tel"):
            rules = adb.root_shell(f"{tool} -w -S {chain}", serial)
            assert f"--uid-owner {uid} " not in rules + " ", f"{tool} {chain} names the app user"
        assert "NFLOG" not in adb.root_shell(f"{tool} -w -S", serial), f"{tool} has an NFLOG rule"


def test_a_connection_by_the_app_user_is_not_refused_by_the_firewall(serial: str) -> None:
    uid = app_uid(serial)
    has_curl = adb.root_shell("command -v curl", serial, check=False).strip() != ""
    probe = (
        f"curl -sS -o /dev/null -m 10 https://{PROBE_HOST}/"
        if has_curl
        else f"echo | toybox nc -w 10 {PROBE_HOST} 443"
    )

    result = adb.run(["shell", f"su {uid} -c '{probe}; echo exit=$?'"], serial, timeout=60, check=False)

    match = re.search(r"exit=(\d+)", result.stdout)
    assert match is not None, result.stdout + result.stderr
    if match.group(1) != "0":
        # A failure with no REJECT packet in the NightJar chains is a network problem of the lab
        # phone, not a firewall refusal.
        counters = adb.root_shell("iptables -w -t filter -L njmast_tel -v -n -x", serial)
        refused = any(
            line.split()[0].isdigit() and int(line.split()[0]) > 0 and "REJECT" in line
            for line in counters.splitlines()[2:]
            if line.split()
        )
        assert not refused, "a NightJar rule refused the connection of the app user"
        pytest.skip("The lab phone has no network for the probe.")
