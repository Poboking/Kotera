//! R-8 最小可验证一环：\`program.stmt.idx\` 的**生产侧**（段 3 模型 → 偏移表 + 记录区 CRC）。
//!
//! 本文件只断言「模型 → 侧车字节」这一段与容器段 3 的自洽性，以及真基线产物上的**逐字节相同**。
//! 语义权威：
//! * \`StmtOffsetSidecar.kt:24-27\`：偏移是构建期常量（\`ErbcWriter.writeStatements\` 写每条记录前的
//!   \`entries.size\`），不是从产物反扫的量；
//! * \`StmtOffsetSidecar.kt:34-45\`：v2 布局 magic \`ERSTMT01\` + version 2 + stmtCount +
//!   recordBytes + recordCrc32 + u32×count（相对记录区起点，\`offsets[0] == 0\`）；
//! * \`StmtOffsetSidecar.kt:42-43\`：\`recordBytes\` = 段 3 记录区总字节，CRC = 记录区 CRC-32/ISO-HDLC。

use erbcc_rs::cmd_compile::{stmt_idx_bytes, stmt_idx_from_container, stmt_idx_from_program};
use erbcc_rs::container;
use erbcc_rs::ir::{Arg, ArgBody, CodeBuilder, ExprNode, Stmt, StmtBody, StmtPool, NONE};
use erbcc_rs::sidecars::{crc32, IDX_HEADER_BYTES, IDX_MAGIC, IDX_VERSION_PAIRED};

/// 一个带 3 条语句（长度各不同）的最小 v2 程序：足够让偏移表出现非零项。
fn sample() -> erbcc_rs::ir::Program<'static> {
    let mut b = CodeBuilder::new();
    b.emit(0, NONE, 0, 0, -1);
    b.declare_function("F", 0, 0, 0, Vec::new()).unwrap();
    b.seed_stmt_string("LET");
    let node = b.intern_stmt_node(ExprNode::IntLiteral { value: 5, line: 1, col: 2 });
    // 一条 \`One\` 单字段语句
    b.add_statement(Stmt {
        tag: 23,
        line: 7,
        raw: 11,
        code: 0,
        body: StmtBody::One(3),
        arg: Some(Arg {
            tag: 2,
            is_const: false,
            konst: None,
            body: ArgBody::One(node),
        }),
    });
    // 一条无类字段 + \`Void\` 参数的短语句
    b.add_statement(Stmt {
        tag: 1,
        line: 1,
        raw: 0,
        code: 0,
        body: StmtBody::NoFields,
        arg: Some(Arg::none()),
    });
    // 一条 Returns 列表 + 常数 preamble 的长语句
    b.add_statement(Stmt {
        tag: 32,
        line: 2,
        raw: 4,
        code: 0,
        body: StmtBody::Returns(vec![1, 2, erbcc_rs::ir::NONE_REF]),
        arg: Some(Arg {
            tag: 3,
            // bit0（isConst）必须伴随 bit1 载荷，否则写侧的 header 与字段不一致（读侧当场拒）。
            is_const: false,
            konst: None,
            body: ArgBody::ExprList(vec![1, 2, 3]),
        }),
    });
    b.build(0).unwrap()
}

/// 从容器字节里切出段 3 的记录区尾部 \`record_bytes\` 字节（侧车声明的那一段）。
fn records_of_container(bytes: &[u8], record_bytes: usize) -> Vec<u8> {
    let header = container::parse(bytes).expect("容器头必须可解析");
    let (from, to) = header
        .section_range(container::SECTION_STATEMENTS, bytes.len())
        .expect("段 3 必须存在");
    let body = &bytes[from..to];
    assert!(record_bytes <= body.len(), "记录区 {record_bytes} 大于段 3 正文 {}", body.len());
    body[body.len() - record_bytes..].to_vec()
}

#[test]
fn header_matches_section3_record_area() {
    let program = sample();
    let bytes = program.encode().unwrap();
    let idx = stmt_idx_from_program(&program).unwrap();
    let pool = program.stmts.as_ref().unwrap();

    assert!(idx.len() >= IDX_HEADER_BYTES);
    assert_eq!(&idx[..8], &IDX_MAGIC);
    let version = u32::from_le_bytes(idx[8..12].try_into().unwrap());
    let count = u32::from_le_bytes(idx[12..16].try_into().unwrap()) as usize;
    let record_bytes = u32::from_le_bytes(idx[16..20].try_into().unwrap()) as usize;
    let crc = u32::from_le_bytes(idx[20..24].try_into().unwrap());
    assert_eq!(version, IDX_VERSION_PAIRED, "版本必须是 2（v1 无配对指纹）");
    assert_eq!(count, pool.stmts.len(), "条数必须等于段 3 语句条数");
    assert_eq!(idx.len(), IDX_HEADER_BYTES + count * 4, "长度必须 = 24 + count×4");

    // 记录区字节与 CRC 必须与容器段 3 的真实内容一致（这是侧车的全部价值）。
    let records = records_of_container(&bytes, record_bytes);
    assert_eq!(records.len(), record_bytes);
    assert_eq!(crc32(&records), crc, "CRC 必须等于段 3 记录区的 CRC-32/ISO-HDLC");

    // 偏移：首条 0、严格递增、每条都落在记录区内。
    let offsets: Vec<u32> = (0..count)
        .map(|i| {
            let at = IDX_HEADER_BYTES + i * 4;
            u32::from_le_bytes(idx[at..at + 4].try_into().unwrap())
        })
        .collect();
    assert_eq!(offsets.first().copied(), Some(0), "首条偏移必须是 0（基址 = 记录区起点）");
    for i in 1..offsets.len() {
        assert!(offsets[i] > offsets[i - 1], "偏移必须严格递增（第 {i} 条）");
    }
    assert!(
        (*offsets.last().unwrap() as usize) < record_bytes,
        "末条偏移必须小于记录区字节数（末条记录长度 > 0）"
    );
}

/// 偏移的定义 = 「前 i 条记录编码后的字节数」：用**只含前 i 条**的池独立编码一遍，
/// 其记录区长度必须等于 \`offsets[i]\`。这条断言把偏移钉在「同一段 write_stmt 循环」上，
/// 而不是「两个地方算出同一个巧合」。
#[test]
fn offsets_are_prefix_lengths() {
    let program = sample();
    let idx = stmt_idx_from_program(&program).unwrap();
    let pool = program.stmts.as_ref().unwrap();
    let count = u32::from_le_bytes(idx[12..16].try_into().unwrap()) as usize;
    let total = u32::from_le_bytes(idx[16..20].try_into().unwrap());
    // offsets[i]（i < count）就是「前 i 条记录的字节数」。
    for i in 1..count {
        let prefix = StmtPool {
            strings: pool.strings.clone(),
            nodes: pool.nodes.clone(),
            stmts: pool.stmts[..i].to_vec(),
        };
        let prefix_bytes = u32::from_le_bytes(stmt_idx_bytes(&prefix).unwrap()[16..20].try_into().unwrap());
        let at = IDX_HEADER_BYTES + i * 4;
        let want = u32::from_le_bytes(idx[at..at + 4].try_into().unwrap());
        assert_eq!(prefix_bytes, want, "第 {i} 条偏移必须等于前 {i} 条记录的字节数");
    }
    // 全量前缀 = 整段记录区长度（头里的 recordBytes）。
    let all = u32::from_le_bytes(stmt_idx_bytes(pool).unwrap()[16..20].try_into().unwrap());
    assert_eq!(all, total, "全量记录区字节数必须等于头里的 recordBytes");
}

#[test]
fn container_route_equals_program_route() {
    let program = sample();
    let bytes = program.encode().unwrap();
    assert_eq!(
        stmt_idx_from_container(&bytes).unwrap(),
        stmt_idx_from_program(&program).unwrap(),
        "容器入口与模型入口必须产同一份侧车"
    );
    // 解码再编码后仍相同（模型 → 字节 → 模型 不丢字段）。
    let back = erbcc_rs::ir::decode(&bytes).unwrap();
    assert_eq!(stmt_idx_from_program(&back).unwrap(), stmt_idx_from_program(&program).unwrap());
}

#[test]
fn rejects_program_without_statements() {
    let mut b = CodeBuilder::new();
    b.emit(0, NONE, 0, 0, -1);
    b.declare_function("F", 0, 0, 0, Vec::new()).unwrap();
    let program = b.build(0).unwrap();
    assert!(program.stmts.is_none(), "没加语句时 build 不产段 3");
    let err = stmt_idx_from_program(&program).unwrap_err();
    assert!(err.contains("段 3"), "实得: {err}");

    let empty = StmtPool::default();
    let err = stmt_idx_bytes(&empty).unwrap_err();
    assert!(err.contains("空"), "实得: {err}");
}

/// 真基线（\`D:\\DSH\\erbc-baseline-261116c\\erbc.v1\`）上的逐字节相同。
/// 默认 \`#[ignore]\`：读 402 MB 容器要几十秒，异常归档环境不一定有这份基线。
/// 跑法：\`cargo test --release --test rust6_exit -- --ignored --nocapture\`。
#[test]
#[ignore]
fn baseline_sidecar_is_byte_identical() {
    let dir = std::path::Path::new("D:\\DSH\\erbc-baseline-261116c\\erbc.v1");
    let erbc = std::fs::read(dir.join("program.erbc")).expect("基线 program.erbc");
    let want = std::fs::read(dir.join("program.stmt.idx")).expect("基线 program.stmt.idx");
    let got = stmt_idx_from_container(&erbc).expect("从基线容器产出侧车");
    assert_eq!(got.len(), want.len(), "侧车长度不同");
    if got != want {
        let at = got.iter().zip(want.iter()).position(|(a, b)| a != b).unwrap();
        panic!("侧车首个不同字节 {at}：生成 0x{:02x} / 基线 0x{:02x}", got[at], want[at]);
    }
    // 顺带钉住头字段（读数进 --nocapture 日志）。
    let count = u32::from_le_bytes(got[12..16].try_into().unwrap());
    let record_bytes = u32::from_le_bytes(got[16..20].try_into().unwrap());
    let crc = u32::from_le_bytes(got[20..24].try_into().unwrap());
    println!(
        "基线侧车逐字节相同：{} 字节 / stmtCount={count} / recordBytes={record_bytes} / crc=0x{crc:08x}",
        got.len()
    );
}
