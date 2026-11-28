#!/bin/bash
# R100 runs (eh-user-40, a copy of a play world): the save is put back from the warm snapshot first, so every run starts from the same world
# (eh-user-40-snap: a copy of a play world after one pass of r88_base).
# usage: tools/r88.sh <label> <script> [timeoutSec]
H="${PRISM_INSTANCES:-$APPDATA/PrismLauncher/instances}/eh-harness/minecraft/saves"
[ -d "$H/eh-user-40-snap" ] || { echo "no snapshot $H/eh-user-40-snap" >&2; exit 2; }
rm -rf "$H/eh-user-40" && cp -r "$H/eh-user-40-snap" "$H/eh-user-40" || exit 2
exec bash "$(dirname "$0")/run_user.sh" "$1" "$2" "${3:-250}"
