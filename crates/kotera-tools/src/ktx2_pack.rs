//! 产品素材离线打包：扫描游戏根图片 → KTX2 侧车（镜像目录布局）+ manifest.tsv。
//!
//! 用法（在 `kotera-android/crates` 下）：
//! ```text
//! cargo run --release -p kotera-tools --bin ktx2_pack -- \
//!   --game <游戏根> --out <侧车输出目录> [--only <子串>] [--max N] [--jobs N] \
//!   [--quality fastest|default|high] [--codec uastc|etc1s|hybrid] [--all] \
//!   [--min-pixels N] [--max-side N] [--zstd 0..22] [--overwrite] [--dry-run]
//! ```
//!
//! **默认策略（selected）**：只打包「大图」——像素面积 ≥ `--min-pixels`（默认 4,000,000 px，
//! 即 RGBA 常驻 ≥16 MiB）且边长 ≤ `--max-side`（默认 4096）。依据：全量 4162 图源 779 MiB /
//! RGBA 17.2 GiB；按面积 ≥4 MP 且 ≤4096 只有 57 张（源 79 MiB / RGBA 1,474 MiB），却精准覆盖
//! 真正会造成解码/显存峰值的巨型 sheet。小图 RGBA8 直传更快、包体更小；单张背景（约 1.57 MP）
//! 逐张加载无峰值问题，留给 RGBA8（若确实要全背景，用 `--all` 按目录/子串分批）。
//! `--all` 显式 opt-in 全量（仍受 `--max-side` 约束；要含 >4096 的 110 张超大图再加 `--max-side 8192`）。
//! `--only` 显式点名时绕过默认面积门槛（便于单图/切片打包与复验）。
//!
//! **codec**：默认 `uastc`（UASTC 4×4 LDR，高画质，适合动漫线稿/UI）；`etc1s` 为体积档
//! （BasisLZ，体积显著更小，低码率块效应在硬边文字/线稿上可见，按需 `--codec etc1s`）；
//! `hybrid` 为发行默认档——面积 ≥ `--min-pixels` 且边长 ≤ 4096 的重点大图用 UASTC，
//! 其余全量用 ETC1S（体积约为全量 UASTC 的 1/4–1/5，同时给关键图保留高质量）。
//! 三者都在加载期由 canvas 按设备转 BC7/ASTC/ETC2/RGBA8。
//!
//! 落盘布局（与运行时 `JvmImageFrames.ktx2File` 的覆盖目录口径逐字一致）：
//! - 输出路径 = `<out>/<源文件相对游戏根的路径，扩展名换成 .ktx2>`。
//!   例：`<game>/resources/背景图/foo.webp` → `<out>/resources/背景图/foo.ktx2`。
//! - 运行时按 `KOTERA_KTX2_DIR` / `-Dkotera.ktx2Dir` 指到 `<out>`，`ktx2File(resource)` 在
//!   源文件同目录侧车未命中时，按源文件相对游戏根的路径查 `<out>`。
//! - `manifest.tsv`（UTF-8，Tab 分隔）：每张图一行，含尺寸/原始字节/KTX2 字节/状态/耗时/源字节；
//!   确定性排序（按源相对路径），同输入同参数重跑逐字节一致（`threads=1`）。
//! - `manifest.summary.tsv`：策略/计数/字节/耗时直方图/状态失败直方图（见 [`write_summary`]）。
//!
//! 边界：
//! - 任意宽高都打包（含非 4 倍数，如 1672×941 的背景图）：KTX2 头保留原尺寸，UASTC 4×4
//!   块边沿由编码器补齐，运行时 UV 仍按原图尺寸采样，不需要调用方感知 padding。
//! - 解码失败 / 超边长（> `--max-side`，默认与运行时同口径 4096）记 `skip:*`，运行时自动回退 RGBA8。
//! - 源文件只读：本工具不写游戏根，只写 `--out`。

use std::collections::BTreeMap;
use std::fs;
use std::io::Write;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::Mutex;
use std::time::Instant;

const CANDIDATE_DIRS: [&str; 3] = ["resources", "img", "dat"];
const IMAGE_EXTENSIONS: [&str; 6] = ["png", "webp", "jpg", "jpeg", "bmp", "gif"];
/// 默认单边上限：与运行时 `JvmImageFrames.MAX_SIDE` 同口径（4096）。超边图默认 skip，
/// 避免低端 GPU 4096 上限设备装载失败；`--max-side 8192` 可放行 8000/8192 级 sheet。
const DEFAULT_MAX_SIDE: u32 = 4096;
/// 默认 selected 策略的面积门槛（4 MP = RGBA 16 MiB）。全量 4162 图按 `max_side<=4096` +
/// `area>=4 MP` 恰好 57 张（源 79.0 MiB / RGBA 1,474 MiB），覆盖真正的大 sheet 峰值；
/// 海量小图与 1.57 MP 背景留给 RGBA8 直传，避免无谓的包体膨胀。
const DEFAULT_MIN_PIXELS: u64 = 4_000_000;
/// hybrid 档里保留 UASTC 的最大边长（与 selected 的 4096 上限一致；更大的图放大后通常会被缩小显示，
/// ETC1S 的块效应不明显，但体积收益很大）。
const HYBRID_UASTC_MAX_SIDE: u32 = 4096;
const MAX_DEPTH: usize = 8;
const MANIFEST_NAME: &str = "manifest.tsv";
const SUMMARY_NAME: &str = "manifest.summary.tsv";

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum CodecKind {
    Uastc,
    Etc1s,
    Hybrid,
}

impl CodecKind {
    fn as_str(self) -> &'static str {
        match self {
            CodecKind::Uastc => "uastc",
            CodecKind::Etc1s => "etc1s",
            CodecKind::Hybrid => "hybrid",
        }
    }

    /// 具体一张图实际使用的编码器：`hybrid` 只在「面积 ≥ 门槛且边长 ≤ 4096」的重点图上保留 UASTC，
    /// 其余走 ETC1S；纯 uastc/etc1s 原样返回。
    fn for_dims(self, w: u32, h: u32, min_pixels: u64) -> CodecKind {
        match self {
            CodecKind::Hybrid => {
                let area = u64::from(w) * u64::from(h);
                if area >= min_pixels && w <= HYBRID_UASTC_MAX_SIDE && h <= HYBRID_UASTC_MAX_SIDE {
                    CodecKind::Uastc
                } else {
                    CodecKind::Etc1s
                }
            }
            other => other,
        }
    }
}

#[derive(Clone, Debug)]
struct Opts {
    game: PathBuf,
    out: PathBuf,
    only: Option<String>,
    max: Option<usize>,
    jobs: usize,
    /// UASTC level 0..=4（`--quality fastest|default|high`）。
    quality: u32,
    codec: CodecKind,
    etc1s_quality: u32,
    etc1s_level: u32,
    /// opt-in 全量：忽略 selected 的面积门槛（仍受 `max_side` 约束）。
    all: bool,
    min_pixels: u64,
    max_side: u32,
    /// KTX2 逐级 zstd 超压缩档位；None = 不压（`--zstd 0`）。无损（UASTC LDR 载荷），解码端
    /// `imgio::ktx2::Ktx2File::transcode_to_buffer` 原生支持（SS_ZSTD）。
    zstd: Option<i32>,
    overwrite: bool,
    dry_run: bool,
}

#[derive(Clone, Debug)]
struct Job {
    rel: String,
    src: PathBuf,
    dst: PathBuf,
}

#[derive(Clone, Debug)]
struct Row {
    rel: String,
    dst_rel: String,
    width: u32,
    height: u32,
    rgba_bytes: usize,
    ktx2_bytes: usize,
    status: String,
    ms: u128,
    /// 源文件（webp/png/...）字节数：体积比与 selected 策略审计用。
    source_bytes: usize,
    /// 实际使用的编码器（`uastc` / `etc1s`）；hybrid 下逐图落定，skip 为空串。
    codec: &'static str,
}

fn main() {
    let opts = match parse_args(std::env::args().skip(1)) {
        Ok(Some(o)) => o,
        Ok(None) => return,
        Err(e) => {
            eprintln!("ktx2_pack: {e}");
            std::process::exit(2);
        }
    };
    if let Err(e) = run(&opts) {
        eprintln!("ktx2_pack: {e}");
        std::process::exit(1);
    }
}

fn parse_args<I: Iterator<Item = String>>(mut it: I) -> Result<Option<Opts>, String> {
    let mut game: Option<PathBuf> = None;
    let mut out: Option<PathBuf> = None;
    let mut only: Option<String> = None;
    let mut max: Option<usize> = None;
    let mut jobs = 1usize;
    let mut quality = 2u32;
    let mut codec = CodecKind::Uastc;
    let mut etc1s_quality = 128u32;
    let mut etc1s_level = 1u32;
    let mut all = false;
    let mut min_pixels = DEFAULT_MIN_PIXELS;
    let mut max_side = DEFAULT_MAX_SIDE;
    let mut zstd: Option<i32> = Some(3);
    let mut overwrite = false;
    let mut dry_run = false;
    while let Some(a) = it.next() {
        match a.as_str() {
            "--game" => game = Some(PathBuf::from(next(&mut it, "--game")?)),
            "--out" => out = Some(PathBuf::from(next(&mut it, "--out")?)),
            "--only" => only = Some(next(&mut it, "--only")?),
            "--max" => {
                max = Some(
                    next(&mut it, "--max")?
                        .parse()
                        .map_err(|_| "--max 需要正整数".to_string())?,
                );
            }
            "--jobs" => {
                jobs = next(&mut it, "--jobs")?
                    .parse()
                    .ok()
                    .filter(|n: &usize| *n > 0)
                    .ok_or_else(|| "--jobs 需要正整数".to_string())?;
            }
            "--quality" => {
                let q = next(&mut it, "--quality")?;
                quality = match q.as_str() {
                    "fastest" => 0,
                    "default" => 2,
                    "high" => 4,
                    other => return Err(format!("未知 --quality {other}（fastest|default|high）")),
                };
            }
            "--codec" => {
                let c = next(&mut it, "--codec")?;
                codec = match c.as_str() {
                    "uastc" => CodecKind::Uastc,
                    "etc1s" => CodecKind::Etc1s,
                    "hybrid" => CodecKind::Hybrid,
                    other => return Err(format!("未知 --codec {other}（uastc|etc1s|hybrid）")),
                };
            }
            "--etc1s-quality" => {
                etc1s_quality = next(&mut it, "--etc1s-quality")?
                    .parse()
                    .ok()
                    .filter(|n: &u32| (1..=255).contains(n))
                    .ok_or_else(|| "--etc1s-quality 需要 1..=255".to_string())?;
            }
            "--etc1s-level" => {
                etc1s_level = next(&mut it, "--etc1s-level")?
                    .parse()
                    .ok()
                    .filter(|n: &u32| *n <= 6)
                    .ok_or_else(|| "--etc1s-level 需要 0..=6".to_string())?;
            }
            "--all" => all = true,
            "--min-pixels" => {
                min_pixels = next(&mut it, "--min-pixels")?
                    .parse()
                    .map_err(|_| "--min-pixels 需要非负整数".to_string())?;
            }
            "--max-side" => {
                max_side = next(&mut it, "--max-side")?
                    .parse()
                    .ok()
                    .filter(|n: &u32| *n > 0)
                    .ok_or_else(|| "--max-side 需要正整数".to_string())?;
            }
            "--zstd" => {
                let n: i32 = next(&mut it, "--zstd")?
                    .parse()
                    .map_err(|_| "--zstd 需要整数档位（0 = 关）".to_string())?;
                if !(0..=22).contains(&n) {
                    return Err(format!("--zstd {n} 越界（0..=22）"));
                }
                zstd = if n == 0 { None } else { Some(n) };
            }
            "--overwrite" => overwrite = true,
            "--dry-run" => dry_run = true,
            "-h" | "--help" => {
                print_help();
                return Ok(None);
            }
            other => return Err(format!("未知参数 {other}（--help 看用法）")),
        }
    }
    let game = game.ok_or("缺 --game <游戏根>")?;
    let out = out.ok_or("缺 --out <侧车输出目录>")?;
    Ok(Some(Opts {
        game,
        out,
        only,
        max,
        jobs,
        quality,
        codec,
        etc1s_quality,
        etc1s_level,
        all,
        min_pixels,
        max_side,
        zstd,
        overwrite,
        dry_run,
    }))
}

fn next<I: Iterator<Item = String>>(it: &mut I, flag: &str) -> Result<String, String> {
    it.next().ok_or_else(|| format!("{flag} 缺参数"))
}

fn print_help() {
    println!(
        "用法: ktx2_pack --game <游戏根> --out <侧车输出目录> [--only <子串>] [--max N] \
         [--jobs N] [--quality fastest|default|high] [--codec uastc|etc1s|hybrid] \
         [--etc1s-quality 1..255] [--etc1s-level 0..6] [--all] \
         [--min-pixels N] [--max-side N] [--zstd 0..22（缺省 3，0=关）] [--overwrite] [--dry-run]\n\
         默认 selected 策略: 像素面积 >= 4,000,000 且边长 <= 4096；--all 全量（仍受 --max-side 约束）"
    );
}

fn run(opts: &Opts) -> Result<(), String> {
    let wall0 = Instant::now();
    if !opts.game.is_dir() {
        return Err(format!("游戏根不存在: {}", opts.game.display()));
    }
    let mut jobs_list = collect_jobs(opts)?;
    jobs_list.sort_by(|a, b| a.rel.cmp(&b.rel));
    if let Some(n) = opts.max {
        jobs_list.truncate(n);
    }
    if opts.dry_run {
        for j in &jobs_list {
            println!("{}\t{}\t{}", j.rel, j.dst.display(), j.src.metadata().map(|m| m.len()).unwrap_or(0));
        }
        let policy = if opts.all { "all" } else if opts.only.is_some() { "only" } else { "selected" };
        println!(
            "dry-run: policy={policy} codec={} max_side={} min_pixels={} 张图={}",
            opts.codec.as_str(),
            opts.max_side,
            opts.min_pixels,
            jobs_list.len()
        );
        return Ok(());
    }
    fs::create_dir_all(&opts.out).map_err(|e| format!("建输出目录失败: {e}"))?;

    let next_idx = AtomicUsize::new(0);
    let rows: Mutex<Vec<Row>> = Mutex::new(Vec::new());
    let workers = opts.jobs.min(jobs_list.len().max(1));
    std::thread::scope(|s| {
        for _ in 0..workers {
            s.spawn(|| loop {
                let i = next_idx.fetch_add(1, Ordering::Relaxed);
                let Some(job) = jobs_list.get(i) else { break };
                let row = pack_one(job, opts);
                rows.lock().unwrap().push(row);
            });
        }
    });
    let mut rows = rows.into_inner().unwrap();
    rows.sort_by(|a, b| a.rel.cmp(&b.rel));

    write_manifest(&opts.out, &rows)?;
    let wall_ms = wall0.elapsed().as_millis();
    write_summary(&opts.out, &rows, opts, wall_ms)?;
    let ok = rows.iter().filter(|r| r.status == "ok").count();
    let skipped = rows.len() - ok;
    let src_bytes: u64 = rows.iter().filter(|r| r.status == "ok").map(|r| r.rgba_bytes as u64).sum();
    let ktx_bytes: u64 = rows.iter().filter(|r| r.status == "ok").map(|r| r.ktx2_bytes as u64).sum();
    let source_bytes: u64 = rows.iter().map(|r| r.source_bytes as u64).sum();
    let total_ms: u128 = rows.iter().map(|r| r.ms).sum();
    let policy = if opts.all { "all" } else if opts.only.is_some() { "only" } else { "selected" };
    println!(
        "ktx2_pack: policy={policy} codec={} max_side={} ok={ok} skipped={skipped} \
         source={source_bytes} B rgba={src_bytes} B ktx2={ktx_bytes} B \
         cpu_ms={total_ms} wall_ms={wall_ms} manifest={} summary={}",
        opts.codec.as_str(),
        opts.max_side,
        opts.out.join(MANIFEST_NAME).display(),
        opts.out.join(SUMMARY_NAME).display()
    );
    Ok(())
}

fn collect_jobs(opts: &Opts) -> Result<Vec<Job>, String> {
    let mut out = Vec::new();
    let only = opts.only.as_ref().map(|s| s.to_lowercase());
    for dir in CANDIDATE_DIRS {
        let root = opts.game.join(dir);
        if !root.is_dir() {
            continue;
        }
        walk(&root, 0, &mut |file| {
            let ext = file
                .extension()
                .and_then(|e| e.to_str())
                .map(|s| s.to_lowercase())
                .unwrap_or_default();
            if !IMAGE_EXTENSIONS.contains(&ext.as_str()) {
                return;
            }
            let rel = file
                .strip_prefix(&opts.game)
                .unwrap_or(file)
                .to_string_lossy()
                .replace('\\', "/");
            if let Some(pat) = &only {
                if !rel.to_lowercase().contains(pat) {
                    return;
                }
            }
            // selected 默认策略：跳过像素面积小于门槛的小图（RGBA8 直传更划算）。显式 `--only`
            // 点名与 `--all` 都绕过此门槛；`--max-side` 在解码后统一判。只读文件头取尺寸，
            // 不为了筛选把 4000+ 张图全解一遍；读不出尺寸的留给解码阶段记 skip。
            if !opts.all && opts.only.is_none() && opts.min_pixels > 0 {
                if let Some((w, h)) = probe_dimensions(file) {
                    if (w as u64).saturating_mul(h as u64) < opts.min_pixels {
                        return;
                    }
                }
            }
            let dst_rel = Path::new(&rel).with_extension("ktx2");
            let dst = opts.out.join(&dst_rel);
            if !opts.overwrite && dst.is_file() {
                return;
            }
            out.push(Job {
                rel,
                src: file.to_path_buf(),
                dst,
            });
        });
    }
    Ok(out)
}

fn walk(dir: &Path, depth: usize, f: &mut impl FnMut(&Path)) {
    if depth > MAX_DEPTH {
        return;
    }
    let Ok(rd) = fs::read_dir(dir) else { return };
    for entry in rd.flatten() {
        let path = entry.path();
        if path.is_dir() {
            walk(&path, depth + 1, f);
        } else if path.is_file() {
            f(&path);
        }
    }
}

/// 只读文件头取 `(width, height)`：PNG / WebP / GIF / BMP / JPEG（游戏资源实际只用前四 + 极少 jpg）。
/// 用于 selected 策略的面积筛选（避免为筛 4162 图先全量解码）；失败返回 None（由后续解码记 skip）。
fn probe_dimensions(path: &Path) -> Option<(u32, u32)> {
    use std::io::Read;
    let mut f = fs::File::open(path).ok()?;
    let mut head = [0u8; 64];
    let n = f.read(&mut head).ok()?;
    let b = &head[..n];
    if n >= 24 && b[..8] == [0x89, b'P', b'N', b'G', 0x0D, 0x0A, 0x1A, 0x0A] {
        let w = u32::from_be_bytes([b[16], b[17], b[18], b[19]]);
        let h = u32::from_be_bytes([b[20], b[21], b[22], b[23]]);
        return (w > 0 && h > 0).then_some((w, h));
    }
    if n >= 30 && &b[..4] == b"RIFF" && &b[8..12] == b"WEBP" {
        return match &b[12..16] {
            b"VP8 " => {
                if &b[23..26] == [0x9D, 0x01, 0x2A] {
                    let w = u16::from_le_bytes([b[26], b[27]]) as u32 & 0x3FFF;
                    let h = u16::from_le_bytes([b[28], b[29]]) as u32 & 0x3FFF;
                    (w > 0 && h > 0).then_some((w, h))
                } else {
                    None
                }
            }
            b"VP8L" => {
                if b[20] == 0x2F {
                    let v = u32::from_le_bytes([b[21], b[22], b[23], b[24]]);
                    let w = (v & 0x3FFF) + 1;
                    let h = ((v >> 14) & 0x3FFF) + 1;
                    Some((w, h))
                } else {
                    None
                }
            }
            b"VP8X" => {
                let w = 1 + ((b[24] as u32) | ((b[25] as u32) << 8) | ((b[26] as u32) << 16));
                let h = 1 + ((b[27] as u32) | ((b[28] as u32) << 8) | ((b[29] as u32) << 16));
                Some((w, h))
            }
            _ => None,
        };
    }
    if n >= 10 && (&b[..6] == b"GIF87a" || &b[..6] == b"GIF89a") {
        let w = u16::from_le_bytes([b[6], b[7]]) as u32;
        let h = u16::from_le_bytes([b[8], b[9]]) as u32;
        return (w > 0 && h > 0).then_some((w, h));
    }
    if n >= 26 && &b[..2] == b"BM" {
        let w = i32::from_le_bytes([b[18], b[19], b[20], b[21]]).unsigned_abs();
        let h = i32::from_le_bytes([b[22], b[23], b[24], b[25]]).unsigned_abs();
        return (w > 0 && h > 0).then_some((w, h));
    }
    if n >= 4 && b[0] == 0xFF && b[1] == 0xD8 {
        let bytes = fs::read(path).ok()?;
        let mut i = 2usize;
        while i + 9 <= bytes.len() {
            if bytes[i] != 0xFF {
                i += 1;
                continue;
            }
            let marker = bytes[i + 1];
            if marker == 0xD8 || marker == 0x01 || (0xD0..=0xD7).contains(&marker) {
                i += 2;
                continue;
            }
            if i + 4 > bytes.len() {
                break;
            }
            let seg_len = u16::from_be_bytes([bytes[i + 2], bytes[i + 3]]) as usize;
            let is_sof = (0xC0..=0xC3).contains(&marker)
                || (0xC5..=0xC7).contains(&marker)
                || (0xC9..=0xCB).contains(&marker)
                || (0xCD..=0xCF).contains(&marker);
            if is_sof && i + 9 <= bytes.len() {
                let h = u16::from_be_bytes([bytes[i + 5], bytes[i + 6]]) as u32;
                let w = u16::from_be_bytes([bytes[i + 7], bytes[i + 8]]) as u32;
                return (w > 0 && h > 0).then_some((w, h));
            }
            if seg_len < 2 {
                break;
            }
            i += 2 + seg_len;
        }
    }
    None
}

fn pack_one(job: &Job, opts: &Opts) -> Row {
    let t0 = Instant::now();
    let mut row = Row {
        rel: job.rel.clone(),
        dst_rel: job.dst.strip_prefix(&opts.out).unwrap_or(&job.dst).to_string_lossy().replace('\\', "/"),
        width: 0,
        height: 0,
        rgba_bytes: 0,
        ktx2_bytes: 0,
        status: String::new(),
        ms: 0,
        source_bytes: 0,
        codec: "",
    };
    let bytes = match fs::read(&job.src) {
        Ok(b) => b,
        Err(e) => {
            row.status = format!("skip:read_failed({e})");
            row.ms = t0.elapsed().as_millis();
            return row;
        }
    };
    row.source_bytes = bytes.len();
    let image = match imgio::file::decode(&bytes) {
        Ok(i) => i,
        Err(e) => {
            row.status = format!("skip:decode_failed({e})");
            row.ms = t0.elapsed().as_millis();
            return row;
        }
    };
    let surface = match image.surface() {
        Ok(s) => s,
        Err(e) => {
            row.status = format!("skip:surface({e})");
            row.ms = t0.elapsed().as_millis();
            return row;
        }
    };
    let (w, h) = (surface.width(), surface.height());
    row.width = w;
    row.height = h;
    if w == 0 || h == 0 || w > opts.max_side || h > opts.max_side {
        row.status = format!("skip:dim_out_of_range({w}x{h})");
        row.ms = t0.elapsed().as_millis();
        return row;
    }
    let mut rgba = match to_rgba8(&surface) {
        Some(v) => v,
        None => {
            row.status = "skip:format".to_string();
            row.ms = t0.elapsed().as_millis();
            return row;
        }
    };
    // 传输口径 = 预乘 alpha（与旧 Canvas 的 premultiplied Bitmap 一致）：
    // 压缩块在 GPU 上按预乘值做线性过滤与 mip 插值，透明像素的 RGB 不会渗进边缘。
    premultiply_rgba8_in_place(&mut rgba);
    row.rgba_bytes = rgba.len();
    let rgba_surface = match imgio::Surface::new(imgio::Format::Rgba8Unorm, w, h, &rgba) {
        Ok(s) => s,
        Err(e) => {
            row.status = format!("skip:surface({e})");
            row.ms = t0.elapsed().as_millis();
            return row;
        }
    };
    let codec = opts.codec.for_dims(w, h, opts.min_pixels);
    row.codec = codec.as_str();
    let mut enc = imgio::basis::BasisEncodeOptions::default();
    enc.codec = match codec {
        CodecKind::Uastc => imgio::basis::BasisCodec::UastcLdr4x4,
        CodecKind::Etc1s => imgio::basis::BasisCodec::Etc1s,
        CodecKind::Hybrid => unreachable!("for_dims 已把 hybrid 解析成具体编码器"),
    };
    enc.uastc_level = opts.quality;
    enc.etc1s_quality = opts.etc1s_quality;
    enc.etc1s_level = opts.etc1s_level;
    enc.mipmaps = true;
    // threads=1 保证编码（尤其 ETC1S codebook/UASTC RDO）逐字节确定；并行度由外层 --jobs 承担。
    enc.threads = 1;
    enc.srgb = false;
    let mut ktx_opts = imgio::ktx2::BasisKtx2Options::default();
    ktx_opts.zstd = opts.zstd;
    let ktx2 = match imgio::ktx2::encode_basis(&[rgba_surface], &enc, &ktx_opts) {
        Ok(k) => k,
        Err(e) => {
            row.status = format!("skip:encode_failed({e})");
            row.ms = t0.elapsed().as_millis();
            return row;
        }
    };
    let result = job
        .dst
        .parent()
        .map_or(Ok(()), fs::create_dir_all)
        .and_then(|_| fs::write(&job.dst, &*ktx2));
    match result {
        Ok(()) => {
            row.ktx2_bytes = ktx2.len();
            row.status = "ok".to_string();
        }
        Err(e) => row.status = format!("skip:write_failed({e})"),
    }
    row.ms = t0.elapsed().as_millis();
    row
}

/// 直通 alpha RGBA8 → 预乘 alpha（8 位数值空间，与 Android Bitmap 口径一致）。
fn premultiply_rgba8_in_place(rgba: &mut [u8]) {
    for p in rgba.chunks_exact_mut(4) {
        let a = p[3] as u32;
        if a == 255 {
            continue;
        }
        p[0] = ((p[0] as u32 * a + 127) / 255) as u8;
        p[1] = ((p[1] as u32 * a + 127) / 255) as u8;
        p[2] = ((p[2] as u32 * a + 127) / 255) as u8;
    }
}

/// 任意 imgio 8-bit/16-bit 整数格式 → 紧致 RGBA8（行主序，直通 alpha；调用方按需预乘）。
fn to_rgba8(surface: &imgio::Surface) -> Option<Vec<u8>> {
    use imgio::Format;
    let data = surface.data();
    let n = surface.width() as usize * surface.height() as usize;
    match surface.format() {
        Format::Rgba8Unorm | Format::Rgba8Srgb => Some(data.to_vec()),
        Format::Rgb8Unorm | Format::Rgb8Srgb => {
            if data.len() < n * 3 {
                return None;
            }
            let mut out = vec![255u8; n * 4];
            for i in 0..n {
                out[i * 4..i * 4 + 3].copy_from_slice(&data[i * 3..i * 3 + 3]);
            }
            Some(out)
        }
        Format::Bgra8Unorm | Format::Bgra8Srgb => {
            if data.len() < n * 4 {
                return None;
            }
            let mut out = vec![0u8; n * 4];
            for i in 0..n {
                let p = &data[i * 4..i * 4 + 4];
                out[i * 4] = p[2];
                out[i * 4 + 1] = p[1];
                out[i * 4 + 2] = p[0];
                out[i * 4 + 3] = p[3];
            }
            Some(out)
        }
        Format::R8Unorm | Format::R8Snorm => {
            if data.len() < n {
                return None;
            }
            let mut out = vec![255u8; n * 4];
            for i in 0..n {
                out[i * 4] = data[i];
                out[i * 4 + 1] = data[i];
                out[i * 4 + 2] = data[i];
            }
            Some(out)
        }
        Format::Rg8Unorm | Format::Rg8Snorm => {
            if data.len() < n * 2 {
                return None;
            }
            let mut out = vec![255u8; n * 4];
            for i in 0..n {
                out[i * 4] = data[i * 2];
                out[i * 4 + 1] = data[i * 2];
                out[i * 4 + 2] = data[i * 2];
                out[i * 4 + 3] = data[i * 2 + 1];
            }
            Some(out)
        }
        Format::Rgba16Unorm => {
            let mut out = Vec::with_capacity(n * 4);
            if data.len() < n * 8 {
                return None;
            }
            for chunk in data.chunks_exact(8).take(n) {
                for c in chunk.chunks_exact(2) {
                    let v = u16::from_le_bytes([c[0], c[1]]);
                    out.push(((u32::from(v) + 128) / 257) as u8);
                }
            }
            Some(out)
        }
        _ => None,
    }
}

fn write_manifest(out: &Path, rows: &[Row]) -> Result<(), String> {
    let path = out.join(MANIFEST_NAME);
    let mut f = fs::File::create(&path).map_err(|e| format!("写 manifest 失败: {e}"))?;
    writeln!(
        f,
        "source\tktx2\twidth\theight\trgba_bytes\tktx2_bytes\tstatus\tms\tsource_bytes\tcodec"
    )
    .map_err(|e| e.to_string())?;
    for r in rows {
        writeln!(
            f,
            "{}\t{}\t{}\t{}\t{}\t{}\t{}\t{}\t{}\t{}",
            r.rel, r.dst_rel, r.width, r.height, r.rgba_bytes, r.ktx2_bytes, r.status, r.ms, r.source_bytes, r.codec
        )
        .map_err(|e| e.to_string())?;
    }
    Ok(())
}

/// 汇总报告：计数、源/RGBA/KTX2 字节、CPU/墙钟、状态失败直方图与耗时直方图。
///
/// `hist_status` 按 `(` 前主状态聚合（`skip:dim_out_of_range(8000x2000)` → `skip:dim_out_of_range`）；
/// `hist_ms` 为每图耗时桶（<100ms / 100ms-1s / 1s-5s / 5s-30s / 30s-120s / >=120s）。
fn write_summary(out: &Path, rows: &[Row], opts: &Opts, wall_ms: u128) -> Result<(), String> {
    let path = out.join(SUMMARY_NAME);
    let mut f = fs::File::create(&path).map_err(|e| format!("写 summary 失败: {e}"))?;
    let policy = if opts.all { "all" } else if opts.only.is_some() { "only" } else { "selected" };
    let ok_rows: Vec<&Row> = rows.iter().filter(|r| r.status == "ok").collect();
    let ok = ok_rows.len();
    let skipped = rows.len() - ok;
    let failed = rows.iter().filter(|r| r.status.starts_with("fail:")).count();
    let source_bytes: u64 = rows.iter().map(|r| r.source_bytes as u64).sum();
    let source_ok_bytes: u64 = ok_rows.iter().map(|r| r.source_bytes as u64).sum();
    let rgba_bytes: u64 = ok_rows.iter().map(|r| r.rgba_bytes as u64).sum();
    let ktx2_bytes: u64 = ok_rows.iter().map(|r| r.ktx2_bytes as u64).sum();
    let cpu_ms: u128 = rows.iter().map(|r| r.ms).sum();
    let ms_sorted: Vec<u128> = {
        let mut v: Vec<u128> = rows.iter().map(|r| r.ms).collect();
        v.sort_unstable();
        v
    };
    let pct = |p: f64| -> u128 {
        if ms_sorted.is_empty() { return 0; }
        let idx = ((ms_sorted.len() - 1) as f64 * p).round() as usize;
        ms_sorted[idx.min(ms_sorted.len() - 1)]
    };
    let mut status_hist: BTreeMap<String, usize> = BTreeMap::new();
    for r in rows {
        let base = r.status.split('(').next().unwrap_or(&r.status).to_string();
        *status_hist.entry(base).or_insert(0) += 1;
    }
    let buckets: [(&str, u128); 6] = [
        ("<100ms", 100),
        ("100ms-1s", 1_000),
        ("1s-5s", 5_000),
        ("5s-30s", 30_000),
        ("30s-120s", 120_000),
        (">=120s", u128::MAX),
    ];
    let mut ms_hist: BTreeMap<&str, usize> = BTreeMap::new();
    for r in rows {
        let label = buckets
            .iter()
            .find(|(_, upper)| r.ms < *upper)
            .map(|(name, _)| *name)
            .unwrap_or(">=120s");
        *ms_hist.entry(label).or_insert(0) += 1;
    }
    let w = |f: &mut fs::File, k: &str, v: &str| -> Result<(), String> {
        writeln!(f, "{k}\t{v}").map_err(|e| e.to_string())
    };
    w(&mut f, "policy", policy)?;
    w(&mut f, "codec", opts.codec.as_str())?;
    w(&mut f, "uastc_level", &opts.quality.to_string())?;
    w(&mut f, "etc1s_quality", &opts.etc1s_quality.to_string())?;
    w(&mut f, "etc1s_level", &opts.etc1s_level.to_string())?;
    w(&mut f, "max_side", &opts.max_side.to_string())?;
    w(&mut f, "min_pixels", &opts.min_pixels.to_string())?;
    w(&mut f, "total", &rows.len().to_string())?;
    w(&mut f, "ok", &ok.to_string())?;
    w(&mut f, "skipped", &skipped.to_string())?;
    w(&mut f, "failed", &failed.to_string())?;
    w(&mut f, "source_bytes", &source_bytes.to_string())?;
    w(&mut f, "source_bytes_ok", &source_ok_bytes.to_string())?;
    w(&mut f, "rgba_bytes_ok", &rgba_bytes.to_string())?;
    w(&mut f, "ktx2_bytes_ok", &ktx2_bytes.to_string())?;
    if rgba_bytes > 0 {
        w(&mut f, "ktx2_over_rgba_permille", &((ktx2_bytes * 1000) / rgba_bytes).to_string())?;
    }
    if source_ok_bytes > 0 {
        w(&mut f, "ktx2_over_source_permille", &((ktx2_bytes * 1000) / source_ok_bytes).to_string())?;
    }
    w(&mut f, "cpu_ms_sum", &cpu_ms.to_string())?;
    w(&mut f, "wall_ms", &wall_ms.to_string())?;
    w(&mut f, "per_ms_p50", &pct(0.50).to_string())?;
    w(&mut f, "per_ms_p95", &pct(0.95).to_string())?;
    w(&mut f, "per_ms_p99", &pct(0.99).to_string())?;
    for (k, v) in &status_hist {
        w(&mut f, "hist_status", &format!("{k}\t{v}"))?;
    }
    for (name, _) in buckets {
        w(&mut f, "hist_ms", &format!("{name}\t{}", ms_hist.get(name).copied().unwrap_or(0)))?;
    }
    let mut codec_hist: BTreeMap<&'static str, usize> = BTreeMap::new();
    for r in &ok_rows {
        *codec_hist.entry(r.codec).or_insert(0) += 1;
    }
    for (name, n) in codec_hist {
        w(&mut f, "hist_codec", &format!("{name}\t{n}"))?;
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use imgio::Format;

    fn temp_dir(tag: &str) -> PathBuf {
        let base = std::env::temp_dir().join(format!(
            "ktx2_pack_test_{tag}_{}_{}",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        fs::create_dir_all(&base).unwrap();
        base
    }

    fn write_test_image(path: &Path, w: u32, h: u32, fmt: imgio::file::FileFormat) {
        fs::create_dir_all(path.parent().unwrap()).unwrap();
        let mut rgba = vec![0u8; (w * h * 4) as usize];
        for y in 0..h {
            for x in 0..w {
                let i = ((y * w + x) * 4) as usize;
                rgba[i] = (x * 17) as u8;
                rgba[i + 1] = (y * 23) as u8;
                rgba[i + 2] = 90;
                rgba[i + 3] = 255;
            }
        }
        let surface = imgio::Surface::new(Format::Rgba8Unorm, w, h, &rgba).unwrap();
        let data = imgio::file::encode(fmt, &surface).unwrap();
        fs::write(path, &*data).unwrap();
    }

    /// 打包端必须在编码前把直通 alpha 预乘，否则压缩块内透明像素的 RGB 会渗进边缘。
    #[test]
    fn premultiply_rgba8_zeroes_rgb_when_alpha_zero_and_keeps_opaque() {
        let mut rgba = vec![
            200, 100, 50, 0, // 全透明 → RGB 归零
            200, 100, 50, 255, // 不透明 → 原样
            255, 128, 0, 128, // 半透明 → 四舍五入乘 alpha
        ];
        premultiply_rgba8_in_place(&mut rgba);
        assert_eq!(&rgba[0..4], &[0, 0, 0, 0]);
        assert_eq!(&rgba[4..8], &[200, 100, 50, 255]);
        assert_eq!(&rgba[8..12], &[128, 64, 0, 128]);
    }

    #[test]
    fn mirror_layout_manifest_and_deterministic_ktx2() {
        let game = temp_dir("game");
        let out = temp_dir("out");
        write_test_image(
            &game.join("resources/背景图/bg.png"),
            8,
            8,
            imgio::file::FileFormat::Png,
        );
        write_test_image(
            &game.join("resources/立绘/small_png.png"),
            4,
            4,
            imgio::file::FileFormat::Png,
        );
        write_test_image(
            &game.join("resources/立绘/odd.png"),
            5,
            5,
            imgio::file::FileFormat::Png,
        );
        let opts = Opts {
            game: game.clone(),
            out: out.clone(),
            only: None,
            max: None,
            jobs: 2,
            quality: 0,
            codec: CodecKind::Uastc,
            etc1s_quality: 128,
            etc1s_level: 1,
            all: false,
            min_pixels: 0,
            max_side: DEFAULT_MAX_SIDE,
            zstd: Some(3),
            overwrite: false,
            dry_run: false,
        };
        run(&opts).unwrap();

        let bg = out.join("resources/背景图/bg.ktx2");
        let small = out.join("resources/立绘/small_png.ktx2");
        let odd = out.join("resources/立绘/odd.ktx2");
        assert!(bg.is_file(), "镜像路径必须落在 out/<相对游戏根路径>.ktx2");
        assert!(small.is_file());
        assert!(odd.is_file(), "非 4 倍图也必须可打包（KTX2 保留原尺寸，块边沿补齐由编码器处理）");
        let odd_bytes = fs::read(&odd).unwrap();
        let odd_file = imgio::ktx2::Ktx2File::parse(&odd_bytes).unwrap();
        assert_eq!((odd_file.width(), odd_file.height()), (5, 5), "KTX2 头尺寸必须是原图尺寸");
        let bg_bytes = fs::read(&bg).unwrap();
        let file = imgio::ktx2::Ktx2File::parse(&bg_bytes).unwrap();
        assert_eq!((file.width(), file.height()), (8, 8));
        assert!(file.can_transcode_to(imgio::Format::Rgba8Unorm));

        let manifest = fs::read_to_string(out.join(MANIFEST_NAME)).unwrap();
        assert!(manifest.contains("resources/背景图/bg.png"));
        assert!(manifest.contains("resources/立绘/odd.png\tresources/立绘/odd.ktx2\t5\t5\t"));
        assert!(manifest.contains("\tok\t"));
        assert!(!manifest.contains("skip:unaligned"));

        // 同输入重跑：KTY2 字节与 manifest（除耗时列）稳定。
        let first = fs::read(&bg).unwrap();
        let opts2 = Opts { overwrite: true, ..opts.clone() };
        run(&opts2).unwrap();
        let second = fs::read(&bg).unwrap();
        assert_eq!(first, second, "同输入同参数编码必须逐字节确定");
    }

    #[test]
    fn dry_run_and_only_filter_do_not_write() {
        let game = temp_dir("game2");
        let out = temp_dir("out2");
        write_test_image(
            &game.join("resources/a/keep.webp"),
            8,
            8,
            imgio::file::FileFormat::WebP,
        );
        write_test_image(
            &game.join("resources/a/drop.png"),
            8,
            8,
            imgio::file::FileFormat::Png,
        );
        let opts = Opts {
            game: game.clone(),
            out: out.clone(),
            only: Some("keep".into()),
            max: None,
            jobs: 1,
            quality: 0,
            codec: CodecKind::Uastc,
            etc1s_quality: 128,
            etc1s_level: 1,
            all: false,
            min_pixels: u64::MAX,
            max_side: DEFAULT_MAX_SIDE,
            zstd: Some(3),
            overwrite: false,
            dry_run: true,
        };
        let jobs = collect_jobs(&opts).unwrap();
        assert_eq!(jobs.len(), 1);
        assert!(jobs[0].rel.ends_with("keep.webp"));
        assert!(!out.join("resources/a/keep.ktx2").exists(), "dry-run 不得写盘");
    }

    fn write_noise_png(path: &Path, w: u32, h: u32) {
        fs::create_dir_all(path.parent().unwrap()).unwrap();
        let mut state = 0x1234_5678u32;
        let mut rgba = vec![0u8; (w * h * 4) as usize];
        for b in &mut rgba {
            state ^= state << 13;
            state ^= state >> 17;
            state ^= state << 5;
            *b = (state & 0xFF) as u8;
        }
        let surface = imgio::Surface::new(Format::Rgba8Unorm, w, h, &rgba).unwrap();
        let data = imgio::file::encode(imgio::file::FileFormat::Png, &surface).unwrap();
        fs::write(path, &*data).unwrap();
    }

    fn base_opts(game: PathBuf, out: PathBuf) -> Opts {
        Opts {
            game,
            out,
            only: None,
            max: None,
            jobs: 1,
            quality: 0,
            codec: CodecKind::Uastc,
            etc1s_quality: 128,
            etc1s_level: 1,
            all: false,
            min_pixels: DEFAULT_MIN_PIXELS,
            max_side: DEFAULT_MAX_SIDE,
            zstd: Some(3),
            overwrite: false,
            dry_run: false,
        }
    }

    #[test]
    fn selected_policy_skips_small_images_until_all_or_only() {
        let game = temp_dir("policy_game");
        let out = temp_dir("policy_out");
        let small = game.join("resources/small.png");
        let big = game.join("resources/big.png");
        write_test_image(&small, 4, 4, imgio::file::FileFormat::Png);
        write_noise_png(&big, 64, 64);
        assert_eq!(probe_dimensions(&small), Some((4, 4)));
        assert_eq!(probe_dimensions(&big), Some((64, 64)));
        let webp = game.join("resources/w.webp");
        write_test_image(&webp, 8, 8, imgio::file::FileFormat::WebP);
        assert_eq!(probe_dimensions(&webp), Some((8, 8)));

        let mut opts = base_opts(game.clone(), out.clone());
        opts.min_pixels = 1000; // 4x4=16 被筛掉，64x64=4096 入选
        let selected = collect_jobs(&opts).unwrap();
        assert_eq!(selected.len(), 1, "selected 默认只收面积 ≥ 门槛的大图");
        assert!(selected[0].rel.ends_with("big.png"));

        opts.all = true;
        assert_eq!(collect_jobs(&opts).unwrap().len(), 3, "--all 必须收全量（含小图）");

        opts.all = false;
        opts.only = Some("small".into());
        let only = collect_jobs(&opts).unwrap();
        assert_eq!(only.len(), 1, "--only 显式点名绕过面积门槛");
        assert!(only[0].rel.ends_with("small.png"));
    }

    #[test]
    fn summary_has_counts_histogram_and_dim_skip() {
        let game = temp_dir("summary_game");
        let out = temp_dir("summary_out");
        write_test_image(&game.join("resources/ok.png"), 4, 4, imgio::file::FileFormat::Png);
        write_noise_png(&game.join("resources/too_wide.png"), 100, 100);
        let mut opts = base_opts(game, out.clone());
        opts.all = true;
        opts.max_side = 64;
        opts.jobs = 2;
        run(&opts).unwrap();

        let summary = fs::read_to_string(out.join(SUMMARY_NAME)).unwrap();
        assert!(summary.contains("policy\tall\n"));
        assert!(summary.contains("codec\tuastc\n"));
        assert!(summary.contains("total\t2\n"));
        assert!(summary.contains("ok\t1\n"));
        assert!(summary.contains("skipped\t1\n"));
        assert!(summary.contains("failed\t0\n"));
        assert!(summary.contains("hist_status\tskip:dim_out_of_range\t1\n"));
        assert!(summary.contains("hist_status\tok\t1\n"));
        assert_eq!(summary.lines().filter(|l| l.starts_with("hist_ms\t")).count(), 6);
        assert!(summary.contains("wall_ms\t"));
        assert!(summary.contains("per_ms_p50\t"));

        let manifest = fs::read_to_string(out.join(MANIFEST_NAME)).unwrap();
        assert!(manifest.starts_with("source\tktx2\twidth\theight\trgba_bytes\tktx2_bytes\tstatus\tms\tsource_bytes\tcodec\n"));
        assert!(manifest.contains("skip:dim_out_of_range(100x100)"));
    }

    #[test]
    fn etc1s_codec_produces_transcodeable_deterministic_ktx2() {
        let game = temp_dir("etc1s_game");
        let out = temp_dir("etc1s_out");
        write_noise_png(&game.join("resources/a.png"), 16, 16);
        let mut opts = base_opts(game, out.clone());
        opts.only = Some("a.png".into());
        opts.codec = CodecKind::Etc1s;
        opts.overwrite = true;
        run(&opts).unwrap();

        let p = out.join("resources/a.ktx2");
        let first = fs::read(&p).unwrap();
        let parsed = imgio::ktx2::Ktx2File::parse(&first).unwrap();
        assert_eq!((parsed.width(), parsed.height()), (16, 16));
        assert!(parsed.can_transcode_to(imgio::Format::Rgba8Unorm));
        run(&opts).unwrap();
        assert_eq!(first, fs::read(&p).unwrap(), "ETC1S threads=1 编码必须逐字节确定");
        let summary = fs::read_to_string(out.join(SUMMARY_NAME)).unwrap();
        assert!(summary.contains("codec\tetc1s\n"));
        assert!(summary.contains("policy\tonly\n"));
        assert!(summary.contains("ok\t1\n"));
    }

    #[test]
    fn hybrid_codec_uses_uastc_for_large_aligned_set_and_etc1s_for_the_rest() {
        let game = temp_dir("hybrid_game");
        let out = temp_dir("hybrid_out");
        write_noise_png(&game.join("resources/small.png"), 8, 8);
        write_noise_png(&game.join("resources/big.png"), 64, 64);
        write_noise_png(&game.join("resources/huge.png"), 128, 128);
        let mut opts = base_opts(game, out.clone());
        opts.all = true;
        opts.max_side = 256;
        opts.min_pixels = 4096; // 64x64 与 128x128 入选 UASTC；8x8 走 ETC1S
        opts.codec = CodecKind::Hybrid;
        run(&opts).unwrap();

        let manifest = fs::read_to_string(out.join(MANIFEST_NAME)).unwrap();
        let line = |name: &str| manifest.lines().find(|l| l.contains(name)).unwrap();
        assert!(line("resources/small.png").ends_with("\tetc1s"), "小图应走 ETC1S");
        assert!(line("resources/big.png").ends_with("\tuastc"), "面积达标且 <=4096 应走 UASTC");
        assert!(line("resources/huge.png").ends_with("\tuastc"));
        let summary = fs::read_to_string(out.join(SUMMARY_NAME)).unwrap();
        assert!(summary.contains("codec\thybrid\n"));
        assert!(summary.contains("hist_codec\tetc1s\t1\n"));
        assert!(summary.contains("hist_codec\tuastc\t2\n"));
    }

    #[test]
    fn hybrid_respects_max_side_boundary_for_uastc_override() {
        assert_eq!(CodecKind::Hybrid.for_dims(64, 64, 4096), CodecKind::Uastc);
        assert_eq!(CodecKind::Hybrid.for_dims(4096, 1, 4096), CodecKind::Uastc);
        assert_eq!(CodecKind::Hybrid.for_dims(4097, 1, 4096), CodecKind::Etc1s);
        assert_eq!(CodecKind::Hybrid.for_dims(63, 64, 4096), CodecKind::Etc1s);
        assert_eq!(CodecKind::Uastc.for_dims(1, 1, 4096), CodecKind::Uastc);
    }
}
