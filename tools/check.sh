#!/usr/bin/env bash
# compile check: resources + manifest + javac + d8 (no NDK)
set -eo pipefail
SDK=${ANDROID_HOME:-$HOME/android-sdk}; BT=$SDK/build-tools/34.0.0; AJ=$SDK/platforms/android-34/android.jar
cd "$(dirname "$0")/../app"; O=$(mktemp -d)
$BT/aapt2 compile --dir res -o $O/res.zip
$BT/aapt2 link -I $AJ --manifest AndroidManifest.xml --auto-add-overlay -R $O/res.zip --min-sdk-version 29 --target-sdk-version 34 -o $O/base.apk
javac -encoding UTF-8 --release 11 -Xlint:-options -cp $AJ -d $O/c $(find src -name '*.java') 2>&1 | { grep -v '^Note' || true; }
$BT/d8 --release --min-api 29 --lib $AJ --output $O $(find $O/c -name '*.class')
test -f $O/classes.dex && echo "BUILD OK"
rm -rf $O
