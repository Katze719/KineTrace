"""Join monotonic Linux replay timestamps with scheduler tracepoints by TID."""

import argparse
import bisect
import csv
from collections import defaultdict


def slices(events):
    # A switch-out without a wakeup before the next switch-in is preemption.
    previous, wake, cpu = None, None, None
    for ts, action, core in sorted(events):
        if action == "wake":
            wake = ts
        elif action == "in":
            if previous is not None and cpu is None:
                if wake is None:
                    yield previous, ts, "preempted", None
                else:
                    yield previous, wake, "blocked", None
                    yield wake, ts, "runnable", None
            previous, wake, cpu = ts, None, core
        elif action == "out":
            if cpu is not None:
                yield previous, ts, "running", cpu
            previous, cpu = ts, None
    if cpu is not None:
        yield previous, 2**63 - 1, "running", cpu


def analyze(trace, frames):
    by_tid = defaultdict(list)
    for row in trace:
        by_tid[row["tid"]].append((int(row["ns"]), row["event"], row["cpu"]))
    threads = {}
    for tid, events in by_tid.items():
        spans = list(slices(events))
        threads[tid] = ([s[0] for s in spans], spans)
    for f in frames:
        start, ready, track, end = [
            int(f[key + "_ns"]) for key in ("start", "ready", "track", "end")
        ]
        result = {
            "frame_id": f["frame_id"],
            "pts_us": f["pts_us"],
            "buffer_wait_us": (int(f["acquired_ns"]) - int(f["wait_ns"])) // 1000,
            "queue_us": (start - int(f["queued_ns"])) // 1000,
            "preprocess_us": (ready - start) // 1000,
            "order_wait_us": (track - ready) // 1000,
            "track_us": (end - track) // 1000,
            "total_us": (end - int(f["queued_ns"])) // 1000,
        }
        for stage, lo, hi in [("worker", start, ready), ("tracker", track, end)]:
            times, spans = threads[f[stage + "_tid"]]
            index = bisect.bisect_right(times, lo) - 1
            cpu = []
            durations = defaultdict(int)
            if index < 0:
                raise ValueError(
                    f"No scheduler data at start of {stage} frame {f['frame_id']}"
                )
            # Initial wakeup before entry is separate from interruptions inside this stage.
            wake = None
            if index and spans[index - 1][2] == "runnable":
                a, b, _, _ = spans[index - 1]
                earliest = int(f["queued_ns"]) if stage == "worker" else ready
                if b >= earliest:
                    wake = (b - a) // 1000
            for i in range(index, bisect.bisect_left(times, hi)):
                a, b, kind, core = spans[i]
                durations[kind] += max(0, min(hi, b) - max(lo, a))
                if core is not None:
                    cpu.append(core)
            result[stage + "_cpu_us"] = durations["running"] // 1000
            result[stage + "_wake_us"] = wake
            result[stage + "_blocked_us"] = durations["blocked"] // 1000
            result[stage + "_interrupted_us"] = (
                durations["preempted"] + durations["runnable"]
            ) // 1000
            result[stage + "_cores"] = ">".join(cpu)
        yield result


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("events")
    parser.add_argument("frames")
    parser.add_argument("output")
    args = parser.parse_args()
    with open(args.events) as events, open(args.frames) as frames:
        result = list(analyze(csv.DictReader(events), csv.DictReader(frames)))
    with open(args.output, "x") as out:
        writer = csv.DictWriter(out, fieldnames=result[0].keys())
        writer.writeheader()
        writer.writerows(result)
    print("slowest", max(result, key=lambda r: r["total_us"]))
