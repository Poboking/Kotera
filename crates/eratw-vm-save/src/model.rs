//! In-memory representation of a decoded save.
//!
//! The binary body keeps every record key/value byte slice. This crate does
//! not consult a variable registry, so unknown keys and future fields are
//! retained rather than filtered. Keys are re-encoded canonically; non-canonical
//! key/header prefixes are rejected during decoding.

use crate::error::{ErrorKind, SaveError};
use crate::string::SaveString;

pub const MAGIC_PLAIN: u64 = 727_905_341_820_519_817;
pub const MAGIC_GZIP: u64 = 743_174_590_507_926_921;
pub const VERSION: u32 = 1808;
pub const GZIP_HEADER: [u8; 10] = [0x1f, 0x8b, 0x08, 0x00, 0, 0, 0, 0, 0, 0x0a];
pub const MAX_CHECKSUM_ENTRIES: u32 = 1_000_000;

/// Resource and structural bounds, matching the Kotlin full-read path.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Limits {
    pub max_characters: u64,
    pub max_array_elements: usize,
    pub max_entry_bytes: u64,
    pub max_total_bytes: u64,
    pub gzip_min_bytes: u64,
    pub gzip_max_bytes: u64,
}

impl Default for Limits {
    fn default() -> Self {
        Self {
            max_characters: 1_000_000,
            max_array_elements: 16_000_000,
            max_entry_bytes: 64 * 1024 * 1024,
            max_total_bytes: 256 * 1024 * 1024,
            gzip_min_bytes: 1024 * 1024,
            gzip_max_bytes: 64 * 1024 * 1024,
        }
    }
}

/// One variable or EM record. `value` starts immediately after the key and
/// ends with that record's terminator; tag and key are stored separately.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RawEntry {
    pub tag: u8,
    pub key: SaveString,
    pub value: Vec<u8>,
}

/// Special `0xFD` marker inside a character block.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum CharacterItem {
    Entry(RawEntry),
    Separator,
}

/// Character-block terminator. The Kotlin reader accepts either EOC or EOF
/// after an old block; encode writes the exact observed byte back.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CharacterTerminator {
    Eoc,
    Eof,
}

impl CharacterTerminator {
    pub fn byte(self) -> u8 {
        match self {
            Self::Eoc => 0xFE,
            Self::Eof => 0xFF,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CharacterBlock {
    pub items: Vec<CharacterItem>,
    pub terminator: CharacterTerminator,
}

/// The part of the binary payload controlled by `fileType`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum BinaryBody {
    Normal {
        characters: Vec<CharacterBlock>,
        variables: Vec<RawEntry>,
        em_data: Vec<RawEntry>,
        trailing: Vec<u8>,
    },
    Global {
        variables: Vec<RawEntry>,
        em_data: Vec<RawEntry>,
        trailing: Vec<u8>,
    },
    Var {
        variables: Vec<RawEntry>,
        trailing: Vec<u8>,
    },
    CharVar {
        characters: Vec<CharacterBlock>,
        /// Bytes after the structural trailing EOF. The decoder consumes and
        /// requires that EOF (the writer always emits it), while preserving
        /// any later bytes verbatim in this field.
        trailing: Vec<u8>,
    },
}

impl BinaryBody {
    pub fn file_type(&self) -> u8 {
        match self {
            Self::Normal { .. } => 0,
            Self::Global { .. } => 1,
            Self::Var { .. } => 2,
            Self::CharVar { .. } => 3,
        }
    }
}

/// Binary save with its container style and fully retained payload model.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct BinarySave {
    pub compressed: bool,
    /// Checksum words read after the header. They are ignored semantically by
    /// Emuera but retained to preserve the byte layout.
    pub checksum_table: Vec<u32>,
    pub unique_code: i64,
    pub script_version: i64,
    pub description: SaveString,
    pub body: BinaryBody,
}

impl BinarySave {
    pub fn file_type(&self) -> u8 {
        self.body.file_type()
    }

    pub fn validate(&self) -> Result<(), SaveError> {
        if self.checksum_table.len() > MAX_CHECKSUM_ENTRIES as usize {
            return Err(SaveError::new(
                ErrorKind::InvalidChecksumTable,
                12,
                "checksum table has too many entries",
            ));
        }
        Ok(())
    }
}

/// Character encoding observed on the text fallback path.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TextEncoding {
    Utf8Bom,
    Utf8,
    Utf16LeBom,
    Utf16BeBom,
    /// Bytes that are not strict UTF-8/UTF-16. They are retained untouched;
    /// full CP932 decoding belongs to the future text SaveCodec adapter.
    Other,
}

/// Best-effort header preview for a textual save.
///
/// Text bodies require the variable registry, so M4 retains the raw bytes and
/// decodes only the encoding-independent three-line header where possible.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TextHeaderPreview {
    pub unique_code: i64,
    pub script_version: i64,
    pub description: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TextSave {
    /// Original bytes, preserved verbatim for byte-exact round trip.
    pub bytes: Vec<u8>,
    pub encoding: TextEncoding,
    pub header: Option<TextHeaderPreview>,
}

impl TextSave {
    pub fn decode(bytes: Vec<u8>) -> Self {
        let (encoding, text) = decode_text(&bytes);
        let header = text.as_deref().and_then(parse_text_header);
        Self {
            bytes,
            encoding,
            header,
        }
    }
}

fn decode_text(bytes: &[u8]) -> (TextEncoding, Option<String>) {
    if let Some(rest) = bytes.strip_prefix(&[0xEF, 0xBB, 0xBF]) {
        let text = std::str::from_utf8(rest).ok().map(str::to_owned);
        return (TextEncoding::Utf8Bom, text);
    }
    if let Some(rest) = bytes.strip_prefix(&[0xFF, 0xFE]) {
        return (TextEncoding::Utf16LeBom, decode_utf16(rest, true));
    }
    if let Some(rest) = bytes.strip_prefix(&[0xFE, 0xFF]) {
        return (TextEncoding::Utf16BeBom, decode_utf16(rest, false));
    }
    match std::str::from_utf8(bytes) {
        Ok(text) => (TextEncoding::Utf8, Some(text.to_owned())),
        Err(_) => (TextEncoding::Other, None),
    }
}

fn decode_utf16(bytes: &[u8], little_endian: bool) -> Option<String> {
    if bytes.len() % 2 != 0 {
        return None;
    }
    let units: Vec<u16> = bytes
        .chunks_exact(2)
        .map(|pair| {
            if little_endian {
                u16::from_le_bytes([pair[0], pair[1]])
            } else {
                u16::from_be_bytes([pair[0], pair[1]])
            }
        })
        .collect();
    Some(String::from_utf16_lossy(&units))
}

fn parse_text_header(text: &str) -> Option<TextHeaderPreview> {
    let mut lines = text.split('\n');
    let first = lines.next()?.trim_end_matches('\r');
    let second = lines.next()?.trim_end_matches('\r');
    let third = lines.next()?.trim_end_matches('\r');
    Some(TextHeaderPreview {
        unique_code: first.parse().ok()?,
        script_version: second.parse().ok()?,
        description: third.to_owned(),
    })
}

/// A rejected record's raw encoding: `type byte + key + value`.
///
/// The bytes are sliced directly from the payload and written back verbatim on
/// encode; values are never parsed into typed arrays or re-encoded. This mirrors
/// Kotlin `UnclaimedSaveEntry` (L15 top-level variables, L28 EM containers).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct UnclaimedEntry {
    pub key: SaveString,
    /// Raw slice from the type byte through the last byte of the value.
    pub bytes: Vec<u8>,
}

/// Side of a character block's `0xFD` separator where a rejected entry was read.
///
/// Mirrors Kotlin `CharaPhase` (L23): `System` entries live before the
/// separator (`CharacterData.SaveToStreamBinary` system items), `User` entries
/// (`#DIM CHARADATA`) live after it.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CharaPhase {
    System,
    User,
}

/// Raw slice of an entry rejected inside a character block (L17 / L23).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct UnclaimedCharaEntry {
    pub key: SaveString,
    pub bytes: Vec<u8>,
    pub phase: CharaPhase,
}

/// Rejected character-block slices bucketed by the block's `NO` value.
///
/// Bucket order is first appearance of the `NO`; entries keep read order and
/// their own phase. A `NO` is only usable when the block holds exactly one
/// `NO` entry and that entry is an integer scalar — otherwise the whole block's
/// slices are dropped into `unclaimed_character_dropped_keys` (fail-closed,
/// never matched by block position). Duplicate `NO` blocks drop every bucket
/// sharing that `NO`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CharaBucket {
    pub no: i64,
    pub entries: Vec<UnclaimedCharaEntry>,
}

/// Caller-supplied predicates for the state-layer filter semantics.
///
/// `keep_key` judges ordinary variable/character entries (tag not in Map/Xml/DT);
/// `em_keep_key` judges Map/Xml/DT containers in the EM section only. Keys are
/// handed to the predicate as lossy UTF-8 text (ordinary save keys are names;
/// unpaired-surrogate keys compare by replacement characters).
#[derive(Clone, Copy, Default)]
pub struct ReadFilters<'a> {
    pub keep_key: Option<&'a dyn Fn(&str) -> bool>,
    pub em_keep_key: Option<&'a dyn Fn(&str) -> bool>,
}

impl<'a> ReadFilters<'a> {
    pub fn none() -> Self {
        Self {
            keep_key: None,
            em_keep_key: None,
        }
    }
}

/// Binary save with state-layer filter results.
///
/// `save` holds only the accepted records; rejected records are retained as
/// raw slices in the `unclaimed_*` fields and reinserted verbatim by
/// [`crate::encode_filtered_payload`] at the insertion points fixed by Kotlin
/// `SaveFormat.writePayload`: top-level slices before the variable section's
/// EOF, character slices inside the block with the same `NO` at their original
/// phase (a missing separator is synthesized before USER slices), and EM
/// slices before the EM section's EOF.
///
/// `dropped_*` mirror Kotlin `SaveData.droppedVariables` /
/// `droppedCharacterVariables` (key names of every rejected entry, in read
/// order). `unclaimed_character_dropped_keys` mirrors
/// `unclaimedCharacterDroppedKeys`: character slices discarded because their
/// block's `NO` was missing/duplicated/non-integer or because a `NO` appeared
/// in more than one block.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct FilteredSave {
    pub save: BinarySave,
    pub dropped_variables: Vec<SaveString>,
    pub dropped_character_variables: Vec<SaveString>,
    pub unclaimed_variables: Vec<UnclaimedEntry>,
    pub unclaimed_character_variables: Vec<CharaBucket>,
    pub unclaimed_character_dropped_keys: Vec<SaveString>,
    pub unclaimed_em_data: Vec<UnclaimedEntry>,
}

impl FilteredSave {
    /// First bucket matching `no`, or `None` when that `NO` was dropped.
    pub fn bucket_for(&self, no: i64) -> Option<&[UnclaimedCharaEntry]> {
        self.unclaimed_character_variables
            .iter()
            .find(|bucket| bucket.no == no)
            .map(|bucket| bucket.entries.as_slice())
    }
}

/// Result of decoding any save file.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Save {
    Binary(BinarySave),
    Text(TextSave),
}

impl Save {
    /// Encode to bytes. Binary gzip output is a fresh canonical gzip stream;
    /// text output is byte-identical to its retained source.
    pub fn encode(&self) -> Vec<u8> {
        crate::encode(self)
    }
}
