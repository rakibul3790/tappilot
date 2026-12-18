"""Speed log: how long each tool call takes. No content, no ids, no secrets.

One line per call in data/timings.csv:  unix_time,tool,result,total_ms,phone_ms
  total_ms  relay received the call -> answer ready (includes the phone)
  phone_ms  time the phone app says it spent (empty for older app versions)
The file is kept small: when it passes MAX_BYTES the oldest half is dropped.
`python cli.py timing` prints median and p95 per tool.
"""
import os
import threading
import time

FILE = "timings.csv"
MAX_BYTES = 256 * 1024
_lock = threading.Lock()


def _path(data_dir):
    return os.path.join(data_dir, FILE)


def record(data_dir, tool, result, total_ms, phone_ms=None):
    """Append one line. Never raises: a speed log must not break a command."""
    try:
        line = "%d,%s,%s,%d,%s\n" % (
            int(time.time()), _clean(tool), _clean(result), int(total_ms),
            "" if phone_ms is None else str(int(phone_ms)))
        p = _path(data_dir)
        with _lock:
            with open(p, "a", encoding="utf-8") as f:
                f.write(line)
            if os.path.getsize(p) > MAX_BYTES:
                with open(p, encoding="utf-8") as f:
                    rows = f.readlines()
                tmp = p + ".tmp"
                with open(tmp, "w", encoding="utf-8") as f:
                    f.writelines(rows[len(rows) // 2:])
                os.replace(tmp, p)
    except Exception:
        pass


def _clean(s):
    s = str(s or "")[:40]
    return "".join(c if (c.isalnum() or c in "_-") else "_" for c in s) or "-"


def _pct(sorted_vals, q):
    if not sorted_vals:
        return None
    i = min(len(sorted_vals) - 1, max(0, int(round(q * (len(sorted_vals) - 1)))))
    return sorted_vals[i]


def summary(data_dir, since_s=None):
    """{tool: {"n", "ok", "median", "p95", "phone_median", "phone_p95"}} from the log."""
    p = _path(data_dir)
    if not os.path.exists(p):
        return {}
    cutoff = time.time() - since_s if since_s else 0
    by = {}
    with open(p, encoding="utf-8") as f:
        for raw in f:
            parts = raw.strip().split(",")
            if len(parts) != 5:
                continue
            try:
                ts, tool, result, total = int(parts[0]), parts[1], parts[2], int(parts[3])
                phone = int(parts[4]) if parts[4] else None
            except ValueError:
                continue
            if ts < cutoff:
                continue
            d = by.setdefault(tool, {"total": [], "phone": [], "ok": 0})
            d["total"].append(total)
            if phone is not None:
                d["phone"].append(phone)
            if result == "ok":
                d["ok"] += 1
    out = {}
    for tool, d in sorted(by.items()):
        t, ph = sorted(d["total"]), sorted(d["phone"])
        out[tool] = {"n": len(t), "ok": d["ok"], "median": _pct(t, 0.5), "p95": _pct(t, 0.95),
                     "phone_median": _pct(ph, 0.5), "phone_p95": _pct(ph, 0.95)}
    return out
