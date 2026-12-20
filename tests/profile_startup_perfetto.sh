#!/usr/bin/env bash
# Reproducible S25+ startup/Perfetto-atrace + 10x cold-start + scroll + SmartPanel benchmark.
# Usage: bash tests/with_s25_emulator.sh bash tests/profile_startup_perfetto.sh <apk> <out_dir>
set -Eeuo pipefail

APK="$1"
OUT="$2"
mkdir -p "$OUT"
PKG="com.zane.locus"
ADB="${ADB_BIN:-/opt/homebrew/bin/adb}"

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
target = sys.argv[1] if len(sys.argv) > 1 and sys.argv[1] else None
adb = sys.argv[2]
s = subprocess.check_output([adb, 'exec-out', 'uiautomator', 'dump', '/dev/tty']).decode(errors='replace')
idx = s.find('</hierarchy>')
if idx < 0:
    sys.exit(0)
root = E.fromstring(s[s.find('<hierarchy'):idx + 12])
for n in root.iter('node'):
    a = n.attrib
    t = a.get('text') or a.get('content-desc') or a.get('resource-id') or ''
    if target and (target == t or target == a.get('resource-id')):
        x, y, r, b = map(int, re.findall(r'\d+', a['bounds']))
        subprocess.check_call([adb, 'shell', 'input', 'tap', str((x + r) // 2), str((b + y) // 2)])
        print(f"TAPPED {target} at {(x+r)//2},{(b+y)//2}")
        break
PY
}

add_batch() {
  seed_nodes "$1" "$2"
  sleep 1
  tap_ui "Import" > "$OUT/import$2.log" || true
  if ! grep -q "TAPPED" "$OUT/import$2.log"; then
    tap_ui "导入" >> "$OUT/import$2.log" || true
  fi
  sleep 2
}

swipe() {
  "$ADB" shell input swipe 648 "$1" 648 "$2" 500
}

sample_all_procs() {
  local prefix="$1"
  local procs
  procs=$("$ADB" shell ps -A -o NAME= | tr -d '\r' | grep -E "^${PKG}(:|$)" | sort -u || true)
  printf '%s\n' "$procs" > "${prefix}.procs"
  for proc in $procs; do
    local safe="${proc//:/_}"
    "$ADB" shell dumpsys meminfo --local -s "$proc" > "${prefix}.${safe}.mem" 2>&1 || true
  done
}

echo "=== Verifying Baseline Profile in APK ==="
unzip -l "$APK" | grep -E 'baseline\.prof' > "$OUT/baseline_prof.txt" || true
cat "$OUT/baseline_prof.txt"

echo "=== Installing APK: $APK ==="
"$ADB" install -r "$APK"
"$ADB" shell cmd package compile -m speed-profile -f "$PKG" > "$OUT/dexopt.log" 2>&1 || true
"$ADB" shell dumpsys package "$PKG" | grep -E 'versionName|versionCode' > "$OUT/pkg.info" || true
cat "$OUT/pkg.info"

echo "=== Seeding 5000 nodes ==="
"$ADB" shell am start -S -W -n "$PKG/com.zane.zanebox.MainActivity" > "$OUT/empty.cold1"
sleep 2
add_batch 1 200
add_batch 201 1000
add_batch 1001 3000
add_batch 3001 5000

echo "=== Capturing atrace/Perfetto cold-start breakdown (5000 nodes) ==="
"$ADB" shell am force-stop "$PKG"
sleep 1
"$ADB" shell "atrace -z -b 16384 -t 4 -a $PKG gfx view am wm dalvik sched" > "$OUT/coldstart.atrace.z" &
TRACE_PID=$!
sleep 0.5
"$ADB" shell am start -S -W -n "$PKG/com.zane.zanebox.MainActivity" > "$OUT/coldstart.traced"
wait "$TRACE_PID" || true
python3 - "$OUT/coldstart.atrace.z" "$OUT/trace_breakdown.txt" <<'PY'
import sys, zlib, re
raw = open(sys.argv[1], 'rb').read()
idx = raw.find(b'\x78\x9c')
if idx < 0:
    idx = raw.find(b'\x78\x01')
if idx < 0:
    idx = raw.find(b'\x78\xda')
text = ""
if idx >= 0:
    try:
        text = zlib.decompress(raw[idx:]).decode('utf-8', errors='replace')
    except Exception as e:
        text = f"decompress_error: {e}"
stacks = {}
durations = {}
pat = re.compile(r'\s+(\d+\.\d+):\s+tracing_mark_write:\s+([BE])\|(\d+)\|?(.*)')
for line in text.splitlines():
    m = pat.search(line)
    if not m:
        continue
    ts = float(m.group(1)) * 1000.0
    kind, pid, name = m.group(2), m.group(3), m.group(4).strip()
    if kind == 'B':
        stacks.setdefault(pid, []).append((name, ts))
    elif kind == 'E' and stacks.get(pid):
        sname, start = stacks[pid].pop()
        if any(k in sname for k in ('Locus.', 'bindApplication', 'activityStart', 'Choreographer#doFrame', 'inflate', 'measure', 'layout', 'draw')):
            durations.setdefault(sname, []).append(ts - start)
with open(sys.argv[2], 'w') as out:
    for k in sorted(durations):
        vals = sorted(durations[k])
        out.write(f"{k}: count={len(vals)} sum={sum(vals):.2f}ms max={max(vals):.2f}ms p50={vals[len(vals)//2]:.2f}ms\n")
PY
cat "$OUT/trace_breakdown.txt" || true

echo "=== 10x 5000-node Cold Start ==="
for i in $(seq 1 10); do
  "$ADB" shell am start -S -W -n "$PKG/com.zane.zanebox.MainActivity" > "$OUT/n5000.cold${i}"
  sleep 2
done
python3 - "$OUT" <<'PY'
import glob, re, sys, statistics
vals = []
for i in range(1, 11):
    txt = open(f"{sys.argv[1]}/n5000.cold{i}").read()
    m = re.search(r'TotalTime:\s*(\d+)', txt)
    if m:
        vals.append(int(m.group(1)))
s = sorted(vals)
print(f"COLD10_MS={vals}")
if s:
    p90 = s[min(len(s)-1, int(len(s)*0.9))]
    p99 = s[-1]
    print(f"COLD10_STATS: min={s[0]} median={statistics.median(s):.1f} p90={p90} max={p99}")
PY

echo "=== 5000-node 24x Scroll ==="
sleep 1
for i in 1 2; do swipe 2246 936; swipe 936 2246; done
"$ADB" shell dumpsys gfxinfo "$PKG" reset >/dev/null
for i in $(seq 0 23); do
  if (( i % 8 < 4 )); then swipe 2246 936; else swipe 936 2246; fi
done
"$ADB" shell dumpsys gfxinfo "$PKG" framestats > "$OUT/n5000.gfx"
grep -E 'frames rendered|Janky frames|95th percentile|99th percentile' "$OUT/n5000.gfx" | head -6 || true

echo "=== 5000-node SmartPanel 3x entry ==="
for i in 1 2 3; do
  "$ADB" shell dumpsys gfxinfo "$PKG" reset >/dev/null
  "$ADB" shell input tap 720 2950
  sleep 2
  "$ADB" shell dumpsys gfxinfo "$PKG" framestats > "$OUT/n5000.smart${i}.gfx"
  echo "--- smart $i ---"
  grep -E 'frames rendered|Janky frames|95th percentile|99th percentile' "$OUT/n5000.smart${i}.gfx" | head -5 || true
  "$ADB" shell input tap 243 2950
  sleep 2
done

echo "=== 5000-node Natural Memory Timeline (1, 3, 6, 10, 18, 25s) ==="
"$ADB" shell am force-stop "$PKG"
sleep 1
"$ADB" shell am start -S -W -n "$PKG/com.zane.zanebox.MainActivity" > "$OUT/natural.start"
prev=0
for t in 1 3 6 10 18 25; do
  sleep $((t - prev))
  prev=$t
  sample_all_procs "$OUT/natural_t${t}"
done
echo "=== PROFILE COMPLETE ==="
