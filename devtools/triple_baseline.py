#!/usr/bin/env python3
"""三柱基线普查（wave/bold 第一块砖，只读，不改生产码）。

为什么是脚本而不是文档：三个目标 —— ①删一半、②bug→属性测试、③不变量形式化 ——
都需要可复现的机器读数；散文不可复核，也无法在每刀之后重跑。

用法（在 kotera-android 下）：
  python devtools/triple_baseline.py ledger   # 历史 fix 台账 -> build/audit/bug-ledger.tsv
  python devtools/triple_baseline.py guards   # 运行期守卫点 -> build/audit/guards.tsv
  python devtools/triple_baseline.py all      # 两者都跑

输出全部落在 build/audit/（构建产物区，不入库）。
ledger 的判据是「subject 命中修复词」，宁多勿漏：漏掉的由后续聚类补，误收的由人工剔除。
"""
from __future__ import annotations

import os
import re
import subprocess
import sys
from collections import Counter

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
OUT_DIR = os.path.join(ROOT, "build", "audit")

# 修复词：英文 fix 与中文高频说法。故意放宽，台账是候选池不是定论。
FIX_HINTS = ("fix", "修复", "修正", "修掉", "修好", "破案", "根治", "消掉", "订正", "更正")

# 守卫点：Kotlin/Rust 里把隐式契约写成可执行断言的地方。
GUARD_RE = re.compile(r"\b(check|checkNotNull|require|requireNotNull|assert|error|panic!|debug_assert)\s*\(")


def git(*args: str) -> str:
    proc = subprocess.run(
        ["git", *args],
        cwd=ROOT,
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
    )
    if proc.returncode != 0:
        sys.stderr.write(proc.stderr)
        raise SystemExit(proc.returncode)
    return proc.stdout


def module_of(path: str) -> str:
    """从路径推断模块：kotera-android/<module>/... -> <module>；否则取首段。"""
    parts = path.replace("\\", "/").split("/")
    if len(parts) >= 2 and parts[0] == "kotera-android":
        return parts[1]
    return parts[0] if parts else "?"


def ledger() -> str:
    os.makedirs(OUT_DIR, exist_ok=True)
    raw = git(
        "log",
        "--all",
        "--date=short",
        "--format=@@%H\t%ad\t%s",
        "--name-only",
        "--no-renames",
    )
    rows = []
    cur = None
    for line in raw.splitlines():
        if line.startswith("@@"):
            if cur:
                rows.append(cur)
            sha, date, subject = line[2:].split("\t", 2)
            cur = {"sha": sha, "date": date, "subject": subject, "files": []}
        elif line.strip() and cur is not None:
            cur["files"].append(line.strip())
    if cur:
        rows.append(cur)

    out = os.path.join(OUT_DIR, "bug-ledger.tsv")
    kept = 0
    with open(out, "w", encoding="utf-8", newline="") as fh:
        fh.write("sha\tdate\tmodule\tfiles\tsubject\n")
        for r in rows:
            low = r["subject"].lower()
            if not any(h in low for h in FIX_HINTS):
                continue
            mods = Counter(module_of(p) for p in r["files"])
            top = ";".join(m for m, _ in mods.most_common(3)) or "-"
            subject = r["subject"].replace("\t", " ")
            fh.write(f"{r['sha']}\t{r['date']}\t{top}\t{len(r['files'])}\t{subject}\n")
            kept += 1

    by_mod = Counter()
    by_year = Counter()
    with open(out, encoding="utf-8") as fh:
        next(fh, None)
        for line in fh:
            cols = line.rstrip("\n").split("\t")
            if len(cols) < 5:
                continue
            by_mod[cols[2].split(";")[0]] += 1
            by_year[cols[1][:4]] += 1

    print(f"ledger: {kept} fix commits -> {out}")
    print("  按首模块:", ", ".join(f"{m}={c}" for m, c in by_mod.most_common(10)))
    print("  按年份:", ", ".join(f"{y}={c}" for y, c in sorted(by_year.items())))
    return out


def guards() -> str:
    os.makedirs(OUT_DIR, exist_ok=True)
    files = [p for p in git("ls-files", "*.kt", "*.rs").splitlines() if p.strip()]
    out = os.path.join(OUT_DIR, "guards.tsv")
    summary = os.path.join(OUT_DIR, "guards-summary.tsv")
    per_file = Counter()
    per_kind = Counter()
    total = 0
    with open(out, "w", encoding="utf-8", newline="") as fh:
        fh.write("file\tline\tkind\ttext\n")
        for rel in files:
            # 只扫生产源：测试里的断言是测试本身，不进不变量池。
            if "/src/test/" in rel or "/tests/" in rel:
                continue
            path = os.path.join(ROOT, rel)
            try:
                with open(path, encoding="utf-8", errors="replace") as src:
                    for no, text in enumerate(src, 1):
                        m = GUARD_RE.search(text)
                        if not m:
                            continue
                        total += 1
                        per_file[rel] += 1
                        per_kind[m.group(1)] += 1
                        fh.write(f"{rel}\t{no}\t{m.group(1)}\t{text.strip()[:200]}\n")
            except OSError:
                continue

    with open(summary, "w", encoding="utf-8", newline="") as fh:
        fh.write("file\tguards\n")
        for rel, c in per_file.most_common():
            fh.write(f"{rel}\t{c}\n")

    print(f"guards: {total} 处 -> {out}")
    print("  按种类:", ", ".join(f"{k}={v}" for k, v in per_kind.most_common()))
    print("  守卫最密:", ", ".join(f"{os.path.basename(f)}={c}" for f, c in per_file.most_common(8)))
    return out


DECL_RE = re.compile(
    r"^\s*(?:public\s+|internal\s+|private\s+)?"
    r"(?:(?:abstract|open|sealed|data|enum|annotation|value|inline|expect|actual)\s+)*"
    r"(class|object|interface)\s+([A-Za-z_][A-Za-z0-9_]*)"
)


def reach() -> str:
    """死代码候选普查：main 源里的顶层类/对象/接口，按全仓词频估引用次数。

    词频含注释与字符串，故判定偏保守（被注释提到也算引用）——只会漏杀，不会误杀。
    反射 / DI / 序列化 / Compose 入口可能造成假死，所以一律是「候选」；
    落刀前必须人工核 + 编译 + 定向测试三重证明。
    """
    os.makedirs(OUT_DIR, exist_ok=True)
    sources = [p for p in git("ls-files", "*.kt", "*.rs", "*.kts").splitlines() if p.strip()]
    corpus_parts = []
    for rel in sources:
        try:
            with open(os.path.join(ROOT, rel), encoding="utf-8", errors="replace") as fh:
                corpus_parts.append(fh.read())
        except OSError:
            continue
    words = Counter(re.findall(r"\b[A-Za-z_][A-Za-z0-9_]*\b", "\n".join(corpus_parts)))

    mains = [p for p in sources if "/src/main/" in p and p.endswith(".kt")]
    out = os.path.join(OUT_DIR, "dead-candidates.tsv")
    rows = []
    for rel in mains:
        try:
            with open(os.path.join(ROOT, rel), encoding="utf-8", errors="replace") as fh:
                for no, text in enumerate(fh, 1):
                    m = DECL_RE.match(text)
                    if not m:
                        continue
                    kind, name = m.group(1), m.group(2)
                    rows.append((rel, no, kind, name, words.get(name, 0)))
        except OSError:
            continue

    with open(out, "w", encoding="utf-8", newline="") as fh:
        fh.write("file\tline\tkind\tname\trefs\n")
        for rel, no, kind, name, refs in sorted(rows, key=lambda r: r[4]):
            fh.write(f"{rel}\t{no}\t{kind}\t{name}\t{refs}\n")

    dead = [r for r in rows if r[4] <= 1]
    near = [r for r in rows if r[4] == 2]
    print(f"reach: {len(rows)} 个顶层声明；refs<=1 的 {len(dead)} 个、refs==2 的 {len(near)} 个 -> {out}")
    for r in dead[:15]:
        print(f"  dead? {r[0]}:{r[1]} {r[2]} {r[3]}")
    return out


def main(argv: list[str]) -> int:
    cmd = argv[1] if len(argv) > 1 else "all"
    if cmd in ("ledger", "all"):
        ledger()
    if cmd in ("guards", "all"):
        guards()
    if cmd in ("reach", "all"):
        reach()
    if cmd not in ("ledger", "guards", "reach", "all"):
        print(__doc__)
        return 2
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
