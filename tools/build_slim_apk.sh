#!/usr/bin/env bash
# Installable APK without NDK/QAIRT, for UI feel-checks on a phone. Local NPU SR is unavailable
# (LocalSrNative tolerates the missing library); everything else works.
# Same package + debug key as the full build, so it upgrades in place and keeps app data.
# Output: app/build/animit-remote-slim.apk
set -eo pipefail
SDK=${ANDROID_HOME:-$HOME/android-sdk}; BT=$SDK/build-tools/34.0.0; AJ=$SDK/platforms/android-34/android.jar
cd "$(dirname "$0")/../app"; mkdir -p build; O=$(mktemp -d); trap 'rm -rf $O' EXIT
"$BT/aapt2" compile --dir res -o "$O/res.zip"
"$BT/aapt2" link -I "$AJ" --manifest AndroidManifest.xml --auto-add-overlay -R "$O/res.zip" \
  --min-sdk-version 29 --target-sdk-version 34 -o "$O/base.apk"
javac -encoding UTF-8 --release 11 -Xlint:-options -nowarn -cp "$AJ" -d "$O/c" $(find src -name '*.java')
"$BT/d8" --release --min-api 29 --lib "$AJ" --output "$O" $(find "$O/c" -name '*.class')
(cd "$O" && zip -q base.apk classes.dex)
"$BT/zipalign" -f -p 4 "$O/base.apk" "$O/aligned.apk"
"$BT/apksigner" sign --ks ../keystore/animit-debug.keystore --ks-pass pass:android --key-pass pass:android \
  --ks-key-alias animit --out build/animit-remote-slim.apk "$O/aligned.apk"
"$BT/apksigner" verify build/animit-remote-slim.apk
ls -lh build/animit-remote-slim.apk
