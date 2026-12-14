//! `COLOR_FROMNAME` 的色名表 —— 与 Kotlin `core-vm` 的 `ColorNames.BY_NAME` 共用同一份
//! 权威数据（`../../../specs/color-names.tsv`，由 `ColorNames.kt` 生成）。
//!
//! 为什么是 `include_str!` 而不是在 Rust 里再手抄一张表：装载期折叠是 Kotlin/Rust 两腿
//! 各自实现的，任何「同名同形但值不同」的表都会让同一条 `#DIM CONST` 在两腿折出不同值，
//! 而对拍登记未必覆盖到那款语料（2026-12-14 的 STRLENS 事故正是这条路径）。
//! 单一数据文件 + 两侧的覆盖测试（`ColorNamesSpecTest` / `color_names_matches_spec`）
//! 把这张表从「两处实现」降成「一处数据 + 两处读取」。

/// 未知名在 `COLOR_FROMNAME` 里的返回值（spec: `FunctionMethodCreator.cs:3832 num = -1`）。
pub const UNKNOWN_RGB: i64 = -1;

/// `transparent` 在装载期抛 `CodeEE`（`FunctionMethodCreator.cs:3828-3830`），
/// 折叠层统一返回 `None` = 不折叠，交调用方按「不是编译期常量」处理。
pub const TRANSPARENT: &str = "transparent";

/// 查表（名大小写不敏感；表里全是小写键）。
pub fn rgb_or_unknown(name: &str) -> i64 {
    let key = name.to_ascii_lowercase();
    for line in SPEC.lines() {
        let line = line.trim();
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        if let Some((n, v)) = line.split_once('\t') {
            if n == key {
                if let Ok(rgb) = u32::from_str_radix(v, 16) {
                    return rgb as i64;
                }
            }
        }
    }
    UNKNOWN_RGB
}

const SPEC: &str = include_str!("../../../specs/color-names.tsv");

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn color_names_spec_has_all_140_entries() {
        let n = SPEC.lines().filter(|l| !l.is_empty() && !l.starts_with('#')).count();
        assert_eq!(n, 140, "色名权威表必须是 140 项（ColorNames.SIZE）");
    }

    #[test]
    fn known_and_unknown_names() {
        assert_eq!(rgb_or_unknown("DimGray"), 0x696969);
        assert_eq!(rgb_or_unknown("aliceblue"), 0xF0F8FF);
        assert_eq!(rgb_or_unknown("no-such-color"), UNKNOWN_RGB);
    }
}
