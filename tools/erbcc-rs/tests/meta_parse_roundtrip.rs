//! PERF-02（Lane B）parse 侧定向闸。
//!
//! ① 构造含中文 / 引号转义 / `\u` 转义 / 空 labelset 的小模型，`encode → parse_text`
//!    **逐字段**相等（`meta_gen_parity` 的真产物闸比的是字节，这里补模型级逐字段）；
//! ② 手写真实格式文本，覆盖 parse 侧的错误分支：labelset 键重复、function index 重复、
//!    label 名重复、未知转义、`\u` 截尾、未闭合引号、datasec 原子形状闸。
//!
//! 注意 fixture 的构造约定：`encode` 按 UTF-16 码元序排序 labelset/label，为了让
//! `parse_text` 的产物与原模型逐字段相等，fixture 直接按该序构造（`带` U+5E26 <
//! `空` U+7A7A；`START…` 的 `S` U+0053 < 😀 首码元 U+D83D）。

use erbcc_rs::meta_gen::{self, BootMetaModel, FuncRow, Tok};

/// header（format-version/engine/program-sha256）+ mid（自 `labels` 至 `functions`
/// 的完整中段）+ 尾段骨架（段序照 `BootMetaCodec.encode`）。
fn skeleton(mid: &str) -> String {
    format!(
        "format-version 3\nengine \"erbcc-test\"\nprogram-sha256 -\n\
         {mid}\
         global-dims 0\nprivate-dims 0\n\
         dim-config 0\nmacros 0\nconstants 0\nstr-constants 0\nload-warnings 0\nend\n"
    )
}

/// 全零中段：labels/files/data-sections/functions 四段各 0 条。
fn mid_zero() -> &'static str {
    "labels 0\nfiles 0\ndata-sections 0\nfunctions 0\n"
}

fn fixture_model() -> BootMetaModel {
    let mut m = BootMetaModel::default();
    m.engine = "erbcc roundtrip 中文\nte\tst".to_string();
    m.program_sha256 = Some("dead\u{7f}beef".to_string());
    // 空 labelset + 多键 labelset；键含中文与引号（quote 方言逐字节往返）
    m.labels.push(("带\"引号\"键".to_string(), Vec::new()));
    m.labels.push((
        "空函数集中文".to_string(),
        vec![
            ("START\\BEGIN".to_string(), 0),
            ("\u{1f600}emoji".to_string(), 42),
        ],
    ));
    m.files.push(("中文目录/文件.ERB".to_string(), "中文目录/文件.ERB".to_string()));
    m.data_sections.push((7, "(\"t\" \"x\") \"字\"".to_string()));
    m.functions.push(FuncRow {
        index: 0,
        def_index: 3,
        key: "函数@键".to_string(),
        name: "名字".to_string(),
        tail: vec![Tok::B("1.5".to_string()), Tok::Q("尾\n参数".to_string())],
        position: "(0,0)".to_string(),
    });
    m.global_dims.push(("全局.ERB".to_string(), 12, "A, B".to_string()));
    m.private_dims.push("(\"私\" 1 2)".to_string());
    m.dim_config = 3;
    m.macros.push(("宏".to_string(), "值".to_string()));
    m.constants.push(("常量".to_string(), -5));
    m.str_constants.push(("串".to_string(), "内\"文".to_string()));
    m.warnings = Some(vec![("警告.ERB".to_string(), 9, "消\\息".to_string())]);
    m.param_defaults.push(("参".to_string(), "( \"默\" )".to_string()));
    m.method_types.push(("方".to_string(), "VOID".to_string()));
    m
}

#[test]
fn generate_parse_roundtrip_field_by_field() {
    let m = fixture_model();
    let text = meta_gen::encode(&m);
    let p = meta_gen::parse_text(&text).expect("自己产出的侧车必须能载回");
    assert_eq!(p.format_version, m.format_version);
    assert_eq!(p.engine, m.engine, "engine（含中文/\\n/\\t 转义）");
    assert_eq!(p.program_sha256, m.program_sha256, "program-sha256（含 \\u007f）");
    assert_eq!(p.labels, m.labels, "labelset（空表 + 中文键 + 转义名）");
    assert_eq!(p.files, m.files);
    assert_eq!(p.data_sections, m.data_sections);
    assert_eq!(p.functions, m.functions, "function（key/name/tail/position）");
    assert_eq!(p.global_dims, m.global_dims);
    assert_eq!(p.private_dims, m.private_dims);
    assert_eq!(p.dim_config, m.dim_config);
    assert_eq!(p.macros, m.macros);
    assert_eq!(p.constants, m.constants);
    assert_eq!(p.str_constants, m.str_constants);
    assert_eq!(p.warnings, m.warnings);
    assert_eq!(p.param_defaults, m.param_defaults);
    assert_eq!(p.method_types, m.method_types);
    assert_eq!(p.tail_after_end, m.tail_after_end);
}

#[test]
fn roundtrip_twice_is_stable() {
    let m = fixture_model();
    let text = meta_gen::encode(&m);
    let p = meta_gen::parse_text(&text).unwrap();
    let text2 = meta_gen::encode(&p);
    assert_eq!(text, text2, "parse → encode 必须逐字节稳定");
    let p2 = meta_gen::parse_text(&text2).unwrap();
    assert_eq!(p, p2);
}

#[test]
fn empty_labelset_section_parses() {
    let text = skeleton("labels 1\nlabelset \"空\" 0\nfiles 0\ndata-sections 0\nfunctions 0\n");
    let m = meta_gen::parse_text(&text).expect("空 labelset（计数 0）必须合法");
    assert_eq!(m.labels, vec![("空".to_string(), Vec::new())]);
}

#[test]
fn parse_rejects_duplicate_labelset_keys() {
    let text = skeleton("labels 2\nlabelset \"a\" 0\nlabelset \"a\" 0\nfiles 0\ndata-sections 0\nfunctions 0\n");
    let err = meta_gen::parse_text(&text).unwrap_err();
    assert!(err.contains("labelset 键重复"), "实错: {err}");
}

#[test]
fn parse_rejects_duplicate_function_indexes() {
    // function 行至少 7 词元（头 + index + defIndex + key + name + 1 tail + position）
    let body = "labels 0\nfiles 0\ndata-sections 0\nfunctions 2\n\
                function 0 3 \"k\" \"n\" 1 \"(0,0)\"\n\
                function 0 4 \"k\" \"n\" 1 \"(0,1)\"\n";
    let text = skeleton(body);
    let err = meta_gen::parse_text(&text).unwrap_err();
    assert!(err.contains("function index 重复"), "实错: {err}");
}

#[test]
fn parse_rejects_duplicate_label_names() {
    let body = "labels 1\n\
                labelset \"a\" 2\n\
                label \"L\" 0\n\
                label \"L\" 1\n\
                files 0\ndata-sections 0\nfunctions 0\n";
    let text = skeleton(body);
    let err = meta_gen::parse_text(&text).unwrap_err();
    assert!(err.contains("label 重复"), "实错: {err}");
}

#[test]
fn parse_rejects_unknown_escape_in_quoted_value() {
    let text = "format-version 3\nengine \"bad\\q转义\"\n".to_string()
        + &skeleton("");
    let err = meta_gen::parse_text(&text).unwrap_err();
    assert!(err.contains("未知转义"), "实错: {err}");
}

#[test]
fn parse_rejects_truncated_unicode_escape() {
    let text = "format-version 3\nengine \"截尾\\u00\"\n".to_string() + &skeleton("");
    let err = meta_gen::parse_text(&text).unwrap_err();
    assert!(err.contains("截尾") || err.contains("十六进制"), "实错: {err}");
}

#[test]
fn parse_rejects_unclosed_quote() {
    let text = "format-version 3\nengine \"未闭合\n".to_string() + &skeleton("");
    let err = meta_gen::parse_text(&text).unwrap_err();
    assert!(err.contains("未闭合"), "实错: {err}");
}

#[test]
fn parse_rejects_quote_inside_bare_token() {
    let text = "format-version 3\nengine \"ok\"\nprogram-sha256 x\"y\n".to_string()
        + &skeleton("");
    let err = meta_gen::parse_text(&text).unwrap_err();
    assert!(err.contains("引号") || err.contains("裸词元"), "实错: {err}");
}

#[test]
fn parse_rejects_bad_datasec_atom_escape() {
    // 形状闸只查引号串内部的转义（引号外的 \ 是原子原文的一部分，不算非法）
    let body = "labels 0\nfiles 0\ndata-sections 1\ndatasec 0 (\"t\" \"\\q\")\nfunctions 0\n";
    let text = skeleton(body);
    let err = meta_gen::parse_text(&text).unwrap_err();
    assert!(err.contains("未知转义") || err.contains("转义"), "实错: {err}");
}

#[test]
fn parse_rejects_count_lies_mid_section() {
    // 声称 3 个 labelset 只给 1 个：由后续行序闸当场报红
    let text = skeleton("labels 3\nlabelset \"a\" 0\nfiles 0\ndata-sections 0\nfunctions 0\n");
    let err = meta_gen::parse_text(&text).unwrap_err();
    assert!(err.contains("labelset"), "实错: {err}");
}
