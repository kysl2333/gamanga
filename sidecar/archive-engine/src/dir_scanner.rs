use rayon::prelude::*;
use serde::{Deserialize, Serialize};
use std::collections::HashSet;
use std::path::Path;
use std::sync::OnceLock;

const ARCHIVE_EXTS: &[&str] = &["cbz", "zip", "cbr", "rar", "cb7", "7z", "pdf", "epub"];

#[derive(Debug, Clone, Deserialize)]
pub struct ScanTreeRequest {
    pub root_path: String,
    #[serde(default)]
    pub mode: String, // "root" (default) | "fingerprint"
    #[serde(default)]
    pub ignore_names: Vec<String>,
    #[serde(default)]
    pub ignore_globs: Vec<String>,
    #[serde(default)]
    pub max_threads: usize,
}

#[derive(Debug, Clone, Serialize)]
pub struct ScannedEntry {
    pub name: String,
    pub path: String,
    pub is_dir: bool,
    pub is_archive: bool,
    pub size_bytes: u64,
    pub mtime_ms: i64,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub fingerprint: Option<String>,
}

#[derive(Debug, Serialize)]
pub struct ScanTreeResponse {
    pub ok: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub fingerprint: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub entries: Option<Vec<ScannedEntry>>,
    pub threads_used: usize,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}

impl ScanTreeResponse {
    pub fn err(msg: impl Into<String>) -> Self {
        Self {
            ok: false,
            fingerprint: None,
            entries: None,
            threads_used: 0,
            error: Some(msg.into()),
        }
    }
}

#[derive(Debug, Clone)]
struct RawDirEntry {
    name: String,
    is_dir: bool,
    is_hidden: bool,
    is_reparse: bool,
    size_bytes: u64,
    mtime_ms: i64,
}

pub fn is_unc_path(path: &str) -> bool {
    let trimmed = path.trim();
    trimmed.starts_with("\\\\") || trimmed.starts_with("//")
}

pub fn choose_scan_threads(root_path: &str, requested: usize) -> usize {
    if is_unc_path(root_path) {
        // CONSTRAINT: Bound SMB/UNC concurrency to prevent saturating NAS I/O queues.
        return if requested > 0 { requested.clamp(1, 4) } else { 3 };
    }
    let hw = std::thread::available_parallelism().map(|n| n.get()).unwrap_or(4);
    let default = hw.clamp(4, 8);
    if requested > 0 {
        requested.clamp(1, 16)
    } else {
        default
    }
}

fn is_supported_archive_name(name: &str) -> bool {
    let Some(dot) = name.rfind('.') else {
        return false;
    };
    let ext = &name[dot + 1..];
    ARCHIVE_EXTS.iter().any(|e| e.eq_ignore_ascii_case(ext))
}

#[cfg(windows)]
fn list_dir_entries(dir: &Path) -> Vec<RawDirEntry> {
    use std::ffi::OsStr;
    use std::os::windows::ffi::OsStrExt;
    use windows_sys::Win32::Foundation::{HANDLE, INVALID_HANDLE_VALUE};
    use windows_sys::Win32::Storage::FileSystem::{
        FindClose, FindExInfoBasic, FindExSearchNameMatch, FindFirstFileExW, FindNextFileW,
        FILE_ATTRIBUTE_DIRECTORY, FILE_ATTRIBUTE_HIDDEN, FILE_ATTRIBUTE_REPARSE_POINT,
        FIND_FIRST_EX_LARGE_FETCH, WIN32_FIND_DATAW,
    };

    const FILETIME_UNIX_EPOCH_TICKS: u64 = 116_444_736_000_000_000;

    fn filetime_to_unix_ms(ft_low: u32, ft_high: u32) -> i64 {
        let ticks = ((ft_high as u64) << 32) | (ft_low as u64);
        if ticks < FILETIME_UNIX_EPOCH_TICKS {
            0
        } else {
            ((ticks - FILETIME_UNIX_EPOCH_TICKS) / 10_000) as i64
        }
    }

    struct FindGuard(HANDLE);
    impl Drop for FindGuard {
        fn drop(&mut self) {
            if self.0 != INVALID_HANDLE_VALUE && self.0 != 0 {
                unsafe {
                    FindClose(self.0);
                }
            }
        }
    }

    let mut pattern_str = dir.to_string_lossy().into_owned();
    if !pattern_str.ends_with('\\') && !pattern_str.ends_with('/') {
        pattern_str.push('\\');
    }
    pattern_str.push('*');
    let wide: Vec<u16> = OsStr::new(&pattern_str).encode_wide().chain(Some(0)).collect();

    let mut data: WIN32_FIND_DATAW = unsafe { std::mem::zeroed() };
    let handle = unsafe {
        FindFirstFileExW(
            wide.as_ptr(),
            FindExInfoBasic,
            (&mut data as *mut WIN32_FIND_DATAW).cast(),
            FindExSearchNameMatch,
            std::ptr::null(),
            FIND_FIRST_EX_LARGE_FETCH,
        )
    };
    if handle == INVALID_HANDLE_VALUE || handle == 0 {
        return Vec::new();
    }
    let _guard = FindGuard(handle);
    let mut out = Vec::new();

    loop {
        let nul = data
            .cFileName
            .iter()
            .position(|&c| c == 0)
            .unwrap_or(data.cFileName.len());
        let name = String::from_utf16_lossy(&data.cFileName[..nul]);
        if name != "." && name != ".." && !name.is_empty() {
            let attrs = data.dwFileAttributes;
            let size = ((data.nFileSizeHigh as u64) << 32) | (data.nFileSizeLow as u64);
            out.push(RawDirEntry {
                name,
                is_dir: (attrs & FILE_ATTRIBUTE_DIRECTORY) != 0,
                is_hidden: (attrs & FILE_ATTRIBUTE_HIDDEN) != 0,
                is_reparse: (attrs & FILE_ATTRIBUTE_REPARSE_POINT) != 0,
                size_bytes: size,
                mtime_ms: filetime_to_unix_ms(
                    data.ftLastWriteTime.dwLowDateTime,
                    data.ftLastWriteTime.dwHighDateTime,
                ),
            });
        }
        let ok = unsafe { FindNextFileW(handle, &mut data) };
        if ok == 0 {
            break;
        }
    }
    out
}

#[cfg(not(windows))]
fn list_dir_entries(dir: &Path) -> Vec<RawDirEntry> {
    let Ok(rd) = std::fs::read_dir(dir) else {
        return Vec::new();
    };
    let mut out = Vec::new();
    for entry in rd.flatten() {
        let Ok(meta) = entry.metadata() else {
            continue;
        };
        let name = entry.file_name().to_string_lossy().into_owned();
        if name.is_empty() {
            continue;
        }
        let mtime_ms = meta
            .modified()
            .ok()
            .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
            .map(|d| d.as_millis() as i64)
            .unwrap_or(0);
        out.push(RawDirEntry {
            name: name.clone(),
            is_dir: meta.is_dir(),
            is_hidden: name.starts_with('.'),
            is_reparse: meta.file_type().is_symlink(),
            size_bytes: if meta.is_dir() { 0 } else { meta.len() },
            mtime_ms,
        });
    }
    out
}

/// Non-backtracking ASCII case-insensitive wildcard match supporting `*` and `?`.
fn glob_match_ci(pattern: &[u8], text: &[u8]) -> bool {
    let (mut pi, mut ti) = (0usize, 0usize);
    let (mut star_idx, mut match_idx) = (None::<usize>, 0usize);
    while ti < text.len() {
        if pi < pattern.len()
            && (pattern[pi] == b'?' || pattern[pi].eq_ignore_ascii_case(&text[ti]))
        {
            pi += 1;
            ti += 1;
        } else if pi < pattern.len() && pattern[pi] == b'*' {
            star_idx = Some(pi);
            match_idx = ti;
            pi += 1;
        } else if let Some(si) = star_idx {
            pi = si + 1;
            match_idx += 1;
            ti = match_idx;
        } else {
            return false;
        }
    }
    while pi < pattern.len() && pattern[pi] == b'*' {
        pi += 1;
    }
    pi == pattern.len()
}

fn should_skip_entry(e: &RawDirEntry, ignore_lower: &HashSet<String>, ignore_globs: &[String]) -> bool {
    if e.is_hidden || e.is_reparse || e.name.starts_with('.') {
        return true;
    }
    let lower = e.name.to_ascii_lowercase();
    if ignore_lower.contains(&lower) {
        return true;
    }
    let name_bytes = lower.as_bytes();
    ignore_globs
        .iter()
        .any(|pat| glob_match_ci(pat.as_bytes(), name_bytes))
}

fn compute_dir_fingerprint_b3(
    dir: &Path,
    ignore_lower: &HashSet<String>,
    ignore_globs: &[String],
) -> String {
    let mut children: Vec<RawDirEntry> = list_dir_entries(dir)
        .into_iter()
        .filter(|e| !should_skip_entry(e, ignore_lower, ignore_globs))
        .collect();
    children.sort_by(|a, b| a.name.cmp(&b.name));

    let mut hasher = blake3::Hasher::new();
    let feed = |h: &mut blake3::Hasher, s: &str| {
        h.update(s.as_bytes());
        h.update(&[0u8]);
    };
    feed(&mut hasher, "R");

    let mut container_count = 0usize;
    for child in &children {
        if child.is_dir || is_supported_archive_name(&child.name) {
            container_count += 1;
        }
        if child.is_dir {
            feed(&mut hasher, &format!("CD|{}", child.name));
            let sub_path = dir.join(&child.name);
            let mut grand: Vec<RawDirEntry> = list_dir_entries(&sub_path)
                .into_iter()
                .filter(|e| !should_skip_entry(e, ignore_lower, ignore_globs))
                .collect();
            grand.sort_by(|a, b| a.name.cmp(&b.name));
            for g in &grand {
                if g.is_dir {
                    feed(&mut hasher, &format!("GD|{}", g.name));
                } else {
                    feed(&mut hasher, &format!("GF|{}|{}|{}", g.name, g.size_bytes, g.mtime_ms));
                }
            }
        } else {
            feed(&mut hasher, &format!("CF|{}|{}|{}", child.name, child.size_bytes, child.mtime_ms));
        }
    }
    let digest = hasher.finalize();
    let hex_full = digest.to_hex();
    format!("B3|{}|{}|{}", container_count, children.len(), &hex_full[..32])
}

static LOCAL_SCAN_POOL: OnceLock<Option<rayon::ThreadPool>> = OnceLock::new();
static SMB_SCAN_POOL: OnceLock<Option<rayon::ThreadPool>> = OnceLock::new();

fn get_scan_pool(root_path: &str, default_threads: usize) -> Option<&'static rayon::ThreadPool> {
    let slot = if is_unc_path(root_path) {
        &SMB_SCAN_POOL
    } else {
        &LOCAL_SCAN_POOL
    };
    slot.get_or_init(|| {
        rayon::ThreadPoolBuilder::new()
            .num_threads(default_threads)
            .thread_name(|i| format!("gamanga-scan-{}", i))
            .build()
            .ok()
    })
    .as_ref()
}

pub fn scan_tree(req: &ScanTreeRequest) -> ScanTreeResponse {
    let root = Path::new(&req.root_path);
    if req.root_path.trim().is_empty() || !root.exists() {
        return ScanTreeResponse::err(format!("Path does not exist: {}", req.root_path));
    }
    let ignore_lower: HashSet<String> = req
        .ignore_names
        .iter()
        .map(|s| s.trim().to_ascii_lowercase())
        .filter(|s| !s.is_empty())
        .collect();
    let ignore_globs: Vec<String> = req
        .ignore_globs
        .iter()
        .map(|s| s.trim().to_ascii_lowercase())
        .filter(|s| !s.is_empty())
        .collect();
    let threads = choose_scan_threads(&req.root_path, req.max_threads);

    if req.mode.eq_ignore_ascii_case("fingerprint") {
        let meta = match std::fs::metadata(root) {
            Ok(m) => m,
            Err(e) => return ScanTreeResponse::err(format!("Stat failed: {}", e)),
        };
        if !meta.is_dir() {
            let mtime_ms = meta
                .modified()
                .ok()
                .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
                .map(|d| d.as_millis() as i64)
                .unwrap_or(0);
            return ScanTreeResponse {
                ok: true,
                fingerprint: Some(format!("F|{}|{}", meta.len(), mtime_ms)),
                entries: None,
                threads_used: 1,
                error: None,
            };
        }
        let fp = compute_dir_fingerprint_b3(root, &ignore_lower, &ignore_globs);
        return ScanTreeResponse {
            ok: true,
            fingerprint: Some(fp),
            entries: None,
            threads_used: 1,
            error: None,
        };
    }

    if !root.is_dir() {
        return ScanTreeResponse::err(format!("Not a directory: {}", req.root_path));
    }

    let mut top_entries: Vec<RawDirEntry> = list_dir_entries(root)
        .into_iter()
        .filter(|e| !should_skip_entry(e, &ignore_lower, &ignore_globs))
        .collect();
    top_entries.sort_by(|a, b| a.name.cmp(&b.name));

    let Some(pool) = get_scan_pool(&req.root_path, threads) else {
        return ScanTreeResponse::err("Failed to initialize scan thread pool".to_string());
    };
    let actual_threads = pool.current_num_threads();

    let entries: Vec<ScannedEntry> = pool.install(|| {
        top_entries
            .into_par_iter()
            .map(|e| {
                let full_path = root.join(&e.name);
                let is_archive = !e.is_dir && is_supported_archive_name(&e.name);
                let fp = if e.is_dir {
                    Some(compute_dir_fingerprint_b3(&full_path, &ignore_lower, &ignore_globs))
                } else if is_archive {
                    Some(format!("F|{}|{}", e.size_bytes, e.mtime_ms))
                } else {
                    None
                };
                ScannedEntry {
                    name: e.name,
                    path: full_path.to_string_lossy().into_owned(),
                    is_dir: e.is_dir,
                    is_archive,
                    size_bytes: e.size_bytes,
                    mtime_ms: e.mtime_ms,
                    fingerprint: fp,
                }
            })
            .collect()
    });

    ScanTreeResponse {
        ok: true,
        fingerprint: None,
        entries: Some(entries),
        threads_used: actual_threads,
        error: None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn unc_path_limits_threads_below_local_default() {
        let smb = choose_scan_threads(r"\\nas.local\manga", 0);
        assert!((1..=4).contains(&smb));
        assert!(choose_scan_threads(r"\\nas.local\manga", 16) <= 4);
        let local = choose_scan_threads(r"D:\manga", 0);
        assert!((4..=8).contains(&local));
    }

    #[test]
    fn scan_tree_filters_hidden_and_computes_deterministic_blake3_fingerprint() {
        let dir = std::env::temp_dir().join(format!("gamanga-scan-test-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        let series = dir.join("SeriesA");
        std::fs::create_dir_all(&series).unwrap();
        std::fs::write(series.join("001.jpg"), b"abc").unwrap();
        std::fs::write(dir.join(".hidden"), b"skip").unwrap();
        std::fs::write(dir.join("ignored.cbz"), b"skip").unwrap();
        std::fs::write(dir.join("downloading.cbz.part"), b"skip").unwrap();
        std::fs::write(dir.join("Thumbs.db"), b"skip").unwrap();
        std::fs::create_dir_all(dir.join("@eaDir")).unwrap();
        std::fs::create_dir_all(dir.join(".Trash-1000")).unwrap();
        std::fs::write(dir.join("OneShot.cbz"), b"12345").unwrap();

        let resp1 = scan_tree(&ScanTreeRequest {
            root_path: dir.to_string_lossy().to_string(),
            mode: "root".to_string(),
            ignore_names: vec!["ignored.cbz".to_string()],
            ignore_globs: vec!["*.part".to_string(), "thumbs.db".to_string(), "@eadir".to_string(), ".trash*".to_string()],
            max_threads: 0,
        });
        assert!(resp1.ok, "scan failed: {:?}", resp1.error);
        let items1 = resp1.entries.unwrap();
        assert_eq!(items1.len(), 2);
        assert_eq!(items1[0].name, "OneShot.cbz");
        assert!(items1[0].is_archive);
        assert_eq!(items1[1].name, "SeriesA");
        assert!(items1[1].is_dir);
        let fp1 = items1[1].fingerprint.clone().unwrap();
        assert!(fp1.starts_with("B3|0|1|"), "unexpected fp: {}", fp1);

        std::fs::write(series.join("002.jpg"), b"defg").unwrap();
        std::fs::write(series.join("tmp.part"), b"ignore").unwrap();
        let resp2 = scan_tree(&ScanTreeRequest {
            root_path: series.to_string_lossy().to_string(),
            mode: "fingerprint".to_string(),
            ignore_names: Vec::new(),
            ignore_globs: vec!["*.part".to_string()],
            max_threads: 0,
        });
        assert!(resp2.ok);
        let fp2 = resp2.fingerprint.unwrap();
        assert_ne!(fp1, fp2);
        assert!(fp2.starts_with("B3|0|2|"));

        let _ = std::fs::remove_dir_all(&dir);
    }
}
