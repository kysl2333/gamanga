use crate::archive_backend::{ArchiveListResponse, ArchiveReadResponse};
use std::collections::{HashMap, VecDeque};
use std::ffi::c_void;
use std::io::{self, Read, Seek, SeekFrom};
use std::sync::{Arc, Mutex, OnceLock};
use zip::ZipArchive;

/// C callback fetching `[offset, offset + len)` into `out_buf` (capacity `out_cap`).
/// Returns the number of bytes written (`>= 0`) or a negative value on error.
pub type RangeReadCallback = extern "C" fn(
    ctx: *mut c_void,
    offset: u64,
    len: u64,
    out_buf: *mut u8,
    out_cap: u64,
) -> i64;

const BLOCK_SIZE: u64 = 256 * 1024;
const MAX_BLOCKS_PER_ARCHIVE: usize = 64; // 16 MiB per remote archive
const MAX_REMOTE_SESSIONS: usize = 4;
const MAX_REMOTE_ENTRY_BYTES: usize = 128 * 1024 * 1024;
const MAX_REMOTE_ENTRIES: usize = 200_000;

struct RangeBlockCache {
    total_len: u64,
    blocks: HashMap<u64, Vec<u8>>,
    lru: VecDeque<u64>,
}

impl RangeBlockCache {
    fn new(total_len: u64) -> Self {
        Self {
            total_len,
            blocks: HashMap::new(),
            lru: VecDeque::new(),
        }
    }

    fn get(&mut self, block_idx: u64) -> Option<&[u8]> {
        if self.blocks.contains_key(&block_idx) {
            if let Some(pos) = self.lru.iter().position(|&b| b == block_idx) {
                self.lru.remove(pos);
            }
            self.lru.push_back(block_idx);
            return self.blocks.get(&block_idx).map(Vec::as_slice);
        }
        None
    }

    fn insert(&mut self, block_idx: u64, data: Vec<u8>) {
        if self.blocks.contains_key(&block_idx) {
            if let Some(pos) = self.lru.iter().position(|&b| b == block_idx) {
                self.lru.remove(pos);
            }
            self.lru.push_back(block_idx);
            self.blocks.insert(block_idx, data);
            return;
        }
        while self.blocks.len() >= MAX_BLOCKS_PER_ARCHIVE {
            if let Some(oldest) = self.lru.pop_front() {
                self.blocks.remove(&oldest);
            } else {
                break;
            }
        }
        self.lru.push_back(block_idx);
        self.blocks.insert(block_idx, data);
    }
}

pub struct RemoteRangeState {
    cache: RangeBlockCache,
}

impl RemoteRangeState {
    fn new(total_len: u64) -> Self {
        Self {
            cache: RangeBlockCache::new(total_len),
        }
    }
}

/// `Read + Seek` adapter backed by a shared `RemoteRangeState` block cache.
///
/// CONSTRAINT: `cb` and `ctx` are scoped strictly to a single synchronous FFM call and dropped
/// before returning to the caller; they are never stored in shared session state.
pub struct SharedRangeReader {
    state: Arc<Mutex<RemoteRangeState>>,
    total_len: u64,
    pos: u64,
    cb: RangeReadCallback,
    ctx: usize,
}

impl SharedRangeReader {
    pub fn new(
        state: Arc<Mutex<RemoteRangeState>>,
        total_len: u64,
        cb: RangeReadCallback,
        ctx: *mut c_void,
    ) -> Self {
        Self {
            state,
            total_len,
            pos: 0,
            cb,
            ctx: ctx as usize,
        }
    }

    fn read_at(&mut self, offset: u64, dst: &mut [u8]) -> io::Result<usize> {
        if offset >= self.total_len || dst.is_empty() {
            return Ok(0);
        }
        let max_avail = (self.total_len - offset) as usize;
        let to_read = dst.len().min(max_avail);
        let mut copied = 0usize;

        while copied < to_read {
            let cur_off = offset + copied as u64;
            let block_idx = cur_off / BLOCK_SIZE;
            let in_block = (cur_off % BLOCK_SIZE) as usize;

            // Fast path: check LRU cache under a short lock.
            {
                let mut guard = self.state.lock().unwrap_or_else(|e| e.into_inner());
                if let Some(blk) = guard.cache.get(block_idx) {
                    if in_block < blk.len() {
                        let take = (to_read - copied).min(blk.len() - in_block);
                        dst[copied..copied + take].copy_from_slice(&blk[in_block..in_block + take]);
                        copied += take;
                        continue;
                    }
                }
            }

            // Network callback MUST run without holding the session Mutex so concurrent reads on
            // the same archive do not stall or deadlock behind one slow HTTP Range fetch.
            let block_start = block_idx * BLOCK_SIZE;
            let block_len = BLOCK_SIZE.min(self.total_len - block_start);
            let mut block_buf = vec![0u8; block_len as usize];
            let got = (self.cb)(
                self.ctx as *mut c_void,
                block_start,
                block_len,
                block_buf.as_mut_ptr(),
                block_buf.len() as u64,
            );
            if got < 0 {
                return Err(io::Error::other(format!(
                    "Remote range read callback failed (code {})",
                    got
                )));
            }
            let got_usize = (got as usize).min(block_buf.len());
            if got_usize == 0 {
                return Err(io::Error::new(
                    io::ErrorKind::UnexpectedEof,
                    "Remote range read returned 0 bytes before EOF",
                ));
            }
            if (got_usize as u64) < block_len && block_start.saturating_add(got_usize as u64) < self.total_len {
                return Err(io::Error::new(
                    io::ErrorKind::UnexpectedEof,
                    format!(
                        "Remote range read truncated at offset {} (expected {} bytes, got {})",
                        block_start, block_len, got_usize
                    ),
                ));
            }
            block_buf.truncate(got_usize);
            let avail_in_blk = got_usize.saturating_sub(in_block);
            if avail_in_blk == 0 {
                let mut guard = self.state.lock().unwrap_or_else(|e| e.into_inner());
                guard.cache.insert(block_idx, block_buf);
                break;
            }
            let take = (to_read - copied).min(avail_in_blk);
            dst[copied..copied + take].copy_from_slice(&block_buf[in_block..in_block + take]);
            {
                let mut guard = self.state.lock().unwrap_or_else(|e| e.into_inner());
                guard.cache.insert(block_idx, block_buf);
            }
            copied += take;
        }
        Ok(copied)
    }
}

impl Read for SharedRangeReader {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let n = self.read_at(self.pos, buf)?;
        self.pos = self.pos.saturating_add(n as u64);
        Ok(n)
    }
}

impl Seek for SharedRangeReader {
    fn seek(&mut self, style: SeekFrom) -> io::Result<u64> {
        let next = match style {
            SeekFrom::Start(n) => n as i128,
            SeekFrom::End(off) => self.total_len as i128 + off as i128,
            SeekFrom::Current(off) => self.pos as i128 + off as i128,
        };
        let next_u64 = u64::try_from(next).map_err(|_| {
            io::Error::new(
                io::ErrorKind::InvalidInput,
                "Invalid seek offset outside u64 range",
            )
        })?;
        self.pos = next_u64;
        Ok(self.pos)
    }
}

struct RemoteSessionRegistry {
    map: HashMap<String, Arc<Mutex<RemoteRangeState>>>,
    order: VecDeque<String>,
}

impl RemoteSessionRegistry {
    fn new() -> Self {
        Self {
            map: HashMap::new(),
            order: VecDeque::new(),
        }
    }

    fn get_or_create(&mut self, key: &str, total_len: u64) -> Arc<Mutex<RemoteRangeState>> {
        if let Some(existing) = self.map.get(key) {
            let matches_len = existing
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .cache
                .total_len
                == total_len;
            if matches_len {
                let cloned = Arc::clone(existing);
                if let Some(pos) = self.order.iter().position(|k| k == key) {
                    self.order.remove(pos);
                }
                self.order.push_back(key.to_string());
                return cloned;
            }
            self.map.remove(key);
            self.order.retain(|k| k != key);
        }
        while self.map.len() >= MAX_REMOTE_SESSIONS {
            if let Some(oldest) = self.order.pop_front() {
                self.map.remove(&oldest);
            } else {
                break;
            }
        }
        let state = Arc::new(Mutex::new(RemoteRangeState::new(total_len)));
        self.order.push_back(key.to_string());
        self.map.insert(key.to_string(), Arc::clone(&state));
        state
    }

    fn evict(&mut self, key: &str) {
        self.map.remove(key);
        self.order.retain(|k| k != key);
    }
}

static REMOTE_SESSIONS: OnceLock<Mutex<RemoteSessionRegistry>> = OnceLock::new();

fn session_registry() -> &'static Mutex<RemoteSessionRegistry> {
    REMOTE_SESSIONS.get_or_init(|| Mutex::new(RemoteSessionRegistry::new()))
}

pub fn get_or_create_remote_state(session_key: &str, total_len: u64) -> Arc<Mutex<RemoteRangeState>> {
    let mut reg = session_registry().lock().unwrap_or_else(|e| e.into_inner());
    reg.get_or_create(session_key, total_len)
}

pub fn evict_remote_session(session_key: &str) {
    let mut reg = session_registry().lock().unwrap_or_else(|e| e.into_inner());
    reg.evict(session_key);
}

fn read_bounded_to_vec<R: Read>(mut reader: R, max_bytes: usize) -> Result<Vec<u8>, String> {
    let mut out = Vec::new();
    let mut buf = vec![0u8; 32 * 1024];
    loop {
        let n = reader
            .read(&mut buf)
            .map_err(|e| format!("Remote zip entry read failed: {}", e))?;
        if n == 0 {
            break;
        }
        if out.len().saturating_add(n) > max_bytes {
            return Err(format!("Remote zip entry exceeds {} bytes limit", max_bytes));
        }
        out.extend_from_slice(&buf[..n]);
    }
    Ok(out)
}

pub fn remote_zip_list(
    session_key: &str,
    total_len: u64,
    cb: RangeReadCallback,
    ctx: *mut c_void,
) -> ArchiveListResponse {
    if total_len == 0 {
        return ArchiveListResponse::err("Remote archive total_len must be > 0".to_string());
    }
    let state = get_or_create_remote_state(session_key, total_len);
    let reader = SharedRangeReader::new(state, total_len, cb, ctx);
    let archive = match ZipArchive::new(reader) {
        Ok(a) => a,
        Err(e) => return ArchiveListResponse::err(format!("Failed to open remote ZIP: {}", e)),
    };
    let count = archive.len();
    if count > MAX_REMOTE_ENTRIES {
        return ArchiveListResponse::err_limit(format!(
            "Remote ZIP contains too many entries ({} > {})",
            count, MAX_REMOTE_ENTRIES
        ));
    }
    let mut entries = Vec::with_capacity(count);
    for name in archive.file_names() {
        if !name.is_empty() && !name.ends_with('/') {
            entries.push(name.to_string());
        }
    }
    ArchiveListResponse {
        ok: true,
        rejected_limit: false,
        entries: Some(entries),
        error: None,
    }
}

pub fn remote_zip_read(
    session_key: &str,
    total_len: u64,
    entry_name: &str,
    cb: RangeReadCallback,
    ctx: *mut c_void,
) -> (ArchiveReadResponse, Option<Vec<u8>>) {
    if total_len == 0 {
        return (
            ArchiveReadResponse::err("Remote archive total_len must be > 0".to_string()),
            None,
        );
    }
    let state = get_or_create_remote_state(session_key, total_len);
    let reader = SharedRangeReader::new(state, total_len, cb, ctx);
    let mut archive = match ZipArchive::new(reader) {
        Ok(a) => a,
        Err(e) => {
            return (
                ArchiveReadResponse::err(format!("Failed to open remote ZIP: {}", e)),
                None,
            );
        }
    };
    let file = match archive.by_name(entry_name) {
        Ok(f) => f,
        Err(zip::result::ZipError::FileNotFound) => {
            return (ArchiveReadResponse::ok_not_found(), None);
        }
        Err(e) => {
            return (
                ArchiveReadResponse::err(format!("Remote ZIP entry lookup failed: {}", e)),
                None,
            );
        }
    };
    if file.size() > MAX_REMOTE_ENTRY_BYTES as u64 {
        return (
            ArchiveReadResponse::err_limit(format!(
                "Remote ZIP entry exceeds limit ({} > {})",
                file.size(),
                MAX_REMOTE_ENTRY_BYTES
            )),
            None,
        );
    }
    match read_bounded_to_vec(file, MAX_REMOTE_ENTRY_BYTES) {
        Ok(bytes) => {
            let len = bytes.len();
            (ArchiveReadResponse::ok_found(len), Some(bytes))
        }
        Err(e) => (ArchiveReadResponse::err(e), None),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Write;
    use std::sync::atomic::{AtomicUsize, Ordering};
    use zip::write::SimpleFileOptions;
    use zip::{CompressionMethod, ZipWriter};

    struct MemRangeCtx {
        data: Vec<u8>,
        calls: AtomicUsize,
        bytes_fetched: AtomicUsize,
    }

    extern "C" fn mem_range_cb(
        ctx: *mut c_void,
        offset: u64,
        len: u64,
        out_buf: *mut u8,
        out_cap: u64,
    ) -> i64 {
        let state = unsafe { &*(ctx as *const MemRangeCtx) };
        state.calls.fetch_add(1, Ordering::Relaxed);
        if offset as usize >= state.data.len() {
            return 0;
        }
        let avail = state.data.len() - offset as usize;
        let to_copy = avail.min(len as usize).min(out_cap as usize);
        unsafe {
            std::ptr::copy_nonoverlapping(state.data.as_ptr().add(offset as usize), out_buf, to_copy);
        }
        state.bytes_fetched.fetch_add(to_copy, Ordering::Relaxed);
        to_copy as i64
    }

    #[test]
    fn remote_zip_lists_and_reads_pages_with_minimal_range_fetches() {
        let mut zip_buf = Vec::new();
        {
            let mut zw = ZipWriter::new(std::io::Cursor::new(&mut zip_buf));
            let opts = SimpleFileOptions::default().compression_method(CompressionMethod::Stored);
            for i in 0..8 {
                zw.start_file(format!("{:03}.bin", i), opts).unwrap();
                let body = vec![i as u8; 128 * 1024];
                zw.write_all(&body).unwrap();
            }
            zw.finish().unwrap();
        }
        let total = zip_buf.len() as u64;
        assert!(total > 1024 * 1024);
        let ctx = MemRangeCtx {
            data: zip_buf,
            calls: AtomicUsize::new(0),
            bytes_fetched: AtomicUsize::new(0),
        };
        let key = "test-remote-zip-minimal";
        evict_remote_session(key);

        let listed = remote_zip_list(key, total, mem_range_cb, (&ctx as *const MemRangeCtx) as *mut c_void);
        assert!(listed.ok, "remote list failed: {:?}", listed.error);
        let entries = listed.entries.unwrap();
        assert_eq!(entries.len(), 8);
        let list_calls = ctx.calls.load(Ordering::Relaxed);
        assert!(list_calls <= 2, "expected <= 2 range calls for central dir, got {}", list_calls);

        let bytes_before_page = ctx.bytes_fetched.load(Ordering::Relaxed);
        let (read_meta, read_bytes) = remote_zip_read(
            key,
            total,
            "005.bin",
            mem_range_cb,
            (&ctx as *const MemRangeCtx) as *mut c_void,
        );
        assert!(read_meta.ok && read_meta.found, "remote read failed: {:?}", read_meta.error);
        let data = read_bytes.unwrap();
        assert_eq!(data.len(), 128 * 1024);
        assert!(data.iter().all(|&b| b == 5));
        let delta = ctx.bytes_fetched.load(Ordering::Relaxed) - bytes_before_page;
        assert!(delta < total as usize, "expected partial fetch, fetched {} of {}", delta, total);
        evict_remote_session(key);
    }
}
