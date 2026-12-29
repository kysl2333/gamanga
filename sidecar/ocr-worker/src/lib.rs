pub mod dml_compute;
pub mod dxgi;
pub mod onnx_dml_fix;
pub mod panel;
pub mod pipeline;
pub mod shm;
pub mod upscale;
pub mod worker;

pub use panel::PanelBox;
pub use worker::DetectedRegion;

use std::ffi::{CStr, CString};
use std::mem::ManuallyDrop;
use std::os::raw::c_char;
use std::panic::{self, AssertUnwindSafe};
use std::path::PathBuf;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Mutex, OnceLock};

use worker::{
    handle_analyze_mem_locked, handle_detect_panels_mem_locked, handle_json_command_locked,
    handle_upscale_mem_locked, WorkerResponse, WorkerState,
};

static IN_PROCESS_STATE: OnceLock<Mutex<WorkerState>> = OnceLock::new();
static LIVE_BUF_ALLOCS: AtomicUsize = AtomicUsize::new(0);

fn global_state() -> &'static Mutex<WorkerState> {
    IN_PROCESS_STATE.get_or_init(|| Mutex::new(WorkerState::default()))
}

fn to_c_string_ptr(s: impl Into<String>) -> *mut c_char {
    // CONSTRAINT: Strip any interior NUL bytes so CString::new never fails across FFI.
    let owned = s.into();
    let sanitized = if owned.as_bytes().contains(&0) {
        owned.replace('\0', "")
    } else {
        owned
    };
    CString::new(sanitized)
        .unwrap_or_else(|_| CString::new("{\"ok\":false,\"error\":\"FFI encoding error\"}").unwrap())
        .into_raw()
}

/// C-ABI version identifier for host compatibility checks.
/// v1: file-path JSON-RPC (`gamanga_ai_call`).
/// v2: adds zero-copy memory buffer FFI (`gamanga_ai_upscale_mem`, `gamanga_ai_analyze_mem`, `gamanga_ai_free_buf`).
/// v3: adds in-memory manga panel detection FFI (`gamanga_ai_detect_panels_mem`).
/// v4: adds cooperative upscale cancellation FFI (`gamanga_ai_cancel_upscale`).
#[no_mangle]
pub extern "C" fn gamanga_ai_abi_version() -> i32 {
    4
}

/// Request cooperative cancellation for an in-flight or queued upscale task.
/// Checked between tiles in `UpscalePipeline::run_tiled` and before decoding/post-processing.
#[no_mangle]
pub extern "C" fn gamanga_ai_cancel_upscale(task_id: u64) {
    let _ = panic::catch_unwind(AssertUnwindSafe(|| {
        upscale::mark_upscale_task_cancelled(task_id);
    }));
}

/// Diagnostic counter of live native byte buffers awaiting `gamanga_ai_free_buf`.
#[no_mangle]
pub extern "C" fn gamanga_ai_debug_live_buf_allocs() -> u64 {
    LIVE_BUF_ALLOCS.load(Ordering::Acquire) as u64
}

fn vec_into_tracked_raw(v: Vec<u8>) -> (*mut u8, u64, u64) {
    if v.capacity() == 0 {
        return (std::ptr::null_mut(), 0, 0);
    }
    let mut md = ManuallyDrop::new(v);
    LIVE_BUF_ALLOCS.fetch_add(1, Ordering::AcqRel);
    (md.as_mut_ptr(), md.len() as u64, md.capacity() as u64)
}

/// Pin the `onnxruntime.dll` path and initialize the shared ORT environment.
/// Returns `0` on success, `-1` on invalid path, `-2` on ORT init error, `-3` on panic.
///
/// # Safety
/// `ort_dll_path` must be either null or a valid NUL-terminated UTF-8 C string pointer.
#[no_mangle]
pub unsafe extern "C" fn gamanga_ai_init(ort_dll_path: *const c_char) -> i32 {
    let result = panic::catch_unwind(AssertUnwindSafe(|| {
        if !ort_dll_path.is_null() {
            let cstr = unsafe { CStr::from_ptr(ort_dll_path) };
            match cstr.to_str() {
                Ok(s) if !s.trim().is_empty() => {
                    pipeline::set_ort_dll_path(PathBuf::from(s.trim()));
                }
                Ok(_) => {}
                Err(_) => return -1,
            }
        }
        match pipeline::init_ort_runtime() {
            Ok(_) => 0,
            Err(_) => -2,
        }
    }));
    result.unwrap_or(-3)
}

/// Execute one JSON-RPC command in-process and return a heap-allocated UTF-8 JSON C string.
/// Caller MUST release the returned pointer via `gamanga_ai_free_str`.
/// CONSTRAINT: Every panic is caught before crossing the C-ABI boundary and resets worker state
/// so a Rust panic can never abort the host JVM process.
///
/// # Safety
/// `req_json` must be either null or a valid NUL-terminated UTF-8 C string pointer.
#[no_mangle]
pub unsafe extern "C" fn gamanga_ai_call(req_json: *const c_char) -> *mut c_char {
    let outcome = panic::catch_unwind(AssertUnwindSafe(|| {
        if req_json.is_null() {
            return serde_json::to_string(&WorkerResponse::err(
                None,
                "Null request pointer passed to gamanga_ai_call".to_string(),
            ))
            .unwrap_or_default();
        }
        let req_str = match unsafe { CStr::from_ptr(req_json) }.to_str() {
            Ok(s) => s.to_string(),
            Err(e) => {
                return serde_json::to_string(&WorkerResponse::err(
                    None,
                    format!("Invalid UTF-8 in FFI request: {}", e),
                ))
                .unwrap_or_default();
            }
        };
        let (resp_json, _should_exit) = handle_json_command_locked(global_state(), &req_str);
        resp_json
    }));

    panic::catch_unwind(AssertUnwindSafe(|| match outcome {
        Ok(resp_json) => to_c_string_ptr(&resp_json),
        Err(payload) => {
            recover_and_unload_on_panic();
            let panic_msg = payload
                .downcast_ref::<&str>()
                .map(|s| (*s).to_string())
                .or_else(|| payload.downcast_ref::<String>().cloned())
                .unwrap_or_else(|| "unknown native panic".to_string());
            let resp = serde_json::to_string(&WorkerResponse::err(
                None,
                format!("Native Rust worker panicked safely: {}", panic_msg),
            ))
            .unwrap_or_default();
            to_c_string_ptr(&resp)
        }
    }))
    .unwrap_or(std::ptr::null_mut())
}

/// Free a UTF-8 C string returned by `gamanga_ai_call`, `gamanga_ai_upscale_mem`, or `gamanga_ai_analyze_mem`.
///
/// # Safety
/// `ptr` must be null or a pointer previously returned by this library and not yet freed.
#[no_mangle]
pub unsafe extern "C" fn gamanga_ai_free_str(ptr: *mut c_char) {
    if ptr.is_null() {
        return;
    }
    let _ = panic::catch_unwind(AssertUnwindSafe(|| unsafe {
        drop(CString::from_raw(ptr));
    }));
}

/// Free a native byte buffer returned via `gamanga_ai_upscale_mem`.
///
/// # Safety
/// `(ptr, len, cap)` must be either `(null, 0, 0)` or the exact triple written by `gamanga_ai_upscale_mem`.
#[no_mangle]
pub unsafe extern "C" fn gamanga_ai_free_buf(ptr: *mut u8, len: u64, cap: u64) {
    if ptr.is_null() || cap == 0 {
        return;
    }
    let _ = panic::catch_unwind(AssertUnwindSafe(|| {
        if let (Ok(l), Ok(c)) = (usize::try_from(len), usize::try_from(cap)) {
            if l <= c && c <= isize::MAX as usize {
                unsafe {
                    drop(Vec::from_raw_parts(ptr, l, c));
                }
                LIVE_BUF_ALLOCS.fetch_sub(1, Ordering::AcqRel);
            }
        }
    }));
}

fn recover_and_unload_on_panic() {
    let _ = panic::catch_unwind(AssertUnwindSafe(|| {
        let mutex = global_state();
        let mut guard = mutex.lock().unwrap_or_else(|poisoned| {
            let inner = poisoned.into_inner();
            mutex.clear_poison();
            inner
        });
        guard.unload_all();
    }));
}

/// Execute 2x AI upscaling directly from encoded image bytes in memory and write contiguous
/// RGBA8888 output pixels to `(out_ptr, out_len, out_cap)`.
/// Caller MUST free the returned JSON string via `gamanga_ai_free_str` and, when `*out_ptr` is
/// non-null, free the pixel buffer via `gamanga_ai_free_buf(*out_ptr, *out_len, *out_cap)`.
///
/// # Safety
/// `req_json` must be a valid NUL-terminated UTF-8 string; `img_ptr` must be valid for `img_len` bytes;
/// `out_ptr`, `out_len`, and `out_cap` must be valid non-null writable pointers.
#[no_mangle]
pub unsafe extern "C" fn gamanga_ai_upscale_mem(
    req_json: *const c_char,
    img_ptr: *const u8,
    img_len: u64,
    out_ptr: *mut *mut u8,
    out_len: *mut u64,
    out_cap: *mut u64,
) -> *mut c_char {
    // CONSTRAINT: Always zero out-parameters before any fallible step so callers never read stale pointers.
    if !out_ptr.is_null() {
        unsafe { *out_ptr = std::ptr::null_mut() };
    }
    if !out_len.is_null() {
        unsafe { *out_len = 0 };
    }
    if !out_cap.is_null() {
        unsafe { *out_cap = 0 };
    }

    let outcome = panic::catch_unwind(AssertUnwindSafe(|| {
        if req_json.is_null() || out_ptr.is_null() || out_len.is_null() || out_cap.is_null() {
            let resp = serde_json::to_string(&WorkerResponse::err(
                None,
                "Null pointer passed to gamanga_ai_upscale_mem".to_string(),
            ))
            .unwrap_or_default();
            return (resp, None);
        }
        if img_ptr.is_null() || img_len == 0 {
            let resp = serde_json::to_string(&WorkerResponse::err(
                None,
                "Empty image buffer passed to gamanga_ai_upscale_mem".to_string(),
            ))
            .unwrap_or_default();
            return (resp, None);
        }
        let len_usize = match usize::try_from(img_len) {
            Ok(n) if n <= isize::MAX as usize => n,
            _ => {
                let resp = serde_json::to_string(&WorkerResponse::err(
                    None,
                    "Image length exceeds platform limit".to_string(),
                ))
                .unwrap_or_default();
                return (resp, None);
            }
        };
        let req_str = match unsafe { CStr::from_ptr(req_json) }.to_str() {
            Ok(s) => s.to_string(),
            Err(e) => {
                let resp = serde_json::to_string(&WorkerResponse::err(
                    None,
                    format!("Invalid UTF-8 in upscale_mem request: {}", e),
                ))
                .unwrap_or_default();
                return (resp, None);
            }
        };
        let img_slice = unsafe { std::slice::from_raw_parts(img_ptr, len_usize) };
        handle_upscale_mem_locked(global_state(), &req_str, img_slice)
    }));

    panic::catch_unwind(AssertUnwindSafe(|| match outcome {
        Ok((resp_json, maybe_rgba)) => {
            // CONSTRAINT: Allocate response CString before transferring pixel buffer ownership
            // so a null response pointer can never orphan a tracked native buffer.
            let resp_cstr = to_c_string_ptr(&resp_json);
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
        }
        Err(payload) => {
            recover_and_unload_on_panic();
            let panic_msg = payload
                .downcast_ref::<&str>()
                .map(|s| (*s).to_string())
                .or_else(|| payload.downcast_ref::<String>().cloned())
                .unwrap_or_else(|| "unknown native panic".to_string());
            let resp = serde_json::to_string(&WorkerResponse::err(
                None,
                format!("Native Rust upscale_mem panicked safely: {}", panic_msg),
            ))
            .unwrap_or_default();
            to_c_string_ptr(&resp)
        }
    }))
    .unwrap_or(std::ptr::null_mut())
}

/// Execute local OCR + optional LaMa inpaint directly from encoded image bytes in memory.
/// Caller MUST release the returned JSON string via `gamanga_ai_free_str`.
///
/// # Safety
/// `req_json` must be a valid NUL-terminated UTF-8 string; `img_ptr` must be valid for `img_len` bytes.
#[no_mangle]
pub unsafe extern "C" fn gamanga_ai_analyze_mem(
    req_json: *const c_char,
    img_ptr: *const u8,
    img_len: u64,
) -> *mut c_char {
    let outcome = panic::catch_unwind(AssertUnwindSafe(|| {
        if req_json.is_null() || img_ptr.is_null() || img_len == 0 {
            return serde_json::to_string(&WorkerResponse::err(
                None,
                "Null or empty input passed to gamanga_ai_analyze_mem".to_string(),
            ))
            .unwrap_or_default();
        }
        let len_usize = match usize::try_from(img_len) {
            Ok(n) if n <= isize::MAX as usize => n,
            _ => {
                return serde_json::to_string(&WorkerResponse::err(
                    None,
                    "Image length exceeds platform limit".to_string(),
                ))
                .unwrap_or_default();
            }
        };
        let req_str = match unsafe { CStr::from_ptr(req_json) }.to_str() {
            Ok(s) => s.to_string(),
            Err(e) => {
                return serde_json::to_string(&WorkerResponse::err(
                    None,
                    format!("Invalid UTF-8 in analyze_mem request: {}", e),
                ))
                .unwrap_or_default();
            }
        };
        let img_slice = unsafe { std::slice::from_raw_parts(img_ptr, len_usize) };
        handle_analyze_mem_locked(global_state(), &req_str, img_slice)
    }));

    panic::catch_unwind(AssertUnwindSafe(|| match outcome {
        Ok(resp_json) => to_c_string_ptr(&resp_json),
        Err(payload) => {
            recover_and_unload_on_panic();
            let panic_msg = payload
                .downcast_ref::<&str>()
                .map(|s| (*s).to_string())
                .or_else(|| payload.downcast_ref::<String>().cloned())
                .unwrap_or_else(|| "unknown native panic".to_string());
            let resp = serde_json::to_string(&WorkerResponse::err(
                None,
                format!("Native Rust analyze_mem panicked safely: {}", panic_msg),
            ))
            .unwrap_or_default();
            to_c_string_ptr(&resp)
        }
    }))
    .unwrap_or(std::ptr::null_mut())
}

/// Detect manga panels directly from encoded image bytes in memory and sort them in reading order.
/// Caller MUST release the returned JSON string via `gamanga_ai_free_str`.
///
/// # Safety
/// `req_json` must be a valid NUL-terminated UTF-8 string; `img_ptr` must be valid for `img_len` bytes.
#[no_mangle]
pub unsafe extern "C" fn gamanga_ai_detect_panels_mem(
    req_json: *const c_char,
    img_ptr: *const u8,
    img_len: u64,
) -> *mut c_char {
    let outcome = panic::catch_unwind(AssertUnwindSafe(|| {
        if req_json.is_null() || img_ptr.is_null() || img_len == 0 {
            return serde_json::to_string(&WorkerResponse::err(
                None,
                "Null or empty input passed to gamanga_ai_detect_panels_mem".to_string(),
            ))
            .unwrap_or_default();
        }
        let len_usize = match usize::try_from(img_len) {
            Ok(n) if n <= isize::MAX as usize => n,
            _ => {
                return serde_json::to_string(&WorkerResponse::err(
                    None,
                    "Image length exceeds platform limit".to_string(),
                ))
                .unwrap_or_default();
            }
        };
        let req_str = match unsafe { CStr::from_ptr(req_json) }.to_str() {
            Ok(s) => s.to_string(),
            Err(e) => {
                return serde_json::to_string(&WorkerResponse::err(
                    None,
                    format!("Invalid UTF-8 in detect_panels_mem request: {}", e),
                ))
                .unwrap_or_default();
            }
        };
        let img_slice = unsafe { std::slice::from_raw_parts(img_ptr, len_usize) };
        handle_detect_panels_mem_locked(global_state(), &req_str, img_slice)
    }));

    panic::catch_unwind(AssertUnwindSafe(|| match outcome {
        Ok(resp_json) => to_c_string_ptr(&resp_json),
        Err(payload) => {
            recover_and_unload_on_panic();
            let panic_msg = payload
                .downcast_ref::<&str>()
                .map(|s| (*s).to_string())
                .or_else(|| payload.downcast_ref::<String>().cloned())
                .unwrap_or_else(|| "unknown native panic".to_string());
            let resp = serde_json::to_string(&WorkerResponse::err(
                None,
                format!("Native Rust detect_panels_mem panicked safely: {}", panic_msg),
            ))
            .unwrap_or_default();
            to_c_string_ptr(&resp)
        }
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ffi_ping_and_unload_roundtrip() {
        assert_eq!(gamanga_ai_abi_version(), 4);
        let req = CString::new(r#"{"cmd":"ping"}"#).unwrap();
        let ptr = unsafe { gamanga_ai_call(req.as_ptr()) };
        assert!(!ptr.is_null());
        let resp = unsafe { CStr::from_ptr(ptr) }.to_str().unwrap().to_string();
        unsafe { gamanga_ai_free_str(ptr) };
        assert!(resp.contains(r#""ok":true"#), "unexpected ping resp: {}", resp);

        let unload = CString::new(r#"{"cmd":"unload","target":"all"}"#).unwrap();
        let ptr2 = unsafe { gamanga_ai_call(unload.as_ptr()) };
        assert!(!ptr2.is_null());
        let resp2 = unsafe { CStr::from_ptr(ptr2) }.to_str().unwrap().to_string();
        unsafe { gamanga_ai_free_str(ptr2) };
        assert!(resp2.contains(r#""ok":true"#), "unexpected unload resp: {}", resp2);
    }

    #[test]
    fn ffi_handles_null_and_invalid_json_without_panic() {
        let ptr = unsafe { gamanga_ai_call(std::ptr::null()) };
        assert!(!ptr.is_null());
        let resp = unsafe { CStr::from_ptr(ptr) }.to_str().unwrap().to_string();
        unsafe { gamanga_ai_free_str(ptr) };
        assert!(resp.contains(r#""ok":false"#));

        let bad = CString::new("not-json").unwrap();
        let ptr2 = unsafe { gamanga_ai_call(bad.as_ptr()) };
        assert!(!ptr2.is_null());
        let resp2 = unsafe { CStr::from_ptr(ptr2) }.to_str().unwrap().to_string();
        unsafe { gamanga_ai_free_str(ptr2) };
        assert!(resp2.contains(r#""ok":false"#));
    }

    #[test]
    fn ffi_mem_apis_reject_null_empty_and_bad_inputs_safely() {
        let mut out_ptr: *mut u8 = std::ptr::dangling_mut::<u8>();
        let mut out_len: u64 = 999;
        let mut out_cap: u64 = 999;

        let p1 = unsafe {
            gamanga_ai_upscale_mem(
                std::ptr::null(),
                std::ptr::null(),
                0,
                &mut out_ptr,
                &mut out_len,
                &mut out_cap,
            )
        };
        assert!(!p1.is_null());
        assert!(out_ptr.is_null());
        assert_eq!(out_len, 0);
        assert_eq!(out_cap, 0);
        let r1 = unsafe { CStr::from_ptr(p1) }.to_str().unwrap().to_string();
        unsafe { gamanga_ai_free_str(p1) };
        assert!(r1.contains(r#""ok":false"#));

        let req = CString::new(r#"{"model_path":"missing.onnx"}"#).unwrap();
        let garbage = [1u8, 2, 3, 4];
        let p2 = unsafe {
            gamanga_ai_upscale_mem(
                req.as_ptr(),
                garbage.as_ptr(),
                garbage.len() as u64,
                &mut out_ptr,
                &mut out_len,
                &mut out_cap,
            )
        };
        assert!(!p2.is_null());
        assert!(out_ptr.is_null());
        let r2 = unsafe { CStr::from_ptr(p2) }.to_str().unwrap().to_string();
        unsafe { gamanga_ai_free_str(p2) };
        assert!(r2.contains(r#""ok":false"#));

        let p3 = unsafe { gamanga_ai_analyze_mem(std::ptr::null(), std::ptr::null(), 0) };
        assert!(!p3.is_null());
        let r3 = unsafe { CStr::from_ptr(p3) }.to_str().unwrap().to_string();
        unsafe { gamanga_ai_free_str(p3) };
        assert!(r3.contains(r#""ok":false"#));

        let p4 = unsafe { gamanga_ai_analyze_mem(req.as_ptr(), garbage.as_ptr(), garbage.len() as u64) };
        assert!(!p4.is_null());
        let r4 = unsafe { CStr::from_ptr(p4) }.to_str().unwrap().to_string();
        unsafe { gamanga_ai_free_str(p4) };
        assert!(r4.contains(r#""ok":false"#));

        let p5 = unsafe { gamanga_ai_detect_panels_mem(std::ptr::null(), std::ptr::null(), 0) };
        assert!(!p5.is_null());
        let r5 = unsafe { CStr::from_ptr(p5) }.to_str().unwrap().to_string();
        unsafe { gamanga_ai_free_str(p5) };
        assert!(r5.contains(r#""ok":false"#));

        let p6 = unsafe {
            gamanga_ai_detect_panels_mem(req.as_ptr(), garbage.as_ptr(), garbage.len() as u64)
        };
        assert!(!p6.is_null());
        let r6 = unsafe { CStr::from_ptr(p6) }.to_str().unwrap().to_string();
        unsafe { gamanga_ai_free_str(p6) };
        assert!(r6.contains(r#""ok":false"#));
    }

    #[test]
    fn ffi_buf_alloc_and_free_tracks_zero_leaks() {
        let before = gamanga_ai_debug_live_buf_allocs();
        let (p, l, c) = vec_into_tracked_raw(vec![42u8; 64]);
        assert!(!p.is_null());
        assert_eq!(l, 64);
        assert!(c >= 64);
        assert_eq!(gamanga_ai_debug_live_buf_allocs(), before + 1);
        unsafe { gamanga_ai_free_buf(p, l, c) };
        assert_eq!(gamanga_ai_debug_live_buf_allocs(), before);

        // Null / zero free is a safe no-op
        unsafe { gamanga_ai_free_buf(std::ptr::null_mut(), 0, 0) };
        assert_eq!(gamanga_ai_debug_live_buf_allocs(), before);
    }

    #[test]
    fn estimate_patch_ink_color_matches_luma_threshold() {
        let dark = image::RgbImage::from_pixel(32, 32, image::Rgb([20, 20, 20]));
        assert_eq!(pipeline::estimate_patch_ink_color(&dark), pipeline::LIGHT_INK_ARGB);
        let light = image::RgbImage::from_pixel(32, 32, image::Rgb([240, 240, 240]));
        assert_eq!(pipeline::estimate_patch_ink_color(&light), pipeline::DARK_INK_ARGB);
    }

    #[test]
    fn lock_worker_state_clears_poison_once_without_repeated_unloads() {
        let mutex = std::sync::Arc::new(Mutex::new(WorkerState::default()));
        let m_clone = std::sync::Arc::clone(&mutex);
        let handle = std::thread::spawn(move || {
            let _guard = m_clone.lock().unwrap();
            panic!("simulated worker panic");
        });
        assert!(handle.join().is_err());
        assert!(mutex.is_poisoned(), "mutex must be poisoned immediately after panic");

        {
            let _recovered = worker::lock_worker_state(&mutex);
        }
        assert!(
            !mutex.is_poisoned(),
            "poison flag must be cleared after first recovery so subsequent calls do not re-unload"
        );
        assert!(mutex.lock().is_ok());
    }
}
