import os
import sys
import tempfile
import unittest

import numpy as np

PROJECT_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if PROJECT_ROOT not in sys.path:
    sys.path.insert(0, PROJECT_ROOT)

import blockblast_bot as bb


def _make_synthetic_phone_frame(
    width: int = 1080,
    height: int = 2400,
    bg_rgb=(135, 148, 192),
    empty_rgb=(75, 78, 140),
    occupied_cells=((0, 0), (1, 3), (3, 4), (6, 2), (7, 7)),
):
    """Build a realistic synthetic portrait phone Block Blast RGB screenshot."""
    img = np.zeros((height, width, 3), dtype=np.uint8)
    img[:, :] = bg_rgb

    # Centered 8x8 board occupying ~90% of screen width
    bw = int(round(width * 0.90))
    cell = bw / 8.0
    bx0 = (width - bw) // 2
    by0 = int(round(height * 0.22))
    bx1 = bx0 + bw
    by1 = by0 + bw

    # Board background (empty cells)
    img[by0:by1, bx0:bx1] = empty_rgb

    # Score header text area at top (should NOT be mistaken for board)
    img[int(height * 0.06) : int(height * 0.09), int(width * 0.35) : int(width * 0.65)] = (245, 245, 245)

    # Occupied cells with bevel shading
    expected_board = 0
    pad = max(3, int(round(cell * 0.08)))
    for r, c in occupied_cells:
        expected_board |= 1 << (r * 8 + c)
        cy = int(round(by0 + (r + 0.5) * cell))
        cx = int(round(bx0 + (c + 0.5) * cell))
        half = int(round(cell * 0.42))
        img[cy - half : cy + half, cx - half : cx + half] = (230, 82, 62)
        img[cy + half // 2 : cy + half, cx - half + pad : cx + half - pad] = (145, 32, 22)

    # 3 tray pieces below the board: 2x2 (left), 1x3 (mid), 1x1 (right)
    tcs = int(round(cell * 0.445))
    ty = by1 + int(round(cell * 1.4))
    # Piece 0: 2x2
    px0 = bx0 + int(round(bw * 0.12))
    img[ty : ty + 2 * tcs, px0 : px0 + 2 * tcs] = (240, 190, 40)
    # Piece 1: 1x3
    px1 = bx0 + int(round(bw * 0.42))
    img[ty + tcs // 2 : ty + tcs // 2 + tcs, px1 : px1 + 3 * tcs] = (50, 210, 90)
    # Piece 2: 1x1
    px2 = bx0 + int(round(bw * 0.80))
    img[ty + tcs // 2 : ty + tcs // 2 + tcs, px2 : px2 + tcs] = (70, 140, 240)

    return img, expected_board


class TestDeviceCalibration(unittest.TestCase):
    def tearDown(self):
        bb.apply_calibration(bb.DEFAULT_CALIBRATION)

    def test_portrait_1080x2400_auto_calibration_and_reads(self):
        img, expected_board = _make_synthetic_phone_frame(1080, 2400)
        cal = bb.calibrate_from_image(img)
        bb.apply_calibration(cal)

        self.assertEqual((cal.screen_w, cal.screen_h), (1080, 2400))
        self.assertTrue(bb.is_board_visible(img))
        self.assertEqual(bb.read_board(img), expected_board)

        pieces = bb.read_tray(img)
        self.assertEqual(len(pieces), 3)
        shapes = sorted((p["h"], p["w"], p["ncells"]) for p in pieces)
        self.assertEqual(shapes, [(1, 1, 1), (1, 3, 3), (2, 2, 4)])

        # Stability sample should succeed without slicing errors
        s1 = bb.extract_stability_sample(img)
        self.assertEqual(bb.frame_mad(s1, s1), 0.0)

    def test_small_dark_theme_phone_720x1600(self):
        img, expected_board = _make_synthetic_phone_frame(
            720,
            1600,
            bg_rgb=(70, 78, 112),
            empty_rgb=(35, 38, 72),
            occupied_cells=((0, 7), (2, 2), (5, 5), (7, 0)),
        )
        cal = bb.calibrate_from_image(img)
        bb.apply_calibration(cal)

        self.assertTrue(bb.is_board_visible(img))
        self.assertEqual(bb.read_board(img), expected_board)
        self.assertEqual(len(bb.read_tray(img)), 3)

    def test_save_and_load_calibration_roundtrip(self):
        img, _ = _make_synthetic_phone_frame(1080, 2400)
        cal = bb.calibrate_from_image(img)
        with tempfile.TemporaryDirectory() as tmpdir:
            path = os.path.join(tmpdir, "calibration.json")
            bb.save_calibration(cal, path)
            loaded = bb.load_calibration(path)
            self.assertEqual(loaded, cal)
            bb.apply_calibration(loaded)
            self.assertEqual(bb.COL_X, list(cal.col_x))
            self.assertEqual(bb.ROW_Y, list(cal.row_y))
            self.assertEqual(bb.DRAG_SCALE, cal.drag_scale)
            self.assertEqual(bb.DRAG_LIFT_Y, cal.drag_lift_y)

    def test_solve_drag_params_from_landing_exact(self):
        true_scale = 1.25
        true_lift = 245.0
        sx, sy = 220.0, 1850.0
        fx, fy = 620.0, 1250.0
        actual_cx = sx + true_scale * (fx - sx)
        actual_cy = sy + true_scale * (fy - sy) - true_lift

        solved = bb.solve_drag_params_from_landing(
            sx=sx,
            sy=sy,
            fx=fx,
            fy=fy,
            actual_cx=actual_cx,
            actual_cy=actual_cy,
            cell_size=120.0,
        )
        self.assertIsNotNone(solved)
        self.assertAlmostEqual(solved[0], true_scale, places=3)
        self.assertAlmostEqual(solved[1], true_lift, places=1)

    def test_read_board_does_not_invert_on_monochrome_fever_board(self):
        # Reproduce S25 Ultra fever board: 48/64 cells occupied by flat-center pink blocks (235,96,138),
        # only 16/64 empty cells (127,62,68). Previously median flipped and inverted the board.
        occupied = [(r, c) for r in range(8) for c in range(8) if not (r < 2)]  # 48 occupied, 16 empty
        img, expected_board = _make_synthetic_phone_frame(
            1440,
            3120,
            bg_rgb=(150, 75, 95),
            empty_rgb=(127, 62, 68),
            occupied_cells=occupied,
        )
        cal = bb.calibrate_from_image(img)
        bb.apply_calibration(cal)

        # Overwrite occupied blocks with flat-center pink + outer bevel only (mimicking S25 Ultra)
        cs = cal.cell_size
        inner = int(round(cs * 0.36))
        outer = int(round(cs * 0.46))
        for r, c in occupied:
            ry, cx = cal.row_y[r], cal.col_x[c]
            img[ry - outer : ry + outer, cx - outer : cx + outer] = (180, 45, 90)
            img[ry - inner : ry + inner, cx - inner : cx + inner] = (235, 96, 138)

        self.assertEqual(bb.read_board(img), expected_board)


if __name__ == "__main__":
    unittest.main()
