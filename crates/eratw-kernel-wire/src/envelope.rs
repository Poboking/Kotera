//! 请求 / 回复信封与事件批（合同 §2.5.3）。
//!
//! 请求信封（`eratw_kernel_call` 的 `in`，C 结构体无填充、小端）：
//! ```text
//! 偏移 长度 字段
//! 0    2    abi_major  u16
//! 2    2    abi_minor  u16
//! 4    4    op         u32
//! 8    4    payload_len u32
//! 12   n    payload    [u8; payload_len]
//! ```
//! 回复信封（`call` 的 `out` 与 `drain` 的 `out`）：
//! ```text
//! 偏移 长度 字段
//! 0    4    status       i32
//! 4    4    reply_tag    u32
//! 8    4    reply_len    u32
//! 12   4    events_count u32
//! 16   n    reply        [u8; reply_len]
//! 16+n      events_count × { ev_tag: u32, ev_len: u32, ev: [u8; ev_len] }
//! ```
//! `drain` 的空/事件信封 = [`ReplyEnvelope::drain`]：`status=0, reply_tag=0, reply_len=0`。
//! 错误回复 = [`ReplyEnvelope::error`]：`status=非 0, reply_tag=0, reply_len=0, events_count=0`。

use crate::codec::Reader;
use crate::codec::WireOut;
use crate::error::{WireError, STATUS_OK};
use crate::{ABI_MAJOR, ABI_MINOR};

/// 请求信封固定头长度（字节）。
pub const REQUEST_HEADER_LEN: usize = 12;
/// 回复信封固定头长度（字节）。
pub const REPLY_HEADER_LEN: usize = 16;
/// 单个事件头长度（`ev_tag: u32` + `ev_len: u32`）。
pub const EVENT_HEADER_LEN: usize = 8;

/// 请求信封：`{ abi_major, abi_minor, op, payload }`。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Request {
    /// 信封 major（必须等于 [`ABI_MAJOR`]，否则 [`Request::check_abi`] 报 [`WireError::AbiMismatch`]）。
    pub abi_major: u16,
    /// 信封 minor（只记录；minor 只增字段/op，不参与拒绝）。
    pub abi_minor: u16,
    /// 命令 op tag（见 crate 根常量 `OP_*`）。
    pub op: u32,
    /// 命令载荷（[`crate::Cmd`] 的 wire 编码）。
    pub payload: Vec<u8>,
}

impl Request {
    /// 用当前 ABI（[`ABI_MAJOR`].[`ABI_MINOR`]）构造请求。
    pub fn new(op: u32, payload: Vec<u8>) -> Self {
        Self {
            abi_major: ABI_MAJOR,
            abi_minor: ABI_MINOR,
            op,
            payload,
        }
    }

    /// 显式指定 ABI 版本构造（测试/模拟旧壳用）。
    pub fn with_abi(abi_major: u16, abi_minor: u16, op: u32, payload: Vec<u8>) -> Self {
        Self {
            abi_major,
            abi_minor,
            op,
            payload,
        }
    }

    /// 校验 `abi_major == ABI_MAJOR`；`abi_minor` 任意都接受（向前兼容的 minor 增量）。
    pub fn check_abi(&self) -> Result<(), WireError> {
        if self.abi_major != ABI_MAJOR {
            return Err(WireError::AbiMismatch {
                got_major: self.abi_major,
                got_minor: self.abi_minor,
                expected_major: ABI_MAJOR,
                expected_minor: ABI_MINOR,
            });
        }
        Ok(())
    }

    /// 编码到 `out`（追加）。
    pub fn encode_into<O: WireOut + ?Sized>(&self, out: &mut O) -> Result<(), WireError> {
        let payload_len = u32::try_from(self.payload.len()).map_err(|_| WireError::EncodeTooLong {
            field: "request.payload",
            len: self.payload.len(),
            max: u32::MAX as usize,
        })?;
        out.put_u16(self.abi_major);
        out.put_u16(self.abi_minor);
        out.put_u32(self.op);
        out.put_u32(payload_len);
        out.put_bytes(&self.payload);
        Ok(())
    }

    /// 编码成连续字节。
    pub fn encode(&self) -> Result<Vec<u8>, WireError> {
        let mut out = Vec::with_capacity(REQUEST_HEADER_LEN + self.payload.len());
        self.encode_into(&mut out)?;
        Ok(out)
    }

    /// 解码请求信封；`buf` 必须恰好是这一个信封（多余字节报 [`WireError::TrailingBytes`]）。
    pub fn decode(buf: &[u8]) -> Result<Self, WireError> {
        let mut r = Reader::new(buf);
        let abi_major = r.read_u16()?;
        let abi_minor = r.read_u16()?;
        let op = r.read_u32()?;
        let len_at = r.position();
        let payload_len = r.read_u32()? as u64;
        let available = r.remaining() as u64;
        if payload_len > available {
            return Err(WireError::LengthOverflow {
                at: len_at,
                declared: payload_len,
                available,
            });
        }
        let payload = r.read_bytes(payload_len as usize)?.to_vec();
        r.finish()?;
        Ok(Self {
            abi_major,
            abi_minor,
            op,
            payload,
        })
    }

    /// [`Request::decode`] + [`Request::check_abi`]。
    pub fn decode_checked(buf: &[u8]) -> Result<Self, WireError> {
        let req = Self::decode(buf)?;
        req.check_abi()?;
        Ok(req)
    }
}

/// 事件批中的一条：`{ ev_tag: u32, ev: [u8; ev_len] }`。
///
/// M0 无事件；`ev_tag = 0` 预留「未知事件忽略」。载荷是不透明字节。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Event {
    /// 事件 tag（M6 事件表；M0 保留 0）。
    pub tag: u32,
    /// 事件载荷原始字节。
    pub payload: Vec<u8>,
}

impl Event {
    /// 构造事件。
    pub fn new(tag: u32, payload: Vec<u8>) -> Self {
        Self { tag, payload }
    }

    /// 编码到 `out`。
    pub fn encode_into<O: WireOut + ?Sized>(&self, out: &mut O) -> Result<(), WireError> {
        let len = u32::try_from(self.payload.len()).map_err(|_| WireError::EncodeTooLong {
            field: "event.payload",
            len: self.payload.len(),
            max: u32::MAX as usize,
        })?;
        out.put_u32(self.tag);
        out.put_u32(len);
        out.put_bytes(&self.payload);
        Ok(())
    }

    /// 从游标读一条事件。
    pub fn decode_from(r: &mut Reader<'_>) -> Result<Self, WireError> {
        let tag = r.read_u32()?;
        let len_at = r.position();
        let len = r.read_u32()? as u64;
        let available = r.remaining() as u64;
        if len > available {
            return Err(WireError::LengthOverflow {
                at: len_at,
                declared: len,
                available,
            });
        }
        let payload = r.read_bytes(len as usize)?.to_vec();
        Ok(Self { tag, payload })
    }
}

/// 回复信封：`{ status, reply_tag, reply, events }`。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ReplyEnvelope {
    /// 状态码（[`crate::error::STATUS_*`] 之一）。
    pub status: i32,
    /// 成功时的回复 tag（`REPLY_*`）；错误/`drain` 为 0。
    pub reply_tag: u32,
    /// 回复载荷（[`crate::Reply`] 的 wire 编码）；错误/`drain` 为空。
    pub reply: Vec<u8>,
    /// 随回复带走的事件批；M0 为空。
    pub events: Vec<Event>,
}

impl ReplyEnvelope {
    /// 成功回复（无事件）。
    pub fn ok(reply_tag: u32, reply: Vec<u8>) -> Self {
        Self {
            status: STATUS_OK,
            reply_tag,
            reply,
            events: Vec::new(),
        }
    }

    /// 成功回复并携带事件批。
    pub fn ok_with_events(reply_tag: u32, reply: Vec<u8>, events: Vec<Event>) -> Self {
        Self {
            status: STATUS_OK,
            reply_tag,
            reply,
            events,
        }
    }

    /// 错误回复：`reply_tag=0`、空载荷、空事件批。
    pub fn error(status: i32) -> Self {
        Self {
            status,
            reply_tag: 0,
            reply: Vec::new(),
            events: Vec::new(),
        }
    }

    /// `drain` 信封：`status=OK, reply_tag=0, reply 空`，携带尚未被 `call` 回复带走的事件批。
    pub fn drain(events: Vec<Event>) -> Self {
        Self {
            status: STATUS_OK,
            reply_tag: 0,
            reply: Vec::new(),
            events,
        }
    }

    /// `status == STATUS_OK`。
    pub fn is_ok(&self) -> bool {
        self.status == STATUS_OK
    }

    /// 编码到 `out`（追加）。
    pub fn encode_into<O: WireOut + ?Sized>(&self, out: &mut O) -> Result<(), WireError> {
        let reply_len = u32::try_from(self.reply.len()).map_err(|_| WireError::EncodeTooLong {
            field: "reply.reply",
            len: self.reply.len(),
            max: u32::MAX as usize,
        })?;
        let events_count =
            u32::try_from(self.events.len()).map_err(|_| WireError::EncodeTooLong {
                field: "reply.events",
                len: self.events.len(),
                max: u32::MAX as usize,
            })?;
        out.put_i32(self.status);
        out.put_u32(self.reply_tag);
        out.put_u32(reply_len);
        out.put_u32(events_count);
        out.put_bytes(&self.reply);
        for ev in &self.events {
            ev.encode_into(out)?;
        }
        Ok(())
    }

    /// 编码成连续字节。
    pub fn encode(&self) -> Result<Vec<u8>, WireError> {
        let mut out = Vec::with_capacity(REPLY_HEADER_LEN + self.reply.len());
        self.encode_into(&mut out)?;
        Ok(out)
    }

    /// 解码回复信封；`buf` 必须恰好是这一个信封。
    pub fn decode(buf: &[u8]) -> Result<Self, WireError> {
        let mut r = Reader::new(buf);
        let status = r.read_i32()?;
        let reply_tag = r.read_u32()?;
        let len_at = r.position();
        let reply_len = r.read_u32()? as u64;
        let events_count = r.read_u32()? as u64;
        let available = r.remaining() as u64;
        if reply_len > available {
            return Err(WireError::LengthOverflow {
                at: len_at,
                declared: reply_len,
                available,
            });
        }
        let reply = r.read_bytes(reply_len as usize)?.to_vec();
        // 恶意 events_count：预分配上限按「剩余字节 / 最小事件头」夹住，绝不按 count 直接开 Vec。
        let cap = (events_count as usize).min(r.remaining() / EVENT_HEADER_LEN);
        let mut events = Vec::with_capacity(cap);
        for _ in 0..events_count {
            events.push(Event::decode_from(&mut r)?);
        }
        r.finish()?;
        Ok(Self {
            status,
            reply_tag,
            reply,
            events,
        })
    }
}
