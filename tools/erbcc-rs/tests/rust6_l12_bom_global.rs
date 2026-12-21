//! RUSTFULL-12 / lane l12-symbols：B（BOM 未剥）+ C（#DIM GLOBAL 修饰词）回归用例。
//!
//! 断言的两条根因（详见 src/form_call.rs::strip_bom 与 src/family.rs::parse_dim_decl_ex 的文档）：
//!
//! 1. B：装载期读到的文本不该含 BOM（C# Preload.cs:50-51 用
//!    StreamReader(..., detectEncodingFromByteOrderMarks: true) 剥掉；Kotlin
//!    LogicalLineReader.kt:169 只剥首物理行）。Rust 的 trim / is_whitespace 不认 U+FEFF，
//!    于是 EF BB BF 40 … 的 @标签 失配 ⇒ 该标签的 #FUNCTION* 不进签名表 ⇒
//!    %USERFUNC(...)% 的返回型折 INT ⇒ 整条 PRINTFORML 判「非字符串型」丢弃。
//! 2. C：GLOBAL 是 #DIM 的修饰词而不是变量名（UserDefinedVariableData.cs:171-198
//!    的 continue 分支，Kotlin Symbols.kt:1566-1571 同序）。漏掉它 ⇒ #DIM GLOBAL
//!    SAVEDATA X, 2, 20 把 GLOBAL 登记成 2 维变量、真名 X 整条丢失 ⇒ 引用点
//!    X:i:j 被宽松档折成 1 维而判「下标过多」⇒ SET/CALL/IF 成片丢弃。
//!
//! 基准行：这里断言的是编译器内部登记表（签名表 / 声明表），不是基准产物行；产物侧读数
//! 由 family-cmp 的「缺口 945 → ≈386、硬差异 0」承担。

use std::fs;
use std::path::PathBuf;

use erbcc_rs::expr::OperandType;
use erbcc_rs::family::DeclTypes;
use erbcc_rs::form_call::{scan_into, scan_labels, strip_bom, FuncSigs};

/// EF BB BF = UTF-8 BOM。
const BOM: [u8; 3] = [0xEF, 0xBB, 0xBF];

fn with_bom(body: &str) -> Vec<u8> {
    let mut v = BOM.to_vec();
    v.extend_from_slice(body.as_bytes());
    v
}

/// 语料里最典型的形态：BOM + 第 1 行 @标签 + 紧随 #FUNCTION*（648 个文件命中、256 个带声明）。
const BOM_SAMPLE: &str = "@TEST_BOM_STR\r\n#FUNCTIONS\r\nPRINTFORML 1\r\n@PLAIN_FUNC\r\nPRINTFORML 2\r\n";

#[test]
fn bom_first_line_label_enters_signature_table() {
    // 反向证明：BOM 文本若原样喂给 line.trim() 后 strip_prefix('@')，首标签必然丢。
    let text = String::from_utf8_lossy(&with_bom(BOM_SAMPLE)).to_string();
    let naive = text.lines().next().unwrap().trim().strip_prefix('@').is_some();
    assert!(!naive, "U+FEFF 不是 White_Space：trim 之后首位仍是 BOM，@ 前缀必然失配");

    // 正路：strip_bom + scan_labels 之后首标签回来了，且只有带 #FUNCTIONS 的标签入表。
    assert_eq!(strip_bom(&text).chars().next(), Some('@'));
    let labels = scan_labels(&with_bom(BOM_SAMPLE));
    assert_eq!(
        labels,
        vec![("TEST_BOM_STR".to_string(), OperandType::Str)],
        "BOM 首行 @标签 + #FUNCTIONS ⇒ 必须登记为 STR"
    );
}

#[test]
fn bom_and_no_bom_produce_same_signatures() {
    // 正式入口 scan_into（FORM 串签名表）与 family 预扫共用同一条规则：
    // 有 BOM / 无 BOM 的签名表必须逐条相同。
    let mut with = FuncSigs::default();
    scan_into(&with_bom(BOM_SAMPLE), &mut with);
    let mut without = FuncSigs::default();
    scan_into(BOM_SAMPLE.as_bytes(), &mut without);
    assert_eq!(with.get("TEST_BOM_STR"), Some(OperandType::Str));
    assert_eq!(with.get("TEST_BOM_STR"), without.get("TEST_BOM_STR"));
    assert_eq!(with.get("PLAIN_FUNC"), None, "无 #FUNCTION* 的普通 @标签不入签名表");
    assert_eq!(with.len(), without.len());
}

#[test]
fn bom_only_stripped_on_first_line() {
    // 只在首行剥一个 BOM（LogicalLineReader.kt:169 口径）；第 2 行的 U+FEFF 仍是内容。
    let body = "@FIRST_FUNC\r\n#FUNCTION\r\n@\u{feff}SECOND\r\n#FUNCTIONS\r\n";
    let labels = scan_labels(body.as_bytes());
    assert_eq!(labels, vec![("FIRST_FUNC".to_string(), OperandType::Int)]);
}

/// 造一个只含一份 .erh 的临时语料根（DeclTypes::scan 只扫 *.erh）。
fn temp_root(tag: &str, erh: &str) -> PathBuf {
    let root = std::env::temp_dir().join(format!("erbcc_l12_{}_{}", tag, std::process::id()));
    let _ = fs::remove_dir_all(&root);
    fs::create_dir_all(&root).unwrap();
    fs::write(root.join("ANON.ERH"), erh.as_bytes()).unwrap();
    root
}

#[test]
fn global_modifier_is_keyword_not_variable_name() {
    // 语料原样（DIM.ERH:888 / 实用设置.ERH:30-31 / MODDING_VALUE.ERH:5 / DEBUG.ERH:4）。
    let erh = concat!(
        "#DIM SAVEDATA GLOBAL GLOBAL_BONUS, 16\r\n",
        "#DIM GLOBAL SAVEDATA KOJO_PRESET, \u{4eba}\u{7269}\u{6570}\u{91cf}\u{4e0a}\u{9650}, 20\r\n",
        "#DIMS GLOBAL SAVEDATA KOJO_PRESET_NAME, 20 ; 注释里的 GLOBAL 不算\r\n",
        "#DIM GLOBAL DEBUG_DAILY_EVENT_PENDING = -1\r\n",
        "#DIM GLOBAL SAVEDATA nCharaUpdate, 300, 5, 20\r\n",
    );
    let root = temp_root("global", erh);
    let dt = DeclTypes::scan(&root).expect("合成夹具 ERH 应可读，不应有读失败");
    let _ = fs::remove_dir_all(&root);

    // ① 名字：修饰词一个都不许留在名字位。
    let names: Vec<String> = dt.decls().iter().map(|d| d.0.clone()).collect();
    let has = |want: &str| names.iter().any(|n| n.eq_ignore_ascii_case(want));
    assert!(!has("GLOBAL"), "GLOBAL 被当成变量名登记了：{names:?}");
    for want in ["GLOBAL_BONUS", "KOJO_PRESET", "KOJO_PRESET_NAME", "DEBUG_DAILY_EVENT_PENDING", "nCharaUpdate"] {
        assert!(has(want), "缺 {want}：{names:?}");
    }

    // ② 类型 + 维数（C# :301-341 的逗号段口径；Kotlin Symbols.kt:1620-1632）。
    assert_eq!(dt.get("KOJO_PRESET"), Some(OperandType::Int));
    assert_eq!(dt.get("KOJO_PRESET_NAME"), Some(OperandType::Str));
    assert_eq!(dt.get("GLOBAL_BONUS"), Some(OperandType::Int));
    let dim_of = |name: &str| {
        dt.decls()
            .into_iter()
            .find(|d| d.0.eq_ignore_ascii_case(name))
            .map(|d| d.2)
            .unwrap()
    };
    assert_eq!(dim_of("KOJO_PRESET"), 2, "#DIM ... KOJO_PRESET, N, 20 ⇒ 2 维");
    assert_eq!(dim_of("KOJO_PRESET_NAME"), 1);
    assert_eq!(dim_of("GLOBAL_BONUS"), 1);
    assert_eq!(dim_of("nCharaUpdate"), 3);

    // ③ GLOBAL 位本身（UserDefinedVariableData.Global）。
    for g in ["GLOBAL_BONUS", "KOJO_PRESET", "KOJO_PRESET_NAME", "nCharaUpdate", "DEBUG_DAILY_EVENT_PENDING"] {
        assert!(dt.is_global(g), "{g} 的 GLOBAL 位丢了");
    }
    assert!(!dt.is_global("NO_SUCH_VAR"));
}

#[test]
fn dim_without_global_modifier_unchanged() {
    // 反向：不带修饰词的声明行为不变（防「把 GLOBAL 位当默认值」）。
    let erh = "#DIM PLAIN_INT, 3\r\n#DIM CONST PLAIN_CONST = 7\r\n";
    let root = temp_root("plain", erh);
    let dt = DeclTypes::scan(&root).expect("合成夹具 ERH 应可读，不应有读失败");
    let _ = fs::remove_dir_all(&root);
    assert_eq!(dt.get("PLAIN_INT"), Some(OperandType::Int));
    assert!(!dt.is_global("PLAIN_INT"));
    assert_eq!(dt.get("PLAIN_CONST"), Some(OperandType::Int));
    let dim = dt.decls().into_iter().find(|d| d.0 == "PLAIN_INT").map(|d| d.2);
    assert_eq!(dim, Some(1));
}
