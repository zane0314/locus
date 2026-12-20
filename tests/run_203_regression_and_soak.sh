#!/usr/bin/env bash
# Runs Locus 2.0.3 instrumented regression suite and/or Specialty 3 connected soak & stress tests on S25+.
# Usage: bash tests/with_s25_emulator.sh bash tests/run_203_regression_and_soak.sh <mode: regression|stress|soak> <out_dir>
set -Eeuo pipefail

MODE="${1:?usage: run_203_regression_and_soak.sh <regression|stress|soak> <out_dir>}"
OUT="${2:?missing out_dir}"
mkdir -p "$OUT"
ADB="${ADB_BIN:-/opt/homebrew/bin/adb}"
PKG="com.zane.locus"
RUNNER="com.zane.locus.test/androidx.test.runner.AndroidJUnitRunner"

python3 tests/network_fixture.py --log "$OUT/fixture.log" &
FIX_PID=$!
# Serve local extra-core packs on port 19190 for ExtraCoreOnDemandTest / soak setup
python3 - "$PWD/.build/extra-core-packs" 19190 <<'PY' &
import sys
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
import os
os.chdir(sys.argv[1])
class Quiet(SimpleHTTPRequestHandler):
    def log_message(self, *args): pass
ThreadingHTTPServer(("0.0.0.0", int(sys.argv[2])), Quiet).serve_forever()
PY
PACK_PID=$!
trap 'kill "$FIX_PID" "$PACK_PID" 2>/dev/null || true' EXIT
sleep 1

"$ADB" install -r app/build/outputs/apk/debug/app-debug.apk
"$ADB" install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
"$ADB" shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS || true

install_extra_cores_from_local() {
  # Stage prebuilt xray & mihomo .so into app filesDir/cores/ with 0444 read-only permissions,
  # AND stage compressed .so.xz packs into /data/local/tmp/locus-extra-packs for ExtraCoreOnDemandTest (0 skips!).
  local tmpd
  tmpd=$(mktemp -d)
  "$ADB" shell "mkdir -p /data/local/tmp/locus-extra-packs"
  "$ADB" push .build/extra-core-packs/locus-core-xray-arm64-v8a.so.xz /data/local/tmp/locus-extra-packs/locus-core-xray-arm64-v8a.so.xz >/dev/null
  "$ADB" push .build/extra-core-packs/locus-core-mihomo-arm64-v8a.so.xz /data/local/tmp/locus-extra-packs/locus-core-mihomo-arm64-v8a.so.xz >/dev/null
  xz -dc .build/extra-core-packs/locus-core-xray-arm64-v8a.so.xz > "$tmpd/libextra_xray.so"
  xz -dc .build/extra-core-packs/locus-core-mihomo-arm64-v8a.so.xz > "$tmpd/libextra_mihomo.so"
  "$ADB" push "$tmpd/libextra_xray.so" /data/local/tmp/libextra_xray.so >/dev/null
  "$ADB" push "$tmpd/libextra_mihomo.so" /data/local/tmp/libextra_mihomo.so >/dev/null
  "$ADB" shell "run-as $PKG sh -c 'mkdir -p files/cores && rm -f files/cores/libextra_xray.so files/cores/libextra_mihomo.so && cp /data/local/tmp/libextra_xray.so files/cores/libextra_xray.so && cp /data/local/tmp/libextra_mihomo.so files/cores/libextra_mihomo.so && chmod 0444 files/cores/libextra_xray.so files/cores/libextra_mihomo.so'"
  "$ADB" shell "rm -f /data/local/tmp/libextra_xray.so /data/local/tmp/libextra_mihomo.so"
  rm -rf "$tmpd"
}

run_class() {
  local cls="$1"
  shift || true
  local safe="${cls##*.}"
  echo "=== Running $safe ==="
  "$ADB" shell am instrument -w -r -e class "$cls" "$@" "$RUNNER" | tee "$OUT/${safe}.log"
  if grep -Eq "INSTRUMENTATION_STATUS_CODE: -4|AssumptionViolatedException|FAILURES!!!" "$OUT/${safe}.log"; then
    echo "ERROR: $safe had skipped or failed tests!" >&2
    return 1
  fi
  grep -q "OK (" "$OUT/${safe}.log"
}

case "$MODE" in
  regression-and-stress)
    install_extra_cores_from_local
    run_class com.zane.zanebox.CoreDecouplingAndUpdateInstrumentedTest#extraCoreHotRecycleReplacesRunningProcessAndVerifiesVersion
    run_class com.zane.zanebox.ZaneStoreV2Test
    run_class com.zane.zanebox.ZaneStoreConcurrencyTest
    run_class com.zane.zanebox.LatencyBatchRegressionTest
    run_class com.zane.zanebox.SmartAutoTestScheduleTest
    run_class com.zane.zanebox.RuntimeBoundaryInstrumentedTest
    run_class com.zane.zanebox.ExtraCoreOnDemandTest
    install_extra_cores_from_local
    run_class com.zane.zanebox.NotificationBadgeAndCoreVersionsTest
    run_class com.zane.zanebox.NetworkSwitchAcceptanceTest
    run_class com.zane.zanebox.UiSkinTest
    run_class com.zane.zanebox.ConnectedSoakAndStressTest#batchTest5000NodesPeakAndRecovery
    run_class com.zane.zanebox.ConnectedSoakAndStressTest#switch100xAndStartStop100x
    run_class com.zane.zanebox.ConnectedSoakAndStressTest#tcpAndUdpSustainedTransfer
    "$ADB" pull "/sdcard/Android/data/$PKG/files/soak-evidence" "$OUT/soak-evidence" || true
    echo "=== FULL REGRESSION + STRESS SUITE PASS ==="
    ;;
  regression)
    install_extra_cores_from_local
    run_class com.zane.zanebox.ZaneStoreV2Test
    run_class com.zane.zanebox.ZaneStoreConcurrencyTest
    run_class com.zane.zanebox.LatencyBatchRegressionTest
    run_class com.zane.zanebox.SmartAutoTestScheduleTest
    run_class com.zane.zanebox.RuntimeBoundaryInstrumentedTest
    run_class com.zane.zanebox.ExtraCoreOnDemandTest
    install_extra_cores_from_local
    run_class com.zane.zanebox.NotificationBadgeAndCoreVersionsTest
    run_class com.zane.zanebox.NetworkSwitchAcceptanceTest
    run_class com.zane.zanebox.UiSkinTest
    echo "=== REGRESSION SUITE PASS ==="
    ;;
  stress)
    install_extra_cores_from_local
    run_class com.zane.zanebox.ConnectedSoakAndStressTest#batchTest5000NodesPeakAndRecovery
    run_class com.zane.zanebox.ConnectedSoakAndStressTest#switch100xAndStartStop100x
    run_class com.zane.zanebox.ConnectedSoakAndStressTest#tcpAndUdpSustainedTransfer
    "$ADB" pull "/sdcard/Android/data/$PKG/files/soak-evidence" "$OUT/soak-evidence" || true
    echo "=== STRESS SUITE PASS ==="
    ;;
  regression-tail-and-stress)
    install_extra_cores_from_local
    run_class com.zane.zanebox.NotificationBadgeAndCoreVersionsTest
    run_class com.zane.zanebox.NetworkSwitchAcceptanceTest
    run_class com.zane.zanebox.UiSkinTest
    run_class com.zane.zanebox.ConnectedSoakAndStressTest#batchTest5000NodesPeakAndRecovery
    run_class com.zane.zanebox.ConnectedSoakAndStressTest#switch100xAndStartStop100x
    run_class com.zane.zanebox.ConnectedSoakAndStressTest#tcpAndUdpSustainedTransfer
    "$ADB" pull "/sdcard/Android/data/$PKG/files/soak-evidence" "$OUT/soak-evidence" || true
    echo "=== REGRESSION TAIL + STRESS SUITE PASS ==="
    ;;
  soak)
    install_extra_cores_from_local
    SOAK_MIN="${SOAK_MINUTES:-30}"
    # Host-side 5-minute sampler for FD, thread count, and PSS across UI/:bg/:extraMain/:extraTest
    (
      while true; do
        ts=$(date -u +"%Y-%m-%dT%H:%M:%SZ")
        echo "=== HOST_SAMPLE $ts ===" >> "$OUT/host_proc_samples.log"
        "$ADB" shell "ps -A -o PID=,RSS=,NAME= | grep -E 'com\.zane\.locus(:|$)'" >> "$OUT/host_proc_samples.log" 2>&1 || true
        while read -r pid pname; do
          [[ -z "$pid" ]] && continue
          fds=$("$ADB" shell "run-as $PKG sh -c 'ls /proc/$pid/fd 2>/dev/null | wc -l'" 2>/dev/null | tr -d '\r' || echo "N/A")
          thrs=$("$ADB" shell "run-as $PKG sh -c \"grep '^Threads:' /proc/$pid/status 2>/dev/null\"" 2>/dev/null | awk '{print $2}' | tr -d '\r' || echo "N/A")
          pss=$("$ADB" shell "dumpsys meminfo --local -s $pname 2>/dev/null | awk '/TOTAL PSS:/ {print \$3; exit}'" 2>/dev/null | tr -d '\r' || echo "N/A")
          echo "  proc=$pname pid=$pid pss_kb=$pss fd=$fds threads=$thrs" >> "$OUT/host_proc_samples.log"
        done < <("$ADB" shell "ps -A -o PID=,NAME= | awk '/com\.zane\.locus(:|\$)/ {print \$1, \$2}'" | tr -d '\r')
        sleep 300
      done
    ) &
    HOST_SAMPLER_PID=$!
    trap 'kill "$FIX_PID" "$PACK_PID" "$HOST_SAMPLER_PID" 2>/dev/null || true' EXIT
    run_class com.zane.zanebox.ConnectedSoakAndStressTest#threeCoreConnectedSoak -e soakMinutes "$SOAK_MIN" -e soakCore all
    kill "$HOST_SAMPLER_PID" 2>/dev/null || true
    "$ADB" pull "/sdcard/Android/data/$PKG/files/soak-evidence" "$OUT/soak-evidence" || true
    echo "=== SOAK SUITE PASS (${SOAK_MIN}m x 3 cores) ==="
    ;;
  *)
    echo "Unknown mode: $MODE" >&2
    exit 2
    ;;
esac
