#!/usr/bin/env python3
"""MaaCore 符号门禁

1. MaaCore 依赖链导入的 libc 文件函数必须被 worker 的 hook 覆盖：worker 把 /maa_vfs 下的只读文件交给 MaaCore 时给的是
   /dev/null 占位 fd，没 hook 的读类 fd 调用会读到 0 字节而不报错；没 hook 的路径类调用碰到 /maa_vfs 会直接 ENOENT。
   新版 MaaCore / MaaFramework 多导入一个这类符号就要补 hook。
2. jniLibs 里的库不能依赖 libandroid / libjnigraphics（setup_maa_core.py 部署时删掉），从它们导入的符号
   必须在 worker/asset_stubs.c 里有空实现，否则 dlopen 报 cannot locate symbol。

用法：python scripts/check_core_symbols.py [--abi arm64-v8a]（默认检查 jniLibs 下所有 ABI）
NDK 优先 ANDROID_HOME/ndk/<版本>（或 local.properties 的 sdk.dir），找不到再用 ANDROID_NDK_HOME
"""

import argparse
import fnmatch
import os
import platform
import re
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
JNILIBS = ROOT / "app" / "src" / "main" / "jniLibs"
HOOKS_SRC = ROOT / "app" / "src" / "main" / "native" / "worker" / "proxy" / "vfs_hooks.cpp"
STUBS_SRC = ROOT / "app" / "src" / "main" / "native" / "worker" / "asset_stubs.c"
STUB_EXPORTERS = [ROOT / "app" / "src" / "main" / "native" / "CMakeLists.txt",
                  ROOT / "app" / "src" / "nativeTest" / "CMakeLists.txt"]
NDK_VERSION = "29.0.14206865"

# 与 setup_maa_core.py 一致
DROPPED_NEEDED = {"libandroid.so", "libjnigraphics.so"}

# 与 vfs_hooks.cpp 的 IsTargetCaller 一致
TARGET_LIBS = ["libMaaCore.so", "libMaaUtils.so", "libonnxruntime.so", "libopencv_world4.so"]
OPTIONAL_LIBS = {"libonnxruntime.so"}
NDK_TRIPLES = {"arm64-v8a": "aarch64-linux-android", "x86_64": "x86_64-linux-android"}

PATH_SYMS = {
    "open", "open64", "__open_2", "openat", "openat64", "__openat_2", "creat", "creat64",
    "fopen", "fopen64", "freopen", "freopen64",
    "stat", "stat64", "lstat", "lstat64", "fstatat", "fstatat64", "statx", "__fxstatat",
    "access", "faccessat", "euidaccess", "realpath", "__realpath_chk", "readlink", "readlinkat",
    "opendir", "scandir", "scandirat", "nftw", "nftw64", "ftw", "glob",
    "mkdir", "mkdirat", "rmdir", "unlink", "unlinkat", "remove", "rename", "renameat", "renameat2",
    "truncate", "truncate64", "utimensat", "utimes", "lutimes", "utime", "futimesat",
    "chmod", "fchmodat", "chown", "lchown", "fchownat", "statvfs", "statvfs64", "statfs", "statfs64",
    "pathconf", "symlink", "symlinkat", "link", "linkat", "mknod", "mknodat", "mkfifo", "mkfifoat",
    "chdir", "getcwd", "chroot", "tmpfile", "mkstemp", "mkostemp", "mkdtemp",
}

# 对占位 fd 会"成功但内容不对"的调用
FD_READ_SYMS = {
    "read", "__read_chk", "pread", "pread64", "__pread_chk", "__pread64_chk", "readv", "preadv", "preadv64",
    "preadv2", "lseek", "lseek64", "llseek", "fstat", "fstat64", "mmap", "mmap64", "munmap",
    "fdopen", "fdopendir", "readdir", "readdir64", "readdir_r", "closedir", "rewinddir", "seekdir",
    "telldir", "dirfd", "dup", "dup2", "dup3", "fcntl", "close", "sendfile", "sendfile64",
    "copy_file_range", "splice", "tee", "getdents", "getdents64", "posix_fadvise", "readahead",
}

# 导入了但不需要 hook 的，各写明原因
ALLOWED = {
    "chdir": "只在 fork 出的子进程 exec 前调用（PlatformPosix.cpp），worker 不走这条",
    "getcwd": "cwd 从不在 /maa_vfs 下",
    "nftw": "onnxruntime 的 profiling 目录遍历，不碰 /maa_vfs",
    "nftw64": "同 nftw",
}


def sdk_dir() -> Path | None:
    for key in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        if os.environ.get(key):
            return Path(os.environ[key])
    props = ROOT / "local.properties"
    if props.exists():
        for line in props.read_text(encoding="utf-8").splitlines():
            if line.startswith("sdk.dir="):
                return Path(line.split("=", 1)[1].replace("\\:", ":").replace("\\\\", "\\"))
    return None


def find_ndk() -> Path:
    # 先找构建用的 r29：runner 的 ANDROID_NDK_HOME 指向默认 NDK，libc++_shared 不是打进包的那份
    sdk = sdk_dir()
    if sdk and (sdk / "ndk" / NDK_VERSION).is_dir():
        return sdk / "ndk" / NDK_VERSION
    if os.environ.get("ANDROID_NDK_HOME"):
        return Path(os.environ["ANDROID_NDK_HOME"])
    sys.exit(f"找不到 NDK {NDK_VERSION}：设置 ANDROID_NDK_HOME 或 ANDROID_HOME")


def host_tag() -> str:
    system = platform.system().lower()
    return {"windows": "windows-x86_64", "darwin": "darwin-x86_64"}.get(system, "linux-x86_64")


def ndk_prebuilt(ndk: Path) -> Path:
    return ndk / "toolchains" / "llvm" / "prebuilt" / host_tag()


def ndk_lib_dir(ndk: Path, abi: str) -> Path:
    return ndk_prebuilt(ndk) / "sysroot" / "usr" / "lib" / NDK_TRIPLES[abi]


def run_readelf(readelf: Path, so: Path, *flags: str) -> str:
    return subprocess.run([str(readelf), *flags, "-W", str(so)], capture_output=True, text=True, check=True).stdout


def dyn_symbols(readelf: Path, so: Path) -> list[tuple[str, str]]:
    syms = []
    for line in run_readelf(readelf, so, "--dyn-syms").splitlines():
        cols = line.split()
        if len(cols) >= 8 and cols[0].endswith(":") and cols[0][:-1].isdigit():
            syms.append((cols[6], cols[7].split("@")[0]))
    return syms


def undefined_symbols(readelf: Path, so: Path) -> set[str]:
    return {name for ndx, name in dyn_symbols(readelf, so) if ndx == "UND"}


def defined_symbols(readelf: Path, so: Path) -> set[str]:
    return {name for ndx, name in dyn_symbols(readelf, so) if ndx != "UND"}


def needed_libs(readelf: Path, so: Path) -> set[str]:
    if not so.is_file():
        return set()
    return set(re.findall(r"\(NEEDED\)\s+Shared library:\s+\[([^\]]+)\]", run_readelf(readelf, so, "-d")))


def verneed_files(readelf: Path, so: Path) -> set[str]:
    return set(re.findall(r"File:\s+(\S+)", run_readelf(readelf, so, "-V")))


def hooked_symbols() -> set[str]:
    return set(re.findall(r'H\("([^"]+)"', HOOKS_SRC.read_text(encoding="utf-8")))


def stubbed_symbols() -> set[str]:
    return set(re.findall(r"^STUB\s+[^(]*?\b(\w+)\s*\(", STUBS_SRC.read_text(encoding="utf-8"), re.M))


def ndk_stub_lib(ndk: Path, abi: str, name: str) -> Path:
    lib_dir = ndk_lib_dir(ndk, abi)
    apis = sorted((int(d.name) for d in lib_dir.iterdir() if d.name.isdigit() and (d / name).is_file()), reverse=True)
    if not apis:
        sys.exit(f"{lib_dir} 下找不到 {name}")
    return lib_dir / str(apis[0]) / name


def unexported_stubs(stubs: set[str]) -> list[str]:
    """没被某个 CMakeLists 的 --export-dynamic-symbol 覆盖的空实现，会被 --gc-sections 裁掉"""
    problems = []
    for cmake in STUB_EXPORTERS:
        patterns = re.findall(r"--export-dynamic-symbol=([^\"\s)]+)", cmake.read_text(encoding="utf-8"))
        missing = sorted(s for s in stubs if not any(fnmatch.fnmatchcase(s, p) for p in patterns))
        if missing:
            problems.append(f"{cmake.relative_to(ROOT)} 没导出：{', '.join(missing)}")
    return problems


def check_dropped_needed(readelf: Path, ndk: Path, abi: str, stubs: set[str]) -> bool:
    dropped_exports = set().union(*(defined_symbols(readelf, ndk_stub_lib(ndk, abi, n)) for n in sorted(DROPPED_NEEDED)))
    ok = True
    for so in sorted((JNILIBS / abi).glob("*.so")):
        still = sorted(needed_libs(readelf, so) & DROPPED_NEEDED)
        if still:
            ok = False
            print(f"[{abi}] {so.name} 仍依赖 {', '.join(still)}，重新运行 setup_maa_core.py")
        versioned = sorted(verneed_files(readelf, so) & DROPPED_NEEDED)
        if versioned:
            ok = False
            print(f"[{abi}] {so.name} 带 {', '.join(versioned)} 的版本依赖（DT_VERNEED），只删 DT_NEEDED 会 dlopen 失败，"
                  f"setup_maa_core.py 的 drop_needed 需要一并处理")
        missing = sorted((undefined_symbols(readelf, so) & dropped_exports) - stubs)
        if missing:
            ok = False
            print(f"[{abi}] {so.name} 导入了没有空实现的 {'/'.join(sorted(DROPPED_NEEDED))} 符号：{', '.join(missing)}，"
                  f"在 {STUBS_SRC.relative_to(ROOT)} 补")
    return ok


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--abi", choices=sorted(NDK_TRIPLES))
    args = ap.parse_args()

    ndk = find_ndk()
    exe = ".exe" if platform.system() == "Windows" else ""
    readelf = ndk_prebuilt(ndk) / "bin" / f"llvm-readelf{exe}"
    hooked = hooked_symbols()
    if not hooked:
        sys.exit(f"没从 {HOOKS_SRC} 解析到 hook 列表")
    stubs = stubbed_symbols()
    if not stubs:
        sys.exit(f"没从 {STUBS_SRC} 解析到空实现列表")
    export_problems = unexported_stubs(stubs)
    for problem in export_problems:
        print(problem)

    abis = [args.abi] if args.abi else [d.name for d in sorted(JNILIBS.iterdir()) if d.name in NDK_TRIPLES]
    if not abis:
        sys.exit(f"{JNILIBS} 下没有 ABI 目录，先运行 setup_maa_core.py")
    failed = bool(export_problems)
    unhooked = False
    for abi in abis:
        core_needed = set().union(*(needed_libs(readelf, JNILIBS / abi / name) for name in TARGET_LIBS))
        libs = [JNILIBS / abi / name for name in TARGET_LIBS]
        libs.append(ndk_lib_dir(ndk, abi) / "libc++_shared.so")
        for so in libs:
            if not so.is_file():
                if so.name in OPTIONAL_LIBS and so.name not in core_needed:
                    print(f"[{abi}] {so.name}: 未随当前 MaaCore 分发，跳过")
                    continue
                print(f"[{abi}] 缺少 {so.name}，先运行 setup_maa_core.py")
                failed = True
                continue
            und = undefined_symbols(readelf, so)
            relevant = und & (PATH_SYMS | FD_READ_SYMS)
            missing = sorted(s for s in relevant if s not in hooked and s not in ALLOWED)
            if missing:
                failed = unhooked = True
                kinds = ["路径" if s in PATH_SYMS else "fd" for s in missing]
                print(f"[{abi}] {so.name} 导入了未 hook 的文件函数："
                      + ", ".join(f"{s}({k})" for s, k in zip(missing, kinds)))
            else:
                print(f"[{abi}] {so.name}: {len(relevant)} 个文件函数均已覆盖")
        if not check_dropped_needed(readelf, ndk, abi, stubs):
            failed = True
    if unhooked:
        print("在 app/src/main/native/worker/proxy/vfs_hooks.cpp 补 hook，或在本脚本 ALLOWED 里写明不需要的原因")
    if failed:
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
