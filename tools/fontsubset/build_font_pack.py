#!/usr/bin/env python3
"""随包像素字体包生成器（GFX-12 / 换字体波）。

## 为什么要有这个脚本

上一版随包字体只有 `saitamaar-subset.ttf`——Saitamaar 是**字符画用的比例字体**
（advance 空格 400 / 数字 640 / 拉丁 800 / CJK 1280，upem 1280），拿它当正文正文字体
等于「用错字体」：它对语料 7956 个码点只覆盖 5169 个（64.97%），其余 2787 个在屏上是
方框。本脚本按 `required-codepoints.txt`（**随包 4.981 语料**的码点闭包，唯一语义输入）
逐个生成候选字体的子集，并**如实记录**每个子集的覆盖率与 advance 分布，供装配层挑默认族。

## 输入与授权（判据：只允许可再分发的源）

| 族 | 源 | 许可 | 备注 |
|---|---|---|---|
| **Sarasa Mono SC**（默认族） | `@be5invis/sarasa-gothic-sc` 0.36.0 | OFL-1.1 | 更纱黑体，Source Han Sans 字形 + 等宽拉丁，upem 1000，半角 500 |
| **LXGW WenKai Mono** | `lxgw/LxgwWenKai` 1.530 | OFL-1.1 | 霞鹜文楷等宽（楷体观感），upem 1000，半角 500 |
| **Maple Mono CN** | `subframe7536/maple-font` 7.0.0 | OFL-1.1 | 圆角编程字体，upem 1000，半角 600 |
| **Xiaolai Mono** | `lxgw/kose-font` v3.126 | OFL-1.1 | 小赖字体等宽，upem 1000，严格 1:2；子集改名 |
| Fusion Pixel 12px | `@fontpkg/fusion-pixel` 20220405 | OFL-1.1 | 缝合像素字体，upem 1200，半角 600 |
| Ark Pixel 12px | 仓内 `app/src/main/res/font/ark_pixel.ttf` | OFL-1.1 | 12px 点阵，upem 1200，半角 600 |
| Unifont 15.0.01 | `@fontpkg/unifont` 15.0.1 | OFL-1.1 / GPLv2+FE | 16px 点阵，upem 1024，半角 512 |
| **UmePlus Gothic** | Debian `fonts-umeplus` 20180604（梅フォント＋） | 梅フォント / M+ 许可（自由再配布） | MS Gothic 同格宽替身，upem 4096，半角 2048，严格 1:2 |

原版正文用的是 `emuera.config` 的 `FONT NAME:黑体`（Windows 的 SimHei）。SimHei 是
微软专有字体，name ID 13 没有子集再分发权，**不能随包**；`guard_source` 对
`msgothic` / `msmincho` / `msyh` / `simhei` / `simsun` / `meiryo` / `yugothic` 硬性拒绝
（它们只允许本机跑 `probe_metrics.py` 做度量参照）。默认族因此取**观感与格宽最接近
SimHei 的合法开源替代**：Sarasa Mono SC（Source Han Sans 字形，strict 1:2）。

**UmePlus Gothic**（`umeplus`）是给「`FONT NAME:ＭＳ ゴシック` 的游戏」准备的第二顺位
替身（eratk 等日文语料的地图/字符画按 MS Gothic 的全角=2×半角格宽排布；eratk 的
`profile.json` 把 `defaultFont` 指到它）。MS Gothic 本身仍被 `guard_source` 拒绝
（name ID 13 明令不得再分发），UmePlus Gothic 的许可则明文允许商用/复制/再配布与修改
（源包 `README.md` 说明它 = 梅フォント 汉字 + M+ 假名/拉丁，两个许可都写了这句话）。
它只覆盖 7956 码点闭包里的 5781 个（日文字体缺简体字），缺字由随包回落链
`选中族 → Sarasa → Unifont` 兜住。

## 两个覆盖率口径（选默认族必须看后者）

* **种类覆盖** = 闭包 7956 个码点里命中多少个。`required-codepoints.txt` 是「有没有这个字」。
* **字数覆盖** = 按语料**实际出现次数**加权（`--gamedir` 给了才算）。这是「读起来卡不卡」。

两者会给出相反的结论：Ark 与 Fusion 的种类覆盖只差 10 个，但字数覆盖差数倍 ——
Ark 缺的是 `恋`、`然` 这类高频简体字，它多出来的却是点字与冷僻字。
**默认族按字数覆盖选（Sarasa Mono SC 99.999%），不是按种类覆盖选。**

## 产出（全部落 `render/src/main/resources/fonts/`）

1. `<slug>-subset.ttf`——`required-codepoints.txt` ∩ 源字体 cmap 的子集，`notdef_outline=True`
   （回退末端要有可画的框）。
2. `<slug>-advance.txt`——契约 §3 sidecar，**从落盘的成品重新打开读取**，逐码点
   `码点十六进制大写(无前缀) advance lsb`，升序、LF、无空行。slug 折叠规则照
   `FontSidecarCatalog.slugOf`：ASCII 小写、空白/`-`/`/`/反斜杠 折成单个 `-`。
3. `font-pack-manifest.txt`——复现凭据：源 sha256、产物 sha256、fonttools 版本、
   覆盖率读数、advance 分布。

## 可重复性

`TTFont(recalcTimestamp=False)` + `drop_tables += ["FFTM"]`：同一原件同一参数两次输出
逐字节相同（已实测）。

## 用法

    python build_font_pack.py                  # 全部重出 + 校验
    python build_font_pack.py --only ark       # 只重出某一族
    python build_font_pack.py --check          # 只报读数，不落盘
"""

from __future__ import annotations

import argparse
import hashlib
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
ANDROID_ROOT = os.path.abspath(os.path.join(HERE, "..", ".."))
REPO_FONTS_DIR = os.path.join(ANDROID_ROOT, "render", "src", "main", "resources", "fonts")
REQUIRED = os.path.join(HERE, "required-codepoints.txt")

# 微软字体：子集也不许进仓库（name ID 13 原文见 LICENSE-Saitamaar.txt）
DENIED_SOURCE_HINTS = ("msgothic", "msmincho", "msyh", "simhei", "simsun", "meiryo", "yugothic")

# 候选表。**第一个 = 默认正文族**（与 Kotlin 侧 BundledFontFamilies 同序）。
# source 允许用环境变量覆盖（换机器时不必改脚本）。
# `family` 必须与 Kotlin 侧 BundledFontFamilies 的族名逐字一致，slug 由它折叠而来。
CANDIDATES = [
    {
        "id": "sarasa",
        "family": "Sarasa Mono SC",
        "slug": "sarasa-mono-sc",
        "size": 18,
        "source": os.environ.get("KOTERA_FONT_SARASA", ""),
        "source_note": "npm @be5invis/sarasa-gothic-sc 0.36.0 → package/sarasa-mono-sc-regular.ttf（OFL-1.1）",
        "license": "LICENSE-Sarasa.txt",
    },
    {
        "id": "lxgw",
        # 源字体声明了 Reserved Font Name（'LXGW' / '霞鹜文楷' …），OFL-1.1 的 RFN 条款要求
        # Modified Version（子集即修改版）不得沿用保留名 ⇒ 子集族名改成 Kotera WenKai Mono。
        "family": "Kotera WenKai Mono",
        "rename": "Kotera WenKai Mono",
        "slug": "lxgw-wenkai-mono",
        "size": 18,
        "source": os.environ.get("KOTERA_FONT_LXGW", ""),
        "source_note": "github lxgw/LxgwWenKai v1.530 LXGWWenKaiMono-Regular.ttf（OFL-1.1，有 RFN ⇒ 子集改名）",
        "license": "LICENSE-LXGWWenKai.txt",
    },
    {
        "id": "maple",
        "family": "Maple Mono CN",
        "slug": "maple-mono-cn",
        "size": 18,
        "source": os.environ.get("KOTERA_FONT_MAPLE", ""),
        "source_note": "npm maple-mono-cn 7.0.0 → package/MapleMono-CN-Regular.ttf（OFL-1.1）",
        "license": "LICENSE-MapleMono.txt",
    },
    {
        "id": "xiaolai",
        # 源字体声明了 Reserved Font Name（小赖 / Xiaolai / Kose …），子集必须改名。
        "family": "Kotera Xiaolai Mono",
        "rename": "Kotera Xiaolai Mono",
        "slug": "xiaolai-mono",
        "size": 18,
        "source": os.environ.get("KOTERA_FONT_XIAOLAI", ""),
        "source_note": "github lxgw/kose-font v3.126 XiaolaiMono-Regular.ttf（OFL-1.1，有 RFN ⇒ 子集改名）",
        "license": "LICENSE-XiaolaiMono.txt",
    },
    {
        "id": "fusion",
        "family": "Fusion Pixel 12px",
        "slug": "fusion-pixel-12px",
        "size": 12,
        "source": os.environ.get("KOTERA_FONT_FUSION", ""),
        "source_note": "npm @fontpkg/fusion-pixel 20220405.0.0 → package/fusion-pixel.ttf（OFL-1.1）",
        "license": "LICENSE-FusionPixel.txt",
    },
    {
        "id": "ark",
        "family": "Ark Pixel 12px",
        "slug": "ark-pixel-12px",
        "size": 12,
        "source": os.path.join(ANDROID_ROOT, "app", "src", "main", "res", "font", "ark_pixel.ttf"),
        "source_note": "仓内 app/src/main/res/font/ark_pixel.ttf（OFL-1.1，TakWolf/ark-pixel-font）",
        "license": "LICENSE-ArkPixel.txt",
    },
    {
        "id": "unifont",
        "family": "Unifont",
        "slug": "unifont",
        "size": 16,
        "source": os.environ.get("KOTERA_FONT_UNIFONT", ""),
        "source_note": "npm @fontpkg/unifont 15.0.1 → package/unifont-15.0.01.ttf（OFL-1.1 / GPLv2+FE）",
        "license": "LICENSE-Unifont.txt",
    },
    {
        # ＭＳ ゴシック 的同格宽合法替身：梅フォント（汉字）+ M+（假名/拉丁）拼成的
        # UmePlus Gothic，advance 严格 1:2（upem 4096：半角 2048 / 全角 4096），
        # 许可明文允许复制/再配布/修改（见 LICENSE-UmePlus.txt）。
        # 源字体从 Debian `fonts-umeplus` 的 orig tar 取，解压后的默认位置在
        # EraPorter/out/font-src/umeplus-fonts-20180604/umeplus-gothic.ttf（不入库）。
        "id": "umeplus",
        "family": "UmePlus Gothic",
        "slug": "umeplus-gothic",
        "size": 18,
        "source": os.environ.get("KOTERA_FONT_UMEPLUS", "") or os.path.join(
            os.path.dirname(ANDROID_ROOT), "out", "font-src", "umeplus-fonts-20180604", "umeplus-gothic.ttf"
        ),
        "source_note": "Debian fonts-umeplus 20180604 → umeplus-gothic.ttf（梅フォント/M+ 许可，可再配布）",
        "license": "LICENSE-UmePlus.txt",
    },
]


def sha256(path: str) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def guard_source(path: str) -> None:
    name = os.path.basename(path).lower()
    for bad in DENIED_SOURCE_HINTS:
        if bad in name:
            raise SystemExit(
                "拒绝把 %s 当子集母体：name ID 13 无子集再分发权（只允许本机做度量参照）" % path
            )


def load_required() -> list[int]:
    cps = []
    with open(REQUIRED, "r", encoding="utf-8") as fh:
        for line in fh:
            line = line.strip()
            if line.startswith("U+"):
                cps.append(int(line[2:], 16))
    return cps


# 行终止符与不可渲染字符（口径同 scan_codepoints.py 的 DROP 表）
DROP_CODEPOINTS = {0x07, 0x09, 0x200B, 0x200D, 0x202C, 0x206A}
CORPUS_EXTS = (".erb", ".erh", ".erd", ".csv", ".als")


def load_corpus_freq(gamedir: str) -> dict[int, int]:
    """扫语料 `ERB/` 数**逐字符出现次数**（只读，不改任何文件）。

    为什么要有这个读数：码点**种类**覆盖率会骗人 —— Ark Pixel 与 Fusion Pixel 的
    种类覆盖只差 10 个（7252 vs 7262），但按**实际出现次数**算，Ark 缺 45.8 万次、
    Fusion 只缺 8.1 万次（差 5.7 倍）。原因是 Ark 缺的是 `恋`（87,504 次）、`然`（56,883 次）
    这类高频简体字，而它多出来的是点字与冷僻字。选默认族必须按后者判。
    """
    import collections

    root = os.path.join(gamedir, "ERB")
    if not os.path.isdir(root):
        return {}
    freq: dict[int, int] = collections.Counter()
    for dirpath, _, names in os.walk(root):
        for name in names:
            if not name.lower().endswith(CORPUS_EXTS):
                continue
            with open(os.path.join(dirpath, name), "rb") as fh:
                raw = fh.read()
            if raw.startswith(b"\xef\xbb\xbf"):
                text = raw[3:].decode("utf-8", "replace")
            else:
                try:
                    text = raw.decode("utf-8")
                except UnicodeDecodeError:
                    text = raw.decode("cp932", "replace")
            for ch in text:
                cp = ord(ch)
                if cp < 0x20 or cp in DROP_CODEPOINTS:
                    continue
                freq[cp] += 1
    return dict(freq)


def read_cmap_and_hmtx(path: str):
    """纯 fontTools 读 cmap 与 advance（子集成品要复核，不能只看内存对象）。"""
    from fontTools.ttLib import TTFont

    font = TTFont(path, lazy=True)
    cmap: dict[int, str] = {}
    for table in font["cmap"].tables:
        if table.isUnicode():
            cmap.update(table.cmap)
    hmtx = font["hmtx"].metrics
    upem = font["head"].unitsPerEm
    names = font.getGlyphOrder()
    adv = {}
    for cp, gname in cmap.items():
        adv[cp] = hmtx.get(gname)
    font.close()
    return cmap, adv, upem, len(names)


def rename_family(font, family: str) -> None:
    """把子集的族名/全名/PostScript 名换成不含保留名的 `family`（OFL-1.1 RFN 条款）。

    只改名字表，不动字形——源字体声明的 Reserved Font Name（LXGW 等）不得用于
    Modified Version；Android 按 asset 路径加载，改名不影响渲染。
    """
    postscript = family.replace(" ", "")
    table = font["name"]
    for record in table.names:
        if record.nameID in (1, 16):
            record.string = family
        elif record.nameID == 4:
            record.string = family + " Regular"
        elif record.nameID == 6:
            record.string = postscript + "-Regular"
        elif record.nameID == 3:
            record.string = family + ";subset"


def build_one(cand: dict, required: list[int], check_only: bool, freq: dict[int, int]) -> dict:
    from fontTools import subset
    from fontTools.ttLib import TTFont

    src = cand["source"]
    if not src or not os.path.exists(src):
        raise SystemExit(
            "%s 的源字体缺失：%r\n"
            "用环境变量指路，例如：\n"
            "  KOTERA_FONT_SARASA=/path/sarasa-mono-sc-regular.ttf "
            "KOTERA_FONT_FUSION=/path/fusion-pixel.ttf "
            "KOTERA_FONT_UNIFONT=/path/unifont-15.0.01.ttf python build_font_pack.py"
            % (cand["id"], src)
        )
    guard_source(src)

    cmap, _, upem, _ = read_cmap_and_hmtx(src)
    hit = [cp for cp in required if cp in cmap]
    miss = len(required) - len(hit)
    row = {
        "id": cand["id"],
        "family": cand["family"],
        "slug": cand["slug"],
        "source": src,
        "source_sha256": sha256(src),
        "source_note": cand["source_note"],
        "upem": upem,
        "hit": len(hit),
        "required": len(required),
        "miss": miss,
    }
    if freq:
        total = sum(freq.values())
        missing_runs = sum(n for cp, n in freq.items() if cp not in cmap)
        row["occ_total"] = total
        row["occ_missing"] = missing_runs
        row["occ_coverage"] = (total - missing_runs) * 100.0 / total
    print(
        "  %-8s upem=%-5d 种类覆盖 %d/%d (%.2f%%) 缺 %d"
        % (cand["id"], upem, len(hit), len(required), len(hit) * 100.0 / len(required), miss)
        + (
            " · 字数覆盖 %.3f%%（缺 %d 次）" % (row["occ_coverage"], row["occ_missing"])
            if freq
            else ""
        )
    )
    if check_only:
        return row

    font = TTFont(src, recalcTimestamp=False)
    options = subset.Options()
    options.notdef_outline = True
    options.recalc_timestamp = False
    options.drop_tables += ["FFTM"]
    options.name_IDs = ["*"]
    options.name_legacy = True
    subsetter = subset.Subsetter(options=options)
    subsetter.populate(unicodes=required)
    subsetter.subset(font)
    if cand.get("rename"):
        rename_family(font, cand["rename"])

    os.makedirs(REPO_FONTS_DIR, exist_ok=True)
    out_ttf = os.path.join(REPO_FONTS_DIR, cand["slug"] + "-subset.ttf")
    font.save(out_ttf)
    font.close()

    # sidecar 从**落盘成品**重新打开读取（不是内存对象，更不是原件）
    out_cmap, out_adv, out_upem, out_glyphs = read_cmap_and_hmtx(out_ttf)
    lines = [
        "#generator build_font_pack.py",
        "#family " + cand["family"],
        "#unitsPerEm %d" % out_upem,
        "#size %d" % cand["size"],
    ]
    adv_hist: dict[int, int] = {}
    for cp in sorted(out_cmap):
        metric = out_adv.get(cp)
        advance = metric[0] if metric else 0
        lsb = metric[1] if metric else 0
        adv_hist[advance] = adv_hist.get(advance, 0) + 1
        lines.append("%X %d %d" % (cp, advance, lsb))
    out_side = os.path.join(REPO_FONTS_DIR, cand["slug"] + "-advance.txt")
    with open(out_side, "w", encoding="utf-8", newline="\n") as fh:
        fh.write("\n".join(lines) + "\n")

    row.update(
        {
            "ttf": out_ttf,
            "ttf_bytes": os.path.getsize(out_ttf),
            "ttf_sha256": sha256(out_ttf),
            "sidecar": out_side,
            "sidecar_bytes": os.path.getsize(out_side),
            "sidecar_sha256": sha256(out_side),
            "glyphs": out_glyphs,
            "advance_hist": sorted(adv_hist.items(), key=lambda kv: -kv[1])[:6],
        }
    )
    return row


def render_manifest_section(row: dict) -> str:
    """把一条实测读数渲染成 manifest 段；局部重出时复用同一格式。"""
    lines = [
        "[%s]" % row["id"],
        "family = %s" % row["family"],
        "source = %s" % row["source_note"],
        "source-sha256 = %s" % row["source_sha256"],
        "unitsPerEm = %d" % row["upem"],
        "coverage = %d/%d (%.2f%%), miss %d"
        % (row["hit"], row["required"], row["hit"] * 100.0 / row["required"], row["miss"]),
        "subset = %s-subset.ttf" % row["slug"],
        "subset-sha256 = %s" % row["ttf_sha256"],
        "subset-bytes = %d" % row["ttf_bytes"],
        "sidecar = %s-advance.txt" % row["slug"],
        "sidecar-sha256 = %s" % row["sidecar_sha256"],
    ]
    if "occ_coverage" in row:
        lines.append(
            "occurrence-coverage = %.3f%% (%d/%d 次), miss %d"
            % (row["occ_coverage"], row["occ_total"] - row["occ_missing"], row["occ_total"], row["occ_missing"])
        )
    lines.append("advance-top = %s" % row["advance_hist"])
    return "\n".join(lines)


def read_manifest_sections(path: str) -> dict[str, str]:
    """读回既有 manifest 段，供 `--only` 保留未重出族的复现凭据。"""
    if not os.path.exists(path):
        return {}
    sections: dict[str, str] = {}
    current: str | None = None
    lines: list[str] = []
    with open(path, "r", encoding="utf-8") as fh:
        for raw in fh:
            line = raw.rstrip("\n")
            if line.startswith("[") and line.endswith("]"):
                if current is not None:
                    sections[current] = "\n".join(lines).strip("\n")
                current = line[1:-1]
                lines = [line]
            elif current is not None:
                lines.append(line)
    if current is not None:
        sections[current] = "\n".join(lines).strip("\n")
    return sections


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--only", default=None, help="只处理某一族（id）")
    ap.add_argument("--check", action="store_true", help="只报读数，不落盘")
    ap.add_argument("--gamedir", default=None, help="语料根（用于算字数覆盖），缺省读 KOTERA_GAMEDIR")
    args = ap.parse_args()

    try:
        import fontTools
    except ImportError:
        raise SystemExit("需要 fonttools：pip install fonttools==4.67.0")

    required = load_required()
    print("required = %d 码点" % len(required))
    gamedir = args.gamedir or os.environ.get("KOTERA_GAMEDIR", "")
    freq = load_corpus_freq(gamedir) if gamedir else {}
    if freq:
        print("语料字频 = %d 种 / %d 次（%s）" % (len(freq), sum(freq.values()), gamedir))
    else:
        print("未给 --gamedir / KOTERA_GAMEDIR ⇒ 只报码点种类覆盖，不报字数覆盖")
    rows = []
    for cand in CANDIDATES:
        if args.only and cand["id"] != args.only:
            continue
        rows.append(build_one(cand, required, args.check, freq))

    if args.check:
        return 0

    out = os.path.join(REPO_FONTS_DIR, "font-pack-manifest.txt")
    # 全量重出按候选表顺序；局部重出保留其他族的既有段，且沿用它们在候选表里的顺序。
    sections = read_manifest_sections(out) if args.only else {}
    for row in rows:
        sections[row["id"]] = render_manifest_section(row)
    order = [cand["id"] for cand in CANDIDATES]
    order += sorted(set(sections) - set(order))  # 兼容未来从外部加入的段
    manifest = [
        "# 随包像素字体包 —— 复现凭据（build_font_pack.py 生成，勿手改）",
        "# fonttools %s" % fontTools.version,
        "# required-codepoints.txt sha256 %s" % sha256(REQUIRED),
        "",
    ]
    for font_id in order:
        section = sections.get(font_id)
        if section is not None:
            manifest.extend([section, ""])
    with open(out, "w", encoding="utf-8", newline="\n") as fh:
        fh.write("\n".join(manifest))
    print("写出 %s" % out)
    return 0


if __name__ == "__main__":
    sys.exit(main())
