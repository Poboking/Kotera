//! `--engine-report` 的契约闸（Rust 腿 vs Kotlin 腿）。
//!
//! 三道闸，缺一不可：
//!
//! 1. [report_json_matches_kotlin_golden_byte_for_byte]：拿**真 Kotlin 腿**在 eraAV/v24_1824 上
//!    吐出的报告原文当基线，Rust 侧同输入（同 profile、同计数、同能力面）必须逐字节相等
//!    —— 字段序、缩进、逗号位置、结尾换行、中文锚原文全在这一格里钉死；
//! 2. [capability_table_matches_kotlin_generated_source]：`data/engine-capabilities.tsv` 是
//!    Kotlin 生成物 `EngineProfileData.kt:CAPABILITIES` 的投影，这里直接解析那份 .kt 逐条比对
//!    （engine × 四轴 × status × anchor 原文）—— 生成物改了而表没跟上即红，表被手改也红；
//! 3. [rows_render_with_kotlin_shape_and_path_normalisation]：行形/转义/路径归一 + 段装配的
//!    序与去重口径（同位置不重复出构造行、同名不重复出能力面行、定性先判命中再判占位）。
//!
//! 基线的重出办法（与 gradle `:tools:erbcc:compileCorpus` 的 taskArgs 同形）：
//!
//! ``
//! erbcc.bat compile --corpus C:\game\eraAV\ERB --out <tmp> --mode strict --require-fold \
//!   --foreign-corpus --engine-profile v24_1824 --engine-report <tmp>\engine-report.json
//! ``
//!
//! 同语料同档位 Rust 侧的命令见 `batch/build_all.py:compile_command_rust`。

use std::collections::BTreeMap;

use erbcc_rs::engine_report::{self, Capabilities, FailureRow, Row};

/// eraAV / v24_1824 的真 Kotlin 报告原文（1307 字节，`unsupported` 5 条 = 2 命令 + 3 方言）。
const ERAV_V24_GOLDEN: &str = r#"{
  "schema": 1,
  "profile": "v24_1824",
  "engine": "v24",
  "version": "1824+v24",
  "corpus": "C:\\game\\eraAV\\ERB",
  "counts": {"files": 471, "compiled": 2216, "parseFailures": 0, "unknownCommands": 0, "unknownFunctions": 0, "unsupported": 5, "nativeFunctions": 0},
  "unknownCommands": [],
  "unknownFunctions": [],
  "unsupported": [
    {"name": "PLAYBGM", "file": "", "line": -1, "category": "command", "detail": "reference/Emuera1824+v24/src1824/Emuera/GameProc/Function/FunctionIdentifier.cs（全文件零命中）"},
    {"name": "STOPBGM", "file": "", "line": -1, "category": "command", "detail": "reference/Emuera1824+v24/src1824/Emuera/GameProc/Function/FunctionIdentifier.cs（全文件零命中）"},
    {"name": "ARG_SUBSCRIPT_ONLY_CONST", "file": "", "line": -1, "category": "syntax", "detail": "reference/Emuera1824+v24/src1824/Emuera（全谱 ArgSubscriptOnlyConst 零命中）"},
    {"name": "DIMS_VARS", "file": "", "line": -1, "category": "syntax", "detail": "reference/Emuera1824+v24/src1824/Emuera/GameProc/Function/FunctionIdentifier.cs（无 UseScopedVariableInstruction 分支）"},
    {"name": "LOCALFSIZE", "file": "", "line": -1, "category": "syntax", "detail": "reference/Emuera1824+v24/src1824/Emuera（全谱 LOCALFSIZE 零命中）"}
  ],
  "nativeFunctions": []
}
"#;

#[test]
fn report_json_matches_kotlin_golden_byte_for_byte() {
    let caps = engine_report::capabilities("v24");
    let report = engine_report::Report {
        profile: "v24_1824".into(),
        engine: "v24".into(),
        version: "1824+v24".into(),
        corpus_root: r"C:\game\eraAV\ERB".into(),
        files: 471,
        compiled: 2216,
        parse_failures: 0,
        unknown_commands: Vec::new(),
        unknown_functions: Vec::new(),
        unsupported: engine_report::unsupported_rows(&[], &[], &[], caps),
        native_functions: Vec::new(),
    };
    let got = report.to_json();
    assert_eq!(
        got, ERAV_V24_GOLDEN,
        "Rust 报告与 Kotlin 基线不是逐字节相等（shape/序/缩进/换行任一处漂移都算红）"
    );
    assert_eq!(got.len(), 1307, "基线是 1307 字节");
}

/// 带语料命中的行形（旧两段 + 构造段 + 原生函数段）也要对：期望值按
/// `EngineReport.writeJson` 的规则展开（反斜杠 → 正斜杠、控制字符转义、空表 `[]`)。
#[test]
fn rows_render_with_kotlin_shape_and_path_normalisation() {
    let caps = Capabilities::default();
    let unknown_commands = vec![Row {
        name: "SETBGIMAGE".into(),
        file: "MAIN\\SUB\\A.ERB".into(),
        line: 120,
    }];
    let unknown_functions = vec![Row {
        name: "NO_SUCH_FN_XYZ".into(),
        file: String::new(),
        line: 8,
    }];
    let failures = vec![
        // 同位置已有命令缺口行 ⇒ 构造行不重复出（Kotlin 的 commandLocations 去重）。
        FailureRow {
            message: "解析失败 | SETBGIMAGE x".into(),
            file: "MAIN\\SUB\\A.ERB".into(),
            line: 120,
            line_source: "逻辑行(0基)",
        },
        FailureRow {
            message: "解析失败 | IF a ? b".into(),
            file: "MAIN\\B.ERB".into(),
            line: 9,
            line_source: "解析异常.line(0基)",
        },
    ];
    let unsupported =
        engine_report::unsupported_rows(&unknown_commands, &unknown_functions, &failures, &caps);
    assert_eq!(unsupported.len(), 3, "1 命令 + 1 函数 + 1 构造（同位置那条被去重）");
    assert_eq!(unsupported[0].category, "command");
    assert_eq!(unsupported[1].category, "function");
    assert_eq!(unsupported[2].category, "construct");
    assert_eq!(unsupported[2].file, "MAIN\\B.ERB");

    let native = engine_report::native_function_rows(&unknown_functions, &caps).unwrap();
    assert_eq!(native.len(), 1);
    // 内建表里没有 NO_SUCH_FN_XYZ ⇒ missing / registry-unregistered（单源 = tests/data/builtins.tsv）。
    assert_eq!(native[0].status, "missing");
    assert_eq!(native[0].basis, "registry-unregistered");
    assert_eq!(native[0].line, 8);

    let report = engine_report::Report {
        profile: "v24_1824".into(),
        engine: "v24".into(),
        version: "1824+v24".into(),
        corpus_root: r"C:\game\x\ERB".into(),
        files: 2,
        compiled: 1,
        parse_failures: 2,
        unknown_commands,
        unknown_functions,
        unsupported,
        native_functions: native,
    };
    let json = report.to_json();
    assert!(json.contains(r#""file": "MAIN/SUB/A.ERB""#), "路径必须写正斜杠：{json}");
    assert!(
        json.contains(
            r#""counts": {"files": 2, "compiled": 1, "parseFailures": 2, "unknownCommands": 1, "unknownFunctions": 1, "unsupported": 3, "nativeFunctions": 1}"#
        ),
        "{json}"
    );
    assert!(
        json.contains(r#""status": "missing", "basis": "registry-unregistered", "anchor": """#),
        "{json}"
    );
}

/// 函数面缺口必须按「语料自己定义过」过滤（Kotlin `CorpusCompile.kt:1268-1270` 的
/// `userDefKeys`）：eratohoreverse `FUNCTION/PROCESS/COMMON_PROCESS_CALC.ERB:914` 的
/// `@ROUND(...)` 与内建名同名，不过滤就是 4 行假缺口（实测 rust 报 4 行 / kotlin 报 0 行）。
#[test]
fn user_defined_names_are_dropped_from_function_gaps() {
    let rows = vec![
        Row { name: "ROUND".into(), file: String::new(), line: 652 },
        Row { name: "NO_SUCH_FN_XYZ".into(), file: String::new(), line: 8 },
    ];
    let user_defs: std::collections::BTreeSet<String> =
        ["ROUND".to_string(), "MAIN".to_string()].into_iter().collect();
    let kept = engine_report::drop_user_defined(rows, &user_defs);
    assert_eq!(kept.len(), 1, "只留真正的外部缺口：{kept:?}");
    assert_eq!(kept[0].name, "NO_SUCH_FN_XYZ");
    // 全空集 = 恒等（无 --engine-profile 或没定义过任何函数时不改变任何行）。
    let rows = vec![Row { name: "ROUND".into(), file: String::new(), line: 1 }];
    let kept = engine_report::drop_user_defined(rows, &std::collections::BTreeSet::new());
    assert_eq!(kept.len(), 1);
}

/// 能力面与 Kotlin 生成物逐条对拍（见模块 KDoc 第 2 条）。
#[test]
fn capability_table_matches_kotlin_generated_source() {
    let kotlin_path = std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../../core-vm/src/main/kotlin/com/eratw/port/core/compat/EngineProfileData.kt");
    let text = std::fs::read_to_string(&kotlin_path)
        .unwrap_or_else(|e| panic!("读 Kotlin 生成物 {} 失败: {e}", kotlin_path.display()));
    let expected = parse_kotlin_capabilities(&text);
    assert_eq!(expected.len(), 3, "生成物里应为 3 个引擎（snake / em_ee / v24）");

    for (engine, axes) in &expected {
        let got = engine_report::capabilities(engine);
        let cmd: Vec<(&str, &str, &str)> =
            got.commands.iter().map(|e| (e.name, e.status, e.anchor)).collect();
        assert_eq!(cmd, axes.commands, "engine {engine} 的 commands 轴与生成物不一致");
        let syn: Vec<(&str, &str, &str)> =
            got.syntax.iter().map(|e| (e.name, e.status, e.anchor)).collect();
        assert_eq!(syn, axes.syntax, "engine {engine} 的 syntaxExtensions 轴与生成物不一致");
        let var: Vec<(&str, &str, &str)> =
            got.variables.iter().map(|e| (e.name, e.status, e.anchor)).collect();
        assert_eq!(var, axes.variables, "engine {engine} 的 variableReservations 轴与生成物不一致");
        let nat: Vec<(&str, &str, &str)> =
            got.natives.iter().map(|e| (e.name, e.status, e.anchor)).collect();
        assert_eq!(nat, axes.natives, "engine {engine} 的 nativeFunctions 轴与生成物不一致");
    }
}

/// 解析 `EngineProfileData.kt` 的 `CAPABILITIES` 块（只为闸用，不进生产路径）。
///
/// 规则：`"<engine>" to EngineCapabilities(` 起引擎；`commands = / syntaxExtensions = /
/// variableReservations = / nativeFunctions =` 切轴；`"<NAME>" to CapabilityEntry(` 起条目；
/// 条目内第一行 `CapabilityStatus.<X>,` 是状态，其余带引号的片段按 `+` 拼接成 anchor 原文。
#[derive(Debug, Default)]
struct KotlinAxes {
    commands: Vec<(&'static str, &'static str, &'static str)>,
    syntax: Vec<(&'static str, &'static str, &'static str)>,
    variables: Vec<(&'static str, &'static str, &'static str)>,
    natives: Vec<(&'static str, &'static str, &'static str)>,
}

fn leak(s: &str) -> &'static str {
    Box::leak(s.to_string().into_boxed_str())
}

fn parse_kotlin_capabilities(text: &str) -> BTreeMap<String, KotlinAxes> {
    let mut out: BTreeMap<String, KotlinAxes> = BTreeMap::new();
    let mut engine: Option<String> = None;
    let mut axis = String::new();
    let mut entry: Option<(String, String, String)> = None; // (name, status, anchor)
    for raw in text.lines() {
        let line = raw.trim_end_matches('\r');
        let indent = line.len() - line.trim_start().len();
        let body = line.trim();
        if body.starts_with("val CAPABILITIES") {
            continue;
        }
        if indent == 8 && body.ends_with("to EngineCapabilities(") {
            let name = body.split('"').nth(1).unwrap_or_default().to_string();
            out.entry(name.clone()).or_default();
            engine = Some(name);
            continue;
        }
        if indent == 12
            && (body.starts_with("commands =")
                || body.starts_with("syntaxExtensions =")
                || body.starts_with("variableReservations =")
                || body.starts_with("nativeFunctions ="))
        {
            axis = body.split(' ').next().unwrap_or_default().to_string();
            continue;
        }
        if indent == 16 && body.ends_with("to CapabilityEntry(") {
            let name = body.split('"').nth(1).unwrap_or_default().to_string();
            entry = Some((name, String::new(), String::new()));
            continue;
        }
        if entry.is_some() && indent >= 20 {
            let mut cur = entry.take().unwrap();
            if cur.1.is_empty() && body.starts_with("CapabilityStatus.") {
                cur.1 = body
                    .trim_start_matches("CapabilityStatus.")
                    .trim_end_matches(',')
                    .trim()
                    .to_string();
            } else {
                for frag in body.split('"').skip(1).step_by(2) {
                    cur.2.push_str(frag);
                }
            }
            entry = Some(cur);
            continue;
        }
        if entry.is_some() && indent == 16 && body == ")," {
            let (n, s, a) = entry.take().unwrap();
            let key = engine.as_deref().expect("条目出现在引擎块之外").to_string();
            let e = out.get_mut(&key).expect("引擎块必须先于条目");
            let tuple = (leak(&n), leak(&s), leak(&a));
            match axis.as_str() {
                "commands" => e.commands.push(tuple),
                "syntaxExtensions" => e.syntax.push(tuple),
                "variableReservations" => e.variables.push(tuple),
                "nativeFunctions" => e.natives.push(tuple),
                other => panic!("未知轴: {other}"),
            }
            continue;
        }
    }
    assert!(entry.is_none(), "解析结束时还有未闭合的 CapabilityEntry");
    for axes in out.values_mut() {
        axes.commands.sort();
        axes.syntax.sort();
        axes.variables.sort();
        axes.natives.sort();
    }
    out
}
