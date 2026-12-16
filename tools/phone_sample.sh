#!/bin/sh
# 真机上运行: phone_sample.sh <cfgN> <steps> <outdir> [n=10] [perf=burst] [extra...]
# 例: sh /data/animit/phone_sample.sh cfg12 12 s12 10 burst --dump
D=/data/animit/$1; S=$2; O=$3; N=${4:-10}; P=${5:-burst}; shift 5 2>/dev/null
cd $D; mkdir -p $O
export LD_LIBRARY_PATH=/data/dlss_v75/lib ADSP_LIBRARY_PATH="/data/dlss_v75/lib;/usr/lib/rfsa/adsp"
/data/animit/dit_run sample --ctx dit_hc_of_v75.bin --lib /data/dlss_v75/lib/libQnnHtp.so --sys /data/dlss_v75/lib/libQnnSystem.so \
  --steps $S --noise data/noise.raw --global data/global.raw --local data/local.raw --cond-bin data/cond.bin --vbias data/vbias.bin \
  --out $O --n $N --perf $P "$@" 2>&1 | grep -v -e rpcmem -e "m_mutex"
