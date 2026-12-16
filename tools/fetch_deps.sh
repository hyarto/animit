#!/usr/bin/env bash
# Download LiteRT (TFLite) AARs and unpack them into deps/x1 (litert) and deps/x2 (litert-api).
set -e; cd "$(dirname "$0")/.."; mkdir -p deps; cd deps
V=1.4.1; M=https://dl.google.com/dl/android/maven2/com/google/ai/edge/litert
curl -fsSL -o litert.aar $M/litert/$V/litert-$V.aar; curl -fsSL -o litert-api.aar $M/litert-api/$V/litert-api-$V.aar
rm -rf x1 x2; mkdir x1 x2; unzip -qo litert.aar -d x1; unzip -qo litert-api.aar -d x2; ls x1/jni/arm64-v8a
