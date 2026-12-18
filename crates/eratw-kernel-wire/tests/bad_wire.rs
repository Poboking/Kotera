//! 坏数据：非法 UTF-16 单元的容纳语义、截断、长度溢出（超长声明）、尾随字节、
//! 未知 tag/op、ABI 不匹配与状态码映射。

use eratw_kernel_wire::*;

fn le32(v: u32) -> Vec<u8> {
    v.to_le_bytes().to_vec()
}

/// 合法 Text 的「装载» 字节：文本 wire 长 = 4 + 2*units。
#[test]
fn illegal_utf16_units_are_stored_verbatim_not_rejected() {
    // wire 层不校验 UTF-16：孤立代理与反向代理对都原样往返（PoC 结论 8）。
    let units: Vec<u16> = vec![0xD800, 0xDC00, 0xDFFF, 0xD83D, 0xDE00, 0xD800];
    let mut bytes = Vec::new();
    put_text(&mut bytes, &units).unwrap();
    // 末 12 字节就是 UTF-16LE 原样字节（D800→00 D8, DC00→00 DC, …）
    assert_eq!(
        &bytes[4..],
        &[0x00, 0xD8, 0x00, 0xDC, 0xFF, 0xDF, 0x3D, 0xD8, 0x00, 0xDE, 0x00, 0xD8]
    );
    let (back, _) = get_text(&bytes, 0).unwrap();
    assert_eq!(back, units);

    // 同一字节串装进 Cmd::CallFunction 名（经完整信封）也原样回来。
    let cmd = Cmd::CallFunction(CallFunction {
        name: units.clone(),
        max_instructions: 1,
        now_ms: 2,
    });
    let wire = cmd.request().unwrap().encode().unwrap();
    assert_eq!(Cmd::decode_request(&wire).unwrap(), cmd);
}

#[test]
fn truncated_reader_fixed_reads() {
    // 读 u8 空缓冲
    assert_eq!(
        Reader::new(&[]).read_u8().unwrap_err(),
        WireError::Truncated { at: 0, need: 1, have: 0 }
    );
    // 读 u16 只剩 1 字节
    assert_eq!(
        Reader::new(&[0xAA]).read_u16().unwrap_err(),
        WireError::Truncated { at: 0, need: 2, have: 1 }
    );
    // 读 u32 只剩 3 字节
    assert_eq!(
        Reader::new(&[1, 2, 3]).read_u32().unwrap_err(),
        WireError::Truncated { at: 0, need: 4, have: 3 }
    );
    // 读 u64 只剩 7 字节
    assert_eq!(
        Reader::new(&[0; 7]).read_u64().unwrap_err(),
        WireError::Truncated { at: 0, need: 8, have: 7 }
    );
    // 游标在中间时 at 指向当前偏移
    let mut r = Reader::new(&[1, 2, 3]);
    r.read_u8().unwrap();
    assert_eq!(
        r.read_u32().unwrap_err(),
        WireError::Truncated { at: 1, need: 4, have: 2 }
    );
    // read_bytes 不足
    let mut r = Reader::new(&[1, 2, 3]);
    assert_eq!(
        r.read_bytes(4).unwrap_err(),
        WireError::Truncated { at: 0, need: 4, have: 3 }
    );
    // get_text 偏移越界
    assert!(matches!(get_text(&[0u8; 4], 5), Err(WireError::Truncated { .. })));
}

#[test]
fn truncated_envelopes() {
    // 请求头 12 字节：0..11 全截断；失败偏移随已读字段前移（4 字节 ABI 后失败于偏移 8 等）
    for n in 0..REQUEST_HEADER_LEN {
        let err = Request::decode(&vec![0u8; n]).unwrap_err();
        match err {
            WireError::Truncated { at, need, have } => {
                assert!(at <= n, "n={n}: {err:?}");
                assert_eq!(have, n - at, "n={n}: {err:?}");
                assert!(need > have, "n={n}: {err:?}");
            }
            other => panic!("unexpected {other:?}"),
        }
    }
    // 请求头后半（读完 abi/op 后缺 payload_len）
    // abi 4 字节 + op 4 字节，缺 1 字节的 payload_len
    let err = Request::decode(&[1, 0, 0, 0, 3, 0, 0, 0, 0x10, 0, 0]).unwrap_err();
    assert_eq!(err, WireError::Truncated { at: 8, need: 4, have: 3 });

    // 回复头 16 字节：0..15 全截断
    for n in 0..REPLY_HEADER_LEN {
        let err = ReplyEnvelope::decode(&vec![0u8; n]).unwrap_err();
        assert!(matches!(err, WireError::Truncated { .. }), "n={n}: {err:?}");
    }
    // 回复头满但 reply_len 声称 8 却无 reply 字节
    let mut hdr = Vec::new();
    hdr.extend_from_slice(&0i32.to_le_bytes());
    hdr.extend_from_slice(&REPLY_LOAD.to_le_bytes());
    hdr.extend_from_slice(&8u32.to_le_bytes());
    hdr.extend_from_slice(&0u32.to_le_bytes());
    assert_eq!(
        ReplyEnvelope::decode(&hdr).unwrap_err(),
        WireError::LengthOverflow { at: 8, declared: 8, available: 0 }
    );
    // 有 reply 但短 1 字节
    hdr.extend_from_slice(&[0u8; 7]);
    assert_eq!(
        ReplyEnvelope::decode(&hdr).unwrap_err(),
        WireError::LengthOverflow { at: 8, declared: 8, available: 7 }
    );
}

#[test]
fn overlong_declared_lengths_do_not_allocate() {
    // Text 声明 units=0xFFFFFFFF（需 8.59 GB）但只有 1 字节 → LengthOverflow，而不是尝试分配。
    let mut buf = le32(u32::MAX);
    buf.push(0x41);
    let err = get_text(&buf, 0).unwrap_err();
    assert_eq!(
        err,
        WireError::LengthOverflow { at: 0, declared: (u32::MAX as u64) * 2, available: 1 }
    );

    // Text 声明 units=1，但体只有 1 字节（奇数尾）：declared 2 > available 1。
    let mut odd = le32(1);
    odd.push(0x41);
    assert_eq!(
        get_text(&odd, 0).unwrap_err(),
        WireError::LengthOverflow { at: 0, declared: 2, available: 1 }
    );

    // Text 声明 units=0x8000_0000 → 字节数 4 GiB > 64 位 usize 可检查；同样先拒。
    let big = le32(0x8000_0000);
    assert!(matches!(
        get_text(&big, 0).unwrap_err(),
        WireError::LengthOverflow { declared: 0x1_0000_0000, available: 0, .. }
    ));

    // Bytes/Blob 声明 u32::MAX 长度，无字节 → LengthOverflow。
    let blob_hdr = le32(u32::MAX);
    let mut r = Reader::new(&blob_hdr);
    assert_eq!(
        r.read_blob().unwrap_err(),
        WireError::LengthOverflow { at: 0, declared: u32::MAX as u64, available: 0 }
    );

    // 请求信封 payload_len = u32::MAX 但无 payload。
    let mut req = Vec::new();
    req.extend_from_slice(&1u16.to_le_bytes());
    req.extend_from_slice(&0u16.to_le_bytes());
    req.extend_from_slice(&OP_STATS.to_le_bytes());
    req.extend_from_slice(&u32::MAX.to_le_bytes());
    assert_eq!(
        Request::decode(&req).unwrap_err(),
        WireError::LengthOverflow { at: 8, declared: u32::MAX as u64, available: 0 }
    );

    // 事件批 events_count = u32::MAX 但无事件：预分配按剩余/8 夹住，立刻 Truncated。
    let mut reply = Vec::new();
    reply.extend_from_slice(&0i32.to_le_bytes());
    reply.extend_from_slice(&0u32.to_le_bytes());
    reply.extend_from_slice(&0u32.to_le_bytes());
    reply.extend_from_slice(&u32::MAX.to_le_bytes());
    assert!(matches!(
        ReplyEnvelope::decode(&reply).unwrap_err(),
        WireError::Truncated { .. }
    ));

    // 单事件 ev_len 声明 100 但只剩 2 字节 → LengthOverflow(at=事件头 ev_len 偏移)。
    let mut ev = reply.clone();
    ev[12..16].copy_from_slice(&1u32.to_le_bytes());
    ev.extend_from_slice(&7u32.to_le_bytes());
    ev.extend_from_slice(&100u32.to_le_bytes());
    ev.extend_from_slice(&[0xAA, 0xBB]);
    // 头 16 字节后是事件头 8 字节（tag@16, len@20），ev_len 字段偏移 20。
    let err = ReplyEnvelope::decode(&ev).unwrap_err();
    assert_eq!(
        err,
        WireError::LengthOverflow { at: 20, declared: 100, available: 2 }
    );

    // ConsoleDelta chunks_count = u32::MAX 但无块：不按 count 预分配，直接 Truncated。
    let mut delta = Vec::new();
    delta.extend_from_slice(&0u64.to_le_bytes());
    delta.extend_from_slice(&u32::MAX.to_le_bytes());
    assert!(matches!(
        ConsoleDelta::decode(&delta).unwrap_err(),
        WireError::Truncated { .. }
    ));
}

#[test]
fn trailing_bytes_are_rejected() {
    // 信封尾部多 1 字节
    let good = Cmd::Stats.request().unwrap().encode().unwrap();
    let mut extra = good.clone();
    extra.push(0);
    assert_eq!(
        Request::decode(&extra).unwrap_err(),
        WireError::TrailingBytes { at: good.len(), extra: 1 }
    );

    // 回复尾部多 2 字节
    let env = ReplyEnvelope::ok(REPLY_EMPTY, Vec::new());
    let mut extra = env.encode().unwrap();
    extra.extend_from_slice(&[0xAA, 0xBB]);
    assert_eq!(
        ReplyEnvelope::decode(&extra).unwrap_err(),
        WireError::TrailingBytes { at: REPLY_HEADER_LEN, extra: 2 }
    );

    // 载荷尾部多字节：Step 载荷 17 字节
    let mut step = Cmd::Step(Step {
        max_instructions: 1,
        now_ms: 2,
    })
    .encode_payload()
    .unwrap();
    step.push(0xFF);
    assert_eq!(
        Step::decode(&step).unwrap_err(),
        WireError::TrailingBytes { at: 16, extra: 1 }
    );
    assert_eq!(
        Cmd::decode(OP_STEP, &step).unwrap_err(),
        WireError::TrailingBytes { at: 16, extra: 1 }
    );

    // OP_STATS 只接受空载荷
    assert_eq!(
        Cmd::decode(OP_STATS, &[0]).unwrap_err(),
        WireError::TrailingBytes { at: 0, extra: 1 }
    );

    // REPLY_EMPTY 只接受空载荷
    assert_eq!(
        Reply::decode(REPLY_EMPTY, &[0]).unwrap_err(),
        WireError::TrailingBytes { at: 0, extra: 1 }
    );

    // StepReport 多 1 字节
    let mut sr = StepReport::returned(true, 1, 2, 3).encode();
    sr.push(0);
    assert_eq!(
        StepReport::decode(&sr).unwrap_err(),
        WireError::TrailingBytes { at: 26, extra: 1 }
    );
    // LoadReply 多 1 字节
    assert_eq!(
        LoadReply::decode(&[0u8; 9]).unwrap_err(),
        WireError::TrailingBytes { at: 8, extra: 1 }
    );
    // KernelStats 多 1 字节
    let mut stats = KernelStats::default().encode();
    stats.push(0);
    assert_eq!(
        KernelStats::decode(&stats).unwrap_err(),
        WireError::TrailingBytes { at: 170, extra: 1 }
    );
    // KernelConfig 多 1 字节（无 path 时 presence=0 后多出的字节）
    let mut cfg = KernelConfig::default().encode().unwrap();
    cfg.push(0);
    assert_eq!(
        KernelConfig::decode(&cfg).unwrap_err(),
        WireError::TrailingBytes { at: 18, extra: 1 }
    );
    // Text 之后检查 reader 尾部
    let mut bytes = Vec::new();
    put_text(&mut bytes, &[0x41]).unwrap();
    bytes.push(0);
    let mut r = Reader::new(&bytes);
    r.read_text_vec().unwrap();
    assert_eq!(
        r.finish().unwrap_err(),
        WireError::TrailingBytes { at: 6, extra: 1 }
    );
}

#[test]
fn unknown_tags_and_ops_are_invalid_arg() {
    // 未知 op
    assert_eq!(
        Cmd::decode(0, &[]).unwrap_err(),
        WireError::UnknownOp { op: 0 }
    );
    assert_eq!(
        Cmd::decode(7, &[]).unwrap_err(),
        WireError::UnknownOp { op: 7 }
    );
    assert_eq!(
        Cmd::decode(u32::MAX, &[]).unwrap_err(),
        WireError::UnknownOp { op: u32::MAX }
    );
    // 未知 op 经完整请求信封
    let req = Request::with_abi(ABI_MAJOR, ABI_MINOR, 99, vec![]).encode().unwrap();
    assert_eq!(
        Cmd::decode_request(&req).unwrap_err(),
        WireError::UnknownOp { op: 99 }
    );

    // yield_kind: 0 保留、4、255 都拒
    for bad in [0u8, 4, 255] {
        let mut bytes = StepReport::returned(true, 1, 2, 3).encode();
        bytes[0] = bad;
        assert_eq!(
            StepReport::decode(&bytes).unwrap_err(),
            WireError::InvalidTag { field: "StepReport.yield_kind", value: bad as u32 }
        );
        assert_eq!(
            YieldKind::from_u8(bad).unwrap_err(),
            WireError::InvalidTag { field: "StepReport.yield_kind", value: bad as u32 }
        );
    }
    // value_kind: 2.. 拒
    for bad in [2u8, 3, 255] {
        let mut bytes = StepReport::returned(true, 1, 2, 3).encode();
        bytes[1] = bad;
        assert_eq!(
            StepReport::decode(&bytes).unwrap_err(),
            WireError::InvalidTag { field: "StepReport.value_kind", value: bad as u32 }
        );
    }
    // chunk kind: 2 拒
    for bad in [2u8, 255] {
        let mut bytes = Vec::new();
        bytes.extend_from_slice(&0u64.to_le_bytes());
        bytes.extend_from_slice(&1u32.to_le_bytes());
        bytes.extend_from_slice(&0u64.to_le_bytes());
        bytes.push(bad);
        bytes.extend_from_slice(&0u32.to_le_bytes());
        assert_eq!(
            ConsoleDelta::decode(&bytes).unwrap_err(),
            WireError::InvalidTag { field: "ConsoleChunk.kind", value: bad as u32 }
        );
    }
    // 未知 reply_tag
    assert_eq!(
        Reply::decode(5, &[]).unwrap_err(),
        WireError::InvalidTag { field: "reply_tag", value: 5 }
    );
    assert!(matches!(
        Reply::decode(999, &[]).unwrap_err(),
        WireError::InvalidTag { field: "reply_tag", .. }
    ));
    // KernelConfig.has_log_path 非 0/1
    let mut cfg = KernelConfig::default().encode().unwrap();
    cfg[17] = 2;
    assert_eq!(
        KernelConfig::decode(&cfg).unwrap_err(),
        WireError::InvalidTag { field: "KernelConfig.has_log_path", value: 2 }
    );
}

#[test]
fn truncated_payloads_per_struct() {
    // Step 载荷 0..16 字节
    for n in 0..16 {
        let err = Step::decode(&vec![0u8; n]).unwrap_err();
        assert!(matches!(err, WireError::Truncated { .. }), "Step n={n}: {err:?}");
        assert_eq!(err.status_code(), STATUS_INVALID_ARG);
    }
    // StepReport 0..26
    for n in 0..26 {
        let err = StepReport::decode(&vec![0u8; n]).unwrap_err();
        assert!(matches!(err, WireError::Truncated { .. }), "StepReport n={n}: {err:?}");
    }
    // LoadReply 0..8
    for n in 0..8 {
        assert!(matches!(
            LoadReply::decode(&vec![0u8; n]).unwrap_err(),
            WireError::Truncated { .. }
        ));
    }
    // KernelStats 0..170
    for n in 0..STATS_WIRE_LEN {
        let err = KernelStats::decode(&vec![0u8; n]).unwrap_err();
        assert!(matches!(err, WireError::Truncated { .. }), "stats n={n}: {err:?}");
    }
    // ConsoleDelta：头 12 字节（seq_base 8 + count 4）截断
    for n in 0..12 {
        assert!(matches!(
            ConsoleDelta::decode(&vec![0u8; n]).unwrap_err(),
            WireError::Truncated { .. }
        ));
    }
    // KernelConfig 固定 17 字节内截断
    for n in 0..KERNEL_CONFIG_FIXED_LEN {
        assert!(matches!(
            KernelConfig::decode(&vec![0u8; n]).unwrap_err(),
            WireError::Truncated { .. }
        ));
    }
    // has_log_path=1 但 Text 截断
    let mut cfg = KernelConfig::default().encode().unwrap();
    cfg[17] = 1;
    assert!(matches!(
        KernelConfig::decode(&cfg).unwrap_err(),
        WireError::Truncated { .. }
    ));
    // 事件载荷内部截断：events_count=1，事件头只有 4 字节
    let mut env = Vec::new();
    env.extend_from_slice(&0i32.to_le_bytes());
    env.extend_from_slice(&0u32.to_le_bytes());
    env.extend_from_slice(&0u32.to_le_bytes());
    env.extend_from_slice(&1u32.to_le_bytes());
    env.extend_from_slice(&7u32.to_le_bytes());
    assert!(matches!(
        ReplyEnvelope::decode(&env).unwrap_err(),
        WireError::Truncated { .. }
    ));
    // 事件体截断：ev_len=4 但只剩 2 字节
    let mut env = Vec::new();
    env.extend_from_slice(&0i32.to_le_bytes());
    env.extend_from_slice(&0u32.to_le_bytes());
    env.extend_from_slice(&0u32.to_le_bytes());
    env.extend_from_slice(&1u32.to_le_bytes());
    env.extend_from_slice(&7u32.to_le_bytes());
    env.extend_from_slice(&4u32.to_le_bytes());
    env.extend_from_slice(&[1, 2]);
    assert_eq!(
        ReplyEnvelope::decode(&env).unwrap_err(),
        WireError::LengthOverflow { at: 20, declared: 4, available: 2 }
    );
}

#[test]
fn abi_mismatch_maps_to_bad_abi() {
    let cmd = Cmd::Stats;
    let payload = cmd.encode_payload().unwrap();

    // major=2 → AbiMismatch → BAD_ABI
    let req = Request::with_abi(2, 0, OP_STATS, payload.clone());
    let bytes = req.encode().unwrap();
    // Request::decode 本身不拒绝（ABI 是信封语义，由 check_abi / decode_request 判）
    assert_eq!(Request::decode(&bytes).unwrap(), req);
    let err = req.check_abi().unwrap_err();
    assert_eq!(
        err,
        WireError::AbiMismatch {
            got_major: 2,
            got_minor: 0,
            expected_major: ABI_MAJOR,
            expected_minor: ABI_MINOR
        }
    );
    assert_eq!(err.status_code(), STATUS_BAD_ABI);
    assert_eq!(Request::decode_checked(&bytes).unwrap_err(), err);
    assert_eq!(Cmd::decode_request(&bytes).unwrap_err(), err);

    // major=0 也拒
    let err = Request::with_abi(0, 0, OP_STATS, payload.clone())
        .check_abi()
        .unwrap_err();
    assert_eq!(err.status_code(), STATUS_BAD_ABI);

    // minor 任意（向前兼容的 minor 增量）都接受
    for minor in [0u16, 1, 7, u16::MAX] {
        let req = Request::with_abi(ABI_MAJOR, minor, OP_STATS, payload.clone());
        let bytes = req.encode().unwrap();
        assert_eq!(Request::decode_checked(&bytes).unwrap(), req);
        assert_eq!(Cmd::decode_request(&bytes).unwrap(), Cmd::Stats);
    }
}

#[test]
fn wire_error_to_status_mapping() {
    assert_eq!(STATUS_OK, 0);
    let invalid = [
        WireError::Truncated { at: 0, need: 1, have: 0 },
        WireError::LengthOverflow { at: 0, declared: 2, available: 1 },
        WireError::TrailingBytes { at: 0, extra: 1 },
        WireError::InvalidTag { field: "reply_tag", value: 9 },
        WireError::UnknownOp { op: 9 },
        WireError::EncodeTooLong { field: "text.units", len: 1, max: 0 },
    ];
    for err in invalid {
        assert_eq!(err.status_code(), STATUS_INVALID_ARG, "{err}");
    }
    let abi = WireError::AbiMismatch {
        got_major: 2,
        got_minor: 0,
        expected_major: 1,
        expected_minor: 0,
    };
    assert_eq!(abi.status_code(), STATUS_BAD_ABI);
    assert!(!abi.to_string().is_empty());
}

/// 状态码 0..=11 的每个值都应有独立名字；非法码回落 UNKNOWN。
#[test]
fn status_name_table() {
    let mut seen = std::collections::BTreeSet::new();
    for code in 0..=11 {
        let name = status_name(code);
        assert_ne!(name, "ERATW_STATUS_UNKNOWN", "code {code}");
        assert!(seen.insert(name), "duplicate {name}");
    }
    assert_eq!(seen.len(), 12);
    assert_eq!(status_name(-5), "ERATW_STATUS_UNKNOWN");
    assert_eq!(status_name(12), "ERATW_STATUS_UNKNOWN");
    assert_eq!(status_name(i32::MAX), "ERATW_STATUS_UNKNOWN");
}

/// `get_text` 偏移解码：前缀字节不参与。
#[test]
fn get_text_at_offset() {
    let mut buf = vec![0xAA, 0xBB, 0xCC];
    put_text(&mut buf, &[0x0041, 0xD800]).unwrap();
    let (units, next) = get_text(&buf, 3).unwrap();
    assert_eq!(units, vec![0x0041, 0xD800]);
    assert_eq!(next, buf.len());
    // 偏移落在 Text 体中间 → 读到的不是原 units（只保证不 panic）
    let _ = get_text(&buf, 4);
    // 偏移 > len → Truncated
    assert!(get_text(&buf, 999).is_err());
}
