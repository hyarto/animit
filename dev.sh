#!/usr/bin/env bash
# dev.sh '<cmd>'  在 dev linux (dev@100.104.234.78:2201) 上执行。
# 沙箱直连 dev:2201 不通 (tailscale 走 DERP 时 TCP 超时), 所以经 Mac 的 nc 做 ProxyCommand。
. ~/.ts-tools/env
export SSHPASS="$SSH_PASS"   # Mac 的密码, 给 ProxyCommand 里的 sshpass -e 用
exec sshpass -p "${DEV_PASS:?set DEV_PASS (dev machine password)}" ssh -p 2201 \
  -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null \
  -o ServerAliveInterval=15 -o LogLevel=ERROR -o ConnectTimeout=40 \
  -o "ProxyCommand=sshpass -e ssh -o StrictHostKeyChecking=accept-new -o LogLevel=ERROR $SSH_USER@$SSH_HOST nc %h %p" \
  dev@100.104.234.78 "$@"
