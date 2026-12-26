mod crypto;
mod html;
mod image_ops;
mod net;
mod runtime;

use image_ops::{rearrange_rgba, RearrangeResponse, MAX_RGBA_BYTES};
use net::{
    cancel_request, download_to_file, execute_http, NativeDownloadRequest, NativeDownloadResponse,
    NativeHttpRequest, NativeHttpResponseMeta,
};
use runtime::{LoadScriptResponse, PluginConfig, PluginHandle, StepResponse};
use serde::Serialize;
use std::collections::HashMap;
use std::ffi::{CStr, CString};
use std::os::raw::c_char;
use std::panic::{self, AssertUnwindSafe};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};

/// C-ABI v2: v1 QuickJS-NG sandboxed plugin runtime + v2 unified wreq/BoringSSL HTTP core, atomic SSRF DNS, native plugin HTTP concurrency, and Range download-to-file.
const PLUGIN_CORE_ABI_VERSION: u32 = 2;
const MAX_JSON_ARG_BYTES: usize = 8 * 1024 * 1024;
const MAX_HTTP_REQ_BODY_BYTES: usize = 64 * 1024 * 1024;

unsafe fn read_bounded_cstr(ptr: *const c_char, name: &str, max_len: usize) -> Result<String, String> {
    if ptr.is_null() {
        return Err(format!("Null {}", name));
    }
    let bytes = ptr as *const u8;
    let mut len = 0usize;
    // CONSTRAINT: Scan byte-by-byte up to the NUL terminator instead of forming a max_len slice,
    // preventing out-of-bounds reads when a short C string sits near the end of a memory page.
    while len < max_len {
        if unsafe { *bytes.add(len) } == 0 {
            let slice = unsafe { std::slice::from_raw_parts(bytes, len) };
            return std::str::from_utf8(slice)
                .map(str::to_owned)
                .map_err(|e| format!("Invalid UTF-8 {}: {}", name, e));
        }
        len += 1;
    }
    Err(format!("{} exceeds length limit or missing NUL", name))
}
static LIVE_BUF_ALLOCS: AtomicU64 = AtomicU64::new(0);
static LIVE_STR_ALLOCS: AtomicU64 = AtomicU64::new(0);
static NEXT_INSTANCE_ID: AtomicU64 = AtomicU64::new(1);

fn registry() -> &'static Mutex<HashMap<u64, Arc<PluginHandle>>> {
    static REG: OnceLock<Mutex<HashMap<u64, Arc<PluginHandle>>>> = OnceLock::new();
    REG.get_or_init(|| Mutex::new(HashMap::new()))
}

fn lock_registry() -> std::sync::MutexGuard<'static, HashMap<u64, Arc<PluginHandle>>> {
    registry().lock().unwrap_or_else(|e| e.into_inner())
}

fn to_c_string_ptr(s: impl Into<String>) -> *mut c_char {
    let owned = s.into();
    let sanitized = if owned.as_bytes().contains(&0) {
        owned.replace('\0', " ")
    } else {
        owned
    };
    match CString::new(sanitized) {
        Ok(cs) => {
            LIVE_STR_ALLOCS.fetch_add(1, Ordering::AcqRel);
            cs.into_raw()
        }
        Err(_) => std::ptr::null_mut(),
    }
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

fn to_json_c_string_ptr<T: Serialize>(value: &T) -> *mut c_char {
    to_c_string_ptr(serde_json::to_string(value).unwrap_or_default())
}

unsafe fn read_required_cstr(ptr: *const c_char, name: &str) -> Result<String, String> {
    if ptr.is_null() {
        return Err(format!("Null {}", name));
    }
    unsafe { CStr::from_ptr(ptr) }
        .to_str()
        .map(str::to_owned)
        .map_err(|e| format!("Invalid UTF-8 {}: {}", name, e))
}

unsafe fn read_optional_cstr(
    ptr: *const c_char,
    name: &str,
    default: &str,
) -> Result<String, String> {
    if ptr.is_null() {
        return Ok(default.to_string());
    }
    unsafe { CStr::from_ptr(ptr) }
        .to_str()
        .map(str::to_owned)
        .map_err(|e| format!("Invalid UTF-8 {}: {}", name, e))
}

fn lookup_handle(instance_id: u64) -> Result<Arc<PluginHandle>, String> {
    lock_registry()
        .get(&instance_id)
        .cloned()
        .ok_or_else(|| format!("Unknown instance_id {}", instance_id))
}

#[derive(Serialize)]
struct CreateResponse {
    ok: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    instance_id: Option<u64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    error: Option<String>,
}

/// Returns the C-ABI version of `gamanga_plugin_core.dll`.
#[no_mangle]
pub extern "C" fn gamanga_plugin_abi_version() -> u32 {
    PLUGIN_CORE_ABI_VERSION
}

/// Executes an HTTP request through the shared wreq/BoringSSL runtime with optional atomic SSRF DNS binding.
/// Caller MUST free the returned JSON string via `gamanga_plugin_free_str` and any non-null buffer via `gamanga_plugin_free_buf`.
///
/// # Safety
/// `req_json` must be a valid NUL-terminated UTF-8 C string. `body_ptr` may be null when `body_len == 0`.
/// `out_ptr`, `out_len`, and `out_cap` must be valid non-null writable pointers.
#[no_mangle]
pub unsafe extern "C" fn gamanga_plugin_http_request(
    req_json: *const c_char,
    body_ptr: *const u8,
    body_len: u64,
    out_ptr: *mut *mut u8,
    out_len: *mut u64,
    out_cap: *mut u64,
) -> *mut c_char {
    let outcome = panic::catch_unwind(AssertUnwindSafe(|| {
        unsafe { write_zero_out_params(out_ptr, out_len, out_cap) };
        if out_ptr.is_null() || out_len.is_null() || out_cap.is_null() {
            return to_json_c_string_ptr(&NativeHttpResponseMeta::err("io", "Null out pointer"));
        }
        let raw_json = match unsafe { read_bounded_cstr(req_json, "req_json", MAX_JSON_ARG_BYTES) } {
            Ok(s) => s,
            Err(e) => return to_json_c_string_ptr(&NativeHttpResponseMeta::err("io", e)),
        };
        let req: NativeHttpRequest = match serde_json::from_str(&raw_json) {
            Ok(r) => r,
            Err(e) => {
                return to_json_c_string_ptr(&NativeHttpResponseMeta::err(
                    "io",
                    format!("Invalid req_json: {}", e),
                ));
            }
        };
        if body_len > MAX_HTTP_REQ_BODY_BYTES as u64 {
            return to_json_c_string_ptr(&NativeHttpResponseMeta::err(
                "limit_exceeded",
                "Request body exceeds safety limit",
            ));
        }
        let body_slice = if body_len > 0 {
            if body_ptr.is_null() {
                return to_json_c_string_ptr(&NativeHttpResponseMeta::err("io", "Null body_ptr with non-zero length"));
            }
            Some(unsafe { std::slice::from_raw_parts(body_ptr, body_len as usize) })
        } else {
            None
        };
        let (meta, maybe_bytes) = execute_http(&req, body_slice);
        let resp_cstr = to_json_c_string_ptr(&meta);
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

/// Streams an HTTP download directly to disk with optional Range resume and atomic rename.
/// Caller MUST free the returned JSON string via `gamanga_plugin_free_str`.
///
/// # Safety
/// `req_json` must be a valid NUL-terminated UTF-8 C string.
#[no_mangle]
pub unsafe extern "C" fn gamanga_plugin_http_download_to_file(req_json: *const c_char) -> *mut c_char {
    let outcome = panic::catch_unwind(AssertUnwindSafe(|| {
        let raw_json = match unsafe { read_bounded_cstr(req_json, "req_json", MAX_JSON_ARG_BYTES) } {
            Ok(s) => s,
            Err(e) => {
                return to_json_c_string_ptr(&NativeDownloadResponse {
                    ok: false,
                    status: None,
                    headers: HashMap::new(),
                    bytes_written: 0,
                    resumed_from: 0,
                    error_kind: Some("io".to_string()),
                    error: Some(e),
                });
            }
        };
        let req: NativeDownloadRequest = match serde_json::from_str(&raw_json) {
            Ok(r) => r,
            Err(e) => {
                return to_json_c_string_ptr(&NativeDownloadResponse {
                    ok: false,
                    status: None,
                    headers: HashMap::new(),
                    bytes_written: 0,
                    resumed_from: 0,
                    error_kind: Some("io".to_string()),
                    error: Some(format!("Invalid req_json: {}", e)),
                });
            }
        };
        let resp = download_to_file(&req);
        to_json_c_string_ptr(&resp)
    }));
    outcome.unwrap_or(std::ptr::null_mut())
}

/// Cancels an in-flight native HTTP request or download identified by `request_id`.
#[no_mangle]
pub extern "C" fn gamanga_plugin_http_cancel(request_id: u64) -> i32 {
    let outcome = panic::catch_unwind(AssertUnwindSafe(|| if cancel_request(request_id) { 1 } else { 0 }));
    outcome.unwrap_or(0)
}

/// Diagnostic counter of currently live native byte buffers allocated by this DLL.
#[no_mangle]
pub extern "C" fn gamanga_plugin_debug_live_buf_allocs() -> u64 {
    LIVE_BUF_ALLOCS.load(Ordering::Acquire)
}

/// Diagnostic counter of currently live native C strings allocated by this DLL.
#[no_mangle]
pub extern "C" fn gamanga_plugin_debug_live_str_allocs() -> u64 {
    LIVE_STR_ALLOCS.load(Ordering::Acquire)
}

/// Creates a new isolated QuickJS-NG plugin runtime instance.
///
/// # Safety
/// `config_json` may be null or a valid NUL-terminated UTF-8 C string.
#[no_mangle]
pub unsafe extern "C" fn gamanga_plugin_create(config_json: *const c_char) -> *mut c_char {
    let outcome = panic::catch_unwind(AssertUnwindSafe(|| {
        let raw = match unsafe { read_optional_cstr(config_json, "config_json", "") } {
            Ok(s) => s,
            Err(e) => {
                return to_json_c_string_ptr(&CreateResponse {
                    ok: false,
                    instance_id: None,
                    error: Some(e),
                });
            }
        };
        let cfg: PluginConfig = if raw.trim().is_empty() {
            PluginConfig::default()
        } else {
            match serde_json::from_str(&raw) {
                Ok(c) => c,
                Err(e) => {
                    return to_json_c_string_ptr(&CreateResponse {
                        ok: false,
                        instance_id: None,
                        error: Some(format!("Invalid config_json: {}", e)),
                    });
                }
            }
        };

        match PluginHandle::spawn(cfg) {
            Ok(handle) => {
                let id = NEXT_INSTANCE_ID.fetch_add(1, Ordering::Relaxed);
                lock_registry().insert(id, Arc::new(handle));
                to_json_c_string_ptr(&CreateResponse {
                    ok: true,
                    instance_id: Some(id),
                    error: None,
                })
            }
            Err(e) => to_json_c_string_ptr(&CreateResponse {
                ok: false,
                instance_id: None,
                error: Some(e),
            }),
        }
    }));
    outcome.unwrap_or(std::ptr::null_mut())
}

/// Evaluates a plugin JS script inside an existing instance and extracts its manifest JSON.
///
/// # Safety
/// `script_utf8` and `filename_utf8` must be valid NUL-terminated UTF-8 C strings (or null).
#[no_mangle]
pub unsafe extern "C" fn gamanga_plugin_load_script(
    instance_id: u64,
    script_utf8: *const c_char,
    filename_utf8: *const c_char,
) -> *mut c_char {
    let outcome = panic::catch_unwind(AssertUnwindSafe(|| {
        let script = match unsafe { read_required_cstr(script_utf8, "script_utf8") } {
            Ok(s) => s,
            Err(e) => return to_c_string_ptr(LoadScriptResponse::err(e).into_json_string()),
        };
        let filename = unsafe { read_optional_cstr(filename_utf8, "filename_utf8", "plugin.js") }
            .unwrap_or_else(|_| "plugin.js".to_string());
        let handle = match lookup_handle(instance_id) {
            Ok(h) => h,
            Err(e) => return to_c_string_ptr(LoadScriptResponse::err(e).into_json_string()),
        };
        let resp = handle.load_script(script, filename);
        to_c_string_ptr(resp.into_json_string())
    }));
    outcome.unwrap_or(std::ptr::null_mut())
}

/// Starts invoking a plugin method and advances until completion or first pending Host Effect.
///
/// # Safety
/// `method` and `args_json` must be valid NUL-terminated UTF-8 C strings (or null for `args_json`).
#[no_mangle]
pub unsafe extern "C" fn gamanga_plugin_call_start(
    instance_id: u64,
    method: *const c_char,
    args_json: *const c_char,
    timeout_ms: u64,
) -> *mut c_char {
    let outcome = panic::catch_unwind(AssertUnwindSafe(|| {
        let method_str = match unsafe { read_required_cstr(method, "method") } {
            Ok(s) => s,
            Err(e) => return to_c_string_ptr(StepResponse::err(e).into_json_string()),
        };
        let args_str = match unsafe { read_optional_cstr(args_json, "args_json", "{}") } {
            Ok(s) => s,
            Err(e) => return to_c_string_ptr(StepResponse::err(e).into_json_string()),
        };
        let handle = match lookup_handle(instance_id) {
            Ok(h) => h,
            Err(e) => return to_c_string_ptr(StepResponse::err(e).into_json_string()),
        };
        let resp = handle.call_start(method_str, args_str, timeout_ms);
        to_c_string_ptr(resp.into_json_string())
    }));
    outcome.unwrap_or(std::ptr::null_mut())
}

/// Feeds a completed Host Effect result back into the plugin instance and advances the step machine.
///
/// # Safety
/// `payload_json` may be null or a valid NUL-terminated UTF-8 C string.
#[no_mangle]
pub unsafe extern "C" fn gamanga_plugin_call_resume(
    instance_id: u64,
    call_id: u64,
    effect_id: u64,
    ok: i32,
    payload_json: *const c_char,
    timeout_ms: u64,
) -> *mut c_char {
    let outcome = panic::catch_unwind(AssertUnwindSafe(|| {
        let payload_str = match unsafe { read_optional_cstr(payload_json, "payload_json", "null") } {
            Ok(s) => s,
            Err(e) => return to_c_string_ptr(StepResponse::err(e).into_json_string()),
        };
        let handle = match lookup_handle(instance_id) {
            Ok(h) => h,
            Err(e) => return to_c_string_ptr(StepResponse::err(e).into_json_string()),
        };
        let resp = handle.call_resume(call_id, effect_id, ok != 0, payload_str, timeout_ms);
        to_c_string_ptr(resp.into_json_string())
    }));
    outcome.unwrap_or(std::ptr::null_mut())
}

/// Signals immediate bytecode interruption on an active plugin instance.
#[no_mangle]
pub extern "C" fn gamanga_plugin_cancel(instance_id: u64) -> i32 {
    let outcome = panic::catch_unwind(AssertUnwindSafe(|| {
        if let Some(h) = lock_registry().get(&instance_id).cloned() {
            h.cancel();
            0
        } else {
            -1
        }
    }));
    outcome.unwrap_or(-2)
}

/// Destroys a plugin instance and releases its QuickJS runtime and worker thread.
#[no_mangle]
pub extern "C" fn gamanga_plugin_destroy(instance_id: u64) -> i32 {
    let outcome = panic::catch_unwind(AssertUnwindSafe(|| {
        let removed = lock_registry().remove(&instance_id);
        match removed {
            Some(arc_handle) => {
                // CONSTRAINT: 即使仍有并发 Arc 引用（如图片回调），也必须无条件置 shutdown_flag。
                arc_handle.mark_shutdown();
                if let Ok(owned) = Arc::try_unwrap(arc_handle) {
                    owned.shutdown();
                }
                0
            }
            None => -1,
        }
    }));
    outcome.unwrap_or(-2)
}

/// Invokes a registered image `onResponse` callback with raw input bytes, bypassing Base64/JSON round-trips.
///
/// # Safety
/// `callback_id` must be a valid C string; `in_ptr` must point to `in_len` readable bytes;
/// `out_ptr`, `out_len`, `out_cap` must be non-null writable pointers.
#[no_mangle]
pub unsafe extern "C" fn gamanga_plugin_invoke_image_on_response(
    instance_id: u64,
    callback_id: *const c_char,
    in_ptr: *const u8,
    in_len: u64,
    timeout_ms: u64,
    out_ptr: *mut *mut u8,
    out_len: *mut u64,
    out_cap: *mut u64,
) -> *mut c_char {
    let outcome = panic::catch_unwind(AssertUnwindSafe(|| {
        unsafe { write_zero_out_params(out_ptr, out_len, out_cap) };
        if in_ptr.is_null()
            || callback_id.is_null()
            || out_ptr.is_null()
            || out_len.is_null()
            || out_cap.is_null()
        {
            return to_c_string_ptr(
                r#"{"ok":false,"error":"Null pointer passed to invoke_image_on_response"}"#,
            );
        }
        let in_len_usize = match usize::try_from(in_len) {
            Ok(n) if n > 0 && n <= 32 * 1024 * 1024 => n,
            _ => {
                return to_c_string_ptr(
                    r#"{"ok":false,"error":"Input image exceeds safety budget"}"#,
                );
            }
        };
        let cb_str = match unsafe { read_required_cstr(callback_id, "callback_id") } {
            Ok(s) => s,
            Err(e) => return to_json_c_string_ptr(&serde_json::json!({"ok": false, "error": e})),
        };
        let handle = match lookup_handle(instance_id) {
            Ok(h) => h,
            Err(e) => return to_json_c_string_ptr(&serde_json::json!({"ok": false, "error": e})),
        };
        let src = unsafe { std::slice::from_raw_parts(in_ptr, in_len_usize) }.to_vec();
        match handle.invoke_image_on_response(cb_str, src, timeout_ms) {
            Ok(bytes) => {
                let (p, l, c) = vec_into_tracked_raw(bytes);
                unsafe {
                    *out_ptr = p;
                    *out_len = l;
                    *out_cap = c;
                }
                to_c_string_ptr(r#"{"ok":true}"#)
            }
            Err(e) => to_json_c_string_ptr(&serde_json::json!({"ok": false, "error": e})),
        }
    }));
    outcome.unwrap_or(std::ptr::null_mut())
}

/// Rearranges RGBA8888 image pixel blocks according to a validated JSON blit recipe.
///
/// # Safety
/// `in_ptr` must point to `in_len` readable bytes; `ops_json` must be a valid C string;
/// `out_ptr`, `out_len`, `out_cap` must be non-null writable pointers.
#[no_mangle]
pub unsafe extern "C" fn gamanga_plugin_rearrange_rgba(
    in_ptr: *const u8,
    in_len: u64,
    width: u32,
    height: u32,
    ops_json: *const c_char,
    out_ptr: *mut *mut u8,
    out_len: *mut u64,
    out_cap: *mut u64,
) -> *mut c_char {
    let outcome = panic::catch_unwind(AssertUnwindSafe(|| {
        // CONSTRAINT: Always zero out-parameters before any fallible step.
        unsafe { write_zero_out_params(out_ptr, out_len, out_cap) };

        if in_ptr.is_null()
            || ops_json.is_null()
            || out_ptr.is_null()
            || out_len.is_null()
            || out_cap.is_null()
        {
            return to_json_c_string_ptr(&RearrangeResponse::err(
                "Null pointer passed to rearrange_rgba".to_string(),
            ));
        }
        let in_len_usize = match usize::try_from(in_len) {
            Ok(n) if n <= MAX_RGBA_BYTES => n,
            _ => {
                return to_json_c_string_ptr(&RearrangeResponse::err(
                    "Input RGBA exceeds safety budget".to_string(),
                ));
            }
        };
        let ops_str = match unsafe { read_required_cstr(ops_json, "ops_json") } {
            Ok(s) => s,
            Err(e) => return to_json_c_string_ptr(&RearrangeResponse::err(e)),
        };
        let src = unsafe { std::slice::from_raw_parts(in_ptr, in_len_usize) };
        let (resp, maybe_bytes) = rearrange_rgba(src, width, height, &ops_str);
        let resp_cstr = to_json_c_string_ptr(&resp);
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

/// Frees a C string previously returned by this DLL.
///
/// # Safety
/// `ptr` must be null or a pointer returned by a `gamanga_plugin_*` function.
#[no_mangle]
pub unsafe extern "C" fn gamanga_plugin_free_str(ptr: *mut c_char) {
    if ptr.is_null() {
        return;
    }
    let _ = panic::catch_unwind(AssertUnwindSafe(|| {
        unsafe { drop(CString::from_raw(ptr)) };
        LIVE_STR_ALLOCS.fetch_sub(1, Ordering::AcqRel);
    }));
}

/// Frees a byte buffer previously returned via out-parameters by this DLL.
///
/// # Safety
/// `(ptr, len, cap)` must match the values written by `gamanga_plugin_rearrange_rgba`.
#[no_mangle]
pub unsafe extern "C" fn gamanga_plugin_free_buf(ptr: *mut u8, len: u64, cap: u64) {
    if ptr.is_null() || cap == 0 {
        return;
    }
    let _ = panic::catch_unwind(AssertUnwindSafe(|| {
        if let (Ok(len_usize), Ok(cap_usize)) = (usize::try_from(len), usize::try_from(cap)) {
            if len_usize <= cap_usize {
                unsafe { drop(Vec::from_raw_parts(ptr, len_usize, cap_usize)) };
                LIVE_BUF_ALLOCS.fetch_sub(1, Ordering::AcqRel);
            }
        }
    }));
}

#[cfg(test)]
mod tests {
    use super::*;

    fn take_json(ptr: *mut c_char) -> serde_json::Value {
        assert!(!ptr.is_null(), "returned C string pointer was null");
        let text = unsafe { CStr::from_ptr(ptr) }.to_str().unwrap().to_string();
        unsafe { gamanga_plugin_free_str(ptr) };
        serde_json::from_str(&text).expect("valid JSON response")
    }

    #[test]
    fn abi_version_and_alloc_counters_clean() {
        assert_eq!(gamanga_plugin_abi_version(), 2);
        let before_str = gamanga_plugin_debug_live_str_allocs();
        let before_buf = gamanga_plugin_debug_live_buf_allocs();
        let created = take_json(unsafe { gamanga_plugin_create(std::ptr::null()) });
        assert_eq!(created["ok"], true);
        let id = created["instance_id"].as_u64().unwrap();
        assert_eq!(gamanga_plugin_destroy(id), 0);
        assert_eq!(gamanga_plugin_debug_live_str_allocs(), before_str);
        assert_eq!(gamanga_plugin_debug_live_buf_allocs(), before_buf);
    }

    #[test]
    fn venera_script_http_effect_html_and_crypto_roundtrip() {
        let created = take_json(unsafe { gamanga_plugin_create(std::ptr::null()) });
        let id = created["instance_id"].as_u64().unwrap();

        let script = CString::new(
            r#"
class DemoSource extends ComicSource {
  name = "Demo"
  key = "demo_test"
  version = "1.2.3"
  minAppVersion = "1.0.0"
  url = "https://example.invalid/demo.js"
  search = {
    load: async (keyword, options, page) => {
      const resp = await Network.get("https://example.invalid/search?q=" + keyword + "&p=" + page, { "X-Test": "1" });
      const doc = new HtmlDocument(resp.body);
      const titles = doc.querySelectorAll(".card a.title").map(el => ({
        title: el.text.trim(),
        href: el.attr("href")
      }));
      doc.dispose();
      const key = Convert.encodeUtf8("0123456789abcdef");
      const iv = Convert.encodeUtf8("abcdef0123456789");
      const enc = Convert.encryptAesCbc(Convert.encodeUtf8("hello-v2"), key, iv);
      const dec = Convert.decodeUtf8(Convert.decryptAesCbc(enc, key, iv));
      const sig = Convert.hmacString("secret", keyword, "sha256");
      return { comics: titles, decrypted: dec, sig: sig, md5: Convert.hexEncode(Convert.md5("abc")) };
    }
  }
}
"#,
        )
        .unwrap();
        let fname = CString::new("demo.js").unwrap();
        let loaded = take_json(unsafe {
            gamanga_plugin_load_script(id, script.as_ptr(), fname.as_ptr())
        });
        assert_eq!(loaded["ok"], true, "load failed: {}", loaded);
        assert_eq!(loaded["manifest"]["key"], "demo_test");
        assert_eq!(loaded["manifest"]["hasSearch"], true);

        let method = CString::new("search").unwrap();
        let args = CString::new(r#"{"keyword":"manga","page":2}"#).unwrap();
        let step1 = take_json(unsafe {
            gamanga_plugin_call_start(id, method.as_ptr(), args.as_ptr(), 5_000)
        });
        assert_eq!(step1["ok"], true);
        assert_eq!(step1["status"], "effect");
        assert_eq!(step1["effect_kind"], "http");
        assert_eq!(
            step1["effect_payload"]["url"],
            "https://example.invalid/search?q=manga&p=2"
        );

        let call_id = step1["call_id"].as_u64().unwrap();
        let effect_id = step1["effect_id"].as_u64().unwrap();
        let html_resp = CString::new(
            r#"{"status":200,"body":"<html><body><div class='card'><a class='title' href='/m/1'> Book One </a></div><div class='card'><a class='title' href='/m/2'>Book Two</a></div></body></html>"}"#,
        )
        .unwrap();
        let step2 = take_json(unsafe {
            gamanga_plugin_call_resume(id, call_id, effect_id, 1, html_resp.as_ptr(), 5_000)
        });
        assert_eq!(step2["ok"], true, "step2 failed: {}", step2);
        assert_eq!(step2["status"], "done");
        assert_eq!(step2["result"]["comics"][0]["title"], "Book One");
        assert_eq!(step2["result"]["comics"][1]["href"], "/m/2");
        assert_eq!(step2["result"]["decrypted"], "hello-v2");
        assert_eq!(step2["result"]["md5"], "900150983cd24fb0d6963f7d28e17f72");
        assert!(step2["result"]["sig"].as_str().unwrap().len() == 64);

        assert_eq!(gamanga_plugin_destroy(id), 0);
    }

    #[test]
    fn infinite_loop_aborts_on_timeout() {
        let created = take_json(unsafe { gamanga_plugin_create(std::ptr::null()) });
        let id = created["instance_id"].as_u64().unwrap();
        let script = CString::new(
            r#"
class HangSource extends ComicSource {
  key = "hang_test"
  name = "Hang"
  search = { load: () => { while (true) {} } }
}
"#,
        )
        .unwrap();
        let loaded = take_json(unsafe {
            gamanga_plugin_load_script(id, script.as_ptr(), std::ptr::null())
        });
        assert_eq!(loaded["ok"], true);

        let method = CString::new("search").unwrap();
        let args = CString::new("{}").unwrap();
        let resp = take_json(unsafe {
            gamanga_plugin_call_start(id, method.as_ptr(), args.as_ptr(), 120)
        });
        assert_eq!(resp["ok"], false);
        assert_eq!(resp["status"], "error");
        assert_eq!(gamanga_plugin_destroy(id), 0);
    }

    #[test]
    fn rearrange_rgba_swaps_halves_and_frees_cleanly() {
        let before_buf = gamanga_plugin_debug_live_buf_allocs();
        // 2x2 RGBA image: top row red, bottom row blue
        let src: Vec<u8> = vec![
            255, 0, 0, 255, 255, 0, 0, 255, // row 0
            0, 0, 255, 255, 0, 0, 255, 255, // row 1
        ];
        let ops = CString::new(
            r#"{"ops":[{"sx":0,"sy":0,"sw":2,"sh":1,"dx":0,"dy":1},{"sx":0,"sy":1,"sw":2,"sh":1,"dx":0,"dy":0}]}"#,
        )
        .unwrap();
        let mut out_ptr: *mut u8 = std::ptr::null_mut();
        let mut out_len: u64 = 0;
        let mut out_cap: u64 = 0;
        let resp = take_json(unsafe {
            gamanga_plugin_rearrange_rgba(
                src.as_ptr(),
                src.len() as u64,
                2,
                2,
                ops.as_ptr(),
                &mut out_ptr,
                &mut out_len,
                &mut out_cap,
            )
        });
        assert_eq!(resp["ok"], true);
        assert_eq!(out_len, 16);
        let out_slice = unsafe { std::slice::from_raw_parts(out_ptr, out_len as usize) };
        assert_eq!(&out_slice[0..4], &[0, 0, 255, 255]);
        assert_eq!(&out_slice[8..12], &[255, 0, 0, 255]);
        unsafe { gamanga_plugin_free_buf(out_ptr, out_len, out_cap) };
        assert_eq!(gamanga_plugin_debug_live_buf_allocs(), before_buf);
    }

    #[test]
    fn venera_compat_raw_hash_aes256_fetch_bytes_html_nodes_and_globals() {
        let created = take_json(unsafe { gamanga_plugin_create(std::ptr::null()) });
        let id = created["instance_id"].as_u64().unwrap();
        let script = CString::new(
            r#"
class CompatSource extends ComicSource {
  key = "compat_test"
  name = "Compat"
  search = {
    load: async (keyword, options, page) => {
      const digest = Convert.md5("1700000000secret");
      const hex = Convert.hexEncode(digest);
      const aesKey = Convert.encodeUtf8(hex);
      const enc = Convert.encryptAesEcb(Convert.encodeUtf8("payload"), aesKey);
      const dec = Convert.decodeUtf8(Convert.decryptAesEcb(enc, aesKey));

      const bin = await Network.fetchBytes("GET", "https://example.invalid/index.nozomi", {});
      const dv = new DataView(bin.body);
      const firstU32 = dv.getUint32(0, false);

      const doc = new HtmlDocument('<div id="box" class="alpha beta">hello<span>world</span></div>');
      const box = doc.getElementById("box");
      const nodeTypes = box.nodes.map(n => n.type);
      const childEl = box.nodes[1].toElement();
      const childTag = childEl ? childEl.localName : "";
      const clsCount = box.classNames.length;
      const inner = box.innerHtml;
      doc.dispose();

      const u = new URL("/a/b?x=1", "https://example.invalid/root/page");
      const b64Roundtrip = atob(btoa("hello-bin"));
      const computed = await compute((a, b) => a + b, 19, 23);

      return {
        digestIsAb: digest instanceof ArrayBuffer,
        digestLen: digest.byteLength,
        aesKeyLen: aesKey.byteLength,
        dec,
        binStatus: bin.status,
        firstU32,
        nodeTypes,
        childTag,
        clsCount,
        inner,
        urlHref: u.href,
        b64Roundtrip,
        computed
      };
    }
  }
}
"#,
        )
        .unwrap();
        let fname = CString::new("compat.js").unwrap();
        let loaded = take_json(unsafe {
            gamanga_plugin_load_script(id, script.as_ptr(), fname.as_ptr())
        });
        assert_eq!(loaded["ok"], true, "load failed: {}", loaded);

        let method = CString::new("search").unwrap();
        let args = CString::new(r#"{"keyword":"k","page":1}"#).unwrap();
        let step1 = take_json(unsafe {
            gamanga_plugin_call_start(id, method.as_ptr(), args.as_ptr(), 5_000)
        });
        assert_eq!(step1["ok"], true, "step1 failed: {}", step1);
        assert_eq!(step1["status"], "effect");
        assert_eq!(step1["effect_kind"], "http");
        assert_eq!(step1["effect_payload"]["responseType"], "bytes");

        let call_id = step1["call_id"].as_u64().unwrap();
        let effect_id = step1["effect_id"].as_u64().unwrap();
        let bin_resp = CString::new(r#"{"status":200,"headers":{},"bodyBase64":"AAABAg=="}"#).unwrap();
        let step2 = take_json(unsafe {
            gamanga_plugin_call_resume(id, call_id, effect_id, 1, bin_resp.as_ptr(), 5_000)
        });
        assert_eq!(step2["ok"], true, "step2 failed: {}", step2);
        assert_eq!(step2["status"], "done");
        let res = &step2["result"];
        assert_eq!(res["digestIsAb"], true);
        assert_eq!(res["digestLen"], 16);
        assert_eq!(res["aesKeyLen"], 32);
        assert_eq!(res["dec"], "payload");
        assert_eq!(res["binStatus"], 200);
        assert_eq!(res["firstU32"], 258);
        assert_eq!(res["nodeTypes"], serde_json::json!(["text", "element"]));
        assert_eq!(res["childTag"], "span");
        assert_eq!(res["clsCount"], 2);
        assert_eq!(res["inner"], "hello<span>world</span>");
        assert_eq!(res["urlHref"], "https://example.invalid/a/b?x=1");
        assert_eq!(res["b64Roundtrip"], "hello-bin");
        assert_eq!(res["computed"], 42);

        assert_eq!(gamanga_plugin_destroy(id), 0);
    }

    #[test]
    fn audit_regressions_regex_probe_globals_cancel_timer_html_attr_kv_and_binary_on_response() {
        let created = take_json(unsafe { gamanga_plugin_create(std::ptr::null()) });
        let id = created["instance_id"].as_u64().unwrap();
        let script = CString::new(
            r#"
function globalHelper(x) { return x * 3; }
const regexWithQuotes = /['"]class Fake extends ComicSource['"]/g;
class AuditSource extends ComicSource {
  key = "audit_reg"
  name = "AuditReg"
  constructor() {
    super();
    this.saveData(" initKey ", "initVal");
  }
  search = {
    load: async () => {
      const tid = setTimeout(() => {}, 5000);
      clearTimeout(tid);
      const doc = new HtmlDocument('<a HREF="https://example.invalid/x" data-Src="ok">hi</a>');
      const a = doc.querySelector("a");
      const hrefUpper = a.attr("HREF");
      const dataMixed = a.attr("data-Src");
      const attrs = a.attributes;
      doc.dispose();
      const key16 = Convert.encodeUtf8("0123456789abcdef");
      const raw16 = Convert.encodeUtf8("abcdefghijklmnop");
      const encNoPad = Convert.encryptAesEcb(raw16, key16, "NoPadding");
      const decNoPad = Convert.decodeUtf8(Convert.decryptAesEcb(encNoPad, key16, "NoPadding"));
      return {
        helperVal: await compute("globalHelper", 7),
        hrefUpper,
        dataMixed,
        attrHref: attrs.href,
        decNoPad,
        initVal: this.loadData("initKey"),
        regexOk: regexWithQuotes.test("'class Fake extends ComicSource'"),
      };
    }
  }
  comic = {
    onImageLoad: async () => ({
      url: "https://example.invalid/p.jpg",
      onResponse: (buf) => {
        const u8 = new Uint8Array(buf);
        const out = new Uint8Array(u8.length);
        for (let i = 0; i < u8.length; i++) out[i] = u8[i] ^ 0x5A;
        return out.buffer;
      }
    })
  }
}
"#,
        )
        .unwrap();
        let fname = CString::new("audit.js").unwrap();
        let loaded = take_json(unsafe {
            gamanga_plugin_load_script(id, script.as_ptr(), fname.as_ptr())
        });
        assert_eq!(loaded["ok"], true, "load failed: {}", loaded);
        assert_eq!(loaded["manifest"]["key"], "audit_reg");

        let method = CString::new("search").unwrap();
        let args = CString::new(r#"{"keyword":"k","page":1,"__kv":{"data:other":"1"}}"#).unwrap();
        let step = take_json(unsafe {
            gamanga_plugin_call_start(id, method.as_ptr(), args.as_ptr(), 5_000)
        });
        assert_eq!(step["ok"], true, "search failed: {}", step);
        assert_eq!(step["status"], "done", "clearTimeout should cancel sleep effect: {}", step);
        let res = &step["result"];
        assert_eq!(res["helperVal"], 21);
        assert_eq!(res["hrefUpper"], "https://example.invalid/x");
        assert_eq!(res["dataMixed"], "ok");
        assert_eq!(res["attrHref"], "https://example.invalid/x");
        assert_eq!(res["decNoPad"], "abcdefghijklmnop");
        assert_eq!(res["initVal"], "initVal");
        assert_eq!(res["regexOk"], true);
        let kv_ops = step["kvOps"].as_array().unwrap();
        assert!(kv_ops.iter().any(|op| op["key"] == "data:initKey" && op["value"] == "initVal"));

        // Verify binary onResponse C-ABI round-trip and buffer free tracking.
        let img_method = CString::new("onImageLoad").unwrap();
        let img_args = CString::new(r#"{"url":"https://example.invalid/p.jpg","comicId":"1","epId":"1"}"#).unwrap();
        let img_step = take_json(unsafe {
            gamanga_plugin_call_start(id, img_method.as_ptr(), img_args.as_ptr(), 5_000)
        });
        assert_eq!(img_step["ok"], true);
        let cb_id = CString::new(img_step["result"]["onResponseId"].as_str().unwrap()).unwrap();
        let input = [1u8, 2, 3, 4];
        let before_buf = gamanga_plugin_debug_live_buf_allocs();
        let mut out_ptr: *mut u8 = std::ptr::null_mut();
        let mut out_len: u64 = 0;
        let mut out_cap: u64 = 0;
        let bin_resp = take_json(unsafe {
            gamanga_plugin_invoke_image_on_response(
                id,
                cb_id.as_ptr(),
                input.as_ptr(),
                input.len() as u64,
                5_000,
                &mut out_ptr,
                &mut out_len,
                &mut out_cap,
            )
        });
        assert_eq!(bin_resp["ok"], true, "bin onResponse failed: {}", bin_resp);
        assert_eq!(out_len, 4);
        let out_slice = unsafe { std::slice::from_raw_parts(out_ptr, out_len as usize) };
        assert_eq!(out_slice, &[1 ^ 0x5A, 2 ^ 0x5A, 3 ^ 0x5A, 4 ^ 0x5A]);
        unsafe { gamanga_plugin_free_buf(out_ptr, out_len, out_cap) };
        assert_eq!(gamanga_plugin_debug_live_buf_allocs(), before_buf);

        assert_eq!(gamanga_plugin_destroy(id), 0);
    }

    #[test]
    fn abandoned_inflight_map_call_recovers_on_next_call() {
        let created = take_json(unsafe { gamanga_plugin_create(std::ptr::null()) });
        let id = created["instance_id"].as_u64().unwrap();
        let script = CString::new(
            r#"
            const inflight = new Map();
            class HitomiLikeSource extends ComicSource {
                name = "HitomiLike";
                key = "hitomi_like";
                version = "1.0.0";
                minAppVersion = "1.0.0";
                url = "https://example.invalid/hitomi.js";
                search = {
                    load: async (kw, opts, page) => {
                        const existing = inflight.get(kw);
                        if (existing) return await existing;
                        const p = (async () => {
                            const res = await Network.get("https://example.invalid/q?k=" + kw, {});
                            return { comics: [{ id: "1", title: res.body }], maxPage: 1 };
                        })();
                        inflight.set(kw, p);
                        try {
                            return await p;
                        } finally {
                            inflight.delete(kw);
                        }
                    }
                };
            }
            "#,
        )
        .unwrap();
        let fname = CString::new("hitomi_like.js").unwrap();
        let load = take_json(unsafe {
            gamanga_plugin_load_script(id, script.as_ptr(), fname.as_ptr())
        });
        assert_eq!(load["ok"], true, "load failed: {}", load);

        let method = CString::new("search").unwrap();
        let args = CString::new(r#"{"keyword":"chinese","options":[],"page":1}"#).unwrap();

        // Call 1 queues an HTTP effect and is then cancelled/abandoned before call_resume.
        let step1 = take_json(unsafe {
            gamanga_plugin_call_start(id, method.as_ptr(), args.as_ptr(), 5_000)
        });
        assert_eq!(step1["status"], "effect", "expected effect on call 1: {}", step1);
        assert_eq!(gamanga_plugin_cancel(id), 0);

        // Call 2 for the same key must clean up Call 1's inflight Map entry and start fresh.
        let step2 = take_json(unsafe {
            gamanga_plugin_call_start(id, method.as_ptr(), args.as_ptr(), 5_000)
        });
        assert_eq!(
            step2["status"], "effect",
            "expected fresh effect on call 2 instead of unresolved promise: {}",
            step2
        );
        let call2_id = step2["call_id"].as_u64().unwrap();
        let effect2_id = step2["effect_id"].as_u64().unwrap();
        let payload = CString::new(r#"{"status":200,"headers":{},"body":"Recovered Title"}"#).unwrap();
        let done = take_json(unsafe {
            gamanga_plugin_call_resume(id, call2_id, effect2_id, 1, payload.as_ptr(), 5_000)
        });
        assert_eq!(done["ok"], true, "call 2 failed: {}", done);
        assert_eq!(done["result"]["comics"][0]["title"], "Recovered Title");

        assert_eq!(gamanga_plugin_destroy(id), 0);
    }

    #[test]
    fn native_plugin_http_runs_promise_all_and_binary_zero_base64() {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        use tokio::net::TcpListener;

        let rt = net::shared_runtime().unwrap();
        let (base, server) = rt.block_on(async {
            let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
            let addr = listener.local_addr().unwrap();
            let base = format!("http://127.0.0.1:{}", addr.port());
            let handle = tokio::spawn(async move {
                for _ in 0..8 {
                    let Ok((mut sock, _)) = listener.accept().await else {
                        break;
                    };
                    tokio::spawn(async move {
                        let mut buf = vec![0u8; 4096];
                        let Ok(n) = sock.read(&mut buf).await else {
                            return;
                        };
                        let req = String::from_utf8_lossy(&buf[..n]).to_string();
                        if req.contains("GET /bin") {
                            let hdr = b"HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nSet-Cookie: sid=xyz; Path=/\r\nContent-Length: 4\r\n\r\n\x01\x02\x03\x04";
                            let _ = sock.write_all(hdr).await;
                        } else if req.contains("GET /waf") {
                            let body = b"denied";
                            let hdr = format!(
                                "HTTP/1.1 403 Forbidden\r\nContent-Type: text/plain\r\nContent-Length: {}\r\n\r\n",
                                body.len()
                            );
                            let _ = sock.write_all(hdr.as_bytes()).await;
                            let _ = sock.write_all(body).await;
                        } else {
                            let body = b"ok-text";
                            let hdr = format!(
                                "HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nContent-Length: {}\r\n\r\n",
                                body.len()
                            );
                            let _ = sock.write_all(hdr.as_bytes()).await;
                            let _ = sock.write_all(body).await;
                        }
                        let _ = sock.shutdown().await;
                    });
                }
            });
            (base, handle)
        });

        let created = take_json(unsafe { gamanga_plugin_create(std::ptr::null()) });
        let id = created["instance_id"].as_u64().unwrap();
        let script = CString::new(format!(
            r#"
            class NativeNetSource extends ComicSource {{
                name = "NativeNet";
                key = "native_net";
                version = "1.0.0";
                minAppVersion = "1.0.0";
                url = "{base}/plugin.js";
                search = {{
                    load: async (kw, opts, page) => {{
                        if (kw === "waf") {{
                            const r = await Network.get("{base}/waf", {{}});
                            return {{ comics: [{{ id: String(r.status), title: r.body }}], maxPage: 1 }};
                        }}
                        const [txt, bin] = await Promise.all([
                            Network.get("{base}/page", {{}}),
                            Network.fetchBytes("GET", "{base}/bin", {{}}, null)
                        ]);
                        const view = new Uint8Array(bin.body);
                        return {{
                            comics: [{{
                                id: String(view.length) + ":" + view[3],
                                title: txt.body
                            }}],
                            maxPage: 1
                        }};
                    }}
                }};
            }}
            "#,
            base = base
        ))
        .unwrap();
        let fname = CString::new("native_net.js").unwrap();
        let load = take_json(unsafe { gamanga_plugin_load_script(id, script.as_ptr(), fname.as_ptr()) });
        assert_eq!(load["ok"], true, "load failed: {}", load);

        let method = CString::new("search").unwrap();
        let args = CString::new(
            serde_json::json!({
                "keyword": "fast",
                "options": [],
                "page": 1,
                "__host_net": {
                    "enabled": true,
                    "allow_loopback_for_test": true,
                    "max_response_bytes": 1048576,
                    "http_timeout_ms": 5000
                }
            })
            .to_string(),
        )
        .unwrap();

        let done = take_json(unsafe {
            gamanga_plugin_call_start(id, method.as_ptr(), args.as_ptr(), 10_000)
        });
        assert_eq!(done["status"], "done", "expected single-shot native completion: {}", done);
        assert_eq!(done["ok"], true, "native call failed: {}", done);
        assert_eq!(done["result"]["comics"][0]["id"], "4:4");
        assert_eq!(done["result"]["comics"][0]["title"], "ok-text");
        assert!(done["nativeSetCookies"].as_array().unwrap().len() == 1);
        assert!(done["nativeVisitedPages"].as_array().unwrap().len() == 1);

        // 403 must escalate back to Kotlin host effect instead of resolving inside Rust.
        let waf_args = CString::new(
            serde_json::json!({
                "keyword": "waf",
                "options": [],
                "page": 1,
                "__host_net": {
                    "enabled": true,
                    "allow_loopback_for_test": true,
                    "max_response_bytes": 1048576,
                    "http_timeout_ms": 5000
                }
            })
            .to_string(),
        )
        .unwrap();
        let escalated = take_json(unsafe {
            gamanga_plugin_call_start(id, method.as_ptr(), waf_args.as_ptr(), 10_000)
        });
        assert_eq!(escalated["status"], "effect", "403 must escalate to host: {}", escalated);
        assert_eq!(escalated["effect_kind"], "http");
        assert_eq!(gamanga_plugin_cancel(id), 0);
        assert_eq!(gamanga_plugin_destroy(id), 0);
        server.abort();
    }

    #[test]
    fn native_http_failure_does_not_crash_plugin_worker() {
        let created = take_json(unsafe { gamanga_plugin_create(std::ptr::null()) });
        let id = created["instance_id"].as_u64().unwrap();
        let script = CString::new(
            r#"
            class FailSafeSource extends ComicSource {
                name = "FailSafe";
                key = "fail_safe";
                version = "1.0.0";
                minAppVersion = "1.0.0";
                url = "https://example.invalid/fail_safe.js";
                search = {
                    load: async (kw, opts, page) => {
                        if (kw === "boom") {
                            try {
                                await Network.get("http://127.0.0.1:1/blocked", {});
                                return { comics: [{ id: "unexpected", title: "ok" }], maxPage: 1 };
                            } catch (e) {
                                return { comics: [{ id: "caught", title: String(e) }], maxPage: 1 };
                            }
                        }
                        return { comics: [{ id: "alive", title: "still-running" }], maxPage: 1 };
                    }
                };
            }
            "#,
        )
        .unwrap();
        let fname = CString::new("fail_safe.js").unwrap();
        let load = take_json(unsafe { gamanga_plugin_load_script(id, script.as_ptr(), fname.as_ptr()) });
        assert_eq!(load["ok"], true, "load failed: {}", load);

        let method = CString::new("search").unwrap();
        let boom_args = CString::new(
            serde_json::json!({
                "keyword": "boom",
                "options": [],
                "page": 1,
                "__host_net": {
                    "enabled": true,
                    "allow_loopback_for_test": false,
                    "max_response_bytes": 1048576,
                    "http_timeout_ms": 3000
                }
            })
            .to_string(),
        )
        .unwrap();
        let boom_res = take_json(unsafe {
            gamanga_plugin_call_start(id, method.as_ptr(), boom_args.as_ptr(), 10_000)
        });
        assert_eq!(boom_res["status"], "done", "worker must survive native HTTP failure: {}", boom_res);
        assert_eq!(boom_res["ok"], true, "caught failure should return ok=true: {}", boom_res);
        assert_eq!(boom_res["result"]["comics"][0]["id"], "caught");

        let alive_args = CString::new(r#"{"keyword":"ping","options":[],"page":1}"#).unwrap();
        let alive_res = take_json(unsafe {
            gamanga_plugin_call_start(id, method.as_ptr(), alive_args.as_ptr(), 5_000)
        });
        assert_eq!(alive_res["status"], "done", "worker must remain alive for subsequent calls: {}", alive_res);
        assert_eq!(alive_res["ok"], true, "subsequent call failed: {}", alive_res);
        assert_eq!(alive_res["result"]["comics"][0]["id"], "alive");

        assert_eq!(gamanga_plugin_destroy(id), 0);
    }
}
