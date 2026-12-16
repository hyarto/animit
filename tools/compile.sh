#!/bin/bash
# compile.sh <name(cfg6)> <dlc-basename(dit_fp16)> [htp cfg json] -> out/<name>/qnn/ctx/<dlc-basename>_v75.bin
. ~/qnnproject/work/animit/env.sh
cd ~/qnnproject/work/animit
N=$1; D=$2; EXT=${3:-cfg/ext_v75.json}
mkdir -p out/$N/qnn/ctx
time qnn-context-binary-generator --backend $QAIRT_SDK_ROOT/lib/x86_64-linux-clang/libQnnHtp.so --model $QAIRT_SDK_ROOT/lib/x86_64-linux-clang/libQnnModelDlc.so --dlc_path out/$N/qnn/$D.dlc --binary_file ${D}_v75 --output_dir out/$N/qnn/ctx --config_file $EXT --log_level info
echo COMPILE_RC=$?
