# 引擎兼容矩阵（engine × feature × status × C# 锚）

> 机器可读事实在 `specs/engine-profiles.input.yaml`（手写权威）→ 生成物 `specs/engine-profiles.yaml`
> 与 `core-vm/src/main/kotlin/com/eratw/port/core/compat/EngineProfileData.kt`。本文件是**人读视图**，
> 与生成物冲突时以生成物为准（生成器 `--check` 是过期闸）。
> 契约：`C:/DSH/compat-series/research/SCHEMA-CONTRACT.md`（字段/状态词表/证据信度分级）。
>
> **状态词表**：`supported` 具备 / `missing` 已核实不具备 / `todo` 已登记待取证 /
> `reserved` 名字被引擎保留 / `free` 名字未被保留 / `host` 宿主已注册原生函数。
> **缺行 ≠ missing**：未列名 = 本档未宣称（unknown，不门控、不报红）。
>
> **证据信度**（SCHEMA-CONTRACT §11）：G1 = reference-tree 事实（可当锚）｜G2 = 运行时实测（不得当锚）｜
> G3 = exe 字符串（仅线索）｜G4 = 探针推断/子串匹配（不得作为声明）。**本文件事实区只收 G1。**

四棵参考树：`v24`=`reference/Emuera1824+v24/src1824/Emuera`、`em_ee`=`reference/emuera-em/Emuera`、
`snake`=`reference/emuera-skia-4.981/Emuera`、`cs_reference`=`reference/emuera-cs`（核账参考树，非目标档）。
目标档 ↔ 引擎：`snake_4981`→snake、`em_ee_1824_v22`→em_ee、`v24_1824`→v24（v2 不变量：1:1）。

## 1. 命令（capabilities.commands）

| 命令 | v24 | em_ee | snake | cs_reference | C# 锚（G1） |
|---|---|---|---|---|---|
| `PLAYBGM` | missing | supported | supported | supported | em `Runtime/Script/Statements/FunctionIdentifier.cs:410`；snake `:429`；cs `MinorShift.Emuera.GameProc.Function/FunctionIdentifier.cs:4101`；v24 `GameProc/Function/FunctionIdentifier.cs` 全文件零命中 |
| `STOPBGM` | missing | supported | supported | supported | em `:411`；snake `:430`；cs `:4102`；v24 同上零命中 |

## 2. 语法扩展（capabilities.syntax_extensions）

| 扩展 id | v24 | em_ee | snake | cs_reference | C# 锚（G1） |
|---|---|---|---|---|---|
| `LOCALFSIZE` | missing | missing | supported | missing | snake `Runtime/Script/Parser/LogicalLineParser.cs:204`（`#LOCALFSIZE` 指令分支）；其余三棵全树零命中 |
| `DIMS_VARS` | missing | supported | supported | supported | em `Runtime/Script/Statements/FunctionIdentifier.cs:437-441`；snake `:456-460`；cs `FunctionIdentifier.cs:4123-4126`（均在 `if (JSONConfig.Data.UseScopedVariableInstruction)` 内注册 VARI/VARS）；v24 无该分支 |
| `ARG_SUBSCRIPT_ONLY_CONST` | missing | supported | supported | supported | em `Runtime/Script/Loader/ErbLoader.cs:617`；snake `:690`；cs `MinorShift.Emuera.Runtime.Script.Loader/ErbLoader.cs:775`；v24 全树零命中 |

注：`DIMS_VARS` 是**条件注册**（取决于运行期 `UseScopedVariableInstruction`）；「树里有注册分支」= supported，
运行期默认档是否真的启用归 lane-06 用最小语料核实。

## 3. 变量保留名（capabilities.variable_reservations）

| 名字 | v24 | em_ee | snake | cs_reference | C# 锚（G1） |
|---|---|---|---|---|---|
| `LOCALF` | free | free | reserved | free | snake `Runtime/Script/VariableDescriptor.cs:154`（另有 `ExecutionContext.cs:40`、`Data/LabelDictionary.cs:164`）；其余三棵全树零命中 |
| `ARGF` | free | free | reserved | free | snake `Runtime/Script/VariableDescriptor.cs:155`（另有 `ExecutionContext.cs:41`）；其余三棵全树零命中 |
| `RESULTF` | free | free | reserved | free | snake `Runtime/Script/VariableDescriptor.cs:108`（另有 `Statements/Variable/VariableData.cs:182`）；其余三棵全树零命中 |

## 4. 原生函数（capabilities.native_functions）

当前四个引擎的该轴**一律空**（占位）：A2 类自定义宿主函数（如 `TR_*`）的成立与否取决于**宿主注册**，
不属于 reference-tree 可锚事实。填补纪律（SCHEMA-CONTRACT §10）：只有「已核实宿主注册」写 `host`，
「该档确认无」写 `missing`，未取证只能 `todo` + note；**禁止伪造 C# 锚**。归属 lane-07（通道）+ lane-09/10（取证）。

## 5. 非事实区（不进 capabilities，也不进上表事实区）

| 项 | 记录 | 处置 |
|---|---|---|
| `IM` | 四树全谱 `\bIM\b` 零命中（v24 109 / em 136 / snake 165 / cs 307 个 .cs 全扫，G1 只证明「四树没有此 token」）；「IM 是某引擎语法扩展」来自探针叙事，已按 lane-12 更正：`(?i)eremuera` 命中的是 `RequireLaterEmuera` 子串、IM 计数是 `DIM` 子串误计（G4）；Eremuera 无公开源码（`unknown-fork (0.22, no source)`） | 已从 `capabilities` 移除；lane-06 若在目标语料真见到 `IM`，须先给语料 `file:line` + `#DEFINE` 展开证据再立项，不得反推引擎能力 |

## 6. 既有方言面（v1 已生成，供对照；证据为 G1 + G2 差分探针）

| facet | v24 | em_ee | snake | cs_reference | C# 锚（G1） |
|---|---|---|---|---|---|
| `string_compare_ge_le` | bug | fixed | fixed | bug | v24 `GameData/Expression/OperatorMethod.cs:487,518`；em `Runtime/Script/Statements/Expression/OperatorMethod.cs:478,509`；snake `:547,578`；cs `OperatorMethodManager.cs:331,367` |
| `getnum_nickname_mastername` | true | false | false | false | v24 `GameData/ConstantData.cs:876-877`；em `Runtime/Script/Data/ConstantData.cs:1075-1076`；snake `:1454-1455`；cs `Runtime.Script.Data/ConstantData.cs:1091-1092` |
| `relation_mastername` | true | true | false | false | v24 `ConstantData.cs:640-641`；em `:711-712`；snake `:854-863`；cs `:743-753` |

## 7. Kotera 现档接线状态（门控消费方）

- 能力面**数据**已由 lane-04 生成并测试锁定（`EngineProfileDataTest` 的 B2 用例组）。
- **门控消费**由 lane-05（命令/保留名）、lane-06（语法）、lane-07（原生函数）、lane-08（报告）接线；
  本矩阵不宣称运行期已门控。
- eraTW 4.981 缺省档（`snake_4981`）现有条目全是 `supported`/`reserved` ⇒ **行为零变化**（I7）。
- 读取方式（唯一入口，禁止直读 yaml）：
  ```kotlin
  EngineProfileData.capabilitiesOfProfile("snake_4981") // 或 capabilitiesOf(EngineFamily.SNAKE_4981)
      .commands["STOPBGM"]?.status                     // null = 未宣称
  ```

## 8. 维护流程

1. 改 `specs/engine-profiles.input.yaml` 的 `engines.<id>.capabilities`（证据必须 G1，逐条 `anchor`）；
2. `python devtools/gen_engine_profiles.py --emit-kotlin core-vm/src/main/kotlin/com/eratw/port/core/compat/EngineProfileData.kt --reference-root <共享根>`；
3. `--check` 过闸（两产物）；连跑两次哈希不变（幂等）；
4. 同步更新本文件对应行；跑 `:core-vm:test --tests "*EngineProfileDataTest*"`。
