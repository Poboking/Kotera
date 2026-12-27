//! RUSTFULL-12 lane l04-flowctl 的定向用例（R-3c 控制流族）。
//!
//! 只覆盖本 lane 的两处改动：
//! 1. `ENDNOSKIP` 与 `ENDDATA` 同属 `EndBlockStmt`（`LineParser.kt:547`/`:693`），
//!    编译面走 `InstructionStmt` 兜底 `marker(s)`（`ErbProgramCompiler.kt:1393`、`:3589`），
//!    即**入语句池** tag 30；所以 family 侧不能再只认 ENDDATA。
//! 2. `CASE @"%…%"` 的 FORM 串：原版 `ReduceCaseExpressions`（`ExpressionParser.cs:331-338`）
//!    与 Kotlin `case()`（`ArgBuilders.kt:1707-1720`）都按表达式归约，`FORM_STRING` 在
//!    `reduceTerm` 里折成 `FormStringTerm`（`Parser.kt:355-357`），不该有前置闸。

use std::path::Path;

use erbcc_rs::family::{collect_with_user_methods, SBody, Unit};
use erbcc_rs::lexer::LexerConfig;
use erbcc_rs::stmt::FunctionTables;
use erbcc_rs::tables::OpcodeTable;

fn opcodes() -> OpcodeTable {
    let p = Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/data/opcodes.tsv");
    OpcodeTable::from_tsv(&std::fs::read_to_string(p).unwrap()).unwrap()
}

fn collect_one(tag: &str, src: &str) -> Unit {
    collect_files(tag, &[("ANOTHER_TALK.ERB", src)])
}

/// 多文件语料（ERB 调用点 + ERH 全局声明）。
fn collect_files(tag: &str, files: &[(&str, &str)]) -> Unit {
    static SEQ: std::sync::atomic::AtomicUsize = std::sync::atomic::AtomicUsize::new(0);
    let seq = SEQ.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
    let dir = std::env::temp_dir().join(format!(
        "kotera_rs_l04_{tag}_{}_{seq}",
        std::process::id()
    ));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).unwrap();
    for (name, text) in files {
        std::fs::write(dir.join(name), text).unwrap();
    }
    let fts = FunctionTables::from_tsv(
        &std::fs::read_to_string(
            Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/data/funcodes.tsv"),
        )
        .unwrap(),
    )
    .unwrap();
    let ops = opcodes();
    let mut tries = 0;
    let units = loop {
        match collect_with_user_methods(&dir, &fts, &ops, &LexerConfig::default(), true, true) {
            Ok(u) => break u,
            Err(e) if tries < 5 && e.contains("os error 5") => {
                tries += 1;
                std::thread::sleep(std::time::Duration::from_millis(20));
            }
            Err(e) => panic!("collect 失败: {e}"),
        }
    };
    let _ = std::fs::remove_dir_all(&dir);
    units.into_iter().next().unwrap()
}

/// `ENDNOSKIP` 必须和 `ENDDATA` 一样入语句池（tag 30），不能落 unsupported。
#[test]
fn endnoskip_is_end_block_statement() {
    let src = "@F\nNOSKIP\nPRINTL 1\nENDNOSKIP\n";
    let u = collect_one("endnoskip", src);
    assert_eq!(u.unsupported, 0, "ENDNOSKIP 不应计入缺口: {:?}", u.classes);
    assert!(
        u.stmts
            .iter()
            .any(|s| matches!(&s.body, Some(SBody::EndBlock { code }) if code == "ENDNOSKIP")),
        "ENDNOSKIP 应为 SBody::EndBlock{{code: ENDNOSKIP}}，实际: {:?}",
        u.stmts.iter().map(|s| s.raw.as_str()).collect::<Vec<_>>()
    );
}

/// `CASE @"%…%"`（FORM 串分支）必须能构造 CaseExpr，不得落 unsupported。
#[test]
fn case_form_string_is_supported() {
    // 子词用 STR 内建 `CALLNAME:MASTER`包一层 `%…%`：FORM 串 → STR 分支项。
    let src = "@F\nSELECTCASE MASTER\nCASE @\"%CALLNAME:MASTER%\"\nPRINTL 1\nCASEELSE\nPRINTL 2\nENDSELECT\n";
    let u = collect_one("case_form", src);
    assert_eq!(u.unsupported, 0, "CASE FORM 串不应计入缺口: {:?}", u.classes);
    assert!(
        u.stmts
            .iter()
            .any(|s| matches!(&s.body, Some(SBody::Case { .. }))),
        "应有一条 SBody::Case，实际: {:?}",
        u.stmts.iter().map(|s| s.raw.as_str()).collect::<Vec<_>>()
    );
}

/// FORM 串里的用户函数子词（`%金額表示(99999)%` 形态）走语料级符号表补名后仍要成功。
#[test]
fn case_form_string_with_user_function_subword() {
    let src = "@F\nSELECTCASE MASTER\nCASE @\"%金額表示(99999)%\"\nPRINTL 1\nENDSELECT\n\n@金額表示(n)\n#FUNCTIONS\nRETURNF \"x\"\n";
    let u = collect_one("case_form_func", src);
    assert_eq!(u.unsupported, 0, "CASE FORM 用户函数子词不应计入缺口: {:?}", u.classes);
    assert!(u.stmts.iter().any(|s| matches!(&s.body, Some(SBody::Case { .. }))));
}

/// `#DIM GLOBAL SAVEDATA X, a, b, c` 的修饰词 `GLOBAL` 必须被吃掉，名字取其后 token。
///
/// 漏掉时 `GLOBAL` 被当成变量名、真名永不入表 ⇒ 引用点折 1 维 INT ⇒
/// 「变量 X 的下标过多」。锚：C# `UserDefinedVariableData.cs:171-198`（GLOBAL 分支
/// `continue`）、`:145-169`（STATIC）、`:119-143`（DYNAMIC）、`:111-117`（REF），
/// 修饰词表同 `CorpusScan.kt:63`。语料：`fromEN/ModularCharacterUpdate.ERH:9`
/// 的 `#DIM GLOBAL SAVEDATA nCharaUpdate, 300, 5, 20` + `nCharaUpdate:60:X:N` 三下标。
#[test]
fn global_savedata_dim3_is_three_dimensional() {
    let u = collect_files(
        "global_dim3",
        &[
            ("ANON.ERH", "#DIM GLOBAL SAVEDATA nCharaUpdate, 300, 5, 20\n"),
            (
                "ANOTHER_TALK.ERB",
                "@F\nSELECTCASE nCharaUpdate:1:2:3\nCASE 0\nPRINTL 1\nENDSELECT\n",
            ),
        ],
    );
    assert_eq!(
        u.unsupported, 0,
        "GLOBAL SAVEDATA 三维变量的三下标引用不应判「下标过多」: {:?}",
        u.classes
    );
}

/// `#DIMS GLOBAL SAVEDATA X, 20` 必须登记为 **STR**，否则 `X:LOCAL == ""` 报类型不符。
///
/// 语料：`DLC/实用设置补丁/实用设置.ERH:31` + `KOJO_Preset.ERB:126/137/191`。
#[test]
fn global_dims_str_modifier_is_recognized() {
    let u = collect_files(
        "global_str",
        &[
            ("ANON.ERH", "#DIMS GLOBAL SAVEDATA KOJO_PRESET_NAME, 20\n"),
            (
                "ANOTHER_TALK.ERB",
                "@F\nIF KOJO_PRESET_NAME:LOCAL == \"\"\nPRINTL 1\nENDIF\n",
            ),
        ],
    );
    assert_eq!(
        u.unsupported, 0,
        "GLOBAL 字符串变量的 == 串比较不应判「数值型 == 字符串型」: {:?}",
        u.classes
    );
}

/// `#DIM GLOBAL SAVEDATA X, A, 20` 二维整数（`实用设置.ERH:30` 的 `KOJO_PRESET`）：
/// `X:LOCAL:idx` 合法。
#[test]
fn global_savedata_dim2_is_two_dimensional() {
    let u = collect_files(
        "global_dim2",
        &[
            ("ANON.ERH", "#DIM GLOBAL SAVEDATA KOJO_PRESET, 人物数量上限, 20\n"),
            (
                "ANOTHER_TALK.ERB",
                "@F\nIF KOJO_PRESET:LOCAL:预设序号 == 0\nPRINTL 1\nENDIF\n",
            ),
        ],
    );
    assert_eq!(
        u.unsupported, 0,
        "GLOBAL SAVEDATA 二维变量的两下标引用不应判「下标过多」: {:?}",
        u.classes
    );
}

/// REF 形参的维数按「顶层逗号数」算，而非「非空尺寸段数」。
///
/// 锚：C# `UserDefinedVariableData.cs:300-343` 的 REF 分支对**每个顶层逗号**先
/// `list.Add(0)`（`:309-311`），尺寸表达式只许取 0（`:329-335` CanNotSizedRef），
/// 循环后 `:437` 取 `list.Count` ⇒ 维度 = max(1, 顶层逗号数)；Kotlin 同口径
/// `CorpusScan.kt:238-240`（REF 走 `(segs.size - 1).coerceIn(1, 3)`）。
/// 语料：`ERB/コマンド関連/集合.ERB:121` / `:186` 的 `#DIM REF 集合,,` + `集合:LOCAL:2`。
#[test]
fn ref_param_two_commas_is_two_dimensional() {
    let src = "@F(人数,集合)\n#DIM REF 集合,,\n#DIM 人数\nIF 集合:LOCAL:2 > 0\nPRINTL 1\nENDIF\n";
    let u = collect_one("ref_dim2", src);
    assert_eq!(
        u.unsupported, 0,
        "REF 二维形参的 集合:idx:idx 不应判「下标过多」: {:?}",
        u.classes
    );
}

/// REF 三逗号 = 3 维：`#DIM REF X,,,` 的第三个下标合法（上限即 3，见 `Parser.kt:597`）。
#[test]
fn ref_param_three_commas_is_three_dimensional() {
    let src = "@F(集合)\n#DIM REF 集合,,,\nIF 集合:0:1:2 == 0\nPRINTL 1\nENDIF\n";
    let u = collect_one("ref_dim3", src);
    assert_eq!(u.unsupported, 0, "REF 三维形参的 集合:i:j:k 不应判「下标过多」: {:?}", u.classes);
}
