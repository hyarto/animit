#!/usr/bin/env bash
# Minimal APK pipeline (no gradle): native lib -> aapt2 -> javac -> d8 -> zip -> zipalign -> apksigner.   Output: build/animit.apk
set -e
cd "$(dirname "$0")"
SDK=${ANDROID_HOME:-$HOME/android-sdk}; BT=$SDK/build-tools/34.0.0; AJ=$SDK/platforms/android-34/android.jar
DEPS=../deps; QNN=../qnn
[ -f build/jniLibs/arm64-v8a/libanimit.so ] && [ -z "$REBUILD_NATIVE" ] || ./build_native.sh
rm -rf build/apk build/classes build/res.zip; mkdir -p build/apk build/classes
# resources + manifest + assets
$BT/aapt2 compile --dir res -o build/res.zip
$BT/aapt2 link -I $AJ --manifest AndroidManifest.xml -A assets -R build/res.zip --min-sdk-version 29 --target-sdk-version 34 \
  --version-code 21 --version-name 2.1.0 -o build/base.apk
# java -> dex
CP=$AJ:$DEPS/x1/classes.jar:$DEPS/x2/classes.jar
javac --release 11 -Xlint:-options -cp $CP -d build/classes $(find src -name '*.java')
$BT/d8 --release --min-api 29 --lib $AJ --output build/apk $(find build/classes -name '*.class') $DEPS/x1/classes.jar $DEPS/x2/classes.jar
# native libs
L=build/apk/lib/arm64-v8a; mkdir -p $L
cp build/jniLibs/arm64-v8a/libanimit.so $L/
cp $QNN/lib/aarch64-android/{libQnnHtp.so,libQnnHtpV75Stub.so,libQnnSystem.so} $L/
cp $QNN/lib/hexagon-v75/unsigned/libQnnHtpV75Skel.so $L/
cp $DEPS/x1/jni/arm64-v8a/libtensorflowlite_jni.so $L/
cp build/base.apk build/unsigned.apk
(cd build/apk && zip -qr ../unsigned.apk classes.dex lib)
$BT/zipalign -f -p 4 build/unsigned.apk build/aligned.apk
# signing key: committed in ../keystore (password in keystore.properties) so every build / machine signs with the SAME key
KS=${KEYSTORE:-../keystore/animit-debug.keystore}; KPW=${KEYSTORE_PASS:-android}
[ -f "$KS" ] || { echo "keystore $KS missing"; exit 1; }
$BT/apksigner sign --ks $KS --ks-pass pass:$KPW --key-pass pass:$KPW --ks-key-alias animit --out build/animit.apk build/aligned.apk
$BT/apksigner verify --verbose build/animit.apk | head -5
ls -la build/animit.apk
