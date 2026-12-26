#!/usr/bin/env bash
# Pure-Java APK build (no Gradle, no NDK): aapt2 -> javac -> d8 -> zip -> zipalign -> apksigner.
# Output: app/build/animit-remote.apk
set -e
cd "$(dirname "$0")"
SDK=${ANDROID_HOME:-$HOME/android-sdk}
BT=$SDK/build-tools/34.0.0
AJ=$SDK/platforms/android-34/android.jar

rm -rf build/apk build/classes build/res.zip build/base.apk build/unsigned.apk build/aligned.apk build/animit-remote.apk
mkdir -p build/apk build/classes

"$BT/aapt2" compile --dir res -o build/res.zip
"$BT/aapt2" link -I "$AJ" --manifest AndroidManifest.xml -R build/res.zip \
  --min-sdk-version 29 --target-sdk-version 34 \
  --version-code 11 --version-name 1.4.4 \
  -o build/base.apk

javac --release 11 -Xlint:-options -cp "$AJ" -d build/classes $(find src -name '*.java')
"$BT/d8" --release --min-api 29 --lib "$AJ" --output build/apk $(find build/classes -name '*.class')

cp build/base.apk build/unsigned.apk
(cd build/apk && zip -qr ../unsigned.apk classes.dex)
"$BT/zipalign" -f -p 4 build/unsigned.apk build/aligned.apk

KS=${KEYSTORE:-../keystore/animit-debug.keystore}
KPW=${KEYSTORE_PASS:-android}
[ -f "$KS" ] || { echo "keystore $KS missing"; exit 1; }
"$BT/apksigner" sign --ks "$KS" --ks-pass "pass:$KPW" --key-pass "pass:$KPW" --ks-key-alias animit \
  --out build/animit-remote.apk build/aligned.apk
"$BT/apksigner" verify --verbose build/animit-remote.apk | head -n 5
ls -lh build/animit-remote.apk
