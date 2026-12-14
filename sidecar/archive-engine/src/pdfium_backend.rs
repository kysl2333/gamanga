use anyhow::{anyhow, Result};
use pdfium_render::prelude::*;
use serde::Serialize;
use std::panic::{self, AssertUnwindSafe};
use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{mpsc, Mutex};
use std::time::{Instant, UNIX_EPOCH};

const PDF_HANDLE_LRU_MAX: usize = 2;

static INIT_LOCK: Mutex<()> = Mutex::new(());
static PDFIUM_READY: AtomicBool = AtomicBool::new(false);
// CONSTRAINT: PDFium C++ internals and pdfium-render's PdfDocument are !Send and
// require single-thread affinity. All PDFium calls execute on one dedicated worker
// thread; callers communicate via a Mutex-wrapped mpsc::Sender (Send + Sync).
static PDFIUM_TX: Mutex<Option<mpsc::Sender<WorkerCmd>>> = Mutex::new(None);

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

struct WorkerReadyGuard;

impl Drop for WorkerReadyGuard {
    fn drop(&mut self) {
        PDFIUM_READY.store(false, Ordering::Release);
        let mut slot = PDFIUM_TX
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        *slot = None;
    }
}

fn run_worker_loop(pdfium: &Pdfium, rx: mpsc::Receiver<WorkerCmd>) {
    let _ready_guard = WorkerReadyGuard;
    let mut cache = PdfDocCache::default();
    while let Ok(cmd) = rx.recv() {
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
            WorkerCmd::ClearAll { ack } => {
                let _ = panic::catch_unwind(AssertUnwindSafe(|| cache.clear()));
                let _ = ack.send(());
            }
        }
    }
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
    let (cmd_tx, cmd_rx) = mpsc::channel::<WorkerCmd>();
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
            run_worker_loop(&pdfium, cmd_rx);
        })
        .map_err(|e| anyhow!("Failed to spawn PDFium worker thread: {}", e))?;

    match init_rx.recv() {
        Ok(Ok(())) => {
            let mut slot = PDFIUM_TX
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            *slot = Some(cmd_tx);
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

/// Match Gamanga's PDFBox DPI formula (72..200 DPI capped at `max_side_px`) while
/// proportionally capping giant pages to avoid aspect distortion or multi-GB RGBA buffers.
pub fn compute_pdf_render_size(page_w_pt: f32, page_h_pt: f32, max_side_px: u32) -> (i32, i32) {
    const MAX_DIM_PX: f32 = 8192.0;
    const MAX_PIXELS: f32 = 32_000_000.0;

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
    let target_max_px = max_side_px.clamp(64, 4096) as f32;
    let dpi = (target_max_px * 72.0 / max_pt).clamp(72.0, 200.0);
    let mut fw = w_pt * dpi / 72.0;
    let mut fh = h_pt * dpi / 72.0;
    let side_max = fw.max(fh);
    if side_max > MAX_DIM_PX {
        let scale = MAX_DIM_PX / side_max;
        fw *= scale;
        fh *= scale;
    }
    let pixels = fw * fh;
    if pixels > MAX_PIXELS {
        let scale = (MAX_PIXELS / pixels).sqrt();
        fw *= scale;
        fh *= scale;
    }
    let tw = (fw.round() as i32).clamp(1, 8192);
    let th = (fh.round() as i32).clamp(1, 8192);
    (tw, th)
}

fn send_cmd(cmd: WorkerCmd) -> Result<()> {
    let slot = PDFIUM_TX
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    let Some(tx) = slot.as_ref() else {
        return Err(anyhow!("PDFium runtime not initialized"));
    };
    tx.send(cmd)
        .map_err(|_| anyhow!("PDFium worker thread channel closed"))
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
    }
}
