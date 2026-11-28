#!/bin/bash
# runs a harness script (Big Globe or not) while nvidia-smi logs the GPU clock / load / P-state every 100 ms
# usage: tools/run_gpulog.sh bg|plain <label> <script> [timeoutSec]   -> results dir gets gpulog.csv
HERE="$(cd "$(dirname "$0")" && pwd)"
LOG="$HERE/../results/gpulog-$$.csv"
nvidia-smi --query-gpu=timestamp,clocks.gr,clocks.mem,utilization.gpu,pstate,power.draw,memory.used --format=csv,noheader -lms 100 > "$LOG" &
SMI=$!
if [ "$1" = bg ]; then
	d=$(bash "$HERE/run_bg.sh" "$2" "$3" "${4:-280}")
else
	pwsh -NoProfile -File "$HERE/run.ps1" -Label "$2" -Script "$3" -TimeoutSec "${4:-280}" 2>&1 | tail -1 >&2
	d=$(ls -td "$HERE/../results/"*"-$2" | head -1)
fi
kill $SMI 2>/dev/null
taskkill //F //IM nvidia-smi.exe >/dev/null 2>&1
mv "$LOG" "$d/gpulog.csv"
echo "$d"
