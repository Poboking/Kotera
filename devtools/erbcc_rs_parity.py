#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""erbcc Rust 化波的双跑对拍闸 + 每台机基准重生成 + ERBCC_CLASSPATH 产出方。

RUST1-B `rust-gradle` 车道的入口脚本（契约 `docs/CONTRACT-RUST1.md` §7）。
Kotlin 侧/`src/*.rs` 一个字节都不碰：本脚本只是**编排 + 读数**，判据全部落在
「两侧产物文件的 sha256 逐字节相等」上。

## 子命令

```text
parity     同一份语料，Kotlin 腿与 Rust 腿各出一份 erbc.v1/，比四件套 sha256。
           --corpus/--out/--limit 透传给两腿；红则非零退出并打印首个差异
           （文件名 + 字节偏移 + 两侧 sha/大小）。--expect 可再叠一层
           「与登记 sha 对照」（闸 4 的复现判据）。
           --native 把 Rust 腿的 program.stmt.idx 换成**Rust 自产**（target/release/stmt-idx
           从同一份容器派生），其余三件仍由 Kotlin 桥产出；自产与桥写副本在同容器上
           逐字节对账，不等即红 —— 不许静默回落桥接（否则又是一个「看着绿其实没跑」）。
regen      在**当前机器**重跑并写回 tests/data/rust-manifest/ 、tests/data/rust-kernel/
           与 tests/data/rust-roundtrip/ 的基准，打印新旧 sha 对照表（并判定 manifest 差异
           是否仅 corpus-root 路径行、roundtrip 明细差异落在哪几条判据行上）。
           --lane rust-manifest|rust-kernel|rust-roundtrip|all，--dry-run 只看表不写盘。
           rust-roundtrip 档的产出方是 tests/roundtrip_parity.rs 里的 regen_roundtrip_baseline
           格（显式开关 ERBCC_RS_REGEN_ROUNDTRIP=1 才写盘、dry 只打印；未置位时该格自跳过，
           默认闸逐字节行为不变）—— 本脚本只调用 cargo 并校验落盘，基准字节全部出自真 Kotlin 腿。
           --lane rust-full 另录**本机**全量基准（tools/erbcc-rs/build/baseline/，不入库，
           约 80 s）：全量 compileCorpus 腿 + Kotlin `check` 原始 stdout（自动剥结尾 \r\n，
           -Pout/-Pcorpus 一律绝对化）—— 改过 core-vm 之后不补这一档，
           freshness_parity 的全量第二读数就红在一个旧 digest 上。
classpath  ERBCC_CLASSPATH 的产出方：跑 :tools:erbcc:installDist（可 --no-build 跳过），
           把 lib 下的 jar 清单写成 classpath 文件（档 1 文件态，多行）或直接串
           （--mode direct，分隔符 ';'）。kernel.rs 的 resolve_classpath 两态都吃。
selftest   反向证明：造一个被篡改的「假 Rust 腿」与一条错的 --expect 登记，
           驱动必须非零退出并点名差异文件；全红得其所才退 0。
```

退出码：`0` 绿 · `1` 对拍/登记不一致（含 selftest 里驱动失明）·
`2` 用法或环境不满足（缺 java / classpath / erbcc.exe / 语料目录）。

## 口径（与已收口三路同源，不新造判据）

- 四件套 = `erbc.v1/{program.erbc,program.meta,program.stmt.idx,manifest.txt}`，
  全部按**文件原始字节** sha256，不做任何行尾/编码归一。
- `manifest.txt` 的 `corpus-root` 行来自两腿各自对同一个 `--corpus` 实参的绝对化
  （Kotlin `toAbsolutePath().normalize()`，Rust `absolutize`+反斜杠归一），
  所以驱动把语料/产物路径先 `os.path.abspath` 成 `C:\\` 风格再传参 —— 这是
  「双腿逐字节可比」的前提，不是 normalize 产物文本。
- JVM 子进程统一带 `-Dsun.stdout.encoding=UTF-8 -Dsun.stderr.encoding=UTF-8`
  （`kernel.rs:50-54` 同款）；Rust CLI 恒 UTF-8。
- `regen` 写回 `expected/check-*.stdout.bin` 时的文本口径 = 既有 fixture 的形状：
  Kotlin `println` 的尾部 `\r\n` 折成无尾换行、内部行分隔保持 `\n`
  （`ArtifactFreshness.kt:89-95` 的 summary 就是 `\n` 连接）；这一条转换是**显式**
  的、写进每个档的读数行，不悄悄做。
- `GOLDEN_` 前缀被 `CorpusCompile.kt:198` 排除在编译输入外，故 rust-kernel 基准的
  语料是 13 个 fixture 改名 `PARITY_*.ERB` 的副本（与 `tests/compile_parity.rs:37-51,72-75`
  同法），旁边补空 `CSV/`（Gradle 把 `<gameRoot>/CSV` 声明成输入）。

## 环境（开发机 A 机，AGENTS.md §5）

`JAVA_HOME` 指到工具链 JDK；全量档 `--corpus` 用 `$KOTERA_CORPUS`（必须指到 ERB 子树）。
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import time

# ---------------------------------------------------------------- 路径常量

HERE = os.path.dirname(os.path.abspath(__file__))
APP_ROOT = os.path.dirname(HERE)                       # <worktree>/kotera-android
RS_DIR = os.path.join(APP_ROOT, "tools", "erbcc-rs")
DATA_DIR = os.path.join(RS_DIR, "tests", "data")
MANIFEST_DATA = os.path.join(DATA_DIR, "rust-manifest")
KERNEL_BASELINE = os.path.join(DATA_DIR, "rust-kernel", "parity-baseline-sha256.txt")
ROUNDTRIP_DATA = os.path.join(DATA_DIR, "rust-roundtrip")
ROUNDTRIP_TEST = "regen_roundtrip_baseline"   # tests/roundtrip_parity.rs 里的开关格（ASCII 名，--exact 免引号坑）
# 与 tests/roundtrip_parity.rs 的 REGEN_FILES 一一对应（截断档抛在解码前没有明细 ⇒ 只有两件）。
ROUNDTRIP_FILES = [
    "expected/green.tsv",
    "expected/green-limit3.tsv",
    "tamper/meta-program-sha256-changed.tsv",
    "tamper/meta-program-sha256-changed.program.meta",
    "tamper/meta-program-sha256-changed.expect.txt",
    "tamper/meta-private-dims-dropped.tsv",
    "tamper/meta-private-dims-dropped.program.meta",
    "tamper/meta-private-dims-dropped.expect.txt",
    "tamper/truncated-erbc.program.erbc",
    "tamper/truncated-erbc.expect.txt",
]
SMALL_CORPUS = os.path.join(MANIFEST_DATA, "corpus")
GOLDEN_DIR = os.path.join(APP_ROOT, "fixtures", "golden")
INSTALL_LIB = os.path.join(APP_ROOT, "tools", "erbcc", "build", "install", "erbcc", "lib")
GRADLEW_BAT = os.path.join(APP_ROOT, "gradlew.bat")
DRIVER_BUILD = os.path.join(RS_DIR, "build", "parity-driver")   # 已 gitignore（build/）

ERBC_DIR = "erbc.v1"
FOUR = ["program.erbc", "program.meta", "program.stmt.idx", "manifest.txt"]
THREE = FOUR[:3]

MAIN_CLASS = "com.kotera.port.erbcc.MainKt"
JVM_OPTS = ["-Dsun.stdout.encoding=UTF-8", "-Dsun.stderr.encoding=UTF-8"]
COMPILE_HEAP_OPT = "-Xmx6g"          # 与 tools/erbcc/build.gradle.kts:40 同尺
INSTALL_DIST_HINT = "./gradlew --configure-on-demand :tools:erbcc:installDist"
CARGO_BUILD_HINT = "cd tools/erbcc-rs && cargo build --release --bin erbcc"
STMT_IDX_BUILD_HINT = "cd tools/erbcc-rs && cargo build --release --bin stmt-idx"   # parity --native 用

# 与 tests/compile_parity.rs:37-51 同一张表（改名规则 :72-75）
GOLDEN_NAMES = [
    "GOLDEN_00_ROOT.ERB", "GOLDEN_01_BASIC.ERB", "GOLDEN_02_PRINT.ERB",
    "GOLDEN_03_FLOW.ERB", "GOLDEN_04_CHARA.ERB", "GOLDEN_05_DATA.ERB",
    "GOLDEN_06_INPUT_AUTO.ERB", "GOLDEN_07_INPUT_MANUAL.ERB", "GOLDEN_08_IO.ERB",
    "GOLDEN_09_MISC.ERB", "GOLDEN_10_XMLMAP.ERB", "GOLDEN_11_GVIEW.ERB",
    "GOLDEN_12_SYMBOLS.ERB",
]

# 与 tests/freshness_parity.rs 的 build_case 同法（破坏方式 = Kotlin 用例同源）
CHECK_CASES = ["good", "source-changed", "truncated", "no-digest-line"]
SOURCE_CHANGED_BYTES = (
    b"@SYSTEM_TITLE\nPRINTL HELLO_CHANGED\nPRINTFORML C={G_CONST}"
)

SEPARATOR = ";" if os.name == "nt" else ":"


class EnvError(Exception):
    """环境不满足 → 退 2（不是对拍红，不许混进 1）。"""


class ParityFail(Exception):
    """对拍/登记不一致 → 退 1，消息里带首个差异。"""


def sha256_file(path: str) -> tuple[int, str]:
    with open(path, "rb") as f:
        data = f.read()
    return len(data), hashlib.sha256(data).hexdigest()


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def log(msg: str = "") -> None:
    print(msg, flush=True)


def winpath(p: str) -> str:
    """绝对化并折成 `\\` 分隔（Windows），喂给两腿前的统一预处理。"""
    a = os.path.abspath(p)
    if os.name == "nt":
        a = a.replace("/", "\\")
    return a


def normpath_display(p: str) -> str:
    return p


# ---------------------------------------------------------------- 工具链解析

def resolve_java() -> str:
    home = os.environ.get("JAVA_HOME", "").strip()
    if home:
        exe = os.path.join(home, "bin", "java" + (".exe" if os.name == "nt" else ""))
        if not os.path.isfile(exe):
            raise EnvError(f"JAVA_HOME 设了但里面没有可执行文件：{exe}")
        return exe
    found = shutil.which("java")
    if not found:
        raise EnvError("找不到 java：设 JAVA_HOME（AGENTS.md §5 的工具链入口）或让 java 上 PATH。不猜路径。")
    return found


def read_classpath_spec(spec: str) -> str:
    """档 1 两态（kernel.rs:99-137 同语义）：指向存在的文件 ⇒ 逐行拼 `;`；否则当直接串。"""
    t = spec.strip()
    if not t:
        raise EnvError("classpath 规格为空")
    if os.path.isfile(t):
        with open(t, "r", encoding="utf-8", errors="surrogateescape") as f:
            text = f.read()
        entries = [e.strip() for e in re.split(r"[\n\r;]", text) if e.strip()]
        if not entries:
            raise EnvError(f"classpath 文件 {t} 里没有条目")
        return SEPARATOR.join(entries)
    return t


def resolve_classpath(explicit: str | None) -> tuple[str, str]:
    """(classpath 串, 来源说明)。优先级：--classpath/--classpath-file > ERBCC_CLASSPATH > install lib。"""
    if explicit:
        return read_classpath_spec(explicit), f"驱动入参（--classpath/--classpath-file）= {explicit}"
    env = os.environ.get("ERBCC_CLASSPATH", "").strip()
    if env:
        return read_classpath_spec(env), f"档 1：ERBCC_CLASSPATH = {env}"
    if os.path.isdir(INSTALL_LIB):
        jars = sorted(
            os.path.join(INSTALL_LIB, n)
            for n in os.listdir(INSTALL_LIB)
            if n.endswith(".jar") and os.path.isfile(os.path.join(INSTALL_LIB, n))
        )
        if not jars:
            raise EnvError(f"{INSTALL_LIB} 里没有 jar：先跑 {INSTALL_DIST_HINT}")
        return SEPARATOR.join(jars), f"档 2：install 目录逐 jar 列举（{len(jars)} 枚，字典序）"
    raise EnvError(
        f"取不到 erbcc 的 JVM classpath：ERBCC_CLASSPATH 未设且 {INSTALL_LIB} 不存在。\n"
        f"先跑 `{INSTALL_DIST_HINT}`，或 `python devtools/erbcc_rs_parity.py classpath` 现产一条。"
    )


def resolve_rust_exe(explicit: str | None) -> str:
    exe = explicit or os.path.join(
        RS_DIR, "target", "release", "erbcc" + (".exe" if os.name == "nt" else "")
    )
    if not os.path.isfile(exe):
        raise EnvError(f"Rust CLI 不存在：{exe}。先 `{CARGO_BUILD_HINT}`（Windows 产物带 .exe）。")
    return exe


def resolve_stmt_idx_exe() -> str:
    """--native 的自产者：target/release/stmt-idx（src/cmd/stmtidx.rs）。

    缺失按环境不满足退 2，绝不回落「用桥写副本」——那会让 --native 变成一句空话。
    """
    exe = os.path.join(
        RS_DIR, "target", "release", "stmt-idx" + (".exe" if os.name == "nt" else "")
    )
    if not os.path.isfile(exe):
        raise EnvError(
            f"Rust 侧车生产者不存在：{exe}。先 `{STMT_IDX_BUILD_HINT}`（--native 不回落桥接）。"
        )
    return exe


# ---------------------------------------------------------------- 子进程

def run_capture(argv: list[str], cwd: str) -> subprocess.CompletedProcess:
    """不经 shell（Windows 下引号由 subprocess 自己拼；中文路径不经过 shell 就不会被吞）。"""
    return subprocess.run(argv, cwd=cwd, capture_output=True)


def decode(b: bytes) -> str:
    return b.decode("utf-8", errors="replace")


def tail(text: str, n: int = 12) -> str:
    lines = [l for l in text.splitlines() if l.strip()]
    return "\n".join(lines[-n:])


def failure_summary(stdout: str, stderr: str) -> str:
    """两腿非零退出时，把日志里的关键读数提到错误信息里；否则大批量失败只露尾部解析行。"""
    needles = (
        "编译档：", "编译：文件", "编译失败 ", "错误: fail-closed",
        "语句类分布：", "解析失败切片", "失败：",
    )
    picked: list[str] = []
    for line in (stdout + "\n" + stderr).splitlines():
        if any(k in line for k in needles):
            picked.append(line)
            if len(picked) >= 12:
                break
    return "\n".join(picked)


# ---------------------------------------------------------------- 全量模式读数

_KOTLIN_SUMMARY = re.compile(
    r"编译：文件\s+(\d+)\s+切片\s+(\d+)\s+成功\s+(\d+)\s+失败\s+(\d+)\s+"
    r"解析失败切片\s+(\d+)"
)
_UNIT_SUMMARY = re.compile(
    r"\[erbcc\]\s*编译：unit\s+(\d+)\s+成功\s+(\d+)\s+"
    r"失败（编译期降级）\s*(\d+)\s+解析失败\s+(\d+)\s+跳过\s+(\d+)"
)
_LISTING_FAILURES = re.compile(r"编译失败\s+(\d+)\s+条")
_DEGRADED_LINE = re.compile(r"^degraded (.+?:\d+)(?:\s|$)")
_FAILURE_LINE = re.compile(r"^\s{2}(.+?\.(?:erb|erh)):(\d+)(?:\s|$)", re.IGNORECASE)


def parse_failure_readings(text: str) -> dict:
    """从一条腿的 stdout/stderr 提取可比较的失败读数。

    两种编译器都把明细截到 50 行，所以这里只把明细当观测样本，不把样本集合
    当完整失败集合。完整集合只在 compat 落盘时由 manifest 的 degraded 段给出；
    strict / 空 allowlist 拒写时，可证明的只有失败条数与解析失败条数。
    """
    out = {"failure_count": None, "parse_failures": None, "sample_keys": []}
    m = _LISTING_FAILURES.search(text)
    if m:
        out["failure_count"] = int(m.group(1))
    m = _KOTLIN_SUMMARY.search(text)
    if m:
        out["files"], out["slices"] = int(m.group(1)), int(m.group(2))
        out["compiled_or_success"] = int(m.group(3))
        out["compile_failures"] = int(m.group(4))
        out["parse_failures"] = int(m.group(5))
        if out["failure_count"] is None:
            out["failure_count"] = out["parse_failures"]
    m = _UNIT_SUMMARY.search(text)
    if m:
        out["units"] = int(m.group(1))
        out["compiled_or_success"] = int(m.group(2))
        out["compile_failures"] = int(m.group(3))
        out["parse_failures"] = int(m.group(4))
        out["skipped"] = int(m.group(5))
        if out["failure_count"] is None:
            out["failure_count"] = out["parse_failures"]
    seen = set()
    for line in text.splitlines():
        m = _FAILURE_LINE.match(line)
        if m:
            key = f"{m.group(1).replace(chr(92), '/')}:{m.group(2)}"
            if key not in seen:
                seen.add(key)
                out["sample_keys"].append(key)
    return out


def read_failure_keys(path: str) -> list[str]:
    """读完整失败表（`file:line<TAB>message`）的键，保留全部条目用于集合对拍。"""
    if not os.path.isfile(path):
        raise ParityFail(f"失败明细转储不存在：{path}")
    keys: list[str] = []
    with open(path, "r", encoding="utf-8", errors="replace") as f:
        for raw in f:
            key = raw.split("\t", 1)[0].strip().replace("\\", "/")
            if key:
                keys.append(key)
    return keys


def dump_kotlin_failure_keys(java: str, classpath: str, corpus: str,
                             out_tsv: str, work_dir: str) -> list[str]:
    """用只读 Java 观测器导 Kotlin 完整失败表；parity 两腿都失败时证同一集合。

    编译器本体不改：观测器只调现有 CorpusCompile.compile 并把 CompileFailure 写成 TSV。
    """
    source = os.path.join(RS_DIR, "parity", "DumpFailures.java")
    if not os.path.isfile(source):
        raise EnvError(f"缺 Kotlin 失败表观测器源码：{source}")
    javac = os.path.join(os.path.dirname(java), "javac" + (".exe" if os.name == "nt" else ""))
    if not os.path.isfile(javac):
        raise EnvError(f"找不到 javac（观测器需要 JDK）：{javac}")
    classes = os.path.join(work_dir, "kotlin-failure-dump-classes")
    os.makedirs(classes, exist_ok=True)
    c = run_capture([javac, "-encoding", "UTF-8", "-cp", classpath, "-d", classes, source],
                    cwd=APP_ROOT)
    if c.returncode != 0:
        raise ParityFail(
            f"Kotlin 失败表观测器编译失败（rc={c.returncode}）：\n"
            + tail(decode(c.stdout) + decode(c.stderr))
        )
    cp = classes + SEPARATOR + classpath
    argv = [java, COMPILE_HEAP_OPT, "-Dfile.encoding=UTF-8",
            "-Dsun.stdout.encoding=UTF-8", "-Dsun.stderr.encoding=UTF-8",
            "-cp", cp, "DumpFailures", corpus, out_tsv]
    r = run_capture(argv, cwd=APP_ROOT)
    if r.returncode != 0 or not os.path.isfile(out_tsv):
        raise ParityFail(
            f"Kotlin 失败表观测器运行失败（rc={r.returncode}）：\n"
            + tail(decode(r.stdout) + decode(r.stderr))
        )
    return read_failure_keys(out_tsv)


def compare_failure_key_sets(kotlin_keys: list[str], rust_keys: list[str]) -> dict:
    """完整失败键集合逐项对拍；集合不等即红，不给「条数相同」放行。"""
    ks, rs = set(kotlin_keys), set(rust_keys)
    only_k = sorted(ks - rs)
    only_r = sorted(rs - ks)
    if ks != rs or len(kotlin_keys) != len(rust_keys):
        raise ParityFail(
            "双侧失败明细集合不等（同条数不算绿）："
            f"Kotlin {len(kotlin_keys)} 条 / {len(ks)} 键；"
            f"Rust {len(rust_keys)} 条 / {len(rs)} 键；"
            f"仅 Kotlin {len(only_k)} 键 / 仅 Rust {len(only_r)} 键\n"
            f"  仅 Kotlin 样本：{only_k[:12]}\n"
            f"  仅 Rust   样本：{only_r[:12]}"
        )
    return {
        "equal": True,
        "count": len(kotlin_keys),
        "unique_keys": len(ks),
        "only_kotlin": [],
        "only_rust": [],
    }


_COMPILER_META_PREFIXES = ("compiler-digest ", "compiler-sources ")


def normalize_manifest_semantic(text: str) -> tuple[list[str], list[str], list[str]]:
    """把 manifest 归一到对拍可承诺的语义面。

    允许变化的只有：
    * `compiler-digest` / `compiler-sources`：两套编译器的身份与源列表天然不同；
    * `degraded ...` 的诊断正文：Kotlin 用语句码（SIF）、列 -1，Rust 用类名
      （IfStmt）、列 0；同一失败点的 `file:line` 与顺序必须一致。
    其余行（source 清单与 sha、source-files、容器/格式字段、degraded-slices 计数、
    native-plugins、const-overrides）全部逐字比对。
    """
    normalized: list[str] = []
    degraded_keys: list[str] = []
    source_lines: list[str] = []
    for line in text.splitlines():
        if line.startswith(_COMPILER_META_PREFIXES):
            normalized.append(line.split(" ", 1)[0] + " <compiler-meta>")
        elif line.startswith("degraded "):
            m = _DEGRADED_LINE.match(line)
            if not m:
                normalized.append(line)
            else:
                key = m.group(1).replace("\\", "/")
                degraded_keys.append(key)
                normalized.append(f"degraded {key} <diagnostic>")
        else:
            if line.startswith("source "):
                source_lines.append(line)
            normalized.append(line)
    return normalized, degraded_keys, source_lines


# ---------------------------------------------------------------- 两腿

def kotlin_compile_leg(java: str, classpath: str, corpus: str, out: str,
                       limit: str | None, tag: str, *,
                       mode: str | None = None,
                       allow_parse_failures: str | None = None,
                       collect: bool = False):
    argv = [java, COMPILE_HEAP_OPT, *JVM_OPTS, "-cp", classpath, MAIN_CLASS,
            "compile", "--corpus", corpus, "--out", out]
    if limit:
        argv += ["--limit", limit]
    if mode:
        argv += ["--mode", mode]
    if allow_parse_failures:
        argv += ["--allow-parse-failures", allow_parse_failures]
    t0 = time.time()
    r = run_capture(argv, cwd=APP_ROOT)
    dt = time.time() - t0
    log(f"[{tag}] Kotlin 腿 rc={r.returncode} 用时 {dt:.1f}s")
    if r.returncode != 0 and not collect:
        summary = failure_summary(decode(r.stdout), decode(r.stderr))
        raise ParityFail(
            f"Kotlin 腿退出码 {r.returncode}（期望 0）。"
            + (f"\n关键读数 ↓\n{summary}" if summary else "")
            + f"\nstderr 尾部 ↓\n{tail(decode(r.stderr))}"
        )
    if collect:
        return r.returncode, decode(r.stdout), decode(r.stderr)
    return None


def rust_compile_leg(exe: str, classpath: str, corpus: str, out: str,
                     limit: str | None, tag: str, *,
                     mode: str | None = None,
                     allow_parse_failures: str | None = None,
                     collect: bool = False,
                     extra_env: dict[str, str] | None = None):
    argv = [exe, "compile", "--corpus", corpus, "--out", out]
    if limit:
        argv += ["--limit", limit]
    if mode:
        argv += ["--mode", mode]
    if allow_parse_failures:
        argv += ["--allow-parse-failures", allow_parse_failures]
    env = dict(os.environ)
    env["ERBCC_CLASSPATH"] = classpath   # 档 1 直接串：两腿吃同一份 classpath 内容
    if extra_env:
        env.update(extra_env)
    t0 = time.time()
    r = subprocess.run(argv, cwd=APP_ROOT, capture_output=True, env=env)
    dt = time.time() - t0
    log(f"[{tag}] Rust 腿 rc={r.returncode} 用时 {dt:.1f}s")
    if r.returncode != 0 and not collect:
        summary = failure_summary(decode(r.stdout), decode(r.stderr))
        raise ParityFail(
            f"Rust 腿退出码 {r.returncode}（期望 0）。"
            + (f"\n关键读数 ↓\n{summary}" if summary else "")
            + f"\nstderr 尾部 ↓\n{tail(decode(r.stderr))}"
        )
    if collect:
        return r.returncode, decode(r.stdout), decode(r.stderr)
    return None


def native_stmt_idx_leg(stmt_exe: str, out_dir: str, tag: str) -> None:
    """--native 腿：program.stmt.idx 改由 Rust 自产，其余三件仍是 Kotlin 桥产物。

    Rust 侧车生产者（src/cmd/stmtidx.rs → sidecars::stmt_idx_from_container）decode 桥产出的
    program.erbc，用 ir::encode_stmt_records 重编码段 3 记录区并写侧车头，全程不过 JVM。
    所以本腿能自证的边界只有这一件：program.erbc / program.meta / manifest.txt 由桥产出，
    报告里必须如实写成「native=stmt.idx only」，不许含糊成「四件套全自产」。

    两条闸，任一不过就抛 ParityFail（退 1），**绝不回落桥写副本**：
    ① stmt-idx 自己退非零（它内部比对产物目录里已有的桥写副本，不等即 1）；
    ② 脚本侧独立再比一次备份与新文件的原始字节 —— 不依赖工具的自我报告。
    """
    artifact_dir = os.path.join(out_dir, ERBC_DIR)
    erbc = os.path.join(artifact_dir, "program.erbc")
    idx = os.path.join(artifact_dir, "program.stmt.idx")
    keep = os.path.join(out_dir, "program.stmt.idx.kernel-bridge")   # erbc.v1 之外，不污染四件套
    log(f"[{tag}] native 口径：仅 program.stmt.idx 由 Rust 自产（stmt-idx 从同容器派生）；"
        f"program.erbc / program.meta / manifest.txt 仍由 Kotlin 桥产出")
    if not os.path.isfile(erbc):
        raise ParityFail(f"--native 需要 Rust 腿的容器：{erbc} 不存在（不许回落桥接）")
    if not os.path.isfile(idx):
        raise ParityFail(f"--native 需要桥写副本作对照：{idx} 不存在（不许回落桥接）")
    shutil.copyfile(idx, keep)
    t0 = time.time()
    r = run_capture([stmt_exe, artifact_dir, "--out", artifact_dir], cwd=APP_ROOT)
    dt = time.time() - t0
    out_text = decode(r.stdout) + decode(r.stderr)
    log(f"[{tag}] stmt-idx rc={r.returncode} 用时 {dt:.1f}s（目录模式：默认对账 program.stmt.idx）")
    for line in [l for l in out_text.splitlines() if l.strip()]:
        log(f"  {line}")
    if r.returncode != 0:
        raise ParityFail(
            f"Rust 自产 program.stmt.idx 失败或与桥写副本不等（rc={r.returncode}，期望 0）：\n"
            + tail(out_text)
        )
    if not os.path.isfile(idx):
        raise ParityFail(f"stmt-idx 退 0 却没写出 {idx}")
    n_size, n_sha = sha256_file(idx)
    b_size, b_sha = sha256_file(keep)
    if n_sha != b_sha:
        with open(keep, "rb") as fa, open(idx, "rb") as fb:
            a, b = fa.read(), fb.read()
        raise ParityFail(
            "Rust 自产 program.stmt.idx 与桥写副本不等："
            f"桥写 {b_size} B {b_sha[:16]}… / 自产 {n_size} B {n_sha[:16]}…，"
            f"首个字节差在偏移 {first_byte_diff(a, b)}"
        )
    log(f"[{tag}] native 自产 vs 桥写（同容器、脚本侧独立比字节）：相同 {n_size} B {n_sha[:16]}…")
    log(f"[{tag}] 桥写副本留档：{keep}")


def fake_compile_leg(fake_exe: str, corpus: str, out: str) -> None:
    """selftest 用：跑「假 Rust 腿」（bat → python 脚本，从 FAKE_RUST_LEG_SRC 拷贝产物），
    只验证整条 parity 命令链路不吃被篡改的腿。假腿脚本自己读 FAKE_RUST_LEG_SRC 环境变量。"""
    r = subprocess.run([fake_exe, "compile", "--corpus", corpus, "--out", out],
                       cwd=APP_ROOT, capture_output=True)
    if r.returncode != 0:
        raise ParityFail(f"假 Rust 腿自己没跑起来（rc={r.returncode}）：\n{tail(decode(r.stderr))}")


# ---------------------------------------------------------------- 比较

def four_piece(dir_: str) -> list[tuple[str, int, str, bytes | None]]:
    rows = []
    for name in FOUR:
        p = os.path.join(dir_, ERBC_DIR, name)
        if not os.path.isfile(p):
            rows.append((name, -1, f"<缺失 {p}>", None))
        else:
            size, sha = sha256_file(p)
            rows.append((name, size, sha, None))
    return rows


def first_byte_diff(a: bytes, b: bytes) -> int:
    n = min(len(a), len(b))
    for i in range(n):
        if a[i] != b[i]:
            return i
    return n if len(a) != len(b) else -1


def firstdiff_exe() -> str | None:
    """`firstdiff` 二进制的落点（Cargo release 目录，与 semdiff/erbcc 同处）。

    没有就说清楚怎么产（`cargo build --release --bin firstdiff`），不静默降级成
    「只报字节偏移」——降级会让调用方以为拿到了定位。
    """
    for cand in (
        os.path.join(RS_DIR, "target", "release", "firstdiff.exe"),
        os.path.join(RS_DIR, "target", "release", "firstdiff"),
    ):
        if os.path.isfile(cand):
            return cand
    return None


def describe_first_diff(kotlin_dir: str, rust_dir: str) -> str:
    """对不等的两腿产物跑 `firstdiff`，把「段/函数/pc/行/两侧指令字」拼进失败信息。"""
    exe = firstdiff_exe()
    if not exe:
        return ("\n  首个差异定位需要 firstdiff：cargo build --release --bin firstdiff"
                "（tools/erbcc-rs）")
    r = run_capture([exe, kotlin_dir, rust_dir], cwd=APP_ROOT)
    text = (decode(r.stdout) + decode(r.stderr)).strip()
    if not text:
        return f"\n  firstdiff 退出码 {r.returncode} 且无输出"
    return "\n" + "\n".join("  " + line for line in text.splitlines())


def compare_manifest_semantic(kotlin_dir: str, rust_dir: str) -> dict:
    """manifest 语义对拍：同源文件清单 / 同失败集合 / 同降级片段顺序。

    返回可写入报告的读数字典；首次语义差异抛 ParityFail。
    """
    kp = os.path.join(kotlin_dir, ERBC_DIR, "manifest.txt")
    rp = os.path.join(rust_dir, ERBC_DIR, "manifest.txt")
    ktext = open(kp, "r", encoding="utf-8").read()
    rtext = open(rp, "r", encoding="utf-8").read()
    kn, kd, ks = normalize_manifest_semantic(ktext)
    rn, rd, rs = normalize_manifest_semantic(rtext)
    if len(kn) != len(rn):
        raise ParityFail(
            f"manifest 语义行数不等：Kotlin {len(kn)} 行 / Rust {len(rn)} 行"
        )
    first = next((i for i, (a, b) in enumerate(zip(kn, rn)) if a != b), None)
    if first is not None:
        raise ParityFail(
            "manifest 语义差异（非白名单元数据/降级诊断）："
            f"第 {first + 1} 行\n  Kotlin={kn[first][:240]}\n  Rust  ={rn[first][:240]}"
        )
    if kd != rd:
        missing_in_rust = sorted(set(kd) - set(rd))
        missing_in_kotlin = sorted(set(rd) - set(kd))
        raise ParityFail(
            "manifest 降级失败/片段集合不等："
            f"Kotlin {len(kd)} 条 / Rust {len(rd)} 条；"
            f"Rust 缺 {len(missing_in_rust)}，Kotlin 缺 {len(missing_in_kotlin)}；"
            f"样例行 Rust 缺={missing_in_rust[:3]} Kotlin 缺={missing_in_kotlin[:3]}"
        )
    return {
        "source_files": len(ks),
        "degraded_entries": len(kd),
        "unique_degraded_entries": len(set(kd)),
        "lines": len(kn),
        "sources_equal": ks == rs,
        "degraded_order_equal": kd == rd,
        "normalized_equal": True,
    }


def compare_dirs(kotlin_dir: str, rust_dir: str, expect_file: str | None,
                 first_diff: bool = False, semantic_manifest: bool = False) -> dict:
    """四件套逐个 sha256 全等 + 可选 --expect 登记对照；红则抛 ParityFail（点名首个差异）。
     `first_diff=True` 时再叠一层 `firstdiff` 定位（段/函数/pc/行/两侧指令字）。
     `semantic_manifest=True` 时仅 manifest 走语义对拍（另三件仍逐字节全等）。
    """
    ka_rows = four_piece(kotlin_dir)
    ra_rows = four_piece(rust_dir)
    log("四件套读数（Kotlin 腿 vs Rust 腿）：")
    log(f"  {'文件':<18} {'字节':>10}  sha256（腿A == 腿B？）")
    diffs: list[str] = []
    diff_extra: dict[str, str] = {}
    semantic_info: dict | None = None
    for (name, ksize, ksha, _), (_, rsize, rsha, _) in zip(ka_rows, ra_rows):
        eq = ksha == rsha and ksize == rsize
        if not eq and semantic_manifest and name == "manifest.txt":
            try:
                semantic_info = compare_manifest_semantic(kotlin_dir, rust_dir)
                log(f"  {name:<18} {ksize:>10}  {ksha[:16]}…  SEMANTIC-OK "
                    f"（源 {semantic_info['source_files']} / 降级 {semantic_info['degraded_entries']}；"
                    f"字节差=编译器身份+诊断措辞）")
                continue
            except ParityFail as e:
                diff_extra[name] = str(e)
        log(f"  {name:<18} {ksize:>10}  {ksha[:16]}…  {'OK' if eq else f'DIFF 腿B={rsize} {rsha[:16]}…'}")
        if not eq:
            diffs.append(name)
    if diffs:
        first = diffs[0]
        kp = os.path.join(kotlin_dir, ERBC_DIR, first)
        rp = os.path.join(rust_dir, ERBC_DIR, first)
        detail = ""
        if os.path.isfile(kp) and os.path.isfile(rp):
            a = open(kp, "rb").read()
            b = open(rp, "rb").read()
            off = first_byte_diff(a, b)
            detail = f"；首个字节差在偏移 {off}（A 长 {len(a)} / B 长 {len(b)}）"
        locate = ""
        if first_diff:
            locate = describe_first_diff(kotlin_dir, rust_dir)
        semantic_note = f"\n  {diff_extra[first]}" if first in diff_extra else ""
        raise ParityFail(
            f"双跑不一致：{len(diffs)}/4 件不等，首个差异 = {first}{detail}{semantic_note}{locate}\n"
            f"  期望（Kotlin 腿）: {kp}\n  实际（Rust 腿）  : {rp}"
        )
    if expect_file:
        check_expect(expect_file, kotlin_dir)
    return {"semantic_manifest": semantic_info}


def parse_expect(path: str) -> list[tuple[str, int | None, str]]:
    out = []
    with open(path, "r", encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if not line or line.startswith("#"):
                continue
            parts = line.split()
            if len(parts) == 3:
                name, size, sha = parts
                out.append((name, int(size), sha))
            elif len(parts) == 2:
                out.append((parts[0], None, parts[1]))
            else:
                raise EnvError(f"--expect 行形状不认识（要 `name [bytes] sha256`）：{line}")
    return out


def check_expect(expect_file: str, leg_dir: str) -> None:
    """与登记 sha 对照（闸 4 复现判据）；对照的是「腿产物 vs 登记值」，两侧腿已先证明相等。"""
    bad = []
    for name, size, sha in parse_expect(expect_file):
        p = os.path.join(leg_dir, ERBC_DIR, name)
        if not os.path.isfile(p):
            bad.append(f"{name}: 产物缺失 {p}")
            continue
        got_size, got_sha = sha256_file(p)
        if got_sha != sha or (size is not None and got_size != size):
            bad.append(f"{name}: 登记 {size} {sha}，实际 {got_size} {got_sha}")
        else:
            log(f"  expect {name:<18} {got_size:>10}  {got_sha[:16]}…  OK（与登记一致）")
    if bad:
        raise ParityFail("与登记 sha 不一致：\n  " + "\n  ".join(bad))


# ---------------------------------------------------------------- parity 子命令

def write_json_report(path: str, report: dict) -> None:
    p = winpath(os.path.abspath(path))
    parent = os.path.dirname(p)
    if parent:
        os.makedirs(parent, exist_ok=True)
    with open(p, "w", encoding="utf-8", newline="\n") as f:
        json.dump(report, f, ensure_ascii=False, indent=2)
        f.write("\n")
    log(f"报告写出：{p}")


def cmd_parity(ns: argparse.Namespace) -> int:
    corpus = winpath(ns.corpus)
    if not os.path.isdir(corpus):
        raise EnvError(f"corpus 不是目录: {corpus}")
    mode = ns.mode
    allow_list = ns.allow_parse_failures
    if allow_list:
        allow_list = winpath(os.path.abspath(allow_list))
        if not os.path.isfile(allow_list):
            raise EnvError(f"--allow-parse-failures 不是文件: {allow_list}")
        if mode is None:
            mode = "compat"
    if mode == "compat" and not allow_list:
        raise EnvError("compat 模式必须带 --allow-parse-failures <清单文件>")
    if mode == "strict" and allow_list:
        raise EnvError("strict 模式不接受 --allow-parse-failures")
    base_out = winpath(ns.out) if ns.out else winpath(
        os.path.join(DRIVER_BUILD, time.strftime("%Y%m%d-%H%M%S"))
    )
    k_dir = os.path.join(base_out, "kotlin")
    r_dir = os.path.join(base_out, "rust")
    shutil.rmtree(base_out, ignore_errors=True)
    os.makedirs(k_dir)
    os.makedirs(r_dir)

    java = resolve_java()
    classpath, cp_origin = resolve_classpath(
        ns.classpath or ns.classpath_file or None
    )
    rust_exe = resolve_rust_exe(ns.rust_exe)
    if ns.native and ns.rust_exe and ns.rust_exe.lower().endswith(".bat"):
        # 假腿产物没有可自产的容器；放行等于让 --native 空转，按用法错退 2。
        raise EnvError("--native 不能与假腿（--rust-exe *.bat）同用")
    stmt_exe = resolve_stmt_idx_exe() if ns.native else None
    log(f"语料 = {corpus}")
    if mode:
        log(f"模式 = {mode}" + (f"；容错清单 = {allow_list}" if allow_list else ""))
    log(f"classpath：{cp_origin}")
    log(f"Rust CLI = {rust_exe}")
    if stmt_exe:
        log(f"--native 自产者（仅 program.stmt.idx）= {stmt_exe}")
    log(f"产物基准目录 = {base_out}（limit={ns.limit or '全量'}）")

    report: dict = {
        "tool": "erbcc_rs_parity.py parity",
        "corpus": corpus,
        "mode": mode or "compiler-default",
        "allow_parse_failures": allow_list,
        "limit": ns.limit,
        "out": base_out,
        "semantic_manifest_requested": bool(ns.semantic_manifest),
    }
    result_class = "UNKNOWN"
    failure_readings: dict = {}
    rust_dump = os.path.join(base_out, "rust-failures.tsv")
    kotlin_dump = os.path.join(base_out, "kotlin-failures.tsv")
    try:
        k_rc, k_out, k_err = kotlin_compile_leg(
            java, classpath, corpus, k_dir, ns.limit, "parity",
            mode=mode, allow_parse_failures=allow_list, collect=True)
        if ns.rust_exe and ns.rust_exe.lower().endswith(".bat"):
            fake_compile_leg(ns.rust_exe, corpus, r_dir)
            r_rc, r_out, r_err = 0, "", ""
        else:
            r_rc, r_out, r_err = rust_compile_leg(
                rust_exe, classpath, corpus, r_dir, ns.limit, "parity",
                mode=mode, allow_parse_failures=allow_list, collect=True,
                extra_env={"KOTERA_PARSE_FAILURE_DUMP": rust_dump})
        report["kotlin_rc"] = k_rc
        report["rust_rc"] = r_rc
        k_text = k_out + "\n" + k_err
        r_text = r_out + "\n" + r_err
        if k_rc != 0 or r_rc != 0:
            failure_readings = {
                "kotlin": parse_failure_readings(k_text),
                "rust": parse_failure_readings(r_text),
            }
            report["failure_readings"] = failure_readings
            if (k_rc != 0) != (r_rc != 0):
                side = "Kotlin" if k_rc != 0 else "Rust"
                other = "Rust" if k_rc != 0 else "Kotlin"
                raise ParityFail(
                    f"单侧失败（禁止当绿）：{side} rc={k_rc if k_rc != 0 else r_rc}，"
                    f"{other} rc=0。\n"
                    f"  Kotlin 关键读数：{failure_summary(k_out, k_err)}\n"
                    f"  Rust   关键读数：{failure_summary(r_out, r_err)}\n"
                    f"  Kotlin stderr 尾部：{tail(k_err)}\n"
                    f"  Rust   stderr 尾部：{tail(r_err)}"
                )
            kc = failure_readings["kotlin"]["failure_count"]
            rc_ = failure_readings["rust"]["failure_count"]
            kp = failure_readings["kotlin"]["parse_failures"]
            rp_ = failure_readings["rust"]["parse_failures"]
            equal = (kc is not None and kc == rc_
                     and (kp is None or rp_ is None or kp == rp_)
                     and k_rc == r_rc)
            if not equal:
                raise ParityFail(
                    "双侧均失败但失败读数不等（不是对等失败）："
                    f"Kotlin rc={k_rc} failures={kc} parse={kp}；"
                    f"Rust rc={r_rc} failures={rc_} parse={rp_}\n"
                    f"  Kotlin 关键读数：{failure_summary(k_out, k_err)}\n"
                    f"  Rust   关键读数：{failure_summary(r_out, r_err)}"
                )
            if not ns.allow_bilateral_failure:
                raise ParityFail(
                    "双侧均失败（默认仍红；用 --allow-bilateral-failure 才记为对等失败）："
                    f"Kotlin rc={k_rc} failures={kc} parse={kp}；"
                    f"Rust rc={r_rc} failures={rc_} parse={rp_}\n"
                    f"  Kotlin stderr 尾部：{tail(k_err)}\n"
                    f"  Rust   stderr 尾部：{tail(r_err)}"
                )
            # 「同一错误集合」必须有完整键集合，不只比日志里被截到 50 行的样本。
            # Kotlin 侧走只读观测器（不改编译器）；Rust 侧走 KOTERA_PARSE_FAILURE_DUMP。
            k_keys = dump_kotlin_failure_keys(
                java, classpath, corpus, kotlin_dump, base_out)
            r_keys = read_failure_keys(rust_dump)
            failure_parity = compare_failure_key_sets(k_keys, r_keys)
            result_class = "BILATERAL_FAIL_PARITY"
            report["result_class"] = result_class
            report["bilateral_failure"] = {
                "kotlin": failure_readings["kotlin"],
                "rust": failure_readings["rust"],
                "single_side_green": False,
                "failure_parity": failure_parity,
            }
            log(
                "双跑对拍：双侧对等拒绝（BILATERAL_FAIL_PARITY，不是编出产物）—— "
                f"Kotlin rc={k_rc} failures={kc} parse={kp}；Rust rc={r_rc} "
                f"failures={rc_} parse={rp_}；完整失败键集合相等 "
                f"{failure_parity['unique_keys']} 键 / {failure_parity['count']} 条"
                "（观测器与 KOTERA_PARSE_FAILURE_DUMP 全量导出，不依赖日志前 50 样本）"
            )
            report["four_piece"] = {"kotlin": four_piece(k_dir), "rust": four_piece(r_dir)}
            if ns.json_report:
                write_json_report(ns.json_report, report)
            return 0
        if stmt_exe:
            native_stmt_idx_leg(stmt_exe, r_dir, "parity")
            report["native"] = {"program.stmt.idx": "Rust self-produced; other three from Rust bridge"}
        cmp_info = compare_dirs(
            k_dir, r_dir, ns.expect, ns.first_diff, ns.semantic_manifest)
        result_class = ("SEMANTIC_MANIFEST_EXACT"
                        if cmp_info.get("semantic_manifest") else "FOUR_PIECE_EXACT")
        report["result_class"] = result_class
        report["manifest_semantic"] = cmp_info.get("semantic_manifest")
        report["four_piece"] = {"kotlin": four_piece(k_dir), "rust": four_piece(r_dir)}
        if ns.json_report:
            write_json_report(ns.json_report, report)
    finally:
        if ns.keep:
            log(f"--keep：产物留在 {base_out}")
        else:
            shutil.rmtree(base_out, ignore_errors=True)
            log(f"临时产物已删除：{base_out}")
    if ns.native:
        log("双跑对拍：绿（manifest 语义对拍；native=stmt.idx only —— "
            "program.erbc/program.meta/manifest.txt 仍由 Kotlin 桥产出）")
    elif result_class == "SEMANTIC_MANIFEST_EXACT":
        log("双跑对拍：绿（program.erbc / program.meta / program.stmt.idx 逐字节全等；"
            "manifest 语义对拍：源清单、失败集合、降级片段顺序一致，差值仅编译器身份与诊断措辞）")
    else:
        log("双跑对拍：绿（四件套 sha256 全等）")
    return 0


# ---------------------------------------------------------------- classpath 子命令

def run_gradle(args: list[str]) -> None:
    if not os.path.isfile(GRADLEW_BAT):
        raise EnvError(f"找不到 {GRADLEW_BAT}")
    argv = ["cmd.exe", "/c", GRADLEW_BAT, "--configure-on-demand", *args]
    log(f"[gradle] {' '.join(args)}")
    r = run_capture(argv, cwd=APP_ROOT)
    if r.returncode != 0:
        raise ParityFail(
            f"gradle 退出码 {r.returncode}：\n{tail(decode(r.stdout))}\n{tail(decode(r.stderr))}"
        )


def cmd_classpath(ns: argparse.Namespace) -> int:
    if not ns.no_build:
        run_gradle([":tools:erbcc:installDist"])
    if not os.path.isdir(INSTALL_LIB):
        raise EnvError(f"install 目录不存在：{INSTALL_LIB}（别加 --no-build，或先跑 {INSTALL_DIST_HINT}）")
    jars = sorted(
        os.path.join(INSTALL_LIB, n)
        for n in os.listdir(INSTALL_LIB)
        if n.endswith(".jar") and os.path.isfile(os.path.join(INSTALL_LIB, n))
    )
    if not jars:
        raise EnvError(f"{INSTALL_LIB} 里没有 jar：先跑 {INSTALL_DIST_HINT}")
    log(f"classpath 条目（{len(jars)} 枚，字典序）：")
    for j in jars:
        log(f"  {j}")
    if ns.mode == "direct":
        log("ERBCC_CLASSPATH 直接串（档 1 第二态）：")
        log(SEPARATOR.join(jars))
    else:
        out_file = ns.out_file or winpath(os.path.join(
            APP_ROOT, "tools", "erbcc", "build", "erbcc-rs-classpath.txt"))
        os.makedirs(os.path.dirname(out_file), exist_ok=True)
        with open(out_file, "w", encoding="utf-8", newline="\n") as f:
            f.write("\n".join(jars) + "\n")
        log(f"classpath 文件（档 1 第一态，多行）已写：{out_file}")
    log("接线：")
    if os.name == "nt":
        log('  cmd : set "ERBCC_CLASSPATH=' + (ns.out_file or winpath(os.path.join(
            APP_ROOT, "tools", "erbcc", "build", "erbcc-rs-classpath.txt"))) + '"'
            if ns.mode != "direct" else '  cmd : set "ERBCC_CLASSPATH=' + SEPARATOR.join(jars) + '"')
        log('  bash: export ERBCC_CLASSPATH="<上面那条的值>"')
    return 0


# ---------------------------------------------------------------- regen 子命令

def old_sha_map(paths: list[str]) -> dict[str, str]:
    m = {}
    for p in paths:
        if os.path.isfile(p):
            _, sha = sha256_file(p)
            m[p] = sha
    return m


def print_regen_table(rows: list[tuple[str, str, str, str]]) -> None:
    log()
    log(f"{'文件（相对 tests/data）':<58} {'旧 sha8':<10} {'新 sha8':<10} 判定")
    for rel, old, new, note in rows:
        status = "不变" if old == new else "已更新"
        log(f"{rel:<58} {old[:8]:<10} {new[:8]:<10} {status}{('；' + note) if note else ''}")
    log()


def manifest_path_only_change(old_text: str, new_text: str) -> tuple[bool, list[str]]:
    """新旧清单的行级差异是否只落在 `corpus-root` 这类含绝对路径的行上。"""
    old_lines = old_text.splitlines()
    new_lines = new_text.splitlines()
    changed = []
    for i in range(max(len(old_lines), len(new_lines))):
        a = old_lines[i] if i < len(old_lines) else "<无此行>"
        b = new_lines[i] if i < len(new_lines) else "<无此行>"
        if a != b:
            changed.append((i + 1, a, b))
    only_path = all(
        b.startswith("corpus-root ") or a.startswith("corpus-root ")
        for _, a, b in changed
    )
    return only_path, changed


def kotlin_check_leg(java: str, classpath: str, cwd: str, corpus: str,
                     out_dir: str) -> tuple[int, bytes, str]:
    argv = [java, *JVM_OPTS, "-cp", classpath, MAIN_CLASS,
            "check", "--corpus", corpus, "--out", out_dir]
    r = run_capture(argv, cwd=cwd)
    return r.returncode, r.stdout, decode(r.stderr)


def copy_tree(src: str, dst: str) -> None:
    os.makedirs(dst, exist_ok=True)
    for name in os.listdir(src):
        s = os.path.join(src, name)
        d = os.path.join(dst, name)
        if os.path.isdir(s):
            copy_tree(s, d)
        else:
            shutil.copy2(s, d)


def build_check_case(ws: str, case: str, erbc_src: str, corpus_src: str) -> None:
    """与 tests/freshness_parity.rs:55-97 的 build_case 同法（破坏方式是 Kotlin 用例的，不是自创）。"""
    cdir = os.path.join(ws, "cases", case)
    shutil.rmtree(cdir, ignore_errors=True)
    os.makedirs(cdir)
    copy_tree(erbc_src, os.path.join(cdir, ERBC_DIR))
    copy_tree(corpus_src, os.path.join(cdir, "corpus"))
    if case == "good":
        return
    if case == "source-changed":
        with open(os.path.join(cdir, "corpus", "01_main.ERB"), "wb") as f:
            f.write(SOURCE_CHANGED_BYTES)
        return
    if case == "truncated":
        p = os.path.join(cdir, ERBC_DIR, "program.erbc")
        data = open(p, "rb").read()
        keep = len(data) * 3 // 5
        with open(p, "wb") as f:
            f.write(data[:keep])
        log(f"  truncated：容器 {len(data)} 字节 → {keep} 字节（Kotlin 用例同式 size*3/5）")
        return
    if case == "no-digest-line":
        p = os.path.join(cdir, ERBC_DIR, "manifest.txt")
        text = open(p, "r", encoding="utf-8").read()
        kept = [l for l in text.splitlines()
                if not l.startswith("compiler-digest ") and not l.startswith("compiler-sources ")]
        with open(p, "w", encoding="utf-8", newline="\n") as f:
            f.write("\n".join(kept) + "\n")
        return
    raise EnvError(f"未知档位 {case}")


def fixture_from_stdout(raw: bytes, abs_out_dir: str, case: str) -> bytes:
    r"""Kotlin `println(summary)` 的原始 stdout → 入库 fixture 的形状（显式转换，逐条写明）：

    1. 尾部 `\r\n`（JVM println 的平台行分隔符）折成**无尾换行**；内部行分隔保持 `\n`
       （`ArtifactFreshness.kt:89-95` 的 summary 本就按 `\n` 连接）；
    2. 首行的 `<绝对 outDir>: ` 前缀替换为 `cases\\<档名>: ` —— 第一波入库档
       （如 `cases\good: 产物与语料/编译器一致…`）就是这么缩写的，让 fixture 不夹带
       产出机绝对路径；`freshness_parity.rs:107-129` 用 `split_once(": ")` 回读这段前缀
       再整体替换成实际目录，任何**只出现在首行开头**的串都能被它接受，这里沿用原约定。
       摘要正文（条数行、`KIND: detail`）不含路径，比对的是原文。
    """
    text = raw.decode("utf-8")
    text = text.replace("\r\n", "\n").rstrip("\n")
    prefix = os.path.normpath(os.path.abspath(abs_out_dir))
    if os.name == "nt":
        prefix = prefix.replace("/", "\\")
    head = prefix + ": "
    if not text.startswith(head):
        raise ParityFail(
            f"check 首行前缀不是「绝对 outDir: 」（Kotlin 侧行为变了？）：{text[:80]!r}"
        )
    text = os.path.join("cases", case) + ": " + text[len(head):]
    return text.encode("utf-8")


def regen_rust_manifest(java: str, classpath: str, dry: bool) -> list[tuple[str, str, str, str]]:
    """重生成 tests/data/rust-manifest：erbc.v1 四件套 + expected 八件套（Kotlin 真跑产出）。"""
    rows: list[tuple[str, str, str, str]] = []
    erbc_dir = os.path.join(MANIFEST_DATA, ERBC_DIR)
    exp_dir = os.path.join(MANIFEST_DATA, "expected")
    watched = [os.path.join(erbc_dir, n) for n in FOUR] + [
        os.path.join(exp_dir, f"check-{c}.{ext}")
        for c in CHECK_CASES for ext in ("stdout.bin", "rc")
    ]
    olds = old_sha_map(watched)

    work = os.path.join(DRIVER_BUILD, f"regen-manifest-{os.getpid()}")
    shutil.rmtree(work, ignore_errors=True)
    compile_out = os.path.join(work, "out")
    os.makedirs(compile_out)
    # ① 纯 Kotlin 腿真编译（基准必须是 Kotlin 工具链产的，Rust 腿不参与基准产出）
    kotlin_compile_leg(java, classpath, winpath(SMALL_CORPUS), winpath(compile_out), None, "regen-manifest")
    new_manifest_p = os.path.join(compile_out, ERBC_DIR, "manifest.txt")
    note = ""
    if os.path.isfile(new_manifest_p) and os.path.isfile(os.path.join(erbc_dir, "manifest.txt")):
        old_text = open(os.path.join(erbc_dir, "manifest.txt"), "r", encoding="utf-8").read()
        new_text = open(new_manifest_p, "r", encoding="utf-8").read()
        only_path, changed = manifest_path_only_change(old_text, new_text)
        if changed:
            first = changed[0]
            if only_path:
                note = f"差异 {len(changed)} 行，全部是 corpus-root 路径行"
            else:
                note = (f"差异 {len(changed)} 行且含非路径行（第一处第 {first[0]} 行："
                        f"旧 `{first[1][:60]}` → 新 `{first[2][:60]}`）—— 这是编译器真变了，不是换机")
    for name in FOUR:
        src = os.path.join(compile_out, ERBC_DIR, name)
        dst = os.path.join(erbc_dir, name)
        _, new_sha = sha256_file(src)
        rows.append((f"rust-manifest/{ERBC_DIR}/{name}", olds.get(dst, "<无>"), new_sha,
                     note if name == "manifest.txt" else ""))
        if not dry:
            os.makedirs(erbc_dir, exist_ok=True)
            shutil.copy2(src, dst)

    # ② expected 八件套：基于**刚落的** erbc.v1 重搭四档（与 freshness_parity 的 build_case 同源）
    ws = os.path.join(work, "workspace")
    os.makedirs(ws)
    src_erbc = os.path.join(compile_out, ERBC_DIR)   # 干跑时基准目录没动，新档一律出自临时产物
    for case in CHECK_CASES:
        build_check_case(ws, case, src_erbc, SMALL_CORPUS)
        case_dir = os.path.join(ws, "cases", case)
        rc, stdout_b, stderr_tail = kotlin_check_leg(
            java, classpath, cwd=ws,
            corpus=os.path.join("cases", case, "corpus"),
            out_dir=os.path.join("cases", case),
        )
        payload = fixture_from_stdout(stdout_b, case_dir, case)
        exp_bin = os.path.join(exp_dir, f"check-{case}.stdout.bin")
        exp_rc = os.path.join(exp_dir, f"check-{case}.rc")
        new_sha = sha256_bytes(payload)
        rows.append((f"rust-manifest/expected/check-{case}.stdout.bin",
                     olds.get(exp_bin, "<无>"), new_sha, f"rc={rc}"))
        rows.append((f"rust-manifest/expected/check-{case}.rc",
                     olds.get(exp_rc, "<无>"), sha256_bytes(f"{rc}\n".encode()), ""))
        if rc not in (0, 1):
            log(f"  警告：档 {case} 退出码 {rc} 不在 0/1 契约内（Main.kt:422），先看 stderr：{tail(stderr_tail)}")
        if not dry:
            os.makedirs(exp_dir, exist_ok=True)
            with open(exp_bin, "wb") as f:
                f.write(payload)
            with open(exp_rc, "w", encoding="utf-8", newline="\n") as f:
                f.write(f"{rc}\n")
    shutil.rmtree(work, ignore_errors=True)
    return rows


def regen_rust_kernel(java: str, classpath: str, dry: bool, use_cli: bool) -> list[tuple[str, str, str, str]]:
    """重生成 tests/data/rust-kernel/parity-baseline-sha256.txt（产法照该文件头注：compileCorpus）。"""
    rows: list[tuple[str, str, str, str]] = []
    olds = old_sha_map([KERNEL_BASELINE])
    work = os.path.join(DRIVER_BUILD, f"regen-kernel-{os.getpid()}")
    shutil.rmtree(work, ignore_errors=True)
    game = os.path.join(work, "game")
    erb = os.path.join(game, "ERB")
    os.makedirs(erb)
    os.makedirs(os.path.join(game, "CSV"))
    for name in GOLDEN_NAMES:
        s = os.path.join(GOLDEN_DIR, name)
        if not os.path.isfile(s):
            raise EnvError(f"金标 fixture 缺失：{s}")
        d = os.path.join(erb, name.replace("GOLDEN_", "PARITY_"))
        shutil.copy2(s, d)
        ss, ds = sha256_file(s)[1], sha256_file(d)[1]
        if ss != ds:
            raise ParityFail(f"副本 {name} 与 fixture 不同字节（对拍的是两份语料了）")
    out_dir = os.path.join(work, "out")
    os.makedirs(out_dir)
    if use_cli:
        kotlin_compile_leg(java, classpath, winpath(erb), winpath(out_dir), None, "regen-kernel(cli)")
    else:
        run_gradle([":tools:erbcc:compileCorpus",
                    f"-Pcorpus={winpath(erb)}", f"-Pout={winpath(out_dir)}"])
    new_lines = []
    for name in THREE:
        p = os.path.join(out_dir, ERBC_DIR, name)
        if not os.path.isfile(p):
            raise ParityFail(f"compileCorpus 产物缺 {p}")
        size, sha = sha256_file(p)
        new_lines.append(f"{ERBC_DIR}/{name} {size} {sha}")
    old_text = open(KERNEL_BASELINE, "r", encoding="utf-8").read() if os.path.isfile(KERNEL_BASELINE) else ""
    old_data = [l for l in old_text.splitlines() if l and not l.startswith("#")]
    for i, line in enumerate(new_lines):
        old_line = old_data[i] if i < len(old_data) else "<无>"
        old_sha = old_line.split()[-1] if old_line != "<无>" else "<无>"
        rows.append((f"rust-kernel/{line.split()[0]}", old_sha, line.split()[-1], ""))
    if not dry:
        header = [l for l in old_text.splitlines()
                  if l.startswith("#") and not l.startswith("# 最近一次重生成")]
        stamp = (f"# 最近一次重生成：{time.strftime('%Y-%m-%d %H:%M:%S')} · "
                 f"python devtools/erbcc_rs_parity.py regen --lane rust-kernel"
                 + ("（--use-cli-kotlin，未走 Gradle 腿）" if use_cli else ""))
        with open(KERNEL_BASELINE, "w", encoding="utf-8", newline="\n") as f:
            f.write("\n".join(header) + "\n" + stamp + "\n")
            f.write("\n".join(new_lines) + "\n")
    shutil.rmtree(work, ignore_errors=True)
    return rows


REGEN_LINE = re.compile(r"^ERBCC_RS_REGEN\|([^|]+)\|(\d+)\|([0-9a-f]{64})$")


def roundtrip_tsv_diff_note(old_bytes: bytes | None, new_bytes: bytes) -> str:
    """明细 TSV 的新旧行级差异判定（「仅 corpus-root 路径行」那套口径在本路的对应物）：
    五列全是判据名/读数/哈希 ⇒ 差异只可能来自编译器输出；按行点名差在哪几条判据上。"""
    if old_bytes is None:
        return "新增基准"
    old_lines = old_bytes.decode("utf-8", errors="replace").splitlines()
    new_lines = new_bytes.decode("utf-8", errors="replace").splitlines()
    names = []
    for i in range(max(len(old_lines), len(new_lines))):
        a = old_lines[i] if i < len(old_lines) else "<无此行>"
        b = new_lines[i] if i < len(new_lines) else "<无此行>"
        if a != b:
            cols = a.split("\t")
            names.append(cols[1] if len(cols) >= 2 else f"第 {i + 1} 行")
    if not names:
        return "行同级但字节差（行终止符/编码）"
    if all(n == "meta.program-sha256" for n in names):
        return "差异仅 meta.program-sha256 摘要行（容器字节随编译器变）"
    head = "、".join(names[:6])
    return f"差异判据 {len(names)} 行（{head}{' 等' if len(names) > 6 else ''}）—— 编译器输出真变了，不是换机"


def regen_rust_roundtrip(classpath: str, dry: bool) -> list[tuple[str, str, str, str]]:
    """重生成 tests/data/rust-roundtrip：点名跑 cargo 侧的开关格（真 Kotlin 腿现跑写盘），
    本函数只负责调用、解析读数行与**校验落盘** —— 基准字节一个都不由 python 拼装。"""
    cargo = shutil.which("cargo")
    if not cargo:
        raise EnvError("找不到 cargo：rust-roundtrip 档的产出方是 cargo test，需要 Rust 工具链在 PATH")
    test_src = os.path.join(RS_DIR, "tests", "roundtrip_parity.rs")
    if not os.path.isfile(test_src):
        raise EnvError(f"缺 {test_src}：rust-roundtrip 基准由该文件的 {ROUNDTRIP_TEST} 格现产")
    watched = [os.path.join(ROUNDTRIP_DATA, rel.replace("/", os.sep)) for rel in ROUNDTRIP_FILES]
    olds = old_sha_map(watched)
    old_texts = {}
    for rel, p in zip(ROUNDTRIP_FILES, watched):
        if os.path.isfile(p):
            old_texts[rel] = open(p, "rb").read()   # 写盘前先把旧字节留底，供差异判定

    env = dict(os.environ)
    env["ERBCC_RS_REGEN_ROUNDTRIP"] = "dry" if dry else "1"
    env["ERBCC_CLASSPATH"] = classpath             # 档 1 直接串（文件态会被 Kotlin 腿当主类路径，假红）
    argv = [cargo, "test", "--test", "roundtrip_parity", "--", "--exact", ROUNDTRIP_TEST, "--nocapture"]
    log(f"[regen-roundtrip] {' '.join(argv[:4])} … -- --exact {ROUNDTRIP_TEST} "
        f"（ERBCC_RS_REGEN_ROUNDTRIP={env['ERBCC_RS_REGEN_ROUNDTRIP']}）")
    # 不走 run_capture：它不透传 env，而 regen 开关必须随 cargo 进到测试子进程里
    r = subprocess.run(argv, cwd=RS_DIR, capture_output=True, env=env)
    out_text = decode(r.stdout) + decode(r.stderr)
    if r.returncode != 0:
        raise ParityFail(
            f"regen Kotlin 腿没跑成（cargo rc={r.returncode}）—— 半成品基准不落盘。输出尾部 ↓\n{tail(out_text, 25)}"
        )
    seen: dict[str, tuple[int, str]] = {}
    for line in out_text.splitlines():
        m = REGEN_LINE.match(line.strip())
        if not m:
            continue
        rel, size, sha = m.group(1), int(m.group(2)), m.group(3)
        if rel in seen:
            raise ParityFail(f"regen 读数行重复：{rel}")
        if size == 0:
            raise ParityFail(f"regen 防空转：{rel} 现跑产出 0 字节")
        seen[rel] = (size, sha)
    missing = [rel for rel in ROUNDTRIP_FILES if rel not in seen]
    extra = sorted(set(seen) - set(ROUNDTRIP_FILES))
    if missing or extra:
        raise ParityFail(
            f"regen 必须成套产出 10 件（缺 {missing or '无'}；多 {extra or '无'}）—— "
            f"三件套半套写盘禁止"
        )
    rows: list[tuple[str, str, str, str]] = []
    for rel in ROUNDTRIP_FILES:
        p = os.path.join(ROUNDTRIP_DATA, rel.replace("/", os.sep))
        size, sha = seen[rel]
        old = olds.get(p, "<无>")
        note = ""
        if not dry:
            if not os.path.isfile(p):
                raise ParityFail(f"cargo 报写了 {rel} 但盘上没有：{p}（落盘校验失败）")
            got_size, got_sha = sha256_file(p)
            if (got_size, got_sha) != (size, sha):
                raise ParityFail(
                    f"{rel} 落盘字节与 cargo 读数不等（打印 {size} {sha}，实际 {got_size} {got_sha}）"
                )
            if sha != old and rel.endswith(".tsv") and old_texts.get(rel) is not None:
                note = roundtrip_tsv_diff_note(old_texts[rel], open(p, "rb").read())
        rows.append((f"rust-roundtrip/{rel}", old, sha, note))
    log(f"rust-roundtrip：{len(rows)} 件基准全部出自真 Kotlin 腿"
        + ("（dry，未写盘）" if dry else "，cargo 侧写盘后 python 已逐件回读校验"))
    return rows


# 本机全量基准（在 `build/` 里，gitignore 面）：`tests/digest_parity.rs` /
# `tests/freshness_parity.rs` 的「第二读数」缺档时自动 SKIP，所以它红不红与入库闸无关，
# 但它钉的是 Kotlin 真跑的读数 —— 编译器一变就作废，作废就得重录。
FULL_BASELINE_DIR = os.path.join(RS_DIR, "build", "baseline", "full")
FULL_CHECK_BIN = os.path.join(RS_DIR, "build", "baseline", "expected-full-check.bin")


def regen_rust_full(java: str, classpath: str, dry: bool) -> list[tuple[str, str, str, str]]:
    """重录**本机**全量基准：`compileCorpus` 全量腿 + Kotlin `check` 的原始 stdout。

    两个实测坑在这里挡住（2026-11-01 收编 1101 挖虫波时各踩一次）：
    - `-Pout`/`-Pcorpus` 是**相对 `:tools:erbcc` 工程目录**解析的 —— 给相对 `-Pout` 会落成
      `tools/erbcc/tools/erbcc-rs/build/...`，得手动搬。这里一律先 `abspath` 再 `winpath`。
    - Windows 上 Kotlin 的 stdout 结尾带 `\r\n`，而 `full_corpus_artifact_verdict_matches_kotlin`
      拿 `report.summary()`（无结尾换行）逐字节比 —— 不剥掉就差一个换行红。
    """
    corpus = os.environ.get("KOTERA_CORPUS", "").strip()
    if not corpus:
        raise EnvError("全量档要 KOTERA_CORPUS，且必须指到语料的 ERB 子树（指游戏根会把教程 "
                       "ERB/ERH 一起扫进清单，与基线 3971 口径不可比）")
    corpus_abs = winpath(os.path.abspath(corpus))
    if not os.path.isdir(corpus_abs):
        raise EnvError(f"KOTERA_CORPUS 不是目录：{corpus_abs}")
    out_dir = winpath(FULL_BASELINE_DIR)
    bin_path = winpath(FULL_CHECK_BIN)
    recorded = [os.path.join(out_dir, ERBC_DIR, n) for n in FOUR] + [bin_path]
    olds = old_sha_map(recorded)
    if dry:
        for p in recorded:
            rel = display_rel(p)
            log(f"dry-run：{rel} 现值 {olds.get(p, '<无>')[:8]}（全量档要真跑 ~80 s，不预判）")
        return []
    run_gradle([":tools:erbcc:compileCorpus", f"-Pcorpus={corpus_abs}", f"-Pout={out_dir}"])
    rows: list[tuple[str, str, str, str]] = []
    for name in FOUR:
        p = os.path.join(out_dir, ERBC_DIR, name)
        if not os.path.isfile(p):
            raise ParityFail(f"全量腿没落出 {p}")
        size, sha = sha256_file(p)
        rows.append((display_rel(p), olds.get(p, "<无>"), sha, f"{size} 字节 · 本机基准，不入库"))
    rc, raw, err = kotlin_check_leg(java, classpath, APP_ROOT, corpus_abs, out_dir)
    if rc != 0:
        raise ParityFail(f"Kotlin check 全量腿 rc={rc}：\n{tail(err)}")
    raw = raw.rstrip(b"\r\n")        # 见 docstring：summary 无结尾换行
    sha = sha256_bytes(raw)
    os.makedirs(os.path.dirname(bin_path), exist_ok=True)
    with open(bin_path, "wb") as f:
        f.write(raw)
    rows.append((display_rel(bin_path), olds.get(bin_path, "<无>"), sha,
                 "Kotlin check 真跑 stdout（已剥结尾 \\r\\n）"))
    log(f"全量基准落点：{out_dir}")
    return rows


def display_rel(path: str) -> str:
    """表格里显示成相对 `tools/erbcc-rs` 的路径（全量基准不在 tests/data 下）。"""
    try:
        return os.path.relpath(path, RS_DIR).replace("\\", "/")
    except ValueError:
        return path


def cmd_regen(ns: argparse.Namespace) -> int:
    java = resolve_java()
    classpath, cp_origin = resolve_classpath(ns.classpath or None)
    log(f"classpath：{cp_origin}")
    all_rows: list[tuple[str, str, str, str]] = []
    if ns.lane in ("all", "rust-manifest"):
        all_rows += regen_rust_manifest(java, classpath, ns.dry_run)
    if ns.lane in ("all", "rust-kernel"):
        all_rows += regen_rust_kernel(java, classpath, ns.dry_run, ns.use_cli_kotlin)
    if ns.lane in ("all", "rust-roundtrip"):
        all_rows += regen_rust_roundtrip(classpath, ns.dry_run)
    if ns.lane == "rust-full":
        all_rows += regen_rust_full(java, classpath, ns.dry_run)
    print_regen_table(all_rows)
    changed = [r for r in all_rows if r[1] != r[2]]
    if ns.dry_run and ns.lane == "rust-full":
        pass
    elif ns.dry_run:
        log(f"dry-run：{len(changed)} 个文件会与现状不同（未写盘）。")
    else:
        log(f"重生成完成：{len(all_rows)} 个基准文件写回，其中 {len(changed)} 个内容有变。")
        log("下一步（闸 2 的实质自证）：cd tools/erbcc-rs && cargo test --test digest_parity "
            "--test manifest_parity --test freshness_parity   # 期望 17/0，且上表全部「不变」或「仅路径行」")
        if ns.lane in ("all", "rust-roundtrip"):
            log("下一步（rust-roundtrip 自证）：cd tools/erbcc-rs && cargo test --test roundtrip_parity "
                "  # 期望 17/0（16 格入库闸 + 开关格未置位自跳过），且上表 tamper 三件套**成套**「不变」")
        if ns.lane in ("all", "rust-manifest", "rust-kernel", "rust-roundtrip"):
            log("提醒：`compiler-digest` 变了 ⇒ 本机全量基准（gitignore 面）同样作废，"
                "还要补跑 `regen --lane rust-full`（约 80 s，显式档，不在 all 里），否则 "
                "`freshness_parity::full_corpus_artifact_verdict_matches_kotlin` 差一个旧 digest 红。")
    return 0


# ---------------------------------------------------------------- selftest（反向证明）

FAKE_RUST_LEG_PY = """\
import os, shutil, sys
# 假 Rust 腿：把 FAKE_RUST_LEG_SRC/erbc.v1 整包拷进 --out/erbc.v1，退 0。
# 篡改在自测里**事前**做进源目录，本脚本只拷贝 —— 模拟「Rust 腿产出与 Kotlin 腿不同字节」的世界。
out = sys.argv[sys.argv.index("--out") + 1]
src = os.path.join(os.environ["FAKE_RUST_LEG_SRC"], "erbc.v1")
dst = os.path.join(out, "erbc.v1")
shutil.copytree(src, dst, dirs_exist_ok=True)
"""

FAKE_RUST_LEG_BAT = '@echo off\r\npython "%~dp0fake_rust_leg.py" %*\r\n'


def cmd_selftest(ns: argparse.Namespace) -> int:
    """反向证明：驱动必须「红得其所」——篡改腿 / 假登记 / 篡改语料三案都要被抓并点名差异。"""
    work = os.path.join(DRIVER_BUILD, f"selftest-{os.getpid()}")
    shutil.rmtree(work, ignore_errors=True)
    os.makedirs(work)
    failures = []

    java = resolve_java()
    classpath, _ = resolve_classpath(None)
    corpus = winpath(SMALL_CORPUS)

    # 真跑一趟 Kotlin 腿当「干净参照」
    k_dir = os.path.join(work, "kotlin")
    os.makedirs(k_dir)
    kotlin_compile_leg(java, classpath, corpus, winpath(k_dir), None, "selftest")

    # 造一个被篡改的「Rust 腿产物源」（program.erbc 中间翻一个字节）
    t_src = os.path.join(work, "fake-rust-src")
    os.makedirs(t_src)
    copy_tree(os.path.join(k_dir, ERBC_DIR), os.path.join(t_src, ERBC_DIR))
    p = os.path.join(t_src, ERBC_DIR, "program.erbc")
    data = bytearray(open(p, "rb").read())
    data[len(data) // 2] ^= 0xFF
    open(p, "wb").write(bytes(data))

    # ① 整条 parity 命令挂假 Rust 腿：必须 rc=1 且点名 program.erbc
    if os.name == "nt":
        open(os.path.join(work, "fake_rust_leg.py"), "w", encoding="utf-8", newline="\n").write(
            FAKE_RUST_LEG_PY)
        open(os.path.join(work, "fake_rust_leg.bat"), "w", encoding="utf-8", newline="\r\n").write(
            FAKE_RUST_LEG_BAT)
        env = dict(os.environ)
        env["FAKE_RUST_LEG_SRC"] = t_src
        r = subprocess.run(
            [sys.executable, os.path.join(HERE, "erbcc_rs_parity.py"), "parity",
             "--corpus", corpus, "--out", winpath(os.path.join(work, "e2e-parity")),
             "--rust-exe", os.path.join(work, "fake_rust_leg.bat")],
            cwd=APP_ROOT, capture_output=True, env=env)
        out_text = decode(r.stdout) + decode(r.stderr)
        if r.returncode != 1:
            failures.append(f"反向证明①失明：假腿篡改了 program.erbc，parity 却退 {r.returncode}\n{tail(out_text)}")
        elif "program.erbc" not in out_text:
            failures.append(f"反向证明①没点名 program.erbc：\n{tail(out_text)}")
        else:
            log(f"反向证明①：parity 挂被篡改的假 Rust 腿 ⇒ rc=1 且点名 program.erbc ✔")
            log("  屏上原样文案：\n  " + "\n  ".join(out_text.splitlines()[-4:]))
    else:
        # 非 Windows：退化为直接调比较引擎（同样必须红）
        try:
            compare_dirs(k_dir, t_src, None)
            failures.append("反向证明①失明：program.erbc 被改一个字节，compare_dirs 竟然放行")
        except ParityFail as e:
            if "program.erbc" in str(e):
                log("反向证明①（非 NT 简化档）：比较引擎如实报红 ✔")
            else:
                failures.append(f"反向证明①没点名 program.erbc：{e}")

    # ② 登记 sha 造假：产物没变但 --expect 写错 ⇒ 必须红
    exp = os.path.join(work, "fake-expect.txt")
    good_sha = sha256_file(os.path.join(k_dir, ERBC_DIR, "manifest.txt"))[1]
    bad = ("a" * 64) if good_sha[0] != "a" else ("b" * 64)
    with open(exp, "w", encoding="utf-8", newline="\n") as f:
        f.write(f"manifest.txt {bad}\n")
    try:
        check_expect(exp, k_dir)
        failures.append("反向证明②失明：--expect 登记被造假，驱动竟然放行")
    except ParityFail as e:
        log(f"反向证明②：驱动对假登记报红 ✔（{str(e).splitlines()[0]}）")

    # ③ 真端到端负样本：语料改一个字节后，产物与闸 4 登记必然不等 ⇒ 登记对照红
    tdir = os.path.join(work, "corpus-tampered")
    copy_tree(SMALL_CORPUS, tdir)
    with open(os.path.join(tdir, "01_main.ERB"), "wb") as f:
        f.write(SOURCE_CHANGED_BYTES)
    gate4 = os.path.join(DATA_DIR, "rust-gradle", "gate4-expected-sha256.txt")
    if os.path.isfile(gate4) and not ns.skip_e2e:
        t_out = os.path.join(work, "e2e")
        os.makedirs(t_out)
        kotlin_compile_leg(java, classpath, winpath(tdir), winpath(t_out), None, "selftest-e2e")
        try:
            check_expect(gate4, t_out)
            failures.append("反向证明③失明：改了字节的语料编译出的产物仍被当成闸 4 登记通过")
        except ParityFail as e:
            log(f"反向证明③：篡改语料的产物对不上闸 4 登记 ✔（{str(e).splitlines()[0]}）")
    else:
        log("反向证明③：跳过（缺闸 4 登记文件或 --skip-e2e）")

    shutil.rmtree(work, ignore_errors=True)
    if failures:
        for fmsg in failures:
            log(f"FAIL {fmsg}")
        return 1
    log("selftest：全绿 —— 三种坏输入都被驱动抓住")
    return 0


# ---------------------------------------------------------------- 入口

def build_parser() -> argparse.ArgumentParser:
    ap = argparse.ArgumentParser(
        prog="erbcc_rs_parity.py",
        description="RUST1-B rust-gradle：双跑对拍闸 + 基准重生成 + ERBCC_CLASSPATH 产出方",
    )
    sub = ap.add_subparsers(dest="cmd", required=True)

    pp = sub.add_parser("parity", help="Kotlin 腿/Rust 腿双跑，四件套 sha256 全等才算绿")
    pp.add_argument("--corpus", default=SMALL_CORPUS, help="语料根（默认小档 rust-manifest/corpus）")
    pp.add_argument("--out", help="两腿产物的公共父目录（默认 build/parity-driver/<ts>/，跑完删）")
    pp.add_argument("--limit", help="--limit 透传给两腿（正整数）")
    pp.add_argument("--expect", help="登记 sha 文件（`name [bytes] sha256`），再叠一层对照")
    pp.add_argument("--classpath", help="classpath 直接串或 classpath 文件路径（档 1 两态）")
    pp.add_argument("--classpath-file", dest="classpath_file", help="同上，显式文件态")
    pp.add_argument("--rust-exe", help="覆盖 Rust CLI 路径（selftest 用它挂假腿）")
    pp.add_argument("--native", action="store_true",
                    help="Rust 腿的 program.stmt.idx 改由 Rust 自产（target/release/stmt-idx），"
                         "其余三件仍走 Kotlin 桥；自产≠桥写即红，不回落")
    pp.add_argument("--mode", choices=["strict", "compat"],
                    help="两腿统一编译档；缺省保持各腿 CLI 默认（strict）。带 "
                         "--allow-parse-failures 时自动视为 compat")
    pp.add_argument("--allow-parse-failures", dest="allow_parse_failures",
                    help="compat 容错清单（两腿同一文件；可为 0 字节空清单以验证空清单拒写）")
    pp.add_argument("--semantic-manifest", dest="semantic_manifest", action="store_true",
                    help="manifest.txt 按语义对拍（编译器身份/诊断措辞可差；源清单、失败集合、"
                         "降级片段顺序必须一致）；另三件仍逐字节全等")
    pp.add_argument("--allow-bilateral-failure", dest="allow_bilateral_failure",
                    action="store_true",
                    help="双侧 rc=1 且失败条数/解析失败条数一致时记为 BILATERAL_FAIL_PARITY（退 0）；"
                         "单侧失败永远退 1。不是编出产物，仅供 strict/空清单行为对拍")
    pp.add_argument("--json-report", dest="json_report",
                    help="把读数与结果分类写到该 JSON 路径")
    pp.add_argument("--keep", action="store_true", help="保留临时产物（默认跑完删除）")
    pp.add_argument("--first-diff", dest="first_diff", action="store_true",
                    help="红时叠一层 firstdiff 定位（段/函数/pc/行/两侧指令字；需先 cargo build --release --bin firstdiff）")
    pp.set_defaults(fn=cmd_parity)

    rp = sub.add_parser("regen", help="在当前机器重生成 tests/data 基准并打印新旧 sha 对照")
    rp.add_argument("--lane",
                    choices=["all", "rust-manifest", "rust-kernel", "rust-roundtrip", "rust-full"],
                    default="all",
                    help="all＝三路入库基准（manifest/kernel/roundtrip）；"
                         "rust-roundtrip＝expected 两档 + tamper 三件套（cargo 开关格现跑 Kotlin 腿）；"
                         "rust-full＝本机全量基准（build/baseline/，约 80 s，不入库，只此显式档）")
    rp.add_argument("--dry-run", action="store_true", help="只算不写")
    rp.add_argument("--classpath", help="classpath（同 parity）")
    rp.add_argument("--use-cli-kotlin", dest="use_cli_kotlin", action="store_true",
                    help="rust-kernel 档用 java CLI 腿替代 Gradle compileCorpus（两腿等价性已由闸 4 实测）")
    rp.set_defaults(fn=cmd_regen)

    cp = sub.add_parser("classpath", help="ERBCC_CLASSPATH 的产出方（installDist → classpath 文件或直接串）")
    cp.add_argument("--mode", choices=["file", "direct"], default="file")
    cp.add_argument("--out-file", dest="out_file", help="classpath 文件落点（默认 tools/erbcc/build/erbcc-rs-classpath.txt）")
    cp.add_argument("--no-build", action="store_true", help="跳过 :tools:erbcc:installDist（已确知产物新鲜时）")
    cp.set_defaults(fn=cmd_classpath)

    sp = sub.add_parser("selftest", help="反向证明：篡改腿/假登记/篡改语料都要被驱动抓住")
    sp.add_argument("--skip-e2e", action="store_true", help="跳过第③条真编译负样本")
    sp.set_defaults(fn=cmd_selftest)
    return ap


def main(argv: list[str]) -> int:
    try:
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")
        sys.stderr.reconfigure(encoding="utf-8", errors="replace")
    except Exception:
        pass
    ns = build_parser().parse_args(argv)
    if getattr(ns, "limit", None) is not None:
        try:
            n = int(ns.limit)
            if n <= 0:
                raise ValueError
        except ValueError:
            log("错误: --limit 需要正整数")
            return 2
    try:
        return ns.fn(ns)
    except EnvError as e:
        log(f"环境不满足（退 2）：{e}")
        return 2
    except ParityFail as e:
        log(f"红（退 1）：{e}")
        return 1


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
