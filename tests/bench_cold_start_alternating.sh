#!/usr/bin/env bash
# Paired interleaved 30+30 cold-start benchmark on the same S25+ emulator (5000 nodes).
# Runs 6 interleaved blocks of (5x APK_A -> upgrade in-place -> 5x APK_B) = 30 runs each,
# recording TotalTime, WaitTime, and atrace (bindApplication, activityStart, Choreographer#doFrame).
# Usage: bash tests/with_s25_emulator.sh bash tests/bench_cold_start_alternating.sh <apk_a> <apk_b> <out_dir>
set -Eeuo pipefail

APK_A="${1:?usage: bench_cold_start_alternating.sh <apk_a> <apk_b> <out_dir>}"
APK_B="${2:?missing apk_b}"
OUT="${3:?missing out_dir}"
BLOCKS="${BENCH_BLOCKS:-6}"
RUNS_PER_BLOCK="${BENCH_RUNS_PER_BLOCK:-5}"
mkdir -p "$OUT"

ADB="${ADB_BIN:-/opt/homebrew/bin/adb}"
PKG="com.zane.locus"

seed_nodes() {
  python3 - "$1" "$2" "$ADB" <<'PY'
import subprocess, shlex, sys
a, b, adb = int(sys.argv[1]), int(sys.argv[2]), sys.argv[3]
s = '\n'.join('socks5://127.0.0.1:%d#Bench%04d' % (10000 + i, i) for i in range(a, b + 1))
subprocess.run(
    [adb, 'shell', 'sh'],
    input=('am start -n com.zane.locus/com.zane.zanebox.MainActivity -a android.intent.action.SEND -t text/plain --es android.intent.extra.TEXT ' + shlex.quote(s) + '\n').encode(),
    check=True, stdout=subprocess.DEVNULL
)
PY
}

tap_ui() {
  python3 - "${1:-}" "$ADB" <<'PY'
import subprocess, xml.etree.ElementTree as E, sys, re
target = sys.argv[1]
adb = sys.argv[2]
s = subprocess.check_output([adb, 'exec-out', 'uiautomator', 'dump', '/dev/tty']).decode(errors='replace')
idx = s.find('</hierarchy>')
if idx < 0:
    sys.exit(0)
root = E.fromstring(s[s.find('<hierarchy'):idx + 12])
for n in root.iter('node'):
    a = n.attrib
    t = a.get('text') or a.get('content-desc') or a.get('resource-id') or ''
    if target == t or target == a.get('resource-id'):
        x, y, r, b = map(int, re.findall(r'\d+', a['bounds']))
        subprocess.check_call([adb, 'shell', 'input', 'tap', str((x + r) // 2), str((b + y) // 2)])
        print(f"TAPPED {target}")
        break
PY
}

seed_5000() {
  "$ADB" shell am start -S -W -n "$PKG/com.zane.zanebox.MainActivity" >/dev/null
  sleep 2
  for b in 1 1001 2001 3001 4001; do
    local e=$((b + 999))
    seed_nodes "$b" "$e"
    sleep 1
    if ! tap_ui "Import" | grep -q "TAPPED"; then
      tap_ui "导入" >/dev/null || true
    fi
    sleep 2
  done
}

measure_block() {
  local label="$1"
  local blk="$2"
  "$ADB" shell cmd package compile -m speed-profile -f "$PKG" >/dev/null 2>&1 || true
  # 1 warm-up launch after compile
  "$ADB" shell am force-stop "$PKG"
  sleep 1
  "$ADB" shell am start -S -W -n "$PKG/com.zane.zanebox.MainActivity" >/dev/null
  sleep 2

  for r in $(seq 1 "$RUNS_PER_BLOCK"); do
    "$ADB" shell am force-stop "$PKG"
    sleep 1
    local tag="${label}_b${blk}_r${r}"
    if [ "$r" -eq 1 ]; then
      # Capture atrace for the first run of each block (6 full traces per version)
      "$ADB" shell "atrace -z -b 8192 -t 3 view am wm > /data/local/tmp/${tag}.atrace" &
      local at_pid=$!
      sleep 0.4
      "$ADB" shell am start -S -W -n "$PKG/com.zane.zanebox.MainActivity" > "$OUT/${tag}.start"
      wait "$at_pid" || true
      "$ADB" pull "/data/local/tmp/${tag}.atrace" "$OUT/${tag}.atrace" >/dev/null 2>&1 || true
      "$ADB" shell "rm -f /data/local/tmp/${tag}.atrace" >/dev/null 2>&1 || true
    else
      "$ADB" shell am start -S -W -n "$PKG/com.zane.zanebox.MainActivity" > "$OUT/${tag}.start"
    fi
    sleep 1
  done
}

echo "=== Paired Interleaved Cold-Start Benchmark (${BLOCKS} blocks x ${RUNS_PER_BLOCK} runs = $((BLOCKS * RUNS_PER_BLOCK)) runs/version) ==="
for blk in $(seq 1 "$BLOCKS"); do
  echo "--- Block $blk/$BLOCKS: installing APK_A (baseline) & seeding 5000 nodes ---"
  "$ADB" uninstall "$PKG" >/dev/null 2>&1 || true
  "$ADB" install "$APK_A" >/dev/null
  seed_5000
  measure_block "A" "$blk"

  echo "--- Block $blk/$BLOCKS: upgrading in-place to APK_B (candidate, same 5000-node DB) ---"
  "$ADB" install -r "$APK_B" >/dev/null
  measure_block "B" "$blk"
done

python3 - "$OUT" "$APK_A" "$APK_B" <<'PY'
import json, re, statistics, sys, zlib
from pathlib import Path

out = Path(sys.argv[1])
apk_a, apk_b = sys.argv[2], sys.argv[3]

def parse_starts(prefix):
    totals, waits = [], []
    for p in sorted(out.glob(f"{prefix}_b*_r*.start")):
        txt = p.read_text(errors="replace")
        mt = re.search(r"TotalTime:\s*(\d+)", txt)
        mw = re.search(r"WaitTime:\s*(\d+)", txt)
        if mt: totals.append(int(mt.group(1)))
        if mw: waits.append(int(mw.group(1)))
    return totals, waits

def parse_atraces(prefix):
    slices = {k: [] for k in ["bindApplication", "activityStart", "Choreographer#doFrame", "Locus.AppOnCreate", "Locus.MainActivityOnCreate"]}
    for p in sorted(out.glob(f"{prefix}_b*_r1.atrace")):
        raw = p.read_bytes()
        idx = raw.find(b"\x78\x9c")
        if idx < 0:
            continue
        try:
            text = zlib.decompress(raw[idx:]).decode("utf-8", errors="replace")
        except Exception:
            continue
        stacks = {}
        first_seen = {}
        for line in text.splitlines():
            m = re.search(r"\s+(\d+\.\d+):\s+tracing_mark_write:\s+([BE])\|(\d+)\|?(.*)", line)
            if not m:
                continue
            ts = float(m.group(1)) * 1000.0
            kind, pid, name = m.group(2), m.group(3), m.group(4).strip()
            st = stacks.setdefault(pid, [])
            if kind == "B":
                st.append((name, ts))
            elif kind == "E" and st:
                bname, bts = st.pop()
                dur = ts - bts
                if bname in slices and bname not in first_seen:
                    first_seen[bname] = dur
        for k, v in first_seen.items():
            slices[k].append(round(v, 2))
    return slices

def summarize(vals):
    if not vals:
        return {}
    s = sorted(vals)
    return {
        "n": len(s),
        "min": s[0],
        "median": round(statistics.median(s), 1),
        "mean": round(statistics.mean(s), 1),
        "p90": s[min(len(s) - 1, int(len(s) * 0.9))],
        "max": s[-1],
        "gt700": sum(1 for v in s if v > 700),
        "raw": vals,
    }

ta, wa = parse_starts("A")
tb, wb = parse_starts("B")
at_a = parse_atraces("A")
at_b = parse_atraces("B")

report = {
    "apkA": apk_a,
    "apkB": apk_b,
    "A_totalTime": summarize(ta),
    "B_totalTime": summarize(tb),
    "A_waitTime": summarize(wa),
    "B_waitTime": summarize(wb),
    "A_atrace_ms": at_a,
    "B_atrace_ms": at_b,
}
(out / "alternating_summary.json").write_text(json.dumps(report, indent=2) + "\n")
print(json.dumps({k: v for k, v in report.items() if k not in ("A_waitTime", "B_waitTime")}, indent=2))
PY
echo "=== ALTERNATING COLD-START BENCHMARK PASS ==="
