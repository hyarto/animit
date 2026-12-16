#!/usr/bin/env bash
# 极简 Android 工具链安装 (沙箱, Debian12 x86_64): JDK17 + cmdline-tools + platform-34 + build-tools 34 + NDK r27 + cmake
set -e
export ANDROID_HOME=$HOME/android-sdk
sudo apt-get install -y -qq openjdk-17-jdk-headless cmake ninja-build >/dev/null
mkdir -p $ANDROID_HOME; cd $ANDROID_HOME
if [ ! -d cmdline-tools/latest ]; then
  curl -fsSL https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip -o clt.zip
  unzip -q clt.zip && mkdir -p cmdline-tools/latest && mv cmdline-tools/bin cmdline-tools/lib cmdline-tools/NOTICE.txt cmdline-tools/source.properties cmdline-tools/latest/ && rm clt.zip
fi
yes | cmdline-tools/latest/bin/sdkmanager --licenses >/dev/null 2>&1 || true
cmdline-tools/latest/bin/sdkmanager "platforms;android-34" "build-tools;34.0.0" "ndk;27.0.12077973" "platform-tools"
echo ANDROID_TOOLS_DONE
