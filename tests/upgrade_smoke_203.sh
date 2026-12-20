#!/usr/bin/env bash
# Verifies 2.0.1 -> 2.0.3 and 2.0.2 -> 2.0.3 in-place upgrade smoke on S25+ emulator.
# Usage: bash tests/with_s25_emulator.sh bash tests/upgrade_smoke_203.sh <from_apk> <to_apk> <out_dir>
set -Eeuo pipefail

FROM_APK="$1"
TO_APK="$2"
OUT="$3"
mkdir -p "$OUT"
PKG="com.zane.locus"
ADB="${ADB_BIN:-/opt/homebrew/bin/adb}"

tap_ui() {
  python3 - "$1" "$ADB" <<'PY'
import subprocess, xml.etree.ElementTree as E, sys, re
target, adb = sys.argv[1], sys.argv[2]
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

echo "=== 1. Installing old APK: $FROM_APK ==="
"$ADB" install -r "$FROM_APK"
"$ADB" shell am start -S -W -n "$PKG/com.zane.zanebox.MainActivity" > "$OUT/old.start"
sleep 2

echo "=== 2. Seeding nodes on old version ==="
python3 - "$ADB" <<'PY'
import subprocess, shlex, sys
adb = sys.argv[1]
s = '\n'.join(f'socks5://127.0.0.1:{12000+i}#UpgradeNode{i:03d}' for i in range(1, 21))
subprocess.run(
    [adb, 'shell', 'sh'],
    input=('am start -n com.zane.locus/com.zane.zanebox.MainActivity -a android.intent.action.SEND -t text/plain --es android.intent.extra.TEXT ' + shlex.quote(s) + '\n').encode(),
    check=True, stdout=subprocess.DEVNULL
)
PY
sleep 1
tap_ui "Import" > "$OUT/import.log" || true
if ! grep -q "TAPPED" "$OUT/import.log"; then
  tap_ui "导入" >> "$OUT/import.log" || true
fi
sleep 2

EXPECTED_VER="${EXPECT_VERSION_NAME:-$(grep '^versionName=' version.properties | cut -d= -f2)}"
EXPECTED_CODE="${EXPECT_VERSION_CODE:-$(grep '^versionCode=' version.properties | cut -d= -f2)}"
echo "=== 3. Over-installing new APK: $TO_APK (expect $EXPECTED_VER / $EXPECTED_CODE) ==="
"$ADB" logcat -c
"$ADB" install -r "$TO_APK"
"$ADB" shell dumpsys package "$PKG" | grep -E 'versionName|versionCode' > "$OUT/upgraded_pkg.info"
cat "$OUT/upgraded_pkg.info"
grep -q "versionName=$EXPECTED_VER" "$OUT/upgraded_pkg.info"
grep -q "versionCode=$EXPECTED_CODE" "$OUT/upgraded_pkg.info"

"$ADB" shell am start -S -W -n "$PKG/com.zane.zanebox.MainActivity" > "$OUT/new.start"
sleep 3

# Verify nodes survived upgrade in UI hierarchy
"$ADB" exec-out uiautomator dump /dev/tty > "$OUT/ui_after_upgrade.xml" 2>/dev/null || true
grep -q "UpgradeNode001" "$OUT/ui_after_upgrade.xml"

# Verify SmartPanel opens cleanly after upgrade with explicit page & node assertions
"$ADB" shell input tap 720 2950
sleep 2
"$ADB" exec-out uiautomator dump /dev/tty > "$OUT/smart_after_upgrade.xml" 2>/dev/null || true
grep -Eq "Routing Rules|路由规则|智能面板|Smart" "$OUT/smart_after_upgrade.xml"
grep -Eq "App policy|应用策略|YouTube" "$OUT/smart_after_upgrade.xml"

# Verify 0 crashes
"$ADB" logcat -d AndroidRuntime:E '*:S' > "$OUT/crash.log"
if grep -q "FATAL EXCEPTION" "$OUT/crash.log"; then
  cat "$OUT/crash.log" >&2
  exit 1
fi
echo "UPGRADE_SMOKE_PASS: $FROM_APK -> $TO_APK"
