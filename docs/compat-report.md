# 引擎兼容报告（`--engine-report` / `--engine-report-md`）

本文件是 erbcc 目标档缺口报告的**形状契约**。JSON 给机器消费（出包/CI 闸），
Markdown 给人读（出包日志、问题回传）。两份产物**同源**：都从同一个 `EngineReport`
内存模型渲染（JSON 走 `EngineReport.writeJson`，Markdown 走 `EngineReportMarkdown`），
不各自收集一遍。

> 历史契约：`--engine-report` 的原始形状是 CONTRACT-ENGCOMPAT §8.0.3（schema 1 的
> `counts` / `unknownCommands` / `unknownFunctions`）。本文件只描述 **v1.1 的只增不改扩展**
> 与整份报告的现行形状；原始字段名与顺序不变。

## 1. 调用

```
erbcc compile --corpus <ERB目录> --out <产物目录> --engine-profile <profile_id> \
      [--engine-report <json路径>] [--engine-report-md <md路径>]
```

- `--engine-profile` 必带（报告描述的是「某一目标档的缺口」）；缺档位而给报告参数 ⇒ 退出码 2。
- `--engine-report` / `--engine-report-md` 可同给、可只给一个；都不给 = 不落报告（默认零副作用，
  eraTW 缺省路径的命令行与产物逐字节不变）。
- **先写报告、后取退出码**：即使 strict 档编译失败退出 1，已收集的缺口也完整落盘 ——
  报告是出包前唯一的静态取证面，不能因为「这次没编过」而丢失。

## 2. JSON 形状（schema: 1）

```json
{
  "schema": 1,
  "profile": "v24_1824",
  "engine": "v24",
  "version": "1824+v24",
  "corpus": "<语料根的绝对路径>",
  "counts": {
    "files": 2, "compiled": 2, "parseFailures": 1,
    "unknownCommands": 1, "unknownFunctions": 1,
    "unsupported": 3, "nativeFunctions": 1
  },
  "unknownCommands": [{"name": "SETBGIMAGE", "file": "ERB/snake_only.erb", "line": 2}],
  "unknownFunctions": [{"name": "SQL_CONNECT", "file": "", "line": 8}],
  "unsupported": [
    {"name": "SETBGIMAGE", "file": "ERB/snake_only.erb", "line": 2, "category": "command", "detail": ""},
    {"name": "SQL_CONNECT", "file": "", "line": 8, "category": "function", "detail": ""},
    {"name": "坏构造的失败正文", "file": "ERB/broken.erb", "line": 5, "category": "construct", "detail": "解析异常.line(0基)"},
    {"name": "STOPBGM", "file": "", "line": -1, "category": "command",
     "detail": "reference/Emuera1824+v24/src1824/Emuera/GameProc/Function/FunctionIdentifier.cs（全文件零命中）"},
    {"name": "IM", "file": "", "line": -1, "category": "syntax",
     "detail": "reference/Emuera1824+v24/src1824/Emuera（全树 IM 零命中）"}
  ],
  "nativeFunctions": [
    {"name": "SQL_CONNECT", "file": "", "line": 8, "status": "available", "basis": "registry-implemented", "anchor": ""},
    {"name": "TR_HOST", "file": "", "line": -1, "status": "host", "basis": "capability-host",
     "anchor": "reference/<tree>/<file>:<line>"}
  ]
}
```

### 2.1 兼容规则（消费者必须按此读）

1. **只增不改**：`schema` 保持 `1`；旧字段名、旧字段顺序、旧行形状（`name`/`file`/`line`）不变。
   扩展只追加在 `counts` 尾部与同层新数组上。
2. **未知键忽略**：消费者必须忽略不认识的键/段 —— 后续扩展仍会走同一规则。
3. **空段恒在**：`unsupported` / `nativeFunctions` 在零缺口时写 `[]`，不省略字段。
   「字段缺失」= 报告来自更老的 erbcc；「空数组」= 本次编译零缺口。两者语义不同，别混。
4. **计数 = 数组实际条数**：`counts.*`（含扩展两项）与同名字段的条数一致。
5. **路径口径**：`file` 是相对语料根的正斜杠路径；函数缺口没有源文件维度，`file` 恒空串
   （编译期函数池统一编译，`FuncCall` 节点不带文件；消费方按「名字 + 行号」用）。
6. **行号口径**：命令/函数行 = 物理 **1 基**行号；构造行 = 1 基展示行号，
   无源行时如实保留负值（不伪造行号）。

### 2.2 `unsupported` 段

一条「目标档不支持」的命中。`category` 三态：

| category | 含义 | 数据面 |
| --- | --- | --- |
| `command` | 行首命令不在目标档行首合法集内 | 语料：与 `unknownCommands` 同源；能力面：`capabilities.commands` 的 MISSING/TODO |
| `function` | 函数视图不可见且非语料内用户函数的调用 | 与 `unknownFunctions` 同源 |
| `construct` | 装载期构造不支持 / 解析、编译失败 | `CompileResult.failures` |
| `syntax` | 方言/语法扩展该档不具备 | `capabilities.syntaxExtensions` 的 MISSING/TODO |
| `variable` | 变量保留名缺口 | `capabilities.variableReservations`（当前词表只有 RESERVED/FREE ⇒ 实际不出行，留统一出口） |
| `native` | 该档已核实无此原生函数 | `capabilities.nativeFunctions` 的 MISSING/TODO |

`detail` 按来源分三种：

- 语料命令/函数缺口：恒空串（定位看 `file:line`）；
- 构造/解析类：行号来源标注（如 `解析异常.line(0基)`、`LexError.lineNo(0基)`，即
  `FailLineSource`），用来区分「引擎缺该构造」与「语料自己写错」；`name` = 失败正文；
- **能力面行**（`command` 里有锚的那类 + `syntax` / `native`）：`file` = 空串、
  `line` = `-1`（无源位置）、`detail` = **证据锚原文**（`reference/<tree>/<file>:<line>`，
  契约 SCHEMA-CONTRACT §2.1 的 anchor 原样透传，不改写、不翻译）。

**能力面过滤约定**（SCHEMA-CONTRACT §5）：能力面里 `MISSING` / `TODO` ⇒ 缺失类进本节；
`variables_reservations` 轴的 `RESERVED` / `FREE` **不是缺口**，不进报告；`SUPPORTED` 不进报告。
能力面与语料**同名**的缺口只出一条（语料行优先，因为它是可定位的实证），
避免同一缺口在两个数据面上各记一笔、把计数翻倍。

**同位置去重**：行首命令被拒本身会派生一条解析/编译失败，若同一 `文件:行` 再记一条构造行会
把缺口计数翻倍 ⇒ 同一 `文件:行` 已有命令缺口行时不再出构造行。

### 2.3 `nativeFunctions` 段

语料在目标档下调用、但目标档函数面不收的名字，按 Kotera 注册表现状定性：

| status | 含义 | basis |
| --- | --- | --- |
| `available` | 注册表**有真实现**，只是目标档声明里没有该名字（补档声明即可用） | `registry-implemented` |
| `host` | 宿主通道提供：能力面 `native_functions` 登记 HOST（带锚） | `capability-host` |
| `host` | 注册表**占位**（`registerUnimplemented`，属图像/音频/存档/网络等宿主能力面）：名字认得、实现待宿主通道，当前调用抛「函数尚未实现」 | `registry-placeholder` |
| `missing` | 注册表**完全没有**该名字（既非 VM 内建也非宿主能力占位）—— 需人工确认是他引擎原生函数还是语料自定义函数漏定义 | `registry-unregistered` |

两路来源、能力面优先：能力面 `native_functions` 的 HOST 条目先出（`anchor` 透传证据），
同名的语料驱动行不再重复。语料驱动行逐名查注册表时判定顺序固定：先查命中，再判占位 ——
占位也命中注册表，顺序反了会把「宿主待接」误判成「缺失」。

`anchor` 字段：能力面行 = 证据锚原文；语料驱动行 = 空串。

## 3. Markdown 形状

`--engine-report-md` 渲染同一份模型，段序固定：

1. `# 引擎兼容性报告` + 目标档/语料元信息；
2. `## 编译读数`：`files` / `compiled` / `parseFailures` / 两段条目数；
3. `## 不支持面（unsupported）`：汇总行 + 分组表（命令 / 函数面 / 构造解析 / 方言 / 变量保留 / 原生函数），
   列 = `名字 | 位置 | 证据 / 行号来源`（能力面行的位置写「（无源行）」、末列写证据锚）；
4. `## 原生函数（nativeFunctions）`：`名字 | 状态 | 判定依据 | 位置 | 证据` 表 + 状态分布行。

空段写 `（无）` 而不是整节省略：「本档零缺口」与「渲染器漏了一段」必须可区分。
表格单元对 `|` 与换行做转义（失败正文来自语料原文，不能因为被报告的内容而破坏报告结构）。
类别/状态/依据直接输出 JSON 的英文常量原文，报告与 JSON 可逐项对照。

## 4. 与 Engine Profile 2.0（lane-04）的接缝

报告已按 `research/SCHEMA-CONTRACT.md`（Engine Profile v2）实现四轴遍历：

- 消费入口 = `EngineProfiles.capabilitiesOfProfile(profileId)`（public 门面，未知档返回空能力）；
- `capabilities.commands` / `syntaxExtensions` 的 MISSING/TODO → `unsupported`
  （category = `command` / `syntax`），`nativeFunctions` 的 MISSING/TODO → `unsupported`
  （category = `native`），HOST → `nativeFunctions`（status = `host`，basis = `capability-host`）；
- `variableReservations` 的 RESERVED/FREE 不是缺口，不进报告（契约 §5）；
- anchor 原文透传进 `detail`（unsupported）或 `anchor`（nativeFunctions），不改写不翻译。

字段语义与 `capabilities.native_functions`（`{name, status: host|missing, anchor}`）同向：
报告的 `status` 三态里 `host` / `missing` 与能力面一致，`available` 是报告侧补的
「移植已实装、仅本档未声明」态（↔ `CapabilityStatus.SUPPORTED`）。

## 5. 实现位置

- 形状与装配：`tools/erbcc/src/main/kotlin/com/eratw/port/erbcc/EngineProfileView.kt`
  （`EngineReport` / `EngineReportCompat` / `EngineReportCategory` / `EngineReportNativeStatus`）；
- Markdown 渲染：`tools/erbcc/src/main/kotlin/com/eratw/port/erbcc/EngineReportMarkdown.kt`；
- CLI 接线：`tools/erbcc/src/main/kotlin/com/eratw/port/erbcc/Main.kt`（`compile` 参数循环）；
- 判据：`tools/erbcc/src/test/kotlin/com/eratw/port/erbcc/EngineReportCompatSectionsTest.kt`
  （形状 / 旧消费者兼容 / 空报告 / markdown / CLI 端到端）。
