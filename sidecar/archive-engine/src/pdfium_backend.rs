use crate::remote_archive::{
    evict_remote_session, get_or_create_remote_state, RangeReadCallback, SharedRangeReader,
};
use anyhow::{anyhow, Result};
use pdfium_render::prelude::*;
use serde::Serialize;
use std::collections::VecDeque;
use std::ffi::c_void;
use std::panic::{self, AssertUnwindSafe};
use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{mpsc, Arc, Condvar, Mutex};
use std::time::{Instant, UNIX_EPOCH};

const PDF_HANDLE_LRU_MAX: usize = 2;
const PDF_THUMBNAIL_MAX_SIDE_THRESHOLD: u32 = 512;
const PDF_THUMBNAIL_QUEUE_MAX: usize = 24;

static INIT_LOCK: Mutex<()> = Mutex::new(());
static PDFIUM_READY: AtomicBool = AtomicBool::new(false);
// CONSTRAINT: PDFium C++ internals and pdfium-render's PdfDocument are !Send and
// require single-thread affinity. All PDFium calls execute on one dedicated worker
// thread fed by a priority queue so eviction and foreground page renders preempt
// background thumbnail bursts without head-of-line blocking.
static PDFIUM_QUEUE: Mutex<Option<Arc<PdfWorkerQueue>>> = Mutex::new(None);

#[derive(Debug, Serialize)]
pub struct PdfInspectResponse {
    pub ok: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub page_count: Option<u32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub title: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub author: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub subject: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}

impl PdfInspectResponse {
    pub fn err(msg: String) -> Self {
        Self {
            ok: false,
            page_count: None,
            title: None,
            author: None,
            subject: None,
            error: Some(msg),
        }
    }
}

#[derive(Debug, Serialize)]
pub struct PdfRenderResponse {
    pub ok: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub width: Option<u32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub height: Option<u32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub elapsed_ms: Option<u128>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}

impl PdfRenderResponse {
    pub fn err(elapsed_ms: Option<u128>, msg: String) -> Self {
        Self {
            ok: false,
            width: None,
            height: None,
            elapsed_ms,
            error: Some(msg),
        }
    }
}

enum WorkerCmd {
    Inspect {
        pdf_path: String,
        mtime_ms: u64,
        reply: mpsc::SyncSender<PdfInspectResponse>,
    },
    RenderRgba {
        pdf_path: String,
        mtime_ms: u64,
        page_index: u32,
        max_side_px: u32,
        reply: mpsc::SyncSender<(PdfRenderResponse, Option<Vec<u8>>)>,
    },
    Evict {
        pdf_path: String,
        ack: mpsc::SyncSender<()>,
    },
    InspectRemote {
        session_key: String,
        total_len: u64,
        cb: RangeReadCallback,
        ctx: usize,
        reply: mpsc::SyncSender<PdfInspectResponse>,
    },
    RenderRemoteRgba {
        session_key: String,
        total_len: u64,
        page_index: u32,
        max_side_px: u32,
        cb: RangeReadCallback,
        ctx: usize,
        reply: mpsc::SyncSender<(PdfRenderResponse, Option<Vec<u8>>)>,
    },
    EvictRemote {
        session_key: String,
        ack: mpsc::SyncSender<()>,
    },
    ClearAll {
        ack: mpsc::SyncSender<()>,
    },
}

struct CachedPdfEntry<'a> {
    path: String,
    mtime_ms: u64,
    doc: PdfDocument<'a>,
}

#[derive(Default)]
struct PdfDocCache<'a> {
    entries: Vec<CachedPdfEntry<'a>>,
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

impl<'a> PdfDocCache<'a> {
    fn get_or_load(
        &mut self,
        pdfium: &'a Pdfium,
        path: &str,
        mtime_ms: u64,
    ) -> Result<&PdfDocument<'a>> {
        let key = cache_path_key(path);
        if let Some(pos) = self
            .entries
            .iter()
            .position(|e| e.path == key && e.mtime_ms == mtime_ms)
        {
            let entry = self.entries.remove(pos);
            self.entries.push(entry);
            return Ok(&self.entries.last().unwrap().doc);
        }
        // Evict stale mtime version of the same path before loading.
        self.entries.retain(|e| e.path != key);
        let doc = pdfium
            .load_pdf_from_file(path, None)
            .map_err(|e| anyhow!("PDFium failed to open PDF: {}", e))?;
        while self.entries.len() >= PDF_HANDLE_LRU_MAX {
            self.entries.remove(0);
        }
        self.entries.push(CachedPdfEntry {
            path: key,
            mtime_ms,
            doc,
        });
        Ok(&self.entries.last().unwrap().doc)
    }

    fn evict(&mut self, path: &str) {
        let key = cache_path_key(path);
        self.entries.retain(|e| e.path != key);
    }

    fn clear(&mut self) {
        self.entries.clear();
    }
}

fn mtime_ms_of(path: &Path) -> u64 {
    std::fs::metadata(path)
        .and_then(|m| m.modified())
        .ok()
        .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

#[derive(Default)]
struct PdfQueueState {
    closed: bool,
    control: VecDeque<WorkerCmd>,
    foreground: VecDeque<WorkerCmd>,
    thumbnail: VecDeque<WorkerCmd>,
}

struct PdfWorkerQueue {
    state: Mutex<PdfQueueState>,
    cv: Condvar,
}

impl PdfWorkerQueue {
    fn new() -> Self {
        Self {
            state: Mutex::new(PdfQueueState::default()),
            cv: Condvar::new(),
        }
    }

    fn push(&self, cmd: WorkerCmd) -> Result<()> {
        let mut guard = self
            .state
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        if guard.closed {
            return Err(anyhow!("PDFium worker thread queue closed"));
        }
        match &cmd {
            WorkerCmd::Evict { pdf_path, .. } => {
                let target_key = cache_path_key(pdf_path);
                // Purge queued thumbnails for the evicted PDF so they never reopen it.
                let mut kept = VecDeque::with_capacity(guard.thumbnail.len());
                while let Some(item) = guard.thumbnail.pop_front() {
                    let drop_item = matches!(
                        &item,
                        WorkerCmd::RenderRgba { pdf_path: p, .. } if cache_path_key(p) == target_key
                    );
                    if drop_item {
                        if let WorkerCmd::RenderRgba { reply, .. } = item {
                            let _ = reply.send((
                                PdfRenderResponse::err(None, "PDF thumbnail cancelled by eviction".to_string()),
                                None,
                            ));
                        }
                    } else {
                        kept.push_back(item);
                    }
                }
                guard.thumbnail = kept;
                guard.control.push_back(cmd);
            }
            WorkerCmd::ClearAll { .. } => {
                while let Some(item) = guard.thumbnail.pop_front() {
                    if let WorkerCmd::RenderRgba { reply, .. } = item {
                        let _ = reply.send((
                            PdfRenderResponse::err(None, "PDF thumbnail cancelled by clear_all".to_string()),
                            None,
                        ));
                    }
                }
                guard.control.push_back(cmd);
            }
            WorkerCmd::Inspect { .. } | WorkerCmd::InspectRemote { .. } => {
                guard.foreground.push_back(cmd);
            }
            WorkerCmd::EvictRemote { .. } => {
                guard.control.push_back(cmd);
            }
            WorkerCmd::RenderRemoteRgba { max_side_px, .. }
            | WorkerCmd::RenderRgba { max_side_px, .. } => {
                if *max_side_px <= PDF_THUMBNAIL_MAX_SIDE_THRESHOLD {
                    while guard.thumbnail.len() >= PDF_THUMBNAIL_QUEUE_MAX {
                        match guard.thumbnail.pop_front() {
                            Some(WorkerCmd::RenderRgba { reply, .. })
                            | Some(WorkerCmd::RenderRemoteRgba { reply, .. }) => {
                                let _ = reply.send((
                                    PdfRenderResponse::err(None, "PDF thumbnail dropped due to backlog".to_string()),
                                    None,
                                ));
                            }
                            _ => {}
                        }
                    }
                    guard.thumbnail.push_back(cmd);
                } else {
                    guard.foreground.push_back(cmd);
                }
            }
        }
        self.cv.notify_one();
        Ok(())
    }

    fn pop(&self) -> Option<WorkerCmd> {
        let mut guard = self
            .state
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        loop {
            if let Some(cmd) = guard.control.pop_front() {
                return Some(cmd);
            }
            if let Some(cmd) = guard.foreground.pop_front() {
                return Some(cmd);
            }
            if let Some(cmd) = guard.thumbnail.pop_front() {
                return Some(cmd);
            }
            if guard.closed {
                return None;
            }
            guard = self
                .cv
                .wait(guard)
                .unwrap_or_else(|poisoned| poisoned.into_inner());
        }
    }

    fn close(&self) {
        let mut guard = self
            .state
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        guard.closed = true;
        self.cv.notify_all();
    }
}

struct WorkerReadyGuard {
    queue: Arc<PdfWorkerQueue>,
}

impl Drop for WorkerReadyGuard {
    fn drop(&mut self) {
        PDFIUM_READY.store(false, Ordering::Release);
        self.queue.close();
        let mut slot = PDFIUM_QUEUE
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        *slot = None;
    }
}

fn run_worker_loop(pdfium: &Pdfium, queue: Arc<PdfWorkerQueue>) {
    let _ready_guard = WorkerReadyGuard {
        queue: Arc::clone(&queue),
    };
    let mut cache = PdfDocCache::default();
    while let Some(cmd) = queue.pop() {
        match cmd {
            WorkerCmd::Inspect {
                pdf_path,
                mtime_ms,
                reply,
            } => {
                let resp = panic::catch_unwind(AssertUnwindSafe(|| {
                    handle_inspect(pdfium, &mut cache, &pdf_path, mtime_ms)
                }))
                .unwrap_or_else(|_| {
                    PdfInspectResponse::err("PDFium worker panicked during inspect".to_string())
                });
                let _ = reply.send(resp);
            }
            WorkerCmd::RenderRgba {
                pdf_path,
                mtime_ms,
                page_index,
                max_side_px,
                reply,
            } => {
                let resp = panic::catch_unwind(AssertUnwindSafe(|| {
                    handle_render_rgba(
                        pdfium,
                        &mut cache,
                        &pdf_path,
                        mtime_ms,
                        page_index,
                        max_side_px,
                    )
                }))
                .unwrap_or_else(|_| {
                    (
                        PdfRenderResponse::err(
                            None,
                            "PDFium worker panicked during render".to_string(),
                        ),
                        None,
                    )
                });
                let _ = reply.send(resp);
            }
            WorkerCmd::Evict { pdf_path, ack } => {
                let _ = panic::catch_unwind(AssertUnwindSafe(|| cache.evict(&pdf_path)));
                let _ = ack.send(());
            }
            WorkerCmd::InspectRemote {
                session_key,
                total_len,
                cb,
                ctx,
                reply,
            } => {
                let resp = panic::catch_unwind(AssertUnwindSafe(|| {
                    handle_inspect_remote(pdfium, &session_key, total_len, cb, ctx as *mut c_void)
                }))
                .unwrap_or_else(|_| {
                    PdfInspectResponse::err("PDFium worker panicked during remote inspect".to_string())
                });
                let _ = reply.send(resp);
            }
            WorkerCmd::RenderRemoteRgba {
                session_key,
                total_len,
                page_index,
                max_side_px,
                cb,
                ctx,
                reply,
            } => {
                let resp = panic::catch_unwind(AssertUnwindSafe(|| {
                    handle_render_remote_rgba(
                        pdfium,
                        &session_key,
                        total_len,
                        page_index,
                        max_side_px,
                        cb,
                        ctx as *mut c_void,
                    )
                }))
                .unwrap_or_else(|_| {
                    (
                        PdfRenderResponse::err(
                            None,
                            "PDFium worker panicked during remote render".to_string(),
                        ),
                        None,
                    )
                });
                let _ = reply.send(resp);
            }
            WorkerCmd::EvictRemote { session_key, ack } => {
                let _ = panic::catch_unwind(AssertUnwindSafe(|| evict_remote_session(&session_key)));
                let _ = ack.send(());
            }
            WorkerCmd::ClearAll { ack } => {
                let _ = panic::catch_unwind(AssertUnwindSafe(|| cache.clear()));
                let _ = ack.send(());
            }
        }
    }
}

fn inspect_pdf_doc(doc: &PdfDocument<'_>) -> PdfInspectResponse {
    let page_count = doc.pages().len() as u32;
    if page_count == 0 {
        return PdfInspectResponse::err("PDF contains zero pages".to_string());
    }
    let metadata = doc.metadata();
    let get_tag = |tag_type: PdfDocumentMetadataTagType| -> Option<String> {
        metadata
            .get(tag_type)
            .map(|t| t.value().trim().to_string())
            .filter(|s| !s.is_empty())
    };
    PdfInspectResponse {
        ok: true,
        page_count: Some(page_count),
        title: get_tag(PdfDocumentMetadataTagType::Title),
        author: get_tag(PdfDocumentMetadataTagType::Author),
        subject: get_tag(PdfDocumentMetadataTagType::Subject),
        error: None,
    }
}

fn handle_inspect_remote(
    pdfium: &Pdfium,
    session_key: &str,
    total_len: u64,
    cb: RangeReadCallback,
    ctx: *mut c_void,
) -> PdfInspectResponse {
    let state = get_or_create_remote_state(session_key, total_len);
    let reader = SharedRangeReader::new(state, total_len, cb, ctx);
    let doc = match pdfium.load_pdf_from_reader(reader, None) {
        Ok(d) => d,
        Err(e) => return PdfInspectResponse::err(format!("PDFium failed to open remote PDF: {}", e)),
    };
    inspect_pdf_doc(&doc)
}

fn handle_inspect<'a>(
    pdfium: &'a Pdfium,
    cache: &mut PdfDocCache<'a>,
    pdf_path: &str,
    mtime_ms: u64,
) -> PdfInspectResponse {
    let doc = match cache.get_or_load(pdfium, pdf_path, mtime_ms) {
        Ok(d) => d,
        Err(e) => return PdfInspectResponse::err(e.to_string()),
    };
    inspect_pdf_doc(doc)
}

fn render_pdf_doc_rgba(
    doc: &PdfDocument<'_>,
    page_index: u32,
    max_side_px: u32,
    started: Instant,
) -> (PdfRenderResponse, Option<Vec<u8>>) {
    let idx_u16 = match u16::try_from(page_index) {
        Ok(v) => v,
        Err(_) => {
            return (
                PdfRenderResponse::err(
                    Some(started.elapsed().as_millis()),
                    format!("PDF page index out of range: {}", page_index),
                ),
                None,
            );
        }
    };
    let page = match doc.pages().get(idx_u16) {
        Ok(p) => p,
        Err(e) => {
            return (
                PdfRenderResponse::err(
                    Some(started.elapsed().as_millis()),
                    format!("PDF page {} not found: {}", page_index, e),
                ),
                None,
            );
        }
    };
    let (tw, th) = compute_pdf_render_size(page.width().value, page.height().value, max_side_px);
    let config = PdfRenderConfig::new()
        .set_target_width(tw)
        .set_target_height(th)
        .render_form_data(false);
    let bitmap = match page.render_with_config(&config) {
        Ok(b) => b,
        Err(e) => {
            return (
                PdfRenderResponse::err(
                    Some(started.elapsed().as_millis()),
                    format!("PDFium render failed on page {}: {}", page_index, e),
                ),
                None,
            );
        }
    };
    let actual_w = bitmap.width() as u32;
    let actual_h = bitmap.height() as u32;
    let rgba = bitmap.as_rgba_bytes();
    let expected = (actual_w as usize)
        .saturating_mul(actual_h as usize)
        .saturating_mul(4);
    if actual_w == 0 || actual_h == 0 || rgba.len() != expected {
        return (
            PdfRenderResponse::err(
                Some(started.elapsed().as_millis()),
                format!(
                    "Unexpected PDFium RGBA buffer size: {}x{} ({} bytes)",
                    actual_w,
                    actual_h,
                    rgba.len()
                ),
            ),
            None,
        );
    }
    (
        PdfRenderResponse {
            ok: true,
            width: Some(actual_w),
            height: Some(actual_h),
            elapsed_ms: Some(started.elapsed().as_millis()),
            error: None,
        },
        Some(rgba),
    )
}

fn handle_render_remote_rgba(
    pdfium: &Pdfium,
    session_key: &str,
    total_len: u64,
    page_index: u32,
    max_side_px: u32,
    cb: RangeReadCallback,
    ctx: *mut c_void,
) -> (PdfRenderResponse, Option<Vec<u8>>) {
    let started = Instant::now();
    let state = get_or_create_remote_state(session_key, total_len);
    let reader = SharedRangeReader::new(state, total_len, cb, ctx);
    let doc = match pdfium.load_pdf_from_reader(reader, None) {
        Ok(d) => d,
        Err(e) => {
            return (
                PdfRenderResponse::err(
                    Some(started.elapsed().as_millis()),
                    format!("PDFium failed to open remote PDF: {}", e),
                ),
                None,
            );
        }
    };
    render_pdf_doc_rgba(&doc, page_index, max_side_px, started)
}

fn handle_render_rgba<'a>(
    pdfium: &'a Pdfium,
    cache: &mut PdfDocCache<'a>,
    pdf_path: &str,
    mtime_ms: u64,
    page_index: u32,
    max_side_px: u32,
) -> (PdfRenderResponse, Option<Vec<u8>>) {
    let started = Instant::now();
    let doc = match cache.get_or_load(pdfium, pdf_path, mtime_ms) {
        Ok(d) => d,
        Err(e) => {
            return (
                PdfRenderResponse::err(Some(started.elapsed().as_millis()), e.to_string()),
                None,
            );
        }
    };
    render_pdf_doc_rgba(doc, page_index, max_side_px, started)
}

/// Bind `pdfium.dll` dynamically at runtime on the dedicated PDFium worker thread.
/// Calling again after initialization is a no-op.
pub fn init_pdfium(pdfium_dll_path: &str) -> Result<()> {
    if PDFIUM_READY.load(Ordering::Acquire) {
        return Ok(());
    }
    let path = Path::new(pdfium_dll_path);
    if !path.is_file() {
        return Err(anyhow!("pdfium.dll not found at: {}", pdfium_dll_path));
    }
    let _init_guard = INIT_LOCK
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    if PDFIUM_READY.load(Ordering::Acquire) {
        return Ok(());
    }

    let dll_path_owned = pdfium_dll_path.to_string();
    let queue = Arc::new(PdfWorkerQueue::new());
    let worker_queue = Arc::clone(&queue);
    let (init_tx, init_rx) = mpsc::sync_channel::<Result<(), String>>(1);

    std::thread::Builder::new()
        .name("gamanga-pdfium-worker".to_string())
        .spawn(move || {
            let bindings = match Pdfium::bind_to_library(&dll_path_owned) {
                Ok(b) => b,
                Err(e) => {
                    let _ = init_tx.send(Err(format!("Failed to bind pdfium.dll: {}", e)));
                    return;
                }
            };
            let pdfium = Pdfium::new(bindings);
            let _ = init_tx.send(Ok(()));
            run_worker_loop(&pdfium, worker_queue);
        })
        .map_err(|e| anyhow!("Failed to spawn PDFium worker thread: {}", e))?;

    match init_rx.recv() {
        Ok(Ok(())) => {
            let mut slot = PDFIUM_QUEUE
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            *slot = Some(queue);
            PDFIUM_READY.store(true, Ordering::Release);
            Ok(())
        }
        Ok(Err(msg)) => Err(anyhow!("{}", msg)),
        Err(_) => Err(anyhow!("PDFium worker thread terminated during init")),
    }
}

pub fn is_pdfium_ready() -> bool {
    PDFIUM_READY.load(Ordering::Acquire)
}

/// Match Gamanga's PDFBox DPI formula (72..200 DPI capped at `max_side_px`) for body pages while
/// enforcing `max_side_px` as a hard ceiling for thumbnail/preview requests (`max_side_px <= 512`)
/// and proportionally capping giant pages to avoid aspect distortion or multi-GB RGBA buffers.
pub fn compute_pdf_render_size(page_w_pt: f32, page_h_pt: f32, max_side_px: u32) -> (i32, i32) {
    const MAX_DIM_PX: f32 = 8192.0;
    const MAX_PIXELS: f32 = 32_000_000.0;
    const THUMBNAIL_HARD_CAP_THRESHOLD: u32 = 512;

    let w_pt = if page_w_pt.is_finite() && page_w_pt > 1.0 {
        page_w_pt
    } else {
        1.0
    };
    let h_pt = if page_h_pt.is_finite() && page_h_pt > 1.0 {
        page_h_pt
    } else {
        1.0
    };
    let max_pt = w_pt.max(h_pt);
    let is_thumbnail = max_side_px <= THUMBNAIL_HARD_CAP_THRESHOLD;
    let target_max_px = if is_thumbnail {
        max_side_px.clamp(32, THUMBNAIL_HARD_CAP_THRESHOLD) as f32
    } else {
        max_side_px.clamp(64, 4096) as f32
    };
    // CONSTRAINT: Thumbnail/preview requests enforce `target_max_px` as a hard raster ceiling
    // instead of clamping DPI up to 72, preventing large-format PDFs from allocating full-size bitmaps.
    let dpi = if is_thumbnail {
        (target_max_px * 72.0 / max_pt).min(200.0)
    } else {
        (target_max_px * 72.0 / max_pt).clamp(72.0, 200.0)
    };
    let mut fw = w_pt * dpi / 72.0;
    let mut fh = h_pt * dpi / 72.0;
    let max_allowed_dim = if is_thumbnail {
        target_max_px
    } else {
        MAX_DIM_PX
    };
    let max_allowed_pixels = if is_thumbnail {
        target_max_px * target_max_px
    } else {
        MAX_PIXELS
    };
    let side_max = fw.max(fh);
    if side_max > max_allowed_dim {
        let scale = max_allowed_dim / side_max;
        fw *= scale;
        fh *= scale;
    }
    let pixels = fw * fh;
    if pixels > max_allowed_pixels {
        let scale = (max_allowed_pixels / pixels).sqrt();
        fw *= scale;
        fh *= scale;
    }
    let dim_cap = max_allowed_dim.round() as i32;
    let tw = (fw.round() as i32).clamp(1, dim_cap);
    let th = (fh.round() as i32).clamp(1, dim_cap);
    (tw, th)
}

fn send_cmd(cmd: WorkerCmd) -> Result<()> {
    let queue = {
        let slot = PDFIUM_QUEUE
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        slot.as_ref().map(Arc::clone)
    };
    let Some(queue) = queue else {
        return Err(anyhow!("PDFium runtime not initialized"));
    };
    queue.push(cmd)
}

pub fn is_pdf_path(path: &str) -> bool {
    Path::new(path)
        .extension()
        .and_then(|e| e.to_str())
        .is_some_and(|e| e.eq_ignore_ascii_case("pdf"))
}

pub fn inspect_pdf(pdf_path: &str) -> PdfInspectResponse {
    if !is_pdfium_ready() {
        return PdfInspectResponse::err("PDFium runtime not initialized".to_string());
    }
    let path = Path::new(pdf_path);
    if !path.is_file() {
        return PdfInspectResponse::err(format!("PDF file not found: {}", pdf_path));
    }
    let mtime_ms = mtime_ms_of(path);
    let (reply_tx, reply_rx) = mpsc::sync_channel(1);
    if let Err(e) = send_cmd(WorkerCmd::Inspect {
        pdf_path: pdf_path.to_string(),
        mtime_ms,
        reply: reply_tx,
    }) {
        return PdfInspectResponse::err(e.to_string());
    }
    reply_rx
        .recv()
        .unwrap_or_else(|_| PdfInspectResponse::err("PDFium worker dropped reply".to_string()))
}

pub fn render_pdf_page_rgba(
    pdf_path: &str,
    page_index: u32,
    max_side_px: u32,
) -> (PdfRenderResponse, Option<Vec<u8>>) {
    let started = Instant::now();
    if !is_pdfium_ready() {
        return (
            PdfRenderResponse::err(
                Some(started.elapsed().as_millis()),
                "PDFium runtime not initialized".to_string(),
            ),
            None,
        );
    }
    let path = Path::new(pdf_path);
    if !path.is_file() {
        return (
            PdfRenderResponse::err(
                Some(started.elapsed().as_millis()),
                format!("PDF file not found: {}", pdf_path),
            ),
            None,
        );
    }
    let mtime_ms = mtime_ms_of(path);
    let (reply_tx, reply_rx) = mpsc::sync_channel(1);
    if let Err(e) = send_cmd(WorkerCmd::RenderRgba {
        pdf_path: pdf_path.to_string(),
        mtime_ms,
        page_index,
        max_side_px,
        reply: reply_tx,
    }) {
        return (
            PdfRenderResponse::err(Some(started.elapsed().as_millis()), e.to_string()),
            None,
        );
    }
    reply_rx.recv().unwrap_or_else(|_| {
        (
            PdfRenderResponse::err(
                Some(started.elapsed().as_millis()),
                "PDFium worker dropped reply".to_string(),
            ),
            None,
        )
    })
}

pub fn evict_pdf(pdf_path: &str) {
    if !is_pdfium_ready() {
        return;
    }
    let (ack_tx, ack_rx) = mpsc::sync_channel(1);
    if send_cmd(WorkerCmd::Evict {
        pdf_path: pdf_path.to_string(),
        ack: ack_tx,
    })
    .is_ok()
    {
        let _ = ack_rx.recv();
    }
}

pub fn inspect_remote_pdf(
    session_key: &str,
    total_len: u64,
    cb: RangeReadCallback,
    ctx: *mut c_void,
) -> PdfInspectResponse {
    if !is_pdfium_ready() {
        return PdfInspectResponse::err("PDFium runtime not initialized".to_string());
    }
    if total_len == 0 {
        return PdfInspectResponse::err("Remote PDF total_len must be > 0".to_string());
    }
    let (reply_tx, reply_rx) = mpsc::sync_channel(1);
    if let Err(e) = send_cmd(WorkerCmd::InspectRemote {
        session_key: session_key.to_string(),
        total_len,
        cb,
        ctx: ctx as usize,
        reply: reply_tx,
    }) {
        return PdfInspectResponse::err(e.to_string());
    }
    reply_rx
        .recv()
        .unwrap_or_else(|_| PdfInspectResponse::err("PDFium worker dropped reply".to_string()))
}

pub fn render_remote_pdf_page_rgba(
    session_key: &str,
    total_len: u64,
    page_index: u32,
    max_side_px: u32,
    cb: RangeReadCallback,
    ctx: *mut c_void,
) -> (PdfRenderResponse, Option<Vec<u8>>) {
    let started = Instant::now();
    if !is_pdfium_ready() {
        return (
            PdfRenderResponse::err(
                Some(started.elapsed().as_millis()),
                "PDFium runtime not initialized".to_string(),
            ),
            None,
        );
    }
    if total_len == 0 {
        return (
            PdfRenderResponse::err(
                Some(started.elapsed().as_millis()),
                "Remote PDF total_len must be > 0".to_string(),
            ),
            None,
        );
    }
    let (reply_tx, reply_rx) = mpsc::sync_channel(1);
    if let Err(e) = send_cmd(WorkerCmd::RenderRemoteRgba {
        session_key: session_key.to_string(),
        total_len,
        page_index,
        max_side_px,
        cb,
        ctx: ctx as usize,
        reply: reply_tx,
    }) {
        return (
            PdfRenderResponse::err(Some(started.elapsed().as_millis()), e.to_string()),
            None,
        );
    }
    reply_rx.recv().unwrap_or_else(|_| {
        (
            PdfRenderResponse::err(
                Some(started.elapsed().as_millis()),
                "PDFium worker dropped reply".to_string(),
            ),
            None,
        )
    })
}

pub fn evict_remote_pdf(session_key: &str) {
    evict_remote_session(session_key);
    if !is_pdfium_ready() {
        return;
    }
    let (ack_tx, ack_rx) = mpsc::sync_channel(1);
    if send_cmd(WorkerCmd::EvictRemote {
        session_key: session_key.to_string(),
        ack: ack_tx,
    })
    .is_ok()
    {
        let _ = ack_rx.recv();
    }
}

pub fn clear_all_pdfs() {
    if !is_pdfium_ready() {
        return;
    }
    let (ack_tx, ack_rx) = mpsc::sync_channel(1);
    if send_cmd(WorkerCmd::ClearAll { ack: ack_tx }).is_ok() {
        let _ = ack_rx.recv();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pdf_render_size_matches_dpi_bounds() {
        // Standard manga page 300x420 pt with max_side 2200 -> clamped at 200 DPI
        let (w, h) = compute_pdf_render_size(300.0, 420.0, 2200);
        assert_eq!(w, 833);
        assert_eq!(h, 1167);

        // Huge vector page 3000x4000 pt -> clamped at 72 DPI
        let (w2, h2) = compute_pdf_render_size(3000.0, 4000.0, 2200);
        assert_eq!(w2, 3000);
        assert_eq!(h2, 4000);

        // Medium page 1000x1400 pt -> scaled to 2200 max side
        let (w3, h3) = compute_pdf_render_size(1000.0, 1400.0, 2200);
        assert_eq!(h3, 2200);
        assert!((w3 - 1571).abs() <= 1);

        // Giant tall page 1000x25000 pt -> proportionally scaled to 8192 max dim
        let (w4, h4) = compute_pdf_render_size(1000.0, 25000.0, 2200);
        assert_eq!(h4, 8192);
        assert!((w4 - 328).abs() <= 1);

        // Giant square page 10000x10000 pt -> capped under 32M pixels
        let (w5, h5) = compute_pdf_render_size(10000.0, 10000.0, 2200);
        assert!((w5 as i64) * (h5 as i64) <= 32_100_000);
        assert_eq!(w5, h5);

        // Large-format page 3000x4000 pt with 220px thumbnail cap -> hard-capped at 220px
        let (tw, th) = compute_pdf_render_size(3000.0, 4000.0, 220);
        assert_eq!(th, 220);
        assert_eq!(tw, 165);
        assert!((tw as i64) * (th as i64) <= 220 * 220);
    }

    #[test]
    fn pdf_worker_queue_prioritizes_control_and_foreground_over_thumbnails() {
        let queue = PdfWorkerQueue::new();
        let (t_tx, _t_rx) = mpsc::sync_channel(1);
        let (f_tx, _f_rx) = mpsc::sync_channel(1);
        let (e_tx, _e_rx) = mpsc::sync_channel(1);

        queue
            .push(WorkerCmd::RenderRgba {
                pdf_path: "book.pdf".to_string(),
                mtime_ms: 1,
                page_index: 0,
                max_side_px: 220,
                reply: t_tx,
            })
            .unwrap();
        queue
            .push(WorkerCmd::RenderRgba {
                pdf_path: "book.pdf".to_string(),
                mtime_ms: 1,
                page_index: 1,
                max_side_px: 2200,
                reply: f_tx,
            })
            .unwrap();
        queue
            .push(WorkerCmd::Evict {
                pdf_path: "other.pdf".to_string(),
                ack: e_tx,
            })
            .unwrap();

        assert!(matches!(queue.pop(), Some(WorkerCmd::Evict { .. })));
        assert!(matches!(
            queue.pop(),
            Some(WorkerCmd::RenderRgba { max_side_px: 2200, .. })
        ));
        assert!(matches!(
            queue.pop(),
            Some(WorkerCmd::RenderRgba { max_side_px: 220, .. })
        ));
    }

    #[test]
    fn is_pdf_path_filters_non_pdf_extensions() {
        assert!(is_pdf_path("manga/vol1.pdf"));
        assert!(is_pdf_path("C:\\Books\\VOL2.PDF"));
        assert!(!is_pdf_path("manga/vol1.cbz"));
        assert!(!is_pdf_path("manga/vol1.cb7"));
    }
}
