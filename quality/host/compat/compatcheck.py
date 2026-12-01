"""Pure helpers of the compatibility matrix run. Standard library only, no adb.

- parse_levels():          the install levels found on the device (app, boot module, LSPosed)
- parse_sdk() / catalog_sdk() / check_manifest():
                           the installed minSdk and targetSdk against the version catalog
- device_class():          "qualcomm", "t5" (emulator or other SoC) or "unknown"
- screen_texts():          the visible texts of a uiautomator dump
- texts_for_values() / texts_for_keys():
                           the app texts to look for, in the device language
- check_needs_labels() / check_boot_gap_hidden() / check_degraded_banner():
                           what the app screens show for the installed levels
- config_entry() / merge() / acceptance():
                           compat-report.json: one entry per configuration and the result of
                           each acceptance item
"""

from __future__ import annotations

import html
import re
import sys
import xml.etree.ElementTree as ET  # Reads the repository's own string files only, never device data.
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "smoke"))

import smokereport  # noqa: E402  (path set above)

APP_PACKAGE = "dev.nightjar.mast"
MODULE_ID = "nightjar_mast"
REFERENCE_MODEL = "CPH2649"
REPORT_SCHEMA = 1

LEVELS = ("L1", "L1+L2", "L1+L2+L3")
PROVIDERS = ("Magisk", "KernelSU", "APatch")
RESULTS = ("pass", "fail", "not_checked")

# The manual items an operator records with the note command.
MANUAL_ITEMS = {
    "l1_gating_reasons": "At L1, each feature that needs L2 or L3 shows its reason, and no other feature changes state.",
    "framework_features": "On a T5 device, the framework-only features work.",
}

# English values of the labels that mark a feature that needs a missing level.
NEEDS_VALUES = ("Needs boot module", "Needs LSPosed")

# Screen texts.
KEY_HEALTH_TITLE = "health_title"
KEY_PROTECT_TITLE = "protect_title"
KEY_STATUS_TITLE = "status_checks_title"
KEY_BOOT_GAP_TITLE = "state_bootgap_title"
BOOT_GAP_OPEN_KEYS = ("state_bootgap_not_active", "state_bootgap_install")
KEY_HEADLINE_DEGRADED = "health_headline_degraded"
KEY_STATUS_DEGRADED = "status_health_degraded"
HEALTHY_HEADLINE_KEYS = ("health_headline_healthy",)

_LEVEL_LINE = re.compile(r"^M (\S+) ([01])$")
_SDK = re.compile(r"\bminSdk=(\d+)\s+targetSdk=(\d+)")
_CATALOG = re.compile(r'^\s*(androidMinSdk|androidTargetSdk)\s*=\s*"(\d+)"', re.M)
_UI_TEXT = re.compile(r'\b(?:text|content-desc)="([^"]*)"')


def verdict(name: str, result: str, detail: str) -> dict:
    if result not in RESULTS:
        raise ValueError(f"unknown result {result}")
    return {"feature": name, "result": result, "detail": detail}


# ---------------------------------------------------------------------------------------------
# Levels, SDK, device class


def parse_levels(app_installed: bool | None, su_found: bool, module_lines: str | None) -> tuple[str | None, list[str]]:
    """The highest level set the device has, and notes.

    module_lines has one "M <module folder> <1 when enabled, else 0>" line per module of
    interest (the NightJar boot module and every LSPosed module). None when it could not be
    read. Returns (level or None when not clear, notes).
    """
    notes: list[str] = []
    if app_installed is None or module_lines is None:
        return None, ["the app or the module folders could not be checked"]
    if not app_installed:
        return None, ["the app is not installed"]
    if not su_found:
        return None, ["no root (su) on the device"]
    modules: dict[str, bool] = {}
    for line in module_lines.splitlines():
        match = _LEVEL_LINE.match(line.strip())
        if match:
            modules[match.group(1)] = match.group(2) == "1"
        elif line.strip():
            notes.append(f"line not read: {line.strip()[:80]}")
    l2 = modules.get(MODULE_ID, False)
    lsposed = [name for name in modules if "lsposed" in name.lower()]
    l3 = any(modules[name] for name in lsposed)
    if MODULE_ID in modules and not l2:
        notes.append("the boot module is installed but disabled or marked for removal")
    if lsposed and not l3:
        notes.append("LSPosed is installed but disabled or marked for removal")
    if l3:
        notes.append("LSPosed is enabled; the NightJar scope in LSPosed is not checked")
    if l3 and not l2:
        notes.append("LSPosed without the boot module is not a matrix configuration")
        return None, notes
    return ("L1+L2+L3" if l3 else "L1+L2" if l2 else "L1"), notes


def parse_sdk(dumpsys: str) -> tuple[int, int] | None:
    """(minSdk, targetSdk) of the installed package from `dumpsys package <name>`."""
    match = _SDK.search(dumpsys)
    return (int(match.group(1)), int(match.group(2))) if match else None


def catalog_sdk(catalog_text: str) -> tuple[int, int] | None:
    """(androidMinSdk, androidTargetSdk) of gradle/libs.versions.toml."""
    found = dict(_CATALOG.findall(catalog_text))
    if "androidMinSdk" not in found or "androidTargetSdk" not in found:
        return None
    return int(found["androidMinSdk"]), int(found["androidTargetSdk"])


def check_manifest(installed: tuple[int, int] | None, catalog: tuple[int, int] | None) -> dict:
    name = "manifest_sdk"
    if installed is None:
        return verdict(name, "not_checked", "minSdk and targetSdk of the installed app could not be read")
    if catalog is None:
        return verdict(name, "not_checked", "the version catalog has no androidMinSdk or androidTargetSdk")
    problems = []
    if installed[0] != 34:
        problems.append(f"minSdk is {installed[0]}, not 34")
    if installed[0] != catalog[0]:
        problems.append(f"minSdk {installed[0]} is not the catalog value {catalog[0]}")
    if installed[1] != catalog[1]:
        problems.append(f"targetSdk {installed[1]} is not the catalog value {catalog[1]}")
    if problems:
        return verdict(name, "fail", "; ".join(problems))
    return verdict(name, "pass", f"minSdk {installed[0]}, targetSdk {installed[1]} (catalog value)")


def device_class(qemu: str, boot_qemu: str, soc_manufacturer: str, hardware: str) -> str:
    """"t5" for an emulator or a non-Qualcomm SoC, "qualcomm", or "unknown"."""
    if qemu.strip() == "1" or boot_qemu.strip() == "1":
        return "t5"
    soc = soc_manufacturer.strip().lower()
    if soc in ("qti", "qualcomm"):
        return "qualcomm"
    if soc:
        return "t5"
    hw = hardware.strip().lower()
    if hw.startswith("qcom"):
        return "qualcomm"
    return "unknown"


# ---------------------------------------------------------------------------------------------
# Screens and texts


def screen_texts(dump: str | None) -> list[str] | None:
    """The text and content-desc values of a uiautomator dump, or None when there is no dump.

    Read with a pattern, not an XML parser: the dump comes from the device."""
    if not dump or "<hierarchy" not in dump:
        return None
    return [html.unescape(value).strip() for value in _UI_TEXT.findall(dump) if value.strip()]


def _string_files(repo: Path, language: str | None) -> tuple[list[Path], list[Path]]:
    roots = [repo / "app"] + sorted(p for p in (repo / "ui").glob("*") if p.is_dir()) + \
        sorted(p for p in (repo / "core").glob("*") if p.is_dir())
    default: list[Path] = []
    localised: list[Path] = []
    for root in roots:
        res = root / "src" / "main" / "res"
        default += sorted(res.glob("values/strings*.xml"))
        if language:
            localised += sorted(res.glob(f"values-{language}/strings*.xml"))
    return default, localised


def _strings(paths: list[Path]) -> dict[str, str]:
    found: dict[str, str] = {}
    for path in paths:
        try:
            root = ET.parse(path).getroot()
        except (ET.ParseError, OSError):
            continue
        for element in root.findall("string"):
            name = element.get("name")
            if name:
                found[name] = smokereport.unescape_android("".join(element.itertext()))
    return found


def texts_for_keys(repo: Path, keys: tuple[str, ...], language: str | None) -> dict[str, str]:
    """Texts of keys in the device language, else English. A key that no file defines is left out."""
    default_files, localised_files = _string_files(repo, language)
    default = _strings(default_files)
    localised = _strings(localised_files)
    return {k: localised.get(k) or default[k] for k in keys if k in default or k in localised}


def texts_for_values(repo: Path, english: tuple[str, ...], language: str | None) -> set[str]:
    """The device-language texts of every string whose English text is one of english."""
    default_files, localised_files = _string_files(repo, language)
    default = _strings(default_files)
    localised = _strings(localised_files)
    keys = [k for k, v in default.items() if v in english]
    return {localised.get(k) or default[k] for k in keys}


def _shows(texts: list[str], wanted: str) -> bool:
    return any(text == wanted or text.startswith(wanted) for text in texts)


def check_needs_labels(screens: dict[str, list[str] | None], titles: dict[str, str], needs: set[str]) -> dict:
    """At L1, the Protect or Health screen shows at least one "Needs ..." label.

    screens maps a screen name to its texts (None when not read); titles maps it to the title
    text that proves the screen is open. A label that is not on the visible part of a screen
    cannot be seen, so its absence is "not_checked", never a pass or a fail."""
    name = "needs_labels"
    if not needs:
        return verdict(name, "not_checked", "no app string has a Needs boot module or Needs LSPosed text")
    opened = []
    for screen, texts in screens.items():
        if texts is None or not _shows(texts, titles.get(screen, "\0")):
            continue
        opened.append(screen)
        shown = sorted({text for text in texts for label in needs if text.startswith(label)})
        if shown:
            return verdict(name, "pass", f"{screen} shows: {', '.join(shown[:3])}")
    if not opened:
        return verdict(name, "not_checked", "neither screen could be opened and read")
    return verdict(name, "not_checked", f"no Needs label on the visible part of {', '.join(opened)}; check by hand")


def check_boot_gap_hidden(health: list[str] | None, texts: dict[str, str]) -> dict:
    """With the boot module, the Health boot gap row shows no "Not active" or install text.

    The row must be on screen to judge it."""
    name = "boot_gap_hidden"
    if health is None or not _shows(health, texts.get(KEY_HEALTH_TITLE, "\0")):
        return verdict(name, "not_checked", "the Health screen could not be opened and read")
    if not _shows(health, texts.get(KEY_BOOT_GAP_TITLE, "\0")):
        return verdict(name, "not_checked", "the boot gap row is not on the visible part of Health")
    open_texts = [texts[k] for k in BOOT_GAP_OPEN_KEYS if k in texts and _shows(health, texts[k])]
    if open_texts:
        return verdict(name, "fail", f"Health still shows the boot gap: {', '.join(open_texts)}")
    return verdict(name, "pass", "the boot gap row shows no gap")


def check_degraded_banner(screens: dict[str, list[str] | None], texts: dict[str, str]) -> dict:
    """On a T5 device the degraded banner shows on Status or Health. A healthy headline fails."""
    name = "degraded_banner"
    shown = [texts[k] for k in (KEY_STATUS_DEGRADED, KEY_HEADLINE_DEGRADED)
             if k in texts and any(t is not None and _shows(t, texts[k]) for t in screens.values())]
    if shown:
        return verdict(name, "pass", f"shows: {shown[0]}")
    healthy = [texts[k] for k in HEALTHY_HEADLINE_KEYS
               if k in texts and any(t is not None and _shows(t, texts[k]) for t in screens.values())]
    if healthy:
        return verdict(name, "fail", f"a T5 device shows the healthy headline: {healthy[0]}")
    return verdict(name, "not_checked", "no degraded or healthy headline on the visible part of the screens")


# ---------------------------------------------------------------------------------------------
# Report


def config_id(model: str, serial_masked: str, provider: str, levels: str) -> str:
    raw = f"{model}-{serial_masked[-4:]}-{provider}-{levels}"
    return re.sub(r"[^A-Za-z0-9+._-]", "_", raw)


def smoke_features(smoke_report: dict | None) -> list[dict]:
    """One feature per smoke check, plus the smoke run itself."""
    if not isinstance(smoke_report, dict):
        return [verdict("smoke", "not_checked", "the smoke run wrote no report")]
    features = [verdict("smoke", "pass" if smoke_report.get("result") == "pass" else "fail",
                        f"test outcome {smoke_report.get('test_outcome', '?')}")]
    for check in smoke_report.get("checks", []):
        outcome = check.get("outcome")
        result = {"pass": "pass", "fail": "fail"}.get(outcome, "not_checked")
        features.append(verdict(f"smoke.{check.get('check', '?')}", result, str(check.get("detail", ""))))
    return features


def config_entry(
    device: dict,
    provider: str,
    claimed: str,
    detected: str | None,
    level_notes: list[str],
    device_kind: str,
    tier: dict,
    features: list[dict],
    recorded_utc: str,
) -> dict:
    """One configuration of the matrix. Its result is "pass" only when the claimed levels are the
    detected ones and every feature passed."""
    levels_ok = detected == claimed
    level_feature = verdict(
        "levels", "pass" if levels_ok else ("not_checked" if detected is None else "fail"),
        f"claimed {claimed}, found {detected or 'not clear'}" + (f"; {'; '.join(level_notes)}" if level_notes else ""),
    )
    all_features = [level_feature] + features
    results = {f["result"] for f in all_features}
    result = "fail" if "fail" in results else "not_checked" if "not_checked" in results else "pass"
    return {
        "id": config_id(device.get("model", "unknown"), device.get("serial", "????"), provider, claimed),
        "device": device,
        "device_class": device_kind,
        "provider": provider,
        "levels": {"claimed": claimed, "detected": detected},
        "tier": tier,
        "features": all_features,
        "manual": {},
        "result": result,
        "recorded_utc": recorded_utc,
    }


def merge(report: dict | None, entry: dict) -> dict:
    """The report with this configuration added, or replaced when its ID is already there. Manual
    notes of a replaced entry are dropped: they belong to the old run."""
    configs = [c for c in (report or {}).get("configurations", []) if isinstance(c, dict) and c.get("id") != entry["id"]]
    configs.append(entry)
    configs.sort(key=lambda c: c["id"])
    return {"schema": REPORT_SCHEMA, "configurations": configs, "acceptance": acceptance(configs)}


def add_note(report: dict, config: str, item: str, result: str, detail: str) -> dict:
    if item not in MANUAL_ITEMS:
        raise ValueError(f"unknown item {item}; known: {', '.join(MANUAL_ITEMS)}")
    if result not in RESULTS:
        raise ValueError(f"unknown result {result}")
    configs = report.get("configurations", [])
    entry = next((c for c in configs if c.get("id") == config), None)
    if entry is None:
        raise ValueError(f"no configuration {config} in the report")
    entry.setdefault("manual", {})[item] = {"result": result, "detail": detail}
    report["acceptance"] = acceptance(configs)
    return report


def _feature(config: dict, name: str) -> str | None:
    found = next((f for f in config.get("features", []) if f.get("feature") == name), None)
    return found["result"] if found else None


def _manual(config: dict, item: str) -> str | None:
    note = config.get("manual", {}).get(item)
    return note.get("result") if isinstance(note, dict) else None


def _combine(results: list[str | None]) -> str:
    if any(r == "fail" for r in results):
        return "fail"
    if not results or any(r != "pass" for r in results):
        return "not_checked"
    return "pass"


def acceptance(configs: list[dict]) -> dict:
    """The result of each acceptance item from the configurations. "not_recorded" means that no
    configuration covers the item yet."""
    out: dict[str, dict] = {}

    manifest = [c for c in configs if _feature(c, "manifest_sdk") is not None]
    out["manifest_sdk"] = _item([_feature(c, "manifest_sdk") for c in manifest], manifest)

    reference_l1 = [c for c in configs if c.get("device", {}).get("model") == REFERENCE_MODEL
                    and c["levels"]["claimed"] == "L1" and c.get("device_class") == "qualcomm"]
    per_provider = []
    missing = []
    for provider in PROVIDERS:
        runs = [c for c in reference_l1 if c.get("provider") == provider]
        if not runs:
            missing.append(provider)
            continue
        per_provider.append(_combine([c["result"] for c in runs]))
    item = _item(per_provider, reference_l1)
    if missing and item["result"] != "fail":
        item = {"result": "not_recorded" if not reference_l1 else "not_checked",
                "configurations": item["configurations"],
                "detail": f"no L1 run of the reference model with {', '.join(missing)}"}
    out["root_providers_l1"] = item

    l1 = [c for c in configs if c["levels"]["claimed"] == "L1"]
    out["l1_only_gating"] = _item(
        [_combine([c["result"], _feature(c, "needs_labels"), _manual(c, "l1_gating_reasons")]) for c in l1], l1)

    full = [c for c in configs if c["levels"]["claimed"] == "L1+L2+L3"]
    out["all_levels"] = _item([_combine([c["result"], _feature(c, "boot_gap_hidden")]) for c in full], full)

    t5 = [c for c in configs if c.get("device_class") == "t5"]
    out["t5_degraded"] = _item(
        [_combine([_feature(c, "degraded_banner"), _manual(c, "framework_features")]) for c in t5], t5)
    return out


def _item(results: list[str | None], configs: list[dict]) -> dict:
    ids = [c["id"] for c in configs]
    if not configs:
        return {"result": "not_recorded", "configurations": [], "detail": "no configuration covers it yet"}
    return {"result": _combine(results), "configurations": ids, "detail": f"{len(ids)} configuration(s)"}


def render_text(report: dict) -> str:
    lines = ["NightJar Mast compatibility matrix", ""]
    for config in report.get("configurations", []):
        lines.append(f"{config['id']}: {config['result'].upper()} ({config['device_class']},"
                     f" tier {config['tier'].get('assigned', '?')})")
        for feature in config["features"]:
            lines.append(f"    {feature['feature']:<24} {feature['result']:<12} {feature['detail']}")
        for item, note in sorted(config.get("manual", {}).items()):
            lines.append(f"    manual {item:<17} {note['result']:<12} {note['detail']}")
    lines.append("")
    for item, result in report.get("acceptance", {}).items():
        lines.append(f"{item:<20} {result['result'].upper():<13} {result['detail']}")
    return "\n".join(lines) + "\n"
