"""Summarize paired tracker times from KineTrace's preview-only test."""

import argparse
import csv
import json
import math
import statistics
from pathlib import Path


def summarize(rows):
    def series(key):
        return [float(r[key]) for r in rows]

    def quantiles(data):
        data = sorted(data)
        return [round(data[math.ceil(q * len(data)) - 1], 3) for q in (0.5, 0.95, 0.99)]

    base = [v / 1000 for v in series("baseline_ns")]
    preview = [v / 1000 for v in series("preview_ns")]
    ages = series("age_us")
    intervals = series("interval_us")
    if min(intervals) <= 0 or min(base + preview) <= 0:
        raise ValueError("invalid timestamps or durations")
    return {
        "frames": len(rows),
        "reused": int(sum(series("reused"))),
        "tracked_both": sum(
            r["baseline_state"] == r["preview_state"] == "1" for r in rows
        ),
        "state_differences": sum(
            r["baseline_state"] != r["preview_state"] for r in rows
        ),
        "max_position_delta_analysis_px": round(max(series("delta_px")), 4),
        "fps": round(1e6 / statistics.mean(intervals), 3),
        "gaps_over_50_ms": sum(i > 50000 for i in intervals),
        "age_ms": quantiles([i / 1000 for i in ages]) if min(ages) >= 0 else None,
        "baseline_mean_us": round(statistics.mean(base), 3),
        "preview_mean_us": round(statistics.mean(preview), 3),
        "reduction_percent": round(100 * (1 - sum(preview) / sum(base)), 2),
        "baseline_us": quantiles(base),
        "preview_us": quantiles(preview),
    }


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("csv", type=Path, nargs="+")
    parser.add_argument("--warmup", type=int, default=30)
    args = parser.parse_args()
    if args.warmup < 1:
        parser.error("exclude at least the first frame without an interval")
    groups = []
    for path in args.csv:
        with path.open() as src:
            rows = list(csv.DictReader(src))[args.warmup :]
        if not rows or len({r["reference_first"] for r in rows}) != 2:
            parser.error("need both execution orders after warmup")
        groups.append(rows)
    print(
        json.dumps(
            {
                "warmup_frames_per_run": args.warmup,
                "runs": [summarize(g) for g in groups],
                "combined": summarize([r for g in groups for r in g]),
            },
            indent=2,
        )
    )
