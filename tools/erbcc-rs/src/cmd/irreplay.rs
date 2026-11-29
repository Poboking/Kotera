//! `ir-replay` —— 把产物解成**类型化模型**（`ir::Program`）再编码回去，要求逐字节相同
//! （CONTRACT-RUSTFULL §6.34 P2-4a 的验收闸）。
//!
//! 与 `rewrite` 的区别：`rewrite` 逐字段读、逐字段写但从不落地结构；本工具**真的落成模型**
//! （串池 / 常量池 / 函数表含标签 / 指令流 / 行表 / 调用点实参表 / 形参名表七段类型化），
//! 再从模型重编码。段 2 表达式池与段 3 语句池均已类型化（同日两路都要逐字节相同），
//! 由 `rewrite` 的逐标签路径守着 —— 本工具打印这两段的处理方式，不把它们算进「建模」。
//!
//! 用法：
//!   ir-replay <program.erbc> [--out <path>]
//!   ir-replay <产物目录>     [--out <目录>]
//!
//! 不给 `--out` 只算不写。退出码：0 = 逐字节相同；1 = 有差异；2 = 参数/读取/解析错误。

use erbcc_rs::container;
use erbcc_rs::ir;
use erbcc_rs::types::{EXIT_FAIL, EXIT_OK, EXIT_USAGE};
use std::path::{Path, PathBuf};
use std::process::ExitCode;

macro_rules! say {
    ($($arg:tt)*) => {{
        use std::io::Write;
        let _ = writeln!(std::io::stdout(), $($arg)*);
    }};
}

const USAGE: &str = "usage: ir-replay <program.erbc|dir> [--out <path|dir>]";

fn args() -> Result<(PathBuf, Option<PathBuf>), String> {
    let mut argv = std::env::args().skip(1);
    let mut input: Option<PathBuf> = None;
    let mut out: Option<PathBuf> = None;
    while let Some(a) = argv.next() {
        match a.as_str() {
            "--out" => out = Some(PathBuf::from(argv.next().ok_or("--out 后面要给路径")?)),
            "-h" | "--help" => return Err(USAGE.to_string()),
            other if other.starts_with("--") => return Err(format!("未知参数 {other}")),
            other => {
                if input.is_some() {
                    return Err("只接受一个输入".to_string());
                }
                input = Some(PathBuf::from(other));
            }
        }
    }
    Ok((input.ok_or(USAGE.to_string())?, out))
}

fn main() -> ExitCode {
    let (input, out) = match args() {
        Ok(v) => v,
        Err(m) => {
            eprintln!("{m}");
            return ExitCode::from(EXIT_USAGE as u8);
        }
    };
    let erbc = if input.is_dir() {
        input.join("program.erbc")
    } else {
        input.clone()
    };
    match run(&erbc, out.as_deref()) {
        Ok(true) => ExitCode::from(EXIT_OK as u8),
        Ok(false) => ExitCode::from(EXIT_FAIL as u8),
        Err(e) => {
            eprintln!("{}：{e}", erbc.display());
            ExitCode::from(EXIT_USAGE as u8)
        }
    }
}

fn run(erbc: &Path, out: Option<&Path>) -> Result<bool, String> {
    let bytes = std::fs::read(erbc).map_err(|e| format!("读不了：{e}"))?;
    let program = ir::decode(&bytes)?;
    say!(
        "version={} 串 {} / 常量 {} / 函数 {} / 指令 {} / 行 {}{} / 调用点 {}",
        program.version,
        program.strings.len(),
        program.constants.len(),
        program.functions.len(),
        program.instruction_count(),
        program.lines.as_ref().map(|l| l.len()).unwrap_or(0),
        if program.lines.is_some() { "" } else { "（缺段）" },
        program.call_args.len()
    );
    say!(
        "段 2 表达式池={}（节点 / 根）/ 段 3 语句池={}",
        program
            .exprs
            .as_ref()
            .map(|p| format!("{} 节点 / {} 根", p.nodes.len(), p.roots.len()))
            .unwrap_or_else(|| "缺段".to_string()),
        program
            .stmts
            .as_ref()
            .map(|p| format!(
                "{} 语句 / {} 节点 / {} 池串",
                p.stmts.len(),
                p.nodes.len(),
                p.strings.len()
            ))
            .unwrap_or_else(|| "缺段".to_string()),
    );
    let out_bytes = program.encode()?;
    let same = out_bytes == bytes;
    if same {
        say!("整份逐字节相同（{} 字节）", bytes.len());
    } else {
        let off = out_bytes
            .iter()
            .zip(bytes.iter())
            .position(|(a, b)| a != b)
            .unwrap_or_else(|| bytes.len().min(out_bytes.len()));
        say!(
            "整份不同：原 {} B / 重建 {} B，首个不同偏移 {off}（{}）",
            bytes.len(),
            out_bytes.len(),
            describe(&bytes, off)
        );
    }
    // 构建器重放闸：模型重放进 `CodeBuilder` 再编码，也必须逐字节相同。
    let replayed = ir::replay(&program)?;
    let replay_bytes = replayed.encode()?;
    let via_builder_same = replay_bytes == bytes;
    say!(
        "构建器重放：{}（{} 字节；函数 {} / 指令 {} / 调用点 {}）",
        if via_builder_same { "逐字节相同" } else { "不同" },
        replay_bytes.len(),
        replayed.functions.len(),
        replayed.instruction_count(),
        replayed.call_args.len()
    );
    if let Some(p) = out {
        if p.is_dir() {
            std::fs::create_dir_all(p).map_err(|e| format!("建不了 {}：{e}", p.display()))?;
            let f = erbc.file_name().ok_or("输入没有文件名")?;
            let target = p.join(f);
            std::fs::write(&target, &out_bytes)
                .map_err(|e| format!("写不了 {}：{e}", target.display()))?;
        } else {
            std::fs::write(p, &out_bytes).map_err(|e| format!("写不了 {}：{e}", p.display()))?;
        }
    }
    Ok(same && via_builder_same)
}

fn describe(bytes: &[u8], off: usize) -> String {
    let Ok(h) = container::parse(bytes) else {
        return "容器头已不可解析".to_string();
    };
    let ends = container::section_ends(&h, bytes.len());
    for (id, o) in h.offsets.iter().enumerate() {
        let Some(start) = o else { continue };
        let start = *start as usize;
        let end = ends.get(id).copied().unwrap_or(bytes.len());
        if off >= start && off < end {
            return format!("段 {}（{}）内 +{}", id, container::section_name(id), off - start);
        }
    }
    "段表之外（文件长度差异）".to_string()
}
