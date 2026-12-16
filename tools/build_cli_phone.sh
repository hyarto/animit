#!/usr/bin/env bash
# Cross-compile app/jni core + CLI for an aarch64 *glibc* Linux board (zig), same code as the Android app. Run where zig + QAIRT exist.
set -e; cd "$(dirname "$0")/../app/jni"; S=${QNN_INC:?QAIRT include/QNN dir}
${ZIGPY:-python3} -m ziglang c++ -target aarch64-linux-gnu.2.35 -O2 -std=c++17 -I$S -I$S/HTP -I$S/System animit_core.cpp animit_cli.cpp -o animit_cli -ldl -lpthread
