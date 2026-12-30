#!/usr/bin/env bash
# Before/after review sheets for UI work: renders <ref> (default HEAD) and the working tree,
# then writes /tmp/compare/<screen>.png (left = ref, right = now) for every screen that changed.
#   tools/snapshot/compare.sh [ref]        needs the run.sh toolchain + ImageMagick
set -eo pipefail
HERE=$(cd "$(dirname "$0")" && pwd); ROOT=$(cd "$HERE/../.." && pwd)
REF=${1:-HEAD}; OUT=${COMPARE_OUT:-/tmp/compare}; T=$(mktemp -d)
trap 'git -C "$ROOT" worktree remove --force "$T/ref" 2>/dev/null || true; rm -rf "$T"' EXIT
git -C "$ROOT" worktree add -q --detach "$T/ref" "$REF"
SNAP_OUT="$T/before" bash "$T/ref/tools/snapshot/run.sh" >"$T/before.log" 2>&1 || { tail -20 "$T/before.log"; exit 1; }
SNAP_OUT="$T/after" bash "$HERE/run.sh" >"$T/after.log" 2>&1 || { tail -20 "$T/after.log"; exit 1; }
rm -rf "$OUT"; mkdir -p "$OUT"
for f in "$T"/after/*.png; do
  n=$(basename "$f"); old="$T/before/$n"
  [ -f "$old" ] || { cp "$f" "$OUT/new_$n"; continue; }
  # the fake server picks a random port, so tiny differences are expected noise
  px=$(compare -metric AE -fuzz 2% "$old" "$f" null: 2>&1 || true)
  [ "${px%%[ .e]*}" -lt 200 ] 2>/dev/null && continue
  convert "$old" "$f" -background '#888888' -splice 12x0 +append "$OUT/$n"
done
ls "$OUT"
