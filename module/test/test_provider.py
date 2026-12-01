"""Tests for lib/provider.sh, the root provider helper, and the provider matrix.

Each test runs the real helper with a POSIX shell on the host. The provider variables and the
provider tools are fakes in the test's temporary folder. Nothing touches a device.
"""

from __future__ import annotations

import os
import subprocess
from pathlib import Path

import pytest

import harness

# The variables that each root manager sets for module scripts. KernelSU and APatch also set
# MAGISK_VER_CODE for Magisk module compatibility, and APatch can also set KSU.
PROVIDER_ENV: dict[str, dict[str, str]] = {
    "magisk": {"MAGISK_VER_CODE": "28100", "MAGISK_VER": "28.1"},
    "kernelsu": {"KSU": "true", "KSU_VER_CODE": "11986", "KSU_VER": "v1.0.3", "MAGISK_VER_CODE": "25200"},
    "apatch": {"APATCH": "true", "APATCH_VER_CODE": "10763", "KSU": "true", "MAGISK_VER_CODE": "25200"},
}
EXPECTED_CODE = {"magisk": "28100", "kernelsu": "11986", "apatch": "10763"}
PROVIDER_VARS = ("KSU", "KSU_VER", "KSU_VER_CODE", "APATCH", "APATCH_VER_CODE", "MAGISK_VER", "MAGISK_VER_CODE")


def clean_env(**extra: str) -> dict[str, str]:
    env = {k: v for k, v in os.environ.items() if k not in PROVIDER_VARS}
    env.update(extra)
    return env


def fake_tool(bin_dir: Path, name: str, output: str) -> None:
    path = bin_dir / name
    harness.write_lf(path, f"#!/bin/sh\necho '{output}'\n")
    path.chmod(0o755)


def run_helper(tmp_path: Path, env: dict[str, str], call: str = "nj_provider_record") -> subprocess.CompletedProcess[str]:
    harness.copy_script("lib/provider.sh", tmp_path / "mod")
    data = tmp_path / "data"
    script = f'. "{(tmp_path / "mod" / "lib" / "provider.sh").as_posix()}"\n{call}\n'
    env = dict(env, NJ_DATA_DIR=data.as_posix())
    return subprocess.run([harness.shell(), "-c", script], env=env, capture_output=True, text=True, timeout=60)


def read_record(tmp_path: Path) -> dict[str, str]:
    text = (tmp_path / "data" / "provider").read_text()
    return dict(line.split("=", 1) for line in text.splitlines())


def isolated_path(tmp_path: Path) -> str:
    """A PATH with the fake tool folder first and no real provider tools."""
    bin_dir = tmp_path / "bin"
    bin_dir.mkdir(exist_ok=True)
    return bin_dir.as_posix() + os.pathsep + os.environ.get("PATH", "")


@pytest.mark.parametrize("provider", sorted(PROVIDER_ENV))
def test_install_variables_give_the_provider(tmp_path: Path, provider: str) -> None:
    env = clean_env(PATH=isolated_path(tmp_path), **PROVIDER_ENV[provider])

    proc = run_helper(tmp_path, env)

    assert proc.returncode == 0, proc.stderr
    record = read_record(tmp_path)
    assert record == {
        "name": provider,
        "version_code": EXPECTED_CODE[provider],
        "action": "yes",
        "source": "env",
    }


def test_old_magisk_has_no_action_support(tmp_path: Path) -> None:
    env = clean_env(PATH=isolated_path(tmp_path), MAGISK_VER_CODE="27000")

    run_helper(tmp_path, env)

    record = read_record(tmp_path)
    assert record["name"] == "magisk"
    assert record["action"] == "no", "Magisk runs action.sh from 28000 only"


def test_magisk_28000_is_the_first_with_action_support(tmp_path: Path) -> None:
    env = clean_env(PATH=isolated_path(tmp_path), MAGISK_VER_CODE="28000")

    run_helper(tmp_path, env)

    assert read_record(tmp_path)["action"] == "yes"


@pytest.mark.parametrize(
    "variables",
    [
        {"KSU": "1"},
        {"APATCH": "yes"},
        {"MAGISK_VER_CODE": "abc"},
        {"MAGISK_VER_CODE": "1234567890"},
        {"MAGISK_VER_CODE": ""},
    ],
)
def test_bad_variable_values_are_ignored(tmp_path: Path, variables: dict[str, str]) -> None:
    env = clean_env(PATH=isolated_path(tmp_path), **variables)

    proc = run_helper(tmp_path, env)

    assert proc.returncode == 0, proc.stderr
    record = read_record(tmp_path)
    assert record["name"] == "unknown"
    assert record["action"] == "no", "an unknown provider never reads as action support"


def test_leading_zeros_do_not_read_as_octal(tmp_path: Path) -> None:
    env = clean_env(PATH=isolated_path(tmp_path), MAGISK_VER_CODE="028100")

    run_helper(tmp_path, env)

    record = read_record(tmp_path)
    assert record["version_code"] == "28100"
    assert record["action"] == "yes"


@pytest.mark.parametrize(
    ("tool", "output", "name", "code"),
    [
        ("magisk", "28100", "magisk", "28100"),
        ("ksud", "ksud 1.0.3 (11986)", "kernelsu", "11986"),
        ("apd", "10763", "apatch", "10763"),
        ("magisk", "garbage *", "magisk", ""),
    ],
)
def test_tools_give_the_provider_without_variables(
    tmp_path: Path, tool: str, output: str, name: str, code: str,
) -> None:
    path = isolated_path(tmp_path)
    fake_tool(tmp_path / "bin", tool, output)

    proc = run_helper(tmp_path, clean_env(PATH=path))

    assert proc.returncode == 0, proc.stderr
    record = read_record(tmp_path)
    assert record["name"] == name
    assert record["version_code"] == code
    assert record["source"] == "tool"
    if name == "magisk" and not code:
        assert record["action"] == "no", "an unknown Magisk version never reads as action support"


def test_apatch_tool_wins_over_ksud(tmp_path: Path) -> None:
    path = isolated_path(tmp_path)
    fake_tool(tmp_path / "bin", "ksud", "11986")
    fake_tool(tmp_path / "bin", "apd", "10763")

    run_helper(tmp_path, clean_env(PATH=path))

    assert read_record(tmp_path)["name"] == "apatch"


def test_variables_win_over_tools(tmp_path: Path) -> None:
    path = isolated_path(tmp_path)
    fake_tool(tmp_path / "bin", "magisk", "28100")

    run_helper(tmp_path, clean_env(PATH=path, KSU="true", KSU_VER_CODE="11986"))

    record = read_record(tmp_path)
    assert record["name"] == "kernelsu"
    assert record["source"] == "env"


def test_unknown_result_keeps_a_known_record(tmp_path: Path) -> None:
    path = isolated_path(tmp_path)
    run_helper(tmp_path, clean_env(PATH=path, MAGISK_VER_CODE="28100"))

    proc = run_helper(tmp_path, clean_env(PATH=path))

    assert proc.returncode == 0, proc.stderr
    assert read_record(tmp_path)["name"] == "magisk"


def test_unknown_is_recorded_when_there_is_no_record(tmp_path: Path) -> None:
    proc = run_helper(tmp_path, clean_env(PATH=isolated_path(tmp_path)))

    assert proc.returncode == 0, proc.stderr
    assert read_record(tmp_path) == {"name": "unknown", "version_code": "", "action": "no", "source": "unknown"}


def test_a_new_provider_replaces_the_record(tmp_path: Path) -> None:
    path = isolated_path(tmp_path)
    run_helper(tmp_path, clean_env(PATH=path, MAGISK_VER_CODE="28100"))

    run_helper(tmp_path, clean_env(PATH=path, KSU="true", KSU_VER_CODE="11986"))

    assert read_record(tmp_path)["name"] == "kernelsu"


def test_the_write_leaves_no_partial_file(tmp_path: Path) -> None:
    run_helper(tmp_path, clean_env(PATH=isolated_path(tmp_path), MAGISK_VER_CODE="28100"))

    names = sorted(p.name for p in (tmp_path / "data").iterdir())
    assert names == ["provider"]


def test_an_unwritable_data_dir_returns_failure(tmp_path: Path) -> None:
    # A file where the data folder should be: mkdir fails, and the helper says so.
    blocker = tmp_path / "data"
    blocker.write_text("not a folder")

    proc = run_helper(tmp_path, clean_env(PATH=isolated_path(tmp_path), MAGISK_VER_CODE="28100"),
                      call="nj_provider_record; echo rc=$?")

    assert "rc=1" in proc.stdout


def test_loading_outside_the_service_stage_writes_nothing(tmp_path: Path) -> None:
    proc = run_helper(tmp_path, clean_env(PATH=isolated_path(tmp_path), MAGISK_VER_CODE="28100"), call=":")

    assert proc.returncode == 0, proc.stderr
    assert not (tmp_path / "data" / "provider").exists()


def real_libs() -> dict[str, str]:
    """Every helper in module/lib, with LF line ends."""
    lib = harness.MODULE_DIR / "lib"
    return {p.name: p.read_text(encoding="utf-8").replace("\r\n", "\n") for p in sorted(lib.glob("*.sh"))}


@pytest.mark.parametrize("provider", sorted(PROVIDER_ENV))
def test_matrix_install_passes_for_each_provider(tmp_path: Path, provider: str, monkeypatch: pytest.MonkeyPatch) -> None:
    for name in PROVIDER_VARS:
        monkeypatch.delenv(name, raising=False)
    for name, value in PROVIDER_ENV[provider].items():
        monkeypatch.setenv(name, value)
    modpath = harness.stage(tmp_path, libs=real_libs())

    run = harness.run_customize(modpath, "arm64", tmp_path / "data")

    assert run.code == 0, run.output
    assert (tmp_path / "data" / "bin" / harness.BRIDGE).is_file()
    assert read_record(tmp_path)["name"] == provider, "the installer records the provider"


def test_install_runs_the_helper_install_steps_and_skips_pfd_helpers(tmp_path: Path) -> None:
    trace = tmp_path / "trace.txt"
    libs = {
        "a-steps.sh": (
            f'nj_provider_record() {{ echo provider >> "{trace.as_posix()}"; }}\n'
            f'nj_privapp_install() {{ echo "privapp $1" >> "{trace.as_posix()}"; }}\n'
        ),
        "pfd-early.sh": f'echo pfd >> "{trace.as_posix()}"\n',
    }
    modpath = harness.stage(tmp_path, libs=libs)

    run = harness.run_customize(modpath, "arm64", tmp_path / "data")

    assert run.code == 0, run.output
    assert trace.read_text().splitlines() == ["provider", f"privapp {modpath}"]


def test_a_failing_helper_step_does_not_stop_the_install(tmp_path: Path) -> None:
    libs = {"a-steps.sh": "nj_provider_record() { return 1; }\nnj_privapp_install() { return 1; }\n"}
    modpath = harness.stage(tmp_path, libs=libs)

    run = harness.run_customize(modpath, "arm64", tmp_path / "data")

    assert run.code == 0, run.output
    assert (tmp_path / "data" / "bin" / harness.BRIDGE).is_file()
    assert "next boot tries again" in run.output


@pytest.mark.parametrize("provider", sorted(PROVIDER_ENV))
def test_matrix_service_stage_records_each_provider(tmp_path: Path, provider: str, monkeypatch: pytest.MonkeyPatch) -> None:
    for name in PROVIDER_VARS:
        monkeypatch.delenv(name, raising=False)
    for name, value in PROVIDER_ENV[provider].items():
        monkeypatch.setenv(name, value)
    monkeypatch.setenv("PATH", isolated_path(tmp_path))
    modpath = harness.stage(tmp_path, libs=real_libs())
    # A disabled module: the background helpers (firewall watch, priv-app step) stop at once,
    # so the test leaves no process behind. The provider record is written in any case.
    (modpath / "disable").write_text("")
    data = tmp_path / "data"

    run = harness.run_stage_script(modpath, "service.sh", data, tmp_path / "trace.txt")

    assert run.code == 0, run.output
    assert read_record(tmp_path)["name"] == provider
