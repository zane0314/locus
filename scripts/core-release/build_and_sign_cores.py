#!/usr/bin/env python3
"""
Locus Core Release Bot — Fail-Closed upstream check, isolated SagerNet/sing-box
tag checkout & explicit patch application, gVisor overlay staging, Go module
binding verification, Go race test, AArch64 16 KiB ELF & JNI ABI verification,
verified Xray/Mihomo binary runtime version resolution, `.so.xz` packaging,
and Ed25519 manifest v2 signing pipeline.

Private signing keys are ONLY read from an external file (`--private-key-pem`,
`--private-key-hex-file`) or environment variable (`LOCUS_CORE_SIGNING_KEY_PEM`),
never committed to the repository and never printed to stdout/stderr.
"""
from __future__ import annotations

import argparse
import base64
import json
import os
import re
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from extra_core_verify import (  # noqa: E402
    build_candidate_urls,
    resolve_verified_extra_core_entries,
    sha256_file,
    verify_elf_arm64_16k,
)
from singbox_source import (  # noqa: E402
    DEFAULT_SINGBOX_GIT_URL,
    canonical_upstream_tag,
    is_stable_release_tag,
    normalize_stable_version,
    prepare_isolated_singbox_workspace,
    resolve_upstream_tag_commit,
    validate_singbox_version_matches_upstream,
)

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

LOCUS_REV_RE = re.compile(r"^(.+)-locus\.(\d+)$")


def http_get_json(url: str, headers: dict[str, str] | None = None, timeout: int = 20) -> object:
    req_headers = {"User-Agent": "Locus-CoreReleaseBot/2.0", "Accept": "application/vnd.github+json"}
    if headers:
        req_headers.update(headers)
    req = urllib.request.Request(url, headers=req_headers)
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return json.loads(resp.read().decode("utf-8"))


def fetch_latest_upstream_stable(repo: str, github_token: str = "") -> tuple[str, str]:
    """Returns (normalized_version, raw_tag_name) for the newest non-draft, non-prerelease stable tag."""
    headers: dict[str, str] = {}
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


def load_existing_manifest(manifest_url: str, manifest_file: str) -> dict | None:
    if manifest_file.strip():
        path = Path(manifest_file.strip()).resolve()
        if not path.is_file():
            raise RuntimeError(f"FAIL-CLOSED: existing manifest file not found: {path}")
        data = json.loads(path.read_text(encoding="utf-8"))
        if not isinstance(data, dict):
            raise RuntimeError(f"FAIL-CLOSED: invalid JSON object in {path}")
        return data
    if manifest_url.strip():
        return fetch_live_manifest(manifest_url.strip())
    return None


def compute_next_singbox_version(upstream_ver: str, live_manifest: dict | None, override_ver: str = "") -> str:
    if override_ver.strip():
        validate_singbox_version_matches_upstream(upstream_ver, override_ver.strip())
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
        raise RuntimeError(f"FAIL-CLOSED: Missing required JNI exports in {so_path}: {missing}")


def verify_singbox_embedded_version(so_path: Path, version_string: str) -> None:
    """Fail-closed check that compiled liblocus_singbox.so embeds the target constant.Version string."""
    needle = version_string.encode("utf-8")
    if not needle or needle not in so_path.read_bytes():
        raise RuntimeError(f"FAIL-CLOSED: compiled {so_path} does not embed expected version '{version_string}'")


def run_go_race_tests(libcore_dir: Path) -> None:
    """Fail-closed Go race test gate inside isolated libcore workspace."""
    env = os.environ.copy()
    env["GOWORK"] = "off"
    env["GOTOOLCHAIN"] = "local"
    env["GOFLAGS"] = "-mod=readonly"
    rc = subprocess.run(
        ["go", "test", "-race", "-tags", "with_gvisor", "."],
        cwd=libcore_dir,
        env=env,
    )
    if rc.returncode != 0:
        raise RuntimeError("FAIL-CLOSED: go test -race failed; refusing to build/sign")


def build_singbox_so(libcore_dir: Path, out_so: Path, version_string: str, cc_bin: Path) -> None:
    env = os.environ.copy()
    env.update({
        "CGO_ENABLED": "1",
        "GOOS": "android",
        "GOARCH": "arm64",
        "CC": str(cc_bin),
        "GOTOOLCHAIN": "local",
        "GOWORK": "off",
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
    pem_text = "-----BEGIN PRIVATE KEY-----\n" + "\n".join(b64[i:i + 64] for i in range(0, len(b64), 64)) + "\n-----END PRIVATE KEY-----\n"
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


def main() -> int:
    ap = argparse.ArgumentParser(description="Locus Core Release Bot (isolated upstream build, verify, package, Ed25519 sign)")
    ap.add_argument("--repo-root", default=str(Path(__file__).resolve().parents[2]))
    ap.add_argument("--out-dir", help="Output directory for .so.xz, cores-manifest.json, and .sig")
    ap.add_argument("--singbox-version", default="")
    ap.add_argument("--upstream-version", default="")
    ap.add_argument("--expected-upstream-commit", default="", help="Optional pinned 40-char commit SHA for upstream sing-box tag")
    ap.add_argument("--singbox-source-repo", default=DEFAULT_SINGBOX_GIT_URL, help="Git URL for SagerNet/sing-box upstream source")
    ap.add_argument("--singbox-patch-dir", default="", help="Override directory containing Locus sing-box *.patch files")
    ap.add_argument("--work-parent-dir", default="", help="Parent directory for isolated build workspace (defaults to system tmp)")
    ap.add_argument("--manifest-seq", type=int, default=0)
    ap.add_argument("--abi-version", type=int, default=1)
    ap.add_argument("--min-app-version-code", type=int, default=27)
    ap.add_argument("--key-id", default="v1")
    ap.add_argument("--primary-base-url", default="", help="Optional primary mirror base URL (e.g. R2)")
    ap.add_argument("--backup-base-url", default="", help="GitHub Release base URL")
    ap.add_argument("--release-notes", default="Automated sing-box core update")
    ap.add_argument("--existing-manifest-url", default="", help="Live cores-manifest.json URL for monotonic seq & extra-core preservation")
    ap.add_argument("--existing-manifest-file", default="", help="Local cores-manifest.json file (alternative to --existing-manifest-url)")
    ap.add_argument("--xray-archive", default="", help="Optional local verified locus-core-xray-*.so.xz archive")
    ap.add_argument("--mihomo-archive", default="", help="Optional local verified locus-core-mihomo-*.so.xz archive")
    ap.add_argument("--private-key-pem", help="Path to Ed25519 private key PEM (never stored in repo)")
    ap.add_argument("--private-key-hex-file", help="Path to 32-byte raw hex Ed25519 private key file (never stored in repo)")
    ap.add_argument("--generate-test-key", action="store_true", help="Generate ephemeral test Ed25519 key in out-dir")
    ap.add_argument("--patch-check", help="Optional extra patch file to verify & apply fail-closed onto isolated sing-box source")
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
            upstream_ver, raw_tag = canonical_upstream_tag(args.upstream_version)
        else:
            upstream_ver, raw_tag = fetch_latest_upstream_stable(args.upstream_repo, gh_token)
        upstream_commit = resolve_upstream_tag_commit(args.singbox_source_repo, raw_tag)
        live = load_existing_manifest(args.existing_manifest_url, args.existing_manifest_file)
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
            "upstreamCommit": upstream_commit,
            "liveUpstreamVersion": live_up,
            "singboxVersion": singbox_ver,
            "manifestSeq": next_seq,
            "bootstrap": live is None,
        }
        print(json.dumps(decision, indent=2))
        return 0

    if not args.out_dir or (not args.primary_base_url.strip() and not args.backup_base_url.strip()):
        ap.error("--out-dir and at least one of --primary-base-url / --backup-base-url are required")

    upstream_ver, _upstream_tag = canonical_upstream_tag(args.upstream_version or "1.14.10")
    live_manifest = load_existing_manifest(args.existing_manifest_url, args.existing_manifest_file)
    singbox_ver = compute_next_singbox_version(upstream_ver, live_manifest, args.singbox_version)
    validate_singbox_version_matches_upstream(upstream_ver, singbox_ver)
    manifest_seq = compute_next_manifest_seq(live_manifest, args.manifest_seq if args.manifest_seq > 0 else None)

    repo_root = Path(args.repo_root).resolve()
    out_dir = Path(args.out_dir).resolve()
    out_dir.mkdir(parents=True, exist_ok=True)

    # 1. Resolve private key BEFORE doing expensive build so missing key fails fast.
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

    ws = None
    try:
        # 2. Isolated SagerNet/sing-box checkout + commit check + zero-fuzz patch apply + gVisor + go list -m binding check
        extra_patches = [Path(args.patch_check).resolve()] if args.patch_check else None
        patch_dir = Path(args.singbox_patch_dir).resolve() if args.singbox_patch_dir.strip() else None
        work_parent = Path(args.work_parent_dir).resolve() if args.work_parent_dir.strip() else None
        ws = prepare_isolated_singbox_workspace(
            repo_root=repo_root,
            upstream_version=upstream_ver,
            singbox_version=singbox_ver,
            source_repo_url=args.singbox_source_repo,
            expected_commit=args.expected_upstream_commit,
            patch_dir=patch_dir,
            extra_patches=extra_patches,
            work_parent_dir=work_parent,
        )

        # 3. Fail-closed Go race tests inside isolated libcore workspace
        if not args.skip_tests:
            run_go_race_tests(ws.libcore_dir)

        # 4. NDK r28 AArch64 16 KiB build, embedded version check, ELF 16 KiB & 18 JNI symbol gates, xz compress
        cc_bin, readelf = find_ndk_tools()
        so_path = out_dir / "liblocus_singbox.so"
        asset_name = f"locus-core-singbox-{singbox_ver}-arm64-v8a.so.xz"
        xz_path = out_dir / asset_name

        build_singbox_so(ws.libcore_dir, so_path, singbox_ver, cc_bin)
        verify_singbox_embedded_version(so_path, singbox_ver)
        verify_elf_arm64_16k(so_path)
        verify_jni_symbols(so_path, readelf, REQUIRED_SINGBOX_JNI_SYMS)
        compress_xz(so_path, xz_path)

        # 5. Build sing-box entry + cryptographically verify Xray/Mihomo binaries & resolve true runtime versions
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
        extra_entries, detected_extra_versions = resolve_verified_extra_core_entries(
            repo_root=repo_root,
            base_urls=base_urls,
            existing_manifest=live_manifest,
            abi_version=args.abi_version,
            min_app_version_code=args.min_app_version_code,
            xray_archive=Path(args.xray_archive).resolve() if args.xray_archive.strip() else None,
            mihomo_archive=Path(args.mihomo_archive).resolve() if args.mihomo_archive.strip() else None,
        )
        cores.update(extra_entries)

        # 6. Write manifest & Ed25519 sign + self-verify (only reached if EVERY gate succeeded)
        manifest = {
            "schema": 2,
            "manifestSeq": manifest_seq,
            "publishedAt": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
            "abi": "arm64-v8a",
            "keyId": args.key_id,
            "cores": cores,
        }
        manifest_path = out_dir / "cores-manifest.json"
        manifest_tmp = out_dir / ".cores-manifest.json.tmp"
        manifest_tmp.write_text(json.dumps(manifest, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
        sig_b64, pub_hex = sign_and_verify_ed25519_openssl(priv_pem, manifest_tmp)
        manifest_tmp.replace(manifest_path)
        sig_path = out_dir / "cores-manifest.json.sig"
        sig_path.write_text(sig_b64 + "\n", encoding="utf-8")

        summary = {
            "manifest": str(manifest_path),
            "signature": str(sig_path),
            "archive": str(xz_path),
            "singboxVersion": singbox_ver,
            "upstreamVersion": upstream_ver,
            "upstreamTag": ws.upstream_tag,
            "upstreamCommit": ws.upstream_commit,
            "resolvedSingboxDir": str(ws.resolved_singbox_dir),
            "resolvedGvisorDir": str(ws.resolved_gvisor_dir),
            "appliedPatches": list(ws.applied_patches),
            "singboxSoSha256": cores["sing-box"]["soSha256"],
            "singboxCompressedSha256": cores["sing-box"]["compressedSha256"],
            "detectedExtraVersions": detected_extra_versions,
            "manifestSeq": manifest_seq,
            "coresIncluded": list(cores.keys()),
            "publicKeyHex": pub_hex,
        }
        print(json.dumps(summary, indent=2))
        return 0
    finally:
        if ws is not None:
            ws.cleanup()
        if tmp_key_file and tmp_key_file.exists():
            tmp_key_file.unlink()


if __name__ == "__main__":
    sys.exit(main())
