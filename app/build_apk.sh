#!/usr/bin/env bash
# Multi-arch Animit SR APK builder (Snapdragon 8 Gen 2 v73 / 8 Gen 3 v75 / 8 Elite v79 / 8 Elite Gen 5 v81).
# Usage:
#   ./build_apk.sh slim            -> Universal slim APK (bundles V73+V75+V79+V81 runtimes, compressed ~30 MB)
#   ./build_apk.sh bundled [arch]  -> All-in-one APK for target arch (v73|v75|v79|v81, default v75, ~319 MB)
#   ./build_apk.sh all             -> Universal slim + bundled-v75
set -euo pipefail
cd "$(dirname "$0")"

MODE="${1:-all}"
TARGET_ARCH="${2:-v75}"
case "$MODE" in
  slim|bundled|all) ;;
  *) echo "Usage: $0 [slim|bundled|all] [v73|v75|v79|v81]"; exit 1 ;;
esac

SDK=${ANDROID_HOME:-/home/dev/qnnproject/work/android-sdk}
BT=$SDK/build-tools/34.0.0
AJ=$SDK/platforms/android-34/android.jar
QAIRT=${QAIRT_SDK_ROOT:-/home/dev/qnnproject/qairt/2.53.40.261203}
KS=${KEYSTORE:-../keystore/animit-debug.keystore}
KPW=${KEYSTORE_PASS:-android}
[ -f "$KS" ] || { echo "keystore $KS missing"; exit 1; }

VER_CODE=2
VER_NAME=1.1.0

# 1. Build libkfsr.so once
./build_native.sh

rm -rf build/apk_base build/classes build/res.zip build/base.apk build/stage_* \
       build/unsigned-*.apk build/aligned-*.apk
mkdir -p build/apk_base build/classes

# 2. Resources + Manifest
"$BT/aapt2" compile --dir res -o build/res.zip
"$BT/aapt2" link -I "$AJ" --manifest AndroidManifest.xml -R build/res.zip \
  --min-sdk-version 29 --target-sdk-version 34 \
  --version-code "$VER_CODE" --version-name "$VER_NAME" \
  -o build/base.apk

# 3. Java -> DEX
javac --release 11 -Xlint:-options -cp "$AJ" -d build/classes $(find src -name '*.java')
"$BT/d8" --release --min-api 29 --lib "$AJ" --output build/apk_base $(find build/classes -name '*.class')

copy_htp_arch() {
  local dst="$1"
  local arch="$2"
  local upper="${arch^^}" # v75 -> V75
  cp "$QAIRT/lib/aarch64-android/libQnnHtp${upper}Stub.so" "$dst/"
  cp "$QAIRT/lib/hexagon-${arch}/unsigned/libQnnHtp${upper}Skel.so" "$dst/"
}

resolve_models_for_arch() {
  local arch="$1"
  if [ "$arch" = "v75" ]; then
    ENC_BIN=${ENC_BIN_OVERRIDE:-/home/dev/qnnproject/work/kf_075b/qnn_v2_576x704/pruned_flux_enc_576x704.bin}
    DIT_BIN=${DIT_BIN_OVERRIDE:-/home/dev/qnnproject/work/kf_025b_k20/qnn_v75_576x704/kf_student_025b_k20_576x704.bin}
    DEC_BIN=${DEC_BIN_OVERRIDE:-/home/dev/qnnproject/work/kf_075b/qnn_v2_576x704/pyramid_tae_dec_576x704.bin}
  else
    local base="/home/dev/qnnproject/work/kf_025b_k20/multi_arch/qnn_${arch}"
    ENC_BIN=${ENC_BIN_OVERRIDE:-"${base}/pruned_flux_enc_576x704_${arch}.bin"}
    DIT_BIN=${DIT_BIN_OVERRIDE:-"${base}/kf_student_025b_k20_576x704_${arch}.bin"}
    DEC_BIN=${DEC_BIN_OVERRIDE:-"${base}/pyramid_tae_dec_576x704_${arch}.bin"}
  fi
}

package_variant() {
  local variant="$1"   # slim | bundled
  local arch="${2:-all}"
  local tag_out
  if [ "$variant" = "slim" ]; then
    tag_out="universal-slim"
  else
    tag_out="bundled-${arch}"
  fi

  local stage="build/stage_${tag_out}"
  local unsigned="build/unsigned-${tag_out}.apk"
  local aligned="build/aligned-${tag_out}.apk"
  local out="build/animit-sr-${tag_out}.apk"

  rm -rf "$stage" "$unsigned" "$aligned" "$out"
  mkdir -p "$stage/lib/arm64-v8a"
  cp build/apk_base/classes.dex "$stage/"

  # Common QNN runtime libs
  local L="$stage/lib/arm64-v8a"
  cp build/jniLibs/arm64-v8a/libkfsr.so "$L/"
  cp "$QAIRT/lib/aarch64-android/libQnnHtp.so" "$L/"
  cp "$QAIRT/lib/aarch64-android/libQnnSystem.so" "$L/"

  if [ "$variant" = "slim" ]; then
    # Universal slim: bundle all 4 flagship HTP generations (8 Gen 2 / 8 Gen 3 / 8 Elite / 8 Elite Gen 5)
    for a in v73 v75 v79 v81; do
      copy_htp_arch "$L" "$a"
    done
  else
    # Arch-specific bundled APK: only bundle matching HTP Stub/Skel + matching .bin weights
    copy_htp_arch "$L" "$arch"
    resolve_models_for_arch "$arch"
    for f in "$ENC_BIN" "$DIT_BIN" "$DEC_BIN"; do
      [ -f "$f" ] || { echo "Missing bundled model for ${arch}: $f"; exit 1; }
    done
    mkdir -p "$stage/assets/sr_models"
    ln -sf "$ENC_BIN" "$stage/assets/sr_models/$(basename "$ENC_BIN")"
    ln -sf "$DIT_BIN" "$stage/assets/sr_models/$(basename "$DIT_BIN")"
    ln -sf "$DEC_BIN" "$stage/assets/sr_models/$(basename "$DEC_BIN")"
  fi

  cp build/base.apk "$unsigned"
  # extractNativeLibs=true allows deflate-compressed lib/ (~30 MB for all 4 HTP runtimes!)
  (cd "$stage" && zip -qr "../unsigned-${tag_out}.apk" lib classes.dex)
  if [ "$variant" = "bundled" ]; then
    # Keep QNN .bin weights UNCOMPRESSED (-0) for instant build + max-speed UFS extraction
    (cd "$stage" && zip -q0r "../unsigned-${tag_out}.apk" assets)
  fi
  rm -rf "$stage"

  "$BT/zipalign" -f -p 4 "$unsigned" "$aligned"
  "$BT/apksigner" sign --ks "$KS" --ks-pass "pass:$KPW" --key-pass "pass:$KPW" --ks-key-alias animit \
    --out "$out" "$aligned"
  "$BT/apksigner" verify "$out"
  rm -f "$unsigned" "$aligned"
  ls -lh "$out"
}

if [ "$MODE" = "slim" ] || [ "$MODE" = "all" ]; then
  package_variant slim all
fi
if [ "$MODE" = "bundled" ] || [ "$MODE" = "all" ]; then
  package_variant bundled "$TARGET_ARCH"
fi
