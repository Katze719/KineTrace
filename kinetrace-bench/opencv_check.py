"""Compare the C++23 kernels against OpenCV with the same border conventions."""

import subprocess
import tempfile
import time
from pathlib import Path

import cv2 as cv
import numpy as np


def check(w, h):
    cv.setNumThreads(1)
    rng = np.random.default_rng(42)
    rgb = rng.integers(256, size=(h, w, 3), dtype=np.uint8)
    y = rng.integers(256, size=(h, w), dtype=np.uint8)
    with tempfile.TemporaryDirectory() as tmp:
        path = Path(tmp)
        rgb.tofile(path / "rgb")
        y.tofile(path / "y")
        output = subprocess.check_output(
            [
                "mcpp",
                "run",
                "--features",
                "reference",
                "reference",
                "--",
                tmp,
                str(w),
                str(h),
            ],
            cwd=Path(__file__).resolve().parents[1] / "kinetrace-core",
            text=True,
        )
        times = dict(
            line.split() for line in output.splitlines() if len(line.split()) == 2
        )
        print(f"{w}x{h}              C++ µs   OpenCV µs   max error")

        def compare(name, op, tolerance=0):
            for _ in range(5):
                op()
            start = time.perf_counter_ns()
            for _ in range(20):
                ref = op()
            ns = (time.perf_counter_ns() - start) / 20
            ours = np.fromfile(path / name, dtype=np.uint8).reshape(ref.shape)
            error = cv.absdiff(ours, ref).max()
            print(
                f"{name:<18} {int(times[name]) / 1000:8.1f} {ns / 1000:10.1f} {error:11d}"
            )
            assert error <= tolerance

        border = cv.BORDER_REPLICATE

        def sobel():
            dx = cv.Sobel(y, cv.CV_16S, 1, 0, borderType=border)
            dy = cv.Sobel(y, cv.CV_16S, 0, 1, borderType=border)
            return cv.convertScaleAbs(np.abs(dx) + np.abs(dy))

        compare("gray", lambda: cv.cvtColor(rgb, cv.COLOR_RGB2GRAY), 1)
        compare("gaussian", lambda: cv.GaussianBlur(y, (3, 3), 0, borderType=border))
        compare("sobel", sobel)
        mask = lambda: cv.threshold(y, 175, 255, cv.THRESH_BINARY)[1]
        compare("mask", mask)
        compare(
            "diff",
            lambda: cv.threshold(
                cv.absdiff(rgb[:, :, 0], y), 37, 255, cv.THRESH_BINARY
            )[1],
        )
        compare(
            "resize",
            lambda: cv.resize(y, (w // 2, h // 2), interpolation=cv.INTER_LINEAR),
            1,
        )
        actual = np.loadtxt(path / "regions", dtype=int, ndmin=2)
        expected = cv.connectedComponentsWithStats(mask(), connectivity=4)[2][1:]
        assert sorted(actual.tolist()) == sorted(expected.tolist())
        print("4-connected regions", len(actual))


for dims in [(319, 181), (640, 360)]:
    check(*dims)
