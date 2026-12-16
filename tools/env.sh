# source ~/qnnproject/work/animit/env.sh   (QAIRT converter env + x86 runtime libs)
export QAIRT_SDK_ROOT=$HOME/qnnproject/qairt/2.53.40.261203
export SNPE_ROOT=$QAIRT_SDK_ROOT QNN_SDK_ROOT=$QAIRT_SDK_ROOT
export PATH=$HOME/qnnproject/work/animit/qenv/bin:$QAIRT_SDK_ROOT/bin/x86_64-linux-clang:$PATH
export PYTHONPATH=$QAIRT_SDK_ROOT/lib/python:${PYTHONPATH:-}
export LD_LIBRARY_PATH=$QAIRT_SDK_ROOT/lib/x86_64-linux-clang:$HOME/qnnproject/work/libcxx/root/usr/lib/x86_64-linux-gnu:${LD_LIBRARY_PATH:-}
