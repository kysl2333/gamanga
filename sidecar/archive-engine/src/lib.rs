mod archive_backend;
mod avif_decode;
mod dir_scanner;
mod image_decode;
mod image_pipeline;
mod pdfium_backend;
mod remote_archive;
mod webdav_xml;
mod win_interop;

use archive_backend::{
    clear_all_archives, evict_archive, sevenz_list_entries, sevenz_read_entry,
    sevenz_read_optional_entry, zip_list_entries, zip_pack_cbz, zip_read_entry,
    zip_read_optional_entry, ArchiveListResponse, ArchiveReadResponse, CbzPackResponse,
};
use dir_scanner::{scan_tree, ScanTreeRequest, ScanTreeResponse};
use image_decode::{decode_image_rgba, ImageDecodeResponse, MAX_ENCODED_IMAGE_BYTES};
use image_pipeline::{
    compact_cover, decode_tiles_streaming, descramble_encoded_to_rgba, probe_image,
    CoverCompactResponse, ImageProbeResponse, TileDecodeResponse, TileDecodeSpec,
};
use pdfium_backend::{
    clear_all_pdfs, evict_pdf, evict_remote_pdf, init_pdfium, inspect_pdf, inspect_remote_pdf,
    is_pdf_path, is_pdfium_ready, render_pdf_page_rgba, render_remote_pdf_page_rgba,
    PdfInspectResponse, PdfRenderResponse,
};
use remote_archive::{evict_remote_session, remote_zip_list, remote_zip_read, RangeReadCallback};
use std::ffi::{c_void, CStr, CString};
use std::os::raw::c_char;
use std::panic::{self, AssertUnwindSafe};
use std::sync::atomic::{AtomicU64, Ordering};
use webdav_xml::{parse_propfind_resources, PropfindParseResponse};
use win_interop::{
    dpapi_protect, dpapi_unprotect, smb_connect_share, smb_list_mapped, smb_list_shares,
    DpapiResponse, SmbConnectResponse, SmbMappedResponse, SmbSharesResponse, MAX_DPAPI_BYTES,
};

/// C-ABI v6: v1 PDFium + v2 ZIP/7z + v3 Win32 SMB/DPAPI + v4 CBZ packer & JXL/AVIF + v5 streaming image pipeline + v6 streaming PROPFIND XML, remote Range ZIP/PDF, and Win32 FindFirstFileExW/blake3 directory scanner.
const ARCHIVE_CORE_ABI_VERSION: u32 = 6;
const MAX_JSON_ARG_BYTES: usize = 4 * 1024 * 1024;
const MAX_XML_ARG_BYTES: usize = 16 * 1024 * 1024;

unsafe fn bounded_cstr_to_str<'a>(ptr: *const c_char, max_len: usize) -> Result<&'a str, String> {
    if ptr.is_null() {
        return Err("Null C string pointer".to_string());
    }
    let bytes = ptr as *const u8;
    let mut len = 0usize;
    // CONSTRAINT: Scan byte-by-byte up to the NUL terminator instead of forming a max_len slice,
    // avoiding out-of-bounds reads when short strings sit near a page boundary.
    while len < max_len {
        if unsafe { *bytes.add(len) } == 0 {
            let slice = unsafe { std::slice::from_raw_parts(bytes, len) };
            return std::str::from_utf8(slice)
                .map_err(|e| format!("Invalid UTF-8 JSON argument: {}", e));
        }
        len += 1;
    }
    Err("JSON argument exceeds safety length or missing NUL terminator".to_string())
}
static LIVE_BUF_ALLOCS: AtomicU64 = AtomicU64::new(0);

fn to_c_string_ptr(s: impl Into<String>) -> *mut c_char {
    let owned = s.into();
    let sanitized = if owned.as_bytes().contains(&0) {
        owned.replace('\0', " ")
    } else {
        owned
    };
    CString::new(sanitized)
        .map(CString::into_raw)
        .unwrap_or(std::ptr::null_mut())
}

fn vec_into_tracked_raw(v: Vec<u8>) -> (*mut u8, u64, u64) {
    if v.capacity() == 0 {
        return (std::ptr::null_mut(), 0, 0);
    }
    let mut md = std::mem::ManuallyDrop::new(v);
    let ptr = md.as_mut_ptr();
    let len = md.len() as u64;
    let cap = md.capacity() as u64;
    LIVE_BUF_ALLOCS.fetch_add(1, Ordering::AcqRel);
    (ptr, len, cap)
}

unsafe fn write_zero_out_params(
    out_ptr: *mut *mut u8,
    out_len: *mut u64,
    out_cap: *mut u64,
) {
    if !out_ptr.is_null() {
        *out_ptr = std::ptr::null_mut();
    }
    if !out_len.is_null() {
        *out_len = 0;
    }
    if !out_cap.is_null() {
        *out_cap = 0;
    }
}

type ArchiveReadFn = fn(&str, &str) -> (ArchiveReadResponse, Option<Vec<u8>>);

unsafe fn marshal_archive_read(
    archive_path: *const c_char,
    key: *const c_char,
    out_ptr: *mut *mut u8,
    out_len: *mut u64,
    out_cap: *mut u64,
    op_name: &str,
    handler: ArchiveReadFn,
) -> *mut c_char {
    let outcome = panic::catch_unwind(AssertUnwindSafe(|| {
        // CONSTRAINT: Always zero out-parameters before any fallible step.
        unsafe { write_zero_out_params(out_ptr, out_len, out_cap) };

        if archive_path.is_null()
            || key.is_null()
            || out_ptr.is_null()
            || out_len.is_null()
            || out_cap.is_null()
        {
            let json = serde_json::to_string(&ArchiveReadResponse::err(format!(
                "Null pointer passed to {}",
                op_name
            )))
            .unwrap_or_default();
            return to_c_string_ptr(&json);
        }
        let path_str = match unsafe { CStr::from_ptr(archive_path) }.to_str() {
            Ok(s) => s,
            Err(e) => {
                let json = serde_json::to_string(&ArchiveReadResponse::err(format!(
                    "Invalid UTF-8 archive_path: {}",
                    e
                )))
                .unwrap_or_default();
                return to_c_string_ptr(&json);
            }
        };
        let key_str = match unsafe { CStr::from_ptr(key) }.to_str() {
            Ok(s) => s,
            Err(e) => {
                let json = serde_json::to_string(&ArchiveReadResponse::err(format!(
                    "Invalid UTF-8 entry key: {}",
                    e
                )))
                .unwrap_or_default();
                return to_c_string_ptr(&json);
            }
        };
        let (resp, maybe_bytes) = handler(path_str, key_str);
        let json = serde_json::to_string(&resp).unwrap_or_default();
        // CONSTRAINT: Allocate response CString before transferring buffer ownership.
        let resp_cstr = to_c_string_ptr(&json);
        if !resp_cstr.is_null() {
            if let Some(bytes) = maybe_bytes {
                let (p, l, c) = vec_into_tracked_raw(bytes);
                unsafe {
                    *out_ptr = p;
                    *out_len = l;
                    *out_cap = c;
                }
            }
        }
        resp_cstr
    }));

    outcome.unwrap_or(std::ptr::null_mut())
}

unsafe fn marshal_archive_list(
    archive_path: *const c_char,
    op_name: &str,
    handler: fn(&str) -> ArchiveListResponse,
) -> *mut c_char {
    let outcome = panic::catch_unwind(AssertUnwindSafe(|| {
        if archive_path.is_null() {
            let json = serde_json::to_string(&ArchiveListResponse::err(format!(
                "Null archive_path passed to {}",
                op_name
            )))
            .unwrap_or_default();
            return to_c_string_ptr(&json);
        }
        let path_str = match unsafe { CStr::from_ptr(archive_path) }.to_str() {
            Ok(s) => s,
            Err(e) => {
                let json = serde_json::to_string(&ArchiveListResponse::err(format!(
                    "Invalid UTF-8 archive_path: {}",
                    e
                )))
                .unwrap_or_default();
                return to_c_string_ptr(&json);
            }
        };
        let resp = handler(path_str);
        let json = serde_json::to_string(&resp).unwrap_or_default();
        to_c_string_ptr(&json)
    }));

    outcome.unwrap_or(std::ptr::null_mut())
}

/// Returns the C-ABI version of `gamanga_archive_core.dll`.
#[no_mangle]
pub extern "C" fn gamanga_archive_abi_version() -> u32 {
    ARCHIVE_CORE_ABI_VERSION
}

/// Diagnostic counter of currently live native buffers allocated by this DLL.
#[no_mangle]
pub extern "C" fn gamanga_archive_debug_live_buf_allocs() -> u64 {
    LIVE_BUF_ALLOCS.load(Ordering::Acquire)
}

/// Bind `pdfium.dll` dynamically at runtime.
/// Returns `0` on success, `-1` on invalid/missing path or load failure, `-2` on caught panic.
///
/// # Safety
/// `pdfium_dll_path` must be null or a valid NUL-terminated UTF-8 C string pointer.
#[no_mangle]
pub unsafe extern "C" fn gamanga_archive_init_pdfium(pdfium_dll_path: *const c_char) -> i32 {
    let res = panic::catch_unwind(AssertUnwindSafe(|| {
        if pdfium_dll_path.is_null() {
            return -1;
        }
        let path_str = match unsafe { CStr::from_ptr(pdfium_dll_path) }.to_str() {
            Ok(s) => s,
            Err(_) => return -1,
        };
        match init_pdfium(path_str) {
            Ok(()) => 0,
            Err(_) => -1,
        }
    }));
    res.unwrap_or(-2)
}

/// Returns `1` if `pdfium.dll` has been successfully bound, otherwise `0`.
#[no_mangle]
pub extern "C" fn gamanga_archive_pdfium_ready() -> i32 {
    if is_pdfium_ready() {
        1
    } else {
        0
    }
}

/// Inspect PDF page count and metadata.
/// Caller MUST free the returned JSON string via `gamanga_archive_free_str`.
///
/// # Safety
/// `pdf_path` must be null or a valid NUL-terminated UTF-8 C string pointer.
#[no_mangle]
pub unsafe extern "C" fn gamanga_archive_pdf_inspect(pdf_path: *const c_char) -> *mut c_char {
    let outcome = panic::catch_unwind(AssertUnwindSafe(|| {
        if pdf_path.is_null() {
            let json = serde_json::to_string(&PdfInspectResponse::err(
                "Null pdf_path passed to gamanga_archive_pdf_inspect".to_string(),
            ))
            .unwrap_or_default();
            return to_c_string_ptr(&json);
        }
        let path_str = match unsafe { CStr::from_ptr(pdf_path) }.to_str() {
            Ok(s) => s,
            Err(e) => {
                let json = serde_json::to_string(&PdfInspectResponse::err(format!(
                    "Invalid UTF-8 pdf_path: {}",
                    e
                )))
                .unwrap_or_default();
                return to_c_string_ptr(&json);
            }
        };
        let resp = inspect_pdf(path_str);
        let json = serde_json::to_string(&resp).unwrap_or_default();
        to_c_string_ptr(&json)
    }));

    outcome.unwrap_or(std::ptr::null_mut())
}

/// Render a PDF page directly to contiguous RGBA8888 bytes in native memory.
/// Caller MUST free the returned JSON string via `gamanga_archive_free_str` and, when `*out_ptr`
/// is non-null, free the pixel buffer via `gamanga_archive_free_buf(*out_ptr, *out_len, *out_cap)`.
///
/// # Safety
/// `pdf_path` must be a valid NUL-terminated UTF-8 string; `out_ptr`, `out_len`, and `out_cap`
/// must be valid non-null writable pointers.
#[no_mangle]
pub unsafe extern "C" fn gamanga_archive_pdf_render_rgba(
    pdf_path: *const c_char,
    page_index: u32,
    max_side_px: u32,
    out_ptr: *mut *mut u8,
    out_len: *mut u64,
    out_cap: *mut u64,
) -> *mut c_char {
    let outcome = panic::catch_unwind(AssertUnwindSafe(|| {
        // CONSTRAINT: Always zero out-parameters before any fallible step.
        unsafe { write_zero_out_params(out_ptr, out_len, out_cap) };

        if pdf_path.is_null() || out_ptr.is_null() || out_len.is_null() || out_cap.is_null() {
            let json = serde_json::to_string(&PdfRenderResponse::err(
                None,
                "Null pointer passed to gamanga_archive_pdf_render_rgba".to_string(),
            ))
            .unwrap_or_default();
            return to_c_string_ptr(&json);
        }
        let path_str = match unsafe { CStr::from_ptr(pdf_path) }.to_str() {
            Ok(s) => s,
            Err(e) => {
                let json = serde_json::to_string(&PdfRenderResponse::err(
                    None,
                    format!("Invalid UTF-8 pdf_path: {}", e),
                ))
                .unwrap_or_default();
                return to_c_string_ptr(&json);
            }
        };
        let (resp, maybe_rgba) = render_pdf_page_rgba(path_str, page_index, max_side_px);
        let json = serde_json::to_string(&resp).unwrap_or_default();
        // CONSTRAINT: Allocate response CString before transferring pixel buffer ownership.
        let resp_cstr = to_c_string_ptr(&json);
        if !resp_cstr.is_null() {
            if let Some(rgba) = maybe_rgba {
                let (p, l, c) = vec_into_tracked_raw(rgba);
                unsafe {
                    *out_ptr = p;
                    *out_len = l;
                    *out_cap = c;
                }
            }
        }
        resp_cstr
    }));

    outcome.unwrap_or(std::ptr::null_mut())
}

/// Evict any cached PDFium document handle for `pdf_path` to release Windows file locks.
///
/// # Safety
/// `pdf_path` must be null or a valid NUL-terminated UTF-8 C string pointer.
#[no_mangle]
pub unsafe extern "C" fn gamanga_archive_pdf_evict(pdf_path: *const c_char) -> i32 {
    let res = panic::catch_unwind(AssertUnwindSafe(|| {
        if pdf_path.is_null() {
            return -1;
        }
        if let Ok(path_str) = unsafe { CStr::from_ptr(pdf_path) }.to_str() {
            evict_pdf(path_str);
            0
        } else {
            -1
        }
    }));
    res.unwrap_or(-2)
}

/// Parses WebDAV PROPFIND XML via streaming `quick-xml` (rejecting DTD/XXE).
/// Caller MUST free the returned JSON string via `gamanga_archive_free_str`.
///
/// # Safety
/// `xml_ptr` must be null or valid for `xml_len` bytes; `request_url` may be null or NUL-terminated UTF-8.
#[no_mangle]
pub unsafe extern "C" fn gamanga_archive_parse_propfind(
    xml_ptr: *const u8,
    xml_len: u64,
    request_url: *const c_char,
) -> *mut c_char {
    let outcome = panic::catch_unwind(AssertUnwindSafe(|| {
        if xml_ptr.is_null() || xml_len == 0 || xml_len > MAX_XML_ARG_BYTES as u64 {
            let json = serde_json::to_string(&PropfindParseResponse::err(
                "Invalid PROPFIND XML pointer or length",
            ))
            .unwrap_or_default();
            return to_c_string_ptr(&json);
        }
        let xml_bytes = unsafe { std::slice::from_raw_parts(xml_ptr, xml_len as usize) };
        let req_url = if request_url.is_null() {
            ""
        } else {
            match unsafe { bounded_cstr_to_str(request_url, 8192) } {
                Ok(s) => s,
                Err(e) => {
                    let json = serde_json::to_string(&PropfindParseResponse::err(e))
                        .unwrap_or_default();
                    return to_c_string_ptr(&json);
                }
            }
        };
        let resp = parse_propfind_resources(xml_bytes, req_url);
        let json = serde_json::to_string(&resp).unwrap_or_default();
        to_c_string_ptr(&json)
    }));
    outcome.unwrap_or(std::ptr::null_mut())
}

/// Lists entries of a remote Range-backed ZIP/CBZ archive using a caller-supplied callback.
///
/// # Safety
/// `session_key` must be a valid NUL-terminated UTF-8 C string; `cb` must remain valid for the duration of the call.
#[no_mangle]
pub unsafe extern "C" fn gamanga_archive_remote_zip_list(
    session_key: *const c_char,
    total_len: u64,
    cb: Option<RangeReadCallback>,
    ctx: *mut c_void,
) -> *mut c_char {
    let outcome = panic::catch_unwind(AssertUnwindSafe(|| {
        let Some(callback) = cb else {
            let json = serde_json::to_string(&ArchiveListResponse::err(
                "Null range callback".to_string(),
            ))
            .unwrap_or_default();
            return to_c_string_ptr(&json);
        };
        let key = match unsafe { bounded_cstr_to_str(session_key, 4096) } {
            Ok(s) => s,
            Err(e) => {
                let json = serde_json::to_string(&ArchiveListResponse::err(e)).unwrap_or_default();
                return to_c_string_ptr(&json);
            }
        };
        let resp = remote_zip_list(key, total_len, callback, ctx);
        let json = serde_json::to_string(&resp).unwrap_or_default();
        to_c_string_ptr(&json)
    }));
    outcome.unwrap_or(std::ptr::null_mut())
}

/// Reads a single entry from a remote Range-backed ZIP/CBZ archive into a tracked native buffer.
///
/// # Safety
/// `session_key` and `entry_name` must be valid NUL-terminated UTF-8 C strings; `out_*` pointers must be writable.
#[no_mangle]
pub unsafe extern "C" fn gamanga_archive_remote_zip_read(
    session_key: *const c_char,
    total_len: u64,
    entry_name: *const c_char,
    cb: Option<RangeReadCallback>,
    ctx: *mut c_void,
    out_ptr: *mut *mut u8,
    out_len: *mut u64,
    out_cap: *mut u64,
) -> *mut c_char {
    let outcome = panic::catch_unwind(AssertUnwindSafe(|| {
        unsafe { write_zero_out_params(out_ptr, out_len, out_cap) };
        let Some(callback) = cb else {
            let json = serde_json::to_string(&ArchiveReadResponse::err(
                "Null range callback".to_string(),
            ))
            .unwrap_or_default();
            return to_c_string_ptr(&json);
        };
        if out_ptr.is_null() || out_len.is_null() || out_cap.is_null() {
            let json = serde_json::to_string(&ArchiveReadResponse::err(
                "Null out pointer".to_string(),
            ))
            .unwrap_or_default();
            return to_c_string_ptr(&json);
        }
        let key = match unsafe { bounded_cstr_to_str(session_key, 4096) } {
            Ok(s) => s,
            Err(e) => {
                let json = serde_json::to_string(&ArchiveReadResponse::err(e)).unwrap_or_default();
                return to_c_string_ptr(&json);
            }
        };
        let entry = match unsafe { bounded_cstr_to_str(entry_name, 8192) } {
            Ok(s) => s,
            Err(e) => {
                let json = serde_json::to_string(&ArchiveReadResponse::err(e)).unwrap_or_default();
                return to_c_string_ptr(&json);
            }
        };
        let (resp, maybe_bytes) = remote_zip_read(key, total_len, entry, callback, ctx);
        let json = serde_json::to_string(&resp).unwrap_or_default();
        let resp_cstr = to_c_string_ptr(&json);
        if !resp_cstr.is_null() {
            if let Some(bytes) = maybe_bytes {
                let (p, l, c) = vec_into_tracked_raw(bytes);
                unsafe {
                    *out_ptr = p;
                    *out_len = l;
                    *out_cap = c;
                }
            }
        }
        resp_cstr
    }));
    outcome.unwrap_or(std::ptr::null_mut())
}

/// Inspects a remote Range-backed PDF document via PDFium `FPDF_FILEACCESS`.
///
/// # Safety
/// `session_key` must be a valid NUL-terminated UTF-8 C string; `cb` must remain valid for the duration of the call.
#[no_mangle]
pub unsafe extern "C" fn gamanga_archive_remote_pdf_inspect(
    session_key: *const c_char,
    total_len: u64,
    cb: Option<RangeReadCallback>,
    ctx: *mut c_void,
) -> *mut c_char {
    let outcome = panic::catch_unwind(AssertUnwindSafe(|| {
        let Some(callback) = cb else {
            let json = serde_json::to_string(&PdfInspectResponse::err(
                "Null range callback".to_string(),
            ))
            .unwrap_or_default();
            return to_c_string_ptr(&json);
        };
        let key = match unsafe { bounded_cstr_to_str(session_key, 4096) } {
            Ok(s) => s,
            Err(e) => {
                let json = serde_json::to_string(&PdfInspectResponse::err(e)).unwrap_or_default();
                return to_c_string_ptr(&json);
            }
        };
        let resp = inspect_remote_pdf(key, total_len, callback, ctx);
        let json = serde_json::to_string(&resp).unwrap_or_default();
        to_c_string_ptr(&json)
    }));
    outcome.unwrap_or(std::ptr::null_mut())
}

/// Renders one page of a remote Range-backed PDF directly to RGBA8888 native memory.
///
/// # Safety
/// `session_key` must be a valid NUL-terminated UTF-8 C string; `out_*` pointers must be writable.
#[no_mangle]
pub unsafe extern "C" fn gamanga_archive_remote_pdf_render_rgba(
    session_key: *const c_char,
    total_len: u64,
    page_index: u32,
    max_side_px: u32,
    cb: Option<RangeReadCallback>,
    ctx: *mut c_void,
    out_ptr: *mut *mut u8,
    out_len: *mut u64,
    out_cap: *mut u64,
) -> *mut c_char {
    let outcome = panic::catch_unwind(AssertUnwindSafe(|| {
        unsafe { write_zero_out_params(out_ptr, out_len, out_cap) };
        let Some(callback) = cb else {
            let json = serde_json::to_string(&PdfRenderResponse::err(
                None,
                "Null range callback".to_string(),
            ))
            .unwrap_or_default();
            return to_c_string_ptr(&json);
        };
        if out_ptr.is_null() || out_len.is_null() || out_cap.is_null() {
            let json = serde_json::to_string(&PdfRenderResponse::err(
                None,
                "Null out pointer".to_string(),
            ))
            .unwrap_or_default();
            return to_c_string_ptr(&json);
        }
        let key = match unsafe { bounded_cstr_to_str(session_key, 4096) } {
            Ok(s) => s,
            Err(e) => {
                let json = serde_json::to_string(&PdfRenderResponse::err(None, e))
                    .unwrap_or_default();
                return to_c_string_ptr(&json);
            }
        };
        let (resp, maybe_rgba) =
            render_remote_pdf_page_rgba(key, total_len, page_index, max_side_px, callback, ctx);
        let json = serde_json::to_string(&resp).unwrap_or_default();
        let resp_cstr = to_c_string_ptr(&json);
        if !resp_cstr.is_null() {
            if let Some(rgba) = maybe_rgba {
                let (p, l, c) = vec_into_tracked_raw(rgba);
                unsafe {
                    *out_ptr = p;
                    *out_len = l;
                    *out_cap = c;
                }
            }
        }
        resp_cstr
    }));
    outcome.unwrap_or(std::ptr::null_mut())
}

/// Evicts cached Range blocks for a remote archive session.
///
/// # Safety
/// `session_key` must be null or a valid NUL-terminated UTF-8 C string.
#[no_mangle]
pub unsafe extern "C" fn gamanga_archive_remote_evict(session_key: *const c_char) -> i32 {
    let outcome = panic::catch_unwind(AssertUnwindSafe(|| {
        let Ok(key) = (unsafe { bounded_cstr_to_str(session_key, 4096) }) else {
            return -1;
        };
        evict_remote_session(key);
        evict_remote_pdf(key);
        0
    }));
    outcome.unwrap_or(-2)
}

/// Scans a local or UNC/SMB directory tree with Win32 `FindFirstFileExW` batch metadata and `blake3` incremental fingerprints.
///
/// # Safety
/// `req_json` must be a valid NUL-terminated UTF-8 C string.
#[no_mangle]
pub unsafe extern "C" fn gamanga_archive_scan_tree(req_json: *const c_char) -> *mut c_char {
    let outcome = panic::catch_unwind(AssertUnwindSafe(|| {
        let raw = match unsafe { bounded_cstr_to_str(req_json, MAX_JSON_ARG_BYTES) } {
            Ok(s) => s,
            Err(e) => {
                let json = serde_json::to_string(&ScanTreeResponse::err(e)).unwrap_or_default();
                return to_c_string_ptr(&json);
            }
        };
        let req: ScanTreeRequest = match serde_json::from_str(raw) {
            Ok(r) => r,
            Err(e) => {
                let json = serde_json::to_string(&ScanTreeResponse::err(format!(
                    "Invalid scan request JSON: {}",
                    e
                )))
                .unwrap_or_default();
                return to_c_string_ptr(&json);
            }
        };
        let resp = scan_tree(&req);
        let json = serde_json::to_string(&resp).unwrap_or_default();
        to_c_string_ptr(&json)
    }));
    outcome.unwrap_or(std::ptr::null_mut())
}

/// Release all cached PDFium document handles.
#[no_mangle]
pub extern "C" fn gamanga_archive_pdf_clear_all() -> i32 {
    let res = panic::catch_unwind(AssertUnwindSafe(|| {
        clear_all_pdfs();
        0
    }));
    res.unwrap_or(-2)
}

/// List non-directory entries in a ZIP / CBZ / EPUB archive.
///
/// # Safety
/// `archive_path` must be null or a valid NUL-terminated UTF-8 C string pointer.
#[no_mangle]
pub unsafe extern "C" fn gamanga_archive_zip_list(archive_path: *const c_char) -> *mut c_char {
    unsafe { marshal_archive_list(archive_path, "gamanga_archive_zip_list", zip_list_entries) }
}

/// Read an exact or normalized entry from a ZIP / CBZ / EPUB archive into a native buffer.
///
/// # Safety
/// Pointers must be valid UTF-8 C strings and writable out-params.
#[no_mangle]
pub unsafe extern "C" fn gamanga_archive_zip_read(
    archive_path: *const c_char,
    entry_name: *const c_char,
    out_ptr: *mut *mut u8,
    out_len: *mut u64,
    out_cap: *mut u64,
) -> *mut c_char {
    unsafe {
        marshal_archive_read(
            archive_path,
            entry_name,
            out_ptr,
            out_len,
            out_cap,
            "gamanga_archive_zip_read",
            zip_read_entry,
        )
    }
}

/// Read an optional entry (case-insensitive exact or leaf match) from a ZIP / CBZ / EPUB archive.
///
/// # Safety
/// Pointers must be valid UTF-8 C strings and writable out-params.
#[no_mangle]
pub unsafe extern "C" fn gamanga_archive_zip_read_optional(
    archive_path: *const c_char,
    exact_or_suffix: *const c_char,
    out_ptr: *mut *mut u8,
    out_len: *mut u64,
    out_cap: *mut u64,
) -> *mut c_char {
    unsafe {
        marshal_archive_read(
            archive_path,
            exact_or_suffix,
            out_ptr,
            out_len,
            out_cap,
            "gamanga_archive_zip_read_optional",
            zip_read_optional_entry,
        )
    }
}

/// List non-directory entries in a 7z / CB7 archive.
///
/// # Safety
/// `archive_path` must be null or a valid NUL-terminated UTF-8 C string pointer.
#[no_mangle]
pub unsafe extern "C" fn gamanga_archive_sevenz_list(archive_path: *const c_char) -> *mut c_char {
    unsafe {
        marshal_archive_list(
            archive_path,
            "gamanga_archive_sevenz_list",
            sevenz_list_entries,
        )
    }
}

/// Read an entry from a 7z / CB7 archive into a native buffer (stops streaming once found).
///
/// # Safety
/// Pointers must be valid UTF-8 C strings and writable out-params.
#[no_mangle]
pub unsafe extern "C" fn gamanga_archive_sevenz_read(
    archive_path: *const c_char,
    entry_name: *const c_char,
    out_ptr: *mut *mut u8,
    out_len: *mut u64,
    out_cap: *mut u64,
) -> *mut c_char {
    unsafe {
        marshal_archive_read(
            archive_path,
            entry_name,
            out_ptr,
            out_len,
            out_cap,
            "gamanga_archive_sevenz_read",
            sevenz_read_entry,
        )
    }
}

/// Read an optional entry (case-insensitive exact or leaf match) from a 7z / CB7 archive.
///
/// # Safety
/// Pointers must be valid UTF-8 C strings and writable out-params.
#[no_mangle]
pub unsafe extern "C" fn gamanga_archive_sevenz_read_optional(
    archive_path: *const c_char,
    exact_or_suffix: *const c_char,
    out_ptr: *mut *mut u8,
    out_len: *mut u64,
    out_cap: *mut u64,
) -> *mut c_char {
    unsafe {
        marshal_archive_read(
            archive_path,
            exact_or_suffix,
            out_ptr,
            out_len,
            out_cap,
            "gamanga_archive_sevenz_read_optional",
            sevenz_read_optional_entry,
        )
    }
}

/// Evict all cached native handles (PDFium + ZIP) for `archive_path` to release Windows file locks.
///
/// # Safety
/// `archive_path` must be null or a valid NUL-terminated UTF-8 C string pointer.
#[no_mangle]
pub unsafe extern "C" fn gamanga_archive_evict(archive_path: *const c_char) -> i32 {
    let res = panic::catch_unwind(AssertUnwindSafe(|| {
        if archive_path.is_null() {
            return -1;
        }
        if let Ok(path_str) = unsafe { CStr::from_ptr(archive_path) }.to_str() {
            // CONSTRAINT: Non-PDF archives (ZIP/CBZ/7z/CB7/EPUB) are never cached in PDFium;
            // skip PDFium eviction so non-PDF handle release never blocks behind PDF renders.
            if is_pdf_path(path_str) {
                evict_pdf(path_str);
            }
            evict_archive(path_str);
            0
        } else {
            -1
        }
    }));
    res.unwrap_or(-2)
}

/// Release all cached native handles (PDFium + ZIP).
#[no_mangle]
pub extern "C" fn gamanga_archive_clear_all() -> i32 {
    let res = panic::catch_unwind(AssertUnwindSafe(|| {
        clear_all_pdfs();
        clear_all_archives();
        0
    }));
    res.unwrap_or(-2)
}

/// Free a C string returned by `gamanga_archive_*`.
///
/// # Safety
/// `ptr` must be null or a pointer previously returned by this DLL and not yet freed.
#[no_mangle]
pub unsafe extern "C" fn gamanga_archive_free_str(ptr: *mut c_char) {
    let _ = panic::catch_unwind(AssertUnwindSafe(|| {
        if !ptr.is_null() {
            unsafe {
                let _ = CString::from_raw(ptr);
            }
        }
    }));
}

type DpapiFn = fn(&[u8]) -> (DpapiResponse, Option<Vec<u8>>);

unsafe fn marshal_dpapi(
    in_ptr: *const u8,
    in_len: u64,
    out_ptr: *mut *mut u8,
    out_len: *mut u64,
    out_cap: *mut u64,
    op_name: &str,
    handler: DpapiFn,
) -> *mut c_char {
    let outcome = panic::catch_unwind(AssertUnwindSafe(|| {
        unsafe { write_zero_out_params(out_ptr, out_len, out_cap) };
        if out_ptr.is_null() || out_len.is_null() || out_cap.is_null() {
            let json = serde_json::to_string(&DpapiResponse::err(format!(
                "Null out-pointer passed to {}",
                op_name
            )))
            .unwrap_or_default();
            return to_c_string_ptr(&json);
        }
        if in_len > MAX_DPAPI_BYTES as u64 {
            let json = serde_json::to_string(&DpapiResponse::err(format!(
                "Input exceeds DPAPI safety limit in {}",
                op_name
            )))
            .unwrap_or_default();
            return to_c_string_ptr(&json);
        }
        let Ok(len_usize) = usize::try_from(in_len) else {
            let json = serde_json::to_string(&DpapiResponse::err(format!(
                "Invalid input length in {}",
                op_name
            )))
            .unwrap_or_default();
            return to_c_string_ptr(&json);
        };
        if len_usize > 0 && in_ptr.is_null() {
            let json = serde_json::to_string(&DpapiResponse::err(format!(
                "Null input pointer with non-zero length in {}",
                op_name
            )))
            .unwrap_or_default();
            return to_c_string_ptr(&json);
        }
        let input_slice: &[u8] = if len_usize == 0 {
            &[]
        } else {
            unsafe { std::slice::from_raw_parts(in_ptr, len_usize) }
        };
        let (resp, mut maybe_bytes) = handler(input_slice);
        let json = serde_json::to_string(&resp)
            .unwrap_or_else(|_| "{\"ok\":false,\"error\":\"serialize failed\"}".to_string());
        // CONSTRAINT: Construct response CString before transferring buffer ownership.
        let c_resp = to_c_string_ptr(&json);
        if c_resp.is_null() {
            if let Some(ref mut bytes) = maybe_bytes {
                for b in bytes.iter_mut() {
                    unsafe { std::ptr::write_volatile(b, 0) };
                }
                std::sync::atomic::compiler_fence(Ordering::SeqCst);
            }
            return std::ptr::null_mut();
        }
        if let Some(bytes) = maybe_bytes {
            let (ptr, len, cap) = vec_into_tracked_raw(bytes);
            unsafe {
                *out_ptr = ptr;
                *out_len = len;
                *out_cap = cap;
            }
        }
        c_resp
    }));
    match outcome {
        Ok(ptr) => ptr,
        Err(_) => to_c_string_ptr(format!(
            "{{\"ok\":false,\"error\":\"Rust panic in {}\"}}",
            op_name
        )),
    }
}

/// # Safety
/// `host` must be a valid NUL-terminated UTF-8 C string.
#[no_mangle]
pub unsafe extern "C" fn gamanga_archive_smb_list_shares(host: *const c_char) -> *mut c_char {
    let outcome = panic::catch_unwind(AssertUnwindSafe(|| {
        if host.is_null() {
            let json = serde_json::to_string(&SmbSharesResponse::err(
                "Null host passed to gamanga_archive_smb_list_shares".to_string(),
                None,
            ))
            .unwrap_or_default();
            return to_c_string_ptr(&json);
        }
        let host_str = match unsafe { CStr::from_ptr(host) }.to_str() {
            Ok(s) => s,
            Err(e) => {
                let json = serde_json::to_string(&SmbSharesResponse::err(
                    format!("Invalid UTF-8 host: {}", e),
                    None,
                ))
                .unwrap_or_default();
                return to_c_string_ptr(&json);
            }
        };
        let resp = smb_list_shares(host_str);
        let json = serde_json::to_string(&resp)
            .unwrap_or_else(|_| "{\"ok\":false,\"error\":\"serialize failed\"}".to_string());
        to_c_string_ptr(&json)
    }));
    match outcome {
        Ok(ptr) => ptr,
        Err(_) => to_c_string_ptr(
            "{\"ok\":false,\"error\":\"Rust panic in gamanga_archive_smb_list_shares\"}",
        ),
    }
}

/// # Safety
/// `remote_unc` must be a valid NUL-terminated UTF-8 C string; `username` and `password`
/// may be null or valid NUL-terminated UTF-8 C strings.
#[no_mangle]
pub unsafe extern "C" fn gamanga_archive_smb_connect(
    remote_unc: *const c_char,
    username: *const c_char,
    password: *const c_char,
) -> *mut c_char {
    let outcome = panic::catch_unwind(AssertUnwindSafe(|| {
        if remote_unc.is_null() {
            let json = serde_json::to_string(&SmbConnectResponse::err(
                "Null remote_unc passed to gamanga_archive_smb_connect".to_string(),
                None,
            ))
            .unwrap_or_default();
            return to_c_string_ptr(&json);
        }
        let remote_str = match unsafe { CStr::from_ptr(remote_unc) }.to_str() {
            Ok(s) => s,
            Err(e) => {
                let json = serde_json::to_string(&SmbConnectResponse::err(
                    format!("Invalid UTF-8 remote_unc: {}", e),
                    None,
                ))
                .unwrap_or_default();
                return to_c_string_ptr(&json);
            }
        };
        let user_opt = if username.is_null() {
            None
        } else {
            match unsafe { CStr::from_ptr(username) }.to_str() {
                Ok(s) => Some(s),
                Err(_) => {
                    let json = serde_json::to_string(&SmbConnectResponse::err(
                        "Invalid UTF-8 username".to_string(),
                        None,
                    ))
                    .unwrap_or_default();
                    return to_c_string_ptr(&json);
                }
            }
        };
        let pass_opt = if password.is_null() {
            None
        } else {
            match unsafe { CStr::from_ptr(password) }.to_str() {
                Ok(s) => Some(s),
                Err(_) => {
                    let json = serde_json::to_string(&SmbConnectResponse::err(
                        "Invalid UTF-8 password".to_string(),
                        None,
                    ))
                    .unwrap_or_default();
                    return to_c_string_ptr(&json);
                }
            }
        };
        let resp = smb_connect_share(remote_str, user_opt, pass_opt);
        let json = serde_json::to_string(&resp)
            .unwrap_or_else(|_| "{\"ok\":false,\"error\":\"serialize failed\"}".to_string());
        to_c_string_ptr(&json)
    }));
    match outcome {
        Ok(ptr) => ptr,
        Err(_) => to_c_string_ptr(
            "{\"ok\":false,\"error\":\"Rust panic in gamanga_archive_smb_connect\"}",
        ),
    }
}

/// # Safety
/// Returns an owned UTF-8 JSON C string that must be freed via `gamanga_archive_free_str`.
#[no_mangle]
pub unsafe extern "C" fn gamanga_archive_smb_list_mapped() -> *mut c_char {
    let outcome = panic::catch_unwind(AssertUnwindSafe(|| {
        let resp = smb_list_mapped();
        let json = serde_json::to_string(&resp).unwrap_or_else(|_| {
            serde_json::to_string(&SmbMappedResponse::err("serialize failed".to_string()))
                .unwrap_or_default()
        });
        to_c_string_ptr(&json)
    }));
    match outcome {
        Ok(ptr) => ptr,
        Err(_) => to_c_string_ptr(
            "{\"ok\":false,\"error\":\"Rust panic in gamanga_archive_smb_list_mapped\"}",
        ),
    }
}

/// # Safety
/// `in_ptr` must be valid for `in_len` bytes when `in_len > 0`; out-pointers must be valid.
#[no_mangle]
pub unsafe extern "C" fn gamanga_archive_dpapi_protect(
    in_ptr: *const u8,
    in_len: u64,
    out_ptr: *mut *mut u8,
    out_len: *mut u64,
    out_cap: *mut u64,
) -> *mut c_char {
    marshal_dpapi(
        in_ptr,
        in_len,
        out_ptr,
        out_len,
        out_cap,
        "gamanga_archive_dpapi_protect",
        dpapi_protect,
    )
}

/// # Safety
/// `in_ptr` must be valid for `in_len` bytes when `in_len > 0`; out-pointers must be valid.
#[no_mangle]
pub unsafe extern "C" fn gamanga_archive_dpapi_unprotect(
    in_ptr: *const u8,
    in_len: u64,
    out_ptr: *mut *mut u8,
    out_len: *mut u64,
    out_cap: *mut u64,
) -> *mut c_char {
    marshal_dpapi(
        in_ptr,
        in_len,
        out_ptr,
        out_len,
        out_cap,
        "gamanga_archive_dpapi_unprotect",
        dpapi_unprotect,
    )
}

/// Pack local image files and optional inline metadata (e.g. `ComicInfo.xml`) into a CBZ archive.
///
/// # Safety
/// `spec_json` must be null or a valid NUL-terminated UTF-8 JSON C string pointer.
#[no_mangle]
pub unsafe extern "C" fn gamanga_archive_zip_pack(spec_json: *const c_char) -> *mut c_char {
    let outcome = panic::catch_unwind(AssertUnwindSafe(|| {
        if spec_json.is_null() {
            let json = serde_json::to_string(&CbzPackResponse::err(
                "Null spec_json passed to gamanga_archive_zip_pack".to_string(),
            ))
            .unwrap_or_default();
            return to_c_string_ptr(&json);
        }
        let spec_str = match unsafe { CStr::from_ptr(spec_json) }.to_str() {
            Ok(s) => s,
            Err(e) => {
                let json = serde_json::to_string(&CbzPackResponse::err(format!(
                    "Invalid UTF-8 spec_json: {}",
                    e
                )))
                .unwrap_or_default();
                return to_c_string_ptr(&json);
            }
        };
        let resp = zip_pack_cbz(spec_str);
        let json = serde_json::to_string(&resp)
            .unwrap_or_else(|_| "{\"ok\":false,\"error\":\"serialize failed\"}".to_string());
        to_c_string_ptr(&json)
    }));
    match outcome {
        Ok(ptr) => ptr,
        Err(_) => to_c_string_ptr(
            "{\"ok\":false,\"error\":\"Rust panic in gamanga_archive_zip_pack\"}",
        ),
    }
}

/// Decode a JPEG XL (`.jxl`) image buffer into tightly packed RGBA8888 bytes in native memory.
///
/// # Safety
/// `in_ptr` must be valid for `in_len` bytes when `in_len > 0`; `out_ptr`, `out_len`, and `out_cap`
/// must be valid writable pointers.
#[no_mangle]
pub unsafe extern "C" fn gamanga_archive_image_decode_rgba(
    in_ptr: *const u8,
    in_len: u64,
    out_ptr: *mut *mut u8,
    out_len: *mut u64,
    out_cap: *mut u64,
) -> *mut c_char {
    let outcome = panic::catch_unwind(AssertUnwindSafe(|| {
        // CONSTRAINT: Always zero out-parameters before any fallible step.
        unsafe { write_zero_out_params(out_ptr, out_len, out_cap) };
        if out_ptr.is_null() || out_len.is_null() || out_cap.is_null() {
            let json = serde_json::to_string(&ImageDecodeResponse::err(
                "Null out-pointer passed to gamanga_archive_image_decode_rgba".to_string(),
            ))
            .unwrap_or_default();
            return to_c_string_ptr(&json);
        }
        if in_len == 0 || in_ptr.is_null() {
            let json = serde_json::to_string(&ImageDecodeResponse::err(
                "Null or empty input passed to gamanga_archive_image_decode_rgba".to_string(),
            ))
            .unwrap_or_default();
            return to_c_string_ptr(&json);
        }
        if in_len > MAX_ENCODED_IMAGE_BYTES as u64 {
            let json = serde_json::to_string(&ImageDecodeResponse::err(format!(
                "Input exceeds safety limit ({} > {} bytes)",
                in_len, MAX_ENCODED_IMAGE_BYTES
            )))
            .unwrap_or_default();
            return to_c_string_ptr(&json);
        }
        let Ok(len_usize) = usize::try_from(in_len) else {
            let json = serde_json::to_string(&ImageDecodeResponse::err(
                "Invalid input length in gamanga_archive_image_decode_rgba".to_string(),
            ))
            .unwrap_or_default();
            return to_c_string_ptr(&json);
        };
        let input_slice = unsafe { std::slice::from_raw_parts(in_ptr, len_usize) };
        let (resp, maybe_rgba) = decode_image_rgba(input_slice);
        let json = serde_json::to_string(&resp)
            .unwrap_or_else(|_| "{\"ok\":false,\"error\":\"serialize failed\"}".to_string());
        // CONSTRAINT: Construct response CString before transferring buffer ownership.
        let c_resp = to_c_string_ptr(&json);
        if !c_resp.is_null() {
            if let Some(rgba) = maybe_rgba {
                let (ptr, len, cap) = vec_into_tracked_raw(rgba);
                unsafe {
                    *out_ptr = ptr;
                    *out_len = len;
                    *out_cap = cap;
                }
            }
        }
        c_resp
    }));
    match outcome {
        Ok(ptr) => ptr,
        Err(_) => to_c_string_ptr(
            "{\"ok\":false,\"error\":\"Rust panic in gamanga_archive_image_decode_rgba\"}",
        ),
    }
}

/// Probe image header dimensions, format, and EXIF orientation without decoding pixels.
///
/// # Safety
/// `in_ptr` must be valid for `in_len` bytes when `in_len > 0`.
#[no_mangle]
pub unsafe extern "C" fn gamanga_archive_image_probe(
    in_ptr: *const u8,
    in_len: u64,
) -> *mut c_char {
    let outcome = panic::catch_unwind(AssertUnwindSafe(|| {
        if in_len == 0 || in_ptr.is_null() {
            return to_c_string_ptr(
                serde_json::to_string(&ImageProbeResponse::err(
                    "Null or empty input passed to gamanga_archive_image_probe".to_string(),
                ))
                .unwrap_or_default(),
            );
        }
        if in_len > MAX_ENCODED_IMAGE_BYTES as u64 {
            return to_c_string_ptr(
                serde_json::to_string(&ImageProbeResponse::err(format!(
                    "Input exceeds safety limit ({} > {} bytes)",
                    in_len, MAX_ENCODED_IMAGE_BYTES
                )))
                .unwrap_or_default(),
            );
        }
        let Ok(len_usize) = usize::try_from(in_len) else {
            return to_c_string_ptr(
                serde_json::to_string(&ImageProbeResponse::err(
                    "Invalid input length in gamanga_archive_image_probe".to_string(),
                ))
                .unwrap_or_default(),
            );
        };
        let input_slice = unsafe { std::slice::from_raw_parts(in_ptr, len_usize) };
        let resp = probe_image(input_slice);
        to_c_string_ptr(
            serde_json::to_string(&resp)
                .unwrap_or_else(|_| "{\"ok\":false,\"error\":\"serialize failed\"}".to_string()),
        )
    }));
    match outcome {
        Ok(ptr) => ptr,
        Err(_) => to_c_string_ptr("{\"ok\":false,\"error\":\"Rust panic in gamanga_archive_image_probe\"}"),
    }
}

/// Single-pass cover thumbnail compaction returning either `passthrough: true` or compacted JPEG bytes.
///
/// # Safety
/// `in_ptr` must be valid for `in_len` bytes when `in_len > 0`; out-pointers must be valid.
#[no_mangle]
pub unsafe extern "C" fn gamanga_archive_image_compact_cover(
    in_ptr: *const u8,
    in_len: u64,
    max_side: u32,
    quality: u32,
    pass_through_max_bytes: u64,
    out_ptr: *mut *mut u8,
    out_len: *mut u64,
    out_cap: *mut u64,
) -> *mut c_char {
    let outcome = panic::catch_unwind(AssertUnwindSafe(|| {
        unsafe { write_zero_out_params(out_ptr, out_len, out_cap) };
        if out_ptr.is_null() || out_len.is_null() || out_cap.is_null() {
            return to_c_string_ptr(
                serde_json::to_string(&CoverCompactResponse::err(
                    "Null out-pointer passed to gamanga_archive_image_compact_cover".to_string(),
                ))
                .unwrap_or_default(),
            );
        }
        if in_len == 0 || in_ptr.is_null() || in_len > MAX_ENCODED_IMAGE_BYTES as u64 {
            return to_c_string_ptr(
                serde_json::to_string(&CoverCompactResponse::err(
                    "Invalid input passed to gamanga_archive_image_compact_cover".to_string(),
                ))
                .unwrap_or_default(),
            );
        }
        let Ok(len_usize) = usize::try_from(in_len) else {
            return to_c_string_ptr(
                serde_json::to_string(&CoverCompactResponse::err(
                    "Invalid input length in gamanga_archive_image_compact_cover".to_string(),
                ))
                .unwrap_or_default(),
            );
        };
        let input_slice = unsafe { std::slice::from_raw_parts(in_ptr, len_usize) };
        let pt_limit = usize::try_from(pass_through_max_bytes).unwrap_or(usize::MAX);
        let (resp, maybe_bytes) = compact_cover(input_slice, max_side, quality.clamp(1, 100) as u8, pt_limit);
        let c_resp = to_c_string_ptr(
            serde_json::to_string(&resp)
                .unwrap_or_else(|_| "{\"ok\":false,\"error\":\"serialize failed\"}".to_string()),
        );
        if !c_resp.is_null() {
            if let Some(bytes) = maybe_bytes {
                let (ptr, len, cap) = vec_into_tracked_raw(bytes);
                unsafe {
                    *out_ptr = ptr;
                    *out_len = len;
                    *out_cap = cap;
                }
            }
        }
        c_resp
    }));
    match outcome {
        Ok(ptr) => ptr,
        Err(_) => to_c_string_ptr("{\"ok\":false,\"error\":\"Rust panic in gamanga_archive_image_compact_cover\"}"),
    }
}

/// Decode and optionally slice an image into tightly packed RGBA8888 tiles described by `spec_json`.
///
/// # Safety
/// `in_ptr` must be valid for `in_len` bytes when `in_len > 0`; `spec_json` and out-pointers must be valid.
#[no_mangle]
pub unsafe extern "C" fn gamanga_archive_image_decode_tiles(
    in_ptr: *const u8,
    in_len: u64,
    spec_json: *const c_char,
    out_ptr: *mut *mut u8,
    out_len: *mut u64,
    out_cap: *mut u64,
) -> *mut c_char {
    let outcome = panic::catch_unwind(AssertUnwindSafe(|| {
        unsafe { write_zero_out_params(out_ptr, out_len, out_cap) };
        if out_ptr.is_null() || out_len.is_null() || out_cap.is_null() {
            return to_c_string_ptr(
                serde_json::to_string(&TileDecodeResponse::err(
                    "Null out-pointer passed to gamanga_archive_image_decode_tiles".to_string(),
                ))
                .unwrap_or_default(),
            );
        }
        if in_len == 0 || in_ptr.is_null() || spec_json.is_null() || in_len > MAX_ENCODED_IMAGE_BYTES as u64 {
            return to_c_string_ptr(
                serde_json::to_string(&TileDecodeResponse::err(
                    "Invalid input passed to gamanga_archive_image_decode_tiles".to_string(),
                ))
                .unwrap_or_default(),
            );
        }
        let Ok(len_usize) = usize::try_from(in_len) else {
            return to_c_string_ptr(
                serde_json::to_string(&TileDecodeResponse::err(
                    "Invalid input length in gamanga_archive_image_decode_tiles".to_string(),
                ))
                .unwrap_or_default(),
            );
        };
        let spec_str = match unsafe { bounded_cstr_to_str(spec_json, MAX_JSON_ARG_BYTES) } {
            Ok(s) => s,
            Err(e) => {
                return to_c_string_ptr(
                    serde_json::to_string(&TileDecodeResponse::err(format!("Invalid spec_json: {}", e)))
                        .unwrap_or_default(),
                );
            }
        };
        let spec: TileDecodeSpec = match serde_json::from_str(spec_str) {
            Ok(s) => s,
            Err(e) => {
                return to_c_string_ptr(
                    serde_json::to_string(&TileDecodeResponse::err(format!("Invalid spec_json: {}", e)))
                        .unwrap_or_default(),
                );
            }
        };
        let input_slice = unsafe { std::slice::from_raw_parts(in_ptr, len_usize) };
        let (resp, maybe_bytes) = decode_tiles_streaming(input_slice, &spec);
        let c_resp = to_c_string_ptr(
            serde_json::to_string(&resp)
                .unwrap_or_else(|_| "{\"ok\":false,\"error\":\"serialize failed\"}".to_string()),
        );
        if !c_resp.is_null() {
            if let Some(bytes) = maybe_bytes {
                let (ptr, len, cap) = vec_into_tracked_raw(bytes);
                unsafe {
                    *out_ptr = ptr;
                    *out_len = len;
                    *out_cap = cap;
                }
            }
        }
        c_resp
    }));
    match outcome {
        Ok(ptr) => ptr,
        Err(_) => to_c_string_ptr("{\"ok\":false,\"error\":\"Rust panic in gamanga_archive_image_decode_tiles\"}"),
    }
}

/// Single-step decode + block rearrangement/rotation directly into RGBA8888 bytes.
///
/// # Safety
/// `in_ptr` must be valid for `in_len` bytes when `in_len > 0`; `ops_json` and out-pointers must be valid.
#[no_mangle]
pub unsafe extern "C" fn gamanga_archive_image_descramble_to_rgba(
    in_ptr: *const u8,
    in_len: u64,
    ops_json: *const c_char,
    out_ptr: *mut *mut u8,
    out_len: *mut u64,
    out_cap: *mut u64,
) -> *mut c_char {
    let outcome = panic::catch_unwind(AssertUnwindSafe(|| {
        unsafe { write_zero_out_params(out_ptr, out_len, out_cap) };
        if out_ptr.is_null() || out_len.is_null() || out_cap.is_null() {
            return to_c_string_ptr(
                serde_json::to_string(&ImageDecodeResponse::err(
                    "Null out-pointer passed to gamanga_archive_image_descramble_to_rgba".to_string(),
                ))
                .unwrap_or_default(),
            );
        }
        if in_len == 0 || in_ptr.is_null() || ops_json.is_null() || in_len > MAX_ENCODED_IMAGE_BYTES as u64 {
            return to_c_string_ptr(
                serde_json::to_string(&ImageDecodeResponse::err(
                    "Invalid input passed to gamanga_archive_image_descramble_to_rgba".to_string(),
                ))
                .unwrap_or_default(),
            );
        }
        let Ok(len_usize) = usize::try_from(in_len) else {
            return to_c_string_ptr(
                serde_json::to_string(&ImageDecodeResponse::err(
                    "Invalid input length in gamanga_archive_image_descramble_to_rgba".to_string(),
                ))
                .unwrap_or_default(),
            );
        };
        let ops_str = match unsafe { bounded_cstr_to_str(ops_json, MAX_JSON_ARG_BYTES) } {
            Ok(s) => s,
            Err(e) => {
                return to_c_string_ptr(
                    serde_json::to_string(&ImageDecodeResponse::err(format!("Invalid ops_json: {}", e)))
                        .unwrap_or_default(),
                );
            }
        };
        let input_slice = unsafe { std::slice::from_raw_parts(in_ptr, len_usize) };
        let (resp, maybe_bytes) = descramble_encoded_to_rgba(input_slice, ops_str);
        let c_resp = to_c_string_ptr(
            serde_json::to_string(&resp)
                .unwrap_or_else(|_| "{\"ok\":false,\"error\":\"serialize failed\"}".to_string()),
        );
        if !c_resp.is_null() {
            if let Some(bytes) = maybe_bytes {
                let (ptr, len, cap) = vec_into_tracked_raw(bytes);
                unsafe {
                    *out_ptr = ptr;
                    *out_len = len;
                    *out_cap = cap;
                }
            }
        }
        c_resp
    }));
    match outcome {
        Ok(ptr) => ptr,
        Err(_) => to_c_string_ptr("{\"ok\":false,\"error\":\"Rust panic in gamanga_archive_image_descramble_to_rgba\"}"),
    }
}

/// Free a native byte buffer returned via `*out_ptr/*out_len/*out_cap`.
///
/// # Safety
/// `(ptr, len, cap)` must be the exact triplet returned by this DLL and not yet freed.
#[no_mangle]
pub unsafe extern "C" fn gamanga_archive_free_buf(ptr: *mut u8, len: u64, cap: u64) {
    let _ = panic::catch_unwind(AssertUnwindSafe(|| {
        if ptr.is_null() || cap == 0 {
            return;
        }
        let Ok(l) = usize::try_from(len) else {
            return;
        };
        let Ok(c) = usize::try_from(cap) else {
            return;
        };
        if l <= c && c <= isize::MAX as usize {
            unsafe {
                let _ = Vec::from_raw_parts(ptr, l, c);
            }
            LIVE_BUF_ALLOCS.fetch_sub(1, Ordering::AcqRel);
        }
    }));
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ffi_abi_and_null_guards_never_panic() {
        assert_eq!(gamanga_archive_abi_version(), 6);
        assert_eq!(gamanga_archive_pdfium_ready(), 0);
        unsafe {
            assert_eq!(gamanga_archive_init_pdfium(std::ptr::null()), -1);
            assert_eq!(gamanga_archive_pdf_evict(std::ptr::null()), -1);
            assert_eq!(gamanga_archive_evict(std::ptr::null()), -1);
            assert_eq!(gamanga_archive_pdf_clear_all(), 0);
            assert_eq!(gamanga_archive_clear_all(), 0);

            let p = gamanga_archive_pdf_inspect(std::ptr::null());
            assert!(!p.is_null());
            let s = CStr::from_ptr(p).to_str().unwrap().to_string();
            gamanga_archive_free_str(p);
            assert!(s.contains("\"ok\":false"));

            let zl = gamanga_archive_zip_list(std::ptr::null());
            assert!(!zl.is_null());
            let zs = CStr::from_ptr(zl).to_str().unwrap().to_string();
            gamanga_archive_free_str(zl);
            assert!(zs.contains("\"ok\":false"));

            let sl = gamanga_archive_sevenz_list(std::ptr::null());
            assert!(!sl.is_null());
            let ss = CStr::from_ptr(sl).to_str().unwrap().to_string();
            gamanga_archive_free_str(sl);
            assert!(ss.contains("\"ok\":false"));

            let mut out_ptr: *mut u8 = std::ptr::dangling_mut();
            let mut out_len: u64 = 99;
            let mut out_cap: u64 = 99;
            let r = gamanga_archive_pdf_render_rgba(
                std::ptr::null(),
                0,
                1024,
                &mut out_ptr,
                &mut out_len,
                &mut out_cap,
            );
            assert!(out_ptr.is_null());
            assert_eq!(out_len, 0);
            assert_eq!(out_cap, 0);
            assert!(!r.is_null());
            gamanga_archive_free_str(r);

            let mut z_ptr: *mut u8 = std::ptr::dangling_mut();
            let mut z_len: u64 = 42;
            let mut z_cap: u64 = 42;
            let zr = gamanga_archive_zip_read(
                std::ptr::null(),
                std::ptr::null(),
                &mut z_ptr,
                &mut z_len,
                &mut z_cap,
            );
            assert!(z_ptr.is_null());
            assert_eq!(z_len, 0);
            assert_eq!(z_cap, 0);
            assert!(!zr.is_null());
            gamanga_archive_free_str(zr);

            let smbs = gamanga_archive_smb_list_shares(std::ptr::null());
            assert!(!smbs.is_null());
            gamanga_archive_free_str(smbs);

            let smbc = gamanga_archive_smb_connect(
                std::ptr::null(),
                std::ptr::null(),
                std::ptr::null(),
            );
            assert!(!smbc.is_null());
            gamanga_archive_free_str(smbc);

            let smbm = gamanga_archive_smb_list_mapped();
            assert!(!smbm.is_null());
            gamanga_archive_free_str(smbm);

            let mut d_ptr: *mut u8 = std::ptr::dangling_mut();
            let mut d_len: u64 = 7;
            let mut d_cap: u64 = 7;
            let dp = gamanga_archive_dpapi_protect(
                std::ptr::null(),
                10,
                &mut d_ptr,
                &mut d_len,
                &mut d_cap,
            );
            assert!(d_ptr.is_null());
            assert_eq!(d_len, 0);
            assert_eq!(d_cap, 0);
            assert!(!dp.is_null());
            gamanga_archive_free_str(dp);

            let zp = gamanga_archive_zip_pack(std::ptr::null());
            assert!(!zp.is_null());
            let zps = CStr::from_ptr(zp).to_str().unwrap().to_string();
            gamanga_archive_free_str(zp);
            assert!(zps.contains("\"ok\":false"));

            let mut j_ptr: *mut u8 = std::ptr::dangling_mut();
            let mut j_len: u64 = 11;
            let mut j_cap: u64 = 11;
            let jp = gamanga_archive_image_decode_rgba(
                std::ptr::null(),
                10,
                &mut j_ptr,
                &mut j_len,
                &mut j_cap,
            );
            assert!(j_ptr.is_null());
            assert_eq!(j_len, 0);
            assert_eq!(j_cap, 0);
            assert!(!jp.is_null());
            gamanga_archive_free_str(jp);

            let pr = gamanga_archive_image_probe(std::ptr::null(), 10);
            assert!(!pr.is_null());
            let prs = CStr::from_ptr(pr).to_str().unwrap().to_string();
            gamanga_archive_free_str(pr);
            assert!(prs.contains("\"ok\":false"));

            let mut cc_ptr: *mut u8 = std::ptr::dangling_mut();
            let mut cc_len: u64 = 5;
            let mut cc_cap: u64 = 5;
            let cc = gamanga_archive_image_compact_cover(
                std::ptr::null(),
                10,
                512,
                85,
                98304,
                &mut cc_ptr,
                &mut cc_len,
                &mut cc_cap,
            );
            assert!(cc_ptr.is_null());
            assert_eq!(cc_len, 0);
            assert_eq!(cc_cap, 0);
            assert!(!cc.is_null());
            gamanga_archive_free_str(cc);

            let mut dt_ptr: *mut u8 = std::ptr::dangling_mut();
            let mut dt_len: u64 = 5;
            let mut dt_cap: u64 = 5;
            let dt = gamanga_archive_image_decode_tiles(
                std::ptr::null(),
                10,
                std::ptr::null(),
                &mut dt_ptr,
                &mut dt_len,
                &mut dt_cap,
            );
            assert!(dt_ptr.is_null());
            assert_eq!(dt_len, 0);
            assert_eq!(dt_cap, 0);
            assert!(!dt.is_null());
            gamanga_archive_free_str(dt);

            let mut ds_ptr: *mut u8 = std::ptr::dangling_mut();
            let mut ds_len: u64 = 5;
            let mut ds_cap: u64 = 5;
            let ds = gamanga_archive_image_descramble_to_rgba(
                std::ptr::null(),
                10,
                std::ptr::null(),
                &mut ds_ptr,
                &mut ds_len,
                &mut ds_cap,
            );
            assert!(ds_ptr.is_null());
            assert_eq!(ds_len, 0);
            assert_eq!(ds_cap, 0);
            assert!(!ds.is_null());
            gamanga_archive_free_str(ds);

            let pf = gamanga_archive_parse_propfind(std::ptr::null(), 0, std::ptr::null());
            assert!(!pf.is_null());
            gamanga_archive_free_str(pf);

            let rz = gamanga_archive_remote_zip_list(std::ptr::null(), 0, None, std::ptr::null_mut());
            assert!(!rz.is_null());
            gamanga_archive_free_str(rz);

            let st = gamanga_archive_scan_tree(std::ptr::null());
            assert!(!st.is_null());
            gamanga_archive_free_str(st);
        }
    }

    #[test]
    fn ffi_buf_alloc_free_has_zero_leaks() {
        let before = gamanga_archive_debug_live_buf_allocs();
        let (p, l, c) = vec_into_tracked_raw(vec![0xAAu8; 4096]);
        assert_eq!(gamanga_archive_debug_live_buf_allocs(), before + 1);
        unsafe {
            gamanga_archive_free_buf(p, l, c);
        }
        assert_eq!(gamanga_archive_debug_live_buf_allocs(), before);
    }
}
