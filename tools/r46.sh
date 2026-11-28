#!/bin/bash
# runs with a fresh copy of eh-user-46 (a copy of a play world, Vast Caverns 2.1.0;
# the player high over a snowy plain) and the play instance's mod set (run_user.sh)
# usage: tools/r46.sh <label> <script> [timeoutSec]
H="${PRISM_INSTANCES:-$APPDATA/PrismLauncher/instances}/eh-harness/minecraft/saves"
[ -d "$H/eh-user-46-snap" ] || { echo "no snapshot $H/eh-user-46-snap" >&2; exit 2; }
if [ "$(tasklist //FI "IMAGENAME eq javaw.exe" | grep -c javaw)" -ne 0 ]; then echo "GAME OPEN - not running" >&2; exit 1; fi
rm -rf "$H/eh-user-46" && cp -r "$H/eh-user-46-snap" "$H/eh-user-46" || exit 2
exec bash "$(dirname "$0")/run_user.sh" "$1" "$2" "${3:-250}"
