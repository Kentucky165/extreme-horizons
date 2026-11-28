#!/bin/bash
# R140: a harness run of the play instance's mod set (run_user.sh) plus other mods from results/modtest/jars (with their dependencies)
# usage: tools/modtest.sh <label> <script> [mod ...]   (mod = a folder name under results/modtest/jars; none = baseline)
HERE="$(cd "$(dirname "$0")" && pwd)"
J="$HERE/../results/modtest/jars"
label="$1"; script="$2"; shift 2
dirs=""
add() { dirs="${dirs:+$dirs;}$J/$1"; }
for m in "$@"; do
	add "$m"
	case "$m" in
		structure-layout-optimizer) add resourceful-config ;;
		zfastnoise) add zconfig ;;
		particle-core) add fzzy-config ;;
	esac
done
# EH_BUSY_PROCESSES: a regex of process names (other games) that must not be running during a run; empty = no check
if [ -n "${EH_BUSY_PROCESSES:-}" ] && tasklist 2>/dev/null | grep -q -i -E "$EH_BUSY_PROCESSES"; then echo "A GAME IS OPEN - not running" >&2; exit 1; fi
# anything else busy on the GPU (another game): wait for it, the numbers would be junk
u=$(nvidia-smi --query-gpu=utilization.gpu --format=csv,noheader,nounits 2>/dev/null | head -1 | tr -d ' ')
if [ -n "$u" ] && [ "$u" -gt 30 ]; then echo "GPU BUSY ($u%) - not running" >&2; exit 1; fi
EH_EXTRA_DIRS="$dirs" exec bash "$HERE/r46.sh" "$label" "$script" 290
