#!/usr/bin/env python3
"""C 组离线扫荡：把一批第三方语料逐一喂给 erbcc 的 compile 子命令，统计 encode 期崩溃。

为什么需要它：ErbcEncodeException（core-vm/.../code/ErbcFormat.kt:385，抛点集中在
ErbcWriter.kt 与 FlatStatements.kt）是**落盘期**才炸的失败 —— 解析/逐函数编译可以全绿
（0 失败、0 解析失败），然后在写 .erbc 容器时当场拒绝写出畸形产物。这种失败在
:core-vm:test / :tools:erbcc:test 的定向用例里看不见（用例只钉 eraTW 4.98x 一种语料），
只有把 C:/game 下十几款第三方语料挨个真编一遍才会暴露。本脚本就是那个「挨个真编」的
执行器：每款一条子进程、超时可控、日志按 UTF-8 落盘（Windows 控制台默认 GBK，直接看屏
会吃掉中文异常文案）、最后产出一份机器可读 JSON + 一份人读 Markdown。

它**不**改任何源码、不调 gradle、不碰语料；只读语料、只写自己 --out 下的东西。

用法（在仓根或任意目录，脚本自己找路径）：

    # 1) 先看会扫哪些语料（不编译）
    python devtools/erbcc_corpus_sweep.py --corpus-root C:/game --list

    # 2) 自检：只跑 3 款小语料
    python devtools/erbcc_corpus_sweep.py --corpus-root C:/game \
        --out tools/erbcc/build/corpus-sweep --only eraSQC,eraMaouEx,eraAV

    # 3) 全量（十几款，约 1 小时；建议后台跑）
    python devtools/erbcc_corpus_sweep.py --corpus-root C:/game \
        --out C:/DSH/compat-series/verify --report-name corpus-sweep

    # 4) 换一份刚 build 出来的产物做前后对比（不重编 Kotera）
    python devtools/erbcc_corpus_sweep.py --corpus-root C:/game \
        --dist <另一份 installDist 根>
    # 也可以直接给 classpath（jar 目录或一组 jar）：
    python devtools/erbcc_corpus_sweep.py --corpus-root C:/game --classpath <dir-or-jars>

产物（--out，默认 tools/erbcc/build/corpus-sweep）：
- <report-name>.json  机器可读：每款 exit / 耗时 / 判定 / encode 崩溃文案 / 首个异常栈
- <report-name>.md    人读：环境 + 汇总表 + 每笔 encode 崩溃的现场（消息 + 栈 + 编译读数）
- <report-name>-logs/<语料>.{out,err,log}.txt  原始输出（UTF-8）
每编完一款就原子重写两份报告，因此中途被掐断也留得下已完成的读数。

判定（verdict）：
- ENCODE_CRASH  真的抛了 ErbcEncodeException（本脚本要抓的东西）
- OK            exit 0，产物落盘
- COMPILE_FAIL  exit 非 0 但只是解析/逐函数编译失败（第三方语料缺方言能力时的正常形态）
- TIMEOUT       超过 --timeout
- OOM           OutOfMemoryError（heap 不够，不是 encode 缺陷）
- CRASH_OTHER   别的未捕获异常（靠 exception_type 区分）
- EXIT_<n>      仅非 0 且无任何可识别异常/失败读数

退出码：0 = 全部跑完（无论有没有 encode 崩溃，结果看报告）；2 = 参数/环境错误；
3 = 带 --fail-on-encode-crash 时发现 encode 崩溃。

环境：
- JDK：--java → JAVA_HOME → PATH 上的 java → 本机开发约定 C:/DSH/jdk17。
  直接 java -cp <dist>/lib/* 启动 com.eratw.port.erbcc.MainKt，不经过 installDist 的
  erbcc.bat（避免 cmd 包装层对含中文/空格的语料路径做二次引号处理）。
- 产物 dist：--dist（默认 tools/erbcc/build/install/erbcc，即 :tools:erbcc:installDist
  的落点），或 --classpath 直接给 jar。编 Kotera 自身不在本脚本职责内，见 README。
"""

from __future__ import annotations

import argparse
import json
import os
import re
import shutil
import subprocess
import sys
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parent

DEFAULT_DIST = REPO / "tools" / "erbcc" / "build" / "install" / "erbcc"
DEFAULT_OUT = REPO / "tools" / "erbcc" / "build" / "corpus-sweep"

MAIN_CLASS = "com.eratw.port.erbcc.MainKt"
ENCODE_MARK = "ErbcEncodeException"
DEFAULT_TIMEOUT = 1800
DEFAULT_HEAP = "6g"

# Markdown 里的行内代码 / 围栏都用 chr(96) 拼，源码本身不出现反引号（免得各种宿主包装层
# 把它当自己的转义符吃掉）。
BT = chr(96)
FENCE = BT * 3

# 首个未捕获异常的两种长相：Exception in thread "main" <type>: <msg>（Java 主线程）
# 与裸 <type>: <msg>（个别被包装过的路径）。前者优先。
RE_THREAD_EXC = re.compile(r'^Exception in thread "[^"]*" ([A-Za-z_$][\w.$]*)(?:: (.*))?$', re.M)
RE_BARE_EXC = re.compile(r"^([A-Za-z_$][\w.$]*(?:Exception|Error))(?:: (.*))?$", re.M)
# 编译：文件 351  切片 3419  成功 3420  失败 0  解析失败切片 11  事件入口 2  （44492 ms）
RE_STATS = re.compile(
    r"编译[:：]\s*文件\s*(\d+)\s+切片\s*(\d+)\s+成功\s*(\d+)\s+失败\s*(\d+)"
    r"\s+解析失败切片\s*(\d+)\s+事件入口\s*(\d+)"
)
RE_COMPILE_FAILS = re.compile(r"编译失败\s*(\d+)\s*条")
RE_PARALLEL = re.compile(r"切片段耗时\s*(\d+)\s*ms\s*→\s*(\d+)\s*切片\s*/\s*(\d+)\s*解析失败")
RE_ARTIFACT_DONE = "=== 落盘完成 ==="


def code(s) -> str:
    """Markdown 行内代码。"""
    return BT + str(s) + BT


# ---------------------------------------------------------------------------
# 环境解析
# ---------------------------------------------------------------------------

def die(msg: str) -> None:
    sys.stderr.write(f"[corpus-sweep] {msg}\n")
    raise SystemExit(2)


def find_java(explicit: str | None) -> Path:
    """定位 java 可执行文件：显式 → JAVA_HOME → 本机开发约定 → PATH。

    显式给错了直接退 2，不静默回退（否则前后对比会悄悄换了 JDK）。
    """
    def exe_of(jdk: Path) -> Path:
        return jdk / "bin" / ("java.exe" if os.name == "nt" else "java")

    if explicit:
        p = Path(explicit)
        cand = exe_of(p) if p.is_dir() else p
        if not cand.exists():
            die(f"--java 指的对象不存在：{explicit}（既不是 java 可执行文件，也不是 JDK 根）")
        return cand

    for cand in (
        os.environ.get("JAVA_HOME"),
        # 本机开发约定（AGENTS §5：两宿主机的 ASCII junction / 共享根工具链）
        r"C:/DSH/jdk17",
        r"C:/DSH/jdk-17",
        r"C:/DSH/eratw-安卓移植计划/.tooling/jdk-17.0.20.1+1",
    ):
        if not cand:
            continue
        p = Path(cand)
        if exe_of(p).exists():
            return exe_of(p)

    which = shutil.which("java")
    if which:
        return Path(which)
    die("找不到 java：用 --java 指定 JDK 根或 java 可执行文件（或设 JAVA_HOME）")
    raise AssertionError("unreachable")


def resolve_classpath(dist: str | None, classpath: str | None) -> list[str]:
    """解析 classpath。dist 指 installDist 根（<dist>/lib 下全是 jar），classpath 更直接。"""
    if classpath:
        entries: list[str] = []
        for raw in classpath.split(os.pathsep):
            raw = raw.strip()
            if not raw:
                continue
            p = Path(raw)
            if p.is_dir():
                jars = sorted(p.glob("*.jar"))
                if jars:
                    entries.extend(str(j) for j in jars)
                else:
                    # 没有 jar 就是 class 输出目录（build/classes/kotlin/main 这种），整条交给 JVM
                    entries.append(str(p))
            elif p.is_file():
                entries.append(str(p))
            else:
                die(f"--classpath 项不存在：{p}")
        if not entries:
            die("--classpath 为空")
        return entries

    root = Path(dist) if dist else DEFAULT_DIST
    lib = root / "lib"
    if not lib.is_dir():
        die(
            f"找不到 erbcc 产物：{lib}\n"
            "  修法一：先编产物（需抢构建槽）\n"
            "    python C:/DSH/compat-series/tools/build_slot.py acquire <lane>\n"
            "    ./gradlew --configure-on-demand :tools:erbcc:installDist\n"
            "  修法二：用 --dist 指向别的 installDist 根，或 --classpath 直接给 jar"
        )
    jars = sorted(lib.glob("*.jar"))
    if not jars:
        die(f"产物目录里没有 jar：{lib}")
    # lib/* 通配交给 JVM 自己展开：jar 名随版本变，逐名单列反而脆。
    return [str(lib / "*")]


# ---------------------------------------------------------------------------
# 语料发现
# ---------------------------------------------------------------------------

def discover_corpora(root: Path) -> list[dict]:
    """找 root 下一层「有 ERB 子目录」的游戏根；root 自己就是游戏根时只算一款。"""
    if not root.is_dir():
        die(f"--corpus-root 不是目录：{root}")
    found: list[dict] = []
    if (root / "ERB").is_dir():
        found.append(_corpus_entry(root))
    else:
        for child in sorted(root.iterdir(), key=lambda p: p.name.lower()):
            if child.is_dir() and (child / "ERB").is_dir():
                found.append(_corpus_entry(child))
    if not found:
        die(f"{root} 下没有找到任何含 ERB 子目录的游戏根")
    return found


def _corpus_entry(game_root: Path) -> dict:
    return {"name": game_root.name, "game_root": str(game_root), "erb_dir": str(game_root / "ERB")}


def count_sources(erb_dir: str) -> tuple[int, int, int]:
    """(erb 数, erh 数, 字节数)；只数不解析。"""
    erb = erh = nbytes = 0
    for dirpath, _dirnames, filenames in os.walk(erb_dir):
        for fn in filenames:
            low = fn.lower()
            if low.endswith(".erb"):
                erb += 1
            elif low.endswith(".erh"):
                erh += 1
            else:
                continue
            try:
                nbytes += os.path.getsize(os.path.join(dirpath, fn))
            except OSError:
                pass
    return erb, erh, nbytes


def select(corpora: list[dict], only: str | None) -> list[dict]:
    if not only:
        return corpora
    needles = [s.strip().lower() for s in only.split(",") if s.strip()]
    if not needles:
        die("--only 为空")
    picked = [c for c in corpora if any(n in c["name"].lower() for n in needles)]
    if not picked:
        avail = "、".join(c["name"] for c in corpora)
        die(f"--only {only} 没匹配到任何语料。可选：{avail}")
    return picked


def sort_corpora(corpora: list[dict], how: str) -> list[dict]:
    if how == "name":
        return sorted(corpora, key=lambda c: c["name"].lower())
    if how == "size-desc":
        return sorted(corpora, key=lambda c: (-c.get("erb_count", 0), c["name"].lower()))
    return sorted(corpora, key=lambda c: (c.get("erb_count", 0), c["name"].lower()))


# ---------------------------------------------------------------------------
# 子进程执行 + 崩溃判定
# ---------------------------------------------------------------------------

def decode_utf8(raw: bytes) -> tuple[str, bool]:
    """按 UTF-8 解；解不动就带替换落盘（并让上层记一笔，别把乱码当正常读数）。"""
    try:
        text = raw.decode("utf-8")
        replaced = False
    except UnicodeDecodeError:
        text = raw.decode("utf-8", errors="replace")
        replaced = True
    return text.replace("\r\n", "\n").replace("\r", "\n"), replaced


def terminate_tree(proc: subprocess.Popen) -> None:
    """杀整棵进程树：Windows 上 java 可能再派生子进程，只 kill 父会留孤儿占内存。"""
    if proc.poll() is not None:
        return
    if os.name == "nt":
        subprocess.run(
            ["taskkill", "/F", "/T", "/PID", str(proc.pid)],
            capture_output=True, check=False,
        )
    else:
        try:
            os.killpg(os.getpgid(proc.pid), 9)
        except OSError:
            proc.kill()
    try:
        proc.wait(timeout=30)
    except subprocess.TimeoutExpired:
        proc.kill()


def run_compile(cmd: list[str], cwd: Path, timeout_s: int, env: dict[str, str]) -> dict:
    """跑一条 compile，返回原始输出与计时；超时杀树后仍把已产出的输出收回。"""
    kwargs: dict = {}
    if os.name == "nt":
        kwargs["creationflags"] = subprocess.CREATE_NEW_PROCESS_GROUP
    else:
        kwargs["start_new_session"] = True
    t0 = time.time()
    proc = subprocess.Popen(
        cmd, cwd=str(cwd), env=env,
        stdout=subprocess.PIPE, stderr=subprocess.PIPE, **kwargs,
    )
    timed_out = False
    try:
        out_b, err_b = proc.communicate(timeout=timeout_s)
    except subprocess.TimeoutExpired:
        timed_out = True
        terminate_tree(proc)
        try:
            out_b, err_b = proc.communicate(timeout=60)
        except subprocess.TimeoutExpired:
            out_b, err_b = b"", b""
    elapsed = time.time() - t0
    stdout, out_replaced = decode_utf8(out_b)
    stderr, err_replaced = decode_utf8(err_b)
    return {
        "exit_code": proc.returncode,
        "timed_out": timed_out,
        "elapsed_s": round(elapsed, 2),
        "stdout": stdout,
        "stderr": stderr,
        "output_decode_replaced": out_replaced or err_replaced,
    }


def classify(stdout: str, stderr: str, exit_code, timed_out: bool) -> dict:
    """把一次 compile 的原始输出判成读数：谁崩了、崩在哪、是不是本脚本要抓的 encode 崩溃。"""
    both = stdout + "\n" + stderr
    info: dict = {
        "verdict": None,
        "encode_crash": False,
        "encode_messages": [],
        "exception_type": None,
        "exception_message": None,
        "stack": [],
        "stats": None,
        "compile_failures": None,
        "parse_failures": None,
        "artifact_written": RE_ARTIFACT_DONE in stdout,
    }

    m = RE_STATS.search(both)
    if m:
        info["stats"] = {
            "files": int(m.group(1)),
            "slices": int(m.group(2)),
            "compiled": int(m.group(3)),
            "failed": int(m.group(4)),
            "parse_failures": int(m.group(5)),
            "event_entries": int(m.group(6)),
        }
        info["parse_failures"] = info["stats"]["parse_failures"]
    else:
        m2 = RE_PARALLEL.search(both)
        if m2:
            info["parse_failures"] = int(m2.group(3))

    m = RE_COMPILE_FAILS.search(both)
    if m:
        info["compile_failures"] = int(m.group(1))

    # 首个未捕获异常（栈取这次异常后面的连续 at 行，最多 8 帧）
    search_text = stderr if RE_THREAD_EXC.search(stderr) else both
    em = RE_THREAD_EXC.search(search_text) or RE_BARE_EXC.search(stderr) or RE_BARE_EXC.search(both)
    if em:
        info["exception_type"] = em.group(1)
        info["exception_message"] = (em.group(2) or "").strip()
        tail = search_text[em.end():]
        for line in tail.splitlines():
            s = line.strip()
            if s.startswith("at ") and len(info["stack"]) < 8:
                info["stack"].append(s)
            elif info["stack"]:
                break
            elif s:
                break

    if ENCODE_MARK in both:
        info["encode_crash"] = True
        info["encode_messages"] = _dedupe([s.strip() for s in re.findall(r"ErbcEncodeException[:：]\s*(.+)", both)])
        if not info["exception_type"]:
            info["exception_type"] = "com.eratw.port.core.code.ErbcEncodeException"
        if info["exception_message"] is None and info["encode_messages"]:
            info["exception_message"] = info["encode_messages"][0]

    # 判定优先级：超时 > encode 崩溃 > OOM > 成功 > 解析/编译失败 > 其他崩溃
    if timed_out:
        info["verdict"] = "TIMEOUT"
    elif info["encode_crash"]:
        info["verdict"] = "ENCODE_CRASH"
    elif "OutOfMemoryError" in both:
        info["verdict"] = "OOM"
    elif exit_code == 0:
        info["verdict"] = "OK"
    elif info["compile_failures"] or info["parse_failures"] or (info["stats"] and info["stats"]["failed"]):
        info["verdict"] = "COMPILE_FAIL"
    elif info["exception_type"]:
        info["verdict"] = "CRASH_OTHER"
    else:
        info["verdict"] = f"EXIT_{exit_code}"
    return info


def _dedupe(items: list[str]) -> list[str]:
    seen: set[str] = set()
    out: list[str] = []
    for it in items:
        if it and it not in seen:
            seen.add(it)
            out.append(it)
    return out


# ---------------------------------------------------------------------------
# 报告
# ---------------------------------------------------------------------------

def write_reports(out: Path, report_name: str, payload: dict) -> None:
    """原子重写 JSON + Markdown（先写 .tmp 再 os.replace，半截文件不会冒充读数）。"""
    out.mkdir(parents=True, exist_ok=True)
    _atomic_write(out / f"{report_name}.json", json.dumps(payload, ensure_ascii=False, indent=2) + "\n")
    _atomic_write(out / f"{report_name}.md", render_markdown(payload))


def _prune_empty_dir(path: Path) -> None:
    """删完某款产物后，把已经空掉的 <name>-artifacts 根也收掉（只删空目录，不递归）。"""
    try:
        if path.is_dir() and not any(path.iterdir()):
            path.rmdir()
    except OSError:
        pass


def _atomic_write(path: Path, text: str) -> None:
    tmp = path.with_name(path.name + ".tmp")
    tmp.write_text(text, encoding="utf-8", newline="\n")
    os.replace(tmp, path)


def render_markdown(payload: dict) -> str:
    env = payload["env"]
    rows = payload["corpora"]
    totals = payload["totals"]
    lines: list[str] = []
    lines.append("# 离线语料 encode-crash 扫荡读数")
    lines.append("")
    lines.append(f"- 生成时间：{payload['generated_at']}")
    lines.append(f"- 语料根：{code(env['corpus_root'])}")
    if env.get("classpath"):
        joined = "；".join(env["classpath"])
        lines.append(f"- classpath：{code(_short(joined, 240))}")
    else:
        lines.append(f"- erbcc 产物：{code(env['dist'])}")
    lines.append(f"- java：{code(env['java'])}（JVM 选项 {code(env['jvm_opts'])}）")
    lines.append(f"- 编译档：{code(env['mode'])}；每款超时：{env['timeout_s']}s；"
                 "strict 档遇解析失败本来就退 1，故 COMPILE_FAIL 不等于缺陷")
    lines.append(f"- 语料数：{totals['corpora']}；**encode 崩溃：{totals['encode_crash']}**")
    lines.append("")
    lines.append("## 汇总")
    lines.append("")
    lines.append("| 语料 | erb | 判定 | exit | 耗时(s) | 解析失败 | 编译失败 | encode 崩溃文案 |")
    lines.append("|---|---:|---|---:|---:|---:|---:|---|")
    for r in rows:
        msg = ""
        if r["encode_messages"]:
            msg = _md_cell(_short(r["encode_messages"][0], 90))
        verdict = f"**{r['verdict']}**" if r["verdict"] == "ENCODE_CRASH" else r["verdict"]
        lines.append(
            f"| {_md_cell(r['name'])} | {r['erb_count']} | {verdict} | {r['exit_code']} "
            f"| {r['elapsed_s']:.1f} | {_fmt(r['parse_failures'])} | {_fmt(r['compile_failures'])} | {msg} |"
        )
    lines.append("")
    lines.append("判定口径：ENCODE_CRASH = 真抛 ErbcEncodeException（本脚本要抓的）；"
                 "COMPILE_FAIL = 只是解析/逐函数编译失败（第三方语料缺方言能力时的正常形态，不落盘）；"
                 "OK = 产物落盘；TIMEOUT / OOM / CRASH_OTHER 见脚本头注释。")
    lines.append("")

    crashes = [r for r in rows if r["encode_crash"]]
    lines.append("## encode 崩溃现场")
    lines.append("")
    if not crashes:
        lines.append("本轮未捕获到任何 ErbcEncodeException。")
        lines.append("")
    for r in crashes:
        lines.append(f"### {r['name']}（erb {r['erb_count']}，exit {r['exit_code']}，{r['elapsed_s']:.1f}s）")
        lines.append("")
        for msg in r["encode_messages"]:
            lines.append(FENCE)
            lines.append(f"ErbcEncodeException: {msg}")
            lines.append(FENCE)
        if r["stats"]:
            s = r["stats"]
            lines.append(
                f"崩溃前的编译读数：文件 {s['files']} / 切片 {s['slices']} / 成功 {s['compiled']} / "
                f"失败 {s['failed']} / 解析失败切片 {s['parse_failures']} —— "
                "即**解析与逐函数编译全绿、落盘期才炸**。"
            )
        elif r["parse_failures"] is not None:
            lines.append(f"崩溃前解析失败切片：{r['parse_failures']}。")
        if r["stack"]:
            lines.append("")
            lines.append("栈（前 8 帧）：")
            lines.append("")
            lines.append(FENCE)
            for fr in r["stack"]:
                lines.append(fr)
            lines.append(FENCE)
        lines.append("")
        lines.append(f"原始输出：{code(r['log'])}")
        lines.append("")

    others = [r for r in rows if r["verdict"] in ("CRASH_OTHER", "OOM", "TIMEOUT")]
    if others:
        lines.append("## 需要人看一眼的非 encode 异常")
        lines.append("")
        for r in others:
            lines.append(f"- **{r['name']}** {code(r['verdict'])}："
                         f"{code(r['exception_type'] or '—')} {_short(r['exception_message'] or '', 160)}"
                         f"（日志 {code(r['log'])}）")
        lines.append("")

    fail = [r for r in rows if r["verdict"] == "COMPILE_FAIL"]
    if fail:
        lines.append("## COMPILE_FAIL 明细（不是本脚本要抓的崩溃，仅留档）")
        lines.append("")
        for r in fail:
            lines.append(f"- **{r['name']}**：解析失败切片 {_fmt(r['parse_failures'])}、"
                         f"编译失败 {_fmt(r['compile_failures'])}（日志 {code(r['log'])}）")
        lines.append("")
    return "\n".join(lines) + "\n"


def _md_cell(s: str) -> str:
    return str(s).replace("|", "\\|").replace("\n", " ")


def _short(s: str, n: int) -> str:
    s = " ".join(str(s).split())
    return s if len(s) <= n else s[: n - 1] + "…"


def _fmt(v) -> str:
    return "—" if v is None else str(v)


# ---------------------------------------------------------------------------
# 主流程
# ---------------------------------------------------------------------------

def build_cmd(java: Path, cp: list[str], erb_dir: str, out_dir: Path, args, heap: str) -> list[str]:
    cmd = [
        str(java),
        "-Dfile.encoding=UTF-8",
        "-Dsun.stdout.encoding=UTF-8",
        "-Dsun.stderr.encoding=UTF-8",
        f"-Xmx{heap}",
        "-cp",
        os.pathsep.join(cp),
        MAIN_CLASS,
        "compile",
        "--corpus", erb_dir,
        "--out", str(out_dir),
        "--mode", args.mode,
    ]
    if args.foreign_corpus:
        cmd.append("--foreign-corpus")
    if args.require_fold:
        cmd.append("--require-fold")
    if args.limit:
        cmd += ["--limit", str(args.limit)]
    return cmd


def _rel(p: Path, base: Path) -> str:
    try:
        return str(p.resolve().relative_to(base.resolve()))
    except ValueError:
        return str(p)


def _totals(results: list[dict]) -> dict:
    totals: dict = {"corpora": len(results), "encode_crash": 0}
    for r in results:
        totals["encode_crash"] += 1 if r["encode_crash"] else 0
        totals[r["verdict"]] = totals.get(r["verdict"], 0) + 1
    return totals


def _write_logs(logs_dir: Path, safe: str, run: dict) -> dict:
    paths = {
        "out": logs_dir / f"{safe}.out.txt",
        "err": logs_dir / f"{safe}.err.txt",
        "log": logs_dir / f"{safe}.log.txt",
    }
    paths["out"].write_text(run["stdout"], encoding="utf-8", newline="\n")
    paths["err"].write_text(run["stderr"], encoding="utf-8", newline="\n")
    merged = (
        f"# corpus-sweep: exit={run['exit_code']} elapsed={run['elapsed_s']:.2f}s "
        f"timed_out={run['timed_out']}\n"
        f"# ---- stdout ----\n{run['stdout']}\n# ---- stderr ----\n{run['stderr']}\n"
    )
    paths["log"].write_text(merged, encoding="utf-8", newline="\n")
    return paths


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(
        description="离线语料批量编译 + encode 期崩溃扫荡（只读语料，只写 --out）",
        formatter_class=argparse.RawDescriptionHelpFormatter,
    )
    ap.add_argument("--corpus-root", default="C:/game",
                    help="语料根（其下一层「含 ERB 子目录的目录」各算一款；根自己就是游戏根时算一款）。默认 C:/game")
    ap.add_argument("--out", default=str(DEFAULT_OUT),
                    help=f"报告与日志输出目录。默认 {DEFAULT_OUT}")
    ap.add_argument("--report-name", default="sweep",
                    help="报告文件名主干（<name>.json / <name>.md / <name>-logs/）。默认 sweep")
    ap.add_argument("--only", default=None,
                    help="只跑匹配的语料，逗号分隔、大小写不敏感的子串匹配（如 eraSQC,eraAV）")
    ap.add_argument("--timeout", type=int, default=DEFAULT_TIMEOUT,
                    help=f"每款超时秒数，超时杀进程树。默认 {DEFAULT_TIMEOUT}")
    ap.add_argument("--limit", type=int, default=None,
                    help="透传 erbcc --limit（只编前 N 个文件；降级档，不是正式产物口径）")
    ap.add_argument("--mode", choices=("strict", "compat"), default="strict",
                    help="erbcc 编译档。默认 strict（compat 档还要 --allow-parse-failures，本脚本未透传）")
    ap.add_argument("--foreign-corpus", dest="foreign_corpus", action="store_true", default=True,
                    help="按第三方语料编（erbcc --foreign-corpus；默认开，C:/game 全是第三方）")
    ap.add_argument("--no-foreign-corpus", dest="foreign_corpus", action="store_false",
                    help="按 eraTW 本家口径编（不给 --foreign-corpus）")
    ap.add_argument("--require-fold", action="store_true",
                    help="给 erbcc --require-fold（只对 eraTW 本家口径有意义；第三方语料别开）")
    ap.add_argument("--dist", default=None,
                    help=f"erbcc installDist 根（其 lib/ 下全是 jar）。默认 {DEFAULT_DIST}")
    ap.add_argument("--classpath", default=None,
                    help="直接给 classpath（jar 目录或多条 jar，os.pathsep 分隔）；给了就忽略 --dist")
    ap.add_argument("--java", default=None, help="java 可执行文件或 JDK 根；默认按 JAVA_HOME→本机约定→PATH")
    ap.add_argument("--heap", default=DEFAULT_HEAP, help=f"编译 JVM 堆。默认 {DEFAULT_HEAP}")
    ap.add_argument("--sort", choices=("size-asc", "size-desc", "name"), default="size-asc",
                    help="跑的顺序（小语料先跑，早出读数）。默认 size-asc")
    ap.add_argument("--keep-artifacts", action="store_true",
                    help="保留每款编译产物（默认每款跑完删掉，只留日志）")
    ap.add_argument("--list", action="store_true", help="只列会扫的语料，不编译")
    ap.add_argument("--fail-on-encode-crash", action="store_true",
                    help="发现 encode 崩溃时退出码 3（CI 用；默认 0）")
    args = ap.parse_args(argv)

    corpus_root = Path(args.corpus_root).resolve()
    out = Path(args.out).resolve()

    corpora = discover_corpora(corpus_root)
    corpora = select(corpora, args.only)
    if args.list:
        for c in sort_corpora(corpora, args.sort):
            erb, erh, nbytes = count_sources(c["erb_dir"])
            print(f"{c['name']}\terb={erb}\terh={erh}\tbytes={nbytes}")
        return 0

    java = find_java(args.java)
    cp = resolve_classpath(args.dist, args.classpath)
    for c in corpora:
        erb, erh, nbytes = count_sources(c["erb_dir"])
        c["erb_count"], c["erh_count"], c["bytes"] = erb, erh, nbytes
    corpora = sort_corpora(corpora, args.sort)

    logs_dir = out / f"{args.report_name}-logs"
    art_root = out / f"{args.report_name}-artifacts"
    logs_dir.mkdir(parents=True, exist_ok=True)

    # 子进程环境：剥掉会往 stderr 打 banner 的 JVM 注入开关，保证输出可判读。
    env = dict(os.environ)
    for k in ("JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS"):
        env.pop(k, None)

    jvm_opts = f"-Xmx{args.heap} -Dfile.encoding=UTF-8"
    payload: dict = {
        "generated_at": time.strftime("%Y-%m-%dT%H:%M:%S%z"),
        "env": {
            "host": os.environ.get("COMPUTERNAME", ""),
            "corpus_root": str(corpus_root),
            "dist": args.dist if args.dist else ("" if args.classpath else str(DEFAULT_DIST)),
            "classpath": cp if args.classpath else None,
            "java": str(java),
            "jvm_opts": jvm_opts,
            "mode": args.mode,
            "timeout_s": args.timeout,
            "repo": str(REPO),
        },
        "totals": {},
        "corpora": [],
    }
    results: list[dict] = []
    encode_crash_count = 0

    for idx, c in enumerate(corpora, 1):
        name = c["name"]
        safe = re.sub(r'[<>:"/\\|?*]', "_", name)
        art_dir = art_root / safe
        cmd = build_cmd(java, cp, c["erb_dir"], art_dir, args, args.heap)
        print(f"[{idx}/{len(corpora)}] {name}（erb {c['erb_count']}）…", flush=True)
        run = run_compile(cmd, REPO, args.timeout, env)
        info = classify(run["stdout"], run["stderr"], run["exit_code"], run["timed_out"])

        log_files = _write_logs(logs_dir, safe, run)
        if not args.keep_artifacts:
            shutil.rmtree(art_dir, ignore_errors=True)
            _prune_empty_dir(art_root)

        if info["encode_crash"]:
            encode_crash_count += 1
        results.append({
            "name": name,
            "game_root": c["game_root"],
            "erb_dir": c["erb_dir"],
            "erb_count": c["erb_count"],
            "erh_count": c["erh_count"],
            "bytes": c["bytes"],
            "exit_code": run["exit_code"],
            "elapsed_s": run["elapsed_s"],
            "timed_out": run["timed_out"],
            "verdict": info["verdict"],
            "encode_crash": info["encode_crash"],
            "encode_messages": info["encode_messages"],
            "exception_type": info["exception_type"],
            "exception_message": info["exception_message"],
            "stack": info["stack"],
            "stats": info["stats"],
            "parse_failures": info["parse_failures"],
            "compile_failures": info["compile_failures"],
            "artifact_written": info["artifact_written"],
            "output_decode_replaced": run["output_decode_replaced"],
            "command": cmd,
            "log": _rel(log_files["log"], out),
            "logs": {k: _rel(v, out) for k, v in log_files.items()},
        })
        payload["corpora"] = results
        payload["totals"] = _totals(results)
        write_reports(out, args.report_name, payload)

        flag = "  <<< ENCODE CRASH" if info["encode_crash"] else ""
        print(f"    → {info['verdict']}  exit={run['exit_code']}  {run['elapsed_s']:.1f}s"
              f"  解析失败={_fmt(info['parse_failures'])}{flag}", flush=True)

    payload["totals"] = _totals(results)
    payload["finished_at"] = time.strftime("%Y-%m-%dT%H:%M:%S%z")
    write_reports(out, args.report_name, payload)

    totals = payload["totals"]
    print("")
    print(f"完成：{totals['corpora']} 款，encode 崩溃 {totals['encode_crash']} 款"
          f"（OK {totals.get('OK', 0)} / COMPILE_FAIL {totals.get('COMPILE_FAIL', 0)}）")
    print(f"报告：{out / (args.report_name + '.md')}")
    print(f"      {out / (args.report_name + '.json')}")
    if args.fail_on_encode_crash and encode_crash_count:
        return 3
    return 0


if __name__ == "__main__":
    sys.exit(main())
