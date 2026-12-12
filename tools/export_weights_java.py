#!/usr/bin/env python3
"""Export EvalWeights JSON to android-app/src/com/blockblast/bot/SolverWeights.java."""

from __future__ import annotations

import argparse
import os
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if ROOT not in sys.path:
    sys.path.insert(0, ROOT)

import blockblast_bot as bb


def to_camel_case(snake: str) -> str:
    parts = snake.split("_")
    return parts[0] + "".join(p[:1].upper() + p[1:] for p in parts[1:])


def export_java(weights_path: str, out_path: str) -> None:
    w = bb.load_weights(weights_path)
    lines = [
        "package com.blockblast.bot;",
        "",
        "/**",
        f" * Auto-generated from {os.path.basename(weights_path)} by tools/export_weights_java.py.",
        " * Single source of truth for BlockBlastSolver v4 evaluation weights.",
        " */",
        "public final class SolverWeights {",
        "    private SolverWeights() {}",
        "",
    ]
    for name in bb.WEIGHT_FIELD_NAMES:
        val = float(getattr(w, name))
        java_name = name.upper()
        lines.append(f"    public static final double {java_name} = {val:.10f};")
    lines.append("}")
    lines.append("")

    os.makedirs(os.path.dirname(out_path), exist_ok=True)
    with open(out_path, "w", encoding="utf-8", newline="\n") as f:
        f.write("\n".join(lines))
    print(f"Exported {len(bb.WEIGHT_FIELD_NAMES)} weights from {weights_path} -> {out_path}")


def main() -> None:
    parser = argparse.ArgumentParser(description="Export EvalWeights JSON to Java constants.")
    parser.add_argument(
        "--weights",
        default=os.path.join(ROOT, "weights_v4.json"),
        help="Input weights JSON path",
    )
    parser.add_argument(
        "--out",
        default=os.path.join(
            ROOT, "android-app", "src", "com", "blockblast", "bot", "SolverWeights.java"
        ),
        help="Output Java file path",
    )
    args = parser.parse_args()
    export_java(args.weights, args.out)


if __name__ == "__main__":
    main()
