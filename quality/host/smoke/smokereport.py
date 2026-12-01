"""Pure helpers of the device smoke run. Standard library only, no adb.

- app_texts(): the screen texts that the instrumented checks look for, from the app's string files
- unescape_android(): the text that Android shows for one string resource value
- language_of(): the resource language of a device locale
- match_profile(): the device profile whose match block fits the device
- root_provider(): the root provider from the output of "su -v"
- parse_instrumentation(): smoke results and the test outcome from "am instrument -r" output
- build_report() / render_text(): the run report as a dict and as plain text
"""

from __future__ import annotations

import json
import re
import xml.etree.ElementTree as ET  # Reads the repository's own string files only, never device data.
from pathlib import Path
from typing import Iterable

CHECKS = (
    "app_start",
    "bridge_started",
    "hello",
    "first_event_batch",
    "tier",
    "screens",
    "no_crash",
    "no_write",
)
OUTCOMES = ("pass", "fail", "not_judged")
SMOKE_STATUS_CODE = 100
KEY_CHECK = "nj_smoke_check"
KEY_OUTCOME = "nj_smoke_outcome"
KEY_DETAIL = "nj_smoke_detail"

_ESCAPES = {"n": "\n", "t": "\t", "'": "'", '"': '"', "\\": "\\", "@": "@", "?": "?"}


def unescape_android(raw: str) -> str:
    """Return the text Android shows for a string resource value.

    Outside double quotes, runs of white space collapse to one space. A pair of unescaped
    double quotes keeps the white space inside and is removed. Backslash escapes \\n, \\t, \\',
    \\", \\\\, \\@ and \\? give their character; \\uXXXX gives that code point.
    """
    out: list[str] = []
    quoted = False
    space = False
    i = 0
    while i < len(raw):
        c = raw[i]
        if c == "\\" and i + 1 < len(raw):
            nxt = raw[i + 1]
            if nxt == "u" and re.fullmatch(r"[0-9a-fA-F]{4}", raw[i + 2 : i + 6] or ""):
                out.append(chr(int(raw[i + 2 : i + 6], 16)))
                i += 6
            else:
                out.append(_ESCAPES.get(nxt, nxt))
                i += 2
            space = False
            continue
        if c == '"':
            quoted = not quoted
            i += 1
            continue
        if c.isspace() and not quoted:
            if not space:
                out.append(" ")
            space = True
            i += 1
            continue
        out.append(c)
        space = False
        i += 1
    return "".join(out).strip()


def _strings_in(path: Path) -> dict[str, str]:
    """String values of one resource file by name. Markup inside a value is kept as its text."""
    root = ET.parse(path).getroot()
    found: dict[str, str] = {}
    for element in root.findall("string"):
        name = element.get("name")
        if not name:
            continue
        found[name] = unescape_android("".join(element.itertext()))
    return found


def app_texts(repo: Path, keys: Iterable[str], language: str | None) -> dict[str, str]:
    """Texts for keys from the app and UI modules: values-<language> first, then values.

    Raises KeyError naming every key that no string file defines.
    """
    modules = [repo / "app"] + sorted(p for p in (repo / "ui").glob("*") if p.is_dir())
    default: dict[str, str] = {}
    localised: dict[str, str] = {}
    for module in modules:
        res = module / "src" / "main" / "res"
        for path in sorted(res.glob("values/strings*.xml")):
            default.update(_strings_in(path))
        if language:
            for path in sorted(res.glob(f"values-{language}/strings*.xml")):
                localised.update(_strings_in(path))
    wanted = list(keys)
    missing = [k for k in wanted if k not in default and k not in localised]
    if missing:
        raise KeyError("No string file defines: " + ", ".join(missing))
    return {k: localised.get(k) or default[k] for k in wanted}


def language_of(locale: str) -> str | None:
    """The resource language of a locale such as hi-IN, hi_IN or en-US. None when empty or English."""
    value = locale.strip().replace("_", "-")
    if not value:
        return None
    language = value.split("-")[0].lower()
    if not re.fullmatch(r"[a-z]{2,3}", language) or language == "en":
        return None
    return language


def match_profile(profiles_dir: Path, manufacturer: str, model: str, fingerprint: str) -> str | None:
    """The id of the first device profile whose match block fits the device, or None.

    A profile fits when the manufacturer is equal (any case), the model is in its model list, and
    the fingerprint starts with one of its prefixes (when it lists any).
    """
    for path in sorted(profiles_dir.glob("*.json")):
        try:
            data = json.loads(path.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            continue
        match = data.get("match") if isinstance(data, dict) else None
        if not isinstance(match, dict):
            continue
        if str(match.get("manufacturer", "")).lower() != manufacturer.strip().lower():
            continue
        models = match.get("model") or []
        if model.strip() not in models:
            continue
        prefixes = match.get("fingerprint_prefix") or []
        if prefixes and not any(fingerprint.startswith(p) for p in prefixes):
            continue
        profile = data.get("profile")
        if isinstance(profile, str) and profile:
            return profile
    return None


def root_provider(su_version_output: str, su_found: bool) -> str:
    """Root provider from the output of "su -v". "none" without su, "unknown" when not clear."""
    if not su_found:
        return "none"
    text = su_version_output.lower()
    if "magisk" in text:
        return "Magisk"
    if "kernelsu" in text or "ksu" in text:
        return "KernelSU"
    if "apatch" in text:
        return "APatch"
    return "unknown"


def parse_instrumentation(output: str) -> tuple[list[dict[str, str]], str]:
    """Smoke results and the test outcome from "am instrument -r -w" output.

    Returns (results, outcome). Each result has check, outcome and detail. A check reported twice
    keeps the last result. The outcome is "passed", "failed" or "not_run" (no test result line,
    for example when the test APK is missing or the run crashed).
    """
    results: dict[str, dict[str, str]] = {}
    status: dict[str, str] = {}
    last_key: str | None = None
    test_codes: list[int] = []
    for line in output.splitlines():
        if line.startswith("INSTRUMENTATION_STATUS: "):
            body = line[len("INSTRUMENTATION_STATUS: ") :]
            key, _, value = body.partition("=")
            status[key] = value
            last_key = key
        elif line.startswith("INSTRUMENTATION_STATUS_CODE: "):
            try:
                code = int(line.split(":", 1)[1].strip())
            except ValueError:
                code = None
            if code == SMOKE_STATUS_CODE:
                check = status.get(KEY_CHECK, "")
                outcome = status.get(KEY_OUTCOME, "")
                if check in CHECKS and outcome in OUTCOMES:
                    results[check] = {
                        "check": check,
                        "outcome": outcome,
                        "detail": status.get(KEY_DETAIL, ""),
                    }
            elif code is not None and status.get("test") == "smokeSuite" and code != 1:
                test_codes.append(code)
            status = {}
            last_key = None
        elif line.startswith("INSTRUMENTATION_") or line.startswith("onError"):
            last_key = None
        elif last_key is not None:
            # A value that spans lines (a stack trace) continues until the next key.
            status[last_key] += "\n" + line
    ordered = [results[c] for c in CHECKS if c in results]
    if not test_codes:
        outcome = "not_run"
    elif test_codes[-1] == 0:
        outcome = "passed"
    else:
        outcome = "failed"
    return ordered, outcome


def build_report(
    device: dict[str, str],
    profile: str | None,
    expected_tier: str | None,
    root: str,
    results: list[dict[str, str]],
    test_outcome: str,
) -> dict:
    """The run report. Every check appears; a check without a result is "not_judged".

    The run passes only when every check passed and the test itself passed.
    """
    by_check = {r["check"]: r for r in results}
    checks = []
    for name in CHECKS:
        result = by_check.get(name)
        if result is None:
            checks.append({"check": name, "outcome": "not_judged", "detail": "No result reported."})
        else:
            checks.append(dict(result))
    passed = test_outcome == "passed" and all(c["outcome"] == "pass" for c in checks)
    return {
        "device": device,
        "profile": profile or "none (not supported)",
        "tier": {"expected": expected_tier or "not given", "assigned": _tier_seen(by_check)},
        "root_provider": root,
        "test_outcome": test_outcome,
        "checks": checks,
        "result": "pass" if passed else "fail",
    }


def _tier_seen(by_check: dict[str, dict[str, str]]) -> str:
    tier = by_check.get("tier")
    if tier is None or tier["outcome"] == "not_judged":
        return "not read"
    return tier["detail"]


def render_text(report: dict) -> str:
    """The report as plain text lines for the console and report.txt."""
    device = report["device"]
    lines = [
        "NightJar Mast device smoke run",
        f"Device: {device.get('manufacturer', '?')} {device.get('model', '?')}, Android {device.get('release', '?')}"
        f" (serial {device.get('serial', '?')})",
        f"Profile: {report['profile']}",
        f"Tier: expected {report['tier']['expected']}, assigned {report['tier']['assigned']}",
        f"Root provider: {report['root_provider']}",
        f"Test: {report['test_outcome']}",
        "",
    ]
    width = max(len(c["check"]) for c in report["checks"])
    for c in report["checks"]:
        lines.append(f"{c['check'].ljust(width)}  {c['outcome'].upper():<10}  {c['detail']}")
    lines += ["", f"Result: {report['result'].upper()}"]
    return "\n".join(lines) + "\n"


def mask_serial(serial: str) -> str:
    """Keep only the last 4 characters of a device serial."""
    return ("*" * max(len(serial) - 4, 0)) + serial[-4:]
