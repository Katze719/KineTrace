"""Measure an already selected, tracked preview with no UI automation.

Run once per mode on each build, e.g.
  ANDROID_SERIAL=... python3 effects.py target/after/pop
  python3 effects.py --read target/after/*
The second command takes directories, each containing trace, gfx and stats.
Requires adb and trace_processor_shell on PATH. No images are captured.
"""

import argparse
import csv
import json
import math
import os
import subprocess
from pathlib import Path

PACKAGE = "dev.kinetrace.silent"
SQL = Path(__file__).with_name("preview.sql")


def adb(*args, **kwargs):
    return subprocess.check_output(["adb", *args], text=True, **kwargs)


def collect(directory):
    if PACKAGE not in adb("shell", "dumpsys window | grep mCurrentFocus"):
        raise RuntimeError("Bring the tracked KineTrace preview to the foreground")
    directory.mkdir(parents=True)
    stats = (
        f"p=$(pidof {PACKAGE}); cat /proc/uptime; "
        'cat /proc/$p/stat | cut -d" " -f14,15; grep VmRSS /proc/$p/status; '
        'dumpsys battery | grep temperature; dumpsys thermalservice | grep "Thermal Status"'
    )
    remote = f"/data/misc/perfetto-traces/kt-{os.getpid()}.pftrace"
    config = f"""
    buffers {{ size_kb: 8192 fill_policy: RING_BUFFER }}
    duration_ms: 10000
    data_sources {{ config {{ name: "linux.ftrace" ftrace_config {{
        atrace_apps: "{PACKAGE}"
    }} }} }}
    """
    before = adb("shell", stats)
    try:
        adb("shell", "-T", "perfetto", "--txt", "-c", "-", "-o", remote, input=config)
        (directory / "stats").write_text(before + adb("shell", stats))
        (directory / "gfx").write_text(adb("shell", "dumpsys", "gfxinfo", PACKAGE, "framestats"))
        adb("pull", remote, str(directory / "trace"))
    finally:
        adb("shell", "rm", "-f", remote)


def frame_stats(dump):
    # A previous Activity with the same window name can remain in gfxinfo.
    windows = []
    for section in dump.split("---PROFILEDATA---")[1::2]:
        rows = [
            row for row in csv.DictReader(section.strip().splitlines())
            if row["Flags"] == "0" and 0 < int(row["FrameCompleted"]) < 2**62
        ]
        if rows:
            windows.append(rows)
    latest = max(windows, key=lambda rows: max(int(r["IntendedVsync"]) for r in rows))
    durations = sorted((int(r["FrameCompleted"]) - int(r["IntendedVsync"])) / 1e6 for r in latest)
    return {
        "gfx_frames": len(latest),
        "gfx_p95_ms": round(durations[math.ceil(0.95 * len(latest)) - 1], 2),
        "missed_deadlines": sum(int(r["FrameCompleted"]) > int(r["FrameDeadline"]) for r in latest),
    }


def summarize(directory):
    def query(*args):
        return subprocess.check_output(
            [os.getenv("TRACE_PROCESSOR", "trace_processor_shell"), "query", "--format", "csv",
             *args], text=True, stderr=subprocess.DEVNULL
        ).strip()

    trace = directory / "trace"
    timings, rates = [
        {r["name"]: r for r in csv.DictReader(section.splitlines())}
        for section in query("-f", SQL, trace).split("\n\n")
    ]
    sensor = query(trace, """
        WITH frames AS (
          SELECT t.name, c.value, lag(c.value) OVER (ORDER BY c.ts) AS previous
          FROM counter c JOIN counter_track t ON c.track_id=t.id
          WHERE t.name IN ('sensor us','GL camera us')
        )
        SELECT count(DISTINCT value) AS n,
          round((count(DISTINCT value)-1)*1e6/(max(value)-min(value)),2) AS fps,
          (SELECT count(*) FROM frames WHERE name='GL camera us' AND value=previous) AS matched
        FROM frames WHERE name='sensor us'
    """)
    row = next(csv.DictReader(sensor.splitlines()))
    stats = (directory / "stats").read_text().splitlines()
    elapsed = float(stats[5].split()[0]) - float(stats[0].split()[0])
    ticks = sum(map(int, stats[6].split())) - sum(map(int, stats[1].split()))
    result = {
        "mode": directory.name,
        "sensor_frames": int(row["n"]),
        "sensor_fps": float(row["fps"]),
        "overlay_fps": float(rates["overlay camera frame"]["fps"]),
        "mask_hz": float(rates["accepted mask"]["fps"]),
        "cpu_cores": round(ticks / 100 / elapsed, 2),
        "rss_mib": round(int(stats[7].split()[1]) / 1024, 1),
        "battery_c": int(stats[8].split()[-1]) / 10,
        "thermal_status": int(stats[9].split()[-1]),
        **frame_stats((directory / "gfx").read_text()),
    }
    if "GL preview" in timings:
        result["gl_frames"] = int(timings["GL preview"]["n"])
        result["gl_matching_timestamps"] = int(row["matched"])
    for stage in ("input to overlay", "preview age", "mask inference", "GL preview",
                  "effect update", "transform matte", "RGBA to bitmap", "GL echo capture",
                  "GL mask upload", "GL submit", "tracker", "YUV to RGBA"):
        if stage in timings:
            values = timings[stage]
            result[stage] = {
                "count": int(values["n"]),
                "median_ms": round(float(values["median_us"]) / 1000, 3),
                "p95_ms": round(float(values["p95_us"]) / 1000, 3),
            }
    return result


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("paths", type=Path, nargs="+")
    parser.add_argument("--read", action="store_true", help="Summarize existing captures")
    args = parser.parse_args()
    if not args.read:
        if len(args.paths) != 1:
            parser.error("Select one mode and give a new directory for the capture")
        collect(args.paths[0])
    print(json.dumps([summarize(path) for path in args.paths], indent=2))
