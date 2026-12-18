//! Container framing, gzip boundary, and dispatch between binary and text saves.

use std::io::{Read, Write};

use flate2::bufread::GzDecoder;
use flate2::write::DeflateEncoder;
use flate2::Compression;

use crate::binary::{
    encode_container_prefix, encode_filtered_payload as write_filtered_payload, encode_payload,
    parse_payload, parse_payload_filtered,
};
use crate::error::{ErrorKind, SaveError};
use crate::model::*;
use crate::string::crc32;

/// Validated fixed header facts used by the SaveCodec predicate.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ContainerShell {
    pub compressed: bool,
    pub version: u32,
    pub checksum_entries: u32,
    pub body_offset: usize,
}

fn read_u32(bytes: &[u8], offset: usize) -> u32 {
    u32::from_le_bytes(bytes[offset..offset + 4].try_into().expect("four bytes"))
}

fn read_u64(bytes: &[u8], offset: usize) -> u64 {
    u64::from_le_bytes(bytes[offset..offset + 8].try_into().expect("eight bytes"))
}

/// Strictly inspect a container shell. Unlike [`decode`], this does not fall
/// back to text when the magic or version is wrong.
pub fn inspect_container(bytes: &[u8]) -> Result<ContainerShell, SaveError> {
    if bytes.len() < 16 {
        return Err(SaveError::new(
            ErrorKind::TooShort,
            bytes.len(),
            format!("file length {} is shorter than 16 bytes", bytes.len()),
        ));
    }
    let magic = read_u64(bytes, 0);
    let compressed = match magic {
        MAGIC_PLAIN => false,
        MAGIC_GZIP => true,
        _ => {
            return Err(SaveError::new(
                ErrorKind::BadMagic,
                0,
                format!("magic {magic:#018x} is not an Emuera save"),
            ))
        }
    };
    let version = read_u32(bytes, 8);
    if version != VERSION {
        return Err(SaveError::new(
            ErrorKind::UnsupportedVersion,
            8,
            format!("unsupported binary save version {version}; only {VERSION} is supported"),
        ));
    }
    let checksum_entries = read_u32(bytes, 12);
    if checksum_entries > MAX_CHECKSUM_ENTRIES {
        return Err(SaveError::new(
            ErrorKind::InvalidChecksumTable,
            12,
            format!(
                "checksum table declares {checksum_entries} words, above limit {MAX_CHECKSUM_ENTRIES}"
            ),
        ));
    }
    let table_bytes = (checksum_entries as usize).checked_mul(4).ok_or_else(|| {
        SaveError::new(
            ErrorKind::InvalidChecksumTable,
            12,
            "checksum table byte length overflows",
        )
    })?;
    let body_offset = 16usize.checked_add(table_bytes).ok_or_else(|| {
        SaveError::new(
            ErrorKind::InvalidChecksumTable,
            12,
            "container body offset overflows",
        )
    })?;
    if body_offset > bytes.len() {
        return Err(SaveError::new(
            ErrorKind::InvalidChecksumTable,
            12,
            format!(
                "checksum table ends at {body_offset}, past file length {}",
                bytes.len()
            ),
        ));
    }
    Ok(ContainerShell {
        compressed,
        version,
        checksum_entries,
        body_offset,
    })
}

/// SaveCodec's cheap binary predicate, matching Kotlin `isContainerShell`:
/// magic, version, table count, and table extent must all pass.
pub fn is_container_shell(bytes: &[u8]) -> bool {
    inspect_container(bytes).is_ok()
}

/// Output bound for one gzip stream, equivalent to `gunzipLimit`.
pub fn gzip_output_limit(total_input_bytes: usize, limits: Limits) -> usize {
    let scaled = (total_input_bytes as u64).saturating_mul(256);
    let bounded = scaled.min(limits.gzip_max_bytes).max(limits.gzip_min_bytes);
    bounded as usize
}

fn decode_gzip(bytes: &[u8], shell: ContainerShell, limits: Limits) -> Result<Vec<u8>, SaveError> {
    let compressed = &bytes[shell.body_offset..];
    let limit = gzip_output_limit(bytes.len(), limits);
    let mut decoder = GzDecoder::new(compressed);
    let mut output = Vec::new();
    {
        let mut bounded = (&mut decoder).take((limit as u64) + 1);
        bounded.read_to_end(&mut output).map_err(|error| {
            SaveError::new(
                ErrorKind::InvalidGzip,
                shell.body_offset,
                format!("gzip decode failed: {error}"),
            )
        })?;
    }
    if output.len() > limit {
        return Err(SaveError::new(
            ErrorKind::InvalidGzip,
            shell.body_offset,
            format!("gzip output exceeds safety limit of {limit} bytes"),
        ));
    }
    let remaining = decoder.get_ref();
    if !remaining.is_empty() {
        return Err(SaveError::new(
            ErrorKind::InvalidGzip,
            bytes.len() - remaining.len(),
            format!("{} trailing bytes after gzip member", remaining.len()),
        ));
    }
    Ok(output)
}

fn read_checksum_table(bytes: &[u8], shell: ContainerShell) -> Vec<u32> {
    let mut table = Vec::with_capacity(shell.checksum_entries as usize);
    for index in 0..shell.checksum_entries as usize {
        table.push(read_u32(bytes, 16 + index * 4));
    }
    table
}

/// Strict binary decode. A wrong magic/version yields a classified error rather
/// than the text fallback used by [`decode`].
pub fn decode_binary(bytes: &[u8], limits: Limits) -> Result<BinarySave, SaveError> {
    let shell = inspect_container(bytes)?;
    let payload = if shell.compressed {
        decode_gzip(bytes, shell, limits)?
    } else {
        bytes[shell.body_offset..].to_vec()
    };
    let mut save = parse_payload(&payload, limits)?;
    save.compressed = shell.compressed;
    save.checksum_table = read_checksum_table(bytes, shell);
    Ok(save)
}

/// Decode a binary save with the state-layer filter predicates.
///
/// Same container/gzip handling as [`decode_binary`]; the payload parse uses
/// the filter semantics shared with Kotlin `SaveCodec.read`
/// (`SaveReadFilters.keepKey` / `emKeepKey`): rejected records are skipped
/// without building containers and captured as raw slices for write-back.
pub fn decode_filtered(
    bytes: &[u8],
    limits: Limits,
    filters: ReadFilters<'_>,
) -> Result<FilteredSave, SaveError> {
    let shell = inspect_container(bytes)?;
    let payload = if shell.compressed {
        decode_gzip(bytes, shell, limits)?
    } else {
        bytes[shell.body_offset..].to_vec()
    };
    let mut filtered = parse_payload_filtered(&payload, limits, filters.keep_key, filters.em_keep_key)?;
    filtered.save.compressed = shell.compressed;
    filtered.save.checksum_table = read_checksum_table(bytes, shell);
    Ok(filtered)
}

fn decode_gzip_output(payload: &[u8]) -> Vec<u8> {
    let mut encoder = DeflateEncoder::new(Vec::new(), Compression::default());
    encoder
        .write_all(payload)
        .expect("writing to Vec cannot fail");
    let deflate = encoder.finish().expect("finishing Vec encoder cannot fail");
    let mut output = Vec::with_capacity(GZIP_HEADER.len() + deflate.len() + 8);
    output.extend_from_slice(&GZIP_HEADER);
    output.extend_from_slice(&deflate);
    output.extend_from_slice(&crc32(payload).to_le_bytes());
    output.extend_from_slice(&(payload.len() as u32).to_le_bytes());
    output
}

/// Encode a binary save to an uncompressed or canonical-gzip container.
pub(crate) fn encode_binary(save: &BinarySave) -> Vec<u8> {
    let payload = encode_payload(save);
    let mut out = encode_container_prefix(save);
    if save.compressed {
        out.extend_from_slice(&decode_gzip_output(&payload));
    } else {
        out.extend_from_slice(&payload);
    }
    out
}

/// Encode a filtered save's payload only, mirroring Kotlin
/// `SaveFormat.encodePayload` (no container header or gzip).
pub fn encode_filtered_payload(filtered: &FilteredSave) -> Vec<u8> {
    write_filtered_payload(filtered)
}

/// Encode a filtered save to a container matching Kotlin `SaveFormat.writeTo`:
/// the container header is `magic + VERSION + 0 checksums`, followed by the
/// payload or a freshly compressed gzip stream. The Kotlin `sourceFile`
/// identity shortcut is not emulated, so bytes differ from the original gzip
/// stream even when the payload is unchanged; callers compare payloads.
pub fn encode_filtered(filtered: &FilteredSave) -> Vec<u8> {
    let payload = write_filtered_payload(filtered);
    let magic = if filtered.save.compressed {
        MAGIC_GZIP
    } else {
        MAGIC_PLAIN
    };
    let mut out = Vec::new();
    out.extend_from_slice(&magic.to_le_bytes());
    out.extend_from_slice(&VERSION.to_le_bytes());
    out.extend_from_slice(&0u32.to_le_bytes());
    if filtered.save.compressed {
        out.extend_from_slice(&decode_gzip_output(&payload));
    } else {
        out.extend_from_slice(&payload);
    }
    out
}
