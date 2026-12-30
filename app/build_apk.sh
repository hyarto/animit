#!/usr/bin/env bash
# Slim Pure-Java + NDK QNN HTP v75 APK build (externalized SR models -> ~24 MB APK!).
# Output: app/build/animit-remote.apk
set -euo pipefail
cd "$(dirname "$0")"
SDK=${ANDROID_HOME:-$HOME/android-sdk}
BT=$SDK/build-tools/34.0.0
AJ=$SDK/platforms/android-34/android.jar
QAIRT=${QAIRT_SDK_ROOT:-/home/dev/qnnproject/qairt/2.53.40.261203}

# 1. Build libkfsr.so
./build_native.sh

rm -rf build/apk build/classes build/res.zip build/base.apk build/unsigned.apk build/aligned.apk build/animit-remote.apk
mkdir -p build/apk/lib/arm64-v8a build/classes

# 2. Resources + Manifest (NO 300MB .bin assets bundled inside APK!)
"$BT/aapt2" compile --dir res -o build/res.zip
"$BT/aapt2" link -I "$AJ" --manifest AndroidManifest.xml --auto-add-overlay -R build/res.zip \
  --min-sdk-version 29 --target-sdk-version 34 \
  --version-code 34 --version-name 2.11.1 \
  -o build/base.apk

# 3. Java -> DEX
javac -encoding UTF-8 --release 11 -Xlint:-options -cp "$AJ" -d build/classes $(find src -name '*.java')
"$BT/d8" --release --min-api 29 --lib "$AJ" --output build/apk $(find build/classes -name '*.class')

# 4. Bundle native JNI + QAIRT 2.53.40 HTP V73/V75/V79/V81 runtime libs (compressed ~23 MB)
L=build/apk/lib/arm64-v8a
cp build/jniLibs/arm64-v8a/libkfsr.so "$L/"
cp "$QAIRT/lib/aarch64-android/libQnnHtp.so" "$L/"
cp "$QAIRT/lib/aarch64-android/libQnnSystem.so" "$L/"
for a in v73 v75 v79 v81; do
  u="${a^^}"
  cp "$QAIRT/lib/aarch64-android/libQnnHtp${u}Stub.so" "$L/"
  cp "$QAIRT/lib/hexagon-${a}/unsigned/libQnnHtp${u}Skel.so" "$L/"
done

cp build/base.apk build/unsigned.apk
(cd build/apk && zip -qr ../unsigned.apk lib classes.dex)
"$BT/zipalign" -f -p 4 build/unsigned.apk build/aligned.apk

KS=${KEYSTORE:-../keystore/animit-debug.keystore}
KPW=${KEYSTORE_PASS:-android}
[ -f "$KS" ] || { echo "keystore $KS missing"; exit 1; }
"$BT/apksigner" sign --ks "$KS" --ks-pass "pass:$KPW" --key-pass "pass:$KPW" --ks-key-alias animit \
  --out build/animit-remote.apk build/aligned.apk
"$BT/apksigner" verify build/animit-remote.apk
ls -lh build/animit-remote.apk
