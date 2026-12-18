//! M0 回复载荷（`Reply`）与 `StepReport` / `ConsoleDelta`。
//!
//! 回复信封 `status == STATUS_OK` 时，`reply_tag` 与 `reply` 的对应关系（全部小端）：
//!
//! | tag | 名称 | 载荷 |
//! |---|---|---|
//! | 0 | `REPLY_EMPTY` | 空（0 字节） |
//! | 1 | `REPLY_LOAD` | `LoadReply { program_id: u64 }`（8 字节） |
//! | 2 | `REPLY_STEP` | `StepReport`（固定 26 字节） |
//! | 3 | `REPLY_CONSOLE` | `ConsoleDelta`（见下） |
//! | 4 | `REPLY_STATS` | `KernelStats`（固定 170 字节，见 `stats` 模块） |
//!
//! `StepReport` 字节序：
//! ```text
//! [0]    yield_kind u8   （1 Returned / 2 BudgetExhausted / 3 Aborted；0 保留，解码拒收）
//! [1]    value_kind u8   （0 None / 1 Int）
//! [2..10) int i64
//! [10..18) executed u64
//! [18..26) console_seq u64
//! ```
//! `ConsoleDelta` 字节序：
//! ```text
//! seq_base u64
//! chunks_count u32
//! chunks_count × { seq: u64, kind: u8 (0 Text / 1 Newline), text: Text }
//! ```
//!
//! 未知 `reply_tag` / `yield_kind` / `value_kind` / chunk `kind` 一律
//! [`WireError::InvalidTag`]；`reply_tag=0` 的「忽略未知」语义只作用于事件与请求 op 的无关面。

use crate::codec::{put_seq_len, put_text, Reader, WireOut};
use crate::cmd::Text;
use crate::envelope::ReplyEnvelope;
use crate::error::WireError;
use crate::stats::KernelStats;
use crate::{
    OP_CALL_FUNCTION, OP_GET_CONSOLE, OP_LOAD_ARTIFACT, OP_SET_HEAP_LIMIT, OP_STATS, OP_STEP,
    REPLY_CONSOLE, REPLY_EMPTY, REPLY_LOAD, REPLY_STATS, REPLY_STEP,
};

/// `StepReport.yield_kind`：0 保留。
pub const YIELD_RESERVED: u8 = 0;
/// `StepReport.yield_kind`：1 `Returned`。
pub const YIELD_RETURNED: u8 = 1;
/// `StepReport.yield_kind`：2 `BudgetExhausted`。
pub const YIELD_BUDGET_EXHAUSTED: u8 = 2;
/// `StepReport.yield_kind`：3 `Aborted`。
pub const YIELD_ABORTED: u8 = 3;

/// `StepReport.value_kind`：0 无返回值。
pub const VALUE_NONE: u8 = 0;
/// `StepReport.value_kind`：1 整数返回值（`int` 字段有效）。
pub const VALUE_INT: u8 = 1;

/// `ConsoleDelta` 块类型：0 文本块。
pub const PRINT_KIND_TEXT: u8 = 0;
/// `ConsoleDelta` 块类型：1 换行。
pub const PRINT_KIND_NEWLINE: u8 = 1;

/// `StepReport` 的 wire 固定长度（字节）。
pub const STEP_REPORT_WIRE_LEN: usize = 26;

/// `StepOutcome` 的让步种类（wire 值 1..=3）。
#[repr(u8)]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum YieldKind {
    /// 1：函数返回（值有无由 `value_kind` 表示）。
    Returned = 1,
    /// 2：预算耗尽，可继续 `OP_STEP`。
    BudgetExhausted = 2,
    /// 3：被 abort 标志终止。
    Aborted = 3,
}

impl YieldKind {
    /// 从 wire 值解码；0（保留）与其它值报 [`WireError::InvalidTag`]。
    pub fn from_u8(v: u8) -> Result<Self, WireError> {
        match v {
            YIELD_RETURNED => Ok(YieldKind::Returned),
            YIELD_BUDGET_EXHAUSTED => Ok(YieldKind::BudgetExhausted),
            YIELD_ABORTED => Ok(YieldKind::Aborted),
            other => Err(WireError::InvalidTag {
                field: "StepReport.yield_kind",
                value: other as u32,
            }),
        }
    }

    /// wire 值。
    pub fn to_u8(self) -> u8 {
        self as u8
    }
}

/// `StepReport` 的返回值种类（wire 值 0/1）。
#[repr(u8)]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ValueKind {
    /// 0：无返回值。
    None = 0,
    /// 1：整数返回值（`int` 有效）。
    Int = 1,
}

impl ValueKind {
    /// 从 wire 值解码；未知值报 [`WireError::InvalidTag`]。
    pub fn from_u8(v: u8) -> Result<Self, WireError> {
        match v {
            VALUE_NONE => Ok(ValueKind::None),
            VALUE_INT => Ok(ValueKind::Int),
            other => Err(WireError::InvalidTag {
                field: "StepReport.value_kind",
                value: other as u32,
            }),
        }
    }

    /// wire 值。
    pub fn to_u8(self) -> u8 {
        self as u8
    }
}

/// `ConsoleDelta.chunks[].kind`（wire 值 0/1；M0 仅文本/换行）。
#[repr(u8)]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum PrintKind {
    /// 0：文本块（`text` 有效）。
    Text = 0,
    /// 1：换行（`text` 约定为空）。
    Newline = 1,
}

impl PrintKind {
    /// 从 wire 值解码；未知值报 [`WireError::InvalidTag`]。
    pub fn from_u8(v: u8) -> Result<Self, WireError> {
        match v {
            PRINT_KIND_TEXT => Ok(PrintKind::Text),
            PRINT_KIND_NEWLINE => Ok(PrintKind::Newline),
            other => Err(WireError::InvalidTag {
                field: "ConsoleChunk.kind",
                value: other as u32,
            }),
        }
    }

    /// wire 值。
    pub fn to_u8(self) -> u8 {
        self as u8
    }
}

/// `REPLY_LOAD` 载荷：`{ program_id: u64 }`。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct LoadReply {
    /// 本次装载得到的程序 id。
    pub program_id: u64,
}

impl LoadReply {
    /// 编码载荷到 `out`。
    pub fn encode_into<O: WireOut + ?Sized>(&self, out: &mut O) {
        out.put_u64(self.program_id);
    }

    /// 编码成载荷字节（8 字节）。
    pub fn encode(&self) -> Vec<u8> {
        self.program_id.to_le_bytes().to_vec()
    }

    /// 解码载荷（固定 8 字节）。
    pub fn decode(buf: &[u8]) -> Result<Self, WireError> {
        let mut r = Reader::new(buf);
        let program_id = r.read_u64()?;
        r.finish()?;
        Ok(Self { program_id })
    }
}

/// `REPLY_STEP` 载荷（`Call` 的 `StepReport`，固定 26 字节）。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct StepReport {
    /// 让步种类。
    pub yield_kind: YieldKind,
    /// 返回值种类。
    pub value_kind: ValueKind,
    /// 整数值（`value_kind == Int` 时有效）。
    pub int: i64,
    /// 本次 call 累计执行的语句数。
    pub executed: u64,
    /// 当前控制台序号（`console_seq`）。
    pub console_seq: u64,
}

impl StepReport {
    /// `Returned`：`has_value` 决定 `value_kind`，`int` 原样写入（无返回值时通常 0）。
    pub fn returned(has_value: bool, int: i64, executed: u64, console_seq: u64) -> Self {
        Self {
            yield_kind: YieldKind::Returned,
            value_kind: if has_value {
                ValueKind::Int
            } else {
                ValueKind::None
            },
            int,
            executed,
            console_seq,
        }
    }

    /// `BudgetExhausted`：无返回值。
    pub fn budget_exhausted(executed: u64, console_seq: u64) -> Self {
        Self {
            yield_kind: YieldKind::BudgetExhausted,
            value_kind: ValueKind::None,
            int: 0,
            executed,
            console_seq,
        }
    }

    /// `Aborted`：无返回值。
    pub fn aborted(executed: u64, console_seq: u64) -> Self {
        Self {
            yield_kind: YieldKind::Aborted,
            value_kind: ValueKind::None,
            int: 0,
            executed,
            console_seq,
        }
    }

    /// 编码到 `out`（固定 26 字节）。
    pub fn encode_into<O: WireOut + ?Sized>(&self, out: &mut O) {
        out.put_u8(self.yield_kind.to_u8());
        out.put_u8(self.value_kind.to_u8());
        out.put_i64(self.int);
        out.put_u64(self.executed);
        out.put_u64(self.console_seq);
    }

    /// 编码成连续字节（恒为 [`STEP_REPORT_WIRE_LEN`] 字节）。
    pub fn encode(&self) -> Vec<u8> {
        let mut out = Vec::with_capacity(STEP_REPORT_WIRE_LEN);
        self.encode_into(&mut out);
        out
    }

    /// 解码（固定 26 字节；不合法 tag / 截断 / 多余字节均有对应 [`WireError`]）。
    ///
    /// 先判长度再校验 tag：截断的字节串一律报 [`WireError::Truncated`]，
    /// 不会因为在截断处恰好缺省为 0 的 tag 字节而变成 [`WireError::InvalidTag`]。
    pub fn decode(buf: &[u8]) -> Result<Self, WireError> {
        if buf.len() < STEP_REPORT_WIRE_LEN {
            return Err(WireError::Truncated {
                at: buf.len(),
                need: STEP_REPORT_WIRE_LEN - buf.len(),
                have: 0,
            });
        }
        let mut r = Reader::new(buf);
        let yield_kind = YieldKind::from_u8(r.read_u8()?)?;
        let value_kind = ValueKind::from_u8(r.read_u8()?)?;
        let int = r.read_i64()?;
        let executed = r.read_u64()?;
        let console_seq = r.read_u64()?;
        r.finish()?;
        Ok(Self {
            yield_kind,
            value_kind,
            int,
            executed,
            console_seq,
        })
    }
}

/// `ConsoleDelta.chunks[]`：`{ seq: u64, kind: PrintKind, text: Text }`。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ConsoleChunk {
    /// 该块的控制台序号。
    pub seq: u64,
    /// 块类型（文本/换行）。
    pub kind: PrintKind,
    /// 文本（UTF-16 单元；`Text`，含孤立代理原样保存）。
    pub text: Text,
}

/// 单个块的最小 wire 长度：`seq(8) + kind(1) + text 长度前缀(4)`。
const CONSOLE_CHUNK_MIN_WIRE: usize = 13;

/// `REPLY_CONSOLE` 载荷：`{ seq_base: u64, chunks: Vec<ConsoleChunk> }`。
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct ConsoleDelta {
    /// 本次 delta 的起始序号（`since_seq` 语义的基线）。
    pub seq_base: u64,
    /// 自 `since_seq` 起的输出块（文本 + 换行）。
    pub chunks: Vec<ConsoleChunk>,
}

impl ConsoleDelta {
    /// 编码到 `out`。
    pub fn encode_into<O: WireOut + ?Sized>(&self, out: &mut O) -> Result<(), WireError> {
        out.put_u64(self.seq_base);
        put_seq_len(out, self.chunks.len(), "ConsoleDelta.chunks")?;
        for chunk in &self.chunks {
            out.put_u64(chunk.seq);
            out.put_u8(chunk.kind.to_u8());
            put_text(out, &chunk.text)?;
        }
        Ok(())
    }

    /// 编码成连续字节。
    pub fn encode(&self) -> Result<Vec<u8>, WireError> {
        let mut out = Vec::new();
        self.encode_into(&mut out)?;
        Ok(out)
    }

    /// 解码；恶意 `chunks_count` 的预分配按「剩余字节 / 13」夹住，不按 count 直接开 Vec。
    pub fn decode(buf: &[u8]) -> Result<Self, WireError> {
        let mut r = Reader::new(buf);
        let seq_base = r.read_u64()?;
        let count = r.read_u32()?;
        let cap = (count as usize).min(r.remaining() / CONSOLE_CHUNK_MIN_WIRE);
        let mut chunks = Vec::with_capacity(cap);
        for _ in 0..count {
            let seq = r.read_u64()?;
            let kind = PrintKind::from_u8(r.read_u8()?)?;
            let text = r.read_text_vec()?;
            chunks.push(ConsoleChunk { seq, kind, text });
        }
        r.finish()?;
        Ok(Self { seq_base, chunks })
    }
}

/// 回复载荷的强类型视图（tag 与载荷一一对应）。
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Reply {
    /// `REPLY_EMPTY`（0）：空载荷。
    Empty,
    /// `REPLY_LOAD`（1）。
    Load(LoadReply),
    /// `REPLY_STEP`（2）。
    Step(StepReport),
    /// `REPLY_CONSOLE`（3）。
    Console(ConsoleDelta),
    /// `REPLY_STATS`（4）。
    Stats(KernelStats),
}

impl Reply {
    /// 该回复对应的 `reply_tag`。
    pub fn tag(&self) -> u32 {
        match self {
            Reply::Empty => REPLY_EMPTY,
            Reply::Load(_) => REPLY_LOAD,
            Reply::Step(_) => REPLY_STEP,
            Reply::Console(_) => REPLY_CONSOLE,
            Reply::Stats(_) => REPLY_STATS,
        }
    }

    /// 编码回复载荷到 `out`。
    pub fn encode_payload_into<O: WireOut + ?Sized>(&self, out: &mut O) -> Result<(), WireError> {
        match self {
            Reply::Empty => Ok(()),
            Reply::Load(v) => {
                v.encode_into(out);
                Ok(())
            }
            Reply::Step(v) => {
                v.encode_into(out);
                Ok(())
            }
            Reply::Console(v) => v.encode_into(out),
            Reply::Stats(v) => {
                v.encode_into(out);
                Ok(())
            }
        }
    }

    /// 编码成载荷字节。
    pub fn encode_payload(&self) -> Result<Vec<u8>, WireError> {
        let mut out = Vec::new();
        self.encode_payload_into(&mut out)?;
        Ok(out)
    }

    /// 按 `reply_tag` 解码载荷；未知 tag → [`WireError::InvalidTag`]。
    pub fn decode(tag: u32, payload: &[u8]) -> Result<Self, WireError> {
        match tag {
            REPLY_EMPTY => {
                Reader::new(payload).finish()?;
                Ok(Reply::Empty)
            }
            REPLY_LOAD => Ok(Reply::Load(LoadReply::decode(payload)?)),
            REPLY_STEP => Ok(Reply::Step(StepReport::decode(payload)?)),
            REPLY_CONSOLE => Ok(Reply::Console(ConsoleDelta::decode(payload)?)),
            REPLY_STATS => Ok(Reply::Stats(KernelStats::decode(payload)?)),
            other => Err(WireError::InvalidTag {
                field: "reply_tag",
                value: other,
            }),
        }
    }

    /// 包成成功回复信封（`status=OK`、无事件）。
    pub fn envelope(&self) -> Result<ReplyEnvelope, WireError> {
        Ok(ReplyEnvelope::ok(self.tag(), self.encode_payload()?))
    }
}

/// `op` 对应的成功回复 `reply_tag`；未知 op 给 `None`。
pub fn reply_tag_for_op(op: u32) -> Option<u32> {
    match op {
        OP_LOAD_ARTIFACT => Some(REPLY_LOAD),
        OP_CALL_FUNCTION | OP_STEP => Some(REPLY_STEP),
        OP_GET_CONSOLE => Some(REPLY_CONSOLE),
        OP_SET_HEAP_LIMIT => Some(REPLY_EMPTY),
        OP_STATS => Some(REPLY_STATS),
        _ => None,
    }
}

/// `reply_tag` 的稳定名字（诊断用）；未知 tag 给 `"REPLY_UNKNOWN"`。
pub fn reply_tag_name(tag: u32) -> &'static str {
    match tag {
        REPLY_EMPTY => "REPLY_EMPTY",
        REPLY_LOAD => "REPLY_LOAD",
        REPLY_STEP => "REPLY_STEP",
        REPLY_CONSOLE => "REPLY_CONSOLE",
        REPLY_STATS => "REPLY_STATS",
        _ => "REPLY_UNKNOWN",
    }
}
