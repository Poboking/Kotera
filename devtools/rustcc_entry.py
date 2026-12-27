#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""rustcc_entry.py —— kotera-android 编译入口（PK-1 唯一编译入口）。

职责（只收敛「编译入口」，不负责摘 JVM 模型）
---------------------------------------------------------------------------
默认（Rust 链，PK-1 起的唯一新入口；PK-2 起默认链复刻构建期语料补丁 staging）：
    0. （PK-2）复刻 Gradle ``:tools:erbcc:compileCorpus`` doFirst：把语料拷到
       ``<out 同级>/corpus-staging/<sha256(语料绝对路径)前16hex>/ERB``（含兄弟
       ``CSV/`` 与 ``emuera.config``），按 ``devtools/corpus-patches/index.yaml``
       链序应用 CB 补丁（逐环 sha 校验 + 内置 unified-diff 套用器），写
       ``corpus-patches-applied.txt`` marker；erbcc 吃 staging 副本。
    1. 在 ``tools/erbcc-rs`` 跑 ``cargo build --release``；
    2. 跑 ``target/release/erbcc.exe compile --corpus <staged ERB> --out <产物父目录>``；
       产出 ``<out>/erbc.v1/`` 四件套：
       ``program.erbc`` / ``program.meta`` / ``program.stmt.idx`` / ``manifest.txt``；
    3. （PK-2）编译后向 ``manifest.txt`` 二进制追加 ``corpus-patches-digest <hex>``
       与 marker 里的逐条 ``corpus-patch ...`` 留痕（与 Gradle doLast 同字节顺序）。

    注意：R9-F 起默认链**不再起 JVM**。``erbcc compile`` 缺省即走
    ``tools/erbcc-rs/src/rustcompile.rs`` 的源码侧装配（无 java）；``--kotlin`` 是
    JVM 桥显式档（对照/应急），``--limit`` 受限调试档仍回 JVM kernel（Rust 全量链
    不支持受限编译，会打一行提示）。无 java 会话下默认链必须成功——任何退回
    ``kernel.rs`` 起进程的行为都算违约，不得用 stub/兜底掩盖。本脚本默认路径**不**传
    ``--native``（kernel 模型 + Rust 装配的隐藏对照档）。

    构建期 staging 复刻的是 ``buildSrc/.../CorpusPatches.kt``（CB-001..043 构建期补丁，
    语义源 = ``devtools/corpus-patches/index.yaml``）；**不是** ``compile/PatchCompiler.kt``
    （设备端玩家导入补丁编译器），二者无关，禁止移植/类比。

旧路径（``--legacy-kotlin``，行为逐字保留）
---------------------------------------------------------------------------
走现 pack 链（pack_one ``step_erbc``）原来的 Gradle 驱动：
    ``gradlew.bat --configure-on-demand :tools:erbcc:compileCorpus
       -PkoteraNativePlugins=<ids>
       [-PcompileMode=compat -PallowParseFailures=devtools/erbc-degraded-allowlist.tsv]``
环境变量（JAVA_HOME / GRADLE_USER_HOME / ANDROID_HOME / KOTERA_GAMEDIR /
KOTERA_CORPUS / KOTERA_ERBC_DIR / PATH / JAVA_TOOL_OPTIONS）按 pack_one ``Wf.env()``
同口径注入。该开关是双跑对拍的「旧链」参照与应急回退，**不是**新默认。

参数口径（不许自己发明开关）
---------------------------------------------------------------------------
Rust ``erbcc.exe compile`` 公开开关 = ``--corpus`` / ``--out`` / ``--limit`` /
``--mode`` / ``--allow-parse-failures`` / ``--require-fold`` /
``--native-plugins`` / ``--foreign-corpus`` / ``--erb-disable-permanent``（另有两个
隐藏对照档 ``--kotlin`` / ``--native``，缺省链都不用）。默认链与生产 Kotlin 腿
``Gradle compileCorpus`` 同口径：

* ``--mode strict``（降级清单 0 条）或 ``--mode compat --allow-parse-failures
  <在册清单>``（在册 >0 条；清单内失败行降级为 THROW 桩，manifest 记 degraded-slices）；
* ``--require-fold`` 恒传（正式产物不得静默退回运行期查表）；
* ``--erb-disable-permanent specs/erb-disable-permanent.list`` 恒传（缺文件即失败）；
* 显式 ``--native-plugins`` 才透传，否则 Rust 侧读账本 enabled 缺省；
* ``--foreign-corpus`` 由入口显式透传给需要编译第三方语料的调用方。

当前生产语料：降级清单 0 条（strict）。在册行一旦出现，默认链自动切 compat，
不再改走旧 Kotlin 链；旧链仅保留为显式 ``--legacy-kotlin`` 双跑/应急参照。

三处调用点（pack_release.py / pack_one/src/main.rs / app/build.gradle.kts）
都只允许调本脚本，**不许各处再抄一遍编译命令**；命令的唯一构造处是本文件。

用法
---------------------------------------------------------------------------
    python devtools/rustcc_entry.py --corpus <ERB目录> [--out <产物父目录>]
    python devtools/rustcc_entry.py --corpus <ERB目录> --legacy-kotlin
    python devtools/rustcc_entry.py --print-command          # 只打印默认命令（不构建）
    python devtools/rustcc_entry.py --dry-run                # 打印将执行的命令与环境（不执行）
    python devtools/rustcc_entry.py --corpus <ERB> --spawn-log spawn.jsonl

退出码：0 成功；2 参数/环境/前置不满足；1 编译失败或产物缺失。
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shlex
import shutil
import subprocess
import sys
import time
from pathlib import Path

# ---------------------------------------------------------------- 路径常量

HERE = Path(__file__).resolve().parent          # kotera-android/devtools
ANDROID_ROOT = HERE.parent                       # kotera-android（Android 工具链根：specs/ core-vm/ tools/ 都在其下）
REPO_ROOT = ANDROID_ROOT.parent                  # git 仓库根（<本机 worktree>；仅作参考）
ERBCC_RS_DIR = ANDROID_ROOT / "tools" / "erbcc-rs"
ERBCC_EXE = ERBCC_RS_DIR / "target" / "release" / "erbcc.exe"
GRADLEW_BAT = ANDROID_ROOT / "gradlew.bat"
# Gradle compileCorpus 的缺省 out = tools/erbcc/build/erbc-out；
# erbcc 实际在其下写 erbc.v1/ 四件套（与 erbc_freshness_probe.MANIFEST_REL 一致）。
DEFAULT_OUT = ANDROID_ROOT / "tools" / "erbcc" / "build" / "erbc-out"
ALLOWLIST_REL = Path("devtools") / "erbc-degraded-allowlist.tsv"
PERMANENT_ERB_DISABLE_REL = Path("specs") / "erb-disable-permanent.list"
NATIVE_LEDGER_PATH = ANDROID_ROOT / "specs" / "native-plugins.enabled.txt"
ERBC_V1_DIRNAME = "erbc.v1"
ARTIFACT_NAMES = ("program.erbc", "program.meta", "program.stmt.idx", "manifest.txt")

# pack_one Wf.env() 里钉死的 JVM 编码（中文输出防 cp936 乱码）；已有则保留。
_JAVA_TOOL_OPTIONS_DEFAULT = (
    "-Dfile.encoding=UTF-8 -Dsun.stdout.encoding=UTF-8 -Dsun.stderr.encoding=UTF-8"
)

# ---------------------------------------------------------------- 语料补丁 staging（PK-2）
# 语义真源（只读）：buildSrc/src/main/kotlin/com/kotera/port/buildlogic/CorpusPatches.kt
# 与 tools/erbcc/build.gradle.kts 的 compileCorpus doFirst/doLast。这里只做 Python 侧复刻，
# 不移植任何 Kotlin 编译器逻辑（compile/PatchCompiler.kt 是设备端玩家导入补丁编译器，无关）。
CORPUS_PATCHES_DIR_REL = Path("devtools") / "corpus-patches"
CORPUS_PATCHES_MARKER_NAME = "corpus-patches-applied.txt"
CORPUS_PATCHES_DIGEST_LINE = "corpus-patches-digest"
STAGING_DIRNAME = "corpus-staging"
_PATCH_SHA_RE = re.compile(r"^[0-9a-f]{64}$")
_HUNK_RE = re.compile(r"^@@ -(\d+)(?:,(\d+))? \+(\d+)(?:,(\d+))? @@")


# ---------------------------------------------------------------- 小工具

def _log(msg: str) -> None:
    print(f"[rustcc] {msg}", flush=True)


def _err(msg: str) -> None:
    print(f"[rustcc] 错误：{msg}", file=sys.stderr, flush=True)


def _read_active_lines(path: Path) -> list[str]:
    """读清单里的有效行（去空行/注释）。"""
    if not path.is_file():
        return []
    out: list[str] = []
    for raw in path.read_text(encoding="utf-8", errors="replace").splitlines():
        line = raw.strip()
        if line and not line.startswith("#"):
            out.append(line)
    return out


def read_degraded_count() -> int:
    """devtools/erbc-degraded-allowlist.tsv 在册降级条数（与 pack_one 同口径）。"""
    return len(_read_active_lines(ANDROID_ROOT / ALLOWLIST_REL))


def read_ledger_native_plugins() -> str:
    """specs/native-plugins.enabled.txt 投影（app / erbcc / pack_release 同一账本）。

    缺文件时抛错——与 pack_release --print-native-plugins 的 fail-closed 一致，
    不回落到字面量。
    """
    path = NATIVE_LEDGER_PATH
    if not path.is_file():
        raise FileNotFoundError(
            f"缺少 NativePlugin 账本投影 {path}：先跑 python devtools/gen_native_plugins.py"
        )
    ids = [
        line.strip()
        for line in path.read_text(encoding="utf-8", errors="replace").splitlines()
        if line.strip() and not line.strip().startswith("#")
    ]
    return ",".join(ids)


def resolve_corpus(explicit: str) -> Path:
    """--corpus > KOTERA_CORPUS > <KOTERA_GAMEDIR>/ERB；都没有则报错。"""
    raw = (explicit or os.environ.get("KOTERA_CORPUS", "")).strip()
    if not raw:
        game = os.environ.get("KOTERA_GAMEDIR", "").strip()
        if game:
            raw = str(Path(game) / "ERB")
    if not raw:
        raise SystemExit(
            "未指定语料：用 --corpus <ERB目录>，或设置 KOTERA_CORPUS / KOTERA_GAMEDIR。"
        )
    corpus = Path(raw).expanduser().resolve()
    if not corpus.is_dir():
        raise SystemExit(f"语料目录不存在：{corpus}")
    return corpus


def resolve_out(explicit: str) -> Path:
    raw = (explicit or "").strip()
    return Path(raw).expanduser().resolve() if raw else DEFAULT_OUT.resolve()


def _child_env(corpus: Path, out: Path, native_plugins: str, *, legacy: bool) -> dict[str, str]:
    """构造子进程环境：继承当前环境，按 pack_one Wf.env() 同口径补关键变量。

    只在变量缺失时补默认（JAVA_TOOL_OPTIONS），不覆盖用户显式设置；
    不硬编码任何本机盘符路径（由调用方 shell / KOTERA_GAMEDIR 提供）。
    """
    env = dict(os.environ)
    # cargo 通常在 ~/.cargo/bin；PATH 里没有时补一个（跨机器通用，不写死用户名）。
    cargo_bin = Path.home() / ".cargo" / "bin"
    if cargo_bin.is_dir() and str(cargo_bin) not in env.get("PATH", ""):
        env["PATH"] = f"{cargo_bin}{os.pathsep}{env.get('PATH', '')}"
    # JAVA_HOME/bin 前置（kernel.rs 先查 JAVA_HOME，这里再补 PATH 双保险）。
    java_home = env.get("JAVA_HOME", "").strip()
    if java_home:
        jbin = Path(java_home) / "bin"
        if jbin.is_dir():
            env["PATH"] = f"{jbin}{os.pathsep}{env.get('PATH', '')}"
    env.setdefault("KOTERA_CORPUS", str(corpus))
    game_root = corpus.parent
    env.setdefault("KOTERA_GAMEDIR", str(game_root))
    # pack_one 编译期 KOTERA_ERBC_DIR 可能为空（compileCorpus 不读它）；这里给有效产物目录，
    # 对 Gradle compileCorpus 无副作用，只便于子进程/审计定位。
    env.setdefault("KOTERA_ERBC_DIR", str(out / ERBC_V1_DIRNAME))
    env.setdefault("PYTHONUTF8", "1")
    env.setdefault("PYTHONIOENCODING", "utf-8")
    env.setdefault("PYTHONUNBUFFERED", "1")
    jto = env.get("JAVA_TOOL_OPTIONS", "")
    if "file.encoding" not in jto:
        env["JAVA_TOOL_OPTIONS"] = (jto + " " + _JAVA_TOOL_OPTIONS_DEFAULT).strip()
    if legacy and native_plugins:
        # 旧 Gradle 链的 -PkoteraNativePlugins 走命令行；环境变量仅作兜底。
        env.setdefault("KOTERA_NATIVE_PLUGINS", native_plugins)
    return env


# ---------------------------------------------------------------- 命令构造（唯一单源）

def default_compile_argv(
    corpus: Path,
    out: Path,
    limit: int | None,
    *,
    degraded_count: int | None = None,
    native_plugins: str = "",
    foreign_corpus: bool = False,
) -> list[str]:
    """Rust 主链 erbcc.exe compile 的 argv，与 Kotlin Gradle compileCorpus 同口径。

    degraded_count 缺省从在册清单读取：0 条走 strict；>0 条走 compat 并显式带在册
    清单（Rust 侧逐行核验清单外的失败与 stale 项，绝不放宽成全局容错）。生产参数固定
    带 --require-fold 与永久禁载清单，避免主链切换后语义悄悄缩水。
    """
    if limit is not None:
        # --limit 是受限调试档，仍走 JVM kernel 桥（Rust 全量链不接 --limit，且 JVM
        # 桥不接受生产协议开关）；保持原来的最小 argv，不冒充生产链口径。
        return [
            str(ERBCC_EXE), "compile", "--corpus", str(corpus), "--out", str(out),
            "--limit", str(limit),
        ]
    if degraded_count is None:
        degraded_count = read_degraded_count()
    argv = [
        str(ERBCC_EXE), "compile", "--corpus", str(corpus), "--out", str(out),
        "--mode", "compat" if degraded_count > 0 else "strict",
        "--require-fold",
        "--erb-disable-permanent", str(ANDROID_ROOT / PERMANENT_ERB_DISABLE_REL),
    ]
    if degraded_count > 0:
        argv += ["--allow-parse-failures", str(ANDROID_ROOT / ALLOWLIST_REL)]
    if native_plugins:
        argv += ["--native-plugins", native_plugins]
    if foreign_corpus:
        argv.append("--foreign-corpus")
    return argv


def legacy_gradle_argv(
    native_plugins: str, degraded_count: int, out: Path, out_explicit: bool
) -> list[str]:
    """旧 Kotlin/Gradle 链 argv（逐字对齐 pack_one step_erbc 原构造）。

    ``cmd /c gradlew.bat --configure-on-demand :tools:erbcc:compileCorpus
    -PkoteraNativePlugins=<ids> [-PcompileMode=compat -PallowParseFailures=...]``。
    ``--out`` 仅在显式指定时透传 ``-Pout``（旧 pack_one 默认不传，走 Gradle 缺省目录）。
    """
    # Windows 下 .bat 必须经 cmd.exe /c 拉起（与 pack_one Command::new("cmd") 一致）；
    # 不能把 "/c" 当 argv[0]，否则 CreateProcess 报 WinError 2。
    argv = [
        "cmd.exe", "/c", str(GRADLEW_BAT), "--configure-on-demand",
        ":tools:erbcc:compileCorpus",
    ]
    if native_plugins:
        argv.append(f"-PkoteraNativePlugins={native_plugins}")
    if degraded_count > 0:
        argv.append("-PcompileMode=compat")
        argv.append(f"-PallowParseFailures={ALLOWLIST_REL.as_posix()}")
    if out_explicit:
        argv.append(f"-Pout={out.as_posix()}")
    return argv


def shell_quote(argv: list[str]) -> str:
    """给人看的 shell 命令串。Windows cmd 用双引号，POSIX 用 shlex.quote。

    仅用于提示/``--print-command`` 展示；真正执行走 subprocess argv 列表（不经 shell）。
    """
    if os.name == "nt":
        def _q(token: str) -> str:
            s = str(token)
            if s and not any(ch in s for ch in ' \t"&|<>^'):
                return s
            return '"' + s.replace('"', '\\"') + '"'
        return " ".join(_q(a) for a in argv)
    return " ".join(shlex.quote(str(a)) for a in argv)


def canonical_hint(*, legacy: bool = False, native_plugins: str | None = None) -> str:
    """供 pack_release 提示串复用的唯一编译命令文本（禁止各处再抄一遍）。

    默认给 Rust 入口；``legacy=True`` 给旧 Gradle 链（经本脚本 --legacy-kotlin）。
    """
    if legacy:
        np = native_plugins if native_plugins is not None else read_ledger_native_plugins()
        argv = [sys.executable, str(HERE / "rustcc_entry.py"), "--legacy-kotlin"]
        if np:
            argv += ["--native-plugins", np]
        return shell_quote(argv)
    argv = [sys.executable, str(HERE / "rustcc_entry.py")]
    if native_plugins:
        argv += ["--native-plugins", native_plugins]
    return shell_quote(argv)


# ---------------------------------------------------------------- 子进程执行 + 审计

def run_cmd(
    argv: list[str],
    *,
    cwd: Path,
    env: dict[str, str],
    spawn_log: Path | None,
    check: bool = True,
) -> int:
    """跑子进程并（可选）把直接 spawn 记录成 JSONL（spawn 审计闸的数据源）。"""
    _log(f"$ {shell_quote(argv)}  (cwd={cwd})")
    started = time.time()
    try:
        proc = subprocess.run(argv, cwd=str(cwd), env=env)
    except OSError as exc:
        raise SystemExit(f"无法启动 {argv[0]}：{exc}") from exc
    rc = proc.returncode
    if spawn_log is not None:
        record = {
            "ts": time.strftime("%Y-%m-%dT%H:%M:%S%z"),
            "argv": argv,
            "cwd": str(cwd),
            "rc": rc,
            "wall_s": round(time.time() - started, 3),
        }
        with spawn_log.open("a", encoding="utf-8") as fh:
            fh.write(json.dumps(record, ensure_ascii=False) + "\n")
    if check and rc != 0:
        raise SystemExit(f"命令退出码 {rc}：{shell_quote(argv)}")
    return rc


def verify_artifacts(out: Path) -> Path:
    """确认 <out>/erbc.v1/ 四件套齐全；返回 erbc.v1 目录。"""
    v1 = out / ERBC_V1_DIRNAME
    missing = [name for name in ARTIFACT_NAMES if not (v1 / name).is_file()]
    if missing:
        raise SystemExit(
            f"编译结束但产物缺失：{v1} 下缺 {missing}（期望四件套 {ARTIFACT_NAMES}）"
        )
    return v1


# ---------------------------------------------------------------- 语料补丁 staging（PK-2）
# 以下函数逐点复刻 buildSrc CorpusPatches.kt 的构建期暂存语义；任何一处口径漂移都会在
# 四件套 sha 对拍 / 逐环 sha 校验 / manifest 逐行 diff 上暴露，不许在 Python 侧「放宽」。

def patch_assets_digest(patches_dir: Path, base_root: Path) -> tuple[str, int]:
    """复刻 freshness-parity PatchAssets.patchAssetsDigest（u32be 帧 + posix 相对路径）。

    递归 patches_dir 全部文件，按相对 base_root 的 posix 路径字典序，逐文件喂
    ``u32be(路径字节数) ‖ 路径 UTF-8 ‖ u32be(文件字节数) ‖ 文件字节`` 进 SHA-256。
    """
    if not patches_dir.is_dir():
        return "", 0
    files = sorted(
        (p for p in patches_dir.rglob("*") if p.is_file()),
        key=lambda p: p.relative_to(base_root).as_posix(),
    )
    digest = hashlib.sha256()
    for path in files:
        rel_bytes = path.relative_to(base_root).as_posix().encode("utf-8")
        body = path.read_bytes()
        digest.update(len(rel_bytes).to_bytes(4, "big"))
        digest.update(rel_bytes)
        digest.update(len(body).to_bytes(4, "big"))
        digest.update(body)
    return digest.hexdigest(), len(files)


def parse_corpus_patch_index(text: str) -> list[dict]:
    """窄 schema 手写解析，逐字对齐 CorpusPatches.parseCorpusPatchIndex。

    ``patches:`` 之下每条以 ``- `` 起头、后续字段两空格缩进 ``key: value``；
    整行 ``#`` 注释与空行忽略；其余行判红，宁红不猜。
    """
    entries: list[dict] = []
    fields: dict[str, str] = {}
    seen_header = False
    entry_started = False

    def fail(line_no: int, why: str) -> None:
        raise SystemExit(f"corpus-patches index 第 {line_no} 行：{why}")

    def split_field(line: str, line_no: int) -> tuple[str, str]:
        sep = line.find(": ")
        if sep <= 0:
            fail(line_no, f"字段须为 'key: value'：'{line}'")
        key = line[:sep].strip()
        if not key or " " in key:
            fail(line_no, f"字段名不合法：'{key}'")
        return key, line[sep + 2:].strip()

    def normalize_target(rel: str, line_no: int) -> str:
        bad = (
            not rel or rel.startswith("/") or "\\" in rel
            or any(seg in ("", ".", "..") for seg in rel.split("/"))
        )
        if bad:
            fail(line_no, f"target 须为根下 '/' 相对路径（不许反斜杠/./..）：'{rel}'")
        return rel

    def flush(line_no: int) -> None:
        nonlocal fields, entry_started
        if not fields:
            return
        required = [
            "id", "target", "patch", "bad-sha256", "fixed-sha256",
            "corpus", "status", "summary", "evidence",
        ]
        missing = [k for k in required if not fields.get(k, "").strip()]
        if missing:
            fail(line_no, f"条目缺字段 {missing}（已有 {list(fields)}）")
        for key in ("bad-sha256", "fixed-sha256"):
            value = fields[key].strip().lower()
            if not _PATCH_SHA_RE.match(value):
                fail(line_no, f"{key} 不是小写 64 hex：'{fields[key]}'")
            fields[key] = value
        skip_shas: list[str] = []
        raw_skip = fields.get("skip-sha256", "")
        if raw_skip.strip():
            for part in raw_skip.split(","):
                value = part.strip().lower()
                if value:
                    if not _PATCH_SHA_RE.match(value):
                        fail(line_no, f"skip-sha256 含非小写 64 hex：'{part.strip()}'")
                    skip_shas.append(value)
        root_raw = fields.get("root", "").strip() or "corpus"
        if root_raw not in ("corpus", "game"):
            fail(line_no, f"root 只认 corpus / game：'{root_raw}'")
        entry = {
            "id": fields["id"].strip(),
            "target": normalize_target(fields["target"].strip(), line_no),
            "root": root_raw,
            "patch": fields["patch"].strip(),
            "bad": fields["bad-sha256"],
            "fixed": fields["fixed-sha256"],
            "skip": skip_shas,
            "corpus": fields["corpus"].strip(),
            "status": fields["status"].strip(),
            "summary": fields["summary"].strip(),
            "evidence": fields["evidence"].strip(),
        }
        if any(e["id"] == entry["id"] for e in entries):
            fail(line_no, f"id 重复：{entry['id']}")
        entries.append(entry)
        fields = {}
        entry_started = False

    all_lines = text.splitlines()
    for idx, raw in enumerate(all_lines):
        line_no = idx + 1
        line = raw.rstrip()
        trimmed = line.lstrip()
        if not line.strip() or trimmed.startswith("#"):
            continue
        if line == "patches:":
            flush(line_no)
            seen_header = True
        elif trimmed.startswith("- "):
            if not seen_header:
                fail(line_no, "条目出现在 patches: 之前")
            flush(line_no)
            entry_started = True
            key, value = split_field(trimmed[2:], line_no)
            fields[key] = value
        elif line.startswith(" "):
            if not entry_started:
                fail(line_no, f"缩进行不在任何条目内：'{line}'")
            key, value = split_field(trimmed, line_no)
            if key in fields:
                fail(line_no, f"条目内字段重复：{key}")
            fields[key] = value
        else:
            fail(line_no, f"不认识的行：'{line}'（窄 schema：只认 patches: / '- ' 条目 / 两空格缩进字段 / # 注释）")
    flush(len(all_lines) + 1)
    if not entries:
        raise SystemExit("corpus-patches index 没有解析到任何补丁条目")
    return entries


def build_patch_chains(entries: list[dict]) -> list[list[dict]]:
    """按 ``(root, target)`` 分组（LinkedHashMap 首现序），组内按 bad==前条 fixed 推链序。

    顺序由关系推导（不信任手写行序）；双头/断口/重复 sha 一律判红。
    """
    groups: dict[tuple[str, str], list[dict]] = {}
    for entry in entries:
        groups.setdefault((entry["root"], entry["target"]), []).append(entry)
    chains: list[list[dict]] = []
    for (root_kind, target), group in groups.items():
        if len(group) == 1:
            chains.append(group)
            continue
        ids_label = "/".join(e["id"] for e in group)

        def fail(why: str) -> None:
            raise SystemExit(
                f"corpus-patches 索引：同一 target（{target}）的多条补丁不成一条链 —— {ids_label}：{why}。"
                "同 target 多条必须按 bad-sha256 == 前条 fixed-sha256 依次相接，断链/双头一律判红"
            )

        dup_bad: dict[str, list[str]] = {}
        for entry in group:
            dup_bad.setdefault(entry["bad"], []).append(entry["id"])
        for sha, ids in dup_bad.items():
            if len(ids) > 1:
                fail(f"{'/'.join(ids)} 的 bad-sha256 相同（{sha}），先后无从判定")
        dup_fixed: dict[str, list[str]] = {}
        for entry in group:
            dup_fixed.setdefault(entry["fixed"], []).append(entry["id"])
        for sha, ids in dup_fixed.items():
            if len(ids) > 1:
                fail(f"{'/'.join(ids)} 的 fixed-sha256 相同（{sha}），续套位置无从判定")
        fixed_set = {e["fixed"] for e in group}
        heads = [e for e in group if e["bad"] not in fixed_set]
        if len(heads) != 1:
            fail(f"链头不唯一（{'/'.join(e['id'] for e in heads)}）——一条链只允许一个起点")
        ordered = [heads[0]]
        used = {heads[0]["id"]}
        while len(ordered) < len(group):
            current = ordered[-1]
            nxt = [
                e for e in group
                if e["id"] not in used and e["bad"] == current["fixed"]
            ]
            if len(nxt) != 1:
                fail(
                    f"{current['id']} 的 fixed-sha256（{current['fixed']}）之后应恰好接一条 "
                    f"bad-sha256 相同的补丁，实际候选 {len(nxt)} 条"
                )
            ordered.append(nxt[0])
            used.add(nxt[0]["id"])
        chains.append(ordered)
    return chains


# ---- unified diff 窄口径套用器（逐点移植 CorpusPatches.kt:746-978） ----

class _RawLine:
    __slots__ = ("content", "terminator")

    def __init__(self, content: bytes, terminator: str):
        self.content = content
        self.terminator = terminator


class _DiffLine:
    __slots__ = ("op", "content", "no_newline")

    def __init__(self, op: str, content: str, no_newline: bool):
        self.op = op
        self.content = content
        self.no_newline = no_newline


class _DiffHunk:
    __slots__ = ("old_start", "old_count", "new_start", "new_count", "body")

    def __init__(self, old_start: int, old_count: int, new_start: int, new_count: int, body: list):
        self.old_start = old_start
        self.old_count = old_count
        self.new_start = new_start
        self.new_count = new_count
        self.body = body


def _diff_text_lines(text: str) -> list[str]:
    """剥终止符切行：见到 ``\\n`` 才落一行（串尾终止符不多产幽灵空行）；CRLF 同等对待。"""
    out: list[str] = []
    start = 0
    for i, ch in enumerate(text):
        if ch == "\n":
            end = i
            if end > start and text[end - 1] == "\r":
                end -= 1
            out.append(text[start:end])
            start = i + 1
    if start < len(text):
        out.append(text[start:])
    return out


def _diff_header_path(raw: str, label: str, side: str) -> str:
    text = raw.strip()
    if text.startswith('"'):
        raise SystemExit(f"corpus-patches {label}：引用式路径头不支持：{text}")
    if text == "/dev/null":
        raise SystemExit(f"corpus-patches {label}：/dev/null 头（新增/删除文件）不支持：{text}")
    prefix = side + "/"
    return text[len(prefix):] if text.startswith(prefix) else text


def _parse_unified_diff(diff_text: str, label: str, expected_target_rel: str) -> list[_DiffHunk]:
    lines = _diff_text_lines(diff_text)
    hunks: list[_DiffHunk] = []
    header_seen = 0
    i = 0
    while i < len(lines):
        line = lines[i]
        if line.startswith("--- "):
            header_seen += 1
            if header_seen > 1:
                raise SystemExit(f"corpus-patches {label}：补丁含多个文件头：{line}")
            old_path = _diff_header_path(line[4:], label, "a")
            i += 1
            if i >= len(lines) or not lines[i].startswith("+++ "):
                raise SystemExit(f"corpus-patches {label}：--- 头后必须紧跟 +++ 头")
            new_path = _diff_header_path(lines[i][4:], label, "b")
            i += 1
            if old_path != expected_target_rel or new_path != expected_target_rel:
                raise SystemExit(
                    f"corpus-patches {label}：补丁头（{old_path} / {new_path}）与 index target"
                    f"（{expected_target_rel}）不一致 → 资产脱节，判红"
                )
        elif line.startswith("@@"):
            match = _HUNK_RE.match(line)
            if not match:
                raise SystemExit(f"corpus-patches {label}：hunk 头不认识：'{line}'")
            old_start = int(match.group(1))
            old_count = int(match.group(2) or "1")
            new_start = int(match.group(3))
            new_count = int(match.group(4) or "1")
            i += 1
            body: list[_DiffLine] = []
            while i < len(lines) and not lines[i].startswith("@@") and not lines[i].startswith("--- "):
                body_line = lines[i]
                if body_line == "":
                    body.append(_DiffLine(" ", "", False))
                elif body_line[0] in (" ", "-", "+"):
                    body.append(_DiffLine(body_line[0], body_line[1:], False))
                elif body_line[0] == "\\":
                    if not body:
                        raise SystemExit(f"corpus-patches {label}：no-newline 标记前没有正文行")
                    last = body[-1]
                    body[-1] = _DiffLine(last.op, last.content, True)
                else:
                    raise SystemExit(
                        f"corpus-patches {label}：diff 正文出现不认识的行：'{body_line}'"
                        "（只认 空格/-/+ 反斜杠）"
                    )
                i += 1
            ctx = sum(1 for e in body if e.op == " ")
            deleted = sum(1 for e in body if e.op == "-")
            added = sum(1 for e in body if e.op == "+")
            if ctx + deleted != old_count:
                raise SystemExit(
                    f"corpus-patches {label}：hunk {len(hunks) + 1} 旧侧行数（@@ 记 {old_count}）"
                    f"与正文（上下文 {ctx} + 删除 {deleted} = {ctx + deleted}）不符"
                )
            if ctx + added != new_count:
                raise SystemExit(
                    f"corpus-patches {label}：hunk {len(hunks) + 1} 新侧行数（@@ 记 {new_count}）"
                    f"与正文（上下文 {ctx} + 新增 {added} = {ctx + added}）不符"
                )
            hunks.append(_DiffHunk(old_start, old_count, new_start, new_count, body))
        elif line.strip() == "" or line.startswith("diff ") or line.startswith("index ") or line.startswith("#"):
            i += 1
        else:
            raise SystemExit(
                f"corpus-patches {label}：diff 里不认识的行：'{line}'（只认 ---/+++/@@ 与 hunk 正文）"
            )
    if header_seen == 0:
        raise SystemExit(f"corpus-patches {label}：补丁缺 --- / +++ 文件头")
    if not hunks:
        raise SystemExit(f"corpus-patches {label}：补丁没有任何 hunk")
    return hunks


def _split_lines(data: bytes) -> list[_RawLine]:
    """字节 → 行（保留终止符）：唯一终止符 CRLF/LF，末行可无终止符。"""
    out: list[_RawLine] = []
    start = 0
    i = 0
    n = len(data)
    while i < n:
        if data[i] == 0x0A:
            content_end = i
            terminator = "\n"
            if content_end > start and data[content_end - 1] == 0x0D:
                content_end -= 1
                terminator = "\r\n"
            out.append(_RawLine(data[start:content_end], terminator))
            i += 1
            start = i
        else:
            i += 1
    if start < n:
        out.append(_RawLine(data[start:n], ""))
    return out


def _join_lines(lines: list[_RawLine]) -> bytes:
    out = bytearray()
    for line in lines:
        out += line.content
        out += line.terminator.encode("ascii")
    return bytes(out)


def _matches_at(lines: list[_RawLine], pre: list[bytes], at: int) -> bool:
    for j, want in enumerate(pre):
        if lines[at + j].content != want:
            return False
    return True


def _locate(
    lines: list[_RawLine], pre: list[bytes], hunk: _DiffHunk,
    offset: int, label: str, hunk_no: int,
) -> int:
    if not pre:
        at = (hunk.old_start if hunk.old_count == 0 else hunk.old_start - 1) + offset
        return max(0, min(at, len(lines)))
    expected_line = hunk.old_start + offset
    found = -1
    for i in range(0, len(lines) - len(pre) + 1):
        if _matches_at(lines, pre, i):
            if found >= 0:
                raise SystemExit(
                    f"corpus-patches {label}：hunk {hunk_no} 的上下文块在语料中出现多处"
                    f"（行 {found + 1} 与 {i + 1}），无法唯一定位 → 判红"
                )
            found = i
    if found < 0:
        first = pre[0].decode("utf-8", "replace") if pre else ""
        raise SystemExit(
            f"corpus-patches {label}：hunk {hunk_no} 的上下文与语料逐字匹配失败"
            f"（@@ 记位行 {expected_line} 附近；上文首行：'{first}'）→ 语料内容与补丁判据不符，判红"
        )
    return found


def _added_line_terminator(
    lines: list[_RawLine], match_at: int, cursor: int, after_block: int,
) -> str:
    if cursor > match_at and cursor - 1 < len(lines):
        return lines[cursor - 1].terminator
    if match_at > 0:
        return lines[match_at - 1].terminator
    if after_block < len(lines):
        return lines[after_block].terminator
    return "\r\n"


def apply_unified_diff(original: bytes, diff_text: str, patch_label: str, expected_target_rel: str) -> bytes:
    """把 diff_text 套到 original 上返回修后完整字节（口径同 CorpusPatches.applyUnifiedDiff）。"""
    hunks = _parse_unified_diff(diff_text, patch_label, expected_target_rel)
    lines = _split_lines(original)
    offset = 0
    for hunk_index, hunk in enumerate(hunks):
        pre = [e.content.encode("utf-8") for e in hunk.body if e.op in (" ", "-")]
        post_count = sum(1 for e in hunk.body if e.op in (" ", "+"))
        match_at = _locate(lines, pre, hunk, offset, patch_label, hunk_index + 1)
        rebuilt: list[_RawLine] = []
        cursor = match_at
        for element in hunk.body:
            if element.op == " ":
                rebuilt.append(lines[cursor])
                cursor += 1
            elif element.op == "-":
                cursor += 1
            elif element.op == "+":
                anchor = _added_line_terminator(lines, match_at, cursor, match_at + len(pre))
                rebuilt.append(_RawLine(
                    element.content.encode("utf-8"),
                    "" if element.no_newline else anchor,
                ))
            # '\\' no-newline 标记已在解析期折进前一行
        consumed = cursor - match_at
        lines = lines[:match_at] + rebuilt + lines[match_at + consumed:]
        offset += post_count - len(pre)
    return _join_lines(lines)


# ---- staging 编排（planCorpusPatches / stageTree / doLast 追记的 Python 复刻） ----

class StagingResult:
    def __init__(self, staged_corpus: Path, staging_dir: Path,
                 applied: list[tuple[str, str, str, str]], marker_text: str):
        self.staged_corpus = staged_corpus
        self.staging_dir = staging_dir
        self.applied = applied
        self.marker_text = marker_text


def _sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def _corpus_staging_key(corpus: Path) -> str:
    """staging 目录键 = sha256(语料绝对路径 UTF-8) 前 16 hex（CorpusPatches.corpusStagingDir）。"""
    return hashlib.sha256(str(corpus).encode("utf-8")).hexdigest()[:16]


def _link_or_copy_file(src: Path, dst: Path) -> bool:
    """先试同卷硬链接，被拒回落 1 MiB 流式拷贝；返回 True=链接 / False=拷贝。"""
    dst.parent.mkdir(parents=True, exist_ok=True)
    if dst.exists():
        dst.unlink()
    try:
        os.link(src, dst)
        return True
    except OSError:
        with src.open("rb") as fi, dst.open("wb") as fo:
            while True:
                chunk = fi.read(1 << 20)
                if not chunk:
                    break
                fo.write(chunk)
        return False


def _stage_tree(src: Path, dst_root: Path) -> tuple[int, int]:
    linked = copied = 0
    for path in sorted(src.rglob("*")):
        if path.is_file():
            if _link_or_copy_file(path, dst_root / path.relative_to(src)):
                linked += 1
            else:
                copied += 1
    return linked, copied


def _resolve_under_root(root: Path, rel: str) -> Path:
    """解析相对路径并挡掉越出根的解析（canonical 双向核对）。"""
    target = root / rel
    root_canonical = root.resolve()
    target_canonical = target.resolve()
    if target_canonical != root_canonical and not str(target_canonical).startswith(
        str(root_canonical) + os.sep
    ):
        raise SystemExit(f"corpus-patches：target 解析越出 root 根：{rel} → {target_canonical}")
    return target


def stage_corpus_patches(
    corpus: Path,
    patches_dir: Path,
    staging_root: Path,
    *,
    foreign_corpus: bool = False,
) -> StagingResult | None:
    """复刻 planCorpusPatches：三档判定 → 拷树 → 按链序套补丁 → 写 marker。

    返回 None 表示本次无补丁应用（原样直编真语料）；否则返回 StagingResult（erbcc 吃
    staged_corpus）。
    """
    if not corpus.is_dir():
        raise SystemExit(f"corpus-patches：语料根不是目录：{corpus}")
    if foreign_corpus:
        _log("[corpus-patches] 显式 foreign-corpus：整表不适用，原样直编")
        return None
    index_file = patches_dir / "index.yaml"
    if not index_file.is_file():
        raise SystemExit(
            f"corpus-patches：补丁索引缺席（{index_file}）——语料内容补丁机制要求资产随仓"
        )
    entries = parse_corpus_patch_index(index_file.read_text(encoding="utf-8"))
    game_root = corpus.parent
    chains = build_patch_chains(entries)

    planned: list[dict] = []
    reasons: list[str] = []
    for chain in chains:
        head = chain[0]
        base = corpus if head["root"] == "corpus" else game_root
        target = _resolve_under_root(base, head["target"])
        if not target.is_file():
            reasons.append(f"{head['id']} 不适用（目标缺席）：{base} 下无 {head['target']}")
            continue
        sha = _sha256_file(target)
        resume_at = -1
        for i, entry in enumerate(chain):
            if sha == entry["fixed"]:
                resume_at = i
        if resume_at == len(chain) - 1:
            reasons.append(f"{head['id']} 不适用（已是修后版）：{head['target']} 整链跳过")
        elif resume_at >= 0:
            for entry in chain[resume_at + 1:]:
                planned.append({"entry": entry, "real_target": target, "expected_real_sha": sha})
            reasons.append(
                f"{head['id']} 部分已生效（停在 {chain[resume_at]['id']}）："
                f"续套 {[e['id'] for e in chain[resume_at + 1:]]}"
            )
        elif sha == head["bad"]:
            for entry in chain:
                planned.append({"entry": entry, "real_target": target, "expected_real_sha": head["bad"]})
        elif sha in head["skip"]:
            reasons.append(f"{head['id']} 不适用（已知无需补丁版本）：{head['target']} 整链跳过")
        else:
            raise SystemExit(
                f"corpus-patches {head['id']}：目标 {head['target']} 的 sha256（{sha}）既不是链头病灶版"
                f"（{head['bad']}），也不是本链任何一跳 fixed（续套起点）→ 语料未知漂移，判红。"
                "确认语料换版是有意动作后同步更新 index.yaml 的 sha；禁止静默跳过"
            )

    if not planned:
        # 无应用：撤下上一轮残留 marker（staging 目录按语料路径定键、跨运行复用）。
        stale_marker = staging_root / _corpus_staging_key(corpus) / CORPUS_PATCHES_MARKER_NAME
        if stale_marker.is_file():
            stale_marker.unlink()
        for reason in reasons:
            _log(f"[corpus-patches] {reason}")
        return None

    staging_dir = staging_root / _corpus_staging_key(corpus)
    staging_root.mkdir(parents=True, exist_ok=True)
    if staging_dir.exists():
        shutil.rmtree(staging_dir)
    staging_dir.mkdir(parents=True, exist_ok=True)

    staged_corpus = staging_dir / "ERB"
    linked = copied = 0
    l, c = _stage_tree(corpus, staged_corpus)
    linked += l
    copied += c
    csv_src = game_root / "CSV"
    if csv_src.is_dir():
        l, c = _stage_tree(csv_src, staging_dir / "CSV")
        linked += l
        copied += c
    else:
        _log(f"[corpus-patches] 语料根旁没有 CSV/（{csv_src}）：staging 副本同样不带")
    config_src = game_root / "emuera.config"
    if config_src.is_file():
        if _link_or_copy_file(config_src, staging_dir / "emuera.config"):
            linked += 1
        else:
            copied += 1

    applied: list[tuple[str, str, str, str]] = []
    marker_lines: list[str] = []
    for plan in planned:
        entry = plan["entry"]
        patch_file = patches_dir / entry["patch"]
        if not patch_file.is_file():
            raise SystemExit(f"corpus-patches {entry['id']}：补丁资产缺席：{patch_file}")
        staged_base = staged_corpus if entry["root"] == "corpus" else staging_dir
        staged_target = _resolve_under_root(staged_base, entry["target"])
        if not staged_target.is_file():
            raise SystemExit(f"corpus-patches {entry['id']}：staging 后目标缺席（不该发生）：{staged_target}")
        staged_bytes = staged_target.read_bytes()
        staged_sha = hashlib.sha256(staged_bytes).hexdigest()
        if staged_sha != entry["bad"]:
            raise SystemExit(
                f"corpus-patches {entry['id']}：套用前 staging 目标 {entry['target']} 的 sha（{staged_sha}）"
                f"≠ 该条 bad-sha256（{entry['bad']}）→ 链上一条未生效或链序错，判红"
            )
        patched = apply_unified_diff(
            staged_bytes, patch_file.read_text(encoding="utf-8"), entry["id"], entry["target"]
        )
        patched_sha = hashlib.sha256(patched).hexdigest()
        if patched_sha != entry["fixed"]:
            raise SystemExit(
                f"corpus-patches {entry['id']}：补丁套用后的 sha（{patched_sha}）与 index fixed-sha256"
                f"（{entry['fixed']}）不符 → 补丁资产与 index 判据脱节（或套用器有 bug），判红"
            )
        # 原子替换：临时文件 + os.replace，绝不就地写硬链接（避免穿透共享 inode 改坏真语料）。
        tmp = staged_target.with_name(staged_target.name + ".patching")
        tmp.write_bytes(patched)
        os.replace(tmp, staged_target)
        # 铁律自证：真语料目标 sha 必须仍是本次续套基准（链中段 bad 是合成态，不拿来比）。
        original_sha = _sha256_file(plan["real_target"])
        if original_sha != plan["expected_real_sha"]:
            raise SystemExit(
                f"corpus-patches {entry['id']}：真语料目标 {entry['target']} 的 sha 在 staging 期间变成 "
                f"{original_sha}（应为续套基准 {plan['expected_real_sha']}）→ 语料根被改动，铁律红线"
            )
        applied.append((entry["id"], entry["target"], entry["bad"], entry["fixed"]))
        marker_lines.append(
            f"corpus-patch {entry['id']} {entry['target']} {entry['bad']} {entry['fixed']}"
        )
        _log(f"[corpus-patches] 已应用 {entry['id']}：{entry['target']}"
             f"（sha {entry['bad'][:12]} → {entry['fixed'][:12]}）")

    marker_text = "\n".join(marker_lines) + "\n"
    (staging_dir / CORPUS_PATCHES_MARKER_NAME).write_bytes(marker_text.encode("utf-8"))
    _log(f"[corpus-patches] staging 完成：{staged_corpus}（链接 {linked} / 拷贝 {copied} 个文件；"
         f"{len(applied)} 条补丁）")
    return StagingResult(staged_corpus, staging_dir, applied, marker_text)


def append_patch_trace_to_manifest(
    v1_dir: Path, marker_text: str, digest_hex: str,
) -> None:
    """复刻 compileCorpus doLast：先追 ``corpus-patches-digest <hex>``（仅当不存在），
    再原样追 marker 文本。二进制追加，避免 Windows 文本模式把 ``\\n`` 转成 CRLF。"""
    manifest = v1_dir / "manifest.txt"
    if not manifest.is_file():
        raise SystemExit(f"产物 manifest 缺席（{manifest}）：补丁留痕与资产指纹都没落")
    data = manifest.read_bytes()
    if digest_hex and (CORPUS_PATCHES_DIGEST_LINE.encode("ascii") + b" ") not in data:
        data += f"{CORPUS_PATCHES_DIGEST_LINE} {digest_hex}\n".encode("utf-8")
    if marker_text:
        data += marker_text.encode("utf-8")
    manifest.write_bytes(data)


# ---------------------------------------------------------------- 主流程

def cmd_cargo_build(env: dict[str, str], spawn_log: Path | None, skip_build: bool) -> None:
    if skip_build:
        _log("跳过 cargo build（--skip-build）")
        return
    if not ERBCC_RS_DIR.is_dir():
        raise SystemExit(f"找不到 erbcc-rs 工程目录：{ERBCC_RS_DIR}")
    run_cmd(
        ["cargo", "build", "--release"],
        cwd=ERBCC_RS_DIR, env=env, spawn_log=spawn_log,
    )
    if not ERBCC_EXE.is_file():
        raise SystemExit(f"cargo build 后仍找不到 {ERBCC_EXE}")


def cmd_default_compile(
    corpus: Path, out: Path, limit: int | None, native_plugins: str,
    env: dict[str, str], spawn_log: Path | None, skip_build: bool,
    patches_dir: Path, stage_only: bool, foreign_corpus: bool = False,
) -> Path | None:
    permanent_disable = ANDROID_ROOT / PERMANENT_ERB_DISABLE_REL
    if not permanent_disable.is_file():
        raise SystemExit(f"缺永久禁载清单 {permanent_disable}：拒绝静默编译出无永久禁令的产物")

    # PK-2：编译前复刻 Gradle doFirst 的构建期语料补丁 staging（纯 Python 文件操作，不起 JVM）。
    staging_root = out.parent / STAGING_DIRNAME
    staged = stage_corpus_patches(
        corpus, patches_dir, staging_root, foreign_corpus=foreign_corpus,
    )
    effective_corpus = staged.staged_corpus if staged is not None else corpus

    if stage_only:
        if staged is None:
            _log(f"--stage-only：本次无补丁应用，未生成 staging（原样语料 {corpus}）")
        else:
            _log(f"--stage-only：staging 完成（不编译）：{staged.staging_dir}")
            _log(f"  staged corpus = {effective_corpus}")
            _log(f"  applied = {len(staged.applied)} 条；"
                 f"marker = {staged.staging_dir / CORPUS_PATCHES_MARKER_NAME}")
        return None

    cmd_cargo_build(env, spawn_log, skip_build)
    argv = default_compile_argv(
        effective_corpus, out, limit, native_plugins=native_plugins,
        foreign_corpus=foreign_corpus,
    )
    run_cmd(argv, cwd=ANDROID_ROOT, env=env, spawn_log=spawn_log)
    v1 = verify_artifacts(out)
    if staged is not None:
        digest_hex, digest_files = patch_assets_digest(patches_dir, ANDROID_ROOT)
        append_patch_trace_to_manifest(v1, staged.marker_text, digest_hex)
        _log(f"manifest 追记 corpus-patches-digest {digest_hex}（{digest_files} 个资产文件）"
             f"与 {len(staged.applied)} 条 corpus-patch 留痕")
    return v1


def _planned_effective_corpus(
    corpus: Path, out: Path, patches_dir: Path, *, foreign_corpus: bool = False,
) -> Path:
    """仅用于 --print-command/--dry-run 展示：索引在时按确定性键推算 staging ERB 路径。

    真实编译以 stage_corpus_patches 的判定为准（若语料已是修后版，会回落原语料）。
    """
    if not foreign_corpus and (patches_dir / "index.yaml").is_file():
        return out.parent / STAGING_DIRNAME / _corpus_staging_key(corpus) / "ERB"
    return corpus


def cmd_legacy_compile(
    corpus: Path, out: Path, native_plugins: str, env: dict[str, str],
    spawn_log: Path | None, out_explicit: bool,
) -> Path:
    if not GRADLEW_BAT.is_file():
        raise SystemExit(f"找不到 Gradle wrapper：{GRADLEW_BAT}")
    if not native_plugins:
        native_plugins = read_ledger_native_plugins()
    degraded = read_degraded_count()
    argv = legacy_gradle_argv(native_plugins, degraded, out, out_explicit)
    # 旧链经 cmd /c 拉起 .bat（与 pack_one 一致）。
    run_cmd(argv, cwd=ANDROID_ROOT, env=env, spawn_log=spawn_log)
    return verify_artifacts(out)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="kotera-android 唯一 erbc 编译入口（默认 cargo build + erbcc.exe compile；"
                    "--legacy-kotlin 走旧 Gradle 链）",
        formatter_class=argparse.RawDescriptionHelpFormatter,
    )
    parser.add_argument("--corpus", default="", help="ERB 语料目录（缺省 KOTERA_CORPUS / KOTERA_GAMEDIR/ERB）")
    parser.add_argument("--out", default="", help="产物父目录（缺省 tools/erbcc/build/erbc-out；其下写 erbc.v1/）")
    parser.add_argument("--native-plugins", default="", help="NativePlugin 集合（缺省读 specs/native-plugins.enabled.txt；主要供 --legacy-kotlin）")
    parser.add_argument("--legacy-kotlin", action="store_true", help="走旧 Kotlin/Gradle compileCorpus 链（行为逐字保留）")
    parser.add_argument("--skip-build", action="store_true", help="跳过 cargo build --release（默认链专用）")
    parser.add_argument("--limit", type=int, default=None, help="只编前 N 个 ERB（调试用，透传 erbcc.exe --limit）")
    parser.add_argument("--dry-run", action="store_true", help="只打印将执行的命令与关键环境，不执行")
    parser.add_argument("--print-command", action="store_true", help="只打印默认（或 --legacy-kotlin）命令串后退出 0")
    parser.add_argument("--spawn-log", default="", help="把直接子进程 spawn 记录成 JSONL（JVM/接线审计数据源）")
    parser.add_argument("--stage-only", action="store_true",
                        help="只做语料补丁 staging（拷语料+套补丁+写 marker）后退出，不 cargo/erbcc 编译（进程审计/反向证明用）")
    parser.add_argument("--patches-dir", default="",
                        help="覆盖语料补丁资产目录（缺省 devtools/corpus-patches；仅测试/反向证明用，生产勿传）")
    parser.add_argument("--foreign-corpus", action="store_true",
                        help="声明语料根不是 eraTW 修补对象：透传 erbcc --foreign-corpus（并跳过语义适用性断言）")
    args = parser.parse_args(argv)

    try:
        corpus = resolve_corpus(args.corpus)
        out = resolve_out(args.out)
        out_explicit = bool(args.out.strip())
        native_plugins = args.native_plugins.strip()
        # 账本只在旧链需要；Rust 主链仅在显式 --native-plugins 时透传，缺省由 Rust
        # 自己读 spec/native-plugins.input.yaml，不强制账本投影存在。
        if args.legacy_kotlin:
            if not native_plugins:
                native_plugins = read_ledger_native_plugins()
    except SystemExit as exc:
        _err(str(exc))
        return 2
    except FileNotFoundError as exc:
        _err(str(exc))
        return 2

    if args.patches_dir.strip():
        patches_dir = Path(args.patches_dir).expanduser().resolve()
    else:
        patches_dir = ANDROID_ROOT / CORPUS_PATCHES_DIR_REL

    env = _child_env(corpus, out, native_plugins, legacy=args.legacy_kotlin)
    spawn_log = Path(args.spawn_log).expanduser().resolve() if args.spawn_log else None

    if args.print_command:
        if args.legacy_kotlin:
            if not native_plugins:
                native_plugins = read_ledger_native_plugins()
            print(shell_quote(legacy_gradle_argv(native_plugins, read_degraded_count(), out, out_explicit)))
        else:
            display_corpus = _planned_effective_corpus(
                corpus, out, patches_dir, foreign_corpus=args.foreign_corpus,
            )
            print(shell_quote(default_compile_argv(
                display_corpus, out, args.limit, native_plugins=native_plugins,
                foreign_corpus=args.foreign_corpus,
            )))
        return 0

    if args.dry_run:
        mode = "legacy-kotlin(Gradle)" if args.legacy_kotlin else "rust(cargo+erbcc.exe)"
        _log(f"dry-run：模式={mode}")
        _log(f"corpus = {corpus}")
        _log(f"out    = {out}（产物在 {out / ERBC_V1_DIRNAME}）")
        _log(f"native-plugins = {native_plugins or '(默认链不透传，kernel 读账本)'}")
        _log(f"JAVA_HOME={env.get('JAVA_HOME', '(未设置)')}")
        _log(f"GRADLE_USER_HOME={env.get('GRADLE_USER_HOME', '(未设置)')}")
        _log(f"ANDROID_HOME={env.get('ANDROID_HOME', '(未设置)')}")
        if args.legacy_kotlin:
            _log("$ " + shell_quote(legacy_gradle_argv(native_plugins, read_degraded_count(), out, out_explicit)))
        else:
            display_corpus = _planned_effective_corpus(
                corpus, out, patches_dir, foreign_corpus=args.foreign_corpus,
            )
            _log(f"patches-dir = {patches_dir}")
            _log(f"staging-root = {out.parent / STAGING_DIRNAME}（编译前拷语料+套 CB 补丁；erbcc 吃 <key>/ERB）")
            if not args.skip_build:
                _log("$ cargo build --release  (cwd=" + str(ERBCC_RS_DIR) + ")")
            _log("$ " + shell_quote(default_compile_argv(
                display_corpus, out, args.limit, native_plugins=native_plugins,
                foreign_corpus=args.foreign_corpus,
            )))
        return 0

    try:
        if args.legacy_kotlin:
            v1 = cmd_legacy_compile(corpus, out, native_plugins, env, spawn_log, out_explicit)
        else:
            v1 = cmd_default_compile(
                corpus, out, args.limit, native_plugins, env, spawn_log, args.skip_build,
                patches_dir, args.stage_only, args.foreign_corpus,
            )
    except SystemExit as exc:
        _err(str(exc))
        return 1

    if v1 is None:
        # --stage-only 提前结束：没有 erbc.v1 产物，不打印四件套清单。
        return 0

    _log(f"完成：{v1}")
    for name in ARTIFACT_NAMES:
        p = v1 / name
        _log(f"  {name:20s} {p.stat().st_size:>12d} B")
    return 0


if __name__ == "__main__":
    sys.exit(main())
