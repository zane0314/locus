#!/usr/bin/env python3
"""
Automated unit tests for P1-1 (isolated sing-box source binding & Fail-Closed gates)
and P1-2 (verified Xray ELF runtime version detection & manifest inheritance fix).
"""
from __future__ import annotations

import hashlib
import lzma
import struct
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from extra_core_verify import (  # noqa: E402
    EXTRA_CORE_DEFAULTS,
    detect_xray_runtime_version,
    matches_loaded_version,
    normalize_version_token,
    verify_and_normalize_extra_core_entry,
    verify_elf_arm64_16k,
)
from singbox_source import (  # noqa: E402
    apply_singbox_patches,
    canonical_upstream_tag,
    checkout_isolated_singbox,
    is_stable_release_tag,
    resolve_upstream_tag_commit,
    validate_singbox_version_matches_upstream,
)


def _encode_adrp(rd: int, pc: int, target_page: int) -> int:
    imm = (target_page - (pc & ~0xFFF)) >> 12
    immlo = imm & 0x3
    immhi = (imm >> 2) & 0x7FFFF
    return 0x90000000 | (immlo << 29) | (immhi << 5) | (rd & 0x1F)


def _encode_add_imm(rd: int, rn: int, imm12: int) -> int:
    return 0x91000000 | ((imm12 & 0xFFF) << 10) | ((rn & 0x1F) << 5) | (rd & 0x1F)


def _encode_ldrb_imm(rt: int, rn: int, imm12: int) -> int:
    return 0x39400000 | ((imm12 & 0xFFF) << 10) | ((rn & 0x1F) << 5) | (rt & 0x1F)


def build_synthetic_xray_elf(
    vx: int,
    vy: int,
    vz: int,
    *,
    p_align: int = 16384,
    fmt_bytes: bytes = b"%v.%v.%v\x00",
    func_name: bytes = b"github.com/xtls/xray-core/core.Version",
) -> bytes:
    """
    Constructs a minimal valid AArch64 ELF64 shared object containing `.rodata`,
    `.noptrdata`, `.text` (with real AArch64 ADRP+LDRB+ADD instructions), and
    `.gopclntab` (magic 0xfffffff1) so ELF parsing & version extraction are
    exercised end-to-end without mocks.
    """
    rodata_va = 0x10000
    rodata_off = 0x1000
    rodata = fmt_bytes.ljust(0x100, b"\x00")

    noptr_va = 0x20000
    noptr_off = 0x2000
    noptr = bytes([0, 0, 0, vx, vy, vz]).ljust(0x100, b"\x00")

    text_va = 0x30000
    text_off = 0x3000
    insns = [
        _encode_adrp(27, text_va + 0, noptr_va),
        _encode_ldrb_imm(5, 27, 3),
        _encode_adrp(27, text_va + 8, noptr_va),
        _encode_ldrb_imm(5, 27, 4),
        _encode_adrp(27, text_va + 16, noptr_va),
        _encode_ldrb_imm(5, 27, 5),
        _encode_adrp(0, text_va + 24, rodata_va),
        _encode_add_imm(0, 0, 0),
        0xD65F03C0,  # RET
    ]
    text = b"".join(struct.pack("<I", w) for w in insns).ljust(0x100, b"\x00")

    # Build Go 1.20+ .gopclntab (0xfffffff1)
    funcname_off = 0x48
    funcnames = func_name + b"\x00"
    pcln_table_off = 0x100
    # ftab has (nfunc + 1) entries of (entryoff, funcoff), followed by _func struct (entryOff, nameOff)
    func_struct_off = 2 * 8
    ftab = struct.pack("<IIII", 0, func_struct_off, len(insns) * 4, 0) + struct.pack("<Ii", 0, 0)
    pcln_header = struct.pack("<IBBBB", 0xFFFFFFF1, 0, 0, 4, 8) + struct.pack(
        "<8Q",
        1,               # nfunc
        0,               # nfiles
        text_va,         # textStart
        funcname_off,    # funcnameOffset
        0,               # cuOffset
        0,               # filetabOffset
        0,               # pctabOffset
        pcln_table_off,  # pclnOffset
    )
    pcln = pcln_header.ljust(funcname_off, b"\x00") + funcnames
    pcln = pcln.ljust(pcln_table_off, b"\x00") + ftab
    pcln_va = 0x40000
    pcln_off = 0x4000

    shstrtab = b"\x00.rodata\x00.noptrdata\x00.text\x00.gopclntab\x00.shstrtab\x00"
    shstr_off = 0x5000

    sh_entries = [
        # (name_idx, type, flags, addr, offset, size)
        (0, 0, 0, 0, 0, 0),
        (shstrtab.index(b".rodata"), 1, 2, rodata_va, rodata_off, len(rodata)),
        (shstrtab.index(b".noptrdata"), 1, 3, noptr_va, noptr_off, len(noptr)),
        (shstrtab.index(b".text"), 1, 6, text_va, text_off, len(text)),
        (shstrtab.index(b".gopclntab"), 1, 2, pcln_va, pcln_off, len(pcln)),
        (shstrtab.index(b".shstrtab"), 3, 0, 0, shstr_off, len(shstrtab)),
    ]
    e_shoff = 0x6000
    e_phoff = 64

    # ELF64 header
    ehdr = bytearray(64)
    ehdr[0:16] = b"\x7fELF\x02\x01\x01" + b"\x00" * 9
    struct.pack_into("<HHIQQQIHHHHHH", ehdr, 16,
        3,              # ET_DYN
        183,            # EM_AARCH64
        1,              # EV_CURRENT
        0,              # e_entry
        e_phoff,        # e_phoff
        e_shoff,        # e_shoff
        0,              # e_flags
        64,             # e_ehsize
        56,             # e_phentsize
        1,              # e_phnum
        64,             # e_shentsize
        len(sh_entries),
        5,              # e_shstrndx (.shstrtab)
    )
    # Single PT_LOAD program header
    phdr = struct.pack("<IIQQQQQQ", 1, 5, 0, 0, 0, 0x6000, 0x6000, p_align)

    img = bytearray(e_shoff + len(sh_entries) * 64)
    img[0:64] = ehdr
    img[e_phoff:e_phoff + 56] = phdr
    img[rodata_off:rodata_off + len(rodata)] = rodata
    img[noptr_off:noptr_off + len(noptr)] = noptr
    img[text_off:text_off + len(text)] = text
    img[pcln_off:pcln_off + len(pcln)] = pcln
    img[shstr_off:shstr_off + len(shstrtab)] = shstrtab
    for idx, (s_name, s_type, s_flags, s_addr, s_off, s_size) in enumerate(sh_entries):
        struct.pack_into(
            "<IIQQQQIIQQ",
            img,
            e_shoff + idx * 64,
            s_name, s_type, s_flags, s_addr, s_off, s_size, 0, 0, 8, 0,
        )
    return bytes(img)


class TestClientVersionMatching(unittest.TestCase):
    def test_exact_client_matching_rules(self) -> None:
        self.assertEqual(normalize_version_token("Xray 26.11.9 (Xray)"), "26.11.9")
        self.assertEqual(normalize_version_token("v1.19.34"), "1.19.34")
        self.assertEqual(normalize_version_token("v"), "")
        self.assertEqual(normalize_version_token("Xray:"), "")

        # Live v2.0.7 bug: v1.261109.0 MUST NOT match runtime 26.11.9
        self.assertFalse(matches_loaded_version("v1.261109.0", "26.11.9"))
        self.assertTrue(matches_loaded_version("26.11.9", "26.11.9"))
        self.assertTrue(matches_loaded_version("26.11.9", "Xray 26.11.9"))
        # Strict equality (no prefix/substring match)
        self.assertFalse(matches_loaded_version("26.11.8", "26.11.80"))
        self.assertFalse(matches_loaded_version("v1.19.3", "v1.19.35"))
        self.assertTrue(matches_loaded_version("v1.19.34", "1.19.34"))
        # Malformed non-blank expected version returns False
        self.assertFalse(matches_loaded_version("v", "26.11.9"))
        self.assertFalse(matches_loaded_version("Xray:", "26.11.9"))


class TestXrayManifestVerificationP12(unittest.TestCase):
    def _pack_elf(self, tmp_dir: Path, elf_bytes: bytes) -> tuple[Path, dict]:
        so_path = tmp_dir / "libextra_xray.so"
        xz_path = tmp_dir / "locus-core-xray-arm64-v8a.so.xz"
        so_path.write_bytes(elf_bytes)
        xz_bytes = lzma.compress(elf_bytes)
        xz_path.write_bytes(xz_bytes)
        entry = {
            "coreVersion": "26.11.09-676eaf66f8f0",
            "upstreamVersion": "v1.261109.0",  # Stale wrong value from seq=2026122008
            "abiVersion": 1,
            "minAppVersionCode": 27,
            "soName": "libextra_xray.so",
            "assetName": "locus-core-xray-arm64-v8a.so.xz",
            "compressedSha256": hashlib.sha256(xz_bytes).hexdigest(),
            "compressedBytes": len(xz_bytes),
            "soSha256": hashlib.sha256(elf_bytes).hexdigest(),
            "soBytes": len(elf_bytes),
            "releaseNotes": "Xray-core",
            "urls": ["https://example.invalid/locus-core-xray-arm64-v8a.so.xz"],
        }
        return xz_path, entry

    def test_defaults_use_runtime_version(self) -> None:
        self.assertEqual(EXTRA_CORE_DEFAULTS["xray"]["upstreamVersion"], "26.11.9")
        self.assertEqual(EXTRA_CORE_DEFAULTS["xray"]["coreVersion"], "26.11.09-676eaf66f8f0")

    def test_inherited_stale_manifest_is_auto_corrected(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            xz_path, stale_entry = self._pack_elf(Path(tmp), build_synthetic_xray_elf(26, 11, 9))
            fixed, detected = verify_and_normalize_extra_core_entry(
                kind="xray",
                entry=stale_entry,
                local_archive=xz_path,
                check_go_deps=False,
            )
            self.assertEqual(detected, "26.11.9")
            self.assertEqual(fixed["upstreamVersion"], "26.11.9")
            self.assertEqual(fixed["coreVersion"], "26.11.09-676eaf66f8f0")
            self.assertTrue(matches_loaded_version(fixed["upstreamVersion"], "26.11.9"))

    def test_future_xray_binary_is_never_overwritten_with_26_11_9(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            xz_path, entry = self._pack_elf(Path(tmp), build_synthetic_xray_elf(27, 3, 15))
            entry["coreVersion"] = "27.03.15-abcdef123456"
            entry["upstreamVersion"] = "v1.270315.0"
            fixed, detected = verify_and_normalize_extra_core_entry(
                kind="xray",
                entry=entry,
                local_archive=xz_path,
                check_go_deps=False,
            )
            self.assertEqual(detected, "27.3.15")
            self.assertEqual(fixed["upstreamVersion"], "27.3.15")
            self.assertEqual(fixed["coreVersion"], "27.03.15-abcdef123456")

    def test_fail_closed_on_hash_mismatch_non16k_or_missing_version(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tmp_dir = Path(tmp)
            # 1. Compressed SHA-256 mismatch
            xz_path, entry = self._pack_elf(tmp_dir, build_synthetic_xray_elf(26, 11, 9))
            bad_xz = dict(entry, compressedSha256="0" * 64)
            with self.assertRaisesRegex(RuntimeError, "compressedSha256 mismatch"):
                verify_and_normalize_extra_core_entry("xray", bad_xz, local_archive=xz_path, check_go_deps=False)

            # 2. Decompressed .so SHA-256 mismatch
            bad_so = dict(entry, soSha256="f" * 64)
            with self.assertRaisesRegex(RuntimeError, "soSha256 mismatch"):
                verify_and_normalize_extra_core_entry("xray", bad_so, local_archive=xz_path, check_go_deps=False)

            # 3. Non-16 KiB ELF alignment
            bad_elf = tmp_dir / "bad_align.so"
            bad_elf.write_bytes(build_synthetic_xray_elf(26, 11, 9, p_align=4096))
            with self.assertRaisesRegex(RuntimeError, "16 KiB"):
                verify_elf_arm64_16k(bad_elf)

            # 4. Missing/unreadable version pattern (%v.%v.%v absent)
            no_ver_elf = tmp_dir / "no_ver.so"
            no_ver_elf.write_bytes(build_synthetic_xray_elf(26, 11, 9, fmt_bytes=b"INVALID!\x00"))
            with self.assertRaisesRegex(RuntimeError, "unable to extract Xray runtime"):
                detect_xray_runtime_version(no_ver_elf, check_go_deps=False)


class TestSingBoxSourceBindingP11(unittest.TestCase):
    def _init_local_singbox_repo(self, repo_dir: Path) -> dict[str, str]:
        repo_dir.mkdir(parents=True, exist_ok=True)
        subprocess.check_call(["git", "init", "-q"], cwd=repo_dir)
        subprocess.check_call(["git", "config", "user.email", "test@locus.local"], cwd=repo_dir)
        subprocess.check_call(["git", "config", "user.name", "Locus Test"], cwd=repo_dir)
        (repo_dir / "go.mod").write_text("module github.com/sagernet/sing-box\n\ngo 1.26.0\n", encoding="utf-8")
        (repo_dir / "box.go").write_text("package box\n\nconst Marker = \"v1.14.9\"\n", encoding="utf-8")
        subprocess.check_call(["git", "add", "."], cwd=repo_dir)
        subprocess.check_call(["git", "commit", "-q", "-m", "v1.14.9"], cwd=repo_dir)
        sha_9 = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=repo_dir, text=True).strip()
        subprocess.check_call(["git", "tag", "v1.14.9"], cwd=repo_dir)

        (repo_dir / "box.go").write_text("package box\n\nconst Marker = \"v1.14.10\"\n", encoding="utf-8")
        subprocess.check_call(["git", "add", "."], cwd=repo_dir)
        subprocess.check_call(["git", "commit", "-q", "-m", "v1.14.10"], cwd=repo_dir)
        sha_10 = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=repo_dir, text=True).strip()
        subprocess.check_call(["git", "tag", "-a", "v1.14.10", "-m", "Release 1.14.10"], cwd=repo_dir)
        return {"v1.14.9": sha_9, "v1.14.10": sha_10}

    def test_prerelease_and_version_mismatch_rejected(self) -> None:
        self.assertTrue(is_stable_release_tag("v1.14.10"))
        self.assertTrue(is_stable_release_tag("1.14.9"))
        for bad in ("v1.14.11-rc.1", "1.14.11-beta.2", "v1.14.0-alpha.5", "main", "1.14"):
            self.assertFalse(is_stable_release_tag(bad), bad)
            with self.assertRaisesRegex(RuntimeError, "REJECTED_PRERELEASE_TAG"):
                canonical_upstream_tag(bad)

        validate_singbox_version_matches_upstream("1.14.10", "1.14.10-locus.1")
        with self.assertRaisesRegex(RuntimeError, "does not match upstreamVersion"):
            validate_singbox_version_matches_upstream("1.14.10", "1.14.9-locus.1")

    def test_tag_checkout_commit_mismatch_missing_tag_and_patch_conflict(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tmp_dir = Path(tmp)
            remote = tmp_dir / "remote.git"
            shas = self._init_local_singbox_repo(remote)

            # Annotated & lightweight tags resolve to exact commit SHAs
            self.assertEqual(resolve_upstream_tag_commit(str(remote), "v1.14.9"), shas["v1.14.9"])
            self.assertEqual(resolve_upstream_tag_commit(str(remote), "v1.14.10"), shas["v1.14.10"])

            # Non-existent tag fails closed
            with self.assertRaisesRegex(RuntimeError, "not found"):
                resolve_upstream_tag_commit(str(remote), "v9.99.99")

            # Commit SHA mismatch fails closed
            with self.assertRaisesRegex(RuntimeError, "expected"):
                checkout_isolated_singbox(
                    str(remote),
                    "v1.14.10",
                    tmp_dir / "bad_commit",
                    expected_commit=shas["v1.14.9"],
                )

            # Valid checkout succeeds and verifies commit SHA
            dest = tmp_dir / "good_v1.14.10"
            got_sha = checkout_isolated_singbox(
                str(remote),
                "v1.14.10",
                dest,
                expected_commit=shas["v1.14.10"],
            )
            self.assertEqual(got_sha, shas["v1.14.10"])

            # Clean patch applies; conflicting patch fails closed
            patch_dir = tmp_dir / "patches"
            patch_dir.mkdir()
            (patch_dir / "01-good.patch").write_text(
                "diff --git a/box.go b/box.go\n"
                "--- a/box.go\n"
                "+++ b/box.go\n"
                "@@ -1,3 +1,4 @@\n"
                " package box\n"
                " \n"
                " const Marker = \"v1.14.10\"\n"
                "+const Patched = true\n",
                encoding="utf-8",
            )
            applied = apply_singbox_patches(dest, patch_dir)
            self.assertEqual(len(applied), 1)
            self.assertIn("const Patched = true", (dest / "box.go").read_text(encoding="utf-8"))

            conflict = tmp_dir / "conflict.patch"
            conflict.write_text(
                "diff --git a/box.go b/box.go\n"
                "--- a/box.go\n"
                "+++ b/box.go\n"
                "@@ -1,3 +1,4 @@\n"
                " package box\n"
                " \n"
                " const Marker = \"NONEXISTENT\"\n"
                "+const Boom = true\n",
                encoding="utf-8",
            )
            with self.assertRaisesRegex(RuntimeError, "patch conflict"):
                apply_singbox_patches(dest, patch_dir, extra_patches=[conflict])


if __name__ == "__main__":
    unittest.main()
