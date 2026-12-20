#!/usr/bin/env python3
"""
Isolated SagerNet/sing-box upstream source checkout, strict patch application,
gVisor overlay staging, and Fail-Closed Go module resolution verification.

Never mutates tracked `native/sing-box` or `native/OwnBoxForAndroid/libcore/go.mod`.
"""
from __future__ import annotations

import hashlib
import json
import os
import re
import shutil
import subprocess
import tempfile
from dataclasses import dataclass
from pathlib import Path

DEFAULT_SINGBOX_GIT_URL = "https://github.com/SagerNet/sing-box.git"
GVISOR_MOD = "github.com/sagernet/gvisor"
GVISOR_VERSION = "v0.0.0-20260727.0-sing-box-mod.1"

STABLE_TAG_RE = re.compile(r"^v?(\d+\.\d+\.\d+)$")
HEX40_RE = re.compile(r"^[0-9a-f]{40}$")


@dataclass(frozen=True)
class IsolatedSingBoxWorkspace:
    workspace_dir: Path
    libcore_dir: Path
    singbox_dir: Path
    gvisor_dir: Path
    upstream_version: str
    upstream_tag: str
    upstream_commit: str
    resolved_singbox_dir: Path
    resolved_gvisor_dir: Path
    applied_patches: tuple[str, ...]

    def cleanup(self) -> None:
        if self.workspace_dir.exists():
            shutil.rmtree(self.workspace_dir, ignore_errors=True)


def is_stable_release_tag(tag: str) -> bool:
    """Returns True only for strict stable X.Y.Z / vX.Y.Z tags (rejects alpha/beta/rc)."""
    return bool(STABLE_TAG_RE.match(tag.strip()))


def normalize_stable_version(tag: str) -> str:
    m = STABLE_TAG_RE.match(tag.strip())
    if not m:
        raise RuntimeError(f"REJECTED_PRERELEASE_TAG: {tag}")
    return m.group(1)


def canonical_upstream_tag(version_or_tag: str) -> tuple[str, str]:
    """Returns (normalized_version 'X.Y.Z', canonical_tag 'vX.Y.Z')."""
    ver = normalize_stable_version(version_or_tag)
    return ver, f"v{ver}"


def validate_singbox_version_matches_upstream(upstream_version: str, singbox_version: str) -> None:
    """Fail-closed check that target singbox_version corresponds to upstream_version."""
    ver = normalize_stable_version(upstream_version)
    target = singbox_version.strip().lstrip("v")
    if not target:
        raise RuntimeError("FAIL-CLOSED: empty singbox_version")
    if target != ver and not target.startswith(f"{ver}-"):
        raise RuntimeError(
            f"FAIL-CLOSED: singboxVersion '{singbox_version}' does not match upstreamVersion '{ver}'"
        )


def resolve_upstream_tag_commit(source_repo_url: str, upstream_tag: str) -> str:
    """Resolves the exact 40-char commit SHA of refs/tags/<upstream_tag> (peeling annotated tags)."""
    proc = subprocess.run(
        [
            "git",
            "ls-remote",
            "--tags",
            source_repo_url,
            f"refs/tags/{upstream_tag}",
            f"refs/tags/{upstream_tag}^{{}}",
        ],
        capture_output=True,
        text=True,
    )
    if proc.returncode != 0:
        raise RuntimeError(
            f"FAIL-CLOSED: git ls-remote failed for {source_repo_url} ({upstream_tag}): {proc.stderr.strip()}"
        )
    peeled_sha = ""
    direct_sha = ""
    for line in proc.stdout.splitlines():
        parts = line.strip().split()
        if len(parts) != 2:
            continue
        sha, ref = parts[0].lower(), parts[1]
        if ref == f"refs/tags/{upstream_tag}^{{}}":
            peeled_sha = sha
        elif ref == f"refs/tags/{upstream_tag}":
            direct_sha = sha
    commit_sha = peeled_sha or direct_sha
    if not HEX40_RE.match(commit_sha):
        raise RuntimeError(
            f"FAIL-CLOSED: upstream tag '{upstream_tag}' not found in {source_repo_url}"
        )
    return commit_sha


def _git_output(repo_dir: Path, *args: str) -> str:
    proc = subprocess.run(
        ["git", "-C", str(repo_dir), *args],
        capture_output=True,
        text=True,
    )
    if proc.returncode != 0:
        raise RuntimeError(f"FAIL-CLOSED: git {' '.join(args)} failed in {repo_dir}: {proc.stderr.strip()}")
    return proc.stdout.strip()


def checkout_isolated_singbox(
    source_repo_url: str,
    upstream_tag: str,
    dest_dir: Path,
    expected_commit: str = "",
) -> str:
    """Shallow-clones upstream_tag into dest_dir and verifies HEAD/tag commit SHA (fail-closed)."""
    resolved_commit = resolve_upstream_tag_commit(source_repo_url, upstream_tag)
    if expected_commit.strip():
        exp = expected_commit.strip().lower()
        if not HEX40_RE.match(exp):
            raise RuntimeError(f"FAIL-CLOSED: invalid expected_commit '{expected_commit}'")
        if resolved_commit != exp:
            raise RuntimeError(
                f"FAIL-CLOSED: tag '{upstream_tag}' resolved to {resolved_commit}, expected {exp}"
            )

    proc = subprocess.run(
        [
            "git",
            "-c",
            "advice.detachedHead=false",
            "clone",
            "--depth",
            "1",
            "--branch",
            upstream_tag,
            "--single-branch",
            source_repo_url,
            str(dest_dir),
        ],
        capture_output=True,
        text=True,
    )
    if proc.returncode != 0:
        raise RuntimeError(
            f"FAIL-CLOSED: failed to clone {source_repo_url} tag {upstream_tag}: {proc.stderr.strip()}"
        )

    head_sha = _git_output(dest_dir, "rev-parse", "HEAD").lower()
    tag_sha = _git_output(dest_dir, "rev-parse", "--verify", f"refs/tags/{upstream_tag}^{{commit}}").lower()
    if head_sha != resolved_commit or tag_sha != resolved_commit:
        raise RuntimeError(
            f"FAIL-CLOSED: checked-out commit mismatch for {upstream_tag}: "
            f"HEAD={head_sha}, tag={tag_sha}, expected={resolved_commit}"
        )

    go_mod = dest_dir / "go.mod"
    if not go_mod.is_file() or "module github.com/sagernet/sing-box" not in go_mod.read_text(encoding="utf-8"):
        raise RuntimeError(f"FAIL-CLOSED: {dest_dir} is not a valid github.com/sagernet/sing-box module")
    return resolved_commit


def apply_singbox_patches(
    singbox_dir: Path,
    patch_dir: Path,
    extra_patches: list[Path] | None = None,
) -> tuple[str, ...]:
    """Applies all *.patch files from patch_dir (+ optional extra_patches) strictly with zero fuzz."""
    if not patch_dir.is_dir():
        raise RuntimeError(f"FAIL-CLOSED: sing-box patch directory missing: {patch_dir}")
    patches = sorted(p for p in patch_dir.iterdir() if p.is_file() and p.suffix == ".patch")
    if not patches:
        raise RuntimeError(f"FAIL-CLOSED: no *.patch files found in {patch_dir}")
    if extra_patches:
        for ep in extra_patches:
            if not ep.is_file():
                raise RuntimeError(f"FAIL-CLOSED: extra patch file not found: {ep}")
            patches.append(ep)

    applied: list[str] = []
    for pf in patches:
        check = subprocess.run(
            ["git", "-C", str(singbox_dir), "apply", "--check", "--", str(pf.resolve())],
            capture_output=True,
            text=True,
        )
        if check.returncode != 0:
            raise RuntimeError(
                f"FAIL-CLOSED: sing-box patch conflict in {pf.name}: {check.stderr.strip()}"
            )
        apply_rc = subprocess.run(
            ["git", "-C", str(singbox_dir), "apply", "--", str(pf.resolve())],
            capture_output=True,
            text=True,
        )
        if apply_rc.returncode != 0:
            raise RuntimeError(
                f"FAIL-CLOSED: failed to apply sing-box patch {pf.name}: {apply_rc.stderr.strip()}"
            )
        patch_sha = hashlib.sha256(pf.read_bytes()).hexdigest()[:12]
        applied.append(f"{pf.name}:{patch_sha}")
    return tuple(applied)


def prepare_isolated_gvisor_overlay(repo_root: Path, sing_tun_dir: Path, dest_gvisor_dir: Path) -> None:
    """Prepares locked upstream gVisor + Locus patch into dest_gvisor_dir (fail-closed)."""
    patch_file = repo_root / "native" / "patches" / f"gvisor-{GVISOR_VERSION}.patch"
    if not patch_file.is_file():
        raise RuntimeError(f"FAIL-CLOSED: missing gVisor patch {patch_file}")

    gomodcache = subprocess.check_output(["go", "env", "GOMODCACHE"], text=True).strip()
    upstream_dir = Path(gomodcache) / f"{GVISOR_MOD}@{GVISOR_VERSION}"
    if not (upstream_dir / "go.mod").is_file():
        env = os.environ.copy()
        env["GOFLAGS"] = ""
        env["GOWORK"] = "off"
        subprocess.check_call(
            ["go", "mod", "download", f"{GVISOR_MOD}@{GVISOR_VERSION}"],
            cwd=sing_tun_dir,
            env=env,
        )
    if not (upstream_dir / "go.mod").is_file():
        raise RuntimeError(f"FAIL-CLOSED: upstream gVisor module missing in cache: {upstream_dir}")

    if dest_gvisor_dir.exists():
        shutil.rmtree(dest_gvisor_dir)
    shutil.copytree(upstream_dir, dest_gvisor_dir)
    for root, _dirs, files in os.walk(dest_gvisor_dir):
        os.chmod(root, os.stat(root).st_mode | 0o200)
        for name in files:
            fp = Path(root) / name
            os.chmod(fp, os.stat(fp).st_mode | 0o200)

    rc = subprocess.run(
        ["patch", "-d", str(dest_gvisor_dir), "-p1", "-s"],
        input=patch_file.read_bytes(),
        capture_output=True,
    )
    if rc.returncode != 0:
        shutil.rmtree(dest_gvisor_dir, ignore_errors=True)
        raise RuntimeError(
            f"FAIL-CLOSED: gVisor patch failed to apply cleanly ({patch_file}): {rc.stderr.decode(errors='replace')}"
        )


def _rewrite_libcore_go_mod(go_mod_path: Path) -> None:
    """Rewrites relative replace directives in the isolated copy of libcore/go.mod."""
    text = go_mod_path.read_text(encoding="utf-8")
    replacements = {
        "github.com/sagernet/sing-box": "../sing-box",
        "github.com/sagernet/gvisor": "../gvisor",
        "github.com/sagernet/sing-shadowsocks": "../sing-shadowsocks",
        "github.com/sagernet/sing-tun": "../sing-tun",
    }
    for mod, rel_target in replacements.items():
        pattern = re.compile(rf"^replace\s+{re.escape(mod)}\s*=>\s*\S+\s*$", re.MULTILINE)
        new_text, count = pattern.subn(f"replace {mod} => {rel_target}", text)
        if count != 1:
            raise RuntimeError(
                f"FAIL-CLOSED: expected 1 replace directive for {mod} in {go_mod_path}, found {count}"
            )
        text = new_text
    go_mod_path.write_text(text, encoding="utf-8")


def _ensure_singbox_gvisor_replace(singbox_go_mod: Path) -> None:
    text = singbox_go_mod.read_text(encoding="utf-8")
    pattern = re.compile(r"^replace\s+github\.com/sagernet/gvisor\s*=>\s*\S+\s*$", re.MULTILINE)
    if pattern.search(text):
        text = pattern.sub("replace github.com/sagernet/gvisor => ../gvisor", text)
    else:
        text = text.rstrip() + "\n\nreplace github.com/sagernet/gvisor => ../gvisor\n"
    singbox_go_mod.write_text(text, encoding="utf-8")


def verify_go_module_binding(
    repo_root: Path,
    libcore_dir: Path,
    expected_singbox_dir: Path,
    expected_gvisor_dir: Path,
    expected_commit: str,
) -> tuple[Path, Path]:
    """Actively verifies via `go list -m -json` that Go resolves sing-box & gvisor to isolated paths."""
    env = os.environ.copy()
    env["GOWORK"] = "off"
    env["GOTOOLCHAIN"] = "local"
    env["GOFLAGS"] = "-mod=readonly"

    def query_mod(mod_path: str) -> dict:
        proc = subprocess.run(
            ["go", "list", "-m", "-json", mod_path],
            cwd=libcore_dir,
            env=env,
            capture_output=True,
            text=True,
        )
        if proc.returncode != 0:
            raise RuntimeError(f"FAIL-CLOSED: go list -m {mod_path} failed: {proc.stderr.strip()}")
        data = json.loads(proc.stdout)
        if not isinstance(data, dict):
            raise RuntimeError(f"FAIL-CLOSED: unexpected go list -m JSON for {mod_path}")
        return data

    sb_info = query_mod("github.com/sagernet/sing-box")
    sb_dir_raw = str(sb_info.get("Dir") or "")
    sb_rep = sb_info.get("Replace")
    sb_rep_dir_raw = str(sb_rep.get("Dir") or "") if isinstance(sb_rep, dict) else ""
    if not sb_dir_raw or not sb_rep_dir_raw:
        raise RuntimeError(f"FAIL-CLOSED: go list -m did not report isolated replace Dir for sing-box: {sb_info}")

    resolved_sb = Path(sb_dir_raw).resolve()
    resolved_sb_rep = Path(sb_rep_dir_raw).resolve()
    tracked_sb = (repo_root / "native" / "sing-box").resolve()
    expected_sb = expected_singbox_dir.resolve()

    if resolved_sb != expected_sb or resolved_sb_rep != expected_sb:
        raise RuntimeError(
            f"FAIL-CLOSED: sing-box resolved to {resolved_sb} (replace={resolved_sb_rep}), expected {expected_sb}"
        )
    if resolved_sb == tracked_sb:
        raise RuntimeError(f"FAIL-CLOSED: sing-box resolved to tracked repo tree {tracked_sb}")

    actual_head = _git_output(resolved_sb, "rev-parse", "HEAD").lower()
    if actual_head != expected_commit.lower():
        raise RuntimeError(
            f"FAIL-CLOSED: resolved sing-box HEAD {actual_head} != expected commit {expected_commit}"
        )

    gv_info = query_mod("github.com/sagernet/gvisor")
    gv_dir_raw = str(gv_info.get("Dir") or "")
    if not gv_dir_raw:
        raise RuntimeError(f"FAIL-CLOSED: go list -m did not report Dir for gvisor: {gv_info}")
    resolved_gv = Path(gv_dir_raw).resolve()
    if resolved_gv != expected_gvisor_dir.resolve():
        raise RuntimeError(
            f"FAIL-CLOSED: gvisor resolved to {resolved_gv}, expected {expected_gvisor_dir.resolve()}"
        )

    return resolved_sb, resolved_gv


def prepare_isolated_singbox_workspace(
    repo_root: Path,
    upstream_version: str,
    singbox_version: str,
    source_repo_url: str = DEFAULT_SINGBOX_GIT_URL,
    expected_commit: str = "",
    patch_dir: Path | None = None,
    extra_patches: list[Path] | None = None,
    work_parent_dir: Path | None = None,
) -> IsolatedSingBoxWorkspace:
    """
    Creates an isolated local build directory containing:
      - checked-out SagerNet/sing-box at exact stable tag v<upstream_version> + strict Locus patches
      - locked patched gVisor overlay
      - clean copies of sing-tun, sing-shadowsocks, and libcore (with rewritten replace directives + go.sum)
    Verifies commit SHA and `go list -m` resolution before returning.
    """
    ver, tag = canonical_upstream_tag(upstream_version)
    validate_singbox_version_matches_upstream(ver, singbox_version)

    parent = work_parent_dir if work_parent_dir is not None else Path(tempfile.gettempdir())
    parent.mkdir(parents=True, exist_ok=True)
    ws_dir = Path(tempfile.mkdtemp(prefix=f"locus-singbox-{ver}-", dir=str(parent))).resolve()

    try:
        singbox_dir = ws_dir / "sing-box"
        gvisor_dir = ws_dir / "gvisor"
        sing_tun_dir = ws_dir / "sing-tun"
        sing_ss_dir = ws_dir / "sing-shadowsocks"
        libcore_dir = ws_dir / "libcore"

        commit_sha = checkout_isolated_singbox(
            source_repo_url=source_repo_url,
            upstream_tag=tag,
            dest_dir=singbox_dir,
            expected_commit=expected_commit,
        )

        effective_patch_dir = patch_dir if patch_dir is not None else (repo_root / "native" / "patches" / "sing-box")
        applied_patches = apply_singbox_patches(
            singbox_dir=singbox_dir,
            patch_dir=effective_patch_dir,
            extra_patches=extra_patches,
        )

        ignore_build = shutil.ignore_patterns(".build", ".git", "go.sum", "*.so", ".DS_Store")
        shutil.copytree(repo_root / "native" / "sing-tun", sing_tun_dir, ignore=ignore_build)
        shutil.copytree(repo_root / "native" / "sing-shadowsocks", sing_ss_dir, ignore=ignore_build)
        shutil.copytree(repo_root / "native" / "OwnBoxForAndroid" / "libcore", libcore_dir, ignore=ignore_build)

        prepare_isolated_gvisor_overlay(repo_root, sing_tun_dir, gvisor_dir)
        _ensure_singbox_gvisor_replace(singbox_dir / "go.mod")
        _rewrite_libcore_go_mod(libcore_dir / "go.mod")

        # Populate isolated libcore/go.sum and align transitive requirements without touching repo_root.
        tidy_env = os.environ.copy()
        tidy_env["GOWORK"] = "off"
        tidy_env["GOTOOLCHAIN"] = "local"
        tidy_env["GOFLAGS"] = ""
        tidy_proc = subprocess.run(
            ["go", "mod", "tidy"],
            cwd=libcore_dir,
            env=tidy_env,
            capture_output=True,
            text=True,
        )
        if tidy_proc.returncode != 0:
            raise RuntimeError(f"FAIL-CLOSED: isolated go mod tidy failed: {tidy_proc.stderr.strip()}")
        go_sum = libcore_dir / "go.sum"
        if not go_sum.is_file() or go_sum.stat().st_size == 0:
            raise RuntimeError("FAIL-CLOSED: isolated go mod tidy did not produce non-empty go.sum")

        resolved_sb, resolved_gv = verify_go_module_binding(
            repo_root=repo_root,
            libcore_dir=libcore_dir,
            expected_singbox_dir=singbox_dir,
            expected_gvisor_dir=gvisor_dir,
            expected_commit=commit_sha,
        )

        return IsolatedSingBoxWorkspace(
            workspace_dir=ws_dir,
            libcore_dir=libcore_dir,
            singbox_dir=singbox_dir,
            gvisor_dir=gvisor_dir,
            upstream_version=ver,
            upstream_tag=tag,
            upstream_commit=commit_sha,
            resolved_singbox_dir=resolved_sb,
            resolved_gvisor_dir=resolved_gv,
            applied_patches=applied_patches,
        )
    except Exception:
        shutil.rmtree(ws_dir, ignore_errors=True)
        raise
