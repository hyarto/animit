#!/usr/bin/env bash
# Copy QNN headers + Android/V75 runtime libs from a QAIRT 2.53 SDK dir (ctx binaries are bound to this SDK version!)
#   tools/fetch_qnn_libs.sh /path/to/qairt/2.53.40.261203
set -e; Q=${1:?QAIRT dir}; cd "$(dirname "$0")/.."; mkdir -p qnn/lib/aarch64-android qnn/lib/hexagon-v75/unsigned
cp -r $Q/include qnn/
for f in libQnnHtp libQnnHtpV75Stub libQnnSystem; do cp $Q/lib/aarch64-android/$f.so qnn/lib/aarch64-android/; done
cp $Q/lib/hexagon-v75/unsigned/libQnnHtpV75Skel.so qnn/lib/hexagon-v75/unsigned/
