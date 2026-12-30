#!/usr/bin/env bash
# Off-device screenshots via Robolectric native graphics. Output: $SNAP_OUT (default /tmp/snaps)
# Needs: JDK17, maven, $ANDROID_HOME (see tools/check.sh). First run downloads ~250 MB into $SNAP_DEPS.
set -eo pipefail
HERE=$(cd "$(dirname "$0")" && pwd); APP=$HERE/../../app
DEPS=${SNAP_DEPS:-$HOME/.cache/animit-snap}; export SNAP_OUT=${SNAP_OUT:-/tmp/snaps}
SDK=${ANDROID_HOME:-$HOME/android-sdk}; BT=$SDK/build-tools/34.0.0; AJ=$SDK/platforms/android-34/android.jar
ALL="14-robolectric-10818077-i7 15-robolectric-12650502-i7"
mkdir -p "$DEPS" "$SNAP_OUT"
if [ ! -f "$DEPS/.ok" ]; then
  cp "$HERE/pom.xml" "$DEPS/"
  (cd "$DEPS" && mvn -B -q dependency:copy-dependencies -DoutputDirectory="$DEPS/lib")
  for a in "$DEPS"/lib/*.aar; do unzip -qo "$a" classes.jar -d "$DEPS/x"; mv "$DEPS/x/classes.jar" "${a%.aar}.jar"; rm "$a"; done
  mkdir -p "$DEPS/all"
  for v in $ALL; do n=android-all-instrumented-$v.jar
    curl -sSfLo "$DEPS/all/$n" "https://repo.maven.apache.org/maven2/org/robolectric/android-all-instrumented/$v/$n"
  done
  touch "$DEPS/.ok"
fi
O=$(mktemp -d); trap 'rm -rf $O' EXIT
"$BT/aapt2" compile --dir "$APP/res" -o "$O/res.zip"
"$BT/aapt2" link -I "$AJ" --manifest "$APP/AndroidManifest.xml" --auto-add-overlay -R "$O/res.zip" --min-sdk-version 29 --target-sdk-version 34 -o "$O/res.apk"
mkdir -p "$O/c/com/android/tools"
printf 'android_merged_manifest=%s\nandroid_resource_apk=%s\nandroid_custom_package=com.hyarto.animit.remote\n' \
  "$APP/AndroidManifest.xml" "$O/res.apk" > "$O/c/com/android/tools/test_config.properties"
CP="$(ls "$DEPS"/lib/*.jar | tr '\n' ':')"
javac -encoding UTF-8 -nowarn -d "$O/c" -cp "$CP$AJ" $(find "$APP/src" -name '*.java') "$HERE/SnapTest.java" 2>&1 | { grep -v '^Note' || true; }
java -Xmx900m -Drobolectric.offline=true -Drobolectric.dependency.dir="$DEPS/all" \
  -cp "$O/c:$CP$AJ" org.junit.runner.JUnitCore com.hyarto.animit.remote.SnapTest
ls "$SNAP_OUT"
