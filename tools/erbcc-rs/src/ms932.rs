//! MS932（windows-31j）解码（CONTRACT-RUSTFULL §6.2 K21）。
//!
//! 为什么不能直接用 `encoding_rs::SHIFT_JIS`：JDK 的 `windows-31j` 与 WHATWG 的
//! `shift_jis` 不是同一张表。实测（单字节全空间 + 双字节全空间共 9,139 项）**只差 1 项**：
//! 单字节 `0x80`——JDK 判非法（解码抛 `MalformedInputException`），WHATWG 映射成 U+0080。
//! 差一项也够呛：语料读入路径按「解码成功/失败」分流（`EmueraConfigParser.kt:508` 的回落
//! 就是这条），差一项就会把同一段字节判到另一条分支上。
//!
//! 用法：编译期读语料一律走本模块，不要直接调 `encoding_rs::SHIFT_JIS`。

/// 实测差异表：`(单字节, JDK 判定)` —— 目前只有一项。
const MALFORMED_SINGLE: &[u8] = &[0x80];

/// 按 JDK `windows-31j` 的口径解码；不可解码返回 `None`（对应 Java 的 malformed 分支）。
pub fn decode(bytes: &[u8]) -> Option<String> {
    if bytes.len() == 1 && MALFORMED_SINGLE.contains(&bytes[0]) {
        return None;
    }
    let (text, _encoding, had_errors) = encoding_rs::SHIFT_JIS.decode(bytes);
    if had_errors {
        None
    } else {
        Some(text.into_owned())
    }
}

/// 码页号 → `encoding_rs` 的编码器（`LangManager.setEncode` 的四条 case，
/// `Config.cs:412-430`；缺省 932 与 `LangCodec.DEFAULT` 同值）。
///
/// 四张表的选择理由与 Kotlin `LangCodec` 的 `charsetName` 逐条对应：
/// 932 → `windows-31J`（WHATWG `shift_jis` 已含 NEC/IBM 扩展行）；949 → `Cp949`
/// （WHATWG `euc-kr` 就是统一汉城码 UHC = CP949）；936 → `GBK`；950 → `Big5`（CP950 超集）。
fn encoder_of(codepage: i64) -> &'static encoding_rs::Encoding {
    match codepage {
        949 => encoding_rs::EUC_KR,
        936 => encoding_rs::GBK,
        950 => encoding_rs::BIG5,
        _ => encoding_rs::SHIFT_JIS,
    }
}

/// 界面语言码页的字节数 —— `STRLENS` 的装载期折叠值（Kotlin `LangCodec.strlen`，
/// spec: `LangManager.cs:15-22` 的 `GetStrlenLang`）。
///
/// 口径与 Kotlin 侧**逐分支对齐**，三条：
/// 1. 整串纯 ASCII（每个 UTF-16 码元 < 0x80）⇒ 直接取 `Length`（ASCII 下字节数 == 码元数）；
/// 2. 否则逐码元累加**单字符**编码宽度 —— 原版是 `GetByteCount(str[num].ToString())`，
///    不把整串交给编码器（两者对不可映射字符的回退不同：JDK 整串编码器把合法代理对
///    折成 1 个替换字节，逐码元则两半各 1 字节）；
/// 3. 不可映射的单码元按**替换字符**计 1 字节（JDK `String.getBytes` 的 `?`），
///    不是 `encoding_rs` 的 HTML 数字实体（那是 5+ 字节，会把折叠值算大）。
///
/// Rust 的 `char` 里没有「孤立代理」这种值，但**非 BMP 字符**在 Java 侧就是代理对
/// （两个码元、两半各自不可映射 ⇒ 2 字节），所以这里显式按 2 计，不能交给编码器
/// （编码器会把整个 U+1F600 折成 1 个替换字节）。
pub fn strlen_lang(s: &str, codepage: i64) -> usize {
    if s.chars().all(|c| (c as u32) < 0x80) {
        return s.chars().count();
    }
    let enc = encoder_of(codepage);
    let mut total = 0usize;
    let mut buf = [0u8; 4];
    for c in s.chars() {
        if (c as u32) >= 0x1_0000 {
            total += 2;
            continue;
        }
        let one = c.encode_utf8(&mut buf);
        let (bytes, _, had_errors) = enc.encode(one);
        total += if had_errors { 1 } else { bytes.len() };
    }
    total
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn lone_0x80_is_malformed_like_jdk() {
        assert!(decode(&[0x80]).is_none());
    }

    #[test]
    fn normal_bytes_decode() {
        assert_eq!(decode(&[0x82, 0xA0]).as_deref(), Some("あ"));
        assert_eq!(decode(&[0x5C]).as_deref(), Some("\\"));
    }

    #[test]
    fn invalid_trail_is_malformed() {
        // 0x81 是合法前导字节，但 0x7F 不在 0x40..=0xFC 的尾字节区间
        assert!(decode(&[0x81, 0x7F]).is_none());
    }

    /// 与 `tests/data/fold.tsv` 里 Kotlin 折叠器的 STRLENS 读数逐值对齐（CP932）。
    #[test]
    fn strlen_lang_matches_kotlin_strlens_932() {
        assert_eq!(strlen_lang("abc", 932), 3);
        assert_eq!(strlen_lang("あいう", 932), 6);
        assert_eq!(strlen_lang("スターサファイア", 932), 16);
        assert_eq!(strlen_lang("１２３４５６７８９０１２", 932), 24);
        // 非 BMP：Java 侧是代理对，两半各 1 字节 ⇒ 2（不是编码器折出的 1）
        assert_eq!(strlen_lang("😀", 932), 2);
        // 半角假名在 CP932 是单字节
        assert_eq!(strlen_lang("ｱ", 932), 1);
        // 空串
        assert_eq!(strlen_lang("", 932), 0);
    }

    /// 汉字在 932/936/949/950 都是双字节 ⇒ 四张码页同值；未知码页回落 932。
    #[test]
    fn strlen_lang_cjk_is_two_bytes_on_every_codepage() {
        for cp in [932i64, 936, 949, 950, 0, 12345] {
            assert_eq!(strlen_lang("漢字", cp), 4, "codepage {cp}");
        }
    }

    /// 码页外字符按替换字符计 1（JDK `getBytes` 的 `?` 口径），不是 `encoding_rs` 的
    /// HTML 数字实体（后者 5+ 字节，会把折叠值算大）。
    ///
    /// 注意西里尔字母**不是**码页外字符：JIS X 0208 收了俄文字母（`а` → 0x8441 双字节），
    /// 所以 `strlen_lang("аб", 932) == 4`。真正的码页外字符取天城文 `क`（U+0915）。
    #[test]
    fn strlen_lang_unmappable_counts_one_byte() {
        assert_eq!(strlen_lang("аб", 932), 4, "JIS X 0208 收西里尔字母");
        assert_eq!(strlen_lang("क", 932), 1, "码页外 ⇒ 替换字符 1 字节");
        assert_eq!(strlen_lang("कक", 932), 2);
    }
}
