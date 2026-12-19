"""Warm up each configuration, measure 3 paired control/tracing runs, verify equality."""

import argparse
import csv
import hashlib
import json
import platform
import statistics
import subprocess as sp
import tempfile
import time
from pathlib import Path

root = Path(__file__).resolve().parents[1]
parser = argparse.ArgumentParser()
parser.add_argument("video", type=Path)
parser.add_argument("taps", type=Path)
parser.add_argument(
    "--vulkan", action="store_true", help="also measure Vulkan/CPU readback"
)
parser.add_argument("--runs", type=int, default=3)
args = parser.parse_args()
assert args.runs >= 3
exe = root / "target/release/kinetrace"
digest = lambda path: hashlib.sha256(path.read_bytes()).hexdigest()
info = {
    "cpu": next(
        s.split(":")[1].strip()
        for s in Path("/proc/cpuinfo").read_text().splitlines()
        if s.startswith("model name")
    ),
    "kernel": platform.release(),
    "clip": args.video.name,
    "release_sha256": digest(exe),
    "source_sha256": digest(args.video),
    "model": "sparse-LK",
    "runs": args.runs,
}
reference = None


def replay(workers, traced):
    global reference
    with tempfile.TemporaryDirectory() as name:
        d = Path(name)
        track = d / "track"
        trace = d / "trace"
        cmd = [exe, "replay", args.video, args.taps, track, "--workers", str(workers)]
        if traced:
            cmd += ["--trace", trace]
        start = time.perf_counter()
        run = sp.run(cmd, check=True, stderr=sp.PIPE, text=True)
        elapsed = time.perf_counter() - start
        latency = json.loads(run.stderr.split("p99]=")[1])
        if reference is None:
            reference = digest(track)
            header = json.loads(track.read_text().splitlines()[0])
            info.update(
                source=header["source"],
                analysis=header["analysis"],
                track_sha256=reference,
            )
        assert reference == digest(track), "nondeterministic measurements"
        result = {
            "workers": workers,
            "trace": traced,
            "seconds": round(elapsed, 4),
            "p50_us": latency[0],
            "p95_us": latency[1],
            "p99_us": latency[2],
        }
        if traced:
            data = list(csv.DictReader(trace.read_text().splitlines()))
            for field, a, b in [
                ("buffer", "wait", "acquired"),
                ("prepare", "start", "ready"),
                ("tracker", "track", "end"),
            ]:
                result[field + "_median_us"] = statistics.median(
                    (int(r[b + "_ns"]) - int(r[a + "_ns"])) / 1000 for r in data
                )
        return result


def compare_devices():
    rows = {}
    with tempfile.TemporaryDirectory() as name:
        ref = None
        for kind in ("cpu", "vulkan"):
            costs = []
            for n in range(args.runs):
                file = Path(name) / kind
                cmd = [exe, "preview", args.video, "--difference", "35", "--dump", file]
                if kind == "vulkan":
                    cmd.append("--vulkan")
                result = sp.run(cmd, check=True, stderr=sp.PIPE, text=True)
                ns = json.loads(result.stderr.split("p99]=")[1])
                costs.append(ns[0])
                # Stream the hash so a long clip does not have to fit in RAM.
                with file.open("rb") as f:
                    actual = hashlib.file_digest(f, "sha256").hexdigest()
                file.unlink()
                if ref is None:
                    ref = actual
                assert actual == ref, "GPU output mismatch"
            rows[kind] = statistics.median(costs)
    return {"p50_ns": rows, "backend": min(rows, key=rows.get)}


for workers in [1, 2]:
    replay(workers, False)
results = [
    replay(w, t) for _ in range(args.runs) for w in [1, 2] for t in (False, True)
]
costs = {
    w: statistics.median(
        row["p99_us"] for row in results if row["workers"] == w and not row["trace"]
    )
    for w in (1, 2)
}
info.update(
    workers=min(costs, key=costs.get), median_p99_us=costs, measurements=results
)
if args.vulkan:
    info["difference"] = compare_devices()
print(json.dumps(info, indent=2))
