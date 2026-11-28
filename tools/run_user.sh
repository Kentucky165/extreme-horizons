#!/bin/bash
# runs a harness script in eh-harness with the mod set of the play instance (EH_PLAY_INSTANCE, default "eh-play"; noise
# worlds: Tectonic + Lithosphere + Waystones ...), for that run only: mods the harness has and the play instance has not
# are moved aside, the play instance's other mods are copied in as zz-user-*.jar; everything is put back afterwards
# (also on failure). Prism instances: PRISM_INSTANCES, default %APPDATA%/PrismLauncher/instances.
# usage: tools/run_user.sh <label> <script (tools/scripts/<name>.txt)> [timeoutSec] [-NoInstall ...]
set -u
HERE="$(cd "$(dirname "$0")" && pwd)"
PRISM_INSTANCES="${PRISM_INSTANCES:-$APPDATA/PrismLauncher/instances}"
MC="$PRISM_INSTANCES/eh-harness/minecraft"
USER_MODS="$PRISM_INSTANCES/${EH_PLAY_INSTANCE:-eh-play}/minecraft/mods"
ASIDE="$MC/mods-aside-user-test"
LOCK="$HERE/../results/.harness.lock"
if [ -d "$LOCK" ] && [ $(( $(date +%s) - $(stat -c %Y "$LOCK") )) -gt 330 ]; then rm -rf "$LOCK"; fi
if ! mkdir "$LOCK" 2>/dev/null; then
	echo "harness busy: another run holds $LOCK - try again in a minute" >&2
	exit 3
fi
mkdir -p "$ASIDE"
restore() {
	rm -f "$MC/mods/"zz-user-*.jar
	for j in "$ASIDE"/*.jar; do
		[ -e "$j" ] && mv "$j" "$MC/mods/"
	done
	rmdir "$ASIDE" 2>/dev/null
	rm -rf "$LOCK"
}
trap restore EXIT
# a mod's name without its version: everything before the first digit that follows a separator
base() { basename "$1" | sed -E 's/[-_ (]+v?[0-9].*$//' | tr 'A-Z' 'a-z'; }
declare -A USER_HAS
for j in "$USER_MODS"/*.jar; do
	[ -e "$j" ] && USER_HAS["$(base "$j")"]=1
done
declare -A HARNESS_HAS
for j in "$MC/mods/"*.jar; do
	[ -e "$j" ] || continue
	b="$(base "$j")"
	case "$b" in extremehorizons*) continue ;; esac
	# EH_SKIP_MOD: a mod left out of this run altogether (Vast Caverns' tests bring their own build, or none)
	if [ -z "${USER_HAS[$b]:-}" ] || [ "$b" = "${EH_SKIP_MOD:-}" ]; then
		mv "$j" "$ASIDE/"
	else
		HARNESS_HAS["$b"]=1
	fi
done
for j in "$USER_MODS"/*.jar; do
	[ -e "$j" ] || continue
	b="$(base "$j")"
	case "$b" in extremehorizons*) continue ;; esac
	if [ -z "${HARNESS_HAS[$b]:-}" ] && [ "$b" != "${EH_SKIP_MOD:-}" ]; then
		cp "$j" "$MC/mods/zz-user-$(basename "$j")"
	fi
done
# EH_EXTRA_JAR: one more mod for this run only (Vast Caverns' tests: its freshly built jar)
if [ -n "${EH_EXTRA_JAR:-}" ]; then cp "$EH_EXTRA_JAR" "$MC/mods/zz-user-extra-test.jar"; fi
# EH_EXTRA_DIRS: every jar in these folders (separated by ';'), for this run only (R140: other mods' performance)
if [ -n "${EH_EXTRA_DIRS:-}" ]; then
	IFS=';' read -ra XD <<< "$EH_EXTRA_DIRS"
	for d in "${XD[@]}"; do
		for j in "$d"/*.jar; do
			[ -e "$j" ] && cp "$j" "$MC/mods/zz-user-extra-$(basename "$j")"
		done
	done
fi
pwsh -NoProfile -File "$HERE/run.ps1" -LockHeld -Label "U_$1" -Script "$2" -TimeoutSec "${3:-280}" "${@:4}" 2>&1 | tail -1 >&2
ls -td "$HERE/../results/"*"U_$1" | head -1
