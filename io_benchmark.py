#!/usr/bin/env python3
"""Offline and live-device I/O benchmark for BlockBlast_Bot."""

import argparse
from contextlib import contextmanager
import os
import statistics
import struct
import subprocess
import tempfile
import time
import numpy as np
from PIL import Image

import blockblast_bot as bb


def make_synthetic_rgba(width: int = 3200, height: int = 2136) -> np.ndarray:
    """Create a realistic synthetic 3200x2136 Block Blast RGBA frame."""
    rgba = np.zeros((height, width, 4), dtype=np.uint8)
    rgba[:, :, :3] = (140, 150, 190)
    rgba[:, :, 3] = 255

    for ry in bb.ROW_Y:
        for cx in bb.COL_X:
            rgba[ry - 50 : ry + 50, cx - 50 : cx + 50, :3] = (83, 85, 152)

    for r, c in [(0, 0), (1, 3), (2, 5), (4, 4), (6, 1), (7, 7)]:
        ry, cx = bb.ROW_Y[r], bb.COL_X[c]
        rgba[ry - 40 : ry + 40, cx - 40 : cx + 40, :3] = (230, 80, 60)
        rgba[ry + 20 : ry + 40, cx - 30 : cx + 30, :3] = (150, 30, 20)

    # Tray pieces (2x2, 1x3, 1x1)
    rgba[1680:1798, 1140:1258, :3] = (240, 190, 40)
    rgba[1700:1759, 1520:1697, :3] = (50, 210, 90)
    rgba[1700:1759, 1940:1999, :3] = (70, 140, 240)
    return rgba


def _fmt_stats(samples_ms: list[float]) -> tuple[float, float, float]:
    mean_v = statistics.mean(samples_ms)
    med_v = statistics.median(samples_ms)
    p95_v = sorted(samples_ms)[max(0, int(len(samples_ms) * 0.95) - 1)]
    return mean_v, med_v, p95_v


def run_offline_benchmark(iters: int = 20) -> None:
    """Measure PNG vs Raw+mmap decode/parse latency and verify frame stability offline."""
    h, w = 2136, 3200
    rgba = make_synthetic_rgba(width=w, height=h)
    rgb_ref = rgba[:, :, :3].copy()

    with tempfile.TemporaryDirectory(prefix="bb_io_bench_") as tmpdir:
        png_path = os.path.join(tmpdir, "frame.png")
        raw_path = os.path.join(tmpdir, "frame16.raw")

        Image.fromarray(rgb_ref).save(png_path)
        with open(raw_path, "wb") as f:
            f.write(struct.pack("<IIII", w, h, 1, 0))
            f.write(rgba.tobytes())

        png_times: list[float] = []
        raw_times: list[float] = []
        png_board = None
        raw_board = None
        png_pieces = None
        raw_pieces = None

        # Warmup
        im = Image.open(png_path)
        im.load()
        _ = bb.read_board(np.array(im.convert("RGB")))
        with bb.FrameBuffer(raw_path) as fb:
            _ = bb.read_board(fb.rgb)

        for _ in range(iters):
            t0 = time.perf_counter()
            im = Image.open(png_path)
            im.load()
            arr = np.array(im.convert("RGB"))
            _ = bb.is_board_visible(arr)
            png_board = bb.read_board(arr)
            png_pieces = bb.read_tray(arr)
            png_times.append((time.perf_counter() - t0) * 1000.0)

        for _ in range(iters):
            t0 = time.perf_counter()
            with bb.FrameBuffer(raw_path) as fb:
                _ = bb.is_board_visible(fb.rgb)
                raw_board = bb.read_board(fb.rgb)
                raw_pieces = bb.read_tray(fb.rgb)
            raw_times.append((time.perf_counter() - t0) * 1000.0)

        assert png_board == raw_board, f"Board mismatch: png={png_board} raw={raw_board}"
        assert png_pieces == raw_pieces, "Tray pieces mismatch between PNG and Raw"

        p_mean, p_med, p_p95 = _fmt_stats(png_times)
        r_mean, r_med, r_p95 = _fmt_stats(raw_times)
        speedup = p_mean / r_mean if r_mean > 0 else float("inf")

        print(f"=== Offline I/O Benchmark ({w}x{h}, {iters} iterations) ===")
        print(f"{'Method':<32} {'Mean (ms)':>10} {'Median (ms)':>12} {'P95 (ms)':>10}")
        print("-" * 68)
        print(f"{'PNG (PIL + np.array + parse)':<32} {p_mean:>10.2f} {p_med:>12.2f} {p_p95:>10.2f}")
        print(f"{'Raw RGBA (mmap + parse)':<32} {r_mean:>10.2f} {r_med:>12.2f} {r_p95:>10.2f}")
        print("-" * 68)
        print(f"Speedup (Raw+mmap vs PNG): {speedup:.2f}x  |  Parity: EXACT (occ={raw_board.bit_count()}, pieces={len(raw_pieces)})")

        # Stability filter verification
        flash1 = rgb_ref.copy()
        flash1[400:1440, 1080:2120] = np.clip(
            flash1[400:1440, 1080:2120].astype(np.int16) + 85, 0, 255
        ).astype(np.uint8)
        flash2 = rgb_ref.copy()
        flash2[400:1440, 1080:2120] = np.clip(
            flash2[400:1440, 1080:2120].astype(np.int16) + 40, 0, 255
        ).astype(np.uint8)
        frames = [flash1, flash2, rgb_ref, rgb_ref]
        idx = {"i": 0}

        @contextmanager
        def mock_cap():
            i = idx["i"]
            frame = frames[i] if i < len(frames) else frames[-1]
            idx["i"] += 1
            yield frame

        status, st_board, st_pieces, _, meta = bb.capture_stable_state(
            mock_cap,
            max_wait=2.0,
            poll_interval=0.01,
        )
        assert status == "OK" and st_board == raw_board and len(st_pieces) == len(raw_pieces)
        print(
            f"Stability check (2 flash + 2 stable): {status} in {meta['frames_captured']} frames "
            f"({meta['wait_ms']:.1f}ms, last_mad={meta['last_mad']})"
        )


def run_device_benchmark(iters: int = 10) -> None:
    """Measure live Android device rish & screencap latency (subprocess vs persistent, PNG vs Raw)."""
    print(f"=== Live Device I/O Benchmark ({iters} iterations) ===")

    sub_times: list[float] = []
    for _ in range(iters):
        t0 = time.perf_counter()
        res = subprocess.run(
            ["rish", "-c", "true"],
            stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            timeout=15,
        )
        if res.returncode != 0:
            raise RuntimeError(f"rish -c true failed: {res.stderr.decode(errors='ignore').strip()}")
        sub_times.append((time.perf_counter() - t0) * 1000.0)

    sess = bb.get_rish_session()
    try:
        # Warmup persistent session
        sess.run("true", timeout=15.0)
        pers_times: list[float] = []
        for _ in range(iters):
            t0 = time.perf_counter()
            sess.run("true", timeout=15.0)
            pers_times.append((time.perf_counter() - t0) * 1000.0)

        png_cap_times: list[float] = []
        for _ in range(iters):
            t0 = time.perf_counter()
            with bb.capture_frame(mode="png") as img:
                _ = bb.is_board_visible(img)
                _ = bb.read_board(img)
                _ = bb.read_tray(img)
            png_cap_times.append((time.perf_counter() - t0) * 1000.0)

        raw_cap_times: list[float] = []
        for _ in range(iters):
            t0 = time.perf_counter()
            with bb.capture_frame(mode="raw") as img:
                _ = bb.is_board_visible(img)
                _ = bb.read_board(img)
                _ = bb.read_tray(img)
            raw_cap_times.append((time.perf_counter() - t0) * 1000.0)
    finally:
        bb.close_rish_session()

    print(f"{'Operation':<34} {'Mean (ms)':>10} {'Median (ms)':>12} {'P95 (ms)':>10}")
    print("-" * 70)
    for label, samples in [
        ("subprocess rish -c true", sub_times),
        ("RishSession.run('true')", pers_times),
        ("screencap -p (PNG + parse)", png_cap_times),
        ("screencap (Raw + mmap + parse)", raw_cap_times),
    ]:
        mean_v, med_v, p95_v = _fmt_stats(samples)
        print(f"{label:<34} {mean_v:>10.2f} {med_v:>12.2f} {p95_v:>10.2f}")
    print("-" * 70)
    print(f"Shell speedup:   {statistics.mean(sub_times) / max(statistics.mean(pers_times), 1e-6):.2f}x")
    print(f"Capture speedup: {statistics.mean(png_cap_times) / max(statistics.mean(raw_cap_times), 1e-6):.2f}x")


def main() -> None:
    parser = argparse.ArgumentParser(description="BlockBlast_Bot I/O benchmark tool")
    mode_group = parser.add_mutually_exclusive_group()
    mode_group.add_argument("--offline", action="store_true", help="Run synthetic offline benchmark (default)")
    mode_group.add_argument("--device", action="store_true", help="Run live Android device benchmark via rish")
    parser.add_argument("--iters", type=int, default=None, help="Override iteration count (default: 20 offline, 10 device)")
    args = parser.parse_args()

    if args.device:
        run_device_benchmark(iters=args.iters or 10)
    else:
        run_offline_benchmark(iters=args.iters or 20)


if __name__ == "__main__":
    main()
