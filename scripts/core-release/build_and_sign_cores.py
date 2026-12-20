#!/usr/bin/env python3
"""
Locus Core Release Bot — Fail-Closed upstream check, gVisor overlay preparation,
Go race test, AArch64 16 KiB ELF & JNI ABI verification, `.so.xz` packaging,
and Ed25519 manifest v2 signing pipeline.

Private signing keys are ONLY read from an external file (`--private-key-pem`,
`--private-key-hex-file`) or environment variable (`LOCUS_CORE_SIGNING_KEY_PEM`),
never committed to the repository and never printed to stdout/stderr.
"""
import argparse
import base64
import hashlib
import json
import os
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

REQUIRED_SINGBOX_JNI_SYMS = [
    "Java_com_zane_zanebox_core_SingBoxNative_nativeAbiVersion",
    "Java_com_zane_zanebox_core_SingBoxNative_nativeVersion",
    "Java_com_zane_zanebox_core_SingBoxNative_nativeInitPlatform",
    "Java_com_zane_zanebox_core_SingBoxNative_nativeSetNetworkChangeResetConnections",
    "Java_com_zane_zanebox_core_SingBoxNative_nativeResetAllConnections",
    "Java_com_zane_zanebox_core_SingBoxNative_nativeUpdateDefaultInterface",
    "Java_com_zane_zanebox_core_SingBoxNative_nativeBoxCreate",
    "Java_com_zane_zanebox_core_SingBoxNative_nativeBoxStart",
    "Java_com_zane_zanebox_core_SingBoxNative_nativeBoxClose",
    "Java_com_zane_zanebox_core_SingBoxNative_nativeBoxRelease",
    "Java_com_zane_zanebox_core_SingBoxNative_nativeUrlTestSingle",
    "Java_com_zane_zanebox_core_SingBoxNative_nativeUrlTestDetail",
    "Java_com_zane_zanebox_core_SingBoxNative_nativeSpeedTestCreate",
    "Java_com_zane_zanebox_core_SingBoxNative_nativeStunTest",
    "Java_com_zane_zanebox_core_SingBoxNative_nativeHttpGetViaBox",
    "Java_com_zane_zanebox_core_SingBoxNative_nativeSubDnsCreate",
    "Java_com_zane_zanebox_core_SingBoxNative_nativeSubDnsLookup",
    "Java_com_zane_zanebox_core_SingBoxNative_nativeSubDnsCancel",
]

STABLE_TAG_RE = re.compile(r"^v?(\d+\.\d+\.\d+)$")
LOCUS_REV_RE = re.compile(r"^(.+)-locus\.(\d+)$")

GVISOR_MOD = "github.com/sagernet/gvisor"
GVISOR_VERSION = "v0.0.0-20260727.0-sing-box-mod.1"

EXTRA_CORE_DEFAULTS = {
    "xray": {
        "coreVersion": "26.11.09-676eaf66f8f0",
        "upstreamVersion": "v1.261109.0",
        "releaseNotes": "Xray-core (libXray v1.261109.0 / rev 676eaf66f8f0)",
    },
    "mihomo": {
        "coreVersion": "1.19.34",
        "upstreamVersion": "v1.19.34",
        "releaseNotes": "Mihomo v1.19.34",
    },
}


def is_stable_release_tag(tag: str) -> bool:
    """Filters out alpha/beta/rc prerelease tags."""
    return bool(STABLE_TAG_RE.match(tag.strip()))


def normalize_stable_version(tag: str) -> str:
    m = STABLE_TAG_RE.match(tag.strip())
    if not m:
        raise RuntimeError(f"REJECTED_PRERELEASE_TAG: {tag}")
    return m.group(1)


def http_get_json(url: str, headers: dict[str, str] | None = None, timeout: int = 20) -> object:
    req_headers = {"User-Agent": "Locus-CoreReleaseBot/2.0", "Accept": "application/vnd.github+json"}
    if headers:
        req_headers.update(headers)
    req = urllib.request.Request(url, headers=req_headers)
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return json.loads(resp.read().decode("utf-8"))


def fetch_latest_upstream_stable(repo: str, github_token: str = "") -> tuple[str, str]:
    """Returns (normalized_version, raw_tag_name) for the newest non-draft, non-prerelease stable tag."""
    headers = {}
    if github_token:
        headers["Authorization"] = f"Bearer {github_token}"
    releases = http_get_json(f"https://api.github.com/repos/{repo}/releases?per_page=30", headers=headers)
    if not isinstance(releases, list):
        raise RuntimeError(f"Unexpected GitHub releases payload for {repo}")
    for rel in releases:
        if not isinstance(rel, dict):
            continue
        if rel.get("draft") or rel.get("prerelease"):
            continue
        tag = str(rel.get("tag_name") or "").strip()
        if is_stable_release_tag(tag):
            return normalize_stable_version(tag), tag
    raise RuntimeError(f"No stable release tag found in {repo}")


def fetch_live_manifest(url: str) -> dict | None:
    """Fetches current online cores-manifest.json; returns None on HTTP 404 (first bootstrap)."""
    req = urllib.request.Request(url, headers={"User-Agent": "Locus-CoreReleaseBot/2.0"})
    try:
        with urllib.request.urlopen(req, timeout=20) as resp:
            data = json.loads(resp.read().decode("utf-8"))
            return data if isinstance(data, dict) else None
    except urllib.error.HTTPError as e:
        if e.code == 404:
            return None
        raise


def compute_next_singbox_version(upstream_ver: str, live_manifest: dict | None, override_ver: str = "") -> str:
    if override_ver.strip():
        return override_ver.strip()
    if live_manifest and isinstance(live_manifest.get("cores"), dict):
        sb = live_manifest["cores"].get("sing-box")
        if isinstance(sb, dict):
            cur_up = str(sb.get("upstreamVersion") or "").strip().lstrip("v")
            cur_ver = str(sb.get("coreVersion") or "").strip()
            if cur_up == upstream_ver:
                m = LOCUS_REV_RE.match(cur_ver)
                if m and m.group(1) == upstream_ver:
                    return f"{upstream_ver}-locus.{int(m.group(2)) + 1}"
    return f"{upstream_ver}-locus.1"


def compute_next_manifest_seq(live_manifest: dict | None, explicit_seq: int | None = None) -> int:
    time_seq = int(time.strftime("%Y%m%d%H"))
    prev_seq = 0
    if live_manifest:
        try:
            prev_seq = int(live_manifest.get("manifestSeq") or 0)
        except (TypeError, ValueError):
            prev_seq = 0
    if explicit_seq is not None and explicit_seq > 0:
        return max(explicit_seq, prev_seq + 1)
    return max(time_seq, prev_seq + 1)


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def verify_elf_arm64_16k(so_path: Path) -> None:
    data = so_path.read_bytes()
    if len(data) < 64 or data[:4] != b"\x7fELF":
        raise RuntimeError(f"Not an ELF binary: {so_path}")
    if data[4] != 2 or data[5] != 1:
        raise RuntimeError(f"Not 64-bit little-endian ELF: {so_path}")
    e_machine = struct.unpack_from("<H", data, 18)[0]
    if e_machine != 183:
        raise RuntimeError(f"Not AArch64 (e_machine={e_machine}): {so_path}")
    e_phoff = struct.unpack_from("<Q", data, 32)[0]
    e_phentsize = struct.unpack_from("<H", data, 54)[0]
    e_phnum = struct.unpack_from("<H", data, 56)[0]
    load_count = 0
    for i in range(e_phnum):
        off = e_phoff + i * e_phentsize
        p_type = struct.unpack_from("<I", data, off)[0]
        if p_type == 1:  # PT_LOAD
            load_count += 1
            p_align = struct.unpack_from("<Q", data, off + 48)[0]
            if p_align < 16384 or (p_align % 16384) != 0:
                raise RuntimeError(f"PT_LOAD segment not 16 KiB aligned (p_align={p_align}): {so_path}")
    if load_count == 0:
        raise RuntimeError(f"No PT_LOAD segments found: {so_path}")


def find_ndk_tools() -> tuple[Path, Path]:
    android_home = Path(os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT") or Path.home() / ".android-sdk")
    ndk_env = os.environ.get("ANDROID_NDK_HOME", "").strip()
    ndk_root = Path(ndk_env) if ndk_env else Path("/nonexistent")
    if not ndk_root.is_dir():
        ndks = sorted((android_home / "ndk").glob("*"))
        if not ndks:
            raise RuntimeError(f"Android NDK not found under {android_home / 'ndk'}")
        ndk_root = ndks[-1]
    hosts = sorted((ndk_root / "toolchains" / "llvm" / "prebuilt").glob("*"))
    if not hosts:
        raise RuntimeError(f"NDK LLVM host dir not found under {ndk_root}")
    host_bin = hosts[0] / "bin"
    cc_bin = host_bin / "aarch64-linux-android23-clang"
    readelf = host_bin / "llvm-readelf"
    if not cc_bin.is_file() or not readelf.is_file():
        raise RuntimeError(f"NDK tools missing under {host_bin}")
    return cc_bin, readelf


def verify_jni_symbols(so_path: Path, readelf: Path, required: list[str]) -> None:
    out = subprocess.check_output([str(readelf), "--dyn-syms", str(so_path)], text=True)
    missing = [s for s in required if s not in out]
    if missing:
        raise RuntimeError(f"Missing required JNI exports in {so_path}: {missing}")


def prepare_gvisor_overlay(repo_root: Path) -> None:
    """Prepares native/.build/gvisor from locked upstream Go module + Locus patch (fail-closed)."""
    native_root = repo_root / "native"
    patch_file = native_root / "patches" / f"gvisor-{GVISOR_VERSION}.patch"
    overlay_dir = native_root / ".build" / "gvisor"
    stamp_file = native_root / ".build" / "gvisor.stamp"

    if not patch_file.is_file():
        raise RuntimeError(f"FAIL-CLOSED: missing gVisor patch {patch_file}")

    h = hashlib.sha256()
    h.update((GVISOR_VERSION + "\n").encode("utf-8"))
    h.update(patch_file.read_bytes())
    desired_stamp = h.hexdigest()

    if (overlay_dir / "go.mod").is_file() and stamp_file.is_file():
        if stamp_file.read_text(encoding="utf-8").strip() == desired_stamp:
            return

    gomodcache = subprocess.check_output(["go", "env", "GOMODCACHE"], text=True).strip()
    upstream_dir = Path(gomodcache) / f"{GVISOR_MOD}@{GVISOR_VERSION}"
    if not (upstream_dir / "go.mod").is_file():
        env = os.environ.copy()
        env["GOFLAGS"] = ""
        subprocess.check_call(
            ["go", "mod", "download", f"{GVISOR_MOD}@{GVISOR_VERSION}"],
            cwd=native_root / "sing-tun",
            env=env,
        )
    if not (upstream_dir / "go.mod").is_file():
        raise RuntimeError(f"FAIL-CLOSED: upstream gVisor module missing in cache: {upstream_dir}")

    (native_root / ".build").mkdir(parents=True, exist_ok=True)
    tmp_dir = native_root / ".build" / f"gvisor.tmp.{os.getpid()}"
    if tmp_dir.exists():
        shutil.rmtree(tmp_dir)
    shutil.copytree(upstream_dir, tmp_dir)
    for root, dirs, files in os.walk(tmp_dir):
        os.chmod(root, os.stat(root).st_mode | 0o200)
        for name in files:
            fp = Path(root) / name
            os.chmod(fp, os.stat(fp).st_mode | 0o200)

    rc = subprocess.run(["patch", "-d", str(tmp_dir), "-p1", "-s"], input=patch_file.read_bytes())
    if rc.returncode != 0:
        shutil.rmtree(tmp_dir, ignore_errors=True)
        raise RuntimeError(f"FAIL-CLOSED: gVisor patch failed to apply cleanly: {patch_file}")

    if overlay_dir.exists():
        shutil.rmtree(overlay_dir)
    tmp_dir.rename(overlay_dir)
    stamp_file.write_text(desired_stamp + "\n", encoding="utf-8")


def check_patch_clean(repo_root: Path, patch_file: Path | None) -> None:
    """Fail-closed patch merge verification."""
    if not patch_file:
        return
    if not patch_file.is_file():
        raise RuntimeError(f"Patch file not found: {patch_file}")
    rc = subprocess.run(["git", "apply", "--check", str(patch_file)], cwd=repo_root)
    if rc.returncode != 0:
        raise RuntimeError(f"FAIL-CLOSED: patch conflict detected in {patch_file}; refusing to build/sign")


def ensure_libcore_go_sum(repo_root: Path) -> None:
    """Populates libcore/go.sum on clean CI checkouts (libcore/.gitignore ignores go.sum)."""
    libcore_dir = repo_root / "native" / "OwnBoxForAndroid" / "libcore"
    go_sum = libcore_dir / "go.sum"
    if go_sum.is_file() and go_sum.stat().st_size > 0:
        return
    env = os.environ.copy()
    env["GOFLAGS"] = ""
    subprocess.check_call(["go", "mod", "tidy"], cwd=libcore_dir, env=env)


def run_go_race_tests(repo_root: Path) -> None:
    """Fail-closed Go race test gate."""
    libcore_dir = repo_root / "native" / "OwnBoxForAndroid" / "libcore"
    rc = subprocess.run(
        ["go", "test", "-race", "-tags", "with_gvisor", "."],
        cwd=libcore_dir,
    )
    if rc.returncode != 0:
        raise RuntimeError("FAIL-CLOSED: go test -race failed; refusing to build/sign")


def build_singbox_so(repo_root: Path, out_so: Path, version_string: str, cc_bin: Path) -> None:
    libcore_dir = repo_root / "native" / "OwnBoxForAndroid" / "libcore"
    env = os.environ.copy()
    env.update({
        "CGO_ENABLED": "1",
        "GOOS": "android",
        "GOARCH": "arm64",
        "CC": str(cc_bin),
        "GOTOOLCHAIN": "local",
        "GOFLAGS": "-mod=readonly",
    })
    ldflags = f"-s -w -X github.com/sagernet/sing-box/constant.Version={version_string} -extldflags=-Wl,-z,max-page-size=16384"
    tags = "with_conntrack,with_gvisor,with_quic,with_wireguard,with_utls,with_clash_api"
    subprocess.check_call(
        [
            "go", "build", "-buildmode=c-shared", "-trimpath", "-buildvcs=false",
            f"-tags={tags}", f"-ldflags={ldflags}",
            "-o", str(out_so), "./cmd/singboxjni",
        ],
        cwd=libcore_dir,
        env=env,
    )
    hdr = out_so.with_suffix(".h")
    if hdr.exists():
        hdr.unlink()


def compress_xz(src: Path, dst: Path) -> None:
    with dst.open("wb") as out_f:
        subprocess.check_call(["xz", "-6", "-T0", "-c", str(src)], stdout=out_f)


def sign_and_verify_ed25519_openssl(private_pem_path: Path, payload_path: Path) -> tuple[str, str]:
    """Signs raw payload bytes with Ed25519 via openssl, self-verifies, and returns (sig_b64, pub_hex)."""
    with tempfile.NamedTemporaryFile(delete=False) as sig_tmp, tempfile.NamedTemporaryFile(delete=False) as pub_tmp:
        sig_path = Path(sig_tmp.name)
        pub_path = Path(pub_tmp.name)
    try:
        subprocess.check_call([
            "openssl", "pkeyutl", "-sign",
            "-inkey", str(private_pem_path),
            "-rawin", "-in", str(payload_path),
            "-out", str(sig_path),
        ])
        subprocess.check_call(
            ["openssl", "pkey", "-in", str(private_pem_path), "-pubout", "-out", str(pub_path)],
            stderr=subprocess.DEVNULL,
        )
        subprocess.check_call([
            "openssl", "pkeyutl", "-verify",
            "-pubin", "-inkey", str(pub_path),
            "-rawin", "-in", str(payload_path),
            "-sigfile", str(sig_path),
        ], stdout=subprocess.DEVNULL)
        pub_der = subprocess.check_output(
            ["openssl", "pkey", "-in", str(private_pem_path), "-pubout", "-outform", "DER"],
            stderr=subprocess.DEVNULL,
        )
        sig_b64 = base64.b64encode(sig_path.read_bytes()).decode("ascii")
        return sig_b64, pub_der[-32:].hex()
    finally:
        for p in (sig_path, pub_path):
            if p.exists():
                p.unlink()


def raw_hex_seed_to_pkcs8_pem(hex_key_file: Path) -> tuple[Path, str]:
    """Converts a 32-byte raw hex Ed25519 seed file into a 0600 temp PKCS#8 PEM + returns (pem_path, pub_hex)."""
    raw_seed = bytes.fromhex(hex_key_file.read_text(encoding="utf-8").strip())
    if len(raw_seed) != 32:
        raise RuntimeError(f"Expected 32-byte Ed25519 hex seed in {hex_key_file}, got {len(raw_seed)} bytes")
    pkcs8_der = bytes.fromhex("302e020100300506032b657004220420") + raw_seed
    b64 = base64.b64encode(pkcs8_der).decode("ascii")
    pem_text = "-----BEGIN PRIVATE KEY-----\n" + "\n".join(b64[i:i+64] for i in range(0, len(b64), 64)) + "\n-----END PRIVATE KEY-----\n"
    tf = tempfile.NamedTemporaryFile("w", delete=False, suffix=".pem")
    tf.write(pem_text)
    tf.close()
    os.chmod(tf.name, 0o600)
    pem_path = Path(tf.name)
    pub_der = subprocess.check_output(
        ["openssl", "pkey", "-in", str(pem_path), "-pubout", "-outform", "DER"],
        stderr=subprocess.DEVNULL,
    )
    return pem_path, pub_der[-32:].hex()


def generate_test_keypair(out_dir: Path) -> tuple[Path, str]:
    """Generates a throwaway Ed25519 keypair for local testing; returns (priv_pem, pub_hex)."""
    priv_pem = out_dir / "test_ed25519_priv.pem"
    pub_der = out_dir / "test_ed25519_pub.der"
    subprocess.check_call(["openssl", "genpkey", "-algorithm", "ED25519", "-out", str(priv_pem)], stderr=subprocess.DEVNULL)
    subprocess.check_call(["openssl", "pkey", "-in", str(priv_pem), "-pubout", "-outform", "DER", "-out", str(pub_der)], stderr=subprocess.DEVNULL)
    raw_pub = pub_der.read_bytes()[-32:]
    return priv_pem, raw_pub.hex()


def build_candidate_urls(base_urls: list[str], asset_name: str) -> list[str]:
    out: list[str] = []
    for base in base_urls:
        clean = base.strip().rstrip("/")
        if not clean:
            continue
        if not (clean.startswith("https://") or clean.startswith("http://")):
            raise RuntimeError(f"Invalid base URL (must be http/https): {clean}")
        full = f"{clean}/{asset_name}"
        if full not in out:
            out.append(full)
    if not out:
        raise RuntimeError(f"No valid download URLs resolved for {asset_name}")
    return out


def build_extra_core_entries(
    repo_root: Path,
    base_urls: list[str],
    existing_manifest: dict | None,
    abi_version: int,
    min_app_version_code: int,
) -> dict[str, dict]:
    """Preserves valid xray/mihomo entries from existing manifest or seeds them from assets/extra-cores-manifest.json."""
    entries: dict[str, dict] = {}
    existing_cores = existing_manifest.get("cores", {}) if isinstance(existing_manifest, dict) else {}

    asset_manifest_path = repo_root / "app" / "src" / "main" / "assets" / "extra-cores-manifest.json"
    asset_cores: dict = {}
    if asset_manifest_path.is_file():
        asset_data = json.loads(asset_manifest_path.read_text(encoding="utf-8"))
        asset_cores = asset_data.get("cores", {}) if isinstance(asset_data, dict) else {}

    for kind in ("xray", "mihomo"):
        prev = existing_cores.get(kind) if isinstance(existing_cores, dict) else None
        if isinstance(prev, dict) and prev.get("compressedSha256") and prev.get("soSha256") and prev.get("urls"):
            entries[kind] = prev
            continue
        seed = asset_cores.get(kind) if isinstance(asset_cores, dict) else None
        if not isinstance(seed, dict):
            continue
        meta = EXTRA_CORE_DEFAULTS[kind]
        asset_name = str(seed["assetName"])
        urls = build_candidate_urls(base_urls, asset_name)
        fallback_url = str(seed.get("url") or "").strip()
        if fallback_url and fallback_url not in urls:
            urls.append(fallback_url)
        entries[kind] = {
            "coreVersion": meta["coreVersion"],
            "upstreamVersion": meta["upstreamVersion"],
            "abiVersion": abi_version,
            "minAppVersionCode": min_app_version_code,
            "soName": str(seed["soName"]),
            "assetName": asset_name,
            "compressedSha256": str(seed["compressedSha256"]).lower(),
            "compressedBytes": int(seed["compressedBytes"]),
            "soSha256": str(seed["soSha256"]).lower(),
            "soBytes": int(seed["soBytes"]),
            "releaseNotes": meta["releaseNotes"],
            "urls": urls,
        }
    return entries


def main() -> int:
    ap = argparse.ArgumentParser(description="Locus Core Release Bot (upstream check, build, verify, package, Ed25519 sign)")
    ap.add_argument("--repo-root", default=str(Path(__file__).resolve().parents[2]))
    ap.add_argument("--out-dir", help="Output directory for .so.xz, cores-manifest.json, and .sig")
    ap.add_argument("--singbox-version", default="")
    ap.add_argument("--upstream-version", default="")
    ap.add_argument("--manifest-seq", type=int, default=0)
    ap.add_argument("--abi-version", type=int, default=1)
    ap.add_argument("--min-app-version-code", type=int, default=27)
    ap.add_argument("--key-id", default="v1")
    ap.add_argument("--primary-base-url", default="", help="Optional primary mirror base URL (e.g. R2)")
    ap.add_argument("--backup-base-url", default="", help="GitHub Release base URL")
    ap.add_argument("--release-notes", default="Automated sing-box core update")
    ap.add_argument("--existing-manifest-url", default="", help="Live cores-manifest.json URL for monotonic seq & extra-core preservation")
    ap.add_argument("--private-key-pem", help="Path to Ed25519 private key PEM (never stored in repo)")
    ap.add_argument("--private-key-hex-file", help="Path to 32-byte raw hex Ed25519 private key file (never stored in repo)")
    ap.add_argument("--generate-test-key", action="store_true", help="Generate ephemeral test Ed25519 key in out-dir")
    ap.add_argument("--patch-check", help="Optional patch file to verify fail-closed before building")
    ap.add_argument("--skip-tests", action="store_true", help="Skip go test -race (only for pre-verified CI stages)")
    ap.add_argument("--check-tag", help="Validate an upstream release tag is stable (non-prerelease) and exit")
    ap.add_argument("--check-upstream", action="store_true", help="Query SagerNet/sing-box stable release vs live manifest and output JSON decision")
    ap.add_argument("--upstream-repo", default="SagerNet/sing-box")
    ap.add_argument("--force", action="store_true", help="Force rebuild even if upstream version matches live manifest")
    args = ap.parse_args()

    if args.check_tag:
        if not is_stable_release_tag(args.check_tag):
            print(f"REJECTED_PRERELEASE_TAG: {args.check_tag}", file=sys.stderr)
            return 2
        print(f"STABLE_TAG_OK: {args.check_tag}")
        return 0

    if args.check_upstream:
        gh_token = os.environ.get("GITHUB_TOKEN", "").strip()
        if args.upstream_version.strip():
            upstream_ver = normalize_stable_version(args.upstream_version)
            raw_tag = args.upstream_version.strip()
        else:
            upstream_ver, raw_tag = fetch_latest_upstream_stable(args.upstream_repo, gh_token)
        live = fetch_live_manifest(args.existing_manifest_url) if args.existing_manifest_url else None
        live_up = ""
        if live and isinstance(live.get("cores"), dict):
            sb = live["cores"].get("sing-box")
            if isinstance(sb, dict):
                live_up = str(sb.get("upstreamVersion") or "").strip().lstrip("v")
        should_build = bool(args.force or live is None or live_up != upstream_ver)
        singbox_ver = compute_next_singbox_version(upstream_ver, live, args.singbox_version)
        next_seq = compute_next_manifest_seq(live, args.manifest_seq if args.manifest_seq > 0 else None)
        decision = {
            "shouldBuild": should_build,
            "upstreamVersion": upstream_ver,
            "upstreamTag": raw_tag,
            "liveUpstreamVersion": live_up,
            "singboxVersion": singbox_ver,
            "manifestSeq": next_seq,
            "bootstrap": live is None,
        }
        print(json.dumps(decision, indent=2))
        return 0

    if not args.out_dir or (not args.primary_base_url.strip() and not args.backup_base_url.strip()):
        ap.error("--out-dir and at least one of --primary-base-url / --backup-base-url are required")

    upstream_ver = normalize_stable_version(args.upstream_version or "1.14.10")
    live_manifest = fetch_live_manifest(args.existing_manifest_url) if args.existing_manifest_url else None
    singbox_ver = compute_next_singbox_version(upstream_ver, live_manifest, args.singbox_version)
    manifest_seq = compute_next_manifest_seq(live_manifest, args.manifest_seq if args.manifest_seq > 0 else None)

    repo_root = Path(args.repo_root).resolve()
    out_dir = Path(args.out_dir).resolve()
    out_dir.mkdir(parents=True, exist_ok=True)

    # 1. Fail-closed gVisor overlay, go.sum bootstrap, optional patch check, and Go race test gates
    prepare_gvisor_overlay(repo_root)
    ensure_libcore_go_sum(repo_root)
    if args.patch_check:
        check_patch_clean(repo_root, Path(args.patch_check))
    if not args.skip_tests:
        run_go_race_tests(repo_root)

    # 2. Resolve private key (file, env, or test keygen)
    tmp_key_file: Path | None = None
    if args.generate_test_key:
        priv_pem, _ = generate_test_keypair(out_dir)
    elif args.private_key_hex_file:
        tmp_key_file, _ = raw_hex_seed_to_pkcs8_pem(Path(args.private_key_hex_file))
        priv_pem = tmp_key_file
    elif args.private_key_pem:
        priv_pem = Path(args.private_key_pem)
    elif os.environ.get("LOCUS_CORE_SIGNING_KEY_PEM"):
        tf = tempfile.NamedTemporaryFile("w", delete=False, suffix=".pem")
        tf.write(os.environ["LOCUS_CORE_SIGNING_KEY_PEM"])
        tf.close()
        os.chmod(tf.name, 0o600)
        tmp_key_file = Path(tf.name)
        priv_pem = tmp_key_file
    else:
        raise RuntimeError("Missing Ed25519 private key (--private-key-pem, LOCUS_CORE_SIGNING_KEY_PEM, or --generate-test-key)")

    try:
        cc_bin, readelf = find_ndk_tools()
        so_path = out_dir / "liblocus_singbox.so"
        asset_name = f"locus-core-singbox-{singbox_ver}-arm64-v8a.so.xz"
        xz_path = out_dir / asset_name

        build_singbox_so(repo_root, so_path, singbox_ver, cc_bin)
        verify_elf_arm64_16k(so_path)
        verify_jni_symbols(so_path, readelf, REQUIRED_SINGBOX_JNI_SYMS)
        compress_xz(so_path, xz_path)

        base_urls = [args.primary_base_url, args.backup_base_url]
        singbox_urls = build_candidate_urls(base_urls, asset_name)
        cores: dict[str, dict] = {
            "sing-box": {
                "coreVersion": singbox_ver,
                "upstreamVersion": upstream_ver,
                "abiVersion": args.abi_version,
                "minAppVersionCode": args.min_app_version_code,
                "soName": "liblocus_singbox.so",
                "assetName": asset_name,
                "compressedSha256": sha256_file(xz_path),
                "compressedBytes": xz_path.stat().st_size,
                "soSha256": sha256_file(so_path),
                "soBytes": so_path.stat().st_size,
                "releaseNotes": args.release_notes,
                "urls": singbox_urls,
            }
        }
        cores.update(build_extra_core_entries(
            repo_root=repo_root,
            base_urls=base_urls,
            existing_manifest=live_manifest,
            abi_version=args.abi_version,
            min_app_version_code=args.min_app_version_code,
        ))

        manifest = {
            "schema": 2,
            "manifestSeq": manifest_seq,
            "publishedAt": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
            "abi": "arm64-v8a",
            "keyId": args.key_id,
            "cores": cores,
        }
        manifest_path = out_dir / "cores-manifest.json"
        manifest_path.write_text(json.dumps(manifest, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
        sig_b64, pub_hex = sign_and_verify_ed25519_openssl(priv_pem, manifest_path)
        sig_path = out_dir / "cores-manifest.json.sig"
        sig_path.write_text(sig_b64 + "\n", encoding="utf-8")

        summary = {
            "manifest": str(manifest_path),
            "signature": str(sig_path),
            "archive": str(xz_path),
            "singboxVersion": singbox_ver,
            "upstreamVersion": upstream_ver,
            "manifestSeq": manifest_seq,
            "coresIncluded": list(cores.keys()),
            "publicKeyHex": pub_hex,
        }
        print(json.dumps(summary, indent=2))
        return 0
    finally:
        if tmp_key_file and tmp_key_file.exists():
            tmp_key_file.unlink()


if __name__ == "__main__":
    sys.exit(main())
