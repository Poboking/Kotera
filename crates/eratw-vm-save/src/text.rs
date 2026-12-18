//! Emuera text save codec (`SaveTextFormat.kt` 1:1 port).
//!
//! The text format is a line-oriented projection of a variable registry:
//! classic fixed slots followed by version-gated extended sections. The
//! registry-aware signatures are deliberate — this module never invents
//! variable names or slot layouts.

use std::collections::HashMap;

use crate::error::{ErrorKind, SaveError};
use eratw_vm_text::cp932;

pub const FINISHED: &str = "__FINISHED";
pub const EMU_START: &str = "__EMUERA_1808_STRAT__";
pub const SEPARATOR: &str = "__EMU_SEPARATOR__";
pub const TIER_1700: i32 = 1700;
pub const TIER_1708: i32 = 1708;
pub const TIER_1729: i32 = 1729;
pub const TIER_1803: i32 = 1803;
pub const TIER_1808: i32 = 1808;
const SEG_MASK: i32 = 673_054_720;
const SAVE_EXTENDED: i32 = 0x1000_0000;
const KEY_STR0: i32 = 0x0004_0000;
const KEY_INT0: i32 = 0x0002_0000;
const KEY_STR1: i32 = 0x000C_0000;
const KEY_INT1: i32 = 0x000A_0000;
const KEY_STR2: i32 = 0x0804_0000;
const KEY_INT2: i32 = 0x0802_0000;
const KEY_STR3: i32 = 0x2004_0000;
const KEY_INT3: i32 = 0x2002_0000;
const KEY_C_STR0: i32 = 0x0014_0000;
const KEY_C_INT0: i32 = 0x0012_0000;
const KEY_C_STR1: i32 = 0x001C_0000;
const KEY_C_INT1: i32 = 0x001A_0000;
const KEY_C_STR2: i32 = 0x0814_0000;
const KEY_C_INT2: i32 = 0x0812_0000;
const GLOBAL_INT_SLOT: usize = 63;
const GLOBALS_STR_SLOT: usize = 5;
const SAVESTR_SLOT: usize = 0;
const FLOAT_SCALAR_COUNT: usize = 2;
const FLOAT_ARRAY_COUNT: usize = 7;
const SYSTEM_FLOAT_SCALAR_NAMES: [Option<&str>; 2] = [None, Some("RESULTF")];
const CHARA_STR_COUNT: usize = 2;
const CHARA_INT_COUNT: usize = 2;
const CHARA_FLOAT_COUNT: usize = 0;
const CHARA_INT_ARRAY_COUNT: usize = 17;
const CHARA_STR_ARRAY_COUNT: usize = 0;
const CHARA_FLOAT_ARRAY_COUNT: usize = 0;
const MAX_CHARA: i64 = 1_000_000;
const MAX_ARRAY_ELEMENTS: usize = 16_000_000;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TextFileKind {
    Normal,
    Global,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TextExtensionSegments {
    Classic6,
    Float9,
}

/// Text encodings accepted by the Kotlin `TextCharset` write parameter
/// (`SaveTextFormat.kt:381`). `Utf8Bom` is the BOM-carrying write variant:
/// it always prefixes `EF BB BF` regardless of `write_bom`, mirroring
/// `JvmTextCodecPort.encode`. The Kotlin enum also lists CP949/CP936/CP950;
/// this pure-Rust port keeps the subset covered by live-Kotlin vectors.
///
/// Read-side encoding selection is not an option here because Kotlin
/// `SaveTextFormat.read` has no charset parameter — it always runs the
/// `DetectedTextDecoder` chain (BOM sniff, strict UTF-8, strict CP932).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TextCharset {
    Utf8,
    Utf8Bom,
    Utf16Le,
    Utf16Be,
    Utf32Le,
    Utf32Be,
    Cp932,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TextVarType {
    Int,
    Str,
    Float,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TextStorage {
    GInt1,
    GStr1,
    CStr0,
    CInt0,
    CInt1,
    Other,
}

/// Registry projection consumed by the text codec. `index` is the storage
/// slot for classic sections; `dims` carries the declared element dimensions
/// and their lengths (dimension count = `dims.len()`).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TextVarDef {
    pub name: String,
    pub code: i32,
    pub var_type: TextVarType,
    pub storage: TextStorage,
    pub index: usize,
    pub dims: Vec<usize>,
    pub is_character_data: bool,
}

impl TextVarDef {
    pub fn new(
        name: impl Into<String>,
        code: i32,
        var_type: TextVarType,
        storage: TextStorage,
        index: usize,
        dims: Vec<usize>,
        is_character_data: bool,
    ) -> Self {
        Self {
            name: name.into(),
            code,
            var_type,
            storage,
            index,
            dims,
            is_character_data,
        }
    }

    pub fn dimension(&self) -> usize {
        self.dims.len()
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct TextRegistry {
    pub defs: Vec<TextVarDef>,
}

impl TextRegistry {
    pub fn new(defs: Vec<TextVarDef>) -> Self {
        Self { defs }
    }

    pub fn all(&self) -> &[TextVarDef] {
        &self.defs
    }

    /// Case-insensitive lookup matching Kotlin `registry.def` (`StrComper`).
    pub fn def(&self, name: &str) -> Option<&TextVarDef> {
        let upper = name.to_uppercase();
        self.defs
            .iter()
            .rev()
            .find(|def| def.name.to_uppercase() == upper)
    }
}

/// One decoded text-format entry. Separator markers are structural and never
/// stored as entries (unlike the binary model).
#[derive(Debug, Clone, PartialEq)]
pub enum TextEntry {
    IntValue { key: String, value: i64 },
    IntArray1 { key: String, values: Vec<i64> },
    IntArray2 {
        key: String,
        dim0: usize,
        dim1: usize,
        values: Vec<i64>,
    },
    IntArray3 {
        key: String,
        dim0: usize,
        dim1: usize,
        dim2: usize,
        values: Vec<i64>,
    },
    FloatValue { key: String, value: f64 },
    FloatArray1 { key: String, values: Vec<f64> },
    FloatArray2 {
        key: String,
        dim0: usize,
        dim1: usize,
        values: Vec<f64>,
    },
    FloatArray3 {
        key: String,
        dim0: usize,
        dim1: usize,
        dim2: usize,
        values: Vec<f64>,
    },
    StrValue { key: String, value: String },
    StrArray1 {
        key: String,
        values: Vec<Option<String>>,
    },
}

impl TextEntry {
    pub fn key(&self) -> &str {
        match self {
            Self::IntValue { key, .. }
            | Self::IntArray1 { key, .. }
            | Self::IntArray2 { key, .. }
            | Self::IntArray3 { key, .. }
            | Self::FloatValue { key, .. }
            | Self::FloatArray1 { key, .. }
            | Self::FloatArray2 { key, .. }
            | Self::FloatArray3 { key, .. }
            | Self::StrValue { key, .. }
            | Self::StrArray1 { key, .. } => key,
        }
    }
}

#[derive(Debug, Clone, PartialEq)]
pub struct TextSaveData {
    pub file_type: TextFileKind,
    pub unique_code: i64,
    pub script_version: i64,
    pub text: String,
    pub characters: Vec<Vec<TextEntry>>,
    pub variables: Vec<TextEntry>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TextWriteOptions {
    pub newline: String,
    pub decimal_separator: char,
    pub write_bom: bool,
    pub segments: TextExtensionSegments,
    pub charset: TextCharset,
}

impl Default for TextWriteOptions {
    fn default() -> Self {
        Self {
            newline: "\n".to_owned(),
            decimal_separator: '.',
            write_bom: true,
            segments: TextExtensionSegments::Classic6,
            charset: TextCharset::Utf8,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct TextReadOptions {
    pub decimal_separator: char,
    pub grouping_separator: char,
    pub segments: TextExtensionSegments,
}

impl Default for TextReadOptions {
    fn default() -> Self {
        Self {
            decimal_separator: '.',
            grouping_separator: ',',
            segments: TextExtensionSegments::Classic6,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Kind {
    Str0,
    Int0,
    Flt0,
    Str1,
    Int1,
    Flt1,
    Str2,
    Int2,
    Flt2,
    Str3,
    Int3,
    Flt3,
}

impl Kind {
    fn is_float(self) -> bool {
        matches!(self, Self::Flt0 | Self::Flt1 | Self::Flt2 | Self::Flt3)
    }
    fn dimension(self) -> usize {
        match self {
            Self::Str0 | Self::Int0 | Self::Flt0 => 0,
            Self::Str1 | Self::Int1 | Self::Flt1 => 1,
            Self::Str2 | Self::Int2 | Self::Flt2 => 2,
            Self::Str3 | Self::Int3 | Self::Flt3 => 3,
        }
    }
}

#[derive(Debug, Clone, Copy)]
struct Seg {
    key: i32,
    kind: Kind,
}

const SEG_FLT0: Seg = Seg { key: 0, kind: Kind::Flt0 };
const SEG_FLT1: Seg = Seg { key: 0, kind: Kind::Flt1 };
const SEG_FLT2: Seg = Seg { key: 0, kind: Kind::Flt2 };

fn var_segs() -> [Seg; 8] {
    [
        Seg { key: KEY_STR0, kind: Kind::Str0 },
        Seg { key: KEY_INT0, kind: Kind::Int0 },
        Seg { key: KEY_STR1, kind: Kind::Str1 },
        Seg { key: KEY_INT1, kind: Kind::Int1 },
        Seg { key: KEY_STR2, kind: Kind::Str2 },
        Seg { key: KEY_INT2, kind: Kind::Int2 },
        Seg { key: KEY_STR3, kind: Kind::Str3 },
        Seg { key: KEY_INT3, kind: Kind::Int3 },
    ]
}

fn chara_segs() -> [Seg; 6] {
    [
        Seg { key: KEY_C_STR0, kind: Kind::Str0 },
        Seg { key: KEY_C_INT0, kind: Kind::Int0 },
        Seg { key: KEY_C_STR1, kind: Kind::Str1 },
        Seg { key: KEY_C_INT1, kind: Kind::Int1 },
        Seg { key: KEY_C_STR2, kind: Kind::Str2 },
        Seg { key: KEY_C_INT2, kind: Kind::Int2 },
    ]
}

fn chara_segs_float9() -> [Seg; 9] {
    [
        Seg { key: KEY_C_STR0, kind: Kind::Str0 },
        Seg { key: KEY_C_INT0, kind: Kind::Int0 },
        SEG_FLT0,
        Seg { key: KEY_C_STR1, kind: Kind::Str1 },
        Seg { key: KEY_C_INT1, kind: Kind::Int1 },
        SEG_FLT1,
        Seg { key: KEY_C_STR2, kind: Kind::Str2 },
        Seg { key: KEY_C_INT2, kind: Kind::Int2 },
        SEG_FLT2,
    ]
}

fn user_kinds(segments: TextExtensionSegments) -> Vec<Kind> {
    if segments == TextExtensionSegments::Float9 {
        vec![
            Kind::Str1, Kind::Int1, Kind::Flt1,
            Kind::Str2, Kind::Int2, Kind::Flt2,
            Kind::Str3, Kind::Int3, Kind::Flt3,
        ]
    } else {
        vec![Kind::Str1, Kind::Int1, Kind::Str2, Kind::Int2, Kind::Str3, Kind::Int3]
    }
}

fn chara_segs_for(segments: TextExtensionSegments, tier: i32) -> Vec<Seg> {
    if tier < TIER_1803 {
        chara_segs()[..4].to_vec()
    } else if segments == TextExtensionSegments::Float9 {
        chara_segs_float9().to_vec()
    } else {
        chara_segs().to_vec()
    }
}

fn consumed_at(kind: Kind, tier: i32) -> bool {
    match kind {
        Kind::Str2 | Kind::Int2 | Kind::Flt2 => tier >= TIER_1708,
        Kind::Str3 | Kind::Int3 | Kind::Flt3 => tier >= TIER_1729,
        _ => true,
    }
}

fn system_segs_for(tier: i32) -> Vec<Seg> {
    var_segs()
        .into_iter()
        .filter(|seg| consumed_at(seg.kind, tier))
        .collect()
}

fn slot_def(registry: &TextRegistry, storage: TextStorage, index: usize) -> Option<&TextVarDef> {
    registry
        .defs
        .iter()
        .rev()
        .find(|def| def.storage == storage && def.index == index)
}

fn matching<'a>(
    registry: &'a TextRegistry,
    seg: Seg,
    chara: bool,
) -> Vec<&'a TextVarDef> {
    registry
        .defs
        .iter()
        .filter(|def| {
            def.is_character_data == chara
                && (def.code & SAVE_EXTENDED) == SAVE_EXTENDED
                && if seg.kind.is_float() {
                    def.var_type == TextVarType::Float
                        && def.dimension() == seg.kind.dimension()
                } else {
                    (def.code & SEG_MASK) == seg.key
                }
        })
        .collect()
}

fn kind_of(entry: &TextEntry) -> Option<Kind> {
    Some(match entry {
        TextEntry::IntValue { .. } | TextEntry::IntArray1 { .. } => Kind::Int1,
        TextEntry::IntArray2 { .. } => Kind::Int2,
        TextEntry::IntArray3 { .. } => Kind::Int3,
        TextEntry::StrValue { .. } | TextEntry::StrArray1 { .. } => Kind::Str1,
        TextEntry::FloatValue { .. } | TextEntry::FloatArray1 { .. } => Kind::Flt1,
        TextEntry::FloatArray2 { .. } => Kind::Flt2,
        TextEntry::FloatArray3 { .. } => Kind::Flt3,
    })
}

fn by_key(block: &[TextEntry]) -> HashMap<String, &TextEntry> {
    let mut map = HashMap::new();
    for entry in block {
        map.insert(entry.key().to_uppercase(), entry);
    }
    map
}

fn value_of(entry: Option<&TextEntry>, fallback: &str) -> String {
    match entry {
        Some(TextEntry::StrValue { value, .. }) => value.clone(),
        _ => fallback.to_owned(),
    }
}

fn int_of(entry: Option<&TextEntry>) -> i64 {
    match entry {
        Some(TextEntry::IntValue { value, .. }) => *value,
        _ => 0,
    }
}

fn pad_ints(src: &[i64], n: usize) -> Vec<i64> {
    if src.len() == n {
        return src.to_vec();
    }
    let mut out = vec![0; n];
    let copy = n.min(src.len());
    out[..copy].copy_from_slice(&src[..copy]);
    out
}

fn pad_strs(src: &[String], n: usize) -> Vec<Option<String>> {
    (0..n)
        .map(|i| Some(src.get(i).cloned().unwrap_or_default()))
        .collect()
}

fn structure_error(offset: usize, message: impl Into<String>) -> SaveError {
    SaveError::new(ErrorKind::InvalidStructure, offset, message)
}

// ---------------------------------------------------------------------------
// write
// ---------------------------------------------------------------------------

pub fn write_text_default(
    data: &TextSaveData,
    registry: &TextRegistry,
) -> Result<Vec<u8>, SaveError> {
    write_text(data, registry, &TextWriteOptions::default())
}

pub fn write_text(
    data: &TextSaveData,
    registry: &TextRegistry,
    options: &TextWriteOptions,
) -> Result<Vec<u8>, SaveError> {
    let mut vars: HashMap<String, &TextEntry> = HashMap::new();
    for entry in &data.variables {
        vars.insert(entry.key().to_uppercase(), entry);
    }
    let user_vars: Vec<&TextEntry> = data
        .variables
        .iter()
        .filter(|entry| registry.def(entry.key()).is_none())
        .collect();
    let mut w = Writer::new(options.newline.clone(), options.decimal_separator);
    w.int(data.unique_code);
    w.int(data.script_version);
    match data.file_type {
        TextFileKind::Normal => {
            w.text(&data.text);
            w.int(data.characters.len() as i64);
            for block in &data.characters {
                write_character_body(&mut w, registry, block);
            }
            for slot in 0..60 {
                let entry = slot_def(registry, TextStorage::GInt1, slot)
                    .and_then(|def| vars.get(&def.name.to_uppercase()).copied());
                w.int_array1(entry);
            }
            let entry = slot_def(registry, TextStorage::GStr1, SAVESTR_SLOT)
                .and_then(|def| vars.get(&def.name.to_uppercase()).copied());
            w.str_array1(entry);
            write_classic_float_tail(&mut w, &vars);
            w.text(EMU_START);
            let csegs = chara_segs_for(options.segments, TIER_1808);
            for block in &data.characters {
                write_character_extended(&mut w, registry, block, &csegs);
            }
            for seg in var_segs() {
                write_system_segment(&mut w, registry, seg, &vars);
                w.text(SEPARATOR);
            }
            for kind in user_kinds(options.segments) {
                write_user_segment(
                    &mut w,
                    kind,
                    user_vars.iter().copied().filter(|e| kind_of(e) == Some(kind)),
                );
                w.text(SEPARATOR);
            }
        }
        TextFileKind::Global => {
            let entry = slot_def(registry, TextStorage::GInt1, GLOBAL_INT_SLOT)
                .and_then(|def| vars.get(&def.name.to_uppercase()).copied());
            w.int_array1(entry);
            let entry = slot_def(registry, TextStorage::GStr1, GLOBALS_STR_SLOT)
                .and_then(|def| vars.get(&def.name.to_uppercase()).copied());
            w.str_array1(entry);
            w.text(EMU_START);
            for kind in user_kinds(options.segments) {
                write_user_segment(
                    &mut w,
                    kind,
                    user_vars.iter().copied().filter(|e| kind_of(e) == Some(kind)),
                );
                w.text(SEPARATOR);
            }
        }
    }
    Ok(encode_text(&w.out, options.charset, options.write_bom))
}

fn write_character_body(w: &mut Writer, registry: &TextRegistry, block: &[TextEntry]) {
    let m = by_key(block);
    for slot in 0..CHARA_STR_COUNT {
        let entry = slot_def(registry, TextStorage::CStr0, slot)
            .and_then(|def| m.get(&def.name.to_uppercase()).copied());
        w.text(&value_of(entry, ""));
    }
    for slot in 0..CHARA_INT_COUNT {
        let entry = slot_def(registry, TextStorage::CInt0, slot)
            .and_then(|def| m.get(&def.name.to_uppercase()).copied());
        w.int(int_of(entry));
    }
    for _ in 0..CHARA_FLOAT_COUNT {
        w.double(0.0);
    }
    for slot in 0..CHARA_INT_ARRAY_COUNT {
        let entry = slot_def(registry, TextStorage::CInt1, slot)
            .and_then(|def| m.get(&def.name.to_uppercase()).copied());
        w.int_array1(entry);
    }
    for _ in 0..CHARA_STR_ARRAY_COUNT {
        w.str_array1(None);
    }
    for _ in 0..CHARA_FLOAT_ARRAY_COUNT {
        w.double_array1(&[]);
    }
}

fn write_character_extended(
    w: &mut Writer,
    registry: &TextRegistry,
    block: &[TextEntry],
    segs: &[Seg],
) {
    let m = by_key(block);
    for seg in segs {
        for def in matching(registry, *seg, true) {
            let entry = m.get(&def.name.to_uppercase()).copied();
            write_extended(w, entry, seg.kind);
        }
        w.text(SEPARATOR);
    }
}

fn write_system_segment(
    w: &mut Writer,
    registry: &TextRegistry,
    seg: Seg,
    vars: &HashMap<String, &TextEntry>,
) {
    for def in matching(registry, seg, false) {
        let entry = vars.get(&def.name.to_uppercase()).copied();
        write_extended(w, entry, seg.kind);
    }
}

fn write_user_segment<'a>(
    w: &mut Writer,
    kind: Kind,
    entries: impl Iterator<Item = &'a TextEntry>,
) {
    for entry in entries {
        write_extended(w, Some(entry), kind);
    }
}

fn write_classic_float_tail(w: &mut Writer, vars: &HashMap<String, &TextEntry>) {
    for slot in 0..FLOAT_SCALAR_COUNT {
        let value = SYSTEM_FLOAT_SCALAR_NAMES
            .get(slot)
            .and_then(|name| *name)
            .and_then(|name| vars.get(name))
            .and_then(|entry| match entry {
                TextEntry::FloatValue { value, .. } => Some(*value),
                _ => None,
            })
            .unwrap_or(0.0);
        w.double(value);
    }
    for _ in 0..FLOAT_ARRAY_COUNT {
        w.double_array1(&[]);
    }
}

fn write_extended(w: &mut Writer, entry: Option<&TextEntry>, kind: Kind) {
    let Some(e) = entry else { return };
    match kind {
        Kind::Str0 => {
            if let Some(s) = match e {
                TextEntry::StrValue { value, .. } => Some(value),
                _ => None,
            } {
                if !s.is_empty() {
                    w.text(&format!("{}:{}", e.key(), s));
                }
            }
        }
        Kind::Int0 => {
            if let Some(v) = match e {
                TextEntry::IntValue { value, .. } => Some(*value),
                _ => None,
            } {
                if v != 0 {
                    w.text(&format!("{}:{}", e.key(), v));
                }
            }
        }
        Kind::Str1 => {
            if let Some(values) = str1_values(e) {
                w.ext_str_array1(e.key(), &values);
            }
        }
        Kind::Int1 => {
            if let Some(values) = int1_values(e) {
                w.ext_int_array1(e.key(), &values);
            }
        }
        Kind::Str2 | Kind::Str3 => {}
        Kind::Int2 => {
            if let TextEntry::IntArray2 { dim0, dim1, values, .. } = e {
                w.ext_int_array2(e.key(), *dim0, *dim1, values);
            }
        }
        Kind::Int3 => {
            if let TextEntry::IntArray3 { dim0, dim1, dim2, values, .. } = e {
                w.ext_int_array3(e.key(), *dim0, *dim1, *dim2, values);
            }
        }
        Kind::Flt0 => {
            if let Some(v) = match e {
                TextEntry::FloatValue { value, .. } => Some(*value),
                _ => None,
            } {
                w.ext_double_scalar(e.key(), v);
            }
        }
        Kind::Flt1 => {
            if let Some(values) = float1_values(e) {
                w.ext_double_array1(e.key(), &values);
            }
        }
        Kind::Flt2 => {
            if let TextEntry::FloatArray2 { dim0, dim1, values, .. } = e {
                w.ext_double_array2(e.key(), *dim0, *dim1, values);
            }
        }
        Kind::Flt3 => {
            if let TextEntry::FloatArray3 { dim0, dim1, dim2, values, .. } = e {
                w.ext_double_array3(e.key(), *dim0, *dim1, *dim2, values);
            }
        }
    }
}

fn int1_values(e: &TextEntry) -> Option<Vec<i64>> {
    match e {
        TextEntry::IntArray1 { values, .. } => Some(values.clone()),
        TextEntry::IntValue { value, .. } => Some(vec![*value]),
        _ => None,
    }
}

fn str1_values(e: &TextEntry) -> Option<Vec<Option<String>>> {
    match e {
        TextEntry::StrArray1 { values, .. } => Some(values.clone()),
        TextEntry::StrValue { value, .. } => Some(vec![Some(value.clone())]),
        _ => None,
    }
}

fn float1_values(e: &TextEntry) -> Option<Vec<f64>> {
    match e {
        TextEntry::FloatArray1 { values, .. } => Some(values.clone()),
        TextEntry::FloatValue { value, .. } => Some(vec![*value]),
        _ => None,
    }
}

struct Writer {
    out: String,
    newline: String,
    decimal: char,
}

impl Writer {
    fn new(newline: String, decimal: char) -> Self {
        Self {
            out: String::with_capacity(1 << 16),
            newline,
            decimal,
        }
    }

    fn text(&mut self, s: &str) {
        self.out.push_str(s);
        self.out.push_str(&self.newline);
    }

    fn int(&mut self, v: i64) {
        self.text(&v.to_string());
    }

    fn double(&mut self, v: f64) {
        let s = format_double_g(v, self.decimal);
        self.text(&s);
    }

    fn double_text(&self, v: f64) -> String {
        format_double_g(v, self.decimal)
    }

    fn int_array1(&mut self, entry: Option<&TextEntry>) {
        let values: Vec<i64> = match entry {
            Some(TextEntry::IntArray1 { values, .. }) => values.clone(),
            Some(TextEntry::IntValue { value, .. }) => vec![*value],
            _ => Vec::new(),
        };
        let last = values.iter().rposition(|v| *v != 0);
        if let Some(last) = last {
            for value in &values[..=last] {
                self.int(*value);
            }
        }
        self.text(FINISHED);
    }

    fn str_array1(&mut self, entry: Option<&TextEntry>) {
        let values: Vec<Option<String>> = match entry {
            Some(TextEntry::StrArray1 { values, .. }) => values.clone(),
            Some(TextEntry::StrValue { value, .. }) => vec![Some(value.clone())],
            _ => Vec::new(),
        };
        let last = values
            .iter()
            .rposition(|v| v.as_deref().map(|s| !s.is_empty()).unwrap_or(false));
        if let Some(last) = last {
            for value in &values[..=last] {
                self.text(value.as_deref().unwrap_or(""));
            }
        }
        self.text(FINISHED);
    }

    fn double_array1(&mut self, values: &[f64]) {
        for value in values {
            self.double(*value);
        }
        self.text(FINISHED);
    }

    fn ext_int_array1(&mut self, key: &str, values: &[i64]) {
        let Some(last) = values.iter().rposition(|v| *v != 0) else { return };
        self.text(key);
        for value in &values[..=last] {
            self.int(*value);
        }
        self.text(FINISHED);
    }

    fn ext_str_array1(&mut self, key: &str, values: &[Option<String>]) {
        let last = values
            .iter()
            .rposition(|v| v.as_deref().map(|s| !s.is_empty()).unwrap_or(false));
        let Some(last) = last else { return };
        self.text(key);
        for value in &values[..=last] {
            self.text(value.as_deref().unwrap_or(""));
        }
        self.text(FINISHED);
    }

    fn ext_int_array2(&mut self, key: &str, dim0: usize, dim1: usize, values: &[i64]) {
        let mut last_row: Option<usize> = None;
        let mut last_col = vec![0usize; dim0];
        for i in 0..dim0 {
            for j in 0..dim1 {
                if values.get(i * dim1 + j).copied().unwrap_or(0) != 0 {
                    last_row = Some(i);
                    last_col[i] = j + 1;
                }
            }
        }
        let Some(last_row) = last_row else { return };
        self.text(key);
        for i in 0..=last_row {
            if last_col[i] == 0 {
                self.text("");
                continue;
            }
            let row: Vec<String> = (0..last_col[i])
                .map(|j| values.get(i * dim1 + j).copied().unwrap_or(0).to_string())
                .collect();
            self.text(&row.join(","));
        }
        self.text(FINISHED);
    }

    fn ext_int_array3(
        &mut self,
        key: &str,
        dim0: usize,
        dim1: usize,
        dim2: usize,
        values: &[i64],
    ) {
        let mut last_plane: Option<usize> = None;
        let mut plane_rows = vec![0usize; dim0];
        let mut last_col = vec![vec![0usize; dim1]; dim0];
        for i in 0..dim0 {
            for j in 0..dim1 {
                for k in 0..dim2 {
                    if values.get((i * dim1 + j) * dim2 + k).copied().unwrap_or(0) != 0 {
                        last_plane = Some(i);
                        plane_rows[i] = j + 1;
                        last_col[i][j] = k + 1;
                    }
                }
            }
        }
        let Some(last_plane) = last_plane else { return };
        self.text(key);
        for i in 0..=last_plane {
            self.text(&format!("{}{{", i));
            if plane_rows[i] == 0 {
                self.text("}");
                continue;
            }
            for j in 0..plane_rows[i] {
                if last_col[i][j] == 0 {
                    self.text("");
                    continue;
                }
                let row: Vec<String> = (0..last_col[i][j])
                    .map(|k| {
                        values
                            .get((i * dim1 + j) * dim2 + k)
                            .copied()
                            .unwrap_or(0)
                            .to_string()
                    })
                    .collect();
                self.text(&row.join(","));
            }
            self.text("}");
        }
        self.text(FINISHED);
    }

    fn ext_double_scalar(&mut self, key: &str, value: f64) {
        if value == 0.0 {
            return;
        }
        self.text(&format!("{}:{}", key, self.double_text(value)));
    }

    fn ext_double_array1(&mut self, key: &str, values: &[f64]) {
        let Some(last) = values.iter().rposition(|v| *v != 0.0) else { return };
        self.text(key);
        for value in &values[..=last] {
            let line = self.double_text(*value);
            self.text(&line);
        }
        self.text(FINISHED);
    }

    fn ext_double_array2(&mut self, key: &str, dim0: usize, dim1: usize, values: &[f64]) {
        let mut last_row: Option<usize> = None;
        let mut last_col = vec![0usize; dim0];
        for i in 0..dim0 {
            for j in 0..dim1 {
                if values.get(i * dim1 + j).copied().unwrap_or(0.0) != 0.0 {
                    last_row = Some(i);
                    last_col[i] = j + 1;
                }
            }
        }
        let Some(last_row) = last_row else { return };
        self.text(key);
        for i in 0..=last_row {
            if last_col[i] == 0 {
                self.text("");
                continue;
            }
            let row: Vec<String> = (0..last_col[i])
                .map(|j| self.double_text(values.get(i * dim1 + j).copied().unwrap_or(0.0)))
                .collect();
            self.text(&row.join(","));
        }
        self.text(FINISHED);
    }

    fn ext_double_array3(
        &mut self,
        key: &str,
        dim0: usize,
        dim1: usize,
        dim2: usize,
        values: &[f64],
    ) {
        let mut last_plane: Option<usize> = None;
        let mut plane_rows = vec![0usize; dim0];
        let mut last_col = vec![vec![0usize; dim1]; dim0];
        for i in 0..dim0 {
            for j in 0..dim1 {
                for k in 0..dim2 {
                    if values
                        .get((i * dim1 + j) * dim2 + k)
                        .copied()
                        .unwrap_or(0.0)
                        != 0.0
                    {
                        last_plane = Some(i);
                        plane_rows[i] = j + 1;
                        last_col[i][j] = k + 1;
                    }
                }
            }
        }
        let Some(last_plane) = last_plane else { return };
        self.text(key);
        for i in 0..=last_plane {
            self.text(&format!("{}{{", i));
            if plane_rows[i] == 0 {
                self.text("}");
                continue;
            }
            for j in 0..plane_rows[i] {
                if last_col[i][j] == 0 {
                    self.text("");
                    continue;
                }
                let row: Vec<String> = (0..last_col[i][j])
                    .map(|k| {
                        self.double_text(
                            values
                                .get((i * dim1 + j) * dim2 + k)
                                .copied()
                                .unwrap_or(0.0),
                        )
                    })
                    .collect();
                self.text(&row.join(","));
            }
            self.text("}");
        }
        self.text(FINISHED);
    }
}

// ---------------------------------------------------------------------------
// read
// ---------------------------------------------------------------------------

pub fn read_text_default(
    bytes: &[u8],
    registry: &TextRegistry,
    kind: TextFileKind,
) -> Result<TextSaveData, SaveError> {
    read_text(bytes, registry, kind, &TextReadOptions::default())
}

pub fn read_text(
    bytes: &[u8],
    registry: &TextRegistry,
    kind: TextFileKind,
    options: &TextReadOptions,
) -> Result<TextSaveData, SaveError> {
    let text = decode_text(bytes)?;
    let mut c = Cursor::new(&text, options.decimal_separator, options.grouping_separator);
    let unique_code = c.int64()?;
    let script_version = c.int64()?;
    match kind {
        TextFileKind::Normal => {
            let body_text = c.text()?.to_owned();
            let n = c.int64()?;
            if !(0..=MAX_CHARA).contains(&n) {
                return Err(structure_error(c.pos, format!("角色数异常：{n}")));
            }
            let mut blocks = Vec::with_capacity(n as usize);
            for _ in 0..n {
                blocks.push(read_character_body(&mut c, registry)?);
            }
            let mut variables = Vec::new();
            for slot in 0..60 {
                let def = slot_def(registry, TextStorage::GInt1, slot);
                let limit = def
                    .and_then(|d| d.dims.first().copied())
                    .unwrap_or(usize::MAX);
                let values = c.int_array1(limit)?;
                if let Some(def) = def {
                    let len = def.dims.first().copied().unwrap_or(0);
                    variables.push(TextEntry::IntArray1 {
                        key: def.name.clone(),
                        values: pad_ints(&values, len),
                    });
                }
            }
            let strings = c.str_array1()?;
            if let Some(def) = slot_def(registry, TextStorage::GStr1, SAVESTR_SLOT) {
                let len = def.dims.first().copied().unwrap_or(0);
                variables.push(TextEntry::StrArray1 {
                    key: def.name.clone(),
                    values: pad_strs(&strings, len),
                });
            }
            read_classic_float_tail(&mut c)?;
            let tier = if c.has_more() { c.seek_emu_start()? } else { None };
            if let Some(tier) = tier {
                let csegs = chara_segs_for(options.segments, tier);
                for block in &mut blocks {
                    read_character_extended(&mut c, registry, block, &csegs)?;
                }
                for seg in system_segs_for(tier) {
                    read_system_segment(&mut c, registry, seg, &mut variables)?;
                }
                if tier >= TIER_1808 {
                    for k in user_kinds(options.segments) {
                        variables.extend(read_user_segment(&mut c, k, tier)?);
                    }
                }
            }
            Ok(TextSaveData {
                file_type: TextFileKind::Normal,
                unique_code,
                script_version,
                text: body_text,
                characters: blocks,
                variables,
            })
        }
        TextFileKind::Global => {
            let mut variables = Vec::new();
            let def = slot_def(registry, TextStorage::GInt1, GLOBAL_INT_SLOT);
            let limit = def
                .and_then(|d| d.dims.first().copied())
                .unwrap_or(usize::MAX);
            let ints = c.int_array1(limit)?;
            if let Some(def) = def {
                let len = def.dims.first().copied().unwrap_or(0);
                variables.push(TextEntry::IntArray1 {
                    key: def.name.clone(),
                    values: pad_ints(&ints, len),
                });
            }
            let strings = c.str_array1()?;
            if let Some(def) = slot_def(registry, TextStorage::GStr1, GLOBALS_STR_SLOT) {
                let len = def.dims.first().copied().unwrap_or(0);
                variables.push(TextEntry::StrArray1 {
                    key: def.name.clone(),
                    values: pad_strs(&strings, len),
                });
            }
            let tier = if c.has_more() { c.seek_emu_start()? } else { None };
            if let Some(tier) = tier {
                for k in user_kinds(options.segments) {
                    variables.extend(read_user_segment(&mut c, k, tier)?);
                }
            }
            Ok(TextSaveData {
                file_type: TextFileKind::Global,
                unique_code,
                script_version,
                text: String::new(),
                characters: Vec::new(),
                variables,
            })
        }
    }
}

fn unsupported_encoding() -> SaveError {
    SaveError::new(
        ErrorKind::UnsupportedTextEncoding,
        0,
        "存档文本编码既不属严格 UTF-8 也不属严格 CP932，整文件拒读",
    )
}

/// `DetectedTextDecoder.decode` (`DetectedTextDecoder.kt:53-60`) byte-for-byte:
/// BOM sniff in the .NET `StreamReader` order (UTF-8, UTF-32LE, UTF-16LE,
/// UTF-32BE, UTF-16BE) → strict UTF-8 → strict CP932 → whole-file reject.
///
/// - UTF-8 BOM forces strict UTF-8 on the remainder; a failure there does not
///   fall through to CP932 (`DetectedTextDecoder.kt:44-45`).
/// - UTF-16/UTF-32 BOM branches use lenient decoding (bad units become
///   U+FFFD), matching `.onMalformedInput(REPLACE)` in `JvmTextCodecPort`.
fn decode_text(bytes: &[u8]) -> Result<String, SaveError> {
    if bytes.len() >= 3 && bytes[..3] == [0xEF, 0xBB, 0xBF] {
        return String::from_utf8(bytes[3..].to_vec()).map_err(|_| unsupported_encoding());
    }
    // UTF-32LE BOM must be tested before UTF-16LE: FF FE 00 00 shares the
    // two-byte FF FE prefix.
    if bytes.len() >= 4 && bytes[..4] == [0xFF, 0xFE, 0x00, 0x00] {
        return Ok(decode_utf32_lenient(&bytes[4..], false));
    }
    if bytes.len() >= 2 && bytes[..2] == [0xFF, 0xFE] {
        return Ok(decode_utf16_lenient(&bytes[2..], false));
    }
    if bytes.len() >= 4 && bytes[..4] == [0x00, 0x00, 0xFE, 0xFF] {
        return Ok(decode_utf32_lenient(&bytes[4..], true));
    }
    if bytes.len() >= 2 && bytes[..2] == [0xFE, 0xFF] {
        return Ok(decode_utf16_lenient(&bytes[2..], true));
    }
    if let Ok(text) = String::from_utf8(bytes.to_vec()) {
        return Ok(text);
    }
    let units = cp932::decode_strict(bytes).map_err(|_| unsupported_encoding())?;
    Ok(String::from_utf16_lossy(&units))
}

/// JDK UTF-16 decoder with `CodingErrorAction.REPLACE` semantics
/// (`JvmTextCodecPort.decode` lenient path). A high surrogate not followed by
/// a low surrogate consumes the following unit as well and emits a single
/// U+FFFD (JDK malformed length = 2 chars); an unpaired low surrogate emits
/// one U+FFFD; an odd trailing byte emits one U+FFFD.
fn decode_utf16_lenient(bytes: &[u8], big_endian: bool) -> String {
    let mut units = Vec::with_capacity(bytes.len() / 2);
    let mut i = 0;
    while i + 1 < bytes.len() {
        let pair = [bytes[i], bytes[i + 1]];
        units.push(if big_endian {
            u16::from_be_bytes(pair)
        } else {
            u16::from_le_bytes(pair)
        });
        i += 2;
    }
    let trailing_odd = i < bytes.len();
    let mut out = String::with_capacity(units.len() + usize::from(trailing_odd));
    let mut k = 0;
    while k < units.len() {
        let u = units[k];
        if (0xD800..=0xDBFF).contains(&u) {
            if k + 1 < units.len() {
                let low = units[k + 1];
                if (0xDC00..=0xDFFF).contains(&low) {
                    let cp = 0x10000 + (((u - 0xD800) as u32) << 10) + (low - 0xDC00) as u32;
                    if let Some(ch) = char::from_u32(cp) {
                        out.push(ch);
                    } else {
                        out.push('\u{FFFD}');
                    }
                    k += 2;
                    continue;
                }
                // High surrogate followed by a non-low unit: JDK replaces the
                // two-unit malformed sequence as one U+FFFD.
                out.push('\u{FFFD}');
                k += 2;
                continue;
            }
            out.push('\u{FFFD}');
            k += 1;
            continue;
        }
        if (0xDC00..=0xDFFF).contains(&u) {
            out.push('\u{FFFD}');
            k += 1;
            continue;
        }
        out.push(char::from_u32(u as u32).unwrap_or('\u{FFFD}'));
        k += 1;
    }
    if trailing_odd {
        out.push('\u{FFFD}');
    }
    out
}

/// JDK UTF-32 decoder with `REPLACE`: every 4-byte group that decodes above
/// U+10FFFF yields one U+FFFD; a truncated tail of 1..3 bytes yields one
/// U+FFFD. Code points in the surrogate range are represented as U+FFFD in
/// this Rust port because Rust `String` cannot hold a lone surrogate (JDK
/// emits the surrogate itself); this corner is documented as a limitation.
fn decode_utf32_lenient(bytes: &[u8], big_endian: bool) -> String {
    let mut out = String::with_capacity(bytes.len() / 4);
    let mut i = 0;
    while i + 3 < bytes.len() {
        let quad = [bytes[i], bytes[i + 1], bytes[i + 2], bytes[i + 3]];
        let cp = if big_endian {
            u32::from_be_bytes(quad)
        } else {
            u32::from_le_bytes(quad)
        };
        match char::from_u32(cp) {
            Some(ch) => out.push(ch),
            None => out.push('\u{FFFD}'),
        }
        i += 4;
    }
    if i < bytes.len() {
        out.push('\u{FFFD}');
    }
    out
}

/// `SaveTextFormat.write`'s tail (`SaveTextFormat.kt:433-435`):
/// `body = textCodec.encode(text, charset); if (!writeBom || charset != UTF8)
/// return body; return UTF8_BOM + body`.
///
/// Encoders are the lenient `TextCodecPort.encode` flavor: unmappable chars
/// become `?` for CP932 (JDK `Charset.encode` default replacement). Rust
/// `String` is always valid Unicode, so UTF-8/16/32 never hit the replacement
/// path that an unpaired surrogate would in a JVM `String`.
fn encode_text(text: &str, charset: TextCharset, write_bom: bool) -> Vec<u8> {
    match charset {
        TextCharset::Utf8 => {
            let mut out = Vec::with_capacity(text.len() + 3);
            if write_bom {
                out.extend_from_slice(&[0xEF, 0xBB, 0xBF]);
            }
            out.extend_from_slice(text.as_bytes());
            out
        }
        TextCharset::Utf8Bom => {
            let mut out = Vec::with_capacity(text.len() + 3);
            out.extend_from_slice(&[0xEF, 0xBB, 0xBF]);
            out.extend_from_slice(text.as_bytes());
            out
        }
        TextCharset::Utf16Le => {
            let mut out = Vec::with_capacity(text.len() * 2);
            for unit in text.encode_utf16() {
                out.extend_from_slice(&unit.to_le_bytes());
            }
            out
        }
        TextCharset::Utf16Be => {
            let mut out = Vec::with_capacity(text.len() * 2);
            for unit in text.encode_utf16() {
                out.extend_from_slice(&unit.to_be_bytes());
            }
            out
        }
        TextCharset::Utf32Le => {
            let mut out = Vec::with_capacity(text.len() * 4);
            for ch in text.chars() {
                out.extend_from_slice(&(ch as u32).to_le_bytes());
            }
            out
        }
        TextCharset::Utf32Be => {
            let mut out = Vec::with_capacity(text.len() * 4);
            for ch in text.chars() {
                out.extend_from_slice(&(ch as u32).to_be_bytes());
            }
            out
        }
        TextCharset::Cp932 => {
            let units: Vec<u16> = text.encode_utf16().collect();
            cp932::encode_replace(&units)
        }
    }
}

fn read_classic_float_tail(c: &mut Cursor<'_>) -> Result<(), SaveError> {
    let Some(head) = c.peek() else { return Ok(()) };
    if c.parse_double_or_null(head).is_none() {
        return Ok(());
    }
    for _ in 0..FLOAT_SCALAR_COUNT {
        c.double()?;
    }
    for _ in 0..FLOAT_ARRAY_COUNT {
        c.double_array1(0)?;
    }
    Ok(())
}

fn read_character_body(
    c: &mut Cursor<'_>,
    registry: &TextRegistry,
) -> Result<Vec<TextEntry>, SaveError> {
    let mut out = Vec::new();
    for slot in 0..CHARA_STR_COUNT {
        let s = c.text()?.to_owned();
        if let Some(def) = slot_def(registry, TextStorage::CStr0, slot) {
            out.push(TextEntry::StrValue {
                key: def.name.clone(),
                value: s,
            });
        }
    }
    for slot in 0..CHARA_INT_COUNT {
        let v = c.int64()?;
        if let Some(def) = slot_def(registry, TextStorage::CInt0, slot) {
            out.push(TextEntry::IntValue {
                key: def.name.clone(),
                value: v,
            });
        }
    }
    for _ in 0..CHARA_FLOAT_COUNT {
        c.double()?;
    }
    for slot in 0..CHARA_INT_ARRAY_COUNT {
        let def = slot_def(registry, TextStorage::CInt1, slot);
        let limit = def
            .and_then(|d| d.dims.first().copied())
            .unwrap_or(usize::MAX);
        let values = c.int_array1(limit)?;
        if let Some(def) = def {
            let len = def.dims.first().copied().unwrap_or(0);
            out.push(TextEntry::IntArray1 {
                key: def.name.clone(),
                values: pad_ints(&values, len),
            });
        }
    }
    for _ in 0..CHARA_STR_ARRAY_COUNT {
        c.str_array1()?;
    }
    for _ in 0..CHARA_FLOAT_ARRAY_COUNT {
        c.double_array1(0)?;
    }
    Ok(out)
}

fn read_character_extended(
    c: &mut Cursor<'_>,
    registry: &TextRegistry,
    block: &mut Vec<TextEntry>,
    segs: &[Seg],
) -> Result<(), SaveError> {
    for seg in segs {
        let defs = matching(registry, *seg, true);
        let entries = read_extended(c, seg.kind, Some(&defs))?;
        block.extend(entries);
    }
    Ok(())
}

fn read_system_segment(
    c: &mut Cursor<'_>,
    registry: &TextRegistry,
    seg: Seg,
    out: &mut Vec<TextEntry>,
) -> Result<(), SaveError> {
    let defs = matching(registry, seg, false);
    let entries = read_extended(c, seg.kind, Some(&defs))?;
    out.extend(entries);
    Ok(())
}

fn select_entries<T: Clone>(
    map: Vec<(String, T)>,
    defs: Option<&[&TextVarDef]>,
) -> Vec<(String, T)> {
    match defs {
        None => map,
        Some(defs) => defs
            .iter()
            .filter_map(|def| {
                map.iter()
                    .find(|(key, _)| key == &def.name)
                    .map(|(_, value)| (def.name.clone(), value.clone()))
            })
            .collect(),
    }
}

fn read_extended(
    c: &mut Cursor<'_>,
    kind: Kind,
    defs: Option<&[&TextVarDef]>,
) -> Result<Vec<TextEntry>, SaveError> {
    Ok(match kind {
        Kind::Str0 => select_entries(c.string_extended()?, defs)
            .into_iter()
            .map(|(key, value)| TextEntry::StrValue { key, value })
            .collect(),
        Kind::Int0 => select_entries(c.int_extended()?, defs)
            .into_iter()
            .map(|(key, value)| TextEntry::IntValue { key, value })
            .collect(),
        Kind::Flt0 => select_entries(c.double_extended()?, defs)
            .into_iter()
            .map(|(key, value)| TextEntry::FloatValue { key, value })
            .collect(),
        Kind::Str1 => select_entries(c.str_array_extended()?, defs)
            .into_iter()
            .map(|(key, values)| TextEntry::StrArray1 {
                key,
                values: values.into_iter().map(Some).collect(),
            })
            .collect(),
        Kind::Int1 => select_entries(c.int_array_extended()?, defs)
            .into_iter()
            .map(|(key, values)| TextEntry::IntArray1 { key, values })
            .collect(),
        Kind::Flt1 => select_entries(c.double_array_extended()?, defs)
            .into_iter()
            .map(|(key, values)| TextEntry::FloatArray1 { key, values })
            .collect(),
        Kind::Str2 | Kind::Str3 => {
            c.expect_separator_only()?;
            Vec::new()
        }
        Kind::Int2 => {
            let rows = select_entries(c.int_array2d_extended()?, defs);
            let mut out = Vec::with_capacity(rows.len());
            for (key, rows) in rows {
                let (d0, d1) = (rows.len(), rows.iter().map(Vec::len).max().unwrap_or(0));
                let total = dim_product(&key, &[d0, d1])?;
                let mut values = vec![0i64; total];
                for (i, row) in rows.iter().enumerate() {
                    for (j, value) in row.iter().enumerate() {
                        if i * d1 + j < values.len() {
                            values[i * d1 + j] = *value;
                        }
                    }
                }
                out.push(TextEntry::IntArray2 { key, dim0: d0, dim1: d1, values });
            }
            out
        }
        Kind::Flt2 => {
            let rows = select_entries(c.double_array2d_extended()?, defs);
            let mut out = Vec::with_capacity(rows.len());
            for (key, rows) in rows {
                let (d0, d1) = (rows.len(), rows.iter().map(Vec::len).max().unwrap_or(0));
                let total = dim_product(&key, &[d0, d1])?;
                let mut values = vec![0.0f64; total];
                for (i, row) in rows.iter().enumerate() {
                    for (j, value) in row.iter().enumerate() {
                        if i * d1 + j < values.len() {
                            values[i * d1 + j] = *value;
                        }
                    }
                }
                out.push(TextEntry::FloatArray2 { key, dim0: d0, dim1: d1, values });
            }
            out
        }
        Kind::Int3 => {
            let planes = select_entries(c.int_array3d_extended()?, defs);
            let mut out = Vec::with_capacity(planes.len());
            for (key, planes) in planes {
                let d0 = planes.len();
                let d1 = planes.iter().map(Vec::len).max().unwrap_or(0);
                let d2 = planes
                    .iter()
                    .flat_map(|plane| plane.iter())
                    .map(Vec::len)
                    .max()
                    .unwrap_or(0);
                let total = dim_product(&key, &[d0, d1, d2])?;
                let mut values = vec![0i64; total];
                for (i, plane) in planes.iter().enumerate() {
                    for (j, row) in plane.iter().enumerate() {
                        for (k, value) in row.iter().enumerate() {
                            let idx = (i * d1 + j) * d2 + k;
                            if idx < values.len() {
                                values[idx] = *value;
                            }
                        }
                    }
                }
                out.push(TextEntry::IntArray3 {
                    key,
                    dim0: d0,
                    dim1: d1,
                    dim2: d2,
                    values,
                });
            }
            out
        }
        Kind::Flt3 => {
            let planes = select_entries(c.double_array3d_extended()?, defs);
            let mut out = Vec::with_capacity(planes.len());
            for (key, planes) in planes {
                let d0 = planes.len();
                let d1 = planes.iter().map(Vec::len).max().unwrap_or(0);
                let d2 = planes
                    .iter()
                    .flat_map(|plane| plane.iter())
                    .map(Vec::len)
                    .max()
                    .unwrap_or(0);
                let total = dim_product(&key, &[d0, d1, d2])?;
                let mut values = vec![0.0f64; total];
                for (i, plane) in planes.iter().enumerate() {
                    for (j, row) in plane.iter().enumerate() {
                        for (k, value) in row.iter().enumerate() {
                            let idx = (i * d1 + j) * d2 + k;
                            if idx < values.len() {
                                values[idx] = *value;
                            }
                        }
                    }
                }
                out.push(TextEntry::FloatArray3 {
                    key,
                    dim0: d0,
                    dim1: d1,
                    dim2: d2,
                    values,
                });
            }
            out
        }
    })
}

fn read_user_segment(
    c: &mut Cursor<'_>,
    kind: Kind,
    tier: i32,
) -> Result<Vec<TextEntry>, SaveError> {
    if !consumed_at(kind, tier) {
        return Ok(Vec::new());
    }
    if kind.dimension() == 0 {
        return Ok(Vec::new());
    }
    read_extended(c, kind, None)
}

fn dim_product(key: &str, dims: &[usize]) -> Result<usize, SaveError> {
    let mut total: usize = 1;
    for d in dims {
        if *d > 0 && total > MAX_ARRAY_ELEMENTS / *d {
            return Err(structure_error(
                0,
                format!("{key} 的数组元素数超过上限 {MAX_ARRAY_ELEMENTS}（维度 {dims:?}）"),
            ));
        }
        total *= *d;
    }
    Ok(total)
}

fn push_if_absent<T>(vec: &mut Vec<(String, T)>, key: String, value: T) {
    if !vec.iter().any(|(existing, _)| existing == &key) {
        vec.push((key, value));
    }
}

struct Cursor<'a> {
    lines: Vec<&'a str>,
    pos: usize,
    decimal: char,
    grouping: char,
}

impl<'a> Cursor<'a> {
    fn new(text: &'a str, decimal: char, grouping: char) -> Self {
        let lines = text
            .split('\n')
            .map(|line| line.strip_suffix('\r').unwrap_or(line))
            .collect();
        Self {
            lines,
            pos: 0,
            decimal,
            grouping,
        }
    }

    fn has_more(&self) -> bool {
        self.pos < self.lines.len()
    }

    fn peek(&self) -> Option<&'a str> {
        self.lines.get(self.pos).copied()
    }

    fn text(&mut self) -> Result<&'a str, SaveError> {
        if self.pos >= self.lines.len() {
            return Err(structure_error(
                self.pos,
                format!("存档在读取字符串时意外结束（行 {}）", self.pos + 1),
            ));
        }
        let line = self.lines[self.pos];
        self.pos += 1;
        Ok(line)
    }

    fn int64(&mut self) -> Result<i64, SaveError> {
        let s = self.text()?;
        s.trim().parse::<i64>().map_err(|_| {
            structure_error(self.pos, format!("存档第 {} 行的数字不合法：\"{s}\"", self.pos))
        })
    }

    fn double(&mut self) -> Result<f64, SaveError> {
        let s = self.text()?;
        self.parse_double_or_null(s).ok_or_else(|| {
            structure_error(self.pos, format!("存档第 {} 行的数字不合法：\"{s}\"", self.pos))
        })
    }

    fn parse_double_or_null(&self, s: &str) -> Option<f64> {
        let mut t = s.trim();
        if t.is_empty() {
            return None;
        }
        match t {
            "NaN" => return Some(f64::NAN),
            "Infinity" | "+Infinity" => return Some(f64::INFINITY),
            "-Infinity" => return Some(f64::NEG_INFINITY),
            _ => {}
        }
        let mut owned;
        if self.grouping != self.decimal && t.contains(self.grouping) {
            owned = t.replace(self.grouping, "");
            t = &owned;
        }
        if self.decimal != '.' && t.contains(self.decimal) {
            owned = t.replace(self.decimal, ".");
            t = &owned;
        }
        if !is_decimal_float(t) {
            return None;
        }
        t.parse::<f64>().ok()
    }

    fn double_array1(&mut self, limit: usize) -> Result<Vec<f64>, SaveError> {
        let mut out = vec![0.0f64; limit.min(1_000_000)];
        let mut index = 0usize;
        loop {
            let s = self.text()?;
            if s == FINISHED {
                out.truncate(limit.min(out.len()));
                return Ok(out);
            }
            if index >= limit {
                index += 1;
                continue;
            }
            let value = self.parse_double_or_null(s).ok_or_else(|| {
                structure_error(self.pos, format!("存档数组项不是数字：\"{s}\""))
            })?;
            if index < out.len() {
                out[index] = value;
            } else {
                out.push(value);
            }
            index += 1;
        }
    }

    fn int_array1(&mut self, limit: usize) -> Result<Vec<i64>, SaveError> {
        let mut out = Vec::new();
        let mut index = 0usize;
        loop {
            let s = self.text()?;
            if s == FINISHED {
                return Ok(out);
            }
            if index < limit {
                let value = s
                    .trim()
                    .parse::<i64>()
                    .map_err(|_| structure_error(self.pos, format!("存档数组项不是数字：\"{s}\"")))?;
                out.push(value);
            }
            index += 1;
        }
    }

    fn str_array1(&mut self) -> Result<Vec<String>, SaveError> {
        let mut out = Vec::new();
        loop {
            let s = self.text()?;
            if s == FINISHED {
                return Ok(out);
            }
            out.push(s.to_owned());
        }
    }

    fn seek_emu_start(&mut self) -> Result<Option<i32>, SaveError> {
        while self.has_more() {
            let s = self.text()?;
            let tier = match s {
                "__EMUERA_STRAT__" => TIER_1700,
                "__EMUERA_1708_STRAT__" => TIER_1708,
                "__EMUERA_1729_STRAT__" => TIER_1729,
                "__EMUERA_1803_STRAT__" => TIER_1803,
                EMU_START => TIER_1808,
                _ => continue,
            };
            return Ok(Some(tier));
        }
        Ok(None)
    }

    fn string_extended(&mut self) -> Result<Vec<(String, String)>, SaveError> {
        let mut out = Vec::new();
        loop {
            let s = self.text()?;
            if s == FINISHED {
                return Err(structure_error(
                    self.pos,
                    format!("扩展段里出现了 {FINISHED}（存档形式不正确）"),
                ));
            }
            if s == SEPARATOR {
                return Ok(out);
            }
            let Some(idx) = s.find(':') else {
                return Err(structure_error(self.pos, format!("扩展行的键值格式不正确：\"{s}\"")));
            };
            push_if_absent(
                &mut out,
                s[..idx].to_owned(),
                s[idx + 1..].to_owned(),
            );
        }
    }

    fn int_extended(&mut self) -> Result<Vec<(String, i64)>, SaveError> {
        let mut out = Vec::new();
        loop {
            let s = self.text()?;
            if s == FINISHED {
                return Err(structure_error(
                    self.pos,
                    format!("扩展段里出现了 {FINISHED}（存档形式不正确）"),
                ));
            }
            if s == SEPARATOR {
                return Ok(out);
            }
            let Some(idx) = s.find(':') else {
                return Err(structure_error(self.pos, format!("扩展行的键值格式不正确：\"{s}\"")));
            };
            let key = &s[..idx];
            let value = s[idx + 1..].trim().parse::<i64>().map_err(|_| {
                structure_error(self.pos, format!("扩展项 {key} 的值不是数字"))
            })?;
            push_if_absent(&mut out, key.to_owned(), value);
        }
    }

    fn double_extended(&mut self) -> Result<Vec<(String, f64)>, SaveError> {
        let mut out = Vec::new();
        loop {
            let s = self.text()?.to_owned();
            if s == FINISHED {
                return Err(structure_error(
                    self.pos,
                    format!("扩展段里出现了 {FINISHED}（存档形式不正确）"),
                ));
            }
            if s == SEPARATOR {
                return Ok(out);
            }
            let Some(idx) = s.find(':') else {
                return Err(structure_error(self.pos, format!("扩展行的键值格式不正确：\"{s}\"")));
            };
            let value = self.parse_double_or_null(&s[idx + 1..]).ok_or_else(|| {
                structure_error(self.pos, format!("扩展项 {} 的值不是数字", &s[..idx]))
            })?;
            push_if_absent(&mut out, s[..idx].to_owned(), value);
        }
    }

    fn int_array_extended(&mut self) -> Result<Vec<(String, Vec<i64>)>, SaveError> {
        let mut out = Vec::new();
        loop {
            let key = self.text()?.to_owned();
            if key == FINISHED {
                return Err(structure_error(self.pos, "扩展段的数组键缺失（存档形式不正确）"));
            }
            if key == SEPARATOR {
                return Ok(out);
            }
            let mut values = Vec::new();
            loop {
                let s = self.text()?.to_owned();
                if s == SEPARATOR {
                    return Err(structure_error(
                        self.pos,
                        format!("数组项里出现了 {SEPARATOR}（存档形式不正确）"),
                    ));
                }
                if s == FINISHED {
                    break;
                }
                let value = s.trim().parse::<i64>().map_err(|_| {
                    structure_error(self.pos, format!("扩展数组项不是数字：\"{s}\""))
                })?;
                values.push(value);
            }
            push_if_absent(&mut out, key, values);
        }
    }

    fn str_array_extended(&mut self) -> Result<Vec<(String, Vec<String>)>, SaveError> {
        let mut out = Vec::new();
        loop {
            let key = self.text()?.to_owned();
            if key == FINISHED {
                return Err(structure_error(self.pos, "扩展段的数组键缺失（存档形式不正确）"));
            }
            if key == SEPARATOR {
                return Ok(out);
            }
            let mut values = Vec::new();
            loop {
                let s = self.text()?.to_owned();
                if s == SEPARATOR {
                    return Err(structure_error(
                        self.pos,
                        format!("数组项里出现了 {SEPARATOR}（存档形式不正确）"),
                    ));
                }
                if s == FINISHED {
                    break;
                }
                values.push(s);
            }
            push_if_absent(&mut out, key, values);
        }
    }

    fn double_array_extended(&mut self) -> Result<Vec<(String, Vec<f64>)>, SaveError> {
        let mut out = Vec::new();
        loop {
            let key = self.text()?.to_owned();
            if key == FINISHED {
                return Err(structure_error(self.pos, "扩展段的数组键缺失（存档形式不正确）"));
            }
            if key == SEPARATOR {
                return Ok(out);
            }
            let mut values = Vec::new();
            loop {
                let s = self.text()?.to_owned();
                if s == SEPARATOR {
                    return Err(structure_error(
                        self.pos,
                        format!("数组项里出现了 {SEPARATOR}（存档形式不正确）"),
                    ));
                }
                if s == FINISHED {
                    break;
                }
                let value = self.parse_double_or_null(&s).ok_or_else(|| {
                    structure_error(self.pos, format!("扩展数组项不是数字：\"{s}\""))
                })?;
                values.push(value);
            }
            push_if_absent(&mut out, key, values);
        }
    }

    fn int_array2d_extended(&mut self) -> Result<Vec<(String, Vec<Vec<i64>>)>, SaveError> {
        let mut out = Vec::new();
        loop {
            let key = self.text()?.to_owned();
            if key == FINISHED {
                return Err(structure_error(self.pos, "扩展段的数组键缺失（存档形式不正确）"));
            }
            if key == SEPARATOR {
                return Ok(out);
            }
            let mut rows = Vec::new();
            loop {
                let s = self.text()?.to_owned();
                if s == SEPARATOR {
                    return Err(structure_error(
                        self.pos,
                        format!("数组项里出现了 {SEPARATOR}（存档形式不正确）"),
                    ));
                }
                if s == FINISHED {
                    break;
                }
                rows.push(if s.is_empty() { Vec::new() } else { parse_csv_longs(&s, self.pos)? });
            }
            push_if_absent(&mut out, key, rows);
        }
    }

    fn double_array2d_extended(&mut self) -> Result<Vec<(String, Vec<Vec<f64>>)>, SaveError> {
        let mut out = Vec::new();
        loop {
            let key = self.text()?.to_owned();
            if key == FINISHED {
                return Err(structure_error(self.pos, "扩展段的数组键缺失（存档形式不正确）"));
            }
            if key == SEPARATOR {
                return Ok(out);
            }
            let mut rows = Vec::new();
            loop {
                let s = self.text()?.to_owned();
                if s == SEPARATOR {
                    return Err(structure_error(
                        self.pos,
                        format!("数组项里出现了 {SEPARATOR}（存档形式不正确）"),
                    ));
                }
                if s == FINISHED {
                    break;
                }
                rows.push(if s.is_empty() {
                    Vec::new()
                } else {
                    self.parse_csv_doubles(&s)?
                });
            }
            push_if_absent(&mut out, key, rows);
        }
    }

    fn int_array3d_extended(
        &mut self,
    ) -> Result<Vec<(String, Vec<Vec<Vec<i64>>>)>, SaveError> {
        let mut out = Vec::new();
        'outer: loop {
            let key = self.text()?.to_owned();
            if key == FINISHED {
                return Err(structure_error(self.pos, "扩展段的数组键缺失（存档形式不正确）"));
            }
            if key == SEPARATOR {
                return Ok(out);
            }
            let mut planes = Vec::new();
            loop {
                let s = self.text()?.to_owned();
                if s == SEPARATOR {
                    return Err(structure_error(
                        self.pos,
                        format!("数组项里出现了 {SEPARATOR}（存档形式不正确）"),
                    ));
                }
                if s == FINISHED {
                    push_if_absent(&mut out, key, planes);
                    continue 'outer;
                }
                if !s.contains('{') {
                    continue;
                }
                let mut rows = Vec::new();
                loop {
                    let row = self.text()?.to_owned();
                    if row == "}" {
                        break;
                    }
                    rows.push(if row.is_empty() {
                        Vec::new()
                    } else {
                        parse_csv_longs(&row, self.pos)?
                    });
                }
                planes.push(rows);
            }
        }
    }

    fn double_array3d_extended(
        &mut self,
    ) -> Result<Vec<(String, Vec<Vec<Vec<f64>>>)>, SaveError> {
        let mut out = Vec::new();
        'outer: loop {
            let key = self.text()?.to_owned();
            if key == FINISHED {
                return Err(structure_error(self.pos, "扩展段的数组键缺失（存档形式不正确）"));
            }
            if key == SEPARATOR {
                return Ok(out);
            }
            let mut planes = Vec::new();
            loop {
                let s = self.text()?.to_owned();
                if s == SEPARATOR {
                    return Err(structure_error(
                        self.pos,
                        format!("数组项里出现了 {SEPARATOR}（存档形式不正确）"),
                    ));
                }
                if s == FINISHED {
                    push_if_absent(&mut out, key, planes);
                    continue 'outer;
                }
                if !s.contains('{') {
                    continue;
                }
                let mut rows = Vec::new();
                loop {
                    let row = self.text()?.to_owned();
                    if row == "}" {
                        break;
                    }
                    rows.push(if row.is_empty() {
                        Vec::new()
                    } else {
                        self.parse_csv_doubles(&row)?
                    });
                }
                planes.push(rows);
            }
        }
    }

    fn parse_csv_doubles(&self, s: &str) -> Result<Vec<f64>, SaveError> {
        s.split(',')
            .map(|part| {
                self.parse_double_or_null(part).ok_or_else(|| {
                    structure_error(self.pos, format!("扩展数组项不是数字：\"{part}\""))
                })
            })
            .collect()
    }

    fn expect_separator_only(&mut self) -> Result<(), SaveError> {
        let s = self.text()?;
        if s == SEPARATOR {
            return Ok(());
        }
        if s == FINISHED {
            return Err(structure_error(self.pos, "扩展段提前结束（存档形式不正确）"));
        }
        Err(structure_error(self.pos, "文本格式不支持字符串多维变量"))
    }
}

fn parse_csv_longs(s: &str, offset: usize) -> Result<Vec<i64>, SaveError> {
    s.split(',')
        .map(|part| {
            part.trim()
                .parse::<i64>()
                .map_err(|_| structure_error(offset, format!("扩展数组项不是数字：\"{part}\"")))
        })
        .collect()
}

fn is_decimal_float(t: &str) -> bool {
    let bytes = t.as_bytes();
    let mut i = 0;
    if i < bytes.len() && (bytes[i] == b'+' || bytes[i] == b'-') {
        i += 1;
    }
    let int_start = i;
    while i < bytes.len() && bytes[i].is_ascii_digit() {
        i += 1;
    }
    let has_int = i > int_start;
    let mut has_frac = false;
    if i < bytes.len() && bytes[i] == b'.' {
        i += 1;
        let frac_start = i;
        while i < bytes.len() && bytes[i].is_ascii_digit() {
            i += 1;
        }
        has_frac = i > frac_start;
    }
    if !has_int && !has_frac {
        return false;
    }
    if i < bytes.len() && (bytes[i] == b'e' || bytes[i] == b'E') {
        i += 1;
        if i < bytes.len() && (bytes[i] == b'+' || bytes[i] == b'-') {
            i += 1;
        }
        let exp_start = i;
        while i < bytes.len() && bytes[i].is_ascii_digit() {
            i += 1;
        }
        if i == exp_start {
            return false;
        }
    }
    i == bytes.len()
}

/// `SaveTextFormat.kt:1628` `formatDoubleG`: shortest-roundtrip decimal with
/// the .NET `G` fixed/scientific threshold (-4..=16) and at least two exponent
/// digits. Rust's `LowerExp` supplies the shortest digits; tie-break parity
/// against .NET Ryu remains the documented P1 limit.
pub fn format_double_g(v: f64, decimal_separator: char) -> String {
    if v.is_nan() {
        return "NaN".to_owned();
    }
    if v.is_infinite() {
        return if v.is_sign_positive() {
            "Infinity".to_owned()
        } else {
            "-Infinity".to_owned()
        };
    }
    if v == 0.0 {
        return if v.is_sign_negative() {
            "-0".to_owned()
        } else {
            "0".to_owned()
        };
    }
    let negative = v < 0.0;
    let abs = v.abs();
    let canonical = format!("{:e}", abs);
    let (mantissa, exponent): (&str, i32) = match canonical.split_once('e') {
        Some((m, e)) => (m, e.parse().unwrap_or(0)),
        None => (canonical.as_str(), 0),
    };
    let (int_part, frac_part) = match mantissa.split_once('.') {
        Some((i, f)) => (i, f),
        None => (mantissa, ""),
    };
    let raw = format!("{}{}", int_part, frac_part);
    let raw_digits = {
        let trimmed = raw.trim_start_matches('0');
        if trimmed.is_empty() { "0" } else { trimmed }
    };
    let scale = frac_part.len() as i32 - exponent;
    let exp = raw_digits.len() as i32 - scale - 1;
    let stripped = {
        let trimmed = raw_digits.trim_end_matches('0');
        if trimmed.is_empty() { "0" } else { trimmed }
    };
    let body = if (-4..=16).contains(&exp) {
        fixed_point(stripped, exp)
    } else {
        scientific(stripped, exp)
    };
    let localized = if decimal_separator == '.' {
        body
    } else {
        body.replace('.', &decimal_separator.to_string())
    };
    if negative {
        format!("-{localized}")
    } else {
        localized
    }
}

fn fixed_point(digits: &str, exp: i32) -> String {
    if exp >= 0 {
        let int_len = (exp + 1) as usize;
        if digits.len() <= int_len {
            format!("{}{}", digits, "0".repeat(int_len - digits.len()))
        } else {
            format!("{}.{}", &digits[..int_len], &digits[int_len..])
        }
    } else {
        format!("0.{}{}", "0".repeat((-exp - 1) as usize), digits)
    }
}

fn scientific(digits: &str, exp: i32) -> String {
    let mantissa = if digits.len() == 1 {
        digits.to_owned()
    } else {
        format!("{}.{}", &digits[..1], &digits[1..])
    };
    let sign = if exp >= 0 { "+" } else { "-" };
    format!("{}E{}{:02}", mantissa, sign, exp.abs())
}
