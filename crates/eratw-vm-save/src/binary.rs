//! Binary payload scanner and canonical encoder.
//!
//! The model retains each accepted record's encoded value bytes. Validation is
//! nevertheless complete: every tag, length, RLE index and terminator is walked
//! so malformed input cannot be accepted merely because the bytes were copied.

use crate::error::{ErrorKind, SaveError};
use crate::model::*;
use crate::string::SaveString;

pub(crate) const TAG_SEPARATOR: u8 = 0xFD;
pub(crate) const TAG_EOC: u8 = 0xFE;
pub(crate) const TAG_EOF: u8 = 0xFF;
const TAG_INT: u8 = 0;
const TAG_INT1D: u8 = 1;
const TAG_INT2D: u8 = 2;
const TAG_INT3D: u8 = 3;
const TAG_FLOAT: u8 = 4;
const TAG_FLOAT1D: u8 = 5;
const TAG_FLOAT2D: u8 = 6;
const TAG_FLOAT3D: u8 = 7;
const TAG_STR: u8 = 16;
const TAG_STR1D: u8 = 17;
const TAG_STR2D: u8 = 18;
const TAG_STR3D: u8 = 19;
const TAG_MAP: u8 = 32;
const TAG_XML: u8 = 33;
const TAG_DT: u8 = 34;

struct BodyReader<'a> {
    bytes: &'a [u8],
    pos: usize,
    limits: Limits,
    allocated: u64,
}

impl<'a> BodyReader<'a> {
    fn new(bytes: &'a [u8], limits: Limits) -> Self {
        Self {
            bytes,
            pos: 0,
            limits,
            allocated: 0,
        }
    }

    fn err(&self, kind: ErrorKind, message: impl Into<String>) -> SaveError {
        SaveError::new(kind, self.pos, message)
    }

    fn err_at(&self, kind: ErrorKind, offset: usize, message: impl Into<String>) -> SaveError {
        SaveError::new(kind, offset, message)
    }

    fn has_more(&self) -> bool {
        self.pos < self.bytes.len()
    }

    fn need(&self, n: usize) -> Result<(), SaveError> {
        if self
            .pos
            .checked_add(n)
            .map_or(true, |end| end > self.bytes.len())
        {
            return Err(self.err(
                ErrorKind::Truncated,
                format!("need {n} bytes at payload offset {}", self.pos),
            ));
        }
        Ok(())
    }

    fn u8(&mut self) -> Result<u8, SaveError> {
        self.need(1)?;
        let value = self.bytes[self.pos];
        self.pos += 1;
        Ok(value)
    }

    fn i16(&mut self) -> Result<i16, SaveError> {
        self.need(2)?;
        let v = i16::from_le_bytes([self.bytes[self.pos], self.bytes[self.pos + 1]]);
        self.pos += 2;
        Ok(v)
    }

    fn i32(&mut self) -> Result<i32, SaveError> {
        self.need(4)?;
        let mut raw = [0u8; 4];
        raw.copy_from_slice(&self.bytes[self.pos..self.pos + 4]);
        self.pos += 4;
        Ok(i32::from_le_bytes(raw))
    }

    fn i64(&mut self) -> Result<i64, SaveError> {
        self.need(8)?;
        let mut raw = [0u8; 8];
        raw.copy_from_slice(&self.bytes[self.pos..self.pos + 8]);
        self.pos += 8;
        Ok(i64::from_le_bytes(raw))
    }

    fn skip(&mut self, n: usize) -> Result<(), SaveError> {
        self.need(n)?;
        self.pos += n;
        Ok(())
    }

    fn read_varint_after(&mut self, first: u8, first_offset: usize) -> Result<i64, SaveError> {
        match first {
            0..=207 => Ok(i64::from(first)),
            208 => Ok(i64::from(self.i16()?)),
            209 => Ok(i64::from(self.i32()?)),
            210 => self.i64(),
            _ => Err(self.err_at(
                ErrorKind::InvalidVarint,
                first_offset,
                format!("illegal variable-integer tag {first:#04x}"),
            )),
        }
    }

    fn read_varint(&mut self) -> Result<i64, SaveError> {
        let offset = self.pos;
        let first = self.u8()?;
        self.read_varint_after(first, offset)
    }

    fn read_length(&mut self) -> Result<usize, SaveError> {
        let offset = self.pos;
        let n = self.i32()?;
        if n < 0 || n as usize > self.limits.max_array_elements {
            return Err(self.err_at(
                ErrorKind::LimitExceeded,
                offset,
                format!(
                    "array length {n} outside 0..={}",
                    self.limits.max_array_elements
                ),
            ));
        }
        Ok(n as usize)
    }

    fn read_s7(&mut self, canonical: bool) -> Result<usize, SaveError> {
        let start = self.pos;
        let mut value: u64 = 0;
        let mut shift = 0u32;
        let mut count = 0usize;
        loop {
            let byte = self.u8()?;
            count += 1;
            value |= u64::from(byte & 0x7F) << shift;
            if byte & 0x80 == 0 {
                if canonical && count > 1 && byte == 0 {
                    return Err(self.err_at(
                        ErrorKind::NonCanonical,
                        start,
                        "overlong 7-bit length prefix",
                    ));
                }
                break;
            }
            shift += 7;
            if shift > 28 {
                return Err(self.err_at(
                    ErrorKind::InvalidString,
                    start,
                    "7-bit length prefix longer than five bytes",
                ));
            }
        }
        if value > usize::MAX as u64 {
            return Err(self.err_at(
                ErrorKind::InvalidString,
                start,
                "string byte length is not addressable",
            ));
        }
        Ok(value as usize)
    }

    fn skip_string(&mut self) -> Result<(), SaveError> {
        let start = self.pos;
        let byte_len = self.read_s7(false)?;
        if byte_len & 1 != 0 {
            return Err(self.err_at(
                ErrorKind::InvalidString,
                start,
                format!("UTF-16 byte length {byte_len} is odd"),
            ));
        }
        if self
            .pos
            .checked_add(byte_len)
            .map_or(true, |end| end > self.bytes.len())
        {
            return Err(self.err_at(
                ErrorKind::Truncated,
                self.pos,
                format!("string of {byte_len} bytes exceeds payload"),
            ));
        }
        self.pos += byte_len;
        Ok(())
    }

    fn read_string(&mut self) -> Result<SaveString, SaveError> {
        let start = self.pos;
        let byte_len = self.read_s7(true)?;
        if byte_len & 1 != 0 {
            return Err(self.err_at(
                ErrorKind::InvalidString,
                start,
                format!("UTF-16 byte length {byte_len} is odd"),
            ));
        }
        if self
            .pos
            .checked_add(byte_len)
            .map_or(true, |end| end > self.bytes.len())
        {
            return Err(self.err_at(
                ErrorKind::Truncated,
                self.pos,
                format!("string of {byte_len} bytes exceeds payload"),
            ));
        }
        let mut units = Vec::with_capacity(byte_len / 2);
        for pair in self.bytes[self.pos..self.pos + byte_len].chunks_exact(2) {
            units.push(u16::from_le_bytes([pair[0], pair[1]]));
        }
        self.pos += byte_len;
        Ok(SaveString { units })
    }

    fn claim(
        &mut self,
        offset: usize,
        what: &str,
        elements: usize,
        width: u64,
    ) -> Result<(), SaveError> {
        let bytes = (elements as u64).checked_mul(width).ok_or_else(|| {
            self.err_at(
                ErrorKind::LimitExceeded,
                offset,
                format!("{what} allocation overflows"),
            )
        })?;
        if bytes > self.limits.max_entry_bytes {
            return Err(self.err_at(
                ErrorKind::LimitExceeded,
                offset,
                format!(
                    "{what} allocation {bytes} exceeds single-entry limit {}",
                    self.limits.max_entry_bytes
                ),
            ));
        }
        let total = self.allocated.checked_add(bytes).ok_or_else(|| {
            self.err_at(
                ErrorKind::LimitExceeded,
                offset,
                format!("{what} total allocation overflows"),
            )
        })?;
        if total > self.limits.max_total_bytes {
            return Err(self.err_at(
                ErrorKind::LimitExceeded,
                offset,
                format!(
                    "{what} exceeds total allocation limit {}",
                    self.limits.max_total_bytes
                ),
            ));
        }
        self.allocated = total;
        Ok(())
    }

    fn dims_product(
        &mut self,
        offset: usize,
        what: &str,
        dims: &[usize],
        width: u64,
    ) -> Result<usize, SaveError> {
        let mut total: usize = 1;
        for &dim in dims {
            total = total.checked_mul(dim).ok_or_else(|| {
                self.err_at(
                    ErrorKind::LimitExceeded,
                    offset,
                    format!("{what} dimensions overflow"),
                )
            })?;
            if total > self.limits.max_array_elements {
                return Err(self.err_at(
                    ErrorKind::LimitExceeded,
                    offset,
                    format!(
                        "{what} has more than {} elements",
                        self.limits.max_array_elements
                    ),
                ));
            }
        }
        self.claim(offset, what, total, width)?;
        Ok(total)
    }

    fn jump(
        &self,
        offset: usize,
        base: i64,
        delta: i64,
        limit: usize,
        allow_end: bool,
    ) -> Result<i64, SaveError> {
        let value = base.checked_add(delta).ok_or_else(|| {
            self.err_at(
                ErrorKind::LimitExceeded,
                offset,
                "array RLE index overflows",
            )
        })?;
        let max = if allow_end {
            limit as i64
        } else {
            limit as i64 - 1
        };
        if value < 0 || value > max {
            return Err(self.err_at(
                ErrorKind::LimitExceeded,
                offset,
                format!("array RLE index {value} outside 0..={max}"),
            ));
        }
        Ok(value)
    }

    fn validate_int_array(&mut self, dimensions: usize) -> Result<(), SaveError> {
        let start = self.pos;
        let mut dims = Vec::with_capacity(dimensions);
        for _ in 0..dimensions {
            dims.push(self.read_length()?);
        }
        let what = match dimensions {
            1 => "Int1D",
            2 => "Int2D",
            _ => "Int3D",
        };
        self.dims_product(start, what, &dims, 8)?;
        match dimensions {
            1 => self.scan_int_1d(dims[0]),
            2 => self.scan_int_2d(dims[0], dims[1]),
            _ => self.scan_int_3d(dims[0], dims[1], dims[2]),
        }
    }

    fn scan_int_1d(&mut self, d0: usize) -> Result<(), SaveError> {
        let mut i: i64 = 0;
        loop {
            let offset = self.pos;
            let tag = self.u8()?;
            match tag {
                TAG_EOF => return Ok(()),
                0xF0 => {
                    let delta = self.read_varint()?;
                    i = self.jump(offset, i, delta, d0, false)?;
                }
                _ => {
                    self.read_varint_after(tag, offset)?;
                    if i < 0 || i as usize >= d0 {
                        return Err(self.err_at(
                            ErrorKind::LimitExceeded,
                            offset,
                            "Int1D element exceeds declared length",
                        ));
                    }
                    i += 1;
                }
            }
        }
    }

    fn scan_int_2d(&mut self, d0: usize, d1: usize) -> Result<(), SaveError> {
        let (mut i, mut j): (i64, i64) = (0, 0);
        loop {
            let offset = self.pos;
            let tag = self.u8()?;
            match tag {
                TAG_EOF => return Ok(()),
                0xF1 => {
                    let delta = self.read_varint()?;
                    i = self.jump(offset, i, delta, d0, false)?;
                    j = 0;
                }
                0xE0 => {
                    i = self.jump(offset, i, 1, d0, true)?;
                    j = 0;
                }
                0xF0 => {
                    let delta = self.read_varint()?;
                    j = self.jump(offset, j, delta, d1, false)?;
                }
                _ => {
                    self.read_varint_after(tag, offset)?;
                    if i < 0 || i as usize >= d0 || j < 0 || j as usize >= d1 {
                        return Err(self.err_at(
                            ErrorKind::LimitExceeded,
                            offset,
                            "Int2D element is out of bounds",
                        ));
                    }
                    j += 1;
                }
            }
        }
    }

    fn scan_int_3d(&mut self, d0: usize, d1: usize, d2: usize) -> Result<(), SaveError> {
        let (mut i, mut j, mut k): (i64, i64, i64) = (0, 0, 0);
        loop {
            let offset = self.pos;
            let tag = self.u8()?;
            match tag {
                TAG_EOF => return Ok(()),
                0xF2 => {
                    let delta = self.read_varint()?;
                    i = self.jump(offset, i, delta, d0, false)?;
                    j = 0;
                    k = 0;
                }
                0xE1 => {
                    i = self.jump(offset, i, 1, d0, true)?;
                    j = 0;
                    k = 0;
                }
                0xF1 => {
                    let delta = self.read_varint()?;
                    j = self.jump(offset, j, delta, d1, false)?;
                    k = 0;
                }
                0xE0 => {
                    j = self.jump(offset, j, 1, d1, true)?;
                    k = 0;
                }
                0xF0 => {
                    let delta = self.read_varint()?;
                    k = self.jump(offset, k, delta, d2, false)?;
                }
                _ => {
                    self.read_varint_after(tag, offset)?;
                    if i < 0
                        || i as usize >= d0
                        || j < 0
                        || j as usize >= d1
                        || k < 0
                        || k as usize >= d2
                    {
                        return Err(self.err_at(
                            ErrorKind::LimitExceeded,
                            offset,
                            "Int3D element is out of bounds",
                        ));
                    }
                    k += 1;
                }
            }
        }
    }

    fn validate_str_array(&mut self, dimensions: usize) -> Result<(), SaveError> {
        let start = self.pos;
        let mut dims = Vec::with_capacity(dimensions);
        for _ in 0..dimensions {
            dims.push(self.read_length()?);
        }
        let what = match dimensions {
            1 => "Str1D",
            2 => "Str2D",
            _ => "Str3D",
        };
        self.dims_product(start, what, &dims, 8)?;
        match dimensions {
            1 => self.scan_str_1d(dims[0]),
            2 => self.scan_str_2d(dims[0], dims[1]),
            _ => self.scan_str_3d(dims[0], dims[1], dims[2]),
        }
    }

    fn scan_str_1d(&mut self, d0: usize) -> Result<(), SaveError> {
        let mut i: i64 = 0;
        loop {
            let offset = self.pos;
            let tag = self.u8()?;
            match tag {
                TAG_EOF => return Ok(()),
                0xF0 => {
                    let delta = self.read_varint()?;
                    i = self.jump(offset, i, delta, d0, false)?;
                }
                0xD8 => {
                    if i < 0 || i as usize >= d0 {
                        return Err(self.err_at(
                            ErrorKind::LimitExceeded,
                            offset,
                            "Str1D element exceeds declared length",
                        ));
                    }
                    self.skip_string()?;
                    i += 1;
                }
                _ => {
                    return Err(self.err_at(
                        ErrorKind::InvalidTag,
                        offset,
                        format!("illegal Str1D tag {tag:#04x}"),
                    ));
                }
            }
        }
    }

    fn scan_str_2d(&mut self, d0: usize, d1: usize) -> Result<(), SaveError> {
        let (mut i, mut j): (i64, i64) = (0, 0);
        loop {
            let offset = self.pos;
            let tag = self.u8()?;
            match tag {
                TAG_EOF => return Ok(()),
                0xF1 => {
                    let delta = self.read_varint()?;
                    i = self.jump(offset, i, delta, d0, false)?;
                    j = 0;
                }
                0xE0 => {
                    i = self.jump(offset, i, 1, d0, true)?;
                    j = 0;
                }
                0xF0 => {
                    let delta = self.read_varint()?;
                    j = self.jump(offset, j, delta, d1, false)?;
                }
                0xD8 => {
                    if i < 0 || i as usize >= d0 || j < 0 || j as usize >= d1 {
                        return Err(self.err_at(
                            ErrorKind::LimitExceeded,
                            offset,
                            "Str2D element is out of bounds",
                        ));
                    }
                    self.skip_string()?;
                    j += 1;
                }
                _ => {
                    return Err(self.err_at(
                        ErrorKind::InvalidTag,
                        offset,
                        format!("illegal Str2D tag {tag:#04x}"),
                    ))
                }
            }
        }
    }

    fn scan_str_3d(&mut self, d0: usize, d1: usize, d2: usize) -> Result<(), SaveError> {
        let (mut i, mut j, mut k): (i64, i64, i64) = (0, 0, 0);
        loop {
            let offset = self.pos;
            let tag = self.u8()?;
            match tag {
                TAG_EOF => return Ok(()),
                0xF2 => {
                    let delta = self.read_varint()?;
                    i = self.jump(offset, i, delta, d0, false)?;
                    j = 0;
                    k = 0;
                }
                0xE1 => {
                    i = self.jump(offset, i, 1, d0, true)?;
                    j = 0;
                    k = 0;
                }
                0xF1 => {
                    let delta = self.read_varint()?;
                    j = self.jump(offset, j, delta, d1, false)?;
                    k = 0;
                }
                0xE0 => {
                    j = self.jump(offset, j, 1, d1, true)?;
                    k = 0;
                }
                0xF0 => {
                    let delta = self.read_varint()?;
                    k = self.jump(offset, k, delta, d2, false)?;
                }
                0xD8 => {
                    if i < 0
                        || i as usize >= d0
                        || j < 0
                        || j as usize >= d1
                        || k < 0
                        || k as usize >= d2
                    {
                        return Err(self.err_at(
                            ErrorKind::LimitExceeded,
                            offset,
                            "Str3D element is out of bounds",
                        ));
                    }
                    self.skip_string()?;
                    k += 1;
                }
                _ => {
                    return Err(self.err_at(
                        ErrorKind::InvalidTag,
                        offset,
                        format!("illegal Str3D tag {tag:#04x}"),
                    ))
                }
            }
        }
    }

    fn validate_float_array(&mut self, dimensions: usize) -> Result<(), SaveError> {
        let start = self.pos;
        let mut dims = Vec::with_capacity(dimensions);
        for _ in 0..dimensions {
            dims.push(self.read_length()?);
        }
        let what = match dimensions {
            1 => "Float1D",
            2 => "Float2D",
            _ => "Float3D",
        };
        let total = self.dims_product(start, what, &dims, 8)?;
        let bytes = total.checked_mul(8).ok_or_else(|| {
            self.err_at(
                ErrorKind::LimitExceeded,
                start,
                "float array bytes overflow",
            )
        })?;
        self.skip(bytes)
    }

    fn validate_map(&mut self) -> Result<(), SaveError> {
        let offset = self.pos;
        let count = self.read_length()?;
        self.claim(offset, "Map", count, 8)?;
        for _ in 0..count {
            self.skip_string()?;
            self.skip_string()?;
        }
        Ok(())
    }

    fn validate_value(&mut self, tag: u8) -> Result<(), SaveError> {
        match tag {
            TAG_INT => {
                self.read_varint()?;
            }
            TAG_INT1D | TAG_INT2D | TAG_INT3D => {
                self.validate_int_array((tag - TAG_INT1D + 1) as usize)?
            }
            TAG_FLOAT => self.skip(8)?,
            TAG_FLOAT1D | TAG_FLOAT2D | TAG_FLOAT3D => {
                self.validate_float_array((tag - TAG_FLOAT1D + 1) as usize)?
            }
            TAG_STR => self.skip_string()?,
            TAG_STR1D | TAG_STR2D | TAG_STR3D => {
                self.validate_str_array((tag - TAG_STR1D + 1) as usize)?
            }
            TAG_MAP => self.validate_map()?,
            TAG_XML => self.skip_string()?,
            TAG_DT => {
                self.skip_string()?;
                self.skip_string()?;
            }
            _ => {
                return Err(self.err_at(
                    ErrorKind::InvalidTag,
                    self.pos.saturating_sub(1),
                    format!("unknown record tag {tag:#04x}"),
                ));
            }
        }
        Ok(())
    }

    fn parse_entry(&mut self, tag: u8, tag_offset: usize) -> Result<RawEntry, SaveError> {
        let key = self.read_string()?;
        let value_start = self.pos;
        let _ = tag_offset;
        self.validate_value(tag)?;
        Ok(RawEntry {
            tag,
            key,
            value: self.bytes[value_start..self.pos].to_vec(),
        })
    }

    fn parse_character_block(&mut self) -> Result<CharacterBlock, SaveError> {
        let mut items = Vec::new();
        loop {
            if !self.has_more() {
                return Err(self.err(ErrorKind::Truncated, "character block ends before EOC/EOF"));
            }
            let offset = self.pos;
            let tag = self.u8()?;
            match tag {
                TAG_EOC => {
                    return Ok(CharacterBlock {
                        items,
                        terminator: CharacterTerminator::Eoc,
                    })
                }
                TAG_EOF => {
                    return Ok(CharacterBlock {
                        items,
                        terminator: CharacterTerminator::Eof,
                    })
                }
                TAG_SEPARATOR => items.push(CharacterItem::Separator),
                _ => items.push(CharacterItem::Entry(self.parse_entry(tag, offset)?)),
            }
        }
    }

    fn parse_open_section(&mut self, what: &str) -> Result<Vec<RawEntry>, SaveError> {
        let mut entries = Vec::new();
        loop {
            if !self.has_more() {
                return Err(self.err(ErrorKind::Truncated, format!("{what} ends before EOF")));
            }
            let offset = self.pos;
            let tag = self.u8()?;
            match tag {
                TAG_EOF => return Ok(entries),
                TAG_EOC | TAG_SEPARATOR => {
                    return Err(self.err_at(
                        ErrorKind::InvalidStructure,
                        offset,
                        format!("{what} contains illegal section marker {tag:#04x}"),
                    ))
                }
                _ => entries.push(self.parse_entry(tag, offset)?),
            }
        }
    }

    // ---- state-layer filter path (Kotlin SaveFormat decode/skipValue parity) ----

    /// Skip an RLE array body without indices or allocation checks; only the
    /// token stream is validated. Mirrors Kotlin `SaveFormat.skipArray`.
    fn skip_array(&mut self, strings: bool) -> Result<(), SaveError> {
        loop {
            let offset = self.pos;
            let tag = self.u8()?;
            match tag {
                TAG_EOF => return Ok(()),
                0xF0 | 0xF1 | 0xF2 => {
                    self.read_varint()?;
                }
                0xE0 | 0xE1 => {}
                0xD8 => {
                    if strings {
                        self.skip_string()?;
                    } else {
                        return Err(self.err_at(
                            ErrorKind::InvalidTag,
                            offset,
                            format!("illegal int-array tag {tag:#04x}"),
                        ));
                    }
                }
                _ => {
                    if strings {
                        return Err(self.err_at(
                            ErrorKind::InvalidTag,
                            offset,
                            format!("illegal str-array tag {tag:#04x}"),
                        ));
                    }
                    self.read_varint_after(tag, offset)?;
                }
            }
        }
    }

    /// Skip a float array: dimensions via `read_length`, then overflow and
    /// remaining-bytes checks, then raw 8-byte values. Mirrors Kotlin
    /// `SaveFormat.skipDoubles`.
    fn skip_double_array(&mut self, dimensions: usize) -> Result<(), SaveError> {
        let start = self.pos;
        let mut dims = Vec::with_capacity(dimensions);
        for _ in 0..dimensions {
            dims.push(self.read_length()?);
        }
        let mut total: i64 = 1;
        for &d in &dims {
            let d64 = d as i64;
            if d64 > 0 && total > i64::MAX / d64 {
                return Err(self.err_at(
                    ErrorKind::LimitExceeded,
                    start,
                    "float array dimensions overflow",
                ));
            }
            total *= d64;
        }
        let remaining = (self.bytes.len() - self.pos) as i64;
        if total > remaining / 8 {
            return Err(self.err_at(
                ErrorKind::Truncated,
                self.pos,
                format!("float array of {total} values exceeds payload"),
            ));
        }
        self.pos += (total as usize) * 8;
        Ok(())
    }

    /// Skip a value of an entry rejected by a filter predicate, building no
    /// containers, arrays or maps. Mirrors Kotlin `SaveFormat.skipValue`.
    fn skip_value_filtered(&mut self, tag: u8) -> Result<(), SaveError> {
        match tag {
            TAG_INT => {
                self.read_varint()?;
            }
            TAG_INT1D | TAG_INT2D | TAG_INT3D => {
                let dimensions = (tag - TAG_INT1D + 1) as usize;
                for _ in 0..dimensions {
                    self.read_length()?;
                }
                self.skip_array(false)?;
            }
            TAG_FLOAT => self.skip(8)?,
            TAG_FLOAT1D | TAG_FLOAT2D | TAG_FLOAT3D => {
                self.skip_double_array((tag - TAG_FLOAT1D + 1) as usize)?;
            }
            TAG_STR => self.skip_string()?,
            TAG_STR1D | TAG_STR2D | TAG_STR3D => {
                let dimensions = (tag - TAG_STR1D + 1) as usize;
                for _ in 0..dimensions {
                    self.read_length()?;
                }
                self.skip_array(true)?;
            }
            TAG_MAP => {
                let count = self.read_length()?;
                for _ in 0..count {
                    self.skip_string()?;
                    self.skip_string()?;
                }
            }
            TAG_XML => self.skip_string()?,
            TAG_DT => {
                self.skip_string()?;
                self.skip_string()?;
            }
            _ => {
                return Err(self.err_at(
                    ErrorKind::InvalidTag,
                    self.pos.saturating_sub(1),
                    format!("unknown record tag {tag:#04x}"),
                ))
            }
        }
        Ok(())
    }

    /// Character block read with predicate filtering. Rejected entries are
    /// recorded as raw slices with the phase (SYSTEM before 0xFD, USER after).
    fn parse_character_block_filtered(
        &mut self,
        keep_key: Option<&dyn Fn(&str) -> bool>,
        dropped: &mut Vec<SaveString>,
        capture: bool,
    ) -> Result<(CharacterBlock, Vec<UnclaimedCharaEntry>), SaveError> {
        let mut items = Vec::new();
        let mut slices: Vec<UnclaimedCharaEntry> = Vec::new();
        let mut phase = CharaPhase::System;
        loop {
            if !self.has_more() {
                return Err(self.err(ErrorKind::Truncated, "character block ends before EOC/EOF"));
            }
            let entry_start = self.pos;
            let tag = self.u8()?;
            match tag {
                TAG_EOC => {
                    return Ok((
                        CharacterBlock {
                            items,
                            terminator: CharacterTerminator::Eoc,
                        },
                        slices,
                    ))
                }
                TAG_EOF => {
                    return Ok((
                        CharacterBlock {
                            items,
                            terminator: CharacterTerminator::Eof,
                        },
                        slices,
                    ))
                }
                TAG_SEPARATOR => {
                    items.push(CharacterItem::Separator);
                    phase = CharaPhase::User;
                }
                _ => {
                    let key = self.read_string()?;
                    let rejected = if is_em_tag(tag) {
                        false
                    } else if let Some(keep) = keep_key {
                        !keep(&key.to_string_lossy())
                    } else {
                        false
                    };
                    if rejected {
                        self.skip_value_filtered(tag)?;
                        if capture {
                            let bytes = self.bytes[entry_start..self.pos].to_vec();
                            slices.push(UnclaimedCharaEntry {
                                key: key.clone(),
                                bytes,
                                phase,
                            });
                        }
                        dropped.push(key);
                    } else {
                        let value_start = self.pos;
                        self.validate_value(tag)?;
                        items.push(CharacterItem::Entry(RawEntry {
                            tag,
                            key,
                            value: self.bytes[value_start..self.pos].to_vec(),
                        }));
                    }
                }
            }
        }
    }

    /// Variable table read with predicate filtering. Kept entries are the
    /// ordinary `RawEntry` shape; rejected entries are kept as raw slices.
    /// EM tags are exempt from `keep_key` (Kotlin `variableEntry == false`).
    fn parse_variable_section_filtered(
        &mut self,
        what: &str,
        keep_key: Option<&dyn Fn(&str) -> bool>,
    ) -> Result<(Vec<RawEntry>, Vec<SaveString>, Vec<UnclaimedEntry>), SaveError> {
        let mut entries = Vec::new();
        let mut dropped = Vec::new();
        let mut unclaimed = Vec::new();
        loop {
            if !self.has_more() {
                return Err(self.err(ErrorKind::Truncated, format!("{what} ends before EOF")));
            }
            let entry_start = self.pos;
            let tag = self.u8()?;
            match tag {
                TAG_EOF => return Ok((entries, dropped, unclaimed)),
                TAG_EOC | TAG_SEPARATOR => {
                    return Err(self.err_at(
                        ErrorKind::InvalidStructure,
                        entry_start,
                        format!("{what} contains illegal section marker {tag:#04x}"),
                    ))
                }
                _ => {
                    let key = self.read_string()?;
                    let rejected = if is_em_tag(tag) {
                        false
                    } else if let Some(keep) = keep_key {
                        !keep(&key.to_string_lossy())
                    } else {
                        false
                    };
                    if rejected {
                        self.skip_value_filtered(tag)?;
                        let bytes = self.bytes[entry_start..self.pos].to_vec();
                        dropped.push(key.clone());
                        unclaimed.push(UnclaimedEntry { key, bytes });
                    } else {
                        let value_start = self.pos;
                        self.validate_value(tag)?;
                        entries.push(RawEntry {
                            tag,
                            key,
                            value: self.bytes[value_start..self.pos].to_vec(),
                        });
                    }
                }
            }
        }
    }

    /// EM section read with two predicates: `keep_key` judges non-EM records
    /// (no capture), `em_keep_key` judges Map/Xml/DT containers (captured as
    /// raw slices when rejected).
    fn parse_em_section_filtered(
        &mut self,
        keep_key: Option<&dyn Fn(&str) -> bool>,
        em_keep_key: Option<&dyn Fn(&str) -> bool>,
    ) -> Result<(Vec<RawEntry>, Vec<UnclaimedEntry>), SaveError> {
        let mut entries = Vec::new();
        let mut unclaimed = Vec::new();
        loop {
            if !self.has_more() {
                return Err(self.err(ErrorKind::Truncated, "EM section ends before EOF"));
            }
            let entry_start = self.pos;
            let tag = self.u8()?;
            match tag {
                TAG_EOF => return Ok((entries, unclaimed)),
                TAG_EOC | TAG_SEPARATOR => {
                    return Err(self.err_at(
                        ErrorKind::InvalidStructure,
                        entry_start,
                        format!("EM section contains illegal section marker {tag:#04x}"),
                    ))
                }
                _ => {
                    let key = self.read_string()?;
                    if is_em_tag(tag) {
                        let rejected = match em_keep_key {
                            Some(keep) => !keep(&key.to_string_lossy()),
                            None => false,
                        };
                        if rejected {
                            self.skip_value_filtered(tag)?;
                            let bytes = self.bytes[entry_start..self.pos].to_vec();
                            unclaimed.push(UnclaimedEntry { key, bytes });
                        } else {
                            let value_start = self.pos;
                            self.validate_value(tag)?;
                            entries.push(RawEntry {
                                tag,
                                key,
                                value: self.bytes[value_start..self.pos].to_vec(),
                            });
                        }
                    } else if let Some(keep) = keep_key {
                        if !keep(&key.to_string_lossy()) {
                            self.skip_value_filtered(tag)?;
                        } else {
                            let value_start = self.pos;
                            self.validate_value(tag)?;
                            entries.push(RawEntry {
                                tag,
                                key,
                                value: self.bytes[value_start..self.pos].to_vec(),
                            });
                        }
                    } else {
                        let value_start = self.pos;
                        self.validate_value(tag)?;
                        entries.push(RawEntry {
                            tag,
                            key,
                            value: self.bytes[value_start..self.pos].to_vec(),
                        });
                    }
                }
            }
        }
    }
}

/// Decode a binary payload (header, character blocks, tables, and EM data).
pub(crate) fn parse_payload(payload: &[u8], limits: Limits) -> Result<BinarySave, SaveError> {
    let mut r = BodyReader::new(payload, limits);
    let file_type_offset = r.pos;
    let file_type = r.u8()?;
    let unique_code = r.i64()?;
    let script_version = r.i64()?;
    let description = r.read_string()?;

    let body = match file_type {
        0 => {
            let count = r.i64()?;
            if count < 0 || count as u64 > limits.max_characters {
                return Err(r.err_at(
                    ErrorKind::LimitExceeded,
                    r.pos - 8,
                    format!(
                        "character count {count} outside 0..={}",
                        limits.max_characters
                    ),
                ));
            }
            let mut characters = Vec::with_capacity(count as usize);
            for _ in 0..count {
                characters.push(r.parse_character_block()?);
            }
            let variables = r.parse_open_section("variable section")?;
            let em_data = r.parse_open_section("EM section")?;
            let trailing = r.bytes[r.pos..].to_vec();
            r.pos = r.bytes.len();
            BinaryBody::Normal {
                characters,
                variables,
                em_data,
                trailing,
            }
        }
        1 => {
            let variables = r.parse_open_section("variable section")?;
            let em_data = r.parse_open_section("EM section")?;
            let trailing = r.bytes[r.pos..].to_vec();
            r.pos = r.bytes.len();
            BinaryBody::Global {
                variables,
                em_data,
                trailing,
            }
        }
        2 => {
            let variables = r.parse_open_section("variable section")?;
            let trailing = r.bytes[r.pos..].to_vec();
            r.pos = r.bytes.len();
            BinaryBody::Var {
                variables,
                trailing,
            }
        }
        3 => {
            let count = r.i64()?;
            if count < 0 || count as u64 > limits.max_characters {
                return Err(r.err_at(
                    ErrorKind::LimitExceeded,
                    r.pos - 8,
                    format!(
                        "character count {count} outside 0..={}",
                        limits.max_characters
                    ),
                ));
            }
            let mut characters = Vec::with_capacity(count as usize);
            for _ in 0..count {
                characters.push(r.parse_character_block()?);
            }
            let eof_offset = r.pos;
            let terminator = r.u8()?;
            if terminator != TAG_EOF {
                return Err(r.err_at(
                    ErrorKind::InvalidStructure,
                    eof_offset,
                    format!("CHARVAR payload must end with EOF, found {terminator:#04x}"),
                ));
            }
            let trailing = r.bytes[r.pos..].to_vec();
            r.pos = r.bytes.len();
            BinaryBody::CharVar {
                characters,
                trailing,
            }
        }
        _ => {
            return Err(r.err_at(
                ErrorKind::InvalidStructure,
                file_type_offset,
                format!("unsupported save file type {file_type}"),
            ))
        }
    };
    debug_assert_eq!(r.pos, payload.len());

    Ok(BinarySave {
        compressed: false,
        checksum_table: Vec::new(),
        unique_code,
        script_version,
        description,
        body,
    })
}

fn is_em_tag(tag: u8) -> bool {
    matches!(tag, TAG_MAP | TAG_XML | TAG_DT)
}

/// Decode a binary payload with the state-layer filter predicates.
///
/// Mirrors Kotlin `SaveFormat.decode(bytes, keepKey, emKeepKey)` for filtering
/// and capture semantics:
/// - ordinary records rejected by `keep_key` are skipped via `skipValue`
///   (no containers/arrays built, no allocation claims) and, for top-level
///   variables, captured as raw slices in read order;
/// - character blocks are captured only for `NORMAL` with `keep_key` present;
///   `CHARVAR` still applies `keep_key` (keys recorded as dropped) but never
///   captures; every captured block is bucketed by its single integer scalar
///   `NO` (missing/duplicate/non-integer `NO` drops the block's slices; two
///   blocks sharing a `NO` drop every bucket with that `NO`);
/// - EM tags (`Map`/`Xml`/`DT`) ignore `keep_key` in every section, and only
///   the EM section applies `em_keep_key`, capturing rejected containers;
/// - trailing bytes after the sections are not consumed as data and are not
///   emitted by [`encode_filtered_payload`] (Kotlin parity).
pub(crate) fn parse_payload_filtered(
    payload: &[u8],
    limits: Limits,
    keep_key: Option<&dyn Fn(&str) -> bool>,
    em_keep_key: Option<&dyn Fn(&str) -> bool>,
) -> Result<FilteredSave, SaveError> {
    let mut r = BodyReader::new(payload, limits);
    let file_type_offset = r.pos;
    let file_type = r.u8()?;
    let unique_code = r.i64()?;
    let script_version = r.i64()?;
    let description = r.read_string()?;

    let capture = keep_key.is_some();
    let mut dropped_variables: Vec<SaveString> = Vec::new();
    let mut dropped_character_variables: Vec<SaveString> = Vec::new();
    let mut unclaimed_variables: Vec<UnclaimedEntry> = Vec::new();
    let mut unclaimed_em_data: Vec<UnclaimedEntry> = Vec::new();
    let mut unclaimed_character_variables: Vec<CharaBucket> = Vec::new();
    let mut unclaimed_character_dropped_keys: Vec<SaveString> = Vec::new();

    let body = match file_type {
        0 | 1 | 2 | 3 => {
            // Character section (NORMAL / CHARVAR only).
            let (characters, captured) = if file_type == 0 || file_type == 3 {
                let count = r.i64()?;
                if count < 0 || count as u64 > limits.max_characters {
                    return Err(r.err_at(
                        ErrorKind::LimitExceeded,
                        r.pos - 8,
                        format!(
                            "character count {count} outside 0..={}",
                            limits.max_characters
                        ),
                    ));
                }
                let chara_capture = file_type == 0 && capture;
                let mut characters = Vec::with_capacity(count as usize);
                let mut captured: Vec<(Option<i64>, Vec<UnclaimedCharaEntry>)> = Vec::new();
                for _ in 0..count {
                    let (block, slices) = r.parse_character_block_filtered(
                        keep_key,
                        &mut dropped_character_variables,
                        chara_capture,
                    )?;
                    if chara_capture && !slices.is_empty() {
                        let no = chara_no_of_block(&block);
                        captured.push((no, slices));
                    }
                    characters.push(block);
                }
                if chara_capture {
                    bucket_by_no(
                        captured,
                        &mut unclaimed_character_dropped_keys,
                        &mut unclaimed_character_variables,
                    );
                }
                (characters, true)
            } else {
                (Vec::new(), false)
            };
            let _ = captured;

            // Variable section (all except CHARVAR).
            let mut variables = Vec::new();
            if file_type != 3 {
                let (vars, dropped, unclaimed) =
                    r.parse_variable_section_filtered("variable section", keep_key)?;
                variables = vars;
                dropped_variables.extend(dropped);
                unclaimed_variables.extend(unclaimed);
            }

            // EM section (NORMAL / GLOBAL only, when bytes remain).
            let mut em_data = Vec::new();
            if (file_type == 0 || file_type == 1) && r.has_more() {
                let (em, unclaimed) = r.parse_em_section_filtered(keep_key, em_keep_key)?;
                em_data = em;
                unclaimed_em_data.extend(unclaimed);
            }

            let trailing = r.bytes[r.pos..].to_vec();
            match file_type {
                0 => BinaryBody::Normal {
                    characters,
                    variables,
                    em_data,
                    trailing,
                },
                1 => BinaryBody::Global {
                    variables,
                    em_data,
                    trailing,
                },
                2 => BinaryBody::Var {
                    variables,
                    trailing,
                },
                _ => BinaryBody::CharVar {
                    characters,
                    trailing,
                },
            }
        }
        _ => {
            return Err(r.err_at(
                ErrorKind::InvalidStructure,
                file_type_offset,
                format!("unsupported save file type {file_type}"),
            ))
        }
    };

    Ok(FilteredSave {
        save: BinarySave {
            compressed: false,
            checksum_table: Vec::new(),
            unique_code,
            script_version,
            description,
            body,
        },
        dropped_variables,
        dropped_character_variables,
        unclaimed_variables,
        unclaimed_character_variables,
        unclaimed_character_dropped_keys,
        unclaimed_em_data,
    })
}

/// Mirrors Kotlin `SaveFormat.charaNoOf`: exactly one `NO` entry in the block,
/// and it must be an integer scalar.
fn chara_no_of_block(block: &CharacterBlock) -> Option<i64> {
    let no_key = SaveString::from_str("NO");
    let mut found: Option<&RawEntry> = None;
    for item in &block.items {
        if let CharacterItem::Entry(entry) = item {
            if entry.key == no_key {
                if found.is_some() {
                    return None;
                }
                found = Some(entry);
            }
        }
    }
    let entry = found?;
    if entry.tag != TAG_INT {
        return None;
    }
    decode_varint_scalar(&entry.value)
}

fn decode_varint_scalar(value: &[u8]) -> Option<i64> {
    let first = *value.first()?;
    match first {
        0..=207 => Some(i64::from(first)),
        208 => {
            if value.len() < 3 {
                return None;
            }
            Some(i64::from(i16::from_le_bytes([value[1], value[2]])))
        }
        209 => {
            if value.len() < 5 {
                return None;
            }
            Some(i64::from(i32::from_le_bytes([
                value[1], value[2], value[3], value[4],
            ])))
        }
        210 => {
            if value.len() < 9 {
                return None;
            }
            let mut raw = [0u8; 8];
            raw.copy_from_slice(&value[1..9]);
            Some(i64::from_le_bytes(raw))
        }
        _ => None,
    }
}

/// Mirrors Kotlin `SaveUnclaimedPassthrough.bucketByNo`.
fn bucket_by_no(
    blocks: Vec<(Option<i64>, Vec<UnclaimedCharaEntry>)>,
    rejected: &mut Vec<SaveString>,
    out: &mut Vec<CharaBucket>,
) {
    let mut grouped: Vec<(i64, Vec<UnclaimedCharaEntry>)> = Vec::new();
    let mut block_counts: Vec<(i64, usize)> = Vec::new();
    for (no, entries) in blocks {
        match no {
            None => {
                for entry in entries {
                    rejected.push(entry.key);
                }
            }
            Some(no) => {
                if let Some(group) = grouped.iter_mut().find(|(n, _)| *n == no) {
                    group.1.extend(entries);
                } else {
                    grouped.push((no, entries));
                }
                if let Some(count) = block_counts.iter_mut().find(|(n, _)| *n == no) {
                    count.1 += 1;
                } else {
                    block_counts.push((no, 1));
                }
            }
        }
    }
    for (no, entries) in grouped {
        let count = block_counts
            .iter()
            .find(|(n, _)| *n == no)
            .map(|(_, c)| *c)
            .unwrap_or(0);
        if count > 1 {
            for entry in entries {
                rejected.push(entry.key);
            }
        } else {
            out.push(CharaBucket { no, entries });
        }
    }
}

fn write_chara_block_filtered(
    out: &mut Vec<u8>,
    block: &CharacterBlock,
    buckets: &[CharaBucket],
) {
    let bucket: &[UnclaimedCharaEntry] = if buckets.is_empty() {
        &[]
    } else {
        chara_no_of_block(block)
            .and_then(|no| buckets.iter().find(|bucket| bucket.no == no))
            .map(|bucket| bucket.entries.as_slice())
            .unwrap_or(&[])
    };
    let mut system_written = false;
    let mut has_separator = false;
    for item in &block.items {
        let is_separator = matches!(item, CharacterItem::Separator);
        if !system_written && is_separator {
            for entry in bucket.iter().filter(|e| e.phase == CharaPhase::System) {
                out.extend_from_slice(&entry.bytes);
            }
            system_written = true;
        }
        if is_separator {
            has_separator = true;
            out.push(TAG_SEPARATOR);
        } else if let CharacterItem::Entry(entry) = item {
            put_entry(out, entry);
        }
    }
    if !system_written {
        for entry in bucket.iter().filter(|e| e.phase == CharaPhase::System) {
            out.extend_from_slice(&entry.bytes);
        }
    }
    let has_user = bucket.iter().any(|e| e.phase == CharaPhase::User);
    if !has_user {
        return;
    }
    if !has_separator {
        out.push(TAG_SEPARATOR);
    }
    for entry in bucket.iter().filter(|e| e.phase == CharaPhase::User) {
        out.extend_from_slice(&entry.bytes);
    }
}

/// Encode the binary payload from a filtered save.
///
/// Mirrors Kotlin `SaveFormat.encodePayload` / `writePayload`:
/// - the idempotent source-file shortcut is not emulated — every record is
///   re-encoded from the kept entries and the raw slices in the order fixed by
///   Kotlin (`SaveData.variables` order, then `unclaimedVariables`; character
///   block, then matching-`NO` slices by phase; EM entries, then
///   `unclaimedEmData`);
/// - the character count is `characters.len()`; CHARVAR emits a trailing EOF,
///   other kinds skip the variable section only for CHARVAR;
/// - `trailing` bytes after sections are not emitted (Kotlin `decode` ignores
///   them and `encodePayload` never writes them back).
pub(crate) fn encode_filtered_payload(filtered: &FilteredSave) -> Vec<u8> {
    let save = &filtered.save;
    let mut out = Vec::new();
    out.push(save.body.file_type());
    out.extend_from_slice(&save.unique_code.to_le_bytes());
    out.extend_from_slice(&save.script_version.to_le_bytes());
    put_string(&mut out, &save.description);
    match &save.body {
        BinaryBody::Normal {
            characters,
            variables,
            em_data,
            trailing: _,
        } => {
            out.extend_from_slice(&(characters.len() as i64).to_le_bytes());
            for block in characters {
                write_chara_block_filtered(&mut out, block, &filtered.unclaimed_character_variables);
                out.push(TAG_EOC);
            }
            for entry in variables {
                put_entry(&mut out, entry);
            }
            for entry in &filtered.unclaimed_variables {
                out.extend_from_slice(&entry.bytes);
            }
            out.push(TAG_EOF);
            for entry in em_data {
                put_entry(&mut out, entry);
            }
            for entry in &filtered.unclaimed_em_data {
                out.extend_from_slice(&entry.bytes);
            }
            out.push(TAG_EOF);
        }
        BinaryBody::Global {
            variables,
            em_data,
            trailing: _,
        } => {
            for entry in variables {
                put_entry(&mut out, entry);
            }
            for entry in &filtered.unclaimed_variables {
                out.extend_from_slice(&entry.bytes);
            }
            out.push(TAG_EOF);
            for entry in em_data {
                put_entry(&mut out, entry);
            }
            for entry in &filtered.unclaimed_em_data {
                out.extend_from_slice(&entry.bytes);
            }
            out.push(TAG_EOF);
        }
        BinaryBody::Var {
            variables,
            trailing: _,
        } => {
            for entry in variables {
                put_entry(&mut out, entry);
            }
            for entry in &filtered.unclaimed_variables {
                out.extend_from_slice(&entry.bytes);
            }
            out.push(TAG_EOF);
        }
        BinaryBody::CharVar {
            characters,
            trailing: _,
        } => {
            out.extend_from_slice(&(characters.len() as i64).to_le_bytes());
            for block in characters {
                write_chara_block_filtered(&mut out, block, &filtered.unclaimed_character_variables);
                out.push(TAG_EOC);
            }
            out.push(TAG_EOF);
        }
    }
    out
}

fn put_u32(out: &mut Vec<u8>, value: u32) {
    out.extend_from_slice(&value.to_le_bytes());
}

fn put_u64(out: &mut Vec<u8>, value: u64) {
    out.extend_from_slice(&value.to_le_bytes());
}

fn put_s7(out: &mut Vec<u8>, value: usize) {
    let mut n = value as u64;
    loop {
        let mut byte = (n & 0x7F) as u8;
        n >>= 7;
        if n != 0 {
            byte |= 0x80;
        }
        out.push(byte);
        if n == 0 {
            break;
        }
    }
}

fn put_string(out: &mut Vec<u8>, value: &SaveString) {
    put_s7(out, value.units.len() * 2);
    for &unit in &value.units {
        out.extend_from_slice(&unit.to_le_bytes());
    }
}

fn put_entry(out: &mut Vec<u8>, entry: &RawEntry) {
    out.push(entry.tag);
    put_string(out, &entry.key);
    out.extend_from_slice(&entry.value);
}

fn put_blocks(out: &mut Vec<u8>, blocks: &[CharacterBlock]) {
    for block in blocks {
        for item in &block.items {
            match item {
                CharacterItem::Separator => out.push(TAG_SEPARATOR),
                CharacterItem::Entry(entry) => put_entry(out, entry),
            }
        }
        out.push(block.terminator.byte());
    }
}

fn put_open_section(out: &mut Vec<u8>, entries: &[RawEntry]) {
    for entry in entries {
        put_entry(out, entry);
    }
    out.push(TAG_EOF);
}

/// Encode the binary payload only (without magic, checksum table, or gzip).
pub(crate) fn encode_payload(save: &BinarySave) -> Vec<u8> {
    let mut out = Vec::new();
    out.push(save.body.file_type());
    out.extend_from_slice(&save.unique_code.to_le_bytes());
    out.extend_from_slice(&save.script_version.to_le_bytes());
    put_string(&mut out, &save.description);
    match &save.body {
        BinaryBody::Normal {
            characters,
            variables,
            em_data,
            trailing,
        } => {
            out.extend_from_slice(&(characters.len() as i64).to_le_bytes());
            put_blocks(&mut out, characters);
            put_open_section(&mut out, variables);
            put_open_section(&mut out, em_data);
            out.extend_from_slice(trailing);
        }
        BinaryBody::Global {
            variables,
            em_data,
            trailing,
        } => {
            put_open_section(&mut out, variables);
            put_open_section(&mut out, em_data);
            out.extend_from_slice(trailing);
        }
        BinaryBody::Var {
            variables,
            trailing,
        } => {
            put_open_section(&mut out, variables);
            out.extend_from_slice(trailing);
        }
        BinaryBody::CharVar {
            characters,
            trailing,
        } => {
            out.extend_from_slice(&(characters.len() as i64).to_le_bytes());
            put_blocks(&mut out, characters);
            out.push(TAG_EOF);
            out.extend_from_slice(trailing);
        }
    }
    out
}

/// Container prefix before the payload/body.
pub(crate) fn encode_container_prefix(save: &BinarySave) -> Vec<u8> {
    let mut out = Vec::new();
    let magic = if save.compressed {
        MAGIC_GZIP
    } else {
        MAGIC_PLAIN
    };
    put_u64(&mut out, magic);
    put_u32(&mut out, VERSION);
    put_u32(&mut out, save.checksum_table.len() as u32);
    for &word in &save.checksum_table {
        put_u32(&mut out, word);
    }
    out
}
