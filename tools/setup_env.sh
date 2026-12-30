#!/usr/bin/env bash
# One-shot toolchain bootstrap for a fresh cloud sandbox (no root needed):
# JDK 17, Android platform 34 + build-tools 34.0.0, Maven (for tools/snapshot).
#   bash tools/setup_env.sh && . ~/.animit-env
set -eo pipefail
ROOT=${ANIMIT_TOOLS:-$HOME/.animit-tools}; mkdir -p "$ROOT"; cd "$ROOT"
if [ ! -x jdk/bin/javac ]; then
  curl -sSfL -o jdk.tgz "https://api.adoptium.net/v3/binary/latest/17/ga/linux/x64/jdk/hotspot/normal/eclipse"
  mkdir -p jdk && tar xzf jdk.tgz -C jdk --strip-components=1 && rm jdk.tgz
fi
export JAVA_HOME=$ROOT/jdk PATH=$ROOT/jdk/bin:$PATH
if [ ! -d sdk/platforms/android-34 ] || [ ! -d sdk/build-tools/34.0.0 ]; then
  curl -sSfL -o clt.zip https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip
  rm -rf sdk/cmdline-tools && mkdir -p sdk/cmdline-tools && unzip -q clt.zip -d sdk/cmdline-tools && rm clt.zip
  mv sdk/cmdline-tools/cmdline-tools sdk/cmdline-tools/latest
  set +o pipefail
  yes | sdk/cmdline-tools/latest/bin/sdkmanager --sdk_root="$ROOT/sdk" "platforms;android-34" "build-tools;34.0.0" >/dev/null
  set -o pipefail
fi
if ! command -v mvn >/dev/null && [ ! -x maven/bin/mvn ]; then
  mkdir -p maven
  curl -sSfL https://archive.apache.org/dist/maven/maven-3/3.9.9/binaries/apache-maven-3.9.9-bin.tar.gz \
    | tar xz -C maven --strip-components=1
fi
cat > "$HOME/.animit-env" <<ENV
export JAVA_HOME=$ROOT/jdk ANDROID_HOME=$ROOT/sdk PATH=$ROOT/jdk/bin:$ROOT/maven/bin:\$PATH
ENV
echo "ready: . ~/.animit-env"
