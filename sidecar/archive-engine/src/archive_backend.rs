use anyhow::{anyhow, Result};
use serde::{Deserialize, Serialize};
use sevenz_rust2::{Archive, BlockDecoder, Password};
use std::collections::{HashMap, HashSet, VecDeque};
use std::fs::{File, OpenOptions};
use std::io::{BufWriter, Read, Seek, SeekFrom, Write};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex, OnceLock};
use std::time::{Duration, UNIX_EPOCH};
use zip::write::SimpleFileOptions;
use zip::{CompressionMethod, ZipArchive, ZipWriter};

const ZIP_HANDLE_LRU_MAX: usize = 3;
const SEVENZ_ARCHIVE_LRU_MAX: usize = 2;
const SEVENZ_SOLID_BUDGET_BYTES: usize = 48 * 1024 * 1024;
const SEVENZ_LOOKAHEAD_COUNT: usize = 6;
const SEVENZ_LOOKAHEAD_MAX_ENTRY_BYTES: usize = 16 * 1024 * 1024;
const MAX_ARCHIVE_ENTRY_BYTES: usize = 128 * 1024 * 1024;
const MAX_ARCHIVE_ENTRIES: usize = 200_000;
const MAX_ZIP_CENTRAL_DIR_BYTES: u64 = 64 * 1024 * 1024;
const MAX_SEVENZ_DECODER_MEM_KB: usize = 128 * 1024;

static ZIP_CACHE: OnceLock<Mutex<ZipHandleCache>> = OnceLock::new();
static ZIP_EVICT_CV: OnceLock<Condvar> = OnceLock::new();
static SEVENZ_SOLID_CACHE: OnceLock<Mutex<SevenZSolidCache>> = OnceLock::new();
static CBZ_TMP_SEQ: AtomicU64 = AtomicU64::new(0);
const EVICT_DRAIN_TIMEOUT: Duration = Duration::from_secs(5);

fn is_false(v: &bool) -> bool {
    !*v
}

#[derive(Debug, Serialize)]
pub struct ArchiveListResponse {
    pub ok: bool,
    #[serde(skip_serializing_if = "is_false")]
    pub rejected_limit: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub entries: Option<Vec<String>>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}

impl ArchiveListResponse {
    pub fn err(msg: String) -> Self {
        Self {
            ok: false,
            rejected_limit: false,
            entries: None,
            error: Some(msg),
        }
    }

    pub fn err_limit(msg: String) -> Self {
        Self {
            ok: false,
            rejected_limit: true,
            entries: None,
            error: Some(msg),
        }
    }
}

#[derive(Debug, Serialize)]
pub struct ArchiveReadResponse {
    pub ok: bool,
    pub found: bool,
    #[serde(skip_serializing_if = "is_false")]
    pub rejected_limit: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub byte_len: Option<u64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}

impl ArchiveReadResponse {
    pub fn ok_found(byte_len: usize) -> Self {
        Self {
            ok: true,
            found: true,
            rejected_limit: false,
            byte_len: Some(byte_len as u64),
            error: None,
        }
    }

    pub fn ok_not_found() -> Self {
        Self {
            ok: true,
            found: false,
            rejected_limit: false,
            byte_len: None,
            error: None,
        }
    }

    pub fn err(msg: String) -> Self {
        Self {
            ok: false,
            found: false,
            rejected_limit: false,
            byte_len: None,
            error: Some(msg),
        }
    }

    pub fn err_limit(msg: String) -> Self {
        Self {
            ok: false,
            found: false,
            rejected_limit: true,
            byte_len: None,
            error: Some(msg),
        }
    }
}

enum BoundedReadError {
    LimitExceeded(String),
    Io(String),
}

impl BoundedReadError {
    fn into_response(self) -> ArchiveReadResponse {
        match self {
            BoundedReadError::LimitExceeded(msg) => ArchiveReadResponse::err_limit(msg),
            BoundedReadError::Io(msg) => ArchiveReadResponse::err(msg),
        }
    }

    fn into_list_response(self) -> ArchiveListResponse {
        match self {
            BoundedReadError::LimitExceeded(msg) => ArchiveListResponse::err_limit(msg),
            BoundedReadError::Io(msg) => ArchiveListResponse::err(msg),
        }
    }
}

struct CachedZipEntry {
    archive: ZipArchive<File>,
    ordered_names: Vec<String>,
    exact_index: HashMap<String, usize>,
    norm_index: HashMap<String, usize>,
}

struct ZipCacheSlot {
    key: String,
    mtime_ms: u64,
    file_len: u64,
    entry: Arc<Mutex<CachedZipEntry>>,
}

#[derive(Default)]
struct ZipHandleCache {
    slots: Vec<ZipCacheSlot>,
    evict_gen: HashMap<String, u64>,
    global_evict_gen: u64,
    in_flight: HashMap<String, usize>,
}

fn zip_cache() -> &'static Mutex<ZipHandleCache> {
    ZIP_CACHE.get_or_init(|| Mutex::new(ZipHandleCache::default()))
}

fn zip_evict_cv() -> &'static Condvar {
    ZIP_EVICT_CV.get_or_init(Condvar::new)
}

fn release_zip_in_flight(key: &str) {
    let mut guard = zip_cache()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    if let Some(count) = guard.in_flight.get_mut(key) {
        *count = count.saturating_sub(1);
        if *count == 0 {
            guard.in_flight.remove(key);
            zip_evict_cv().notify_all();
        }
    }
}

/// RAII guard for an in-flight ZIP open before a `ZipReadLease` is constructed,
/// guaranteeing `in_flight` is decremented and eviction waiters are notified on error/panic.
struct ZipInFlightGuard {
    key: String,
    active: bool,
}

impl ZipInFlightGuard {
    fn new(key: String) -> Self {
        Self { key, active: true }
    }

    fn disarm(mut self) -> String {
        self.active = false;
        std::mem::take(&mut self.key)
    }
}

impl Drop for ZipInFlightGuard {
    fn drop(&mut self) {
        if self.active {
            release_zip_in_flight(&self.key);
        }
    }
}

/// RAII lease tracking an active ZIP reader so eviction can drain in-flight handles
/// before returning and callers never repopulate handles evicted while opening.
struct ZipReadLease {
    key: String,
    entry: Option<Arc<Mutex<CachedZipEntry>>>,
}

impl ZipReadLease {
    fn new(key: String, entry: Arc<Mutex<CachedZipEntry>>) -> Self {
        Self {
            key,
            entry: Some(entry),
        }
    }

    fn entry(&self) -> &Arc<Mutex<CachedZipEntry>> {
        self.entry
            .as_ref()
            .expect("ZipReadLease entry is always present until drop")
    }
}

impl Drop for ZipReadLease {
    fn drop(&mut self) {
        // Drop the archive handle before waking eviction waiters so Windows file locks
        // are already released when `evict_archive` returns.
        drop(self.entry.take());
        release_zip_in_flight(&self.key);
    }
}

fn cache_path_key(path: &str) -> String {
    #[cfg(windows)]
    {
        path.replace('/', "\\").to_ascii_lowercase()
    }
    #[cfg(not(windows))]
    {
        path.to_string()
    }
}

fn file_stamp(path: &Path) -> (u64, u64) {
    match std::fs::metadata(path) {
        Ok(meta) => {
            let mtime_ms = meta
                .modified()
                .ok()
                .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
                .map(|d| d.as_millis() as u64)
                .unwrap_or(0);
            (mtime_ms, meta.len())
        }
        Err(_) => (0, 0),
    }
}

fn normalize_entry_path(raw: &str) -> String {
    raw.replace('\\', "/").trim_start_matches('/').to_string()
}

const CP437_HIGH: [char; 128] = [
    'Ç', 'ü', 'é', 'â', 'ä', 'à', 'å', 'ç', 'ê', 'ë', 'è', 'ï', 'î', 'ì', 'Ä', 'Å',
    'É', 'æ', 'Æ', 'ô', 'ö', 'ò', 'û', 'ù', 'ÿ', 'Ö', 'Ü', '¢', '£', '¥', '₧', 'ƒ',
    'á', 'í', 'ó', 'ú', 'ñ', 'Ñ', 'ª', 'º', '¿', '⌐', '¬', '½', '¼', '¡', '«', '»',
    '░', '▒', '▓', '│', '┤', '╡', '╢', '╖', '╕', '╣', '║', '╗', '╝', '╜', '╛', '┐',
    '└', '┴', '┬', '├', '─', '┼', '╞', '╟', '╚', '╔', '╩', '╦', '╠', '═', '╬', '╧',
    '╨', '╤', '╥', '╙', '╘', '╒', '╓', '╫', '╪', '┘', '┌', '█', '▄', '▌', '▐', '▀',
    'α', 'ß', 'Γ', 'π', 'Σ', 'σ', 'µ', 'τ', 'Φ', 'Θ', 'Ω', 'δ', '∞', 'φ', 'ε', '∩',
    '≡', '±', '≥', '≤', '⌠', '⌡', '÷', '≈', '°', '∙', '·', '√', 'ⁿ', '²', '■', '\u{00A0}',
];

fn decode_cp437(raw_bytes: &[u8]) -> String {
    let mut out = String::with_capacity(raw_bytes.len());
    for &b in raw_bytes {
        if b.is_ascii() {
            out.push(b as char);
        } else {
            out.push(CP437_HIGH[(b - 0x80) as usize]);
        }
    }
    out
}

fn contains_cjk_or_fullwidth(s: &str) -> bool {
    s.chars().any(|c| {
        matches!(
            c as u32,
            0x3000..=0x30FF
                | 0x3400..=0x4DBF
                | 0x4E00..=0x9FFF
                | 0xF900..=0xFAFF
                | 0xFF00..=0xFFEF
        )
    })
}

/// Decode raw ZIP filename bytes while respecting UTF-8 flag (bit 11), Info-ZIP Unicode Path
/// extra fields, and valid CP437 filenames. Only falls back to GBK when `zip` decoded raw bytes
/// via CP437, UTF-8 decoding fails, and GBK decoding succeeds without replacement errors.
fn decode_zip_entry_name_with_fallback(raw_bytes: &[u8], zip_decoded: &str) -> String {
    // CONSTRAINT: If `zip` crate's decoded name differs from pure CP437 decoding of `raw_bytes`,
    // it came from UTF-8 flag (bit 11) or Unicode Path (0x7075) extra field and must be preserved.
    if zip_decoded != decode_cp437(raw_bytes) {
        return zip_decoded.to_string();
    }
    if let Ok(utf8) = std::str::from_utf8(raw_bytes) {
        return utf8.to_string();
    }
    let (decoded, _, had_errors) = encoding_rs::GBK.decode(raw_bytes);
    if !had_errors
        && !decoded
            .chars()
            .any(|c| c == '\u{FFFD}' || c.is_control() || matches!(c as u32, 0xE000..=0xF8FF))
        && contains_cjk_or_fullwidth(&decoded)
    {
        decoded.into_owned()
    } else {
        zip_decoded.to_string()
    }
}

/// Decode raw ZIP filename bytes as UTF-8 when valid, otherwise fall back to lossless GBK
/// or preserve the CP437 interpretation if GBK decoding fails.
#[cfg(test)]
fn decode_zip_entry_name(raw_bytes: &[u8]) -> String {
    let cp437 = decode_cp437(raw_bytes);
    decode_zip_entry_name_with_fallback(raw_bytes, &cp437)
}

fn format_disambiguated_entry_name(base: &str, suffix: usize) -> String {
    let split_slash = base.rfind('/').map(|pos| pos + 1).unwrap_or(0);
    let (dir, leaf) = base.split_at(split_slash);
    if let Some(dot) = leaf.rfind('.').filter(|&d| d > 0) {
        let (stem, ext) = leaf.split_at(dot);
        return format!("{}{}#{}{}", dir, stem, suffix, ext);
    }
    format!("{}{}#{}", dir, leaf, suffix)
}

fn may_be_cp437_mangled(name: &str) -> bool {
    name.chars().any(|c| {
        !c.is_ascii()
            && (c == '\u{FFFD}'
                || matches!(
                    c as u32,
                    0x0080..=0x00FF
                        | 0x0192
                        | 0x0393..=0x03C9
                        | 0x207F
                        | 0x20A7
                        | 0x2219..=0x2265
                        | 0x2310
                        | 0x2320..=0x2321
                        | 0x2500..=0x25A0
                ))
    })
}

fn read_bounded<R: Read>(
    reader: R,
    size_hint: Option<u64>,
) -> std::result::Result<Vec<u8>, BoundedReadError> {
    read_bounded_with_limit(reader, size_hint, MAX_ARCHIVE_ENTRY_BYTES)
}

fn read_bounded_with_limit<R: Read>(
    mut reader: R,
    size_hint: Option<u64>,
    max_bytes: usize,
) -> std::result::Result<Vec<u8>, BoundedReadError> {
    if let Some(hint) = size_hint {
        if hint > max_bytes as u64 {
            return Err(BoundedReadError::LimitExceeded(format!(
                "Archive entry exceeds safety limit ({} > {} bytes)",
                hint, max_bytes
            )));
        }
    }
    let cap = size_hint
        .map(|h| (h as usize).min(max_bytes).min(16 * 1024 * 1024))
        .unwrap_or(0);
    let mut out = Vec::with_capacity(cap);
    let limit = (max_bytes as u64).saturating_add(1);
    reader
        .by_ref()
        .take(limit)
        .read_to_end(&mut out)
        .map_err(|e| BoundedReadError::Io(format!("Archive entry read failed: {}", e)))?;
    if out.len() > max_bytes {
        return Err(BoundedReadError::LimitExceeded(format!(
            "Archive entry exceeds safety limit ({} bytes)",
            max_bytes
        )));
    }
    Ok(out)
}

fn is_supported_image_name(norm_path: &str) -> bool {
    if norm_path.to_ascii_lowercase().starts_with("__macosx/") {
        return false;
    }
    let leaf = norm_path.rsplit('/').next().unwrap_or("");
    if leaf.is_empty() || leaf.starts_with('.') {
        return false;
    }
    let Some(ext) = leaf.rsplit('.').next() else {
        return false;
    };
    matches!(
        ext.to_ascii_lowercase().as_str(),
        "jpg" | "jpeg" | "png" | "webp" | "bmp" | "gif" | "jxl"
    )
}

/// Three-tier optional entry match preserving root-over-subdir precedence:
/// 1) exact name match; 2) normalized full-path case-insensitive match;
/// 3) leaf filename case-insensitive match (only when target has no `/`).
fn select_optional_entry_pos<'a, I>(names: I, exact_or_suffix: &str) -> Option<usize>
where
    I: IntoIterator<Item = &'a str>,
{
    let target_lower = normalize_entry_path(exact_or_suffix).to_lowercase();
    if target_lower.is_empty() {
        return None;
    }
    let allow_leaf_match = !target_lower.contains('/');
    let mut full_ci_match: Option<usize> = None;
    let mut leaf_ci_match: Option<usize> = None;

    for (pos, raw_name) in names.into_iter().enumerate() {
        if raw_name == exact_or_suffix {
            return Some(pos);
        }
        let norm_lower = normalize_entry_path(raw_name).to_lowercase();
        if full_ci_match.is_none() && norm_lower == target_lower {
            full_ci_match = Some(pos);
        }
        if allow_leaf_match
            && leaf_ci_match.is_none()
            && norm_lower
                .rsplit('/')
                .next()
                .is_some_and(|leaf| leaf == target_lower)
        {
            leaf_ci_match = Some(pos);
        }
    }
    full_ci_match.or(leaf_ci_match)
}

/// Pre-validate ZIP End of Central Directory (and optional ZIP64 EOCD) BEFORE `ZipArchive::new`
/// allocates the full central directory table in memory.
fn precheck_zip_directory_budget(
    file: &mut File,
    max_entries: usize,
    max_cd_bytes: u64,
) -> std::result::Result<(), BoundedReadError> {
    const EOCD_SIG: [u8; 4] = [0x50, 0x4b, 0x05, 0x06];
    const ZIP64_LOCATOR_SIG: [u8; 4] = [0x50, 0x4b, 0x06, 0x07];
    const ZIP64_EOCD_SIG: [u8; 4] = [0x50, 0x4b, 0x06, 0x06];
    const MIN_EOCD_LEN: usize = 22;
    const MAX_TAIL_READ: u64 = 65_535 + MIN_EOCD_LEN as u64;

    let file_len = file
        .metadata()
        .map_err(|e| BoundedReadError::Io(format!("Failed to stat ZIP archive: {}", e)))?
        .len();
    if file_len < MIN_EOCD_LEN as u64 {
        return Ok(());
    }
    let tail_len = file_len.min(MAX_TAIL_READ) as usize;
    let tail_start = file_len - tail_len as u64;
    file.seek(SeekFrom::Start(tail_start))
        .map_err(|e| BoundedReadError::Io(format!("Failed to seek ZIP tail: {}", e)))?;
    let mut tail = vec![0u8; tail_len];
    file.read_exact(&mut tail)
        .map_err(|e| BoundedReadError::Io(format!("Failed to read ZIP tail: {}", e)))?;

    // Search backwards for the valid EOCD whose comment length matches the remaining tail bytes.
    let mut eocd_pos: Option<usize> = None;
    let mut i = tail_len.saturating_sub(MIN_EOCD_LEN);
    loop {
        if tail[i..i + 4] == EOCD_SIG {
            let comment_len = u16::from_le_bytes([tail[i + 20], tail[i + 21]]) as usize;
            if i + MIN_EOCD_LEN + comment_len == tail_len {
                eocd_pos = Some(i);
                break;
            }
        }
        if i == 0 {
            break;
        }
        i -= 1;
    }

    if let Some(pos) = eocd_pos {
        let mut total_entries = u16::from_le_bytes([tail[pos + 10], tail[pos + 11]]) as u64;
        let mut cd_size = u32::from_le_bytes([
            tail[pos + 12],
            tail[pos + 13],
            tail[pos + 14],
            tail[pos + 15],
        ]) as u64;
        let eocd_abs = tail_start + pos as u64;

        if (total_entries == 0xFFFF || cd_size == 0xFFFF_FFFF) && eocd_abs >= 20 {
            let loc_abs = eocd_abs - 20;
            let mut loc_buf = [0u8; 20];
            file.seek(SeekFrom::Start(loc_abs))
                .map_err(|e| BoundedReadError::Io(format!("Failed to seek ZIP64 locator: {}", e)))?;
            if file.read_exact(&mut loc_buf).is_ok() && loc_buf[0..4] == ZIP64_LOCATOR_SIG {
                let z64_offset = u64::from_le_bytes([
                    loc_buf[8],
                    loc_buf[9],
                    loc_buf[10],
                    loc_buf[11],
                    loc_buf[12],
                    loc_buf[13],
                    loc_buf[14],
                    loc_buf[15],
                ]);
                if z64_offset.saturating_add(56) <= file_len {
                    let mut z64_buf = [0u8; 56];
                    file.seek(SeekFrom::Start(z64_offset)).map_err(|e| {
                        BoundedReadError::Io(format!("Failed to seek ZIP64 EOCD: {}", e))
                    })?;
                    if file.read_exact(&mut z64_buf).is_ok() && z64_buf[0..4] == ZIP64_EOCD_SIG {
                        total_entries = u64::from_le_bytes([
                            z64_buf[32],
                            z64_buf[33],
                            z64_buf[34],
                            z64_buf[35],
                            z64_buf[36],
                            z64_buf[37],
                            z64_buf[38],
                            z64_buf[39],
                        ]);
                        cd_size = u64::from_le_bytes([
                            z64_buf[40],
                            z64_buf[41],
                            z64_buf[42],
                            z64_buf[43],
                            z64_buf[44],
                            z64_buf[45],
                            z64_buf[46],
                            z64_buf[47],
                        ]);
                    }
                }
            }
        }

        if total_entries > max_entries as u64 {
            return Err(BoundedReadError::LimitExceeded(format!(
                "ZIP archive entry count {} exceeds safety limit {}",
                total_entries, max_entries
            )));
        }
        if cd_size > max_cd_bytes {
            return Err(BoundedReadError::LimitExceeded(format!(
                "ZIP central directory size {} exceeds safety limit {} bytes",
                cd_size, max_cd_bytes
            )));
        }
    }

    file.seek(SeekFrom::Start(0))
        .map_err(|e| BoundedReadError::Io(format!("Failed to rewind ZIP archive: {}", e)))?;
    Ok(())
}

fn open_cached_zip_entry(path: &str) -> std::result::Result<CachedZipEntry, BoundedReadError> {
    open_cached_zip_entry_with_limits(path, MAX_ARCHIVE_ENTRIES, MAX_ZIP_CENTRAL_DIR_BYTES)
}

fn open_cached_zip_entry_with_limits(
    path: &str,
    max_entries: usize,
    max_cd_bytes: u64,
) -> std::result::Result<CachedZipEntry, BoundedReadError> {
    let mut file = File::open(path)
        .map_err(|e| BoundedReadError::Io(format!("Failed to open ZIP archive: {}", e)))?;
    precheck_zip_directory_budget(&mut file, max_entries, max_cd_bytes)?;
    let mut archive = ZipArchive::new(file)
        .map_err(|e| BoundedReadError::Io(format!("Failed to parse ZIP directory: {}", e)))?;
    let count = archive.len();
    if count > max_entries {
        return Err(BoundedReadError::LimitExceeded(format!(
            "ZIP archive entry count {} exceeds safety limit {}",
            count, max_entries
        )));
    }
    let mut ordered_names = Vec::with_capacity(count);
    let mut exact_index = HashMap::with_capacity(count);
    let mut norm_index = HashMap::with_capacity(count);
    for i in 0..count {
        // CONSTRAINT: Read Central Directory names in memory via `name_for_index` to avoid O(N) Local File Header
        // disk/SMB seeks; fall back to `by_index_raw` only when a legacy non-UTF-8 (GBK) name may have been decoded
        // by zip crate via CP437 (which maps 0x80..0xFF into Latin-1 / box-drawing / math glyphs, never CJK).
        let decoded = match archive.name_for_index(i) {
            Some(name) if !may_be_cp437_mangled(name) => {
                if name.ends_with('/') || name.ends_with('\\') {
                    continue;
                }
                name.to_string()
            }
            _ => {
                let entry = archive
                    .by_index_raw(i)
                    .map_err(|e| BoundedReadError::Io(format!("Failed to inspect ZIP entry {}: {}", i, e)))?;
                if entry.is_dir() {
                    continue;
                }
                decode_zip_entry_name_with_fallback(entry.name_raw(), entry.name())
            }
        };
        if decoded.is_empty() {
            continue;
        }
        let norm = normalize_entry_path(&decoded);
        if norm.is_empty() {
            continue;
        }
        // CONSTRAINT: Disambiguate distinct ZIP entries that collide after decoding or path
        // normalization before the file extension so image detection and exact addressing stay intact.
        let unique_name = if exact_index.contains_key(&decoded) || norm_index.contains_key(&norm) {
            let mut suffix = 1usize;
            loop {
                let candidate = format_disambiguated_entry_name(&norm, suffix);
                let candidate_norm = normalize_entry_path(&candidate);
                if !exact_index.contains_key(&candidate) && !norm_index.contains_key(&candidate_norm)
                {
                    break candidate;
                }
                suffix += 1;
            }
        } else {
            decoded.clone()
        };
        let unique_norm = normalize_entry_path(&unique_name);
        exact_index.insert(unique_name.clone(), i);
        norm_index.insert(unique_norm, i);
        exact_index.entry(decoded).or_insert(i);
        ordered_names.push(unique_name);
    }
    Ok(CachedZipEntry {
        archive,
        ordered_names,
        exact_index,
        norm_index,
    })
}

/// Two-level lock: global ZIP_CACHE mutex is held only for LRU lookup/swap;
/// disk I/O and DEFLATE decompression run under the per-archive mutex.
fn acquire_zip_entry(
    path: &str,
    mtime_ms: u64,
    file_len: u64,
) -> std::result::Result<ZipReadLease, BoundedReadError> {
    let key = cache_path_key(path);
    let (start_key_gen, start_global_gen, inflight_guard) = {
        let mut guard = zip_cache()
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        if let Some(pos) = guard
            .slots
            .iter()
            .position(|s| s.key == key && s.mtime_ms == mtime_ms && s.file_len == file_len)
        {
            let slot = guard.slots.remove(pos);
            let arc = Arc::clone(&slot.entry);
            guard.slots.push(slot);
            *guard.in_flight.entry(key.clone()).or_insert(0) += 1;
            return Ok(ZipReadLease::new(key, arc));
        }
        // Register in-flight BEFORE releasing the global cache mutex so `evict_archive`
        // waits for `open_cached_zip_entry(path)` to finish and close its file handle.
        *guard.in_flight.entry(key.clone()).or_insert(0) += 1;
        (
            guard.evict_gen.get(&key).copied().unwrap_or(0),
            guard.global_evict_gen,
            ZipInFlightGuard::new(key.clone()),
        )
    };

    // Open and index outside the global cache mutex so slow SMB I/O never blocks other archives.
    let opened = Arc::new(Mutex::new(open_cached_zip_entry(path)?));
    let mut evicted: Vec<Arc<Mutex<CachedZipEntry>>> = Vec::new();
    let winner = {
        let mut guard = zip_cache()
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        let evicted_during_open = guard.global_evict_gen != start_global_gen
            || guard.evict_gen.get(&key).copied().unwrap_or(0) != start_key_gen;
        if evicted_during_open {
            // CONSTRAINT: Do not repopulate the LRU cache if eviction ran while opening.
            opened
        } else if let Some(pos) = guard
            .slots
            .iter()
            .position(|s| s.key == key && s.mtime_ms == mtime_ms && s.file_len == file_len)
        {
            let slot = guard.slots.remove(pos);
            let existing = Arc::clone(&slot.entry);
            guard.slots.push(slot);
            evicted.push(opened);
            existing
        } else {
            let mut idx = 0;
            while idx < guard.slots.len() {
                if guard.slots[idx].key == key {
                    evicted.push(guard.slots.remove(idx).entry);
                } else {
                    idx += 1;
                }
            }
            while guard.slots.len() >= ZIP_HANDLE_LRU_MAX {
                evicted.push(guard.slots.remove(0).entry);
            }
            guard.slots.push(ZipCacheSlot {
                key: key.clone(),
                mtime_ms,
                file_len,
                entry: Arc::clone(&opened),
            });
            opened
        }
    };
    drop(evicted);
    let lease_key = inflight_guard.disarm();
    Ok(ZipReadLease::new(lease_key, winner))
}

pub fn zip_list_entries(archive_path: &str) -> ArchiveListResponse {
    let path = Path::new(archive_path);
    if !path.is_file() {
        return ArchiveListResponse::err(format!("ZIP archive not found: {}", archive_path));
    }
    let (mtime_ms, file_len) = file_stamp(path);
    let lease = match acquire_zip_entry(archive_path, mtime_ms, file_len) {
        Ok(l) => l,
        Err(e) => return e.into_list_response(),
    };
    let guard = lease
        .entry()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    ArchiveListResponse {
        ok: true,
        rejected_limit: false,
        entries: Some(guard.ordered_names.clone()),
        error: None,
    }
}

pub fn zip_read_entry(
    archive_path: &str,
    entry_name: &str,
) -> (ArchiveReadResponse, Option<Vec<u8>>) {
    let path = Path::new(archive_path);
    if !path.is_file() {
        return (
            ArchiveReadResponse::err(format!("ZIP archive not found: {}", archive_path)),
            None,
        );
    }
    let (mtime_ms, file_len) = file_stamp(path);
    let lease = match acquire_zip_entry(archive_path, mtime_ms, file_len) {
        Ok(l) => l,
        Err(e) => return (e.into_response(), None),
    };
    let mut cached = lease
        .entry()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    let norm = normalize_entry_path(entry_name);
    let Some(&idx) = cached
        .exact_index
        .get(entry_name)
        .or_else(|| cached.norm_index.get(&norm))
    else {
        return (ArchiveReadResponse::ok_not_found(), None);
    };
    let file = match cached.archive.by_index(idx) {
        Ok(f) => f,
        Err(e) => {
            return (
                ArchiveReadResponse::err(format!("ZIP entry open failed: {}", e)),
                None,
            );
        }
    };
    let size_hint = Some(file.size());
    match read_bounded(file, size_hint) {
        Ok(bytes) => (ArchiveReadResponse::ok_found(bytes.len()), Some(bytes)),
        Err(e) => (e.into_response(), None),
    }
}

pub fn zip_read_optional_entry(
    archive_path: &str,
    exact_or_suffix: &str,
) -> (ArchiveReadResponse, Option<Vec<u8>>) {
    let path = Path::new(archive_path);
    if !path.is_file() {
        return (
            ArchiveReadResponse::err(format!("ZIP archive not found: {}", archive_path)),
            None,
        );
    }
    if normalize_entry_path(exact_or_suffix).is_empty() {
        return (ArchiveReadResponse::ok_not_found(), None);
    }
    let (mtime_ms, file_len) = file_stamp(path);
    let lease = match acquire_zip_entry(archive_path, mtime_ms, file_len) {
        Ok(l) => l,
        Err(e) => return (e.into_response(), None),
    };
    let mut cached = lease
        .entry()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());

    let matched_idx = cached
        .exact_index
        .get(exact_or_suffix)
        .copied()
        .or_else(|| {
            let pos = select_optional_entry_pos(
                cached.ordered_names.iter().map(|s| s.as_str()),
                exact_or_suffix,
            )?;
            let matched_name = &cached.ordered_names[pos];
            cached.exact_index.get(matched_name).copied()
        });

    let Some(idx) = matched_idx else {
        return (ArchiveReadResponse::ok_not_found(), None);
    };
    let file = match cached.archive.by_index(idx) {
        Ok(f) => f,
        Err(e) => {
            return (
                ArchiveReadResponse::err(format!("ZIP entry open failed: {}", e)),
                None,
            );
        }
    };
    let size_hint = Some(file.size());
    match read_bounded(file, size_hint) {
        Ok(bytes) => (ArchiveReadResponse::ok_found(bytes.len()), Some(bytes)),
        Err(e) => (e.into_response(), None),
    }
}

#[derive(Debug, Deserialize)]
pub struct CbzPackEntry {
    pub name: String,
    #[serde(default)]
    pub source_path: Option<String>,
    #[serde(default)]
    pub inline_utf8: Option<String>,
    #[serde(default)]
    pub deflate: bool,
}

#[derive(Debug, Deserialize)]
pub struct CbzPackRequest {
    pub output_path: String,
    pub entries: Vec<CbzPackEntry>,
}

#[derive(Debug, Serialize)]
pub struct CbzPackResponse {
    pub ok: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub entry_count: Option<u64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub output_bytes: Option<u64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}

impl CbzPackResponse {
    pub fn err(msg: String) -> Self {
        Self {
            ok: false,
            entry_count: None,
            output_bytes: None,
            error: Some(msg),
        }
    }
}

struct SevenZSolidState {
    ordered_entries: Option<Vec<String>>,
    archive_meta: Option<Arc<Archive>>,
    cached_bytes: HashMap<String, Vec<u8>>,
    lru_order: VecDeque<String>,
    total_bytes: usize,
}

impl SevenZSolidState {
    fn new() -> Self {
        Self {
            ordered_entries: None,
            archive_meta: None,
            cached_bytes: HashMap::new(),
            lru_order: VecDeque::new(),
            total_bytes: 0,
        }
    }

    fn get_cached(&mut self, key: &str) -> Option<Vec<u8>> {
        let bytes = self.cached_bytes.get(key)?.clone();
        if let Some(pos) = self.lru_order.iter().position(|k| k == key) {
            self.lru_order.remove(pos);
        }
        self.lru_order.push_back(key.to_string());
        Some(bytes)
    }

    fn insert_cached(&mut self, key: String, bytes: Vec<u8>) {
        let len = bytes.len();
        if len > SEVENZ_SOLID_BUDGET_BYTES {
            return;
        }
        if let Some(old) = self.cached_bytes.remove(&key) {
            self.total_bytes = self.total_bytes.saturating_sub(old.len());
            if let Some(pos) = self.lru_order.iter().position(|k| k == &key) {
                self.lru_order.remove(pos);
            }
        }
        while self.total_bytes.saturating_add(len) > SEVENZ_SOLID_BUDGET_BYTES {
            let Some(oldest) = self.lru_order.pop_front() else {
                break;
            };
            if let Some(removed) = self.cached_bytes.remove(&oldest) {
                self.total_bytes = self.total_bytes.saturating_sub(removed.len());
            }
        }
        self.total_bytes = self.total_bytes.saturating_add(len);
        self.lru_order.push_back(key.clone());
        self.cached_bytes.insert(key, bytes);
    }

    fn clear(&mut self) {
        self.ordered_entries = None;
        self.archive_meta = None;
        self.cached_bytes.clear();
        self.lru_order.clear();
        self.total_bytes = 0;
    }
}

struct SevenZArchiveSlot {
    key: String,
    mtime_ms: u64,
    file_len: u64,
    generation: Arc<AtomicU64>,
    evicted: AtomicBool,
    // CONSTRAINT: Separate extraction lock from cache-state mutex so cache hits and generation preemption
    // never block behind long-running LZMA2 solid decompression.
    extract_lock: Arc<Mutex<()>>,
    state: Arc<Mutex<SevenZSolidState>>,
}

#[derive(Default)]
struct SevenZSolidCache {
    slots: Vec<Arc<SevenZArchiveSlot>>,
}

fn sevenz_solid_cache() -> &'static Mutex<SevenZSolidCache> {
    SEVENZ_SOLID_CACHE.get_or_init(|| Mutex::new(SevenZSolidCache::default()))
}

fn acquire_sevenz_slot(path: &str, mtime_ms: u64, file_len: u64) -> Arc<SevenZArchiveSlot> {
    let key = cache_path_key(path);
    let mut guard = sevenz_solid_cache()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    if let Some(pos) = guard
        .slots
        .iter()
        .position(|s| s.key == key && s.mtime_ms == mtime_ms && s.file_len == file_len)
    {
        let slot = guard.slots.remove(pos);
        let cloned = Arc::clone(&slot);
        guard.slots.push(slot);
        return cloned;
    }
    let mut idx = 0;
    while idx < guard.slots.len() {
        if guard.slots[idx].key == key {
            let old = guard.slots.remove(idx);
            old.generation.fetch_add(1, Ordering::AcqRel);
        } else {
            idx += 1;
        }
    }
    while guard.slots.len() >= SEVENZ_ARCHIVE_LRU_MAX {
        let old = guard.slots.remove(0);
        old.generation.fetch_add(1, Ordering::AcqRel);
    }
    let slot = Arc::new(SevenZArchiveSlot {
        key,
        mtime_ms,
        file_len,
        generation: Arc::new(AtomicU64::new(0)),
        evicted: AtomicBool::new(false),
        extract_lock: Arc::new(Mutex::new(())),
        state: Arc::new(Mutex::new(SevenZSolidState::new())),
    });
    guard.slots.push(Arc::clone(&slot));
    slot
}

pub fn zip_pack_cbz(spec_json: &str) -> CbzPackResponse {
    let req: CbzPackRequest = match serde_json::from_str(spec_json) {
        Ok(r) => r,
        Err(e) => return CbzPackResponse::err(format!("Invalid CBZ pack request JSON: {}", e)),
    };
    if req.output_path.trim().is_empty() {
        return CbzPackResponse::err("Empty output_path in CBZ pack request".to_string());
    }
    if req.entries.is_empty() {
        return CbzPackResponse::err("No entries specified for CBZ pack".to_string());
    }

    let out_path = Path::new(&req.output_path);
    if let Some(parent) = out_path.parent() {
        if !parent.as_os_str().is_empty() {
            if let Err(e) = std::fs::create_dir_all(parent) {
                return CbzPackResponse::err(format!(
                    "Failed to create output directory: {}",
                    e
                ));
            }
        }
    }

    // CONSTRAINT: Append unique pid+seq suffix to the full path (never `with_extension`)
    // and open with `create_new(true)` so concurrent pack calls never collide or clobber.
    let seq = CBZ_TMP_SEQ.fetch_add(1, Ordering::Relaxed);
    let mut tmp_os = out_path.as_os_str().to_os_string();
    tmp_os.push(format!(".tmp.{}.{}", std::process::id(), seq));
    let tmp_path = PathBuf::from(tmp_os);
    let pack_result = (|| -> Result<u64> {
        let tmp_file = OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&tmp_path)
            .map_err(|e| anyhow!("Failed to create temp CBZ file: {}", e))?;
        let buf_writer = BufWriter::with_capacity(256 * 1024, tmp_file);
        let mut zip = ZipWriter::new(buf_writer);
        let mut seen_names: HashSet<String> = HashSet::with_capacity(req.entries.len());
        let mut written_count: u64 = 0;

        for entry in &req.entries {
            let raw_name = entry.name.as_str();
            if raw_name.is_empty()
                || raw_name.starts_with('/')
                || raw_name.starts_with('\\')
                || raw_name.chars().any(|c| c.is_control() || c == ':')
            {
                return Err(anyhow!("Invalid CBZ entry name: {}", raw_name));
            }
            let norm_name = raw_name.replace('\\', "/");
            if norm_name
                .split('/')
                .any(|seg| seg.is_empty() || seg == "." || seg == "..")
            {
                return Err(anyhow!("Invalid CBZ entry name: {}", raw_name));
            }
            if !seen_names.insert(norm_name.to_ascii_lowercase()) {
                return Err(anyhow!("Duplicate CBZ entry name: {}", norm_name));
            }
            if entry.source_path.is_some() && entry.inline_utf8.is_some() {
                return Err(anyhow!(
                    "CBZ entry {} specifies both source_path and inline_utf8",
                    norm_name
                ));
            }
            let method = if entry.deflate {
                CompressionMethod::Deflated
            } else {
                CompressionMethod::Stored
            };
            let opts = SimpleFileOptions::default().compression_method(method);
            zip.start_file(&norm_name, opts)
                .map_err(|e| anyhow!("Failed to start CBZ entry {}: {}", norm_name, e))?;

            if let Some(ref src) = entry.source_path {
                let mut src_file = File::open(src)
                    .map_err(|e| anyhow!("Failed to open source file {}: {}", src, e))?;
                std::io::copy(&mut src_file, &mut zip)
                    .map_err(|e| anyhow!("Failed to write CBZ entry {}: {}", norm_name, e))?;
            } else if let Some(ref text) = entry.inline_utf8 {
                zip.write_all(text.as_bytes())
                    .map_err(|e| anyhow!("Failed to write inline CBZ entry {}: {}", norm_name, e))?;
            } else {
                return Err(anyhow!(
                    "CBZ entry {} missing both source_path and inline_utf8",
                    norm_name
                ));
            }
            written_count += 1;
        }

        let mut inner = zip
            .finish()
            .map_err(|e| anyhow!("Failed to finalize CBZ archive: {}", e))?;
        inner
            .flush()
            .map_err(|e| anyhow!("Failed to flush CBZ archive: {}", e))?;
        drop(inner);

        evict_archive(&req.output_path);
        // CONSTRAINT: Never pre-delete `out_path` before rename; `std::fs::rename` on Windows
        // uses `MoveFileExW(MOVEFILE_REPLACE_EXISTING)` to replace atomically without data loss.
        std::fs::rename(&tmp_path, out_path)
            .map_err(|e| anyhow!("Failed to move temp CBZ into place: {}", e))?;
        Ok(written_count)
    })();

    match pack_result {
        Ok(count) => {
            let output_bytes = std::fs::metadata(out_path).map(|m| m.len()).ok();
            CbzPackResponse {
                ok: true,
                entry_count: Some(count),
                output_bytes,
                error: None,
            }
        }
        Err(e) => {
            let _ = std::fs::remove_file(&tmp_path);
            CbzPackResponse::err(e.to_string())
        }
    }
}

fn open_sevenz_archive_with_limits(
    path: &Path,
    max_memory_kb: usize,
    max_entries: usize,
) -> std::result::Result<(Archive, File), BoundedReadError> {
    let mut file = File::open(path)
        .map_err(|e| BoundedReadError::Io(format!("Failed to open 7z archive: {}", e)))?;
    // CONSTRAINT: Always pass an explicit header/dictionary memory budget to sevenz-rust2
    // instead of unbounded defaults that can exceed desktop process budgets.
    let archive = Archive::read_with_memory_limit(&mut file, &Password::empty(), max_memory_kb)
        .map_err(|e| {
            let msg = e.to_string();
            if msg.to_ascii_lowercase().contains("memory")
                || msg.to_ascii_lowercase().contains("limit")
            {
                BoundedReadError::LimitExceeded(format!(
                    "7z archive exceeds memory budget ({} KiB): {}",
                    max_memory_kb, msg
                ))
            } else {
                BoundedReadError::Io(format!("Failed to open 7z archive: {}", msg))
            }
        })?;
    if archive.files.len() > max_entries {
        return Err(BoundedReadError::LimitExceeded(format!(
            "7z archive entry count {} exceeds safety limit {}",
            archive.files.len(),
            max_entries
        )));
    }
    Ok((archive, file))
}

fn ensure_sevenz_archive_meta(
    path: &Path,
    slot: &Arc<SevenZArchiveSlot>,
) -> std::result::Result<(Arc<Archive>, File), BoundedReadError> {
    {
        let guard = slot
            .state
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        if let Some(ref cached_arc) = guard.archive_meta {
            let file = File::open(path)
                .map_err(|e| BoundedReadError::Io(format!("Failed to open 7z archive: {}", e)))?;
            return Ok((Arc::clone(cached_arc), file));
        }
    }
    let (archive, file) =
        open_sevenz_archive_with_limits(path, MAX_SEVENZ_DECODER_MEM_KB, MAX_ARCHIVE_ENTRIES)?;
    let entries: Vec<String> = archive
        .files
        .iter()
        .filter(|f| !f.is_directory() && !f.is_anti_item)
        .map(|f| normalize_entry_path(f.name()))
        .filter(|name| !name.is_empty())
        .collect();
    let arc = Arc::new(archive);
    {
        let mut guard = slot
            .state
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        if guard.ordered_entries.is_none() {
            guard.ordered_entries = Some(entries);
        }
        guard.archive_meta = Some(Arc::clone(&arc));
    }
    Ok((arc, file))
}

pub fn sevenz_list_entries(archive_path: &str) -> ArchiveListResponse {
    let path = Path::new(archive_path);
    for _ in 0..2 {
        if !path.is_file() {
            return ArchiveListResponse::err(format!("7z archive not found: {}", archive_path));
        }
        let (mtime_ms, file_len) = file_stamp(path);
        let slot = acquire_sevenz_slot(archive_path, mtime_ms, file_len);
        if !slot.evicted.load(Ordering::Acquire) {
            let guard = slot
                .state
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            if let Some(ref cached) = guard.ordered_entries {
                return ArchiveListResponse {
                    ok: true,
                    rejected_limit: false,
                    entries: Some(cached.clone()),
                    error: None,
                };
            }
        }
        let _extract_guard = slot
            .extract_lock
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        if slot.evicted.load(Ordering::Acquire) {
            continue;
        }
        {
            let guard = slot
                .state
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            if let Some(ref cached) = guard.ordered_entries {
                return ArchiveListResponse {
                    ok: true,
                    rejected_limit: false,
                    entries: Some(cached.clone()),
                    error: None,
                };
            }
        }
        if let Err(e) = ensure_sevenz_archive_meta(path, &slot) {
            return e.into_list_response();
        }
        let guard = slot
            .state
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        return ArchiveListResponse {
            ok: true,
            rejected_limit: false,
            entries: guard.ordered_entries.clone(),
            error: None,
        };
    }
    ArchiveListResponse::err(format!("7z archive was evicted during listing: {}", archive_path))
}

pub fn sevenz_read_entry(
    archive_path: &str,
    entry_name: &str,
) -> (ArchiveReadResponse, Option<Vec<u8>>) {
    let path = Path::new(archive_path);
    let target_norm = normalize_entry_path(entry_name);
    if target_norm.is_empty() {
        if !path.is_file() {
            return (
                ArchiveReadResponse::err(format!("7z archive not found: {}", archive_path)),
                None,
            );
        }
        return (ArchiveReadResponse::ok_not_found(), None);
    }

    for _ in 0..2 {
        if !path.is_file() {
            return (
                ArchiveReadResponse::err(format!("7z archive not found: {}", archive_path)),
                None,
            );
        }
        let (mtime_ms, file_len) = file_stamp(path);
        let slot = acquire_sevenz_slot(archive_path, mtime_ms, file_len);

        // Fast path: hit in native 48 MiB solid lookahead LRU without touching disk or LZMA2.
        if !slot.evicted.load(Ordering::Acquire) {
            let mut guard = slot
                .state
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            if let Some(bytes) = guard.get_cached(&target_norm) {
                return (ArchiveReadResponse::ok_found(bytes.len()), Some(bytes));
            }
        }

        // Preempt any in-flight lookahead on this archive before waiting on extraction lock.
        let my_gen = slot.generation.fetch_add(1, Ordering::AcqRel).wrapping_add(1);
        let _extract_guard = slot
            .extract_lock
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        if slot.evicted.load(Ordering::Acquire) {
            continue;
        }
        {
            let mut guard = slot
                .state
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            if let Some(bytes) = guard.get_cached(&target_norm) {
                return (ArchiveReadResponse::ok_found(bytes.len()), Some(bytes));
            }
        }

        let (archive, mut file) = match ensure_sevenz_archive_meta(path, &slot) {
            Ok(pair) => pair,
            Err(e) => return (e.into_response(), None),
        };
        let Some(target_file_idx) = archive
            .files
            .iter()
            .position(|f| !f.is_directory() && !f.is_anti_item && normalize_entry_path(f.name()) == target_norm)
        else {
            return (ArchiveReadResponse::ok_not_found(), None);
        };

        // Empty 0-byte entries have no backing compressed block in 7z.
        let target_block_idx = archive
            .stream_map
            .file_block_index
            .get(target_file_idx)
            .copied()
            .flatten();
        let Some(block_idx) = target_block_idx else {
            if archive.files[target_file_idx].size() == 0 {
                return (ArchiveReadResponse::ok_found(0), Some(Vec::new()));
            }
            return (ArchiveReadResponse::ok_not_found(), None);
        };

        let already_cached: HashSet<String> = {
            let guard = slot
                .state
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            guard.cached_bytes.keys().cloned().collect()
        };

        let mut extracted: Option<Vec<u8>> = None;
        let mut read_err: Option<BoundedReadError> = None;
        let mut lookahead_left: usize = 0;
        let mut lookahead_items: Vec<(String, Vec<u8>)> = Vec::new();
        let mut lookahead_bytes: usize = 0;

        // CONSTRAINT: Decode ONLY the solid block containing `target_file_idx` via `BlockDecoder`,
        // skipping all unrelated preceding and subsequent solid blocks.
        let password = Password::empty();
        let block_decoder = BlockDecoder::new_with_memory_limit(
            1,
            MAX_SEVENZ_DECODER_MEM_KB,
            block_idx,
            &archive,
            &password,
            &mut file,
        );
        let loop_res = block_decoder.for_each_entries(&mut |entry, r| {
            if entry.is_directory() || entry.is_anti_item {
                return Ok(true);
            }
            let norm = normalize_entry_path(entry.name());
            if extracted.is_none() {
                if norm == target_norm {
                    match read_bounded(r, Some(entry.size())) {
                        Ok(bytes) => {
                            lookahead_bytes = lookahead_bytes.saturating_add(bytes.len());
                            extracted = Some(bytes);
                            lookahead_left = SEVENZ_LOOKAHEAD_COUNT;
                        }
                        Err(e) => {
                            read_err = Some(e);
                            return Ok(false);
                        }
                    }
                    if slot.generation.load(Ordering::Acquire) != my_gen || lookahead_left == 0 {
                        return Ok(false);
                    }
                    return Ok(true);
                }
                return Ok(true);
            }

            // Solid lookahead phase within the same block: cache next N image pages within strict budget.
            if lookahead_left == 0 || slot.generation.load(Ordering::Acquire) != my_gen {
                return Ok(false);
            }
            if !is_supported_image_name(&norm) || already_cached.contains(&norm) {
                return Ok(true);
            }
            let remaining_budget = SEVENZ_SOLID_BUDGET_BYTES.saturating_sub(lookahead_bytes);
            let entry_cap = SEVENZ_LOOKAHEAD_MAX_ENTRY_BYTES.min(remaining_budget);
            if entry_cap == 0 || entry.size() > entry_cap as u64 {
                return Ok(false);
            }
            if let Ok(bytes) = read_bounded_with_limit(r, Some(entry.size()), entry_cap) {
                if bytes.len() <= remaining_budget {
                    lookahead_bytes = lookahead_bytes.saturating_add(bytes.len());
                    lookahead_items.push((norm, bytes));
                    lookahead_left -= 1;
                    return Ok(lookahead_left > 0 && slot.generation.load(Ordering::Acquire) == my_gen);
                }
            }
            Ok(false)
        });

        if let Some(err) = read_err {
            return (err.into_response(), None);
        }
        if let Err(e) = loop_res {
            if extracted.is_none() {
                return (
                    ArchiveReadResponse::err(format!("7z extract failed: {}", e)),
                    None,
                );
            }
        }
        return if let Some(bytes) = extracted {
            let mut guard = slot
                .state
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            if bytes.len() <= SEVENZ_SOLID_BUDGET_BYTES {
                guard.insert_cached(target_norm, bytes.clone());
            }
            for (k, v) in lookahead_items {
                guard.insert_cached(k, v);
            }
            (ArchiveReadResponse::ok_found(bytes.len()), Some(bytes))
        } else {
            (ArchiveReadResponse::ok_not_found(), None)
        };
    }

    (
        ArchiveReadResponse::err(format!("7z archive was evicted during read: {}", archive_path)),
        None,
    )
}

pub fn sevenz_read_optional_entry(
    archive_path: &str,
    exact_or_suffix: &str,
) -> (ArchiveReadResponse, Option<Vec<u8>>) {
    let path = Path::new(archive_path);
    if normalize_entry_path(exact_or_suffix).is_empty() {
        if !path.is_file() {
            return (
                ArchiveReadResponse::err(format!("7z archive not found: {}", archive_path)),
                None,
            );
        }
        return (ArchiveReadResponse::ok_not_found(), None);
    }

    for _ in 0..2 {
        if !path.is_file() {
            return (
                ArchiveReadResponse::err(format!("7z archive not found: {}", archive_path)),
                None,
            );
        }
        let (mtime_ms, file_len) = file_stamp(path);
        let slot = acquire_sevenz_slot(archive_path, mtime_ms, file_len);
        let mut cached_match: Option<String> = None;
        if !slot.evicted.load(Ordering::Acquire) {
            let mut guard = slot
                .state
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            if let Some(ref cached_entries) = guard.ordered_entries {
                let Some(matched_pos) = select_optional_entry_pos(
                    cached_entries.iter().map(|s| s.as_str()),
                    exact_or_suffix,
                ) else {
                    return (ArchiveReadResponse::ok_not_found(), None);
                };
                let matched_key = cached_entries[matched_pos].clone();
                if let Some(bytes) = guard.get_cached(&matched_key) {
                    return (ArchiveReadResponse::ok_found(bytes.len()), Some(bytes));
                }
                cached_match = Some(matched_key);
            }
        }
        // CONSTRAINT: Serialize optional-entry extraction against solid page reads on the same archive
        // so metadata reads (e.g. ComicInfo.xml) never double-decompress the solid LZMA2 stream.
        let _extract_guard = slot
            .extract_lock
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        if slot.evicted.load(Ordering::Acquire) {
            continue;
        }
        if let Some(ref matched_key) = cached_match {
            let mut guard = slot
                .state
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            if let Some(bytes) = guard.get_cached(matched_key) {
                return (ArchiveReadResponse::ok_found(bytes.len()), Some(bytes));
            }
        }
        let (archive, mut file) = match ensure_sevenz_archive_meta(path, &slot) {
            Ok(pair) => pair,
            Err(e) => return (e.into_response(), None),
        };

        // CONSTRAINT: Pre-check central directory with 3-tier precedence so absent metadata
        // (e.g. ComicInfo.xml) never triggers a solid LZMA2 decompression.
        let matched_target = if let Some(key) = cached_match {
            key
        } else {
            let guard = slot
                .state
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            let Some(ref candidate_names) = guard.ordered_entries else {
                return (ArchiveReadResponse::ok_not_found(), None);
            };
            let Some(matched_pos) = select_optional_entry_pos(
                candidate_names.iter().map(|s| s.as_str()),
                exact_or_suffix,
            ) else {
                return (ArchiveReadResponse::ok_not_found(), None);
            };
            candidate_names[matched_pos].clone()
        };

        let Some(target_file_idx) = archive
            .files
            .iter()
            .position(|f| !f.is_directory() && !f.is_anti_item && normalize_entry_path(f.name()) == matched_target)
        else {
            return (ArchiveReadResponse::ok_not_found(), None);
        };
        let target_block_idx = archive
            .stream_map
            .file_block_index
            .get(target_file_idx)
            .copied()
            .flatten();
        let Some(block_idx) = target_block_idx else {
            if archive.files[target_file_idx].size() == 0 {
                let mut guard = slot
                    .state
                    .lock()
                    .unwrap_or_else(|poisoned| poisoned.into_inner());
                guard.insert_cached(matched_target, Vec::new());
                return (ArchiveReadResponse::ok_found(0), Some(Vec::new()));
            }
            return (ArchiveReadResponse::ok_not_found(), None);
        };

        let mut extracted: Option<Vec<u8>> = None;
        let mut read_err: Option<BoundedReadError> = None;
        let password = Password::empty();
        let block_decoder = BlockDecoder::new_with_memory_limit(
            1,
            MAX_SEVENZ_DECODER_MEM_KB,
            block_idx,
            &archive,
            &password,
            &mut file,
        );
        let loop_res = block_decoder.for_each_entries(&mut |entry, r| {
            if entry.is_directory() || entry.is_anti_item {
                return Ok(true);
            }
            if normalize_entry_path(entry.name()) == matched_target {
                match read_bounded(r, Some(entry.size())) {
                    Ok(bytes) => {
                        extracted = Some(bytes);
                    }
                    Err(e) => {
                        read_err = Some(e);
                    }
                }
                return Ok(false);
            }
            Ok(true)
        });
        if let Some(err) = read_err {
            return (err.into_response(), None);
        }
        if let Err(e) = loop_res {
            return (
                ArchiveReadResponse::err(format!("7z extract failed: {}", e)),
                None,
            );
        }
        return match extracted {
            Some(bytes) => {
                if bytes.len() <= SEVENZ_SOLID_BUDGET_BYTES {
                    let mut guard = slot
                        .state
                        .lock()
                        .unwrap_or_else(|poisoned| poisoned.into_inner());
                    guard.insert_cached(matched_target, bytes.clone());
                }
                (ArchiveReadResponse::ok_found(bytes.len()), Some(bytes))
            }
            None => (ArchiveReadResponse::ok_not_found(), None),
        };
    }

    (
        ArchiveReadResponse::err(format!("7z archive was evicted during read: {}", archive_path)),
        None,
    )
}

pub fn evict_archive(archive_path: &str) {
    let key = cache_path_key(archive_path);
    let evicted: Vec<Arc<Mutex<CachedZipEntry>>> = {
        let mut guard = zip_cache()
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        let gen_entry = guard.evict_gen.entry(key.clone()).or_insert(0);
        *gen_entry = gen_entry.wrapping_add(1);
        if guard.evict_gen.len() > 256 {
            let active_keys: HashSet<String> = guard
                .slots
                .iter()
                .map(|s| s.key.clone())
                .chain(guard.in_flight.keys().cloned())
                .collect();
            guard
                .evict_gen
                .retain(|k, _| k == &key || active_keys.contains(k));
        }
        let mut removed = Vec::new();
        let mut idx = 0;
        while idx < guard.slots.len() {
            if guard.slots[idx].key == key {
                removed.push(guard.slots.remove(idx).entry);
            } else {
                idx += 1;
            }
        }
        // CONSTRAINT: Drain in-flight readers for this path before returning so Windows
        // file handles are closed before callers rename or delete the archive.
        let (drained_guard, _) = zip_evict_cv()
            .wait_timeout_while(guard, EVICT_DRAIN_TIMEOUT, |g| {
                g.in_flight.get(&key).copied().unwrap_or(0) > 0
            })
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        drop(drained_guard);
        removed
    };
    drop(evicted);

    let evicted_7z: Vec<Arc<SevenZArchiveSlot>> = if let Some(mutex) = SEVENZ_SOLID_CACHE.get() {
        let mut guard = mutex
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        let mut removed = Vec::new();
        let mut idx = 0;
        while idx < guard.slots.len() {
            if guard.slots[idx].key == key {
                let slot = guard.slots.remove(idx);
                slot.generation.fetch_add(1, Ordering::AcqRel);
                removed.push(slot);
            } else {
                idx += 1;
            }
        }
        removed
    } else {
        Vec::new()
    };
    for slot in &evicted_7z {
        let _drain = slot
            .extract_lock
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        slot.evicted.store(true, Ordering::Release);
        let mut state = slot
            .state
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        state.clear();
    }
    drop(evicted_7z);
}

pub fn clear_all_archives() {
    let evicted: Vec<Arc<Mutex<CachedZipEntry>>> = {
        let mut guard = zip_cache()
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        guard.global_evict_gen = guard.global_evict_gen.wrapping_add(1);
        let removed: Vec<Arc<Mutex<CachedZipEntry>>> =
            guard.slots.drain(..).map(|s| s.entry).collect();
        let (drained_guard, _) = zip_evict_cv()
            .wait_timeout_while(guard, EVICT_DRAIN_TIMEOUT, |g| !g.in_flight.is_empty())
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        drop(drained_guard);
        removed
    };
    drop(evicted);

    let evicted_7z: Vec<Arc<SevenZArchiveSlot>> = if let Some(mutex) = SEVENZ_SOLID_CACHE.get() {
        let mut guard = mutex
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        let removed = std::mem::take(&mut guard.slots);
        for slot in &removed {
            slot.generation.fetch_add(1, Ordering::AcqRel);
        }
        removed
    } else {
        Vec::new()
    };
    for slot in &evicted_7z {
        let _drain = slot
            .extract_lock
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        slot.evicted.store(true, Ordering::Release);
        let mut state = slot
            .state
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        state.clear();
    }
    drop(evicted_7z);
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Write;
    use zip::write::SimpleFileOptions;
    use zip::ZipWriter;

    fn make_temp_dir(tag: &str) -> std::path::PathBuf {
        let dir = std::env::temp_dir().join(format!(
            "gamanga-archive-test-{}-{}",
            tag,
            std::process::id()
        ));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        dir
    }

    #[test]
    fn zip_list_read_optional_and_evict_roundtrip() {
        let dir = make_temp_dir("roundtrip");
        let zip_path = dir.join("sample.cbz");
        {
            let file = File::create(&zip_path).unwrap();
            let mut writer = ZipWriter::new(file);
            let opts = SimpleFileOptions::default();
            writer.start_file("ch1/001.png", opts).unwrap();
            writer.write_all(&[1u8, 2, 3, 4]).unwrap();
            writer.start_file("empty.txt", opts).unwrap();
            // 0-byte entry
            writer.start_file("ch1/ComicInfo.xml", opts).unwrap();
            writer
                .write_all(b"<ComicInfo><Title>Subdir</Title></ComicInfo>")
                .unwrap();
            writer.start_file("comicinfo.xml", opts).unwrap();
            writer
                .write_all(b"<ComicInfo><Title>Root</Title></ComicInfo>")
                .unwrap();
            writer.finish().unwrap();
        }
        let path_str = zip_path.to_string_lossy().to_string();
        let list = zip_list_entries(&path_str);
        assert!(list.ok);
        assert_eq!(list.entries.unwrap().len(), 4);

        let (r1, b1) = zip_read_entry(&path_str, "ch1/001.png");
        assert!(r1.ok && r1.found);
        assert_eq!(b1.unwrap(), vec![1u8, 2, 3, 4]);

        // 0-byte entry must return ok + found with empty Vec.
        let (r_empty, b_empty) = zip_read_entry(&path_str, "empty.txt");
        assert!(r_empty.ok && r_empty.found && r_empty.byte_len == Some(0));
        assert_eq!(b_empty.unwrap().len(), 0);

        // Root comicinfo.xml must win over earlier ch1/ComicInfo.xml.
        let (r2, b2) = zip_read_optional_entry(&path_str, "ComicInfo.xml");
        assert!(r2.ok && r2.found);
        assert!(String::from_utf8_lossy(&b2.unwrap()).contains("<Title>Root</Title>"));

        let (r3, b3) = zip_read_optional_entry(&path_str, "missing.xml");
        assert!(r3.ok && !r3.found && b3.is_none());

        // Case-variant eviction on Windows must still release handle so removal succeeds.
        evict_archive(&path_str.to_uppercase());
        std::fs::remove_file(&zip_path).unwrap();
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn zip_lru_eviction_releases_oldest_handle() {
        let dir = make_temp_dir("lru");
        let mut paths = Vec::new();
        for i in 0..4 {
            let p = dir.join(format!("book_{}.cbz", i));
            let file = File::create(&p).unwrap();
            let mut writer = ZipWriter::new(file);
            writer
                .start_file("001.jpg", SimpleFileOptions::default())
                .unwrap();
            writer.write_all(&[i as u8; 8]).unwrap();
            writer.finish().unwrap();
            let s = p.to_string_lossy().to_string();
            assert!(zip_list_entries(&s).ok);
            paths.push(p);
        }
        // book_0.cbz must have been evicted by LRU (capacity 3) so deletion succeeds without explicit evict.
        std::fs::remove_file(&paths[0]).unwrap();
        clear_all_archives();
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn gbk_zip_archive_list_and_read_roundtrip() {
        let dir = make_temp_dir("gbk");
        let zip_path = dir.join("legacy_gbk.cbz");
        let (gbk_encoded, _, had_err) = encoding_rs::GBK.encode("第01话/01.jpg");
        assert!(!had_err);
        // "第"(2) + "01"(2) + "话"(2) + "/"(1) + "01"(2) + ".jpg"(4) = 13 bytes -> use 13-byte placeholder.
        let placeholder13 = b"AAAAAAAAA.jpg"; // 13 bytes
        assert_eq!(gbk_encoded.len(), placeholder13.len());
        {
            let mut buf = std::io::Cursor::new(Vec::<u8>::new());
            {
                let mut writer = ZipWriter::new(&mut buf);
                writer
                    .start_file(
                        std::str::from_utf8(placeholder13).unwrap(),
                        SimpleFileOptions::default(),
                    )
                    .unwrap();
                writer.write_all(b"GBK_IMAGE_BYTES").unwrap();
                writer.finish().unwrap();
            }
            let mut raw = buf.into_inner();
            // Patch both local header and central directory filename bytes to raw GBK bytes.
            let mut replaced = 0usize;
            for pos in 0..=raw.len().saturating_sub(placeholder13.len()) {
                if &raw[pos..pos + placeholder13.len()] == placeholder13 {
                    raw[pos..pos + placeholder13.len()].copy_from_slice(&gbk_encoded);
                    replaced += 1;
                }
            }
            assert_eq!(replaced, 2);
            std::fs::write(&zip_path, &raw).unwrap();
        }

        let path_str = zip_path.to_string_lossy().to_string();
        let list = zip_list_entries(&path_str);
        assert!(list.ok);
        let entries = list.entries.unwrap();
        assert_eq!(entries, vec!["第01话/01.jpg".to_string()]);

        let (read_resp, bytes) = zip_read_entry(&path_str, &entries[0]);
        assert!(read_resp.ok && read_resp.found);
        assert_eq!(bytes.unwrap(), b"GBK_IMAGE_BYTES");

        evict_archive(&path_str);
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn gbk_filename_fallback_decodes_cjk_names() {
        let (gbk_bytes, _, _) = encoding_rs::GBK.encode("第01话/封面.jpg");
        assert_eq!(decode_zip_entry_name(&gbk_bytes), "第01话/封面.jpg");
        assert_eq!(
            decode_zip_entry_name("第02话/001.png".as_bytes()),
            "第02话/001.png"
        );
        // Valid CP437 bytes that fail GBK decoding must keep their CP437 characters.
        assert_eq!(decode_zip_entry_name(b"caf\x82/01.jpg"), "café/01.jpg");
        // Respect Info-ZIP Unicode Path extra field when zip_decoded differs from CP437(raw_bytes).
        assert_eq!(
            decode_zip_entry_name_with_fallback(b"cafe/01.jpg", "café_extra/01.jpg"),
            "café_extra/01.jpg"
        );
    }

    #[test]
    fn cp437_utf8_and_gbk_zip_entries_preserve_distinct_names_and_bytes() {
        let dir = make_temp_dir("cp437-utf8-gbk");
        let zip_path = dir.join("mixed_encoding.cbz");
        let (gbk_encoded, _, had_err) = encoding_rs::GBK.encode("第01话/01.jpg");
        assert!(!had_err);
        let ph_cp1 = b"CP437A0.jpg"; // 11 bytes -> b"caf\x82/01.jpg" ("café/01.jpg")
        let ph_cp2 = b"CP437B0.jpg"; // 11 bytes -> b"caf\x85/01.jpg" ("cafà/01.jpg")
        let ph_gbk = b"GBKNAME01.jpg"; // 13 bytes -> GBK "第01话/01.jpg"
        let raw_cp1 = b"caf\x82/01.jpg";
        let raw_cp2 = b"caf\x85/01.jpg";
        assert_eq!(raw_cp1.len(), ph_cp1.len());
        assert_eq!(raw_cp2.len(), ph_cp2.len());
        assert_eq!(gbk_encoded.len(), ph_gbk.len());

        {
            let mut buf = std::io::Cursor::new(Vec::<u8>::new());
            {
                let mut writer = ZipWriter::new(&mut buf);
                let opts = SimpleFileOptions::default().compression_method(CompressionMethod::Stored);
                writer.start_file("café_utf8/01.jpg", opts).unwrap();
                writer.write_all(b"UTF8_CAFE_BYTES").unwrap();
                writer
                    .start_file(std::str::from_utf8(ph_cp1).unwrap(), opts)
                    .unwrap();
                writer.write_all(b"CP437_E_ACUTE").unwrap();
                writer
                    .start_file(std::str::from_utf8(ph_cp2).unwrap(), opts)
                    .unwrap();
                writer.write_all(b"CP437_A_GRAVE").unwrap();
                writer
                    .start_file(std::str::from_utf8(ph_gbk).unwrap(), opts)
                    .unwrap();
                writer.write_all(b"GBK_CHAPTER_01").unwrap();
                writer.finish().unwrap();
            }
            let mut raw = buf.into_inner();
            for (needle, replacement) in [
                (ph_cp1.as_slice(), raw_cp1.as_slice()),
                (ph_cp2.as_slice(), raw_cp2.as_slice()),
                (ph_gbk.as_slice(), gbk_encoded.as_ref()),
            ] {
                let mut replaced = 0usize;
                for pos in 0..=raw.len().saturating_sub(needle.len()) {
                    if &raw[pos..pos + needle.len()] == needle {
                        raw[pos..pos + needle.len()].copy_from_slice(replacement);
                        replaced += 1;
                    }
                }
                assert_eq!(replaced, 2);
            }
            std::fs::write(&zip_path, &raw).unwrap();
        }

        let path_str = zip_path.to_string_lossy().to_string();
        let list = zip_list_entries(&path_str);
        assert!(list.ok, "list failed: {:?}", list.error);
        let entries = list.entries.unwrap();
        assert_eq!(
            entries,
            vec![
                "café_utf8/01.jpg".to_string(),
                "café/01.jpg".to_string(),
                "cafà/01.jpg".to_string(),
                "第01话/01.jpg".to_string(),
            ]
        );

        let expected: [(&str, &[u8]); 4] = [
            ("café_utf8/01.jpg", b"UTF8_CAFE_BYTES"),
            ("café/01.jpg", b"CP437_E_ACUTE"),
            ("cafà/01.jpg", b"CP437_A_GRAVE"),
            ("第01话/01.jpg", b"GBK_CHAPTER_01"),
        ];
        for (name, expected_bytes) in expected {
            let (resp, bytes) = zip_read_entry(&path_str, name);
            assert!(resp.ok && resp.found, "missing {}", name);
            assert_eq!(bytes.unwrap(), expected_bytes, "wrong bytes for {}", name);
        }

        evict_archive(&path_str);
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn colliding_zip_entries_after_decode_or_normalization_return_distinct_bytes() {
        let dir = make_temp_dir("zip-collision");
        let zip_path = dir.join("colliding.cbz");
        let (gbk_encoded, _, had_err) = encoding_rs::GBK.encode("第01话/01.jpg");
        assert!(!had_err);
        let ph_gbk = b"GBKCOLL01.jpg"; // 13 bytes
        let ph_slash = b"ch2/02.jpg"; // 10 bytes -> patched to b"ch2\\01.jpg"
        let raw_backslash = b"ch2\\01.jpg";
        assert_eq!(gbk_encoded.len(), ph_gbk.len());
        assert_eq!(raw_backslash.len(), ph_slash.len());

        {
            let mut buf = std::io::Cursor::new(Vec::<u8>::new());
            {
                let mut writer = ZipWriter::new(&mut buf);
                let opts = SimpleFileOptions::default().compression_method(CompressionMethod::Stored);
                writer.start_file("第01话/01.jpg", opts).unwrap();
                writer.write_all(b"PAGE_UTF8_FIRST").unwrap();
                writer
                    .start_file(std::str::from_utf8(ph_gbk).unwrap(), opts)
                    .unwrap();
                writer.write_all(b"PAGE_GBK_SECOND").unwrap();
                writer.start_file("ch2/01.jpg", opts).unwrap();
                writer.write_all(b"PAGE_SLASH_FIRST").unwrap();
                writer
                    .start_file(std::str::from_utf8(ph_slash).unwrap(), opts)
                    .unwrap();
                writer.write_all(b"PAGE_BACKSLASH_SECOND").unwrap();
                writer.finish().unwrap();
            }
            let mut raw = buf.into_inner();
            for (needle, replacement) in [
                (ph_gbk.as_slice(), gbk_encoded.as_ref()),
                (ph_slash.as_slice(), raw_backslash.as_slice()),
            ] {
                let mut replaced = 0usize;
                for pos in 0..=raw.len().saturating_sub(needle.len()) {
                    if &raw[pos..pos + needle.len()] == needle {
                        raw[pos..pos + needle.len()].copy_from_slice(replacement);
                        replaced += 1;
                    }
                }
                assert_eq!(replaced, 2);
            }
            std::fs::write(&zip_path, &raw).unwrap();
        }

        let path_str = zip_path.to_string_lossy().to_string();
        let list = zip_list_entries(&path_str);
        assert!(list.ok, "list failed: {:?}", list.error);
        let entries = list.entries.unwrap();
        assert_eq!(entries.len(), 4);
        let unique_set: HashSet<&String> = entries.iter().collect();
        assert_eq!(unique_set.len(), 4, "colliding entries must receive unique names: {:?}", entries);
        assert!(
            entries.iter().all(|name| is_supported_image_name(&normalize_entry_path(name))),
            "disambiguated names must remain valid image names: {:?}",
            entries
        );

        let expected_payloads: [&[u8]; 4] = [
            b"PAGE_UTF8_FIRST",
            b"PAGE_GBK_SECOND",
            b"PAGE_SLASH_FIRST",
            b"PAGE_BACKSLASH_SECOND",
        ];
        for (entry_name, expected_bytes) in entries.iter().zip(expected_payloads) {
            let (resp, bytes) = zip_read_entry(&path_str, entry_name);
            assert!(resp.ok && resp.found, "missing {}", entry_name);
            assert_eq!(bytes.unwrap(), expected_bytes, "cross-page mismatch for {}", entry_name);
        }

        evict_archive(&path_str);
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn zip_pack_cbz_roundtrip_and_path_traversal_guard() {
        let dir = make_temp_dir("cbz-pack");
        let img1 = dir.join("001.jpg");
        let img2 = dir.join("002.png");
        std::fs::write(&img1, b"JPEG_BYTES_001").unwrap();
        std::fs::write(&img2, b"PNG_BYTES_002").unwrap();
        let out_cbz = dir.join("exported.cbz");

        let spec = serde_json::json!({
            "output_path": out_cbz.to_string_lossy(),
            "entries": [
                { "name": "001.jpg", "source_path": img1.to_string_lossy(), "deflate": false },
                { "name": "002.png", "source_path": img2.to_string_lossy(), "deflate": false },
                { "name": "ComicInfo.xml", "inline_utf8": "<ComicInfo><Title>Test</Title></ComicInfo>", "deflate": true }
            ]
        });
        let resp = zip_pack_cbz(&spec.to_string());
        assert!(resp.ok, "pack failed: {:?}", resp.error);
        assert_eq!(resp.entry_count, Some(3));
        assert!(resp.output_bytes.unwrap_or(0) > 0);

        let cbz_str = out_cbz.to_string_lossy().to_string();
        let list = zip_list_entries(&cbz_str);
        assert!(list.ok);
        assert_eq!(
            list.entries.unwrap(),
            vec!["001.jpg", "002.png", "ComicInfo.xml"]
        );
        let (r1, b1) = zip_read_entry(&cbz_str, "001.jpg");
        assert!(r1.ok && r1.found);
        assert_eq!(b1.unwrap(), b"JPEG_BYTES_001");
        let (r3, b3) = zip_read_optional_entry(&cbz_str, "comicinfo.xml");
        assert!(r3.ok && r3.found);
        assert!(String::from_utf8_lossy(&b3.unwrap()).contains("<Title>Test</Title>"));

        // Path traversal, drive letter, absolute path, and duplicate entries must be rejected.
        for bad_name in ["../evil.txt", "C:\\evil.txt", "D:/evil.txt", "/abs.txt"] {
            let bad_spec = serde_json::json!({
                "output_path": dir.join("bad.cbz").to_string_lossy(),
                "entries": [
                    { "name": bad_name, "inline_utf8": "nope", "deflate": true }
                ]
            });
            let bad_resp = zip_pack_cbz(&bad_spec.to_string());
            assert!(!bad_resp.ok, "should reject {}", bad_name);
        }
        let dup_spec = serde_json::json!({
            "output_path": dir.join("dup.cbz").to_string_lossy(),
            "entries": [
                { "name": "001.jpg", "inline_utf8": "a", "deflate": false },
                { "name": "001.JPG", "inline_utf8": "b", "deflate": false }
            ]
        });
        assert!(!zip_pack_cbz(&dup_spec.to_string()).ok);

        evict_archive(&cbz_str);
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn sevenz_solid_lookahead_and_evict_roundtrip() {
        let dir = make_temp_dir("sevenz-solid");
        let src_dir = dir.join("pages");
        std::fs::create_dir_all(&src_dir).unwrap();
        for i in 1..=8 {
            std::fs::write(
                src_dir.join(format!("{:03}.jpg", i)),
                format!("PAGE_DATA_{:03}", i).as_bytes(),
            )
            .unwrap();
        }
        let archive_path = dir.join("solid.cb7");
        sevenz_rust2::compress_to_path(&src_dir, &archive_path).unwrap();
        let path_str = archive_path.to_string_lossy().to_string();

        let list = sevenz_list_entries(&path_str);
        assert!(list.ok, "7z list failed: {:?}", list.error);
        let entries = list.entries.unwrap();
        assert_eq!(entries.len(), 8);

        // First read populates entry 0 + lookahead cache for subsequent entries.
        let (r1, b1) = sevenz_read_entry(&path_str, "001.jpg");
        assert!(r1.ok && r1.found);
        assert_eq!(b1.unwrap(), b"PAGE_DATA_001");

        // Subsequent sequential reads should hit the native solid lookahead cache cleanly.
        for i in 2..=8 {
            let name = format!("{:03}.jpg", i);
            let (r, b) = sevenz_read_entry(&path_str, &name);
            assert!(r.ok && r.found, "missing {}", name);
            assert_eq!(b.unwrap(), format!("PAGE_DATA_{:03}", i).as_bytes());
        }

        let (rm, bm) = sevenz_read_entry(&path_str, "999.jpg");
        assert!(rm.ok && !rm.found && bm.is_none());

        evict_archive(&path_str);
        std::fs::remove_file(&archive_path).unwrap();
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn sevenz_concurrent_page_and_optional_metadata_read_roundtrip() {
        let dir = make_temp_dir("sevenz-concurrent-opt");
        let src_dir = dir.join("pages");
        std::fs::create_dir_all(&src_dir).unwrap();
        std::fs::write(src_dir.join("ComicInfo.xml"), b"<ComicInfo><Title>Test</Title></ComicInfo>").unwrap();
        for i in 1..=12 {
            std::fs::write(
                src_dir.join(format!("{:03}.jpg", i)),
                format!("SOLID_PAGE_{:03}", i).as_bytes(),
            )
            .unwrap();
        }
        let archive_path = dir.join("solid_meta.cb7");
        sevenz_rust2::compress_to_path(&src_dir, &archive_path).unwrap();
        let path_str = archive_path.to_string_lossy().to_string();

        let p1 = path_str.clone();
        let p2 = path_str.clone();
        let h1 = std::thread::spawn(move || {
            for i in 1..=12 {
                let name = format!("{:03}.jpg", i);
                let (r, b) = sevenz_read_entry(&p1, &name);
                assert!(r.ok && r.found, "missing {}", name);
                assert_eq!(b.unwrap(), format!("SOLID_PAGE_{:03}", i).as_bytes());
            }
        });
        let h2 = std::thread::spawn(move || {
            for _ in 0..4 {
                let (r, b) = sevenz_read_optional_entry(&p2, "ComicInfo.xml");
                assert!(r.ok && r.found);
                assert_eq!(b.unwrap(), b"<ComicInfo><Title>Test</Title></ComicInfo>");
            }
        });
        h1.join().unwrap();
        h2.join().unwrap();

        evict_archive(&path_str);
        std::fs::remove_file(&archive_path).unwrap();
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn zip_precheck_rejects_excess_entries_and_central_dir_bytes() {
        let dir = make_temp_dir("zip-precheck-budget");
        let archive_path = dir.join("sample.cbz");
        {
            let f = File::create(&archive_path).unwrap();
            let mut zw = ZipWriter::new(f);
            let opts = SimpleFileOptions::default().compression_method(CompressionMethod::Stored);
            for i in 0..5 {
                zw.start_file(format!("page_{:03}.jpg", i), opts).unwrap();
                zw.write_all(b"DATA").unwrap();
            }
            zw.finish().unwrap();
        }
        let mut f = File::open(&archive_path).unwrap();
        assert!(matches!(
            precheck_zip_directory_budget(&mut f, 3, 1024 * 1024),
            Err(BoundedReadError::LimitExceeded(_))
        ));
        assert!(matches!(
            precheck_zip_directory_budget(&mut f, 100, 64),
            Err(BoundedReadError::LimitExceeded(_))
        ));
        assert!(precheck_zip_directory_budget(&mut f, 100, 1024 * 1024).is_ok());

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn sevenz_multi_block_read_skips_unrelated_blocks_and_caches_metadata() {
        let dir = make_temp_dir("sevenz-multiblock");
        let archive_path = dir.join("multiblock.cb7");
        {
            let mut sz = sevenz_rust2::ArchiveWriter::create(&archive_path).unwrap();
            let mut e1 = sevenz_rust2::ArchiveEntry::new_file("001.jpg");
            e1.size = 9;
            sz.push_archive_entry(e1, Some(&b"BLOCK_ONE"[..])).unwrap();
            let mut e2 = sevenz_rust2::ArchiveEntry::new_file("002.jpg");
            e2.size = 9;
            sz.push_archive_entry(e2, Some(&b"BLOCK_TWO"[..])).unwrap();
            let mut meta = sevenz_rust2::ArchiveEntry::new_file("ComicInfo.xml");
            meta.size = 24;
            sz.push_archive_entry(meta, Some(&b"<ComicInfo>OK</ComicInfo>"[..]))
                .unwrap();
            sz.finish().unwrap();
        }
        let path_str = archive_path.to_string_lossy().to_string();

        let (r2, b2) = sevenz_read_entry(&path_str, "002.jpg");
        assert!(r2.ok && r2.found);
        assert_eq!(b2.unwrap(), b"BLOCK_TWO");

        // Second read of optional metadata should hit cached optional bytes cleanly.
        let (m1, mb1) = sevenz_read_optional_entry(&path_str, "ComicInfo.xml");
        assert!(m1.ok && m1.found);
        assert_eq!(mb1.unwrap(), b"<ComicInfo>OK</ComicInfo>");
        let (m2, mb2) = sevenz_read_optional_entry(&path_str, "ComicInfo.xml");
        assert!(m2.ok && m2.found);
        assert_eq!(mb2.unwrap(), b"<ComicInfo>OK</ComicInfo>");

        evict_archive(&path_str);
        std::fs::remove_file(&archive_path).unwrap();
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn evict_archive_drains_inflight_zip_lease_and_blocks_repopulation() {
        let dir = make_temp_dir("zip-evict-drain");
        let archive_path = dir.join("drain.cbz");
        {
            let f = File::create(&archive_path).unwrap();
            let mut zw = ZipWriter::new(f);
            let opts = SimpleFileOptions::default().compression_method(CompressionMethod::Stored);
            zw.start_file("001.jpg", opts).unwrap();
            zw.write_all(b"HELLO").unwrap();
            zw.finish().unwrap();
        }
        let path_str = archive_path.to_string_lossy().to_string();
        let (mtime_ms, file_len) = file_stamp(Path::new(&path_str));
        let lease = acquire_zip_entry(&path_str, mtime_ms, file_len)
            .ok()
            .expect("zip lease");

        let evict_path = path_str.clone();
        let evict_done = std::sync::Arc::new(std::sync::atomic::AtomicBool::new(false));
        let evict_done_bg = std::sync::Arc::clone(&evict_done);
        let handle = std::thread::spawn(move || {
            evict_archive(&evict_path);
            evict_done_bg.store(true, Ordering::SeqCst);
        });

        std::thread::sleep(std::time::Duration::from_millis(60));
        assert!(
            !evict_done.load(Ordering::SeqCst),
            "evict_archive must wait for active ZipReadLease to drain"
        );
        drop(lease);
        handle.join().unwrap();
        assert!(evict_done.load(Ordering::SeqCst));

        // On Windows, file deletion succeeds only once all handles are closed.
        std::fs::remove_file(&archive_path).unwrap();
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn acquire_zip_entry_open_failure_clears_inflight_for_eviction() {
        let dir = make_temp_dir("zip-open-err-drain");
        let bad_zip = dir.join("corrupt.cbz");
        std::fs::write(&bad_zip, b"not-a-valid-zip").unwrap();
        let path_str = bad_zip.to_string_lossy().to_string();
        let key = cache_path_key(&path_str);
        let (mtime_ms, file_len) = file_stamp(Path::new(&path_str));

        assert!(acquire_zip_entry(&path_str, mtime_ms, file_len).is_err());
        {
            let guard = zip_cache()
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            assert_eq!(guard.in_flight.get(&key).copied().unwrap_or(0), 0);
        }
        let started = std::time::Instant::now();
        evict_archive(&path_str);
        assert!(
            started.elapsed() < std::time::Duration::from_secs(1),
            "evict_archive must not stall after failed ZIP open"
        );
        std::fs::remove_file(&bad_zip).unwrap();
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn evict_archive_drains_sevenz_extract_lock_and_marks_slot_evicted() {
        let dir = make_temp_dir("sevenz-evict-drain");
        let src_dir = dir.join("pages");
        std::fs::create_dir_all(&src_dir).unwrap();
        std::fs::write(src_dir.join("001.jpg"), b"PAGE_ONE").unwrap();
        let archive_path = dir.join("drain.cb7");
        sevenz_rust2::compress_to_path(&src_dir, &archive_path).unwrap();
        let path_str = archive_path.to_string_lossy().to_string();

        let listed = sevenz_list_entries(&path_str);
        assert!(listed.ok, "7z list failed: {:?}", listed.error);

        let (mtime_ms, file_len) = file_stamp(Path::new(&path_str));
        let slot = acquire_sevenz_slot(&path_str, mtime_ms, file_len);
        assert!(!slot.evicted.load(Ordering::Acquire));

        let extract_guard = slot
            .extract_lock
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());

        let evict_path = path_str.clone();
        let evict_done = Arc::new(AtomicBool::new(false));
        let evict_done_bg = Arc::clone(&evict_done);
        let handle = std::thread::spawn(move || {
            evict_archive(&evict_path);
            evict_done_bg.store(true, Ordering::SeqCst);
        });

        std::thread::sleep(std::time::Duration::from_millis(60));
        assert!(
            !evict_done.load(Ordering::SeqCst),
            "evict_archive must wait for active 7z extract_lock to drain"
        );
        drop(extract_guard);
        handle.join().unwrap();
        assert!(evict_done.load(Ordering::SeqCst));
        assert!(slot.evicted.load(Ordering::Acquire));
        {
            let state = slot
                .state
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            assert!(state.ordered_entries.is_none());
            assert!(state.archive_meta.is_none());
            assert!(state.cached_bytes.is_empty());
        }

        std::fs::remove_file(&archive_path).unwrap();
        let _ = std::fs::remove_dir_all(&dir);
    }
}
