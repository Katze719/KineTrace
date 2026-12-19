"""Render a reproducible toy car clip with rotating wheels and occlusion."""

import json
import math
import subprocess as sp
import sys
import tempfile
from pathlib import Path

root = Path(__file__).resolve().parents[2]
src = Path(__file__).with_name("table.svg").read_text()
out = Path(sys.argv[1] if len(sys.argv) > 1 else "demo/showcase").resolve()
out.mkdir(parents=True, exist_ok=True)
with tempfile.TemporaryDirectory() as tmp:
    for frame in range(300):
        progress = max(0, min(1, (frame - 12) / 272))
        x = 82 + 795 * (progress - math.sin(math.tau * progress) / math.tau)
        y = 310 + (4 if frame == 87 else 0)
        data = (
            src.replace("@x@", f"{x:.2f}")
            .replace("@y@", str(y))
            .replace("@wheel@", f"{math.degrees(x / 16):.3f}")
        )
        (Path(tmp) / f"{frame:03}.svg").write_text(data)
    sp.check_call(
        [
            "ffmpeg",
            "-n",
            "-v",
            "error",
            "-framerate",
            "30",
            "-i",
            tmp + "/%03d.svg",
            "-vf",
            "scale=960:540:flags=lanczos",
            "-c:v",
            "libx264",
            "-preset",
            "veryfast",
            "-crf",
            "16",
            "-pix_fmt",
            "yuv420p",
            out / "original.mp4",
        ]
    )
taps = [{"pts_us": 0, "box_xywh": [28 / 960, 282 / 540, 108 / 960, 60 / 540]}]
(out / "taps.json").write_text(json.dumps(taps))
cli = root / "target/release/kinetrace"
sp.check_call([cli, "replay", "original.mp4", "taps.json", "track.jsonl"], cwd=out)
sp.check_call([cli, "export", "original.mp4", "track.jsonl", "follow.mp4"], cwd=out)
