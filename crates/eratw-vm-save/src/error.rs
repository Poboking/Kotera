//! Stable, classified failures of the Emuera save-container layer.
//!
//! Errors carry a byte offset whenever one is meaningful. Messages are for
//! diagnostics and are deliberately not parsed by callers.

use std::fmt;

/// Coarse recovery category. New variants may be added, so callers should keep
/// a wildcard arm when matching exhaustively across crate versions.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ErrorKind {
    /// Input is shorter than the fixed container header.
    TooShort,
    /// Binary magic does not identify an Emuera save.
    BadMagic,
    /// Binary container version is not the supported version 1808.
    UnsupportedVersion,
    /// Checksum-table count or extent is invalid.
    InvalidChecksumTable,
    /// A fixed-width or variable-width field runs past the input.
    Truncated,
    /// GZip framing, deflate data, CRC32, ISIZE, or output bound failed.
    InvalidGzip,
    /// A record type byte is outside the supported variable/EM set.
    InvalidTag,
    /// A variable-length integer or fixed integer has an illegal encoding.
    InvalidVarint,
    /// A string has an illegal length prefix, odd byte count, or out-of-range extent.
    InvalidString,
    /// A declared length or index violates a resource or shape bound.
    LimitExceeded,
    /// A structural role byte is illegal in the section being read.
    InvalidStructure,
    /// A non-canonical encoding was rejected instead of silently normalized.
    NonCanonical,
    /// A textual save uses an encoding not supported by this pure-Rust port.
    UnsupportedTextEncoding,
}

/// Typed save-layer error with byte-level context.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SaveError {
    pub kind: ErrorKind,
    /// Byte offset in the whole input, or in the payload for payload errors.
    pub offset: usize,
    pub message: String,
}

impl SaveError {
    pub(crate) fn new(kind: ErrorKind, offset: usize, message: impl Into<String>) -> Self {
        Self {
            kind,
            offset,
            message: message.into(),
        }
    }
}

impl fmt::Display for SaveError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(
            f,
            "{:?} at byte {}: {}",
            self.kind, self.offset, self.message
        )
    }
}

impl std::error::Error for SaveError {}
