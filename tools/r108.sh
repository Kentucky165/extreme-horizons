#!/bin/bash
# R108 runs: a fresh flat world gets a redstone door and a fried rice farm as structure templates (copied into
# the new save's generated folder as soon as the save exists), then the script places them and looks at their LODs.
# usage: tools/r108.sh <old|new> [timeoutSec]
# the two .nbt files are looked up in EH_SCHEMATICS (default: the play instance's schematics folder, EH_PLAY_INSTANCE)
HERE="$(cd "$(dirname "$0")" && pwd)"
PRISM_INSTANCES="${PRISM_INSTANCES:-$APPDATA/PrismLauncher/instances}"
SCHEMATICS="${EH_SCHEMATICS:-$PRISM_INSTANCES/${EH_PLAY_INSTANCE:-eh-play}/minecraft/schematics}"
SAVE="$PRISM_INSTANCES/eh-harness/minecraft/saves/eh-rs$2-$1"
DOOR="$SCHEMATICS/5x5_tunnel_door_v2.nbt"
FARM="$SCHEMATICS/fried_rice_farm.nbt"
[ -f "$DOOR" ] && [ -f "$FARM" ] || { echo "schematics missing" >&2; exit 2; }
(
	for i in $(seq 1 200); do
		if [ -d "$SAVE" ]; then
			for sub in structures structure; do
				mkdir -p "$SAVE/generated/minecraft/$sub"
				cp "$DOOR" "$SAVE/generated/minecraft/$sub/door.nbt"
				cp "$FARM" "$SAVE/generated/minecraft/$sub/farm.nbt"
			done
			break
		fi
		sleep 0.5
	done
) &
bash "$HERE/run_user.sh" "rs$1" "r108_$1" "${3:-265}"
wait
