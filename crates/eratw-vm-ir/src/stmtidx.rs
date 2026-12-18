//! `program.stmt.idx` 侧车（v2）解码与校验。
//!
//! 文件布局（`StmtOffsetSidecar.kt`）：
//! - 头：magic `"ERSTMT01"`(8) | `u32 version`(1 旧 / 2 带 CRC) | `u32 stmtCount` |
//!   `u32 recordBytes`（记录区总字节数）| [`u32 recordCrc32`，仅 v2]；
//!   即 v1 20 字节、v2 24 字节。
//! - 体：`stmtCount × u32 offset`（**相对记录区起点**，首项恒 0、严格递增、末项 < recordBytes）。
//!
//! 信任规则（契约 F2 / 侧车 KDoc）：v2 且 `recordBytes == 实际记录区长度` 且
//! `crc32(记录区) == recordCrc32` 且表自身结构合法 ⇒ 可信；否则（含 v1、截断、CRC 不符）
//! 装载层回落**顺序扫描**（不把不可信偏移表当硬错误）。

pub const MAGIC: &[u8; 8] = b"ERSTMT01";
pub const HEADER_BYTES_LEGACY: usize = 20;
pub const HEADER_BYTES: usize = 24;
pub const FILE_NAME: &str = "program.stmt.idx";

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct StmtIdx {
    pub version: u32,
    pub record_bytes: u32,
    pub record_crc32: Option<u32>,
    offsets: Vec<u32>,
}

impl StmtIdx {
    /// 仅结构解码（不依赖 erbc 记录区）。任何结构非法都返回 `Err`。
    pub fn parse(bytes: &[u8]) -> Result<Self, String> {
        if bytes.len() < HEADER_BYTES_LEGACY {
            return Err(format!(
                "侧车过短：{} 字节（至少 {HEADER_BYTES_LEGACY}）",
                bytes.len()
            ));
        }
        if &bytes[..8] != MAGIC {
            return Err("侧车魔数不是 ERSTMT01".to_string());
        }
        let version = le_u32(bytes, 8);
        if version != 1 && version != 2 {
            return Err(format!("侧车版本 {version} 不是 1/2"));
        }
        let count = le_u32(bytes, 12) as usize;
        let record_bytes = le_u32(bytes, 16);
        let header = if version == 2 { HEADER_BYTES } else { HEADER_BYTES_LEGACY };
        let record_crc32 = if version == 2 { Some(le_u32(bytes, 20)) } else { None };
        let want = header
            .checked_add(count.checked_mul(4).ok_or("stmtCount×4 溢出")?)
            .ok_or("侧车长度溢出")?;
        if bytes.len() != want {
            return Err(format!(
                "侧车长度 {} ≠ 头({header}) + stmtCount({count})×4 = {want}",
                bytes.len()
            ));
        }
        let mut offsets = Vec::with_capacity(count);
        let mut prev: u32 = 0;
        for i in 0..count {
            let off = le_u32(bytes, header + i * 4);
            if i == 0 && off != 0 {
                return Err(format!("首条语句偏移 {off} ≠ 0"));
            }
            if i > 0 && off <= prev {
                return Err(format!("第 {i} 条语句偏移 {off} 未严格递增（前一项 {prev}）"));
            }
            if off >= record_bytes {
                return Err(format!(
                    "第 {i} 条语句偏移 {off} 越出记录区长度 {record_bytes}"
                ));
            }
            offsets.push(off);
            prev = off;
        }
        if count == 0 && record_bytes != 0 {
            return Err(format!("stmtCount=0 但 recordBytes={record_bytes}"));
        }
        Ok(StmtIdx { version, record_bytes, record_crc32, offsets })
    }

    /// 以实际记录区内容验证偏移表可信度（v2 完整校验）。
    pub fn verify_against(&self, record_region: &[u8]) -> Result<(), String> {
        if self.version != 2 {
            return Err(format!("侧车版本 {}（v1 无 CRC，按不可信回落）", self.version));
        }
        if self.record_bytes as usize != record_region.len() {
            return Err(format!(
                "侧车 recordBytes={} ≠ 实际记录区长度 {}",
                self.record_bytes,
                record_region.len()
            ));
        }
        let crc = crc32(record_region);
        if Some(crc) != self.record_crc32 {
            return Err(format!(
                "记录区 CRC32 不符：侧车 {:#010x}，实际 {crc:#010x}",
                self.record_crc32.unwrap_or(0)
            ));
        }
        Ok(())
    }

    /// 顺序扫描回退构造（`offsets` 由逐条重编码/扫描得到）。
    pub fn from_scanned_offsets(record_bytes: u32, offsets: Vec<u32>) -> Self {
        if offsets.is_empty() {
            return StmtIdx { version: 2, record_bytes, record_crc32: None, offsets };
        }
        StmtIdx { version: 2, record_bytes, record_crc32: None, offsets }
    }

    pub fn len(&self) -> u32 {
        self.offsets.len() as u32
    }

    pub fn is_empty(&self) -> bool {
        self.offsets.is_empty()
    }

    pub fn offsets(&self) -> &[u32] {
        &self.offsets
    }

    #[inline]
    pub fn offset_of(&self, stmt: u32) -> Option<u32> {
        self.offsets.get(stmt as usize).copied()
    }

    /// 记录区 `[start, end)` 相对区间；末条到 `record_bytes`。
    pub fn record_span(&self, stmt: u32) -> Option<(u32, u32)> {
        let start = self.offset_of(stmt)?;
        let end = self
            .offsets
            .get(stmt as usize + 1)
            .copied()
            .unwrap_or(self.record_bytes);
        (end >= start).then_some((start, end))
    }
}

fn le_u32(b: &[u8], at: usize) -> u32 {
    u32::from_le_bytes([b[at], b[at + 1], b[at + 2], b[at + 3]])
}

/// CRC-32/ISO-HDLC（反射多项式 0xEDB88320，初值/末异或 0xFFFFFFFF）——与 Java `CRC32` / zlib 同口径。
pub fn crc32(data: &[u8]) -> u32 {
    let mut crc: u32 = 0xFFFF_FFFF;
    for &b in data {
        crc ^= b as u32;
        for _ in 0..8 {
            let mask = (crc & 1).wrapping_neg();
            crc = (crc >> 1) ^ (0xEDB8_8320 & mask);
        }
    }
    !crc
}
