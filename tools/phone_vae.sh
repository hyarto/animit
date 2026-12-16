#!/bin/sh
# 真机上: phone_vae.sh exec|bench [--n 50]   (/data/animit/vae/{vae_v75.bin,in/lat.raw}; in/lat.raw = fp32 [1,32,36,24] NCHW)
cd /data/animit/vae
export LD_LIBRARY_PATH=/data/dlss_v75/lib ADSP_LIBRARY_PATH="/data/dlss_v75/lib;/usr/lib/rfsa/adsp"
M=$1; shift
/data/animit/dit_run $M --ctx vae_v75.bin --lib /data/dlss_v75/lib/libQnnHtp.so --sys /data/dlss_v75/lib/libQnnSystem.so --in in --out out "$@" 2>&1 | grep -v -e rpcmem -e m_mutex
