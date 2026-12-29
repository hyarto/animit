#!/usr/bin/env bash
# Build libkfsr.so (arm64-v8a, Android API 29) with bare NDK clang++ (no Gradle/CMake).
set -euo pipefail
cd "$(dirname "$0")"
NDK=${ANDROID_NDK:-/home/dev/qnnproject/work/android-sdk/ndk/27.0.12077973}
CXX="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android29-clang++"
QAIRT=${QAIRT_SDK_ROOT:-/home/dev/qnnproject/qairt/2.53.40.261203}
Q="$QAIRT/include/QNN"
JI=${JAVA_HOME:-/usr/lib/jvm/java-17-openjdk-amd64}/include

mkdir -p build/jniLibs/arm64-v8a
"$CXX" -shared -fPIC -O3 -std=c++17 -fvisibility=hidden -Wall -Wno-unused-function -Wno-missing-braces \
  -I"$Q" -I"$Q/HTP" -I"$Q/System" -I"$JI" -I"$JI/linux" \
  jni/kf_sr_jni.cpp \
  -o build/jniLibs/arm64-v8a/libkfsr.so \
  -llog -ldl -lz -static-libstdc++ -Wl,-z,max-page-size=16384
"$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip" --strip-unneeded build/jniLibs/arm64-v8a/libkfsr.so
ls -lh build/jniLibs/arm64-v8a/libkfsr.so
