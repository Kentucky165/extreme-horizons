#!/bin/bash
# fresh copy of a play world (EH_SOURCE_WORLD in the play instance EH_PLAY_INSTANCE), then the zoom timeline script:
# tools/zoomtest.sh <label> [script]
PRISM_INSTANCES="${PRISM_INSTANCES:-$APPDATA/PrismLauncher/instances}"
H="$PRISM_INSTANCES/eh-harness/minecraft/saves"
U="$PRISM_INSTANCES/${EH_PLAY_INSTANCE:-eh-play}/minecraft/saves/${EH_SOURCE_WORLD:-my-world}"
rm -rf "$H/eh-user-30" && cp -r "$U" "$H/eh-user-30" && rm -f "$H/eh-user-30/session.lock"
HERE="$(cd "$(dirname "$0")" && pwd)"
d=$(timeout 298 bash "$HERE/run_bg.sh" "$1" "${2:-r85_zt}" 290 2>&1 | tail -1)
echo "$d"
grep "RESULT waitlod\|zoom t=\|RESULT waitzoom" "$d/log.txt" | cut -c1-300
