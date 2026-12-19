"""Run after cargo build --release. No external Python dependencies."""

import csv
import hashlib
import json
import subprocess as sp
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
KT = ROOT / "target/release/kinetrace"


def probe(name):
    info = sp.check_output(
        [
            "ffprobe",
            "-v",
            "error",
            "-show_entries",
            "stream=codec_type,start_time,duration,width,height,nb_frames",
            "-of",
            "json",
            name,
        ]
    )
    return {s["codec_type"]: s for s in json.loads(info)["streams"]}


def ff(*args):
    return sp.check_output(["ffmpeg", "-v", "error", "-nostdin", *args])


def digest(path):
    return hashlib.sha256(path.read_bytes()).digest()


def run():
    with tempfile.TemporaryDirectory() as tmp:
        d = Path(tmp)
        sp.run([sys.executable, ROOT / "tests/fixture.py", d], check=True)
        video = d / "car.mp4"
        original = digest(video)
        track = d / "track.jsonl"
        other = d / "other.jsonl"
        rendered = d / "render.mp4"
        sp.check_call(
            [KT, "replay", video, d / "taps.json", track, "--csv", d / "data.csv"]
        )
        sp.check_call(
            [
                KT,
                "replay",
                video,
                d / "taps.json",
                other,
                "--workers",
                "2",
                "--trace",
                d / "trace.csv",
            ]
        )
        assert track.read_bytes() == other.read_bytes()
        assert json.loads(sp.check_output([KT, "taps", track])) == json.loads(
            (d / "taps.json").read_text()
        ) or all(
            abs(a - b) < 1e-6
            for a, b in zip(
                json.loads(sp.check_output([KT, "taps", track]))[0]["box_xywh"],
                json.loads((d / "taps.json").read_text())[0]["box_xywh"],
            )
        )
        rows = [json.loads(line) for line in track.read_text().splitlines()[1:]]
        assert (
            len(rows) == 300 and len((d / "data.csv").read_text().splitlines()) == 301
        )
        assert {s["state"] for s in rows} == {"tracked", "predicted", "lost"}
        assert {s["track_id"] for s in rows} == {1}
        sp.check_call(
            [KT, "export", video, track, rendered, "--path-csv", d / "path.csv"]
        )
        path = list(csv.DictReader((d / "path.csv").read_text().splitlines()))
        truth = list(csv.DictReader((d / "truth.csv").read_text().splitlines()))
        held = set()
        errors = []
        for s, r, actual in zip(rows, path, truth, strict=True):
            x, y = int(r["x"]), int(r["y"])
            assert 0 <= x <= 320 and 0 <= y <= 180
            if s["state"] == "lost":
                held.add((x, y))
            if actual["occluded"] == "0":
                assert s["state"] == "tracked"
                cx = float(actual["x"]) * 960
                cy = float(actual["y"]) * 540
                assert (
                    x <= cx - 49
                    and cx + 49 <= x + 640
                    and y <= cy - 32
                    and cy + 32 <= y + 360
                )
                a, b, w, h = s["box_xywh"]
                errors.append(
                    max(abs(cx - 960 * (a + w / 2)), abs(cy - 540 * (b + h / 2)))
                )
        assert len(held) == 1 and max(errors) < 10
        assert int(path[0]["x"]) == 0 and int(path[-1]["x"]) == 320
        print("max visible center error px", max(errors), "held", held)
        src, dst = probe(video), probe(rendered)
        for key in ["nb_frames", "start_time", "duration"]:
            for kind in ["video", "audio"]:
                assert src[kind][key] == dst[kind][key]
        assert ff("-i", video, "-map", "0:a", "-c", "copy", "-f", "hash", "-") == ff(
            "-i", rendered, "-map", "0:a", "-c", "copy", "-f", "hash", "-"
        )
        # Check actual pixels against the expected first and last crop, not only the path.
        for n in (0, 299):
            r = path[n]

            def pixels(name, vf, n=n):
                return ff(
                    "-i",
                    name,
                    "-vf",
                    f"select=eq(n\\,{n}),{vf}",
                    "-frames:v",
                    "1",
                    "-pix_fmt",
                    "gray",
                    "-f",
                    "rawvideo",
                    "-",
                )

            expected = pixels(video, f"crop=640:360:{r['x']}:{r['y']}:exact=1")
            out = pixels(rendered, "null")
            assert (
                len(out) == 640 * 360
                and sum(abs(a - b) for a, b in zip(expected, out, strict=True))
                / len(out)
                < 2
            )
        sp.check_call(
            [
                KT,
                "export",
                video,
                track,
                d / "square.mp4",
                "--crop",
                "360x360",
                "--scale",
                "240x240",
                "--lookahead-ms",
                "120",
            ]
        )
        assert probe(d / "square.mp4")["video"]["width"] == 240
        assert digest(video) == original
        for args in [
            (video, track, video),
            (video, track, d / "bad.mp4", "--crop", "1920x1080"),
        ]:
            assert (
                sp.run(
                    [KT, "export", *args], capture_output=True, check=False
                ).returncode
                != 0
            )
        assert digest(video) == original and not (d / "bad.mp4").exists()
        # Missing frames, irregular PTS, no sound, rotation metadata and a new target.
        ff(
            "-i",
            video,
            "-t",
            "2",
            "-vf",
            "select=not(eq(mod(n\\,5)\\,1))",
            "-fps_mode",
            "vfr",
            "-an",
            d / "vfr.mp4",
        )
        ff(
            "-display_rotation",
            "-90",
            "-i",
            d / "vfr.mp4",
            "-c",
            "copy",
            d / "portrait.mp4",
        )
        (d / "switch.json").write_text(
            json.dumps(
                [
                    {"pts_us": t, "box_xywh": [0.35, 0.05, 0.14, 0.1]}
                    for t in (0, 375000)
                ]
            )
        )
        sp.check_call(
            [KT, "replay", d / "portrait.mp4", d / "switch.json", d / "portrait.jsonl"]
        )
        records = [
            json.loads(line) for line in (d / "portrait.jsonl").read_text().splitlines()
        ]
        assert records[0]["source"] == [540, 960] and records[0]["rotation_cw"] == 90
        assert [r["track_id"] for r in records[1:] if "selection" in r] == [1, 2]
        sp.check_call(
            [KT, "export", d / "portrait.mp4", d / "portrait.jsonl", d / "follow.mp4"]
        )
        result = probe(d / "follow.mp4")
        assert "audio" not in result and result["video"]["width"] == 360
        assert (
            result["video"]["nb_frames"] == probe(d / "vfr.mp4")["video"]["nb_frames"]
        )


if __name__ == "__main__":
    run()
