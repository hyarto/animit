# Animit SR — Standalone Multi-Gen Snapdragon Local NPU 2× Super-Resolution

100% offline, zero-network-permission Android local AI super-resolution app powered by **QNN HTP** (`PrunedFlux-Enc` FP16 + `Kandinsky-SR 0.25B-K20` W8A16 + `PyramidTAE-Dec` FP16) + native lock-free `libz` RGB24 PNG encoder (~75 ms).

## Supported Snapdragon Flagships (Auto-Detected on Launch)
| Chipset | SoC Model | Hexagon HTP Arch | Model Pack |
|---|---|---|---|
| **Snapdragon 8 Gen 2** | SM8550 | **v73** | `animit-sr-pack-025b-k20-v73-8gen2.zip` |
| **Snapdragon 8 Gen 3** | SM8650 | **v75** | `animit-sr-pack-025b-k20-v1.zip` (v75) |
| **Snapdragon 8 Elite** | SM8750 | **v79** | `animit-sr-pack-025b-k20-v79-8elite.zip` |
| **Snapdragon 8 Elite Gen 5** | SM8850 | **v81** | `animit-sr-pack-025b-k20-v81-8elite-gen5.zip` |

- The **Universal Slim APK** (`animit-sr-v1.1.0-universal-slim.apk`) bundles all 4 HTP runtimes (`V73 + V75 + V79 + V81`), automatically probes the device's Hexagon HTP arch & VTCM size via `QnnDevice_getPlatformInfo`, recommends the matching model pack, and guards against arch mismatches on import/init.
- **Bundled APKs** (`bundled-v73` / `v75` / `v79` / `v81`) embed the uncompressed QNN `.bin` weights for zero-setup offline install.

## Build
```bash
cd app
./build_apk.sh slim            # Universal slim APK (V73+V75+V79+V81 runtimes)
./build_apk.sh bundled v75     # Bundled APK for v75 (or v73 / v79 / v81)
./build_apk.sh all             # Universal slim + bundled-v75
```
