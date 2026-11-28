#!/bin/bash
# runs a harness script with Big Globe installed in eh-harness for that run only. Big Globe declares Terralith
# incompatible, so Terralith is moved aside for the run and put back afterwards (also on failure).
# usage: tools/run_bg.sh <label> <script (tools/scripts/<name>.txt)> [timeoutSec]
set -u
HERE="$(cd "$(dirname "$0")" && pwd)"
PRISM_INSTANCES="${PRISM_INSTANCES:-$APPDATA/PrismLauncher/instances}"
MC="$PRISM_INSTANCES/eh-harness/minecraft"
ASIDE="$MC/mods-aside-bigglobe-test"
# one run at a time (run.ps1's lock, taken here before the mods are touched): busy = fail at once, try again later
LOCK="$HERE/../results/.harness.lock"
if [ -d "$LOCK" ] && [ $(( $(date +%s) - $(stat -c %Y "$LOCK") )) -gt 330 ]; then rm -rf "$LOCK"; fi
if ! mkdir "$LOCK" 2>/dev/null; then
	echo "harness busy: another run holds $LOCK - try again in a minute" >&2
	exit 3
fi
mkdir -p "$ASIDE"
restore() {
	rm -f "$MC/mods/zz-bigglobe-test.jar" "$MC/mods/"zz-user-*.jar
	for j in "$ASIDE"/*.jar; do
		[ -e "$j" ] && mv "$j" "$MC/mods/"
	done
	rmdir "$ASIDE" 2>/dev/null
	rm -rf "$LOCK"
}
trap restore EXIT
for j in "$MC/mods/"Terralith*.jar; do
	[ -e "$j" ] && mv "$j" "$ASIDE/"
done
cp "$HERE/../mod/libs/bigglobe.jar" "$MC/mods/zz-bigglobe-test.jar"
# the rest of the play instance's mod set (EH_PLAY_INSTANCE: zoom mod + its config lib, Lithosphere datapack, ...)
USER_MODS="$PRISM_INSTANCES/${EH_PLAY_INSTANCE:-eh-play}/minecraft/mods"
# cloth-config: without it Big Globe ignores its config file (Threads 20 -> its default pool of 8 worker threads);
# waystones + balm: worldgen structures of their own
for j in "$USER_MODS"/lithosphere-*.jar "$USER_MODS"/yet_another_config_lib_v3-*.jar "$USER_MODS"/zoomify-*.jar "$USER_MODS"/cloth-config-*.jar 	"$USER_MODS"/balm-*.jar "$USER_MODS"/waystones-*.jar "$USER_MODS"/shogi-*.jar; do
	[ -e "$j" ] && cp "$j" "$MC/mods/zz-user-$(basename "$j")"
done
pwsh -NoProfile -File "$HERE/run.ps1" -LockHeld -Label "BG_$1" -Script "$2" -TimeoutSec "${3:-280}" "${@:4}" 2>&1 | tail -1 >&2
ls -td "$HERE/../results/"*"BG_$1" | head -1
