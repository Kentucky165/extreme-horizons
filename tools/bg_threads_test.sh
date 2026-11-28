#!/bin/bash
# runs bg_fly with Big Globe's worldgen threads set to $1 in eh-harness's Big Globe config, restored afterwards
set -u
HERE="$(cd "$(dirname "$0")" && pwd)"
CFG="${PRISM_INSTANCES:-$APPDATA/PrismLauncher/instances}/eh-harness/minecraft/config/bigglobe/Big Globe.json5"
cp "$CFG" "$CFG.eh-backup"
trap 'mv -f "$CFG.eh-backup" "$CFG"' EXIT
sed -i "s/\"Threads\": [0-9]*,/\"Threads\": $1,/" "$CFG"
grep -n '"Threads"' "$CFG" >&2
bash "$HERE/run_bg.sh" "bgthr$1" bg_fly 290
