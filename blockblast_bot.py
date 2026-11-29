#!/usr/bin/env python3
"""Grandmaster Block Blast bot via Shizuku (rish) — v2 survivability + combo farming."""

import math
import subprocess
import sys
import time
from itertools import permutations
from PIL import Image
import numpy as np

# Board geometry (3200x2136 tablet display, Block Blast centered)
COL_X = [1136, 1269, 1401, 1534, 1666, 1799, 1931, 2064]
ROW_Y = [460, 592, 724, 857, 990, 1122, 1255, 1376]

EMPTY_CELL_RGB = np.array([83.0, 85.0, 152.0])

# Tray detection region
TRAY_Y0, TRAY_Y1 = 1580, 1930
TRAY_X0, TRAY_X1 = 1040, 2180
TRAY_BG_X0, TRAY_BG_X1 = 800, 860

# Drag calibration:
# piece_cx = sx + 1.5 * (fx - sx)
# piece_cy = sy + 1.5 * (fy - sy) - 302.5
DRAG_SCALE = 1.5
DRAG_LIFT_Y = 302.5

# Bitboard masks
ROW_MASKS = [0xFF << (r * 8) for r in range(8)]
COL_MASKS = [sum(1 << (r * 8 + c) for r in range(8)) for c in range(8)]
NOT_COL0 = ~COL_MASKS[0] & 0xFFFFFFFFFFFFFFFF
NOT_COL7 = ~COL_MASKS[7] & 0xFFFFFFFFFFFFFFFF
CENTER_4X4 = sum(1 << (r * 8 + c) for r in range(2, 6) for c in range(2, 6))

CAP_PATH = "/data/local/tmp/bb.png"
SAVE_DIR = "/data/user/0/com.agy/files/.gemini/antigravity-app/brain/ce5c492d-4eea-4c0f-988f-ac79efa92058/scratch"


def make_shape_placements(cells):
    """Precompute (r, c, bitmask) for all valid positions of a shape."""
    h = max(r for r, _ in cells) + 1
    w = max(c for _, c in cells) + 1
    base = 0
    for r, c in cells:
        base |= 1 << (r * 8 + c)
    out = []
    for r0 in range(9 - h):
        for c0 in range(9 - w):
            out.append((r0, c0, base << (r0 * 8 + c0)))
    return h, w, len(cells), out


# Precompute killer-shape masks for survivability evaluation
KILLER_3X3 = make_shape_placements([(r, c) for r in range(3) for c in range(3)])[3]
KILLER_1X5 = make_shape_placements([(0, c) for c in range(5)])[3]
KILLER_5X1 = make_shape_placements([(r, 0) for r in range(5)])[3]
KILLER_2X2 = make_shape_placements([(r, c) for r in range(2) for c in range(2)])[3]
KILLER_2X3 = make_shape_placements([(r, c) for r in range(2) for c in range(3)])[3]
KILLER_3X2 = make_shape_placements([(r, c) for r in range(3) for c in range(2)])[3]
KILLER_L_LIST = [
    make_shape_placements([(0, 0), (1, 0), (2, 0), (2, 1), (2, 2)])[3],
    make_shape_placements([(0, 2), (1, 2), (2, 0), (2, 1), (2, 2)])[3],
    make_shape_placements([(0, 0), (0, 1), (0, 2), (1, 0), (2, 0)])[3],
    make_shape_placements([(0, 0), (0, 1), (0, 2), (1, 2), (2, 2)])[3],
]


def rish_capture():
    """Capture screen via rish screencap and return RGB numpy array."""
    last_err = None
    for attempt in range(6):
        res = subprocess.run(
            ["rish", "-c", f"screencap -p {CAP_PATH}"],
            stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            timeout=18,
        )
        if res.returncode == 0:
            im = Image.open(CAP_PATH)
            im.load()
            return np.array(im.convert("RGB"))
        last_err = res.stderr.decode(errors="ignore").strip()
        time.sleep(0.8 + 0.4 * attempt)
    raise RuntimeError(f"screencap failed: {last_err}")


def rish_cmd(cmd_str):
    """Run shell command via rish."""
    last_err = None
    for attempt in range(6):
        res = subprocess.run(
            ["rish", "-c", cmd_str],
            stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            timeout=25,
        )
        if res.returncode == 0:
            return
        last_err = res.stderr.decode(errors="ignore").strip()
        time.sleep(0.8 + 0.4 * attempt)
    raise RuntimeError(f"rish failed: {last_err}")


def is_board_visible(img):
    """Verify board and tray backgrounds are visible across any color theme."""
    margin_l = img[600:1200, 820:920]
    margin_r = img[600:1200, 2220:2320]
    tray_bg = img[1700:1820, 800:900]
    for reg in (margin_l, margin_r, tray_bg):
        if reg.std(axis=(0, 1)).max() > 18.0:
            return False
        if reg.mean() < 110.0:
            return False
    # In normal gameplay, left margin and tray margin share the same background theme
    if abs(float(margin_l.mean()) - float(tray_bg.mean())) > 45.0:
        return False
    return True


def read_board(img):
    """Return 64-bit integer bitboard of the 8x8 grid (theme-agnostic)."""
    mids = np.zeros((64, 3), dtype=np.float32)
    bevel_stds = np.zeros(64, dtype=np.float32)
    for r, ry in enumerate(ROW_Y):
        for c, cx in enumerate(COL_X):
            idx = r * 8 + c
            mids[idx] = img[ry - 15 : ry + 15, cx - 15 : cx + 15].mean(axis=(0, 1))
            bevel_stds[idx] = img[ry - 20 : ry + 42, cx - 30 : cx + 30].std(axis=(0, 1)).sum()

    flat_cands = bevel_stds < 15.0
    if flat_cands.any():
        empty_rgb = np.median(mids[flat_cands], axis=0)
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


def read_tray(img):
    """Detect remaining pieces in the tray."""
    sub = img[TRAY_Y0:TRAY_Y1, TRAY_X0:TRAY_X1].astype(np.float32)
    bg = img[TRAY_Y0:TRAY_Y1, TRAY_BG_X0:TRAY_BG_X1].mean(axis=1, keepdims=True).astype(np.float32)
    diff = np.abs(sub - bg).sum(axis=2)

    ratio = sub / np.maximum(bg, 1.0)
    is_shadow = (sub < bg).all(axis=2) & ((ratio.max(axis=2) - ratio.min(axis=2)) < 0.14)
    is_block = (diff > 65.0) & (~is_shadow)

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

    # Merge segments separated by thin internal block seams (<= 15px), while keeping distinct tray slots (>= 45px apart) separate
    segs = []
    for x0, x1 in raw_segs:
        if segs and (x0 - segs[-1][1]) <= 15:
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

        if cells:
            min_r = min(r for r, _ in cells)
            min_c = min(c for _, c in cells)
            cells = [(r - min_r, c - min_c) for r, c in cells]
            pieces.append(
                {
                    "cx": cx,
                    "cy": cy,
                    "h": max(r for r, _ in cells) + 1,
                    "w": max(c for _, c in cells) + 1,
                    "cells": cells,
                    "ncells": len(cells),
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


def eval_board(b):
    """Grandmaster board evaluation prioritizing unkillable open regions + combo setup."""
    if b == 0:
        return 900.0

    cnt = b.bit_count()
    # Gentle preference for keeping occupancy in healthy 10..28 range, strong penalty above 32
    score = -2.5 * cnt - 0.65 * (cnt * cnt)

    # Hard survivability checks for all killer shapes
    fit_3x3 = sum(1 for _, _, m in KILLER_3X3 if (b & m) == 0)
    fit_1x5 = sum(1 for _, _, m in KILLER_1X5 if (b & m) == 0)
    fit_5x1 = sum(1 for _, _, m in KILLER_5X1 if (b & m) == 0)
    fit_2x2 = sum(1 for _, _, m in KILLER_2X2 if (b & m) == 0)
    fit_2x3 = sum(1 for _, _, m in KILLER_2X3 if (b & m) == 0)
    fit_3x2 = sum(1 for _, _, m in KILLER_3X2 if (b & m) == 0)

    if fit_3x3 == 0:
        score -= 2500.0
    elif fit_3x3 == 1:
        score -= 120.0
    else:
        score += min(fit_3x3, 10) * 18.0

    if fit_1x5 == 0:
        score -= 1200.0
    else:
        score += min(fit_1x5, 10) * 10.0

    if fit_5x1 == 0:
        score -= 1200.0
    else:
        score += min(fit_5x1, 10) * 10.0

    if fit_2x2 == 0:
        score -= 1500.0
    else:
        score += min(fit_2x2, 12) * 6.0

    if fit_2x3 == 0:
        score -= 500.0
    if fit_3x2 == 0:
        score -= 500.0

    l_fits = 0
    for l_masks in KILLER_L_LIST:
        if any((b & m) == 0 for _, _, m in l_masks):
            l_fits += 1
    score += l_fits * 45.0
    if l_fits < 4:
        score -= (4 - l_fits) * 180.0

    # Smoothness / low fragmentation
    h_trans = ((b ^ (b >> 1)) & NOT_COL7).bit_count()
    v_trans = (b ^ (b >> 8)).bit_count()
    score -= 4.8 * (h_trans + v_trans)

    # Isolated empty cells & dead-end holes
    empty = (~b) & 0xFFFFFFFFFFFFFFFF
    up = empty >> 8
    down = (empty << 8) & 0xFFFFFFFFFFFFFFFF
    left = (empty >> 1) & NOT_COL7
    right = (empty << 1) & NOT_COL0

    iso0 = empty & ~(up | down | left | right)
    score -= 60.0 * iso0.bit_count()

    two_or_more = (
        (up & down) | (up & left) | (up & right) | (down & left) | (down & right) | (left & right)
    )
    dead_ends = empty & ~two_or_more & ~iso0
    score -= 18.0 * dead_ends.bit_count()

    # Keep central 4x4 open
    score += 4.5 * (empty & CENTER_4X4).bit_count()

    # Combo farming setup: reward 1-2 nearly complete lines when board is safe
    if fit_3x3 >= 2 and fit_1x5 >= 1 and fit_5x1 >= 1:
        for rm in ROW_MASKS:
            rc = (b & rm).bit_count()
            if rc == 7:
                score += 16.0
            elif rc == 6:
                score += 7.0
        for cm in COL_MASKS:
            cc = (b & cm).bit_count()
            if cc == 7:
                score += 16.0
            elif cc == 6:
                score += 7.0

    return score


def move_immediate_reward(lines, board_after):
    """Reward for clearing lines (encourages multi-line clears & combo retention)."""
    if lines == 0:
        return 0.0
    pts = 115.0 * lines + 110.0 * (lines * (lines - 1) / 2.0)
    if board_after == 0:
        pts += 500.0
    return pts


def solve_round(board, pieces, exhaustive=False):
    """Find best sequence of placements for all pieces currently in tray."""
    n = len(pieces)
    placements_by_idx = [make_shape_placements(p["cells"])[3] for p in pieces]

    best_score = -1e18
    best_plan = None

    k1_top = 999 if exhaustive else 16
    k1_clr = 0 if exhaustive else 4
    k2_top = 999 if exhaustive else 10
    k2_clr = 0 if exhaustive else 3

    def search_perm(perm):
        nonlocal best_score, best_plan
        if n == 1:
            idx0 = perm[0]
            for r0, c0, m0 in placements_by_idx[idx0]:
                if (board & m0) != 0:
                    continue
                b1, l1 = apply_move(board, m0)
                val = move_immediate_reward(l1, b1) + (320.0 if l1 > 0 else 0.0) + eval_board(b1)
                if val > best_score:
                    best_score = val
                    best_plan = [(idx0, r0, c0, l1, b1)]
            return

        if n == 2:
            idx0, idx1 = perm
            cands1 = []
            for r0, c0, m0 in placements_by_idx[idx0]:
                if (board & m0) == 0:
                    b1, l1 = apply_move(board, m0)
                    r1_score = move_immediate_reward(l1, b1) + eval_board(b1)
                    cands1.append((r1_score, r0, c0, l1, b1))
            cands1.sort(key=lambda x: x[0], reverse=True)
            for _, r0, c0, l1, b1 in cands1[:k1_top]:
                rew1 = move_immediate_reward(l1, b1)
                for r1, c1, m1 in placements_by_idx[idx1]:
                    if (b1 & m1) != 0:
                        continue
                    b2, l2 = apply_move(b1, m1)
                    combo_bonus = 320.0 if (l1 + l2) > 0 else 0.0
                    val = rew1 + move_immediate_reward(l2, b2) + combo_bonus + eval_board(b2)
                    if val > best_score:
                        best_score = val
                        best_plan = [(idx0, r0, c0, l1, b1), (idx1, r1, c1, l2, b2)]
            return

        # n == 3
        idx0, idx1, idx2 = perm
        cands1 = []
        for r0, c0, m0 in placements_by_idx[idx0]:
            if (board & m0) == 0:
                b1, l1 = apply_move(board, m0)
                s1 = move_immediate_reward(l1, b1) + eval_board(b1)
                cands1.append((s1, r0, c0, l1, b1))
        if not cands1:
            return
        cands1.sort(key=lambda x: x[0], reverse=True)

        kept1 = cands1[:k1_top]
        if k1_clr > 0:
            seen1 = {(c[1], c[2]) for c in kept1}
            kept1.extend([c for c in cands1 if c[3] > 0 and (c[1], c[2]) not in seen1][:k1_clr])

        for _, r0, c0, l1, b1 in kept1:
            rew1 = move_immediate_reward(l1, b1)
            cands2 = []
            for r1, c1, m1 in placements_by_idx[idx1]:
                if (b1 & m1) == 0:
                    b2, l2 = apply_move(b1, m1)
                    s2 = rew1 + move_immediate_reward(l2, b2) + eval_board(b2)
                    cands2.append((s2, r1, c1, l2, b2))
            if not cands2:
                continue
            cands2.sort(key=lambda x: x[0], reverse=True)
            kept2 = cands2[:k2_top]
            if k2_clr > 0:
                seen2 = {(c[1], c[2]) for c in kept2}
                kept2.extend([c for c in cands2 if c[3] > 0 and (c[1], c[2]) not in seen2][:k2_clr])

            for _, r1, c1, l2, b2 in kept2:
                rew12 = rew1 + move_immediate_reward(l2, b2)
                for r2, c2, m2 in placements_by_idx[idx2]:
                    if (b2 & m2) != 0:
                        continue
                    b3, l3 = apply_move(b2, m2)
                    combo_bonus = 350.0 if (l1 + l2 + l3) > 0 else 0.0
                    val = rew12 + move_immediate_reward(l3, b3) + combo_bonus + eval_board(b3)
                    if val > best_score:
                        best_score = val
                        best_plan = [
                            (idx0, r0, c0, l1, b1),
                            (idx1, r1, c1, l2, b2),
                            (idx2, r2, c2, l3, b3),
                        ]

    for perm in permutations(range(n)):
        search_perm(perm)

    if best_plan is not None:
        return best_plan

    # If pruned search missed a valid 3-piece path, retry exhaustively!
    if not exhaustive and n >= 2:
        return solve_round(board, pieces, exhaustive=True)

    # Fallback: place as many pieces as possible (e.g. 2 out of 3, or 1 out of 3)
    if n == 3:
        for i, j in permutations(range(3), 2):
            for r0, c0, m0 in placements_by_idx[i]:
                if (board & m0) == 0:
                    b1, l1 = apply_move(board, m0)
                    for r1, c1, m1 in placements_by_idx[j]:
                        if (b1 & m1) == 0:
                            b2, l2 = apply_move(b1, m1)
                            return [(i, r0, c0, l1, b1), (j, r1, c1, l2, b2)]
    for idx0 in range(n):
        for r0, c0, m0 in placements_by_idx[idx0]:
            if (board & m0) == 0:
                b1, l1 = apply_move(board, m0)
                return [(idx0, r0, c0, l1, b1)]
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


def execute_plan(pieces, plan):
    """Execute all moves in plan via a single batched rish command."""
    cmds = []
    for step_i, (p_idx, r0, c0, lines, _) in enumerate(plan):
        sx, sy, fx, fy = compute_drag_coords(pieces[p_idx], r0, c0)
        mx = int(round((sx + fx) / 2))
        my = int(round((sy + fy) / 2))
        cmds.append(
            f"input touchscreen motionevent DOWN {sx} {sy} && sleep 0.08 && "
            f"input touchscreen motionevent MOVE {mx} {my} && sleep 0.08 && "
            f"input touchscreen motionevent MOVE {fx} {fy} && sleep 0.12 && "
            f"input touchscreen motionevent UP {fx} {fy}"
        )
        if step_i < len(plan) - 1:
            cmds.append("sleep 0.55" if lines > 0 else "sleep 0.22")
        else:
            cmds.append("sleep 0.95" if lines > 0 else "sleep 0.75")

    rish_cmd(" && ".join(cmds))


def main():
    max_rounds = int(sys.argv[1]) if len(sys.argv) > 1 else 2000
    est_score = 0
    combo = 0
    rounds_done = 0
    expected_board = None

    for round_i in range(max_rounds):
        img = None
        pieces = []
        for retry in range(5):
            img = rish_capture()
            if not is_board_visible(img):
                Image.fromarray(img).save(f"{SAVE_DIR}/stopped_screen.png")
                print(
                    f"STOPPED at round {round_i}: board/tray not visible (Game Over / popup / ad). Saved stopped_screen.png",
                    flush=True,
                )
                return
            pieces = read_tray(img)
            if 1 <= len(pieces) <= 3:
                break
            pieces = []
            time.sleep(0.5)

        if not pieces:
            Image.fromarray(img).save(f"{SAVE_DIR}/stopped_screen.png")
            print(f"STOPPED at round {round_i}: valid tray pieces not found.", flush=True)
            return

        board = read_board(img)
        if expected_board is not None and board != expected_board:
            print(
                f"  [SYNC WARN R{round_i:03d}] actual occ={board.bit_count()} != expected occ={expected_board.bit_count()}",
                flush=True,
            )

        t0 = time.time()
        plan = solve_round(board, pieces)
        dt = time.time() - t0

        if not plan:
            Image.fromarray(img).save(f"{SAVE_DIR}/gameover_screen.png")
            print(f"GAME OVER at round {round_i}: no valid moves! est_score={est_score}", flush=True)
            return

        round_lines = sum(step[3] for step in plan)
        round_cells = sum(pieces[step[0]]["ncells"] for step in plan)
        if round_lines > 0:
            combo += 1
        else:
            combo = 0
        est_score += round_cells + round_lines * 10 * max(1, combo)

        desc = ", ".join(
            f"slot{step[0]}({pieces[step[0]]['h']}x{pieces[step[0]]['w']})->({step[1]},{step[2]})[L={step[3]}]"
            for step in plan
        )
        print(
            f"R{round_i:03d} | occ={board.bit_count():2d}->{plan[-1][4].bit_count():2d} | solve={dt:.2f}s | lines={round_lines} combo={combo} est+={est_score} | {desc}",
            flush=True,
        )

        expected_board = plan[-1][4]
        execute_plan(pieces, plan)
        rounds_done += 1

        if rounds_done % 10 == 0:
            Image.fromarray(img).save(f"{SAVE_DIR}/latest_screen.png")

    img = rish_capture()
    Image.fromarray(img).save(f"{SAVE_DIR}/latest_screen.png")
    print(f"Finished {rounds_done} rounds. Final board occ={read_board(img).bit_count()}, est_score={est_score}", flush=True)


if __name__ == "__main__":
    main()
