#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""soft-diff-census —— 把 `family-cmp` 的软差异读数解析成**逐条清单**（只读、可重跑）。

## 为什么有这个脚本

RUST7 那一轮把 22 条软差异拆成四簇（A 宏 / B GET_MAPID / C FORM 子词 / D 表达式丢实参），
但**逐条清单没入库**：四路 worker 各自重扫一遍全量对拍（每次 ≈5 分钟 + 4517 份语料），
进度也无法共享。本脚本把「跑一次 family-cmp → 解析成表」固化成一条命令，输出即
`docs/agent/SOFT-DIFF-CENSUS.md` 的表体。

## 判据

- 判定口径**完全复用** `family-cmp` 自己打印的 `· [软] 函数：<what>` 行与末行
  「硬差异 N 条 / 软差异 M 条」——本脚本**不做任何二次判红**，只做三件读数的整理：
  ① 逐条编号；② 定位语料 `文件:行`；③ 按成因归簇。
- 归簇规则只看两侧的 `Expr::describe()` 文本（`基线 X vs 构造 Y`），逐条可复核：

  | 簇 | 规则（`B`=基线侧文本，`R`=构造侧文本） |
  |---|---|
  | D | R 里有 `C<名字>/<型>()`（零实参），且 B 里同名调用**有**实参 ⇒ 表达式内丢实参 |
  | C | 两侧都含 `FM(`，且 R 里 FORM 子词的调用实参个数**多于** B ⇒ FORM 子词多补尾部默认实参 |
  | A | B 里是字面量 `S"…"`/`L…`，R 里是 `V<名字>`，且该名字在语料里是 `#DEFINE` 宏名 ⇒ 宏未展开 |
  | B | R 里含 `CGET_MAPID/`，B 里含 `BDIV/` ⇒ `GET_MAPID` 裸 unit 形状内联未命中 |

  四条都不命中时落 `?`（不计入任何簇，清单里标红给人看）——**不猜**。

## 定位（文件:行）

`family-cmp` 的软差异行不带源位置，只带函数名 + 两侧表达式描述。定位用两步，全部只读：

1. 扫语料根建函数索引（`^@名字` 行 → 文件 + 行区间）；
2. 在函数体里按**描述文本里的可判词**打分：`S"…"` 的串内容、`V<名字>`/`C<名字>` 的标识符、
   FORM 文本段（中日文串）。分最高且唯一者即该语句的源行；并列或零分时落 `?` 并打印候选，
   不硬猜（`--verbose` 可见打分）。

## 用法

```bash
python eratw-android/devtools/soft-diff-census.py                 # 跑全量 → 打印表
python eratw-android/devtools/soft-diff-census.py --out docs/agent/SOFT-DIFF-CENSUS.md
python eratw-android/devtools/soft-diff-census.py --log /tmp/famcmp.log   # 复用已有输出（不重跑）
```

缺省路径：语料 `$ERATW_CORPUS`、基线 `/nonexistent/work-root/rust8-baseline/full/erbc.v1/program.erbc`、
二进制 `<repo>/eratw-android/tools/erbcc-rs/target/release/family-cmp.exe`。
`--max-diffs` 缺省 400（软差异动辄上千条时的打印限流，22 条档 8 就够，这里留余量）。
"""

from __future__ import annotations

import argparse
import os
import re
import subprocess
import sys
from typing import Dict, List, Optional, Tuple

DEFAULT_BASELINE = "/nonexistent/work-root/rust8-baseline/full/erbc.v1/program.erbc"
DEFAULT_CORPUS = "/nonexistent/work-root/eratw-android/eraTW4.981-261116-EAGLOV3/ERB"
DEFAULT_BIN = "eratw-android/tools/erbcc-rs/target/release/family-cmp.exe"
DEFAULT_FUNCODES = "eratw-android/tools/erbcc-rs/tests/data/funcodes.tsv"

# `  · [软] NAME：what`（全角冒号；`what` 自身还可能带全角冒号，故只切第一次）
SOFT_RE = re.compile(r"^\s*·\s*\[软\]\s*([^：]+)：(.*)$")
TALLY_RE = re.compile(r"硬差异\s*(\d+)\s*条.*?软差异\s*(\d+)\s*条")
DEF_RE = re.compile(r"^@([A-Za-z_][A-Za-z0-9_]*)")
DEFINE_RE = re.compile(r"^\s*#DEFINE\s+([A-Za-z_][A-Za-z0-9_]*)", re.IGNORECASE)
# describe 里的标识符：`V<NAME>/`、`C<NAME>/`、`K<NAME>#`
IDENT_RE = re.compile(r"(?<![A-Za-z0-9_])[VCK]([A-Za-z_][A-Za-z0-9_]{3,})")
# 引号串内容：describe 里 `S"…"`（串字面量）与 `T"…"`（FORM 文本段）都要收
STR_RE = re.compile(r'"((?:[^"\\]|\\.)*)"')
CJK_RE = re.compile(r"[\u3040-\u30ff\u3400-\u9fff\uff01-\uff60]{2,}")


def repo_root() -> str:
    """仓库根（`<根>/eratw-android/devtools/soft-diff-census.py` 往上三级）。"""
    here = os.path.dirname(os.path.abspath(__file__))          # <根>/eratw-android/devtools
    return os.path.dirname(os.path.dirname(here))               # <根>


def walk_corpus(root: str) -> List[str]:
    out: List[str] = []
    for dirpath, _dirnames, filenames in os.walk(root):
        for name in sorted(filenames):
            if name.lower().endswith((".erb", ".erh")):
                out.append(os.path.join(dirpath, name))
    out.sort()
    return out


class Corpus:
    """语料索引：函数 → [(文件, 起行, 止行)] + `#DEFINE` 宏名集合。全部只读。"""

    def __init__(self, root: str):
        self.root = root
        self.funcs: Dict[str, List[Tuple[str, int, int]]] = {}
        self.macros: set = set()
        self._lines_cache: Dict[str, List[str]] = {}
        for path in walk_corpus(root):
            try:
                with open(path, "r", encoding="utf-8-sig", errors="replace") as fh:
                    lines = fh.read().splitlines()
            except OSError:
                continue
            rel = os.path.relpath(path, root).replace(os.sep, "/")
            defs: List[Tuple[str, int]] = []
            for i, line in enumerate(lines):
                m = DEFINE_RE.match(line)
                if m:
                    self.macros.add(m.group(1).upper())
                # 函数定义行必须顶格（`@名字` / `@名字(参数)`）；`#DIM` 等指令行不在此列。
                if line.startswith("@"):
                    d = DEF_RE.match(line)
                    if d:
                        defs.append((d.group(1).upper(), i))
            for k, (name, start) in enumerate(defs):
                end = defs[k + 1][1] if k + 1 < len(defs) else len(lines)
                self.funcs.setdefault(name, []).append((rel, start + 1, end))  # 1-based
            # 缓存行文本，定位期要用（语料是只读的，缓存无害）
            self._lines_cache[rel] = lines

    def lines_of(self, rel: str) -> List[str]:
        return self._lines_cache.get(rel, [])


def norm(s: str) -> str:
    """比较用归一：去空白 + 去字面 `\\n`/`\\t` 转义 + 去反斜杠（FORM 文本两侧口径不同）。"""
    s = re.sub(r"\s+", "", s)
    s = s.replace("\\n", "").replace("\\t", "").replace("\\", "")
    return s.upper()


class Tok:
    """一个可定位到源文的词：`w`=权重，`strict`=标识符（源里必须整词出现）。"""

    __slots__ = ("text", "weight", "ident")

    def __init__(self, text: str, weight: int, ident: bool):
        self.text = text
        self.weight = weight
        self.ident = ident


def tokens_of(what: str) -> List[Tok]:
    """从 `基线 X vs 构造 Y` 里取可定位到源文的词。

    权重口径：**标识符 > 串字面量 > 长中日文段** —— 标识符（`DEF_DT_NAME` / `FINDELEMENT`）
    在源文里几乎只在那一行出现，串内容（`"string"` / `"int64"`）在相邻行反复出现、区分力最弱。
    """
    out: List[Tok] = []
    seen: set = set()

    def add(text: str, weight: int, ident: bool) -> None:
        text = text.strip()
        if len(text) < 3:
            return
        key = norm(text)
        if not key or key in seen:
            return
        seen.add(key)
        out.append(Tok(text, weight * min(len(text), 24), ident))

    for m in IDENT_RE.finditer(STR_RE.sub(" ", what)):
        add(m.group(1), 3, True)
    for m in STR_RE.finditer(what):
        add(m.group(1), 2, False)
    for m in CJK_RE.finditer(what):
        add(m.group(0), 1, False)
    out.sort(key=lambda t: (-t.weight, t.text))
    return out


def locate(corpus: Corpus, fn: str, what: str, verbose: bool = False) -> Tuple[str, int, bool]:
    """返回 (文件, 行, 是否唯一命中)。零分/并列时返回最佳候选并置 False。"""
    hits = corpus.funcs.get(fn.upper())
    if not hits:
        return "?", 0, False
    rel, start, end = hits[0]
    lines = corpus.lines_of(rel)
    toks = tokens_of(what)
    base, cons = split_sides(what)
    # 结构提示（describe 顶层节点 → 源文里必然出现的字符）：三元 `T` ⇒ `?`，FORM `FM` ⇒ `%`/`\@`。
    need: List[str] = []
    head = cons.lstrip()[:2]
    if head.startswith("T"):
        need.append("?")
    if "FM(" in cons:
        need.extend(["%", "\\@"])
    # 语句码锚（顶层是调用 `C<名字>/`）：源行以该名字起头时强命中。
    code_anchor = None
    m = re.match(r"C([A-Za-z_][A-Za-z0-9_]*)/", cons.lstrip())
    if m:
        code_anchor = m.group(1).upper()

    best_score = 0
    best: List[int] = []
    # 定义行在 0-based 的 start，函数体 = start+1 .. end-1（0-based）⇒ 1-based 行号 start+2 .. end
    for lineno in range(start + 2, end + 1):
        raw = lines[lineno - 1] if 0 < lineno <= len(lines) else ""
        if not raw.strip() or raw.lstrip().startswith(";"):
            continue
        flat = norm(raw)
        score = 0
        hit_idents = 0
        for t in toks:
            if norm(t.text) in flat:
                score += t.weight
                if t.ident:
                    hit_idents += 1
        if need and any(norm(n) in flat for n in need):
            score += 40
        if code_anchor and norm(raw.strip()).startswith(norm(code_anchor)):
            score += 60
        if score > best_score:
            best_score, best = score, [lineno]
        elif score == best_score and score > 0:
            best.append(lineno)
    if verbose:
        print(
            f"  [locate] {fn} 命中词 {sum(1 for t in toks if norm(t.text) in norm(' '.join(lines[start:end])))}"
            f" best={best_score} cand={best[:6]}",
            file=sys.stderr,
        )
    if not best or best_score == 0:
        return rel, 0, False
    return rel, best[0], len(best) == 1


def split_sides(what: str) -> Tuple[str, str]:
    if " vs 构造 " not in what:
        return what, ""
    left, right = what.split(" vs 构造 ", 1)
    left = left.rsplit("基线 ", 1)[-1]
    return left, right


CALL_RE = re.compile(r"C([A-Za-z_][A-Za-z0-9_]*)/[A-Za-z0-9#]*\(([^()]*)\)")


def arg_counts(text: str) -> Dict[str, int]:
    """`C<名字>/<型>(a,b)` → {名字: 实参个数}（空表 = 0）。"""
    out: Dict[str, int] = {}
    for name, body in CALL_RE.findall(text):
        body = body.strip()
        out[name.upper()] = 0 if not body else len(split_top(body))
    return out


def split_top(body: str) -> List[str]:
    out, depth, cur = [], 0, []
    for ch in body:
        if ch in "([{":
            depth += 1
        elif ch in ")]}":
            depth -= 1
        if ch == "," and depth == 0:
            out.append("".join(cur))
            cur = []
        else:
            cur.append(ch)
    out.append("".join(cur))
    return [x for x in out if x != ""]


def classify(base: str, cons: str, macros: set) -> str:
    b_args, c_args = arg_counts(base), arg_counts(cons)
    # D：构造侧零实参、基线侧同名调用有实参 ⇒ 丢实参
    for name, n in c_args.items():
        if n == 0 and b_args.get(name, 0) > 0:
            return "D"
    # C：两侧都是 FORM，且构造侧某个子词调用的实参个数多于基线
    if "FM(" in base and "FM(" in cons:
        for name, n in c_args.items():
            if n > b_args.get(name, 0):
                return "C"
    # A：基线是字面量、构造是宏名变量
    if '"' in base or re.search(r"(^|[^A-Za-z])L-?\d", base):
        for m in re.finditer(r"V([A-Za-z_][A-Za-z0-9_]*)/", cons):
            if m.group(1).upper() in macros:
                return "A"
    # B：GET_MAPID 未内联
    if "CGET_MAPID/" in cons and "BDIV/" in base:
        return "B"
    return "?"


CLUSTER_LABEL = {
    "A": "A 宏未展开（`#DEFINE`）",
    "B": "B `GET_MAPID` 裸 unit 内联未命中",
    "C": "C FORM 子词多补尾部默认实参",
    "D": "D 表达式内丢实参",
    "?": "? 未归类",
}


def run_family_cmp(args) -> str:
    cmd = [
        args.family_cmp,
        args.corpus,
        "--baseline",
        args.baseline,
        "--funcodes",
        args.funcodes,
        "--max-diffs",
        str(args.max_diffs),
    ]
    print("跑: " + " ".join(cmd), file=sys.stderr)
    proc = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8", errors="replace")
    if proc.returncode not in (0, 1):
        sys.stderr.write(proc.stdout)
        sys.stderr.write(proc.stderr)
        raise SystemExit(f"family-cmp 失败（退出码 {proc.returncode}）")
    return proc.stdout


def parse_log(log: str) -> Tuple[List[Tuple[str, str]], Optional[Tuple[int, int]]]:
    rows: List[Tuple[str, str]] = []
    tally: Optional[Tuple[int, int]] = None
    for line in log.splitlines():
        m = SOFT_RE.match(line)
        if m:
            rows.append((m.group(1).strip(), m.group(2).strip()))
            continue
        t = TALLY_RE.search(line)
        if t:
            tally = (int(t.group(1)), int(t.group(2)))
    return rows, tally


def main() -> int:
    root = repo_root()
    ap = argparse.ArgumentParser(description="family-cmp 软差异逐条清单（只读、可重跑）")
    ap.add_argument("--corpus", default=os.environ.get("ERATW_CORPUS", DEFAULT_CORPUS))
    ap.add_argument("--baseline", default=DEFAULT_BASELINE)
    ap.add_argument("--family-cmp", dest="family_cmp", default=os.path.join(root, DEFAULT_BIN))
    ap.add_argument("--funcodes", default=os.path.join(root, DEFAULT_FUNCODES))
    ap.add_argument("--max-diffs", dest="max_diffs", type=int, default=400)
    ap.add_argument("--log", default=None, help="复用已有 family-cmp 输出，不重跑全量")
    ap.add_argument("--out", default=None, help="把 Markdown 表格写到文件（缺省打 stdout）")
    ap.add_argument("--verbose", action="store_true")
    args = ap.parse_args()

    log = open(args.log, "r", encoding="utf-8", errors="replace").read() if args.log else run_family_cmp(args)
    rows, tally = parse_log(log)
    corpus = Corpus(args.corpus)

    lines: List[str] = []
    lines.append("| # | 函数 | 语料文件:行 | 基线形态 vs Rust 构造形态 | 归属簇 |")
    lines.append("|---:|---|---|---|---|")
    counts: Dict[str, int] = {}
    for i, (fn, what) in enumerate(rows, 1):
        base, cons = split_sides(what)
        cluster = classify(base, cons, corpus.macros)
        counts[cluster] = counts.get(cluster, 0) + 1
        rel, lineno, uniq = locate(corpus, fn, what, args.verbose)
        where = f"`{rel}:{lineno}`" if lineno else f"`{rel}:?`"
        if lineno and not uniq:
            where += "（并列）"
        cell = what.replace("|", "\\|")
        lines.append(f"| {i} | `{fn}` | {where} | {cell} | {CLUSTER_LABEL[cluster]} |")

    summary: List[str] = []
    if tally is not None:
        summary.append(f"读数额：硬差异 {tally[0]} 条 / 软差异 {tally[1]} 条（脚本解析到 {len(rows)} 条）")
        if tally[1] != len(rows):
            summary.append(f"⚠ 末行软差异 {tally[1]} 条 ≠ 解析到 {len(rows)} 条：`--max-diffs` 太小被限流了")
    else:
        summary.append(f"⚠ 没读到末行「硬差异 N 条 / 软差异 M 条」（脚本解析到 {len(rows)} 条）")
    order = [k for k in ("A", "B", "C", "D", "?") if k in counts]
    summary.append("簇分布：" + " / ".join(f"{CLUSTER_LABEL[k]} {counts[k]} 条" for k in order))
    if "?" in counts:
        summary.append(f"⚠ 有 {counts['?']} 条未归类，清单里要看形态手判（脚本不猜）")

    text = "\n".join(lines + [""] + summary)
    if args.out:
        with open(args.out, "w", encoding="utf-8", newline="\n") as fh:
            fh.write(text + "\n")
        print("\n".join(summary))
        print(f"表体已写 {args.out}")
    else:
        print(text)
    return 0


if __name__ == "__main__":
    sys.exit(main())
