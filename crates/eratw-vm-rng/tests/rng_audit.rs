//! SFMT19937 逐位对拍测试。
//!
//! 两套来源：
//! 1. `rng_vectors.tsv`：Kotlin `Sfmt19937` 实跑导出的 5 种子 × 8 流（10000 次）向量；
//! 2. 原 `RngParityAuditTest.kt` 中与 C# `MTRandom.cs` 对拍过的绝对值（移植为 Rust 断言）。

use eratw_vm_rng::{Sfmt19937, SfmtState, RANDDATA_LEN, STATE_SIZE};
use std::collections::HashMap;
use std::path::PathBuf;

const FNV_OFFSET: u64 = 1_469_598_103_934_665_603;
const FNV_PRIME: u64 = 1_099_511_628_211;

fn fnv_state(words: &[u64]) -> u64 {
    let mut h = FNV_OFFSET;
    for &w in words {
        for k in 0..8 {
            h ^= (w >> (k * 8)) & 0xFF;
            h = h.wrapping_mul(FNV_PRIME);
        }
    }
    h
}

fn fnv_value(h: u64, v: u64) -> u64 {
    let mut x = h;
    for k in 0..8 {
        x ^= (v >> (k * 8)) & 0xFF;
        x = x.wrapping_mul(FNV_PRIME);
    }
    x
}

fn fnv_u32_stream(r: &mut Sfmt19937, n: usize) -> (u64, Vec<u32>) {
    let mut h = FNV_OFFSET;
    let mut out = Vec::with_capacity(n);
    for _ in 0..n {
        let v = r.next_u32();
        // Kotlin `fnvU32`：每个 UInt32 只折 4 字节（小端），不是 8 字节。
        for k in 0..4 {
            h ^= ((v >> (k * 8)) & 0xFF) as u64;
            h = h.wrapping_mul(FNV_PRIME);
        }
        out.push(v);
    }
    (h, out)
}

fn craft(idx: i32, f: impl Fn(usize) -> u32) -> SfmtState {
    let mut words = [0u32; STATE_SIZE];
    for (i, w) in words.iter_mut().enumerate() {
        *w = f(i);
    }
    SfmtState { words, idx }
}

fn pattern(i: usize) -> u32 {
    (i as u64).wrapping_mul(2_654_435_761) as u32
}

fn fixture_path() -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .join("../../fixtures/kernel-vectors/text-rng/rng_vectors.tsv")
}

fn parse_hex64(s: &str) -> u64 {
    u64::from_str_radix(s, 16).unwrap_or_else(|e| panic!("bad hex '{s}': {e}"))
}

/// 全量流向量（Kotlin oracle）：8 种取值 × 5 种子 × 10000 次 + export/import 续流。
#[test]
fn kotlin_stream_vectors_all_seeds() {
    let text = std::fs::read_to_string(fixture_path()).expect("read rng_vectors.tsv");
    let mut stream_rows = 0usize;
    let mut ei_rows = 0usize;
    let mut in_ei = false;
    for line in text.lines() {
        if line.is_empty() {
            continue;
        }
        if line.starts_with('#') {
            in_ei = line.contains("export/import") || line.contains("restored_tail");
            continue;
        }
        let cols: Vec<&str> = line.split('\t').collect();
        if !in_ei {
            assert_eq!(cols.len(), 6, "stream row: {line}");
            let seed = parse_hex64(cols[0]);
            let kind = cols[1];
            let count: usize = cols[2].parse().unwrap();
            assert_eq!(count, 10_000);
            let first: Vec<u64> = cols[3].split(',').map(parse_hex64).collect();
            let last: Vec<u64> = cols[4].split(',').map(parse_hex64).collect();
            let expect_hash = parse_hex64(cols[5]);
            assert_eq!(first.len(), 4);
            assert_eq!(last.len(), 2);

            let mut r = Sfmt19937::new(seed);
            let mut h = FNV_OFFSET;
            let mut heads = Vec::new();
            let mut tails = Vec::new();
            for i in 0..count {
                let v = draw(&mut r, kind);
                h = fnv_value(h, v);
                if i < 4 {
                    heads.push(v);
                }
                if i >= count - 2 {
                    tails.push(v);
                }
            }
            assert_eq!(heads, first, "seed={seed:x} kind={kind} first4");
            assert_eq!(tails, last, "seed={seed:x} kind={kind} last2");
            assert_eq!(h, expect_hash, "seed={seed:x} kind={kind} fnv");
            stream_rows += 1;
        } else {
            assert_eq!(cols.len(), 6, "ei row: {line}");
            let seed = parse_hex64(cols[0]);
            let kind = cols[1];
            let split: usize = cols[2].parse().unwrap();
            let tail: usize = cols[3].parse().unwrap();
            let orig_hash = parse_hex64(cols[4]);
            let restored_hash = parse_hex64(cols[5]);
            assert_eq!((split, tail), (5000, 5000));

            let mut r = Sfmt19937::new(seed);
            for _ in 0..split {
                let _ = draw(&mut r, kind);
            }
            let snap = r.export_state();
            let mut r2 = Sfmt19937::import_state(&snap);
            let mut h1 = FNV_OFFSET;
            let mut h2 = FNV_OFFSET;
            for _ in 0..tail {
                let a = draw(&mut r, kind);
                let b = draw(&mut r2, kind);
                assert_eq!(a, b, "seed={seed:x} kind={kind} restored mismatch");
                h1 = fnv_value(h1, a);
                h2 = fnv_value(h2, b);
            }
            assert_eq!(h1, orig_hash);
            assert_eq!(h2, restored_hash);
            ei_rows += 1;
        }
    }
    assert_eq!(stream_rows, 5 * 8);
    assert_eq!(ei_rows, 5 * 3);
}

fn draw(r: &mut Sfmt19937, kind: &str) -> u64 {
    match kind {
        "u32" => r.next_u32() as u64,
        "u64" => r.next_u64(),
        "bound2" => r.next_bound(2) as u64,
        "bound3" => r.next_bound(3) as u64,
        "bound10" => r.next_bound(10) as u64,
        "bound100" => r.next_bound(100) as u64,
        "bound1000000" => r.next_bound(1_000_000) as u64,
        "double" => r.next_double().to_bits(),
        other => panic!("unknown kind {other}"),
    }
}

// ---- 以下向量移植自 RngParityAuditTest.kt（C# MTRandom.cs 绝对值） ----

#[test]
fn vector_1_seed_20261017_first_10_u64() {
    let mut r = Sfmt19937::new(20261017);
    let expected: [u64; 10] = [
        7132263206313008335,
        15154389946278293462,
        6494534497379374682,
        837808569149044154,
        16738646734484343302,
        15017679737721975863,
        18119395321465180941,
        15869244811068538170,
        4764103258610205993,
        16045936268291059093,
    ];
    for (i, e) in expected.iter().enumerate() {
        assert_eq!(r.next_u64(), *e, "NextUInt64[{i}]");
    }
    assert_eq!(r.export_state().idx, 20);
}

#[test]
fn vector_2_next1000_doubles_and_state() {
    let mut r = Sfmt19937::new(20261017);
    let expected = [335, 462, 682, 154, 302, 863, 941, 170, 993, 93];
    for (i, e) in expected.iter().enumerate() {
        assert_eq!(r.next_bound(1000), *e, "next(1000)[{i}]");
    }
    let mut d = Sfmt19937::new(20261017);
    let doubles = [
        0.3866407631430775,
        0.03466968587599695,
        0.8215211250353605,
        0.3737058541737497,
        0.3520694205071777,
    ];
    for (i, e) in doubles.iter().enumerate() {
        assert_eq!(d.next_double(), *e, "NextDouble[{i}]");
    }
    let mut s = Sfmt19937::new(20261017);
    for _ in 0..7 {
        let _ = s.next_bound(97);
    }
    assert_eq!(s.export_state().idx, 14);
    assert_eq!(fnv_state(&s.state_words()), 17949547211779054254);
}

#[test]
fn vector_3_two_rounds_u32_stream_hash() {
    let mut r = Sfmt19937::new(20261017);
    let (h, _) = fnv_u32_stream(&mut r, 2600);
    assert_eq!(h, 13489266022864429429);
    assert_eq!(r.export_state().idx, 104);
    assert_eq!(fnv_state(&r.state_words()), 1180567283515673331);

    let mut z = Sfmt19937::new(0);
    let (zh, _) = fnv_u32_stream(&mut z, 1400);
    assert_eq!(zh, 7472539657767240951);
    assert_eq!(z.export_state().idx, 152);
    assert_eq!(fnv_state(&z.state_words()), 4273091849375266117);
}

#[test]
fn vector_4_init_and_period_certification_four_seeds() {
    struct Case {
        seed: u64,
        first_word: u32,
        state_hash: u64,
        first_u64: u64,
        first_1000: i64,
    }
    let cases = [
        Case {
            seed: 20261017,
            first_word: 20261016,
            state_hash: 3880223536984403606,
            first_u64: 7132263206313008335,
            first_1000: 335,
        },
        Case {
            seed: 0,
            first_word: 0,
            state_hash: 5121480242947410476,
            first_u64: 3318214320664290314,
            first_1000: 314,
        },
        Case {
            seed: u64::MAX,
            first_word: 4294967294,
            state_hash: 8356373705910561795,
            first_u64: 5300838679282289724,
            first_1000: 724,
        },
        Case {
            seed: 1234567890123,
            first_word: 1912276170,
            state_hash: 7339340735352414785,
            first_u64: 4313331819884065174,
            first_1000: 174,
        },
    ];
    for c in cases {
        let st = Sfmt19937::new(c.seed).export_state();
        assert_eq!(st.idx, 624);
        assert_eq!(st.words[0], c.first_word);
        assert_eq!(fnv_state(&Sfmt19937::new(c.seed).state_words()), c.state_hash);
        assert_eq!(Sfmt19937::new(c.seed).next_u64(), c.first_u64);
        assert_eq!(Sfmt19937::new(c.seed).next_bound(1000), c.first_1000);
    }
    let a = Sfmt19937::new(20261017).export_state();
    assert_eq!(a.words[1], 2497832286);
    assert_eq!(a.words[100], 2350911507);
    assert_eq!(a.words[623], 2106162547);
}

#[test]
fn vector_5_seed_truncation_and_reseed() {
    let mut wide = Sfmt19937::new(20261017 + 0x1_0000_0000);
    assert_eq!(fnv_state(&Sfmt19937::new(20261017).state_words()), fnv_state(&wide.state_words()));
    assert_eq!(wide.next_bound(1000), 335);

    let mut r = Sfmt19937::new(20261017);
    for _ in 0..5 {
        let _ = r.next_bound(1000);
    }
    r.reseed(777);
    assert_eq!(fnv_state(&Sfmt19937::new(777).state_words()), fnv_state(&r.state_words()));
    assert_eq!(r.next_bound(1_000_000), 609256);
}

#[test]
fn vector_6_randdata_roundtrip_777() {
    let mut dumper = Sfmt19937::new(777);
    assert_eq!(dumper.next_bound(1_000_000), 609256);
    let snap = dumper.export_state();
    let words = dumper.state_words();
    assert_eq!(words.len(), RANDDATA_LEN);
    assert_eq!(snap.idx, 2);
    assert_eq!(fnv_state(&words), 12105299397468054204);
    assert_eq!(dumper.next_bound(1_000_000), 672230);

    let mut restored = Sfmt19937::import_state(&snap);
    assert_eq!(fnv_state(&restored.state_words()), fnv_state(&snap.words.iter().map(|w| *w as u64).chain(std::iter::once(snap.idx as i64 as u64)).collect::<Vec<_>>()));
    assert_eq!(restored.next_bound(100), 30);
    assert_eq!(restored.next_bound(100), 80);

    let mut tail = Sfmt19937::import_state(&snap);
    let mut replay = Sfmt19937::new(777);
    assert_eq!(replay.next_bound(1_000_000), 609256);
    for _ in 0..50 {
        assert_eq!(replay.next_u32(), tail.next_u32());
    }

    // load_state_words / state_words 与快照等价
    let mut via_words = Sfmt19937::new(1);
    via_words.load_state_words(&words);
    assert_eq!(via_words.export_state(), snap);
    let mut m = Sfmt19937::new(2);
    m.load_state_words(&words);
    assert_eq!(m.next_bound(100), 30);
    let _ = &mut restored;
}

#[test]
fn vector_7_load_state_normalizes_to_u32() {
    let mut r = Sfmt19937::import_state(&craft(0, |i| if i == 3 { (-2i64) as u32 } else { 0 }));
    let st = r.export_state();
    assert_eq!(st.words[3], 4294967294);
    assert_eq!(st.words[0], 0);
    assert_eq!(st.words[100], 0);
    let mut w = r.state_words();
    w[3] = 4294967294;
    assert_eq!(fnv_state(&w), 12186642176649557694);
    assert_eq!(r.next_u64(), 0);

    r = Sfmt19937::import_state(&craft(0, |_| u32::MAX));
    assert_eq!(r.export_state().words[0], 4294967295);
    assert_eq!(fnv_state(&r.state_words()), 8394131878997165091);
}

#[test]
fn vector_8_next_bound_modulo_fixed_two_draws() {
    let ones = craft(0, |_| u32::MAX);
    let table: [(i64, i64); 6] = [(1, 0), (2, 1), (3, 0), (7, 1), (10, 5), (1000, 615)];
    for (bound, expected) in table {
        let mut r = Sfmt19937::import_state(&ones);
        assert_eq!(r.next_bound(bound), expected, "next({bound})");
        let st = r.export_state();
        assert_eq!(st.idx, 2, "next({bound}) idx");
        let words_only = st
            .words
            .iter()
            .map(|x| *x as u64)
            .collect::<Vec<_>>();
        assert_eq!(fnv_state(&words_only), 13214116195310202307, "next({bound}) state");
    }
    let mut seq = Sfmt19937::import_state(&ones);
    for _ in 0..3 {
        assert_eq!(seq.next_u64(), u64::MAX);
    }
    assert_eq!(seq.export_state().idx, 6);

    let wide: [(i64, i64); 6] = [
        (4294967295, 0),
        (4294967296, 4294967295),
        (4294967297, 0),
        (5000000000, 3709551615),
        (281474976710656, 281474976710655),
        (i64::MAX, 1),
    ];
    for (bound, expected) in wide {
        let mut r = Sfmt19937::import_state(&ones);
        assert_eq!(r.next_bound(bound), expected, "next({bound})");
        assert_eq!(r.export_state().idx, 2);
    }
}

#[test]
fn vector_9_idx_boundaries() {
    let mut cross = Sfmt19937::import_state(&craft(623, pattern));
    assert_eq!(fnv_state(&cross.state_words()), 8933208552273026411);
    let first4: [u64; 4] = [
        648841325652101950,
        3057863419203862500,
        16909276992269921232,
        15492256363327050759,
    ];
    for (i, e) in first4.iter().enumerate() {
        assert_eq!(cross.next_u64(), *e, "idx=623 NextUInt64[{i}]");
    }
    assert_eq!(cross.export_state().idx, 7);
    assert_eq!(fnv_state(&cross.state_words()), 11928671133662326111);
    assert_eq!(cross.next_u64(), 10418846597568543915);
    assert_eq!(cross.export_state().idx, 9);

    for idx in [624, 625, 1000] {
        let mut r = Sfmt19937::import_state(&craft(idx, pattern));
        let v = r.next_u64();
        assert_eq!(r.export_state().idx, 2);
        assert_eq!(v, 8869359246524790420, "idx={idx}");
    }
}

#[test]
fn vector_10_next_double_bounds() {
    let mut ones = Sfmt19937::import_state(&craft(0, |_| u32::MAX));
    assert_eq!(ones.next_double(), 0.9999999997671694);
    let mut zeros = Sfmt19937::import_state(&craft(0, |_| 0));
    assert_eq!(zeros.next_double(), 0.0);
    let mut r = Sfmt19937::new(20261017);
    let stream: Vec<f64> = (0..300).map(|_| r.next_double()).collect();
    assert!(stream.iter().all(|v| *v >= 0.0 && *v < 1.0));
    let uniq: HashMap<u64, usize> = stream.iter().map(|v| (v.to_bits(), 1)).collect();
    assert!(uniq.len() > 290);
}

#[test]
fn vector_11_error_paths() {
    let mut r = Sfmt19937::import_state(&craft(0, |_| u32::MAX));
    for bad in [0i64, -1, i64::MIN] {
        assert!(std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            let _ = r.next_bound(bad);
        }))
        .is_err());
    }
    assert_eq!(r.export_state().idx, 0);

    let mut neg = Sfmt19937::import_state(&craft(-1, pattern));
    assert_eq!(neg.export_state().idx, -1);
    assert!(std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| neg.next_u64())).is_err());
}
