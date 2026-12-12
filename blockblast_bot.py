#!/usr/bin/env python3
"""Grandmaster Block Blast bot via Shizuku (rish) — v4 unified CMA-ES + libtask.so + multi-device."""

from __future__ import annotations

import argparse
import atexit
import json
import math
import mmap
import os
import queue
import shutil
import struct
import subprocess
import sys
import threading
import time
from collections import deque
from contextlib import contextmanager
from dataclasses import asdict, dataclass, fields
from functools import lru_cache
from itertools import permutations

try:
    import numpy as np
except ImportError:
    np = None

try:
    from PIL import Image
except ImportError:
    Image = None

# Board geometry (default: 3200x2136 tablet display, Block Blast centered)
COL_X = [1136, 1269, 1401, 1534, 1666, 1799, 1931, 2064]
ROW_Y = [460, 592, 724, 857, 990, 1122, 1255, 1376]

# Tray detection region
TRAY_Y0, TRAY_Y1 = 1580, 1930
TRAY_X0, TRAY_X1 = 1040, 2180
TRAY_BG_X0, TRAY_BG_X1 = 800, 860

# Drag calibration:
# piece_cx = sx + DRAG_SCALE * (fx - sx)
# piece_cy = sy + DRAG_SCALE * (fy - sy) - DRAG_LIFT_Y
DRAG_SCALE = 1.5
DRAG_LIFT_Y = 302.5

DEFAULT_CALIBRATION_PATH = "calibration.json"


@dataclass(frozen=True)
class DeviceCalibration:
    """Screen-geometry and touch-drag calibration for any phone or tablet."""

    screen_w: int = 3200
    screen_h: int = 2136
    col_x: tuple[int, ...] = (1136, 1269, 1401, 1534, 1666, 1799, 1931, 2064)
    row_y: tuple[int, ...] = (460, 592, 724, 857, 990, 1122, 1255, 1376)
    tray_x0: int = 1040
    tray_x1: int = 2180
    tray_y0: int = 1580
    tray_y1: int = 1930
    tray_bg_x0: int = 800
    tray_bg_x1: int = 860
    tray_cell_size: float = 59.0
    bg_regions: tuple[tuple[int, int, int, int], ...] = (
        (600, 1200, 820, 920),
        (600, 1200, 2220, 2320),
        (1700, 1820, 800, 900),
    )
    drag_scale: float = 1.5
    drag_lift_y: float = 302.5
    bg_min_luma: float = 110.0

    @property
    def cell_size(self) -> float:
        dx = (self.col_x[-1] - self.col_x[0]) / 7.0
        dy = (self.row_y[-1] - self.row_y[0]) / 7.0
        return (dx + dy) / 2.0

    @property
    def board_roi(self) -> tuple[int, int, int, int]:
        half = int(round(self.cell_size * 0.5))
        y0 = max(0, self.row_y[0] - half)
        y1 = min(self.screen_h, self.row_y[-1] + half)
        x0 = max(0, self.col_x[0] - half)
        x1 = min(self.screen_w, self.col_x[-1] + half)
        return (y0, y1, x0, x1)

    @property
    def min_frame_size(self) -> tuple[int, int]:
        max_x = max([self.col_x[-1] + 20, self.tray_x1] + [r[3] for r in self.bg_regions])
        max_y = max([self.row_y[-1] + 20, self.tray_y1] + [r[1] for r in self.bg_regions])
        return (int(max_x), int(max_y))


DEFAULT_CALIBRATION = DeviceCalibration()
_ACTIVE_CALIBRATION: DeviceCalibration = DEFAULT_CALIBRATION


def apply_calibration(cal: DeviceCalibration) -> DeviceCalibration:
    """Activate a DeviceCalibration and sync module-level geometry globals."""
    global _ACTIVE_CALIBRATION, COL_X, ROW_Y
    global TRAY_X0, TRAY_X1, TRAY_Y0, TRAY_Y1, TRAY_BG_X0, TRAY_BG_X1
    global DRAG_SCALE, DRAG_LIFT_Y
    _ACTIVE_CALIBRATION = cal
    COL_X = list(cal.col_x)
    ROW_Y = list(cal.row_y)
    TRAY_X0, TRAY_X1 = int(cal.tray_x0), int(cal.tray_x1)
    TRAY_Y0, TRAY_Y1 = int(cal.tray_y0), int(cal.tray_y1)
    TRAY_BG_X0, TRAY_BG_X1 = int(cal.tray_bg_x0), int(cal.tray_bg_x1)
    DRAG_SCALE = float(cal.drag_scale)
    DRAG_LIFT_Y = float(cal.drag_lift_y)
    return cal


def save_calibration(cal: DeviceCalibration, path: str = DEFAULT_CALIBRATION_PATH) -> None:
    """Save DeviceCalibration to a JSON file."""
    data = asdict(cal)
    data["col_x"] = list(cal.col_x)
    data["row_y"] = list(cal.row_y)
    data["bg_regions"] = [list(r) for r in cal.bg_regions]
    parent = os.path.dirname(path)
    if parent:
        os.makedirs(parent, exist_ok=True)
    with open(path, "w", encoding="utf-8") as f:
        json.dump(data, f, indent=2)
        f.write("\n")


def load_calibration(path: str = DEFAULT_CALIBRATION_PATH) -> DeviceCalibration:
    """Load DeviceCalibration from a JSON file."""
    with open(path, "r", encoding="utf-8") as f:
        data = json.load(f)
    if not isinstance(data, dict):
        raise ValueError(f"Expected JSON object in {path}, got {type(data).__name__}")
    col_x = tuple(int(v) for v in data["col_x"])
    row_y = tuple(int(v) for v in data["row_y"])
    if len(col_x) != 8 or len(row_y) != 8:
        raise ValueError(f"Calibration must have 8 col_x and 8 row_y values in {path}")
    bg_regions = tuple(tuple(int(x) for x in r) for r in data.get("bg_regions", DEFAULT_CALIBRATION.bg_regions))
    return DeviceCalibration(
        screen_w=int(data["screen_w"]),
        screen_h=int(data["screen_h"]),
        col_x=col_x,
        row_y=row_y,
        tray_x0=int(data["tray_x0"]),
        tray_x1=int(data["tray_x1"]),
        tray_y0=int(data["tray_y0"]),
        tray_y1=int(data["tray_y1"]),
        tray_bg_x0=int(data["tray_bg_x0"]),
        tray_bg_x1=int(data["tray_bg_x1"]),
        tray_cell_size=float(data.get("tray_cell_size", 59.0)),
        bg_regions=bg_regions,
        drag_scale=float(data.get("drag_scale", 1.0)),
        drag_lift_y=float(data.get("drag_lift_y", 250.0)),
        bg_min_luma=float(data.get("bg_min_luma", 110.0)),
    )


def _longest_true_run(arr: np.ndarray, must_cover: int | None = None) -> tuple[int, int] | None:
    """Return (start, end) inclusive of the longest contiguous True run in a 1D bool array."""
    best = None
    best_len = 0
    in_run = False
    start = 0
    n = len(arr)
    for i, val in enumerate(arr):
        if val and not in_run:
            start = i
            in_run = True
        elif not val and in_run:
            end = i - 1
            if must_cover is None or (start <= must_cover <= end):
                if (end - start + 1) > best_len:
                    best = (start, end)
                    best_len = end - start + 1
            in_run = False
    if in_run:
        end = n - 1
        if must_cover is None or (start <= must_cover <= end):
            if (end - start + 1) > best_len:
                best = (start, end)
    return best


def calibrate_from_image(img: np.ndarray) -> DeviceCalibration:
    """Auto-detect 8x8 board, tray ROI, and theme background strips from any gameplay screenshot."""
    if img.ndim != 3 or img.shape[2] < 3:
        raise ValueError(f"Expected HxWx3 RGB image, got shape {img.shape}")
    h, w = int(img.shape[0]), int(img.shape[1])
    rgb = img[:, :, :3]
    is_portrait = h > w

    # 1. Estimate theme background RGB from clean perimeter strips
    edge_w = max(8, min(30, int(w * 0.015)))
    bg_strips = [
        rgb[int(h * 0.90) : int(h * 0.96), int(w * 0.25) : int(w * 0.75)],
        rgb[int(h * 0.30) : int(h * 0.70), 2 : 2 + edge_w],
        rgb[int(h * 0.30) : int(h * 0.70), w - 2 - edge_w : w - 2],
    ]
    if not is_portrait:
        bg_strips.append(rgb[int(h * 0.30) : int(h * 0.60), int(w * 0.22) : int(w * 0.28)])
        bg_strips.append(rgb[int(h * 0.30) : int(h * 0.60), int(w * 0.72) : int(w * 0.78)])

    best_strip = min(bg_strips, key=lambda s: float(s.std(axis=(0, 1)).max()) if s.size else 1e9)
    bg_rgb = np.median(best_strip.reshape(-1, 3), axis=0).astype(np.float32)
    bg_luma = float(bg_rgb.mean())

    # 2. Detect the 8x8 board square via 2x-subsampled contrast mask
    sub = rgb[::2, ::2].astype(np.float32)
    sh, sw = sub.shape[0], sub.shape[1]
    mask = np.abs(sub - bg_rgb).sum(axis=2) > 28.0

    y_min = int(sh * 0.10)
    y_max = int(sh * 0.76)
    cx_s = sw // 2
    min_bw_s = int((0.55 * sw) if is_portrait else (0.30 * sh))
    half_probe = max(10, min_bw_s // 2)

    row_cov = mask[y_min:y_max, max(0, cx_s - half_probe) : min(sw, cx_s + half_probe)].mean(axis=1)
    y_run = _longest_true_run(row_cov >= 0.70)
    if y_run is None:
        raise ValueError("Could not detect Block Blast 8x8 board vertically in screenshot.")
    by0_s = y_min + y_run[0]
    by1_s = y_min + y_run[1]

    col_cov = mask[by0_s : by1_s + 1, :].mean(axis=0)
    x_run = _longest_true_run(col_cov >= 0.70, must_cover=cx_s)
    if x_run is None:
        raise ValueError("Could not detect Block Blast 8x8 board horizontally in screenshot.")
    bx0_s, bx1_s = x_run

    bx0, bx1 = bx0_s * 2, min(w - 1, bx1_s * 2 + 1)
    by0, by1 = by0_s * 2, min(h - 1, by1_s * 2 + 1)
    bw = bx1 - bx0 + 1
    bh = by1 - by0 + 1
    aspect = bw / max(bh, 1)
    if not (0.82 <= aspect <= 1.22):
        raise ValueError(
            f"Detected board region ({bw}x{bh}, aspect={aspect:.2f}) is not square; "
            "make sure Block Blast gameplay screen is open."
        )

    cell_w = bw / 8.0
    cell_h = bh / 8.0
    cell_size = (cell_w + cell_h) / 2.0
    if cell_size < 30.0:
        raise ValueError(f"Detected cell_size={cell_size:.1f}px is too small.")

    col_x = tuple(int(round(bx0 + (c + 0.5) * cell_w)) for c in range(8))
    row_y = tuple(int(round(by0 + (r + 0.5) * cell_h)) for r in range(8))

    # 3. Derive tray ROI and background reference strip
    tray_y0 = min(h - 40, int(round(by1 + cell_size * 0.55)))
    tray_y1 = min(h - 10, int(round(by1 + cell_size * 3.85)))
    tray_x0 = max(12, int(round(bx0 - cell_size * 0.20)))
    tray_x1 = min(w - 12, int(round(bx1 + cell_size * 0.20)))

    if bx0 >= 120:
        tray_bg_x0 = max(0, bx0 - int(round(cell_size * 2.0)))
        tray_bg_x1 = max(tray_bg_x0 + 20, bx0 - int(round(cell_size * 1.5)))
    else:
        tray_bg_x0 = 0
        tray_bg_x1 = max(6, min(18, tray_x0))

    tray_cell_size = round(cell_size * 0.445, 2)

    # 4. Select uniform theme background regions for is_board_visible()
    cand_regions: list[tuple[int, int, int, int]] = []
    if bx0 >= 150 and (w - bx1) >= 150:
        # Wide landscape margins (tablet)
        ml_x0 = max(0, bx0 - int(round(cell_size * 1.9)))
        ml_x1 = max(ml_x0 + 40, bx0 - int(round(cell_size * 1.1)))
        mr_x0 = min(w - 40, bx1 + int(round(cell_size * 0.7)))
        mr_x1 = min(w, mr_x0 + int(round(cell_size * 0.8)))
        cand_regions.extend(
            [
                (by0 + int(bh * 0.15), by1 - int(bh * 0.15), ml_x0, ml_x1),
                (by0 + int(bh * 0.15), by1 - int(bh * 0.15), mr_x0, mr_x1),
                (tray_y0 + 40, min(h - 10, tray_y1 - 40), tray_bg_x0, tray_bg_x1),
            ]
        )
    else:
        # Narrow portrait margins (phone)
        if h - tray_y1 >= 24:
            cand_regions.append((tray_y1 + 6, min(h - 4, tray_y1 + 56), w // 4, 3 * w // 4))
        if tray_y0 - by1 >= 24:
            cand_regions.append((by1 + 6, tray_y0 - 6, w // 4, 3 * w // 4))
        cand_regions.append((tray_y0 + 10, tray_y1 - 10, 2, max(10, tray_bg_x1)))
        cand_regions.append((tray_y0 + 10, tray_y1 - 10, min(w - 10, tray_x1 + 2), w - 2))

    valid_regions: list[tuple[int, int, int, int]] = []
    for y0, y1, x0, x1 in cand_regions:
        if y1 - y0 >= 8 and x1 - x0 >= 6:
            patch = rgb[y0:y1, x0:x1]
            if float(patch.std(axis=(0, 1)).max()) <= 18.0:
                valid_regions.append((int(y0), int(y1), int(x0), int(x1)))

    if not valid_regions:
        # Fallback to the cleanest candidate region
        scored = [
            (float(rgb[y0:y1, x0:x1].std(axis=(0, 1)).max()), (int(y0), int(y1), int(x0), int(x1)))
            for y0, y1, x0, x1 in cand_regions
            if y1 - y0 >= 8 and x1 - x0 >= 6
        ]
        scored.sort(key=lambda item: item[0])
        valid_regions = [scored[0][1]] if scored else [(int(h * 0.90), int(h * 0.95), w // 4, 3 * w // 4)]

    bg_min_luma = round(max(40.0, min(110.0, bg_luma * 0.65)), 1)
    drag_scale = 1.5
    drag_lift_y = round(cell_size * 2.28, 1)

    return DeviceCalibration(
        screen_w=w,
        screen_h=h,
        col_x=col_x,
        row_y=row_y,
        tray_x0=int(tray_x0),
        tray_x1=int(tray_x1),
        tray_y0=int(tray_y0),
        tray_y1=int(tray_y1),
        tray_bg_x0=int(tray_bg_x0),
        tray_bg_x1=int(tray_bg_x1),
        tray_cell_size=tray_cell_size,
        bg_regions=tuple(valid_regions),
        drag_scale=drag_scale,
        drag_lift_y=drag_lift_y,
        bg_min_luma=bg_min_luma,
    )


def solve_drag_params_from_landing(
    sx: float,
    sy: float,
    fx: float,
    fy: float,
    actual_cx: float,
    actual_cy: float,
    cell_size: float,
) -> tuple[float, float] | None:
    """Solve (drag_scale, drag_lift_y) analytically from one observed piece landing."""
    dx_in = fx - sx
    if abs(dx_in) < cell_size * 0.8:
        return None
    scale = (actual_cx - sx) / dx_in
    if not (0.6 <= scale <= 2.2):
        return None
    lift_y = sy + scale * (fy - sy) - actual_cy
    if not (0.0 <= lift_y <= cell_size * 5.0):
        return None
    return (round(float(scale), 4), round(float(lift_y), 1))


def calibrate_drag_live(cal: DeviceCalibration, capture_mode: str = "auto") -> DeviceCalibration:
    """Perform 1 slow test drag on the live device to calibrate DRAG_SCALE and DRAG_LIFT_Y."""
    apply_calibration(cal)
    with capture_frame(mode=capture_mode) as img:
        board_before = read_board(img)
        pieces = read_tray(img)

    if not pieces:
        print("[CALIBRATE] No tray pieces found for drag calibration; keeping estimated drag params.", flush=True)
        return cal

    # Pick the piece farthest horizontally from board center so |fx - sx| is large
    board_mid_x = (cal.col_x[0] + cal.col_x[-1]) / 2.0
    piece = max(pieces, key=lambda p: abs(p["cx"] - board_mid_x))
    target_r = max(1, min(6 - piece["h"], 3))
    target_c = max(1, 6 - piece["w"]) if piece["cx"] < board_mid_x else 1

    # Ensure target area is empty so piece can drop cleanly
    _, _, _, placements = make_shape_placements(piece["cells"])
    chosen_rc = None
    best_dx = -1.0
    for r0, c0, mask in placements:
        if (board_before & mask) != 0:
            continue
        nb, lines = apply_move(board_before, mask)
        if lines > 0:
            continue
        tcx = cal.col_x[c0] + (piece["w"] - 1) * cal.cell_size / 2.0
        dist_x = abs(tcx - piece["cx"])
        if 1 <= r0 <= 6 - piece["h"] and dist_x > best_dx:
            best_dx = dist_x
            chosen_rc = (r0, c0)

    if chosen_rc is None:
        print("[CALIBRATE] Board too full for clean drag calibration; keeping estimated drag params.", flush=True)
        return cal

    r0, c0 = chosen_rc
    sx, sy, fx, fy = compute_drag_coords(piece, r0, c0)
    print(
        f"[CALIBRATE] Testing 1 slow drag ({piece['h']}x{piece['w']}) from ({sx},{sy}) -> ({fx},{fy})...",
        flush=True,
    )
    execute_single_move(piece, r0, c0, lines=0, is_last=True, slow=True)
    time.sleep(0.35)

    with capture_frame(mode=capture_mode) as img2:
        board_after = read_board(img2)

    added = board_after & ~board_before
    if added.bit_count() != piece["ncells"]:
        print(
            f"[CALIBRATE] Test drag did not land cleanly (added={added.bit_count()} vs expected={piece['ncells']}); "
            "keeping estimated drag params.",
            flush=True,
        )
        return cal

    added_cells = [(idx // 8, idx % 8) for idx in range(64) if (added & (1 << idx))]
    min_r = min(r for r, _ in added_cells)
    max_r = max(r for r, _ in added_cells)
    min_c = min(c for _, c in added_cells)
    max_c = max(c for _, c in added_cells)

    actual_cx = (cal.col_x[min_c] + cal.col_x[max_c]) / 2.0
    actual_cy = (cal.row_y[min_r] + cal.row_y[max_r]) / 2.0
    solved = solve_drag_params_from_landing(
        sx=float(sx),
        sy=float(sy),
        fx=float(fx),
        fy=float(fy),
        actual_cx=actual_cx,
        actual_cy=actual_cy,
        cell_size=cal.cell_size,
    )
    if solved is None:
        print("[CALIBRATE] Solved drag params out of range; keeping estimated values.", flush=True)
        return cal

    new_scale, new_lift = solved
    print(
        f"[CALIBRATE] Drag calibrated: DRAG_SCALE={cal.drag_scale} -> {new_scale}, "
        f"DRAG_LIFT_Y={cal.drag_lift_y} -> {new_lift} (landed at r={min_r}, c={min_c})",
        flush=True,
    )
    return DeviceCalibration(
        screen_w=cal.screen_w,
        screen_h=cal.screen_h,
        col_x=cal.col_x,
        row_y=cal.row_y,
        tray_x0=cal.tray_x0,
        tray_x1=cal.tray_x1,
        tray_y0=cal.tray_y0,
        tray_y1=cal.tray_y1,
        tray_bg_x0=cal.tray_bg_x0,
        tray_bg_x1=cal.tray_bg_x1,
        tray_cell_size=cal.tray_cell_size,
        bg_regions=cal.bg_regions,
        drag_scale=new_scale,
        drag_lift_y=new_lift,
        bg_min_luma=cal.bg_min_luma,
    )

# Bitboard masks
MASK64 = 0xFFFFFFFFFFFFFFFF
ROW_MASKS = [0xFF << (r * 8) for r in range(8)]
COL_MASKS = [sum(1 << (r * 8 + c) for r in range(8)) for c in range(8)]
NOT_COL0 = ~COL_MASKS[0] & MASK64
NOT_COL7 = ~COL_MASKS[7] & MASK64
COL_BITS_0_6 = 0x7F7F7F7F7F7F7F7F
COL_BITS_0_5 = 0x3F3F3F3F3F3F3F3F
COL_BITS_0_4 = 0x1F1F1F1F1F1F1F1F
COL_BITS_0_3 = 0x0F0F0F0F0F0F0F0F
CENTER_4X4 = sum(1 << (r * 8 + c) for r in range(2, 6) for c in range(2, 6))

# Precomputed 8-bit lookup tables (256 entries)
BYTE_POPCOUNT: tuple[int, ...] = tuple(x.bit_count() for x in range(256))
BYTE_ADJ_EMPTY2: tuple[bool, ...] = tuple(
    (BYTE_POPCOUNT[x] == 6) and ((((~x) & 0xFF) & (((~x) & 0xFF) >> 1)) != 0)
    for x in range(256)
)


def _compute_min_empty_run_and_single_gap(byte: int) -> tuple[int, bool]:
    runs = []
    run = 0
    for bit in range(8):
        if (byte & (1 << bit)) == 0:
            run += 1
        elif run > 0:
            runs.append(run)
            run = 0
    if run > 0:
        runs.append(run)
    if not runs:
        return 0, False
    return min(runs), (len(runs) == 1)


_BYTE_GAP_INFO = tuple(_compute_min_empty_run_and_single_gap(x) for x in range(256))
BYTE_MIN_EMPTY_RUN: tuple[int, ...] = tuple(g[0] for g in _BYTE_GAP_INFO)
BYTE_SINGLE_GAP: tuple[bool, ...] = tuple(g[1] for g in _BYTE_GAP_INFO)

# Canonical (h, w, ncells, perimeter) signatures from libtask.so ShapeInfo::blockInfos (62 shapes)
VALID_SHAPE_SIGNATURES = frozenset(
    {
        (1, 1, 1, 4), (1, 2, 2, 6), (2, 1, 2, 6), (1, 3, 3, 8), (3, 1, 3, 8),
        (2, 2, 2, 8), (2, 2, 3, 8), (3, 3, 3, 12),
        (2, 2, 4, 8), (1, 4, 4, 10), (4, 1, 4, 10), (2, 3, 4, 10), (3, 2, 4, 10),
        (1, 5, 5, 12), (5, 1, 5, 12), (2, 3, 5, 12), (3, 2, 5, 12), (3, 3, 5, 12),
        (2, 3, 6, 10), (3, 2, 6, 10), (3, 3, 9, 12),
        (5, 2, 10, 14), (2, 5, 10, 14), (4, 2, 8, 12), (2, 4, 8, 12),
        (5, 3, 15, 16), (3, 5, 15, 16), (4, 3, 12, 14), (3, 4, 12, 14),
        (5, 4, 20, 18), (4, 5, 20, 18), (5, 5, 25, 20),
    }
)


def shape_perimeter(cells) -> int:
    """Compute orthogonal perimeter matching libtask.so ShapeInfo::getBorderNum."""
    cell_set = set(cells)
    border = 0
    for r, c in cell_set:
        border += 4
        if (r + 1, c) in cell_set:
            border -= 2
        if (r, c + 1) in cell_set:
            border -= 2
    return border


def is_valid_block_shape(cells) -> bool:
    """Validate detected tray cells against canonical libtask.so shape invariants."""
    if not cells:
        return False
    cell_set = set(cells)
    if len(cell_set) != len(cells):
        return False
    h = max(r for r, _ in cell_set) + 1
    w = max(c for _, c in cell_set) + 1
    perim = shape_perimeter(cell_set)
    if (h, w, len(cell_set), perim) not in VALID_SHAPE_SIGNATURES:
        return False
    if len({r for r, _ in cell_set}) != h or len({c for _, c in cell_set}) != w:
        return False
    start = next(iter(cell_set))
    visited = {start}
    q = deque([start])
    while q:
        r, c = q.popleft()
        for dr in (-1, 0, 1):
            for dc in (-1, 0, 1):
                if dr == 0 and dc == 0:
                    continue
                nb = (r + dr, c + dc)
                if nb in cell_set and nb not in visited:
                    visited.add(nb)
                    q.append(nb)
    return len(visited) == len(cell_set)


def _expand_3x3_footprint(top_left_bit: int) -> int:
    r0 = top_left_bit | (top_left_bit << 1) | (top_left_bit << 2)
    return r0 | (r0 << 8) | (r0 << 16)


def _expand_1x5_footprint(top_left_bit: int) -> int:
    return (
        top_left_bit
        | (top_left_bit << 1)
        | (top_left_bit << 2)
        | (top_left_bit << 3)
        | (top_left_bit << 4)
    )


def _expand_5x1_footprint(top_left_bit: int) -> int:
    return (
        top_left_bit
        | (top_left_bit << 8)
        | (top_left_bit << 16)
        | (top_left_bit << 24)
        | (top_left_bit << 32)
    )


def has_core_shields(b: int) -> bool:
    """O(1) check whether board satisfies func_death_blcok immunity invariants (3x3, 1x5, 5x1)."""
    empty = (~b) & MASK64
    e2h = empty & ((empty >> 1) & NOT_COL7)
    e3h = e2h & ((e2h >> 1) & NOT_COL7)
    if (e3h & (e3h >> 8) & (e3h >> 16)) == 0:
        return False
    if (e3h & (e3h >> 2)) == 0:
        return False
    e2v = empty & (empty >> 8)
    e3v = e2v & (e2v >> 8)
    return (e3v & (e3v >> 16)) != 0

CAP_PATH = "/data/local/tmp/bb.png"
CAP_RAW_PATH = "/data/local/tmp/bb.raw"
SAVE_DIR = "debug_screens"

COMBO_RULE_MODE = "sliding_3"


@dataclass(frozen=True, slots=True)
class ComboState:
    streak: int = 0
    moves_since_clear: int = 0
    rule_mode: str = COMBO_RULE_MODE


WEIGHT_BOUNDS: dict[str, tuple[float, float]] = {
    # Empty board & Occupancy
    "occ_linear": (0.0, 20.0),
    "occ_quad": (0.05, 3.0),
    "empty_board_low_combo": (0.0, 2000.0),
    "empty_board_high_combo_base": (0.0, 1000.0),
    "empty_board_high_combo_log": (0.0, 300.0),
    "empty_board_high_combo_cap": (200.0, 2000.0),
    "ammo_scarcity_pen": (0.0, 100.0),
    "ideal_occ_center": (10.0, 24.0),
    "occ_combo_quad": (0.1, 6.0),
    "occ_over_linear": (2.0, 60.0),
    "occ_over_quad": (0.05, 4.0),
    # Actionable ammo
    "ammo_7_bonus": (0.0, 100.0),
    "ammo_6_adj_bonus": (0.0, 80.0),
    "ammo_6_split_bonus": (0.0, 50.0),
    "ammo_urgency_mult_0": (0.5, 3.0),
    "ammo_urgency_mult_1": (0.8, 4.0),
    "ammo_urgency_mult_2": (1.0, 5.0),
    # Killer shapes (positive penalty magnitudes subtracted in eval_board)
    "pen_no_3x3": (2000.0, 4500.0),
    "pen_one_3x3": (0.0, 600.0),
    "bonus_3x3": (0.0, 80.0),
    "pen_no_1x5": (300.0, 3000.0),
    "pen_no_5x1": (300.0, 3000.0),
    "bonus_5line": (0.0, 60.0),
    "pen_no_2x2": (400.0, 3500.0),
    "bonus_2x2": (0.0, 40.0),
    "pen_no_2x3": (100.0, 1500.0),
    "bonus_L": (0.0, 150.0),
    "pen_missing_L": (0.0, 600.0),
    # Geometry & smoothness
    "pen_transition": (0.0, 25.0),
    "pen_iso_empty": (0.0, 250.0),
    "pen_dead_end": (0.0, 100.0),
    "bonus_center_4x4": (0.0, 25.0),
    # Line clearing & combo
    "line_base": (20.0, 400.0),
    "line_multi": (0.0, 400.0),
    "all_clear_low_combo_bonus": (0.0, 1500.0),
    "combo_break_base": (0.0, 800.0),
    "combo_break_log": (0.0, 500.0),
    "combo_break_cap": (500.0, 1950.0),
    "combo_buffer_0": (0.0, 450.0),
    "combo_buffer_1": (-100.0, 250.0),
    "combo_buffer_2": (-400.0, 0.0),
    "combo_keep_base": (0.0, 450.0),
    "combo_keep_log": (0.0, 250.0),
    "combo_keep_cap": (100.0, 1200.0),
    # v4 libtask.so defenses (LimitSmallBlock, LimitHighCombo, shield overlap)
    "pen_iso2": (0.0, 200.0),
    "pen_iso3": (0.0, 160.0),
    "hole_high_combo_mult": (1.0, 2.5),
    "pen_shield_overlap": (0.0, 600.0),
    "pen_no_1x4": (0.0, 1200.0),
    "pen_no_4x1": (0.0, 1200.0),
    "pen_min_gap_5": (0.0, 500.0),
    "pen_multi_clear_split": (0.0, 120.0),
    # v4.3 single-5line warning & staggered 5/8 pipeline ammo
    "pen_one_5line": (0.0, 400.0),
    "ammo_5_adj_bonus": (0.0, 60.0),
}


@dataclass(frozen=True)
class EvalWeights:
    # Empty board & Occupancy
    occ_linear: float = 2.5
    occ_quad: float = 0.65
    empty_board_low_combo: float = 900.0
    empty_board_high_combo_base: float = 350.0
    empty_board_high_combo_log: float = 90.0
    empty_board_high_combo_cap: float = 900.0
    ammo_scarcity_pen: float = 30.0
    ideal_occ_center: float = 16.0
    occ_combo_quad: float = 1.2
    occ_over_linear: float = 18.0
    occ_over_quad: float = 0.85

    # Actionable ammo
    ammo_7_bonus: float = 22.0
    ammo_6_adj_bonus: float = 14.0
    ammo_6_split_bonus: float = 6.0
    ammo_urgency_mult_0: float = 1.35
    ammo_urgency_mult_1: float = 1.85
    ammo_urgency_mult_2: float = 2.40

    # Killer shapes
    pen_no_3x3: float = 2800.0
    pen_one_3x3: float = 120.0
    bonus_3x3: float = 18.0
    pen_no_1x5: float = 1200.0
    pen_no_5x1: float = 1200.0
    bonus_5line: float = 10.0
    pen_no_2x2: float = 1500.0
    bonus_2x2: float = 6.0
    pen_no_2x3: float = 500.0
    bonus_L: float = 45.0
    pen_missing_L: float = 180.0

    # Geometry & smoothness
    pen_transition: float = 4.8
    pen_iso_empty: float = 60.0
    pen_dead_end: float = 18.0
    bonus_center_4x4: float = 4.5

    # Line clearing & combo
    line_base: float = 115.0
    line_multi: float = 110.0
    all_clear_low_combo_bonus: float = 500.0
    combo_break_base: float = 220.0
    combo_break_log: float = 180.0
    combo_break_cap: float = 1800.0
    combo_buffer_0: float = 140.0
    combo_buffer_1: float = 45.0
    combo_buffer_2: float = -110.0
    combo_keep_base: float = 140.0
    combo_keep_log: float = 55.0
    combo_keep_cap: float = 500.0

    # v4 libtask.so defenses (LimitSmallBlock, LimitHighCombo, shield overlap)
    pen_iso2: float = 24.0
    pen_iso3: float = 16.0
    hole_high_combo_mult: float = 1.20
    pen_shield_overlap: float = 80.0
    pen_no_1x4: float = 120.0
    pen_no_4x1: float = 120.0
    pen_min_gap_5: float = 80.0
    pen_multi_clear_split: float = 15.0
    # v4.3 single-5line warning & staggered 5/8 pipeline ammo
    pen_one_5line: float = 85.0
    ammo_5_adj_bonus: float = 12.0

    def to_vector(self) -> list[float]:
        return [float(getattr(self, name)) for name in WEIGHT_FIELD_NAMES]

    @classmethod
    def from_vector(cls, vec) -> "EvalWeights":
        if len(vec) != len(WEIGHT_FIELD_NAMES):
            raise ValueError(
                f"Expected vector of length {len(WEIGHT_FIELD_NAMES)}, got {len(vec)}"
            )
        kwargs = {}
        for name, val in zip(WEIGHT_FIELD_NAMES, vec):
            lo, hi = WEIGHT_BOUNDS[name]
            v = float(val)
            if v < lo:
                v = lo
            elif v > hi:
                v = hi
            kwargs[name] = v
        return cls(**kwargs)


WEIGHT_FIELD_NAMES: tuple[str, ...] = tuple(f.name for f in fields(EvalWeights))
DEFAULT_WEIGHTS = EvalWeights()


def save_weights(weights: EvalWeights, path: str) -> None:
    """Save EvalWeights instance to a JSON file."""
    with open(path, "w", encoding="utf-8") as f:
        json.dump(asdict(weights), f, indent=2)
        f.write("\n")


def load_weights(path: str) -> EvalWeights:
    """Load EvalWeights from a JSON file, falling back to DEFAULT_WEIGHTS for missing fields."""
    with open(path, "r", encoding="utf-8") as f:
        data = json.load(f)
    if not isinstance(data, dict):
        raise ValueError(f"Expected JSON object in {path}, got {type(data).__name__}")
    merged = asdict(DEFAULT_WEIGHTS)
    for name in WEIGHT_FIELD_NAMES:
        if name in data:
            merged[name] = float(data[name])
    return EvalWeights(**merged)


def step_combo(state: ComboState, lines_cleared: int) -> tuple[ComboState, bool]:
    """Advance combo state by one move. Returns (new_state, broke)."""
    if lines_cleared > 0:
        return ComboState(streak=state.streak + 1, moves_since_clear=0, rule_mode=state.rule_mode), False

    if state.rule_mode == "sliding_3":
        if state.streak > 0:
            new_msc = state.moves_since_clear + 1
            if new_msc >= 3:
                return ComboState(streak=0, moves_since_clear=0, rule_mode=state.rule_mode), True
            return ComboState(streak=state.streak, moves_since_clear=new_msc, rule_mode=state.rule_mode), False
        return ComboState(streak=0, moves_since_clear=0, rule_mode=state.rule_mode), False

    if state.rule_mode == "per_round":
        return ComboState(
            streak=state.streak,
            moves_since_clear=state.moves_since_clear + 1,
            rule_mode=state.rule_mode,
        ), False

    raise ValueError(f"Unknown combo rule_mode: {state.rule_mode!r}")


def end_round_combo(state: ComboState, round_lines: int) -> tuple[ComboState, bool]:
    """Apply end-of-round combo rule. Returns (new_state, broke)."""
    if state.rule_mode == "sliding_3":
        return state, False

    if state.rule_mode == "per_round":
        if round_lines == 0 and state.streak > 0:
            return ComboState(streak=0, moves_since_clear=0, rule_mode=state.rule_mode), True
        return ComboState(streak=state.streak, moves_since_clear=0, rule_mode=state.rule_mode), False

    raise ValueError(f"Unknown combo rule_mode: {state.rule_mode!r}")


@lru_cache(maxsize=128)
def _make_shape_placements_cached(cells: tuple[tuple[int, int], ...]):
    h = max(r for r, _ in cells) + 1
    w = max(c for _, c in cells) + 1
    base = 0
    for r, c in cells:
        base |= 1 << (r * 8 + c)
    out = tuple(
        (r0, c0, base << (r0 * 8 + c0))
        for r0 in range(9 - h)
        for c0 in range(9 - w)
    )
    return h, w, len(cells), out


def make_shape_placements(cells):
    """Precompute (r, c, bitmask) for all valid positions of a shape (cached)."""
    key = tuple((int(r), int(c)) for r, c in cells)
    return _make_shape_placements_cached(key)


# Kept for test compatibility; eval_board uses O(1) bitboard shifts directly
KILLER_3X3 = make_shape_placements([(r, c) for r in range(3) for c in range(3)])[3]


class RishSession:
    """Persistent shell bridge for Shizuku (rish) using a sentinel protocol."""

    def __init__(self, shell_cmd=("rish",)):
        self.shell_cmd = tuple(shell_cmd)
        self._proc: subprocess.Popen | None = None
        self._queue: queue.Queue[str | None] | None = None
        self._reader_thread: threading.Thread | None = None
        self._seq = 0
        self._lock = threading.Lock()

    @staticmethod
    def _reader_loop(stream, q: queue.Queue) -> None:
        try:
            while True:
                raw = stream.readline()
                if not raw:
                    break
                q.put(raw.decode("utf-8", errors="replace"))
        except Exception:
            pass
        finally:
            q.put(None)
            try:
                stream.close()
            except Exception:
                pass

    def _start(self) -> None:
        self.close()
        q: queue.Queue[str | None] = queue.Queue()
        proc = subprocess.Popen(
            list(self.shell_cmd),
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            bufsize=0,
        )
        self._proc = proc
        self._queue = q
        t = threading.Thread(
            target=self._reader_loop,
            args=(proc.stdout, q),
            name="RishSessionReader",
            daemon=True,
        )
        self._reader_thread = t
        t.start()

    def _ensure_started(self) -> None:
        if self._proc is None or self._proc.poll() is not None or self._queue is None:
            self._start()

    def close(self) -> None:
        proc = self._proc
        t = self._reader_thread
        self._proc = None
        self._queue = None
        self._reader_thread = None

        if proc is not None:
            try:
                if proc.stdin is not None:
                    proc.stdin.close()
            except Exception:
                pass
            if proc.poll() is None:
                try:
                    proc.terminate()
                    proc.wait(timeout=1.5)
                except Exception:
                    try:
                        proc.kill()
                        proc.wait(timeout=1.5)
                    except Exception:
                        pass
            try:
                if proc.stdout is not None:
                    proc.stdout.close()
            except Exception:
                pass

        if t is not None and t.is_alive() and t is not threading.current_thread():
            t.join(timeout=1.0)

    def restart(self) -> None:
        self.close()
        self._start()

    def run(self, cmd_str: str, timeout: float = 20.0, retries: int = 3) -> str:
        """Execute a command in the persistent shell and return its stdout."""
        attempts = max(1, int(retries))
        last_err = None

        with self._lock:
            for attempt in range(attempts):
                try:
                    self._ensure_started()
                except Exception as exc:
                    last_err = f"failed to start shell: {exc}"
                    self.close()
                    if attempt + 1 < attempts:
                        time.sleep(min(0.2 * (attempt + 1), 1.0))
                    continue

                # Drain any stale buffered output before sending the next command
                eof_seen = False
                while self._queue is not None:
                    try:
                        stale = self._queue.get_nowait()
                    except queue.Empty:
                        break
                    if stale is None:
                        eof_seen = True
                        break
                if eof_seen:
                    self.restart()

                self._seq += 1
                marker = f"__RISH_DONE_{self._seq}__"
                prefix = f"{marker}:"
                payload = f"{cmd_str}\necho {marker}:$?\n".encode("utf-8")

                try:
                    assert self._proc is not None and self._proc.stdin is not None
                    self._proc.stdin.write(payload)
                    self._proc.stdin.flush()
                except (BrokenPipeError, OSError, ValueError) as exc:
                    last_err = f"stdin write failed: {exc}"
                    self.close()
                    if attempt + 1 < attempts:
                        time.sleep(min(0.2 * (attempt + 1), 1.0))
                    continue

                deadline = time.monotonic() + timeout
                output_lines: list[str] = []
                succeeded = False

                while True:
                    remaining = deadline - time.monotonic()
                    if remaining <= 0:
                        last_err = f"timeout after {timeout:.1f}s"
                        self.close()
                        break

                    try:
                        assert self._queue is not None
                        line = self._queue.get(timeout=remaining)
                    except queue.Empty:
                        last_err = f"timeout after {timeout:.1f}s"
                        self.close()
                        break

                    if line is None:
                        last_err = "shell exited unexpectedly (EOF)"
                        self.close()
                        break

                    stripped = line.strip()
                    if stripped.startswith(prefix):
                        rc_part = stripped[len(prefix) :].strip()
                        try:
                            rc = int(rc_part)
                        except ValueError:
                            output_lines.append(line)
                            continue
                        if rc == 0:
                            succeeded = True
                            break
                        preview = "".join(output_lines).strip()
                        last_err = f"exit code {rc}" + (f": {preview}" if preview else "")
                        break

                    output_lines.append(line)

                if succeeded:
                    return "".join(output_lines)

                if attempt + 1 < attempts:
                    time.sleep(min(0.2 * (attempt + 1), 1.0))

        raise RuntimeError(f"rish failed after {attempts} attempt(s): {last_err}")


_RISH_SESSION: RishSession | None = None
_RISH_ATEXIT_REGISTERED = False


def get_rish_session() -> RishSession:
    """Return the lazily initialized global RishSession instance."""
    global _RISH_SESSION, _RISH_ATEXIT_REGISTERED
    if _RISH_SESSION is None:
        _RISH_SESSION = RishSession()
    if not _RISH_ATEXIT_REGISTERED:
        atexit.register(close_rish_session)
        _RISH_ATEXIT_REGISTERED = True
    return _RISH_SESSION


def close_rish_session() -> None:
    """Close and reset the global RishSession instance if open."""
    global _RISH_SESSION
    if _RISH_SESSION is not None:
        _RISH_SESSION.close()
        _RISH_SESSION = None


def parse_raw_screencap_header(buf: bytes, file_size: int) -> tuple[int, int, int, int]:
    """Parse Android raw screencap header and return (width, height, format, header_len)."""
    if len(buf) < 12:
        raise ValueError(f"Raw screencap buffer too short: {len(buf)} bytes")
    w, h, fmt = struct.unpack_from("<III", buf, 0)
    if w <= 0 or h <= 0:
        raise ValueError(f"Invalid raw screencap dimensions: {w}x{h}")
    expected_pixels = w * h * 4
    hdr_len = file_size - expected_pixels
    if fmt not in (1, 2) or hdr_len not in (12, 16):
        raise ValueError(
            f"Unsupported raw screencap header: w={w}, h={h}, fmt={fmt}, hdr_len={hdr_len}, file_size={file_size}"
        )
    return w, h, fmt, hdr_len


class FrameBuffer:
    """Zero-copy mmap context manager for Android raw RGBA8888 screencap files."""

    def __init__(self, path: str = CAP_RAW_PATH):
        self.path = path
        self._file = None
        self._mm: mmap.mmap | None = None
        self._raw: np.ndarray | None = None
        self.rgb: np.ndarray | None = None
        self.width: int = 0
        self.height: int = 0
        self.fmt: int = 0
        self.hdr_len: int = 0

    def __enter__(self) -> "FrameBuffer":
        f = open(self.path, "rb")
        try:
            file_size = os.fstat(f.fileno()).st_size
            if file_size < 16:
                raise ValueError(f"Raw screencap file too small: {file_size} bytes")
            mm = mmap.mmap(f.fileno(), 0, access=mmap.ACCESS_READ)
            try:
                w, h, fmt, hdr_len = parse_raw_screencap_header(mm[:16], file_size)
                raw = np.frombuffer(mm, dtype=np.uint8, offset=hdr_len).reshape((h, w, 4))
                self._file = f
                self._mm = mm
                self._raw = raw
                self.rgb = raw[:, :, :3]
                self.width = w
                self.height = h
                self.fmt = fmt
                self.hdr_len = hdr_len
                return self
            except Exception:
                mm.close()
                raise
        except Exception:
            f.close()
            raise

    def close(self) -> None:
        self.rgb = None
        self._raw = None
        mm = self._mm
        f = self._file
        self._mm = None
        self._file = None
        if mm is not None:
            try:
                mm.close()
            except BufferError:
                pass
        if f is not None:
            try:
                f.close()
            except Exception:
                pass

    def __exit__(self, exc_type, exc, tb) -> None:
        self.close()


def save_debug_frame(img, path: str) -> None:
    """Save an RGB numpy array (including non-contiguous views) as an image file."""
    if Image is None:
        raise RuntimeError("PIL (Pillow) is required to save debug frames")
    parent = os.path.dirname(path)
    if parent:
        os.makedirs(parent, exist_ok=True)
    Image.fromarray(np.ascontiguousarray(img)).save(path)


_AUTO_CAPTURE_MODE = "raw"


@contextmanager
def capture_frame(mode: str = "auto", check_size: bool = True):
    """Capture a screen frame as an RGB numpy array (raw+mmap with automatic PNG fallback)."""
    global _AUTO_CAPTURE_MODE
    if mode not in ("auto", "raw", "png"):
        raise ValueError(f"Unknown capture mode: {mode!r}")

    use_raw = (mode == "raw") or (mode == "auto" and _AUTO_CAPTURE_MODE == "raw")
    if use_raw:
        get_rish_session().run(f"screencap {CAP_RAW_PATH}", timeout=12.0)
        try:
            with FrameBuffer(CAP_RAW_PATH) as fb:
                if check_size:
                    min_w, min_h = _ACTIVE_CALIBRATION.min_frame_size
                    if fb.width < min_w or fb.height < min_h:
                        raise ValueError(
                            f"Unexpected raw screencap orientation/size: {fb.width}x{fb.height} "
                            f"(calibration needs >= {min_w}x{min_h})"
                        )
                yield fb.rgb
                return
        except ValueError as exc:
            if mode == "raw":
                raise
            print(
                f"[CAPTURE WARN] Raw screencap unsupported ({exc}); falling back to PNG mode.",
                flush=True,
            )
            _AUTO_CAPTURE_MODE = "png"

    yield rish_capture()


def rish_capture():
    """Capture screen via rish screencap and return RGB numpy array."""
    get_rish_session().run(f"screencap -p {CAP_PATH}", timeout=18.0)
    im = Image.open(CAP_PATH)
    im.load()
    return np.array(im.convert("RGB"))


def rish_cmd(cmd_str, retries: int = 1):
    """Run shell command via persistent rish session."""
    return get_rish_session().run(cmd_str, timeout=25.0, retries=retries)


def is_board_visible(img):
    """Verify board and tray backgrounds are visible across dark, bright, and gradient themes."""
    cal = _ACTIVE_CALIBRATION
    h, w = img.shape[0], img.shape[1]
    means: list[float] = []
    max_chs: list[float] = []
    for y0, y1, x0, x1 in cal.bg_regions:
        if y1 > h or x1 > w or y1 <= y0 or x1 <= x0:
            return False
        reg = img[y0:y1, x0:x1].astype(np.float32)
        # Allow vertical gradients (check per-row horizontal std <= 20, total std <= 55)
        row_std = float(reg.std(axis=1).max(axis=1).mean())
        if row_std > 20.0:
            return False
        if float(reg.std(axis=(0, 1)).max()) > 55.0:
            return False
        means.append(float(reg.mean()))
        max_chs.append(float(reg.mean(axis=(0, 1)).max()))
    if not means:
        return False
    # Reject pure black / locked screen while allowing dark navy / obsidian themes
    if max(max_chs) < 10.0:
        return False
    if len(means) >= 2 and (max(means) - min(means)) > 95.0:
        return False
    return True


def classify_screen(img) -> str:
    """Classify current screen frame into GAMEPLAY, DARK_OR_LOCKED, or OVERLAY_OR_MENU."""
    if is_board_visible(img):
        return "GAMEPLAY"
    if float(img[::8, ::8].mean()) < 35.0:
        return "DARK_OR_LOCKED"
    return "OVERLAY_OR_MENU"


def read_board(img):
    """Return 64-bit integer bitboard of the 8x8 grid (theme-agnostic)."""
    cal = _ACTIVE_CALIBRATION
    h, w = img.shape[0], img.shape[1]
    cs = cal.cell_size
    mid_r = max(4, int(round(cs * 0.113)))
    bev_up = max(6, int(round(cs * 0.151)))
    bev_dn = max(12, int(round(cs * 0.317)))
    bev_x = max(8, int(round(cs * 0.226)))
    wide_r = max(12, int(round(cs * 0.45)))

    mids = np.zeros((64, 3), dtype=np.float32)
    bevel_stds = np.zeros(64, dtype=np.float32)
    wide_stds = np.zeros(64, dtype=np.float32)
    for r, ry in enumerate(ROW_Y):
        for c, cx in enumerate(COL_X):
            idx = r * 8 + c
            mids[idx] = img[max(0, ry - mid_r) : min(h, ry + mid_r), max(0, cx - mid_r) : min(w, cx + mid_r)].mean(axis=(0, 1))
            bevel_stds[idx] = img[max(0, ry - bev_up) : min(h, ry + bev_dn), max(0, cx - bev_x) : min(w, cx + bev_x)].std(axis=(0, 1)).sum()
            wide_stds[idx] = img[max(0, ry - wide_r) : min(h, ry + wide_r), max(0, cx - wide_r) : min(w, cx + wide_r)].std(axis=(0, 1)).sum()

    flat_cands = bevel_stds < 15.0
    if flat_cands.any():
        cand_idx = np.where(flat_cands)[0]
        # Exclude blocks whose flat center passed bevel_stds by using the wider edge-reaching std
        min_wide = float(wide_stds[cand_idx].min())
        clean_idx = cand_idx[wide_stds[cand_idx] <= min_wide + 25.0]
        if len(clean_idx) == 0:
            clean_idx = cand_idx
        # Guard against monochrome fever boards (>50% same-color flat blocks): empty cells are darkest
        lumas = mids[clean_idx].mean(axis=1)
        if float(lumas.max() - lumas.min()) > 30.0:
            clean_idx = clean_idx[lumas <= float(lumas.min()) + 22.0]
        empty_rgb = np.median(mids[clean_idx], axis=0)
        board = 0
        for idx in range(64):
            if np.abs(mids[idx] - empty_rgb).sum() > 28.0:
                board |= 1 << idx
        return board

    # Fallback if all 64 cells look occupied
    board = 0
    for idx in range(64):
        if bevel_stds[idx] >= 15.0:
            board |= 1 << idx
    return board


def read_tray(img, validate_shapes: bool = True):
    """Detect remaining pieces in the tray with multi-palette thresholds and canonical shape validation."""
    cal = _ACTIVE_CALIBRATION
    tcs = max(16.0, float(cal.tray_cell_size))
    scale = tcs / 59.0
    min_seg = max(5, int(round(12 * scale)))
    merge_gap = max(5, int(round(18 * scale)))
    min_piece = max(10, int(round(25 * scale)))
    patch_r = max(4, int(round(12 * scale)))
    w_pad = 5.0 * scale
    h_pad = 12.0 * scale

    sub = img[TRAY_Y0:TRAY_Y1, TRAY_X0:TRAY_X1].astype(np.float32)
    bg = img[TRAY_Y0:TRAY_Y1, TRAY_BG_X0:TRAY_BG_X1].mean(axis=1, keepdims=True).astype(np.float32)
    diff = np.abs(sub - bg).sum(axis=2)

    ratio = sub / np.maximum(bg, 1.0)
    r_min = ratio.min(axis=2)
    is_shadow = (sub < bg).all(axis=2) & ((ratio.max(axis=2) - r_min) < 0.14) & (r_min > 0.25)
    is_block = (diff > 36.0) & (~is_shadow)

    col_has = is_block.any(axis=0)
    raw_segs = []
    in_s = False
    s = 0
    for i, v in enumerate(col_has):
        if v and not in_s:
            s = i
            in_s = True
        elif not v and in_s:
            if i - s >= min_seg:
                raw_segs.append((s, i - 1))
            in_s = False
    if in_s and len(col_has) - s >= min_seg:
        raw_segs.append((s, len(col_has) - 1))

    # Merge segments separated by thin internal block seams, while keeping distinct tray slots separate
    segs = []
    for x0, x1 in raw_segs:
        if segs and (x0 - segs[-1][1]) <= merge_gap:
            segs[-1] = (segs[-1][0], x1)
        else:
            segs.append((x0, x1))
    segs = [(x0, x1) for x0, x1 in segs if (x1 - x0 + 1) >= min_piece]

    pieces = []
    for x0, x1 in segs:
        ys = np.where(is_block[:, x0 : x1 + 1].any(axis=1))[0]
        if len(ys) < min_piece:
            continue
        y0, y1 = int(ys.min()), int(ys.max())
        w = x1 - x0 + 1
        h = y1 - y0 + 1

        ncols = max(1, min(5, round((w - w_pad) / tcs)))
        nrows = max(1, min(5, round((h - h_pad) / tcs)))

        cx = TRAY_X0 + (x0 + x1) / 2.0
        cy = TRAY_Y0 + (y0 + y1) / 2.0

        cells = []
        for r in range(nrows):
            py = int(round(y0 + (r + 0.48) * h / nrows))
            for c in range(ncols):
                px = int(round(x0 + (c + 0.5) * w / ncols))
                patch = is_block[max(0, py - patch_r) : py + patch_r, max(0, px - patch_r) : px + patch_r]
                if patch.mean() > 0.35:
                    cells.append((r, c))

        if cells:
            min_r = min(r for r, _ in cells)
            min_c = min(c for _, c in cells)
            norm_cells = sorted((r - min_r, c - min_c) for r, c in cells)
            if validate_shapes and not is_valid_block_shape(norm_cells):
                return []
            pieces.append(
                {
                    "cx": cx,
                    "cy": cy,
                    "h": max(r for r, _ in norm_cells) + 1,
                    "w": max(c for _, c in norm_cells) + 1,
                    "cells": norm_cells,
                    "ncells": len(norm_cells),
                }
            )
    return pieces


def extract_stability_sample(img) -> tuple[np.ndarray, np.ndarray]:
    """Extract 4x-subsampled board and tray ROIs as int16 arrays for fast motion detection."""
    by0, by1, bx0, bx1 = _ACTIVE_CALIBRATION.board_roi
    board_roi = img[by0:by1:4, bx0:bx1:4, :3].astype(np.int16)
    tray_roi = img[TRAY_Y0:TRAY_Y1:4, TRAY_X0:TRAY_X1:4, :3].astype(np.int16)
    return board_roi, tray_roi


def frame_mad(
    sample_a: tuple[np.ndarray, np.ndarray],
    sample_b: tuple[np.ndarray, np.ndarray],
) -> float:
    """Return max mean absolute difference across board and tray ROI samples."""
    board_mad = float(np.abs(sample_a[0] - sample_b[0]).mean())
    tray_mad = float(np.abs(sample_a[1] - sample_b[1]).mean())
    return max(board_mad, tray_mad)


def pieces_signature(pieces: list[dict]) -> tuple:
    """Lightweight structural signature of detected tray pieces for consensus checks."""
    return tuple((p["h"], p["w"], tuple(p["cells"])) for p in pieces)


def capture_stable_state(
    capture_fn,
    max_wait: float = 2.5,
    poll_interval: float = 0.07,
    stability_thresh: float = 2.5,
    not_visible_limit: int = 3,
    expected_board: int | None = None,
    snapshot_path: str | None = None,
):
    """Capture frames until ROI motion settles and logical board/tray reads agree.

    Returns (status, board, pieces, debug_img, meta) where status is one of:
      - "OK": stable & consensus-verified board/pieces
      - "OK_TIMEOUT": max_wait elapsed, returning last valid board/pieces
      - "NOT_VISIBLE": board/tray stayed hidden for not_visible_limit consecutive frames
      - "NO_PIECES": max_wait elapsed without any valid 1..3 tray pieces
    """
    t0 = time.monotonic()
    frames_captured = 0
    not_visible_count = 0
    prev_sample = None
    prev_board = None
    prev_sig = None
    last_valid_board = None
    last_valid_pieces = None
    last_mad: float | None = None

    def make_meta() -> dict:
        return {
            "frames_captured": frames_captured,
            "wait_ms": round((time.monotonic() - t0) * 1000.0, 1),
            "last_mad": None if last_mad is None else round(last_mad, 3),
        }

    while True:
        should_sleep = False
        with capture_fn() as img:
            frames_captured += 1

            if not is_board_visible(img):
                not_visible_count += 1
                prev_sample = None
                prev_board = None
                prev_sig = None
                if not_visible_count >= not_visible_limit:
                    return ("NOT_VISIBLE", None, None, np.ascontiguousarray(img), make_meta())
                if (time.monotonic() - t0) >= max_wait:
                    if last_valid_board is not None and last_valid_pieces:
                        return ("OK_TIMEOUT", last_valid_board, last_valid_pieces, None, make_meta())
                    return ("NO_PIECES", None, None, np.ascontiguousarray(img), make_meta())
                should_sleep = True
            else:
                not_visible_count = 0
                sample = extract_stability_sample(img)

                if prev_sample is None:
                    prev_sample = sample
                else:
                    mad = frame_mad(prev_sample, sample)
                    last_mad = mad
                    prev_sample = sample

                    if mad <= stability_thresh:
                        board = read_board(img)
                        pieces = read_tray(img)
                        if 1 <= len(pieces) <= 3:
                            sig = pieces_signature(pieces)
                            last_valid_board = board
                            last_valid_pieces = pieces
                            matches_prev = (prev_board == board and prev_sig == sig)
                            ultra_stable = (
                                mad <= stability_thresh * 0.5
                                and (expected_board is None or board == expected_board)
                            )
                            if matches_prev or ultra_stable:
                                if snapshot_path is not None:
                                    save_debug_frame(img, snapshot_path)
                                return ("OK", board, pieces, None, make_meta())
                            prev_board = board
                            prev_sig = sig
                        else:
                            prev_board = None
                            prev_sig = None
                        should_sleep = True
                    else:
                        prev_board = None
                        prev_sig = None
                        should_sleep = True

                if (time.monotonic() - t0) >= max_wait:
                    if last_valid_board is not None and last_valid_pieces:
                        if snapshot_path is not None:
                            save_debug_frame(img, snapshot_path)
                        return ("OK_TIMEOUT", last_valid_board, last_valid_pieces, None, make_meta())
                    return ("NO_PIECES", None, None, np.ascontiguousarray(img), make_meta())

        img = None
        if should_sleep and poll_interval > 0:
            rem = max_wait - (time.monotonic() - t0)
            if rem > 0:
                time.sleep(min(poll_interval, rem))


def apply_move(board, mask):
    """Place mask on board, clear full rows/cols in O(1) bitwise ops, return (new_board, lines_cleared)."""
    nb = board | mask
    r_and = nb & (nb >> 4)
    r_and &= r_and >> 2
    r_and &= r_and >> 1
    full_rows = r_and & 0x0101010101010101

    c_and = nb & (nb >> 32)
    c_and &= c_and >> 16
    c_and &= c_and >> 8
    full_cols = c_and & 0xFF

    if not (full_rows or full_cols):
        return nb, 0

    clear_mask = 0
    lines = 0
    if full_rows:
        clear_mask |= full_rows * 0xFF
        lines += full_rows.bit_count()
    if full_cols:
        clear_mask |= full_cols * 0x0101010101010101
        lines += full_cols.bit_count()
    return nb & ~clear_mask, lines


def eval_board(
    b,
    combo_state=None,
    weights: EvalWeights = DEFAULT_WEIGHTS,
    _not_col0=NOT_COL0,
    _not_col7=NOT_COL7,
    _center_4x4=CENTER_4X4,
    _col_masks=tuple(COL_MASKS),
    _byte_pop=BYTE_POPCOUNT,
    _byte_adj2=BYTE_ADJ_EMPTY2,
    _byte_min_gap=BYTE_MIN_EMPTY_RUN,
    _byte_single_gap=BYTE_SINGLE_GAP,
    _col_bits_0_6=COL_BITS_0_6,
):
    """Grandmaster v4 board evaluation: unkillable shields + combo/ammo + libtask.so defenses."""
    if combo_state is None:
        streak = 0
        msc = 0
    else:
        streak = combo_state.streak
        msc = combo_state.moves_since_clear

    if b == 0:
        if streak < 3:
            return weights.empty_board_low_combo
        return -min(
            weights.empty_board_high_combo_cap,
            weights.empty_board_high_combo_base + weights.empty_board_high_combo_log * math.log2(streak),
        )

    cnt = b.bit_count()
    if streak < 3:
        # Classic low-occupancy curve when no high combo is active
        score = -weights.occ_linear * cnt - weights.occ_quad * (cnt * cnt)
    else:
        # Combo-active ammo curve: penalize ammo starvation (<10), soft ideal band, steep overcrowding (>24)
        if cnt < 10:
            diff_low = 10.0 - weights.ideal_occ_center
            base_low = -weights.occ_combo_quad * (diff_low * diff_low)
            scarcity_mult = 1.35 if streak >= 15 else 1.0
            score = base_low - (10 - cnt) * weights.ammo_scarcity_pen * scarcity_mult
        elif cnt <= 24:
            diff = cnt - weights.ideal_occ_center
            score = -weights.occ_combo_quad * (diff * diff)
        else:
            diff_high = 24.0 - weights.ideal_occ_center
            base_high = -weights.occ_combo_quad * (diff_high * diff_high)
            over = cnt - 24
            score = base_high - weights.occ_over_linear * over - weights.occ_over_quad * (over * over)

    # Hard survivability checks for all killer shapes via O(1) bitboard shifts
    empty = (~b) & 0xFFFFFFFFFFFFFFFF
    e2h = empty & ((empty >> 1) & _not_col7)
    e3h = e2h & ((e2h >> 1) & _not_col7)
    e4h = e3h & ((e3h >> 1) & _not_col7)
    e5h = e3h & (e3h >> 2)

    e2v = empty & (empty >> 8)
    e3v = e2v & (e2v >> 8)
    e4v = e3v & (e3v >> 8)
    e5v = e3v & (e3v >> 16)

    e2x2 = e2h & (e2h >> 8)
    e2x3 = e3h & (e3h >> 8)
    e3x2 = e2x2 & (e2h >> 16)
    e3x3 = e2x3 & (e3h >> 16)

    fit_3x3 = e3x3.bit_count()
    fit_1x5 = e5h.bit_count()
    fit_5x1 = e5v.bit_count()
    fit_2x2 = e2x2.bit_count()

    if fit_3x3 == 0:
        score -= weights.pen_no_3x3
    elif fit_3x3 == 1:
        score -= weights.pen_one_3x3
    else:
        score += (fit_3x3 if fit_3x3 < 10 else 10) * weights.bonus_3x3

    if fit_1x5 == 0:
        score -= weights.pen_no_1x5
        if e4h == 0:
            score -= weights.pen_no_1x4
    elif fit_1x5 == 1:
        score -= weights.pen_one_5line
    else:
        score += (fit_1x5 if fit_1x5 < 10 else 10) * weights.bonus_5line

    if fit_5x1 == 0:
        score -= weights.pen_no_5x1
        if e4v == 0:
            score -= weights.pen_no_4x1
    elif fit_5x1 == 1:
        score -= weights.pen_one_5line
    else:
        score += (fit_5x1 if fit_5x1 < 10 else 10) * weights.bonus_5line

    # Penalize overlapping single-pocket shields (a single piece could destroy both)
    if fit_3x3 == 1 and (fit_1x5 == 1 or fit_5x1 == 1) and weights.pen_shield_overlap > 0.0:
        fp3 = _expand_3x3_footprint(e3x3)
        if fit_1x5 == 1 and (fp3 & _expand_1x5_footprint(e5h)):
            score -= weights.pen_shield_overlap
        if fit_5x1 == 1 and (fp3 & _expand_5x1_footprint(e5v)):
            score -= weights.pen_shield_overlap

    if fit_2x2 == 0:
        score -= weights.pen_no_2x2
    else:
        score += (fit_2x2 if fit_2x2 < 12 else 12) * weights.bonus_2x2

    if e2x3 == 0:
        score -= weights.pen_no_2x3
    if e3x2 == 0:
        score -= weights.pen_no_2x3

    e3h_s16 = e3h >> 16
    e3v_s2 = e3v >> 2
    l_fits = (
        (1 if (e3v & e3h_s16) else 0)
        + (1 if (e3v_s2 & e3h_s16) else 0)
        + (1 if (e3h & e3v) else 0)
        + (1 if (e3h & e3v_s2) else 0)
    )
    score += l_fits * weights.bonus_L
    if l_fits < 4:
        score -= (4 - l_fits) * weights.pen_missing_L

    # Smoothness / low fragmentation
    h_trans = ((b ^ (b >> 1)) & _not_col7).bit_count()
    v_trans = ((b ^ (b >> 8)) & 0x00FFFFFFFFFFFFFF).bit_count()
    score -= weights.pen_transition * (h_trans + v_trans)

    # Exact O(1) 1-, 2-, and 3-cell enclosed cavity detection (LimitSmallBlock defense) + dead ends
    nbr_down = empty >> 8
    nbr_up = (empty << 8) & 0xFFFFFFFFFFFFFFFF
    nbr_right = (empty >> 1) & _not_col7
    nbr_left = (empty << 1) & _not_col0

    any_nbr = nbr_up | nbr_down | nbr_left | nbr_right
    iso0 = empty & ~any_nbr

    two_or_more = (
        (nbr_up & nbr_down)
        | (nbr_up & nbr_left)
        | (nbr_up & nbr_right)
        | (nbr_down & nbr_left)
        | (nbr_down & nbr_right)
        | (nbr_left & nbr_right)
    )
    dead_ends = empty & any_nbr & ~two_or_more

    hole_mult = weights.hole_high_combo_mult if streak >= 5 else 1.0
    score -= (weights.pen_iso_empty * hole_mult) * iso0.bit_count()
    score -= weights.pen_dead_end * dead_ends.bit_count()

    if weights.pen_iso2 > 0.0:
        only_r = empty & nbr_right & ~(nbr_up | nbr_down | nbr_left)
        only_l = empty & nbr_left & ~(nbr_up | nbr_down | nbr_right)
        iso2_h = (only_r & (only_l >> 1) & _col_bits_0_6).bit_count()
        only_d = empty & nbr_down & ~(nbr_up | nbr_left | nbr_right)
        only_u = empty & nbr_up & ~(nbr_down | nbr_left | nbr_right)
        iso2_v = (only_d & (only_u >> 8)).bit_count()
        score -= (weights.pen_iso2 * hole_mult) * (iso2_h + iso2_v)

    if weights.pen_iso3 > 0.0:
        three_or_more = (
            (nbr_up & nbr_down & nbr_left)
            | (nbr_up & nbr_down & nbr_right)
            | (nbr_up & nbr_left & nbr_right)
            | (nbr_down & nbr_left & nbr_right)
        )
        non_dead_empty = empty & ~dead_ends
        has_non_dead_nbr = (
            (non_dead_empty >> 8)
            | ((non_dead_empty << 8) & 0xFFFFFFFFFFFFFFFF)
            | ((non_dead_empty >> 1) & _not_col7)
            | ((non_dead_empty << 1) & _not_col0)
        )
        deg2 = empty & two_or_more & ~three_or_more
        iso3_cnt = (deg2 & ~has_non_dead_nbr).bit_count()
        score -= (weights.pen_iso3 * hole_mult) * iso3_cnt

    # Keep central 4x4 open
    score += weights.bonus_center_4x4 * (empty & _center_4x4).bit_count()

    # Actionable ammo evaluation & LimitHighCombo (minGap >= 5) defense via O(1) 256-entry LUTs
    board_safe = fit_3x3 >= 1 and fit_1x5 >= 1 and fit_5x1 >= 1
    check_gap = streak >= 3 and weights.pen_min_gap_5 > 0.0
    if board_safe or check_gap:
        n7 = 0
        n6_adj = 0
        n6_sep = 0
        n5_adj = 0
        min_row_gap = 9
        min_col_gap = 9
        for shift in (0, 8, 16, 24, 32, 40, 48, 56):
            row_bits = (b >> shift) & 0xFF
            if check_gap:
                mg = _byte_min_gap[row_bits]
                if 0 < mg < min_row_gap:
                    min_row_gap = mg
            if board_safe:
                rc = _byte_pop[row_bits]
                if rc == 7:
                    n7 += 1
                elif rc == 6:
                    if _byte_adj2[row_bits]:
                        n6_adj += 1
                    else:
                        n6_sep += 1
                elif rc == 5 and streak >= 3 and _byte_single_gap[row_bits]:
                    n5_adj += 1

        for c in range(8):
            col_x = (b >> c) & 0x0101010101010101
            col_bits = ((col_x * 0x0102040810204080) >> 56) & 0xFF
            if check_gap:
                mg = _byte_min_gap[col_bits]
                if 0 < mg < min_col_gap:
                    min_col_gap = mg
            if board_safe:
                cc = _byte_pop[col_bits]
                if cc == 7:
                    n7 += 1
                elif cc == 6:
                    if _byte_adj2[col_bits]:
                        n6_adj += 1
                    else:
                        n6_sep += 1
                elif cc == 5 and streak >= 3 and _byte_single_gap[col_bits]:
                    n5_adj += 1

        if check_gap and min_row_gap >= 5 and min_col_gap >= 5:
            score -= weights.pen_min_gap_5

        if board_safe and (n7 or n6_adj or n6_sep or n5_adj):
            rem = 4
            take7 = n7 if n7 < rem else rem
            ammo = take7 * weights.ammo_7_bonus
            rem -= take7
            if rem > 0:
                take6a = n6_adj if n6_adj < rem else rem
                ammo += take6a * weights.ammo_6_adj_bonus
                rem -= take6a
                if rem > 0:
                    take6s = n6_sep if n6_sep < rem else rem
                    ammo += take6s * weights.ammo_6_split_bonus
                    rem -= take6s
                    if rem > 0 and n5_adj > 0:
                        take5a = n5_adj if n5_adj < rem else rem
                        ammo += take5a * weights.ammo_5_adj_bonus

            if streak == 0:
                mult = 1.0
            elif msc == 0:
                mult = weights.ammo_urgency_mult_0
            elif msc == 1:
                mult = weights.ammo_urgency_mult_1
            else:
                mult = weights.ammo_urgency_mult_2
            score += ammo * mult

    return score


def move_immediate_reward(lines, board_after, combo_state_before=None, weights: EvalWeights = DEFAULT_WEIGHTS):
    """Reward for clearing lines (encourages super-linear multi-line clears; gates All-Clear on low combo)."""
    if lines == 0:
        return 0.0
    streak = combo_state_before.streak if combo_state_before is not None else 0
    pts = weights.line_base * lines + weights.line_multi * (lines * (lines - 1) / 2.0)
    if lines >= 3:
        combo_boost = 1.0 + 0.015 * min(streak, 200)
        pts += 0.35 * weights.line_multi * (lines - 2) * combo_boost
    if board_after == 0 and streak < 3:
        pts += weights.all_clear_low_combo_bonus
    return pts


def combo_break_penalty(lost_streak: int, weights: EvalWeights = DEFAULT_WEIGHTS) -> float:
    """Penalty for breaking an active combo streak (scales up for 30..200+ while staying below pen_no_3x3)."""
    if lost_streak <= 0:
        return 0.0
    base_pen = min(
        weights.combo_break_cap,
        weights.combo_break_base + weights.combo_break_log * math.log2(1.0 + lost_streak),
    )
    if lost_streak >= 30:
        extra = min(650.0, 2.8 * (lost_streak - 29))
        safe_max = max(weights.combo_break_cap, weights.pen_no_3x3 - 250.0)
        return min(safe_max, base_pen + extra)
    return base_pen


def combo_buffer_bonus(final_state: ComboState, weights: EvalWeights = DEFAULT_WEIGHTS) -> float:
    """End-of-round reward/penalty based on remaining moves before combo expires."""
    if final_state.streak == 0:
        return 0.0
    scale = min(2.0, 0.75 + 0.25 * math.log2(1.0 + final_state.streak))
    if final_state.moves_since_clear == 0:
        return weights.combo_buffer_0 * scale
    if final_state.moves_since_clear == 1:
        return weights.combo_buffer_1 * scale
    return weights.combo_buffer_2 * scale


def combo_keep_reward(new_streak: int, weights: EvalWeights = DEFAULT_WEIGHTS) -> float:
    """Immediate reward for extending an active combo streak on a clearing move."""
    if new_streak <= 0:
        return 0.0
    return min(weights.combo_keep_cap, weights.combo_keep_base + weights.combo_keep_log * math.log2(1.0 + new_streak))


def solve_round(
    board,
    pieces,
    combo_state=None,
    exhaustive=False,
    weights: EvalWeights = DEFAULT_WEIGHTS,
    beam_tier: int = 0,
):
    """Find best sequence of placements for all pieces currently in tray (v4 unified engine)."""
    n = len(pieces)
    s0 = combo_state if combo_state is not None else ComboState()
    placements_by_idx = [make_shape_placements(p["cells"])[3] for p in pieces]

    best_score = -1e18
    best_plan = None
    best_end_state = s0

    if exhaustive or beam_tier >= 2:
        k1_top, k1_clr, k2_top, k2_clr = 999, 0, 999, 0
    elif beam_tier == 1:
        k1_top, k1_clr, k2_top, k2_clr = 32, 10, 18, 6
    else:
        k1_top, k1_clr, k2_top, k2_clr = 16, 4, 10, 3

    urgent_step1 = (not exhaustive) and beam_tier < 2 and s0.streak > 0 and s0.moves_since_clear >= 2
    eff_k1_clr = max(k1_clr, 10) if urgent_step1 else k1_clr

    eval_cache = {}
    best_ply2_seen = {}

    def cached_eval(b, st):
        key = (b, st.streak, st.moves_since_clear)
        v = eval_cache.get(key)
        if v is None:
            v = eval_board(b, st, weights=weights)
            eval_cache[key] = v
        return v

    def search_perm(perm):
        nonlocal best_score, best_plan, best_end_state
        if n == 1:
            idx0 = perm[0]
            for r0, c0, m0 in placements_by_idx[idx0]:
                if (board & m0) != 0:
                    continue
                b1, l1 = apply_move(board, m0)
                s1, broke1 = step_combo(s0, l1)
                rew1 = move_immediate_reward(l1, b1, s0, weights=weights)
                if l1 > 0:
                    rew1 += combo_keep_reward(s1.streak, weights=weights)
                elif broke1:
                    rew1 -= combo_break_penalty(s0.streak, weights=weights)
                s_end, end_broke = end_round_combo(s1, l1)
                end_bonus = (
                    -combo_break_penalty(s1.streak, weights=weights)
                    if end_broke
                    else combo_buffer_bonus(s_end, weights=weights)
                )
                val = rew1 + end_bonus + cached_eval(b1, s_end)
                if val > best_score:
                    best_score = val
                    best_plan = [(idx0, r0, c0, l1, b1)]
                    best_end_state = s_end
            return

        if n == 2:
            idx0, idx1 = perm
            cands1 = []
            for r0, c0, m0 in placements_by_idx[idx0]:
                if (board & m0) == 0:
                    b1, l1 = apply_move(board, m0)
                    s1, broke1 = step_combo(s0, l1)
                    rew1 = move_immediate_reward(l1, b1, s0, weights=weights)
                    if l1 > 0:
                        rew1 += combo_keep_reward(s1.streak, weights=weights)
                    elif broke1:
                        rew1 -= combo_break_penalty(s0.streak, weights=weights)
                    r1_score = rew1 + cached_eval(b1, s1)
                    cands1.append((r1_score, r0, c0, l1, b1, s1, rew1))
            if not cands1:
                return
            cands1.sort(key=lambda x: x[0], reverse=True)
            kept1 = cands1[:k1_top]
            if eff_k1_clr > 0:
                seen1 = {(c[1], c[2]) for c in kept1}
                kept1.extend([c for c in cands1 if c[3] > 0 and (c[1], c[2]) not in seen1][:eff_k1_clr])
            for _, r0, c0, l1, b1, s1, rew1 in kept1:
                cs1 = 1 if l1 > 0 else 0
                for r1, c1, m1 in placements_by_idx[idx1]:
                    if (b1 & m1) != 0:
                        continue
                    b2, l2 = apply_move(b1, m1)
                    s2, broke2 = step_combo(s1, l2)
                    rew2 = move_immediate_reward(l2, b2, s1, weights=weights)
                    if l2 > 0:
                        rew2 += combo_keep_reward(s2.streak, weights=weights)
                    elif broke2:
                        rew2 -= combo_break_penalty(s1.streak, weights=weights)
                    s_end, end_broke = end_round_combo(s2, l1 + l2)
                    end_bonus = (
                        -combo_break_penalty(s2.streak, weights=weights)
                        if end_broke
                        else combo_buffer_bonus(s_end, weights=weights)
                    )
                    clear_steps = cs1 + (1 if l2 > 0 else 0)
                    split_pen = weights.pen_multi_clear_split * (clear_steps - 1) if clear_steps > 1 else 0.0
                    val = rew1 + rew2 + end_bonus - split_pen + cached_eval(b2, s_end)
                    if val > best_score:
                        best_score = val
                        best_plan = [(idx0, r0, c0, l1, b1), (idx1, r1, c1, l2, b2)]
                        best_end_state = s_end
            return

        # n == 3
        idx0, idx1, idx2 = perm
        cands1 = []
        for r0, c0, m0 in placements_by_idx[idx0]:
            if (board & m0) == 0:
                b1, l1 = apply_move(board, m0)
                s1, broke1 = step_combo(s0, l1)
                rew1 = move_immediate_reward(l1, b1, s0, weights=weights)
                if l1 > 0:
                    rew1 += combo_keep_reward(s1.streak, weights=weights)
                elif broke1:
                    rew1 -= combo_break_penalty(s0.streak, weights=weights)
                score1 = rew1 + cached_eval(b1, s1)
                cands1.append((score1, r0, c0, l1, b1, s1, rew1))
        if not cands1:
            return
        cands1.sort(key=lambda x: x[0], reverse=True)

        kept1 = cands1[:k1_top]
        if eff_k1_clr > 0:
            seen1 = {(c[1], c[2]) for c in kept1}
            kept1.extend([c for c in cands1 if c[3] > 0 and (c[1], c[2]) not in seen1][:eff_k1_clr])

        for _, r0, c0, l1, b1, s1, rew1 in kept1:
            cs1 = 1 if l1 > 0 else 0
            cands2 = []
            for r1, c1, m1 in placements_by_idx[idx1]:
                if (b1 & m1) == 0:
                    b2, l2 = apply_move(b1, m1)
                    s2, broke2 = step_combo(s1, l2)
                    rew2 = move_immediate_reward(l2, b2, s1, weights=weights)
                    if l2 > 0:
                        rew2 += combo_keep_reward(s2.streak, weights=weights)
                    elif broke2:
                        rew2 -= combo_break_penalty(s1.streak, weights=weights)
                    rew12 = rew1 + rew2
                    score2 = rew12 + cached_eval(b2, s2)
                    cands2.append((score2, r1, c1, l2, b2, s2, rew12))
            if not cands2:
                continue
            cands2.sort(key=lambda x: x[0], reverse=True)
            kept2 = cands2[:k2_top]
            eff_k2_clr = (
                max(k2_clr, 10)
                if ((not exhaustive) and beam_tier < 2 and s1.streak > 0 and s1.moves_since_clear >= 2)
                else k2_clr
            )
            if eff_k2_clr > 0:
                seen2 = {(c[1], c[2]) for c in kept2}
                kept2.extend([c for c in cands2 if c[3] > 0 and (c[1], c[2]) not in seen2][:eff_k2_clr])

            for _, r1, c1, l2, b2, s2, rew12 in kept2:
                l12 = l1 + l2
                cs12 = cs1 + (1 if l2 > 0 else 0)
                tt_key = (idx2, b2, s2.streak, s2.moves_since_clear, cs12, l12 > 0)
                prev_best_rew = best_ply2_seen.get(tt_key)
                if prev_best_rew is not None and rew12 <= prev_best_rew:
                    continue
                best_ply2_seen[tt_key] = rew12

                for r2, c2, m2 in placements_by_idx[idx2]:
                    if (b2 & m2) != 0:
                        continue
                    b3, l3 = apply_move(b2, m2)
                    s3, broke3 = step_combo(s2, l3)
                    rew3 = move_immediate_reward(l3, b3, s2, weights=weights)
                    if l3 > 0:
                        rew3 += combo_keep_reward(s3.streak, weights=weights)
                    elif broke3:
                        rew3 -= combo_break_penalty(s2.streak, weights=weights)
                    s_end, end_broke = end_round_combo(s3, l12 + l3)
                    end_bonus = (
                        -combo_break_penalty(s3.streak, weights=weights)
                        if end_broke
                        else combo_buffer_bonus(s_end, weights=weights)
                    )
                    clear_steps = cs12 + (1 if l3 > 0 else 0)
                    split_pen = weights.pen_multi_clear_split * (clear_steps - 1) if clear_steps > 1 else 0.0
                    val = rew12 + rew3 + end_bonus - split_pen + cached_eval(b3, s_end)
                    if val > best_score:
                        best_score = val
                        best_plan = [
                            (idx0, r0, c0, l1, b1),
                            (idx1, r1, c1, l2, b2),
                            (idx2, r2, c2, l3, b3),
                        ]
                        best_end_state = s_end

    shape_keys = [tuple(p["cells"]) for p in pieces]
    seen_perms = set()
    for perm in permutations(range(n)):
        perm_key = tuple(shape_keys[i] for i in perm)
        if perm_key in seen_perms:
            continue
        seen_perms.add(perm_key)
        search_perm(perm)

    # Tiered auto-retry: full exhaustive if no valid plan, or wide tier-1 rescue if combo broke / shields lost
    if not exhaustive and n >= 2:
        if best_plan is None and beam_tier < 2:
            return solve_round(board, pieces, combo_state=s0, exhaustive=True, weights=weights)
        if beam_tier == 0 and best_plan is not None:
            broke_combo = s0.streak >= 3 and best_end_state.streak == 0
            lost_shields = not has_core_shields(best_plan[-1][4])
            if broke_combo or lost_shields:
                rescue_plan = solve_round(
                    board, pieces, combo_state=s0, exhaustive=False, weights=weights, beam_tier=1
                )
                if rescue_plan and len(rescue_plan) >= len(best_plan):
                    return rescue_plan

    if best_plan is not None:
        return best_plan

    # Highest-scoring partial fallback (2 out of 3, then 1 out of n) before Game Over
    if n == 3:
        best_p2 = None
        best_s2 = -1e18
        for i, j in permutations(range(3), 2):
            for r0, c0, m0 in placements_by_idx[i]:
                if (board & m0) != 0:
                    continue
                b1, l1 = apply_move(board, m0)
                s1, _ = step_combo(s0, l1)
                rew1 = move_immediate_reward(l1, b1, s0, weights=weights) + pieces[i]["ncells"]
                for r1, c1, m1 in placements_by_idx[j]:
                    if (b1 & m1) != 0:
                        continue
                    b2, l2 = apply_move(b1, m1)
                    sc2 = rew1 + move_immediate_reward(l2, b2, s1, weights=weights) + pieces[j]["ncells"]
                    if sc2 > best_s2:
                        best_s2 = sc2
                        best_p2 = [(i, r0, c0, l1, b1), (j, r1, c1, l2, b2)]
        if best_p2 is not None:
            return best_p2

    best_p1 = None
    best_s1 = -1e18
    for idx0 in range(n):
        for r0, c0, m0 in placements_by_idx[idx0]:
            if (board & m0) != 0:
                continue
            b1, l1 = apply_move(board, m0)
            sc1 = move_immediate_reward(l1, b1, s0, weights=weights) + pieces[idx0]["ncells"]
            if sc1 > best_s1:
                best_s1 = sc1
                best_p1 = [(idx0, r0, c0, l1, b1)]
    if best_p1 is not None:
        return best_p1
    return []


def compute_drag_coords(piece, r0, c0):
    """Compute (sx, sy, fx, fy) for dragging piece to (r0, c0)."""
    sx = piece["cx"]
    sy = piece["cy"]

    target_c = c0 + (piece["w"] - 1) / 2.0
    target_r = r0 + (piece["h"] - 1) / 2.0

    c_lo = int(math.floor(target_c))
    c_hi = min(7, c_lo + 1)
    cf = target_c - c_lo
    target_cx = COL_X[c_lo] * (1.0 - cf) + COL_X[c_hi] * cf

    r_lo = int(math.floor(target_r))
    r_hi = min(7, r_lo + 1)
    rf = target_r - r_lo
    target_cy = ROW_Y[r_lo] * (1.0 - rf) + ROW_Y[r_hi] * rf

    fx = sx + (target_cx - sx) / DRAG_SCALE
    fy = sy + (target_cy - sy + DRAG_LIFT_Y) / DRAG_SCALE

    return int(round(sx)), int(round(sy)), int(round(fx)), int(round(fy))


@dataclass(frozen=True)
class TimingProfile:
    """Configurable touch and post-move animation sleep profile."""

    down_sleep: float
    mid_sleep: float
    drop_sleep: float
    between_clear: float
    between_normal: float
    end_clear: float
    end_normal: float


TIMING_PROFILES: dict[str, TimingProfile] = {
    "safe": TimingProfile(
        down_sleep=0.08,
        mid_sleep=0.08,
        drop_sleep=0.12,
        between_clear=0.55,
        between_normal=0.22,
        end_clear=0.80,
        end_normal=0.60,
    ),
    "balanced": TimingProfile(
        down_sleep=0.06,
        mid_sleep=0.06,
        drop_sleep=0.09,
        between_clear=0.38,
        between_normal=0.15,
        end_clear=0.28,
        end_normal=0.18,
    ),
    "turbo": TimingProfile(
        down_sleep=0.045,
        mid_sleep=0.045,
        drop_sleep=0.07,
        between_clear=0.28,
        between_normal=0.11,
        end_clear=0.18,
        end_normal=0.12,
    ),
}


class SyncMonitor:
    """Tracks board sync mismatches and adapts timing profile (backoff & recovery)."""

    SPEED_LADDER: tuple[str, ...] = ("safe", "balanced", "turbo")

    def __init__(
        self,
        target_profile: str = "balanced",
        backoff_window: int = 5,
        backoff_threshold: int = 2,
        recover_clean_streak: int = 20,
    ):
        if target_profile not in self.SPEED_LADDER:
            raise ValueError(f"Unknown target_profile: {target_profile!r}")
        self.target_profile = target_profile
        self.current_profile = target_profile
        self.backoff_window = backoff_window
        self.backoff_threshold = backoff_threshold
        self.recover_clean_streak = recover_clean_streak
        self.recent_results: deque[bool] = deque(maxlen=backoff_window)
        self.clean_streak = 0
        self.total_mismatches = 0
        self.consecutive_mismatches = 0
        self.recent_sync_issues = 0

    def record(self, expected_board: int | None, actual_board: int) -> dict:
        """Record expected vs actual board and update timing profile if needed."""
        if expected_board is None:
            return {
                "synced": True,
                "mismatch_bits": 0,
                "delta_occ": 0,
                "profile": self.current_profile,
                "profile_changed": None,
            }

        mismatch_bits = (expected_board ^ actual_board).bit_count()
        delta_occ = actual_board.bit_count() - expected_board.bit_count()
        synced = mismatch_bits == 0
        self.recent_results.append(synced)
        profile_changed = None

        if not synced:
            self.total_mismatches += 1
            self.consecutive_mismatches += 1
            self.clean_streak = 0
            self.recent_sync_issues = 2
            recent_failures = sum(1 for ok in self.recent_results if not ok)
            if recent_failures >= self.backoff_threshold:
                cur_idx = self.SPEED_LADDER.index(self.current_profile)
                if cur_idx > 0:
                    old_profile = self.current_profile
                    self.current_profile = self.SPEED_LADDER[cur_idx - 1]
                    profile_changed = (old_profile, self.current_profile)
                    self.recent_results.clear()
        else:
            self.consecutive_mismatches = 0
            self.clean_streak += 1
            self.recent_sync_issues = max(0, self.recent_sync_issues - 1)
            if self.clean_streak >= self.recover_clean_streak and self.current_profile != self.target_profile:
                cur_idx = self.SPEED_LADDER.index(self.current_profile)
                tgt_idx = self.SPEED_LADDER.index(self.target_profile)
                if cur_idx < tgt_idx:
                    old_profile = self.current_profile
                    self.current_profile = self.SPEED_LADDER[cur_idx + 1]
                    profile_changed = (old_profile, self.current_profile)
                    self.clean_streak = 0

        return {
            "synced": synced,
            "mismatch_bits": mismatch_bits,
            "delta_occ": delta_occ,
            "profile": self.current_profile,
            "profile_changed": profile_changed,
        }


class RecoveryManager:
    """Handles transient screen overlays/lock states and rish/I/O errors without aborting runs."""

    def __init__(
        self,
        max_recovery_wait: float = 15.0,
        poll_interval: float = 1.0,
        max_consecutive_errors: int = 5,
        sleep_fn=time.sleep,
        clock_fn=time.monotonic,
    ):
        self.max_recovery_wait = max_recovery_wait
        self.poll_interval = poll_interval
        self.max_consecutive_errors = max_consecutive_errors
        self.sleep_fn = sleep_fn
        self.clock_fn = clock_fn
        self.consecutive_errors = 0

    def wait_for_gameplay(self, capture_fn, on_dark_fn=None) -> tuple[bool, str, object]:
        """Poll screen until GAMEPLAY returns or max_recovery_wait expires."""
        t0 = self.clock_fn()
        sim_elapsed = 0.0
        woke_once = False
        last_state = "OVERLAY_OR_MENU"
        last_img = None

        while True:
            raw = capture_fn()
            if hasattr(raw, "__enter__") and hasattr(raw, "__exit__"):
                with raw as frame:
                    state = classify_screen(frame)
                    img_copy = np.ascontiguousarray(frame)
            else:
                state = classify_screen(raw)
                img_copy = raw

            last_state = state
            last_img = img_copy

            if state == "GAMEPLAY":
                return (True, "GAMEPLAY", img_copy)

            if state == "DARK_OR_LOCKED" and on_dark_fn is not None and not woke_once:
                woke_once = True
                try:
                    on_dark_fn()
                except Exception:
                    pass

            elapsed = max(self.clock_fn() - t0, sim_elapsed)
            if elapsed >= self.max_recovery_wait:
                return (False, last_state, last_img)

            wait_s = min(self.poll_interval, self.max_recovery_wait - elapsed)
            if wait_s <= 0:
                return (False, last_state, last_img)
            self.sleep_fn(wait_s)
            sim_elapsed += wait_s

    def handle_transient_error(self, exc: Exception, restart_fn=None) -> bool:
        """Record a transient error; backoff & restart if within limit, else return False."""
        self.consecutive_errors += 1
        if self.consecutive_errors > self.max_consecutive_errors:
            return False
        backoff_s = min(8.0, 1.0 * (2 ** (self.consecutive_errors - 1)))
        self.sleep_fn(backoff_s)
        if restart_fn is not None:
            try:
                restart_fn()
            except Exception:
                pass
        return True

    def reset_errors(self) -> None:
        """Reset consecutive transient error counter after a successful operation."""
        self.consecutive_errors = 0


def board_to_ascii(board: int | None) -> list[str]:
    """Convert a 64-bit bitboard into an 8-row list of '#' (occupied) / '.' (empty) strings."""
    if board is None:
        return []
    rows = []
    for r in range(8):
        row_chars = ["#" if (board & (1 << (r * 8 + c))) else "." for c in range(8)]
        rows.append("".join(row_chars))
    return rows


class RunStateStore:
    """Atomic JSON checkpoint store for resuming long bot runs."""

    def __init__(self, path: str = "run_state.json"):
        self.path = path

    def save(self, state_dict: dict) -> None:
        """Atomically write state_dict to path via temp file + os.replace."""
        parent = os.path.dirname(self.path)
        if parent:
            os.makedirs(parent, exist_ok=True)
        tmp_path = f"{self.path}.tmp"
        with open(tmp_path, "w", encoding="utf-8") as f:
            json.dump(state_dict, f, indent=2, default=str)
            f.write("\n")
        os.replace(tmp_path, self.path)

    def load(self) -> dict | None:
        """Load checkpoint dict from path; return None on missing or corrupted file."""
        if not os.path.exists(self.path):
            return None
        try:
            with open(self.path, "r", encoding="utf-8") as f:
                data = json.load(f)
            if not isinstance(data, dict):
                print(
                    f"  [STATE WARN] Invalid checkpoint format in {self.path} (expected JSON object).",
                    flush=True,
                )
                return None
            return data
        except (OSError, json.JSONDecodeError, ValueError) as exc:
            print(f"  [STATE WARN] Failed to load checkpoint {self.path}: {exc}", flush=True)
            return None


class DebugDumper:
    """Saves structured debug bundles (report.json + screen.png) with disk rotation."""

    def __init__(self, base_dir: str = "debug_dumps", max_dumps: int = 20):
        self.base_dir = base_dir
        self.max_dumps = max(1, int(max_dumps))
        self._seq = 0

    def _rotate(self) -> None:
        if not os.path.isdir(self.base_dir):
            return
        entries = []
        for name in os.listdir(self.base_dir):
            full_path = os.path.join(self.base_dir, name)
            if os.path.isdir(full_path):
                try:
                    mtime = os.path.getmtime(full_path)
                except OSError:
                    mtime = 0.0
                entries.append((mtime, name, full_path))
        if len(entries) <= self.max_dumps:
            return
        entries.sort(key=lambda item: (item[0], item[1]))
        to_remove = len(entries) - self.max_dumps
        for _, _, full_path in entries[:to_remove]:
            shutil.rmtree(full_path, ignore_errors=True)

    def dump(
        self,
        round_i: int,
        reason: str,
        img=None,
        expected_board: int | None = None,
        actual_board: int | None = None,
        pieces=None,
        plan=None,
        extra: dict | None = None,
    ) -> str | None:
        """Write a debug bundle to base_dir and rotate old dumps. Never raises on I/O errors."""
        try:
            os.makedirs(self.base_dir, exist_ok=True)
            safe_reason = "".join(ch if (ch.isalnum() or ch in ("-", "_")) else "_" for ch in str(reason))
            ts = int(time.time())
            folder_name = f"R{int(round_i):04d}_{safe_reason}_{ts}"
            dump_dir = os.path.join(self.base_dir, folder_name)
            while os.path.exists(dump_dir):
                self._seq += 1
                dump_dir = os.path.join(self.base_dir, f"{folder_name}_{self._seq:03d}")
            os.makedirs(dump_dir, exist_ok=True)

            report = {
                "timestamp": time.time(),
                "round": int(round_i),
                "reason": str(reason),
                "expected_board": expected_board,
                "actual_board": actual_board,
                "expected_board_ascii": board_to_ascii(expected_board),
                "actual_board_ascii": board_to_ascii(actual_board),
                "pieces": pieces,
                "plan": plan,
                "extra": extra or {},
            }
            report_path = os.path.join(dump_dir, "report.json")
            with open(report_path, "w", encoding="utf-8") as f:
                json.dump(report, f, indent=2, default=str)
                f.write("\n")

            if img is not None and Image is not None:
                save_debug_frame(img, os.path.join(dump_dir, "screen.png"))

            self._rotate()
            return dump_dir
        except Exception as exc:
            print(f"  [DUMP WARN] Failed to write debug dump ({reason}): {exc}", flush=True)
            return None


class TurnProfiler:
    """Lightweight rolling-window profiler for per-round I/O, solve, and exec latency."""

    def __init__(self, window: int = 20):
        self._history: deque[tuple[float, float, float, float, int]] = deque(maxlen=window)

    def record(
        self,
        stable_ms: float,
        solve_ms: float,
        exec_ms: float,
        total_ms: float,
        frames: int,
    ) -> None:
        self._history.append((stable_ms, solve_ms, exec_ms, total_ms, frames))

    def summary_line(self) -> str:
        if not self._history:
            return "io=0ms(0f) solve=0ms exec=0ms total=0.00s (0.0 r/m)"
        stable_ms, solve_ms, exec_ms, total_ms, frames = self._history[-1]
        avg_total_s = (sum(x[3] for x in self._history) / len(self._history)) / 1000.0
        rpm = (60.0 / avg_total_s) if avg_total_s > 0 else 0.0
        return (
            f"io={stable_ms:.0f}ms({frames}f) "
            f"solve={solve_ms:.0f}ms "
            f"exec={exec_ms:.0f}ms "
            f"total={total_ms / 1000.0:.2f}s ({rpm:.1f} r/m)"
        )


@dataclass(frozen=True, slots=True)
class ExecOutcome:
    status: str  # "OK", "RETRIED_OK", "REPLAN"
    steps_executed: int
    retries: int
    last_actual_board: int | None
    lines_cleared_est: int


def execute_single_move(
    piece,
    r0,
    c0,
    lines,
    is_last=False,
    slow=False,
    cmd_runner=rish_cmd,
    timing: TimingProfile = TIMING_PROFILES["balanced"],
):
    """Execute a single piece drag move via cmd_runner."""
    sx, sy, fx, fy = compute_drag_coords(piece, r0, c0)
    mx = int(round((sx + fx) / 2))
    my = int(round((sy + fy) / 2))

    if slow:
        down_s, mid_s, drop_s = 0.10, 0.10, 0.16
        safe_t = TIMING_PROFILES["safe"]
        gap = (safe_t.end_clear if lines > 0 else safe_t.end_normal) if is_last else (
            safe_t.between_clear if lines > 0 else safe_t.between_normal
        )
    else:
        down_s, mid_s, drop_s = timing.down_sleep, timing.mid_sleep, timing.drop_sleep
        gap = (timing.end_clear if lines > 0 else timing.end_normal) if is_last else (
            timing.between_clear if lines > 0 else timing.between_normal
        )

    cmd = (
        f"input touchscreen motionevent DOWN {sx} {sy} && sleep {down_s:g} && "
        f"input touchscreen motionevent MOVE {mx} {my} && sleep {mid_s:g} && "
        f"input touchscreen motionevent MOVE {fx} {fy} && sleep {drop_s:g} && "
        f"input touchscreen motionevent UP {fx} {fy} && sleep {gap:g}"
    )
    cmd_runner(cmd)


def should_use_verified_mode(
    board: int,
    streak: int,
    recent_sync_issues: int,
    exec_mode: str = "adaptive",
) -> bool:
    """Decide whether to use step-by-step verified execution or fast batch execution."""
    if exec_mode == "verified":
        return True
    if exec_mode == "batch":
        return False
    if exec_mode == "adaptive":
        return streak >= 15 or board.bit_count() >= 36 or recent_sync_issues > 0
    raise ValueError(f"Unknown exec_mode: {exec_mode!r}")


def execute_plan(
    pieces,
    plan,
    timing: TimingProfile = TIMING_PROFILES["balanced"],
    cmd_runner=rish_cmd,
):
    """Execute all moves in plan via a single batched rish command."""
    cmds = []
    for step_i, (p_idx, r0, c0, lines, _) in enumerate(plan):
        sx, sy, fx, fy = compute_drag_coords(pieces[p_idx], r0, c0)
        mx = int(round((sx + fx) / 2))
        my = int(round((sy + fy) / 2))
        cmds.append(
            f"input touchscreen motionevent DOWN {sx} {sy} && sleep {timing.down_sleep:g} && "
            f"input touchscreen motionevent MOVE {mx} {my} && sleep {timing.mid_sleep:g} && "
            f"input touchscreen motionevent MOVE {fx} {fy} && sleep {timing.drop_sleep:g} && "
            f"input touchscreen motionevent UP {fx} {fy}"
        )
        if step_i < len(plan) - 1:
            gap = timing.between_clear if lines > 0 else timing.between_normal
            cmds.append(f"sleep {gap:g}")
        else:
            gap = timing.end_clear if lines > 0 else timing.end_normal
            cmds.append(f"sleep {gap:g}")

    cmd_runner(" && ".join(cmds))


def execute_plan_verified(
    pieces,
    plan,
    start_board: int,
    capture_board_fn,
    cmd_runner=rish_cmd,
    timing: TimingProfile = TIMING_PROFILES["balanced"],
) -> ExecOutcome:
    """Execute plan step-by-step with board verification, 1x retry on missed drop, and instant REPLAN on drift."""
    prev_board = start_board
    steps_executed = 0
    retries = 0
    lines_cleared_est = 0

    for step_i, (p_idx, r0, c0, lines, expected_b) in enumerate(plan):
        is_last = step_i == len(plan) - 1
        execute_single_move(
            pieces[p_idx],
            r0,
            c0,
            lines,
            is_last=is_last,
            slow=False,
            cmd_runner=cmd_runner,
            timing=timing,
        )
        actual_b = capture_board_fn()

        if actual_b == expected_b:
            prev_board = actual_b
            steps_executed += 1
            lines_cleared_est += lines
            continue

        if actual_b == prev_board:
            # Piece did not drop: retry once with slower, safer drag timing
            retries += 1
            execute_single_move(
                pieces[p_idx],
                r0,
                c0,
                lines,
                is_last=is_last,
                slow=True,
                cmd_runner=cmd_runner,
                timing=timing,
            )
            actual_b = capture_board_fn()
            if actual_b == expected_b:
                prev_board = actual_b
                steps_executed += 1
                lines_cleared_est += lines
                continue
            return ExecOutcome(
                status="REPLAN",
                steps_executed=steps_executed,
                retries=retries,
                last_actual_board=actual_b,
                lines_cleared_est=lines_cleared_est,
            )

        # Board changed unexpectedly (misplaced piece or unexpected clear): abort remaining moves
        return ExecOutcome(
            status="REPLAN",
            steps_executed=steps_executed,
            retries=retries,
            last_actual_board=actual_b,
            lines_cleared_est=lines_cleared_est,
        )

    status = "RETRIED_OK" if retries > 0 else "OK"
    return ExecOutcome(
        status=status,
        steps_executed=steps_executed,
        retries=retries,
        last_actual_board=prev_board,
        lines_cleared_est=lines_cleared_est,
    )


def _append_telemetry(
    path: str,
    round_i: int,
    board: int,
    pieces: list[dict],
    combo_state: ComboState,
) -> None:
    """Append one round of observed tray pieces and board state to a JSONL telemetry log."""
    try:
        record = {
            "ts": round(time.time(), 3),
            "round": round_i,
            "board_occ": board.bit_count(),
            "combo": {
                "streak": combo_state.streak,
                "moves_since_clear": combo_state.moves_since_clear,
                "rule_mode": combo_state.rule_mode,
            },
            "pieces": [
                [[int(r), int(c)] for r, c in sorted(p["cells"])]
                for p in pieces
            ],
        }
        with open(path, "a", encoding="utf-8") as f:
            f.write(json.dumps(record) + "\n")
    except Exception as exc:
        print(f"  [TELEMETRY WARN] Failed to write telemetry to {path}: {exc}", flush=True)


def main():
    parser = argparse.ArgumentParser(description="Grandmaster Block Blast bot via Shizuku (rish)")
    parser.add_argument("max_rounds", nargs="?", type=int, default=2000, help="Maximum rounds to play")
    parser.add_argument(
        "rule_mode",
        nargs="?",
        default=COMBO_RULE_MODE,
        choices=("sliding_3", "per_round"),
        help="Combo rule mode",
    )
    parser.add_argument("--weights", type=str, default=None, help="Path to JSON EvalWeights file")
    parser.add_argument(
        "--log-telemetry",
        type=str,
        default=None,
        help="Optional JSONL path to log observed tray pieces and board state",
    )
    parser.add_argument(
        "--timing",
        type=str,
        default="balanced",
        choices=("safe", "balanced", "turbo"),
        help="Touch and post-move timing profile",
    )
    parser.add_argument(
        "--capture-mode",
        type=str,
        default="auto",
        choices=("auto", "raw", "png"),
        help="Screen capture mode (auto tries raw+mmap with PNG fallback)",
    )
    parser.add_argument(
        "--exec-mode",
        type=str,
        default="adaptive",
        choices=("adaptive", "batch", "verified"),
        help="Move execution mode (adaptive switches to verified on high risk)",
    )
    parser.add_argument(
        "--recovery-wait",
        type=float,
        default=15.0,
        help="Max seconds to wait for transient screen overlays/lock to clear",
    )
    parser.add_argument(
        "--max-errors",
        type=int,
        default=5,
        help="Max consecutive transient rish/I/O errors before stopping",
    )
    parser.add_argument(
        "--keep-awake",
        action="store_true",
        help="Send KEYCODE_WAKEUP if screen goes dark/locked during recovery",
    )
    parser.add_argument(
        "--resume-run",
        action="store_true",
        help="Resume rounds_done, est_score, and combo state from state checkpoint",
    )
    parser.add_argument(
        "--state-file",
        type=str,
        default="run_state.json",
        help="Path to atomic run checkpoint JSON file",
    )
    parser.add_argument(
        "--dump-dir",
        type=str,
        default="debug_dumps",
        help="Directory for rotated failure/sync debug bundles",
    )
    parser.add_argument(
        "--save-dir",
        type=str,
        default=SAVE_DIR,
        help="Directory for periodic and stop/gameover debug screenshots",
    )
    parser.add_argument(
        "--calibration",
        type=str,
        default=None,
        help="Path to device calibration JSON (auto-loads calibration.json if present)",
    )
    parser.add_argument(
        "--calibrate",
        action="store_true",
        help="Auto-calibrate board, tray, and drag parameters from the live device screen and exit",
    )
    parser.add_argument(
        "--calibrate-image",
        type=str,
        default=None,
        help="Auto-calibrate board and tray geometry from an existing PNG screenshot and exit",
    )
    parser.add_argument(
        "--skip-drag-cal",
        action="store_true",
        help="Skip the 1-move live drag calibration during --calibrate",
    )
    args = parser.parse_args()

    cal_out_path = args.calibration or DEFAULT_CALIBRATION_PATH
    if args.calibrate_image:
        if Image is None:
            raise RuntimeError("Pillow is required for --calibrate-image")
        im = Image.open(args.calibrate_image)
        im.load()
        cal_img = np.array(im.convert("RGB"))
        cal = calibrate_from_image(cal_img)
        apply_calibration(cal)
        save_calibration(cal, cal_out_path)
        board_chk = read_board(cal_img)
        pieces_chk = read_tray(cal_img)
        vis_chk = is_board_visible(cal_img)
        print(
            f"[CALIBRATE] Saved {cal_out_path} ({cal.screen_w}x{cal.screen_h}, "
            f"cell={cal.cell_size:.1f}px, tray_cell={cal.tray_cell_size:.1f}px, "
            f"drag_scale={cal.drag_scale}, drag_lift_y={cal.drag_lift_y})",
            flush=True,
        )
        print(
            f"[CALIBRATE] Check: visible={vis_chk}, board_occ={board_chk.bit_count()}, tray_pieces={len(pieces_chk)}",
            flush=True,
        )
        return

    if args.calibrate:
        try:
            with capture_frame(mode=args.capture_mode, check_size=False) as cal_img:
                cal = calibrate_from_image(cal_img)
                apply_calibration(cal)
                board_chk = read_board(cal_img)
                pieces_chk = read_tray(cal_img)
                vis_chk = is_board_visible(cal_img)
            cal_img = None
            print(
                f"[CALIBRATE] Detected {cal.screen_w}x{cal.screen_h} "
                f"(cell={cal.cell_size:.1f}px, tray_cell={cal.tray_cell_size:.1f}px, "
                f"visible={vis_chk}, occ={board_chk.bit_count()}, pieces={len(pieces_chk)})",
                flush=True,
            )
            if not args.skip_drag_cal:
                cal = calibrate_drag_live(cal, capture_mode=args.capture_mode)
                apply_calibration(cal)
            save_calibration(cal, cal_out_path)
            print(
                f"[CALIBRATE] Saved {cal_out_path} "
                f"(drag_scale={cal.drag_scale}, drag_lift_y={cal.drag_lift_y}). Ready to run!",
                flush=True,
            )
        finally:
            close_rish_session()
        return

    if args.calibration:
        cal = load_calibration(args.calibration)
        apply_calibration(cal)
        print(
            f"[CALIBRATION] Loaded {args.calibration} ({cal.screen_w}x{cal.screen_h}, "
            f"drag_scale={cal.drag_scale}, drag_lift_y={cal.drag_lift_y})",
            flush=True,
        )
    elif os.path.exists(DEFAULT_CALIBRATION_PATH):
        cal = load_calibration(DEFAULT_CALIBRATION_PATH)
        apply_calibration(cal)
        print(
            f"[CALIBRATION] Loaded {DEFAULT_CALIBRATION_PATH} ({cal.screen_w}x{cal.screen_h}, "
            f"drag_scale={cal.drag_scale}, drag_lift_y={cal.drag_lift_y})",
            flush=True,
        )
    else:
        apply_calibration(DEFAULT_CALIBRATION)

    max_rounds = args.max_rounds
    rule_mode = args.rule_mode
    capture_mode = args.capture_mode
    exec_mode = args.exec_mode
    save_dir = args.save_dir
    sync_monitor = SyncMonitor(target_profile=args.timing)
    recovery = RecoveryManager(
        max_recovery_wait=args.recovery_wait,
        max_consecutive_errors=args.max_errors,
    )
    state_store = RunStateStore(path=args.state_file)
    dumper = DebugDumper(base_dir=args.dump_dir, max_dumps=20)
    on_dark_fn = (lambda: rish_cmd("input keyevent KEYCODE_WAKEUP")) if args.keep_awake else None
    if args.weights:
        weights = load_weights(args.weights)
        print(f"[WEIGHTS] Loaded {args.weights}", flush=True)
    elif os.path.exists("weights_best.json"):
        weights = load_weights("weights_best.json")
        print("[WEIGHTS] Loaded weights_best.json", flush=True)
    else:
        weights = DEFAULT_WEIGHTS
    est_score = 0
    combo_state = ComboState(rule_mode=rule_mode)
    rounds_done = 0
    expected_board = None
    if args.resume_run:
        saved = state_store.load()
        if saved is not None:
            rounds_done = int(saved.get("rounds_done", 0))
            est_score = int(saved.get("est_score", 0))
            saved_combo = saved.get("combo_state")
            if isinstance(saved_combo, dict):
                combo_state = ComboState(
                    streak=int(saved_combo.get("streak", 0)),
                    moves_since_clear=int(saved_combo.get("moves_since_clear", 0)),
                    rule_mode=str(saved_combo.get("rule_mode", rule_mode)),
                )
            saved_profile = saved.get("timing_profile")
            if saved_profile in SyncMonitor.SPEED_LADDER:
                sync_monitor.current_profile = saved_profile
            print(
                f"[RESUME] Loaded {args.state_file}: rounds_done={rounds_done}, est_score={est_score}, "
                f"combo={combo_state.streak}(msc={combo_state.moves_since_clear}), profile={sync_monitor.current_profile}",
                flush=True,
            )
    profiler = TurnProfiler(window=20)
    capture_fn = lambda: capture_frame(mode=capture_mode)

    def capture_board_fn() -> int:
        with capture_frame(mode=capture_mode) as cur_img:
            return read_board(cur_img)

    try:
        round_i = rounds_done
        target_end_round = rounds_done + max_rounds
        while rounds_done < target_end_round:
            try:
                t_round = time.monotonic()
                snapshot_path = (
                    os.path.join(save_dir, "latest_screen.png")
                    if (rounds_done + 1) % 10 == 0
                    else None
                )
                status, board, pieces, dbg_img, cap_meta = capture_stable_state(
                    capture_fn,
                    expected_board=expected_board,
                    snapshot_path=snapshot_path,
                )

                if status == "NOT_VISIBLE":
                    print(
                        f"  [RECOVERY R{round_i:03d}] Board/tray not visible; waiting up to {args.recovery_wait:.1f}s for gameplay...",
                        flush=True,
                    )
                    recovered, rec_state, rec_img = recovery.wait_for_gameplay(
                        capture_fn,
                        on_dark_fn=on_dark_fn,
                    )
                    if recovered:
                        print(f"  [RECOVERY R{round_i:03d}] Gameplay restored; resuming.", flush=True)
                        recovery.reset_errors()
                        continue
                    save_img = rec_img if rec_img is not None else dbg_img
                    if save_img is not None:
                        save_debug_frame(save_img, os.path.join(save_dir, "stopped_screen.png"))
                    dumper.dump(
                        round_i,
                        "NOT_VISIBLE",
                        img=save_img,
                        expected_board=expected_board,
                        extra={
                            "screen_state": rec_state,
                            "combo_state": asdict(combo_state),
                            "timing_profile": sync_monitor.current_profile,
                            "est_score": est_score,
                        },
                    )
                    print(
                        f"STOPPED at round {round_i}: board/tray not visible ({rec_state}) after {args.recovery_wait:.1f}s. Saved stopped_screen.png",
                        flush=True,
                    )
                    return

                if status == "NO_PIECES" or not pieces:
                    if dbg_img is not None:
                        save_debug_frame(dbg_img, os.path.join(save_dir, "stopped_screen.png"))
                    print(f"STOPPED at round {round_i}: valid tray pieces not found.", flush=True)
                    return

                if status == "OK_TIMEOUT":
                    print(
                        f"  [STABILITY WARN R{round_i:03d}] timeout after {cap_meta['wait_ms']:.0f}ms ({cap_meta['frames_captured']}f, mad={cap_meta['last_mad']})",
                        flush=True,
                    )

                if args.log_telemetry:
                    _append_telemetry(args.log_telemetry, round_i, board, pieces, combo_state)

                sync_info = sync_monitor.record(expected_board, board)
                if not sync_info["synced"]:
                    print(
                        f"  [SYNC WARN R{round_i:03d}] actual occ={board.bit_count()} != expected occ={expected_board.bit_count()} "
                        f"(mismatch_bits={sync_info['mismatch_bits']}, delta_occ={sync_info['delta_occ']:+d}, profile={sync_info['profile']})",
                        flush=True,
                    )
                    if dbg_img is not None:
                        dumper.dump(
                            round_i,
                            "SYNC_WARN",
                            img=dbg_img,
                            expected_board=expected_board,
                            actual_board=board,
                            pieces=pieces,
                            extra={
                                "sync_info": sync_info,
                                "combo_state": asdict(combo_state),
                                "timing_profile": sync_monitor.current_profile,
                            },
                        )
                    else:
                        try:
                            with capture_frame(mode=capture_mode) as snap_img:
                                dumper.dump(
                                    round_i,
                                    "SYNC_WARN",
                                    img=snap_img,
                                    expected_board=expected_board,
                                    actual_board=board,
                                    pieces=pieces,
                                    extra={
                                        "sync_info": sync_info,
                                        "combo_state": asdict(combo_state),
                                        "timing_profile": sync_monitor.current_profile,
                                    },
                                )
                            snap_img = None
                        except Exception:
                            dumper.dump(
                                round_i,
                                "SYNC_WARN",
                                img=None,
                                expected_board=expected_board,
                                actual_board=board,
                                pieces=pieces,
                                extra={
                                    "sync_info": sync_info,
                                    "combo_state": asdict(combo_state),
                                    "timing_profile": sync_monitor.current_profile,
                                },
                            )
                if sync_info["profile_changed"] is not None:
                    old_p, new_p = sync_info["profile_changed"]
                    tag = (
                        "BACKOFF"
                        if SyncMonitor.SPEED_LADDER.index(new_p) < SyncMonitor.SPEED_LADDER.index(old_p)
                        else "SPEEDUP"
                    )
                    print(f"  [{tag} R{round_i:03d}] Switching timing: {old_p} -> {new_p}", flush=True)

                t_solve = time.monotonic()
                plan = solve_round(board, pieces, combo_state=combo_state, weights=weights)
                solve_ms = (time.monotonic() - t_solve) * 1000.0

                if not plan:
                    with capture_frame(mode=capture_mode) as go_img:
                        save_debug_frame(go_img, os.path.join(save_dir, "gameover_screen.png"))
                        dumper.dump(
                            round_i,
                            "GAME_OVER",
                            img=go_img,
                            expected_board=expected_board,
                            actual_board=board,
                            pieces=pieces,
                            extra={
                                "combo_state": asdict(combo_state),
                                "timing_profile": sync_monitor.current_profile,
                                "est_score": est_score,
                            },
                        )
                    go_img = None
                    print(f"GAME OVER at round {round_i}: no valid moves! est_score={est_score}", flush=True)
                    return

                timing_profile = TIMING_PROFILES[sync_monitor.current_profile]
                use_verified = should_use_verified_mode(
                    board,
                    combo_state.streak,
                    sync_monitor.recent_sync_issues,
                    exec_mode=exec_mode,
                )

                t_exec = time.monotonic()
                if use_verified:
                    outcome = execute_plan_verified(
                        pieces,
                        plan,
                        start_board=board,
                        capture_board_fn=capture_board_fn,
                        timing=timing_profile,
                    )
                else:
                    execute_plan(pieces, plan, timing=timing_profile)
                    outcome = ExecOutcome(
                        status="OK",
                        steps_executed=len(plan),
                        retries=0,
                        last_actual_board=plan[-1][4],
                        lines_cleared_est=sum(step[3] for step in plan),
                    )
                exec_ms = (time.monotonic() - t_exec) * 1000.0
                total_ms = (time.monotonic() - t_round) * 1000.0
                profiler.record(
                    stable_ms=float(cap_meta["wait_ms"]),
                    solve_ms=solve_ms,
                    exec_ms=exec_ms,
                    total_ms=total_ms,
                    frames=int(cap_meta["frames_captured"]),
                )

                executed_steps = plan[: outcome.steps_executed]
                round_lines = 0
                for step in executed_steps:
                    step_lines = step[3]
                    step_cells = pieces[step[0]]["ncells"]
                    round_lines += step_lines
                    combo_state, _ = step_combo(combo_state, step_lines)
                    est_score += step_cells + step_lines * 10 * max(1, combo_state.streak)

                recovery.reset_errors()

                if outcome.status == "REPLAN":
                    failed_idx = min(outcome.steps_executed, len(plan) - 1)
                    failed_step = plan[failed_idx]
                    prev_step_b = plan[outcome.steps_executed - 1][4] if outcome.steps_executed > 0 else board
                    actual_occ = (
                        outcome.last_actual_board.bit_count()
                        if outcome.last_actual_board is not None
                        else -1
                    )
                    if outcome.last_actual_board is not None and outcome.last_actual_board != prev_step_b:
                        # Piece landed at an unexpected position; infer whether a line clear occurred
                        drifted_ncells = pieces[failed_step[0]]["ncells"]
                        est_lines = 1 if actual_occ < (prev_step_b.bit_count() + drifted_ncells) else 0
                        combo_state, _ = step_combo(combo_state, est_lines)
                    expected_step_b = failed_step[4]
                    expected_board = outcome.last_actual_board
                    if outcome.last_actual_board is not None:
                        replan_sync = sync_monitor.record(expected_step_b, outcome.last_actual_board)
                        if replan_sync["profile_changed"] is not None:
                            old_p, new_p = replan_sync["profile_changed"]
                            print(f"  [BACKOFF R{round_i:03d}] Switching timing: {old_p} -> {new_p}", flush=True)
                    sync_monitor.recent_sync_issues = max(sync_monitor.recent_sync_issues, 1)
                    try:
                        with capture_frame(mode=capture_mode) as replan_img:
                            dumper.dump(
                                round_i,
                                "REPLAN",
                                img=replan_img,
                                expected_board=expected_step_b,
                                actual_board=outcome.last_actual_board,
                                pieces=pieces,
                                plan=plan,
                                extra={
                                    "outcome": asdict(outcome),
                                    "combo_state": asdict(combo_state),
                                    "timing_profile": sync_monitor.current_profile,
                                },
                            )
                        replan_img = None
                    except Exception:
                        dumper.dump(
                            round_i,
                            "REPLAN",
                            img=dbg_img,
                            expected_board=expected_step_b,
                            actual_board=outcome.last_actual_board,
                            pieces=pieces,
                            plan=plan,
                            extra={
                                "outcome": asdict(outcome),
                                "combo_state": asdict(combo_state),
                                "timing_profile": sync_monitor.current_profile,
                            },
                        )
                    print(
                        f"  [REPLAN R{round_i:03d}] executed={outcome.steps_executed}/{len(plan)} retries={outcome.retries} actual_occ={actual_occ} | {profiler.summary_line()}",
                        flush=True,
                    )
                    round_i += 1
                    continue

                combo_state, _ = end_round_combo(combo_state, round_lines)
                expected_board = outcome.last_actual_board if outcome.last_actual_board is not None else plan[-1][4]
                rounds_done += 1

                try:
                    state_store.save(
                        {
                            "rounds_done": rounds_done,
                            "est_score": est_score,
                            "combo_state": asdict(combo_state),
                            "timing_profile": sync_monitor.current_profile,
                            "sync_mismatches": sync_monitor.total_mismatches,
                            "timestamp": time.time(),
                        }
                    )
                except OSError as save_exc:
                    print(f"  [STATE WARN] Failed to save checkpoint: {save_exc}", flush=True)

                mode_tag = "V" if use_verified else "B"
                retry_tag = f" retry={outcome.retries}" if outcome.retries > 0 else ""
                desc = ", ".join(
                    f"slot{step[0]}({pieces[step[0]]['h']}x{pieces[step[0]]['w']})->({step[1]},{step[2]})[L={step[3]}]"
                    for step in plan
                )
                print(
                    f"R{round_i:03d} [{mode_tag}{retry_tag}] | occ={board.bit_count():2d}->{expected_board.bit_count():2d} | {profiler.summary_line()} | lines={round_lines} combo={combo_state.streak}(msc={combo_state.moves_since_clear}) est+={est_score} | {desc}",
                    flush=True,
                )
                round_i += 1
            except (RuntimeError, TimeoutError, OSError, subprocess.SubprocessError) as exc:
                should_continue = recovery.handle_transient_error(exc, restart_fn=close_rish_session)
                if not should_continue:
                    print(
                        f"STOPPED at round {round_i}: exceeded {args.max_errors} consecutive transient errors (last: {exc})",
                        flush=True,
                    )
                    return
                print(
                    f"  [WATCHDOG R{round_i:03d}] Transient error ({recovery.consecutive_errors}/{args.max_errors}): {exc} — session reset, retrying round.",
                    flush=True,
                )
                continue

        with capture_frame(mode=capture_mode) as img:
            save_debug_frame(img, os.path.join(save_dir, "latest_screen.png"))
            final_occ = read_board(img).bit_count()
        img = None
        print(f"Finished {rounds_done} rounds. Final board occ={final_occ}, est_score={est_score}", flush=True)
    finally:
        close_rish_session()


if __name__ == "__main__":
    main()
