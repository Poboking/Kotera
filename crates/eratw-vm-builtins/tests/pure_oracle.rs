use eratw_vm_builtins::invoke_named;
use eratw_vm_types::{ErbError, ErbReal, ErbStr, Value};
use std::path::PathBuf;

fn vec_path() -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .join("../../fixtures/kernel-vectors/builtins/pure_vectors.tsv")
}

fn hex_le(s: &str) -> ErbStr {
    let bytes = s.as_bytes();
    assert!(bytes.len() % 4 == 0, "utf16le hex must be units of 4: {s:?}");
    let mut units = Vec::with_capacity(bytes.len() / 4);
    for chunk in bytes.chunks_exact(4) {
        let t = std::str::from_utf8(chunk).unwrap();
        let lo = u8::from_str_radix(&t[0..2], 16).unwrap();
        let hi = u8::from_str_radix(&t[2..4], 16).unwrap();
        units.push(u16::from_le_bytes([lo, hi]));
    }
    ErbStr::from_units(&units)
}

fn hex_units(s: &str) -> String {
    let mut out = String::with_capacity(s.len() * 4);
    for b in s.as_bytes() {
        out.push_str(&format!("{b:02x}"));
    }
    out
}

fn parse_args(key: &str) -> Vec<Option<Value>> {
    if key.is_empty() {
        return Vec::new();
    }
    key.split(',')
        .map(|p| match p {
            "N" => None,
            _ => {
                let (k, v) = p.split_once(':').expect("arg kind:value");
                Some(match k {
                    "I" => Value::Int(v.parse().unwrap()),
                    "F" => Value::Real(ErbReal(f64::from_bits(
                        u64::from_str_radix(v, 16).unwrap(),
                    ))),
                    "S" => Value::Str(hex_le(v)),
                    _ => panic!("bad arg kind {k}"),
                })
            }
        })
        .collect()
}

fn values_equal(a: &Value, b: &Value) -> bool {
    match (a, b) {
        (Value::Int(x), Value::Int(y)) => x == y,
        (Value::Str(x), Value::Str(y)) => x.units() == y.units(),
        (Value::Real(x), Value::Real(y)) => x.0.to_bits() == y.0.to_bits(),
        _ => false,
    }
}

fn parse_expected(kind: &str) -> Option<Value> {
    let (k, v) = kind.split_once(':').unwrap();
    match k {
        "I" => Some(Value::Int(v.parse().unwrap())),
        "F" => Some(Value::Real(ErbReal(f64::from_bits(
            u64::from_str_radix(v, 16).unwrap(),
        )))),
        "S" => Some(Value::Str(hex_le(v))),
        "E" => None,
        _ => panic!("bad expected kind {k}"),
    }
}

#[test]
fn kotlin_pure_vectors_match_zero_diff() {
    let text = std::fs::read_to_string(vec_path()).expect("read pure_vectors.tsv");
    let mut rows = 0usize;
    let mut diffs = Vec::new();
    for (lineno, line) in text.lines().enumerate() {
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        rows += 1;
        let cols: Vec<&str> = line.split('\t').collect();
        assert_eq!(cols.len(), 3, "line {}", lineno + 1);
        let (name, key, expected) = (cols[0], cols[1], cols[2]);
        let args = parse_args(key);
        let actual = invoke_named(name, &args);
        if let Some((ek, ev)) = expected.split_once(':') {
            if ek == "E" {
                match actual {
                    Ok(_) => diffs.push(format!("{name} [{key}] expected error {:?}, got value", hex_le(ev))),
                    Err(e) => {
                        let msg = match &e {
                            ErbError::Code { message, .. } => message.clone(),
                            other => {
                                diffs.push(format!("{name} [{key}] non-code error {other:?}"));
                                continue;
                            }
                        };
                        let want = hex_le(ev);
                        if msg.units() != want.units() {
                            diffs.push(format!(
                                "{name} [{key}] error diff: want={:?} got={:?}",
                                String::from_utf16_lossy(want.units()),
                                String::from_utf16_lossy(msg.units())
                            ));
                        }
                    }
                }
            } else {
                let want = parse_expected(expected).unwrap();
                match actual {
                    Ok(got) => {
                        if !values_equal(&got, &want) {
                            diffs.push(format!("{name} [{key}] value diff: want={want:?} got={got:?}"));
                        }
                    }
                    Err(e) => {
                        let m = match e {
                            ErbError::Code { message, .. } => String::from_utf16_lossy(message.units()),
                            other => format!("{other:?}"),
                        };
                        diffs.push(format!("{name} [{key}] expected {want:?}, got error {m}"));
                    }
                }
            }
        } else {
            diffs.push(format!("bad expected {expected}"));
        }
    }
    assert!(rows > 100, "oracle vector file unexpectedly small: {rows}");
    assert!(diffs.is_empty(), "{} diffs:\n{}", diffs.len(), diffs.join("\n"));
    let _ = hex_units("");
}
