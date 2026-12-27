#!/usr/bin/env python3
"""P4-3 对拍驱动：生产编码器 → `.fir` → `fir-render`（wgpu 离屏）→ 逐通道比较。

一条命令跑完全部场景，产出 `parity-report.md` / `parity-report.json` / 每场景差异图。

用法（在 kotera-android/ 下）：
```
python tools/wgpu-parity/parity.py                     # 全部场景，两种字形来源
python tools/wgpu-parity/parity.py --only s1,btn       # 只跑部分场景（s1/s2/s3/btn/btn-focus/btn-press）
python tools/wgpu-parity/parity.py --glyphs bitmap     # 只跑位图旁路
```

判据（结构化几何，不判像素）：
- `bitmap` = 像素闸门：`max(channel diff) <= 1`（合成器 + 几何，AWT 位图随帧上传）；
- `text`   = 几何闸门（生产 v4 文本段，Rust/swash 光栅）：run 数、落点 ±1px、行宽网格包络、
  几何高、墨量比 0.5–3.0；swash vs AWT 的像素差只记账，不判红。

为什么默认两种字形来源都跑：
- `bitmap` = S0「`.fir` 自包含」形态（AWT 位图随帧上传），**合成器 + 几何**的可判档；
- `text`   = 生产 v4 文本段（Rust/swash 光栅），与参考路的 AWT 光栅**不同源**，
  逐像素必然有差 —— 读数保留下来是给它记账，不是判红渲染实现。
"""

from __future__ import annotations

import argparse
import json
import os
import shutil
import subprocess
import sys
from dataclasses import dataclass, field
from pathlib import Path

from PIL import Image

ROOT = Path(__file__).resolve().parents[2]  # kotera-android/
LAUNCHER = ROOT / "tools" / "wgpu-parity" / "build" / "install" / "wgpu-parity" / "bin"
OUT_ROOT = ROOT.parent / ".tmp" / "parity"
DESKTOP_ENV = "KOTERA_DESKTOP_EXE"
TOLERANCE = 1
RGBA_BPP = 4


@dataclass
class Scene:
    key: str
    cols: int
    rows: int
    size: int
    font: str
    scene: str = "text"
    glyphs: list[str] = field(default_factory=lambda: ["bitmap", "text"])
    # 焦点按钮的值（指针停在这颗按钮上）：空 = 无焦点。场景据此走生产命中链反查落点。
    focus: str = ""
    # 单场景像素闸门容差（只有 `max(channel diff) <= tolerance` 才判绿）。
    tolerance: int = TOLERANCE


SCENES: list[Scene] = [
    Scene("s1", 40, 23, 24, "Saitamaar"),
    Scene("s2", 80, 40, 20, "Saitamaar"),
    Scene("s3", 20, 12, 32, "MS Gothic"),
    # 按钮场景只跑位图档：text 档的差值是光栅器差，已有 s1-s3 记账。
    Scene("btn", 40, 23, 24, "Saitamaar", scene="buttons", glyphs=["bitmap"]),
    # 焦点/悬停（S4 §10.5）：停在同行第二个按钮 [5] 上 —— 判焦点色只落到被指的那一段，
    # 同行邻居 [4] 不跟着换色。
    Scene("btn-focus", 40, 23, 24, "Saitamaar", scene="buttons", glyphs=["bitmap"], focus="5"),
    # 按下（桌面无独立按下带：按下 = 指针就在按钮上，同 `ConsoleFrame.previousFocus` 口径）。
    Scene("btn-press", 40, 23, 24, "Saitamaar", scene="buttons", glyphs=["bitmap"], focus="1"),
    # 渲染原语整屏像素参考（WGPU-VERIFY-01）：每类一个 256×192 场景，无文本（不依赖字形光栅）。
    # 容差来自实测残差：img-scale/gradient 是双线性与渐变插值的 GPU 8-bit 舍入（≤2）；
    # rounded 在 r=6 小圆角上解析切平面面积与圆弧二阶误差（≤3）；divmix 同 rounded（≤2）。
    Scene("img-scale", 20, 10, 24, "Saitamaar", scene="images", glyphs=["bitmap"], tolerance=2),
    Scene("rounded", 20, 10, 24, "Saitamaar", scene="rounded", glyphs=["bitmap"], tolerance=3),
    Scene("gradient", 20, 10, 24, "Saitamaar", scene="gradient", glyphs=["bitmap"], tolerance=2),
    Scene("divmix", 20, 10, 24, "Saitamaar", scene="divmix", glyphs=["bitmap"], tolerance=2),
]


def desktop_exe() -> Path:
    env = os.environ.get(DESKTOP_ENV)
    if env:
        p = Path(env)
        if p.is_file():
            return p
        sys.exit(f"{DESKTOP_ENV}={env} 不是文件")
    # K11：旧 Rust crate `desktop`（bin `kotera-desktop`）已退役，FIR 离屏渲染迁到
    # `kotera-tools` 的 `fir-render` bin（旗标兼容 --fir/--offscreen/--shot/--assets/--geom-out）。
    # 环境变量名 KOTERA_DESKTOP_EXE 保留（外部 CI/本机覆盖仍有效），值指向 fir-render 可执行文件。
    for cand in [
for cand in [
        ROOT / "crates" / "target" / "release" / "fir-render.exe",
        ROOT / "crates" / "target" / "release" / "fir-render",
        ROOT / "crates" / "target" / "debug" / "fir-render.exe",
        ROOT / "crates" / "target" / "debug" / "fir-render",
    ]:
        if cand.is_file():
            return cand
    sys.exit("找不到 fir-render（先 cargo build -p kotera-tools --bin fir-render --release，或用 KOTERA_DESKTOP_EXE 指定）")


def build_tool() -> None:
    """installDist 一次，之后直接跑 launcher（比每次 gradlew run 快一个数量级）。"""
    gradlew = ROOT / ("gradlew.bat" if os.name == "nt" else "gradlew")
    env = dict(os.environ)
    subprocess.run(
        [str(gradlew), "--configure-on-demand", ":tools:wgpu-parity:installDist"],
        cwd=ROOT, env=env, check=True,
    )


def launcher() -> Path:
    name = "wgpu-parity.bat" if os.name == "nt" else "wgpu-parity"
    p = LAUNCHER / name
    if not p.is_file():
        sys.exit(f"launcher 不存在：{p}（先跑 installDist）")
    return p


def _read_geom(path: Path) -> list[tuple[int, float, float, float, float, int]]:
    """读文本几何 TSV：`run_index x0 y0 x1 y1 [lines]`。"""
    out: list[tuple[int, float, float, float, float, int]] = []
    if not path.is_file():
        return out
    for ln in path.read_text(encoding="utf-8").splitlines():
        f = ln.split("\t")
        if len(f) < 5:
            continue
        out.append((
            int(float(f[0])), float(f[1]), float(f[2]), float(f[3]), float(f[4]),
            int(float(f[5])) if len(f) > 5 else 1,
        ))
    return out


def check_text_geometry(out: Path, size: int) -> tuple[bool, dict]:
    """`text` 档闸门：结构化对拍，不判像素。

    判据（全部与字体光栅器无关的布局不变量）：
    ① 两 run 数相同；② 逐 run 左上角落点 `|Δx0|<=1, |Δy0|<=1`（逻辑 px，网格列游标/行顶）；
    ③ 行宽落在网格包络 `0.4×期望宽 ≤ gw ≤ 1.25×期望宽 + 8`（参考期望是 cell-grid 满宽，
      生产是 cosmic-text 比例整形，两者 advance 模型不同源，只判合理包络不判等值）；
    ④ 几何高为正且不超过 2.5×字号 + 8；⑤ 渲染图有墨且落在合理区间
       （`0.5 ≤ 渲染墨/参考墨 ≤ 3.0`，抓「没出字」与「重复绘」）。
    像素差（swash vs AWT 光栅）保留为记账列，不参与判定。
    """
    exp = _read_geom(out / "expected-geom.tsv")
    got = _read_geom(out / "rendered-geom.tsv")
    body = {
        "runs_expected": len(exp),
        "runs_rendered": len(got),
        "max_dx0": None,
        "max_dy0": None,
        "max_dw": 0.0,
        "max_dw_ratio": 0.0,
        "ink_ratio": None,
        "fail": [],
    }
    if not exp:
        body["fail"].append("期望几何为空（夹具没产出 expected-geom.tsv）")
        return False, body
    if len(exp) != len(got):
        body["fail"].append(f"run 数不符：期望 {len(exp)} / 实际 {len(got)}")
        return False, body
    max_dx0 = 0.0
    max_dy0 = 0.0
    max_dw = 0.0
    max_ratio = 0.0
    for i, (e, g) in enumerate(zip(exp, got)):
        dx0 = abs(g[1] - e[1])
        dy0 = abs(g[2] - e[2])
        ew = e[3] - e[1]
        gw = g[3] - g[1]
        dw = abs(gw - ew)
        max_dx0, max_dy0 = max(max_dx0, dx0), max(max_dy0, dy0)
        max_dw = max(max_dw, dw)
        if ew > 0:
            max_ratio = max(max_ratio, gw / ew)
        if dx0 > 1.0:
            body["fail"].append(f"run{i} x0 偏移 {dx0:.2f} > 1")
        if dy0 > 1.0:
            body["fail"].append(f"run{i} y0 偏移 {dy0:.2f} > 1")
        if ew > 0 and (gw <= 0 or gw < 0.4 * ew or gw > 1.25 * ew + 8.0):
            body["fail"].append(
                f"run{i} 行宽越界 {gw:.1f}（网格期望 {ew:.1f}，允许 0.4×–1.25×+8）"
            )
        gh = g[4] - g[2]
        if gh <= 0 or gh > 2.5 * size + 8:
            body["fail"].append(f"run{i} 几何高异常 {gh:.1f}（size={size}）")
        if g[5] < 1:
            body["fail"].append(f"run{i} 未断行（lines=0，多半字体没注册）")
    body["max_dx0"], body["max_dy0"] = round(max_dx0, 3), round(max_dy0, 3)
    body["max_dw"], body["max_dw_ratio"] = round(max_dw, 3), round(max_ratio, 3)

    ref = Image.open(out / "reference.png").convert("RGBA")
    got_img = Image.open(out / "rendered.png").convert("RGBA")
    if ref.size != got_img.size:
        body["fail"].append(f"尺寸不符 {ref.size} vs {got_img.size}")
        return False, body
    bg = ref.getpixel((0, 0))
    ref_ink = sum(1 for p in ref.getdata() if p != bg)
    got_ink = sum(1 for p in got_img.getdata() if p != bg)
    ratio = (got_ink / ref_ink) if ref_ink else (1.0 if got_ink == 0 else 0.0)
    body["ink_ratio"] = round(ratio, 3)
    if ref_ink > 0 and (ratio < 0.5 or ratio > 3.0 or got_ink == 0):
        body["fail"].append(
            f"落墨比例异常 {ratio:.2f}（参考墨 {ref_ink} / 渲染墨 {got_ink}，允许 0.5–3.0）"
        )
    return (len(body["fail"]) == 0), body


def run_scene(sc: Scene, glyphs: str, exe: Path, launch: Path) -> dict:
    # `bitmap` = 像素闸门（合成器+几何，≤1）；`text` = 几何结构化闸门（排版落点/行宽/墨量），
    # 两个光栅器的像素差只记账。
    gated = True
    out = OUT_ROOT / f"{sc.key}-{glyphs}"
    if out.exists():
        shutil.rmtree(out)
    out.mkdir(parents=True)
    cmd = [
        str(launch), "--out", str(out), "--scene", sc.scene, "--glyphs", glyphs,
        "--cols", str(sc.cols), "--rows", str(sc.rows), "--size", str(sc.size),
        "--font", sc.font,
    ]
    if sc.focus:
        cmd += ["--focus", sc.focus]
    enc = subprocess.run(cmd, capture_output=True, text=True)
    if enc.returncode != 0:
        return {"scene": sc.key, "glyphs": glyphs, "ok": False, "error": enc.stderr.strip()[-2000:]}
    fir = out / "parity.fir"
    shot = out / "rendered.png"
    geom = out / "rendered-geom.tsv"
    host = subprocess.run(
        [
            str(exe), "--fir", str(fir), "--offscreen", "--frames", "2",
            "--shot", str(shot), "--assets", str(ROOT / "assets" / "fonts"),
            "--geom-out", str(geom),
        ],
        capture_output=True, text=True,
    )
    if host.returncode != 0:
        return {"scene": sc.key, "glyphs": glyphs, "ok": False, "error": host.stderr.strip()[-2000:]}
    stats = compare(out / "reference.png", shot, out / "diff.png")
    pixel_ok = stats["max_diff"] <= sc.tolerance
    gate_kind = "pixel" if glyphs == "bitmap" else "geometry"
    gate_ok = pixel_ok
    gate_detail: dict = {}
    if glyphs == "text":
        gate_ok, gate_detail = check_text_geometry(out, sc.size)
    return {
        "scene": sc.key,
        "glyphs": glyphs,
        "gated": gated,
        "gate_kind": gate_kind,
        "gate_ok": gate_ok,
        "gate_detail": gate_detail,
        "scene_kind": sc.scene,
        "tolerance": sc.tolerance,
        "cols": sc.cols,
        "rows": sc.rows,
        "size": sc.size,
        "font": sc.font,
        "ok": gate_ok,
        "within_tolerance": pixel_ok,
        "encoder": enc.stdout.strip(),
        "host": host.stdout.strip(),
        "max_diff": stats["max_diff"],
        "per_channel": stats["per_channel"],
        "nonzero_px": stats["nonzero_px"],
        "total_px": stats["total_px"],
        "reference_sha256": stats["reference_sha256"],
        "rendered_sha256": stats["rendered_sha256"],
        "diff_png": str(out / "diff.png"),
        "out_dir": str(out),
    }


def compare(ref_path: Path, shot_path: Path, diff_path: Path) -> dict:
    import hashlib

    ref = Image.open(ref_path).convert("RGBA")
    got = Image.open(shot_path).convert("RGBA")
    if ref.size != got.size:
        return {
            "max_diff": 1 << 16, "per_channel": [1 << 16] * RGBA_BPP,
            "nonzero_px": 0, "total_px": 0,
            "reference_sha256": sha(ref_path), "rendered_sha256": sha(shot_path),
        }
    w, h = ref.size
    pa, pb = ref.load(), got.load()
    per = [0, 0, 0, 0]
    nz = 0
    diff = Image.new("RGBA", (w, h))
    pd = diff.load()
    for y in range(h):
        for x in range(w):
            p, q = pa[x, y], pb[x, y]
            d = [abs(p[i] - q[i]) for i in range(RGBA_BPP)]
            if any(d):
                nz += 1
                for i in range(RGBA_BPP):
                    if d[i] > per[i]:
                        per[i] = d[i]
                pd[x, y] = (min(255, d[0] * 8), min(255, d[1] * 8), min(255, d[2] * 8), 255)
    diff.save(diff_path)
    return {
        "max_diff": max(per),
        "per_channel": per,
        "nonzero_px": nz,
        "total_px": w * h,
        "reference_sha256": sha(ref_path),
        "rendered_sha256": sha(shot_path),
    }


def sha(path: Path) -> str:
    import hashlib

    return hashlib.sha256(path.read_bytes()).hexdigest()


def write_report(rows: list[dict], out_dir: Path) -> int:
    out_dir.mkdir(parents=True, exist_ok=True)
    (out_dir / "parity-report.json").write_text(
        json.dumps(rows, ensure_ascii=False, indent=2), encoding="utf-8"
    )
    lines = [
        "# P4-3 对拍读数（tools/wgpu-parity/parity.py 生成）",
        "",
        "闸门分两档：`bitmap` = 像素闸门，每通道差 ≤ 1（合成器+几何，AWT 位图随帧上传）；"
        "`text` = 几何闸门（生产 v4 文本段，Rust/swash 光栅）：run 数、落点 ±1px、行宽网格包络 0.4×–1.25×+8、几何高、墨量比 0.5–3.0；"
        "像素差保留为记账列（两个光栅器不同源）。",
        "",
        "| 场景 | 字形来源 | 画布 | 闸门 | 每通道最大差 (R,G,B,A) | 非零像素 | reference sha16 | rendered sha16 | 判定 |",
        "|---|---|---|---|---|---|---|---|---|",
    ]
    red = 0
    for r in rows:
        if r.get("error") is not None:
            red += 1
            lines.append(
                f"| {r['scene']} | {r['glyphs']} | - | - | - | - | - | - | 错：{r['error'][:80]} |"
            )
            continue
        failed = not r.get("gate_ok")
        if failed:
            red += 1
        gate = r.get("gate_kind", "pixel")
        mark = "绿" if not failed else "红"
        if gate == "geometry":
            d = r.get("gate_detail") or {}
            gate_txt = (
                f"geom {d.get('runs_rendered', '-')}/{d.get('runs_expected', '-')} run "
                f"dx0={d.get('max_dx0')} dy0={d.get('max_dy0')} dw={d.get('max_dw')} ink={d.get('ink_ratio')}"
            )
            if failed and d.get("fail"):
                mark = "红：" + "；".join(d["fail"])[:160]
        else:
            gate_txt = f"pixel ≤{r.get('tolerance', TOLERANCE)}"
        lines.append(
            f"| {r['scene']} | {r['glyphs']} | {r['cols']}x{r['rows']}@{r['size']} | {gate_txt} | "
            f"({r['per_channel'][0]}, {r['per_channel'][1]}, {r['per_channel'][2]}, {r['per_channel'][3]}) | "
            f"{r['nonzero_px']} / {r['total_px']} | `{r['reference_sha256'][:16]}` | "
            f"`{r['rendered_sha256'][:16]}` | {mark} |"
        )
    lines += ["", f"红：{red} / {len(rows)}", ""]
    (out_dir / "parity-report.md").write_text("\n".join(lines), encoding="utf-8")
    print("\n".join(lines))
    return red


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--only", default="", help="逗号分隔的场景键（s1,s2,s3,btn）")
    ap.add_argument("--glyphs", default="", help="逗号分隔的字形来源（bitmap,text）")
    ap.add_argument("--no-build", action="store_true", help="跳过 installDist")
    args = ap.parse_args()

    only = {s for s in args.only.split(",") if s}
    want_modes = {s for s in args.glyphs.split(",") if s}
    if not args.no_build:
        build_tool()
    exe = desktop_exe()
    launch = launcher()
    rows: list[dict] = []
    for sc in SCENES:
        if only and sc.key not in only:
            continue
        for mode in sc.glyphs:
            if want_modes and mode not in want_modes:
                continue
            r = run_scene(sc, mode, exe, launch)
            rows.append(r)
            print(f"{sc.key}/{mode}: " + ("ok" if r.get("ok") else str(r.get("error") or r.get("per_channel"))))
    red = write_report(rows, OUT_ROOT)
    return 0 if red == 0 else 1


if __name__ == "__main__":
    raise SystemExit(main())