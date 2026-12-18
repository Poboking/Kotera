//! M0 命令（`Call` 的载荷）与 `KernelConfig`（`open` 的 cfg）。
//!
//! `Text` = `Vec<u16>`：wire 上为 `u32 units_len` + UTF-16LE；所有 unit 原样保存，
//! 不做 UTF-16 校验、不转 `String`。
//!
//! | op | 载荷（顺序即字节顺序，全部小端） |
//! |---|---|
//! | 1 `OP_LOAD_ARTIFACT` | `erbc: Text`, `meta: Text`, `stmt_idx: Text` |
//! | 2 `OP_CALL_FUNCTION` | `name: Text`, `max_instructions: u64`, `now_ms: u64` |
//! | 3 `OP_STEP` | `max_instructions: u64`, `now_ms: u64` |
//! | 4 `OP_GET_CONSOLE` | `since_seq: u64` |
//! | 5 `OP_SET_HEAP_LIMIT` | `bytes: u64` |
//! | 6 `OP_STATS` | （空载荷） |

use crate::codec::{put_seq_len, put_text, Reader, WireOut};
use crate::envelope::Request;
use crate::error::WireError;
use crate::{
    OP_CALL_FUNCTION, OP_GET_CONSOLE, OP_LOAD_ARTIFACT, OP_SET_HEAP_LIMIT, OP_STATS, OP_STEP,
};

/// 文本 = UTF-16 代码元序列（`Vec<u16>`）；与 Emuera 字符串同构，允许任意 `u16`（含孤立代理）。
pub type Text = Vec<u16>;

/// `KernelConfig` 固定部分长度：`log_level(1) + heap_soft_limit_bytes(8) + window_max_blocks(4) + flags(4)`。
pub const KERNEL_CONFIG_FIXED_LEN: usize = 17;
/// `KernelConfig.log_path` 缺省标记。
pub const KERNEL_CONFIG_LOG_PATH_NONE: u8 = 0;
/// `KernelConfig.log_path` 存在标记（后随一个 `Text`）。
pub const KERNEL_CONFIG_LOG_PATH_PRESENT: u8 = 1;
/// `KernelConfig.flags` 的 M0 取值：无标志位（保留 u32 原样透传）。
pub const KERNEL_FLAGS_NONE: u32 = 0;

/// `eratw_kernel_open(cfg, …)` 的 cfg wire 载荷（合同 §2.5.3）。
///
/// 字节顺序（小端）：
/// ```text
/// [0..1)                 log_level u8
/// [1..9)                 heap_soft_limit_bytes u64   （0 = 不限）
/// [9..13)                window_max_blocks u32       （0 = 默认 8）
/// [13..17)               flags u32
/// [17]                   has_log_path u8             （0 = 无；1 = 后随 Text）
/// [18..)                 log_path Text               （仅 has_log_path == 1）
/// ```
/// 解码对旧写法（无 `has_log_path` 字节、恰为 17 字节）宽松接受为 `log_path = None`；
/// 编码总是写出 `has_log_path` 字节（规范形式）。
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct KernelConfig {
    /// 日志级别（`u8`，0 = 默认/关闭；语义归 runtime）。
    pub log_level: u8,
    /// 内核堆软上限（字节；0 = 不限，OS 管）。
    pub heap_soft_limit_bytes: u64,
    /// 块窗最多驻留块数（0 = 默认 8）。
    pub window_max_blocks: u32,
    /// 保留标志位（M0 填 [`KERNEL_FLAGS_NONE`]）。
    pub flags: u32,
    /// 可选日志路径（`Text`，路径按 UTF-16 单元承载）。
    pub log_path: Option<Text>,
}

impl KernelConfig {
    /// 编码到 `out`（追加）。
    pub fn encode_into<O: WireOut + ?Sized>(&self, out: &mut O) -> Result<(), WireError> {
        out.put_u8(self.log_level);
        out.put_u64(self.heap_soft_limit_bytes);
        out.put_u32(self.window_max_blocks);
        out.put_u32(self.flags);
        match &self.log_path {
            None => out.put_u8(KERNEL_CONFIG_LOG_PATH_NONE),
            Some(path) => {
                out.put_u8(KERNEL_CONFIG_LOG_PATH_PRESENT);
                put_text(out, path)?;
            }
        }
        Ok(())
    }

    /// 编码成连续字节。
    pub fn encode(&self) -> Result<Vec<u8>, WireError> {
        let mut out = Vec::with_capacity(KERNEL_CONFIG_FIXED_LEN + 1);
        self.encode_into(&mut out)?;
        Ok(out)
    }

    /// 解码 cfg；`buf` 必须恰好是这一个 cfg 载荷。
    pub fn decode(buf: &[u8]) -> Result<Self, WireError> {
        let mut r = Reader::new(buf);
        let log_level = r.read_u8()?;
        let heap_soft_limit_bytes = r.read_u64()?;
        let window_max_blocks = r.read_u32()?;
        let flags = r.read_u32()?;
        let log_path = if r.is_empty() {
            None
        } else {
            match r.read_u8()? {
                KERNEL_CONFIG_LOG_PATH_NONE => None,
                KERNEL_CONFIG_LOG_PATH_PRESENT => Some(r.read_text_vec()?),
                other => {
                    return Err(WireError::InvalidTag {
                        field: "KernelConfig.has_log_path",
                        value: other as u32,
                    })
                }
            }
        };
        r.finish()?;
        Ok(Self {
            log_level,
            heap_soft_limit_bytes,
            window_max_blocks,
            flags,
            log_path,
        })
    }
}

/// `OP_LOAD_ARTIFACT` 载荷：`{ erbc: Text, meta: Text, stmt_idx: Text }`（路径按 `Text`）。
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct LoadArtifact {
    /// `program.erbc` 路径（UTF-16 单元）。
    pub erbc: Text,
    /// `program.meta` 路径。
    pub meta: Text,
    /// `program.stmt.idx` 路径。
    pub stmt_idx: Text,
}

impl LoadArtifact {
    /// 编码载荷到 `out`。
    pub fn encode_into<O: WireOut + ?Sized>(&self, out: &mut O) -> Result<(), WireError> {
        put_text(out, &self.erbc)?;
        put_text(out, &self.meta)?;
        put_text(out, &self.stmt_idx)?;
        Ok(())
    }

    /// 编码成载荷字节。
    pub fn encode(&self) -> Result<Vec<u8>, WireError> {
        let mut out = Vec::new();
        self.encode_into(&mut out)?;
        Ok(out)
    }

    /// 解码载荷（必须恰好是这三段 `Text`）。
    pub fn decode(buf: &[u8]) -> Result<Self, WireError> {
        let mut r = Reader::new(buf);
        let erbc = r.read_text_vec()?;
        let meta = r.read_text_vec()?;
        let stmt_idx = r.read_text_vec()?;
        r.finish()?;
        Ok(Self {
            erbc,
            meta,
            stmt_idx,
        })
    }
}

/// `OP_CALL_FUNCTION` 载荷：`{ name: Text, max_instructions: u64, now_ms: u64 }`。
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct CallFunction {
    /// 用户函数名（`Text`；M0 夹具均大写）。
    pub name: Text,
    /// 本次 call 的语句预算（0 = 不步进）。
    pub max_instructions: u64,
    /// 壳层时钟（毫秒）；M0 只透传。
    pub now_ms: u64,
}

impl CallFunction {
    /// 编码载荷到 `out`。
    pub fn encode_into<O: WireOut + ?Sized>(&self, out: &mut O) -> Result<(), WireError> {
        put_text(out, &self.name)?;
        out.put_u64(self.max_instructions);
        out.put_u64(self.now_ms);
        Ok(())
    }

    /// 编码成载荷字节。
    pub fn encode(&self) -> Result<Vec<u8>, WireError> {
        let mut out = Vec::new();
        self.encode_into(&mut out)?;
        Ok(out)
    }

    /// 解码载荷。
    pub fn decode(buf: &[u8]) -> Result<Self, WireError> {
        let mut r = Reader::new(buf);
        let name = r.read_text_vec()?;
        let max_instructions = r.read_u64()?;
        let now_ms = r.read_u64()?;
        r.finish()?;
        Ok(Self {
            name,
            max_instructions,
            now_ms,
        })
    }
}

/// `OP_STEP` 载荷：`{ max_instructions: u64, now_ms: u64 }`。
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct Step {
    /// 本次 step 的语句预算（0 = 不消耗预算/不步进）。
    pub max_instructions: u64,
    /// 壳层时钟（毫秒）；M0 只透传。
    pub now_ms: u64,
}

impl Step {
    /// 编码载荷到 `out`。
    pub fn encode_into<O: WireOut + ?Sized>(&self, out: &mut O) -> Result<(), WireError> {
        out.put_u64(self.max_instructions);
        out.put_u64(self.now_ms);
        Ok(())
    }

    /// 编码成载荷字节。
    pub fn encode(&self) -> Result<Vec<u8>, WireError> {
        let mut out = Vec::with_capacity(16);
        self.encode_into(&mut out)?;
        Ok(out)
    }

    /// 解码载荷（固定 16 字节）。
    pub fn decode(buf: &[u8]) -> Result<Self, WireError> {
        let mut r = Reader::new(buf);
        let max_instructions = r.read_u64()?;
        let now_ms = r.read_u64()?;
        r.finish()?;
        Ok(Self {
            max_instructions,
            now_ms,
        })
    }
}

/// `OP_GET_CONSOLE` 载荷：`{ since_seq: u64 }`。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct GetConsole {
    /// 起始序号（返回 `seq >= since_seq` 的输出块）。
    pub since_seq: u64,
}

impl GetConsole {
    /// 编码载荷到 `out`。
    pub fn encode_into<O: WireOut + ?Sized>(&self, out: &mut O) -> Result<(), WireError> {
        out.put_u64(self.since_seq);
        Ok(())
    }

    /// 编码成载荷字节。
    pub fn encode(&self) -> Result<Vec<u8>, WireError> {
        let mut out = Vec::with_capacity(8);
        self.encode_into(&mut out)?;
        Ok(out)
    }

    /// 解码载荷（固定 8 字节）。
    pub fn decode(buf: &[u8]) -> Result<Self, WireError> {
        let mut r = Reader::new(buf);
        let since_seq = r.read_u64()?;
        r.finish()?;
        Ok(Self { since_seq })
    }
}

/// `OP_SET_HEAP_LIMIT` 载荷：`{ bytes: u64 }`。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct SetHeapLimit {
    /// 新的堆软上限（字节；0 = 不限）。
    pub bytes: u64,
}

impl SetHeapLimit {
    /// 编码载荷到 `out`。
    pub fn encode_into<O: WireOut + ?Sized>(&self, out: &mut O) -> Result<(), WireError> {
        out.put_u64(self.bytes);
        Ok(())
    }

    /// 编码成载荷字节。
    pub fn encode(&self) -> Result<Vec<u8>, WireError> {
        let mut out = Vec::with_capacity(8);
        self.encode_into(&mut out)?;
        Ok(out)
    }

    /// 解码载荷（固定 8 字节）。
    pub fn decode(buf: &[u8]) -> Result<Self, WireError> {
        let mut r = Reader::new(buf);
        let bytes = r.read_u64()?;
        r.finish()?;
        Ok(Self { bytes })
    }
}

/// M0 命令全集。
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Cmd {
    /// `OP_LOAD_ARTIFACT`（1）。
    LoadArtifact(LoadArtifact),
    /// `OP_CALL_FUNCTION`（2）。
    CallFunction(CallFunction),
    /// `OP_STEP`（3）。
    Step(Step),
    /// `OP_GET_CONSOLE`（4）。
    GetConsole(GetConsole),
    /// `OP_SET_HEAP_LIMIT`（5）。
    SetHeapLimit(SetHeapLimit),
    /// `OP_STATS`（6，空载荷）。
    Stats,
}

impl Cmd {
    /// 该命令对应的 `op` 常量。
    pub fn op(&self) -> u32 {
        match self {
            Cmd::LoadArtifact(_) => OP_LOAD_ARTIFACT,
            Cmd::CallFunction(_) => OP_CALL_FUNCTION,
            Cmd::Step(_) => OP_STEP,
            Cmd::GetConsole(_) => OP_GET_CONSOLE,
            Cmd::SetHeapLimit(_) => OP_SET_HEAP_LIMIT,
            Cmd::Stats => OP_STATS,
        }
    }

    /// 编码载荷到 `out`。
    pub fn encode_payload_into<O: WireOut + ?Sized>(&self, out: &mut O) -> Result<(), WireError> {
        match self {
            Cmd::LoadArtifact(v) => v.encode_into(out),
            Cmd::CallFunction(v) => v.encode_into(out),
            Cmd::Step(v) => v.encode_into(out),
            Cmd::GetConsole(v) => v.encode_into(out),
            Cmd::SetHeapLimit(v) => v.encode_into(out),
            Cmd::Stats => Ok(()),
        }
    }

    /// 编码成载荷字节。
    pub fn encode_payload(&self) -> Result<Vec<u8>, WireError> {
        let mut out = Vec::new();
        self.encode_payload_into(&mut out)?;
        Ok(out)
    }

    /// 按 `op` 解码载荷；未知 op 报 [`WireError::UnknownOp`]，多余字节报 [`WireError::TrailingBytes`]。
    pub fn decode(op: u32, payload: &[u8]) -> Result<Self, WireError> {
        match op {
            OP_LOAD_ARTIFACT => Ok(Cmd::LoadArtifact(LoadArtifact::decode(payload)?)),
            OP_CALL_FUNCTION => Ok(Cmd::CallFunction(CallFunction::decode(payload)?)),
            OP_STEP => Ok(Cmd::Step(Step::decode(payload)?)),
            OP_GET_CONSOLE => Ok(Cmd::GetConsole(GetConsole::decode(payload)?)),
            OP_SET_HEAP_LIMIT => Ok(Cmd::SetHeapLimit(SetHeapLimit::decode(payload)?)),
            OP_STATS => {
                Reader::new(payload).finish()?;
                Ok(Cmd::Stats)
            }
            other => Err(WireError::UnknownOp { op: other }),
        }
    }

    /// 用当前 ABI 构造请求信封。
    pub fn request(&self) -> Result<Request, WireError> {
        Ok(Request::new(self.op(), self.encode_payload()?))
    }

    /// 用显式 ABI 构造请求信封。
    pub fn request_with_abi(
        &self,
        abi_major: u16,
        abi_minor: u16,
    ) -> Result<Request, WireError> {
        Ok(Request::with_abi(
            abi_major,
            abi_minor,
            self.op(),
            self.encode_payload()?,
        ))
    }

    /// 解码完整请求信封：信封格式 → ABI 校验 → op 载荷。
    ///
    /// 这是 `eratw_kernel_call` 的入参解码入口；错误经 [`WireError::status_code`] 映射状态码。
    pub fn decode_request(buf: &[u8]) -> Result<Cmd, WireError> {
        let req = Request::decode(buf)?;
        req.check_abi()?;
        Cmd::decode(req.op, &req.payload)
    }
}

/// 把 `Seq<T>` 计数写进 `out`（对外的 `put_seq_len` 便捷转发，供调用方自组扩展载荷）。
pub fn encode_seq_len<O: WireOut + ?Sized>(
    out: &mut O,
    count: usize,
    field: &'static str,
) -> Result<(), WireError> {
    put_seq_len(out, count, field)
}

/// `op` 的稳定名字（诊断用）；未知 op 给 `"OP_UNKNOWN"`。
pub fn op_name(op: u32) -> &'static str {
    match op {
        OP_LOAD_ARTIFACT => "OP_LOAD_ARTIFACT",
        OP_CALL_FUNCTION => "OP_CALL_FUNCTION",
        OP_STEP => "OP_STEP",
        OP_GET_CONSOLE => "OP_GET_CONSOLE",
        OP_SET_HEAP_LIMIT => "OP_SET_HEAP_LIMIT",
        OP_STATS => "OP_STATS",
        _ => "OP_UNKNOWN",
    }
}
