#!/usr/bin/env python3
"""生成/审计 NativePlugin 装配层的单一真相投影。

输入：`specs/native-plugins.input.yaml`（手写权威）。
产物：`specs/native-plugins.yaml`（机器可读）与
`core-vm/src/main/kotlin/com/kotera/port/core/compat/NativePluginData.kt`（运行期/编译器共用）。

本生成器与引擎档生成器刻意分开：插件清单不读 reference、不读网络、不读任何本机路径，
三台机器给出的字节必须一致。`--check` 只读判定两份产物是否过期；`--emit-kotlin` 缺省
不写，保持旧调用点零行为差。

用法（在 kotera-android/ 下）：
    python devtools/gen_native_plugins.py
    python devtools/gen_native_plugins.py --check
"""
from __future__ import annotations

import argparse
import io
import re
import sys
from itertools import zip_longest
from pathlib import Path

INPUT_REL = Path("specs") / "native-plugins.input.yaml"
OUT_REL = Path("specs") / "native-plugins.yaml"
DEFAULT_KOTLIN_REL = Path("core-vm/src/main/kotlin/com/kotera/port/core/compat/NativePluginData.kt")
INPUT_SCHEMA = "kotera.native-plugins-input/v2"
OUTPUT_SCHEMA = "kotera.native-plugins/v2"
# 纯文本投影：给 Gradle 配置期与出包脚本读（两侧都不引 YAML 解析器，读同一份账本）。
ENABLED_TXT_REL = Path("specs") / "native-plugins.enabled.txt"
ERB_DISABLE_TXT_REL = Path("specs") / "native-plugins.erb-disable.txt"
SENTINELS_TXT_REL = Path("specs") / "native-plugins.sentinels.txt"

_PLUGIN_ID = re.compile(r"^[a-z0-9]+(?:-[a-z0-9]+)*$")
_DISPLAY_KEY = re.compile(r"^[A-Za-z][A-Za-z0-9_]*$")
_NATIVE_NAME = re.compile(r"^[A-Z][A-Za-z0-9_]*$")
_TRANSPORT_ID = re.compile(r"^[a-z0-9]+(?:[_-][a-z0-9]+)*$")
_CONFIG_ID = re.compile(r"^[a-z][A-Za-z0-9_]*$")
_SECRET_RE = re.compile(r"sk-[A-Za-z0-9]{16,}", re.I)

_PLUGIN_KEYS = {
    "id", "enabled", "displayNameKey", "nativeMethods",
    "transportId", "erbPathPrefixes", "constOverrides", "configFields",
}


def input_path(repo: Path) -> Path:
    return repo / INPUT_REL


def load_input(repo: Path, explicit: Path | None = None) -> dict:
    try:
        import yaml  # type: ignore
    except ImportError:
        raise SystemExit(f"{INPUT_REL} 需要 PyYAML 才能读取；先 pip install pyyaml")
    path = explicit if explicit is not None else input_path(repo)
    try:
        with io.open(path, encoding="utf-8") as f:
            raw = f.read()
        doc = yaml.safe_load(raw)
    except OSError as exc:
        raise SystemExit(f"读不到 {path}：{exc}")
    except yaml.YAMLError as exc:
        raise SystemExit(f"{path} 不是合法 YAML：{exc}")
    if _SECRET_RE.search(raw):
        raise SystemExit(f"{path}: 插件清单禁止出现疑似 API key 的字面量")
    validate(doc, path)
    return doc


def validate(doc, path: Path) -> None:
    def bad(msg: str) -> None:
        raise SystemExit(f"{path}: {msg}")

    if not isinstance(doc, dict):
        bad("顶层必须是映射")
    if doc.get("schema") != INPUT_SCHEMA:
        bad(f"schema 期望 {INPUT_SCHEMA}，实际 {doc.get('schema')!r}")
    plugins = doc.get("plugins")
    if not isinstance(plugins, list) or not plugins:
        bad("plugins 必须是非空列表")
    ids: set[str] = set()
    override_owners: dict[str, str] = {}
    for i, p in enumerate(plugins):
        label = f"plugins[{i}]"
        if not isinstance(p, dict):
            bad(f"{label} 必须是映射")
        # constOverrides 自 2026-12-24 起可选（261220 上游把 AI 对话配置常量改 SAVEDATA 后无覆盖目标）。
        # 空块式映射在 YAML 里解析成 None（Rust erbcc 只认块式，不认 {}），归一为空字典。
        if p.get("constOverrides") is None:
            p["constOverrides"] = {}
        required = _PLUGIN_KEYS - {"constOverrides"}
        missing = sorted(required - set(p))
        extra = sorted(set(p) - _PLUGIN_KEYS)
        if missing or extra:
            bad(f"{label} 键不匹配：缺 {missing}，多 {extra}")
        pid = p["id"]
        if not isinstance(pid, str) or _PLUGIN_ID.fullmatch(pid) is None:
            bad(f"{label}.id 非法：{pid!r}")
        if pid in ids:
            bad(f"{label}.id 重复：{pid}")
        ids.add(pid)
        # 启用账本的唯一布尔：必须是真 bool（字符串 "true" 会让派生静默走错分支）。
        if type(p["enabled"]) is not bool:
            bad(f"{label}.enabled 必须是 true/false")
        # 插件拥有的 ERB 路径：禁用时自动成为禁载规则，启用时受保护。
        prefixes = p["erbPathPrefixes"]
        if not isinstance(prefixes, list) or not prefixes:
            bad(f"{label}.erbPathPrefixes 必须是非空列表（插件至少拥有一处 ERB 路径）")
        for raw in prefixes:
            if not isinstance(raw, str) or not raw.strip():
                bad(f"{label}.erbPathPrefixes 含空规则")
            norm = raw.replace("\\", "/")
            if norm.startswith("/") or norm.startswith("./") or ".." in norm.split("/"):
                bad(f"{label}.erbPathPrefixes 必须是相对 ERB 根、不含 '..'：{raw!r}")
            if "\\" in raw:
                bad(f"{label}.erbPathPrefixes 用 '/' 分隔：{raw!r}")
        if not isinstance(p["displayNameKey"], str) or _DISPLAY_KEY.fullmatch(p["displayNameKey"]) is None:
            bad(f"{label}.displayNameKey 非法：{p['displayNameKey']!r}")
        methods = p["nativeMethods"]
        if not isinstance(methods, list) or not methods or any(
                not isinstance(x, str) or _NATIVE_NAME.fullmatch(x) is None for x in methods):
            bad(f"{label}.nativeMethods 必须是非空大写名字列表")
        if len(set(methods)) != len(methods):
            bad(f"{label}.nativeMethods 不得重复")
        if not isinstance(p["transportId"], str) or _TRANSPORT_ID.fullmatch(p["transportId"]) is None:
            bad(f"{label}.transportId 非法：{p['transportId']!r}")
        overrides = p["constOverrides"]
        if not isinstance(overrides, dict):
            bad(f"{label}.constOverrides 必须是映射（可为空 {{}}）")
        for name, value in overrides.items():
            if not isinstance(name, str) or not name.strip():
                bad(f"{label}.constOverrides 变量名非法：{name!r}")
            if not isinstance(value, str):
                bad(f"{label}.constOverrides[{name!r}] 必须是字符串")
            # 常量名按大写归一后判重：两个插件抢同一常量时，哨兵归属与折叠结果都不确定，
            # 必须在账本层拒绝（运行期 NativePluginAssembly 也 require，但那时已经晚了）。
            owner = override_owners.get(name.strip().upper())
            if owner is not None:
                bad(f"{label}.constOverrides[{name!r}] 与插件 {owner} 抢同名常量")
            override_owners[name.strip().upper()] = pid
        fields = p["configFields"]
        if not isinstance(fields, list) or not fields:
            bad(f"{label}.configFields 必须是非空列表")
        field_ids: set[str] = set()
        for j, field in enumerate(fields):
            flabel = f"{label}.configFields[{j}]"
            if not isinstance(field, dict) or set(field) != {"id", "secret"}:
                bad(f"{flabel} 必须恰含 id/secret")
            fid = field["id"]
            if not isinstance(fid, str) or _CONFIG_ID.fullmatch(fid) is None:
                bad(f"{flabel}.id 非法：{fid!r}")
            if fid in field_ids:
                bad(f"{flabel}.id 重复：{fid}")
            field_ids.add(fid)
            if type(field["secret"]) is not bool:
                bad(f"{flabel}.secret 必须是 true/false")


# ---------------- 确定性 YAML 发射（与 engine-profiles 同口径，stdlib-only） ----------------
_BARE = re.compile(r"^[A-Za-z_][A-Za-z0-9_]*$")
_KEY = re.compile(r"^[A-Za-z0-9_.\-]+$")
_RESERVED = {"true", "false", "null", "yes", "no", "on", "off", "y", "n", "~"}


def scalar(v) -> str:
    if isinstance(v, bool):
        return "true" if v else "false"
    if isinstance(v, int):
        return str(v)
    s = str(v)
    if _BARE.fullmatch(s) and s.lower() not in _RESERVED:
        return s
    return "'" + s.replace("'", "''") + "'"


def key(k: str) -> str:
    return k if _KEY.fullmatch(k) else "'" + k.replace("'", "''") + "'"


def emit_map(obj: dict, indent: int) -> list[str]:
    pad = "  " * indent
    out: list[str] = []
    for k, v in obj.items():
        kk = key(str(k))
        if isinstance(v, dict):
            if not v:
                out.append(f"{pad}{kk}: {{}}")
            else:
                out.append(f"{pad}{kk}:")
                out.extend(emit_map(v, indent + 1))
        elif isinstance(v, list):
            if not v:
                out.append(f"{pad}{kk}: []")
            else:
                out.append(f"{pad}{kk}:")
                out.extend(emit_list(v, indent + 1))
        else:
            out.append(f"{pad}{kk}: {scalar(v)}")
    return out


def emit_list(items: list, indent: int) -> list[str]:
    pad = "  " * indent
    out: list[str] = []
    for item in items:
        if isinstance(item, dict) and item:
            sub = emit_map(item, indent + 1)
            first = sub[0][len("  " * (indent + 1)):]
            out.append(f"{pad}- {first}")
            out.extend(sub[1:])
        else:
            out.append(f"{pad}- {scalar(item)}")
    return out


def build_yaml(doc: dict) -> dict:
    return {
        "schema": OUTPUT_SCHEMA,
        "meta": {
            "generated_by": "devtools/gen_native_plugins.py",
            "plugins": len(doc["plugins"]),
        },
        "plugins": doc["plugins"],
    }


def yaml_text(doc: dict) -> str:
    return "\n".join(emit_map(build_yaml(doc), 0)) + "\n"


# ---------------- Kotlin 投影 ----------------
def kt_string(value: str) -> str:
    out = []
    for ch in value:
        if ch == "\\":
            out.append("\\\\")
        elif ch == '"':
            out.append('\\"')
        elif ch == "\n":
            out.append("\\n")
        elif ch == "\r":
            out.append("\\r")
        elif ch == "\t":
            out.append("\\t")
        else:
            out.append(ch)
    return '"' + "".join(out) + '"'


def kotlin_text(doc: dict) -> str:
    lines = [
        "// GENERATED by devtools/gen_native_plugins.py; DO NOT EDIT.",
        "package com.kotera.port.core.compat",
        "",
        "object NativePluginData {",
        "    val PLUGINS: List<NativePluginDescriptor> = listOf(",
    ]
    for p in doc["plugins"]:
        lines.extend([
            "        NativePluginDescriptor(",
            f"            id = {kt_string(p['id'])},",
            f"            displayNameKey = {kt_string(p['displayNameKey'])},",
            "            nativeMethods = listOf(",
        ])
        lines.extend(f"                {kt_string(x)}," for x in p["nativeMethods"])
        lines.extend([
            "            ),",
            f"            transportId = {kt_string(p['transportId'])},",
            "            constOverrides = mapOf(",
        ])
        for name, value in p["constOverrides"].items():
            lines.append(f"                {kt_string(name)} to {kt_string(value)},")
        lines.extend([
            "            ),",
            "            configFields = listOf(",
        ])
        for f in p["configFields"]:
            lines.append(
                f"                NativePluginConfigField(id = {kt_string(f['id'])}, "
                f"secret = {'true' if f['secret'] else 'false'}),"
            )
        lines.extend([
            "            ),",
            f"            enabled = {'true' if p['enabled'] else 'false'},",
            "            erbPathPrefixes = listOf(",
        ])
        lines.extend(f"                {kt_string(x)}," for x in p["erbPathPrefixes"])
        lines.extend([
            "            ),",
            "        ),",
        ])
    lines.extend([
        "    )",
        "",
        "    /** 账本 enabled=true 的插件 id（app BuildConfig 与出包缺省集合的唯一来源）。 */",
        "    val ENABLED_IDS: List<String> = PLUGINS.filter { it.enabled }.map { it.id }",
        "",
        "    /** 账本 enabled=false 的插件 id（诊断面用；禁载规则见 [DERIVED_ERB_DISABLE_RULES]）。 */",
        "    val DISABLED_IDS: List<String> = PLUGINS.filter { !it.enabled }.map { it.id }",
        "",
        "    /**",
        "     * enabled=false 插件的路径规则并集 —— erbcc 禁载的**缺省规则表**。",
        "     *",
        "     * 派生自账本，不手写：改 `enabled` 就自动增删规则，不存在「清单改了、禁载表没改」；",
        "     * `--erb-disable <文件>` 只用来追加**非插件**补丁的规则，永远无法覆盖或绕过本表",
        "     * （否则「插件没启用却仍然编进去」会重新变成可能）。",
        "     */",
        "    val DERIVED_ERB_DISABLE_RULES: List<String> =",
        "        PLUGINS.filter { !it.enabled }.flatMap { it.erbPathPrefixes }",
        "",
        "    /**",
        "     * enabled=true 插件声明的常量覆盖并集（键大写归一）—— 哨兵闭环闸的期望表。",
        "     *",
        "     * 出包前用它逐条核对产物 manifest 的 `const-override` 段：缺一条或值不等，即",
        "     * 「适配器注册了但语料入口判据没打开」，正是「插件没生效」的典型形态。",
        "     */",
        "    val ENABLED_CONST_OVERRIDES: Map<String, String> =",
        "        PLUGINS.filter { it.enabled }",
        "            .flatMap { it.constOverrides.entries }",
        "            .associate { it.key.uppercase() to it.value }",
        "}",
        "",
        "data class NativePluginDescriptor(",
        "    val id: String,",
        "    val displayNameKey: String,",
        "    val nativeMethods: List<String>,",
        "    val transportId: String,",
        "    val constOverrides: Map<String, String>,",
        "    val configFields: List<NativePluginConfigField>,",
        "    /** 账本启用布尔（缺省 true：老构造点不传即维持「登记即启用」）。 */",
        "    val enabled: Boolean = true,",
        "    /** 本插件拥有/适配的 ERB 路径（禁用时派生为禁载规则，启用时受保护）。 */",
        "    val erbPathPrefixes: List<String> = emptyList(),",
        ")",
        "",
        "data class NativePluginConfigField(",
        "    val id: String,",
        "    val secret: Boolean,",
        ")",
        "",
    ])
    return "\n".join(lines)


# ---------------- 纯文本投影（Gradle / Python 零 YAML 依赖地读同一账本） ----------------
def text_projections(doc: dict, specs_dir: Path) -> list[tuple[Path, str]]:
    """三份行式投影：启用 id / 派生禁载规则 / 哨兵期望表。

    为什么不用 YAML：Gradle 配置期没有 YAML 解析器，出包脚本也不想为此再引一个依赖；
    行式文本让两侧读同一份账本，且 `--check` 对它们做与 Kotlin 产物同等的过期判定。
    空表写成 0 字节文件（不是缺文件）：读取方据此区分「账本说空」与「忘了生成」。
    """
    enabled = [p["id"] for p in doc["plugins"] if p["enabled"]]
    rules: list[str] = []
    for p in doc["plugins"]:
        if p["enabled"]:
            continue
        for rule in p["erbPathPrefixes"]:
            if rule not in rules:
                rules.append(rule)
    sentinels = [
        f"{p['id']}\t{name}\t{value}"
        for p in doc["plugins"] if p["enabled"]
        for name, value in p["constOverrides"].items()
    ]

    def blob(rows: list[str]) -> str:
        return "\n".join(rows) + ("\n" if rows else "")

    return [
        (specs_dir / ENABLED_TXT_REL.name, blob(enabled)),
        (specs_dir / ERB_DISABLE_TXT_REL.name, blob(rules)),
        (specs_dir / SENTINELS_TXT_REL.name, blob(sentinels)),
    ]


def compare(path: Path, text: str, quiet: bool) -> bool:
    try:
        existing = path.read_text(encoding="utf-8")
    except FileNotFoundError:
        print(f"MISSING: {path}", file=sys.stderr)
        return False
    except (OSError, UnicodeError) as exc:
        print(f"CANNOT READ: {path}: {exc}", file=sys.stderr)
        return False
    if existing == text:
        if not quiet:
            print(f"OK: {path} is up to date")
        return True
    old = existing.splitlines()
    new = text.splitlines()
    for i, (a, b) in enumerate(zip_longest(old, new), 1):
        if a != b:
            print(f"STALE: {path} differs from {INPUT_REL}; regenerate this output", file=sys.stderr)
            print(f"  first diff at line {i}:\n    - {a!r}\n    + {b!r}", file=sys.stderr)
            break
    return False


def main(argv: list[str] | None = None) -> int:
    repo = Path(__file__).resolve().parent.parent
    ap = argparse.ArgumentParser(description="生成/审计 NativePlugin 装配清单投影")
    ap.add_argument("--input", default=None, help="手写输入路径（测试装置用；缺省仓库 specs）")
    ap.add_argument("--out", default=None, help="YAML 产物路径")
    ap.add_argument("--emit-kotlin", default=None, help="Kotlin 产物路径")
    ap.add_argument("--check", action="store_true", help="只读审计")
    ap.add_argument("--quiet", action="store_true")
    args = ap.parse_args(argv)

    doc = load_input(repo, Path(args.input) if args.input else None)
    out = Path(args.out) if args.out else repo / OUT_REL
    kt = Path(args.emit_kotlin) if args.emit_kotlin else repo / DEFAULT_KOTLIN_REL
    if out.resolve() == kt.resolve():
        ap.error("--out and --emit-kotlin must target different files")
    outputs = [(out, yaml_text(doc)), (kt, kotlin_text(doc))]
    # 纯文本投影与 YAML/Kotlin 同批生成、同批校验：落在 --out 同目录（缺省即 specs/）。
    outputs += text_projections(doc, out.parent)
    if args.check:
        return 0 if all(compare(path, text, args.quiet) for path, text in outputs) else 1
    for path, text in outputs:
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding="utf-8", newline="\n")
        if not args.quiet:
            print("WROTE", path)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
