#!/usr/bin/env python3
"""Summarize measured server times between markers from the two Minecraft processes."""
import math
import re
import statistics
from pathlib import Path

root = Path(__file__).resolve().parents[1] / "build" / "client-smoke"
phases = [(name, int(time)) for name, time, tick in
          (line.split() for line in (root / "phases.txt").read_text().splitlines())]
log = (root / "host.log").read_text(errors="replace")
ticks = [(int(tick), int(time), int(ns) / 1e6) for tick, time, ns in
         re.findall(r"tick=(\d+) time=(\d+) elapsed_ns=(\d+)", log)]
actions = [(int(tick), name, float(wait), float(ms)) for tick, name, wait, ms in
           re.findall(r"tick=(\d+) action=(\w+) queue_ms=([0-9.]+) ms=([0-9.]+)", log)]
assert ticks and phases[-1][0] == "end" and (root / "PASS.txt").is_file()
print("phase ticks seconds mean_ms median_ms p95_ms max_ms max_tick")
for (name, start), (_, end) in zip([("startup", ticks[0][1])] + phases, phases):
    sample = [(ms, tick) for tick, time, ms in ticks if start <= time < end]
    if not sample:
        continue
    values = sorted(ms for ms, tick in sample)
    print(name, len(values), (end - start) / 1000, *(round(x, 4) for x in
          (statistics.mean(values), statistics.median(values),
           values[math.ceil(.95 * len(values)) - 1], max(values))), max(sample)[1])
times = {tick: ms for tick, time, ms in ticks}
print("tick action queue_ms handle_ms total_tick_ms")
for tick, name, wait, ms in actions:
    print(tick, name, wait, ms, round(times[tick], 4))
