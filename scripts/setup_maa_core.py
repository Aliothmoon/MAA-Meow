#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
MAA Core Download & Deploy Script
Download prebuilt MAA Core artifacts from GitHub Release,
deploy resources to app/maa-resources (packed into maa_base.pak at build time) and shared libraries to jniLibs.

usage:
    python scripts/setup_maa_core.py                    # download latest release and deploy
    python scripts/setup_maa_core.py --tag v6.3.0       # download specific tag
    python scripts/setup_maa_core.py --skip-download     # deploy from cache only
    python scripts/setup_maa_core.py --maafw-tag v5.13.0-beta.5  # override the MaaFramework control unit (default: DEFAULT_MAAFW_TAG)
    python scripts/setup_maa_core.py --maafw-tag ""              # keep the control unit bundled by MAA

Note: target directories (app/maa-resources and jniLibs/<abi>/<MAA *.so>)
are always cleaned before deploy to avoid stale files from previous versions.
"""

import argparse
import io
import json
import os
import re
import shutil
import struct
import sys
import tarfile
import urllib.request
import urllib.error
import zipfile
from pathlib import Path

# Fix Windows console encoding
if sys.platform == "win32":
    sys.stdout = io.TextIOWrapper(sys.stdout.buffer, encoding="utf-8", errors="replace")
    sys.stderr = io.TextIOWrapper(sys.stderr.buffer, encoding="utf-8", errors="replace")

# ── Config ──────────────────────────────────────────────
DEFAULT_GITHUB_REPO = "MaaAssistantArknights/MaaAssistantArknights"
API_BASE = f"https://api.github.com/repos/{DEFAULT_GITHUB_REPO}"

# ABI mapping: release asset keyword -> jniLibs subdirectory
ABI_MAP = {
    "android-arm64": "arm64-v8a",
    "android-x64": "x86_64",
}

# Excluded from jniLibs copy.
# - libc++_shared.so: provided by the NDK toolchain, never ship MAA's copy.
# - libfastdeploy_ppocr.so: desktop OCR backend; Android uses OcrPackNcnn driven
#   by the prebuilt ncnn weights shipped in the tarball, so this ~tens-of-MB
#   so is dead weight in the APK.
EXCLUDE_SO = {"libc++_shared.so", "libfastdeploy_ppocr.so"}

# Ignored file extensions
IGNORE_EXTENSIONS = {".h"}

# Android OCR 只用 ncnn，tarball 自 v6.21.0-beta.3 起自带，v6.21.4 起不再带 det/rec onnx
OCR_ONNX_RE = re.compile(r"(^|/)(det|rec)/inference\.onnx$")

# 桌面端专用：arps/ 是 AdbController 推给实体机的截图端（v6.23.4 起），ocr_compat/ 是 WPF 的 OCR 自检图（v6.24.0 起）
DESKTOP_ONLY_RESOURCE_DIRS = {"arps", "ocr_compat"}

# MAA CI bundles libMaaAndroidNativeControlUnit.so from MaaFramework's *latest stable*
# release, which can lag features the app relies on (e.g. multi-touch landed in
# v5.13.0-beta.3). --maafw-tag swaps in the control unit from a chosen MaaFramework tag.
MAAFW_REPO = "MaaXYZ/MaaFramework"
MAAFW_CONTROL_UNIT_SO = "libMaaAndroidNativeControlUnit.so"
MAAFW_ASSET_ARCH = {"arm64-v8a": "aarch64", "x86_64": "x86_64"}
# v5.16+ 控制单元的 ControlUnitAPI RTTI 改由 MaaFramework 自带的 libMaaUtils 提供，MAA 包里的没有，dlopen 失败
DEFAULT_MAAFW_TAG = "v5.15.0"

# 经 libharfbuzz_ng 拉进 libicu.so，部分 ROM 不给 /data 下的可执行文件链 i18n APEX，worker dlopen 失败
# 导入的符号由 worker/asset_stubs.c 补上；与 check_core_symbols.py 一致
DROPPED_NEEDED = {"libandroid.so", "libjnigraphics.so"}

# Target paths (relative to project root)
RESOURCE_INPUT_DIR = "app/maa-resources"
JNILIBS_DIR = "app/src/main/jniLibs"
CACHE_DIR = ".maa-cache"
VERSION_FILE = ".maaversion"

# Echo extraction progress every N files; ~9000 files per tarball takes tens of
# seconds and a silent run is indistinguishable from a hang
EXTRACT_PROGRESS_STEP = 500

# Extract version from tarball name, e.g. MAAComponent-v6.12.0-beta.2-android-arm64.tar.gz
TARBALL_VERSION_RE = re.compile(r"-(v\d+\.\d+\.\d+(?:-[A-Za-z0-9.]+)?)-android-")


def get_project_root() -> Path:
    return Path(__file__).resolve().parent.parent


def fetch_json(url: str) -> dict:
    def _do_request(with_auth: bool) -> dict:
        req = urllib.request.Request(url)
        req.add_header("Accept", "application/vnd.github.v3+json")
        req.add_header("User-Agent", "MaaMeow-Setup")
        if with_auth:
            req.add_header("Authorization", f"token {token}")
        with urllib.request.urlopen(req, timeout=30) as resp:
            return json.loads(resp.read().decode("utf-8"))

    token = os.environ.get("GITHUB_TOKEN")
    if not token:
        return _do_request(with_auth=False)
    try:
        return _do_request(with_auth=True)
    except urllib.error.HTTPError as e:
        # GITHUB_TOKEN is scoped to the current repo and may be rejected (401)
        # when accessing a different public repository. Retry without auth.
        if e.code == 401:
            print(f"[WARN] Auth failed ({e.code}), retrying without token...")
            return _do_request(with_auth=False)
        raise


def download_file(url: str, dest: Path):
    print(f"  [DOWNLOAD] {dest.name}")
    token = os.environ.get("GITHUB_TOKEN")

    def _make_req(with_auth: bool):
        r = urllib.request.Request(url)
        r.add_header("Accept", "application/octet-stream")
        r.add_header("User-Agent", "MaaMeow-Setup")
        if with_auth and token:
            r.add_header("Authorization", f"token {token}")
        return r

    dest.parent.mkdir(parents=True, exist_ok=True)
    try:
        req = _make_req(with_auth=bool(token))
        resp_ctx = urllib.request.urlopen(req, timeout=600)
    except urllib.error.HTTPError as e:
        if e.code == 401 and token:
            print(f"[WARN] Auth failed ({e.code}), retrying without token...")
            req = _make_req(with_auth=False)
            resp_ctx = urllib.request.urlopen(req, timeout=600)
        else:
            raise
    # 先写 .part，校验完整再改名，中断或截断都不会留下冒充完整文件的缓存
    part = dest.with_name(dest.name + ".part")
    with resp_ctx as resp:
        total = int(resp.headers.get("Content-Length", 0))
        downloaded = 0
        with open(part, "wb") as f:
            while True:
                chunk = resp.read(1024 * 1024)  # 1MB chunks
                if not chunk:
                    break
                f.write(chunk)
                downloaded += len(chunk)
                if total > 0:
                    pct = downloaded * 100 // total
                    mb = downloaded / (1024 * 1024)
                    total_mb = total / (1024 * 1024)
                    print(f"\r    {mb:.1f}/{total_mb:.1f} MB ({pct}%)", end="", flush=True)
        print()
    if total > 0 and downloaded != total:
        part.unlink()
        print(f"[ERROR] {dest.name} truncated: {downloaded}/{total} bytes, rerun to retry")
        sys.exit(1)
    part.replace(dest)


def get_release_assets(tag: str = None, repo: str = None) -> list:
    base = f"https://api.github.com/repos/{repo}" if repo else API_BASE
    if tag:
        url = f"{base}/releases/tags/{tag}"
    else:
        url = f"{base}/releases/latest"
    print(f"[FETCH] Fetching release info: {url}")
    try:
        data = fetch_json(url)
    except urllib.error.HTTPError as e:
        print(f"[ERROR] Request failed: {e.code} {e.reason}")
        sys.exit(1)
    tag_name = data.get("tag_name", "unknown")
    print(f"  Tag: {tag_name}")
    return tag_name, data.get("assets", [])


def find_android_assets(assets: list) -> dict:
    """Find android-arm64 and android-x64 tar.gz assets."""
    result = {}
    for asset in assets:
        name = asset["name"]
        if not name.endswith(".tar.gz"):
            continue
        for keyword, abi in ABI_MAP.items():
            if keyword in name:
                result[abi] = {
                    "name": name,
                    "url": asset["browser_download_url"],
                    "size": asset["size"],
                }
    return result


def extract_and_deploy(tarball: Path, abi: str, project_root: Path):
    assets_dir = project_root / RESOURCE_INPUT_DIR
    jnilib_dir = project_root / JNILIBS_DIR / abi

    if jnilib_dir.exists():
        # jniLibs only holds MAA's prebuilt .so files (JNA's libjnidispatch.so is no longer used)
        for f in jnilib_dir.iterdir():
            if f.suffix == ".so":
                f.unlink()
                print(f"    [DELETE] {abi}/{f.name}")

    jnilib_dir.mkdir(parents=True, exist_ok=True)

    stats = {"resource": 0, "so": 0, "skipped": 0}

    print(f"  [EXTRACT] {tarball.name} -> {abi}")
    seen = 0
    # Iterate lazily instead of getmembers(): that pre-scans the whole archive
    # before writing a single file, which looks like a hang on a 180MB tarball
    with tarfile.open(tarball, "r:gz") as tar:
        for member in tar:
            if not member.isfile():
                continue

            seen += 1
            if seen % EXTRACT_PROGRESS_STEP == 0:
                print(f"\r    extracting... {seen} files", end="", flush=True)

            name = Path(member.name).name
            parts = Path(member.name).parts

            # Skip header files
            if Path(name).suffix in IGNORE_EXTENSIONS:
                stats["skipped"] += 1
                continue

            # resource dir -> assets
            if "resource" in parts:
                res_idx = list(parts).index("resource")
                rel_parts = parts[res_idx + 1:]
                if not rel_parts:
                    continue
                if rel_parts[0] in DESKTOP_ONLY_RESOURCE_DIRS or OCR_ONNX_RE.search("/".join(rel_parts)):
                    stats["skipped"] += 1
                    continue
                dest = assets_dir / Path(*rel_parts)
                dest.parent.mkdir(parents=True, exist_ok=True)
                with tar.extractfile(member) as src:
                    dest.write_bytes(src.read())
                stats["resource"] += 1
                continue

            # .so files -> jniLibs
            if name.endswith(".so"):
                if name in EXCLUDE_SO:
                    stats["skipped"] += 1
                    continue
                dest = jnilib_dir / name
                with tar.extractfile(member) as src:
                    dest.write_bytes(src.read())
                stats["so"] += 1
                continue

            stats["skipped"] += 1

    if seen >= EXTRACT_PROGRESS_STEP:
        print()
    print(f"    resource: {stats['resource']} files, so: {stats['so']} files, skipped: {stats['skipped']}")
    return stats


def override_maafw_control_unit(tag: str, target_abis: list, cache_dir: Path, project_root: Path,
                                skip_download: bool):
    print(f"\n[MAAFW] Overriding {MAAFW_CONTROL_UNIT_SO} with MaaFramework {tag}...")
    # Same cache rule as the MAA tarballs: reuse only when the size matches the release asset
    assets = {}
    if not skip_download:
        _, release_assets = get_release_assets(tag, repo=MAAFW_REPO)
        assets = {a["name"]: a for a in release_assets}
    for abi in target_abis:
        name = f"MAA-android-{MAAFW_ASSET_ARCH[abi]}-{tag}.zip"
        archive = cache_dir / name
        info = assets.get(name)
        if not skip_download and info is None:
            print(f"[ERROR] {name} not found in {MAAFW_REPO} release {tag}")
            sys.exit(1)
        if archive.exists() and (info is None or archive.stat().st_size == info["size"]):
            print(f"  [CACHE] {name} already exists, skipping download")
        elif skip_download:
            print(f"[ERROR] {name} not in cache and --skip-download given")
            sys.exit(1)
        else:
            download_file(info["browser_download_url"], archive)
        with zipfile.ZipFile(archive) as zf:
            data = zf.read(f"bin/{MAAFW_CONTROL_UNIT_SO}")
        dest = project_root / JNILIBS_DIR / abi / MAAFW_CONTROL_UNIT_SO
        dest.parent.mkdir(parents=True, exist_ok=True)
        dest.write_bytes(data)
        print(f"  [OVERRIDE] {abi}/{MAAFW_CONTROL_UNIT_SO} <- {name} ({len(data) / (1024 * 1024):.1f} MB)")


def drop_needed(so: Path) -> list:
    """删掉 ELF64 LE 动态段里指向 DROPPED_NEEDED 的 DT_NEEDED，后面的条目前移、末尾补 DT_NULL；返回删掉的库名"""
    PT_LOAD, PT_DYNAMIC = 1, 2
    DT_NULL, DT_NEEDED, DT_STRTAB = 0, 1, 5
    DYN_ENTRY_SIZE = 16

    data = bytearray(so.read_bytes())
    if data[:4] != b"\x7fELF" or data[4] != 2 or data[5] != 1:
        return []
    phoff, = struct.unpack_from("<Q", data, 0x20)
    phentsize, phnum = struct.unpack_from("<HH", data, 0x36)
    loads, dynamic = [], None
    for i in range(phnum):
        p_type, _, p_offset, p_vaddr, _, p_filesz, _, _ = struct.unpack_from("<IIQQQQQQ", data, phoff + i * phentsize)
        if p_type == PT_LOAD:
            loads.append((p_vaddr, p_offset, p_filesz))
        elif p_type == PT_DYNAMIC:
            dynamic = (p_offset, p_filesz // DYN_ENTRY_SIZE)
    if dynamic is None:
        return []

    dyn_off, slots = dynamic
    entries = []
    for i in range(slots):
        tag, val = struct.unpack_from("<qQ", data, dyn_off + i * DYN_ENTRY_SIZE)
        if tag == DT_NULL:
            break
        entries.append((tag, val))
    strtab_va = next((val for tag, val in entries if tag == DT_STRTAB), None)
    if strtab_va is None:
        return []
    strtab = next((off + strtab_va - va for va, off, size in loads if va <= strtab_va < va + size), None)
    if strtab is None:
        return []

    def name(offset):
        start = strtab + offset
        return data[start:data.index(0, start)].decode()

    dropped, kept = [], []
    for tag, val in entries:
        lib = name(val) if tag == DT_NEEDED else None
        if lib in DROPPED_NEEDED:
            dropped.append(lib)
        else:
            kept.append((tag, val))
    if not dropped:
        return []
    for i in range(slots):
        tag, val = kept[i] if i < len(kept) else (DT_NULL, 0)
        struct.pack_into("<qQ", data, dyn_off + i * DYN_ENTRY_SIZE, tag, val)
    so.write_bytes(data)
    return dropped


def drop_worker_needed(target_abis: list, project_root: Path):
    for abi in target_abis:
        jnilib_dir = project_root / JNILIBS_DIR / abi
        if not jnilib_dir.exists():
            continue
        for so in sorted(jnilib_dir.glob("*.so")):
            dropped = drop_needed(so)
            if dropped:
                print(f"  [PATCH] {abi}/{so.name}: drop DT_NEEDED {', '.join(dropped)}")


def _version_sort_key(version: str):
    """Order tags like v6.17.0-beta.9 < v6.17.0-beta.10 < v6.17.0."""
    m = re.match(r"v(\d+)\.(\d+)\.(\d+)(?:-(.+))?$", version)
    if not m:
        return ((0, 0, 0), 0, ())
    core = tuple(int(x) for x in m.group(1, 2, 3))
    pre = m.group(4)
    if not pre:
        return (core, 1, ())
    parts = tuple((0, int(p), "") if p.isdigit() else (1, 0, p)
                  for p in re.split(r"[.-]", pre))
    return (core, 0, parts)


def select_deploy_tarballs(cache_dir: Path, target_abis: list, wanted_version: str = None):
    """Pick the cached tarballs of exactly one version.

    The cache accumulates every version ever fetched. Deploying more than one
    resurrects files that upstream has since moved, renamed or deleted -- the
    newest extraction overwrites shared paths but never removes the extras, and
    MaaCore rejects the whole resource dir when a template basename shows up in
    two directories.
    """
    by_version = {}
    for tarball in sorted(cache_dir.glob("*.tar.gz")):
        m = TARBALL_VERSION_RE.search(tarball.name)
        if not m:
            continue
        for keyword, abi in ABI_MAP.items():
            if keyword in tarball.name and abi in target_abis:
                by_version.setdefault(m.group(1), []).append((tarball, abi))

    if not by_version:
        return None, []

    if wanted_version and wanted_version in by_version:
        version = wanted_version
    elif wanted_version:
        print(f"[ERROR] No cached tarball for {wanted_version}; run without --skip-download")
        sys.exit(1)
    else:
        version = max(by_version, key=_version_sort_key)
        print(f"  [CACHE] No tag given, using newest cached version: {version}")

    skipped = sum(len(v) for k, v in by_version.items() if k != version)
    if skipped:
        print(f"  [SKIP] Ignoring {skipped} cached tarball(s) from other versions")
    return version, by_version[version]


def verify_ocr_models(resource_dir: Path):
    model_dirs = [d for d in resource_dir.rglob("*")
                  if d.is_dir() and d.name in ("det", "rec") and d.parent.name.startswith("Paddle")]
    missing = []
    for d in model_dirs:
        required = [f"{d.name}.ncnn.param", f"{d.name}.ncnn.bin"]
        if d.name == "rec":
            required.append("keys.txt")
        missing += [d / f for f in required if not (d / f).is_file()]
    if not model_dirs or missing:
        for p in missing:
            print(f"  [MISSING] {p.relative_to(resource_dir).as_posix()}")
        print("[ERROR] OCR ncnn models missing; MAA Core tarballs ship them since v6.21.0-beta.3")
        sys.exit(1)
    print(f"  [OCR] {len(model_dirs)} ncnn model dirs ok")


def write_version_file(version: str, project_root: Path):
    version_file = project_root / VERSION_FILE
    version_file.write_text(version + "\n", encoding="utf-8")
    print(f"  [VERSION] {VERSION_FILE}: {version}")


def main():
    parser = argparse.ArgumentParser(description="Download and deploy prebuilt MAA Core artifacts")
    parser.add_argument("--repo", "-r", default=DEFAULT_GITHUB_REPO,
                        help=f"GitHub repository (owner/repo, default: {DEFAULT_GITHUB_REPO})")
    parser.add_argument("--tag", "-t", help="Specify release tag (default: latest)")
    parser.add_argument("--clean", "-c", action="store_true",
                        help="Deprecated: target dirs are always cleaned before deploy (kept for compatibility)")
    parser.add_argument("--skip-download", "-s", action="store_true", help="Skip download, use cache")
    parser.add_argument("--abi", choices=["arm64-v8a", "x86_64", "all"], default="all",
                        help="Process only specified ABI (default: all)")
    parser.add_argument("--maafw-tag", default=DEFAULT_MAAFW_TAG,
                        help=f"Replace {MAAFW_CONTROL_UNIT_SO} with the one from this MaaFramework "
                             f"release tag (default: {DEFAULT_MAAFW_TAG}); pass '' to keep MAA's bundled copy")
    args = parser.parse_args()

    global API_BASE
    API_BASE = f"https://api.github.com/repos/{args.repo}"

    project_root = get_project_root()
    cache_dir = project_root / CACHE_DIR

    print("=" * 55)
    print("==> MAA Core Download & Deploy")
    print("=" * 55)

    target_abis = list(ABI_MAP.values()) if args.abi == "all" else [args.abi]
    tag_name = args.tag if args.tag and args.tag != "latest" else None

    if not args.skip_download:
        tag_name, assets = get_release_assets(args.tag)
        android_assets = find_android_assets(assets)

        if not android_assets:
            print("[ERROR] No Android artifacts found. Check if the release contains android-arm64/android-x64 tar.gz files.")
            sys.exit(1)

        print(f"\n[INFO] Found {len(android_assets)} Android artifact(s):")
        for abi, info in android_assets.items():
            size_mb = info["size"] / (1024 * 1024)
            print(f"  {abi}: {info['name']} ({size_mb:.1f} MB)")

        # Download
        print(f"\n[DOWNLOAD] Downloading to cache: {cache_dir}")
        for abi, info in android_assets.items():
            if abi not in target_abis:
                continue
            dest = cache_dir / info["name"]
            if dest.exists() and dest.stat().st_size == info["size"]:
                print(f"  [CACHE] {info['name']} already exists, skipping download")
            else:
                download_file(info["url"], dest)
    else:
        print("[SKIP] Skipping download, using cache")

    # Deploy
    print(f"\n[DEPLOY] Deploying artifacts...")
    deployed_version, tarballs = select_deploy_tarballs(cache_dir, target_abis, tag_name)

    if not tarballs:
        print("[ERROR] No tar.gz files found in cache. Run without --skip-download first.")
        sys.exit(1)

    # 下载和选包都成功后才清旧资源，失败时保留上一次的完整部署
    assets_dir = project_root / RESOURCE_INPUT_DIR
    if assets_dir.exists():
        print(f"[DELETE] Cleaning resource dir: {assets_dir}")
        shutil.rmtree(assets_dir)

    for tarball, abi in tarballs:
        extract_and_deploy(tarball, abi, project_root)

    verify_ocr_models(assets_dir)

    if args.maafw_tag:
        override_maafw_control_unit(args.maafw_tag, target_abis, cache_dir, project_root,
                                    args.skip_download)

    drop_worker_needed(target_abis, project_root)

    # Record deployed MAA Core version for the Gradle build (BuildConfig.MAA_CORE_VERSION)
    if deployed_version:
        write_version_file(deployed_version, project_root)
    else:
        print(f"[WARN] Could not parse version from tarball name, {VERSION_FILE} not updated")

    # Summary
    print("\n" + "=" * 55)
    print("[DONE] Deploy complete!")
    print("=" * 55)
    for abi in target_abis:
        jnilib_dir = project_root / JNILIBS_DIR / abi
        if jnilib_dir.exists():
            so_files = [f.name for f in jnilib_dir.iterdir() if f.suffix == ".so"]
            print(f"  {abi}/: {', '.join(sorted(so_files))}")
    assets_dir = project_root / RESOURCE_INPUT_DIR
    if assets_dir.exists():
        file_count = sum(1 for f in assets_dir.rglob("*") if f.is_file())
        total_size = sum(f.stat().st_size for f in assets_dir.rglob("*") if f.is_file())
        print(f"  resource: {file_count} files, {total_size / (1024 * 1024):.1f} MB")


if __name__ == "__main__":
    main()
