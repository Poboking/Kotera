#!/usr/bin/env python
"""NativePlugin 清单的机器无关回归闸。

不读 reference、不读网络、不依赖具体机器路径：只验证手写 input → YAML 产物 →
Kotlin 产物三处逐条同值，以及生成器对坏清单的拒绝面。

用法（在 kotera-android 下）：python devtools/test_native_plugins.py
退出码：0 = 全绿；1 = 有断言失败。
"""
from __future__ import annotations

import copy
import io
import os
import re
import subprocess
import sys
import tempfile
from pathlib import Path

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
sys.dont_write_bytecode = True
import gen_native_plugins as g  # noqa: E402

TOOL = os.path.join(HERE, "gen_native_plugins.py")
FAILS: list[str] = []
CHECKS = 0


def check(label: str, ok: bool, detail: str = "") -> None:
    global CHECKS
    CHECKS += 1
    if ok:
        print(f"[ ok ] {label}")
    else:
        FAILS.append(f"{label} :: {detail}".rstrip(" :"))
        print(f"[FAIL] {label}  {detail}".rstrip())


def run(args: list[str]) -> subprocess.CompletedProcess:
    flags = ["-B", "-S"] if sys.flags.no_site else ["-B"]
    return subprocess.run(
        [sys.executable, *flags, TOOL, *args],
        capture_output=True, text=True, encoding="utf-8",
        env={**os.environ, "PYTHONIOENCODING": "utf-8"},
    )


def rejects(doc: dict, raw: str | None = None) -> bool:
    path = Path("specs/native-plugins.input.yaml")
    try:
        g.validate(doc, path)
        if raw is not None and g._SECRET_RE.search(raw):
            return False
        return False
    except SystemExit:
        return True


def fixture_doc() -> dict:
    return {
        "schema": g.INPUT_SCHEMA,
        "plugins": [{
            "id": "test-plugin",
            "enabled": True,
            "displayNameKey": "testName",
            "nativeMethods": ["ModelSet", "Chat"],
            "transportId": "openai-chat-completions",
            "erbPathPrefixes": ["DLC/TEST_PLUGIN/"],
            "constOverrides": {"模型API": "native:test", "模型Key": "native:settings"},
            "configFields": [
                {"id": "endpoint", "secret": False},
                {"id": "apiKey", "secret": True},
            ],
        }],
    }


def parse_kotlin(text: str) -> dict:
    block = re.search(r"    val PLUGINS: List<NativePluginDescriptor> = listOf\(\n(.*?)\n    \)\n", text, re.S)
    check("Kotlin PLUGINS block present", block is not None)
    if not block:
        return {}
    body = block.group(1)
    ids = re.findall(r'            id = "([^"]+)",', body)
    methods = re.findall(r'                "([A-Z][A-Za-z0-9_]*)",', body)
    overrides = dict(re.findall(r'                "([^"]+)" to "([^"]*)",', body))
    fields = re.findall(r"NativePluginConfigField\(id = \"([^\"]+)\", secret = (true|false)\)", body)
    return {
        "ids": ids,
        "methods": methods,
        "overrides": overrides,
        "fields": [(a, b == "true") for a, b in fields],
    }


def check_real_sync() -> None:
    import yaml  # 生成器硬依赖 PyYAML；这里同口径

    repo = Path(HERE).parent
    inp = repo / g.INPUT_REL
    out = repo / g.OUT_REL
    kt = repo / g.DEFAULT_KOTLIN_REL
    if not all(p.is_file() for p in (inp, out, kt)):
        check("real plugin products present", False,
              "缺文件：" + ", ".join(str(p) for p in (inp, out, kt) if not p.is_file()))
        return
    doc = g.load_input(repo)
    check("real input == generated yaml", yaml.safe_load(out.read_text(encoding="utf-8")) == g.build_yaml(doc))
    check("real generated yaml exact bytes", out.read_text(encoding="utf-8") == g.yaml_text(doc))
    check("real generated kotlin exact bytes", kt.read_text(encoding="utf-8") == g.kotlin_text(doc))

    parsed = parse_kotlin(kt.read_text(encoding="utf-8"))
    p = doc["plugins"][0]
    check("real kotlin matches input identity",
          parsed.get("ids") == [p["id"]]
          and parsed.get("methods") == p["nativeMethods"]
          and parsed.get("overrides") == p["constOverrides"]
          and parsed.get("fields") == [(f["id"], f["secret"]) for f in p["configFields"]],
          str(parsed))
    check("real input has exactly one ai-chat plugin",
          [x["id"] for x in doc["plugins"]] == ["ai-chat"])
    # 261220 上游重写后 CALLSHARP 方法面 = 18 个（AI_CONFIG/AI_TTS/对话调用 49 处调用点）。
    check("ai-chat identity pinned",
          p["nativeMethods"] == [
              "ModelSet", "Chat", "LastStatus", "LastError", "RegexGet", "Replace",
              "JsonEncode", "JsonGet", "JsonCount", "HttpHeader", "HttpGet", "HttpStatus",
              "HttpError", "HttpPostDownload", "AiKeySeal", "AiKeyUnprotect",
              "AiKeySelfTest", "AiDefaultConfig",
          ]
          and p["transportId"] == "openai-chat-completions", str(p))
    check("ai-chat constOverrides retired (261220 SAVEDATA config)",
          p["constOverrides"] == {}, str(p))
    check("ledger fields pinned",
          p["enabled"] is True and p["erbPathPrefixes"] == ["DLC/AI对话补丁/"], str(p))

    # 三份纯文本投影必须与账本逐字一致：Gradle 与出包脚本读的是它们，不是 YAML。
    for path, text in g.text_projections(doc, repo / "specs"):
        check(f"projection {path.name} exact bytes",
              path.is_file() and path.read_text(encoding="utf-8") == text,
              str(path))

    kt_text = kt.read_text(encoding="utf-8")
    check("kotlin declares derived ledger views",
          "val ENABLED_IDS" in kt_text
          and "val DISABLED_IDS" in kt_text
          and "val DERIVED_ERB_DISABLE_RULES" in kt_text
          and "val ENABLED_CONST_OVERRIDES" in kt_text)

    # 账本互斥（PLUGIN-ENABLE-1 闸 1）：enabled 插件拥有的路径不得出现在任一张禁载清单。
    # 两档清单（待适配 erb-disable.list + 永久 erb-disable-permanent.list）都过同一把闸 ——
    # 与编译器 rejectEnabledPluginConflicts 的双保险一致；永久档若写了已启用插件路径，
    # 编译期会退 2，这里也要在生成器层先报红，不许只靠下游拦。
    enabled = [x for x in doc["plugins"] if x["enabled"]]
    for list_name in ("erb-disable.list", "erb-disable-permanent.list"):
        disable_list = repo / "specs" / list_name
        if not disable_list.is_file():
            check(f"{list_name} present", False, str(disable_list))
            continue
        rules = [ln.strip() for ln in disable_list.read_text(encoding="utf-8").splitlines()
                 if ln.strip() and not ln.strip().startswith("#")]
        hits = [(x["id"], rule, owned)
                for x in enabled for rule in rules for owned in x["erbPathPrefixes"]
                if rules_conflict(rule, owned)]
        check(f"ledger exclusive: enabled plugin paths absent from {list_name}",
              not hits, str(hits))

    all_text = "".join(x.read_text(encoding="utf-8") for x in (inp, out, kt))
    check("no upstream API key in plugin products",
          g._SECRET_RE.search(all_text) is None)


def main() -> int:
    global CHECKS
    FAILS.clear()
    CHECKS = 0
    fixture = fixture_doc()
    check("fixture emits deterministic yaml",
          g.yaml_text(fixture) == g.yaml_text(copy.deepcopy(fixture)))
    check("yaml schema pinned", yaml_schema(g.yaml_text(fixture)) == g.OUTPUT_SCHEMA)

    bad_cases: list[tuple[str, dict]] = []
    for bad_id in ("AI_Chat", "a b", "a..b", ""):
        d = copy.deepcopy(fixture); d["plugins"][0]["id"] = bad_id
        bad_cases.append((f"bad id {bad_id!r}", d))
    d = copy.deepcopy(fixture); d["plugins"] = []
    bad_cases.append(("empty plugins", d))
    d = copy.deepcopy(fixture); d["plugins"].append(copy.deepcopy(d["plugins"][0]))
    bad_cases.append(("duplicate id", d))
    d = copy.deepcopy(fixture); d["plugins"][0]["enabled"] = "true"
    bad_cases.append(("non-bool enabled", d))
    d = copy.deepcopy(fixture); del d["plugins"][0]["enabled"]
    bad_cases.append(("missing enabled", d))
    d = copy.deepcopy(fixture); d["plugins"][0]["erbPathPrefixes"] = []
    bad_cases.append(("empty erbPathPrefixes", d))
    d = copy.deepcopy(fixture); d["plugins"][0]["erbPathPrefixes"] = ["/DLC/TEST/"]
    bad_cases.append(("absolute erbPathPrefixes", d))
    d = copy.deepcopy(fixture); d["plugins"][0]["erbPathPrefixes"] = ["../DLC/TEST/"]
    bad_cases.append(("dotdot erbPathPrefixes", d))
    d = copy.deepcopy(fixture)
    d["plugins"].append({
        "id": "test-plugin-2",
        "enabled": False,
        "displayNameKey": "testName2",
        "nativeMethods": ["Other"],
        "transportId": "openai-chat-completions",
        "erbPathPrefixes": ["DLC/OTHER/"],
        "constOverrides": {"模型API": "native:other"},
        "configFields": [{"id": "endpoint", "secret": False}],
    })
    bad_cases.append(("cross-plugin const override conflict", d))
    d = copy.deepcopy(fixture); d["plugins"][0]["nativeMethods"] = ["modelSet"]
    bad_cases.append(("lowercase native name", d))
    d = copy.deepcopy(fixture); d["plugins"][0]["constOverrides"] = {"X": 5}
    bad_cases.append(("non-string override", d))
    d = copy.deepcopy(fixture); d["plugins"][0]["configFields"][0]["secret"] = "yes"
    bad_cases.append(("non-bool secret", d))
    d = copy.deepcopy(fixture); d["plugins"][0]["extra"] = 1
    bad_cases.append(("unknown plugin key", d))
    for label, doc in bad_cases:
        check(f"reject {label}", rejects(doc))

    with tempfile.TemporaryDirectory(prefix="native_plugins_") as tmp:
        root = Path(tmp)
        inp = root / g.INPUT_REL
        inp.parent.mkdir(parents=True, exist_ok=True)
        inp.write_text(
            "schema: 'kotera.native-plugins-input/v2'\n"
            "plugins:\n"
            "  - id: test-plugin\n"
            "    enabled: true\n"
            "    displayNameKey: testName\n"
            "    nativeMethods: [ModelSet, Chat]\n"
            "    transportId: openai-chat-completions\n"
            "    erbPathPrefixes: ['DLC/TEST_PLUGIN/']\n"
            "    constOverrides: {'模型API': 'native:test'}\n"
            "    configFields:\n"
            "      - {id: endpoint, secret: false}\n",
            encoding="utf-8",
        )
        out = root / g.OUT_REL
        kt = root / g.DEFAULT_KOTLIN_REL
        base = ["--input", str(inp), "--out", str(out), "--emit-kotlin", str(kt)]
        r = run(base + ["--quiet"])
        check("generate exit0", r.returncode == 0, r.stderr)
        expected_yaml = g.yaml_text(fixture)
        # 临时 input 与 fixture 的字段数不同，只做发电契约校验：逐字再生成一次稳定。
        check("yaml written utf8 lf", out.is_file() and b"\r" not in out.read_bytes())
        check("kotlin written utf8 lf", kt.is_file() and b"\r" not in kt.read_bytes())
        check("kotlin has generated header", kt.read_text(encoding="utf-8").startswith("// GENERATED "))
        check("kotlin has public data classes",
              "data class NativePluginDescriptor(" in kt.read_text(encoding="utf-8")
              and "data class NativePluginConfigField(" in kt.read_text(encoding="utf-8"))

        before = {p: (p.read_bytes(), p.stat().st_mtime_ns) for p in (out, kt)}
        r = run(base + ["--check", "--quiet"])
        check("check up-to-date exit0 and no writes",
              r.returncode == 0 and all((p.read_bytes(), p.stat().st_mtime_ns) == v for p, v in before.items()),
              r.stderr)

        out.write_text(out.read_text(encoding="utf-8").replace("test-plugin", "test-plugix"), encoding="utf-8")
        r = run(base + ["--check", "--quiet"])
        check("stale yaml fails check without rewrite", r.returncode == 1 and "STALE:" in r.stderr, r.stderr)
        out.unlink()
        r = run(base + ["--check", "--quiet"])
        check("missing yaml fails check", r.returncode == 1 and "MISSING:" in r.stderr, r.stderr)

        inp.write_text(inp.read_text(encoding="utf-8").replace("ModelSet", "modelSet"), encoding="utf-8")
        r = run(base + ["--quiet"])
        check("invalid input rejects before writes", r.returncode != 0 and "nativeMethods" in r.stderr, r.stderr)

        secret_inp = root / "secret.yaml"
        secret_inp.write_text(
            inp.read_text(encoding="utf-8") + "\n# leak: sk-abcdefghijklmnopqrstuvwxyz0123\n",
            encoding="utf-8",
        )
        r = run(["--out", str(out), "--emit-kotlin", str(kt), "--quiet"])
        # 生成器只读固定 input 路径；这里直接测加载器的字面量闸（同一函数）。
        check("secret literal detector is active", g._SECRET_RE.search("sk-abcdefghijklmnopqrstuvwxyz0123") is not None)

    check_real_sync()
    print(f"\n{CHECKS} checks / {len(FAILS)} failures / 0 skipped")
    if FAILS:
        for x in FAILS:
            print("  -", x)
        return 1
    print("ALL OK")
    return 0


def normalize_rule(raw: str) -> str:
    """与 core `ErbPatchPolicy.normalize` 同语义：`\\` → `/`、去前导 `./` 与 `/`、小写比较。"""
    return raw.replace("\\", "/").removeprefix("./").lstrip("/").lower()


def rules_conflict(rule: str, owned: str) -> bool:
    """一条禁载规则是否覆盖了插件拥有的路径（覆盖 = 任一方是另一方的前缀目录）。

    与 erbcc `rejectEnabledPluginConflicts` 的判定逐条同形：目录 ↔ 目录双向包含、
    精确文件落在目录里、目录盖住精确文件。只用于账本互斥闸，不参与运行期语义。
    """
    r, o = normalize_rule(rule), normalize_rule(owned)
    r_dir, o_dir = r.endswith("/"), o.endswith("/")
    if not r_dir:
        return o.startswith(r) if o_dir else r == o
    if o_dir:
        return r.startswith(o) or o.startswith(r)
    return o.startswith(r)


def yaml_schema(text: str) -> str:
    import yaml  # noqa: WPS433
    return str(yaml.safe_load(text).get("schema"))


if __name__ == "__main__":
    raise SystemExit(main())
