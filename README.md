# Block Blast Bot (Grandmaster v3.2)

High-speed, high-score Block Blast bot engineered around the game's reverse-engineered scoring and block-generation mechanics (`libtask.so` / `algo-cpp-sdk-all_prod`), available both as a standalone **Android Accessibility APK** (`android-app/`) and a **Python + Shizuku CLI bot** (`blockblast_bot.py`).

Calibrated for **Xiaomi Pad 7** (`3200×2136` landscape, Android 11–16 / HyperOS).

## Highlights

### Grandmaster v3 Solver Engine (Java & Python)
- **O(1) Bitboard Evaluation:** 64-bit bitboard shifts + 256-entry row/column lookup table (`evalBoard` ≈ `1.5 µs` in Java, `11 µs` in Python).
- **Exact 3-Move Sliding Combo Window:** Tracks `(combo, movesSinceClear)` across placements with super-linear multi-clear scaling and end-of-round buffer preservation.
- **Anti-Trap Defenses (`libtask.so`):**
  - `func_death_blcok` immunity via disjoint `3×3`, `1×5`, and `5×1` shields.
  - `LimitSmallBlock` defense via exact O(1) 1-, 2-, and 3-cell enclosed cavity penalties.
  - `LimitHighCombo` defense (`minGap >= 5` avoidance + 1–3 staggered ready lines + `12..26` combo occupancy band).
  - Tiered `InstinctHard` auto-rescue, duplicate-permutation skipping, and lossless ply-2 transposition table.
- **Canonical 62-Shape Validation & Multi-Palette Vision:** Validates all official orthogonal and diagonal shapes, and reads dark/navy, pastel, and vertical-gradient themes reliably.

### Standalone Android App (`android-app/`)
- **Floating Popup Window (`TYPE_ACCESSIBILITY_OVERLAY`):** Draggable overlay with a single **`● ON / ○ OFF`** toggle pill, live `R / C / Score` status, phase indicator, and compact active-duration timer (`00:00` / `H:MM:SS`).
- **Android 14–16 / HyperOS Anti-Kill Protection:** Continuous Foreground Service keep-alive while the Accessibility Service is connected, `stopWithTask="false"` + `onTaskRemoved()` protection, rebind race-condition guard, 1-tap Battery Exemption & HyperOS Autostart shortcuts, single-stroke atomic gesture dispatch, and adaptive `takeScreenshot()` throttle handling.

## Repository Layout

- [`blockblast_bot.py`](blockblast_bot.py) — Python + Shizuku (`rish`) automated bot.
- [`android-app/`](android-app/) — Standalone native Android APK source ([build instructions](android-app/README.md)).

## Installation (Xiaomi Pad 7 APK)

1. Download **`BlockBlastBot-v3.2-XiaomiPad7.apk`** from the [Releases](https://github.com/Claijey/BlockBlast_Bot/releases) page and install/update it on your Xiaomi Pad 7.
2. Tap **Pil Kısıtlamasını Kaldır** (and optionally **Otomatik Başlatma**) so HyperOS does not kill the service in the background.
3. Enable **Block Blast Bot** in **Settings → Accessibility → Downloaded Apps**.
4. Open **Block Blast** in landscape mode (`3200×2136`) and tap **`○ OFF • Başlat`** on the floating popup window.

## Building the APK From Source

```bash
cd android-app
bash build.sh
```

## Running the Python Bot

```bash
python3 blockblast_bot.py
```
