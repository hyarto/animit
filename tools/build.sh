#!/bin/bash
# cross-compile dit_run for the 8Gen3 board (glibc aarch64) with zig (venv has ziglang). run on dev.
cd ~/qnnproject/work/animit/runner
S=$HOME/qnnproject/qairt/2.53.40.261203/include/QNN
~/qnnproject/work/venv/bin/python -m ziglang c++ -target aarch64-linux-gnu.2.35 -O2 -std=c++17 -I$S -I$S/HTP -I$S/System dit_run.cpp -o dit_run -ldl -lpthread
