//! K0 store 语义定向回归：浮点 `#DIMF` 读写/类型文案、CSV 初值与 `CSV_28`、ITEMPRICE 写保护、
//! 稠密/稀疏优先级与未定义变量文案。
//!
//! C# 锚：`reference/emuera-cs/`（1.824）与 `reference/emuera-skia-4.981/`（4.981 fork）；
//! Kotlin 锚：`eratw-android/core-vm` 的 `VariableStore.kt`。

use eratw_vm_store::{
    make_def, system_defs, ErbReal, ErbStr, Storage, StoreFault, VarType, VariableStore, MAX_DATA,
};

fn es(s: &str) -> ErbStr {
    ErbStr::from_str(s)
}

fn with_float_var() -> VariableStore {
    let mut defs = system_defs();
    let idx = defs
        .iter()
        .filter(|d| d.storage == Storage::Float1)
        .map(|d| d.index)
        .max()
        .map(|m| m + 1)
        .unwrap_or(0);
    defs.push(make_def("UF1", Storage::Float1, idx, &[4], true));
    VariableStore::from_defs(defs, 2)
}

#[test]
fn float_user_var_read_write_bits_and_reset() {
    let mut s = with_float_var();
    assert_eq!(s.read_real("UF1", &[0]).unwrap().bits(), 0.0f64.to_bits());
    s.write_real("UF1", &[3], ErbReal::from_bits((-2.25f64).to_bits()))
        .unwrap();
    assert_eq!(s.read_real("UF1", &[3]).unwrap().bits(), (-2.25f64).to_bits());
    // IEEE-754 位模式原样保存：-0.0 不退化成 +0.0。
    s.write_real("UF1", &[2], ErbReal::from_bits((-0.0f64).to_bits()))
        .unwrap();
    assert_eq!(s.read_real("UF1", &[2]).unwrap().bits(), (-0.0f64).to_bits());
    // 越界 / 参数个数：走 check_flat_inner（Kotlin checkAndSlot 的 Rust 镜像）。
    let e = s.read_real("UF1", &[4]).unwrap_err();
    assert!(matches!(e, StoreFault::Oor { .. }), "got {e:?}");
    assert!(s
        .read_real("UF1", &[])
        .unwrap_err()
        .to_string()
        .contains("需要 1 个下标"));
    // resetValues 只清标量；用户数组的初值复位是 resetLocalValues。
    s.reset_values();
    assert_eq!(s.read_real("UF1", &[3]).unwrap().bits(), (-2.25f64).to_bits());
    s.reset_local_values();
    assert_eq!(s.read_real("UF1", &[3]).unwrap().bits(), 0.0f64.to_bits());
    assert_eq!(s.read_real("UF1", &[2]).unwrap().bits(), 0.0f64.to_bits());
}

#[test]
fn all_float_lanes_scalar_2d_3d_and_chara() {
    use eratw_vm_store::Storage::*;
    let mut s = VariableStore::empty(3);
    for (name, st, dims, idx) in [
        ("F0", Float0, vec![], 0),
        ("F1", Float1, vec![4], 1),
        ("F2", Float2, vec![2, 3], 0),
        ("F3", Float3, vec![2, 2, 2], 0),
        ("CF1", CFloat1, vec![2], 0),
        ("CF2", CFloat2, vec![2, 2], 1),
        ("CF3", CFloat3, vec![2, 3, 4], 2),
    ] {
        s.define(make_def(name, st, idx, &dims, true));
    }
    // rank0：无下标读写；任何下标都报 ZeroDArg（Kotlin checkFloatScalarSlot）。
    s.write_real("F0", &[], ErbReal::from_bits((-0.0f64).to_bits())).unwrap();
    assert_eq!(s.read_real("F0", &[]).unwrap().bits(), (-0.0f64).to_bits());
    let e = s.read_real("F0", &[0]).unwrap_err();
    assert!(matches!(e, StoreFault::ZeroDArg { .. }), "got {e:?}");
    // 2D/3D 扁平化顺序：最后一维最快。
    s.write_real("F2", &[1, 2], ErbReal::from_bits(2.5f64.to_bits())).unwrap();
    assert_eq!(s.read_real("F2", &[1, 2]).unwrap().0, 2.5);
    s.write_real("F3", &[1, 1, 1], ErbReal::from_bits(3.5f64.to_bits())).unwrap();
    assert_eq!(s.read_real("F3", &[1, 1, 1]).unwrap().0, 3.5);
    assert!(matches!(s.read_real("F3", &[1, 1, 2]), Err(StoreFault::Oor { .. })));
    assert!(matches!(s.read_real("F3", &[1, 1]), Err(StoreFault::ArgCount { .. })));
    // 角色前缀 + 元素下标；行乘数来自 chara_count。
    s.write_real("CF2", &[2, 1, 1], ErbReal::from_bits(4.25f64.to_bits())).unwrap();
    assert_eq!(s.read_real("CF2", &[2, 1, 1]).unwrap().0, 4.25);
    assert_eq!(s.read_real("CF2", &[0, 1, 1]).unwrap().0, 0.0);
    assert!(matches!(s.read_real("CF2", &[3, 0, 0]), Err(StoreFault::CharaOor { .. })));
    s.write_real("CF3", &[2, 1, 2, 3], ErbReal::from_bits(5.75f64.to_bits())).unwrap();
    assert_eq!(s.read_real("CF3", &[2, 1, 2, 3]).unwrap().0, 5.75);
    assert!(matches!(s.read_real("CF3", &[2, 1, 2, 4]), Err(StoreFault::CharaOor { .. })));
    // 类型检查：浮点列拒绝整数/字符串读写。
    assert!(matches!(s.read_int("F1", &[0]), Err(StoreFault::NotInt { actual: VarType::Float, .. })));
    assert!(matches!(s.write_int("CF1", &[0, 0], 1), Err(StoreFault::NotIntWrite { actual: VarType::Float, .. })));
    assert!(matches!(s.read_str("F2", &[0, 0]), Err(StoreFault::NotStr { actual: VarType::Float, .. })));
    assert!(matches!(s.write_str("F3", &[0, 0, 0], &es("x")), Err(StoreFault::NotStrWrite { actual: VarType::Float, .. })));
}

#[test]
fn float_defaults_readonly_and_local_frame_lifecycle() {
    use eratw_vm_store::Storage::*;
    let mut s = VariableStore::empty(2);
    let f2 = s.define(make_def("DEF2", Float2, 0, &[2, 2], true));
    s.set_float_default(f2, 7.5).unwrap();
    assert_eq!(s.read_real("DEF2", &[1, 1]).unwrap().0, 7.5);
    let ro = s.define(make_def("RO", Float1, 0, &[2], false));
    s.write_real("RO", &[0], ErbReal::from_bits(1.0f64.to_bits())).err();
    let e = s.write_real_def(ro, &[0], ErbReal::from_bits(1.0f64.to_bits())).unwrap_err();
    assert!(matches!(e, StoreFault::NotWritable { .. }), "got {e:?}");
    assert_eq!(s.read_real("RO", &[0]).unwrap().0, 0.0);
    let lf = s.define(make_def("LOCF", LocalFloat, 0, &[4], true));
    // LOCALF/ARGF 是内建局部数组、无声明初值：set_float_default 对它是 no-op，
    // 未分配读 0.0、首次写分配零填充（VariableStore.kt:906,931）。
    s.set_float_default(lf, 1.25).unwrap();
    let before = s.usage(eratw_vm_store::BudgetClass::Variables);
    assert!(matches!(s.read_real("LOCF", &[0]), Err(StoreFault::FloatLocalOutsideFrame { .. })));
    s.enter_function("FuncA").unwrap();
    assert_eq!(s.read_real("LOCF", &[0]).unwrap().0, 0.0);
    s.write_real("LOCF", &[3], ErbReal::from_bits((-3.5f64).to_bits())).unwrap();
    assert_eq!(s.read_real("LOCF", &[0]).unwrap().0, 0.0);
    assert_eq!(s.usage(eratw_vm_store::BudgetClass::Variables), before + 4 * 8);
    // 递归帧共享同一函数局部实例。
    s.enter_function("FuncA").unwrap();
    assert_eq!(s.read_real("LOCF", &[3]).unwrap().0, -3.5);
    s.leave_function();
    assert_eq!(s.read_real("LOCF", &[3]).unwrap().0, -3.5);
    s.leave_function();
    assert!(matches!(s.read_real("LOCF", &[0]), Err(StoreFault::FloatLocalOutsideFrame { .. })));
    // 另一函数键隔离；尺寸覆盖后旧数组释放，再写按新尺寸分配。
    s.enter_function("FuncB").unwrap();
    s.set_local_float_size("FuncB", "LOCF", 2).unwrap();
    assert!(matches!(s.read_real("LOCF", &[2]), Err(StoreFault::Oor { .. })));
    s.write_real("LOCF", &[1], ErbReal::from_bits(2.0f64.to_bits())).unwrap();
    assert_eq!(s.read_real("LOCF", &[1]).unwrap().0, 2.0);
    s.leave_function();
    s.enter_function("FuncA").unwrap();
    assert_eq!(s.read_real("LOCF", &[3]).unwrap().0, -3.5);
    // resetLocalValues 对已分配局部数组 fill(0.0) 但不丢实例（VariableStore.kt:4436-4438）⇒ 预算不退还。
    s.reset_local_values();
    assert_eq!(s.read_real("LOCF", &[3]).unwrap().0, 0.0);
    assert_eq!(s.usage(eratw_vm_store::BudgetClass::Variables), before + 4 * 8 + 2 * 8);
    // clearLocalValues 丢弃全部局部实例并释放预算（VariableStore.kt:4450-4453）。
    s.clear_local_float_values();
    assert_eq!(s.usage(eratw_vm_store::BudgetClass::Variables), before);
    assert_eq!(s.read_real("LOCF", &[3]).unwrap().0, 0.0);
}

#[test]
fn local_float_size_resolution_matches_kotlin() {
    use eratw_vm_store::resolve_local_float_size as r;
    // Kotlin resolveFloatLocalSize（VariableStore.kt:881-888）：
    // LOCALF: #LOCALFSIZE>0 用声明，否则档位；ARGF: max(档位, 形参声明长)。
    assert_eq!(r(false, 10, 0, 0), 10);
    assert_eq!(r(false, 10, 4, 12), 4);
    assert_eq!(r(false, 10, 0, 12), 10);
    assert_eq!(r(true, 10, 4, 12), 12);
    assert_eq!(r(true, 10, 4, 0), 10);
    assert_eq!(r(true, 20, 0, 5), 20);
    assert_eq!(r(true, 10, 99, 3), 10, "ARGF does not take #LOCALFSIZE");
}

#[test]
fn dynamic_float_scopes_stack_and_release_budget() {
    use eratw_vm_store::Storage::*;
    let mut s = VariableStore::empty(1);
    let d = s.define(make_def("DYN", DynamicFloat, 0, &[3], true));
    s.set_float_default(d, 2.5).unwrap();
    let before = s.usage(eratw_vm_store::BudgetClass::Variables);
    assert!(matches!(s.read_real_def(d, &[0]), Err(StoreFault::DynamicOutsideScope { .. })));
    assert!(s.float_scope_out(d).is_ok(), "scopeOut with no active scope");
    s.float_scope_in(d).unwrap();
    assert_eq!(s.read_real_def(d, &[2]).unwrap().0, 2.5);
    s.write_real_def(d, &[1], ErbReal::from_bits((-1.0f64).to_bits())).unwrap();
    s.float_scope_in(d).unwrap();
    assert_eq!(s.read_real_def(d, &[1]).unwrap().0, 2.5, "nested scope starts at default");
    s.write_real_def(d, &[0], ErbReal::from_bits(9.0f64.to_bits())).unwrap();
    s.float_scope_out(d).unwrap();
    assert_eq!(s.read_real_def(d, &[1]).unwrap().0, -1.0);
    assert_eq!(s.read_real_def(d, &[0]).unwrap().0, 2.5);
    s.float_scope_out(d).unwrap();
    assert!(matches!(s.read_real_def(d, &[0]), Err(StoreFault::DynamicOutsideScope { .. })));
    assert_eq!(s.usage(eratw_vm_store::BudgetClass::Variables), before);
    // 预算闸：3*8 字节分配超限时不改动作用域栈。
    let sink = eratw_vm_store::LedgerBudget::new(before + 3 * 8 - 1);
    s.install_budget(Box::new(sink)).unwrap();
    let e = s.float_scope_in(d).unwrap_err();
    assert!(matches!(e, StoreFault::OutOfMemory(_)), "got {e:?}");
    assert!(matches!(s.read_real_def(d, &[0]), Err(StoreFault::DynamicOutsideScope { .. })));
}

#[test]
fn float_add_assign_and_case_insensitive_name() {
    use eratw_vm_store::Storage::*;
    let mut s = VariableStore::empty(1);
    s.define(make_def("SUM", Float1, 0, &[1], true));
    s.write_real("sum", &[0], ErbReal::from_bits(1.25f64.to_bits())).unwrap();
    let v = s.add_assign_real("SUM", &[0], ErbReal::from_bits(2.5f64.to_bits())).unwrap();
    assert_eq!(v.0, 3.75);
    assert_eq!(s.read_real("SUM", &[0]).unwrap().0, 3.75);
}

#[test]
fn float_type_error_texts_match_store_layer() {
    let mut s = with_float_var();
    // 系统/存储层：Kotlin wrongTypeError（VariableStore.kt:1141-1148）实型感知文案。
    let e = s.read_int("UF1", &[0]).unwrap_err();
    assert!(
        matches!(e, StoreFault::NotInt { actual: VarType::Float, .. }),
        "got {e:?}"
    );
    assert_eq!(e.to_string(), "变量 UF1 是浮点变量，不能当整数读取");
    let e = s.write_int("UF1", &[0], 1).unwrap_err();
    assert_eq!(e.to_string(), "变量 UF1 是浮点变量，不能写入整数");
    let e = s.read_str("UF1", &[0]).unwrap_err();
    assert_eq!(e.to_string(), "变量 UF1 是浮点变量，不能当字符串读取");
    let e = s.write_str("UF1", &[0], &es("x")).unwrap_err();
    assert_eq!(e.to_string(), "变量 UF1 是浮点变量，不能写入字符串");
    // 非浮点变量读写浮点：Kotlin resolveFloatEntry「不是浮点变量」
    // （4.981 VariableToken.GetFloatValue 对非浮点抛 CallNonFloatAsFloat，VariableToken.cs:101-128）。
    let e = s.read_real("INT1_0", &[0]).unwrap_err();
    assert_eq!(e.to_string(), "变量 INT1_0 不是浮点变量");
    let e = s
        .write_real("INT1_0", &[0], ErbReal::from_bits(1.5f64.to_bits()))
        .unwrap_err();
    assert!(
        matches!(e, StoreFault::NotFloat { .. }),
        "got {e:?}"
    );
    assert_eq!(e.to_string(), "变量 INT1_0 不是浮点变量");
    // 未定义浮点变量保留输入名（Kotlin `"未定义的变量 $name"`）。
    let e = s.read_real("no_float", &[0]).unwrap_err();
    assert!(
        matches!(&e, StoreFault::Undefined { name } if name == "no_float"),
        "got {e:?}"
    );
    assert_eq!(e.to_string(), "未定义的变量 no_float");
}

#[test]
fn csv_columns_initial_value_empty_and_immutable() {
    let mut s = VariableStore::new_system(4);
    // 构造期不把 CSV 名驻留进 StringTable：初值是空串（C# `new string[len]` 元素为 null）。
    assert_eq!(s.usage(eratw_vm_store::BudgetClass::Strings), 0);
    for k in 0..29usize {
        let name = format!("CSV_{k}");
        let id = s.def_id(&name).unwrap_or_else(|| panic!("missing {name}"));
        let d = &s.defs()[id as usize];
        assert_eq!(d.typ, VarType::Str);
        assert!(!d.writable, "CSV_{k} must be constant");
        assert_eq!(d.dims[0], MAX_DATA[k]);
        assert_eq!(d.row_len, MAX_DATA[k] as u64);
        assert_eq!(s.read_str_def(id, &[0]).unwrap().to_string(), "");
        assert_eq!(s.read_str_def(id, &[(MAX_DATA[k] - 1) as i64]).unwrap().to_string(), "");
        let e = s.read_str_def(id, &[MAX_DATA[k] as i64]).unwrap_err();
        assert!(matches!(e, StoreFault::Oor { .. }), "CSV_{k} OOB: {e:?}");
        let e = s.write_str_def(id, &[0], &es("x")).unwrap_err();
        assert_eq!(
            e.to_string(),
            format!("变量 {name} 是常量，不能赋值"),
            "CSV_{k} readonly"
        );
    }
    // CSV_28 = MONEYNAME（VariableCode.cs:184 / 4.981 VariableCode.cs:244；Kotlin csvConsts 缺此项）。
    assert_eq!(s.read_str("CSV_28", &[0]).unwrap().to_string(), "");
    assert_eq!(s.read_str("CSV_28", &[99]).unwrap().to_string(), "");
    assert!(matches!(s.read_str("CSV_28", &[100]), Err(StoreFault::Oor { .. })));
    // 写保护先于越界（Kotlin writeStrEntry: isWritable → checkFlat）。
    let e = s.write_str("CSV_28", &[100], &es("x")).unwrap_err();
    assert!(
        matches!(e, StoreFault::NotWritable { .. }),
        "got {e:?}"
    );
}

#[test]
fn itemprice_is_read_only_in_all_write_paths() {
    let mut s = VariableStore::new_system(4);
    let id = s.def_id("INT1_60").expect("ITEMPRICE synthetic def");
    let d = &s.defs()[id as usize];
    assert_eq!(d.dims[0], 1000);
    assert_eq!(d.dims[0], MAX_DATA[6]);
    assert!(!d.writable);
    assert_eq!(s.read_int("INT1_60", &[0]).unwrap(), 0);
    // 4.981 VariableCode.cs:92 `ITEMPRICE = ... | __UNCHANGEABLE__`；
    // 1.824 VariableData.cs:3111 / 4.981 VariableData.cs:281 以 Int1DConstantToken 构造；
    // 写路径抛 AssignToConst（1.824 VariableToken.cs:157-200、Lang.cs:1410）。
    for idx in [0i64, -1, 1000] {
        let e = s.write_int("INT1_60", &[idx], 10).unwrap_err();
        assert!(
            matches!(e, StoreFault::NotWritable { .. }),
            "strict write idx={idx}: {e:?}"
        );
        assert_eq!(e.to_string(), "变量 INT1_60 是常量，不能赋值");
        let e = s.write_int_rt("INT1_60", &[idx], 10).unwrap_err();
        assert!(
            matches!(e, StoreFault::NotWritable { .. }),
            "rt write idx={idx}: {e:?}"
        );
    }
    assert_eq!(s.read_int("INT1_60", &[0]).unwrap(), 0);
    assert_eq!(s.sparse_int_len(), 0);
}

#[test]
fn runtime_dense_wins_and_sparse_is_overflow_only() {
    let mut s = VariableStore::new_system(4);
    // 界内写只进稠密列，不产生稀疏项（4.981 built-in 1D 用 SparseArray，索引界内即 store 值）。
    s.write_int_rt("INT1_0", &[0], 5).unwrap();
    assert_eq!(s.sparse_int_len(), 0);
    assert_eq!(s.read_int("INT1_0", &[0]).unwrap(), 5);
    assert_eq!(s.read_int_rt("INT1_0", &[0]).unwrap(), 5);
    // 越界写进稀疏覆盖层；稠密同值/不同键互不影响。
    s.write_int_rt("INT1_0", &[-1], 7).unwrap();
    assert_eq!(s.sparse_int_len(), 1);
    assert_eq!(s.read_int_rt("INT1_0", &[0]).unwrap(), 5, "dense is not shadowed");
    assert_eq!(s.read_int("INT1_0", &[0]).unwrap(), 5);
    assert_eq!(s.read_int_rt("INT1_0", &[-1]).unwrap(), 7);
    // 严格读仍拒绝越界，绝不回落稀疏层（稀疏层只服务动态/运行期索引）。
    let e = s.read_int("INT1_0", &[-1]).unwrap_err();
    assert!(matches!(e, StoreFault::Oor { .. }), "got {e:?}");
    // 写缺省值删除键。
    s.write_int_rt("INT1_0", &[-1], 0).unwrap();
    assert_eq!(s.sparse_int_len(), 0);
    assert_eq!(s.read_int("INT1_0", &[0]).unwrap(), 5);
    // 字符串同样：界内稠密，越界稀疏。
    s.write_str_rt("CSTR1_0", &[1, 2], &es("dense")).unwrap();
    assert_eq!(s.sparse_str_len(), 0);
    s.write_str_rt("CSTR1_0", &[1, -2], &es("sparse")).unwrap();
    assert_eq!(s.sparse_str_len(), 1);
    assert_eq!(s.read_str("CSTR1_0", &[1, 2]).unwrap().to_string(), "dense");
    assert_eq!(s.read_str_rt("CSTR1_0", &[1, 2]).unwrap().to_string(), "dense");
    assert_eq!(s.read_str_rt("CSTR1_0", &[1, -2]).unwrap().to_string(), "sparse");
}

#[test]
fn undefined_variable_error_includes_input_name() {
    let s = VariableStore::new_system(2);
    let e = s.read_int("no_such_var", &[0]).unwrap_err();
    assert!(
        matches!(&e, StoreFault::Undefined { name } if name == "no_such_var"),
        "got {e:?}"
    );
    assert_eq!(e.to_string(), "未定义的变量 no_such_var");
    let e = s.resolve("also_missing").unwrap_err();
    assert_eq!(e.to_string(), "未定义的变量 also_missing");
}
