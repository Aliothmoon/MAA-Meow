"""Build the GitHub Release body: changelog, package guide, then the Mirror酱 link.

The guide lists the APKs that are actually about to be uploaded, by file name
and without download links; downloads go through the Assets list.
"""

from __future__ import annotations

import argparse
import re
import sys
from pathlib import Path

# mirrorchyan_release_note.yml 按这对标记剔除下载区块，改动需同步
BLOCK_START = "<!-- downloads:start -->"
BLOCK_END = "<!-- downloads:end -->"

MIRRORCHYAN_LINK = (
    "[已有 Mirror酱 CDK？前往 Mirror酱 高速下载]"
    "(https://mirrorchyan.com/zh/projects?rid=MAA&os=android&source=maagh-release)"
)

# 文件名 MaaMeow-<tag>-<label>.apk 里的 label，与 build-release.yml 的 matrix.label 一致；序即表格行序
PACKAGES = [
    ("universal", "通用版，手机、平板、模拟器都能装，不确定选哪个就下这个"),
    ("arm64-v8a", "手机 / 平板"),
    ("x64", "仅 x86_64 模拟器（Windows 上的蓝叠 / MuMu / 雷电等），手机无法安装"),
    (
        "z-arm64-v8a-emu-compat",
        "arm64 模拟器兼容包：Mac 上的蓝叠 Air、MuMu Pro Mac 等装通用版后启动任务即闪退时改用",
    ),
]
COMPAT_LABEL = "z-arm64-v8a-emu-compat"
COMPAT_NOTE = (
    "兼容包功能与 arm64-v8a 一致，只是关掉了 OpenCV 的 SVE2 指令分派。"
    "装了通用版闪退的模拟器用户请直接换这个包，不要再试通用版"
)


def collect(artifacts: Path, tag: str):
    """Return ({label: filename}, [unrecognized filenames])."""
    pattern = re.compile(rf"^MaaMeow-{re.escape(tag)}-(?P<label>.+)\.apk$")
    labels = {label for label, _ in PACKAGES}

    found: dict[str, str] = {}
    unknown: list[str] = []
    for path in sorted(artifacts.iterdir()):
        if not path.is_file():
            continue
        match = pattern.match(path.name)
        if match and match["label"] in labels:
            found[match["label"]] = path.name
        else:
            unknown.append(path.name)
    return found, unknown


def build_block(found: dict[str, str], unknown: list[str]) -> str:
    # 只列文件名不给直链，下载走页面底部 Assets
    lines = ["<details>", "<summary>下载哪个包？</summary>", ""]
    lines += ["| 安装包 | 适用设备 |", "| --- | --- |"]
    lines += [f"| `{name}` | {note} |" for label, note in PACKAGES if (name := found.get(label))]
    lines += [f"| `{name}` | 未登记的安装包 |" for name in unknown]
    if COMPAT_LABEL in found:
        lines += ["", COMPAT_NOTE]
    lines += ["", "</details>"]
    return "\n".join(lines)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--artifacts", type=Path, required=True, help="directory holding the release APKs")
    parser.add_argument("--tag", required=True, help="release tag, e.g. v0.22.0")
    parser.add_argument("--changelog", type=Path, required=True, help="changelog markdown file")
    parser.add_argument("--output", type=Path, required=True, help="release body file to write")
    args = parser.parse_args()

    found, unknown = collect(args.artifacts, args.tag)
    for name in unknown:
        # 不让未登记的产物卡住发版：照常列出并提醒补表
        print(f"::warning::{name} 不在下载区的安装包定义里，已标为未登记")
    if not found:
        print(f"::warning::{args.artifacts} 下没有可识别的安装包")

    block = build_block(found, unknown)
    changelog = args.changelog.read_text(encoding="utf-8").strip()

    # 标记内的下载表只给 GitHub 页面看；Mirror酱 链接在标记外，更新说明里保留
    body = f"{changelog}\n\n---\n\n{BLOCK_START}\n\n{block}\n\n{BLOCK_END}\n\n{MIRRORCHYAN_LINK}\n"
    args.output.write_text(body, encoding="utf-8", newline="\n")
    print(body)
    return 0


if __name__ == "__main__":
    sys.stdout.reconfigure(encoding="utf-8")
    sys.exit(main())
