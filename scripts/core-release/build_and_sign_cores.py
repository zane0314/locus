#!/usr/bin/env python3
"""
Locus Core Release Bot — Fail-Closed build, ELF 16 KiB & JNI ABI verification,
`.so.xz` packaging, and Ed25519 manifest v2 signing pipeline.

Private signing keys are ONLY read from an external file (`--private-key-pem`) or
environment variable (`LOCUS_CORE_SIGNING_KEY_PEM`), never committed to the repo.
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

STABLE_TAG_RE = re.compile(r"^v?\d+\.\d+\.\d+$")


def is_stable_release_tag(tag: str) -> bool:
    """Filters out alpha/beta/rc prerelease tags."""
    return bool(STABLE_TAG_RE.match(tag.strip()))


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
    return host_bin / "aarch64-linux-android23-clang", host_bin / "llvm-readelf"


def verify_jni_symbols(so_path: Path, readelf: Path, required: list[str]) -> None:
    out = subprocess.check_output([str(readelf), "--dyn-syms", str(so_path)], text=True)
    missing = [s for s in required if s not in out]
    if missing:
        raise RuntimeError(f"Missing required JNI exports in {so_path}: {missing}")


def check_patch_clean(repo_root: Path, patch_file: Path | None) -> None:
    """Fail-closed patch merge verification."""
    if not patch_file:
        return
    if not patch_file.is_file():
        raise RuntimeError(f"Patch file not found: {patch_file}")
    rc = subprocess.run(["git", "apply", "--check", str(patch_file)], cwd=repo_root)
    if rc.returncode != 0:
        raise RuntimeError(f"FAIL-CLOSED: patch conflict detected in {patch_file}; refusing to build/sign")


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


def sign_ed25519_openssl(private_pem_path: Path, payload_path: Path) -> str:
    """Signs raw payload bytes with Ed25519 private key via openssl and returns base64 signature."""
    with tempfile.NamedTemporaryFile(delete=False) as sig_tmp:
        sig_path = Path(sig_tmp.name)
    try:
        subprocess.check_call([
            "openssl", "pkeyutl", "-sign",
            "-inkey", str(private_pem_path),
            "-rawin", "-in", str(payload_path),
            "-out", str(sig_path),
        ])
        return base64.b64encode(sig_path.read_bytes()).decode("ascii")
    finally:
        if sig_path.exists():
            sig_path.unlink()


def raw_hex_seed_to_pkcs8_pem(hex_key_file: Path) -> tuple[Path, str]:
    """Converts a 32-byte raw hex Ed25519 seed file into a 0600 temp PKCS#8 PEM + returns (pem_path, pub_hex)."""
    raw_seed = bytes.fromhex(hex_key_file.read_text(encoding="utf-8").strip())
    if len(raw_seed) != 32:
        raise RuntimeError(f"Expected 32-byte Ed25519 hex seed in {hex_key_file}, got {len(raw_seed)} bytes")
    # RFC 8410 PKCS#8 PrivateKeyInfo prefix for Ed25519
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


def main() -> int:
    ap = argparse.ArgumentParser(description="Locus Core Release Bot (build, verify, package, Ed25519 sign)")
    ap.add_argument("--repo-root", default=str(Path(__file__).resolve().parents[2]))
    ap.add_argument("--out-dir", help="Output directory for .so.xz, cores-manifest.json, and .sig")
    ap.add_argument("--singbox-version", default="1.14.10-locus.1")
    ap.add_argument("--upstream-version", default="1.14.10")
    ap.add_argument("--manifest-seq", type=int, default=int(time.strftime("%Y%m%d%H")))
    ap.add_argument("--abi-version", type=int, default=1)
    ap.add_argument("--min-app-version-code", type=int, default=27)
    ap.add_argument("--key-id", default="v1")
    ap.add_argument("--primary-base-url", help="Primary mirror base URL (e.g. R2)")
    ap.add_argument("--backup-base-url", help="Backup base URL (e.g. GitHub Release)")
    ap.add_argument("--release-notes", default="Automated sing-box core update")
    ap.add_argument("--private-key-pem", help="Path to Ed25519 private key PEM (never stored in repo)")
    ap.add_argument("--private-key-hex-file", help="Path to 32-byte raw hex Ed25519 private key file (never stored in repo)")
    ap.add_argument("--generate-test-key", action="store_true", help="Generate ephemeral test Ed25519 key in out-dir")
    ap.add_argument("--patch-check", help="Optional patch file to verify fail-closed before building")
    ap.add_argument("--skip-tests", action="store_true", help="Skip go test -race (only for pre-verified CI stages)")
    ap.add_argument("--check-tag", help="Validate an upstream release tag is stable (non-prerelease) and exit")
    args = ap.parse_args()

    if args.check_tag:
        if not is_stable_release_tag(args.check_tag):
            print(f"REJECTED_PRERELEASE_TAG: {args.check_tag}", file=sys.stderr)
            return 2
        print(f"STABLE_TAG_OK: {args.check_tag}")
        return 0

    if not args.out_dir or not args.primary_base_url or not args.backup_base_url:
        ap.error("--out-dir, --primary-base-url, and --backup-base-url are required unless --check-tag is set")

    repo_root = Path(args.repo_root).resolve()
    out_dir = Path(args.out_dir).resolve()
    out_dir.mkdir(parents=True, exist_ok=True)

    # 1. Fail-closed patch & test gates
    if args.patch_check:
        check_patch_clean(repo_root, Path(args.patch_check))
    if not args.skip_tests:
        run_go_race_tests(repo_root)

    # 2. Resolve private key (file, env, or test keygen)
    tmp_key_file: Path | None = None
    pub_hex = ""
    if args.generate_test_key:
        priv_pem, pub_hex = generate_test_keypair(out_dir)
    elif args.private_key_hex_file:
        tmp_key_file, pub_hex = raw_hex_seed_to_pkcs8_pem(Path(args.private_key_hex_file))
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
        asset_name = f"locus-core-singbox-{args.singbox_version}-arm64-v8a.so.xz"
        xz_path = out_dir / asset_name

        build_singbox_so(repo_root, so_path, args.singbox_version, cc_bin)
        verify_elf_arm64_16k(so_path)
        verify_jni_symbols(so_path, readelf, REQUIRED_SINGBOX_JNI_SYMS)
        compress_xz(so_path, xz_path)

        primary = args.primary_base_url.rstrip("/")
        backup = args.backup_base_url.rstrip("/")
        manifest = {
            "schema": 2,
            "manifestSeq": args.manifest_seq,
            "publishedAt": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
            "abi": "arm64-v8a",
            "keyId": args.key_id,
            "cores": {
                "sing-box": {
                    "coreVersion": args.singbox_version,
                    "upstreamVersion": args.upstream_version,
                    "abiVersion": args.abi_version,
                    "minAppVersionCode": args.min_app_version_code,
                    "soName": "liblocus_singbox.so",
                    "assetName": asset_name,
                    "compressedSha256": sha256_file(xz_path),
                    "compressedBytes": xz_path.stat().st_size,
                    "soSha256": sha256_file(so_path),
                    "soBytes": so_path.stat().st_size,
                    "releaseNotes": args.release_notes,
                    "urls": [
                        f"{primary}/{asset_name}",
                        f"{backup}/{asset_name}",
                    ],
                }
            },
        }
        manifest_path = out_dir / "cores-manifest.json"
        manifest_path.write_text(json.dumps(manifest, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
        sig_b64 = sign_ed25519_openssl(priv_pem, manifest_path)
        sig_path = out_dir / "cores-manifest.json.sig"
        sig_path.write_text(sig_b64 + "\n", encoding="utf-8")

        summary = {
            "manifest": str(manifest_path),
            "signature": str(sig_path),
            "archive": str(xz_path),
            "singboxVersion": args.singbox_version,
            "manifestSeq": args.manifest_seq,
            "publicKeyHex": pub_hex,
        }
        print(json.dumps(summary, indent=2))
        return 0
    finally:
        if tmp_key_file and tmp_key_file.exists():
            tmp_key_file.unlink()


if __name__ == "__main__":
    sys.exit(main())
