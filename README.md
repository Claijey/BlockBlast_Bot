# Block Blast Bot v4.0 (Universal APK + Unified Python Engine)

High-score, self-healing Block Blast bot combining **Sep-CMA-ES optimized bitboard weights**, **`libtask.so` anti-trap defenses**, **universal multi-device auto-calibration (portrait phones & landscape tablets)**, and a **standalone native Android APK** (`android-app/`) + **Python/Shizuku CLI** (`blockblast_bot.py`).

## Highlights

- **Grandmaster v4 Unified Solver (Java & Python):**
  - O(1) SWAR bitboard `applyMove` + 256-entry row/column lookup tables.
  - Sep-CMA-ES optimized weights (`weights_v4.json` → auto-exported `SolverWeights.java`) combined with `libtask.so` defenses (`iso2`/`iso3` enclosed cavities, `LimitHighCombo` `minGap >= 5`, single-pocket shield overlap).
  - Exact 3-move sliding combo window with urgent clearing beam expansion (`msc >= 2`), duplicate-permutation skipping, lossless ply-2 transposition table, tiered `InstinctHard` rescue, and highest-scoring partial fallback.
- **Universal Multi-Device Auto-Calibration (`DeviceCalibration`):**
  - Automatically detects the 8×8 board, tray ROI, and theme background on **any portrait phone or landscape tablet** with zero manual pixel configuration.
  - Closed-loop automatic drag calibration (`dragScale`, `dragLiftY`) from the first clean landing, cached per screen resolution & orientation.
- **Multi-Palette & 62-Shape Vision (`BoardVision`):**
  - Supports dark/navy, pastel, and vertical-gradient themes, monochrome fever-board protection, and canonical 62-shape tray validation.
- **Self-Healing Reliability (`SyncMonitor` + Android 14–16 / HyperOS Anti-Kill):**
  - Adaptive `Turbo / Dengeli / Güvenli` speed ladder, 15s overlay/ad recovery grace period, persistent Foreground keep-alive, `onUnbind` rebind race fix, atomic `GestureDescription`, and adaptive `takeScreenshot()` throttle handling.

## Downloading / Building the Universal APK

- **GitHub Actions (Zero local SDK required):** Open the **Actions** tab → latest **Build Universal BlockBlastBot APK (v4.0)** run → download **`BlockBlastBot-v4.0-universal-apk`**.
- **Windows PowerShell:** `cd android-app; .\build.ps1`
- **Linux / macOS / Termux:** `cd android-app && bash build.sh`

## Running Offline Tests & Python CLI

```bash
python3 -m unittest tests/test_combo_strategy.py tests/test_v4_features.py -v
python3 blockblast_bot.py --weights weights_v4.json
```
