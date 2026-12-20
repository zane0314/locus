#!/usr/bin/env python3
"""
Verified extra-core (Xray / Mihomo) binary inspection and Fail-Closed manifest
entry resolution.

Determines Xray's true runtime `core.Version()` directly from the verified
AArch64 ELF `.so` binary (never blindly inheriting stale `v1.261109.0` from old
online manifests and never hardcoding `26.11.9` over future Xray versions).
"""
from __future__ import annotations

import copy
import hashlib
import json
import lzma
import re
import struct
import subprocess
import tempfile
import urllib.request
from pathlib import Path

MAX_EXTRA_COMPRESSED_BYTES = 128 * 1024 * 1024
MAX_EXTRA_SO_BYTES = 192 * 1024 * 1024

EXTRA_CORE_DEFAULTS: dict[str, dict[str, str]] = {
    "xray": {
        "coreVersion": "26.11.09-676eaf66f8f0",
        "upstreamVersion": "26.11.9",
        "releaseNotes": "Xray-core 26.11.9 (libXray v1.261109.0 / rev 676eaf66f8f0)",
    },
    "mihomo": {
        "coreVersion": "1.19.34",
        "upstreamVersion": "v1.19.34",
        "releaseNotes": "Mihomo v1.19.34",
    },
}

KNOWN_VERSION_PREFIXES = (
    "sing-box:",
    "sing-box ",
    "xray:",
    "xray ",
    "mihomo:",
    "mihomo ",
)
XRAY_RUNTIME_VERSION_RE = re.compile(r"^\d+\.\d+\.\d+$")


def normalize_version_token(raw: str) -> str:
    """
    Exact Python mirror of Android `CoreUpdateManager.normalizeVersionToken`:
    takes first non-blank line, strips known core prefixes, takes first whitespace
    token, and strips a single leading `v`/`V`.
    """
    line = ""
    for candidate in raw.splitlines():
        trimmed = candidate.strip()
        if trimmed:
            line = trimmed
            break
    if not line:
        return ""
    lower = line.lower()
    for prefix in KNOWN_VERSION_PREFIXES:
        if lower.startswith(prefix):
            line = line[len(prefix):].strip()
            break
    parts = line.split()
    token = parts[0].strip() if parts else ""
    if token.startswith(("v", "V")):
        token = token[1:]
    return token


def matches_loaded_version(expected_version: str, loaded_version: str) -> bool:
    """
    Exact Python mirror of Android `CoreUpdateManager.matchesLoadedVersion`.
    Strict normalized equality (no substring matching; non-blank malformed tokens return False).
    """
    norm_loaded = normalize_version_token(loaded_version)
    if not norm_loaded:
        return False
    if not expected_version.strip():
        return True
    norm_expected = normalize_version_token(expected_version)
    if not norm_expected:
        return False
    return norm_loaded.lower() == norm_expected.lower()


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def verify_elf_arm64_16k(so_path: Path) -> None:
    data = so_path.read_bytes()
    if len(data) < 64 or data[:4] != b"\x7fELF":
        raise RuntimeError(f"FAIL-CLOSED: Not an ELF binary: {so_path}")
    if data[4] != 2 or data[5] != 1:
        raise RuntimeError(f"FAIL-CLOSED: Not 64-bit little-endian ELF: {so_path}")
    e_machine = struct.unpack_from("<H", data, 18)[0]
    if e_machine != 183:
        raise RuntimeError(f"FAIL-CLOSED: Not AArch64 (e_machine={e_machine}): {so_path}")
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
                raise RuntimeError(
                    f"FAIL-CLOSED: PT_LOAD segment not 16 KiB aligned (p_align={p_align}): {so_path}"
                )
    if load_count == 0:
        raise RuntimeError(f"FAIL-CLOSED: No PT_LOAD segments found: {so_path}")


def read_go_module_deps(so_path: Path) -> dict[str, str]:
    """Reads Go buildinfo module dependencies from a compiled Go .so via `go version -m`."""
    proc = subprocess.run(
        ["go", "version", "-m", str(so_path)],
        capture_output=True,
        text=True,
    )
    if proc.returncode != 0:
        raise RuntimeError(f"FAIL-CLOSED: go version -m failed for {so_path}: {proc.stderr.strip()}")
    deps: dict[str, str] = {}
    for line in proc.stdout.splitlines():
        parts = line.strip().split("\t")
        if len(parts) >= 3 and parts[0] == "dep":
            deps[parts[1]] = parts[2]
    return deps


def _sign_extend(val: int, bits: int) -> int:
    if val & (1 << (bits - 1)):
        return val - (1 << bits)
    return val


def _extract_xray_version_from_elf_bytes(data: bytes, source_label: str) -> str:
    """
    Parses ELF64 `.gopclntab` + AArch64 `.text` (`ADRP + ADD/LDRB`) + `.noptrdata`/`.data`
    to read the exact `(Version_x, Version_y, Version_z)` bytes executed by
    `github.com/xtls/xray-core/core.Version()` (inlined or standalone).
    """
    if len(data) < 64 or data[:4] != b"\x7fELF" or data[4] != 2 or data[5] != 1:
        raise RuntimeError(f"FAIL-CLOSED: invalid 64-bit LE ELF: {source_label}")
    e_machine = struct.unpack_from("<H", data, 18)[0]
    if e_machine != 183:
        raise RuntimeError(f"FAIL-CLOSED: non-AArch64 ELF (e_machine={e_machine}): {source_label}")

    e_shoff = struct.unpack_from("<Q", data, 40)[0]
    e_shentsize = struct.unpack_from("<H", data, 58)[0]
    e_shnum = struct.unpack_from("<H", data, 60)[0]
    e_shstrndx = struct.unpack_from("<H", data, 62)[0]
    if e_shoff == 0 or e_shnum == 0 or e_shstrndx >= e_shnum:
        raise RuntimeError(f"FAIL-CLOSED: missing ELF section headers in {source_label}")

    shstr_off = struct.unpack_from("<Q", data, e_shoff + e_shstrndx * e_shentsize + 24)[0]
    sections: dict[str, tuple[int, int, int]] = {}
    for i in range(e_shnum):
        off = e_shoff + i * e_shentsize
        sh_name, _sh_type, _sh_flags, sh_addr, sh_offset, sh_size = struct.unpack_from("<IIQQQQ", data, off)
        end = data.index(b"\x00", shstr_off + sh_name)
        name = data[shstr_off + sh_name:end].decode("ascii", errors="replace")
        sections[name] = (sh_addr, sh_offset, sh_size)

    def va_to_file_offset(va: int, allowed: tuple[str, ...]) -> int | None:
        for sec_name in allowed:
            sec = sections.get(sec_name)
            if not sec:
                continue
            s_addr, s_off, s_size = sec
            if s_addr <= va < s_addr + s_size:
                return s_off + (va - s_addr)
        return None

    if ".gopclntab" not in sections or ".text" not in sections:
        raise RuntimeError(f"FAIL-CLOSED: missing .gopclntab or .text in {source_label}")

    pcln_addr, pcln_off, pcln_size = sections[".gopclntab"]
    pcln = data[pcln_off:pcln_off + pcln_size]
    magic = struct.unpack_from("<I", pcln, 0)[0]
    if magic != 0xFFFFFFF1:
        raise RuntimeError(f"FAIL-CLOSED: unsupported gopclntab magic 0x{magic:08x} in {source_label}")

    nfunc, _nfiles, text_start, funcname_off, _cu, _filetab, _pctab, pcln_table_off = struct.unpack_from("<8Q", pcln, 8)
    text_va, _text_off, text_size = sections[".text"]

    # Resolve PIE/c-shared runtime relocation for Go's textStart.
    if text_start == 0 and ".rela.dyn" in sections:
        _, rela_off, rela_size = sections[".rela.dyn"]
        for o in range(rela_off, rela_off + rela_size, 24):
            r_offset, _r_info, r_addend = struct.unpack_from("<QQq", data, o)
            if r_offset == pcln_addr + 24 and text_va <= r_addend < text_va + text_size:
                text_start = r_addend
                break
        if text_start == 0 and ".go.module" in sections:
            mod_va, _, mod_size = sections[".go.module"]
            candidates = [
                r_addend
                for o in range(rela_off, rela_off + rela_size, 24)
                for r_offset, _r_info, r_addend in (struct.unpack_from("<QQq", data, o),)
                if mod_va <= r_offset < mod_va + mod_size and text_va <= r_addend < text_va + text_size
            ]
            if candidates:
                text_start = min(candidates)

    if not (text_va <= text_start < text_va + text_size):
        raise RuntimeError(f"FAIL-CLOSED: unable to resolve Go textStart in {source_label}")

    ftab = pcln[pcln_table_off:]
    target_names = (
        "github.com/xtls/xray-core/core.Version",
        "zanebox/engines.xrayVersion",
        "zanebox/engines.Version",
    )
    func_ranges: dict[str, tuple[int, int]] = {}
    for i in range(nfunc):
        entryoff, funcoff = struct.unpack_from("<II", ftab, i * 8)
        _f_entry, nameoff = struct.unpack_from("<Ii", ftab, funcoff)
        name_end = pcln.index(b"\x00", funcname_off + nameoff)
        fname = pcln[funcname_off + nameoff:name_end].decode("utf-8", errors="replace")
        if fname in target_names:
            next_entryoff, _ = struct.unpack_from("<II", ftab, (i + 1) * 8)
            func_ranges[fname] = (text_start + entryoff, text_start + next_entryoff)

    def extract_from_range(start_va: int, end_va: int) -> str | None:
        file_start = va_to_file_offset(start_va, (".text",))
        if file_start is None or end_va <= start_va:
            return None
        code = data[file_start:file_start + (end_va - start_va)]
        reg_val: dict[int, int] = {}
        loaded_bytes: list[int] = []
        saw_fmt = False
        for off in range(0, len(code) - 3, 4):
            pc = start_va + off
            insn = struct.unpack_from("<I", code, off)[0]
            if (insn & 0x9F000000) == 0x90000000:
                # ADRP Xd, imm
                rd = insn & 0x1F
                immlo = (insn >> 29) & 0x3
                immhi = (insn >> 5) & 0x7FFFF
                imm = _sign_extend((immhi << 2) | immlo, 21) << 12
                reg_val[rd] = (pc & ~0xFFF) + imm
            elif (insn & 0xFF800000) == 0x91000000:
                # ADD Xd, Xn, #imm12
                rd = insn & 0x1F
                rn = (insn >> 5) & 0x1F
                imm12 = (insn >> 10) & 0xFFF
                sh = (insn >> 22) & 0x1
                if rn in reg_val:
                    addr = reg_val[rn] + (imm12 << (12 if sh else 0))
                    reg_val[rd] = addr
                    fo = va_to_file_offset(addr, (".rodata",))
                    if fo is not None and data[fo:fo + 8] == b"%v.%v.%v":
                        saw_fmt = True
                else:
                    reg_val.pop(rd, None)
            elif (insn & 0xFFC00000) == 0x39400000:
                # LDRB Wt, [Xn, #imm12]
                rt = insn & 0x1F
                rn = (insn >> 5) & 0x1F
                imm12 = (insn >> 10) & 0xFFF
                if rn in reg_val:
                    addr = reg_val[rn] + imm12
                    fo = va_to_file_offset(addr, (".noptrdata", ".data", ".rodata"))
                    if fo is not None:
                        loaded_bytes.append(data[fo])
                reg_val.pop(rt, None)
            else:
                # Invalidate destination register for common ALU/load ops (bits [4:0] = Rd)
                if (insn & 0x1C000000) not in (0x14000000,):  # not branch
                    rd = insn & 0x1F
                    if rd != 31:
                        reg_val.pop(rd, None)
        if saw_fmt and len(loaded_bytes) == 3 and loaded_bytes[0] > 0:
            return f"{loaded_bytes[0]}.{loaded_bytes[1]}.{loaded_bytes[2]}"
        return None

    for candidate in target_names:
        if candidate in func_ranges:
            ver = extract_from_range(*func_ranges[candidate])
            if ver and XRAY_RUNTIME_VERSION_RE.match(ver):
                return ver
    raise RuntimeError(f"FAIL-CLOSED: unable to extract Xray runtime core.Version() from {source_label}")


def detect_xray_runtime_version(so_path: Path, check_go_deps: bool = True) -> str:
    """
    Verifies `so_path` is a valid AArch64 16 KiB Xray ELF library and returns its exact
    runtime `xraycore.Version()` string (e.g. `26.11.9`).
    """
    verify_elf_arm64_16k(so_path)
    if check_go_deps:
        deps = read_go_module_deps(so_path)
        if "github.com/xtls/xray-core" not in deps:
            raise RuntimeError(f"FAIL-CLOSED: {so_path} does not link github.com/xtls/xray-core")
        if "github.com/metacubex/mihomo" in deps:
            raise RuntimeError(f"FAIL-CLOSED: {so_path} unexpectedly links github.com/metacubex/mihomo")
    return _extract_xray_version_from_elf_bytes(so_path.read_bytes(), str(so_path))


def detect_mihomo_module_version(so_path: Path) -> str:
    """Verifies `so_path` is a valid AArch64 16 KiB Mihomo ELF library and returns its module version."""
    verify_elf_arm64_16k(so_path)
    deps = read_go_module_deps(so_path)
    mihomo_ver = deps.get("github.com/metacubex/mihomo", "").strip()
    if not mihomo_ver:
        raise RuntimeError(f"FAIL-CLOSED: {so_path} does not link github.com/metacubex/mihomo")
    if "github.com/xtls/xray-core" in deps:
        raise RuntimeError(f"FAIL-CLOSED: {so_path} unexpectedly links github.com/xtls/xray-core")
    return mihomo_ver


def _download_file(urls: list[str], dest: Path, max_bytes: int) -> str:
    last_err: Exception | None = None
    for url in urls:
        try:
            req = urllib.request.Request(url, headers={"User-Agent": "Locus-CoreReleaseBot/2.0"})
            with urllib.request.urlopen(req, timeout=60) as resp:
                written = 0
                with dest.open("wb") as out_f:
                    while True:
                        chunk = resp.read(1 << 18)
                        if not chunk:
                            break
                        written += len(chunk)
                        if written > max_bytes:
                            raise RuntimeError(f"Download exceeds {max_bytes} bytes: {url}")
                        out_f.write(chunk)
            return url
        except Exception as exc:
            last_err = exc
    raise RuntimeError(f"FAIL-CLOSED: unable to download extra core from {urls}: {last_err}")


def _decompress_xz_bounded(xz_path: Path, so_path: Path, max_bytes: int) -> int:
    written = 0
    with lzma.open(xz_path, "rb") as src, so_path.open("wb") as dst:
        while True:
            chunk = src.read(1 << 18)
            if not chunk:
                break
            written += len(chunk)
            if written > max_bytes:
                raise RuntimeError(f"FAIL-CLOSED: decompressed .so exceeds {max_bytes} bytes: {xz_path}")
            dst.write(chunk)
    return written


def verify_and_normalize_extra_core_entry(
    kind: str,
    entry: dict,
    local_archive: Path | None = None,
    check_go_deps: bool = True,
) -> tuple[dict, str]:
    """
    Fail-closed verification of an `xray` or `mihomo` manifest entry against its
    actual `.so.xz` / `.so` binary:
      - Verifies compressedBytes & compressedSha256
      - Decompresses (bounded) and verifies soBytes & soSha256
      - Verifies AArch64 16 KiB ELF alignment
      - Detects true runtime/module version directly from the verified `.so`
      - Sets/validates `upstreamVersion` (correcting stale inherited values without
        overwriting future versions or touching `coreVersion`)
      - Asserts client `matches_loaded_version(upstreamVersion, detected_version)` is True
    Returns `(normalized_entry, detected_version)`.
    """
    updated = copy.deepcopy(entry)
    expected_xz_sha = str(updated.get("compressedSha256") or "").strip().lower()
    expected_so_sha = str(updated.get("soSha256") or "").strip().lower()
    expected_xz_bytes = int(updated.get("compressedBytes") or 0)
    expected_so_bytes = int(updated.get("soBytes") or 0)
    urls = [str(u).strip() for u in (updated.get("urls") or []) if str(u).strip()]

    if len(expected_xz_sha) != 64 or len(expected_so_sha) != 64:
        raise RuntimeError(f"FAIL-CLOSED: {kind} entry missing valid compressedSha256/soSha256")
    if not str(updated.get("coreVersion") or "").strip():
        raise RuntimeError(f"FAIL-CLOSED: {kind} entry missing coreVersion")

    with tempfile.TemporaryDirectory(prefix=f"locus-verify-{kind}-") as tmp:
        tmp_dir = Path(tmp)
        if local_archive is not None:
            if not local_archive.is_file():
                raise RuntimeError(f"FAIL-CLOSED: local {kind} archive not found: {local_archive}")
            xz_path = local_archive
        else:
            if not urls:
                raise RuntimeError(f"FAIL-CLOSED: {kind} entry has no urls and no local archive")
            xz_path = tmp_dir / f"{kind}.so.xz"
            _download_file(urls, xz_path, MAX_EXTRA_COMPRESSED_BYTES)

        actual_xz_bytes = xz_path.stat().st_size
        if expected_xz_bytes > 0 and actual_xz_bytes != expected_xz_bytes:
            raise RuntimeError(
                f"FAIL-CLOSED: {kind} compressedBytes mismatch (actual={actual_xz_bytes}, expected={expected_xz_bytes})"
            )
        actual_xz_sha = sha256_file(xz_path)
        if actual_xz_sha != expected_xz_sha:
            raise RuntimeError(
                f"FAIL-CLOSED: {kind} compressedSha256 mismatch (actual={actual_xz_sha}, expected={expected_xz_sha})"
            )

        so_path = tmp_dir / f"libextra_{kind}.so"
        actual_so_bytes = _decompress_xz_bounded(xz_path, so_path, MAX_EXTRA_SO_BYTES)
        if expected_so_bytes > 0 and actual_so_bytes != expected_so_bytes:
            raise RuntimeError(
                f"FAIL-CLOSED: {kind} soBytes mismatch (actual={actual_so_bytes}, expected={expected_so_bytes})"
            )
        actual_so_sha = sha256_file(so_path)
        if actual_so_sha != expected_so_sha:
            raise RuntimeError(
                f"FAIL-CLOSED: {kind} soSha256 mismatch (actual={actual_so_sha}, expected={expected_so_sha})"
            )

        if kind == "xray":
            detected = detect_xray_runtime_version(so_path, check_go_deps=check_go_deps)
            updated["upstreamVersion"] = detected
        elif kind == "mihomo":
            detected = detect_mihomo_module_version(so_path)
            cur_up = str(updated.get("upstreamVersion") or "").strip()
            if not cur_up or not matches_loaded_version(cur_up, detected):
                updated["upstreamVersion"] = detected
        else:
            raise RuntimeError(f"FAIL-CLOSED: unsupported extra core kind: {kind}")

        final_up = str(updated.get("upstreamVersion") or "").strip()
        if not matches_loaded_version(final_up, detected):
            raise RuntimeError(
                f"FAIL-CLOSED: {kind} upstreamVersion '{final_up}' fails client exact match against binary '{detected}'"
            )

    return updated, detected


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


def resolve_verified_extra_core_entries(
    repo_root: Path,
    base_urls: list[str],
    existing_manifest: dict | None,
    abi_version: int,
    min_app_version_code: int,
    xray_archive: Path | None = None,
    mihomo_archive: Path | None = None,
    check_go_deps: bool = True,
) -> tuple[dict[str, dict], dict[str, str]]:
    """
    Resolves `xray` and `mihomo` entries from `existing_manifest` or repository seed
    `assets/extra-cores-manifest.json`, then cryptographically verifies each archive/binary
    and aligns `upstreamVersion` from the verified binary itself (fail-closed).
    Returns `(entries, detected_versions)`.
    """
    entries: dict[str, dict] = {}
    detected_versions: dict[str, str] = {}
    existing_cores = existing_manifest.get("cores", {}) if isinstance(existing_manifest, dict) else {}

    asset_manifest_path = repo_root / "app" / "src" / "main" / "assets" / "extra-cores-manifest.json"
    asset_cores: dict = {}
    if asset_manifest_path.is_file():
        asset_data = json.loads(asset_manifest_path.read_text(encoding="utf-8"))
        asset_cores = asset_data.get("cores", {}) if isinstance(asset_data, dict) else {}

    local_map: dict[str, Path | None] = {
        "xray": xray_archive,
        "mihomo": mihomo_archive,
    }

    for kind in ("xray", "mihomo"):
        prev = existing_cores.get(kind) if isinstance(existing_cores, dict) else None
        candidate: dict | None = None
        if isinstance(prev, dict) and prev.get("compressedSha256") and prev.get("soSha256") and prev.get("urls"):
            candidate = copy.deepcopy(prev)
        else:
            seed = asset_cores.get(kind) if isinstance(asset_cores, dict) else None
            if isinstance(seed, dict):
                meta = EXTRA_CORE_DEFAULTS[kind]
                asset_name = str(seed["assetName"])
                urls = build_candidate_urls(base_urls, asset_name)
                fallback_url = str(seed.get("url") or "").strip()
                if fallback_url and fallback_url not in urls:
                    urls.append(fallback_url)
                candidate = {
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
        if candidate is None:
            raise RuntimeError(f"FAIL-CLOSED: missing manifest source for extra core '{kind}'")

        verified_entry, detected = verify_and_normalize_extra_core_entry(
            kind=kind,
            entry=candidate,
            local_archive=local_map[kind],
            check_go_deps=check_go_deps,
        )
        entries[kind] = verified_entry
        detected_versions[kind] = detected

    return entries, detected_versions
