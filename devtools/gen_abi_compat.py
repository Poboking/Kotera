#!/usr/bin/env python3
"""生成 app 侧 mod-api ABI 兼容表（app/src/main/assets/mod-api-abi-compat.tsv）。

为什么要有生成器（ADR-013 二期 S3）：这张表原先手写，MOD_ENGINE_API_VERSION / ModApi.VERSION
一升就得人工补行 —— 13c821fc7 那次就漏了 v27/v28/v29，直到有人手补。表是**表**，不是判断力，
它的每一行都是「surface N 这层作者面由引擎 API vN 引进」的机械推论，没有人工裁量空间，所以整份
从活版本常量派生，人只维护 ModApi.kt 的 KDoc。

单一真源（本脚本不抄任何版本号）：
  himera-api/src/main/kotlin/com/kotera/port/modapi/ModApi.kt
    * object ModApi 的 const val VERSION: Int = N        => 表行上限（rows = 1..N）
    * 该对象 KDoc 里「（反引号）N（反引号）= ...」的版本表条目  => 每行的注释说明 + 行号区间锚

生成规则（确定性，逐字节可复现）：
  1. 行集合 = 1..VERSION，每行 N<TAB>N（恒等映射：surface N 由引擎 vN 引进）；
  2. 每行上一行注释 = "# vN = <KDoc 首段>（ModApi.kt:<起>-<止>）"，首段 = 条目正文空白折叠后逐字
     截取（<= LIMIT 字；超长在最近的句读处断开并补省略号）—— **逐字**而不是改写，理由同 AGENTS
     铁律 1（语义结论要带锚；这里带的是 ModApi.kt 的 KDoc 锚）；
  3. VERSION 有、KDoc 缺条目 => 报错退出（bump 了版本却没写说明 = 表会缺证据，不许静默）；
  4. KDoc 有条目、VERSION 没到 => 报错退出（写了下一版说明却忘了 bump VERSION，两处不一致）。

用法：
  python devtools/gen_abi_compat.py                 # 覆写资产（默认落到 app/src/main/assets/）
  python devtools/gen_abi_compat.py --check         # 只校验：与仓库内资产不一致 => exit 1 + 差异行
  python devtools/gen_abi_compat.py --root <repo>   # 显式给 kotera-android 仓库根（默认 = 本脚本上级）
  python devtools/gen_abi_compat.py --out <path>    # 写到别处（调试用）

出口码：0 = 一致/已写入；1 = 漂移或源不合法；2 = 用法/文件缺失。
"""

from __future__ import annotations

import argparse
import re
import sys
from pathlib import Path
from typing import Dict, List, NoReturn, Tuple

MOD_API_REL = Path("himera-api/src/main/kotlin/com/kotera/port/modapi/ModApi.kt")
ASSET_REL = Path("app/src/main/assets/mod-api-abi-compat.tsv")

TICK = chr(96)

VERSION_RE = re.compile(r"const\s+val\s+VERSION\s*:\s*Int\s*=\s*(\d+)")
ENTRY_RE = re.compile(r"^\s*\*\s+" + TICK + r"(\d+)" + TICK + r"\s*=\s*(.*)$")
KDOC_LINE_RE = re.compile(r"^\s*\*(.*)$")

SUMMARY_LIMIT = 160
ELLIPSIS = "…"
SENTENCE_ENDS = ("。", "；", "，")

HEADER = """\
# mod-api ABI 兼容表（ADR-013 D2 闸 2 的信息面）
#
# 本文件是**生成产物**，禁止手改 —— 生成器：devtools/gen_abi_compat.py
#   唯一真源 = himera-api/src/main/kotlin/com/kotera/port/modapi/ModApi.kt
#     · 行集合 = object ModApi 的 const val VERSION（1..VERSION，逐行恒等 surface<TAB>minEngineApi）
#     · 每行说明 = 该对象 KDoc 里「`N` = …」条目的首段（逐字截取）+ 条目行号区间
#   重新生成：./gradlew --configure-on-demand :app:genAbiCompatTsv
#   漂移闸：./gradlew --configure-on-demand :app:checkAbiCompatTsv（挂在 :app:check 上），
#           app/src/test/kotlin/com/kotera/port/android/ModCompatTableGeneratedTest.kt 逐字节复核
#           => 只 bump VERSION 不重新生成 = 必红。
#
# 用途：dex 装载判定面「闸 2」的输入 —— 主判据（compiledSurface <= engineApiVersion）放行之后，
# 本表再判一次「该 surface 是否由足够新的引擎提供」（ModDexGate.kt:122-139 的 verdict；拒载句
# COMPAT_REJECT_REASON_FORMAT 在 ModDexGate.kt:60）。闸 2 只能单向收紧：未登记 / 空表 / 有坏行 /
# 读失败一律视为「无需额外拒绝」，永不把已放行的包再放行一次（ADR-013 D2：表不是第二真源）。
#
# 真资产是恒等映射（surface N 自引擎 vN 起提供）⇒ 闸 2 与主判据同结论，生产上 no-op；只有出现
# 非恒等行（如合成表 5→99）才多拒。所以本表仍是生成产物而非人工判断面：改判定口径先改这里。
#
# 列格式：<surface><TAB><minEngineApi>，两句都是非负十进制整数；空行跳过；# 起始行是注释；
# 其余不合格式的行由 ModDexGate.loadCompatTable 丢弃并计入 malformedLineCount（ModDexGate.kt:125-143）。
#
# 登记口径 —— 恒等映射是构造性结论，不是人工判断：
# 版本表 KDoc 为每版写明「N = 在 v(N-1) 之上新增/变更的作者可见面」，即「surface N 这层作者面由
# 引擎 API vN 引进、从 vN 起可用」=> minEngineApi(surface N) = N。因此生成器直接写 N<TAB>N，
# 不引「surface N 在更早引擎可用」这类无证据的更小值。递增纪律见 ModApi.kt:27-33（只增不减；
# 只有作者可见面新增/变更才 +1，纯内部修复不 +1）。surface 0 不登记：ModApi.kt 没有 v0 的 KDoc
# 条目（无证据），且 compiled=0 永不满足 compiled > engine，该行永远查不到；pack-mod 允许
# --surface 0 见 tools/modgen/src/main/kotlin/com/kotera/port/modgen/PackModMeta.kt:105，那是
# 「取值从 0 起」的取值域定义，不是兼容信息。
#
# 读侧：app/src/main/kotlin/com/kotera/port/android/ModCompatTable.kt（缺资产 / 读失败 => 空表不抛），
# 注入点：ModCodeCarrierProvider 构造参数 abi（ModAbiReadout.compat，main thread 取一次）
#   -> ModDexLoader.load(compat = ...)。逐包不再读资产（ModCodeCarrierProvider.kt:149-155）。
#   查表分支见 ModCompatTable.lookup / SurfaceCompatLookup（信息面，读不到不炸、不改判定）。
#
# surface	minEngineApi
#
"""


def fail(message: str, code: int = 1) -> NoReturn:
    print("gen_abi_compat: " + message, file=sys.stderr)
    raise SystemExit(code)


def collapse(text: str) -> str:
    return " ".join(text.split())


def summarize(text: str) -> str:
    text = collapse(text)
    if len(text) <= SUMMARY_LIMIT:
        return text
    window = text[:SUMMARY_LIMIT]
    cut = max((window.rfind(mark) for mark in SENTENCE_ENDS), default=-1)
    if cut >= SUMMARY_LIMIT // 3:
        return window[: cut + 1] + ELLIPSIS
    return window.rstrip() + ELLIPSIS


def parse_mod_api(path: Path) -> Tuple[int, Dict[int, Tuple[int, int, str]]]:
    try:
        raw = path.read_text(encoding="utf-8-sig")
    except OSError as exc:
        fail("读不到 ModApi.kt：%s（%s）" % (path, exc), 2)
    lines = raw.replace("\r\n", "\n").replace("\r", "\n").split("\n")

    version = None
    entries: Dict[int, Tuple[int, int, str]] = {}
    current = None
    collected: List[str] = []
    start = 0

    def flush(end_line: int) -> None:
        nonlocal current, collected
        if current is None:
            return
        if current in entries:
            fail("ModApi.kt 版本表里 v%d 出现了两次（同一版本只许一条 KDoc 条目）" % current)
        text = collapse(" ".join(collected))
        if not text:
            fail("ModApi.kt 的 KDoc 条目 v%d 没有正文说明（生成器要靠它写注释）" % current)
        entries[current] = (start, end_line, text)
        current = None
        collected = []

    in_object_kdoc = False
    for index, line in enumerate(lines, start=1):
        if version is None:
            matched = VERSION_RE.search(line)
            if matched:
                version = int(matched.group(1))
                continue
        stripped = line.strip()
        if stripped.startswith("object ModApi"):
            in_object_kdoc = False
            flush(index - 1)
            continue
        if stripped.startswith("/**"):
            in_object_kdoc = True
        elif stripped.startswith("*/") or stripped.startswith("object "):
            in_object_kdoc = False
            flush(index - 1)
        if not in_object_kdoc:
            continue
        entry = ENTRY_RE.match(line)
        if entry:
            flush(index - 1)
            current = int(entry.group(1))
            start = index
            collected = [entry.group(2)]
            continue
        if current is None:
            continue
        if not stripped.startswith("*"):
            flush(index - 1)
            continue
        body = KDOC_LINE_RE.match(line)
        if body is None:
            flush(index - 1)
            continue
        text = body.group(1).strip()
        if not text:
            flush(index - 1)
            continue
        collected.append(text)
    flush(len(lines))

    if version is None:
        fail("ModApi.kt 里找不到 const val VERSION: Int = N：生成器不接受猜版本号（ADR-013 二期 S3 单源）")
    if version < 1:
        fail("ModApi.VERSION = %d 不合法：版本从 1 起" % version)

    missing = [n for n in range(1, version + 1) if n not in entries]
    if missing:
        fail(
            "ModApi.kt 版本表 KDoc 缺 v%s 条目（VERSION 已到 %d）：先补那条「N = …」说明再重新生成"
            % (", v".join(str(n) for n in missing), version)
        )
    beyond = sorted(n for n in entries if n > version)
    if beyond:
        fail(
            "ModApi.kt 版本表 KDoc 有超出 VERSION(%d) 的条目 v%s：两处不一致（要么 bump VERSION，要么删条目）"
            % (version, ", v".join(str(n) for n in beyond))
        )
    if 0 in entries:
        fail("ModApi.kt 版本表出现 v0 条目（surface 0 刻意不登记，见脚本头注）")
    return version, entries


def render(version: int, entries: Dict[int, Tuple[int, int, str]]) -> str:
    out = [HEADER]
    for surface in range(1, version + 1):
        start, end, text = entries[surface]
        out.append("# v%d = %s（ModApi.kt:%d-%d）\n" % (surface, summarize(text), start, end))
        out.append("%d\t%d\n" % (surface, surface))
    return "".join(out)


def first_difference(actual: str, expected: str) -> str:
    actual_lines = actual.split("\n")
    expected_lines = expected.split("\n")
    for index in range(max(len(actual_lines), len(expected_lines))):
        have = actual_lines[index] if index < len(actual_lines) else "<缺失>"
        want = expected_lines[index] if index < len(expected_lines) else "<多余>"
        if have != want:
            return "第 %d 行不一致：\n  盘上：%s\n  生成：%s" % (index + 1, have, want)
    return "内容一致但长度不同"


def main(argv: List[str]) -> int:
    # 输出统一走 UTF-8：Windows 控制台/管道缺省是 GBK，中文诊断被 Gradle Exec 或测试的
    # UTF-8 reader 读走会变乱码（甚至让捕获端解码报错），定位漂移行时反而看不出问题。
    for stream in (sys.stdout, sys.stderr):
        reconfigure = getattr(stream, "reconfigure", None)
        if reconfigure is not None:
            reconfigure(encoding="utf-8", errors="replace")
    parser = argparse.ArgumentParser(description="生成/校验 mod-api ABI 兼容表")
    parser.add_argument("--root", default=None, help="kotera-android 仓库根（默认 = 本脚本上级目录）")
    parser.add_argument("--out", default=None, help="输出路径（默认 = <root>/app/src/main/assets/<资产名>）")
    parser.add_argument("--check", action="store_true", help="只校验，不写盘；漂移 => exit 1")
    args = parser.parse_args(argv)

    script_root = Path(__file__).resolve().parent.parent
    root = Path(args.root).resolve() if args.root else script_root
    mod_api = root / MOD_API_REL
    out_path = Path(args.out).resolve() if args.out else root / ASSET_REL

    version, entries = parse_mod_api(mod_api)
    rendered = render(version, entries)

    if args.check:
        if not out_path.is_file():
            fail("资产不存在：%s（先跑 :app:genAbiCompatTsv 生成）" % out_path)
        actual = out_path.read_text(encoding="utf-8")
        if actual == rendered:
            print("gen_abi_compat: OK（v1..v%d，与 %s 逐字节一致）" % (version, out_path.name))
            return 0
        fail(
            "ABI 兼容表落后于 ModApi.VERSION=%d：%s\n%s\n重新生成：./gradlew --configure-on-demand :app:genAbiCompatTsv"
            % (version, out_path, first_difference(actual, rendered))
        )

    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text(rendered, encoding="utf-8", newline="\n")
    print("gen_abi_compat: 已写入 %s（v1..v%d，%d 行表行）" % (out_path, version, version))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
