#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""PK-3 构建接线收口：app 侧资产新鲜度 / 对账闸改以 Rust 侧 ``manifest.txt`` 为唯一判据。

权威产物 = ``devtools/rustcc_entry.py`` 默认链（cargo build + erbcc.exe compile +
入口内建语料 staging + manifest 追记）产出的 ``<erbc.v1>/manifest.txt``。本闸**不另维护
平行账本**，所有比对字段都从这份 manifest 现读：

  1. ``corpus-root`` 字段 —— 本次编译实际使用的语料根（默认链 = 入口 staging 的 ERB 副本）；
  2. ``source <rel> <size> <sha256>`` 行 —— 编译语料逐文件字节数 + 摘要（默认链 4517 条），
     逐文件回盘比对；``source-files`` 计数与行数一致；语料根里多出的文件也点名；
  3. ``corpus-patches-digest <hex>`` 字段 —— ``devtools/corpus-patches`` 资产的帧摘要，
     与 ``rustcc_entry.patch_assets_digest`` 同一算法现算（复用入口，不复制实现）；
  4. ``corpus-patch <id> <target> <bad> <fixed>`` 留痕 —— 每条都必须能在
     ``devtools/corpus-patches/index.yaml`` 找到同 id/target/bad/fixed；非 foreign 档
     留痕集合必须与索引在册条目集合一致（缺条 / 多条都指名 id）。例外：staging 判为
     no-op 而不写留痕的条目（目标在 corpus-root/game root 下不存在、整链已是修后版、
     命中链头 skip-sha256、或续套点之前上游已修），闸同样不要求留痕，并逐条列为
     「absent」保持可审计；目标**存在**、既非已修/跳过又缺留痕照旧判红；
  5. ``artifact <rel> <size> <sha256>`` 行 —— program.erbc / program.meta /
     program.stmt.idx 与 erbc-dir 磁盘字节逐项自证。

判据 fail-closed：任何一条不符都退 2，报错文案指名到具体字段或文件（不写笼统的「新鲜度失败」）。
``--foreign-corpus``（第三方 era 语料）下入口不套补丁、manifest 无 digest/留痕，故第 3/4 项跳过，
其余（corpus-root / source / artifact）照常。

退出码：0 = 绿；2 = 红（与 ``erbc_freshness_probe.py`` 同口径）。
"""

from __future__ import annotations

import argparse
import hashlib
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent          # kotera-android/devtools
ANDROID_ROOT = HERE.parent                       # kotera-android
sys.path.insert(0, str(HERE))

import rustcc_entry as entry  # noqa: E402  复用入口的补丁帧摘要与窄 schema 解析，不复制

MANIFEST_NAME = "manifest.txt"
PATCH_DIGEST_FIELD = "corpus-patches-digest"
PATCH_TRACE_PREFIX = "corpus-patch "
SOURCE_PREFIX = "source "
ARTIFACT_PREFIX = "artifact "
SHA_RE = __import__("re").compile(r"^[0-9a-f]{64}$")


def sha256_file(path: Path) -> tuple[int, str]:
    h = hashlib.sha256()
    size = 0
    with path.open("rb") as f:
        while True:
            chunk = f.read(1 << 20)
            if not chunk:
                break
            h.update(chunk)
            size += len(chunk)
    return size, h.hexdigest()


def field_value(lines: list[str], name: str) -> str | None:
    prefix = name + " "
    for line in lines:
        if line.startswith(prefix):
            return line[len(prefix):].strip()
    return None


def parse_entry(rest: str) -> tuple[str, int, str] | None:
    """解析 ``<rel> <size> <sha>``（rel 可含空格，从右往左切末两段）。"""
    sha_sep = rest.rfind(" ")
    if sha_sep <= 0:
        return None
    sha = rest[sha_sep + 1:].strip()
    size_sep = rest[:sha_sep].rfind(" ")
    if size_sep <= 0:
        return None
    rel = rest[:size_sep].strip()
    size_text = rest[size_sep + 1:sha_sep].strip()
    if not rel or not SHA_RE.match(sha):
        return None
    try:
        size = int(size_text)
    except ValueError:
        return None
    return rel, size, sha.lower()


def parse_patch_trace(line: str) -> tuple[str, str, str, str] | None:
    """解析 ``corpus-patch <id> <target...> <bad> <fixed>``（target 可含空格）。"""
    rest = line[len(PATCH_TRACE_PREFIX):].strip()
    tokens = rest.split()
    if len(tokens) < 4:
        return None
    patch_id = tokens[0]
    bad = tokens[-2].lower()
    fixed = tokens[-1].lower()
    if not SHA_RE.match(bad) or not SHA_RE.match(fixed):
        return None
    target = " ".join(tokens[1:-2])
    if not target:
        return None
    return patch_id, target, bad, fixed


def run_gate(
    manifest_path: Path,
    erbc_dir: Path,
    corpus_root_override: Path | None,
    patches_dir: Path,
    repo_root: Path,
    foreign_corpus: bool,
) -> tuple[bool, list[str], list[str], list[str]]:
    """返回 (ok, errors, notes, absent)。errors 每条都已指名字段/文件。

    absent = index.yaml 中 staging no-op（目标缺席 / 已是修后版 / 命中 skip-sha /
    留痕后缀前上游已修）而豁免留痕的条目说明（形如 ``CB-005(game:CSV/_Rename.csv,已是修后版)``）；
    foreign 档恒为空。
    """
    errors: list[str] = []
    notes: list[str] = []
    absent: list[str] = []

    if not manifest_path.is_file():
        return False, [f"manifest.txt 缺失：{manifest_path}（Rust 侧清单是本闸唯一判据，"
                       f"先跑 devtools/rustcc_entry.py 默认链产出 erbc.v1）"], notes, absent
    raw = manifest_path.read_bytes()
    text = raw.decode("utf-8", errors="replace")
    lines = text.splitlines()

    # ---- 1. 必备字段 -------------------------------------------------------
    corpus_root_recorded = field_value(lines, "corpus-root")
    source_files_declared = field_value(lines, "source-files")
    if not corpus_root_recorded:
        errors.append("manifest 缺 `corpus-root` 字段（无法定位编译期语料根；"
                      "Rust 默认链产物必须带该字段）")
    if source_files_declared is None:
        errors.append("manifest 缺 `source-files` 字段（无法核对语料文件计数）")
    else:
        try:
            int(source_files_declared)
        except ValueError:
            errors.append(f"`source-files` 字段值不是整数：{source_files_declared!r}")

    # ---- 2. corpus-root + source 逐文件摘要 --------------------------------
    corpus_root: Path | None = None
    if corpus_root_override is not None:
        corpus_root = corpus_root_override
        notes.append(f"corpus-root 使用 --corpus-root 覆盖：{corpus_root}（manifest 登记：{corpus_root_recorded}）")
    elif corpus_root_recorded:
        corpus_root = Path(corpus_root_recorded)

    source_entries: list[tuple[str, int, str]] = []
    for line in lines:
        if line.startswith(SOURCE_PREFIX):
            parsed = parse_entry(line[len(SOURCE_PREFIX):])
            if parsed is None:
                errors.append(f"source 行无法解析（应为 `source <rel> <size> <sha256>`）：{line[:160]}")
            else:
                source_entries.append(parsed)

    if source_files_declared is not None:
        try:
            declared_n = int(source_files_declared)
            if declared_n != len(source_entries):
                errors.append(
                    f"`source-files` 字段={declared_n} 与 manifest 实际 source 行数={len(source_entries)} 不一致"
                )
        except ValueError:
            pass

    if corpus_root is not None:
        if not corpus_root.is_dir():
            errors.append(
                f"`corpus-root` 字段指向的语料根不存在：{corpus_root}"
                f"（manifest 登记值：{corpus_root_recorded}；若产物从别的机器拷来，"
                f"用 --corpus-root <本机 ERB 根> 显式覆盖）"
            )
        else:
            recorded_rels: set[str] = set()
            for rel, size, sha in source_entries:
                recorded_rels.add(rel.replace("\\", "/"))
                f = corpus_root / rel
                if not f.is_file():
                    errors.append(
                        f"source 行登记的语料文件缺失：{rel}（corpus-root={corpus_root}）"
                    )
                    continue
                disk_size, disk_sha = sha256_file(f)
                if disk_size != size or disk_sha != sha:
                    errors.append(
                        f"source 行 `{rel}` 摘要不符：manifest 登记 {size} B / {sha[:12]}…，"
                        f"磁盘实际 {disk_size} B / {disk_sha[:12]}…（语料内容已改但未重编，"
                        f"或 manifest 被篡改）"
                    )
            # 语料根里多出的**可编译源文件**（.erb/.erh；manifest 的 source 行只登记这两类，
            # .ERD 数据表 / .txt 说明 / 无后缀杂项不参与编译、本就不在清单里）也要点名，
            # 防「加了 ERB 没重编」。后缀口径与 erbcc 编译器输入集一致（4300 .erb + 217 .erh）。
            for f in corpus_root.rglob("*"):
                if not f.is_file():
                    continue
                if f.suffix.lower() not in (".erb", ".erh"):
                    continue
                rel = f.relative_to(corpus_root).as_posix()
                if rel not in recorded_rels:
                    errors.append(
                        f"语料根存在 manifest 未登记的可编译源文件：{rel}（corpus-root={corpus_root}；"
                        f"新增 .erb/.erh 后必须重编）"
                    )
            notes.append(f"source 逐文件对账 {len(source_entries)} 条，corpus-root={corpus_root}")

    # ---- 3. corpus-patches-digest（复用入口帧摘要算法） --------------------
    patch_traces: list[tuple[str, str, str, str]] = []
    for line in lines:
        if line.startswith(PATCH_TRACE_PREFIX):
            parsed = parse_patch_trace(line)
            if parsed is None:
                errors.append(f"corpus-patch 留痕行无法解析（应为 `corpus-patch <id> <target> <bad> <fixed>`）：{line[:160]}")
            else:
                patch_traces.append(parsed)

    index_entries: list[dict] = []
    absent_ids: set[str] = set()
    if not foreign_corpus:
        index_file = patches_dir / "index.yaml"
        if not index_file.is_file():
            errors.append(f"补丁索引缺席：{index_file}（非 foreign 档必须有 devtools/corpus-patches/index.yaml）")
        else:
            try:
                index_entries = entry.parse_corpus_patch_index(index_file.read_text(encoding="utf-8"))
            except SystemExit as e:
                errors.append(f"index.yaml 解析失败：{e}")
        live_digest = ""
        live_files = 0
        if patches_dir.is_dir():
            live_digest, live_files = entry.patch_assets_digest(patches_dir, repo_root)
        else:
            errors.append(f"补丁资产目录不存在：{patches_dir}")
        declared_digest = field_value(lines, PATCH_DIGEST_FIELD)
        if declared_digest is None:
            errors.append(
                f"manifest 缺 `{PATCH_DIGEST_FIELD}` 字段（Rust 默认链 staging 后必须追记；"
                f"若确为第三方语料请加 --foreign-corpus）"
            )
        elif live_digest and declared_digest.lower() != live_digest.lower():
            errors.append(
                f"`{PATCH_DIGEST_FIELD}` 字段={declared_digest} 与现算补丁资产帧摘要 "
                f"{live_digest}（{live_files} 个文件，{patches_dir}）不符："
                f"devtools/corpus-patches 资产改动后未重编/未追记，或 manifest 被篡改"
            )
        elif declared_digest:
            notes.append(f"corpus-patches-digest={declared_digest[:12]}…（{live_files} 个资产文件，帧摘要一致）")

        # ---- 4. corpus-patch 留痕 ↔ index.yaml 逐条对账 --------------------
        # 不写留痕的合法 no-op 与 staging（rustcc_entry.stage_corpus_patches）同判据：
        #   a) 目标缺席（root: corpus → corpus-root，root: game → game_root）；
        #   b) 整链已是修后版（当前 sha == 链尾 fixed）且 staging marker 未记任何一条命中；
        #   c) 命中链头 skip-sha256；
        #   d) 部分已生效：留痕必须是链的后缀，后缀之前（上游已带）的条目免留痕；
        #      若 marker 记录该条曾被套用，则不得豁免（防删留痕式 fail-open）。
        # 语料根不可用时不推导豁免集合（fail-closed：缺留痕照旧判红）。
        trace_id_set = {p[0] for p in patch_traces}
        if corpus_root is not None and corpus_root.is_dir():
            game_root = corpus_root.parent
            marker_ids: set[str] | None = None
            marker_path = game_root / entry.CORPUS_PATCHES_MARKER_NAME
            if marker_path.is_file():
                marker_ids = set()
                for mline in marker_path.read_text(encoding="utf-8", errors="replace").splitlines():
                    mtoks = mline.strip().split()
                    if len(mtoks) >= 4 and mtoks[0] == "corpus-patch":
                        marker_ids.add(mtoks[1])
            try:
                chains = entry.build_patch_chains(index_entries)
            except SystemExit as e:
                errors.append(f"index.yaml 补丁链解析失败：{e}")
                chains = []
            for chain in chains:
                head = chain[0]
                ids = [e["id"] for e in chain]
                base_dir = corpus_root if head["root"] == "corpus" else game_root
                target_path = base_dir / head["target"]
                exempt: list[dict] = []
                why = ""
                if not target_path.is_file():
                    exempt, why = chain, "目标缺席"
                else:
                    _, disk_sha = sha256_file(target_path)
                    traced = [cid for cid in ids if cid in trace_id_set]
                    if traced:
                        first = min(ids.index(cid) for cid in traced)
                        if all(cid in trace_id_set for cid in ids[first:]):
                            exempt, why = chain[:first], "上游已修"
                    elif disk_sha in head["skip"]:
                        exempt, why = chain, "命中skip-sha"
                    elif (
                        disk_sha == chain[-1]["fixed"]
                        and marker_ids is not None
                        and not any(cid in marker_ids for cid in ids)
                    ):
                        exempt, why = chain, "已是修后版"
                for e in exempt:
                    if marker_ids is not None and e["id"] in marker_ids:
                        continue
                    absent_ids.add(e["id"])
                    absent.append(f"{e['id']}({e['root']}:{e['target']},{why})")
        index_by_id: dict[str, dict] = {e["id"]: e for e in index_entries}
        trace_ids: set[str] = set()
        for patch_id, target, bad, fixed in patch_traces:
            trace_ids.add(patch_id)
            idx = index_by_id.get(patch_id)
            if idx is None:
                errors.append(
                    f"corpus-patch 留痕 `{patch_id}` 在 index.yaml 无登记（疑似伪造/过期留痕）："
                    f"target={target} bad={bad[:12]} fixed={fixed[:12]}"
                )
                continue
            if idx["target"] != target or idx["bad"].lower() != bad or idx["fixed"].lower() != fixed:
                errors.append(
                    f"corpus-patch 留痕 `{patch_id}` 字段与 index.yaml 不符："
                    f"留痕 target={target} bad={bad[:12]} fixed={fixed[:12]}；"
                    f"索引 target={idx['target']} bad={idx['bad'][:12]} fixed={idx['fixed'][:12]}"
                )
        index_ids = set(index_by_id)
        missing = sorted(index_ids - trace_ids - absent_ids)
        extra = sorted(trace_ids - index_ids)
        for pid in missing:
            idx = index_by_id[pid]
            errors.append(
                f"corpus-patch 留痕缺失：index.yaml 在册 `{pid}`（target={idx['target']}）"
                f"目标存在，但 manifest 无对应 corpus-patch 留痕（补丁未套用或留痕被删）"
            )
        for pid in extra:
            errors.append(f"manifest 多出 index.yaml 未登记的 corpus-patch 留痕：`{pid}`")
        if not missing and not extra and index_entries:
            absent_note = (
                f"；其中 {len(absent)} 条 no-op（目标缺席/上游已修/命中skip，豁免留痕）：" + ", ".join(absent)
                if absent else ""
            )
            notes.append(
                f"corpus-patch 留痕 {len(patch_traces)} 条与 index.yaml 在册 {len(index_entries)} 条逐条一致"
                + absent_note
            )
    else:
        notes.append("--foreign-corpus：跳过 corpus-patches-digest 与 corpus-patch 留痕对账（第三方语料不套补丁）")

    # ---- 5. artifact 四件套自证 --------------------------------------------
    artifact_entries: list[tuple[str, int, str]] = []
    for line in lines:
        if line.startswith(ARTIFACT_PREFIX):
            parsed = parse_entry(line[len(ARTIFACT_PREFIX):])
            if parsed is None:
                errors.append(f"artifact 行无法解析：{line[:160]}")
            else:
                artifact_entries.append(parsed)
    for rel, size, sha in artifact_entries:
        candidates = [erbc_dir / rel, erbc_dir / Path(rel).name]
        f = next((c for c in candidates if c.is_file()), None)
        if f is None:
            errors.append(f"artifact 行登记的产物缺失：{rel}（erbc-dir={erbc_dir}）")
            continue
        disk_size, disk_sha = sha256_file(f)
        if disk_size != size or disk_sha != sha:
            errors.append(
                f"artifact `{rel}` 摘要不符：manifest 登记 {size} B / {sha[:12]}…，"
                f"磁盘实际 {disk_size} B / {disk_sha[:12]}…（产物被改/写一半，或 manifest 被篡改）"
            )
    if artifact_entries:
        notes.append(f"artifact 自证 {len(artifact_entries)} 件（program.erbc/program.meta/program.stmt.idx）")

    return (not errors), errors, notes, absent


def build_parser() -> argparse.ArgumentParser:
    ap = argparse.ArgumentParser(
        prog="rust_manifest_freshness.py",
        description="app 侧资产新鲜度/对账闸：以 Rust manifest.txt 的 corpus-root/source/digest/补丁留痕/artifact 为判据",
    )
    ap.add_argument("--manifest", default=str(ANDROID_ROOT / "tools" / "erbcc" / "build" / "erbc-out" / "erbc.v1" / MANIFEST_NAME),
                    help="Rust 侧 manifest.txt 路径（缺省 tools/erbcc/build/erbc-out/erbc.v1/manifest.txt）")
    ap.add_argument("--erbc-dir", default="",
                    help="产物目录（缺省 = manifest 所在目录；artifact 自证在这找文件）")
    ap.add_argument("--corpus-root", default="",
                    help="覆盖 manifest 的 corpus-root（产物从别的机器拷来、本机语料根不同时用）")
    ap.add_argument("--patches-dir", default=str(ANDROID_ROOT / "devtools" / "corpus-patches"),
                    help="补丁资产目录（缺省 devtools/corpus-patches）")
    ap.add_argument("--repo-root", default=str(ANDROID_ROOT),
                    help="帧摘要的 base root（缺省 kotera-android，与 rustcc_entry 追记口径一致）")
    ap.add_argument("--foreign-corpus", action="store_true",
                    help="第三方 era 语料：跳过补丁 digest/留痕对账")
    ap.add_argument("--short", action="store_true", help="成功时只打一行 verified-rust-manifest(...)")
    return ap


def main(argv: list[str] | None = None) -> int:
    try:
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")
        sys.stderr.reconfigure(encoding="utf-8", errors="replace")
    except Exception:
        pass
    args = build_parser().parse_args(argv)

    manifest_path = Path(args.manifest).resolve()
    erbc_dir = Path(args.erbc_dir).resolve() if args.erbc_dir else manifest_path.parent
    corpus_root = Path(args.corpus_root).resolve() if args.corpus_root else None
    patches_dir = Path(args.patches_dir).resolve()
    repo_root = Path(args.repo_root).resolve()

    ok, errors, notes, absent = run_gate(
        manifest_path, erbc_dir, corpus_root, patches_dir, repo_root, args.foreign_corpus,
    )

    if ok:
        if args.short:
            print(f"verified-rust-manifest(manifest={manifest_path}, erbc-dir={erbc_dir}, "
                  f"corpus-root={corpus_root or '(manifest 字段)'}, patches={'skipped' if args.foreign_corpus else 'checked'}, "
                  f"absent={len(absent)})")
        else:
            print(f"RUST-MANIFEST-FRESHNESS 绿：{manifest_path}")
            for n in notes:
                print(f"  - {n}")
            print("  结论：corpus-root / source 摘要 / corpus-patches-digest / 补丁留痕 / artifact 全部对齐。")
        return 0

    print(f"RUST-MANIFEST-FRESHNESS 红：{manifest_path}")
    for e in errors:
        print(f"  - {e}")
    if absent:
        print(f"  （no-op 豁免 {len(absent)} 条，不要求留痕：{', '.join(absent)}）")
    print(f"  共 {len(errors)} 条不符；按上面指名的字段/文件重编（devtools/rustcc_entry.py 默认链）或恢复被扰动的字节。")
    return 2


if __name__ == "__main__":
    raise SystemExit(main())
