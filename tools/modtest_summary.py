"""R140: one line per mod-comparison run (results/*U_mb_* / *U_mg_*): fps, flight, fresh real chunks, server gen, digests,
and anything in the log that looks like a mod problem.
usage: python tools/modtest_summary.py [label-substring ...]"""
import glob, os, re, sys

ROOT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "results")
PROBLEM = re.compile(r"(Mixin apply|InvalidInjection|InjectionError|MixinTransformerError|Critical injection|conflict|"
                     r"Exception|Caused by|ERROR\]|/ERROR|failed|incompatible)", re.I)
# known harmless lines in every run (seen in baselines)
NOISE = re.compile(r"(\[harness\]|sessionserver|Status: 429|Error loading class|LOD idle after|not necessarily an issue|Failed to load .*shader|Unable to resolve|realms|telemetry|Narrator|"
                   r"OpenAL|ALSA|Missing sound|unknown texture|Couldn't load|Could not authorize|YggdrasilServicesKeyInfo)", re.I)


def runs(filters):
    out = []
    for d in sorted(glob.glob(os.path.join(ROOT, "*U_m[bg]_*"))):
        name = os.path.basename(d)
        if filters and not any(f in name for f in filters):
            continue
        out.append(d)
    return out


def main():
    for d in runs(sys.argv[1:]):
        log = os.path.join(d, "latest.log")
        if not os.path.exists(log):
            print(os.path.basename(d), "(no log)")
            continue
        text = open(log, encoding="utf-8", errors="replace").read()
        cols = []
        for m in re.finditer(r"RESULT perf (\w+) frames=(\d+) avg=([\d.]+) fps \(([\d.]+) ms\) p50=[\d.]+ ms 1%low=([\d.]+) fps max=([\d.]+) ms.*?>16.7ms=(\d+) >33ms=(\d+)", text):
            k, frames, avg, _, low, mx, o16, o33 = m.groups()
            if k == "fl":
                cols.append(f"fl {avg}/{low}low max{mx} >16.7:{o16} >33:{o33}")
            else:
                cols.append(f"{k} {avg}")
        for m in re.finditer(r"RESULT waitreal (TIMEOUT )?(fresh\d?) ([\d.]+) s: client (\d+)/(\d+).*?server tick ([\d.]+) ms", text):
            cols.append(f"{m.group(2)} {'TIMEOUT ' if m.group(1) else ''}{m.group(3)}s")
        # frames the OS throttled (window minimized: vanilla's 10 fps) - the run's flight numbers are not usable then
        fl = os.path.join(d, "perf-fl.csv")
        if os.path.exists(fl):
            import csv
            rows = list(csv.DictReader(open(fl)))
            thr = sum(1 for r in rows if float(r.get("content_ms") or 0) >= 99)
            if thr:
                cols.append(f"MINIMIZED {thr} frames")
        for m in re.finditer(r"RESULT srvgen minecraft:(\w+): (\d+) chunks \((\d+) failed\) in ([\d.]+) s = ([\d.]+) chunks/s.*?tick avg ([\d.]+)(?:.*?digest (\w+))?", text):
            st, n, fail, s, rate, tick, dig = m.groups()
            cols.append(f"{st} {rate}/s" + (f" fail{fail}" if fail != "0" else "") + (f" #{dig[:8]}" if dig else ""))
        mods = re.search(r"Loading (\d+) mods", text)
        probs = [l for l in text.splitlines() if PROBLEM.search(l) and not NOISE.search(l)]
        done = os.path.exists(os.path.join(d, "DONE"))
        print(f"{os.path.basename(d)} [{mods.group(1) if mods else '?'} mods{'' if done else ', NOT DONE'}] " + " | ".join(cols)
              + (f" | {len(probs)} problem lines" if probs else ""))
        for l in probs[:6]:
            print("    ", l.strip()[:220])


if __name__ == "__main__":
    main()
