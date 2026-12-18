//! 浮点变量存储的 Kotlin→Rust 语义对拍（lane k0-store-float）。
//!
//! 夹具：`eratw-android/fixtures/kernel-vectors/vars-float/var_float_vectors.tsv`，
//! 由 `core-vm/src/jvmTest/kotlin/com/eratw/port/kernel/VarFloatVectorsTest.kt` 直接在活代码
//! `VariableStore` 上执行并导出（UTF-16LE 小写 hex 编码文本/错误文案）。本文件逐操作回放，
//! 要求结果串**逐字相等**（值 = 16 位小写 hex 位模式；错误 = `ERR=` + 文案 hex）。
//!
//! Kotlin 侧可声明的浮点形态：`#DIMF` 1D 用户变量（GLOBAL 静态 / 私有 STATIC / 私有
//! DYNAMIC）、内建 `LOCALF`/`ARGF`、0 维内建标量 `RESULTF`。2D/3D 与 CHARADATA 浮点在
//! Kotlin 声明期被拒（`VarFloatVectorsTest.kotlinShapeRejectsTwoAndThreeDimensionalFloats`；
//! `UserVariables.kt` 的 `checkFloatDimShape` 只收 1D，`DimSpec.isFloat = isFloat && !chara`），
//! 因此 Float2/Float3/CFloat1-3 只在下方 Rust 定向用例里验证，不进共享 TSV，也不伪造
//! Kotlin 可达声明。

use std::collections::HashMap;
use std::fs;
use std::path::PathBuf;

use eratw_vm_store::{
    make_def, resolve_local_float_size, BudgetClass, ErbReal, ErbStr, Storage, StoreFault,
    VarDef, VarType, VariableStore,
};

fn fixture_path() -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .join("../../fixtures/kernel-vectors/vars-float/var_float_vectors.tsv")
}

fn hex_le(s: &str) -> String {
    let mut out = String::with_capacity(s.len() * 4);
    for u in s.encode_utf16() {
        out.push_str(&format!("{:02x}{:02x}", (u & 0xFF) as u8, (u >> 8) as u8));
    }
    out
}

fn hex_le_units(units: &[u16]) -> String {
    let mut out = String::with_capacity(units.len() * 4);
    for &u in units {
        out.push_str(&format!("{:02x}{:02x}", (u & 0xFF) as u8, (u >> 8) as u8));
    }
    out
}

fn units_from_hex_le(hex: &str) -> Vec<u16> {
    assert!(hex.len() % 4 == 0, "bad utf16 hex length: {hex}");
    let bytes: Vec<u8> = (0..hex.len())
        .step_by(2)
        .map(|i| u8::from_str_radix(&hex[i..i + 2], 16).expect("hex byte"))
        .collect();
    bytes
        .chunks_exact(2)
        .map(|c| u16::from_le_bytes([c[0], c[1]]))
        .collect()
}

fn bits(hex: &str) -> ErbReal {
    ErbReal::from_bits(u64::from_str_radix(hex, 16).expect("hex bits"))
}

fn bits_hex(v: ErbReal) -> String {
    format!("{:016x}", v.bits())
}

/// 回放期间的浮动状态：每个 case 一套全新 store + 各存储族的列序号分配器。
struct Replay {
    store: VariableStore,
    next_f1: u16,
    next_dyn: u16,
    next_int: u16,
    next_str: u16,
}

impl Replay {
    fn new() -> Self {
        let mut store = VariableStore::empty(0);
        // 与 Kotlin 注册表同口径：LOCALF/ARGF 档位长度 10（VariableSizes.float1D，
        // VariableSizes.kt:136,469；VariableRegistry.kt:356-374）；RESULTF 是 dataFloat[1]
        // 的 0 维包装（def.index = 1，第 0 格留空不可达，VariableRegistry.kt:375-389）。
        store.define(make_def("LOCALF", Storage::LocalFloat, 0, &[10], true));
        store.define(make_def("ARGF", Storage::LocalFloat, 1, &[10], true));
        store.define(make_def("RESULTF", Storage::Float0, 1, &[], true));
        Replay { store, next_f1: 0, next_dyn: 0, next_int: 0, next_str: 0 }
    }

    fn parse_idx(tok: &str) -> Vec<i64> {
        if tok == "-" {
            return Vec::new();
        }
        tok.split(',').map(|s| s.parse::<i64>().expect("idx")).collect()
    }

    fn def(&mut self, args: &str) -> String {
        let t: Vec<&str> = args.split(' ').collect();
        assert_eq!(t.len(), 6, "DEF args: {args}");
        let (kind, name, func, dims_s, default_bits, rw) =
            (t[0], t[1], t[2], t[3], t[4], t[5]);
        let dims: Vec<u32> = if dims_s == "-" {
            Vec::new()
        } else {
            dims_s.split(',').map(|s| s.parse::<u32>().expect("dim")).collect()
        };
        let writable = rw == "rw";
        let (storage, index) = match kind {
            "G" | "P" => {
                let i = self.next_f1;
                self.next_f1 += 1;
                (Storage::Float1, i)
            }
            "D" => {
                let i = self.next_dyn;
                self.next_dyn += 1;
                (Storage::DynamicFloat, i)
            }
            "I" => {
                let i = self.next_int;
                self.next_int += 1;
                (Storage::GInt1, i)
            }
            "S" => {
                let i = self.next_str;
                self.next_str += 1;
                (Storage::GStr1, i)
            }
            other => panic!("unknown DEF kind {other}"),
        };
        let mut def = make_def(name, storage, index, &dims, writable);
        // 全是 `#DIM/#DIMF` 声明的用户变量（Kotlin UserVar 分支）。
        def.is_user = true;
        // G = `#DIM GLOBAL` 静态（resetLocalValues 跳过、resetGlobalValues 复位）；
        // P/D 是私有（不进全局组）。
        def.is_global = kind == "G";
        // 私有变量（P/D）挂在所属函数键下：enter_function 自动 scopeIn 本函数私有动态变量
        // （Kotlin privateVars[funcKey]，VariableStore.kt:3339-3344）。
        if kind != "G" && func != "-" {
            def.private_of = Some(func.to_ascii_uppercase());
        }
        let id = self.store.define(def);
        if matches!(kind, "G" | "P" | "D") {
            self.store
                .set_float_default(id, bits(default_bits).0)
                .expect("set_float_default");
        }
        "OK".to_string()
    }

    fn exec(&mut self, op: &str, args: &str) -> String {
        let t: Vec<&str> = args.split(' ').collect();
        let result: Result<String, StoreFault> = match op {
            "DEF" => return self.def(args),
            "ENTER" => self.store.enter_function(t[0]).map(|_| "OK".into()),
            "LEAVE" => {
                self.store.leave_function();
                Ok("OK".into())
            }
            "FRAME" => {
                let (func, local, arg) = (t[0], t[1].parse::<usize>().unwrap(), t[2].parse::<usize>().unwrap());
                let base_lf = self.store.def_by_id(self.store.def_id("LOCALF").unwrap()).unwrap().dims[0] as usize;
                let base_ag = self.store.def_by_id(self.store.def_id("ARGF").unwrap()).unwrap().dims[0] as usize;
                let n_lf = resolve_local_float_size(false, base_lf, local, arg);
                let n_ag = resolve_local_float_size(true, base_ag, local, arg);
                self.store
                    .set_local_float_size(func, "LOCALF", n_lf)
                    .and_then(|_| self.store.set_local_float_size(func, "ARGF", n_ag))
                    .map(|_| "OK".to_string())
            }
            "RESET" => {
                self.store.reset_values();
                Ok("OK".into())
            }
            "RESETL" => {
                self.store.reset_local_values();
                Ok("OK".into())
            }
            "RESETG" => {
                self.store.reset_global_float_values();
                Ok("OK".into())
            }
            "CLEARL" => {
                self.store.clear_local_float_values();
                Ok("OK".into())
            }
            "WF" => {
                let idx = Self::parse_idx(t[1]);
                self.store.write_real(t[0], &idx, bits(t[2])).map(|_| "OK".into())
            }
            "RF" => {
                let idx = Self::parse_idx(t[1]);
                self.store.read_real(t[0], &idx).map(|v| format!("={}", bits_hex(v)))
            }
            "AF" => {
                let idx = Self::parse_idx(t[1]);
                self.store.add_assign_real(t[0], &idx, bits(t[2])).map(|v| format!("={}", bits_hex(v)))
            }
            "WI" => {
                let idx = Self::parse_idx(t[1]);
                let v: i64 = t[2].parse().unwrap();
                self.store.write_int(t[0], &idx, v).map(|_| "OK".into())
            }
            "RI" => {
                let idx = Self::parse_idx(t[1]);
                self.store.read_int(t[0], &idx).map(|v| format!("={v}"))
            }
            "WS" => {
                let idx = Self::parse_idx(t[1]);
                let units = if t[2] == "_" { Vec::new() } else { units_from_hex_le(t[2]) };
                let s = ErbStr::from_units(&units);
                self.store.write_str(t[0], &idx, &s).map(|_| "OK".into())
            }
            "RS" => {
                let idx = Self::parse_idx(t[1]);
                self.store
                    .read_str(t[0], &idx)
                    .map(|s| format!("={}", hex_le_units(s.units())))
            }
            other => panic!("unknown op {other}"),
        };
        match result {
            Ok(s) => s,
            Err(e) => format!("ERR={}", hex_le(&e.to_string())),
        }
    }
}

#[test]
fn float_vectors_replay_kotlin_tsv() {
    let text = fs::read_to_string(fixture_path()).expect("read var_float_vectors.tsv");
    let mut by_case: HashMap<String, Replay> = HashMap::new();
    let mut checked = 0usize;
    let mut errs = 0usize;
    let mut vals = 0usize;
    let mut cases: Vec<String> = Vec::new();
    for (ln, line) in text.lines().enumerate() {
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        let cols: Vec<&str> = line.split('\t').collect();
        assert_eq!(cols.len(), 6, "line {}: {}", ln + 1, line);
        let (case_id, seq, _tags, op, args, expected) =
            (cols[0], cols[1].parse::<u32>().unwrap(), cols[2], cols[3], cols[4], cols[5]);
        if !cases.iter().any(|c| c == case_id) {
            cases.push(case_id.to_string());
        }
        let rp = by_case.entry(case_id.to_string()).or_insert_with(Replay::new);
        let actual = rp.exec(op, args);
        assert_eq!(
            expected, actual,
            "case={case_id} seq={seq} op={op} args={args} (tsv line {})\nexpected: {expected}\nactual:   {actual}",
            ln + 1
        );
        checked += 1;
        if expected.starts_with("ERR=") {
            errs += 1;
        } else if expected.starts_with('=') {
            vals += 1;
        }
    }
    assert!(checked >= 100, "expected >= 100 float rows, got {checked}");
    assert!(errs >= 20, "expected broad error coverage, got {errs} ERR rows");
    assert!(vals >= 30, "expected broad value coverage, got {vals} '=' rows");
    assert!(
        checked - errs - vals >= 35,
        "expected broad OK coverage, got {} OK rows",
        checked - errs - vals
    );
    for want in [
        "global_1d_rw_reset",
        "static_private_1d_frame_reset",
        "dynamic_private_1d_scope",
        "float1_type_errors_bounds",
        "float_local_lf_argf_reset",
        "float1_ieee_bits",
        "resultf_scalar_0d",
    ] {
        assert!(cases.iter().any(|c| c == want), "missing case {want} in {cases:?}");
    }
}

// ============================================================================
// 以下为 Rust 定向用例：Kotlin 声明期拒收的保留形状（2D/3D/CHARADATA）与
// 预算/复位细节。锚：4.981 `#DIMF` 形状检查 `VariableData.cs:469-474,553-559,585-591`
// （转引 `VariableStore.kt` / `recon/core-vars-entity.md:128`：DIMF 只 1D、CHARADATA 多维拒收；
// fork-src 不在本机，语义以 Kotlin `checkFloatDimShape` 实测为准，C# 行号 TODO(verify)）。
// ============================================================================

fn float_store(defs: Vec<VarDef>, chara: usize) -> VariableStore {
    VariableStore::from_defs(defs, chara)
}

#[test]
fn reserved_float2_float3_row_major_and_oob() {
    let d2 = make_def("D2", Storage::Float2, 0, &[2, 3], true);
    let d3 = make_def("D3", Storage::Float3, 0, &[2, 2, 3], true);
    let mut s = float_store(vec![d2, d3], 0);
    // 2D：[i][j] 按行优先线性化（i*3+j），互不串格。
    for i in 0..2i64 {
        for j in 0..3i64 {
            s.write_real("D2", &[i, j], ErbReal((i * 3 + j) as f64 + 0.5)).unwrap();
        }
    }
    for i in 0..2i64 {
        for j in 0..3i64 {
            assert_eq!(s.read_real("D2", &[i, j]).unwrap().bits(), ((i * 3 + j) as f64 + 0.5).to_bits());
        }
    }
    // 3D：[i][j][k] → ((i*2)+j)*3+k。
    for i in 0..2i64 {
        for j in 0..2i64 {
            for k in 0..3i64 {
                s.write_real("D3", &[i, j, k], ErbReal((i * 100 + j * 10 + k) as f64)).unwrap();
            }
        }
    }
    for i in 0..2i64 {
        for j in 0..2i64 {
            for k in 0..3i64 {
                assert_eq!(
                    s.read_real("D3", &[i, j, k]).unwrap().bits(),
                    ((i * 100 + j * 10 + k) as f64).to_bits()
                );
            }
        }
    }
    // 逐维越界：报越界的维号（1 基），文案与 Kotlin oorVarArg 同形。
    let e = s.read_real("D2", &[2, 0]).unwrap_err();
    assert!(matches!(e, StoreFault::Oor { arg_no: 1, val: 2, .. }), "{e:?}");
    assert_eq!(e.to_string(), "数组变量\"D2\"的第1参数(2)超出数组范围");
    let e = s.write_real("D2", &[1, -1], bits("3ff0000000000000")).unwrap_err();
    assert!(matches!(e, StoreFault::Oor { arg_no: 2, val: -1, .. }), "{e:?}");
    assert_eq!(e.to_string(), "数组变量\"D2\"的第2参数(-1)超出数组范围");
    let e = s.read_real("D3", &[0, 2, 0]).unwrap_err();
    assert!(matches!(e, StoreFault::Oor { arg_no: 2, val: 2, .. }), "{e:?}");
    let e = s.read_real("D3", &[0, 0, 3]).unwrap_err();
    assert!(matches!(e, StoreFault::Oor { arg_no: 3, val: 3, .. }), "{e:?}");
    assert_eq!(e.to_string(), "数组变量\"D3\"的第3参数(3)超出数组范围");
    // ArgCount。
    let e = s.read_real("D2", &[0]).unwrap_err();
    assert_eq!(e.to_string(), "变量 D2 需要 2 个下标（实际 1）");
    let e = s.write_real("D3", &[0, 0], bits("3ff0000000000000")).unwrap_err();
    assert_eq!(e.to_string(), "变量 D3 需要 3 个下标（实际 2）");
}

#[test]
fn reserved_chara_float_shapes_and_chara_oob() {
    // 角色 1D/2D/3D 保留族：行内 stride = row_len，char 位在最前（arg_no 1）。
    let c1 = make_def("CF1", Storage::CFloat1, 0, &[3], true);
    let c2 = make_def("CF2", Storage::CFloat2, 0, &[2, 2], true);
    let c3 = make_def("CF3", Storage::CFloat3, 0, &[2, 2, 2], true);
    let mut s = float_store(vec![c1, c2, c3], 4);
    s.write_real("CF1", &[2, 1], ErbReal(2.5)).unwrap();
    s.write_real("CF1", &[3, 1], ErbReal(-3.5)).unwrap();
    assert_eq!(s.read_real("CF1", &[2, 1]).unwrap().0, 2.5);
    assert_eq!(s.read_real("CF1", &[3, 1]).unwrap().0, -3.5);
    assert_eq!(s.read_real("CF1", &[0, 1]).unwrap().0, 0.0);
    s.write_real("CF2", &[3, 1, 0], ErbReal(7.5)).unwrap();
    assert_eq!(s.read_real("CF2", &[3, 1, 0]).unwrap().0, 7.5);
    assert_eq!(s.read_real("CF2", &[3, 0, 1]).unwrap().0, 0.0);
    s.write_real("CF3", &[1, 1, 1, 1], ErbReal(9.25)).unwrap();
    assert_eq!(s.read_real("CF3", &[1, 1, 1, 1]).unwrap().0, 9.25);
    assert_eq!(s.read_real("CF3", &[0, 1, 1, 1]).unwrap().0, 0.0);
    // 角色位越界（arg_no 1）与逐维越界（arg_no = 维 + 1）。
    let e = s.read_real("CF1", &[4, 0]).unwrap_err();
    assert!(matches!(e, StoreFault::CharaOor { arg_no: 1, val: 4, .. }), "{e:?}");
    assert_eq!(e.to_string(), "角色数组变量\"CF1\"的第1个变量(4)超出角色登记编号的最大范围");
    let e = s.write_real("CF1", &[-1, 0], bits("3ff0000000000000")).unwrap_err();
    assert!(matches!(e, StoreFault::CharaOor { arg_no: 1, val: -1, .. }), "{e:?}");
    let e = s.read_real("CF2", &[0, 2, 0]).unwrap_err();
    assert!(matches!(e, StoreFault::CharaOor { arg_no: 2, val: 2, .. }), "{e:?}");
    assert_eq!(e.to_string(), "角色数组变量\"CF2\"的第2个变量(2)超出角色登记编号的最大范围");
    let e = s.read_real("CF3", &[0, 0, 0, 2]).unwrap_err();
    assert!(matches!(e, StoreFault::CharaOor { arg_no: 4, val: 2, .. }), "{e:?}");
    // ArgCount = rank + 1。
    let e = s.read_real("CF2", &[0, 0]).unwrap_err();
    assert_eq!(e.to_string(), "变量 CF2 需要 3 个下标（实际 2）");
    // 与整数角色变量同口径：write_int 报浮点实型。
    let e = s.write_int("CF1", &[0, 0], 1).unwrap_err();
    assert_eq!(e.to_string(), "变量 CF1 是浮点变量，不能写入整数");
}

#[test]
fn float0_zero_dim_readonly_and_reset_scope() {
    let rw = make_def("F0", Storage::Float0, 0, &[], true);
    let ro = make_def("F0RO", Storage::Float0, 1, &[], false);
    let mut s = float_store(vec![rw, ro], 0);
    assert_eq!(s.read_real("F0", &[]).unwrap().bits(), 0);
    // -0.0 / NaN payload 位模式原样往返。
    s.write_real("F0", &[], bits("8000000000000000")).unwrap();
    assert_eq!(bits_hex(s.read_real("F0", &[]).unwrap()), "8000000000000000");
    s.write_real("F0", &[], bits("7ff8000000000005")).unwrap();
    assert_eq!(bits_hex(s.read_real("F0", &[]).unwrap()), "7ff8000000000005");
    // 带下标 → ZeroDVarHasArg（VariableParser.cs:178 / LangText.kt:524）。
    let e = s.read_real("F0", &[0]).unwrap_err();
    assert!(matches!(e, StoreFault::ZeroDArg { .. }), "{e:?}");
    assert_eq!(e.to_string(), "变量\"F0\"不是数组却带了一个参数");
    let e = s.write_real("F0", &[0, 1], bits("3ff0000000000000")).unwrap_err();
    assert_eq!(e.to_string(), "变量\"F0\"不是数组却带了一个参数");
    // 只读标量：写先被常量闸拒（Rust store 层口径；Kotlin 常量闸在解析期 ArgBuilders）。
    let e = s.write_real("F0RO", &[], bits("3ff0000000000000")).unwrap_err();
    assert!(matches!(e, StoreFault::NotWritable { .. }), "{e:?}");
    assert_eq!(e.to_string(), "变量 F0RO 是常量，不能赋值");
    assert_eq!(s.read_real("F0RO", &[]).unwrap().bits(), 0);
    // resetValues 清 Float0；resetLocalValues / resetGlobalFloatValues 不动它
    // （VariableStore.kt:4329-4333 floatScalars.fill(0.0) 只在 resetValues）。
    s.reset_values();
    assert_eq!(s.read_real("F0", &[]).unwrap().bits(), 0);
    s.write_real("F0", &[], bits("8000000000000000")).unwrap();
    s.reset_local_values();
    assert_eq!(bits_hex(s.read_real("F0", &[]).unwrap()), "8000000000000000");
    s.reset_global_float_values();
    assert_eq!(bits_hex(s.read_real("F0", &[]).unwrap()), "8000000000000000");
}

#[test]
fn reset_local_vs_global_and_const_and_dynamic_are_exact() {
    let mut g = make_def("FG", Storage::Float1, 0, &[2], true);
    g.is_global = true;
    let mut p = make_def("FP", Storage::Float1, 1, &[2], true);
    p.is_global = false;
    let ro = make_def("FRO", Storage::Float1, 2, &[2], false);
    let d = make_def("FD", Storage::DynamicFloat, 0, &[2], true);
    let mut s = float_store(vec![g, p, ro, d], 0);
    s.set_float_default(s.def_id("FG").unwrap(), 1.5).unwrap();
    s.set_float_default(s.def_id("FP").unwrap(), 2.5).unwrap();
    s.set_float_default(s.def_id("FRO").unwrap(), 3.5).unwrap();
    s.set_float_default(s.def_id("FD").unwrap(), 4.5).unwrap();
    // 静态用户变量默认值即刻广播（StaticFloatUserVar.arr() 首次访问按 defaultValue 分配）。
    assert_eq!(s.read_real("FG", &[0]).unwrap().0, 1.5);
    assert_eq!(s.read_real("FP", &[0]).unwrap().0, 2.5);
    assert_eq!(s.read_real("FRO", &[0]).unwrap().0, 3.5);
    s.write_real("FG", &[0], ErbReal(10.0)).unwrap();
    s.write_real("FP", &[0], ErbReal(20.0)).unwrap();
    // resetLocalValues：清非 GLOBAL 的静态可写（FP → 默认），跳过 GLOBAL（FG 保留）。
    s.reset_local_values();
    assert_eq!(s.read_real("FG", &[0]).unwrap().0, 10.0);
    assert_eq!(s.read_real("FP", &[0]).unwrap().0, 2.5);
    // resetGlobalValues：清 GLOBAL（FG → 默认），不动私有静态（再次写 FP 后保持）。
    s.write_real("FP", &[0], ErbReal(30.0)).unwrap();
    s.reset_global_float_values();
    assert_eq!(s.read_real("FG", &[0]).unwrap().0, 1.5);
    assert_eq!(s.read_real("FP", &[0]).unwrap().0, 30.0);
    // 动态浮点：作用域外读写都报「动态变量 … 在当前作用域外被访问」，且不进两组 reset。
    let e = s.read_real("FD", &[0]).unwrap_err();
    assert!(matches!(e, StoreFault::DynamicOutsideScope { .. }), "{e:?}");
    assert_eq!(e.to_string(), "动态变量 FD 在当前作用域外被访问");
    let e = s.write_real("FD", &[0], bits("3ff0000000000000")).unwrap_err();
    assert_eq!(e.to_string(), "动态变量 FD 在当前作用域外被访问");
    let fd = s.def_id("FD").unwrap();
    s.float_scope_in(fd).unwrap();
    // 作用域内首次分配按声明初值广播（DynamicFloatUserVar.arr() → newScopeArray(defaultsFloat)）。
    assert_eq!(s.read_real("FD", &[1]).unwrap().0, 4.5);
    s.write_real("FD", &[0], ErbReal(40.0)).unwrap();
    s.reset_local_values();
    s.reset_global_float_values();
    assert_eq!(s.read_real("FD", &[0]).unwrap().0, 40.0);
    s.float_scope_out(fd).unwrap();
    assert!(matches!(s.read_real("FD", &[0]), Err(StoreFault::DynamicOutsideScope { .. })));
    // 只读浮点：写 → NotWritable；读可用；plus 先读后写 → NotWritable 且值不变。
    let e = s.write_real("FRO", &[0], bits("3ff0000000000000")).unwrap_err();
    assert!(matches!(e, StoreFault::NotWritable { .. }), "{e:?}");
    assert_eq!(e.to_string(), "变量 FRO 是常量，不能赋值");
    assert_eq!(s.add_assign_real("FRO", &[0], bits("3ff0000000000000")).unwrap_err().to_string(), "变量 FRO 是常量，不能赋值");
    assert_eq!(s.read_real("FRO", &[0]).unwrap().0, 3.5);
}

#[test]
fn dynamic_float_nested_scope_and_budget() {
    let d = make_def("FD", Storage::DynamicFloat, 0, &[4], true);
    let mut s = float_store(vec![d], 0);
    s.set_float_default(s.def_id("FD").unwrap(), 1.25).unwrap();
    let id = s.def_id("FD").unwrap();
    let base = s.usage(BudgetClass::Variables);
    s.float_scope_in(id).unwrap();
    assert_eq!(s.usage(BudgetClass::Variables), base + 4 * 8);
    s.write_real("FD", &[0], ErbReal(9.0)).unwrap();
    // 重入作用域：旧数据压栈、新数据按默认值广播（DynamicFloatUserVar.scopeIn）。
    s.float_scope_in(id).unwrap();
    assert_eq!(s.usage(BudgetClass::Variables), base + 2 * 4 * 8);
    assert_eq!(s.read_real("FD", &[0]).unwrap().0, 1.25);
    s.float_scope_out(id).unwrap();
    assert_eq!(s.usage(BudgetClass::Variables), base + 4 * 8);
    assert_eq!(s.read_real("FD", &[0]).unwrap().0, 9.0);
    s.float_scope_out(id).unwrap();
    assert_eq!(s.usage(BudgetClass::Variables), base);
    assert!(matches!(s.read_real("FD", &[0]), Err(StoreFault::DynamicOutsideScope { .. })));
    // 预算不足时 scopeIn 原子失败：不分配、压栈、不改数据。
    let mut s2 = float_store(vec![make_def("FD2", Storage::DynamicFloat, 0, &[4], true)], 0);
    let id2 = s2.def_id("FD2").unwrap();
    s2.install_budget(Box::new(eratw_vm_store::LedgerBudget::new(8))).unwrap();
    let e = s2.float_scope_in(id2).unwrap_err();
    assert!(matches!(e, StoreFault::OutOfMemory(_)), "{e:?}");
    assert!(matches!(s2.read_real("FD2", &[0]), Err(StoreFault::DynamicOutsideScope { .. })));
    assert_eq!(s2.usage(BudgetClass::Variables), 0);
    // 预算足够后同一 store 能正常进入作用域（失败未留残余状态）。
    let mut s3 = float_store(vec![make_def("FD3", Storage::DynamicFloat, 0, &[4], true)], 0);
    let id3 = s3.def_id("FD3").unwrap();
    s3.install_budget(Box::new(eratw_vm_store::LedgerBudget::new(32))).unwrap();
    s3.float_scope_in(id3).unwrap();
    assert_eq!(s3.usage(BudgetClass::Variables), 32);
}

#[test]
fn float_type_matrix_and_undefined() {
    let d = make_def("F1", Storage::Float1, 0, &[2], true);
    let i = make_def("I1", Storage::GInt1, 0, &[2], true);
    let mut st = make_def("S1", Storage::GStr1, 0, &[2], true);
    st.writable = false;
    let mut s = float_store(vec![d, i, st], 0);
    // 浮点变量用于整数/字符串读写入口：文案照 Kotlin wrongTypeError 实型感知分支。
    assert_eq!(s.read_int("F1", &[0]).unwrap_err().to_string(), "变量 F1 是浮点变量，不能当整数读取");
    assert_eq!(s.write_int("F1", &[0], 1).unwrap_err().to_string(), "变量 F1 是浮点变量，不能写入整数");
    assert_eq!(s.read_str("F1", &[0]).unwrap_err().to_string(), "变量 F1 是浮点变量，不能当字符串读取");
    assert_eq!(s.write_str("F1", &[0], &ErbStr::empty()).unwrap_err().to_string(), "变量 F1 是浮点变量，不能写入字符串");
    // 非浮点变量用于浮点入口：不是浮点变量（4.981 CallNonFloatAsFloat）。
    assert_eq!(s.read_real("I1", &[0]).unwrap_err().to_string(), "变量 I1 不是浮点变量");
    assert_eq!(s.write_real("I1", &[0], bits("3ff0000000000000")).unwrap_err().to_string(), "变量 I1 不是浮点变量");
    assert_eq!(s.read_real("S1", &[0]).unwrap_err().to_string(), "变量 S1 不是浮点变量");
    // 未定义保留输入原名（不归一）。
    let e = s.read_real("no_f", &[0]).unwrap_err();
    assert!(matches!(&e, StoreFault::Undefined { name } if name == "no_f"), "{e:?}");
    assert_eq!(e.to_string(), "未定义的变量 no_f");
    // 类型错先于越界/参数个数（Kotlin resolveFloatEntry 先于 checkFlat）。
    assert_eq!(s.read_real("I1", &[99]).unwrap_err().to_string(), "变量 I1 不是浮点变量");
    assert_eq!(s.read_int("F1", &[99]).unwrap_err().to_string(), "变量 F1 是浮点变量，不能当整数读取");
    // VarType 面：make_def 给浮点族的类型都是 Float。
    for storage in [Storage::Float0, Storage::Float1, Storage::Float2, Storage::Float3, Storage::CFloat1, Storage::CFloat2, Storage::CFloat3, Storage::LocalFloat, Storage::DynamicFloat] {
        assert_eq!(make_def("X", storage, 0, &[1], true).typ, VarType::Float);
    }
}