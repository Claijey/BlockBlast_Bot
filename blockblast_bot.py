#!/usr/bin/env python3
"""Grandmaster Block Blast bot via Shizuku (rish) — v3 anti-algo + combo-engine + fast bitboard."""

from collections import deque
from functools import lru_cache
from itertools import permutations
import math
import os
import struct
import subprocess
import sys
import time

import numpy as np
from PIL import Image

# Board geometry (3200x2136 tablet display, Block Blast centered)
COL_X = [1136, 1269, 1401, 1534, 1666, 1799, 1931, 2064]
ROW_Y = [460, 592, 724, 857, 990, 1122, 1255, 1376]

# Tray detection region
TRAY_Y0, TRAY_Y1 = 1580, 1930
TRAY_X0, TRAY_X1 = 1040, 2180
TRAY_BG_X0, TRAY_BG_X1 = 800, 860

# Drag calibration:
# piece_cx = sx + 1.5 * (fx - sx)
# piece_cy = sy + 1.5 * (fy - sy) - 302.5
DRAG_SCALE = 1.5
DRAG_LIFT_Y = 302.5

# Tuned execution timings (seconds)
DRAG_DOWN_SLEEP = 0.055
DRAG_MID_SLEEP = 0.055
DRAG_END_SLEEP = 0.085
INTER_MOVE_CLEAR_SLEEP = 0.45
INTER_MOVE_PLAIN_SLEEP = 0.16
POST_ROUND_CLEAR_SLEEP = 0.80
POST_ROUND_PLAIN_SLEEP = 0.58

# Bitboard masks
MASK64 = 0xFFFFFFFFFFFFFFFF
ROW_MASKS = [0xFF << (r * 8) for r in range(8)]
COL_MASKS = [sum(1 << (r * 8 + c) for r in range(8)) for c in range(8)]
NOT_COL0 = ~COL_MASKS[0] & MASK64
NOT_COL7 = ~COL_MASKS[7] & MASK64
COL_BITS_0_6 = 0x7F7F7F7F7F7F7F7F  # valid starting cols for width 2
COL_BITS_0_5 = 0x3F3F3F3F3F3F3F3F  # valid starting cols for width 3
COL_BITS_0_4 = 0x1F1F1F1F1F1F1F1F  # valid starting cols for width 4
COL_BITS_0_3 = 0x0F0F0F0F0F0F0F0F  # valid starting cols for width 5
CENTER_4X4 = sum(1 << (r * 8 + c) for r in range(2, 6) for c in range(2, 6))

# Paths (dynamic SAVE_DIR next to this script)
CAP_RAW_PATH = "/data/local/tmp/bb.raw"
CAP_PNG_PATH = "/data/local/tmp/bb.png"
SAVE_DIR = os.path.dirname(os.path.abspath(__file__))

# Canonical (h, w, ncells, perimeter) signatures from libtask.so ShapeInfo::blockInfos (IDs 1..51 + 101..111)
VALID_SHAPE_SIGNATURES = frozenset(
    {
        # Small blocks (IDs 1..6, 15, 27, 28, 37..41)
        (1, 1, 1, 4),
        (1, 2, 2, 6),
        (2, 1, 2, 6),
        (1, 3, 3, 8),
        (3, 1, 3, 8),
        (2, 2, 2, 8),
        (2, 2, 3, 8),
        (3, 3, 3, 12),
        # Standard blocks (IDs 7..14, 16..26, 29..36, 42..51)
        (2, 2, 4, 8),
        (1, 4, 4, 10),
        (4, 1, 4, 10),
        (2, 3, 4, 10),
        (3, 2, 4, 10),
        (1, 5, 5, 12),
        (5, 1, 5, 12),
        (2, 3, 5, 12),
        (3, 2, 5, 12),
        (3, 3, 5, 12),
        (2, 3, 6, 10),
        (3, 2, 6, 10),
        (3, 3, 9, 12),
        # Special mode large rectangles (IDs 101..111)
        (5, 2, 10, 14),
        (2, 5, 10, 14),
        (4, 2, 8, 12),
        (2, 4, 8, 12),
        (5, 3, 15, 16),
        (3, 5, 15, 16),
        (4, 3, 12, 14),
        (3, 4, 12, 14),
        (5, 4, 20, 18),
        (4, 5, 20, 18),
        (5, 5, 25, 20),
    }
)


def _build_line_lut():
    """Precompute per-byte (8-cell row/col) stats for O(1) combo & LimitHighCombo evaluation.

    Returns list of 256 tuples:
        (filled_count, min_empty_run, max_empty_run, is_single_empty_gap)
    """
    lut = []
    for byte in range(256):
        filled = byte.bit_count()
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
        if runs:
            min_r = min(runs)
            max_r = max(runs)
            single_gap = len(runs) == 1
        else:
            min_r = 0
            max_r = 0
            single_gap = False
        lut.append((filled, min_r, max_r, single_gap))
    return tuple(lut)


LINE_LUT = _build_line_lut()


def _extract_col_bytes(b):
    """Extract 8 column bytes from a 64-bit bitboard (bit r of col c = bit r*8+c of b)."""
    cols = []
    for c in range(8):
        x = (b >> c) & 0x0101010101010101
        # Pack bits 0,8,16,24,32,40,48,56 into bits 0..7 via multiplication
        packed = ((x * 0x0102040810204080) >> 56) & 0xFF
        cols.append(packed)
    return cols


def shape_perimeter(cells):
    """Compute orthogonal perimeter (borderNum) matching ShapeInfo::getBorderNum."""
    cell_set = set(cells)
    border = 0
    for r, c in cell_set:
        border += 4
        if (r + 1, c) in cell_set:
            border -= 2
        if (r, c + 1) in cell_set:
            border -= 2
    return border


def is_valid_block_shape(cells):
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

    # Every row and column in the bounding box must contain at least one cell
    if len({r for r, _ in cell_set}) != h or len({c for _, c in cell_set}) != w:
        return False

    # Must be a single 8-connected component (supports orthogonal + diagonal IDs 37..41)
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


@lru_cache(maxsize=256)
def make_shape_placements(cells_tuple):
    """Precompute (h, w, ncells, [(r, c, bitmask), ...]) for a normalized shape tuple."""
    h = max(r for r, _ in cells_tuple) + 1
    w = max(c for _, c in cells_tuple) + 1
    base = 0
    for r, c in cells_tuple:
        base |= 1 << (r * 8 + c)
    out = []
    for r0 in range(9 - h):
        row_shift = r0 * 8
        for c0 in range(9 - w):
            out.append((r0, c0, base << (row_shift + c0)))
    return h, w, len(cells_tuple), tuple(out)


class RishSession:
    """Persistent Shizuku (rish) shell session to eliminate per-command app_process overhead."""

    def __init__(self):
        self._proc = None
        self._seq = 0

    def _ensure_started(self):
        if self._proc is None or self._proc.poll() is not None:
            self.close()
            self._proc = subprocess.Popen(
                ["rish"],
                stdin=subprocess.PIPE,
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                bufsize=0,
            )

    def close(self):
        if self._proc is not None:
            try:
                if self._proc.stdin:
                    self._proc.stdin.close()
                self._proc.terminate()
                self._proc.wait(timeout=2)
            except Exception:
                try:
                    self._proc.kill()
                except Exception:
                    pass
            self._proc = None

    def run(self, cmd_str, timeout=20.0):
        """Execute a shell command inside the persistent rish session, with retry fallback."""
        last_err = None
        for attempt in range(4):
            try:
                self._ensure_started()
                self._seq += 1
                marker = f"__BB_DONE_{self._seq}__"
                payload = f"{cmd_str}\necho {marker}:$?\n".encode("utf-8")
                self._proc.stdin.write(payload)
                self._proc.stdin.flush()

                deadline = time.monotonic() + timeout
                out_lines = []
                while True:
                    if time.monotonic() > deadline:
                        raise TimeoutError(f"rish command timed out after {timeout}s")
                    line = self._proc.stdout.readline()
                    if not line:
                        raise BrokenPipeError("rish stdout closed unexpectedly")
                    text = line.decode("utf-8", errors="ignore").rstrip("\r\n")
                    if text.startswith(marker + ":"):
                        rc = int(text.split(":", 1)[1].strip() or "1")
                        if rc == 0:
                            return "\n".join(out_lines)
                        last_err = f"exit={rc}"
                        break
                    out_lines.append(text)
            except Exception as exc:
                last_err = str(exc)
                self.close()
            time.sleep(0.4 + 0.3 * attempt)

        # Final fallback: one-shot rish -c
        res = subprocess.run(
            ["rish", "-c", cmd_str],
            stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            timeout=int(timeout) + 5,
        )
        if res.returncode == 0:
            return res.stdout.decode("utf-8", errors="ignore")
        err_msg = res.stderr.decode("utf-8", errors="ignore").strip() or last_err
        raise RuntimeError(f"rish failed: {err_msg}")

    def capture(self):
        """Capture screen via fast raw screencap (fallback to PNG) and return RGB numpy array."""
        # Fast path: raw framebuffer dump (no CPU PNG compression)
        try:
            self.run(f"screencap {CAP_RAW_PATH}", timeout=12.0)
            with open(CAP_RAW_PATH, "rb") as f:
                raw = f.read()
            if len(raw) >= 16:
                w, h, fmt = struct.unpack_from("<III", raw, 0)
                expected_pixels = w * h * 4
                header_len = len(raw) - expected_pixels
                if fmt == 1 and w > 0 and h > 0 and header_len in (12, 16):
                    rgba = np.frombuffer(raw, dtype=np.uint8, offset=header_len).reshape((h, w, 4))
                    return rgba[:, :, :3].copy()
        except Exception:
            pass

        # Reliable fallback: PNG screencap
        self.run(f"screencap -p {CAP_PNG_PATH}", timeout=18.0)
        im = Image.open(CAP_PNG_PATH)
        im.load()
        return np.array(im.convert("RGB"))


def is_board_visible(img):
    """Verify board and tray backgrounds are visible across dark, bright, and gradient themes."""
    margin_l = img[600:1200:2, 820:920].astype(np.float32)
    margin_r = img[600:1200:2, 2280:2380].astype(np.float32)
    tray_bg_l = img[1700:1820:2, 800:900].astype(np.float32)
    tray_bg_r = img[1700:1820:2, 2300:2400].astype(np.float32)

    def _side_clean(m_reg, t_reg):
        m_row_std = float(m_reg.std(axis=1).max(axis=1).mean())
        t_row_std = float(t_reg.std(axis=1).max(axis=1).mean())
        if m_row_std > 20.0 or t_row_std > 20.0:
            return False
        if float(m_reg.std(axis=(0, 1)).max()) > 55.0 or float(t_reg.std(axis=(0, 1)).max()) > 55.0:
            return False
        m_max_ch = float(m_reg.mean(axis=(0, 1)).max())
        t_max_ch = float(t_reg.mean(axis=(0, 1)).max())
        if m_max_ch < 10.0 and t_max_ch < 10.0:
            return False
        if abs(float(m_reg.mean()) - float(t_reg.mean())) > 95.0:
            return False
        return True

    return _side_clean(margin_l, tray_bg_l) or _side_clean(margin_r, tray_bg_r)


def read_board(img):
    """Return 64-bit integer bitboard of the 8x8 grid (palette-agnostic)."""
    mids = np.zeros((64, 3), dtype=np.float32)
    bevel_stds = np.zeros(64, dtype=np.float32)
    for r, ry in enumerate(ROW_Y):
        for c, cx in enumerate(COL_X):
            idx = r * 8 + c
            mids[idx] = img[ry - 15 : ry + 15, cx - 15 : cx + 15].mean(axis=(0, 1))
            bevel_stds[idx] = img[ry - 20 : ry + 42, cx - 30 : cx + 30].std(axis=(0, 1)).sum()

    flat_cands = bevel_stds < 15.0
    if not flat_cands.any():
        flat_cands = bevel_stds < 26.0
    if flat_cands.any():
        empty_rgb = np.median(mids[flat_cands], axis=0)
        board = 0
        for idx in range(64):
            if np.abs(mids[idx] - empty_rgb).sum() > 24.0:
                board |= 1 << idx
        return board

    # Fallback if all 64 cells look occupied
    board = 0
    for idx in range(64):
        if bevel_stds[idx] >= 15.0:
            board |= 1 << idx
    return board


def read_tray(img, validate_shapes=True):
    """Detect remaining pieces in the tray, validating each against canonical shapes."""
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
            if i - s >= 12:
                raw_segs.append((s, i - 1))
            in_s = False
    if in_s and len(col_has) - s >= 12:
        raw_segs.append((s, len(col_has) - 1))

    # Merge segments separated by thin internal seams (<= 18px, covers diagonal blocks too),
    # while keeping distinct tray slots (>= 45px apart) separate
    segs = []
    for x0, x1 in raw_segs:
        if segs and (x0 - segs[-1][1]) <= 18:
            segs[-1] = (segs[-1][0], x1)
        else:
            segs.append((x0, x1))
    segs = [(x0, x1) for x0, x1 in segs if (x1 - x0 + 1) >= 25]

    pieces = []
    for x0, x1 in segs:
        ys = np.where(is_block[:, x0 : x1 + 1].any(axis=1))[0]
        if len(ys) < 25:
            continue
        y0, y1 = int(ys.min()), int(ys.max())
        w = x1 - x0 + 1
        h = y1 - y0 + 1

        ncols = max(1, min(5, round((w - 5) / 59.0)))
        nrows = max(1, min(5, round((h - 12) / 59.0)))

        cx = TRAY_X0 + (x0 + x1) / 2.0
        cy = TRAY_Y0 + (y0 + y1) / 2.0

        cells = []
        for r in range(nrows):
            py = int(round(y0 + (r + 0.48) * h / nrows))
            for c in range(ncols):
                px = int(round(x0 + (c + 0.5) * w / ncols))
                patch = is_block[max(0, py - 12) : py + 12, max(0, px - 12) : px + 12]
                if patch.mean() > 0.35:
                    cells.append((r, c))

        if not cells:
            continue

        min_r = min(r for r, _ in cells)
        min_c = min(c for _, c in cells)
        norm_cells = tuple(sorted((r - min_r, c - min_c) for r, c in cells))

        if validate_shapes and not is_valid_block_shape(norm_cells):
            # Reject entire frame so caller retries after animation settles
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


def apply_move(board, mask):
    """Place mask on board, clear full rows/cols, return (new_board, lines_cleared)."""
    nb = board | mask
    clear_mask = 0
    lines = 0
    for rm in ROW_MASKS:
        if (nb & rm) == rm:
            clear_mask |= rm
            lines += 1
    for cm in COL_MASKS:
        if (nb & cm) == cm:
            clear_mask |= cm
            lines += 1
    if clear_mask:
        nb &= ~clear_mask
    return nb, lines


def _expand_3x3_footprint(top_left_bit):
    """Expand a single 3x3 top-left bit into its full 9-cell bitmask."""
    r0 = top_left_bit | (top_left_bit << 1) | (top_left_bit << 2)
    return r0 | (r0 << 8) | (r0 << 16)


def _expand_1x5_footprint(top_left_bit):
    """Expand a single 1x5 top-left bit into its 5-cell horizontal bitmask."""
    return (
        top_left_bit
        | (top_left_bit << 1)
        | (top_left_bit << 2)
        | (top_left_bit << 3)
        | (top_left_bit << 4)
    )


def _expand_5x1_footprint(top_left_bit):
    """Expand a single 5x1 top-left bit into its 5-cell vertical bitmask."""
    return (
        top_left_bit
        | (top_left_bit << 8)
        | (top_left_bit << 16)
        | (top_left_bit << 24)
        | (top_left_bit << 32)
    )


def has_core_shields(b):
    """O(1) check whether board satisfies the func_death_blcok immunity invariants (3x3, 1x5, 5x1)."""
    empty = (~b) & MASK64
    h2 = empty & (empty >> 1) & COL_BITS_0_6
    h3 = h2 & (empty >> 2) & COL_BITS_0_5
    if (h3 & (h3 >> 8) & (h3 >> 16)) == 0:
        return False
    h5 = h3 & (empty >> 3) & COL_BITS_0_4 & (empty >> 4) & COL_BITS_0_3
    if h5 == 0:
        return False
    v2 = empty & (empty >> 8)
    v3 = v2 & (empty >> 16)
    v5 = v3 & (empty >> 24) & (empty >> 32)
    return v5 != 0


def eval_board(b, combo=0, high_score_regime=False):
    """O(1) bitboard evaluation tailored to libtask.so mechanics:
    - func_death_blcok (PID 24001) immunity via 3x3 + 1x5 + 5x1 disjoint shields
    - LimitHighCombo (PID 12008) defense (avoid minGap >= 5, maintain staggered ready lines)
    - LimitSmallBlock (score >= 2000/3000) defense (1-, 2-, and 3-cell enclosed cavity penalties)
    - Controlled occupancy band (12..26 ammo zone at high combo) vs. All-Clear at low combo
    """
    if b == 0:
        # At low combo, All-Clear bonus is valuable; at high combo, an empty board triggers
        # LimitHighCombo (minGap=8>=5) + smallWeightStrategy (W<370) and breaks combo next turn!
        if combo <= 2:
            return 900.0
        return -180.0 - 35.0 * min(combo, 30)

    cnt = b.bit_count()
    if combo >= 3:
        # Healthy 12..26 "combo ammo" occupancy band
        if cnt < 12:
            score = -9.0 * (12 - cnt)
        elif cnt <= 26:
            score = -1.1 * (cnt - 12)
        else:
            over = cnt - 26
            score = -15.4 - 4.2 * over - 1.15 * (over * over)
    else:
        over = max(0, cnt - 16)
        score = -1.6 * cnt - 0.55 * (over * over)

    empty = (~b) & MASK64

    # O(1) killer-shape fit counts via bitboard shifts
    h2 = empty & (empty >> 1) & COL_BITS_0_6
    h3 = h2 & (empty >> 2) & COL_BITS_0_5
    h4 = h3 & (empty >> 3) & COL_BITS_0_4
    h5 = h4 & (empty >> 4) & COL_BITS_0_3

    v2 = empty & (empty >> 8)
    v3 = v2 & (empty >> 16)
    v4 = v3 & (empty >> 24)
    v5 = v4 & (empty >> 32)

    sq2x2 = h2 & (h2 >> 8)
    r2x3 = h3 & (h3 >> 8)
    r3x2 = sq2x2 & (h2 >> 16)
    sq3x3 = r2x3 & (h3 >> 16)

    fit_3x3 = sq3x3.bit_count()
    fit_1x5 = h5.bit_count()
    fit_5x1 = v5.bit_count()
    fit_1x4 = h4.bit_count()
    fit_4x1 = v4.bit_count()
    fit_2x2 = sq2x2.bit_count()
    fit_2x3 = r2x3.bit_count()
    fit_3x2 = r3x2.bit_count()

    # Primary func_death_blcok (PID 24001) shield: keep 3x3, 1x5, and 5x1 open
    if fit_3x3 == 0:
        score -= 2800.0
    elif fit_3x3 == 1:
        score -= 340.0
    else:
        score += min(fit_3x3, 10) * 20.0

    if fit_1x5 == 0:
        score -= 1400.0
        if fit_1x4 == 0:
            score -= 600.0
    elif fit_1x5 == 1:
        score -= 100.0
    else:
        score += min(fit_1x5, 10) * 11.0

    if fit_5x1 == 0:
        score -= 1400.0
        if fit_4x1 == 0:
            score -= 600.0
    elif fit_5x1 == 1:
        score -= 100.0
    else:
        score += min(fit_5x1, 10) * 11.0

    # Penalize overlapping single-pocket shields (a single piece could destroy both)
    if fit_3x3 == 1 and (fit_1x5 == 1 or fit_5x1 == 1):
        fp3 = _expand_3x3_footprint(sq3x3)
        if fit_1x5 == 1 and (fp3 & _expand_1x5_footprint(h5)):
            score -= 180.0
        if fit_5x1 == 1 and (fp3 & _expand_5x1_footprint(v5)):
            score -= 180.0

    if fit_2x2 == 0:
        score -= 1500.0
    else:
        score += min(fit_2x2, 12) * 6.0

    if fit_2x3 == 0:
        score -= 500.0
    if fit_3x2 == 0:
        score -= 500.0

    # 4 Big 3x3 L-shapes (IDs 12, 21, 23, 24) in O(1)
    h3_bot = h3 >> 16
    v3_right = v3 >> 2
    l_fits = (
        (1 if (v3 & h3_bot) else 0)
        + (1 if (v3_right & h3_bot) else 0)
        + (1 if (h3 & v3) else 0)
        + (1 if (h3 & v3_right) else 0)
    )
    score += l_fits * 45.0
    if l_fits < 4:
        score -= (4 - l_fits) * 180.0

    # Smoothness / low fragmentation (internal + board-border edge transitions, aligned with getEdgeGameNum)
    h_trans = ((b ^ (b >> 1)) & NOT_COL7).bit_count()
    v_trans = (b ^ (b >> 8)).bit_count()
    score -= 4.8 * (h_trans + v_trans)

    # Orthogonal empty-neighbor bitmasks for exact 1-, 2-, and 3-cell enclosed cavity detection
    # Bit i = r*8 + c:
    #   i+8 is (r+1, c) [down], i-8 is (r-1, c) [up],
    #   i+1 is (r, c+1) [right], i-1 is (r, c-1) [left]
    nbr_down = empty >> 8
    nbr_up = (empty << 8) & MASK64
    nbr_right = (empty >> 1) & NOT_COL7
    nbr_left = (empty << 1) & NOT_COL0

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
    three_or_more = (
        (nbr_up & nbr_down & nbr_left)
        | (nbr_up & nbr_down & nbr_right)
        | (nbr_up & nbr_left & nbr_right)
        | (nbr_down & nbr_left & nbr_right)
    )
    dead_ends = empty & any_nbr & ~two_or_more

    # Exact 2-cell enclosed pockets (unfillable after LimitSmallBlock removes 1x2/2x1!)
    only_r = empty & nbr_right & ~(nbr_up | nbr_down | nbr_left)
    only_l = empty & nbr_left & ~(nbr_up | nbr_down | nbr_right)
    iso2_h = (only_r & (only_l >> 1) & COL_BITS_0_6).bit_count()

    only_d = empty & nbr_down & ~(nbr_up | nbr_left | nbr_right)
    only_u = empty & nbr_up & ~(nbr_down | nbr_left | nbr_right)
    iso2_v = (only_d & (only_u >> 8)).bit_count()
    iso2_cnt = iso2_h + iso2_v

    # Exact 3-cell enclosed pockets (1x3, 3x1, and all 4 small-L cavities — unfillable after LimitSmallBlock!)
    # Every 3-cell orthogonal cavity has a unique degree-2 center whose neighbors are both degree-1 dead ends.
    non_dead_empty = empty & ~dead_ends
    has_non_dead_nbr = (
        (non_dead_empty >> 8)
        | ((non_dead_empty << 8) & MASK64)
        | ((non_dead_empty >> 1) & NOT_COL7)
        | ((non_dead_empty << 1) & NOT_COL0)
    )
    deg2 = empty & two_or_more & ~three_or_more
    iso3_cnt = (deg2 & ~has_non_dead_nbr).bit_count()

    hole_mult = 1.45 if (high_score_regime or combo >= 5) else 1.0
    score -= (75.0 * hole_mult) * iso0.bit_count()
    score -= (55.0 * hole_mult) * iso2_cnt
    score -= (42.0 * hole_mult) * iso3_cnt
    score -= 18.0 * dead_ends.bit_count()

    # Keep central 4x4 open
    score += 4.5 * (empty & CENTER_4X4).bit_count()

    # Row & column gap analysis via O(1) 256-entry lookup table:
    # 1) Defend against selectBlockLimitHighCombo (PID 12008: triggers when minGap >= 5)
    # 2) Reward 1..3 staggered ready-to-clear lines with contiguous fillable gaps
    min_row_gap = 9
    min_col_gap = 9
    ready_lines = 0
    ready_bonus = 0.0
    board_safe = fit_3x3 >= 1 and fit_1x5 >= 1 and fit_5x1 >= 1

    for r in range(8):
        filled, min_r, _, single_gap = LINE_LUT[(b >> (r * 8)) & 0xFF]
        if 0 < min_r < min_row_gap:
            min_row_gap = min_r
        if board_safe and single_gap:
            if filled == 7:
                ready_lines += 1
                ready_bonus += 52.0 if combo >= 2 else 22.0
            elif filled == 6:
                ready_lines += 1
                ready_bonus += 36.0 if combo >= 2 else 14.0
            elif filled == 5 and combo >= 3:
                ready_bonus += 16.0

    for col_byte in _extract_col_bytes(b):
        filled, min_c, _, single_gap = LINE_LUT[col_byte]
        if 0 < min_c < min_col_gap:
            min_col_gap = min_c
        if board_safe and single_gap:
            if filled == 7:
                ready_lines += 1
                ready_bonus += 52.0 if combo >= 2 else 22.0
            elif filled == 6:
                ready_lines += 1
                ready_bonus += 36.0 if combo >= 2 else 14.0
            elif filled == 5 and combo >= 3:
                ready_bonus += 16.0

    # Cap ready-line bonus so the bot keeps 1..3 staggered lines instead of overfilling everything
    if ready_lines > 3:
        ready_bonus *= 3.0 / ready_lines
    score += ready_bonus

    # Penalty if board satisfies selectBlockLimitHighCombo's minGap >= 5 trigger while combo is active
    if combo >= 3 and min_row_gap >= 5 and min_col_gap >= 5:
        score -= 150.0

    return score


def advance_combo_state(cur_combo, cur_msc, lines_cleared):
    """Advance (combo, moves_since_clear) across a single piece placement."""
    if lines_cleared > 0:
        next_combo = (cur_combo + 1) if (cur_combo > 0 and cur_msc < 3) else 1
        return next_combo, 0
    next_msc = cur_msc + 1
    if next_msc >= 3:
        return 0, next_msc
    return cur_combo, next_msc


def move_immediate_reward(lines, board_after, new_combo, start_combo):
    """Reward for clearing lines (scales super-linearly with multi-clear & active combo)."""
    if lines == 0:
        return 0.0
    combo_scale = 1.0 + 0.14 * min(new_combo, 40)
    # Super-linear multi-clear reward favors consolidating into 2-4+ line clears (higher score + faster!)
    pts = (115.0 * lines + 135.0 * (lines * (lines - 1) / 2.0)) * combo_scale
    if board_after == 0 and start_combo <= 2:
        pts += 500.0
    return pts


def round_terminal_combo_reward(start_combo, final_combo, final_msc, clear_steps):
    """Evaluate combo continuity, end-of-round clear timing (buffer), and animation consolidation."""
    bonus = 0.0
    if start_combo > 0 and final_combo == 0:
        # Breaking a high combo is catastrophic for score-per-minute (O(T^2) loss)
        bonus -= 450.0 + 65.0 * min(start_combo, 50)
    elif final_combo > start_combo:
        bonus += 300.0 + 32.0 * min(final_combo, 40)

    # Prefer clearing later in the 3-piece round (final_msc == 0 gives a full 3-move buffer
    # against StopRefreshScore on the next tray!)
    if final_combo > 0:
        buffer_left = max(0, 2 - final_msc)
        bonus += buffer_left * (35.0 + 6.0 * min(final_combo, 40))

    # Mild penalty for splitting clears across multiple separate animations in the same round
    if clear_steps > 1:
        bonus -= 35.0 * (clear_steps - 1)
    return bonus


def solve_round(
    board,
    pieces,
    combo=0,
    moves_since_clear=0,
    high_score_regime=False,
    exhaustive=False,
    beam_tier=0,
):
    """Find best sequence of placements for all pieces currently in tray.

    beam_tier: 0 = fast default beam, 1 = wide InstinctHard/combo rescue, 2 (or exhaustive=True) = full.
    Returns (best_plan, final_combo, final_msc) where each plan step is
    (piece_idx, r0, c0, lines_cleared, board_after).
    """
    n = len(pieces)
    placements_by_idx = [make_shape_placements(p["cells"])[3] for p in pieces]
    shape_keys = [p["cells"] for p in pieces]

    # Deduplicate permutations of identical shapes (2x..6x speedup on duplicate pieces)
    unique_perms = []
    seen_perm_keys = set()
    for perm in permutations(range(n)):
        pk = tuple(shape_keys[i] for i in perm)
        if pk not in seen_perm_keys:
            seen_perm_keys.add(pk)
            unique_perms.append(perm)

    best_score = -1e18
    best_plan = None
    best_final_combo = 0
    best_final_msc = moves_since_clear

    if exhaustive or beam_tier >= 2:
        k1_top, k1_clr, k2_top, k2_clr = 999, 0, 999, 0
    elif beam_tier == 1:
        k1_top, k1_clr, k2_top, k2_clr = 36, 10, 20, 8
    else:
        k1_top, k1_clr, k2_top, k2_clr = 18, 6, 12, 4

    # Lossless transposition table across permutations (e.g., (A,B,C) vs (B,A,C) reaching same b2)
    best_ply2_seen = {}

    def search_perm(perm):
        nonlocal best_score, best_plan, best_final_combo, best_final_msc

        if n == 1:
            idx0 = perm[0]
            for r0, c0, m0 in placements_by_idx[idx0]:
                if (board & m0) != 0:
                    continue
                b1, l1 = apply_move(board, m0)
                c1, msc1 = advance_combo_state(combo, moves_since_clear, l1)
                val = (
                    move_immediate_reward(l1, b1, c1, combo)
                    + round_terminal_combo_reward(combo, c1, msc1, 1 if l1 > 0 else 0)
                    + eval_board(b1, c1, high_score_regime)
                )
                if val > best_score:
                    best_score = val
                    best_plan = [(idx0, r0, c0, l1, b1)]
                    best_final_combo = c1
                    best_final_msc = msc1
            return

        if n == 2:
            idx0, idx1 = perm
            cands1 = []
            for r0, c0, m0 in placements_by_idx[idx0]:
                if (board & m0) == 0:
                    b1, l1 = apply_move(board, m0)
                    c1, msc1 = advance_combo_state(combo, moves_since_clear, l1)
                    rew1 = move_immediate_reward(l1, b1, c1, combo)
                    s1 = rew1 + eval_board(b1, c1, high_score_regime)
                    cands1.append((s1, rew1, r0, c0, l1, b1, c1, msc1))
            if not cands1:
                return
            cands1.sort(key=lambda x: x[0], reverse=True)
            kept1 = cands1[:k1_top]
            if k1_clr > 0:
                seen1 = {(c[2], c[3]) for c in kept1}
                kept1.extend([c for c in cands1 if c[4] > 0 and (c[2], c[3]) not in seen1][:k1_clr])

            for _, rew1, r0, c0, l1, b1, c1, msc1 in kept1:
                cs1 = 1 if l1 > 0 else 0
                for r1, c1_col, m1 in placements_by_idx[idx1]:
                    if (b1 & m1) != 0:
                        continue
                    b2, l2 = apply_move(b1, m1)
                    c2, msc2 = advance_combo_state(c1, msc1, l2)
                    val = (
                        rew1
                        + move_immediate_reward(l2, b2, c2, combo)
                        + round_terminal_combo_reward(combo, c2, msc2, cs1 + (1 if l2 > 0 else 0))
                        + eval_board(b2, c2, high_score_regime)
                    )
                    if val > best_score:
                        best_score = val
                        best_plan = [(idx0, r0, c0, l1, b1), (idx1, r1, c1_col, l2, b2)]
                        best_final_combo = c2
                        best_final_msc = msc2
            return

        # n == 3
        idx0, idx1, idx2 = perm
        cands1 = []
        for r0, c0, m0 in placements_by_idx[idx0]:
            if (board & m0) == 0:
                b1, l1 = apply_move(board, m0)
                c1, msc1 = advance_combo_state(combo, moves_since_clear, l1)
                rew1 = move_immediate_reward(l1, b1, c1, combo)
                s1 = rew1 + eval_board(b1, c1, high_score_regime)
                cands1.append((s1, rew1, r0, c0, l1, b1, c1, msc1))
        if not cands1:
            return
        cands1.sort(key=lambda x: x[0], reverse=True)

        kept1 = cands1[:k1_top]
        if k1_clr > 0:
            seen1 = {(c[2], c[3]) for c in kept1}
            kept1.extend([c for c in cands1 if c[4] > 0 and (c[2], c[3]) not in seen1][:k1_clr])

        for _, rew1, r0, c0, l1, b1, c1, msc1 in kept1:
            cs1 = 1 if l1 > 0 else 0
            cands2 = []
            for r1, c1_col, m1 in placements_by_idx[idx1]:
                if (b1 & m1) == 0:
                    b2, l2 = apply_move(b1, m1)
                    c2, msc2 = advance_combo_state(c1, msc1, l2)
                    rew12 = rew1 + move_immediate_reward(l2, b2, c2, combo)
                    s2 = rew12 + eval_board(b2, c2, high_score_regime)
                    cands2.append((s2, rew12, r1, c1_col, l2, b2, c2, msc2))
            if not cands2:
                continue
            cands2.sort(key=lambda x: x[0], reverse=True)
            kept2 = cands2[:k2_top]
            if k2_clr > 0:
                seen2 = {(c[2], c[3]) for c in kept2}
                kept2.extend([c for c in cands2 if c[4] > 0 and (c[2], c[3]) not in seen2][:k2_clr])

            for _, rew12, r1, c1_col, l2, b2, c2, msc2 in kept2:
                cs12 = cs1 + (1 if l2 > 0 else 0)
                tt_key = (idx2, b2, c2, msc2, cs12)
                prev_best_rew = best_ply2_seen.get(tt_key)
                if prev_best_rew is not None and rew12 <= prev_best_rew:
                    continue
                best_ply2_seen[tt_key] = rew12

                for r2, c2_col, m2 in placements_by_idx[idx2]:
                    if (b2 & m2) != 0:
                        continue
                    b3, l3 = apply_move(b2, m2)
                    c3, msc3 = advance_combo_state(c2, msc2, l3)
                    val = (
                        rew12
                        + move_immediate_reward(l3, b3, c3, combo)
                        + round_terminal_combo_reward(combo, c3, msc3, cs12 + (1 if l3 > 0 else 0))
                        + eval_board(b3, c3, high_score_regime)
                    )
                    if val > best_score:
                        best_score = val
                        best_plan = [
                            (idx0, r0, c0, l1, b1),
                            (idx1, r1, c1_col, l2, b2),
                            (idx2, r2, c2_col, l3, b3),
                        ]
                        best_final_combo = c3
                        best_final_msc = msc3

    for perm in unique_perms:
        search_perm(perm)

    # Tiered auto-retry to defeat InstinctHard (PID 18001/18002) without stalling on open boards:
    # - If NO surviving plan was found -> full exhaustive search (tier 2)
    # - If pruned plan broke an active combo or lost core func_death_blcok shields -> wide rescue (tier 1)
    if not exhaustive and n >= 2:
        if best_plan is None and beam_tier < 2:
            return solve_round(
                board,
                pieces,
                combo=combo,
                moves_since_clear=moves_since_clear,
                high_score_regime=high_score_regime,
                exhaustive=True,
                beam_tier=2,
            )
        if beam_tier == 0 and best_plan is not None:
            broke_combo = combo >= 2 and best_final_combo == 0
            lost_shields = not has_core_shields(best_plan[-1][4])
            if broke_combo or lost_shields:
                ex_plan, ex_c, ex_msc = solve_round(
                    board,
                    pieces,
                    combo=combo,
                    moves_since_clear=moves_since_clear,
                    high_score_regime=high_score_regime,
                    exhaustive=False,
                    beam_tier=1,
                )
                if ex_plan is not None and len(ex_plan) >= len(best_plan):
                    return ex_plan, ex_c, ex_msc

    if best_plan is not None:
        return best_plan, best_final_combo, best_final_msc

    # Highest-scoring partial fallback (2 out of 3, then 1 out of n) before Game Over
    if n == 3:
        best_p2 = None
        best_s2 = -1e18
        best_c2, best_m2 = 0, moves_since_clear
        for i, j in permutations(range(3), 2):
            for r0, c0, m0 in placements_by_idx[i]:
                if (board & m0) != 0:
                    continue
                b1, l1 = apply_move(board, m0)
                c1, msc1 = advance_combo_state(combo, moves_since_clear, l1)
                rew1 = move_immediate_reward(l1, b1, c1, combo) + pieces[i]["ncells"]
                for r1, c1_col, m1 in placements_by_idx[j]:
                    if (b1 & m1) != 0:
                        continue
                    b2, l2 = apply_move(b1, m1)
                    c2, msc2 = advance_combo_state(c1, msc1, l2)
                    s2 = rew1 + move_immediate_reward(l2, b2, c2, combo) + pieces[j]["ncells"]
                    if s2 > best_s2:
                        best_s2 = s2
                        best_p2 = [(i, r0, c0, l1, b1), (j, r1, c1_col, l2, b2)]
                        best_c2, best_m2 = c2, msc2
        if best_p2 is not None:
            return best_p2, best_c2, best_m2

    best_p1 = None
    best_s1 = -1e18
    best_c1, best_m1 = 0, moves_since_clear
    for idx0 in range(n):
        for r0, c0, m0 in placements_by_idx[idx0]:
            if (board & m0) != 0:
                continue
            b1, l1 = apply_move(board, m0)
            c1, msc1 = advance_combo_state(combo, moves_since_clear, l1)
            s1 = move_immediate_reward(l1, b1, c1, combo) + pieces[idx0]["ncells"]
            if s1 > best_s1:
                best_s1 = s1
                best_p1 = [(idx0, r0, c0, l1, b1)]
                best_c1, best_m1 = c1, msc1
    if best_p1 is not None:
        return best_p1, best_c1, best_m1

    return [], 0, moves_since_clear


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


def execute_plan(session, pieces, plan):
    """Execute all moves in plan via a single batched command in the persistent rish session."""
    cmds = []
    for step_i, (p_idx, r0, c0, lines, _) in enumerate(plan):
        sx, sy, fx, fy = compute_drag_coords(pieces[p_idx], r0, c0)
        mx = int(round((sx + fx) / 2))
        my = int(round((sy + fy) / 2))
        cmds.append(
            f"input touchscreen motionevent DOWN {sx} {sy} && sleep {DRAG_DOWN_SLEEP} && "
            f"input touchscreen motionevent MOVE {mx} {my} && sleep {DRAG_MID_SLEEP} && "
            f"input touchscreen motionevent MOVE {fx} {fy} && sleep {DRAG_END_SLEEP} && "
            f"input touchscreen motionevent UP {fx} {fy}"
        )
        if step_i < len(plan) - 1:
            cmds.append(f"sleep {INTER_MOVE_CLEAR_SLEEP if lines > 0 else INTER_MOVE_PLAIN_SLEEP}")
        else:
            cmds.append(f"sleep {POST_ROUND_CLEAR_SLEEP if lines > 0 else POST_ROUND_PLAIN_SLEEP}")

    session.run(" && ".join(cmds), timeout=25.0)


def estimate_step_points(ncells, lines, new_combo, board_after):
    """Estimate Classic-mode points earned by a single placement (including multi-clear & All-Clear)."""
    pts = ncells
    if lines > 0:
        # Multi-clear table (1->10, 2->20, 3->60, 4->120, 5->200, 6->300) scaled by combo
        multi_base = 10 if lines == 1 else (10 * lines * (lines - 1))
        pts += multi_base * max(1, new_combo)
        if board_after == 0:
            pts += 300
    return pts


def save_image(img, filename):
    """Safely save debug screenshot into SAVE_DIR."""
    os.makedirs(SAVE_DIR, exist_ok=True)
    Image.fromarray(img).save(os.path.join(SAVE_DIR, filename))


def main():
    max_rounds = int(sys.argv[1]) if len(sys.argv) > 1 else 2000
    est_score = 0
    combo = 0
    moves_since_clear = 0
    rounds_done = 0
    expected_board = None

    session = RishSession()
    try:
        for round_i in range(max_rounds):
            img = None
            pieces = []
            for retry in range(6):
                img = session.capture()
                if not is_board_visible(img):
                    save_image(img, "stopped_screen.png")
                    print(
                        f"STOPPED at round {round_i}: board/tray not visible (Game Over / popup / ad). "
                        f"Saved stopped_screen.png",
                        flush=True,
                    )
                    return
                pieces = read_tray(img, validate_shapes=True)
                if 1 <= len(pieces) <= 3:
                    break
                pieces = []
                time.sleep(0.35)

            if not pieces:
                save_image(img, "stopped_screen.png")
                print(f"STOPPED at round {round_i}: valid tray pieces not found.", flush=True)
                return

            board = read_board(img)
            if expected_board is not None and board != expected_board:
                # Re-capture once after a short delay in case a clear animation was still finishing
                time.sleep(0.35)
                img2 = session.capture()
                if is_board_visible(img2):
                    pieces2 = read_tray(img2, validate_shapes=True)
                    board2 = read_board(img2)
                    if 1 <= len(pieces2) <= 3:
                        img, pieces, board = img2, pieces2, board2
                if board != expected_board:
                    print(
                        f"  [SYNC WARN R{round_i:03d}] actual occ={board.bit_count()} "
                        f"!= expected occ={expected_board.bit_count()} (tray={len(pieces)})",
                        flush=True,
                    )
                    # Conservative combo sync: if a full fresh tray arrived despite board mismatch,
                    # assume previous clear state may have drifted only if we didn't clear.
                    if len(pieces) == 3 and moves_since_clear >= 3:
                        combo = 0

            high_score_regime = est_score >= 1800 or rounds_done >= 15
            t0 = time.perf_counter()
            plan, next_combo, next_msc = solve_round(
                board,
                pieces,
                combo=combo,
                moves_since_clear=moves_since_clear,
                high_score_regime=high_score_regime,
            )
            dt = time.perf_counter() - t0

            if not plan:
                save_image(img, "gameover_screen.png")
                print(
                    f"GAME OVER at round {round_i}: no valid moves! est_score={est_score}",
                    flush=True,
                )
                return

            # Compute per-step estimated score using exact sliding combo progression
            sim_c, sim_msc = combo, moves_since_clear
            round_pts = 0
            round_lines = 0
            for p_idx, _, _, lines, b_after in plan:
                sim_c, sim_msc = advance_combo_state(sim_c, sim_msc, lines)
                round_pts += estimate_step_points(pieces[p_idx]["ncells"], lines, sim_c, b_after)
                round_lines += lines

            combo = next_combo
            moves_since_clear = next_msc
            est_score += round_pts

            desc = ", ".join(
                f"slot{step[0]}({pieces[step[0]]['h']}x{pieces[step[0]]['w']})->({step[1]},{step[2]})[L={step[3]}]"
                for step in plan
            )
            print(
                f"R{round_i:03d} | occ={board.bit_count():2d}->{plan[-1][4].bit_count():2d} | "
                f"solve={dt * 1000:.1f}ms | lines={round_lines} combo={combo} msc={moves_since_clear} "
                f"est={est_score} | {desc}",
                flush=True,
            )

            expected_board = plan[-1][4]
            execute_plan(session, pieces, plan)
            rounds_done += 1

            if rounds_done % 10 == 0:
                save_image(img, "latest_screen.png")

        img = session.capture()
        save_image(img, "latest_screen.png")
        print(
            f"Finished {rounds_done} rounds. Final board occ={read_board(img).bit_count()}, est_score={est_score}",
            flush=True,
        )
    finally:
        session.close()


if __name__ == "__main__":
    main()
