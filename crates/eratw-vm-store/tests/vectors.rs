//! POC varstore 正确性向量迁移（V1–V9，116 条）+ 新单测（UTF-16 池、family 稀疏键、
//! REF 位置描述符、预算记账、名字归一化、resetValues）。
//!
//! 原向量：`target\poc\varstore\src\main.rs:751-999`（run_vectors）。
//! 语义锚：见 `poc/poc-varstore.md` 与 `recon/core-vars-entity.md`。

use eratw_vm_store::{
    decide_cdflag, BudgetClass, ErbStr, LedgerBudget, Storage, StoreFault, StringTable,
    VariableStore, MAX_DATA, SPARSE_LIMIT,
};

struct Tester {
    pass: usize,
    fail: usize,
}

impl Tester {
    fn new() -> Self {
        Tester { pass: 0, fail: 0 }
    }
    fn ok(&mut self, cond: bool, name: &str) {
        if cond {
            self.pass += 1;
        } else {
            self.fail += 1;
            println!("VEC FAIL\t{name}");
        }
    }
    fn eq<T: std::fmt::Debug, U: PartialEq<T> + std::fmt::Debug>(&mut self, got: T, want: U, name: &str) {
        if want == got {
            self.pass += 1;
        } else {
            self.fail += 1;
            println!("VEC FAIL\t{name}\tgot={got:?}\twant={want:?}");
        }
    }
    fn err_contains<T: std::fmt::Debug>(&mut self, r: Result<T, StoreFault>, needle: &str, name: &str) {
        match r {
            Ok(v) => {
                self.fail += 1;
                println!("VEC FAIL\t{name}\texpected Err({needle}) got Ok({v:?})");
            }
            Err(e) => self.ok(e.to_string().contains(needle), name),
        }
    }
}

fn es(s: &str) -> ErbStr {
    ErbStr::from_str(s)
}

fn id_of(s: &VariableStore, name: &str) -> u32 {
    s.def_id(name).unwrap_or_else(|| panic!("missing def {name}"))
}

#[test]
fn poc_varstore_vectors_v1_to_v9() {
    let mut t = Tester::new();

    // ---- V1 默认尺寸 ----
    let s = VariableStore::new_system(128);
    for n in s.defs() {
        match n.name.as_str() {
            "INT1_3" => t.eq(n.dims[0], 10000, "V1 INT1_3=10000"),
            "INT1_64" => t.eq(n.dims[0], 625, "V1 INT1_64=625"),
            "INT1_60" => t.eq(n.dims[0], 1000, "V1 INT1_60=1000(MAX_DATA[6])"),
            "STR1_1" => t.eq(n.dims[0], 20000, "V1 STR1_1=20000(MAX_DATA[10])"),
            "CINT1_3" => t.eq(n.dims[0], 1000, "V1 CINT1_3=1000"),
            "CINT1_9" => t.eq(n.dims[0], 1000, "V1 CINT1_9=1000"),
            "CINT1_10" => t.eq(n.dims[0], 200, "V1 CINT1_10=200"),
            "CINT1_15" => t.eq(n.dims[0], 200, "V1 CINT1_15=200"),
            "CINT2_0" => {
                t.eq((n.dims[0], n.dims[1]), (1, 1), "V1 CINT2_0=[1,1] (4.981 告警口径)");
                t.eq(n.rank, 2, "V1 CINT2_0 rank2");
            }
            "INT2_0" => t.eq((n.dims[0], n.dims[1]), (100, 100), "V1 INT2_0"),
            "INT3_1" => t.eq((n.dims[0], n.dims[1], n.dims[2]), (100, 100, 100), "V1 INT3_1"),
            _ => {}
        }
    }
    let cnt = |st: Storage| s.defs().iter().filter(|d| d.storage == st).count();
    t.eq(cnt(Storage::GInt1), 65, "V1 65 global int 1D");
    t.eq(cnt(Storage::GStr1), 7, "V1 7 global str 1D");
    t.eq(cnt(Storage::GInt2), 6, "V1 6 global 2D");
    t.eq(cnt(Storage::GInt3), 2, "V1 2 global 3D");
    t.eq(cnt(Storage::CInt1), 84, "V1 84 chara int 1D");
    t.eq(cnt(Storage::CStr1), 1, "V1 1 chara str 1D");
    t.eq(cnt(Storage::CInt2), 1, "V1 1 chara int 2D");
    t.eq(cnt(Storage::Csv), 29, "V1 29 CSV");
    t.eq(MAX_DATA.iter().sum::<u32>(), 59702, "V1 MAX_DATA sum=59702");
    t.eq(MAX_DATA[10], 20000, "V1 MAX_DATA[10]=20000");
    t.eq(MAX_DATA[6], 1000, "V1 MAX_DATA[6]=1000");
    t.eq(s.chara_count(), 128, "V1 chara count=128");

    // ---- V2 1D 读写/越界/稀疏 ----
    {
        let mut s = VariableStore::new_system(128);
        t.eq(s.read_int("INT1_0", &[0]).unwrap(), 0, "V2 default 0");
        t.eq(s.read_int("INT1_0", &[999]).unwrap(), 0, "V2 default 0 at 999");
        let id = id_of(&s, "INT1_0");
        s.write_int_def(id, &[999], 42).unwrap();
        t.eq(s.read_int_def(id, &[999]).unwrap(), 42, "V2 write/read 999");
        t.eq(s.read_int_def(id, &[0]).unwrap(), 0, "V2 cell 0 untouched");
        t.err_contains(
            s.read_int("INT1_0", &[1000]),
            "数组变量\"INT1_0\"的第1参数(1000)超出数组范围",
            "V2 strict 1D oor msg",
        );
        t.err_contains(s.read_int("INT1_0", &[-1]), "第1参数(-1)", "V2 strict 1D negative msg");
        t.err_contains(
            s.read_int("INT1_0", &[]),
            "变量 INT1_0 需要 1 个下标（实际 0）",
            "V2 argcount 0",
        );
        t.err_contains(
            s.read_int("INT1_0", &[0, 0]),
            "变量 INT1_0 需要 1 个下标（实际 2）",
            "V2 argcount 2",
        );
        t.eq(s.read_int_rt("INT1_0", &[-1]).unwrap(), 0, "V2 rt OOB read default 0");
        s.write_int_rt("INT1_0", &[-1], 7).unwrap();
        t.eq(s.read_int_rt("INT1_0", &[-1]).unwrap(), 7, "V2 rt OOB write/read 7");
        t.eq(s.read_int("INT1_0", &[-1]).is_err(), true, "V2 strict still throws after sparse write");
        t.eq(s.sparse_int_len(), 1, "V2 sparse len 1");
        s.write_int_rt("INT1_0", &[-9], i64::MAX - 1).unwrap();
        let nv = s.add_assign_int_rt("INT1_0", &[-9], 5).unwrap();
        t.eq(nv, i64::MAX, "V2 sparse += saturates to i64::MAX");
        s.write_int_rt("INT1_0", &[-9], 0).unwrap();
        t.eq(s.sparse_int_len(), 1, "V2 write 0 removes key");
        t.eq(s.read_int_rt("INT1_0", &[i64::MIN]).unwrap(), 0, "V2 i64::MIN key default 0");
        s.write_int_rt("INT1_0", &[i64::MIN], 3).unwrap();
        t.eq(s.read_int_rt("INT1_0", &[i64::MIN]).unwrap(), 3, "V2 i64::MIN key write 3");
        t.eq(s.read_int_rt("INT2_0", &[100, 0]).is_err(), true, "V2 2D rt OOB still Err");
    }
    {
        let mut s = VariableStore::new_system(128);
        t.eq(s.read_int_rt("INT1_3", &[10000]).unwrap(), 0, "V2 sparse 1D rt OOB = Ok(0)");
        t.err_contains(s.read_int("INT1_3", &[10000]), "超出数组范围", "V2 sparse 1D strict OOB msg");
        let csv = id_of(&s, "CSV_0");
        t.err_contains(s.write_str_def(csv, &[0], &es("x")), "是常量，不能赋值", "V2 CSV const not writable");
        let sid = id_of(&s, "STR1_1");
        t.eq(s.read_str_rt_def(sid, &[-3]).unwrap().to_string(), "", "V2 str sparse OOB default \"\"");
        s.write_str_rt_def(sid, &[-3], &es("ab")).unwrap();
        t.eq(s.read_str_rt_def(sid, &[-3]).unwrap().to_string(), "ab", "V2 str sparse write/read");
        s.write_str_rt_def(sid, &[-3], &es("")).unwrap();
        t.eq(s.read_str_rt_def(sid, &[-3]).unwrap().to_string(), "", "V2 str write \"\" removes key");
        t.eq(s.sparse_str_len(), 0, "V2 sparse str len 0 after remove");
        let (sid, gid) = (id_of(&s, "STR1_0"), id_of(&s, "INT1_0"));
        t.eq(format!("{:?}", s.read_int_def(sid, &[0]).unwrap_err()).contains("NotInt"), true, "V2 readInt on str var");
        t.eq(format!("{:?}", s.read_str_def(gid, &[0]).unwrap_err()).contains("NotStr"), true, "V2 readStr on int var");
    }

    // ---- V3 2D/3D 索引 ----
    {
        let mut s = VariableStore::new_system(128);
        let a = id_of(&s, "INT2_0");
        let b = id_of(&s, "INT2_1");
        s.write_int_def(a, &[2, 3], 123).unwrap();
        t.eq(s.read_int_def(a, &[2, 3]).unwrap(), 123, "V3 2D [2,3]");
        t.eq(s.read_int_def(a, &[3, 2]).unwrap(), 0, "V3 2D [3,2] distinct");
        t.eq(s.read_int_def(b, &[2, 3]).unwrap(), 0, "V3 other 2D col untouched");
        t.err_contains(s.read_int("INT2_0", &[100, 0]), "\"INT2_0\"的第1参数(100)", "V3 2D dim1 oor");
        t.err_contains(s.read_int("INT2_0", &[0, 100]), "\"INT2_0\"的第2参数(100)", "V3 2D dim2 oor");
        t.err_contains(s.read_int("INT2_0", &[0, -1]), "第2参数(-1)", "V3 2D neg");
        let c = id_of(&s, "INT3_1");
        s.write_int_def(c, &[99, 99, 99], 7).unwrap();
        t.eq(s.read_int_def(c, &[99, 99, 99]).unwrap(), 7, "V3 3D [99,99,99]");
        s.write_int_def(c, &[1, 2, 3], 17).unwrap();
        s.write_int_def(c, &[3, 2, 1], 18).unwrap();
        t.eq(s.read_int_def(c, &[1, 2, 3]).unwrap(), 17, "V3 3D [1,2,3]==17");
        t.eq(s.read_int_def(c, &[3, 2, 1]).unwrap(), 18, "V3 3D [3,2,1]==18 (row-major distinct)");
        t.err_contains(s.read_int("INT3_1", &[0, 0, 100]), "\"INT3_1\"的第3参数(100)", "V3 3D dim3 oor");
        t.err_contains(s.read_int("INT3_1", &[100, 0, 0]), "\"INT3_1\"的第1参数(100)", "V3 3D dim1 oor");
    }

    // ---- V4 角色变量 ----
    {
        let mut s = VariableStore::new_system(128);
        let cf = id_of(&s, "CINT1_3");
        let c0 = id_of(&s, "CINT1_0");
        s.write_int_def(cf, &[5, 7], 11).unwrap();
        t.eq(s.read_int_def(cf, &[5, 7]).unwrap(), 11, "V4 chara CFLAG[5,7]=11");
        t.eq(s.read_int_def(c0, &[5, 7]).unwrap(), 0, "V4 other chara col untouched");
        s.write_int_def(cf, &[6, 7], 22).unwrap();
        t.eq(s.read_int_def(cf, &[5, 7]).unwrap(), 11, "V4 row 5 untouched");
        t.err_contains(
            s.read_int("CINT1_3", &[128, 0]),
            "角色数组变量\"CINT1_3\"的第1个变量(128)超出角色登记编号的最大范围",
            "V4 chara row oor msg",
        );
        t.err_contains(s.read_int("CINT1_3", &[-1, 0]), "第1个变量(-1)", "V4 chara row -1");
        t.err_contains(s.read_int("CINT1_3", &[0, 1000]), "角色数组变量\"CINT1_3\"的第2个变量(1000)", "V4 chara elem oor msg");
        t.eq(s.read_int_rt("CINT1_3", &[0, -1]).unwrap(), 0, "V4 chara 1D sparse rt default 0");
        s.write_int_rt("CINT1_3", &[0, -1], 9).unwrap();
        t.eq(s.read_int_rt("CINT1_3", &[0, -1]).unwrap(), 9, "V4 chara 1D sparse rt=9");
        t.eq(s.read_int("CINT1_3", &[0, -1]).is_err(), true, "V4 chara strict still throws");
        s.write_int_rt("CINT1_3", &[127, 1005], 4).unwrap();
        t.eq(s.read_int_rt("CINT1_3", &[127, 1005]).unwrap(), 4, "V4 chara 1D sparse upper OOB");
        t.eq(s.read_int_rt("CINT1_3", &[128, -1]).is_err(), true, "V4 chara row OOB still Err in rt");
        let c2 = id_of(&s, "CINT2_0");
        s.write_int_def(c2, &[3, 0, 0], 55).unwrap();
        t.eq(s.read_int_def(c2, &[3, 0, 0]).unwrap(), 55, "V4 chara2D [3,0,0]=55");
        t.eq(s.read_int_def(c2, &[0, 0, 0]).unwrap(), 0, "V4 chara2D row0 untouched");
        t.err_contains(s.read_int("CINT2_0", &[3, 0, 1]), "第3个变量(1)", "V4 chara2D elem oor");
        t.err_contains(s.read_int("CINT2_0", &[3, 1, 0]), "第2个变量(1)", "V4 chara2D dim2 oor");
        t.eq(s.read_int_rt("CINT2_0", &[3, 0, 1]).is_err(), true, "V4 chara2D rt OOB still Err (non-sparse)");
        let cs = id_of(&s, "CSTR1_0");
        s.write_str_rt("CSTR1_0", &[2, -5], &es("xy")).unwrap();
        t.eq(s.read_str_rt("CSTR1_0", &[2, -5]).unwrap().to_string(), "xy", "V4 chara str sparse write/read");
        t.eq(s.read_str_rt("CSTR1_0", &[2, 999]).unwrap().to_string(), "", "V4 chara str sparse default \"\"");
        let _ = cs;
    }

    // ---- V5 IsForbid 优先 + 0 维 ----
    {
        let s = VariableStore::new_system(128);
        t.err_contains(s.read_int("FORBID_VAR", &[]), "的尺寸为 0（IsForbid），不可使用", "V5 IsForbid []");
        t.err_contains(
            s.read_int("FORBID_VAR", &[1]),
            "的尺寸为 0（IsForbid），不可使用",
            "V5 IsForbid precedes argCount",
        );
        t.err_contains(s.read_int("NOPE", &[0]), "未定义的变量", "V5 undefined var");
    }

    // ---- V6 StringTable ----
    {
        let mut st = StringTable::new();
        t.eq(st.intern(""), 0, "V6 intern(\"\")==0");
        t.eq(st.intern("ab"), 1, "V6 intern ab==1");
        t.eq(st.intern("ab"), 1, "V6 intern dedup");
        t.eq(st.intern("abc"), 2, "V6 intern abc==2");
        t.eq(st.chars_total(), 5, "V6 charsTotal 2+3=5");
        t.eq(st.lookup(2).unwrap().to_string(), "abc", "V6 lookup");
        t.eq(
            st.lookup(99).unwrap_err().to_string(),
            "字符串驻留池下标 99 越界（池大小 3）",
            "V6 lookup oor msg",
        );
        let mut st2 = StringTable::new();
        for x in ["a", "bb", "ccc", "dddd"] {
            st2.intern(x);
        }
        let live = [true, false, true, false, true];
        let remap = st2.compact(&live);
        t.eq(remap, vec![0, -1, 1, -1, 2], "V6 compact remap");
        t.eq(st2.lookup(0).unwrap().to_string(), "", "V6 compact kept 0=\"\"");
        t.eq(st2.lookup(1).unwrap().to_string(), "bb", "V6 compact kept 1=bb");
        t.eq(st2.lookup(2).unwrap().to_string(), "dddd", "V6 compact kept 2=dddd");
        t.eq(st2.lookup(3).is_err(), true, "V6 compact dropped old id gone");
        t.eq(st2.chars_total(), 6, "V6 compact charsTotal 2+4=6");
        let mut st3 = StringTable::new();
        for x in ["a", "b"] {
            st3.intern(x);
        }
        let r3 = st3.compact(&[true, true, true]);
        t.eq(r3, vec![0, 1, 2], "V6 compact all-live identity");
        t.eq(st3.lookup(2).unwrap().to_string(), "b", "V6 all-live id 2 kept");
    }

    // ---- V7 稀疏容量上限 65536 ----
    {
        let mut s = VariableStore::new_system(128);
        let id = id_of(&s, "INT1_10");
        for i in 0..SPARSE_LIMIT as i64 {
            s.write_int_rt_def(id, &[2000 + i], 1).unwrap();
        }
        t.eq(s.sparse_int_len(), SPARSE_LIMIT, "V7 fill int sparse to 65536");
        s.write_int_rt_def(id, &[2000 + SPARSE_LIMIT as i64], 5).unwrap();
        t.eq(s.sparse_int_len(), SPARSE_LIMIT, "V7 new key at limit dropped");
        t.eq(s.read_int_rt_def(id, &[2000 + SPARSE_LIMIT as i64]).unwrap(), 0, "V7 dropped key reads 0");
        s.write_int_rt_def(id, &[2000], 9).unwrap();
        t.eq(s.read_int_rt_def(id, &[2000]).unwrap(), 9, "V7 existing key update allowed at limit");
        let sid = id_of(&s, "STR1_0");
        for i in 0..SPARSE_LIMIT as i64 {
            s.write_str_rt_def(sid, &[100 + i], &es("v")).unwrap();
        }
        t.eq(s.sparse_str_len(), SPARSE_LIMIT, "V7 fill str sparse to 65536");
        s.write_str_rt_def(sid, &[100 + SPARSE_LIMIT as i64], &es("w")).unwrap();
        t.eq(
            s.read_str_rt_def(sid, &[100 + SPARSE_LIMIT as i64]).unwrap().to_string(),
            "",
            "V7 str new key at limit dropped",
        );
    }

    // ---- V8 CDFLAG 口径 ----
    {
        let mut w = Vec::new();
        let r = decide_cdflag(true, true, (1, 1), (10, 10), false, &mut w);
        t.eq(r.unwrap(), (1, 1), "V8 port keeps CDFLAG main dims (1,1)");
        t.eq(w.len(), 1, "V8 port warns once");
        t.eq(
            w[0].contains("C# 在此抛 CodeEE，本移植告警后保留 CDFLAG 侧"),
            true,
            "V8 warning wording",
        );
        let mut w2 = Vec::new();
        t.eq(decide_cdflag(true, true, (1, 1), (10, 10), true, &mut w2).is_err(), true, "V8 legacy C# throws CodeEE");
        let mut w3 = Vec::new();
        t.eq(decide_cdflag(false, true, (1, 1), (10, 10), false, &mut w3).unwrap(), (10, 10), "V8 namesChanged adopts names dims");
        let mut w4 = Vec::new();
        let r4 = decide_cdflag(false, true, (1, 1), (2000, 2000), false, &mut w4);
        t.eq(r4.unwrap(), (1, 1), "V8 >1e6 names rejected keeps main");
        t.ok(w4.len() == 1 && w4[0].contains("超过 1000000"), "V8 >1e6 warning");
    }

    // ---- V9 稀疏键冲突（Kotlin 复刻 vs Rust 修正） ----
    {
        let mut s = VariableStore::new_system(128);
        let g = id_of(&s, "INT1_10");
        let c = id_of(&s, "CINT1_10");
        s.write_int_rt_def(g, &[-5], 77).unwrap();
        t.eq(s.read_int_rt_def(g, &[-5]).unwrap(), 77, "V9 global OOB key=77");
        t.eq(s.read_int_rt_def(c, &[0, -5]).unwrap(), 77, "V9 LEGACY key collision: chara reads global sparse value 77 (Kotlin bug)");
        s.set_legacy_sparse_key(false);
        s.write_int_rt_def(g, &[-5], 77).unwrap();
        t.eq(s.read_int_rt_def(c, &[0, -5]).unwrap(), 0, "V9 FIXED family key: chara reads 0");
        t.eq(s.read_int_rt_def(g, &[-5]).unwrap(), 77, "V9 FIXED global still 77");
        s.write_int_rt_def(c, &[0, -5], 5).unwrap();
        t.eq(s.read_int_rt_def(g, &[-5]).unwrap(), 77, "V9 FIXED chara write does not touch global");
        t.eq(s.read_int_rt_def(c, &[0, -5]).unwrap(), 5, "V9 FIXED chara value 5");
    }

    println!("VEC SUMMARY pass={} fail={}", t.pass, t.fail);
    assert_eq!(t.fail, 0, "vectors failed: pass={} fail={}", t.pass, t.fail);
    assert!(t.pass >= 116, "expected >= 116 migrated assertions, got {}", t.pass);

    // ---- 预算记账数字对拍：128 角色的系统布局常驻 Variables 字节 ----
    let sys = VariableStore::new_system(128);
    let mut expect: u64 = 0;
    for d in sys.defs() {
        if d.is_forbid {
            continue;
        }
        let esz: u64 = if d.storage.is_str() { 4 } else { 8 };
        let row = d.row_len;
        expect += if d.storage.is_chara() { row * 128 * esz } else { row * esz };
    }
    assert_eq!(sys.usage(BudgetClass::Variables), expect, "usage == layout-derived bytes");
    assert_eq!(sys.usage(BudgetClass::Variables), 28_092_032, "system variables accounting bytes");
    assert_eq!(sys.def_count(), 196, "system def count");
}

#[test]
fn pool_is_utf16_units_and_handles_surrogates() {
    let mut st = StringTable::new();
    // 🙂 = U+1F642 → 代理对 D83D DE42，两个 UTF-16 代码元，按 R1 计 2。
    let id = st.intern("🙂");
    assert_eq!(id, 1);
    assert_eq!(st.chars_total(), 2);
    assert_eq!(st.lookup(id).unwrap().units(), &[0xD83D, 0xDE42]);
    assert_eq!(st.lookup(id).unwrap().len_units(), 2);
    // 孤立代理项可以原样驻留（UTF-16 语义不做 Unicode 标量替换）。
    let lone = st.intern_units(&[0xD800]);
    assert_eq!(lone, 2);
    assert_eq!(st.lookup(lone).unwrap().units(), &[0xD800]);
    assert_eq!(st.chars_total(), 3);

    // compact：保活孤立代理项，丢弃 🙂。
    let remap = st.compact(&[true, false, true]);
    assert_eq!(remap, vec![0, -1, 1]);
    assert_eq!(st.lookup(1).unwrap().units(), &[0xD800]);
    assert_eq!(st.chars_total(), 1);
    assert!(st.lookup(2).is_err());
}

#[test]
fn fixed_family_keys_separate_global_and_chara_string_sparse() {
    let mut s = VariableStore::new_system(128);
    s.set_legacy_sparse_key(false);
    // 全局 STR1_0（array=0, family=4）与角色 CSTR1_0（array=0, family=7）同为 col 0。
    s.write_str_rt("STR1_0", &[-2], &es("g")).unwrap();
    s.write_str_rt("CSTR1_0", &[0, -2], &es("c")).unwrap();
    assert_eq!(s.read_str_rt("STR1_0", &[-2]).unwrap().to_string(), "g");
    assert_eq!(s.read_str_rt("CSTR1_0", &[0, -2]).unwrap().to_string(), "c");
    assert_eq!(s.sparse_str_len(), 2);
    // 同族跨列（STR1_0 vs STR1_1 的 array 不同）各自独立。
    s.write_str_rt("STR1_1", &[-2], &es("h")).unwrap();
    assert_eq!(s.read_str_rt("STR1_0", &[-2]).unwrap().to_string(), "g");
    assert_eq!(s.read_str_rt("STR1_1", &[-2]).unwrap().to_string(), "h");
}

#[test]
fn ref_loc_descriptor_alias_reads_and_writes_target() {
    let mut s = VariableStore::new_system(128);
    let cf = id_of(&s, "CINT1_3");
    let ref_def = s.define_ref_var("REF_TMP", 4);
    assert_eq!(s.def_by_id(ref_def).unwrap().storage, Storage::Ref);
    let target = s.linearize(cf, &[5, 7]).unwrap();
    let rloc = eratw_vm_store::VarLoc { def: ref_def, base: 0, dims: [4, 0, 0], rank: 1 };

    // 初始 NONE；绑定后是 Target 描述符（值语义，不持有借用）。
    assert_eq!(s.loc_read_ref(rloc, 0), eratw_vm_store::RefVal::None);
    s.loc_bind_ref(rloc, target).unwrap();
    assert_eq!(s.loc_read_ref(rloc, 0), eratw_vm_store::RefVal::Target(target));

    // 经 loc 读写落到 CFLAG[5,7]，与按名/按 def API 同一格。
    s.loc_write_int(target, 0, 77).unwrap();
    assert_eq!(s.loc_read_int(target, 0).unwrap(), 77);
    assert_eq!(s.read_int_def(cf, &[5, 7]).unwrap(), 77);
    s.write_int_def(cf, &[6, 7], 88).unwrap();
    assert_eq!(s.read_int_def(cf, &[5, 7]).unwrap(), 77);

    // 字符串目标。
    let cs = id_of(&s, "CSTR1_0");
    let st = s.linearize(cs, &[2, 3]).unwrap();
    s.write_str_def(cs, &[2, 3], &es("hé")).unwrap();
    assert_eq!(s.loc_read_str(st, 0).unwrap().to_string(), "hé");
    // 越界目标被拒（行尾之外）。
    let bad = eratw_vm_store::VarLoc { base: 128 * 1000, ..target };
    let e = s.loc_bind_ref(rloc, bad).unwrap_err();
    assert!(matches!(e, StoreFault::BadRef));
    // 非 REF 槽位被拒。
    let e2 = s.loc_bind_ref(target, target).unwrap_err();
    assert!(matches!(e2, StoreFault::BadRef));
    // 越界 lin 读/写被拒。
    assert!(s.loc_read_int(target, 1000).is_err());
    assert!(s.loc_write_int(target, 1000, 1).is_err());
}

#[test]
fn budget_ledger_rejects_over_limit_and_releases_sparse() {
    let mut s = VariableStore::new_system(128);
    let base = s.usage(BudgetClass::Variables);
    assert_eq!(base, 28_092_032);
    // 只给 32 字节增量：一条 sparse int（32B）能进，第二条被拒并返回 OOM。
    let mut budget = LedgerBudget::new(base + 32);
    budget.limit = base + 32;
    // install_budget 会补记当前常驻 base（应在 32 余量内成功）。
    s.install_budget(Box::new(budget)).unwrap();
    s.write_int_rt("INT1_0", &[-50], 9).unwrap();
    assert_eq!(s.usage(BudgetClass::Variables), base + 32);
    let err = s.write_int_rt("INT1_0", &[-51], 9).unwrap_err();
    match err {
        StoreFault::OutOfMemory(o) => {
            assert_eq!(o.class, BudgetClass::Variables);
            assert_eq!(o.requested, 32);
            assert_eq!(o.committed, base + 32);
            assert_eq!(o.limit, base + 32);
        }
        other => panic!("expected OutOfMemory, got {other:?}"),
    }
    assert_eq!(s.sparse_int_len(), 1);
    // 写默认值删键：释放 32B，之后可再插一条。
    s.write_int_rt("INT1_0", &[-50], 0).unwrap();
    assert_eq!(s.usage(BudgetClass::Variables), base);
    s.write_int_rt("INT1_0", &[-51], 9).unwrap();
    assert_eq!(s.sparse_int_len(), 1);
    // reset_values 释放全部 sparse 记账。
    s.reset_values();
    assert_eq!(s.usage(BudgetClass::Variables), base);
    assert_eq!(s.sparse_int_len(), 0);
}

#[test]
fn budget_ledger_charges_string_pool_growth() {
    let mut s = VariableStore::new_system(128);
    let base_vars = s.usage(BudgetClass::Variables);
    let budget = LedgerBudget::new(base_vars + 3); // 仅 3 字节字符串余量
    s.install_budget(Box::new(budget)).unwrap();
    assert_eq!(s.usage(BudgetClass::Strings), 0);
    // "ab" = 2 代码元 × 2B = 4B > 3 → OOM。
    let err = s.write_str("STR1_0", &[0], &es("ab")).unwrap_err();
    assert!(matches!(err, StoreFault::OutOfMemory(_)), "got {err:?}");
    // "a" = 2B 能进。
    s.write_str("STR1_0", &[0], &es("a")).unwrap();
    assert_eq!(s.usage(BudgetClass::Strings), 2);
    // 重复驻留同一字符串不再计费。
    s.write_str("STR1_0", &[1], &es("a")).unwrap();
    assert_eq!(s.usage(BudgetClass::Strings), 2);
    // 超限安装被拒。
    let mut s2 = VariableStore::new_system(128);
    let tiny = LedgerBudget::new(10);
    assert!(s2.install_budget(Box::new(tiny)).is_err());
}

#[test]
fn name_resolution_uppercases_and_undefined_keeps_input_name() {
    let s = VariableStore::new_system(128);
    assert_eq!(s.read_int("int1_0", &[0]).unwrap(), 0);
    assert_eq!(s.read_int("Int1_3", &[0]).unwrap(), 0);
    let e = s.read_int("no_such_var", &[0]).unwrap_err();
    assert!(matches!(e, StoreFault::Undefined { .. }), "got {e:?}");
    let e2 = s.read_str("missing_s", &[]).unwrap_err();
    assert!(matches!(e2, StoreFault::Undefined { .. }));
    assert!(e2.to_string().contains("未定义的变量"));
}

#[test]
fn csv_initial_empty_row_major_and_check_element() {
    let s = VariableStore::new_system(128);
    let csv0 = id_of(&s, "CSV_0");
    // 官方初值：names[slot] = new string[MaxDataList[slot]]，元素为 null，未装载 CSV 时读出空串
    // （reference/emuera-cs/ConstantData.cs:676-680；4.981 ConstantData.cs:70,128-130）。
    assert_eq!(s.read_str_def(csv0, &[0]).unwrap().to_string(), "");
    assert_eq!(s.read_str_def(csv0, &[99]).unwrap().to_string(), "");
    assert!(s.read_str_def(csv0, &[100]).is_err());
    let csv13 = id_of(&s, "CSV_13"); // MAX_DATA[13] = 10000
    assert_eq!(s.read_str_def(csv13, &[9999]).unwrap().to_string(), "");
    assert!(s.check_element(csv13, &[10000]).is_err());
    assert!(s.check_element(csv13, &[1]).is_ok());
    // 只读 CSV 不可写。
    let mut sm = VariableStore::new_system(128);
    assert!(matches!(
        sm.write_str_def(csv0, &[0], &es("x")).unwrap_err(),
        StoreFault::NotWritable { .. }
    ));
}

#[test]
fn reset_values_clears_dense_int_str_and_sparse() {
    let mut s = VariableStore::new_system(128);
    s.write_int("INT1_0", &[5], 42).unwrap();
    s.write_int("INT2_0", &[1, 2], 43).unwrap();
    s.write_int("CINT1_3", &[3, 4], 44).unwrap();
    s.write_str("STR1_0", &[6], &es("x")).unwrap();
    s.write_str("CSTR1_0", &[1, 2], &es("y")).unwrap();
    s.write_int_rt("INT1_0", &[-7], 45).unwrap();
    s.write_str_rt("STR1_1", &[-8], &es("z")).unwrap();
    s.reset_values();
    assert_eq!(s.read_int("INT1_0", &[5]).unwrap(), 0);
    assert_eq!(s.read_int("INT2_0", &[1, 2]).unwrap(), 0);
    assert_eq!(s.read_int("CINT1_3", &[3, 4]).unwrap(), 0);
    assert_eq!(s.read_str("STR1_0", &[6]).unwrap().to_string(), "");
    assert_eq!(s.read_str("CSTR1_0", &[1, 2]).unwrap().to_string(), "");
    assert_eq!(s.sparse_int_len(), 0);
    assert_eq!(s.sparse_str_len(), 0);
    // CSV 常量表不是运行时变量状态，不受 reset 影响；本 crate 未接线 CSV 装载，保持初值空串
    // （Kotlin resetValues 只清运行时 int/str/float 与稀疏层，VariableStore.kt:4301-4366）。
    assert_eq!(s.read_str("CSV_0", &[0]).unwrap().to_string(), "");
}

#[test]
fn layout_dump_is_stable_id_order_and_dims_match() {
    let s = VariableStore::new_system(128);
    let dump = s.layout_dump();
    assert_eq!(dump.len(), 196);
    for (i, row) in dump.iter().enumerate() {
        assert_eq!(row.0, i as u32);
    }
    assert_eq!(dump[3].1, "INT1_3");
    assert_eq!(dump[3].2, Storage::GInt1.tag());
    let forbid = dump.iter().find(|r| r.1 == "FORBID_VAR").unwrap();
    assert_eq!(forbid.2, Storage::Forbid.tag());
    assert_eq!(forbid.5, 0);
    assert_eq!(forbid.6, false);
}
