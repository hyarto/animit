#!/usr/bin/env bash
# Build libanimit.so (arm64-v8a, Android API 26) with the bare NDK clang -- no cmake/gradle needed.
set -e
cd "$(dirname "$0")"
NDK=${ANDROID_NDK:-$HOME/android-sdk/ndk/27.0.12077973}
CXX=$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android26-clang++
Q=${QNN_INC:-../qnn/include/QNN}
JI=${JAVA_HOME:-/usr/lib/jvm/java-17-openjdk-amd64}/include
mkdir -p build/jniLibs/arm64-v8a
$CXX -shared -fPIC -O2 -std=c++17 -fvisibility=hidden -Wall -Wno-unused-function -I$Q -I$Q/HTP -I$Q/System -I$JI -I$JI/linux \
  jni/animit_core.cpp jni/animit_jni.cpp -o build/jniLibs/arm64-v8a/libanimit.so -llog -ldl -static-libstdc++ -Wl,-z,max-page-size=16384
$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip --strip-unneeded build/jniLibs/arm64-v8a/libanimit.so
ls -la build/jniLibs/arm64-v8a/libanimit.so
