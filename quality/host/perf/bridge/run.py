#!/usr/bin/env python3
"""Bridge throughput and memory run on a lab device.

The run pushes a redacted capture, starts the bridge in file-replay mode as root, and samples
/proc/<pid>/smaps every few seconds for the whole run (10 min at 1,000 frames/s by default). At
the end it reads the last dropped_total value that the bridge printed and judges:
  - dropped_total is 0,
  - the bridge RSS without the ring file pages stays at or below 48 MB,
  - that RSS grows by at most 1 MB over the last 5 minutes.

The replay command comes from --replay-cmd, a device command template with the placeholders
{capture}, {rate} and {duration_s}. The bridge must print "dropped_total=<n>" (or
"dropped_total: <n>") to its standard output or standard error when the replay ends.

LAB DEVICE ONLY: the run starts a root process and writes to /data/local/tmp. The script refuses
to run without --lab-device and refuses the reference phone model unless --allow-reference-model
is set. Never run it on the daily phone.

Usage:
    python run.py --lab-device --capture CAPTURE --replay-cmd "TEMPLATE" --ring-file NAME
                  [--rate 1000] [--duration-s 600] [--sample-s 5] [--serial S] [--out DIR]
Exit codes: 0 pass, 1 fail, 2 not checked or could not run. Report: out/report.json, out/samples.csv.
Standard library only.
"""

from __future__ import annotations

import argparse
import csv
import json
import shlex
import sys
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parents[1] / "common"))

import adb  # noqa: E402  (path set above)
import perfcalc  # noqa: E402

REFERENCE_MODEL = "CPH2649"
DEVICE_CAPTURE = "/data/local/tmp/nj_perf_capture.bin"
DEVICE_LOG = "/data/local/tmp/nj_perf_bridge.log"
STOP_GRACE_S = 10
# A hard cap on samples, so a wrong --sample-s cannot fill memory: 10 min at 1 s is 600.
MAX_SAMPLES = 20_000
PLACEHOLDERS = ("{capture}", "{rate}", "{duration_s}")


class RunError(RuntimeError):
    pass


def render_command(template: str, rate: int, duration_s: int) -> str:
    """Fill the template. The capture path is fixed, so no caller text reaches the shell unquoted."""
    if "{capture}" not in template:
        raise RunError("--replay-cmd must contain {capture}")
    try:
        return template.format(capture=shlex.quote(DEVICE_CAPTURE), rate=rate, duration_s=duration_s)
    except (KeyError, IndexError, ValueError) as error:
        raise RunError(f"--replay-cmd has an unknown placeholder: {error}. Use {', '.join(PLACEHOLDERS)}.") from error


def alive(serial: str, pid: int) -> bool:
    out = adb.root_shell(f"test -d /proc/{pid} && echo yes || echo no", serial, check=False)
    return out.strip().endswith("yes")


def start_bridge(serial: str, command: str) -> int:
    started = adb.root_shell(f"nohup {command} > {DEVICE_LOG} 2>&1 < /dev/null & echo $!", serial)
    lines = [line.strip() for line in started.splitlines() if line.strip()]
    if not lines or not lines[-1].isdigit():
        raise RunError(f"could not read the bridge PID: {started!r}")
    pid = int(lines[-1])
    time.sleep(1)
    if not alive(serial, pid):
        log = adb.root_shell(f"tail -n 40 {DEVICE_LOG}", serial, check=False)
        raise RunError(f"the bridge ended at once. Last log lines:\n{log}")
    return pid


def stop_bridge(serial: str, pid: int) -> None:
    if not alive(serial, pid):
        return
    adb.root_shell(f"kill -TERM {pid}", serial, check=False)
    deadline = time.monotonic() + STOP_GRACE_S
    while time.monotonic() < deadline and alive(serial, pid):
        time.sleep(1)
    if alive(serial, pid):
        adb.root_shell(f"kill -KILL {pid}", serial, check=False)


def sample_loop(serial: str, pid: int, duration_s: float, sample_s: float, ring_file: str):
    samples: list[perfcalc.Sample] = []
    unparsed = 0
    exited_at = None
    start = time.monotonic()
    while len(samples) < MAX_SAMPLES:
        t = time.monotonic() - start
        if t > duration_s:
            break
        smaps = adb.root_shell(f"cat /proc/{pid}/smaps 2>/dev/null", serial, check=False, timeout=30)
        parsed = perfcalc.parse_smaps(smaps, ring_file)
        if parsed is None:
            if not alive(serial, pid):
                exited_at = t
                break
            unparsed += 1
        else:
            samples.append(perfcalc.Sample(round(t, 1), parsed[0], parsed[1]))
        time.sleep(max(0.0, sample_s - ((time.monotonic() - start) - t)))
    return samples, unparsed, exited_at


def write_outputs(out: Path, samples, verdict: perfcalc.Verdict, meta: dict) -> None:
    out.mkdir(parents=True, exist_ok=True)
    with open(out / "samples.csv", "w", newline="", encoding="utf-8") as handle:
        writer = csv.writer(handle)
        writer.writerow(["t_s", "rss_bytes", "ring_rss_bytes", "rss_without_ring_bytes"])
        for s in samples:
            writer.writerow([s.t_s, s.rss_bytes, s.ring_bytes, s.rss_without_ring])
    report = {"status": verdict.status, "reasons": verdict.reasons, "numbers": verdict.numbers, **meta}
    (out / "report.json").write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")


def parse_args(argv: list[str]) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="Bridge throughput and memory run (lab device only).")
    parser.add_argument("--lab-device", action="store_true", help="confirm that the device is a lab device")
    parser.add_argument("--allow-reference-model", action="store_true")
    parser.add_argument("--serial")
    parser.add_argument("--capture", type=Path, required=True, help="redacted reference capture")
    parser.add_argument("--replay-cmd", required=True, help="device command template, see the module help")
    parser.add_argument("--ring-file", required=True, help="file name or path end of the ring mapping")
    parser.add_argument("--rate", type=int, default=1000, help="frames per second")
    parser.add_argument("--duration-s", type=int, default=600)
    parser.add_argument("--sample-s", type=float, default=5.0)
    parser.add_argument("--out", type=Path, default=HERE / "out")
    args = parser.parse_args(argv)
    if not args.lab_device:
        parser.error("this run starts a root process. Pass --lab-device, and never use the daily phone.")
    if args.rate <= 0 or args.duration_s <= 0 or args.sample_s <= 0:
        parser.error("--rate, --duration-s and --sample-s must be more than 0")
    if args.duration_s / args.sample_s > MAX_SAMPLES:
        parser.error(f"--duration-s / --sample-s gives more than {MAX_SAMPLES} samples")
    if not args.ring_file.strip():
        parser.error("--ring-file must not be empty")
    return args


def main(argv: list[str]) -> int:
    args = parse_args(argv)
    meta = {"rate": args.rate, "duration_s": args.duration_s, "sample_s": args.sample_s, "capture": args.capture.name}
    try:
        if not args.capture.is_file() or args.capture.stat().st_size == 0:
            raise RunError(f"capture missing or empty: {args.capture}")
        command = render_command(args.replay_cmd, args.rate, args.duration_s)
        serial = adb.select_device(args.serial)
        model = adb.shell("getprop ro.product.model", serial).strip()
        meta.update({"serial": serial, "model": model})
        if model == REFERENCE_MODEL and not args.allow_reference_model:
            raise RunError(f"{model} is the reference daily phone model. Use a lab device.")
        adb.run(["push", str(args.capture), DEVICE_CAPTURE], serial, timeout=600)
        pid = None
        try:
            pid = start_bridge(serial, command)
            samples, unparsed, exited_at = sample_loop(serial, pid, args.duration_s, args.sample_s, args.ring_file)
        finally:
            if pid is not None:
                stop_bridge(serial, pid)
            log = adb.root_shell(f"cat {DEVICE_LOG} 2>/dev/null", serial, check=False, timeout=60)
            (args.out).mkdir(parents=True, exist_ok=True)
            (args.out / "bridge.log").write_text(log, encoding="utf-8")
            adb.root_shell(f"rm -f {DEVICE_CAPTURE} {DEVICE_LOG}", serial, check=False)
        verdict = perfcalc.evaluate(samples, args.duration_s, perfcalc.parse_dropped_total(log), exited_at)
        if samples and all(s.ring_bytes == 0 for s in samples):
            verdict.reasons.append(f"note: no mapping ends with {args.ring_file}; nothing was taken off as ring pages")
        if unparsed:
            verdict.reasons.append(f"note: {unparsed} sample(s) could not be read")
    except (RunError, adb.AdbError, OSError) as error:
        samples = []
        verdict = perfcalc.Verdict("not_checked", [str(error)])
    write_outputs(args.out, samples, verdict, meta)
    print(f"{verdict.status}: {'; '.join(verdict.reasons)}")
    return {"pass": 0, "fail": 1}.get(verdict.status, 2)


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
