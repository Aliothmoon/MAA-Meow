#!/usr/bin/env python3
"""编译 app/src/nativeTest 下的原生单测并推到真机运行

用法：python scripts/native_tests.py [-s SERIAL] [--abi arm64-v8a] [--filter NAME]
      python scripts/native_tests.py -s SERIAL --smoke [--package com.aliothmoon.maameow.dev] [--apk PATH]
设备选择同 adb：-s 优先，其次 ANDROID_SERIAL
--smoke 用已装好的 App（--apk 须与之同一构建）拉起 worker 走一遍协议，含符号绑定与崩溃重抛检查
"""

import argparse
import os
import re
import shutil
import subprocess
import struct
import sys
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
TEST_DIR = ROOT / "app" / "src" / "nativeTest"
BUILD_ROOT = ROOT / "app" / "build" / "nativeTest"
NDK_VERSION = "29.0.14206865"
CMAKE_VERSION = "3.22.1"
MIN_SDK = 28
REMOTE_DIR = "/data/local/tmp/maameow_native_tests"
SMOKE = "worker_smoke"
BASE_PACK = "assets/maa_base.pak"


def sdk_dir() -> Path:
    env = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    props = ROOT / "local.properties"
    if props.exists():
        for line in props.read_text(encoding="utf-8").splitlines():
            if line.startswith("sdk.dir="):
                raw = line.split("=", 1)[1].replace("\\:", ":").replace("\\\\", "\\")
                return Path(raw)
    if env:
        return Path(env)
    sys.exit("找不到 Android SDK：设置 local.properties 的 sdk.dir 或 ANDROID_HOME")


def run(cmd, **kw):
    print("$", " ".join(str(c) for c in cmd), flush=True)
    return subprocess.run([str(c) for c in cmd], **kw)


def build(abi: str) -> Path:
    sdk = sdk_dir()
    ndk = sdk / "ndk" / NDK_VERSION
    cmake_bin = sdk / "cmake" / CMAKE_VERSION / "bin"
    exe = ".exe" if os.name == "nt" else ""
    build_dir = BUILD_ROOT / abi
    configure = [
        cmake_bin / f"cmake{exe}",
        "-S", TEST_DIR,
        "-B", build_dir,
        "-G", "Ninja",
        f"-DCMAKE_MAKE_PROGRAM={cmake_bin / f'ninja{exe}'}",
        f"-DCMAKE_TOOLCHAIN_FILE={ndk / 'build' / 'cmake' / 'android.toolchain.cmake'}",
        f"-DANDROID_ABI={abi}",
        f"-DANDROID_PLATFORM=android-{MIN_SDK}",
        "-DANDROID_STL=c++_static",
        "-DCMAKE_BUILD_TYPE=Debug",
    ]
    if run(configure).returncode != 0:
        sys.exit("cmake 配置失败")
    if run([cmake_bin / f"cmake{exe}", "--build", build_dir]).returncode != 0:
        sys.exit("编译失败")
    return build_dir


def test_binaries(build_dir: Path):
    text = (TEST_DIR / "CMakeLists.txt").read_text(encoding="utf-8")
    names = re.findall(r"add_executable\(\s*(\w+)", text)
    return [build_dir / n for n in names]


def pack_range(apk: Path):
    """maa_base.pak 在 APK 内的数据偏移与长度（必须是 stored）"""
    with zipfile.ZipFile(apk) as z:
        info = z.getinfo(BASE_PACK)
    if info.compress_type != zipfile.ZIP_STORED:
        sys.exit(f"{BASE_PACK} 不是 stored")
    with open(apk, "rb") as f:
        f.seek(info.header_offset)
        header = f.read(30)
    name_len, extra_len = struct.unpack("<HH", header[26:30])
    return info.header_offset + 30 + name_len + extra_len, info.file_size


def smoke(base, binary: Path, package: str, apk: Path):
    out = subprocess.run(base + ["shell", "pm", "path", package], capture_output=True, text=True).stdout
    paths = [l.split(":", 1)[1].strip() for l in out.splitlines() if l.endswith("base.apk")]
    if not paths:
        sys.exit(f"{package} 未安装")
    device_apk = paths[0]
    abi_dir = "arm64" if "arm64" in str(binary.parent) else "x86_64"
    lib_dir = device_apk.rsplit("/", 1)[0] + f"/lib/{abi_dir}"
    off, length = pack_range(apk)
    remote = f"{REMOTE_DIR}/{binary.name}"
    run(base + ["push", binary, remote], check=True, stdout=subprocess.DEVNULL)
    work = f"{REMOTE_DIR}/smoke_work"
    failed = []
    cmds = {
        "binding": f"LD_LIBRARY_PATH={lib_dir} {remote} binding {lib_dir}",
        "host": f"{remote} host {lib_dir}",
        "run": f"rm -rf {work} && {remote} run {lib_dir} {device_apk} {off} {length} {work}",
        "crash": f"rm -rf {work} && {remote} crash {lib_dir} {device_apk} {off} {length} {work}",
    }
    for name, cmd in cmds.items():
        print(f"--- {name}", flush=True)
        if run(base + ["shell", f"chmod 755 {remote} && {cmd}"]).returncode != 0:
            failed.append(name)
    return failed


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("-s", "--serial", default=os.environ.get("ANDROID_SERIAL"))
    ap.add_argument("--abi", default="arm64-v8a")
    ap.add_argument("--filter", help="只跑名字包含该子串的测试可执行文件")
    ap.add_argument("--build-only", action="store_true")
    ap.add_argument("--smoke", action="store_true")
    ap.add_argument("--package", default="com.aliothmoon.maameow.dev")
    ap.add_argument("--apk", type=Path, default=ROOT / "app/build/outputs/apk/debug/app-debug.apk")
    args = ap.parse_args()

    build_dir = build(args.abi)
    bins = [b for b in test_binaries(build_dir)
            if b.name != SMOKE and (not args.filter or args.filter in b.name)]
    if args.build_only:
        return
    adb = shutil.which("adb") or str(sdk_dir() / "platform-tools" / "adb")
    base = [adb] + (["-s", args.serial] if args.serial else [])
    run(base + ["shell", "mkdir", "-p", REMOTE_DIR], check=True)

    if args.smoke:
        failed = smoke(base, build_dir / SMOKE, args.package, args.apk)
        if failed:
            sys.exit(f"失败：{', '.join(failed)}")
        print("冒烟通过")
        return

    failed = []
    for b in bins:
        remote = f"{REMOTE_DIR}/{b.name}"
        run(base + ["push", b, remote], check=True, stdout=subprocess.DEVNULL)
        rc = run(base + ["shell", f"chmod 755 {remote} && {remote}"]).returncode
        if rc != 0:
            failed.append(b.name)
    if failed:
        sys.exit(f"失败：{', '.join(failed)}")
    print("全部通过")


if __name__ == "__main__":
    main()
