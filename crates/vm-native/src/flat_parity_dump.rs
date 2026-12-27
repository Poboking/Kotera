//! 独立扁平块 dump 工具（flat-parity lane）。
//!
//! 只读用 `vm-native` 公共 API（`Image::open` / `Image::build_block`），不依赖 JNI 动态库，
//! 输出 Kotlin 侧可读的二进制 dump，用于和 Kotlin `FlatStatements` 逐槽对拍。
//!
//! 子命令：
//! - `dump --erbc DIR_OR_FILE --enum BLOB --ranges FILE --out BIN --summary TXT`
//! - `scan --erbc DIR_OR_FILE --enum BLOB --func-tag ORD --scan-out TXT [--top N] [--block-size N]`
//! - `tags --erbc DIR_OR_FILE --enum BLOB --out TAGS_BIN`

use kotera_vm_native::Image;
use std::collections::HashMap;
use std::env;
use std::fs;
use std::time::Instant;

const DUMP_MAGIC: &[u8; 4] = b"RFLP";
const DUMP_VERSION: u32 = 1;

fn main() {
    if let Err(e) = run() {
        eprintln!("flat_parity_dump: {e}");
        std::process::exit(1);
    }
}

fn usage() -> String {
    "usage: flat_parity_dump (dump|scan|tags) --erbc DIR --enum BLOB ...".to_string()
}

fn parse_opts(args: &[String]) -> Result<(String, HashMap<String, String>), String> {
    if args.is_empty() {
        return Err(usage());
    }
    let cmd = args[0].clone();
    let mut map = HashMap::new();
    let mut i = 1;
    while i < args.len() {
        let a = &args[i];
        let key = a
            .strip_prefix("--")
            .ok_or_else(|| format!("未知位置参数: {a}"))?;
        if i + 1 >= args.len() {
            return Err(format!("参数 --{key} 缺值"));
        }
        map.insert(key.to_string(), args[i + 1].clone());
        i += 2;
    }
    Ok((cmd, map))
}

fn req<'a>(map: &'a HashMap<String, String>, key: &str) -> Result<&'a str, String> {
    map.get(key)
        .map(|s| s.as_str())
        .ok_or_else(|| format!("缺少参数 --{key}"))
}

fn run() -> Result<(), String> {
    let args: Vec<String> = env::args().skip(1).collect();
    let (cmd, map) = parse_opts(&args)?;
    match cmd.as_str() {
        "dump" => dump(&map),
        "scan" => scan(&map),
        "tags" => tags(&map),
        other => Err(format!("未知子命令 {other}；{}", usage())),
    }
}

fn tags(map: &HashMap<String, String>) -> Result<(), String> {
    let erbc = req(map, "erbc")?;
    let enum_path = req(map, "enum")?;
    let out_path = req(map, "out")?;
    let blob = fs::read(enum_path).map_err(|e| format!("读 enum blob 失败: {e}"))?;
    let img = Image::open(erbc, &blob)?;
    let total = img.stmt_count();
    let t0 = Instant::now();
    let mut out = Vec::with_capacity(total as usize);
    for i in 0..total {
        out.push(img.statement_tag(i)?);
    }
    fs::write(out_path, &out).map_err(|e| format!("写 tags {out_path} 失败: {e}"))?;
    println!(
        "tool=flat_parity_dump tags stmt_count={total} bytes={} ms={}",
        out.len(),
        t0.elapsed().as_millis()
    );
    Ok(())
}

fn parse_ranges(text: &str, total: u32, block_size: u32) -> Result<Vec<(u32, u32)>, String> {
    let mut out = Vec::new();
    for (ln, raw) in text.lines().enumerate() {
        let t = raw.trim();
        if t.is_empty() || t.starts_with('#') {
            continue;
        }
        if t == "ALL" {
            let mut from = 0u32;
            while from < total {
                let until = (from + block_size).min(total);
                out.push((from, until));
                from = until;
            }
            continue;
        }
        let mut it = t.split_whitespace();
        let from: u32 = it
            .next()
            .ok_or_else(|| format!("ranges 第 {} 行缺 from", ln + 1))?
            .parse()
            .map_err(|_| format!("ranges 第 {} 行 from 非整数", ln + 1))?;
        let until: u32 = it
            .next()
            .ok_or_else(|| format!("ranges 第 {} 行缺 until", ln + 1))?
            .parse()
            .map_err(|_| format!("ranges 第 {} 行 until 非整数", ln + 1))?;
        if it.next().is_some() {
            return Err(format!("ranges 第 {} 行有多余字段", ln + 1));
        }
        if from >= until || until > total {
            return Err(format!(
                "ranges 第 {} 行区间非法 [{from},{until})（总 {total}）",
                ln + 1
            ));
        }
        out.push((from, until));
    }
    if out.is_empty() {
        return Err("ranges 为空".to_string());
    }
    Ok(out)
}

fn put_u32(out: &mut Vec<u8>, v: u32) {
    out.extend_from_slice(&v.to_le_bytes());
}

fn put_i32(out: &mut Vec<u8>, v: i32) {
    out.extend_from_slice(&v.to_le_bytes());
}

fn put_i32_array(out: &mut Vec<u8>, arr: &[i32]) {
    put_u32(out, arr.len() as u32);
    for &v in arr {
        put_i32(out, v);
    }
}

fn dump(map: &HashMap<String, String>) -> Result<(), String> {
    let erbc = req(map, "erbc")?;
    let enum_path = req(map, "enum")?;
    let ranges_path = req(map, "ranges")?;
    let out_path = req(map, "out")?;
    let summary_path = req(map, "summary")?;

    let blob = fs::read(enum_path).map_err(|e| format!("读 enum blob 失败: {e}"))?;
    let img = Image::open(erbc, &blob)?;
    let total = img.stmt_count();
    let block_size: u32 = map
        .get("block-size")
        .map(|s| s.parse().map_err(|_| "block-size 非整数".to_string()))
        .transpose()?
        .unwrap_or(4096);
    let ranges_text = fs::read_to_string(ranges_path)
        .map_err(|e| format!("读 ranges {ranges_path} 失败: {e}"))?;
    let ranges = parse_ranges(&ranges_text, total, block_size)?;

    let mut buf: Vec<u8> = Vec::new();
    buf.extend_from_slice(DUMP_MAGIC);
    put_u32(&mut buf, DUMP_VERSION);
    put_u32(&mut buf, ranges.len() as u32);

    let mut summary = String::new();
    summary.push_str(&format!(
        "tool=flat_parity_dump version={DUMP_VERSION} total_stmts={total} node_count={} blocks={}\n",
        img.node_count(),
        ranges.len()
    ));
    let t_all = Instant::now();
    let mut total_ops = 0usize;
    let mut total_stream = 0usize;
    let mut total_strings = 0usize;
    let mut total_extras = 0usize;
    for (bi, &(from, until)) in ranges.iter().enumerate() {
        let t0 = Instant::now();
        let b = img
            .build_block(from, until)
            .map_err(|e| format!("块 {bi} [{from},{until}) 构建失败: {e}"))?;
        if b.ops.len() as u32 != until - from {
            return Err(format!(
                "块 {bi} [{from},{until}) ops 形状不符: {}",
                b.ops.len()
            ));
        }
        put_u32(&mut buf, from);
        put_u32(&mut buf, until);
        put_i32_array(&mut buf, &b.ops);
        put_i32_array(&mut buf, &b.heads);
        put_i32_array(&mut buf, &b.lines);
        put_i32_array(&mut buf, &b.stream);
        put_i32_array(&mut buf, &b.extra_ids);
        put_u32(&mut buf, b.strings.len() as u32);
        for &(_, s) in &b.strings {
            let bytes = s.as_bytes();
            put_u32(&mut buf, bytes.len() as u32);
            buf.extend_from_slice(bytes);
        }
        total_ops += b.ops.len();
        total_stream += b.stream.len();
        total_strings += b.strings.len();
        total_extras += b.extra_ids.len();
        summary.push_str(&format!(
            "block idx={bi} from={from} until={until} stmts={} stream={} strings={} extras={} ms={}\n",
            b.ops.len(),
            b.stream.len(),
            b.strings.len(),
            b.extra_ids.len(),
            t0.elapsed().as_millis()
        ));
    }
    summary.push_str(&format!(
        "total ops={total_ops} stream_slots={total_stream} strings={total_strings} extras={total_extras} all_ms={} dump_bytes={}\n",
        t_all.elapsed().as_millis(),
        buf.len()
    ));
    fs::write(out_path, &buf).map_err(|e| format!("写 dump {out_path} 失败: {e}"))?;
    fs::write(summary_path, &summary).map_err(|e| format!("写 summary 失败: {e}"))?;
    print!("{summary}");
    Ok(())
}

fn scan(map: &HashMap<String, String>) -> Result<(), String> {
    let erbc = req(map, "erbc")?;
    let enum_path = req(map, "enum")?;
    let func_tag: u32 = req(map, "func-tag")?
        .parse()
        .map_err(|_| "func-tag 非整数".to_string())?;
    let scan_out = req(map, "scan-out")?;
    let top: usize = map
        .get("top")
        .map(|s| s.parse().map_err(|_| "top 非整数".to_string()))
        .transpose()?
        .unwrap_or(64);
    let blob = fs::read(enum_path).map_err(|e| format!("读 enum blob 失败: {e}"))?;
    let img = Image::open(erbc, &blob)?;
    let total = img.stmt_count();

    let t0 = Instant::now();
    let mut prev: Option<u32> = None;
    let mut spans: Vec<(u32, u32)> = Vec::new();
    let mut labels: u32 = 0;
    let mut scanned: u64 = 0;
    for i in 0..total {
        let tag = img.statement_tag(i)? as u32;
        if tag == func_tag {
            if let Some(p) = prev {
                spans.push((p, i));
            }
            prev = Some(i);
            labels += 1;
        }
        scanned += 1;
    }
    if let Some(p) = prev {
        spans.push((p, total));
    }
    let mut ranked: Vec<(u32, u32, u32)> = spans
        .iter()
        .map(|&(s, e)| (s, e, e.saturating_sub(s)))
        .collect();
    ranked.sort_by(|a, b| b.2.cmp(&a.2).then(a.0.cmp(&b.0)));
    let mut txt = String::new();
    txt.push_str(&format!(
        "total_stmts={total} scanned={scanned} func_tag={func_tag} func_labels={labels} scan_ms={}\n",
        t0.elapsed().as_millis()
    ));
    for (rank, &(s, e, len)) in ranked.iter().take(top).enumerate() {
        txt.push_str(&format!("func_span rank={rank} start={s} end={e} len={len}\n"));
    }
    fs::write(scan_out, &txt).map_err(|e| format!("写 scan-out 失败: {e}"))?;
    print!("{txt}");
    Ok(())
}
