#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""perf_bench.py —— erbcc-rs 编译器性能回归闸（PERF-01，契约 CONTRACT-PERF-RUSTC-B1 Lane A）。

三档语料 × N 次（默认 3）取中位数，输出墙钟 + 峰值 RSS，并解析 `[erbcc-timing]`
相位行把 collect 相位耗时一并记录。被测命令是纯 Rust 的 `family-cmp`
（不碰 gradle/JVM），语料与基线只读。

口径（重要，读数只做相对比较）：
  * 墙钟 = perf_bench 在父进程侧计的 family-cmp 进程全程耗时，含
    「装载 402 MB 对拍基线 + 逐条对拍」的工具固定开销（PLAN §2.2：全量 ≈105 s），
    故绝对值 ≠ 编译器成本；回归闸只看相对变化。
  * collect 相位 = stderr `[erbcc-timing] label=collect ...` 行的 `total=`
    （不含对拍开销，是 PLAN §2.2 口径的 160.1 s 那条尺子）。
  * 峰值 RSS = 父进程侧对被测子进程按 PID 轮询 PowerShell
    `Get-Process -Id <pid>` 的 `WorkingSet64`（约 0.5 s 间隔）取最大值。
    不进编译器、不加任何测量钩子。
  * 小档语料切法：从语料 ERB 根按 relpath 排序取前 N 个 `.erb`（保相对路径），
    连同 ERB 树内全部 `.erh` 头与 game-root 的 `CSV/` 关键字表一并**真复制**到
    `/nonexistent/work-root/.tmp/perfbench/tier<N>/`。铁律：禁写语料根；禁 junction/symlink/hardlink
    指回语料根。

用法：
  python perf_bench.py --tier 1 --runs 3                 # 单档跑 3 次，打印读数
  python perf_bench.py --tier full --runs 3 --json r.json
  python perf_bench.py --record                          # 三档×3 并写基线 perf-baseline.json
  python perf_bench.py --tier 500 --record               # 单档重录基线（按档合并覆盖）
  python perf_bench.py --check                           # 三档×3 并对入库基线判红（>10% 退出码 1）
  python perf_bench.py --tier 1 --check                  # 单档判红

注入自证：环境变量 `PERFBENCH_INJECT_DELAY=<秒>` 会在计量时给每次墙钟人为加上
该延迟（模拟读数退化），用于演示 --check 报红。只影响 perf_bench 记的数，
不触碰被测进程。

判红口径：任一档墙钟中位数 > 基线 × 1.10 ⇒ 打印超幅并退出码 1。
"""

from __future__ import annotations

import argparse
import json
import os
import shutil
import statistics
import subprocess
import sys
import threading
import time
from pathlib import Path

# ---------------- 环境事实（CONTRACT §1，devmachine-B 机） ----------------

KOTERA_ROOT = Path(r"/nonexistent/work-root/kotera-android")
GAME_ROOT = KOTERA_ROOT / "eraTW4.981-261116-EAGLOV3"
CORPUS_ERB = GAME_ROOT / "ERB"
BASELINE_ERBC = Path(r"/nonexistent/work-root/rust8-baseline/full/erbc.v1/program.erbc")
TMP_ROOT = Path(r"/nonexistent/work-root/.tmp/perfbench")

REPO_DEVTOOLS = Path(__file__).resolve().parent          # kotera-android/devtools
ERBCC_RS = REPO_DEVTOOLS.parent / "tools" / "erbcc-rs"
FAMILY_CMP = ERBCC_RS / "target" / "release" / "family-cmp.exe"
BASELINE_JSON = REPO_DEVTOOLS / "perf-baseline.json"

TIERS = ("1", "500", "full")
CHECK_THRESHOLD = 0.10        # 任一档比基线慢 >10% 判红
RSS_SAMPLE_INTERVAL_MS = 500  # 约 1Hz（0.5s 间隔，够抓 402 MB 编码期的峰值）


def log(msg: str) -> None:
    print(msg, flush=True)


# ---------------- 小档语料切分（真复制，禁写语料根） ----------------

def list_corpus() -> tuple[list[Path], list[Path]]:
    """返回（按 relpath 排序的全部 .erb，全部 .erh）。relpath 相对 CORPUS_ERB，'/' 分隔。"""
    erbs: list[Path] = []
    erhs: list[Path] = []
    for dirpath, _dirnames, filenames in os.walk(CORPUS_ERB):
        for fn in filenames:
            p = Path(dirpath) / fn
            if fn.lower().endswith(".erb"):
                erbs.append(p)
            elif fn.lower().endswith(".erh"):
                erhs.append(p)
    erbs.sort(key=lambda p: p.relative_to(CORPUS_ERB).as_posix())
    erhs.sort(key=lambda p: p.relative_to(CORPUS_ERB).as_posix())
    return erbs, erhs


def stage_tier(tier: str) -> Path:
    """把小档语料真复制到 /nonexistent/work-root/.tmp/perfbench/tier<N>/，返回 staging（= --game-root）。

    staging 已存在时**复用并覆盖写**（语料只读、集合固定，覆盖安全），
    不做批量删除（既有目录里的旧文件不会被清，但集合不变 ⇒ 无污染）。
    """
    n = int(tier)
    staging = TMP_ROOT / f"tier{n}"
    erb_dst = staging / "ERB"
    erb_dst.mkdir(parents=True, exist_ok=True)

    erbs, erhs = list_corpus()
    if len(erbs) < n:
        raise SystemExit(f"语料 .erb 只有 {len(erbs)} 个，不足 {n}")
    for src in erbs[:n] + erhs:  # 前 N 个 .erb + 全部 .erh 头（自洽小语料）
        rel = src.relative_to(CORPUS_ERB)
        dst = erb_dst / rel
        dst.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(src, dst)   # 真复制；禁 junction/symlink/hardlink 指回语料根

    # CSV/ 关键字表（1.3 MB）也真复制，保证小档与全量同口径（keyword-tables 非空）
    csv_src = GAME_ROOT / "CSV"
    if csv_src.is_dir():
        shutil.copytree(csv_src, staging / "CSV", dirs_exist_ok=True)
    return staging


def ensure_corpus_root_for_full() -> Path:
    """全量档直接用语料根（只读），无需 staging。"""
    return GAME_ROOT


# ---------------- 峰值 RSS：父进程侧 PowerShell 轮询采样 ----------------

class RssSampler(threading.Thread):
    """按 PID 轮询 `Get-Process -Id <pid>` 的 WorkingSet64，取最大值。

    一个常驻 PowerShell 进程内部循环采样（约 0.5 s 一次），避免反复冷启动
    powershell.exe；被测进程退出后循环自行 break。
    """

    def __init__(self, pid: int) -> None:
        super().__init__(daemon=True)
        self._proc = subprocess.Popen(
            [
                "powershell", "-NoProfile", "-NonInteractive", "-Command",
                "$p0 = %d; while ($true) {"
                " $p = Get-Process -Id $p0 -ErrorAction SilentlyContinue;"
                " if ($null -eq $p) { break }"
                " [Console]::Out.WriteLine($p.WorkingSet64);"
                " Start-Sleep -Milliseconds %d }" % (pid, RSS_SAMPLE_INTERVAL_MS),
            ],
            stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL,
            text=True,
            encoding="utf-8",
            errors="replace",
        )
        self.peak_ws = 0  # bytes
        self.samples = 0

    def run(self) -> None:
        assert self._proc.stdout is not None
        for line in self._proc.stdout:
            try:
                ws = int(line.strip())
            except ValueError:
                continue
            self.samples += 1
            if ws > self.peak_ws:
                self.peak_ws = ws

    def stop(self) -> None:
        try:
            self._proc.kill()
        except OSError:
            pass


# ---------------- 计量一次 ----------------

def parse_timing_lines(stderr_text: str) -> dict:
    """解析 `[erbcc-timing]` 行：collect 相位耗时 + 规模行。"""
    phases: dict[str, int] = {}
    scale: dict[str, int] = {}
    for line in stderr_text.splitlines():
        if not line.startswith("[erbcc-timing]"):
            continue
        if "label=collect " in line and "collect-scale" not in line:
            for tok in line.split():
                if "=" in tok:
                    k, v = tok.split("=", 1)
                    if k != "label" and v.endswith("ms"):
                        phases[k] = int(v[:-2])
        elif "label=collect-scale" in line:
            for tok in line.split():
                if "=" in tok:
                    k, v = tok.split("=", 1)
                    if k in ("files", "units", "stmts"):
                        scale[k] = int(v)
    return {"phases": phases, "scale": scale}


def parse_tally(stdout_text: str) -> dict:
    """family-cmp 尾行：`硬差异 N 条（判红）/ 软差异 N 条（读数）`。"""
    hard = soft = None
    for line in stdout_text.splitlines():
        if "硬差异" in line and "软差异" in line:
            try:
                hard = int(line.split("硬差异")[1].split("条")[0].strip())
                soft = int(line.split("软差异")[1].split("条")[0].strip())
            except (IndexError, ValueError):
                pass
    return {"hard": hard, "soft": soft}


def run_once(tier: str, staging: Path, timeout_s: int = 1800) -> dict:
    """跑一次 family-cmp，返回墙钟（含注入）/ 峰值 RSS / 相位 / 对拍三数证据。"""
    cmd = [
        str(FAMILY_CMP),
        str(staging / "ERB"),
        "--baseline", str(BASELINE_ERBC),
        "--game-root", str(staging),
        "--no-ledger",
    ]
    env = os.environ.copy()
    env["ERBCC_TIMING"] = "1"

    t0 = time.perf_counter()
    proc = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                            env=env, text=True, encoding="utf-8", errors="replace")
    sampler = RssSampler(proc.pid)
    sampler.start()
    try:
        stdout_text, stderr_text = proc.communicate(timeout=timeout_s)
    except subprocess.TimeoutExpired:
        proc.kill()
        stdout_text, stderr_text = proc.communicate()
        raise SystemExit(f"family-cmp 超时（>{timeout_s}s），tier={tier}")
    wall_s = time.perf_counter() - t0
    sampler.stop()
    sampler.join(timeout=5)

    # 注入自证：PERFBENCH_INJECT_DELAY 只改 perf_bench 记的墙钟，不碰被测进程
    inject_s = float(os.environ.get("PERFBENCH_INJECT_DELAY", "0") or 0)
    timing = parse_timing_lines(stderr_text)
    return {
        "tier": tier,
        "wall_s": wall_s + inject_s,
        "inject_s": inject_s,
        "rss_peak_mb": round(sampler.peak_ws / (1024 * 1024), 1),
        "rss_samples": sampler.samples,
        "collect_total_ms": timing["phases"].get("total"),
        "collect_phases_ms": timing["phases"],
        "collect_scale": timing["scale"],
        "tally": parse_tally(stdout_text),
        "exit_code": proc.returncode,
    }


# ---------------- 汇总 / 基线 / 判红 ----------------

def median(values: list[float]) -> float:
    return statistics.median(values)


def summarize(runs: list[dict]) -> dict:
    walls = [r["wall_s"] for r in runs]
    rss = [r["rss_peak_mb"] for r in runs]
    collect = [r["collect_total_ms"] for r in runs if r["collect_total_ms"]]
    phase_keys = sorted({k for r in runs for k in r["collect_phases_ms"]})
    phases_med = {
        k: median([r["collect_phases_ms"][k] for r in runs if k in r["collect_phases_ms"]])
        for k in phase_keys
    }
    return {
        "runs": len(runs),
        "wall_s_median": round(median(walls), 3),
        "wall_s_all": [round(w, 3) for w in walls],
        "rss_peak_mb_median": round(median(rss), 1),
        "rss_peak_mb_all": rss,
        "collect_total_ms_median": round(median(collect), 0) if collect else None,
        "collect_total_ms_all": collect,
        "collect_phases_ms_median": {k: round(v, 0) for k, v in phases_med.items()},
        "tally_median": {
            k: median([r["tally"][k] for r in runs if r["tally"][k] is not None])
            for k in ("hard", "soft")
            if any(r["tally"][k] is not None for r in runs)
        },
    }


def load_baseline() -> dict:
    if not BASELINE_JSON.exists():
        raise SystemExit(f"基线不存在：{BASELINE_JSON}（先跑 --record 生成）")
    return json.loads(BASELINE_JSON.read_text(encoding="utf-8"))


def record(results: dict[str, dict]) -> None:
    """把本次各档 summary 按档合并写入基线 JSON（未跑的档保留原值）。"""
    base = load_baseline() if BASELINE_JSON.exists() else {}
    tiers = base.get("tiers", {})
    for tier, summ in results.items():
        tiers[tier] = summ
    base.update({
        "schema": 1,
        "updated": time.strftime("%Y-%m-%dT%H:%M:%S"),
        "host": os.environ.get("COMPUTERNAME", "unknown"),
        "erbcc_head": _erbcc_head(),
        "method": (
            "median of N runs; family-cmp.exe <staging>/ERB --baseline rust8-baseline "
            "ERBCC_TIMING=1; wall includes 402MB-baseline compare overhead; "
            "peak RSS via parent-side PowerShell Get-Process WorkingSet64 polling"
        ),
        "tiers": tiers,
    })
    BASELINE_JSON.write_text(json.dumps(base, ensure_ascii=False, indent=2) + "\n",
                             encoding="utf-8")
    log(f"基线已写入 {BASELINE_JSON}")


def check(results: dict[str, dict]) -> int:
    """对基线判红：任一档 wall_s_median > 基线×1.10 ⇒ 打印超幅，退出码 1。"""
    base = load_baseline()
    base_tiers = base.get("tiers", {})
    rc = 0
    for tier, summ in results.items():
        ref = base_tiers.get(tier)
        if not ref or not ref.get("wall_s_median"):
            log(f"[check] {tier}: 基线无该档读数，跳过（先 --record）")
            continue
        ref_v = ref["wall_s_median"]
        cur_v = summ["wall_s_median"]
        ratio = cur_v / ref_v - 1.0
        if ratio > CHECK_THRESHOLD:
            log(f"[check] {tier}: 红 —— 墙钟 {cur_v:.3f}s vs 基线 {ref_v:.3f}s，"
                f"超 {ratio*100:.1f}%（阈值 >10%）")
            rc = 1
        else:
            log(f"[check] {tier}: 绿 —— 墙钟 {cur_v:.3f}s vs 基线 {ref_v:.3f}s"
                f"（{ratio*100:+.1f}%）")
        cur_c, ref_c = summ.get("collect_total_ms_median"), ref.get("collect_total_ms_median")
        if cur_c and ref_c:
            cr = cur_c / ref_c - 1.0
            log(f"[check] {tier}: collect 中位数 {cur_c:.0f}ms vs 基线 {ref_c:.0f}ms"
                f"（{cr*100:+.1f}%，仅打印不判红）")
    return rc


def _erbcc_head() -> str:
    try:
        return subprocess.run(
            ["git", "rev-parse", "--short=9", "HEAD"], cwd=ERBCC_RS,
            capture_output=True, text=True, encoding="utf-8",
        ).stdout.strip()
    except OSError:
        return "unknown"


# ---------------- CLI ----------------

def main() -> int:
    ap = argparse.ArgumentParser(description="erbcc-rs 编译器性能回归闸（PERF-01）")
    ap.add_argument("--tier", choices=TIERS, help="只跑某一档；缺省 = 三档全跑")
    ap.add_argument("--runs", type=int, default=3, help="每档次数（默认 3，取中位数）")
    ap.add_argument("--record", action="store_true", help="把本次读数写入库基线 perf-baseline.json")
    ap.add_argument("--check", action="store_true", help="对入库基线判红（任一档 >10%% 退出码 1）")
    ap.add_argument("--json", metavar="PATH", help="把本次详细读数写到该 JSON 文件")
    args = ap.parse_args()

    if not FAMILY_CMP.exists():
        raise SystemExit(f"缺 {FAMILY_CMP}，先：cd {ERBCC_RS} && cargo build --release")
    if not BASELINE_ERBC.exists():
        raise SystemExit(f"缺对拍基线 {BASELINE_ERBC}")

    inject = os.environ.get("PERFBENCH_INJECT_DELAY")
    if inject:
        log(f"注入开启：PERFBENCH_INJECT_DELAY={inject}s（只改计量墙钟）")

    tiers = [args.tier] if args.tier else list(TIERS)
    results: dict[str, dict] = {}
    detail: dict[str, list[dict]] = {}
    for tier in tiers:
        staging = stage_tier(tier) if tier != "full" else ensure_corpus_root_for_full()
        runs = []
        for i in range(args.runs):
            log(f"[tier {tier}] run {i+1}/{args.runs} ...")
            r = run_once(tier, staging)
            runs.append(r)
            ph = r["collect_phases_ms"]
            log(f"  wall={r['wall_s']:.3f}s rss_peak={r['rss_peak_mb']}MB "
                f"collect={r['collect_total_ms']}ms "
                f"phases={{{', '.join(f'{k}={v}ms' for k, v in sorted(ph.items()))}}} "
                f"tally={r['tally']} scale={r['collect_scale']}")
        results[tier] = summarize(runs)
        detail[tier] = runs
        log(f"[tier {tier}] 中位数：wall={results[tier]['wall_s_median']}s "
            f"rss_peak={results[tier]['rss_peak_mb_median']}MB "
            f"collect={results[tier]['collect_total_ms_median']}ms\n")

    if args.json:
        Path(args.json).write_text(
            json.dumps({"results": results, "detail": detail}, ensure_ascii=False, indent=2),
            encoding="utf-8")
        log(f"详细读数已写 {args.json}")

    if args.record:
        record(results)

    if args.check:
        return check(results)
    return 0


if __name__ == "__main__":
    sys.exit(main())
