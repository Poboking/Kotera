//! 语句 AST 的宽度闸（PERF-13 内存砖）。
//!
//! 全量 261116 语料有 332 万条语句，`SStmt` 每条内联一份，**每多 80 B 就是 264 MB**：
//! units 常驻因此直接决定「parse 缓存能不能默认开」。2026-12-08 把 `SArg` 的八个宽变体
//! （`Color` / `VarSet` / `Split` / `ArraySort` / `SpTInputs` / `SpInputs` / `DtColumn` /
//! `HtmlSplit`）换成 `Box<载荷>`，实测 `SArg` 480→168 B、`SBody` 584→320 B、`SStmt` 616→352 B。
//!
//! 本测试把这三个数钉成上限（留几十字节余量）：任何人再往 `SArg` / `SBody` 里塞内联的
//! 大字段（多一个 `Option<Expr>` 就是 +80 B），这里先红，别等 16 GB 机器撞提交墙才发现。

use erbcc_rs::{args, family};

#[test]
fn statement_ast_stays_narrow() {
    let sarg = std::mem::size_of::<args::SArg>();
    let sbuilt = std::mem::size_of::<args::SBuilt>();
    let sbody = std::mem::size_of::<family::SBody>();
    let sstmt = std::mem::size_of::<family::SStmt>();
    assert!(sarg <= 176, "SArg 宽度回涨：{sarg} B > 176 B（宽载荷变体必须装箱）");
    assert!(sbuilt <= 216, "SBuilt 宽度回涨：{sbuilt} B > 216 B");
    assert!(sbody <= 328, "SBody 宽度回涨：{sbody} B > 328 B");
    assert!(sstmt <= 360, "SStmt 宽度回涨：{sstmt} B > 360 B");
}
