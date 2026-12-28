#!/usr/bin/env bash
# Pure-Java + NDK QNN HTP v75 APK build: native -> aapt2 -> javac -> d8 -> zip -> zipalign -> apksigner.
# Output: app/build/animit-remote.apk
set -euo pipefail
cd "$(dirname "$0")"
SDK=${ANDROID_HOME:-$HOME/android-sdk}
BT=$SDK/build-tools/34.0.0
AJ=$SDK/platforms/android-34/android.jar
QAIRT=${QAIRT_SDK_ROOT:-/home/dev/qnnproject/qairt/2.53.40.261203}

# 1. Build libkfsr.so
./build_native.sh

# 2. Verify bundled QNN SR models exist in assets/sr_models/
for m in pruned_flux_enc_576x704.bin kf_student_034b_vtcm_gan_576x704.bin pyramid_tae_dec_576x704.bin; do
  [ -s "assets/sr_models/$m" ] || { echo "MISSING model asset: assets/sr_models/$m"; exit 1; }
done

rm -rf build/apk build/classes build/res.zip build/base.apk build/unsigned.apk build/aligned.apk build/animit-remote.apk
mkdir -p build/apk/lib/arm64-v8a build/classes

# 3. Resources + Manifest + Uncompressed .bin Assets (-0 .bin for fast build & direct streaming)
"$BT/aapt2" compile --dir res -o build/res.zip
"$BT/aapt2" link -I "$AJ" --manifest AndroidManifest.xml -A assets -0 .bin -R build/res.zip \
  --min-sdk-version 29 --target-sdk-version 34 \
  --version-code 17 --version-name 2.0.1 \
  -o build/base.apk

# 4. Java -> DEX
javac --release 11 -Xlint:-options -cp "$AJ" -d build/classes $(find src -name '*.java')
"$BT/d8" --release --min-api 29 --lib "$AJ" --output build/apk $(find build/classes -name '*.class')

# 5. Bundle native JNI + QAIRT 2.53.40 HTP v75 libs
L=build/apk/lib/arm64-v8a
cp build/jniLibs/arm64-v8a/libkfsr.so "$L/"
cp "$QAIRT/lib/aarch64-android/libQnnHtp.so" "$L/"
cp "$QAIRT/lib/aarch64-android/libQnnHtpV75Stub.so" "$L/"
cp "$QAIRT/lib/aarch64-android/libQnnSystem.so" "$L/"
cp "$QAIRT/lib/hexagon-v75/unsigned/libQnnHtpV75Skel.so" "$L/"

cp build/base.apk build/unsigned.apk
# Store .so libs uncompressed (-0) for Android 10+ compatibility and fast zip
(cd build/apk && zip -q0r ../unsigned.apk lib && zip -qr ../unsigned.apk classes.dex)
"$BT/zipalign" -f -p 4 build/unsigned.apk build/aligned.apk

KS=${KEYSTORE:-../keystore/animit-debug.keystore}
KPW=${KEYSTORE_PASS:-android}
[ -f "$KS" ] || { echo "keystore $KS missing"; exit 1; }
"$BT/apksigner" sign --ks "$KS" --ks-pass "pass:$KPW" --key-pass "pass:$KPW" --ks-key-alias animit \
  --out build/animit-remote.apk build/aligned.apk
"$BT/apksigner" verify --verbose build/animit-remote.apk | head -n 6
ls -lh build/animit-remote.apk
