#!/bin/bash
# run_bg.sh, after waiting (up to 10 min) for the harness lock to be free; the run itself is still capped at 295 s
HERE="$(cd "$(dirname "$0")" && pwd)"
for i in $(seq 1 120); do
	[ -d "$HERE/../results/.harness.lock" ] || break
	sleep 5
done
timeout 295 bash "$HERE/run_bg.sh" "$@"
