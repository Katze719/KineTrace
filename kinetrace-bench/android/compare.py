"""Compare paired on-device traces and reject any changed tracker result."""

import collections
import csv
import json
import math
import statistics
import sys
from pathlib import Path


def quantiles(rows, key="ns"):
    values = sorted(int(r[key]) for r in rows)
    return [
        round(values[math.ceil(q * len(rows)) - 1] / 1000, 2) for q in (0.5, 0.95, 0.99)
    ]


def read(folder, variant, expected):
    rows = []
    pairs = []
    for n in range(1, 4):
        with (folder / f"{variant}-{n}.csv").open() as f:
            group = list(csv.DictReader(f))
        assert len(group) == 900, "expected three complete 300-frame runs"
        assert [(int(r["run"]), int(r["frame"])) for r in group] == [
            (n, i) for n in range(1, 4) for i in range(300)
        ]
        for r in group:
            assert r["state"] in ("1", "2", "3")
            fields = ("state", "x", "y", "vx", "vy", "confidence")
            result = tuple(r[k] for k in fields)
            frame = int(r["frame"])
            if expected.setdefault(frame, result) != result:
                raise ValueError(f"{variant} frame {frame} differs from reference")
        pairs.append(quantiles(group))
        rows.extend(group)
    assert len(expected) == 300
    return {
        "wall_us": quantiles(rows),
        "cpu_us": quantiles(rows, "cpu_ns"),
        "tracked_us": quantiles([r for r in rows if r["state"] == "1"]),
        "occluded_us": quantiles([r for r in rows if r["state"] != "1"]),
        "mean_us": round(statistics.mean(int(r["ns"]) for r in rows) / 1000, 2),
        "cpu_counts": collections.Counter(r["core"] for r in rows),
        "groups_us": pairs,
    }


if __name__ == "__main__":
    folder = Path(sys.argv[1])
    expected = {}
    data = {name: read(folder, name, expected) for name in ("before", "after")}
    data["states"] = collections.Counter(row[0] for row in expected.values())
    data["mean_speedup"] = round(
        data["before"]["mean_us"] / data["after"]["mean_us"], 3
    )
    for variant in ["before", "after"]:
        path = folder / f"{variant}-workload.csv"
        if path.exists():
            with path.open() as f:
                rows = list(csv.DictReader(f))
            assert len(rows) == 300
            data[variant].update(
                resize_us=quantiles(rows, "resize_ns"),
                ten_regions_us=quantiles(rows, "ten_regions_ns"),
            )
    if (folder / "reader.csv").is_file():
        with (folder / "reader.csv").open() as f:
            frames = list(csv.DictReader(f))
        data["reader"] = {}
        for mode in ("poll", "event"):
            part = [r for r in frames if r["mode"] == mode]
            data["reader"][mode] = {
                "count": len(part),
                "latency_us": quantiles(part),
                "cpu_us": quantiles(part, "cpu_ns"),
                "mean_attempts": round(
                    statistics.mean(int(r["attempts"]) for r in part), 2
                ),
            }
    print(json.dumps(data, indent=2))
