"""Join KineTrace markers with scheduling slices. Requires perfetto and protobuf."""

import argparse
import bisect
import csv
import math

from perfetto.trace_processor import TraceProcessor


def quantiles(values):
    data = sorted(values)
    return (
        [data[math.ceil(q * len(data)) - 1] for q in (0.5, 0.95, 0.99)]
        if data
        else None
    )


def analyze(tp):
    def counter(name):
        return [
            (r.ts, int(r.value))
            for r in tp.query(f"""
            SELECT c.ts,c.value FROM counter c JOIN counter_track t ON c.track_id=t.id
            WHERE t.name='{name}' ORDER BY c.ts""")
        ]

    ids = counter("analysis frame")
    sensor = counter("sensor us")
    frames = list(
        tp.query("""
        SELECT s.ts,s.dur,t.utid FROM slice s JOIN thread_track t ON s.track_id=t.id
        WHERE s.name='Y / tracking / crop' AND s.dur>0 ORDER BY s.ts""")
    )
    if not frames or not ids:
        raise ValueError("Missing KineTrace markers. Start recording before tracing.")
    states = {}
    for utid in {f.utid for f in frames}:
        rows = list(
            tp.query(f"""
            SELECT ts,dur,state,cpu FROM thread_state
            WHERE utid={utid} AND dur>0 ORDER BY ts""")
        )
        states[utid] = ([r.ts for r in rows], rows)
    ages = [v for _, v in counter("preview age us")]
    if ages and min(ages) < 0:
        print("Sensor clock mismatch. Preview age unavailable.")
    else:
        print("preview age us (p50/p95/p99)", quantiles(ages))
    print(
        "input to overlay us (p50/p95/p99)",
        quantiles(v for _, v in counter("input to overlay us")),
    )
    print("encoder outputs", len(counter("encoder frame")))
    print(
        "tracker us (p50/p95/p99)",
        quantiles(
            r.dur // 1000
            for r in tp.query("SELECT dur FROM slice WHERE name='tracker' AND dur>0")
        ),
    )

    def previous(points, ts):
        i = bisect.bisect_right(points, (ts, math.inf))
        return points[i - 1][1] if i else None

    for frame in frames:
        times, rows = states[frame.utid]
        i = bisect.bisect_right(times, frame.ts) - 1
        if i < 0:
            continue
        # Find the first runnable interval after sleep, before this work began.
        j = i
        while j > 0 and rows[j].state in ("Running", "R+"):
            j -= 1
        wake = rows[j].dur if rows[j].state == "R" else None
        end = frame.ts + frame.dur
        cpu = interrupted = blocked = 0
        cores = []
        for k in range(i, bisect.bisect_left(times, end)):
            row = rows[k]
            overlap = max(0, min(end, row.ts + row.dur) - max(frame.ts, row.ts))
            if row.state == "Running":
                cpu += overlap
                cores.append(str(row.cpu))
            elif row.state in ("R", "R+"):
                interrupted += overlap
            else:
                blocked += overlap
        yield {
            "frame": previous(ids, frame.ts),
            "sensor_us": previous(sensor, frame.ts),
            "ts_ns": frame.ts,
            "wall_us": frame.dur // 1000,
            "cpu_us": cpu // 1000,
            "wake_to_run_us": wake // 1000 if wake is not None else None,
            "interrupted_us": interrupted // 1000,
            "blocked_us": blocked // 1000,
            "cores": ">".join(cores),
        }


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("trace")
    parser.add_argument("csv")
    args = parser.parse_args()
    with TraceProcessor(trace=args.trace) as processor:
        rows = list(analyze(processor))
    if not rows:
        raise SystemExit("Missing sched_switch / thread_state")
    with open(args.csv, "x") as out:
        writer = csv.DictWriter(out, fieldnames=rows[0].keys())
        writer.writeheader()
        writer.writerows(rows)
    print(len(rows), "frames. Slowest frames:")
    for row in sorted(rows, key=lambda x: -x["wall_us"])[:3]:
        print(row)
