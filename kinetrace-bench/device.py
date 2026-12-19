"""Summarize only app telemetry. Does not read original.mp4 or tracking rectangles."""

import argparse
import collections
import csv
import json
import math
import re
import statistics
from pathlib import Path


def quantiles(values):
    data = sorted(values)
    return (
        [data[math.ceil(q * len(data)) - 1] for q in (0.5, 0.95, 0.99)]
        if data
        else None
    )


def summarize(folder):
    log = (folder / "long.txt").read_text()
    metrics = list(csv.DictReader((folder / "long.csv").read_text().splitlines()))
    header = log.splitlines()[0]
    baseline = [int(t) for t in re.findall(r"scalar_ns=(\d+)", log)]
    optimized = [int(t) for t in re.findall(r"optimized_ns=(\d+)", log)]
    assert len(baseline) >= 3 and len(baseline) == len(optimized)
    battery = [
        int(s["battery_tenths_c"]) / 10
        for s in metrics
        if int(s["battery_tenths_c"]) >= 0
    ]
    states = collections.Counter(s["state"] for s in metrics)
    summary = {
        "device": header,
        "comparisons_ns": {"scalar": baseline, "optimized": optimized},
        "speedup": round(statistics.median(baseline) / statistics.median(optimized), 2),
        "thermal_status": sorted({int(s["thermal"]) for s in metrics}),
        "samples_by_state": states,
        "tracked_fraction": round(states["1"] / len(metrics), 4),
    }
    if battery:
        summary["battery_c_start_max_end"] = [battery[0], max(battery), battery[-1]]
    final = re.search(r"video frames=(\d+) gaps=(\d+) duration_us=(\d+)", log)
    if final:
        frames, gaps, duration = map(int, final.groups())
        summary.update(
            frames=frames,
            gaps_over_50_ms=gaps,
            duration_us=duration,
            fps=round((frames - 1) * 1e6 / duration, 3),
            completed_30min=duration >= 1_800_000_000,
        )
        data = list(csv.DictReader((folder / "analysis.csv").read_text().splitlines()))
        summary.update(
            analysis_frames=len(data),
            unmatched_count=frames - len(data),
            analysis_us_p50_p95_p99=quantiles(int(s["analysis_us"]) for s in data),
            quality_changes=[(s["pts_us"], s["change"]) for s in data if s["change"]],
        )
        ages = [int(s["input_age_us"]) for s in data]
        if ages and min(ages) >= 0:
            summary["sensor_to_result_us_p50_p95_p99"] = quantiles(
                int(s["input_age_us"]) + int(s["analysis_us"]) for s in data
            )
        summary["minutes"] = []
        for i in range(math.ceil(duration / 60_000_000)):
            group = [s for s in data if int(s["pts_us"]) // 60_000_000 == i]
            if group:
                summary["minutes"].append(
                    {
                        "minute": i,
                        "frames": len(group),
                        "p99_us": quantiles(int(s["analysis_us"]) for s in group)[2],
                    }
                )
    else:
        summary["elapsed_ms"] = int(metrics[-1]["elapsed_ms"])
    return summary


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("folder", type=Path)
    print(json.dumps(summarize(parser.parse_args().folder), indent=2))
