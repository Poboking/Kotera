//! Pure-Rust save codec boundary (K0 M4).
//!
//! Decode binary Emuera containers (plain or gzip), retain every binary record
//! as raw bytes with structural validation, and preserve textual saves as a
//! lossless byte fallback. No variable registry or UI is part of this crate.

#![forbid(unsafe_code)]

mod binary;
mod container;
mod error;
mod model;
mod string;
pub mod text;

pub use container::{
    decode_binary, decode_filtered, encode_filtered, encode_filtered_payload, gzip_output_limit,
    inspect_container, is_container_shell, ContainerShell,
};
pub use error::{ErrorKind, SaveError};
pub use model::*;
pub use string::SaveString;
pub use text::{
    format_double_g, read_text, read_text_default, write_text, write_text_default,
    TextCharset, TextEntry, TextExtensionSegments, TextFileKind, TextReadOptions,
    TextRegistry, TextSaveData, TextStorage, TextVarDef, TextVarType, TextWriteOptions,
};

/// Decode a save file using the SaveCodec dispatch predicate.
///
/// Anything that does not pass the binary container shell check is retained as
/// [`Save::Text`] byte-for-byte. Once the shell passes, all binary or gzip
/// corruption is returned as a classified [`SaveError`].
pub fn decode(bytes: &[u8]) -> Result<Save, SaveError> {
    decode_with_limits(bytes, Limits::default())
}

/// [`decode`] with explicit resource limits.
pub fn decode_with_limits(bytes: &[u8], limits: Limits) -> Result<Save, SaveError> {
    match inspect_container(bytes) {
        Ok(_) => Ok(Save::Binary(decode_binary(bytes, limits)?)),
        Err(_) => Ok(Save::Text(TextSave::decode(bytes.to_vec()))),
    }
}

/// Encode a decoded save. Text saves preserve their bytes exactly; binary gzip
/// saves produce a fresh canonical stream whose decompressed payload matches.
pub fn encode(save: &Save) -> Vec<u8> {
    match save {
        Save::Binary(binary) => container::encode_binary(binary),
        Save::Text(text) => text.bytes.clone(),
    }
}
