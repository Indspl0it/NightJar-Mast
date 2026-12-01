"""Parsers and the verdict for the bridge throughput and memory run. Standard library only.

Memory is the resident set of the bridge without the pages of the ring file mapping: the ring is a
64 MB file that the kernel can drop and reload at any time, so it is not bridge memory. The value
comes from /proc/<pid>/smaps: the sum of Rss over every mapping, minus the Rss of mappings of the
ring file.
"""

from __future__ import annotations

import re
from dataclasses import dataclass, field

KIB = 1024
MIB = 1024 * KIB

RSS_LIMIT_BYTES = 48 * MIB
GROWTH_LIMIT_BYTES = 1 * MIB
GROWTH_WINDOW_S = 300.0

_MAPPING_HEADER = re.compile(r"^[0-9a-f]+-[0-9a-f]+\s+\S{4}\s+[0-9a-f]+\s+\S+\s+\d+\s*(.*)$")
_RSS_LINE = re.compile(r"^Rss:\s+(\d+)\s+kB\s*$")
_DROPPED = re.compile(r"dropped_total\s*[=:]\s*(\d+)")


@dataclass
class Sample:
    t_s: float
    rss_bytes: int
    ring_bytes: int

    @property
    def rss_without_ring(self) -> int:
        return self.rss_bytes - self.ring_bytes


@dataclass
class Verdict:
    status: str  # pass, fail or not_checked
    reasons: list[str] = field(default_factory=list)
    numbers: dict = field(default_factory=dict)


def parse_smaps(text: str, ring_file: str) -> tuple[int, int] | None:
    """(total Rss, ring Rss) in bytes from /proc/<pid>/smaps, or None when nothing parses.

    A mapping counts as the ring when its path ends with ring_file.
    """
    total = 0
    ring = 0
    current_is_ring = False
    seen_mapping = False
    for line in text.splitlines():
        header = _MAPPING_HEADER.match(line)
        if header:
            seen_mapping = True
            path = header.group(1).strip()
            current_is_ring = bool(ring_file) and path.endswith(ring_file)
            continue
        rss = _RSS_LINE.match(line)
        if rss:
            value = int(rss.group(1)) * KIB
            total += value
            if current_is_ring:
                ring += value
    return (total, ring) if seen_mapping else None


def parse_dropped_total(log: str) -> int | None:
    """The last dropped_total value the replay or the bridge printed, or None."""
    values = _DROPPED.findall(log)
    return int(values[-1]) if values else None


def value_at(samples: list[Sample], t_s: float) -> Sample | None:
    """The last sample at or before t_s."""
    before = [s for s in samples if s.t_s <= t_s]
    return before[-1] if before else None


def evaluate(
    samples: list[Sample],
    duration_s: float,
    dropped_total: int | None,
    exited_early_at_s: float | None,
) -> Verdict:
    """Apply the limits: dropped_total 0, peak at most 48 MB, growth over the last 5 min at most 1 MB."""
    reasons: list[str] = []
    not_checked: list[str] = []
    numbers: dict = {"samples": len(samples)}
    if exited_early_at_s is not None:
        reasons.append(f"the bridge ended after {exited_early_at_s:.0f} s of {duration_s:.0f} s")
    if len(samples) < 2:
        not_checked.append("fewer than 2 memory samples")
    else:
        peak = max(s.rss_without_ring for s in samples)
        numbers["peak_rss_without_ring_bytes"] = peak
        if peak > RSS_LIMIT_BYTES:
            reasons.append(f"peak RSS without the ring is {peak / MIB:.1f} MB, more than 48 MB")
        last = samples[-1]
        if last.t_s < GROWTH_WINDOW_S:
            not_checked.append(f"the run lasted {last.t_s:.0f} s, less than the 5 min growth window")
        else:
            start = value_at(samples, last.t_s - GROWTH_WINDOW_S)
            if start is None:
                not_checked.append("no sample at the start of the growth window")
            else:
                growth = last.rss_without_ring - start.rss_without_ring
                numbers["growth_last_5_min_bytes"] = growth
                if growth > GROWTH_LIMIT_BYTES:
                    reasons.append(f"RSS grew {growth / MIB:.2f} MB over the last 5 min, more than 1 MB")
        if samples[-1].t_s + 1 < duration_s and exited_early_at_s is None:
            not_checked.append(f"samples stop at {samples[-1].t_s:.0f} s of {duration_s:.0f} s")
    numbers["dropped_total"] = dropped_total
    if dropped_total is None:
        not_checked.append("no dropped_total value in the bridge output")
    elif dropped_total != 0:
        reasons.append(f"dropped_total is {dropped_total}, not 0")
    if reasons:
        return Verdict("fail", reasons + not_checked, numbers)
    if not_checked:
        return Verdict("not_checked", not_checked, numbers)
    return Verdict("pass", ["no drops, memory within the limits"], numbers)
