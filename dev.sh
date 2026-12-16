#!/usr/bin/env bash
# dev.sh '<cmd>'  在 dev linux (dev@100.104.234.78:2201) 上执行。需要 DEV_PASS=<dev 密码> (不入库)。
# 先试直连 (tailscale 直连/DERP 有时可用); 不通 (超时) 就经 Mac 的 nc 做 ProxyCommand。
. ~/.ts-tools/env
OPTS=(-p 2201 -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null -o ServerAliveInterval=15 -o LogLevel=ERROR)
export SSHPASS="$SSH_PASS"   # Mac 的密码, 给 ProxyCommand 里的 sshpass -e 用
P="${DEV_PASS:?set DEV_PASS (dev machine password)}"
if [ -z "$DEV_VIA_MAC" ] && sshpass -p "$P" ssh "${OPTS[@]}" -o ConnectTimeout=15 dev@100.104.234.78 true </dev/null 2>/dev/null; then
  exec sshpass -p "$P" ssh "${OPTS[@]}" dev@100.104.234.78 "$@"
fi
exec sshpass -p "$P" ssh "${OPTS[@]}" -o ConnectTimeout=40 \
  -o "ProxyCommand=sshpass -e ssh -o StrictHostKeyChecking=accept-new -o LogLevel=ERROR $SSH_USER@$SSH_HOST nc %h %p" \
  dev@100.104.234.78 "$@"
