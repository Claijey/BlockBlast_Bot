import os
import sys
import unittest

PROJECT_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if PROJECT_ROOT not in sys.path:
    sys.path.insert(0, PROJECT_ROOT)

import blockblast_bot as bb


def make_board(cells):
    b = 0
    for r, c in cells:
        b |= 1 << (r * 8 + c)
    return b


def make_piece(cells):
    return {
        "cells": list(cells),
        "h": max(r for r, _ in cells) + 1,
        "w": max(c for _, c in cells) + 1,
        "ncells": len(cells),
    }


class TestV4UnifiedFeatures(unittest.TestCase):
    def test_canonical_62_shape_validation(self):
        # Valid orthogonal & diagonal shapes
        self.assertTrue(bb.is_valid_block_shape([(0, 0)]))
        self.assertTrue(bb.is_valid_block_shape([(0, 0), (1, 1)]))
        self.assertTrue(bb.is_valid_block_shape([(0, 0), (1, 1), (2, 2)]))
        self.assertTrue(bb.is_valid_block_shape([(r, c) for r in range(3) for c in range(3)]))
        # Disconnected or impossible glitch shape
        self.assertFalse(bb.is_valid_block_shape([(0, 0), (0, 2)]))
        self.assertFalse(bb.is_valid_block_shape([(0, 0), (0, 1), (1, 1), (2, 2)]))

    def test_has_core_shields(self):
        self.assertTrue(bb.has_core_shields(0))
        # Checkerboard has no 3x3, 1x5, or 5x1
        checker = make_board([(r, c) for r in range(8) for c in range(8) if (r + c) % 2 == 0])
        self.assertFalse(bb.has_core_shields(checker))

    def test_iso2_cavity_penalized(self):
        # Board with a 2-cell enclosed pocket at (0,0)-(0,1) vs open 2-cell corner
        pocket_board = make_board([(0, 2), (1, 0), (1, 1), (1, 2)])
        open_board = make_board([(0, 2), (1, 2), (2, 2), (3, 2)])
        st = bb.ComboState(streak=10, moves_since_clear=0)
        w = bb.load_weights(os.path.join(PROJECT_ROOT, "weights_v4.json"))
        self.assertGreater(bb.eval_board(open_board, st, weights=w), bb.eval_board(pocket_board, st, weights=w))

    def test_weights_v4_json_and_java_parity(self):
        w = bb.load_weights(os.path.join(PROJECT_ROOT, "weights_v4.json"))
        java_path = os.path.join(
            PROJECT_ROOT, "android-app", "src", "com", "blockblast", "bot", "SolverWeights.java"
        )
        self.assertTrue(os.path.isfile(java_path))
        with open(java_path, "r", encoding="utf-8") as f:
            java_src = f.read()
        for name in bb.WEIGHT_FIELD_NAMES:
            self.assertIn(f"public static final double {name.upper()} =", java_src)

    def test_highest_scoring_partial_fallback(self):
        # Valid board (no pre-existing full rows/cols) where no 3x3 can ever fit even if row 0 clears:
        # Row 0 has 7 cells (missing (0,7)), rows 1..7 each missing one cell along anti-diagonal/scattered.
        empty_cells = {(0, 7), (1, 1), (2, 4), (3, 0), (4, 3), (5, 6), (6, 2), (7, 5), (7, 7)}
        b = make_board([(r, c) for r in range(8) for c in range(8) if (r, c) not in empty_cells])
        sq3 = [(r, c) for r in range(3) for c in range(3)]
        pieces = [
            make_piece(sq3),
            make_piece([(0, 0)]),
            make_piece(sq3),
        ]
        # (1,1) clears BOTH row 1 and col 1 (2 lines) whereas (0,7) only clears row 0 (1 line)
        plan = bb.solve_round(b, pieces)
        self.assertEqual(len(plan), 1)
        self.assertEqual(plan[0][0], 1)
        self.assertEqual((plan[0][1], plan[0][2]), (1, 1))
        self.assertEqual(plan[0][3], 2)


if __name__ == "__main__":
    unittest.main()
