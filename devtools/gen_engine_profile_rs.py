#!/usr/bin/env python3
"""把已提交的 `EngineProfileData.kt` 生成物投影成 Rust 腿的档位数据表（TSV）。

## 为什么以 Kotlin 生成物为上游

档位事实的**唯一手写权威**是 `specs/engine-profiles.input.yaml`，它由
`devtools/gen_engine_profiles.py` 从 `<KOTERA_ROOT>/reference/` 下的 C# 参考树
（`FunctionIdentifier.cs` 等注册表）投影成
`core-vm/src/main/kotlin/com/kotera/port/core/compat/EngineProfileData.kt`。

本脚本**不重猜那份名单**，只把已提交的 Kotlin 生成物里的常量集原样搬成 TSV ——
理由：参考树只在生成机上，Rust 腿的构建/CI/第三方复现都拿不到它；
再抄一份名单进 Rust 源码等于造第二真源（AGENTS §5）。

派生链因此是：

    input.yaml + reference/*.cs  ──gen_engine_profiles.py──▶  EngineProfileData.kt
    EngineProfileData.kt         ──本脚本──────────────▶  tools/erbcc-rs/data/engine-profiles.tsv
    engine-profiles.tsv          ──include_str!────────▶  Rust `engine_profile::PROFILES`

`--check` 是这条链的闸：Kotlin 生成物改了而 TSV 没重出（或手改了 TSV）即非零退出。

## 产物形状

    #format erbcc-engine-profiles 1
    #source core-vm/src/main/kotlin/com/kotera/port/core/compat/EngineProfileData.kt
    target <profileId> <engine> <version> <family> <stringCompare> <nicknameKeywords> <relationMastername>
    function <profileId> <NAME>
    command <profileId> <NAME>
    port <NAME>

段序固定：target 段按 `TARGETS` 序（snake → em_ee → v24），名字段按 profile 序再按名字
字典序 —— 与 Kotlin 生成物的 `setOf` 序无关（Kotlin 侧那序是生成器给的 FP 序，无语义），
保证重跑逐字节稳定。

用法：
    python devtools/gen_engine_profile_rs.py            # 写 TSV
    python devtools/gen_engine_profile_rs.py --check    # 只审计
"""

from __future__ import annotations

import argparse
import re
import sys
from pathlib import Path

KOTERA_ROOT = Path(__file__).resolve().parent.parent
DEFAULT_KT = (
    KOTERA_ROOT
    / "core-vm/src/main/kotlin/com/kotera/port/core/compat/EngineProfileData.kt"
)
DEFAULT_OUT = KOTERA_ROOT / "tools/erbcc-rs/data/engine-profiles.tsv"
HEADER_FORMAT = "#format erbcc-engine-profiles 1"

# Kotlin 生成物里的常量集名 → 产物里 profile 段的前缀。
# 段名与 `EngineProfileData.functionsOf/commandsOf` 的分派一致（三族一一对应）。
SETS = (
    ("SNAKE_FUNCTIONS", "snake_4981", "function"),
    ("SNAKE_COMMANDS", "snake_4981", "command"),
    ("EM_EE_FUNCTIONS", "em_ee_1824_v22", "function"),
    ("EM_EE_COMMANDS", "em_ee_1824_v22", "command"),
    ("V24_FUNCTIONS", "v24_1824", "function"),
    ("V24_COMMANDS", "v24_1824", "command"),
)

_SET_BLOCK = r"val {name}: Set<String> = setOf\((.*?)\n    \)"
_ENTRY = re.compile(r'"([^"]+)"')


def parse_kotlin_set(text: str, name: str) -> list[str]:
    m = re.search(_SET_BLOCK.format(name=re.escape(name)), text, re.S)
    if not m:
        raise SystemExit(f"EngineProfileData.kt 里找不到 {name} 段（生成物形状变了？）")
    items = _ENTRY.findall(m.group(1))
    if not items:
        raise SystemExit(f"{name} 段解析出 0 个名字（生成物形状变了？）")
    return items


_TARGET = re.compile(
    r"TargetSpec\(\s*profileId = \"([^\"]+)\",\s*engine = \"([^\"]+)\",\s*"
    r"version = \"([^\"]+)\",\s*family = EngineFamily\.([A-Z0-9_]+),",
    re.S,
)
_DIALECT = re.compile(
    r"EngineFamily\.([A-Z0-9_]+) to EngineDialect\(\s*"
    r"stringCompare = StringCompareDialect\.([A-Z_]+),\s*"
    r"nicknameKeywords = NicknameKeywordPolicy\.([A-Z_]+),\s*"
    r"relationMastername = RelationMasternamePolicy\.([A-Z_]+),",
    re.S,
)


def parse_targets(text: str) -> list[tuple[str, str, str, str, str, str, str]]:
    targets = _TARGET.findall(text)
    if len(targets) != 3:
        raise SystemExit(f"TARGETS 段应解析出 3 个档位，实为 {len(targets)}")
    dialect = {row[0]: row[1:] for row in _DIALECT.findall(text)}
    if len(dialect) != 3:
        raise SystemExit(f"DIALECT 段应解析出 3 个族，实为 {len(dialect)}")
    rows = []
    for profile_id, engine, version, family in targets:
        if family not in dialect:
            raise SystemExit(f"档位 {profile_id} 的族 {family} 在 DIALECT 段里没有登记")
        compare, nickname, relation = dialect[family]
        rows.append((profile_id, engine, version, family, compare, nickname, relation))
    return rows


def build(kt_text: str) -> str:
    lines = [
        HEADER_FORMAT,
        "# 生成物，勿手改：devtools/gen_engine_profile_rs.py 从下面这份 Kotlin 生成物投影。",
        "# 上游：reference/*.cs ─gen_engine_profiles.py→ EngineProfileData.kt ─本脚本→ 本文件。",
        "#source core-vm/src/main/kotlin/com/kotera/port/core/compat/EngineProfileData.kt",
    ]
    for row in parse_targets(kt_text):
        lines.append("target " + " ".join(row))
    for set_name, profile_id, kind in SETS:
        for name in sorted(parse_kotlin_set(kt_text, set_name)):
            lines.append(f"{kind} {profile_id} {name}")
    for name in sorted(parse_kotlin_set(kt_text, "PORT_EXTENSIONS")):
        lines.append(f"port {name}")
    return "\n".join(lines) + "\n"


def _norm(text: str) -> str:
    """行尾归一（CRLF → LF）：只用于判据比较，不改写盘风格。"""
    return text.replace("\r\n", "\n")


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="投影 EngineProfileData.kt → Rust 档位 TSV")
    ap.add_argument("--kotlin", default=str(DEFAULT_KT), help="EngineProfileData.kt 路径")
    ap.add_argument("--out", default=str(DEFAULT_OUT), help="TSV 输出路径")
    ap.add_argument("--check", action="store_true", help="只审计：过期或缺失非零退出")
    ap.add_argument("--quiet", action="store_true")
    args = ap.parse_args(argv)

    kt_path = Path(args.kotlin)
    if not kt_path.is_file():
        raise SystemExit(f"找不到 Kotlin 生成物: {kt_path}")
    text = build(kt_path.read_text(encoding="utf-8"))
    out = Path(args.out)

    if args.check:
        if not out.is_file():
            print(f"缺档位 TSV: {out}", file=sys.stderr)
            return 1
        # 行尾归一：本仓 `core.autocrlf=true`，检出的 TSV 可能是 CRLF 而生成器写 LF ——
        # 判据只比内容，不比检出的行尾风格（Rust 侧 `parse()` 同样容忍 CRLF）。
        if _norm(out.read_text(encoding="utf-8")) != text:
            print(
                f"档位 TSV 与 Kotlin 生成物不一致（重跑本脚本）: {out}",
                file=sys.stderr,
            )
            return 1
        if not args.quiet:
            print(f"档位 TSV 与生成物一致: {out}")
        return 0

    out.parent.mkdir(parents=True, exist_ok=True)
    # 逐字节稳定：写前比一次，内容相同不碰 mtime（避免无谓地让 cargo 重编）。
    old = out.read_text(encoding="utf-8") if out.is_file() else None
    if old != text:
        out.write_text(text, encoding="utf-8", newline="\n")
    if not args.quiet:
        n_fn = sum(1 for l in text.splitlines() if l.startswith("function "))
        n_cmd = sum(1 for l in text.splitlines() if l.startswith("command "))
        n_port = sum(1 for l in text.splitlines() if l.startswith("port "))
        print(
            f"写出 {out}（档位 3 / 函数 {n_fn} / 命令 {n_cmd} / 端口扩展 {n_port}）"
            + (" —— 内容未变" if old == text else "")
        )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
