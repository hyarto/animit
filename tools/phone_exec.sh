#!/bin/sh
# usage: phone_exec.sh <mode> <ctx-rel-to-/data/animit/cfg6> [extra args...]
cd /data/animit/cfg6
export LD_LIBRARY_PATH=/data/dlss_v75/lib ADSP_LIBRARY_PATH="/data/dlss_v75/lib;/usr/lib/rfsa/adsp"
M=$1; C=$2; shift 2
/data/animit/dit_run $M --ctx $C --lib /data/dlss_v75/lib/libQnnHtp.so --sys /data/dlss_v75/lib/libQnnSystem.so "$@" 2>&1 | grep -v rpcmem
