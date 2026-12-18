//! Raw UTF-16 code units used by the binary save format.
//!
//! Keeping code units rather than `String` preserves unpaired surrogates and
//! therefore allows a byte-faithful decode/encode round trip.

/// UTF-16 code-unit string as stored by Emuera (`BinaryReader.ReadString`).
#[derive(Debug, Clone, PartialEq, Eq, Hash, Default)]
pub struct SaveString {
    pub units: Vec<u16>,
}

impl SaveString {
    pub fn from_str(value: &str) -> Self {
        Self {
            units: value.encode_utf16().collect(),
        }
    }

    /// Lossy text for diagnostics and inspection; never use this for encoding.
    pub fn to_string_lossy(&self) -> String {
        String::from_utf16_lossy(&self.units)
    }

    pub fn is_empty(&self) -> bool {
        self.units.is_empty()
    }
}

impl From<&str> for SaveString {
    fn from(value: &str) -> Self {
        Self::from_str(value)
    }
}

/// IEEE-754 CRC32 used by the gzip trailer.
pub(crate) fn crc32(bytes: &[u8]) -> u32 {
    let mut crc = 0xFFFF_FFFFu32;
    for &byte in bytes {
        crc ^= u32::from(byte);
        for _ in 0..8 {
            let mask = 0u32.wrapping_sub(crc & 1);
            crc = (crc >> 1) ^ (0xEDB8_8320 & mask);
        }
    }
    !crc
}
