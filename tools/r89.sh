#!/bin/bash
# R89 runs (the End, eh-user-34): the save is put back from the warm snapshot first, so every run starts from the same world
# (eh-user-34-snap: a copy of a play world after one pass of r88_base).
# usage: tools/r88.sh <label> <script> [timeoutSec]
H="${PRISM_INSTANCES:-$APPDATA/PrismLauncher/instances}/eh-harness/minecraft/saves"
[ -d "$H/eh-user-34-snap" ] || { echo "no snapshot $H/eh-user-34-snap" >&2; exit 2; }
rm -rf "$H/eh-user-34" && cp -r "$H/eh-user-34-snap" "$H/eh-user-34" || exit 2
exec bash "$(dirname "$0")/run_user.sh" "$1" "$2" "${3:-250}"
