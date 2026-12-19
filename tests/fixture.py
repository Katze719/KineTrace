"""Generate a ten-second analytic test signal and independent ground truth."""

import csv
import json
import subprocess
import sys
from pathlib import Path

W, H = 960, 540
folder = Path(sys.argv[1] if len(sys.argv) > 1 else "demo")
folder.mkdir(exist_ok=True)
video = folder / "car.mp4"
encoder = subprocess.Popen(
    [
        "ffmpeg",
        "-v",
        "error",
        "-n",
        "-f",
        "rawvideo",
        "-pix_fmt",
        "rgb24",
        "-s",
        f"{W}x{H}",
        "-r",
        "30",
        "-i",
        "-",
        "-itsoffset",
        "0.125",
        "-f",
        "lavfi",
        "-i",
        "sine=frequency=440:duration=9.75",
        "-c:v",
        "libx264",
        "-crf",
        "15",
        "-pix_fmt",
        "yuv420p",
        "-preset",
        "veryfast",
        "-c:a",
        "aac",
        str(video),
    ],
    stdin=subprocess.PIPE,
)


def rect(x, y, w, h, color):
    row = bytes.fromhex(color) * w
    for j in range(y, y + h):
        i = (j * W + x) * 3
        frame[i : i + len(row)] = row


def wheel(x, y):
    for radius, color in [(13, "151522"), (6, "f8eaca"), (2, "2a3840")]:
        for i in range(-radius, radius + 1):
            r = int((radius * radius - i * i) ** 0.5)
            rect(x - r, y + i, 2 * r + 1, 1, color)


with (folder / "truth.csv").open("x") as handle:
    truth = csv.writer(handle)
    truth.writerow(["frame_id", "x", "y", "occluded"])
    for n in range(300):
        x = 60 + round(840 * n / 299)
        y = 316 + (9 if n == 70 else 0)
        frame = bytearray(bytes.fromhex("bbe1db") * (W * H))
        rect(0, 257, W, H - 257, "d6aa73")
        for j in range(270, H, 61):
            rect(0, j, W, 2, "bf9364")
        rect(x - 49, y - 13, 98, 32, "b52520")
        rect(x - 30, y - 32, 54, 28, "c82b1d")
        rect(x - 24, y - 27, 16, 15, "202544")
        rect(x - 2, y - 27, 20, 15, "f4f4db")
        rect(x - 49, y + 1, 98, 6, "fff4c2")
        rect(x - 6, y - 6, 12, 17, "202544")
        rect(x - 2, y - 4, 4, 11, "fff4c2")
        rect(x + 37, y - 9, 10, 7, "ffff66")
        for offset in (-30, 30):
            wheel(x + offset, y + 16)
        # Stationary, high-contrast foreground obstacle.
        rect(520, 251, 44, 80, "f6f7ec")
        rect(533, 265, 17, 52, "d6aa73")
        rect(419, 216, 122, 161, "f6f7ec")
        rect(419, 223, 122, 9, "315d75")
        rect(419, 348, 122, 10, "315d75")
        truth.writerow([n, x / W, y / H, int(abs(x - 480) < 111)])
        encoder.stdin.write(frame)
encoder.stdin.close()
if encoder.wait():
    sys.exit("fixture encode failed")
(folder / "taps.json").write_text(
    json.dumps([{"pts_us": 0, "box_xywh": [15 / W, 286 / H, 90 / W, 60 / H]}], indent=2)
    + "\n"
)
