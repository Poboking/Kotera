//! round-trip：所有 wire 结构 编码→解码 相等；`PageBuf` 与 `Vec<u8>` 产出逐字节相同。

use eratw_kernel_wire::*;

fn sample_texts() -> Vec<Vec<u16>> {
    vec![
        Vec::new(),
        "HELLO".encode_utf16().collect(),
        "あいうえお".encode_utf16().collect(),
        // 增补平面（合法代理对）
        "😀𠮷".encode_utf16().collect(),
        // 孤立高代理 / 孤立低代理 / 反向代理对 / 连续孤立
        vec![0xD800],
        vec![0xDC00],
        vec![0xDFFF, 0x8000],
        vec![0xD83D, 0xD83D, 0xDE00],
        vec![0x0000, 0xFFFF, 0xFFFD, 0xFEFF],
    ]
}

fn sample_stats() -> KernelStats {
    let mut committed = [0u64; BUDGET_CLASS_COUNT];
    for (i, slot) in committed.iter_mut().enumerate() {
        *slot = 1000 + i as u64 * 7;
    }
    KernelStats {
        abi_major: ABI_MAJOR,
        abi_minor: ABI_MINOR,
        heap_used: 123_456,
        heap_peak: 999_999,
        alloc_count: 42,
        heap_soft_limit: 64 << 20,
        class_committed: committed,
        mapped_program_bytes: 5_000_000,
        program_strings_bytes: 300_000,
        block_window_bytes: 4096,
        block_blocks: 3,
        variables_bytes: 128_000,
        strings_live_bytes: 20_000,
        strings_live_count: 17,
        console_bytes: 8192,
        module_bytes: 77,
        poisoned: 1,
        poison_class: BUDGET_CLASS_MEDIA as u8,
    }
}

fn sample_cmds() -> Vec<Cmd> {
    let mut cmds = Vec::new();
    for t in sample_texts() {
        cmds.push(Cmd::LoadArtifact(LoadArtifact {
            erbc: t.clone(),
            meta: vec![0x0041],
            stmt_idx: t.clone(),
        }));
        cmds.push(Cmd::CallFunction(CallFunction {
            name: t,
            max_instructions: u64::MAX,
            now_ms: 0x0102_0304_0506_0708,
        }));
    }
    cmds.push(Cmd::Step(Step {
        max_instructions: 0,
        now_ms: 1,
    }));
    cmds.push(Cmd::Step(Step {
        max_instructions: 7,
        now_ms: 0,
    }));
    cmds.push(Cmd::GetConsole(GetConsole { since_seq: 0 }));
    cmds.push(Cmd::GetConsole(GetConsole { since_seq: u64::MAX }));
    cmds.push(Cmd::SetHeapLimit(SetHeapLimit { bytes: 0 }));
    cmds.push(Cmd::SetHeapLimit(SetHeapLimit {
        bytes: 1 << 50,
    }));
    cmds.push(Cmd::Stats);
    cmds
}

fn sample_replies() -> Vec<Reply> {
    let mut replies = vec![Reply::Empty];
    replies.push(Reply::Load(LoadReply { program_id: 0 }));
    replies.push(Reply::Load(LoadReply {
        program_id: u64::MAX - 1,
    }));
    for (has, int) in [(false, 0i64), (true, 0), (true, -1), (true, i64::MIN), (true, i64::MAX)] {
        replies.push(Reply::Step(StepReport::returned(has, int, 7, 9)));
    }
    replies.push(Reply::Step(StepReport::budget_exhausted(0, 1)));
    replies.push(Reply::Step(StepReport::aborted(u64::MAX, 0)));

    let texts = sample_texts();
    let mut chunks = Vec::new();
    let mut seq = 0u64;
    for (i, t) in texts.iter().enumerate() {
        chunks.push(ConsoleChunk {
            seq,
            kind: if i % 2 == 0 {
                PrintKind::Text
            } else {
                PrintKind::Newline
            },
            text: t.clone(),
        });
        seq += 1;
    }
    replies.push(Reply::Console(ConsoleDelta {
        seq_base: 0,
        chunks: Vec::new(),
    }));
    replies.push(Reply::Console(ConsoleDelta {
        seq_base: 100,
        chunks,
    }));
    replies.push(Reply::Stats(sample_stats()));
    replies.push(Reply::Stats(KernelStats::default()));
    replies
}

#[test]
fn text_roundtrip_preserves_every_unit() {
    for units in sample_texts() {
        let mut bytes = Vec::new();
        put_text(&mut bytes, &units).unwrap();
        assert_eq!(bytes.len(), 4 + units.len() * 2);
        let (back, next) = get_text(&bytes, 0).unwrap();
        assert_eq!(back, units);
        assert_eq!(next, bytes.len());

        let mut r = Reader::new(&bytes);
        let mut out = vec![0xBEEF]; // read_text 先清空再写
        r.read_text(&mut out).unwrap();
        assert_eq!(out, units);
        r.finish().unwrap();
    }
}

#[test]
fn text_roundtrip_long() {
    // 跨内部 256 单元写块：3000 个单元，含环绕的孤立代理。
    let units: Vec<u16> = (0..3000u32)
        .map(|i| match i % 7 {
            0 => 0xD800 + (i % 0x400) as u16,
            1 => 0xDC00 + (i % 0x400) as u16,
            2 => 0x3042,
            _ => (i % 0x80) as u16,
        })
        .collect();
    let mut bytes = Vec::new();
    put_text(&mut bytes, &units).unwrap();
    assert_eq!(bytes.len(), 4 + 6000);
    let (back, _) = get_text(&bytes, 0).unwrap();
    assert_eq!(back, units);
}

#[test]
fn cmd_roundtrip_all() {
    for cmd in sample_cmds() {
        let payload = cmd.encode_payload().unwrap();
        assert_eq!(Cmd::decode(cmd.op(), &payload).unwrap(), cmd);

        let req = cmd.request().unwrap();
        assert_eq!(req.op, cmd.op());
        assert_eq!(req.abi_major, ABI_MAJOR);
        assert_eq!(req.abi_minor, ABI_MINOR);
        let bytes = req.encode().unwrap();
        assert_eq!(Request::decode(&bytes).unwrap(), req);
        assert_eq!(Request::decode_checked(&bytes).unwrap(), req);
        assert_eq!(Cmd::decode_request(&bytes).unwrap(), cmd);
    }
}

#[test]
fn reply_roundtrip_all() {
    for reply in sample_replies() {
        let payload = reply.encode_payload().unwrap();
        assert_eq!(Reply::decode(reply.tag(), &payload).unwrap(), reply);

        let env = reply.envelope().unwrap();
        assert_eq!(env.status, STATUS_OK);
        assert_eq!(env.reply_tag, reply.tag());
        assert!(env.events.is_empty());
        let bytes = env.encode().unwrap();
        let back = ReplyEnvelope::decode(&bytes).unwrap();
        assert_eq!(back, env);
        assert!(back.is_ok());
        assert_eq!(Reply::decode(back.reply_tag, &back.reply).unwrap(), reply);
    }
}

#[test]
fn reply_envelope_with_events_roundtrip() {
    let events = vec![
        Event::new(0, Vec::new()),
        Event::new(1, vec![0x00]),
        Event::new(0xDEAD_BEEF, (0u8..=255).collect()),
    ];
    let env = ReplyEnvelope::ok_with_events(REPLY_LOAD, 5u64.to_le_bytes().to_vec(), events);
    let bytes = env.encode().unwrap();
    assert_eq!(ReplyEnvelope::decode(&bytes).unwrap(), env);

    let drained = ReplyEnvelope::drain(env.events.clone());
    let bytes = drained.encode().unwrap();
    let back = ReplyEnvelope::decode(&bytes).unwrap();
    assert_eq!(back, drained);
    assert!(back.is_ok());
    assert_eq!(back.reply_tag, 0);
    assert!(back.reply.is_empty());
    assert_eq!(back.events.len(), 3);
}

#[test]
fn kernel_config_roundtrip() {
    let configs = vec![
        KernelConfig::default(),
        KernelConfig {
            log_level: 3,
            heap_soft_limit_bytes: 33_554_432,
            window_max_blocks: 8,
            flags: 0xFFFF_FFFF,
            log_path: Some("logs/kernel.log".encode_utf16().collect()),
        },
        KernelConfig {
            log_level: 0,
            heap_soft_limit_bytes: u64::MAX,
            window_max_blocks: u32::MAX,
            flags: 0,
            log_path: Some(vec![0xD800, 0xDC00, 0xD800]),
        },
        KernelConfig {
            log_level: 1,
            heap_soft_limit_bytes: 0,
            window_max_blocks: 0,
            flags: 1,
            log_path: Some(Vec::new()),
        },
    ];
    for cfg in configs {
        let bytes = cfg.encode().unwrap();
        assert_eq!(KernelConfig::decode(&bytes).unwrap(), cfg);
    }
}

#[test]
fn stats_roundtrip() {
    for stats in [KernelStats::default(), sample_stats()] {
        let bytes = stats.encode();
        assert_eq!(bytes.len(), STATS_WIRE_LEN);
        assert_eq!(KernelStats::decode(&bytes).unwrap(), stats);
    }
}

#[test]
fn step_report_roundtrip_matrix() {
    for y in [
        YieldKind::Returned,
        YieldKind::BudgetExhausted,
        YieldKind::Aborted,
    ] {
        for v in [ValueKind::None, ValueKind::Int] {
            let report = StepReport {
                yield_kind: y,
                value_kind: v,
                int: -123456789,
                executed: 99,
                console_seq: 100,
            };
            let bytes = report.encode();
            assert_eq!(bytes.len(), STEP_REPORT_WIRE_LEN);
            assert_eq!(StepReport::decode(&bytes).unwrap(), report);
        }
    }
    assert_eq!(YieldKind::from_u8(1).unwrap().to_u8(), 1);
    assert_eq!(ValueKind::from_u8(0).unwrap().to_u8(), 0);
    assert_eq!(PrintKind::from_u8(1).unwrap().to_u8(), 1);
}

// ---------------------------------------------------------------------------
// PageBuf（分页缓冲）/ WireOut 一致性
// ---------------------------------------------------------------------------

#[test]
fn page_buf_basics() {
    let mut buf = PageBuf::new(4);
    assert_eq!(buf.page_size(), 4);
    assert!(buf.is_empty());
    assert_eq!(buf.len(), 0);
    assert_eq!(buf.page_count(), 0);

    buf.extend_from_slice(b"ab");
    assert_eq!(buf.page_count(), 1);
    assert_eq!(buf.page(0), Some(&b"ab"[..]));
    buf.extend_from_slice(b"cdefg");
    assert_eq!(buf.len(), 7);
    assert_eq!(buf.page_count(), 2);
    assert_eq!(buf.page(0), Some(&b"abcd"[..]));
    assert_eq!(buf.page(1), Some(&b"efg"[..]));
    assert_eq!(buf.page(2), None);
    assert_eq!(buf.copy_to_vec(), b"abcdefg");
    assert_eq!(buf.copy_range(0, 7), b"abcdefg");
    assert_eq!(buf.copy_range(3, 2), b"de");
    assert_eq!(buf.copy_range(6, 100), b"g");
    assert_eq!(buf.copy_range(7, 1), b"");
    assert_eq!(buf.copy_range(100, 1), b"");
    assert_eq!(buf.copy_range(0, 0), b"");

    let pages: Vec<&[u8]> = buf.pages().collect();
    assert_eq!(pages, vec![&b"abcd"[..], &b"efg"[..]]);

    buf.push(b'h');
    assert_eq!(buf.copy_to_vec(), b"abcdefgh");
    assert_eq!(buf.page_count(), 2);

    buf.clear();
    assert!(buf.is_empty());
    assert_eq!(buf.page_count(), 0);
    buf.extend_from_slice(b"xyz");
    assert_eq!(buf.copy_to_vec(), b"xyz");

    // page_size=0 归一到 1，不卡死。
    let mut z = PageBuf::new(0);
    assert_eq!(z.page_size(), 1);
    z.extend_from_slice(b"abc");
    assert_eq!(z.page_count(), 3);
    assert_eq!(z.copy_to_vec(), b"abc");
    assert_eq!(Vec::<u8>::from(z), b"abc");
    assert_eq!(PageBuf::default().page_size(), PageBuf::DEFAULT_PAGE_SIZE);
}

#[test]
fn page_buf_default_page_size_spans_pages() {
    let mut buf = PageBuf::with_default_page_size();
    let data: Vec<u8> = (0..(PageBuf::DEFAULT_PAGE_SIZE * 2 + 123))
        .map(|i| (i % 251) as u8)
        .collect();
    buf.extend_from_slice(&data);
    assert_eq!(buf.len(), data.len());
    assert_eq!(buf.page_count(), 3);
    assert_eq!(buf.page(0).unwrap().len(), PageBuf::DEFAULT_PAGE_SIZE);
    assert_eq!(buf.page(1).unwrap().len(), PageBuf::DEFAULT_PAGE_SIZE);
    assert_eq!(buf.page(2).unwrap().len(), 123);
    assert_eq!(buf.copy_to_vec(), data);
    // 分页边界上的区间拷贝
    let start = PageBuf::DEFAULT_PAGE_SIZE - 2;
    assert_eq!(
        buf.copy_range(start, 5),
        &data[start..start + 5],
        "range across page boundary"
    );
}

#[test]
fn encode_into_page_buf_matches_vec_for_every_message() {
    for cmd in sample_cmds() {
        let req = cmd.request().unwrap();
        let vec_bytes = req.encode().unwrap();
        let mut paged = PageBuf::new(7);
        req.encode_into(&mut paged).unwrap();
        assert_eq!(paged.copy_to_vec(), vec_bytes);
    }
    for reply in sample_replies() {
        let env = reply.envelope().unwrap();
        let vec_bytes = env.encode().unwrap();
        for page_size in [1usize, 3, 7, 64, 4096] {
            let mut paged = PageBuf::new(page_size);
            env.encode_into(&mut paged).unwrap();
            assert_eq!(paged.copy_to_vec(), vec_bytes, "page_size={page_size}");
            assert_eq!(paged.len(), vec_bytes.len());
        }
    }
    // Request 直接写进 PageBuf
    let req = Cmd::Step(Step {
        max_instructions: 7,
        now_ms: 1,
    })
    .request()
    .unwrap();
    let mut paged = PageBuf::new(5);
    req.encode_into(&mut paged).unwrap();
    assert_eq!(paged.copy_to_vec(), req.encode().unwrap());
}

#[test]
fn wire_out_for_mut_ref_and_blob_seq() {
    let mut inner: Vec<u8> = Vec::new();
    {
        let r = &mut inner;
        r.put_u8(1);
        r.put_u16(0x0203);
        r.put_u32(0x0405_0607);
        r.put_u64(0x0809_0A0B_0C0D_0E0F);
        r.put_i32(-1);
        r.put_i64(-2);
    }
    let mut expected = Vec::new();
    expected.push(1u8);
    expected.extend_from_slice(&0x0203u16.to_le_bytes());
    expected.extend_from_slice(&0x0405_0607u32.to_le_bytes());
    expected.extend_from_slice(&0x0809_0A0B_0C0D_0E0Fu64.to_le_bytes());
    expected.extend_from_slice(&(-1i32).to_le_bytes());
    expected.extend_from_slice(&(-2i64).to_le_bytes());
    assert_eq!(inner, expected);

    // Bytes = u32 len + raw
    let mut out = Vec::new();
    put_blob(&mut out, b"abc").unwrap();
    assert_eq!(out, vec![3, 0, 0, 0, b'a', b'b', b'c']);
    let mut r = Reader::new(&out);
    assert_eq!(r.read_blob().unwrap(), b"abc");
    r.finish().unwrap();

    // Seq 计数
    let mut out = Vec::new();
    put_seq_len(&mut out, 2, "test.seq").unwrap();
    assert_eq!(out, 2u32.to_le_bytes());
    let mut r = Reader::new(&out);
    assert_eq!(r.read_u32().unwrap(), 2);
    // sub_reader
    let mut r = Reader::new(&[1, 2, 3, 4, 5]);
    let mut sub = r.sub_reader(3).unwrap();
    assert_eq!(sub.read_u8().unwrap(), 1);
    assert_eq!(sub.remaining(), 2);
    sub.finish().unwrap_err();
    assert_eq!(r.position(), 3);
    assert_eq!(r.read_bytes(2).unwrap(), &[4, 5]);
    r.finish().unwrap();
}
