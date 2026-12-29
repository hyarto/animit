# Animit SR — Standalone Snapdragon 8 Gen 3 Local NPU 2× Super-Resolution

100% offline, zero-network-permission Android local AI super-resolution app powered by **QNN HTP v75** (`PrunedFlux-Enc` FP16 + `Kandinsky-SR 0.25B-K20` W8A16 + `PyramidTAE-Dec` FP16) + native lock-free `libz` RGB24 PNG encoder (~75 ms).

## Features
- **Side-by-side installable** (`com.hyarto.animit.sr`) alongside `Animit Remote`.
- **Batch import & System Share**: Multi-select images from storage or share 1–N images directly from Gallery (`ACTION_SEND` / `ACTION_SEND_MULTIPLE`) into a hot resident NPU queue (zero model reload between images).
- **Smart 4-mode NPU PowerProfile** (default: **Auto**):
  - `Auto`: runs **Turbo** (~2.54s) for casual 1–4 images/min, automatically shifts to **Normal (NOM + DCVS + DSP sleep)** (~3.27s) when ≥5 images run in 60s or a batch builds up.
  - Manual modes: `Normal (平衡)` / `Turbo` / `Burst (满血 ~2.26s)`.
- **5.5× Zoomable Before/After comparison** preserving exact zoom & pan position, 5-level wavelet color alignment, 1.5×/2× scale, auto-save to `Pictures/AnimitSR`, and background foreground service with WakeLock.
- **Dual packaging**:
  - `animit-sr-slim.apk` (~23.5 MB): lightweight APK, imports external `.zip` model pack or `.bin` files via SAF.
  - `animit-sr-bundled.apk` (~319 MB): all-in-one APK with uncompressed QNN `.bin` weights bundled in `assets/sr_models/` (auto-extracted once on first launch, still supports hot-swapping `.bin` models later).

## Build
```bash
cd app
# Build both slim and bundled APKs:
./build_apk.sh all
# Or build individually:
./build_apk.sh slim
./build_apk.sh bundled
```

Override bundled model paths via env vars if needed:
```bash
ENC_BIN=/path/to/enc.bin DIT_BIN=/path/to/dit.bin DEC_BIN=/path/to/dec.bin ./build_apk.sh bundled
```
