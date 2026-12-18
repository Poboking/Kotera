//! TOSTR / MONEYSTR：Kotlin `PureMethods.kt` 注册包装的纯函数化。
//!
//! 语义权威（Kotlin/JVM 活代码，`core-vm/src/jvmMain/kotlin/com/eratw/port/core/fn/PureMethods.kt`）：
//! - TOSTR 注册 lambda：`:1623-1628`（`requiredIntArg(a, 0, "TOSTR")`；第 2 参缺省/空位 →
//!   `v.toString()`；否则 `formatDotNet(v, sv(a[1]!!), "TOSTR")`）。
//! - MONEYSTR 注册 lambda：`:1836-1847`（`requiredIntArg(a, 0, "MONEYSTR")`；先读
//!   `c.host.moneyLabel` / `c.host.moneyLabelFirst`；文本取 `v.toString()` 或
//!   `formatDotNet(v, sv(a[1]!!), "MONEYSTR")` 后按前置/后置拼接货币标签）。
//! - 数字格式本体：`formatDotNet`（`:106-110`），复用 [`crate::dotnet_format::format_dotnet`]。
//! - 取参辅助：`iv`（`:48`）、`sv`（`:49`）、`requiredValueArg`（`:84-85`）、`requiredIntArg`（`:88`）。
//! - C# 锚：`FunctionMethodCreator.cs:5461-5499`（`ToStrMethod`，`ArgTypes = {Int, String}`、
//!   `OmitStart = 1`、`:5483` `GetIntValue`、`:5484-5486` 省略/null 退 `long.ToString()`、
//!   `:5491` 带格式 `long.ToString(strValue)`、`:5493-5495` `FormatException` → `InvalidFormat`）；
//!   `FunctionMethodCreator.cs:3873-3921`（`MoneyStrMethod`，同上形参表、`:3895` `GetIntValue`、
//!   `:3898-3902` 省略/null 按 `Config.MoneyFirst` 前置/后置 `Config.MoneyLabel`、
//!   `:3908` `ToString(strValue)`、`:3914-3918` 有格式后的前置/后置拼接）。
//!
//! 输入形态：TOSTR/MONEYSTR 第 1 实参只收整数（`ArgType.Int`，Kotlin 运行期只认
//! `Value.IntV`），第 2 实参只收字符串（`ArgType.String`，可省略）。**不存在浮点值格式化路径**：
//! Kotlin `iv` 拒收 `Value.FloatV`（`函数参数类型错误：需要数值`），本模块以 [`TextArg::Float`]
//! 保留该形态并落入同一错误，供 oracle 对拍与执行器接线显式映射。
//!
//! 所有字符串均为 UTF-16 code unit（`&[u16]` / `Vec<u16>`）：货币标签、格式串、返回文本都可以
//! 携带孤立代理项/补充平面码元对。`MONEYSTR` 的货币标签与前置/后置由调用方显式传入
//! （Kotlin `c.host.moneyLabel` / `c.host.moneyLabelFirst`），本模块不读环境或全局配置。
//!
//! 实参个数闸（`BuiltinMethod.checkArity`，`Builtins.kt:899-914`；Kotlin lambda 的
//! `str(name, min, max)` 注册见 `PureMethods.kt:1341-1343`）留在执行器桥接层：本模块只在已给
//! 定的槽位上判空位与类型；0 实参 / 3+ 实参的个数错误由桥先抛，本模块不重复合成 arity 文案。

use crate::dotnet_format::{format_dotnet, DotNetFormatError};
use crate::number::i64_to_units;

/// `"TOSTR"` 的 UTF-16 code units（传给 `format_dotnet` 的错误文案函数名）。
const TOSTR_FN: [u16; 5] = [0x0054, 0x004f, 0x0053, 0x0054, 0x0052];
/// `"MONEYSTR"` 的 UTF-16 code units。
const MONEYSTR_FN: [u16; 8] = [
    0x004d, 0x004f, 0x004e, 0x0045, 0x0059, 0x0053, 0x0054, 0x0052,
];

/// 文本转换函数的纯值实参（Kotlin `List<Value?>` 槽位的最小投影）。
///
/// 执行器把自身 `Value` 映射到本枚举即可：整数值 → [`TextArg::Int`]，字符串值 →
/// [`TextArg::Str`]，浮点值 → [`TextArg::Float`]，实参列表中的 `null` 空位 → [`TextArg::Missing`]，
/// 其他运行时值 → [`TextArg::Other`]。TOSTR/MONEYSTR 只接受 Int/String 两种形态。
#[derive(Clone, Debug, PartialEq)]
pub enum TextArg<'a> {
    /// 省略槽位（Kotlin 实参列表里的 `null` 项，如 `TOSTR(1, )` 的第 2 槽）。
    Missing,
    /// 整数值（Kotlin `Value.IntV`）。
    Int(i64),
    /// 字符串值（Kotlin `Value.StrV`），UTF-16 code units。
    Str(&'a [u16]),
    /// 浮点值（Kotlin `Value.FloatV`）：TOSTR/MONEYSTR 不收，走 `iv`/`sv` 的类型错误。
    Float(f64),
    /// 其他运行时值（布尔/空值/引用等）。Kotlin `Value` 现有三型 IntV/StrV/FloatV；
    /// 该变体给宿主扩展值留位，TOSTR/MONEYSTR 对它与 [`Self::Float`] 同判类型错误。
    Other,
}

/// TOSTR/MONEYSTR 实参路径的错误（Kotlin `CodeEE.message` 的逐单元对应）。
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum TostrError {
    /// 必填实参槽位为空（Kotlin `requiredValueArg`，`PureMethods.kt:84-85`）：
    /// `{fn}函数: 第{index+1}个参数不能省略`（半角冒号 + 空格）。
    MissingArg { fn_name: &'static str, index: usize },
    /// 数值取值类型不符（Kotlin `iv`，`PureMethods.kt:48`）：`函数参数类型错误：需要数值`。
    TypeNeedsNumber,
    /// 字符串取值类型不符（Kotlin `sv`，`PureMethods.kt:49`）：`函数参数类型错误：需要字符串`。
    TypeNeedsString,
    /// 格式串非法（Kotlin `formatDotNet` → `illegalNumberFormat`，`PureMethods.kt:115-116`）。
    InvalidFormat(DotNetFormatError),
}

impl From<DotNetFormatError> for TostrError {
    fn from(err: DotNetFormatError) -> Self {
        TostrError::InvalidFormat(err)
    }
}

impl TostrError {
    /// Kotlin `CodeEE.message` 的 UTF-16 单元形态。
    pub fn message_units(&self) -> Vec<u16> {
        match self {
            TostrError::MissingArg { fn_name, index } => {
                format!("{fn_name}函数: 第{}个参数不能省略", index + 1)
                    .encode_utf16()
                    .collect()
            }
            TostrError::TypeNeedsNumber => "函数参数类型错误：需要数值".encode_utf16().collect(),
            TostrError::TypeNeedsString => "函数参数类型错误：需要字符串".encode_utf16().collect(),
            TostrError::InvalidFormat(err) => err.message_units(),
        }
    }
}

/// `TOSTR` 的已定型核心：整数 + 可选格式。
///
/// - `format == None`：对应 Kotlin 第 2 参缺省/空位，`value.toString()`（十进制、负号前导，
///   `i64::MIN` 不溢出；与 `format_dotnet` 空格式分支同一 `i64_to_units` 结果）。
/// - `format == Some(fmt)`：走 [`format_dotnet`]（空切片 `Some(&[])` 亦退十进制）。
///   `fmt` 是第 2 实参字符串的 UTF-16 code units；非法标准格式返回 [`DotNetFormatError`]，
///   其 [`DotNetFormatError::message_units`] 生成 `函数 TOSTR：第 2 个参数的数字格式串 "…" 非法`。
pub fn tostr(value: i64, format: Option<&[u16]>) -> Result<Vec<u16>, DotNetFormatError> {
    match format {
        None => Ok(i64_to_units(value)),
        Some(fmt) => format_dotnet(value, fmt, &TOSTR_FN),
    }
}

/// `MONEYSTR` 的已定型核心：整数 + 可选格式 + 货币标签 + 标签位置。
///
/// Kotlin `PureMethods.kt:1837-1847`：文本部分与 [`tostr`] 同源（`formatDotNet(..., "MONEYSTR")`），
/// 区别只在错误文案里的函数名是 `MONEYSTR` 且最终按 `money_first` 把 `money_label` 前置/后置。
/// 标签为任意 UTF-16 code units（可空串/孤立代理项），两个参数都由调用方从宿主配置显式传入。
pub fn moneystr(
    value: i64,
    format: Option<&[u16]>,
    money_label: &[u16],
    money_first: bool,
) -> Result<Vec<u16>, DotNetFormatError> {
    let text = match format {
        None => i64_to_units(value),
        Some(fmt) => format_dotnet(value, fmt, &MONEYSTR_FN)?,
    };
    Ok(concat_label(money_label, &text, money_first))
}

/// 按 `money_first` 前缀/后缀拼接货币标签（Kotlin `label + text` / `text + label`）。
fn concat_label(label: &[u16], text: &[u16], money_first: bool) -> Vec<u16> {
    let mut out = Vec::with_capacity(label.len() + text.len());
    if money_first {
        out.extend_from_slice(label);
        out.extend_from_slice(text);
    } else {
        out.extend_from_slice(text);
        out.extend_from_slice(label);
    }
    out
}

/// 解析 TOSTR/MONEYSTR 的实参槽位、判空位与类型（Kotlin `requiredIntArg` / `sv` 两步）。
///
/// - 槽 0 空位（或列表缺失）→ [`TostrError::MissingArg`] `index = 0`（`requiredValueArg`）；
/// - 槽 0 非整数（字符串/浮点/其他）→ [`TostrError::TypeNeedsNumber`]（`iv`）；
/// - 槽 1 缺省或空位 → `Ok((value, None))`（Kotlin `a.size < 2 || a[1] == null`）；
/// - 槽 1 非字符串 → [`TostrError::TypeNeedsString`]（`sv`）。
///
/// 槽 2 及以后不在本函数读取，与 Kotlin lambda 体一致（个数闸在桥接层 `checkArity` 先拦）。
fn resolve_args<'a>(
    fn_name: &'static str,
    args: &'a [TextArg<'a>],
) -> Result<(i64, Option<&'a [u16]>), TostrError> {
    let value = match args.first() {
        Some(TextArg::Int(v)) => *v,
        None | Some(TextArg::Missing) => {
            return Err(TostrError::MissingArg {
                fn_name,
                index: 0,
            });
        }
        Some(_) => return Err(TostrError::TypeNeedsNumber),
    };
    let format = match args.get(1) {
        None | Some(TextArg::Missing) => None,
        Some(TextArg::Str(fmt)) => Some(*fmt),
        Some(_) => return Err(TostrError::TypeNeedsString),
    };
    Ok((value, format))
}

/// `TOSTR` 的实参槽位门面（对应 Kotlin 注册 lambda `:1624-1628` 的体）。
///
/// 返回文本或 Kotlin 同文错误；实参个数合法性由执行器 `checkArity` 负责。
pub fn tostr_args(args: &[TextArg<'_>]) -> Result<Vec<u16>, TostrError> {
    let (value, format) = resolve_args("TOSTR", args)?;
    tostr(value, format).map_err(TostrError::from)
}

/// `MONEYSTR` 的实参槽位门面（对应 Kotlin 注册 lambda `:1837-1847` 的体）。
///
/// `money_label` / `money_first` 显式对应 Kotlin `c.host.moneyLabel` / `c.host.moneyLabelFirst`。
pub fn moneystr_args(
    args: &[TextArg<'_>],
    money_label: &[u16],
    money_first: bool,
) -> Result<Vec<u16>, TostrError> {
    let (value, format) = resolve_args("MONEYSTR", args)?;
    moneystr(value, format, money_label, money_first).map_err(TostrError::from)
}
