# Animit — infinite anime feed, generated on the phone's NPU

Android app (Snapdragon 8 Gen 3 / Hexagon **V75**) that endlessly generates anime portraits on-device:

* **DiT**: the anime "Vinca" Oleander student (`cfg6` = 6 steps, `cfg12` = 12 steps), converted to a QNN HTP FP16 context binary
  (see `tools/`, models are in the [Legit-DiT-LiteRT `v0.1.0-pre`](https://github.com/hyarto/Legit-DiT-LiteRT/releases/tag/v0.1.0-pre) prerelease).
* **VAE**: original TAEF2 decoder as a **LiteRT** (`.tflite`) model, bundled in the APK.
* Output 192×288. Measured on an 8 Gen 3 board: **cfg6 ≈ 88 ms, cfg12 ≈ 175 ms** per latent (NPU + host fp32 conditioning), then TAEF2 decode.

![cfg6](docs/preview_cfg6.png)
![cfg12](docs/preview_cfg12.png)

## Using the app
Install `animit.apk` from the Releases page. On first start it downloads the selected model (≈372 MB, sha256-verified, resumable) —
or `adb push` the three `legit-dit-anime-vinca-cfgN.v75.{ctx,cond,vbias}.bin` files to
`/sdcard/Android/data/com.hyarto.animit/files/models/`. Scroll down for an endless feed (it stays a few images ahead of you);
top-right buttons switch model (cfg6/cfg12) and pin an art style; ♥ saves to `Pictures/Animit`.
Conditioning (outfit, style, hair, eyes, expression, view, …) is randomly drawn from the anime vocabulary per image and shown under it.

**Not portable:** the context binaries are bound to Hexagon V75 + QAIRT 2.53. Other SoCs need a re-conversion (`tools/pipeline.sh`).
**Status:** the APK builds and the native core is verified on an 8 Gen 3 Linux board (same C++ code via `animit_cli`), but
it was not yet run on a retail Android phone (FastRPC / `ADSP_LIBRARY_PATH` / `libcdsprpc.so` path is the thing to watch — see `adb logcat -s animit`).

## Layout
| path | what |
|---|---|
| `app/jni/animit_core.*` | QNN sampler: flow schedule (shift 3), host fp32 cond MLP, velocity bias fix (`vbias`), noise, NCHW→NHWC |
| `app/jni/animit_jni.cpp`, `animit_cli.cpp` | JNI glue / aarch64-linux test CLI |
| `app/src/com/hyarto/animit/` | plain-Java UI (no AndroidX/Kotlin): feed, downloader, generator thread, LiteRT decoder |
| `app/build_native.sh`, `app/build_apk.sh` | gradle-free build (NDK clang, aapt2, javac, d8, apksigner) |
| `tools/` | ONNX export / QNN conversion / publishing scripts, `decode_nhwc.py`, dependency fetchers |
| `agents.md`, `todo.md` | working memory for the AI agent that develops this repo |

## Build
```
bash install_android.sh                       # JDK17 + SDK34 + NDK27 into ~/android-sdk
tools/fetch_deps.sh                           # LiteRT AARs
tools/fetch_qnn_libs.sh /path/to/qairt/2.53.40.261203
app/build_apk.sh                              # -> app/build/animit.apk (debug-signed)
```
The APK bundles Qualcomm QNN runtime libraries (libQnnHtp, libQnnHtpV75Stub/Skel, libQnnSystem) from QAIRT 2.53 under Qualcomm's SDK license.


## v0.2 
- TAEF2 decoder converted to a QNN HTP V75 context (`tools/export_vae.py`, fp16, 3.2 ms on 8 Gen 3, PSNR 60 dB vs fp32) - the whole pipeline is on the NPU.
- x1 / x2 / x3 feed layouts (button, pinch, settings), full-screen viewer, skeleton placeholders.
- Like (heart / double tap) teaches the sampler your taste; reset it in Settings.
- Settings: download mirror speed test (gh-proxy style mirrors), model/style, layout, taste.
- Note: v0.2.0 is signed with a different debug key than v0.1.0 - uninstall v0.1.0 first.
