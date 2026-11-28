#!/bin/bash
# runs with a fresh copy of eh-user-45 (a copy of a play world, made with Vast Caverns 2.0.0;
# the player stood at 249 -13 77 in a cavern) and the play instance's mod set (run_user.sh)
# usage: tools/r45.sh <label> <script> [timeoutSec]
H="${PRISM_INSTANCES:-$APPDATA/PrismLauncher/instances}/eh-harness/minecraft/saves"
[ -d "$H/eh-user-45-snap" ] || { echo "no snapshot $H/eh-user-45-snap" >&2; exit 2; }
if [ "$(tasklist //FI "IMAGENAME eq javaw.exe" | grep -c javaw)" -ne 0 ]; then echo "GAME OPEN - not running" >&2; exit 1; fi
rm -rf "$H/eh-user-45" && cp -r "$H/eh-user-45-snap" "$H/eh-user-45" || exit 2
exec bash "$(dirname "$0")/run_user.sh" "$1" "$2" "${3:-250}"
