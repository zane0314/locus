#!/usr/bin/env bash
set -Eeuo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
NATIVE_ROOT="$SCRIPT_DIR"
LIBCORE_ROOT="$NATIVE_ROOT/OwnBoxForAndroid/libcore"
EXTRA_CORES_ROOT="$NATIVE_ROOT/extra-cores"
BUILD_DIR="$LIBCORE_ROOT/.build"
SINGBOX_SO="$PROJECT_ROOT/app/src/main/jniLibs/arm64-v8a/liblocus_singbox.so"
INPUT_HASH_FILE="$BUILD_DIR/native-input.sha256"
EXTRA_CORES_BUILD_DIR="$EXTRA_CORES_ROOT/.build"
EXTRA_CORES_PACK_DIR="$PROJECT_ROOT/.build/extra-core-packs"
EXTRA_CORES_LEGACY_SO="$PROJECT_ROOT/app/src/main/jniLibs/arm64-v8a/libextra_cores.so"
EXTRA_CORES_XRAY_SO="$EXTRA_CORES_BUILD_DIR/libextra_xray.so"
EXTRA_CORES_MIHOMO_SO="$EXTRA_CORES_BUILD_DIR/libextra_mihomo.so"
EXTRA_CORES_XRAY_XZ="$EXTRA_CORES_PACK_DIR/locus-core-xray-arm64-v8a.so.xz"
EXTRA_CORES_MIHOMO_XZ="$EXTRA_CORES_PACK_DIR/locus-core-mihomo-arm64-v8a.so.xz"
EXTRA_CORES_MANIFEST="$PROJECT_ROOT/app/src/main/assets/extra-cores-manifest.json"
EXTRA_CORES_RELEASE_TAG="${EXTRA_CORES_RELEASE_TAG:-v2.0.0}"
EXTRA_CORES_RELEASE_BASE="https://github.com/zane0314/locus/releases/download/$EXTRA_CORES_RELEASE_TAG"
EXTRA_CORES_HASH_FILE="$EXTRA_CORES_BUILD_DIR/extra-cores-input.sha256"
VERIFY_DIR="$PROJECT_ROOT/.build/native-verify"
ABI_CHECK="$PROJECT_ROOT/tests/check_native_abi.py"

if [ -z "${ANDROID_HOME:-}" ] || [ ! -d "${ANDROID_HOME:-}" ]; then
  if [ -d "$HOME/.android-sdk" ]; then
    ANDROID_HOME="$HOME/.android-sdk"
  elif [ -d "$HOME/Library/Android/sdk" ]; then
    ANDROID_HOME="$HOME/Library/Android/sdk"
  else
    ANDROID_HOME="/opt/homebrew/share/android-commandlinetools"
  fi
fi
if [ -z "${ANDROID_NDK_HOME:-}" ] || [ ! -d "${ANDROID_NDK_HOME:-}" ]; then
  if [ -d "$ANDROID_HOME/ndk/25.0.8775105" ]; then
    ANDROID_NDK_HOME="$ANDROID_HOME/ndk/25.0.8775105"
  else
    ANDROID_NDK_HOME="$(find "$ANDROID_HOME/ndk" -mindepth 1 -maxdepth 1 -type d 2>/dev/null | LC_ALL=C sort -V | tail -n 1)"
  fi
fi
JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home}"
GO_VERSION="1.26.8"
GO_BIN="${GO_BIN:-}"
if [ -z "$GO_BIN" ]; then
  if [ -x "$PROJECT_ROOT/.toolchains/go-$GO_VERSION/go/bin/go" ]; then
    GO_BIN="$PROJECT_ROOT/.toolchains/go-$GO_VERSION/go/bin/go"
  else
    GO_BIN="$(command -v go || true)"
  fi
fi
EXTRA_GO_VERSION="1.27.3"
EXTRA_GO_BIN="${EXTRA_GO_BIN:-}"
if [ -z "$EXTRA_GO_BIN" ]; then
  if [ -x "$PROJECT_ROOT/.toolchains/go-$EXTRA_GO_VERSION/go/bin/go" ]; then
    EXTRA_GO_BIN="$PROJECT_ROOT/.toolchains/go-$EXTRA_GO_VERSION/go/bin/go"
  elif [ -x "$HOME/go/pkg/mod/golang.org/toolchain@v0.0.1-go$EXTRA_GO_VERSION.darwin-arm64/bin/go" ]; then
    EXTRA_GO_BIN="$HOME/go/pkg/mod/golang.org/toolchain@v0.0.1-go$EXTRA_GO_VERSION.darwin-arm64/bin/go"
  elif [ -x "$HOME/go/pkg/mod/golang.org/toolchain@v0.0.1-go$EXTRA_GO_VERSION.darwin-amd64/bin/go" ]; then
    EXTRA_GO_BIN="$HOME/go/pkg/mod/golang.org/toolchain@v0.0.1-go$EXTRA_GO_VERSION.darwin-amd64/bin/go"
  fi
fi
export GOPATH="${GOPATH:-$HOME/go}"
GOMOBILE_BIN="${GOMOBILE_BIN:-$GOPATH/bin/gomobile-matsuri}"
GOBIND_BIN="${GOBIND_BIN:-$GOPATH/bin/gobind-matsuri}"
PYTHON_BIN="${PYTHON_BIN:-$(command -v python3 || true)}"

export ANDROID_HOME ANDROID_NDK_HOME JAVA_HOME
export GOMODCACHE="${GOMODCACHE:-$GOPATH/pkg/mod}"
export GOTOOLCHAIN=local
export GOFLAGS=-mod=readonly
export GOBIND=gobind-matsuri
export PATH="$(dirname "$GO_BIN"):$JAVA_HOME/bin:$(dirname "$GOMOBILE_BIN"):/opt/homebrew/bin:$PATH"

GOMOBILE_VERSION="v0.0.0-20250830135019-17d6af34f6bd"
NDK_VERSION="$(sed -n 's/^Pkg.Revision = //p' "$ANDROID_NDK_HOME/source.properties" 2>/dev/null || echo '25.0.8775105')"
ANDROID_API=23
NATIVE_ABI="arm64-v8a"
NATIVE_ENTRY="jni/$NATIVE_ABI/libgojni.so"
NATIVE_TAGS='with_conntrack,with_gvisor,with_quic,with_wireguard,with_utls,with_clash_api'
NATIVE_LDFLAGS='-s -w -X github.com/sagernet/sing-box/constant.Version=1.14.10 -extldflags=-Wl,-z,max-page-size=16384'
GVISOR_MOD='github.com/sagernet/gvisor'
GVISOR_VERSION='v0.0.0-20260727.0-sing-box-mod.1'
GVISOR_PATCH="$NATIVE_ROOT/patches/gvisor-$GVISOR_VERSION.patch"
GVISOR_OVERLAY_DIR="$NATIVE_ROOT/.build/gvisor"
GVISOR_OVERLAY_STAMP="$NATIVE_ROOT/.build/gvisor.stamp"
GVISOR_LOCK_DIR="$NATIVE_ROOT/.build/gvisor.lock"
GVISOR_LOCK_HELD=0
EXTRA_CORES_MIHOMO_VERSION='v1.19.34'
EXTRA_CORES_XRAY_REV='676eaf66f8f0'
EXTRA_CORES_LIBXRAY_VERSION='v1.261109.0'
EXTRA_XRAY_LDFLAGS='-s -w -checklinkname=0 -extldflags=-Wl,-z,max-page-size=16384'
EXTRA_MIHOMO_LDFLAGS="-s -w -checklinkname=0 -X github.com/metacubex/mihomo/constant.Version=$EXTRA_CORES_MIHOMO_VERSION -extldflags=-Wl,-z,max-page-size=16384"
XZ_BIN="${XZ_BIN:-$(command -v xz || true)}"

die() { printf 'native build failed: %s\n' "$*" >&2; exit 1; }
log() { printf '[AnyBox native] %s\n' "$*"; }
need_exec() { [ -x "$1" ] || die "missing executable: $1"; }
need_file() { [ -f "$1" ] || die "missing file: $1"; }

find_ndk_host() {
  local host
  host="$(find "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt" -mindepth 1 -maxdepth 1 \
    -type d -name 'darwin-*' -print | LC_ALL=C sort | sed -n '1p')"
  [ -n "$host" ] || die "NDK LLVM host directory not found under $ANDROID_NDK_HOME"
  printf '%s\n' "$host"
}

check_toolchain() {
  local revision go_ver ndk_host
  [ -n "$GO_BIN" ] || die "go is not on PATH"
  need_exec "$GO_BIN"
  need_file "$ANDROID_NDK_HOME/source.properties"
  ndk_host="$(find_ndk_host)"
  need_exec "$ndk_host/bin/aarch64-linux-android${ANDROID_API}-clang"
  need_exec "$ndk_host/bin/llvm-readelf"

  go_ver="$("$GO_BIN" env GOVERSION)"
  case "$go_ver" in
    go1.26.*|go1.27.*) ;;
    *) die "Go 1.26+ required; got $go_ver" ;;
  esac
  revision="$(sed -n 's/^Pkg.Revision = //p' "$ANDROID_NDK_HOME/source.properties")"
  [ -n "$revision" ] || die "Android NDK revision unreadable under $ANDROID_NDK_HOME"
  [ -d "$LIBCORE_ROOT" ] || die "missing libcore source tree: $LIBCORE_ROOT"
  [ -f "$LIBCORE_ROOT/go.mod" ] || die "missing libcore go.mod"
  if [ -d "$EXTRA_CORES_ROOT" ]; then
    [ -f "$EXTRA_CORES_ROOT/go.mod" ] || die "missing extra-cores go.mod"
    [ -n "$XZ_BIN" ] || die "xz is required to compress extra-core packs"
    need_exec "$XZ_BIN"
    [ -n "$PYTHON_BIN" ] || die "python3 is required for extra-core manifest generation/verification"
  fi
  log "toolchain checked: $go_ver, NDK $revision (c-shared JNI mode)"
}

hash_tree_with_header() {
  local root_dir="$1"
  local exclude_extra="$2"
  shift 2
  "$PYTHON_BIN" - "$PROJECT_ROOT" "$root_dir" "$exclude_extra" "$@" <<'PY'
import hashlib, os, sys

project_root, root_dir, exclude_extra = sys.argv[1], sys.argv[2], sys.argv[3] == "1"
headers = sys.argv[4:]

outer = hashlib.sha256()
for line in headers:
    outer.update((line + "\n").encode("utf-8"))

files = []
for dirpath, dirnames, filenames in os.walk(root_dir):
    dirnames[:] = sorted(
        d for d in dirnames
        if d not in (".build", ".git") and not (exclude_extra and dirpath == root_dir and d == "extra-cores")
    )
    for name in filenames:
        if name == ".DS_Store" or name.startswith("._"):
            continue
        if exclude_extra and name == "BASELINE.json":
            continue
        full = os.path.join(dirpath, name)
        rel = os.path.relpath(full, project_root).replace(os.sep, "/")
        files.append((rel, full))

files.sort(key=lambda item: os.fsencode(item[0]))
buf = bytearray(65536)
mv = memoryview(buf)
for rel, full in files:
    h = hashlib.sha256()
    with open(full, "rb") as fp:
        while True:
            n = fp.readinto(buf)
            if not n:
                break
            h.update(mv[:n])
    outer.update(b"path=" + os.fsencode(rel) + b"\n" + h.hexdigest().encode("ascii") + b"\n")

print(outer.hexdigest())
PY
}

native_input_hash() {
  local actual_go_ver
  actual_go_ver="$("$GO_BIN" env GOVERSION 2>/dev/null || echo "go$GO_VERSION")"
  hash_tree_with_header "$NATIVE_ROOT" 1 \
    'native-input-schema=4-singbox-cshared-jni' \
    "android-api=$ANDROID_API" \
    "abi=$NATIVE_ABI" \
    "go=$actual_go_ver" \
    "gvisor=$GVISOR_VERSION" \
    "ndk=$NDK_VERSION" \
    "tags=$NATIVE_TAGS" \
    "ldflags=$NATIVE_LDFLAGS"
}

acquire_gvisor_lock() {
  mkdir -p "$NATIVE_ROOT/.build"
  local waited=0
  while ! mkdir "$GVISOR_LOCK_DIR" 2>/dev/null; do
    waited=$((waited + 1))
    [ "$waited" -le 300 ] || die "timed out waiting for gVisor overlay lock: $GVISOR_LOCK_DIR"
    sleep 0.2
  done
  GVISOR_LOCK_HELD=1
  trap 'release_gvisor_lock' EXIT
  trap 'exit 130' INT
  trap 'exit 143' TERM
}

release_gvisor_lock() {
  if [ "${GVISOR_LOCK_HELD:-0}" = 1 ]; then
    GVISOR_LOCK_HELD=0
    rmdir "$GVISOR_LOCK_DIR" 2>/dev/null || true
    trap - EXIT INT TERM
  fi
}

prepare_gvisor_overlay() {
  [ -f "$GVISOR_PATCH" ] || die "missing gVisor patch: $GVISOR_PATCH"
  local desired_stamp current_stamp gomodcache upstream_dir tmp_dir backup_dir
  desired_stamp="$(
    "$PYTHON_BIN" - "$GVISOR_VERSION" "$GVISOR_PATCH" <<'PY'
import hashlib, sys
h = hashlib.sha256()
h.update((sys.argv[1] + "\n").encode("utf-8"))
with open(sys.argv[2], "rb") as fp:
    h.update(fp.read())
print(h.hexdigest())
PY
  )"
  current_stamp=""
  [ -f "$GVISOR_OVERLAY_STAMP" ] && current_stamp="$(sed -n '1p' "$GVISOR_OVERLAY_STAMP")"
  if [ -f "$GVISOR_OVERLAY_DIR/go.mod" ] && [ "$current_stamp" = "$desired_stamp" ]; then
    return 0
  fi

  gomodcache="$("$GO_BIN" env GOMODCACHE)"
  upstream_dir="$gomodcache/$GVISOR_MOD@$GVISOR_VERSION"
  if [ ! -f "$upstream_dir/go.mod" ]; then
    log "downloading locked upstream $GVISOR_MOD@$GVISOR_VERSION"
    (cd "$NATIVE_ROOT/sing-tun" && GOFLAGS='' "$GO_BIN" mod download "$GVISOR_MOD@$GVISOR_VERSION")
  fi
  [ -f "$upstream_dir/go.mod" ] || die "missing upstream gVisor module in cache: $upstream_dir"

  mkdir -p "$NATIVE_ROOT/.build"
  tmp_dir="$NATIVE_ROOT/.build/gvisor.tmp.$$"
  backup_dir="$NATIVE_ROOT/.build/gvisor.bak.$$"
  rm -rf "$tmp_dir" "$backup_dir"
  cp -R "$upstream_dir" "$tmp_dir"
  chmod -R u+w "$tmp_dir"
  patch -d "$tmp_dir" -p1 -s < "$GVISOR_PATCH"
  if [ -e "$GVISOR_OVERLAY_DIR" ]; then
    mv "$GVISOR_OVERLAY_DIR" "$backup_dir"
  fi
  if mv "$tmp_dir" "$GVISOR_OVERLAY_DIR"; then
    rm -rf "$backup_dir"
  else
    [ -e "$backup_dir" ] && mv "$backup_dir" "$GVISOR_OVERLAY_DIR"
    rm -rf "$tmp_dir"
    die "failed to publish gVisor overlay: $GVISOR_OVERLAY_DIR"
  fi
  printf '%s\n' "$desired_stamp" > "$GVISOR_OVERLAY_STAMP"
  log "prepared patched gVisor overlay ($GVISOR_VERSION) in $GVISOR_OVERLAY_DIR"
}

extra_cores_input_hash() {
  local actual_extra_go_ver
  actual_extra_go_ver="$( [ -n "${EXTRA_GO_BIN:-}" ] && "$EXTRA_GO_BIN" env GOVERSION 2>/dev/null || echo "prebuilt-go$EXTRA_GO_VERSION" )"
  hash_tree_with_header "$EXTRA_CORES_ROOT" 0 \
    'extra-cores-input-schema=2-split-packs' \
    "android-api=$ANDROID_API" \
    "abi=$NATIVE_ABI" \
    "ndk=$NDK_VERSION" \
    "go=$actual_extra_go_ver" \
    "release-tag=$EXTRA_CORES_RELEASE_TAG" \
    "xray-ldflags=$EXTRA_XRAY_LDFLAGS" \
    "mihomo-ldflags=$EXTRA_MIHOMO_LDFLAGS"
}

verify_elf_arm64_16k() {
  local lib="$1" ndk_host elf_header
  ndk_host="$(find_ndk_host)"
  elf_header="$("$ndk_host/bin/llvm-readelf" -h "$lib")"
  printf '%s\n' "$elf_header" | grep -Eq 'Machine:[[:space:]]+AArch64' \
    || die "native library is not AArch64: $lib"
  "$ndk_host/bin/llvm-readelf" -l "$lib" \
    | awk '/ LOAD / { if ($NF != "0x4000") bad=1; count++ } END { exit(count >= 1 && !bad ? 0 : 1) }' \
    || die "native library has a LOAD segment not aligned to 16 KiB: $lib"
}

verify_singbox_so() {
  local so_path="$1" ndk_host dyn_syms sym
  [ -s "$so_path" ] || die "sing-box library is empty: $so_path"
  verify_elf_arm64_16k "$so_path"
  ndk_host="$(find_ndk_host)"
  dyn_syms="$("$ndk_host/bin/llvm-readelf" --dyn-syms "$so_path")"
  for sym in \
    Java_com_zane_zanebox_core_SingBoxNative_nativeAbiVersion \
    Java_com_zane_zanebox_core_SingBoxNative_nativeVersion \
    Java_com_zane_zanebox_core_SingBoxNative_nativeInitPlatform \
    Java_com_zane_zanebox_core_SingBoxNative_nativeSetNetworkChangeResetConnections \
    Java_com_zane_zanebox_core_SingBoxNative_nativeResetAllConnections \
    Java_com_zane_zanebox_core_SingBoxNative_nativeUpdateDefaultInterface \
    Java_com_zane_zanebox_core_SingBoxNative_nativeBoxCreate \
    Java_com_zane_zanebox_core_SingBoxNative_nativeBoxStart \
    Java_com_zane_zanebox_core_SingBoxNative_nativeBoxClose \
    Java_com_zane_zanebox_core_SingBoxNative_nativeBoxRelease \
    Java_com_zane_zanebox_core_SingBoxNative_nativeUrlTestSingle \
    Java_com_zane_zanebox_core_SingBoxNative_nativeUrlTestDetail \
    Java_com_zane_zanebox_core_SingBoxNative_nativeSpeedTestCreate \
    Java_com_zane_zanebox_core_SingBoxNative_nativeStunTest \
    Java_com_zane_zanebox_core_SingBoxNative_nativeHttpGetViaBox \
    Java_com_zane_zanebox_core_SingBoxNative_nativeSubDnsCreate \
    Java_com_zane_zanebox_core_SingBoxNative_nativeSubDnsLookup \
    Java_com_zane_zanebox_core_SingBoxNative_nativeSubDnsCancel; do
    printf '%s\n' "$dyn_syms" | grep -Fq "$sym" \
      || die "missing SingBoxNative JNI export $sym in $so_path"
  done
}

write_extra_cores_manifest() {
  mkdir -p "$(dirname "$EXTRA_CORES_MANIFEST")"
  "$PYTHON_BIN" - \
    "$EXTRA_CORES_MANIFEST" \
    "$EXTRA_CORES_RELEASE_TAG" \
    "$EXTRA_CORES_RELEASE_BASE" \
    "$EXTRA_CORES_XRAY_SO" \
    "$EXTRA_CORES_XRAY_XZ" \
    "$EXTRA_CORES_MIHOMO_SO" \
    "$EXTRA_CORES_MIHOMO_XZ" <<'PY'
import hashlib, json, os, sys

manifest_path, release_tag, release_base, xray_so, xray_xz, mihomo_so, mihomo_xz = sys.argv[1:8]

def sha256_file(path: str) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()

def sha256_xz_decompressed(path: str) -> str:
    import lzma
    h = hashlib.sha256()
    with lzma.open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()

def pack_entry(so_path: str, xz_path: str, so_name: str, asset_name: str, core_version: str) -> dict:
    so_sha = sha256_file(so_path)
    xz_decompressed_sha = sha256_xz_decompressed(xz_path)
    if xz_decompressed_sha != so_sha:
        raise AssertionError(f"xz decompressed payload mismatch for {so_name}: {xz_decompressed_sha} != {so_sha}")
    return {
        "assetName": asset_name,
        "soName": so_name,
        "coreVersion": core_version,
        "compressedSha256": sha256_file(xz_path),
        "soSha256": so_sha,
        "compressedBytes": os.path.getsize(xz_path),
        "soBytes": os.path.getsize(so_path),
        "releaseTag": release_tag,
        "url": f"{release_base}/{asset_name}",
    }

manifest = {
    "schema": 1,
    "abi": "arm64-v8a",
    "releaseTag": release_tag,
    "cores": {
        "xray": pack_entry(xray_so, xray_xz, "libextra_xray.so", "locus-core-xray-arm64-v8a.so.xz", "26.11.09-676eaf66f8f0"),
        "mihomo": pack_entry(mihomo_so, mihomo_xz, "libextra_mihomo.so", "locus-core-mihomo-arm64-v8a.so.xz", "1.19.34"),
    },
}

tmp_path = manifest_path + ".tmp"
with open(tmp_path, "w", encoding="utf-8") as f:
    json.dump(manifest, f, indent=2)
    f.write("\n")
os.replace(tmp_path, manifest_path)
PY
}

verify_extra_core_so() {
  local kind="$1" so_path="$2" jni_class="$3"
  local ndk_host dyn_syms mod_info sym
  [ -s "$so_path" ] || die "extra-core library is empty: $so_path"
  verify_elf_arm64_16k "$so_path"
  ndk_host="$(find_ndk_host)"
  dyn_syms="$("$ndk_host/bin/llvm-readelf" --dyn-syms "$so_path")"
  for sym in \
    JNI_OnLoad \
    "Java_com_zane_zanebox_core_${jni_class}_nativeVersion" \
    "Java_com_zane_zanebox_core_${jni_class}_nativeValidate" \
    "Java_com_zane_zanebox_core_${jni_class}_nativeStart" \
    "Java_com_zane_zanebox_core_${jni_class}_nativeStop"; do
    printf '%s\n' "$dyn_syms" | grep -Fq "$sym" \
      || die "missing JNI export $sym in $so_path"
  done
  mod_info="$("${EXTRA_GO_BIN:-$GO_BIN}" version -m "$so_path")"
  if [ "$kind" = "xray" ]; then
    printf '%s\n' "$mod_info" | grep -Fq "github.com/xtls/libxray	$EXTRA_CORES_LIBXRAY_VERSION" \
      || die "$so_path libxray version mismatch (expected $EXTRA_CORES_LIBXRAY_VERSION)"
    printf '%s\n' "$mod_info" | grep -Fq "github.com/xtls/xray-core" \
      || die "$so_path missing xray-core module info"
    printf '%s\n' "$mod_info" | grep -Fq "$EXTRA_CORES_XRAY_REV" \
      || die "$so_path xray-core revision mismatch (expected $EXTRA_CORES_XRAY_REV)"
    if printf '%s\n' "$mod_info" | grep -Fq "github.com/metacubex/mihomo"; then
      die "$so_path must not link mihomo"
    fi
  elif [ "$kind" = "mihomo" ]; then
    printf '%s\n' "$mod_info" | grep -Fq "github.com/metacubex/mihomo	$EXTRA_CORES_MIHOMO_VERSION" \
      || die "$so_path mihomo version mismatch (expected $EXTRA_CORES_MIHOMO_VERSION)"
    if printf '%s\n' "$mod_info" | grep -Fq "github.com/xtls/xray-core"; then
      die "$so_path must not link xray-core"
    fi
  else
    die "unknown extra core kind: $kind"
  fi
}

verify_extra_cores() {
  [ ! -e "$EXTRA_CORES_LEGACY_SO" ] \
    || die "legacy bundled $EXTRA_CORES_LEGACY_SO must be removed from jniLibs"
  verify_extra_core_so "xray" "$EXTRA_CORES_XRAY_SO" "ExtraCoreXrayNative"
  verify_extra_core_so "mihomo" "$EXTRA_CORES_MIHOMO_SO" "ExtraCoreMihomoNative"
  [ -s "$EXTRA_CORES_XRAY_XZ" ] || die "missing compressed xray pack: $EXTRA_CORES_XRAY_XZ"
  [ -s "$EXTRA_CORES_MIHOMO_XZ" ] || die "missing compressed mihomo pack: $EXTRA_CORES_MIHOMO_XZ"
  "$XZ_BIN" -t "$EXTRA_CORES_XRAY_XZ" || die "corrupt xz archive: $EXTRA_CORES_XRAY_XZ"
  "$XZ_BIN" -t "$EXTRA_CORES_MIHOMO_XZ" || die "corrupt xz archive: $EXTRA_CORES_MIHOMO_XZ"
  [ -s "$EXTRA_CORES_MANIFEST" ] || die "missing extra-cores manifest: $EXTRA_CORES_MANIFEST"

  "$PYTHON_BIN" - \
    "$EXTRA_CORES_MANIFEST" \
    "$EXTRA_CORES_RELEASE_TAG" \
    "$EXTRA_CORES_RELEASE_BASE" \
    "$EXTRA_CORES_XRAY_SO" \
    "$EXTRA_CORES_XRAY_XZ" \
    "$EXTRA_CORES_MIHOMO_SO" \
    "$EXTRA_CORES_MIHOMO_XZ" <<'PY'
import hashlib, json, os, sys

manifest_path, release_tag, release_base, xray_so, xray_xz, mihomo_so, mihomo_xz = sys.argv[1:8]

def sha256_file(path: str) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()

def sha256_xz_decompressed(path: str) -> str:
    import lzma
    h = hashlib.sha256()
    with lzma.open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()

with open(manifest_path, "r", encoding="utf-8") as f:
    data = json.load(f)

assert data.get("schema") == 1, f"unexpected schema: {data.get('schema')}"
assert data.get("abi") == "arm64-v8a", f"unexpected abi: {data.get('abi')}"
assert data.get("releaseTag") == release_tag, f"unexpected releaseTag: {data.get('releaseTag')}"
cores = data.get("cores", {})
for kind, so_path, xz_path, so_name, asset_name in [
    ("xray", xray_so, xray_xz, "libextra_xray.so", "locus-core-xray-arm64-v8a.so.xz"),
    ("mihomo", mihomo_so, mihomo_xz, "libextra_mihomo.so", "locus-core-mihomo-arm64-v8a.so.xz"),
]:
    entry = cores.get(kind)
    assert isinstance(entry, dict), f"missing manifest entry for {kind}"
    assert entry["assetName"] == asset_name
    assert entry["soName"] == so_name
    assert entry["releaseTag"] == release_tag
    assert entry["url"] == f"{release_base}/{asset_name}"
    assert entry["compressedBytes"] == os.path.getsize(xz_path)
    assert entry["soBytes"] == os.path.getsize(so_path)
    assert entry["compressedSha256"] == sha256_file(xz_path)
    so_sha = sha256_file(so_path)
    assert entry["soSha256"] == so_sha
    assert sha256_xz_decompressed(xz_path) == so_sha, f"xz payload mismatch for {kind}"
PY
}

build_one_extra_core() {
  local kind="$1" build_tag="$2" ldflags="$3" so_dest="$4" xz_dest="$5"
  local ndk_host cc_bin so_tmp xz_tmp
  ndk_host="$(find_ndk_host)"
  cc_bin="$ndk_host/bin/aarch64-linux-android${ANDROID_API}-clang"
  so_tmp="$EXTRA_CORES_BUILD_DIR/libextra_${kind}.new.so"
  xz_tmp="$EXTRA_CORES_PACK_DIR/.$(basename "$xz_dest").tmp"
  rm -f "$so_tmp" "${so_tmp%.so}.h" "$xz_tmp"
  log "building extra-core $kind (tag=$build_tag)"
  (
    cd "$EXTRA_CORES_ROOT"
    CGO_ENABLED=1 \
    GOOS=android \
    GOARCH=arm64 \
    CC="$cc_bin" \
    GOTOOLCHAIN=local \
    GOFLAGS=-mod=readonly \
    "$EXTRA_GO_BIN" build \
      -buildmode=c-shared \
      -tags="$build_tag" \
      -trimpath \
      -buildvcs=false \
      -ldflags="$ldflags" \
      -o "$so_tmp" \
      ./cmd/extra
  )
  rm -f "${so_tmp%.so}.h"
  [ -s "$so_tmp" ] || die "go build did not produce $so_tmp"
  mv -f "$so_tmp" "$so_dest"
  "$XZ_BIN" -6 -T0 -c "$so_dest" > "$xz_tmp"
  [ -s "$xz_tmp" ] || die "xz did not produce $xz_tmp"
  mv -f "$xz_tmp" "$xz_dest"
}

build_extra_cores() {
  [ -d "$EXTRA_CORES_ROOT" ] || return 0
  local input_hash previous_hash final_input_hash
  input_hash="$(extra_cores_input_hash)"
  previous_hash=""
  [ -f "$EXTRA_CORES_HASH_FILE" ] && previous_hash="$(sed -n '1p' "$EXTRA_CORES_HASH_FILE")"

  local reused_prebuilt=0
  if [ "${FORCE_BUILD:-0}" != 1 ] \
    && [ -s "$EXTRA_CORES_XRAY_SO" ] \
    && [ -s "$EXTRA_CORES_MIHOMO_SO" ] \
    && [ -s "$EXTRA_CORES_XRAY_XZ" ] \
    && [ -s "$EXTRA_CORES_MIHOMO_XZ" ] \
    && [ -s "$EXTRA_CORES_MANIFEST" ] \
    && [ "$input_hash" = "$previous_hash" ]; then
    log "extra-cores sources unchanged; reusing split packs in $EXTRA_CORES_PACK_DIR"
  elif [ "${FORCE_BUILD:-0}" != 1 ] \
    && [ -z "$EXTRA_GO_BIN" ] \
    && [ -s "$EXTRA_CORES_XRAY_SO" ] \
    && [ -s "$EXTRA_CORES_MIHOMO_SO" ] \
    && [ -s "$EXTRA_CORES_XRAY_XZ" ] \
    && [ -s "$EXTRA_CORES_MIHOMO_XZ" ]; then
    reused_prebuilt=1
    log "EXTRA_GO_BIN (go$EXTRA_GO_VERSION) not installed; verifying prebuilt split packs before syncing manifest ($EXTRA_CORES_RELEASE_TAG)"
    verify_extra_core_so "xray" "$EXTRA_CORES_XRAY_SO" "ExtraCoreXrayNative"
    verify_extra_core_so "mihomo" "$EXTRA_CORES_MIHOMO_SO" "ExtraCoreMihomoNative"
    "$XZ_BIN" -t "$EXTRA_CORES_XRAY_XZ" || die "corrupt xz archive: $EXTRA_CORES_XRAY_XZ"
    "$XZ_BIN" -t "$EXTRA_CORES_MIHOMO_XZ" || die "corrupt xz archive: $EXTRA_CORES_MIHOMO_XZ"
    write_extra_cores_manifest
  else
    [ -n "$EXTRA_GO_BIN" ] || die "Go $EXTRA_GO_VERSION required to rebuild extra-cores (set EXTRA_GO_BIN)"
    need_exec "$EXTRA_GO_BIN"
    [ "$("$EXTRA_GO_BIN" env GOVERSION)" = "go$EXTRA_GO_VERSION" ] \
      || die "Go $EXTRA_GO_VERSION required for extra-cores; got $("$EXTRA_GO_BIN" env GOVERSION)"
    mkdir -p "$EXTRA_CORES_BUILD_DIR" "$EXTRA_CORES_PACK_DIR"
    log "building split extra-core packs (xray-core v26.11.9 + mihomo $EXTRA_CORES_MIHOMO_VERSION) (hash $input_hash)"
    build_one_extra_core "xray" "extra_xray" "$EXTRA_XRAY_LDFLAGS" "$EXTRA_CORES_XRAY_SO" "$EXTRA_CORES_XRAY_XZ"
    build_one_extra_core "mihomo" "extra_mihomo" "$EXTRA_MIHOMO_LDFLAGS" "$EXTRA_CORES_MIHOMO_SO" "$EXTRA_CORES_MIHOMO_XZ"
    write_extra_cores_manifest
  fi

  verify_extra_cores
  final_input_hash="$(extra_cores_input_hash)"
  [ "$final_input_hash" = "$input_hash" ] \
    || die "extra-cores sources changed during build/check; rerun against one stable snapshot"
  if [ "$reused_prebuilt" != 1 ]; then
    printf '%s\n' "$input_hash" > "$EXTRA_CORES_HASH_FILE"
  fi
  log "extra-core packs verified: $EXTRA_CORES_XRAY_XZ, $EXTRA_CORES_MIHOMO_XZ, manifest=$EXTRA_CORES_MANIFEST"
}

build_native() {
  local input_hash previous_hash so_tmp final_input_hash ndk_host cc_bin
  input_hash="$(native_input_hash)"
  previous_hash=""
  [ -f "$INPUT_HASH_FILE" ] && previous_hash="$(sed -n '1p' "$INPUT_HASH_FILE")"

  if [ "${FORCE_BUILD:-0}" != 1 ] && [ -s "$SINGBOX_SO" ] && [ "$input_hash" = "$previous_hash" ]; then
    log "sing-box native sources unchanged; reusing $SINGBOX_SO"
  else
    acquire_gvisor_lock
    prepare_gvisor_overlay
    mkdir -p "$BUILD_DIR" "$(dirname "$SINGBOX_SO")"
    ndk_host="$(find_ndk_host)"
    cc_bin="$ndk_host/bin/aarch64-linux-android${ANDROID_API}-clang"
    so_tmp="$BUILD_DIR/liblocus_singbox.new.so"
    rm -f "$so_tmp" "${so_tmp%.so}.h"
    log "building sing-box c-shared JNI library liblocus_singbox.so (hash $input_hash)"
    (
      cd "$LIBCORE_ROOT"
      CGO_ENABLED=1 \
      GOOS=android \
      GOARCH=arm64 \
      CC="$cc_bin" \
      GOTOOLCHAIN=local \
      GOFLAGS=-mod=readonly \
      "$GO_BIN" build \
        -buildmode=c-shared \
        -trimpath \
        -buildvcs=false \
        -tags="$NATIVE_TAGS" \
        -ldflags="$NATIVE_LDFLAGS" \
        -o "$so_tmp" \
        ./cmd/singboxjni
    )
    rm -f "${so_tmp%.so}.h"
    [ -s "$so_tmp" ] || die "go build did not produce $so_tmp"
    mv -f "$so_tmp" "$SINGBOX_SO"
    release_gvisor_lock
  fi

  verify_singbox_so "$SINGBOX_SO"
  final_input_hash="$(native_input_hash)"
  [ "$final_input_hash" = "$input_hash" ] \
    || die "native sources changed during build/check; rerun against one stable snapshot"
  mkdir -p "$BUILD_DIR"
  printf '%s\n' "$input_hash" > "$INPUT_HASH_FILE"
  log "sing-box c-shared JNI library verified: $SINGBOX_SO"
}

ACTION=build
FORCE_BUILD=0
case "${1:-}" in
  '') ;;
  --check) ACTION=check ;;
  --force) FORCE_BUILD=1 ;;
  --extra-only) ACTION=extra ;;
  --help|-h)
    cat <<'EOF'
用法：native/build-native.sh [--check|--force|--extra-only]

--check 只检查固定 Go/NDK/gomobile 工具链，不编译。
默认按源码哈希增量编译 libcore (sing-box) 与独立按需下载包 (xray-core / mihomo .so.xz + manifest)，并核验 AAR、ELF 16 KiB 对齐、libcore ABI 及 JNI 导出符号。
--force 忽略源码哈希，强制重新生成 libcore.aar 与双内核 .so.xz 压缩包。
--extra-only 仅编译并核验独立 extra-core 双内核压缩包与 manifest。
EOF
    exit 0
    ;;
  *) die "unknown argument: $1" ;;
esac

check_toolchain
[ "$ACTION" = check ] && exit 0
if [ "$ACTION" = extra ]; then
  build_extra_cores
  exit 0
fi
build_native
build_extra_cores
