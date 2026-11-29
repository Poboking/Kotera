//! `arg-dump` —— 参数构建层的 Rust 侧（P2-2b / B1 批，CONTRACT-RUSTFULL §6.13）。
//!
//! 与 Kotlin `erbcc dump-args` 逐字节可比。量的是「参数条数 / 类型闸 / 单值形态 /
//! 常量身份（`isConst`/`constStr`/`constInt`）」，错误面只比分类（`F`），不落错误文案。
use std::fs;
use std::io::Write;
use std::path::{Path, PathBuf};

use erbcc_rs::args::{self, ArgBuild};
use erbcc_rs::config;
use erbcc_rs::expr::LooseTables;
use erbcc_rs::lexer::{LexerConfig, LineKind, TokKind};
use erbcc_rs::logical::{read_all_lines, LogicalLineReader};
use erbcc_rs::stmt::{FunctionTables, StmtParser};

pub fn run(argv: &[String]) -> i32 {
    let mut root: Option<PathBuf> = None;
    let mut out: Option<PathBuf> = None;
    let mut limit: Option<usize> = None;
    let mut substr: Option<String> = None;
    let mut tables_path: Option<PathBuf> = None;
    let mut i = 0;
    while i < argv.len() {
        match argv[i].as_str() {
            "--out" => {
                out = argv.get(i + 1).map(PathBuf::from);
                i += 2;
            }
            "--limit" => {
                limit = argv.get(i + 1).and_then(|v| v.parse::<usize>().ok());
                i += 2;
            }
            "--substr" => {
                substr = argv.get(i + 1).cloned();
                i += 2;
            }
            "--funcodes" => {
                tables_path = argv.get(i + 1).map(PathBuf::from);
                i += 2;
            }
            "--help" | "-h" => {
                println!("usage: arg-dump <语料根> [--limit N] [--substr 过滤] [--out <tsv>] [--funcodes <tsv>] [--emuera-config <file> | --game-root <dir>]");
                return 0;
            }
            "--emuera-config" | "--game-root" => {
                i += 2;
            }
            a if a.starts_with("--") => {
                eprintln!("错误: arg-dump 不认识的参数: {a}");
                return 2;
            }
            a => {
                root = Some(PathBuf::from(a));
                i += 1;
            }
        }
    }
    let Some(root) = root else {
        eprintln!("错误: arg-dump 需要一个语料目录");
        return 2;
    };
    let tables_path = tables_path.unwrap_or_else(|| {
        PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("tests/data/funcodes.tsv")
    });
    let tables_text = match fs::read_to_string(&tables_path) {
        Ok(t) => t,
        Err(e) => {
            eprintln!("错误: 读 {} 失败: {e}", tables_path.display());
            return 2;
        }
    };
    let tables = match FunctionTables::from_tsv(&tables_text) {
        Ok(t) => t,
        Err(e) => {
            eprintln!("错误: {e}");
            return 2;
        }
    };
    let loose = LooseTables::from_tables(&tables);
    let (cfg, _cfg_note) = config::lexer_config_from_cli(&argv);
    let stmt_parser = StmtParser::new(&tables)
        .with_scoped_variables(false)
        .with_lexer_config(cfg.clone());

    let mut files: Vec<PathBuf> = Vec::new();
    collect(&root, substr.as_deref(), &mut files);
    files.sort_by_key(|p| rel_of(&root, p));
    if let Some(n) = limit {
        files.truncate(n);
    }

    let mut text = String::with_capacity(1 << 20);
    text.push_str("#format erbcc-dump-args 1\n");
    text.push_str("#parser loose args=B1\n");
    let (mut t_ok, mut t_fail, mut t_skip) = (0usize, 0usize, 0usize);
    let mut reasons: std::collections::BTreeMap<&'static str, usize> = std::collections::BTreeMap::new();
    for f in &files {
        match dump_file(&stmt_parser, &tables, &loose, f, &cfg) {
            Ok((lines, ok, fail, skip, body)) => {
                t_ok += ok;
                t_fail += fail;
                t_skip += skip;
                text.push_str(&format!("file {} {} {} {} {}\n", rel_of(&root, f), lines, ok, fail, skip));
                text.push_str(&body);
                for k in body.lines() {
                    if let Some(r) = k.strip_prefix("K ") {
                        if let Some(reason) = r.rsplit(' ').next() {
                            *reasons.entry(statics(reason)).or_insert(0) += 1;
                        }
                    }
                }
            }
            Err(e) => {
                text.push_str(&format!("file {} 0 0 1 0\nE 0 0 \"{}\"\n", rel_of(&root, f), e));
            }
        }
    }

    match out {
        None => {
            let stdout = std::io::stdout();
            let mut lock = stdout.lock();
            let _ = lock.write_all(text.as_bytes());
        }
        Some(p) => {
            if let Some(parent) = p.parent() {
                let _ = fs::create_dir_all(parent);
            }
            if let Err(e) = fs::write(&p, text.as_bytes()) {
                eprintln!("错误: 写 {} 失败: {e}", p.display());
                return 2;
            }
            let reason_text: Vec<String> = reasons
                .iter()
                .map(|(k, v)| format!("{k}={v}"))
                .collect();
            eprintln!(
                "已导出 {} 个文件 / 成功 {} / 失败 {} / 跳过 {} [{}] → {}",
                files.len(),
                t_ok,
                t_fail,
                t_skip,
                reason_text.join(", "),
                p.display()
            );
        }
    }
    0
}

fn collect(dir: &Path, substr: Option<&str>, out: &mut Vec<PathBuf>) {
    let Ok(entries) = fs::read_dir(dir) else {
        return;
    };
    for entry in entries.flatten() {
        let path = entry.path();
        let Ok(ft) = entry.file_type() else { continue };
        if ft.is_dir() {
            collect(&path, substr, out);
            continue;
        }
        if !ft.is_file() {
            continue;
        }
        let ext_ok = path
            .extension()
            .and_then(|e| e.to_str())
            .map(|e| e.eq_ignore_ascii_case("erb") || e.eq_ignore_ascii_case("erh"))
            .unwrap_or(false);
        if !ext_ok {
            continue;
        }
        if let Some(s) = substr {
            if !path.to_string_lossy().replace('\\', "/").contains(s) {
                continue;
            }
        }
        out.push(path);
    }
}

fn rel_of(root: &Path, p: &Path) -> String {
    p.strip_prefix(root).unwrap_or(p).to_string_lossy().replace('\\', "/")
}

fn dump_file(
    stmt_parser: &StmtParser<'_>,
    tables: &FunctionTables,
    loose: &LooseTables,
    path: &Path,
    cfg: &LexerConfig,
) -> Result<(usize, usize, usize, usize, String), String> {
    let _ = TokKind::Form;
    let bytes = fs::read(path).map_err(|e| format!("IOException: {e}"))?;
    let lines = read_all_lines(&bytes);
    let mut reader = LogicalLineReader::with_config(lines, "file", cfg.clone(), Vec::new());
    let (mut total, mut ok, mut fail, mut skip) = (0usize, 0usize, 0usize, 0usize);
    let mut body = String::new();
    loop {
        let line = match reader.read_logical_line() {
            Ok(Some(l)) => l,
            Ok(None) => break,
            Err(e) => return Err(e.to_string()),
        };
        total += 1;
        if line.kind != LineKind::Code {
            continue;
        }
        let rec = match stmt_parser.parse_code_line(&line.content, line.line_no) {
            Ok(r) => r,
            Err(_) => {
                skip += 1;
                body.push_str(&format!("K {} DISPATCH_ERR\n", line.line_no));
                continue;
            }
        };
        let Some(arg_type) = args::arg_type_of(tables, &rec.code) else {
            skip += 1;
            body.push_str(&format!("K {} UNPORTED_TYPE\n", line.line_no));
            continue;
        };
        // 先按「类型是否移植」分类：FORM 串族（PRINTFORM 等）当前整类未移植，
        // 与 Kotlin 侧 `argType !in B1_TYPES` 的判定同口径，避免两侧 skip 原因对不上。
        // FORM 串族里只剩 `FORM_STR_ANY` 未移植（`PRINTFORM` 已走 `args::form_str`）。
        if args::is_form_type(&arg_type) {
            skip += 1;
            body.push_str(&format!("K {} UNPORTED_TYPE\n", line.line_no));
            continue;
        }
        if !args::in_b1(&arg_type) && !args::in_b2(&arg_type, &rec.code) {
            skip += 1;
            body.push_str(&format!("K {} UNPORTED_TYPE\n", line.line_no));
            continue;
        }
        // `METHOD` 的语料名在 `extra` 的 `label=<源语句名>`（`stmt.rs:456`，`MethodStmt`）：
        // 参数层要的是**源语句名**（Kotlin `ctx.statementName`）而不是规范码 `METHOD`，
        // 否则 `FuncCall` 的名字与返回类型都会对不上（B7c 实测首差 `CMETHOD/I()` vs `CGETMILLISECOND/I()`）。
        let code_name: &str = if arg_type == "METHOD" {
            rec.extra.strip_prefix("label=").unwrap_or(&rec.code)
        } else {
            &rec.code
        };
        // Kotlin `DumpArgs.kt:345-366`：**原文直取**的类型（`STR`/`KEYWORD`/`SP_PRINTV`/
        // FORM 族/`SP_HTML_PRINT`）自带私用词法，不能被普通 EoL 词法预探掉；其余类型只要
        // 参数原文含 FORM_STRING token 就整行记 `FORM_ARG`（在 build 之前探）。
        if !is_raw_text_type(&arg_type, code_name) {
            match args::has_form_token(&rec.arg_text, line.line_no, cfg) {
                Ok(true) => {
                    skip += 1;
                    body.push_str(&format!("K {} FORM_ARG\n", line.line_no));
                    continue;
                }
                // 预探词法本身报错 ⇒ 与 Kotlin `DumpArgs.kt:354-359` 同判：整行失败。
                Err(_) => {
                    fail += 1;
                    body.push_str(&format!("F {}\n", line.line_no));
                    continue;
                }
                Ok(false) => {}
            }
        }
        // 赋值族（`SP_SET`）另有左值面：`StmtRecord.dest_text` + `extra` 的 `op=`
        // 就是生产侧两段式的 `destTokens` / `assignOp`（`LineParser.kt:346-394`）。
        let assign = rec
            .extra
            .strip_prefix("op=")
            .map(|op| args::AssignInfo { dest_text: &rec.dest_text, op });
        match args::build_stmt_with(code_name, &arg_type, &rec.arg_text, assign.as_ref(), line.line_no, loose, cfg) {
            ArgBuild::Ok(a) => {
                ok += 1;
                body.push_str(&args::describe_line(line.line_no, &a));
            }
            ArgBuild::Fail => {
                fail += 1;
                body.push_str(&format!("F {}\n", line.line_no));
            }
            ArgBuild::Skip => {
                skip += 1;
                body.push_str(&format!("K {} FORM_ARG\n", line.line_no));
            }
        }
    }
    reader.file_end();
    Ok((total, ok, fail, skip, body))
}

/// `RAW_TEXT_TYPES`（`DumpArgs.kt:181-191`）：参数原文直取、自带私用词法的类型 ——
/// 驱动层不能用普通 EoL 词法预探它们（`CUSTOMDRAWLINE =` 这类原文本身不是合法表达式）。
///
/// `PRINT` 族的实参形态编在语句名后缀里（`PrintSpec.kt:44-125`）：驱动层判的是
/// **解析后的** `argType`（`DumpArgs.kt:312-322`），故 `FORM_STR_NULLABLE`（PRINTFORM…）
/// 与 `SP_PRINTV` 同样属原文直取，不能按裸 `PRINT` 去预探。
fn is_raw_text_type(arg_type: &str, code_name: &str) -> bool {
    let effective = if arg_type == "PRINT" {
        match args::print_kind(code_name) {
            Some(args::PrintKind::FormStrNullable) => "FORM_STR_NULLABLE",
            Some(args::PrintKind::PrintV) => "SP_PRINTV",
            Some(args::PrintKind::StrNullable) => "STR_NULLABLE",
            _ => arg_type,
        }
    } else {
        arg_type
    };
    matches!(
        effective,
        "STR"
            | "STR_NULLABLE"
            | "KEYWORD"
            | "SP_PRINTV"
            | "FORM_STR"
            | "FORM_STR_NULLABLE"
            | "SP_HTML_PRINT"
    )
}

/// `K` 行的原因只有四个取值，映射回 `'static` 只为在汇总表里省一次分配。
fn statics(reason: &str) -> &'static str {
    match reason {
        "DISPATCH_ERR" => "DISPATCH_ERR",
        "UNPORTED_TYPE" => "UNPORTED_TYPE",
        "REPEAT_B4" => "REPEAT_B4",
        "FORM_ARG" => "FORM_ARG",
        _ => "OTHER",
    }
}

fn main() {
    let argv: Vec<String> = std::env::args().skip(1).collect();
    std::process::exit(run(&argv));
}
