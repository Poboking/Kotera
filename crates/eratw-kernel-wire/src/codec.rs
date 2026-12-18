//! wire 基本编解码：小端标量、`Text`（`u32 units_len` + UTF-16LE）、`Bytes`、长度前缀。
//!
//! 写入端是 [`WireOut`]（`Vec<u8>` 与 [`crate::PageBuf`] 都实现）；读取端是零拷贝游标
//! [`Reader`]。`Text` 只用 `u16`/`[u16]` 流转，**不经过 Rust `String`**：孤立代理与
//! 反向代理对原样往返（合同 §2.5.3 / R1；`poc-text-encoding` 结论 8）。

use crate::error::WireError;

/// wire 输出汇：`Vec<u8>`（连续）或 [`crate::PageBuf`]（固定页分页缓冲）均可作为编码目标。
///
/// 所有默认方法都是小端定长写入；`put_bytes` 是唯一必须实现的方法。
pub trait WireOut {
    /// 追加一段原始字节。
    fn put_bytes(&mut self, bytes: &[u8]);
    /// 追加 `u8`。
    fn put_u8(&mut self, v: u8) {
        self.put_bytes(&[v]);
    }
    /// 追加小端 `u16`。
    fn put_u16(&mut self, v: u16) {
        self.put_bytes(&v.to_le_bytes());
    }
    /// 追加小端 `u32`。
    fn put_u32(&mut self, v: u32) {
        self.put_bytes(&v.to_le_bytes());
    }
    /// 追加小端 `u64`。
    fn put_u64(&mut self, v: u64) {
        self.put_bytes(&v.to_le_bytes());
    }
    /// 追加小端 `i32`。
    fn put_i32(&mut self, v: i32) {
        self.put_bytes(&v.to_le_bytes());
    }
    /// 追加小端 `i64`。
    fn put_i64(&mut self, v: i64) {
        self.put_bytes(&v.to_le_bytes());
    }
    /// 追加 `Text`（`u32 units_len` + `units_len × 2` 字节 UTF-16LE）；超 `u32::MAX` 个单元报 [`WireError::EncodeTooLong`]。
    fn put_text(&mut self, units: &[u16]) -> Result<(), WireError> {
        put_text(self, units)
    }
    /// 追加 `Bytes`（`u32 len` + 原始字节）；超 `u32::MAX` 报 [`WireError::EncodeTooLong`]。
    fn put_blob(&mut self, bytes: &[u8]) -> Result<(), WireError> {
        put_blob(self, bytes)
    }
}

impl WireOut for Vec<u8> {
    fn put_bytes(&mut self, bytes: &[u8]) {
        self.extend_from_slice(bytes);
    }
}

impl<O: WireOut + ?Sized> WireOut for &mut O {
    fn put_bytes(&mut self, bytes: &[u8]) {
        (**self).put_bytes(bytes);
    }
}

/// 编码 `Text`：`u32 units_len`（LE）+ `units_len × 2` 字节 UTF-16LE。
///
/// 不做任何代理合法性检查/规范化；所有 `u16` 原样写出。
pub fn put_text<O: WireOut + ?Sized>(out: &mut O, units: &[u16]) -> Result<(), WireError> {
    let len = u32::try_from(units.len()).map_err(|_| WireError::EncodeTooLong {
        field: "text.units",
        len: units.len(),
        max: u32::MAX as usize,
    })?;
    out.put_u32(len);
    // 一次最多写 256 个单元（512 字节），避免逐单元调用开销。
    let mut chunk_buf = [0u8; 512];
    for chunk in units.chunks(256) {
        for (i, unit) in chunk.iter().enumerate() {
            let bytes = unit.to_le_bytes();
            chunk_buf[i * 2] = bytes[0];
            chunk_buf[i * 2 + 1] = bytes[1];
        }
        out.put_bytes(&chunk_buf[..chunk.len() * 2]);
    }
    Ok(())
}

/// 编码 `Bytes`：`u32 len`（LE）+ 原始字节。
pub fn put_blob<O: WireOut + ?Sized>(out: &mut O, bytes: &[u8]) -> Result<(), WireError> {
    let len = u32::try_from(bytes.len()).map_err(|_| WireError::EncodeTooLong {
        field: "blob.len",
        len: bytes.len(),
        max: u32::MAX as usize,
    })?;
    out.put_u32(len);
    out.put_bytes(bytes);
    Ok(())
}

/// 编码 `Seq<T>` 的计数前缀 `u32 count`（LE）。
pub fn put_seq_len<O: WireOut + ?Sized>(
    out: &mut O,
    count: usize,
    field: &'static str,
) -> Result<(), WireError> {
    let n = u32::try_from(count).map_err(|_| WireError::EncodeTooLong {
        field,
        len: count,
        max: u32::MAX as usize,
    })?;
    out.put_u32(n);
    Ok(())
}

/// `Text`（`u32 units_len` + UTF-16LE）的小端解码游标。
///
/// 读取失败一律返回 [`WireError`]；声明长度超过剩余字节时返回
/// [`WireError::LengthOverflow`]，且在分配之前完成检查。
#[derive(Debug, Clone)]
pub struct Reader<'a> {
    buf: &'a [u8],
    pos: usize,
}

impl<'a> Reader<'a> {
    /// 从 `buf` 开头建立游标。
    pub fn new(buf: &'a [u8]) -> Self {
        Self { buf, pos: 0 }
    }

    /// 当前游标偏移（字节）。
    pub fn position(&self) -> usize {
        self.pos
    }

    /// 尚未消费的字节数。
    pub fn remaining(&self) -> usize {
        self.buf.len() - self.pos
    }

    /// 是否已到缓冲区末尾。
    pub fn is_empty(&self) -> bool {
        self.pos >= self.buf.len()
    }

    fn take(&mut self, n: usize) -> Result<&'a [u8], WireError> {
        let have = self.remaining();
        if n > have {
            return Err(WireError::Truncated {
                at: self.pos,
                need: n,
                have,
            });
        }
        let start = self.pos;
        self.pos += n;
        Ok(&self.buf[start..self.pos])
    }

    /// 读 `u8`。
    pub fn read_u8(&mut self) -> Result<u8, WireError> {
        Ok(self.take(1)?[0])
    }

    /// 读小端 `u16`。
    pub fn read_u16(&mut self) -> Result<u16, WireError> {
        let b = self.take(2)?;
        Ok(u16::from_le_bytes([b[0], b[1]]))
    }

    /// 读小端 `u32`。
    pub fn read_u32(&mut self) -> Result<u32, WireError> {
        let b = self.take(4)?;
        Ok(u32::from_le_bytes([b[0], b[1], b[2], b[3]]))
    }

    /// 读小端 `u64`。
    pub fn read_u64(&mut self) -> Result<u64, WireError> {
        let b = self.take(8)?;
        Ok(u64::from_le_bytes([
            b[0], b[1], b[2], b[3], b[4], b[5], b[6], b[7],
        ]))
    }

    /// 读小端 `i32`。
    pub fn read_i32(&mut self) -> Result<i32, WireError> {
        Ok(self.read_u32()? as i32)
    }

    /// 读小端 `i64`。
    pub fn read_i64(&mut self) -> Result<i64, WireError> {
        Ok(self.read_u64()? as i64)
    }

    /// 读定长 `len` 字节切片；不足报 [`WireError::Truncated`]。
    pub fn read_bytes(&mut self, len: usize) -> Result<&'a [u8], WireError> {
        self.take(len)
    }

    /// 读 `Bytes`（`u32 len` + 原始字节）；声明长度超过剩余报 [`WireError::LengthOverflow`]。
    pub fn read_blob(&mut self) -> Result<&'a [u8], WireError> {
        let at = self.pos;
        let len = self.read_u32()? as u64;
        let available = self.remaining() as u64;
        if len > available {
            return Err(WireError::LengthOverflow {
                at,
                declared: len,
                available,
            });
        }
        self.take(len as usize)
    }

    /// 读 `Text`（`u32 units_len` + UTF-16LE）到 `out`；`out` 先被清空。
    ///
    /// 所有 `u16` 单元（含孤立代理、反向代理对）原样写入，不做 UTF-16 校验/规范化。
    pub fn read_text(&mut self, out: &mut Vec<u16>) -> Result<(), WireError> {
        out.clear();
        let at = self.pos;
        let units = self.read_u32()? as u64;
        // u32 × 2 在 u64 内不会溢出；这里仍用 checked 写法以显式表达「声明字节数」。
        let declared = units.checked_mul(2).ok_or(WireError::LengthOverflow {
            at,
            declared: u64::MAX,
            available: self.remaining() as u64,
        })?;
        let available = self.remaining() as u64;
        if declared > available {
            return Err(WireError::LengthOverflow {
                at,
                declared,
                available,
            });
        }
        let body = self.take(declared as usize)?;
        // 安全前提：declared <= 剩余字节数，units = declared/2 不可能超过输入缓冲规模。
        out.reserve_exact(units as usize);
        for pair in body.chunks_exact(2) {
            out.push(u16::from_le_bytes([pair[0], pair[1]]));
        }
        Ok(())
    }

    /// 读 `Text` 并返回新 `Vec<u16>`。
    pub fn read_text_vec(&mut self) -> Result<Vec<u16>, WireError> {
        let mut units = Vec::new();
        self.read_text(&mut units)?;
        Ok(units)
    }

    /// 从当前位置切出 `len` 字节的嵌套 [`Reader`]（用于先读长度再解子结构）。
    pub fn sub_reader(&mut self, len: usize) -> Result<Reader<'a>, WireError> {
        Ok(Reader::new(self.take(len)?))
    }

    /// 断言缓冲区已恰好读完；有剩余报 [`WireError::TrailingBytes`]。
    pub fn finish(self) -> Result<(), WireError> {
        let extra = self.remaining();
        if extra != 0 {
            return Err(WireError::TrailingBytes {
                at: self.pos,
                extra,
            });
        }
        Ok(())
    }
}

/// 便捷解码：在 `buf[off..]` 读一个 `Text`，返回 `(units, 新偏移)`。
pub fn get_text(buf: &[u8], off: usize) -> Result<(Vec<u16>, usize), WireError> {
    if off > buf.len() {
        return Err(WireError::Truncated {
            at: off,
            need: 0,
            have: 0,
        });
    }
    let mut r = Reader::new(&buf[off..]);
    let units = r.read_text_vec()?;
    Ok((units, off + r.position()))
}
