//! 逐字节金样：把合同 §2.5.3 / §4.3 / §2.6.1 的布局钉成手算十六进制向量。
//!
//! 任何一个字段顺序、端序、长度前缀或 tag 数值漂移都会在这里红。

use eratw_kernel_wire::*;

fn hex(bytes: &[u8]) -> String {
    let mut s = String::with_capacity(bytes.len() * 2);
    for b in bytes {
        s.push_str(&format!("{:02x}", b));
    }
    s
}

fn unhex(s: &str) -> Vec<u8> {
    let cleaned: String = s.chars().filter(|c| !c.is_whitespace()).collect();
    assert!(cleaned.len() % 2 == 0, "odd hex length");
    (0..cleaned.len() / 2)
        .map(|i| u8::from_str_radix(&cleaned[i * 2..i * 2 + 2], 16).unwrap())
        .collect()
}

/// 合同 §2.5.2 / §4.3 的常量表（写死字面值，防代码常量被顺手改掉）。
#[test]
fn abi_and_status_constants_match_contract() {
    assert_eq!(ABI_MAJOR, 1);
    assert_eq!(ABI_MINOR, 0);
    assert_eq!(ABI_VERSION, 0x0001_0000);
    assert_eq!(((ABI_MAJOR as u32) << 16) | ABI_MINOR as u32, ABI_VERSION);
    assert_eq!(ABI_VERSION_STRING, "1.0\0");

    assert_eq!(STATUS_OK, 0);
    assert_eq!(STATUS_INVALID_ARG, 1);
    assert_eq!(STATUS_BAD_ABI, 2);
    assert_eq!(STATUS_INVALID_HANDLE, 3);
    assert_eq!(STATUS_REENTRANT, 4);
    assert_eq!(STATUS_NOT_OPEN, 5);
    assert_eq!(STATUS_LOAD_ERROR, 6);
    assert_eq!(STATUS_SCRIPT_ERROR, 7);
    assert_eq!(STATUS_OOM, 8);
    assert_eq!(STATUS_POISONED, 9);
    assert_eq!(STATUS_ABORTED, 10);
    assert_eq!(STATUS_PANIC, 11);

    // 与 ERATW_STATUS_* 别名逐值相等（头文件同名宏）。
    assert_eq!(ERATW_STATUS_OK, STATUS_OK);
    assert_eq!(ERATW_STATUS_INVALID_ARG, STATUS_INVALID_ARG);
    assert_eq!(ERATW_STATUS_BAD_ABI, STATUS_BAD_ABI);
    assert_eq!(ERATW_STATUS_INVALID_HANDLE, STATUS_INVALID_HANDLE);
    assert_eq!(ERATW_STATUS_REENTRANT, STATUS_REENTRANT);
    assert_eq!(ERATW_STATUS_NOT_OPEN, STATUS_NOT_OPEN);
    assert_eq!(ERATW_STATUS_LOAD_ERROR, STATUS_LOAD_ERROR);
    assert_eq!(ERATW_STATUS_SCRIPT_ERROR, STATUS_SCRIPT_ERROR);
    assert_eq!(ERATW_STATUS_OOM, STATUS_OOM);
    assert_eq!(ERATW_STATUS_POISONED, STATUS_POISONED);
    assert_eq!(ERATW_STATUS_ABORTED, STATUS_ABORTED);
    assert_eq!(ERATW_STATUS_PANIC, STATUS_PANIC);

    assert_eq!(status_name(0), "ERATW_STATUS_OK");
    assert_eq!(status_name(1), "ERATW_STATUS_INVALID_ARG");
    assert_eq!(status_name(2), "ERATW_STATUS_BAD_ABI");
    assert_eq!(status_name(3), "ERATW_STATUS_INVALID_HANDLE");
    assert_eq!(status_name(4), "ERATW_STATUS_REENTRANT");
    assert_eq!(status_name(5), "ERATW_STATUS_NOT_OPEN");
    assert_eq!(status_name(6), "ERATW_STATUS_LOAD_ERROR");
    assert_eq!(status_name(7), "ERATW_STATUS_SCRIPT_ERROR");
    assert_eq!(status_name(8), "ERATW_STATUS_OOM");
    assert_eq!(status_name(9), "ERATW_STATUS_POISONED");
    assert_eq!(status_name(10), "ERATW_STATUS_ABORTED");
    assert_eq!(status_name(11), "ERATW_STATUS_PANIC");
    assert_eq!(status_name(12), "ERATW_STATUS_UNKNOWN");
    assert_eq!(status_name(-1), "ERATW_STATUS_UNKNOWN");

    // M0 op / 回复 tag 表（合同 §4.3）。
    assert_eq!(OP_LOAD_ARTIFACT, 1);
    assert_eq!(OP_CALL_FUNCTION, 2);
    assert_eq!(OP_STEP, 3);
    assert_eq!(OP_GET_CONSOLE, 4);
    assert_eq!(OP_SET_HEAP_LIMIT, 5);
    assert_eq!(OP_STATS, 6);
    assert_eq!(REPLY_EMPTY, 0);
    assert_eq!(REPLY_LOAD, 1);
    assert_eq!(REPLY_STEP, 2);
    assert_eq!(REPLY_CONSOLE, 3);
    assert_eq!(REPLY_STATS, 4);

    // 枚举值与常量一致。
    assert_eq!(YIELD_RESERVED, 0);
    assert_eq!(YIELD_RETURNED, YieldKind::Returned as u8);
    assert_eq!(YIELD_BUDGET_EXHAUSTED, YieldKind::BudgetExhausted as u8);
    assert_eq!(YIELD_ABORTED, YieldKind::Aborted as u8);
    assert_eq!(YIELD_RETURNED, 1);
    assert_eq!(YIELD_BUDGET_EXHAUSTED, 2);
    assert_eq!(YIELD_ABORTED, 3);
    assert_eq!(VALUE_NONE, ValueKind::None as u8);
    assert_eq!(VALUE_INT, ValueKind::Int as u8);
    assert_eq!(VALUE_NONE, 0);
    assert_eq!(VALUE_INT, 1);
    assert_eq!(PRINT_KIND_TEXT, PrintKind::Text as u8);
    assert_eq!(PRINT_KIND_NEWLINE, PrintKind::Newline as u8);
    assert_eq!(PRINT_KIND_TEXT, 0);
    assert_eq!(PRINT_KIND_NEWLINE, 1);

    // 回复 tag ↔ op 映射。
    assert_eq!(reply_tag_for_op(OP_LOAD_ARTIFACT), Some(REPLY_LOAD));
    assert_eq!(reply_tag_for_op(OP_CALL_FUNCTION), Some(REPLY_STEP));
    assert_eq!(reply_tag_for_op(OP_STEP), Some(REPLY_STEP));
    assert_eq!(reply_tag_for_op(OP_GET_CONSOLE), Some(REPLY_CONSOLE));
    assert_eq!(reply_tag_for_op(OP_SET_HEAP_LIMIT), Some(REPLY_EMPTY));
    assert_eq!(reply_tag_for_op(OP_STATS), Some(REPLY_STATS));
    assert_eq!(reply_tag_for_op(0), None);
    assert_eq!(reply_tag_for_op(7), None);

    assert_eq!(op_name(OP_LOAD_ARTIFACT), "OP_LOAD_ARTIFACT");
    assert_eq!(op_name(OP_CALL_FUNCTION), "OP_CALL_FUNCTION");
    assert_eq!(op_name(OP_STEP), "OP_STEP");
    assert_eq!(op_name(OP_GET_CONSOLE), "OP_GET_CONSOLE");
    assert_eq!(op_name(OP_SET_HEAP_LIMIT), "OP_SET_HEAP_LIMIT");
    assert_eq!(op_name(OP_STATS), "OP_STATS");
    assert_eq!(op_name(99), "OP_UNKNOWN");
    assert_eq!(reply_tag_name(REPLY_EMPTY), "REPLY_EMPTY");
    assert_eq!(reply_tag_name(REPLY_LOAD), "REPLY_LOAD");
    assert_eq!(reply_tag_name(REPLY_STEP), "REPLY_STEP");
    assert_eq!(reply_tag_name(REPLY_CONSOLE), "REPLY_CONSOLE");
    assert_eq!(reply_tag_name(REPLY_STATS), "REPLY_STATS");
    assert_eq!(reply_tag_name(99), "REPLY_UNKNOWN");
}

/// 固定头长度。
#[test]
fn header_sizes_match_contract() {
    assert_eq!(REQUEST_HEADER_LEN, 12);
    assert_eq!(REPLY_HEADER_LEN, 16);
    assert_eq!(EVENT_HEADER_LEN, 8);
    assert_eq!(KERNEL_CONFIG_FIXED_LEN, 17);
    assert_eq!(STEP_REPORT_WIRE_LEN, 26);
    assert_eq!(STATS_WIRE_LEN, 170);
}

/// `Text`：`u32 units_len` + UTF-16LE；含 ASCII / 平假名 / 增补平面代理对 / 孤立高代理。
#[test]
fn golden_text_with_isolated_surrogate() {
    // A, あ, 😀 (D83D DE00), 孤立高代理 D800
    let units: Vec<u16> = vec![0x0041, 0x3042, 0xD83D, 0xDE00, 0xD800];
    let mut out = Vec::new();
    put_text(&mut out, &units).unwrap();
    let expected = unhex("05000000 4100 4230 3dd8 00de 00d8");
    assert_eq!(out, expected);
    assert_eq!(hex(&out), "05000000410042303dd800de00d8");

    let (decoded, next) = get_text(&out, 0).unwrap();
    assert_eq!(decoded, units);
    assert_eq!(next, out.len());

    let mut r = Reader::new(&out);
    assert_eq!(r.read_text_vec().unwrap(), units);
    r.finish().unwrap();
}

/// 孤立低代理、反向代理对（低+高）、连续孤立高代理：任意 `u16` 原样存。
#[test]
fn golden_text_illegal_surrogates_preserved() {
    let units: Vec<u16> = vec![0xDC00, 0xD83D, 0xD800, 0xD800, 0xDFFF, 0x0000, 0xFFFF];
    let mut out = Vec::new();
    put_text(&mut out, &units).unwrap();
    let expected = unhex("07000000 00dc 3dd8 00d8 00d8 ffdf 0000 ffff");
    assert_eq!(out, expected);
    let (decoded, _) = get_text(&out, 0).unwrap();
    assert_eq!(decoded, units);
}

/// 空 `Text` 只有 4 字节零长。
#[test]
fn golden_text_empty() {
    let mut out = Vec::new();
    put_text(&mut out, &[]).unwrap();
    assert_eq!(out, unhex("00000000"));
    let (decoded, next) = get_text(&out, 0).unwrap();
    assert!(decoded.is_empty());
    assert_eq!(next, 4);
}

/// 请求信封：OP_STEP { max_instructions: 7, now_ms: 0x0102030405060708 }。
#[test]
fn golden_request_envelope_op_step() {
    let cmd = Cmd::Step(Step {
        max_instructions: 7,
        now_ms: 0x0102_0304_0506_0708,
    });
    let req = cmd.request().unwrap();
    let bytes = req.encode().unwrap();
    let expected = unhex(
        "0100 0000 03000000 10000000 \
         0700000000000000 0807060504030201",
    );
    assert_eq!(bytes, expected);
    assert_eq!(bytes.len(), REQUEST_HEADER_LEN + 16);
    assert_eq!(Request::decode(&bytes).unwrap(), req);
    assert_eq!(Cmd::decode_request(&bytes).unwrap(), cmd);
}

/// 请求信封：各 op 的头与载荷逐字节。
#[test]
fn golden_requests_all_ops() {
    // OP_LOAD_ARTIFACT：erbc="a.erbc"、meta="b.meta"、stmt_idx="c.idx"
    let load = Cmd::LoadArtifact(LoadArtifact {
        erbc: "a.erbc".encode_utf16().collect(),
        meta: "b.meta".encode_utf16().collect(),
        stmt_idx: "c.idx".encode_utf16().collect(),
    });
    assert_eq!(
        hex(&load.request().unwrap().encode().unwrap()),
        concat!(
            "01000000", "01000000", "2e000000", // hdr: payload_len 46 = (4+12)+(4+12)+(4+10)
            "06000000", "61002e006500720062006300", // "a.erbc"
            "06000000", "62002e006d00650074006100", // "b.meta"
            "05000000", "63002e00690064007800"      // "c.idx"
        )
    );

    // OP_CALL_FUNCTION：name="FOO", max=7, now_ms=9
    let call = Cmd::CallFunction(CallFunction {
        name: "FOO".encode_utf16().collect(),
        max_instructions: 7,
        now_ms: 9,
    });
    assert_eq!(
        hex(&call.request().unwrap().encode().unwrap()),
        concat!(
            "01000000", "02000000", "1a000000", // payload_len 26 = (4+6)+8+8
            "03000000", "46004f004f00",
            "0700000000000000", "0900000000000000"
        )
    );

    // OP_GET_CONSOLE：since_seq=100
    let console = Cmd::GetConsole(GetConsole { since_seq: 100 });
    assert_eq!(
        hex(&console.request().unwrap().encode().unwrap()),
        concat!(
            "01000000", "04000000", "08000000",
            "6400000000000000"
        )
    );

    // OP_SET_HEAP_LIMIT：bytes = 0x0000_0000_4000_0000
    let heap = Cmd::SetHeapLimit(SetHeapLimit {
        bytes: 0x4000_0000,
    });
    assert_eq!(
        hex(&heap.request().unwrap().encode().unwrap()),
        concat!(
            "01000000", "05000000", "08000000",
            "0000004000000000"
        )
    );

    // OP_STATS：空载荷
    assert_eq!(
        hex(&Cmd::Stats.request().unwrap().encode().unwrap()),
        "010000000600000000000000"
    );
}

/// 回复信封：LoadReply { program_id: 42 }，成功。
#[test]
fn golden_reply_envelope_load() {
    let reply = Reply::Load(LoadReply { program_id: 42 });
    let env = reply.envelope().unwrap();
    assert_eq!(env.reply_tag, REPLY_LOAD);
    let bytes = env.encode().unwrap();
    let expected = unhex(
        "00000000 01000000 08000000 00000000 \
         2a00000000000000",
    );
    assert_eq!(bytes, expected);
    assert_eq!(bytes.len(), REPLY_HEADER_LEN + 8);
    let back = ReplyEnvelope::decode(&bytes).unwrap();
    assert_eq!(back, env);
    assert_eq!(Reply::decode(back.reply_tag, &back.reply).unwrap(), reply);
}

/// StepReport：`Returned(true, -2, 7, 3)` 固定 26 字节。
#[test]
fn golden_step_report_returned() {
    let report = StepReport::returned(true, -2, 7, 3);
    assert_eq!(report.yield_kind, YieldKind::Returned);
    assert_eq!(report.value_kind, ValueKind::Int);
    let bytes = report.encode();
    assert_eq!(bytes.len(), STEP_REPORT_WIRE_LEN);
    // 01 01 | fe ff ff ff ff ff ff ff | 07 00×7 | 03 00×7
    assert_eq!(
        hex(&bytes),
        concat!(
            "01", "01",
            "feffffffffffffff",
            "0700000000000000",
            "0300000000000000"
        )
    );
    assert_eq!(StepReport::decode(&bytes).unwrap(), report);
}

/// StepReport：`Returned(false, 0, 1, 2)` / `BudgetExhausted` / `Aborted` 的字节。
#[test]
fn golden_step_report_other_yields() {
    let none = StepReport::returned(false, 0, 1, 2);
    assert_eq!(
        hex(&none.encode()),
        concat!(
            "01", "00", "0000000000000000", "0100000000000000", "0200000000000000"
        )
    );
    let budget = StepReport::budget_exhausted(5, 4);
    assert_eq!(
        hex(&budget.encode()),
        concat!(
            "02", "00", "0000000000000000", "0500000000000000", "0400000000000000"
        )
    );
    let aborted = StepReport::aborted(6, 5);
    assert_eq!(
        hex(&aborted.encode()),
        concat!(
            "03", "00", "0000000000000000", "0600000000000000", "0500000000000000"
        )
    );
    for r in [none, budget, aborted] {
        assert_eq!(StepReport::decode(&r.encode()).unwrap(), r);
    }
}

/// 回复信封：StepReport 的完整回复（status=0, tag=2, len=26, events=0）。
#[test]
fn golden_reply_envelope_step() {
    let env = Reply::Step(StepReport::returned(true, -2, 7, 3))
        .envelope()
        .unwrap();
    assert_eq!(env.reply_tag, REPLY_STEP);
    assert_eq!(
        hex(&env.encode().unwrap()),
        concat!(
            "00000000", "02000000", "1a000000", "00000000",
            "0101", "feffffffffffffff", "0700000000000000", "0300000000000000"
        )
    );
}

/// ConsoleDelta：seq_base=10，两条块（文本"A" + 换行）。
#[test]
fn golden_console_delta() {
    let delta = ConsoleDelta {
        seq_base: 10,
        chunks: vec![
            ConsoleChunk {
                seq: 11,
                kind: PrintKind::Text,
                text: "A".encode_utf16().collect(),
            },
            ConsoleChunk {
                seq: 12,
                kind: PrintKind::Newline,
                text: Vec::new(),
            },
        ],
    };
    let bytes = Reply::Console(delta.clone()).encode_payload().unwrap();
    assert_eq!(
        hex(&bytes),
        concat!(
            "0a00000000000000", // seq_base = 10
            "02000000",         // chunks = 2
            "0b00000000000000", "00", "01000000", "4100",
            "0c00000000000000", "01", "00000000"
        )
    );
    assert_eq!(Reply::decode(REPLY_CONSOLE, &bytes).unwrap(), Reply::Console(delta));
}

/// 空回复 `REPLY_EMPTY`：`OP_SET_HEAP_LIMIT` 回复 `status=0, tag=0, reply_len=0, events=0`（16 字节零）。
#[test]
fn golden_reply_empty() {
    let env = Reply::Empty.envelope().unwrap();
    assert_eq!(env.reply_tag, REPLY_EMPTY);
    assert_eq!(env.encode().unwrap(), vec![0u8; REPLY_HEADER_LEN]);
    assert_eq!(Reply::decode(REPLY_EMPTY, &[]).unwrap(), Reply::Empty);
}

/// 错误回复：`ReplyEnvelope::error(STATUS_NOT_OPEN)` = `05 00 00 00` + 12 字节零。
#[test]
fn golden_error_reply() {
    let env = ReplyEnvelope::error(STATUS_NOT_OPEN);
    assert!(!env.is_ok());
    assert_eq!(
        hex(&env.encode().unwrap()),
        "05000000000000000000000000000000"
    );
    let back = ReplyEnvelope::decode(&env.encode().unwrap()).unwrap();
    assert_eq!(back.status, STATUS_NOT_OPEN);
    assert_eq!(back.reply_tag, 0);
    assert!(back.reply.is_empty());
    assert!(back.events.is_empty());
}

/// drain 信封：`status=OK, reply_tag=0, reply_len=0, events_count=1`，一条事件 tag=7 {AA BB}。
#[test]
fn golden_drain_envelope() {
    let env = ReplyEnvelope::drain(vec![Event::new(7, vec![0xAA, 0xBB])]);
    assert_eq!(
        hex(&env.encode().unwrap()),
        concat!(
            "00000000", "00000000", "00000000", "01000000",
            "07000000", "02000000", "aabb"
        )
    );
    let back = ReplyEnvelope::decode(&env.encode().unwrap()).unwrap();
    assert_eq!(back, env);

    // 空事件批 drain：16 字节零（is_ok 为真）。
    let empty = ReplyEnvelope::drain(Vec::new());
    assert_eq!(empty.encode().unwrap(), vec![0u8; REPLY_HEADER_LEN]);
    assert!(empty.is_ok());
}

/// KernelConfig：log_level=2、heap_soft_limit=0x1122334455667788、window_max_blocks=0x01020304、
/// flags=2、log_path=Some("A")。
#[test]
fn golden_kernel_config() {
    let cfg = KernelConfig {
        log_level: 2,
        heap_soft_limit_bytes: 0x1122_3344_5566_7788,
        window_max_blocks: 0x0102_0304,
        flags: 2,
        log_path: Some(vec![0x0041]),
    };
    let bytes = cfg.encode().unwrap();
    assert_eq!(
        hex(&bytes),
        concat!(
            "02",
            "8877665544332211",
            "04030201",
            "02000000",
            "01",
            "01000000", "4100"
        )
    );
    assert_eq!(KernelConfig::decode(&bytes).unwrap(), cfg);

    let no_path = KernelConfig {
        log_path: None,
        ..KernelConfig::default()
    };
    let bytes = no_path.encode().unwrap();
    assert_eq!(
        hex(&bytes),
        concat!(
            "00",
            "0000000000000000",
            "00000000",
            "00000000",
            "00"
        )
    );
    assert_eq!(KernelConfig::decode(&bytes).unwrap(), no_path);

    // 旧写法（17 字节、无 has_log_path 字节）宽松接受为 None。
    let legacy = &bytes[..KERNEL_CONFIG_FIXED_LEN];
    assert_eq!(legacy.len(), 17);
    assert_eq!(KernelConfig::decode(legacy).unwrap(), no_path);
}

/// KernelStats：170 字节定长布局，逐字段偏移钉死。
#[test]
fn golden_kernel_stats_layout() {
    let mut committed = [0u64; BUDGET_CLASS_COUNT];
    for (i, slot) in committed.iter_mut().enumerate() {
        *slot = 0x100 + i as u64;
    }
    let stats = KernelStats {
        abi_major: 1,
        abi_minor: 0,
        heap_used: 0x1111_2222_3333_4444,
        heap_peak: 0x5555_6666_7777_8888,
        alloc_count: 0x0000_0000_0000_00A1,
        heap_soft_limit: 0x4000_0000,
        class_committed: committed,
        mapped_program_bytes: 0xAA00,
        program_strings_bytes: 0xBB00,
        block_window_bytes: 0xCC00,
        block_blocks: 0x0000_0003,
        variables_bytes: 0xDD00,
        strings_live_bytes: 0xEE00,
        strings_live_count: 0x0000_0000_0000_00F0,
        console_bytes: 0x1234,
        module_bytes: 0x5678,
        poisoned: 1,
        poison_class: 2,
    };
    let bytes = stats.encode();
    assert_eq!(bytes.len(), STATS_WIRE_LEN);
    assert_eq!(bytes.len(), 170);

    // 固定偏移（写死数字，非引用常量）。
    assert_eq!(&bytes[0..2], &1u16.to_le_bytes());
    assert_eq!(&bytes[2..4], &0u16.to_le_bytes());
    assert_eq!(&bytes[4..12], &stats.heap_used.to_le_bytes());
    assert_eq!(&bytes[12..20], &stats.heap_peak.to_le_bytes());
    assert_eq!(&bytes[20..28], &stats.alloc_count.to_le_bytes());
    assert_eq!(&bytes[28..36], &stats.heap_soft_limit.to_le_bytes());
    for (i, slot) in committed.iter().enumerate() {
        let off = 36 + i * 8;
        assert_eq!(&bytes[off..off + 8], &slot.to_le_bytes(), "class_committed[{i}]");
    }
    assert_eq!(&bytes[100..108], &stats.mapped_program_bytes.to_le_bytes());
    assert_eq!(&bytes[108..116], &stats.program_strings_bytes.to_le_bytes());
    assert_eq!(&bytes[116..124], &stats.block_window_bytes.to_le_bytes());
    assert_eq!(&bytes[124..128], &stats.block_blocks.to_le_bytes());
    assert_eq!(&bytes[128..136], &stats.variables_bytes.to_le_bytes());
    assert_eq!(&bytes[136..144], &stats.strings_live_bytes.to_le_bytes());
    assert_eq!(&bytes[144..152], &stats.strings_live_count.to_le_bytes());
    assert_eq!(&bytes[152..160], &stats.console_bytes.to_le_bytes());
    assert_eq!(&bytes[160..168], &stats.module_bytes.to_le_bytes());
    assert_eq!(bytes[168], 1);
    assert_eq!(bytes[169], 2);
    assert_eq!(&bytes[168..170], &[1u8, 2u8]);

    assert_eq!(KernelStats::decode(&bytes).unwrap(), stats);

    // Default：abi 为当前 1.0，其余为 0。
    let d = KernelStats::default();
    assert_eq!(d.abi_major, 1);
    assert_eq!(d.abi_minor, 0);
    assert!(!d.is_poisoned());
    let dv = d.encode();
    assert_eq!(dv.len(), 170);
    assert_eq!(&dv[0..4], &[1u8, 0, 0, 0]);
    assert!(dv[4..].iter().all(|b| *b == 0));
    assert_eq!(KernelStats::decode(&dv).unwrap(), d);

    // BudgetClass 顺序（合同 §2.6.1 固定）。
    assert_eq!(
        BUDGET_CLASS_NAMES,
        [
            "ProgramResident",
            "BlockWindow",
            "Variables",
            "Strings",
            "Console",
            "Modules",
            "Saves",
            "Media"
        ]
    );
    assert_eq!(budget_class_name(BUDGET_CLASS_PROGRAM_RESIDENT), Some("ProgramResident"));
    assert_eq!(budget_class_name(BUDGET_CLASS_BLOCK_WINDOW), Some("BlockWindow"));
    assert_eq!(budget_class_name(BUDGET_CLASS_VARIABLES), Some("Variables"));
    assert_eq!(budget_class_name(BUDGET_CLASS_STRINGS), Some("Strings"));
    assert_eq!(budget_class_name(BUDGET_CLASS_CONSOLE), Some("Console"));
    assert_eq!(budget_class_name(BUDGET_CLASS_MODULES), Some("Modules"));
    assert_eq!(budget_class_name(BUDGET_CLASS_SAVES), Some("Saves"));
    assert_eq!(budget_class_name(BUDGET_CLASS_MEDIA), Some("Media"));
    assert_eq!(budget_class_name(8), None);
}

/// 完整 `OP_STATS` 回复信封的字节骨架（头 + 170 字节 stats）。
#[test]
fn golden_stats_reply_envelope() {
    let env = Reply::Stats(KernelStats::default()).envelope().unwrap();
    let bytes = env.encode().unwrap();
    assert_eq!(bytes.len(), REPLY_HEADER_LEN + STATS_WIRE_LEN);
    assert_eq!(
        hex(&bytes[..16]),
        concat!(
            "00000000", // status OK
            "04000000", // reply_tag REPLY_STATS
            "aa000000", // reply_len = 170
            "00000000"  // events = 0
        )
    );
    let back = ReplyEnvelope::decode(&bytes).unwrap();
    assert_eq!(
        Reply::decode(back.reply_tag, &back.reply).unwrap(),
        Reply::Stats(KernelStats::default())
    );
}
