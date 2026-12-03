//! `stmt-idx` —— `program.stmt.idx` 的**生产侧**入口（R-8 最小可验证一环）。
//!
//! 用法：
//!   stmt-idx <program.erbc> [--check <idx>] [--out <path>]
//!   stmt-idx <产物目录>      [--check <idx>] [--out <dir>]
//!
//! 目录输入时默认对账同目录的 `program.stmt.idx`（存在才比），单文件输入不带默认对账。
//! 不给 `--out` 就只算不写（纯闸模式）。`--out` 指目录时写成 `<dir>/program.stmt.idx`。
//!
//! 退出码：0 = 生成成功且（若有对账）逐字节相同；1 = 对账不同；2 = 参数/读取/解码错误。
//!
//! ## 为什么这是 R-8 里能先落地的一环
//!
//! 四件套里 `program.stmt.idx` 是**唯一完全由段 3 派生**的（`StmtOffsetSidecar.kt:24-27`：
//! 偏移是写记录区那一刻的 `entries.size`，不是从产物里反扫）。它不需要「源码 → 全局 Program」
//! 那条尚未存在的装配驱动，只需要「段 3 模型 → 记录区 + 偏移表」——后者已由
//! `ir::encode_stmt_records` 与 `ir::encode_stmt_pool` 共用同一段 `write_stmt` 循环钉住。
//! 因此本工具可以在真基线上**逐字节**验证侧车格式，而不会被前端缺口挡住。

use erbcc_rs::sidecars;
use erbcc_rs::types::{EXIT_FAIL, EXIT_OK, EXIT_USAGE};
use sha2::{Digest, Sha256};
use std::path::{Path, PathBuf};
use std::process::ExitCode;

macro_rules! say {
    ($($arg:tt)*) => {{
        use std::io::Write;
        let _ = writeln!(std::io::stdout(), $($arg)*);
    }};
}

const USAGE: &str = "usage: stmt-idx <program.erbc|dir> [--check <idx>] [--out <path|dir>]";

struct Args {
    input: PathBuf,
    check: Option<PathBuf>,
    out: Option<PathBuf>,
}

fn parse_args() -> Result<Args, String> {
    let mut argv = std::env::args().skip(1);
    let mut input: Option<PathBuf> = None;
    let mut check: Option<PathBuf> = None;
    let mut out: Option<PathBuf> = None;
    while let Some(a) = argv.next() {
        match a.as_str() {
            "--check" => {
                check = Some(PathBuf::from(
                    argv.next().ok_or("--check 后面要给路径".to_string())?,
                ));
            }
            "--out" => {
                out = Some(PathBuf::from(
                    argv.next().ok_or("--out 后面要给路径".to_string())?,
                ));
            }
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
    Ok(Args {
        input: input.ok_or(USAGE.to_string())?,
        check,
        out,
    })
}

fn main() -> ExitCode {
    let args = match parse_args() {
        Ok(v) => v,
        Err(m) => {
            eprintln!("{m}");
            return ExitCode::from(EXIT_USAGE as u8);
        }
    };
    match run(&args) {
        Ok(true) => ExitCode::from(EXIT_OK as u8),
        Ok(false) => ExitCode::from(EXIT_FAIL as u8),
        Err(e) => {
            eprintln!("{}：{e}", args.input.display());
            ExitCode::from(EXIT_USAGE as u8)
        }
    }
}

fn run(args: &Args) -> Result<bool, String> {
    let (erbc_path, default_check) = resolve_input(&args.input)?;
    let bytes = std::fs::read(&erbc_path).map_err(|e| format!("读不了容器：{e}"))?;
    let idx = sidecars::stmt_idx_from_container(&bytes)?;

    say!("容器: {}（{} 字节）", erbc_path.display(), bytes.len());
    say!("侧车: {} 字节", idx.len());
    say!(
        "stmtCount={} recordBytes={} crc=0x{:08x}",
        u32::from_le_bytes(idx[12..16].try_into().unwrap()),
        u32::from_le_bytes(idx[16..20].try_into().unwrap()),
        u32::from_le_bytes(idx[20..24].try_into().unwrap()),
    );
    say!("sha256={}", hex(Sha256::digest(&idx).as_slice()));

    let check_path = args.check.clone().or(default_check);
    let mut same = true;
    if let Some(p) = &check_path {
        let want = std::fs::read(p).map_err(|e| format!("读不了待对账的侧车 {}：{e}", p.display()))?;
        same = want == idx;
        say!(
            "对账 {}：{}（盘上 {} 字节）",
            p.display(),
            if same { "逐字节相同" } else { "不同" },
            want.len()
        );
        if !same {
            let at = want
                .iter()
                .zip(idx.iter())
                .position(|(a, b)| a != b)
                .unwrap_or_else(|| want.len().min(idx.len()));
            say!(
                "首个不同字节: {at}（盘上 {} / 生成 {}）",
                describe(&want, at),
                describe(&idx, at)
            );
        }
    }

    if let Some(out) = &args.out {
        let target = if out.is_dir() {
            out.join("program.stmt.idx")
        } else {
            out.clone()
        };
        std::fs::write(&target, &idx).map_err(|e| format!("写不了 {}：{e}", target.display()))?;
        say!("已写入: {}（{} 字节）", target.display(), idx.len());
    }
    Ok(same)
}

/// 输入 → (容器路径, 默认对账路径)。目录按产物目录口径取 `program.erbc` / `program.stmt.idx`。
fn resolve_input(input: &Path) -> Result<(PathBuf, Option<PathBuf>), String> {
    if input.is_dir() {
        let erbc = input.join("program.erbc");
        if !erbc.is_file() {
            return Err(format!("目录里没有 program.erbc：{}", input.display()));
        }
        let idx = input.join("program.stmt.idx");
        Ok((erbc, if idx.is_file() { Some(idx) } else { None }))
    } else if input.is_file() {
        Ok((input.to_path_buf(), None))
    } else {
        Err(format!("输入不存在：{}", input.display()))
    }
}

fn describe(bytes: &[u8], at: usize) -> String {
    if at >= bytes.len() {
        return "<结束>".to_string();
    }
    format!("0x{:02x}", bytes[at])
}

fn hex(bytes: &[u8]) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut out = String::with_capacity(bytes.len() * 2);
    for b in bytes {
        out.push(HEX[(b >> 4) as usize] as char);
        out.push(HEX[(b & 0x0f) as usize] as char);
    }
    out
}
