use eratw_vm_save::*;

const REAL: &[u8] = include_bytes!("../../../fixtures/saves/save03.sav");

fn s7(out: &mut Vec<u8>, mut n: usize) {
    loop {
        let mut b = (n & 0x7f) as u8;
        n >>= 7;
        if n != 0 {
            b |= 0x80;
        }
        out.push(b);
        if n == 0 {
            break;
        }
    }
}

fn str_bytes(s: &str) -> Vec<u8> {
    let units: Vec<u16> = s.encode_utf16().collect();
    let mut out = Vec::new();
    s7(&mut out, units.len() * 2);
    for u in units {
        out.extend_from_slice(&u.to_le_bytes());
    }
    out
}

fn i32b(n: i32) -> Vec<u8> {
    n.to_le_bytes().to_vec()
}

fn payload(ft: u8, uid: i64, script: i64, desc: &str, tail: &[u8]) -> Vec<u8> {
    let mut p = vec![ft];
    p.extend_from_slice(&uid.to_le_bytes());
    p.extend_from_slice(&script.to_le_bytes());
    p.extend_from_slice(&str_bytes(desc));
    p.extend_from_slice(tail);
    p
}

fn container_raw(magic: u64, version: u32, table: &[u32], body: &[u8]) -> Vec<u8> {
    let mut b = Vec::new();
    b.extend_from_slice(&magic.to_le_bytes());
    b.extend_from_slice(&version.to_le_bytes());
    b.extend_from_slice(&(table.len() as u32).to_le_bytes());
    for &w in table {
        b.extend_from_slice(&w.to_le_bytes());
    }
    b.extend_from_slice(body);
    b
}

fn plain(payload: &[u8]) -> Vec<u8> {
    container_raw(MAGIC_PLAIN, VERSION, &[], payload)
}

fn entry(tag: u8, key: &str, value: &[u8]) -> Vec<u8> {
    let mut b = vec![tag];
    b.extend_from_slice(&str_bytes(key));
    b.extend_from_slice(value);
    b
}

#[test]
fn real_save03_is_gzip_binary_and_structurally_roundtrips() {
    let save = decode(REAL).expect("fixture decodes");
    let binary = match &save {
        Save::Binary(b) => b,
        Save::Text(t) => panic!("save03 expected binary, got encoding {:?}", t.encoding),
    };
    assert!(binary.compressed);
    assert_eq!(binary.file_type(), 0);
    assert_eq!(&REAL[..8], &MAGIC_GZIP.to_le_bytes());
    assert_eq!(u32::from_le_bytes(REAL[8..12].try_into().unwrap()), VERSION);
    assert_eq!(u32::from_le_bytes(REAL[12..16].try_into().unwrap()), 0);
    assert_eq!(&REAL[16..26], &GZIP_HEADER);

    eprintln!(
        "save03: bytes={} compressed={} unique={} script={} desc_units={} chars={} vars={} em={}",
        REAL.len(),
        binary.compressed,
        binary.unique_code,
        binary.script_version,
        binary.description.units.len(),
        match &binary.body {
            BinaryBody::Normal { characters, .. } => characters.len(),
            _ => 0,
        },
        match &binary.body {
            BinaryBody::Normal { variables, .. } => variables.len(),
            _ => 0,
        },
        match &binary.body {
            BinaryBody::Normal { em_data, .. } => em_data.len(),
            _ => 0,
        },
    );

    let encoded = encode(&save);
    assert_eq!(&encoded[..26], &REAL[..26]);
    let second = decode(&encoded).expect("re-encoded gzip decodes");
    assert_eq!(
        second, save,
        "gzip recompression changes deflate bytes but not the model"
    );
    assert_eq!(
        encode(&second),
        encoded,
        "fresh gzip encoding is deterministic"
    );

    // Plain container re-encoding is byte-exact and re-decodes to the same model.
    let mut plain_model = binary.clone();
    plain_model.compressed = false;
    let plain_bytes = encode(&Save::Binary(plain_model));
    let decoded_plain = decode_binary(&plain_bytes, Limits::default()).unwrap();
    let mut expected_plain = binary.clone();
    expected_plain.compressed = false;
    assert_eq!(
        decoded_plain, expected_plain,
        "compression is the only container-level change"
    );
    assert_eq!(encode(&Save::Binary(decoded_plain)), plain_bytes);
}

#[test]
fn container_shell_and_text_fallback_classification() {
    assert_eq!(
        inspect_container(&[0u8; 15]).unwrap_err().kind,
        ErrorKind::TooShort
    );
    let mut wrong_magic = plain(&payload(1, 1, 1, "x", &[0xff, 0xff]));
    wrong_magic[0] ^= 1;
    assert_eq!(
        inspect_container(&wrong_magic).unwrap_err().kind,
        ErrorKind::BadMagic
    );
    assert!(matches!(decode(&wrong_magic).unwrap(), Save::Text(_)));

    let wrong_version = container_raw(MAGIC_PLAIN, VERSION + 1, &[], &[0xff]);
    assert_eq!(
        inspect_container(&wrong_version).unwrap_err().kind,
        ErrorKind::UnsupportedVersion
    );
    assert_eq!(
        decode(&wrong_version).unwrap(),
        Save::Text(TextSave::decode(wrong_version.clone()))
    );

    let huge_table = container_raw(MAGIC_PLAIN, VERSION, &[], &[]);
    let mut huge = huge_table.clone();
    huge[12..16].copy_from_slice(&(MAX_CHECKSUM_ENTRIES + 1).to_le_bytes());
    assert_eq!(
        inspect_container(&huge).unwrap_err().kind,
        ErrorKind::InvalidChecksumTable
    );
    assert!(matches!(decode(&huge).unwrap(), Save::Text(_)));

    // Empty input is not a valid shell and therefore takes the lossless text path.
    let text = decode(b"").unwrap();
    assert_eq!(
        text,
        Save::Text(TextSave {
            bytes: vec![],
            encoding: TextEncoding::Utf8,
            header: None
        })
    );
}

#[test]
fn checksum_table_is_validated_ignored_semantically_and_preserved() {
    let mut payload = payload(1, 7, 99, "desc", &[0xff, 0xff]);
    payload.truncate(payload.len() - 0); // keep both section terminators
    let bytes = container_raw(MAGIC_PLAIN, VERSION, &[0x11223344, 0x55667788], &payload);
    let binary = decode_binary(&bytes, Limits::default()).unwrap();
    assert_eq!(binary.checksum_table, vec![0x11223344, 0x55667788]);
    assert_eq!(encode(&Save::Binary(binary)), bytes);

    let mut truncated_table = bytes.clone();
    truncated_table.truncate(20);
    let err = inspect_container(&truncated_table).unwrap_err();
    assert_eq!(err.kind, ErrorKind::InvalidChecksumTable);
    assert!(matches!(decode(&truncated_table).unwrap(), Save::Text(_)));
}

#[test]
fn all_binary_tags_roundtrip_and_preserve_raw_values() {
    let desc = "😀\u{0000}\u{FFFF}";
    let mut vars = Vec::new();
    vars.push(RawEntry {
        tag: 0,
        key: SaveString::from_str("INT"),
        value: vec![210, 1, 0, 0, 0, 0, 0, 0, 0],
    });
    vars.push(RawEntry {
        tag: 1,
        key: SaveString::from_str("INT1"),
        value: [i32b(3), vec![1, 2, 3, 0xff]].concat(),
    });
    vars.push(RawEntry {
        tag: 1,
        key: SaveString::from_str("INT1_RLE"),
        value: [i32b(3), vec![0xf0, 2, 9, 0xff]].concat(),
    });
    vars.push(RawEntry {
        tag: 2,
        key: SaveString::from_str("INT2"),
        value: [i32b(2), i32b(2), vec![1, 2, 0xe0, 3, 4, 0xe0, 0xff]].concat(),
    });
    vars.push(RawEntry {
        tag: 3,
        key: SaveString::from_str("INT3"),
        value: [i32b(1), i32b(1), i32b(2), vec![1, 2, 0xff]].concat(),
    });
    let f = 1.5f64.to_le_bytes().to_vec();
    vars.push(RawEntry {
        tag: 4,
        key: SaveString::from_str("FLOAT"),
        value: f.clone(),
    });
    vars.push(RawEntry {
        tag: 5,
        key: SaveString::from_str("FLOAT1"),
        value: [i32b(2), f.clone(), f.clone()].concat(),
    });
    vars.push(RawEntry {
        tag: 6,
        key: SaveString::from_str("FLOAT2"),
        value: [i32b(1), i32b(2), f.clone(), f.clone()].concat(),
    });
    vars.push(RawEntry {
        tag: 7,
        key: SaveString::from_str("FLOAT3"),
        value: [i32b(1), i32b(1), i32b(2), f.clone(), f.clone()].concat(),
    });
    vars.push(RawEntry {
        tag: 16,
        key: SaveString::from_str("STR"),
        value: str_bytes("hello"),
    });
    vars.push(RawEntry {
        tag: 17,
        key: SaveString::from_str("STR1"),
        value: [
            i32b(4),
            vec![0xd8],
            str_bytes("a"),
            vec![0xf0, 2, 0xd8],
            str_bytes("b"),
            vec![0xff],
        ]
        .concat(),
    });
    vars.push(RawEntry {
        tag: 18,
        key: SaveString::from_str("STR2"),
        value: [i32b(1), i32b(1), vec![0xd8], str_bytes("x"), vec![0xff]].concat(),
    });
    vars.push(RawEntry {
        tag: 19,
        key: SaveString::from_str("STR3"),
        value: [
            i32b(1),
            i32b(1),
            i32b(1),
            vec![0xd8],
            str_bytes("y"),
            vec![0xff],
        ]
        .concat(),
    });
    vars.push(RawEntry {
        tag: 32,
        key: SaveString::from_str("MAP"),
        value: [i32b(1), str_bytes("k"), str_bytes("v")].concat(),
    });
    vars.push(RawEntry {
        tag: 33,
        key: SaveString::from_str("XML"),
        value: str_bytes("<x/>"),
    });
    vars.push(RawEntry {
        tag: 34,
        key: SaveString::from_str("DT"),
        value: [str_bytes("col"), str_bytes("row")].concat(),
    });

    let save = BinarySave {
        compressed: false,
        checksum_table: vec![0, 0xdead_beef],
        unique_code: i64::MIN,
        script_version: i64::MAX,
        description: SaveString::from_str(desc),
        body: BinaryBody::Global {
            variables: vars.clone(),
            em_data: vec![RawEntry {
                tag: 33,
                key: SaveString::from_str("EM_XML"),
                value: str_bytes("xml"),
            }],
            trailing: vec![0xaa, 0xbb, 0xcc],
        },
    };
    let bytes = encode(&Save::Binary(save.clone()));
    let decoded = decode_binary(&bytes, Limits::default()).unwrap();
    assert_eq!(decoded, save);
    assert_eq!(encode(&Save::Binary(decoded)), bytes);
    let Save::Binary(decoded) = decode(&bytes).unwrap() else {
        panic!()
    };
    match decoded.body {
        BinaryBody::Global {
            variables,
            em_data,
            trailing,
        } => {
            assert_eq!(variables, vars);
            assert_eq!(variables.len(), 16);
            assert_eq!(em_data.len(), 1);
            assert_eq!(trailing, vec![0xaa, 0xbb, 0xcc]);
        }
        _ => panic!(),
    }
}

#[test]
fn character_blocks_var_and_charvar_shapes_roundtrip() {
    let block = CharacterBlock {
        items: vec![
            CharacterItem::Entry(RawEntry {
                tag: 16,
                key: SaveString::from_str("NO"),
                value: str_bytes("1"),
            }),
            CharacterItem::Entry(RawEntry {
                tag: 0,
                key: SaveString::from_str("FLAG"),
                value: vec![1],
            }),
            CharacterItem::Separator,
            CharacterItem::Entry(RawEntry {
                tag: 16,
                key: SaveString::from_str("USER"),
                value: str_bytes("u"),
            }),
        ],
        terminator: CharacterTerminator::Eoc,
    };
    let normal = BinarySave {
        compressed: false,
        checksum_table: vec![],
        unique_code: 1,
        script_version: 2,
        description: "n".into(),
        body: BinaryBody::Normal {
            characters: vec![block.clone()],
            variables: vec![RawEntry {
                tag: 0,
                key: "V".into(),
                value: vec![3],
            }],
            em_data: vec![],
            trailing: vec![],
        },
    };
    for save in [
        normal,
        BinarySave {
            compressed: false,
            checksum_table: vec![],
            unique_code: 3,
            script_version: 4,
            description: "v".into(),
            body: BinaryBody::Var {
                variables: vec![],
                trailing: vec![0xaa],
            },
        },
        BinarySave {
            compressed: false,
            checksum_table: vec![],
            unique_code: 5,
            script_version: 6,
            description: "c".into(),
            body: BinaryBody::CharVar {
                characters: vec![block],
                trailing: vec![0xbb],
            },
        },
    ] {
        let bytes = encode(&Save::Binary(save.clone()));
        let decoded = decode_binary(&bytes, Limits::default()).unwrap();
        assert_eq!(decoded, save);
        assert_eq!(encode(&Save::Binary(decoded)), bytes);
    }
}

#[test]
fn every_truncated_plain_prefix_after_shell_is_rejected() {
    // Make the payload non-trivial with an entry before both terminators.
    let full = plain(&payload(
        1,
        9,
        8,
        "x",
        &[entry(16, "K", &str_bytes("value")), vec![0xff], vec![0xff]].concat(),
    ));
    for len in 0..16 {
        assert!(matches!(decode(&full[..len]).unwrap(), Save::Text(_)));
    }
    for len in 16..full.len() {
        let err = decode_binary(&full[..len], Limits::default())
            .expect_err("every strict prefix after header must fail");
        assert!(
            matches!(
                err.kind,
                ErrorKind::Truncated
                    | ErrorKind::InvalidStructure
                    | ErrorKind::InvalidChecksumTable
            ),
            "prefix {len}: {err:?}"
        );
    }
}

#[test]
fn malformed_payloads_have_classified_errors() {
    let limits = Limits::default();
    let cases: Vec<(Vec<u8>, ErrorKind)> = vec![
        (
            plain(&payload(4, 0, 0, "", &[])),
            ErrorKind::InvalidStructure,
        ),
        (
            plain(&payload(1, 0, 0, "", &[99, 0])),
            ErrorKind::InvalidTag,
        ),
        (
            plain(&payload(1, 0, 0, "", &[0, 0x80, 0, 0, 0xff, 0xff])),
            ErrorKind::NonCanonical,
        ),
        (
            plain(&payload(1, 0, 0, "", &[16, 0xf8, 0, 0])),
            ErrorKind::NonCanonical,
        ),
        (
            plain(&payload(1, 0, 0, "", &[0, 0, 0, 0xff])),
            ErrorKind::Truncated,
        ),
        (
            plain(&payload(1, 0, 0, "", &[0, 0, 0xff, 0xff])),
            ErrorKind::InvalidVarint,
        ),
        (
            plain(&payload(1, 0, 0, "", &[16, 0, 1, 0, 0xff, 0xff])),
            ErrorKind::InvalidString,
        ),
        (
            plain(&payload(
                1,
                0,
                0,
                "",
                &[1, 0, 0xff, 0xff, 0xff, 0, 0xff, 0xff],
            )),
            ErrorKind::LimitExceeded,
        ),
        (
            plain(&payload(
                1,
                0,
                0,
                "",
                &[1, 0, 1, 0, 0, 0, 0xf0, 1, 0xff, 0xff, 0xff],
            )),
            ErrorKind::LimitExceeded,
        ),
        (
            plain(&payload(
                1,
                0,
                0,
                "",
                &[1, 0, 1, 0, 0, 0, 0xd8, 0, 0xff, 0xff, 0xff],
            )),
            ErrorKind::InvalidVarint,
        ),
        (
            plain(&payload(1, 0, 0, "", &[0xfd, 0xff, 0xff])),
            ErrorKind::InvalidStructure,
        ),
        (
            plain(&payload(1, 0, 0, "", &[0xfe, 0xff, 0xff])),
            ErrorKind::InvalidStructure,
        ),
        (plain(&payload(1, 0, 0, "", &[0xff])), ErrorKind::Truncated),
        (
            plain(&payload(1, 0, 0, "", &[5, 0, 1, 0, 0, 1, 0x01, 0xff, 0xff])),
            ErrorKind::LimitExceeded,
        ),
        (
            plain(&payload(3, 0, 0, "", &[1, 0, 0, 0, 0xff, 0xff])),
            ErrorKind::Truncated,
        ),
        (plain(&payload(3, 0, 0, "", &[0xff])), ErrorKind::Truncated),
    ];
    for (index, (bytes, expected)) in cases.into_iter().enumerate() {
        let err = decode_binary(&bytes, limits).unwrap_err();
        assert_eq!(err.kind, expected, "case {index}: {err:?}");
        let via_decode = decode(&bytes).unwrap_err();
        assert_eq!(via_decode.kind, expected, "decode fallback case {index}");
    }
}

#[test]
fn limits_are_enforced_for_counts_and_allocations() {
    let bad_count = payload(0, 0, 0, "", &(1_000_001i64).to_le_bytes());
    let err = decode_binary(&plain(&bad_count), Limits::default()).unwrap_err();
    assert_eq!(err.kind, ErrorKind::LimitExceeded);

    let limits = Limits {
        max_total_bytes: 8,
        ..Limits::default()
    };
    // Two Int1D declarations each claim 8 bytes; the second crosses total=8.
    let body = payload(
        1,
        0,
        0,
        "",
        &[
            entry(1, "a", &[1, 0, 0, 0, 0xff]),
            entry(1, "b", &[1, 0, 0, 0, 0xff]),
            vec![0xff],
            vec![0xff],
        ]
        .concat(),
    );
    let err = decode_binary(&plain(&body), limits).unwrap_err();
    assert_eq!(err.kind, ErrorKind::LimitExceeded);

    let max_entry = Limits {
        max_entry_bytes: 1,
        ..Limits::default()
    };
    let body = payload(
        1,
        0,
        0,
        "",
        &[entry(1, "a", &[1, 0, 0, 0, 0xff]), vec![0xff], vec![0xff]].concat(),
    );
    assert_eq!(
        decode_binary(&plain(&body), max_entry).unwrap_err().kind,
        ErrorKind::LimitExceeded
    );
}

#[test]
fn gzip_corruption_truncation_trailing_and_output_bound_are_classified() {
    let shell = inspect_container(REAL).unwrap();
    let full_len = REAL.len();

    let mut crc = REAL.to_vec();
    *crc.last_mut().unwrap() ^= 1;
    assert_eq!(decode(&crc).unwrap_err().kind, ErrorKind::InvalidGzip);

    let mut deflate = REAL.to_vec();
    let middle = shell.body_offset + (full_len - shell.body_offset) / 2;
    deflate[middle] ^= 0xff;
    assert_eq!(decode(&deflate).unwrap_err().kind, ErrorKind::InvalidGzip);

    for cut in [
        shell.body_offset,
        shell.body_offset + 1,
        shell.body_offset + 9,
        full_len / 2,
        full_len - 8,
        full_len - 4,
        full_len - 1,
    ] {
        let err = decode(&REAL[..cut]).unwrap_err();
        assert_eq!(err.kind, ErrorKind::InvalidGzip, "cut {cut}: {err:?}");
    }

    let mut trailing = REAL.to_vec();
    trailing.extend_from_slice(&[0, 0]);
    let err = decode(&trailing).unwrap_err();
    assert_eq!(err.kind, ErrorKind::InvalidGzip);
    assert!(err.message.contains("trailing"));

    let limits = Limits {
        gzip_min_bytes: 1024,
        gzip_max_bytes: 1024,
        ..Limits::default()
    };
    assert_eq!(gzip_output_limit(REAL.len(), limits), 1024);
    let err = decode_with_limits(REAL, limits).unwrap_err();
    assert_eq!(err.kind, ErrorKind::InvalidGzip);
    assert!(err.message.contains("safety limit"));
}

#[test]
fn text_fallback_is_byte_exact_and_previews_utf8_or_utf16_header() {
    let utf8 = b"\xEF\xBB\xBF123\r\n-456\r\nHello \xE4\xB8\x96\xE7\x95\x8C\r\nbody\n".to_vec();
    let save = decode(&utf8).unwrap();
    let Save::Text(text) = &save else { panic!() };
    assert_eq!(text.encoding, TextEncoding::Utf8Bom);
    let header = text.header.as_ref().unwrap();
    assert_eq!(header.unique_code, 123);
    assert_eq!(header.script_version, -456);
    assert_eq!(header.description, "Hello 世界");
    assert_eq!(encode(&save), utf8);

    let mut utf16 = vec![0xff, 0xfe];
    for unit in "77\n88\ndesc\n".encode_utf16() {
        utf16.extend_from_slice(&unit.to_le_bytes());
    }
    let Save::Text(text) = decode(&utf16).unwrap() else {
        panic!()
    };
    assert_eq!(text.encoding, TextEncoding::Utf16LeBom);
    assert_eq!(text.header.as_ref().unwrap().unique_code, 77);
    assert_eq!(encode(&Save::Text(text.clone())), utf16);

    // Shift-JIS / arbitrary binary-looking non-container bytes are retained verbatim.
    let opaque = vec![0x81, 0x82, 0x00, 0xff, 0xfe];
    let save = decode(&opaque).unwrap();
    let Save::Text(text) = &save else { panic!() };
    assert_eq!(text.encoding, TextEncoding::Other);
    assert_eq!(text.bytes, opaque);
    assert_eq!(encode(&save), opaque);
}
