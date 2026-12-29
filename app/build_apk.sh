#!/usr/bin/env bash
# Dual-variant Animit SR APK builder (Snapdragon 8 Gen 3 QNN HTP v75 standalone local upscaler).
# Usage:
#   ./build_apk.sh all      -> builds BOTH build/animit-sr-slim.apk (~24 MB) and build/animit-sr-bundled.apk (~319 MB)
#   ./build_apk.sh slim     -> external-model slim APK only (~24 MB)
#   ./build_apk.sh bundled  -> all-in-one bundled-model APK only (~319 MB)
set -euo pipefail
cd "$(dirname "$0")"

MODE="${1:-all}"
case "$MODE" in
  slim|bundled|all) ;;
  *) echo "Usage: $0 [slim|bundled|all]"; exit 1 ;;
esac

SDK=${ANDROID_HOME:-/home/dev/qnnproject/work/android-sdk}
BT=$SDK/build-tools/34.0.0
AJ=$SDK/platforms/android-34/android.jar
QAIRT=${QAIRT_SDK_ROOT:-/home/dev/qnnproject/qairt/2.53.40.261203}
KS=${KEYSTORE:-../keystore/animit-debug.keystore}
KPW=${KEYSTORE_PASS:-android}
[ -f "$KS" ] || { echo "keystore $KS missing"; exit 1; }

VER_CODE=1
VER_NAME=1.0.0

# Default QNN HTP v75 model weights for the bundled variant
ENC_BIN=${ENC_BIN:-/home/dev/qnnproject/work/kf_075b/qnn_v2_576x704/pruned_flux_enc_576x704.bin}
DIT_BIN=${DIT_BIN:-/home/dev/qnnproject/work/kf_025b_k20/qnn_v75_576x704/kf_student_025b_k20_576x704.bin}
DEC_BIN=${DEC_BIN:-/home/dev/qnnproject/work/kf_075b/qnn_v2_576x704/pyramid_tae_dec_576x704.bin}

# 1. Build libkfsr.so once
./build_native.sh

rm -rf build/apk build/classes build/res.zip build/base.apk build/stage_assets \
       build/unsigned-*.apk build/aligned-*.apk build/animit-sr-slim.apk build/animit-sr-bundled.apk
mkdir -p build/apk/lib/arm64-v8a build/classes

# 2. Resources + Manifest
"$BT/aapt2" compile --dir res -o build/res.zip
"$BT/aapt2" link -I "$AJ" --manifest AndroidManifest.xml -R build/res.zip \
  --min-sdk-version 29 --target-sdk-version 34 \
  --version-code "$VER_CODE" --version-name "$VER_NAME" \
  -o build/base.apk

# 3. Java -> DEX
javac --release 11 -Xlint:-options -cp "$AJ" -d build/classes $(find src -name '*.java')
"$BT/d8" --release --min-api 29 --lib "$AJ" --output build/apk $(find build/classes -name '*.class')

# 4. Native JNI + QAIRT 2.53.40 HTP v75 runtime libs
L=build/apk/lib/arm64-v8a
cp build/jniLibs/arm64-v8a/libkfsr.so "$L/"
cp "$QAIRT/lib/aarch64-android/libQnnHtp.so" "$L/"
cp "$QAIRT/lib/aarch64-android/libQnnHtpV75Stub.so" "$L/"
cp "$QAIRT/lib/aarch64-android/libQnnSystem.so" "$L/"
cp "$QAIRT/lib/hexagon-v75/unsigned/libQnnHtpV75Skel.so" "$L/"

package_variant() {
  local variant="$1"
  local unsigned="build/unsigned-${variant}.apk"
  local aligned="build/aligned-${variant}.apk"
  local out="build/animit-sr-${variant}.apk"

  cp build/base.apk "$unsigned"
  (cd build/apk && zip -q0r "../unsigned-${variant}.apk" lib && zip -qr "../unsigned-${variant}.apk" classes.dex)

  if [ "$variant" = "bundled" ]; then
    for f in "$ENC_BIN" "$DIT_BIN" "$DEC_BIN"; do
      [ -f "$f" ] || { echo "Missing bundled model file: $f"; exit 1; }
    done
    rm -rf build/stage_assets
    mkdir -p build/stage_assets/assets/sr_models
    ln -sf "$ENC_BIN" "build/stage_assets/assets/sr_models/$(basename "$ENC_BIN")"
    ln -sf "$DIT_BIN" "build/stage_assets/assets/sr_models/$(basename "$DIT_BIN")"
    ln -sf "$DEC_BIN" "build/stage_assets/assets/sr_models/$(basename "$DEC_BIN")"
    # Store QNN .bin weights UNCOMPRESSED (-0) for fast build + max-speed UFS extraction
    (cd build/stage_assets && zip -q0r "../unsigned-${variant}.apk" assets)
    rm -rf build/stage_assets
  fi

  "$BT/zipalign" -f -p 4 "$unsigned" "$aligned"
  "$BT/apksigner" sign --ks "$KS" --ks-pass "pass:$KPW" --key-pass "pass:$KPW" --ks-key-alias animit \
    --out "$out" "$aligned"
  "$BT/apksigner" verify "$out"
  rm -f "$unsigned" "$aligned"
  ls -lh "$out"
}

if [ "$MODE" = "slim" ] || [ "$MODE" = "all" ]; then
  package_variant slim
fi
if [ "$MODE" = "bundled" ] || [ "$MODE" = "all" ]; then
  package_variant bundled
fi
