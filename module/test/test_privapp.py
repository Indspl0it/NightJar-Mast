"""Tests for lib/privapp.sh and the privapp-permissions XML.

The helper runs with a POSIX shell on the host. dumpsys, pm and getprop are fakes that print
canned output from the test's temporary folder. The installed app is a small file. Nothing
touches a device.
"""

from __future__ import annotations

import hashlib
import os
import subprocess
import time
import xml.etree.ElementTree as ET
import zipfile
from dataclasses import dataclass, field
from pathlib import Path

import pytest

import harness

PACKAGE = "dev.nightjar.mast"
XML_REL = "system/etc/permissions/privapp-permissions-dev.nightjar.mast.xml"
COPY_REL = "system/priv-app/NightJarMast/NightJarMast.apk"
ALLOWED = {
    "android.permission.MODIFY_PHONE_STATE",
    "android.permission.READ_PRIVILEGED_PHONE_STATE",
    "android.permission.READ_PRECISE_PHONE_STATE",
}
CERT = "1a2b3c4d"
OTHER_CERT = "deadbeef"

PERMISSION_LIST = """All Permissions:

+ permission:android.permission.MODIFY_PHONE_STATE
  package:android
  label:null
  description:null
  protectionLevel:signature|privileged
+ permission:android.permission.READ_PRIVILEGED_PHONE_STATE
  package:android
  protectionLevel:signature|privileged
+ permission:android.permission.READ_PRECISE_PHONE_STATE
  package:android
  protectionLevel:signature|privileged
+ permission:android.permission.WRITE_SECURE_SETTINGS
  package:android
  protectionLevel:signature|privileged|development
+ permission:android.permission.OLD_STYLE
  package:android
  protectionLevel:signatureOrSystem
+ permission:android.permission.INTERNET
  package:android
  protectionLevel:normal
+ permission:android.permission.READ_PHONE_STATE
  package:android
  protectionLevel:dangerous
"""


def sh_path(path: Path) -> str:
    """The path as the test shell sees it (on Windows Git Bash: /c/...)."""
    proc = subprocess.run([harness.shell(), "-c", 'cd "$1" && pwd', "sh", str(path)],
                          capture_output=True, text=True, timeout=30, check=True)
    return proc.stdout.strip()


@dataclass
class App:
    """The installed app as dumpsys shows it."""

    code_path: str
    cert: str = CERT
    requested: list[str] = field(default_factory=lambda: ["android.permission.INTERNET",
                                                           "android.permission.MODIFY_PHONE_STATE"])
    hidden_cert: str | None = None


def dumpsys_text(app: App | None, other_first: bool = False) -> str:
    lines = ["Activity Resolver Table:", "  Non-Data Actions:", "", "Packages:"]
    if other_first:
        lines += [
            "  Package [dev.nightjar.mast.other] (1111111):",
            "    codePath=/data/app/other",
            "    signatures=PackageSignatures{2222222 version:3, signatures:[99999999], past signatures:[]}",
        ]
    if app is not None:
        lines += [
            f"  Package [{PACKAGE}] (abc1234):",
            "    userId=10234",
            f"    codePath={app.code_path}",
            f"    signatures=PackageSignatures{{9fbe1c3 version:3, signatures:[{app.cert}], past signatures:[]}}",
            "    requested permissions:",
            *[f"      {p}" for p in app.requested],
            "    install permissions:",
            "      android.permission.WRITE_SECURE_SETTINGS: granted=true",
            "    User 0: ceDataInode=1 installed=true",
            "      runtime permissions:",
            "        android.permission.OLD_STYLE: granted=true",
        ]
    if app is not None and app.hidden_cert is not None:
        lines += [
            "",
            "Hidden system packages:",
            f"  Package [{PACKAGE}] (def5678):",
            "    codePath=/system/priv-app/NightJarMast",
            f"    signatures=PackageSignatures{{1234567 version:3, signatures:[{app.hidden_cert}], past signatures:[]}}",
        ]
    lines += ["", "Queries:", "  system apps queryable: false"]
    return "\n".join(lines) + "\n"


class Env:
    """A module dir, a data dir, fake tools and an installed app in one temporary folder."""

    def __init__(self, root: Path) -> None:
        self.root = root
        self.mod = root / "modpath"
        self.data = root / "data"
        self.fake = root / "fake"
        self.bin = root / "bin"
        harness.copy_script("lib/privapp.sh", self.mod)
        # The module zip carries the committed allowlist; stage it the same way.
        harness.copy_script(XML_REL, self.mod)
        self.fake.mkdir(parents=True)
        self.bin.mkdir(parents=True)
        fake = sh_path(self.fake)
        self._tool("dumpsys", f'cat "{fake}/dumpsys.txt" 2>/dev/null\n')
        self._tool("pm", f'cat "{fake}/permissions.txt" 2>/dev/null\n')
        self._tool("getprop", f'cat "{fake}/boot_completed" 2>/dev/null\n')
        harness.write_lf(self.fake / "permissions.txt", PERMISSION_LIST)
        harness.write_lf(self.fake / "boot_completed", "1\n")
        self.app_dir = root / "app" / "~~x1" / f"{PACKAGE}-1"
        self.app_dir.mkdir(parents=True)
        self.set_apk(b"apk version 1")

    def _tool(self, name: str, body: str) -> None:
        path = self.bin / name
        harness.write_lf(path, "#!/bin/sh\n" + body)
        path.chmod(0o755)

    def set_apk(self, content: bytes) -> None:
        (self.app_dir / "base.apk").write_bytes(content)

    def set_app(self, app: App | None, other_first: bool = False) -> None:
        harness.write_lf(self.fake / "dumpsys.txt", dumpsys_text(app, other_first))

    def app(self, **kwargs: object) -> App:
        return App(code_path=sh_path(self.app_dir), **kwargs)  # type: ignore[arg-type]

    def env(self) -> dict[str, str]:
        return dict(
            os.environ,
            NJ_DATA_DIR=sh_path_or_new(self.data),
            NJ_PA_DUMPSYS=sh_path(self.bin) + "/dumpsys",
            NJ_PA_PM=sh_path(self.bin) + "/pm",
            NJ_PA_GETPROP=sh_path(self.bin) + "/getprop",
            NJ_PA_BOOT_POLL_S="1",
            NJ_PA_BOOT_WAIT_S="5",
        )

    def call(self, function: str) -> subprocess.CompletedProcess[str]:
        lib = sh_path(self.mod / "lib")
        script = f'. "{lib}/privapp.sh"\n{function} "{sh_path(self.mod)}"\necho "rc=$?"\n'
        return subprocess.run([harness.shell(), "-c", script], env=self.env(), capture_output=True,
                              text=True, timeout=60)

    def status(self) -> dict[str, str]:
        text = (self.data / "privapp" / "status").read_text()
        return dict(line.split("=", 1) for line in text.splitlines())

    def copy(self) -> Path:
        return self.mod / COPY_REL

    def pin(self) -> str | None:
        path = self.data / "privapp" / "cert"
        return path.read_text().strip() if path.exists() else None

    def blocked(self) -> bool:
        return (self.data / "privapp" / "blocked").exists()


def sh_path_or_new(path: Path) -> str:
    path.mkdir(parents=True, exist_ok=True)
    return sh_path(path)


# The XML


def test_committed_xml_grants_exactly_the_feature_permissions() -> None:
    root = ET.parse(harness.MODULE_DIR / XML_REL).getroot()
    blocks = root.findall("privapp-permissions")
    assert len(blocks) == 1
    assert blocks[0].get("package") == PACKAGE
    names = [p.get("name") for p in blocks[0].findall("permission")]
    assert sorted(names) == sorted(ALLOWED)
    assert not blocks[0].findall("deny-permission")
    assert "android.permission.CONNECTIVITY_INTERNAL" not in names


def test_helper_never_writes_the_xml() -> None:
    text = (harness.MODULE_DIR / "lib" / "privapp.sh").read_text(encoding="utf-8")
    assert "<permissions>" not in text, "the committed XML is the only source of the allowlist"


@pytest.mark.skipif(os.environ.get("NJ_GRADLE") != "1", reason="set NJ_GRADLE=1 to run the Gradle packaging test")
def test_module_zip_holds_the_committed_xml_with_lf_and_a_checksum(tmp_path: Path) -> None:
    repo = harness.MODULE_DIR.parent
    bridge = tmp_path / "bridge"
    (bridge / "arm64-v8a").mkdir(parents=True)
    (bridge / "arm64-v8a" / "libnjbridge.so").write_bytes(b"fake arm64")
    gradlew = [str(repo / "gradlew.bat")] if os.name == "nt" else ["sh", "./gradlew"]
    subprocess.run([*gradlew, "--no-daemon", "-q", ":module:zip", f"-Pnightjar.module.bridgeDir={bridge.as_posix()}"],
                   cwd=repo, check=True, timeout=900)
    archive = harness.MODULE_DIR / "build" / "module" / "out" / "nightjar-mast-module.zip"

    with zipfile.ZipFile(archive) as z:
        data = z.read(XML_REL)
        sums = dict(reversed(line.split("  ", 1)) for line in z.read("SHA256SUMS").decode().splitlines())
    committed = (harness.MODULE_DIR / XML_REL).read_bytes().replace(b"\r\n", b"\n")
    assert data == committed
    assert b"\r" not in data
    assert sums[XML_REL] == hashlib.sha256(data).hexdigest()


def test_helper_allowlist_matches_the_xml() -> None:
    text = (harness.MODULE_DIR / "lib" / "privapp.sh").read_text(encoding="utf-8")
    line = next(l for l in text.splitlines() if l.startswith("NJ_PA_ALLOWED="))
    assert set(line.split("=", 1)[1].strip('"').split()) == ALLOWED


# Install


def test_install_places_the_copy_the_xml_and_the_pin(tmp_path: Path) -> None:
    env = Env(tmp_path)
    env.set_app(env.app())

    proc = env.call("nj_privapp_install")

    assert "rc=0" in proc.stdout, proc.stdout + proc.stderr
    assert env.copy().read_bytes() == b"apk version 1"
    assert (env.mod / XML_REL).read_bytes() == (harness.MODULE_DIR / XML_REL).read_bytes().replace(b"\r\n", b"\n")
    assert env.pin() == CERT
    assert env.status()["state"] == "installed"
    assert not list(env.copy().parent.glob("*.partial"))


def test_install_without_the_allowlist_places_no_copy(tmp_path: Path) -> None:
    env = Env(tmp_path)
    (env.mod / XML_REL).unlink()
    env.set_app(env.app())

    proc = env.call("nj_privapp_install")

    assert "rc=1" in proc.stdout
    assert not env.copy().exists()
    assert env.status()["state"] == "missing_allowlist"
    assert not (env.mod / XML_REL).exists(), "the helper never writes the allowlist"


def test_install_refuses_an_allowlist_for_another_package(tmp_path: Path) -> None:
    env = Env(tmp_path)
    harness.write_lf(env.mod / XML_REL, '<permissions><privapp-permissions package="com.example.other"/></permissions>\n')
    env.set_app(env.app())

    env.call("nj_privapp_install")

    assert not env.copy().exists()
    assert env.status()["state"] == "missing_allowlist"


def test_install_clears_an_old_block(tmp_path: Path) -> None:
    env = Env(tmp_path)
    (env.data / "privapp").mkdir(parents=True)
    (env.data / "privapp" / "blocked").write_text("cert_mismatch\n")
    env.set_app(env.app())

    env.call("nj_privapp_install")

    assert not env.blocked()
    assert env.copy().exists()


def test_install_without_the_app_places_nothing(tmp_path: Path) -> None:
    env = Env(tmp_path)
    env.set_app(None)

    proc = env.call("nj_privapp_install")

    assert "rc=0" in proc.stdout
    assert not env.copy().exists()
    assert env.pin() is None
    assert env.status()["state"] == "no_app"


def test_install_with_split_apks_places_nothing(tmp_path: Path) -> None:
    env = Env(tmp_path)
    (env.app_dir / "split_config.arm64_v8a.apk").write_bytes(b"split")
    env.set_app(env.app())

    env.call("nj_privapp_install")

    assert not env.copy().exists()
    assert env.status()["state"] == "split_apk"


def test_install_refuses_an_unlisted_privileged_permission(tmp_path: Path) -> None:
    env = Env(tmp_path)
    env.set_app(env.app(requested=["android.permission.MODIFY_PHONE_STATE",
                                   "android.permission.WRITE_SECURE_SETTINGS"]))

    env.call("nj_privapp_install")

    assert not env.copy().exists()
    status = env.status()
    assert status["state"] == "unlisted_permission"
    assert status["detail"] == "android.permission.WRITE_SECURE_SETTINGS"


def test_old_style_signature_or_system_counts_as_privileged(tmp_path: Path) -> None:
    env = Env(tmp_path)
    env.set_app(env.app(requested=["android.permission.OLD_STYLE"]))

    env.call("nj_privapp_install")

    assert not env.copy().exists()
    assert env.status()["detail"] == "android.permission.OLD_STYLE"


def test_normal_and_dangerous_permissions_do_not_block(tmp_path: Path) -> None:
    env = Env(tmp_path)
    env.set_app(env.app(requested=["android.permission.INTERNET", "android.permission.READ_PHONE_STATE"]))

    env.call("nj_privapp_install")

    assert env.copy().exists()


def test_install_without_a_permission_list_changes_nothing(tmp_path: Path) -> None:
    env = Env(tmp_path)
    (env.fake / "permissions.txt").unlink()
    env.set_app(env.app())

    env.call("nj_privapp_install")

    assert not env.copy().exists()
    assert env.pin() is None
    assert env.status()["state"] == "unknown"


def test_install_with_no_dumpsys_output_changes_nothing(tmp_path: Path) -> None:
    env = Env(tmp_path)

    env.call("nj_privapp_install")

    assert not env.copy().exists()
    assert env.status()["state"] == "unknown"


def test_only_the_active_package_block_is_read(tmp_path: Path) -> None:
    env = Env(tmp_path)
    env.set_app(env.app(hidden_cert=OTHER_CERT), other_first=True)

    env.call("nj_privapp_install")

    assert env.pin() == CERT, "neither the other package nor the hidden system copy is read"


# Boot


def installed(tmp_path: Path) -> Env:
    env = Env(tmp_path)
    env.set_app(env.app())
    proc = env.call("nj_privapp_install")
    assert env.copy().exists(), proc.stdout + proc.stderr
    return env


def test_boot_refreshes_the_copy_after_an_update_with_the_same_cert(tmp_path: Path) -> None:
    env = installed(tmp_path)
    env.set_apk(b"apk version 2")

    env.call("nj_privapp_boot")

    assert env.copy().read_bytes() == b"apk version 2"
    assert env.status()["state"] == "refreshed"


def test_boot_keeps_a_current_copy(tmp_path: Path) -> None:
    env = installed(tmp_path)

    env.call("nj_privapp_boot")

    assert env.copy().read_bytes() == b"apk version 1"
    assert env.status()["state"] == "current"


def test_boot_with_the_app_running_from_the_copy_is_current(tmp_path: Path) -> None:
    env = installed(tmp_path)
    env.set_app(App(code_path="/system/priv-app/NightJarMast"))

    env.call("nj_privapp_boot")

    assert env.copy().exists()
    assert env.status()["state"] == "current"


def test_boot_removes_the_copy_on_a_cert_mismatch(tmp_path: Path) -> None:
    env = installed(tmp_path)
    env.set_app(env.app(cert=OTHER_CERT))
    env.set_apk(b"foreign apk")

    env.call("nj_privapp_boot")

    assert not env.copy().exists()
    assert env.blocked()
    assert env.status()["state"] == "removed_cert_mismatch"
    assert (env.mod / XML_REL).exists(), "the XML alone grants nothing"


def test_after_a_mismatch_no_new_copy_until_the_next_install(tmp_path: Path) -> None:
    env = installed(tmp_path)
    env.set_app(env.app(cert=OTHER_CERT))
    env.call("nj_privapp_boot")

    env.call("nj_privapp_boot")

    assert not env.copy().exists()
    assert env.status()["state"] == "removed_cert_mismatch"


def test_a_copy_without_a_pin_is_removed(tmp_path: Path) -> None:
    env = installed(tmp_path)
    (env.data / "privapp" / "cert").unlink()

    env.call("nj_privapp_boot")

    assert not env.copy().exists()
    assert env.blocked()


def test_first_boot_pins_and_places_when_the_install_could_not(tmp_path: Path) -> None:
    env = Env(tmp_path)
    env.set_app(None)
    env.call("nj_privapp_install")
    env.set_app(env.app())

    env.call("nj_privapp_boot")

    assert env.pin() == CERT
    assert env.copy().exists()
    assert env.status()["state"] == "installed"


def test_boot_removes_the_copy_when_the_update_asks_for_an_unlisted_permission(tmp_path: Path) -> None:
    env = installed(tmp_path)
    env.set_app(env.app(requested=["android.permission.WRITE_SECURE_SETTINGS"]))

    env.call("nj_privapp_boot")

    assert not env.copy().exists()
    assert env.status()["state"] == "unlisted_permission"


def test_boot_removes_a_copy_whose_allowlist_is_gone(tmp_path: Path) -> None:
    env = installed(tmp_path)
    (env.mod / XML_REL).unlink()

    env.call("nj_privapp_boot")

    assert not env.copy().exists()
    assert env.status()["state"] == "missing_allowlist"


def test_boot_without_dumpsys_keeps_the_copy(tmp_path: Path) -> None:
    env = installed(tmp_path)
    (env.fake / "dumpsys.txt").unlink()

    env.call("nj_privapp_boot")

    assert env.copy().exists()
    assert env.status()["state"] == "unknown"


def test_boot_of_a_disabled_module_does_nothing(tmp_path: Path) -> None:
    env = installed(tmp_path)
    env.set_app(env.app(cert=OTHER_CERT))
    (env.mod / "disable").write_text("")

    env.call("nj_privapp_boot")

    assert env.copy().exists()
    assert not env.blocked()


def test_service_stage_runs_the_boot_step_in_the_background(tmp_path: Path) -> None:
    env = installed(tmp_path)
    env.set_apk(b"apk version 2")
    harness.copy_script("service.sh", env.mod)

    proc = subprocess.run([harness.shell(), (env.mod / "service.sh").as_posix()], env=env.env(),
                          capture_output=True, text=True, timeout=60)

    assert proc.returncode == 0, proc.stdout + proc.stderr
    deadline = time.monotonic() + 30
    while time.monotonic() < deadline and env.status().get("state") != "refreshed":
        time.sleep(0.2)
    assert env.status()["state"] == "refreshed"
    assert env.copy().read_bytes() == b"apk version 2"


def test_service_stage_waits_for_the_end_of_boot(tmp_path: Path) -> None:
    env = installed(tmp_path)
    harness.write_lf(env.fake / "boot_completed", "0\n")
    harness.copy_script("service.sh", env.mod)

    subprocess.run([harness.shell(), (env.mod / "service.sh").as_posix()], env=env.env(),
                   capture_output=True, text=True, timeout=60)

    deadline = time.monotonic() + 30
    while time.monotonic() < deadline and env.status().get("state") == "installed":
        time.sleep(0.2)
    status = env.status()
    assert status["state"] == "unknown"
    assert "boot" in status["detail"]
