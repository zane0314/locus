#!/usr/bin/env bash
set -Eeuo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ADB="${ADB:-/opt/homebrew/bin/adb}"
SERIAL="${ANDROID_SERIAL:?must be run inside tests/with_s25_emulator.sh}"
KEY_PEM="${LOCUS_CORE_SIGNING_KEY_PEM_FILE:-$HOME/.agent-shared/credentials/locus-core-release/core-release-ed25519.key}"
EVIDENCE="${VERIFY_208_EVIDENCE_DIR:-$(mktemp -d "$ROOT/.build/verify208-reminder.XXXXXX")}"
mkdir -p "$EVIDENCE"

echo "EVIDENCE_DIR=$EVIDENCE"
[[ -f "$KEY_PEM" ]] || { echo "Missing signing key: $KEY_PEM" >&2; exit 1; }

# 1. Generate Ed25519-signed drill manifests locally (private key never leaves host)
DRILL_LOCAL="$EVIDENCE/manifests"
mkdir -p "$DRILL_LOCAL"
python3 - "$KEY_PEM" "$DRILL_LOCAL" <<'PY'
import base64, hashlib, json, os, subprocess, sys, tempfile
from pathlib import Path

key_file = Path(sys.argv[1])
out_dir = Path(sys.argv[2])

raw_key_text = key_file.read_text(encoding="utf-8").strip()
if "BEGIN PRIVATE KEY" in raw_key_text:
    pem_bytes = raw_key_text.encode("utf-8") + b"\n"
else:
    seed = bytes.fromhex(raw_key_text)
    assert len(seed) == 32, "Expected 32-byte Ed25519 hex seed"
    der = bytes.fromhex("302e020100300506032b657004220420") + seed
    pem_bytes = (
        b"-----BEGIN PRIVATE KEY-----\n"
        + base64.encodebytes(der)
        + b"-----END PRIVATE KEY-----\n"
    )

fd, tmp_pem_path = tempfile.mkstemp(prefix="locus-ed25519-", suffix=".pem")
os.chmod(tmp_pem_path, 0o600)
with os.fdopen(fd, "wb") as f:
    f.write(pem_bytes)

def sha256_hex(s: str) -> str:
    return hashlib.sha256(s.encode()).hexdigest()

def core(kind, ver, up, so_name):
    return {
        "coreVersion": ver,
        "upstreamVersion": up,
        "abiVersion": 1,
        "minAppVersionCode": 31,
        "soName": so_name,
        "assetName": f"locus-core-{kind}-arm64-v8a.so.xz",
        "compressedSha256": sha256_hex(f"xz-{kind}-{ver}"),
        "compressedBytes": 1024,
        "soSha256": sha256_hex(f"so-{kind}-{ver}"),
        "soBytes": 2048,
        "releaseNotes": f"Drill {kind} {ver}",
        "urls": [f"http://127.0.0.1:1/{kind}-{ver}.so.xz"],
    }

def write_signed(name: str, seq: int, cores: dict):
    doc = {
        "schema": 2,
        "manifestSeq": seq,
        "publishedAt": "2026-12-20T16:45:00Z",
        "abi": "arm64-v8a",
        "keyId": "v1",
        "cores": cores,
    }
    raw = json.dumps(doc, separators=(",", ":"), ensure_ascii=False).encode("utf-8")
    p_json = out_dir / f"{name}.json"
    p_sig = out_dir / f"{name}.json.sig"
    p_json.write_bytes(raw)
    sig_raw = subprocess.check_output(
        ["openssl", "pkeyutl", "-sign", "-inkey", tmp_pem_path, "-rawin", "-in", str(p_json)]
    )
    p_sig.write_text(base64.b64encode(sig_raw).decode("ascii") + "\n", encoding="utf-8")

try:
    write_signed("sb_latest", 2026122051, {
        "sing-box": core("sing-box", "1.14.10", "1.14.10", "liblocus_singbox.so"),
        "xray": core("xray", "26.11.10", "26.11.10", "libextra_xray.so"),
        "mihomo": core("mihomo", "1.19.35", "v1.19.35", "libextra_mihomo.so"),
    })
    write_signed("v1", 2026122052, {
        "sing-box": core("sing-box", "1.14.11-locus.1", "1.14.11", "liblocus_singbox.so"),
        "xray": core("xray", "26.11.10", "26.11.10", "libextra_xray.so"),
        "mihomo": core("mihomo", "1.19.35", "v1.19.35", "libextra_mihomo.so"),
    })
    write_signed("v2", 2026122053, {
        "sing-box": core("sing-box", "1.14.12-locus.1", "1.14.12", "liblocus_singbox.so"),
        "xray": core("xray", "26.11.10", "26.11.10", "libextra_xray.so"),
        "mihomo": core("mihomo", "1.19.35", "v1.19.35", "libextra_mihomo.so"),
    })
    print("Signed drill manifests ready.")
finally:
    if os.path.exists(tmp_pem_path):
        os.unlink(tmp_pem_path)
PY

REMOTE_DIR="/data/local/tmp/locus-reminder-drill"
cleanup_remote() {
    "$ADB" -s "$SERIAL" shell "rm -rf '$REMOTE_DIR'" >/dev/null 2>&1 || true
}
trap cleanup_remote EXIT

"$ADB" -s "$SERIAL" shell "rm -rf '$REMOTE_DIR' && mkdir -p '$REMOTE_DIR'"
for f in sb_latest.json sb_latest.json.sig v1.json v1.json.sig v2.json v2.json.sig; do
    "$ADB" -s "$SERIAL" push "$DRILL_LOCAL/$f" "$REMOTE_DIR/$f" >/dev/null
done

# 2. Install debug & androidTest APKs
DEBUG_APK="$ROOT/app/build/outputs/apk/debug/app-debug.apk"
TEST_APK="$ROOT/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"
[[ -f "$DEBUG_APK" && -f "$TEST_APK" ]] || { echo "Missing debug/test APKs" >&2; exit 1; }

"$ADB" -s "$SERIAL" install -r -t "$DEBUG_APK" >/dev/null
"$ADB" -s "$SERIAL" install -r -t "$TEST_APK" >/dev/null
"$ADB" -s "$SERIAL" shell pm grant com.zane.locus android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true

# 3. Run CoreUpdateReminderInstrumentedTest (0 failures, 0 skips)
TEST_LOG="$EVIDENCE/CoreUpdateReminderInstrumentedTest.log"
"$ADB" -s "$SERIAL" logcat -c
"$ADB" -s "$SERIAL" shell am instrument -w -r \
    -e class com.zane.zanebox.CoreUpdateReminderInstrumentedTest \
    -e manifestSbLatest "$REMOTE_DIR/sb_latest.json" \
    -e manifestSbLatestSig "$REMOTE_DIR/sb_latest.json.sig" \
    -e manifestV1 "$REMOTE_DIR/v1.json" \
    -e manifestV1Sig "$REMOTE_DIR/v1.json.sig" \
    -e manifestV2 "$REMOTE_DIR/v2.json" \
    -e manifestV2Sig "$REMOTE_DIR/v2.json.sig" \
    com.zane.locus.test/androidx.test.runner.AndroidJUnitRunner | tee "$TEST_LOG"

if grep -Eq "FAILURES!!!|INSTRUMENTATION_STATUS_CODE: -2|INSTRUMENTATION_STATUS_CODE: -4|AssumptionViolatedException" "$TEST_LOG"; then
    echo "INSTRUMENTATION FAILED OR SKIPPED" >&2
    exit 1
fi
grep -Eq "OK \(3 tests\)" "$TEST_LOG" || { echo "Expected OK (3 tests)" >&2; exit 1; }

# 4. Capture visual screenshots of Home & Settings banners (streamed via exec-out, no device temp files)
"$ADB" -s "$SERIAL" shell am start -n com.zane.locus/com.zane.zanebox.MainActivity >/dev/null
sleep 3
"$ADB" -s "$SERIAL" exec-out screencap -p > "$EVIDENCE/home_banner_apple.png"
# Tap Settings tab (bottom right in structured skin, ~83% width, ~94% height)
read -r W H < <("$ADB" -s "$SERIAL" shell wm size | awk '/Physical size:/ {split($3, a, "x"); print a[1], a[2]}')
"$ADB" -s "$SERIAL" shell input tap $((W * 83 / 100)) $((H * 94 / 100))
sleep 2
"$ADB" -s "$SERIAL" exec-out screencap -p > "$EVIDENCE/settings_banner_apple.png"

"$ADB" -s "$SERIAL" logcat -d -t 500 > "$EVIDENCE/logcat.txt"
echo "VERIFY_208_PASS: $EVIDENCE"
