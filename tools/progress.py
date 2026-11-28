"""Progress pings to a Discord webhook during long work sessions (every 20 minutes, ping everyone).

  python -I tools/progress.py due            -> minutes since the last post (and DUE when >= 20)
  python -I tools/progress.py post "text"    -> posts "@everyone text", notes the time, appends to .project/worklog.txt

The webhook's address comes from the environment variable EH_DISCORD_WEBHOOK, else from tools/.discord_webhook (one
line, keep it out of version control); with neither, "post" does nothing. Every call also appends a heartbeat to the work log, so
working time can be added up later (gaps over 30 minutes = not working: limits, waiting).
"""
import json
import os
import sys
import time
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
STAMP = os.path.join(ROOT, "results", ".last_progress")
LOG = os.path.join(ROOT, ".project", "worklog.txt")


def beat(note):
    with open(LOG, "a", encoding="utf-8") as f:
        f.write("%d %s %s\n" % (time.time(), time.strftime("%Y-%m-%d %H:%M"), note))


def since():
    try:
        return (time.time() - float(open(STAMP).read().strip())) / 60.0
    except Exception:
        return 1e9


def worked():
    """minutes of work in the log: beats less than 30 minutes apart count as working time between them"""
    try:
        ts = [int(l.split(" ", 1)[0]) for l in open(LOG, encoding="utf-8") if l.strip()]
    except Exception:
        return 0.0
    total = 0
    for a, b in zip(ts, ts[1:]):
        if b - a < 1800:
            total += b - a
    return total / 60.0


def webhook():
    """the webhook's address: EH_DISCORD_WEBHOOK, else tools/.discord_webhook, else "" (no posting)"""
    url = os.environ.get("EH_DISCORD_WEBHOOK", "").strip()
    if not url:
        try:
            url = open(os.path.join(HERE, ".discord_webhook")).read().strip()
        except OSError:
            url = ""
    return url


def main():
    cmd = sys.argv[1] if len(sys.argv) > 1 else "due"
    if cmd == "due":
        m = since()
        beat("beat")
        print("progress: %.0f min since the last post%s | worked %.0f min in the log" % (min(m, 9999), " -> DUE" if m >= 20 else "", worked()))
        return
    if cmd == "worked":
        print("worked %.0f min" % worked())
        return
    text = sys.argv[2]
    url = webhook()
    if not url:
        return
    body = json.dumps({"content": ("@everyone " + text)[:1990], "allowed_mentions": {"parse": ["everyone"]}}).encode("utf-8")
    req = urllib.request.Request(url, data=body, headers={"Content-Type": "application/json", "User-Agent": "eh-progress/1.0"})
    with urllib.request.urlopen(req, timeout=20) as r:
        print("posted, http", r.status)
    with open(STAMP, "w") as f:
        f.write(str(time.time()))
    beat("post: " + text.replace("\n", " / ")[:300])


main()
