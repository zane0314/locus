#!/usr/bin/env bash
# Phase 3 Local Dual-Source Core Update & Auto-Rollback E2E Drill on S25+ Emulator.
# Usage: bash tests/with_s25_emulator.sh bash tests/drill_core_update_e2e.sh <out_dir>
set -Eeuo pipefail

OUT="${1:?usage: drill_core_update_e2e.sh <out_dir>}"
mkdir -p "$OUT"
ADB="${ADB_BIN:-/opt/homebrew/bin/adb}"
PKG="com.zane.locus"
PORT=19180

echo "=== 1. Bot fail-closed tag check & build/sign 1.14.10-locus.test ==="
python3 scripts/core-release/build_and_sign_cores.py --check-tag "v1.14.11"
if python3 scripts/core-release/build_and_sign_cores.py --check-tag "v1.14.11-rc.1" 2>/dev/null; then
  echo "ERROR: prerelease tag was not rejected!" >&2
  exit 1
fi

BOT_OUT="$OUT/bot-release"
PROD_KEY_HEX="${LOCUS_CORE_RELEASE_KEY_FILE:-$HOME/.config/locus/core-release-ed25519.key}"
if [ ! -f "$PROD_KEY_HEX" ]; then
  echo "ERROR: Missing production Ed25519 key file: $PROD_KEY_HEX" >&2
  exit 1
fi
python3 scripts/core-release/build_and_sign_cores.py \
  --out-dir "$BOT_OUT" \
  --singbox-version "1.14.10-locus.test" \
  --upstream-version "1.14.10" \
  --manifest-seq 2026122099 \
  --abi-version 1 \
  --min-app-version-code 26 \
  --primary-base-url "http://10.0.2.2:$PORT/primary" \
  --backup-base-url "http://10.0.2.2:$PORT/backup" \
  --release-notes "Phase 3 E2E drill build (production key)" \
  --private-key-hex-file "$PROD_KEY_HEX" \
  --skip-tests > "$OUT/bot_summary.json"
cat "$OUT/bot_summary.json"

# Prepare fault-injection manifests + real cross-version Xray (26.11.9 <-> 26.11.8) & mihomo (v1.19.34 <-> v1.19.35) manifests
python3 - "$BOT_OUT" "$PROD_KEY_HEX" "$PORT" <<'PY'
import base64, hashlib, json, lzma, os, subprocess, sys, tempfile
from pathlib import Path

bot = Path(sys.argv[1])
prod_seed = bytes.fromhex(Path(sys.argv[2]).read_text().strip())
port = int(sys.argv[3])

def sha256_bytes(b: bytes) -> str:
    return hashlib.sha256(b).hexdigest()

def seed_to_pem(seed: bytes) -> Path:
    der = bytes.fromhex("302e020100300506032b657004220420") + seed
    b64 = base64.b64encode(der).decode("ascii")
    pem = "-----BEGIN PRIVATE KEY-----\n" + "\n".join(b64[i:i+64] for i in range(0, len(b64), 64)) + "\n-----END PRIVATE KEY-----\n"
    tf = tempfile.NamedTemporaryFile("w", delete=False, suffix=".pem")
    tf.write(pem)
    tf.close()
    os.chmod(tf.name, 0o600)
    return Path(tf.name)

priv_prod = seed_to_pem(prod_seed)
priv_zero = seed_to_pem(b"\x00" * 32)
manifest = json.loads((bot / "cores-manifest.json").read_text())

def write_signed(name: str, obj: dict, key_pem: Path):
    p = bot / f"{name}.json"
    p.write_text(json.dumps(obj, indent=2) + "\n")
    sig_bin = bot / f"{name}.sig.bin"
    subprocess.check_call(["openssl", "pkeyutl", "-sign", "-inkey", str(key_pem), "-rawin", "-in", str(p), "-out", str(sig_bin)])
    (bot / f"{name}.json.sig").write_text(base64.b64encode(sig_bin.read_bytes()).decode() + "\n")
    sig_bin.unlink()

def write_xz_and_spec(kind: str, core_ver: str, so_name: str, asset_name: str, raw_so: bytes) -> dict:
    xz_path = bot / asset_name
    with xz_path.open("wb") as out_f:
        subprocess.run(["xz", "-1", "-T0", "-c"], input=raw_so, stdout=out_f, check=True)
    xz_bytes = xz_path.read_bytes()
    return {
        "coreVersion": core_ver,
        "upstreamVersion": core_ver,
        "abiVersion": 1,
        "minAppVersionCode": 26,
        "soName": so_name,
        "assetName": asset_name,
        "compressedSha256": sha256_bytes(xz_bytes),
        "compressedBytes": len(xz_bytes),
        "soSha256": sha256_bytes(raw_so),
        "soBytes": len(raw_so),
        "releaseNotes": f"E2E {kind} {core_ver}",
        "urls": [
            f"http://10.0.2.2:{port}/primary/{asset_name}",
            f"http://10.0.2.2:{port}/backup/{asset_name}",
        ],
    }

try:
    # 1. Tampered signature
    (bot / "bad_sig.json").write_text((bot / "cores-manifest.json").read_text())
    (bot / "bad_sig.json.sig").write_text(base64.b64encode(b"\x00" * 64).decode() + "\n")

    # 2. Signed by old all-zero test key (MUST be rejected by built-in production key!)
    write_signed("old_test_key", manifest, priv_zero)

    # 3. ABI mismatch (abiVersion=99)
    bad_abi = json.loads(json.dumps(manifest))
    bad_abi["manifestSeq"] = 2026122098
    bad_abi["cores"]["sing-box"]["abiVersion"] = 99
    write_signed("bad_abi", bad_abi, priv_prod)

    # 4. manifestSeq downgrade (seq=2026122001 < 2026122099)
    dg = json.loads(json.dumps(manifest))
    dg["manifestSeq"] = 2026122001
    write_signed("downgrade", dg, priv_prod)

    # 5. Tampered compressed archive
    (bot / "tampered.so.xz").write_bytes(b"corrupted-xz-payload-for-sha-check")

    # 6. Real cross-version Xray (26.11.9 -> 26.11.8) and mihomo (v1.19.34 -> v1.19.35) signed manifests
    xray_v1 = lzma.decompress(Path(".build/extra-core-packs/locus-core-xray-arm64-v8a.so.xz").read_bytes())
    # Patch Go .noptrdata version_x=26, version_y=11, version_z=9 -> 8 (exact 1-byte scalar patch, ELF untouched)
    xray_v2_ba = bytearray(xray_v1)
    assert xray_v2_ba[0x1f62903:0x1f62906] == bytes([26, 11, 9]), "Unexpected xray version_x/y/z offset"
    xray_v2_ba[0x1f62905] = 8
    xray_v2 = bytes(xray_v2_ba)

    mihomo_v1 = lzma.decompress(Path(".build/extra-core-packs/locus-core-mihomo-arm64-v8a.so.xz").read_bytes())
    assert b"v1.19.34" in mihomo_v1
    mihomo_v2 = mihomo_v1.replace(b"v1.19.34", b"v1.19.35")

    extra_v1 = {
        "schema": 2,
        "abi": "arm64-v8a",
        "manifestSeq": 2026122101,
        "publishedAt": manifest["publishedAt"],
        "keyId": "v1",
        "cores": {
            "xray": write_xz_and_spec("xray", "26.11.9", "libextra_xray.so", "e2e-xray-26.11.9.so.xz", xray_v1),
            "mihomo": write_xz_and_spec("mihomo", "v1.19.34", "libextra_mihomo.so", "e2e-mihomo-v1.19.34.so.xz", mihomo_v1),
        },
    }
    extra_v2 = {
        "schema": 2,
        "abi": "arm64-v8a",
        "manifestSeq": 2026122102,
        "publishedAt": manifest["publishedAt"],
        "keyId": "v1",
        "cores": {
            "xray": write_xz_and_spec("xray", "26.11.8", "libextra_xray.so", "e2e-xray-26.11.8.so.xz", xray_v2),
            "mihomo": write_xz_and_spec("mihomo", "v1.19.35", "libextra_mihomo.so", "e2e-mihomo-v1.19.35.so.xz", mihomo_v2),
        },
    }
    write_signed("extra_v1", extra_v1, priv_prod)
    write_signed("extra_v2", extra_v2, priv_prod)
finally:
    priv_prod.unlink(missing_ok=True)
    priv_zero.unlink(missing_ok=True)
PY

echo "=== 2. Starting local network_fixture.py + dual-source HTTP server ==="
python3 tests/network_fixture.py --log "$OUT/fixture.log" &
FIX_PID=$!
python3 - "$BOT_OUT" "$PORT" "$OUT/dual_source_http.log" <<'PY' &
import sys, os
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

root = Path(sys.argv[1])
port = int(sys.argv[2])
log_path = Path(sys.argv[3])

class Handler(BaseHTTPRequestHandler):
    def do_GET(self):
        with log_path.open("a") as lf:
            lf.write(f"GET {self.path}\n")
        if self.path.startswith("/primary/"):
            self.send_response(503)
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        rel = self.path.removeprefix("/backup/").lstrip("/")
        target = (root / rel).resolve()
        if not target.is_file() or root not in target.parents:
            self.send_response(404)
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        data = target.read_bytes()
        self.send_response(200)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)
    def log_message(self, *args):
        pass

ThreadingHTTPServer(("0.0.0.0", port), Handler).serve_forever()
PY
HTTP_PID=$!
trap 'kill "$FIX_PID" "$HTTP_PID" 2>/dev/null || true' EXIT
sleep 1

echo "=== 3. Installing debug + androidTest APKs and running E2E drill ==="
"$ADB" install -r app/build/outputs/apk/debug/app-debug.apk
"$ADB" install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk

"$ADB" shell am instrument -w -r \
  -e class com.zane.zanebox.CoreDecouplingAndUpdateInstrumentedTest \
  -e drillManifestUrl "http://10.0.2.2:$PORT/backup/cores-manifest.json" \
  -e drillExpectedVersion "1.14.10-locus.test" \
  -e drillBadSigUrl "http://10.0.2.2:$PORT/backup/bad_sig.json" \
  -e drillOldTestKeyUrl "http://10.0.2.2:$PORT/backup/old_test_key.json" \
  -e drillBadShaUrl "http://10.0.2.2:$PORT/backup/tampered.so.xz" \
  -e drillBadAbiUrl "http://10.0.2.2:$PORT/backup/bad_abi.json" \
  -e drillDowngradeUrl "http://10.0.2.2:$PORT/backup/downgrade.json" \
  -e drillExtraV1Url "http://10.0.2.2:$PORT/backup/extra_v1.json" \
  -e drillExtraV2Url "http://10.0.2.2:$PORT/backup/extra_v2.json" \
  com.zane.locus.test/androidx.test.runner.AndroidJUnitRunner | tee "$OUT/instrument.log"

if grep -Eq "INSTRUMENTATION_STATUS_CODE: -4|AssumptionViolatedException|FAILURES!!!" "$OUT/instrument.log"; then
  echo "ERROR: E2E drill had skipped or failed tests!" >&2
  exit 1
fi
grep -q "OK (3 tests)" "$OUT/instrument.log"
echo "=== CORE UPDATE E2E DRILL PASS ==="
