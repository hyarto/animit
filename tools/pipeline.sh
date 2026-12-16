#!/bin/bash
# pipeline.sh <cfgN> <onnx file in out/cfgN/> <tag> [extra qairt-converter args...]
#   ONNX -> DLC (<tag>.dlc, graph name = <tag>) -> V75 context (out/cfgN/qnn/ctx/<tag>_v75.bin) -> phone:/data/animit/cfgN/
set -e
. ~/qnnproject/work/animit/env.sh
cd ~/qnnproject/work/animit
N=$1; ONNX=$2; TAG=$3; shift 3
mkdir -p out/$N/qnn/ctx cfg
echo "== convert"; time qairt-converter --input_network out/$N/$ONNX --output_path out/$N/qnn/$TAG.dlc --float_bitwidth 16 --preserve_io_datatype "$@" 2>&1 | grep -E "ERROR|CONVERSION_SUCCESS|Total MACs|Total Params"
sed "s/dit_fp16/$TAG/" cfg/htp_v75.json > cfg/htp_v75_$TAG.json
sed "s#htp_v75.json#htp_v75_$TAG.json#" cfg/ext_v75.json > cfg/ext_v75_$TAG.json
echo "== compile"; ./compile.sh $N $TAG cfg/ext_v75_$TAG.json > out/$N/qnn/compile_$TAG.log 2>&1; tail -4 out/$N/qnn/compile_$TAG.log | grep -E "COMPILE_RC|real"
ls -la out/$N/qnn/ctx/${TAG}_v75.bin
B=~/qnnproject/work/bin
$B/phone "mkdir -p /data/animit/$N"
echo "== deploy"; $B/phonescp out/$N/qnn/ctx/${TAG}_v75.bin /data/animit/$N/
echo PIPELINE_DONE
