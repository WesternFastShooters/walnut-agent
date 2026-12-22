#!/usr/bin/env python3
"""
Bundle native Android arm64-v8a Node.js 26 + walnut-runtime into apps/android.

Outputs:
  apps/android/app/src/main/jniLibs/arm64-v8a/libwalnut_node.so (+ required lib*.so)
  apps/android/app/src/main/assets/walnut-runtime.zip
  apps/android/app/src/main/assets/walnut-runtime.version

Zero proot, zero Ubuntu rootfs: uses Termux's Android Bionic aarch64 Node.js 26
and patches versioned SONAME/DT_NEEDED strings inside ELF .dynstr in-place using
equal-length Android-compatible `lib*_N.so` filenames so PackageManager extracts
every shared library cleanly into nativeLibraryDir.
"""
from __future__ import annotations

import gzip
import hashlib
import os
import re
import shutil
import struct
import subprocess
import tempfile
import urllib.request
import zipfile
from pathlib import Path

HARNESS_ROOT = Path(__file__).resolve().parents[3]
REPO_ROOT = Path(__file__).resolve().parents[4]
RUNTIME_DIR = Path(__file__).resolve().parents[1]
ANDROID_MAIN = REPO_ROOT / "apps" / "android" / "app" / "src" / "main"
JNILIBS_DIR = ANDROID_MAIN / "jniLibs" / "arm64-v8a"
ASSETS_DIR = ANDROID_MAIN / "assets"
CACHE_DIR = REPO_ROOT / ".cache" / "android-node"

TERMUX_BASE = "https://packages.termux.dev/apt/termux-main"
PACKAGES_URL = f"{TERMUX_BASE}/dists/stable/main/binary-aarch64/Packages.gz"
REQUIRED_PKGS = [
    "nodejs",
    "libc++",
    "openssl",
    "c-ares",
    "libicu",
    "libsqlite",
    "zlib",
    "libffi",
    "ca-certificates",
]

# Android system libraries already present in /system/lib64 — never bundle these.
SYSTEM_LIBS = {
    "libc.so",
    "libm.so",
    "libdl.so",
    "liblog.so",
    "libandroid.so",
    "libz.so",
}

# Prebuilt Mika on-device Linux sandbox arm64 executables kept alongside libwalnut_node.so.
SANDBOX_JNI_LIBS = {
    "libproot.so",
    "libproot_loader.so",
    "libmikarun.so",
}

VERSIONED_SO_RE = re.compile(r"^(lib[A-Za-z0-9_+.-]+)\.so\.([0-9]+)$")


def android_so_name(soname: str) -> str:
    """Convert `libfoo.so.3` -> `libfoo_3.so` (identical byte length!)."""
    m = VERSIONED_SO_RE.match(soname)
    if not m:
        return soname
    renamed = f"{m.group(1)}_{m.group(2)}.so"
    assert len(renamed.encode("ascii")) == len(soname.encode("ascii")), (
        f"Length mismatch: {soname} vs {renamed}"
    )
    return renamed


def parse_elf_dyn_strings(path: Path) -> tuple[list[str], str | None]:
    """Return (dt_needed_list, dt_soname) for an ELF64 little-endian binary."""
    data = path.read_bytes()
    if data[:4] != b"\x7fELF" or data[4] != 2:
        raise ValueError(f"Not an ELF64 file: {path}")
    e_shoff = struct.unpack_from("<Q", data, 40)[0]
    e_shentsize, e_shnum, e_shstrndx = struct.unpack_from("<HHH", data, 58)
    sections = []
    for i in range(e_shnum):
        off = e_shoff + i * e_shentsize
        sh_name, sh_type, _, _, sh_offset, sh_size, sh_link = struct.unpack_from(
            "<IIQQQQI", data, off
        )
        sections.append((sh_name, sh_type, sh_offset, sh_size, sh_link))
    shstr_off = sections[e_shstrndx][2]

    def cstr(offset: int) -> str:
        end = data.index(b"\x00", offset)
        return data[offset:end].decode("utf-8", "replace")

    needed: list[str] = []
    soname: str | None = None
    for sh_name, _, sh_offset, sh_size, sh_link in sections:
        if cstr(shstr_off + sh_name) == ".dynamic":
            dynstr_off = sections[sh_link][2]
            for pos in range(sh_offset, sh_offset + sh_size, 16):
                d_tag, d_val = struct.unpack_from("<qQ", data, pos)
                if d_tag == 1:  # DT_NEEDED
                    needed.append(cstr(dynstr_off + d_val))
                elif d_tag == 14:  # DT_SONAME
                    soname = cstr(dynstr_off + d_val)
    return needed, soname


def patch_elf_dynstr_in_place(path: Path, rename_map: dict[str, str]) -> None:
    """Patch DT_NEEDED and DT_SONAME strings inside .dynstr with equal-length names."""
    buf = bytearray(path.read_bytes())
    e_shoff = struct.unpack_from("<Q", buf, 40)[0]
    e_shentsize, e_shnum, e_shstrndx = struct.unpack_from("<HHH", buf, 58)
    sections = []
    for i in range(e_shnum):
        off = e_shoff + i * e_shentsize
        sh_name, sh_type, _, _, sh_offset, sh_size, sh_link = struct.unpack_from(
            "<IIQQQQI", buf, off
        )
        sections.append((sh_name, sh_type, sh_offset, sh_size, sh_link))
    shstr_off = sections[e_shstrndx][2]

    def cstr(offset: int) -> str:
        end = buf.index(b"\x00", offset)
        return buf[offset:end].decode("utf-8", "replace")

    patched = 0
    for sh_name, _, sh_offset, sh_size, sh_link in sections:
        if cstr(shstr_off + sh_name) == ".dynamic":
            dynstr_off = sections[sh_link][2]
            for pos in range(sh_offset, sh_offset + sh_size, 16):
                d_tag, d_val = struct.unpack_from("<qQ", buf, pos)
                if d_tag in (1, 14):  # DT_NEEDED or DT_SONAME
                    str_off = dynstr_off + d_val
                    old = cstr(str_off)
                    new = rename_map.get(old)
                    if new and new != old:
                        old_b = old.encode("ascii")
                        new_b = new.encode("ascii")
                        assert len(old_b) == len(new_b)
                        buf[str_off : str_off + len(old_b)] = new_b
                        patched += 1
    if patched:
        path.write_bytes(buf)


def fetch_packages_index() -> dict[str, dict[str, str]]:
    CACHE_DIR.mkdir(parents=True, exist_ok=True)
    idx_cache = CACHE_DIR / "Packages.gz"
    if not idx_cache.exists():
        print(f"[bundle] Fetching Termux index: {PACKAGES_URL}")
        urllib.request.urlretrieve(PACKAGES_URL, idx_cache)
    raw = gzip.decompress(idx_cache.read_bytes()).decode("utf-8", "replace")
    pkgs: dict[str, dict[str, str]] = {}
    for block in raw.strip().split("\n\n"):
        info: dict[str, str] = {}
        for line in block.splitlines():
            if ": " in line:
                k, v = line.split(": ", 1)
                info[k] = v
        if "Package" in info:
            pkgs[info["Package"]] = info
    return pkgs


def download_deb(pkg_info: dict[str, str]) -> Path:
    rel = pkg_info["Filename"]
    fname = Path(rel).name
    dest = CACHE_DIR / fname
    expected_sha = pkg_info.get("SHA256")
    if dest.exists() and expected_sha:
        actual = hashlib.sha256(dest.read_bytes()).hexdigest()
        if actual == expected_sha:
            return dest
    url = f"{TERMUX_BASE}/{rel}"
    print(f"[bundle] Downloading {fname} ...")
    urllib.request.urlretrieve(url, dest)
    if expected_sha:
        actual = hashlib.sha256(dest.read_bytes()).hexdigest()
        if actual != expected_sha:
            dest.unlink(missing_ok=True)
            raise RuntimeError(f"SHA256 mismatch for {fname}")
    return dest


def extract_deb(deb_path: Path, target_root: Path) -> None:
    with tempfile.TemporaryDirectory() as td:
        td_path = Path(td)
        subprocess.check_call(["bsdtar", "-xf", str(deb_path)], cwd=td_path)
        data_tar = None
        for cand in ("data.tar.xz", "data.tar.gz", "data.tar.zst"):
            p = td_path / cand
            if p.exists():
                data_tar = p
                break
        if not data_tar:
            raise RuntimeError(f"No data.tar.* inside {deb_path}")
        subprocess.check_call(["bsdtar", "-xf", str(data_tar), "-C", str(target_root)])


def prepare_android_node() -> Path:
    """Download Termux Node 26 + deps and populate jniLibs/arm64-v8a. Returns cert.pem path."""
    pkgs = fetch_packages_index()
    stage = CACHE_DIR / "extracted-rootfs"
    if stage.exists():
        shutil.rmtree(stage)
    stage.mkdir(parents=True)

    for name in REQUIRED_PKGS:
        deb = download_deb(pkgs[name])
        extract_deb(deb, stage)

    usr_root = stage / "data" / "data" / "com.termux" / "files" / "usr"
    node_src = usr_root / "bin" / "node"
    lib_dir = usr_root / "lib"
    cert_pem = usr_root / "etc" / "tls" / "cert.pem"
    assert node_src.exists(), f"Missing node binary at {node_src}"
    assert cert_pem.exists(), f"Missing cert.pem at {cert_pem}"

    # Resolve transitive DT_NEEDED starting from node
    needed_files: dict[str, Path] = {}
    queue: list[Path] = [node_src]
    visited_paths: set[Path] = set()

    while queue:
        cur = queue.pop(0)
        real_cur = cur.resolve()
        if real_cur in visited_paths:
            continue
        visited_paths.add(real_cur)
        deps, _ = parse_elf_dyn_strings(real_cur)
        for dep in deps:
            if dep in SYSTEM_LIBS:
                continue
            cand = lib_dir / dep
            if not cand.exists():
                raise RuntimeError(f"Missing required shared library {dep} (needed by {cur.name})")
            if dep not in needed_files:
                needed_files[dep] = cand.resolve()
                queue.append(cand.resolve())

    # Build equal-length rename map for versioned SONAMEs
    rename_map: dict[str, str] = {}
    for soname in needed_files:
        new_name = android_so_name(soname)
        if new_name != soname:
            rename_map[soname] = new_name

    print("[bundle] Resolved shared libraries for Android arm64-v8a:")
    for old, src in sorted(needed_files.items()):
        mapped = rename_map.get(old, old)
        print(f"  - {old} -> {mapped} ({src.stat().st_size / 1024:.0f} KB)")

    JNILIBS_DIR.mkdir(parents=True, exist_ok=True)
    # Remove stale Node shared libs while preserving prebuilt Mika sandbox binaries.
    for existing in list(JNILIBS_DIR.glob("*.so")):
        if existing.name not in SANDBOX_JNI_LIBS:
            existing.unlink()

    # Copy node as libwalnut_node.so + all shared libs with Android-valid names
    node_dst = JNILIBS_DIR / "libwalnut_node.so"
    shutil.copy2(node_src, node_dst)
    os.chmod(node_dst, 0o755)
    patch_elf_dynstr_in_place(node_dst, rename_map)

    for soname, src in needed_files.items():
        dst_name = rename_map.get(soname, soname)
        dst = JNILIBS_DIR / dst_name
        shutil.copy2(src, dst)
        os.chmod(dst, 0o755)
        patch_elf_dynstr_in_place(dst, rename_map)

    # Verify zero versioned DT_NEEDED remain in Node jniLibs (skip standalone Mika sandbox executables)
    for so in sorted(JNILIBS_DIR.glob("*.so")):
        if so.name in SANDBOX_JNI_LIBS:
            continue
        deps, sname = parse_elf_dyn_strings(so)
        for dep in deps:
            if dep in SYSTEM_LIBS:
                continue
            if not (JNILIBS_DIR / dep).exists():
                raise RuntimeError(f"Unresolved DT_NEEDED {dep} in {so.name}")
        if sname and VERSIONED_SO_RE.match(sname):
            raise RuntimeError(f"Versioned DT_SONAME {sname} left in {so.name}")

    total_mb = sum(f.stat().st_size for f in JNILIBS_DIR.glob("*.so")) / (1024 * 1024)
    print(f"[bundle] jniLibs/arm64-v8a ready ({len(list(JNILIBS_DIR.glob('*.so')))} files, {total_mb:.1f} MB uncompressed)")
    return cert_pem


def package_runtime_zip(cert_pem: Path) -> None:
    """Create a self-contained, symlink-free assets/walnut-runtime.zip."""
    ASSETS_DIR.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory() as td:
        deploy_dir = Path(td) / "walnut-runtime"
        # Use pnpm deploy with hoisted node_modules (flat, zero symlink duplication!)
        subprocess.check_call(
            [
                "pnpm",
                "--config.node-linker=hoisted",
                "--config.ignore-scripts=true",
                "--filter",
                "@walnut-agent/engine",
                "deploy",
                "--prod",
                "--legacy",
                str(deploy_dir),
            ],
            cwd=HARNESS_ROOT,
        )

        # Materialize full transitive workspace closure (deps + peerDeps + optionalDeps)
        # of @walnut-agent/engine into deploy_dir/node_modules/@deepseek-ai/* with ONLY runtime files (package.json, lib/, locale/)
        import json as _json

        nm_dir = deploy_dir / "node_modules"
        dsh_scope_dir = nm_dir / "@deepseek-ai"
        dsh_scope_dir.mkdir(parents=True, exist_ok=True)

        workspace_pkgs: dict[str, Path] = {}
        for pattern in ("vendor/*/package.json", "packages/*/*/package.json", "native/system/packages/entry/package.json"):
            for pj_path in HARNESS_ROOT.glob(pattern):
                try:
                    data = _json.loads(pj_path.read_text(encoding="utf-8"))
                    if isinstance(data.get("name"), str):
                        workspace_pkgs[data["name"]] = pj_path.parent
                except Exception:
                    pass

        engine_pj = _json.loads((RUNTIME_DIR / "package.json").read_text(encoding="utf-8"))
        queue = [
            dep for dep in (
                *engine_pj.get("dependencies", {}).keys(),
                *engine_pj.get("peerDependencies", {}).keys(),
            )
            if dep in workspace_pkgs
        ]
        visited_ws: set[str] = set()
        while queue:
            pkg_name = queue.pop(0)
            if pkg_name in visited_ws:
                continue
            visited_ws.add(pkg_name)
            pkg_src = workspace_pkgs[pkg_name]
            pj_data = _json.loads((pkg_src / "package.json").read_text(encoding="utf-8"))
            for field in ("dependencies", "peerDependencies", "optionalDependencies"):
                for dep in pj_data.get(field, {}).keys():
                    if dep in workspace_pkgs and dep not in visited_ws:
                        queue.append(dep)

            # Write clean runtime-only copy into deploy_dir/node_modules/<pkg_name>
            rel_nm = Path(*pkg_name.split("/"))
            dst_pkg = nm_dir / rel_nm
            if dst_pkg.is_symlink() or dst_pkg.is_file():
                dst_pkg.unlink()
            elif dst_pkg.is_dir():
                shutil.rmtree(dst_pkg)
            dst_pkg.mkdir(parents=True, exist_ok=True)
            shutil.copy2(pkg_src / "package.json", dst_pkg / "package.json")
            for runtime_sub in ("lib", "locale"):
                sub_src = pkg_src / runtime_sub
                if sub_src.exists() and sub_src.is_dir():
                    shutil.copytree(sub_src, dst_pkg / runtime_sub)

        # Also materialize any remaining symlinked @deepseek-ai/* workspace packages left by pnpm deploy
        # so no symlink points back into HARNESS_ROOT (which contains nested node_modules cycles & .bin shims).
        for entry in list(dsh_scope_dir.iterdir()):
            if not entry.is_symlink():
                continue
            pkg_name = f"@deepseek-ai/{entry.name}"
            pkg_src = workspace_pkgs.get(pkg_name)
            entry.unlink()
            if pkg_src and (pkg_src / "package.json").is_file():
                entry.mkdir(parents=True, exist_ok=True)
                shutil.copy2(pkg_src / "package.json", entry / "package.json")
                for runtime_sub in ("lib", "locale"):
                    sub_src = pkg_src / runtime_sub
                    if sub_src.exists() and sub_src.is_dir():
                        shutil.copytree(sub_src, entry / runtime_sub)
                visited_ws.add(pkg_name)

        print(f"[bundle] Materialized {len(visited_ws)} local workspace packages into node_modules")

        # Ensure built-in skills/ directory is included in deployed runtime
        builtin_skills_src = RUNTIME_DIR / "skills"
        builtin_skills_dst = deploy_dir / "skills"
        if builtin_skills_src.exists() and not builtin_skills_dst.exists():
            shutil.copytree(builtin_skills_src, builtin_skills_dst)

        # Remove test/, scripts/, and local dev runtime data (.walnut-agent/) from deployed root
        # (keep src/ + skills/ + cordis.patch.yml + package.json)
        for root_extra in ("test", "scripts", ".walnut-agent"):
            p = deploy_dir / root_extra
            if p.exists():
                shutil.rmtree(p, ignore_errors=True)

        # Strip macOS/Windows native binaries, TypeScript sources inside node_modules/@deepseek-ai, and heavy dev metadata
        pruned_bytes = 0
        if dsh_scope_dir.exists():
            for pkg_dir in dsh_scope_dir.iterdir():
                if not pkg_dir.is_dir():
                    continue
                for sub in ("src", "tests", "test", "docs", "scripts"):
                    sp = pkg_dir / sub
                    if sp.exists() and sp.is_dir():
                        for f in sp.rglob("*"):
                            if f.is_file():
                                pruned_bytes += f.stat().st_size
                        shutil.rmtree(sp, ignore_errors=True)

        for root, dirs, files in os.walk(deploy_dir):
            for d in list(dirs):
                low = d.lower()
                if (
                    d in (".pnpm", ".bin", ".walnut-agent", "test", "tests", "__tests__")
                    or "darwin" in low
                    or "win32" in low
                    or "x64" in low
                    or "ia32" in low
                ):
                    p = Path(root) / d
                    for f in p.rglob("*"):
                        if f.is_file():
                            pruned_bytes += f.stat().st_size
                    shutil.rmtree(p, ignore_errors=True)
                    dirs.remove(d)
            for fname in files:
                p = Path(root) / fname
                if (
                    fname in (".modules.yaml", ".pnpm-debug.log", ".DS_Store")
                    or fname.endswith((".map", ".d.ts", ".d.mts", ".d.cts", ".tsbuildinfo", ".db", ".db-wal", ".db-shm"))
                    or (fname.endswith((".node", ".dylib", ".dll", ".exe")) and "android" not in str(p).lower())
                ):
                    try:
                        pruned_bytes += p.stat().st_size
                        p.unlink()
                    except OSError:
                        pass

        # Smoke-verify deployed bundle imports AND boots createWalnutRuntime cleanly before zipping
        smoke_tmp = Path(td) / "smoke-data"
        smoke_tmp.mkdir(parents=True, exist_ok=True)
        subprocess.check_call(
            [
                "node",
                "--input-type=module",
                "-e",
                f"import {{ createWalnutRuntime }} from './src/index.mjs'; "
                f"const ctx = await createWalnutRuntime({{ dbPath: ':memory:', sessionsDir: {str(smoke_tmp / 'sessions')!r}, dataDir: {str(smoke_tmp)!r}, enableDeepseekProvider: false, autoOrganizeSummaries: false }}); "
                f"if (!ctx.get('attachments') || typeof ctx.get('attachments').readImageRequest !== 'function') throw new Error('WalnutLocalAttachments not mounted'); "
                f"const routingSkill = await ctx.skills.get('phone-app-routing'); "
                f"if (!routingSkill || !routingSkill.content.includes('phone_handoff')) throw new Error('Builtin skill phone-app-routing not loaded'); "
                f"const fdSkills = (await ctx.walnut.skills.listFor('frontdesk')).map((s) => s.name); "
                f"const wkSkills = (await ctx.walnut.skills.listFor('worker')).map((s) => s.name); "
                f"if (!fdSkills.includes('frontdesk-plain-explainer') || !fdSkills.includes('frontdesk-visual-explainer') || !fdSkills.includes('frontdesk-dispatch-judgement')) throw new Error('Builtin frontdesk skills not discovered: ' + fdSkills.join(',')); "
                f"if (fdSkills.includes('phone-app-routing') || wkSkills.some((n) => n.startsWith('frontdesk-')) || !wkSkills.includes('phone-app-routing')) throw new Error('Frontdesk/worker skill isolation broken'); "
                f"if (!ctx.walnut.rsi.coach || typeof ctx.walnut.rsi.proactiveFeedback !== 'function') throw new Error('RSI conversation coach not wired'); "
                f"await ctx.walnut.dispose(); "
                f"console.log('[bundle] Smoke boot + WalnutLocalAttachments + builtin skill phone-app-routing + frontdesk/worker skill isolation + RSI coach + dispose OK');",
            ],
            cwd=deploy_dir,
        )

        # Copy Mozilla CA bundle into runtime root
        shutil.copy2(cert_pem, deploy_dir / "cacert.pem")

        # Patch @deepseek-ai/node-addon-system/lib/flock.js for single-process Android:
        # Android runs Walnut inside one dedicated Node process (no native android-arm64 flock addon).
        flock_js = deploy_dir / "node_modules" / "@deepseek-ai" / "node-addon-system" / "lib" / "flock.js"
        if flock_js.exists():
            txt = flock_js.read_text(encoding="utf-8")
            marker = "export async function tryLockExclusive(fd) {"
            if marker in txt and "process.platform === 'android'" not in txt:
                txt = txt.replace(
                    marker,
                    marker + "\n    if (process.platform === 'android') return;",
                    1,
                )
                flock_js.write_text(txt, encoding="utf-8")
                print("[bundle] Patched @deepseek-ai/node-addon-system/lib/flock.js for android-arm64")

        # Patch @deepseek-ai/dsh-session-persistence-jsonl/lib/index.js for Android SELinux:
        # untrusted_app SELinux policy blocks hardlink(2) with EACCES; use atomic rename(2) instead.
        jsonl_js = deploy_dir / "node_modules" / "@deepseek-ai" / "dsh-session-persistence-jsonl" / "lib" / "index.js"
        if jsonl_js.exists():
            txt = jsonl_js.read_text(encoding="utf-8")
            imp = 'import { link, lstat, mkdir, mkdtemp, open, readFile, readdir, realpath, rm, stat, truncate } from "node:fs/promises";'
            if imp in txt:
                txt = txt.replace(
                    imp,
                    'import { link as _nodeLink, rename as _nodeRename, lstat, mkdir, mkdtemp, open, readFile, readdir, realpath, rm, stat, truncate } from "node:fs/promises";\n'
                    'const link = process.platform === "android" ? _nodeRename : _nodeLink;',
                    1,
                )
                txt = txt.replace(
                    "await internals.fs.link(staged, currentPath);",
                    'await (process.platform === "android" ? _nodeRename(staged, currentPath) : internals.fs.link(staged, currentPath));',
                )
                jsonl_js.write_text(txt, encoding="utf-8")
                print("[bundle] Patched @deepseek-ai/dsh-session-persistence-jsonl/lib/index.js (SELinux link->rename)")

        # Write deterministic zip (dereferencing any leftover symlinks safely without cycles)
        zip_path = ASSETS_DIR / "walnut-runtime.zip"
        host_home_bytes = Path.home().as_posix().encode("utf-8")
        check_host_home = len(host_home_bytes) > 1
        hasher = hashlib.sha256()
        visited_dir_inodes: set[tuple[int, int]] = set()
        with zipfile.ZipFile(zip_path, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=6) as zf:
            for root, dirs, files in os.walk(deploy_dir, followlinks=True):
                try:
                    st_root = os.stat(root)
                    visited_dir_inodes.add((st_root.st_dev, st_root.st_ino))
                except OSError:
                    continue
                kept_dirs = []
                for d in sorted(dirs):
                    if d in (".walnut-agent", ".bin", ".pnpm", "test", "tests", "__tests__"):
                        continue
                    dp = Path(root) / d
                    try:
                        st = os.stat(dp)
                    except OSError:
                        continue
                    if (st.st_dev, st.st_ino) in visited_dir_inodes:
                        continue
                    kept_dirs.append(d)
                dirs[:] = kept_dirs
                for fname in sorted(files):
                    if fname in (".modules.yaml", ".pnpm-debug.log", ".DS_Store") or fname.endswith((".db", ".db-wal", ".db-shm")):
                        continue
                    full = Path(root) / fname
                    if not full.is_file():
                        continue
                    rel = full.relative_to(deploy_dir).as_posix()
                    data = full.read_bytes()
                    if check_host_home and host_home_bytes in data:
                        raise RuntimeError(f"Host home path leaked in bundled asset: {rel}")
                    hasher.update(rel.encode("utf-8"))
                    hasher.update(data)
                    zf.writestr(rel, data)

        version_tag = hasher.hexdigest()[:16]
        (ASSETS_DIR / "walnut-runtime.version").write_text(version_tag + "\n", encoding="utf-8")
        zip_mb = zip_path.stat().st_size / (1024 * 1024)
        print(
            f"[bundle] assets/walnut-runtime.zip ready ({zip_mb:.2f} MB, "
            f"pruned {pruned_bytes / (1024 * 1024):.1f} MB, version={version_tag})"
        )


def main() -> None:
    cert_pem = prepare_android_node()
    package_runtime_zip(cert_pem)


if __name__ == "__main__":
    main()
