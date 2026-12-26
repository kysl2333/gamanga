use crate::crypto;
use crate::html::HtmlStore;
use crate::net::{
    canonical_origin, execute_http_with_redirects_async, is_restricted_header, shared_runtime,
    NativeHttpRequest, SsrfMode,
};
use futures_util::future::join_all;
use rquickjs::context::EvalOptions;
use rquickjs::function::Opt;
use rquickjs::{Array, ArrayBuffer, CatchResultExt, Context, Function, Object, Runtime, TypedArray, Value};
use serde::{Deserialize, Serialize};
use std::cell::RefCell;
use std::collections::{HashMap, VecDeque};
use std::rc::Rc;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{mpsc, Arc, OnceLock};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};
use tokio::sync::Semaphore;
use tokio_util::sync::CancellationToken;
use url::Url;

const BOOTSTRAP_JS: &str = include_str!("bootstrap.js");

const DEFAULT_MEMORY_LIMIT_BYTES: usize = 64 * 1024 * 1024;
const MIN_MEMORY_LIMIT_BYTES: usize = 4 * 1024 * 1024;
const MAX_MEMORY_LIMIT_BYTES: usize = 256 * 1024 * 1024;
const DEFAULT_STACK_SIZE_BYTES: usize = 2 * 1024 * 1024;
const MAX_STACK_SIZE_BYTES: usize = 4 * 1024 * 1024;
const WORKER_OS_STACK_SIZE_BYTES: usize = 6 * 1024 * 1024;
const DEFAULT_MAX_PENDING_EFFECTS: usize = 64;
const MAX_PENDING_EFFECTS_CAP: usize = 256;
const DEFAULT_CALL_TIMEOUT_MS: u64 = 15_000;
const MAX_CALL_TIMEOUT_MS: u64 = 120_000;
const MAX_SCRIPT_BYTES: usize = 4 * 1024 * 1024;

static PROCESS_EPOCH: OnceLock<Instant> = OnceLock::new();

fn monotonic_ms() -> u64 {
    let epoch = PROCESS_EPOCH.get_or_init(Instant::now);
    epoch.elapsed().as_millis() as u64
}

#[derive(Debug, Deserialize, Default)]
pub struct PluginConfig {
    pub memory_limit_bytes: Option<usize>,
    pub max_stack_bytes: Option<usize>,
    pub max_pending_effects: Option<usize>,
    pub load_timeout_ms: Option<u64>,
}

#[derive(Debug, Clone)]
pub struct HostEffectRequest {
    pub call_id: u64,
    pub effect_id: u64,
    pub kind: String,
    pub payload_json: String,
}

#[derive(Debug)]
pub struct StepResponse {
    raw_json: String,
}

#[derive(Serialize)]
struct ErrorStepEnvelope<'a> {
    ok: bool,
    status: &'static str,
    error: &'a str,
}

impl StepResponse {
    pub fn err(msg: impl AsRef<str>) -> Self {
        let env = ErrorStepEnvelope {
            ok: false,
            status: "error",
            error: msg.as_ref(),
        };
        Self {
            raw_json: serde_json::to_string(&env).unwrap_or_else(|_| {
                r#"{"ok":false,"status":"error","error":"Serialization failed"}"#.to_string()
            }),
        }
    }

    pub fn raw_json(json: String) -> Self {
        Self { raw_json: json }
    }

    pub fn effect(call_id: u64, req: HostEffectRequest) -> Self {
        let kind_json = serde_json::to_string(&req.kind).unwrap_or_else(|_| "\"\"".to_string());
        let trimmed = req.payload_json.trim();
        let payload_raw = if trimmed.is_empty() { "{}" } else { trimmed };
        let mut out = String::with_capacity(96 + kind_json.len() + payload_raw.len());
        out.push_str(r#"{"ok":true,"status":"effect","call_id":"#);
        out.push_str(&call_id.to_string());
        out.push_str(r#","effect_id":"#);
        out.push_str(&req.effect_id.to_string());
        out.push_str(r#","effect_kind":"#);
        out.push_str(&kind_json);
        out.push_str(r#","effect_payload":"#);
        out.push_str(payload_raw);
        out.push('}');
        Self { raw_json: out }
    }

    pub fn into_json_string(self) -> String {
        self.raw_json
    }
}

#[derive(Debug)]
pub struct LoadScriptResponse {
    raw_json: String,
}

#[derive(Serialize)]
struct ErrorLoadEnvelope<'a> {
    ok: bool,
    error: &'a str,
}

impl LoadScriptResponse {
    pub fn ok_raw(manifest_json: String) -> Self {
        let trimmed = manifest_json.trim();
        let manifest_raw = if trimmed.is_empty() { "{}" } else { trimmed };
        let mut out = String::with_capacity(24 + manifest_raw.len());
        out.push_str(r#"{"ok":true,"manifest":"#);
        out.push_str(manifest_raw);
        out.push('}');
        Self { raw_json: out }
    }

    pub fn err(msg: impl AsRef<str>) -> Self {
        let env = ErrorLoadEnvelope {
            ok: false,
            error: msg.as_ref(),
        };
        Self {
            raw_json: serde_json::to_string(&env)
                .unwrap_or_else(|_| r#"{"ok":false,"error":"Serialization failed"}"#.to_string()),
        }
    }

    pub fn into_json_string(self) -> String {
        self.raw_json
    }
}

enum WorkerCommand {
    LoadScript {
        script: String,
        filename: String,
        timeout_ms: u64,
        cancel_gen: u64,
        reply: mpsc::Sender<LoadScriptResponse>,
    },
    CallStart {
        call_id: u64,
        method: String,
        args_json: String,
        timeout_ms: u64,
        cancel_gen: u64,
        reply: mpsc::Sender<StepResponse>,
    },
    CallResume {
        call_id: u64,
        effect_id: u64,
        ok: bool,
        payload_json: String,
        timeout_ms: u64,
        reply: mpsc::Sender<StepResponse>,
    },
    InvokeImageOnResponse {
        callback_id: String,
        input_bytes: Vec<u8>,
        timeout_ms: u64,
        cancel_gen: u64,
        reply: mpsc::Sender<Result<Vec<u8>, String>>,
    },
    Shutdown,
}

/// Thread-confined QuickJS-NG worker owning a single plugin runtime.
pub struct PluginHandle {
    tx: mpsc::Sender<WorkerCommand>,
    shutdown_flag: Arc<AtomicBool>,
    cancel_gen: Arc<AtomicU64>,
    next_call_id: AtomicU64,
    load_timeout_ms: u64,
    join: Option<JoinHandle<()>>,
}

impl PluginHandle {
    pub fn spawn(config: PluginConfig) -> Result<Self, String> {
        let mem_limit = config
            .memory_limit_bytes
            .unwrap_or(DEFAULT_MEMORY_LIMIT_BYTES)
            .clamp(MIN_MEMORY_LIMIT_BYTES, MAX_MEMORY_LIMIT_BYTES);
        let stack_limit = config
            .max_stack_bytes
            .unwrap_or(DEFAULT_STACK_SIZE_BYTES)
            .clamp(256 * 1024, MAX_STACK_SIZE_BYTES);
        let max_pending_effects = config
            .max_pending_effects
            .unwrap_or(DEFAULT_MAX_PENDING_EFFECTS)
            .clamp(1, MAX_PENDING_EFFECTS_CAP);
        let load_timeout_ms = clamp_timeout(config.load_timeout_ms.unwrap_or(DEFAULT_CALL_TIMEOUT_MS));

        let (tx, rx) = mpsc::channel::<WorkerCommand>();
        let (init_tx, init_rx) = mpsc::channel::<Result<(), String>>();
        let shutdown_flag = Arc::new(AtomicBool::new(false));
        let cancel_gen = Arc::new(AtomicU64::new(0));
        let worker_shutdown = Arc::clone(&shutdown_flag);
        let worker_cancel_gen = Arc::clone(&cancel_gen);

        // CONSTRAINT: QuickJS Runtime is single-threaded; give each worker thread an explicit 6 MiB OS stack
        // (always larger than MAX_STACK_SIZE_BYTES=4 MiB so QuickJS trips its JS stack guard before OS overflow).
        let join = thread::Builder::new()
            .name("gamanga-plugin-qjs".to_string())
            .stack_size(WORKER_OS_STACK_SIZE_BYTES)
            .spawn(move || {
                worker_main(
                    mem_limit,
                    stack_limit,
                    max_pending_effects,
                    worker_shutdown,
                    worker_cancel_gen,
                    rx,
                    init_tx,
                );
            })
            .map_err(|e| format!("Failed to spawn plugin worker thread: {}", e))?;

        match init_rx.recv() {
            Ok(Ok(())) => Ok(Self {
                tx,
                shutdown_flag,
                cancel_gen,
                next_call_id: AtomicU64::new(1),
                load_timeout_ms,
                join: Some(join),
            }),
            Ok(Err(e)) => {
                let _ = join.join();
                Err(e)
            }
            Err(_) => {
                let _ = join.join();
                Err("Plugin worker exited during initialization".to_string())
            }
        }
    }

    pub fn load_script(&self, script: String, filename: String) -> LoadScriptResponse {
        if script.len() > MAX_SCRIPT_BYTES {
            return LoadScriptResponse::err(format!(
                "Script exceeds size limit ({} > {} bytes)",
                script.len(),
                MAX_SCRIPT_BYTES
            ));
        }
        if self.shutdown_flag.load(Ordering::Acquire) {
            return LoadScriptResponse::err("Plugin worker is closed");
        }
        let gen = self.cancel_gen.load(Ordering::Acquire);
        let (reply_tx, reply_rx) = mpsc::channel();
        if self
            .tx
            .send(WorkerCommand::LoadScript {
                script,
                filename,
                timeout_ms: self.load_timeout_ms,
                cancel_gen: gen,
                reply: reply_tx,
            })
            .is_err()
        {
            return LoadScriptResponse::err("Plugin worker is closed");
        }
        reply_rx
            .recv()
            .unwrap_or_else(|_| LoadScriptResponse::err("Plugin worker terminated unexpectedly"))
    }

    pub fn call_start(&self, method: String, args_json: String, timeout_ms: u64) -> StepResponse {
        if self.shutdown_flag.load(Ordering::Acquire) {
            return StepResponse::err("Plugin worker is closed");
        }
        let gen = self.cancel_gen.load(Ordering::Acquire);
        let call_id = self.next_call_id.fetch_add(1, Ordering::Relaxed);
        let clamped_timeout = clamp_timeout(timeout_ms);
        let (reply_tx, reply_rx) = mpsc::channel();
        if self
            .tx
            .send(WorkerCommand::CallStart {
                call_id,
                method,
                args_json,
                timeout_ms: clamped_timeout,
                cancel_gen: gen,
                reply: reply_tx,
            })
            .is_err()
        {
            return StepResponse::err("Plugin worker is closed");
        }
        reply_rx
            .recv()
            .unwrap_or_else(|_| StepResponse::err("Plugin worker terminated unexpectedly"))
    }

    pub fn call_resume(
        &self,
        call_id: u64,
        effect_id: u64,
        ok: bool,
        payload_json: String,
        timeout_ms: u64,
    ) -> StepResponse {
        if self.shutdown_flag.load(Ordering::Acquire) {
            return StepResponse::err("Plugin call cancelled");
        }
        let clamped_timeout = clamp_timeout(timeout_ms);
        let (reply_tx, reply_rx) = mpsc::channel();
        if self
            .tx
            .send(WorkerCommand::CallResume {
                call_id,
                effect_id,
                ok,
                payload_json,
                timeout_ms: clamped_timeout,
                reply: reply_tx,
            })
            .is_err()
        {
            return StepResponse::err("Plugin worker is closed");
        }
        reply_rx
            .recv()
            .unwrap_or_else(|_| StepResponse::err("Plugin worker terminated unexpectedly"))
    }

    pub fn cancel(&self) {
        self.cancel_gen.fetch_add(1, Ordering::AcqRel);
    }

    pub fn mark_shutdown(&self) {
        self.shutdown_flag.store(true, Ordering::Release);
        self.cancel_gen.fetch_add(1, Ordering::AcqRel);
        let _ = self.tx.send(WorkerCommand::Shutdown);
    }

    fn shutdown_inner(&mut self) {
        self.mark_shutdown();
        if let Some(j) = self.join.take() {
            let _ = j.join();
        }
    }

    pub fn invoke_image_on_response(
        &self,
        callback_id: String,
        input_bytes: Vec<u8>,
        timeout_ms: u64,
    ) -> Result<Vec<u8>, String> {
        if self.shutdown_flag.load(Ordering::Acquire) {
            return Err("Plugin worker is closed".to_string());
        }
        let gen = self.cancel_gen.load(Ordering::Acquire);
        let clamped_timeout = clamp_timeout(timeout_ms);
        let (reply_tx, reply_rx) = mpsc::channel();
        if self
            .tx
            .send(WorkerCommand::InvokeImageOnResponse {
                callback_id,
                input_bytes,
                timeout_ms: clamped_timeout,
                cancel_gen: gen,
                reply: reply_tx,
            })
            .is_err()
        {
            return Err("Plugin worker is closed".to_string());
        }
        reply_rx
            .recv()
            .unwrap_or_else(|_| Err("Plugin worker terminated unexpectedly".to_string()))
    }

    pub fn shutdown(mut self) {
        self.shutdown_inner();
    }
}

impl Drop for PluginHandle {
    fn drop(&mut self) {
        self.shutdown_inner();
    }
}

fn clamp_timeout(ms: u64) -> u64 {
    if ms == 0 {
        DEFAULT_CALL_TIMEOUT_MS
    } else {
        ms.clamp(50, MAX_CALL_TIMEOUT_MS)
    }
}

const CALLS_PER_GC: u32 = 8;
const MAX_NATIVE_HTTP_CONCURRENCY: usize = 6;
const MAX_NATIVE_HTTP_EFFECTS_PER_CALL: usize = 128;

#[derive(Debug, Clone, Deserialize)]
struct NativeCookieEntry {
    name: String,
    value: String,
    domain: String,
    #[serde(default = "default_cookie_path")]
    path: String,
    #[serde(default)]
    secure: bool,
}

fn default_cookie_path() -> String {
    "/".to_string()
}

#[derive(Debug, Clone, Default, Deserialize)]
struct NativePluginNetConfig {
    #[serde(default)]
    enabled: bool,
    #[serde(default)]
    proxy_url: Option<String>,
    #[serde(default)]
    allow_loopback_for_test: bool,
    #[serde(default = "default_net_max_resp")]
    max_response_bytes: u64,
    #[serde(default = "default_net_timeout_ms")]
    http_timeout_ms: u64,
    #[serde(default = "default_net_max_redirects")]
    max_redirects: usize,
    #[serde(default)]
    default_ua: Option<String>,
    #[serde(default)]
    browser_preferred_origins: Vec<String>,
    #[serde(default)]
    cookies: Vec<NativeCookieEntry>,
    #[serde(default)]
    host_ua_by_origin: HashMap<String, String>,
}

fn default_net_max_resp() -> u64 {
    16 * 1024 * 1024
}

fn default_net_timeout_ms() -> u64 {
    20_000
}

fn default_net_max_redirects() -> usize {
    5
}

#[derive(Debug, Clone, Serialize)]
struct NativeSetCookieRecord {
    url: String,
    value: String,
}

#[derive(Debug, Clone, Serialize)]
struct NativeVisitedPageRecord {
    url: String,
    content_type: String,
}

struct WorkerState {
    html_store: HtmlStore,
    pending_effects: VecDeque<HostEffectRequest>,
    next_effect_id: u64,
    active_call_id: u64,
    calls_since_gc: u32,
    max_pending_effects: usize,
    in_cleanup: Arc<AtomicBool>,
    interrupt_check: Arc<dyn Fn() -> bool + Send + Sync>,
    net_cfg: NativePluginNetConfig,
    native_http_count: usize,
    native_set_cookies: Vec<NativeSetCookieRecord>,
    native_visited_pages: Vec<NativeVisitedPageRecord>,
}

impl WorkerState {
    fn new(
        max_pending_effects: usize,
        in_cleanup: Arc<AtomicBool>,
        interrupt_check: Arc<dyn Fn() -> bool + Send + Sync>,
    ) -> Self {
        Self {
            html_store: HtmlStore::new(),
            pending_effects: VecDeque::new(),
            next_effect_id: 1,
            active_call_id: 0,
            calls_since_gc: 0,
            max_pending_effects,
            in_cleanup,
            interrupt_check,
            net_cfg: NativePluginNetConfig::default(),
            native_http_count: 0,
            native_set_cookies: Vec::new(),
            native_visited_pages: Vec::new(),
        }
    }
}

fn worker_main(
    mem_limit: usize,
    stack_limit: usize,
    max_pending_effects: usize,
    shutdown_flag: Arc<AtomicBool>,
    cancel_gen: Arc<AtomicU64>,
    rx: mpsc::Receiver<WorkerCommand>,
    init_tx: mpsc::Sender<Result<(), String>>,
) {
    let deadline_ms = Arc::new(AtomicU64::new(0));
    let active_cancel_gen = Arc::new(AtomicU64::new(0));
    let in_cleanup = Arc::new(AtomicBool::new(false));
    let rt = match Runtime::new() {
        Ok(r) => r,
        Err(e) => {
            let _ = init_tx.send(Err(format!("QuickJS Runtime::new failed: {}", e)));
            return;
        }
    };
    rt.set_memory_limit(mem_limit);
    rt.set_max_stack_size(stack_limit);

    let int_shutdown = Arc::clone(&shutdown_flag);
    let int_cancel_gen = Arc::clone(&cancel_gen);
    let int_active_gen = Arc::clone(&active_cancel_gen);
    let int_cleanup = Arc::clone(&in_cleanup);
    let int_deadline = Arc::clone(&deadline_ms);
    let interrupt_check: Arc<dyn Fn() -> bool + Send + Sync> = Arc::new(move || {
        if int_cleanup.load(Ordering::Acquire) {
            return false;
        }
        if int_shutdown.load(Ordering::Acquire) {
            return true;
        }
        if int_cancel_gen.load(Ordering::Acquire) != int_active_gen.load(Ordering::Acquire) {
            return true;
        }
        let dl = int_deadline.load(Ordering::Acquire);
        dl != 0 && monotonic_ms() >= dl
    });
    let rt_interrupt = Arc::clone(&interrupt_check);
    rt.set_interrupt_handler(Some(Box::new(move || rt_interrupt())));

    let ctx = match Context::full(&rt) {
        Ok(c) => c,
        Err(e) => {
            let _ = init_tx.send(Err(format!("QuickJS Context::full failed: {}", e)));
            return;
        }
    };

    let state = Rc::new(RefCell::new(WorkerState::new(
        max_pending_effects,
        Arc::clone(&in_cleanup),
        Arc::clone(&interrupt_check),
    )));
    let setup_res = ctx.with(|ctx| -> Result<(), String> {
        install_native_bindings(&ctx, Rc::clone(&state))?;
        ctx.eval::<(), _>(BOOTSTRAP_JS)
            .catch(&ctx)
            .map_err(|e| format!("Bootstrap eval failed: {}", e))?;
        Ok(())
    });

    if let Err(e) = setup_res {
        let _ = init_tx.send(Err(e));
        return;
    }
    let _ = init_tx.send(Ok(()));

    while let Ok(cmd) = rx.recv() {
        match cmd {
            WorkerCommand::Shutdown => break,
            WorkerCommand::LoadScript {
                script,
                filename,
                timeout_ms,
                cancel_gen: expected_gen,
                reply,
            } => {
                active_cancel_gen.store(expected_gen, Ordering::Release);
                deadline_ms.store(monotonic_ms().saturating_add(timeout_ms), Ordering::Release);
                let resp = handle_load_script(&ctx, &state, &script, &filename);
                deadline_ms.store(0, Ordering::Release);
                let _ = reply.send(resp);
            }
            WorkerCommand::CallStart {
                call_id,
                method,
                args_json,
                timeout_ms,
                cancel_gen: expected_gen,
                reply,
            } => {
                active_cancel_gen.store(expected_gen, Ordering::Release);
                deadline_ms.store(monotonic_ms().saturating_add(timeout_ms), Ordering::Release);
                let resp = handle_call_start(&rt, &ctx, &state, call_id, &method, &args_json);
                deadline_ms.store(0, Ordering::Release);
                let _ = reply.send(resp);
            }
            WorkerCommand::CallResume {
                call_id,
                effect_id,
                ok,
                payload_json,
                timeout_ms,
                reply,
            } => {
                if shutdown_flag.load(Ordering::Acquire)
                    || cancel_gen.load(Ordering::Acquire) != active_cancel_gen.load(Ordering::Acquire)
                {
                    cleanup_call(&ctx, &state, call_id, "Plugin call cancelled");
                    let _ = reply.send(StepResponse::err("Plugin call cancelled"));
                    continue;
                }
                let active_id = state.borrow().active_call_id;
                if active_id != 0 && active_id != call_id {
                    let _ = reply.send(StepResponse::err("Stale call_id in call_resume"));
                    continue;
                }
                deadline_ms.store(monotonic_ms().saturating_add(timeout_ms), Ordering::Release);
                let resp = handle_call_resume(
                    &rt,
                    &ctx,
                    &state,
                    call_id,
                    effect_id,
                    ok,
                    &payload_json,
                );
                deadline_ms.store(0, Ordering::Release);
                let _ = reply.send(resp);
            }
            WorkerCommand::InvokeImageOnResponse {
                callback_id,
                input_bytes,
                timeout_ms,
                cancel_gen: expected_gen,
                reply,
            } => {
                // CONSTRAINT: 绝不覆写 active_cancel_gen，避免与主调用的取消代际互相踩踏。
                if shutdown_flag.load(Ordering::Acquire)
                    || cancel_gen.load(Ordering::Acquire) != expected_gen
                {
                    let _ = reply.send(Err("onResponse cancelled".to_string()));
                    continue;
                }
                deadline_ms.store(monotonic_ms().saturating_add(timeout_ms), Ordering::Release);
                let res = handle_invoke_image_on_response(&rt, &ctx, &callback_id, input_bytes);
                deadline_ms.store(0, Ordering::Release);
                let _ = reply.send(res);
            }
        }
    }
    state.borrow_mut().html_store.clear();
}

fn handle_invoke_image_on_response(
    rt: &Runtime,
    ctx: &Context,
    callback_id: &str,
    input_bytes: Vec<u8>,
) -> Result<Vec<u8>, String> {
    let kicked = ctx.with(|c| -> Result<(), String> {
        let ab = ArrayBuffer::new_copy(c.clone(), &input_bytes)
            .catch(&c)
            .map_err(|e| format!("Create ArrayBuffer failed: {}", e))?;
        let f: Function = c
            .globals()
            .get("__gamanga_invoke_image_on_response_bin")
            .catch(&c)
            .map_err(|e| format!("Missing __gamanga_invoke_image_on_response_bin: {}", e))?;
        f.call::<_, ()>((callback_id, ab))
            .catch(&c)
            .map_err(|e| format!("JS onResponse error: {}", e))?;
        Ok(())
    });
    kicked?;

    if rt.is_job_pending() {
        ctx.with(|c| {
            c.drain_jobs()
                .map_err(|e| format!("JS onResponse job error: {:?}", e))
        })?;
    }

    let res = ctx.with(|c| -> Result<Vec<u8>, String> {
        let status: Object = c
            .globals()
            .get("__gamanga_img_resp_state")
            .catch(&c)
            .map_err(|e| format!("Read onResponse state failed: {}", e))?;
        let done: bool = status.get("done").unwrap_or(false);
        if !done {
            return Err("onResponse Promise remained unresolved".to_string());
        }
        let ok: bool = status.get("ok").unwrap_or(false);
        if !ok {
            let err_msg: String = status
                .get("error")
                .unwrap_or_else(|_| "onResponse failed".to_string());
            return Err(err_msg);
        }
        let val: Value = status
            .get("value")
            .catch(&c)
            .map_err(|e| format!("Read onResponse value failed: {}", e))?;
        extract_bytes(&c, val)
            .catch(&c)
            .map_err(|e| format!("Extract onResponse bytes failed: {}", e))
    });
    // CONSTRAINT: 无论成功还是报错，必须立即释放挂在全局状态上的 12 MiB ArrayBuffer 引用。
    let _ = ctx.with(|c| -> rquickjs::Result<()> {
        if let Ok(status) = c.globals().get::<_, Object>("__gamanga_img_resp_state") {
            let _ = status.set("value", Value::new_null(c.clone()));
            let _ = status.set("error", Value::new_null(c.clone()));
        }
        Ok(())
    });
    rt.run_gc();
    res
}

fn cleanup_call(
    ctx: &Context,
    state: &Rc<RefCell<WorkerState>>,
    call_id: u64,
    reason: &str,
) {
    let in_cleanup = {
        let mut st = state.borrow_mut();
        st.pending_effects.retain(|req| req.call_id != call_id);
        Arc::clone(&st.in_cleanup)
    };
    in_cleanup.store(true, Ordering::Release);
    let _ = ctx.with(|c| -> rquickjs::Result<()> {
        if let Ok(abort_fn) = c.globals().get::<_, Function>("__gamanga_abort_call") {
            let _ = abort_fn.call::<_, ()>((call_id as f64, reason));
        }
        Ok(())
    });
    in_cleanup.store(false, Ordering::Release);
    let mut st = state.borrow_mut();
    st.html_store.dispose_for_call(call_id);
    if st.active_call_id == call_id {
        st.active_call_id = 0;
    }
}

fn handle_load_script(
    ctx: &Context,
    state: &Rc<RefCell<WorkerState>>,
    script: &str,
    filename: &str,
) -> LoadScriptResponse {
    state.borrow_mut().html_store.clear();
    state.borrow_mut().pending_effects.clear();
    state.borrow_mut().active_call_id = 0;
    let _ = ctx.with(|c| c.eval::<(), _>("if (typeof __gamanga_reset_state === 'function') __gamanga_reset_state();"));

    // CONSTRAINT: Evaluate user script at top-level of this plugin's isolated Context so top-level
    // var/function declarations attach to globalThis (e.g. compute("helperName")), while still supporting
    // module.exports and auto-discovering `class Foo extends ComicSource`.
    let wrapped = format!(
        r#"globalThis.module = {{ exports: {{}} }};
globalThis.exports = globalThis.module.exports;
{script}
;(function() {{
  let candidate = globalThis.__gamangaActiveSource;
  if (!candidate && globalThis.module && globalThis.module.exports) {{
    const exp = globalThis.module.exports;
    if (typeof exp === "function" && exp.prototype instanceof ComicSource) {{
      candidate = new exp();
    }} else if (exp instanceof ComicSource) {{
      candidate = exp;
    }} else if (exp.default) {{
      const d = exp.default;
      candidate = (typeof d === "function") ? new d() : d;
    }}
  }}
  if (!candidate) {{
    const match = {class_probe};
    if (match) candidate = match;
  }}
  if (candidate) {{
    globalThis.__gamangaActiveSource = candidate;
  }}
}})();"#,
        script = script,
        class_probe = build_class_probe(script),
    );

    let effective_filename = if filename.trim().is_empty() {
        "plugin.js"
    } else {
        filename.trim()
    };

    let res = ctx.with(|ctx| -> Result<String, String> {
        let mut opts = EvalOptions::default();
        opts.filename = Some(effective_filename.to_string());
        ctx.eval_with_options::<(), _>(wrapped.as_str(), opts)
            .catch(&ctx)
            .map_err(|e| format!("Script eval failed: {}", e))?;
        ctx.eval::<String, _>("__gamanga_extract_manifest()")
            .catch(&ctx)
            .map_err(|e| format!("Manifest extraction failed: {}", e))
    });

    match res {
        Ok(manifest_json) => LoadScriptResponse::ok_raw(manifest_json),
        Err(e) => LoadScriptResponse::err(e),
    }
}

fn is_regex_preceding_token(tok: Option<&str>) -> bool {
    match tok {
        None => true,
        Some(t) => matches!(
            t,
            "(" | "[" | "{" | "," | ";" | ":" | "?" | "=" | "!" | "&" | "|" | "^" | "~"
                | "+" | "-" | "*" | "/" | "%" | "<" | ">"
                | "return" | "case" | "throw" | "delete" | "void" | "typeof" | "yield"
                | "await" | "in" | "instanceof" | "new" | "do" | "else"
        ),
    }
}

/// Extracts `class Foo extends ComicSource` identifiers while skipping JS comments, strings, and regex literals.
fn build_class_probe(script: &str) -> String {
    let bytes = script.as_bytes();
    let len = bytes.len();
    let mut i = 0usize;
    let mut tokens: Vec<String> = Vec::new();

    while i < len {
        let b = bytes[i];
        // Line comment
        if b == b'/' && i + 1 < len && bytes[i + 1] == b'/' {
            i += 2;
            while i < len && bytes[i] != b'\n' {
                i += 1;
            }
            continue;
        }
        // Block comment
        if b == b'/' && i + 1 < len && bytes[i + 1] == b'*' {
            i += 2;
            while i + 1 < len && !(bytes[i] == b'*' && bytes[i + 1] == b'/') {
                i += 1;
            }
            i = (i + 2).min(len);
            continue;
        }
        // String or template literal
        if b == b'"' || b == b'\'' || b == b'`' {
            let quote = b;
            i += 1;
            while i < len {
                if bytes[i] == b'\\' {
                    i = (i + 2).min(len);
                    continue;
                }
                if bytes[i] == quote {
                    i += 1;
                    break;
                }
                i += 1;
            }
            tokens.push("".to_string());
            continue;
        }
        // Regex literal (skip /.../flags including escaped chars and [...] character classes)
        if b == b'/' && is_regex_preceding_token(tokens.last().map(String::as_str)) {
            i += 1;
            let mut in_char_class = false;
            while i < len {
                let c = bytes[i];
                if c == b'\\' {
                    i = (i + 2).min(len);
                    continue;
                }
                if c == b'[' {
                    in_char_class = true;
                } else if c == b']' {
                    in_char_class = false;
                } else if c == b'/' && !in_char_class {
                    i += 1;
                    while i < len && bytes[i].is_ascii_alphabetic() {
                        i += 1;
                    }
                    break;
                } else if c == b'\n' || c == b'\r' {
                    break;
                }
                i += 1;
            }
            tokens.push("".to_string());
            continue;
        }
        // Identifier token
        if b.is_ascii_alphabetic() || b == b'_' || b == b'$' {
            let start = i;
            i += 1;
            while i < len
                && (bytes[i].is_ascii_alphanumeric() || bytes[i] == b'_' || bytes[i] == b'$')
            {
                i += 1;
            }
            tokens.push(script[start..i].to_string());
            continue;
        }
        // Keep punctuation as boundary token so `class Foo; extends ComicSource` won't falsely match.
        if !b.is_ascii_whitespace() {
            tokens.push((b as char).to_string());
        }
        i += 1;
    }

    let mut names = Vec::new();
    for w in tokens.windows(4) {
        if w[0] == "class" && w[2] == "extends" && w[3] == "ComicSource" {
            let cls = &w[1];
            if !cls.is_empty()
                && cls
                    .chars()
                    .all(|c| c.is_ascii_alphanumeric() || c == '_' || c == '$')
                && !names.contains(cls)
            {
                names.push(cls.clone());
            }
        }
    }

    if names.is_empty() {
        return "null".to_string();
    }
    let checks: Vec<String> = names
        .into_iter()
        .map(|n| format!("(typeof {n} === 'function' ? new {n}() : null)"))
        .collect();
    checks.join(" || ")
}

fn handle_call_start(
    rt: &Runtime,
    ctx: &Context,
    state: &Rc<RefCell<WorkerState>>,
    call_id: u64,
    method: &str,
    args_json: &str,
) -> StepResponse {
    let prev_call_id = state.borrow().active_call_id;
    if prev_call_id != 0 && prev_call_id != call_id {
        cleanup_call(ctx, state, prev_call_id, "Superseded by newer call");
    }
    // CONSTRAINT: Drain rejection microtasks from any previously aborted/cancelled call so plugin
    // finally-blocks (e.g. inflight single-flight Maps) clear before the new call enters JS.
    // Tag active_call_id with a non-zero sentinel during the drain so any effects enqueued by
    // stale catch/finally handlers are discarded instead of leaking as call_id == 0 boot effects.
    if rt.is_job_pending() {
        let drain_tag = if prev_call_id != 0 { prev_call_id } else { u64::MAX };
        state.borrow_mut().active_call_id = drain_tag;
        let _ = ctx.with(|c| c.drain_jobs());
        state.borrow_mut().pending_effects.retain(|req| req.call_id == 0);
        state.borrow_mut().active_call_id = 0;
    }
    // CONSTRAINT: Strip host-private __host_net config before passing arguments into JS.
    let (sanitized_args_json, extracted_net_cfg) = extract_host_net_config(args_json);
    {
        let mut st = state.borrow_mut();
        st.net_cfg = extracted_net_cfg;
        st.native_http_count = 0;
        st.native_set_cookies.clear();
        st.native_visited_pages.clear();
    }
    // CONSTRAINT: Treat init() effects as shared boot-time effects (call_id == 0) so
    // unawaited background promises cached in init() can be awaited by later calls.
    state.borrow_mut().active_call_id = if method == "init" { 0 } else { call_id };
    let start_res = ctx.with(|ctx| -> Result<(), String> {
        let start_fn: Function = ctx
            .globals()
            .get("__gamanga_call_start")
            .catch(&ctx)
            .map_err(|e| format!("Missing call driver: {}", e))?;
        start_fn
            .call::<_, ()>((call_id as f64, method, sanitized_args_json.as_str()))
            .catch(&ctx)
            .map_err(|e| format!("JS call_start error: {}", e))
    });
    if let Err(e) = start_res {
        cleanup_call(ctx, state, call_id, &e);
        return StepResponse::err(e);
    }
    drain_and_poll(rt, ctx, state, call_id)
}

fn handle_call_resume(
    rt: &Runtime,
    ctx: &Context,
    state: &Rc<RefCell<WorkerState>>,
    call_id: u64,
    effect_id: u64,
    ok: bool,
    payload_json: &str,
) -> StepResponse {
    state.borrow_mut().active_call_id = call_id;
    let resume_res = ctx.with(|ctx| -> Result<bool, String> {
        let resume_fn: Function = ctx
            .globals()
            .get("__gamanga_resume_effect")
            .catch(&ctx)
            .map_err(|e| format!("Missing resume driver: {}", e))?;
        resume_fn
            .call::<_, bool>((effect_id as f64, ok, payload_json))
            .catch(&ctx)
            .map_err(|e| format!("JS resume error: {}", e))
    });
    match resume_res {
        Ok(true) => drain_and_poll(rt, ctx, state, call_id),
        Ok(false) => {
            cleanup_call(ctx, state, call_id, "Unknown effect_id");
            StepResponse::err(format!("Unknown or already resolved effect_id {}", effect_id))
        }
        Err(e) => {
            cleanup_call(ctx, state, call_id, &e);
            StepResponse::err(e)
        }
    }
}

fn extract_host_net_config(args_json: &str) -> (String, NativePluginNetConfig) {
    let Ok(mut val) = serde_json::from_str::<serde_json::Value>(args_json) else {
        return (args_json.to_string(), NativePluginNetConfig::default());
    };
    let Some(obj) = val.as_object_mut() else {
        return (args_json.to_string(), NativePluginNetConfig::default());
    };
    let Some(raw_cfg) = obj.remove("__host_net") else {
        return (args_json.to_string(), NativePluginNetConfig::default());
    };
    let cfg = serde_json::from_value::<NativePluginNetConfig>(raw_cfg).unwrap_or_default();
    let cleaned = serde_json::to_string(&val).unwrap_or_else(|_| "{}".to_string());
    (cleaned, cfg)
}

fn cookie_domain_matches(req_host: &str, cookie_domain: &str) -> bool {
    let rh = req_host.trim().trim_end_matches('.').to_ascii_lowercase();
    let cd = cookie_domain.trim().trim_start_matches('.').trim_end_matches('.').to_ascii_lowercase();
    !rh.is_empty() && !cd.is_empty() && (rh == cd || rh.ends_with(&format!(".{}", cd)))
}

fn cookie_path_matches(req_path: &str, cookie_path: &str) -> bool {
    if cookie_path == "/" || req_path == cookie_path {
        return true;
    }
    if !req_path.starts_with(cookie_path) {
        return false;
    }
    cookie_path.ends_with('/') || req_path.as_bytes().get(cookie_path.len()) == Some(&b'/')
}

fn build_native_cookie_header(cookies: &[NativeCookieEntry], url: &Url) -> Option<String> {
    let host = url.host_str()?.trim().trim_end_matches('.').to_ascii_lowercase();
    let req_path = if url.path().starts_with('/') { url.path() } else { "/" };
    let is_https = url.scheme() == "https";
    let matched: Vec<String> = cookies
        .iter()
        .filter(|c| cookie_domain_matches(&host, &c.domain) && cookie_path_matches(req_path, &c.path) && (!c.secure || is_https))
        .map(|c| format!("{}={}", c.name, c.value))
        .collect();
    if matched.is_empty() {
        None
    } else {
        Some(matched.join("; "))
    }
}

fn is_ip_literal(host: &str) -> bool {
    host.contains(':') || (!host.is_empty() && host.bytes().all(|b| b.is_ascii_digit() || b == b'.'))
}

fn is_public_or_multi_tenant_suffix(host: &str) -> bool {
    const CLOUD_SUFFIXES: &[&str] = &[
        "amazonaws.com", "azurewebsites.net", "cloudfront.net", "appspot.com",
        "firebaseapp.com", "web.app", "fly.dev", "onrender.com", "herokuapp.com",
        "pages.dev", "workers.dev", "vercel.app", "netlify.app", "github.io",
        "gitlab.io", "r2.dev",
    ];
    const COUNTRY_SECOND_LEVEL: &[&str] = &[
        "co.uk", "org.uk", "ac.uk", "com.cn", "net.cn", "org.cn", "gov.cn",
        "co.jp", "ne.jp", "or.jp", "com.hk", "com.tw", "com.au", "net.au",
        "co.kr", "com.br", "com.sg",
    ];
    let h = host.trim().trim_start_matches('.').trim_end_matches('.').to_ascii_lowercase();
    if h.is_empty() || !h.contains('.') {
        return true;
    }
    if CLOUD_SUFFIXES.contains(&h.as_str()) || COUNTRY_SECOND_LEVEL.contains(&h.as_str()) {
        return true;
    }
    CLOUD_SUFFIXES.iter().any(|s| h.ends_with(&format!(".{}", s)))
}

fn is_allowed_cookie_domain(req_host: &str, candidate: &str) -> bool {
    let rh = req_host.trim().trim_end_matches('.').to_ascii_lowercase();
    let cd = candidate.trim().trim_start_matches('.').trim_end_matches('.').to_ascii_lowercase();
    if rh == cd {
        return true;
    }
    if is_ip_literal(&rh) || is_ip_literal(&cd) {
        return false;
    }
    if is_public_or_multi_tenant_suffix(&cd) {
        return false;
    }
    rh.ends_with(&format!(".{}", cd))
}

fn merge_set_cookie_into_list(cookies: &mut Vec<NativeCookieEntry>, url_str: &str, header_value: &str) {
    let Ok(parsed) = Url::parse(url_str) else {
        return;
    };
    let Some(host) = parsed.host_str().map(|s| s.trim().trim_end_matches('.').to_ascii_lowercase()).filter(|s| !s.is_empty()) else {
        return;
    };
    let mut parts = header_value.split(';');
    let first = parts.next().unwrap_or("").trim();
    let Some(eq) = first.find('=') else {
        return;
    };
    let name = first[..eq].trim();
    let value = first[eq + 1..].trim();
    if name.is_empty() || name.len() > 128 || value.len() > 4096 {
        return;
    }
    let mut domain = host.clone();
    let mut path = "/".to_string();
    let mut secure = false;
    let mut expired = false;
    for attr in parts {
        let a = attr.trim();
        if a.is_empty() {
            continue;
        }
        let (k, v) = match a.find('=') {
            Some(i) => (a[..i].trim().to_ascii_lowercase(), a[i + 1..].trim()),
            None => (a.to_ascii_lowercase(), ""),
        };
        match k.as_str() {
            "secure" => secure = true,
            "path" if v.starts_with('/') => path = v.to_string(),
            "max-age" => {
                if let Ok(secs) = v.parse::<i64>() {
                    if secs <= 0 {
                        expired = true;
                    }
                }
            }
            "domain" => {
                let cand = v.trim_start_matches('.').trim_end_matches('.').to_ascii_lowercase();
                if !cand.is_empty() && is_allowed_cookie_domain(&host, &cand) {
                    domain = cand;
                }
            }
            _ => {}
        }
    }
    cookies.retain(|c| !(c.name == name && c.domain == domain && c.path == path));
    if !expired {
        if cookies.len() >= 128 {
            cookies.remove(0);
        }
        cookies.push(NativeCookieEntry {
            name: name.to_string(),
            value: value.to_string(),
            domain,
            path,
            secure,
        });
    }
}

fn is_allowed_plugin_http_method(method: &str) -> bool {
    matches!(
        method,
        "GET" | "POST" | "PUT" | "PATCH" | "DELETE" | "HEAD"
    )
}

fn is_human_verification_preview(status: u16, headers: &HashMap<String, Vec<String>>, body_preview: &[u8]) -> bool {
    if !matches!(status, 200 | 403 | 503) {
        return false;
    }
    let has_cf_mitigated = headers.iter().any(|(k, vals)| {
        k.eq_ignore_ascii_case("cf-mitigated")
            && vals.iter().any(|v| v.to_ascii_lowercase().contains("challenge"))
    });
    if has_cf_mitigated {
        return false;
    }
    let head = String::from_utf8_lossy(&body_preview[..body_preview.len().min(16_384)]).to_ascii_lowercase();
    if head.contains("cf_chl_") || head.contains("cdn-cgi/challenge-platform") {
        return false;
    }
    let norm = head.replace("&#39;", "'").replace('\u{2019}', "'");
    (norm.contains("browser verification") && (norm.contains("not a bot") || norm.contains("javascript and cookies required")))
        || (norm.contains("checking that you're not a bot") && (norm.contains("<noscript") || norm.contains("challenge")))
        || (norm.contains("<title") && norm.contains("verify you are human") && (norm.contains("<noscript") || norm.contains("challenge")))
}

fn should_escalate_http_to_host(status: u16, headers: &HashMap<String, Vec<String>>, body_preview: &[u8]) -> bool {
    if matches!(status, 403 | 429 | 503) {
        return true;
    }
    let has_waf_hdr = headers.iter().any(|(k, vals)| {
        (k.eq_ignore_ascii_case("cf-mitigated")
            && vals.iter().any(|v| v.to_ascii_lowercase().contains("challenge")))
            || (k.eq_ignore_ascii_case("x-amzn-waf-action")
                && vals.iter().any(|v| v.eq_ignore_ascii_case("challenge")))
    });
    if has_waf_hdr {
        return true;
    }
    if status == 200 || status == 202 {
        let ct_html = headers
            .iter()
            .find(|(k, _)| k.eq_ignore_ascii_case("content-type"))
            .and_then(|(_, vals)| vals.first())
            .map(|ct| {
                let l = ct.to_ascii_lowercase();
                l.contains("text/html") || l.contains("application/xhtml")
            })
            .unwrap_or(false);
        if ct_html || status == 202 {
            let head_len = body_preview.len().min(16_384);
            let head = String::from_utf8_lossy(&body_preview[..head_len]).to_ascii_lowercase();
            if head.contains("cf_chl_")
                || head.contains("cdn-cgi/challenge-platform")
                || head.contains("__gatekeeper_challenge")
                || head.contains("ddos-guard")
                || head.contains("anubis_challenge")
                || head.contains("just a moment")
                || head.contains("enable javascript and cookies to continue")
                || head.contains("browser verification")
                || head.contains("verify you are human")
                || head.contains("checking that you're not a bot")
            {
                return true;
            }
        }
    }
    false
}

enum NativeEffectOutcome {
    Escalated {
        req: HostEffectRequest,
        set_cookies: Vec<(String, String)>,
    },
    ResolvedBytes {
        effect_id: u64,
        status: u16,
        final_url: String,
        headers_flat: HashMap<String, String>,
        bytes: Vec<u8>,
        set_cookies: Vec<(String, String)>,
    },
    ResolvedText {
        effect_id: u64,
        payload_json: String,
        set_cookies: Vec<(String, String)>,
        visited_page: Option<NativeVisitedPageRecord>,
    },
    Failed {
        effect_id: u64,
        error_json: String,
    },
}

fn try_run_native_http_batch(
    ctx: &Context,
    state: &Rc<RefCell<WorkerState>>,
    call_id: u64,
) -> Result<bool, String> {
    let (net_cfg, interrupt_check, remaining_budget) = {
        let st = state.borrow();
        if !st.net_cfg.enabled {
            return Ok(false);
        }
        let budget = MAX_NATIVE_HTTP_EFFECTS_PER_CALL.saturating_sub(st.native_http_count);
        if budget == 0 {
            return Ok(false);
        }
        (st.net_cfg.clone(), Arc::clone(&st.interrupt_check), budget)
    };

    let mut batch: Vec<HostEffectRequest> = Vec::new();
    {
        let mut st = state.borrow_mut();
        let mut kept = VecDeque::with_capacity(st.pending_effects.len());
        while let Some(req) = st.pending_effects.pop_front() {
            let eligible_call = req.call_id == call_id || req.call_id == 0;
            if eligible_call && req.kind == "http" && batch.len() < remaining_budget {
                batch.push(req);
            } else {
                kept.push_back(req);
            }
        }
        st.pending_effects = kept;
    }

    if batch.is_empty() {
        return Ok(false);
    }

    let rt = match shared_runtime() {
        Ok(r) => r,
        Err(_) => {
            let mut st = state.borrow_mut();
            for req in batch.into_iter().rev() {
                st.pending_effects.push_front(req);
            }
            return Ok(false);
        }
    };

    let sem = Arc::new(Semaphore::new(MAX_NATIVE_HTTP_CONCURRENCY));
    let cancel = CancellationToken::new();
    let watch_cancel = cancel.clone();
    let watch_check = Arc::clone(&interrupt_check);
    let cancel_watcher = rt.spawn(async move {
        while !watch_cancel.is_cancelled() {
            if watch_check() {
                watch_cancel.cancel();
                break;
            }
            tokio::time::sleep(Duration::from_millis(25)).await;
        }
    });

    let cancel_for_batch = cancel.clone();
    let outcomes: Vec<NativeEffectOutcome> = match crate::net::run_on_runtime(async move {
        let mut futs = Vec::with_capacity(batch.len());
        for effect_req in batch {
            let cfg = net_cfg.clone();
            let sem_c = Arc::clone(&sem);
            let token_c = cancel_for_batch.clone();
            futs.push(async move {
                let parsed: serde_json::Value = match serde_json::from_str(&effect_req.payload_json) {
                    Ok(v) => v,
                    Err(_) => return NativeEffectOutcome::Escalated { req: effect_req, set_cookies: Vec::new() },
                };
                let method = parsed
                    .get("method")
                    .and_then(|v| v.as_str())
                    .unwrap_or("GET")
                    .trim()
                    .to_ascii_uppercase();
                if !is_allowed_plugin_http_method(&method) {
                    return NativeEffectOutcome::Escalated { req: effect_req, set_cookies: Vec::new() };
                }
                let raw_url = parsed.get("url").and_then(|v| v.as_str()).unwrap_or("").trim();
                let Ok(parsed_url) = Url::parse(raw_url) else {
                    return NativeEffectOutcome::Escalated { req: effect_req, set_cookies: Vec::new() };
                };
                let Some(origin) = canonical_origin(&parsed_url) else {
                    return NativeEffectOutcome::Escalated { req: effect_req, set_cookies: Vec::new() };
                };
                if cfg.browser_preferred_origins.iter().any(|o| o == &origin) {
                    return NativeEffectOutcome::Escalated { req: effect_req, set_cookies: Vec::new() };
                }

                let mut headers: HashMap<String, String> = HashMap::new();
                let mut has_explicit_cookie = false;
                let mut has_explicit_ua = false;
                if let Some(h_obj) = parsed.get("headers").and_then(|v| v.as_object()) {
                    for (k, v) in h_obj {
                        let key = k.trim();
                        let Some(val) = v.as_str() else {
                            continue;
                        };
                        let lower = key.to_ascii_lowercase();
                        if key.is_empty() || is_restricted_header(&lower) {
                            continue;
                        }
                        if lower == "cookie" {
                            has_explicit_cookie = true;
                        }
                        if lower == "user-agent" {
                            has_explicit_ua = true;
                        }
                        headers.insert(key.to_string(), val.to_string());
                    }
                }
                if let Some(synced_ua) = cfg.host_ua_by_origin.get(&origin) {
                    headers.retain(|k, _| !k.eq_ignore_ascii_case("user-agent"));
                    headers.insert("User-Agent".to_string(), synced_ua.clone());
                } else if !has_explicit_ua {
                    if let Some(def_ua) = &cfg.default_ua {
                        headers.insert("User-Agent".to_string(), def_ua.clone());
                    }
                }
                if !has_explicit_cookie {
                    if let Some(jar_cookie) = build_native_cookie_header(&cfg.cookies, &parsed_url) {
                        headers.insert("Cookie".to_string(), jar_cookie);
                    }
                }

                let body_is_b64 = parsed.get("bodyIsBase64").and_then(|v| v.as_bool()).unwrap_or(false);
                let body_bytes: Option<Vec<u8>> = match parsed.get("body").and_then(|v| v.as_str()) {
                    Some(s) if body_is_b64 => match crate::crypto::base64_decode(s) {
                        Ok(b) => Some(b),
                        Err(_) => return NativeEffectOutcome::Escalated { req: effect_req, set_cookies: Vec::new() },
                    },
                    Some(s) => Some(s.as_bytes().to_vec()),
                    None => None,
                };
                if let Some(ref b) = body_bytes {
                    if b.len() > 4 * 1024 * 1024 {
                        return NativeEffectOutcome::Escalated { req: effect_req, set_cookies: Vec::new() };
                    }
                }
                let is_binary = parsed
                    .get("responseType")
                    .and_then(|v| v.as_str())
                    .map(|s| s.eq_ignore_ascii_case("bytes"))
                    .unwrap_or(false);

                let _permit = match sem_c.acquire().await {
                    Ok(p) => p,
                    Err(_) => return NativeEffectOutcome::Escalated { req: effect_req, set_cookies: Vec::new() },
                };

                let native_req = NativeHttpRequest {
                    method: method.clone(),
                    url: raw_url.to_string(),
                    headers,
                    proxy_url: cfg.proxy_url.clone(),
                    ssrf_mode: if cfg.allow_loopback_for_test {
                        SsrfMode::AllowLoopback
                    } else {
                        SsrfMode::Strict
                    },
                    chrome_emulation: true,
                    auto_decompress: true,
                    discard_body: false,
                    timeout_ms: cfg.http_timeout_ms.clamp(1_000, 120_000),
                    max_body_bytes: cfg.max_response_bytes.clamp(1024, 64 * 1024 * 1024),
                    request_id: 0,
                };

                let (mut meta, mut body_opt, mut set_cookies) = execute_http_with_redirects_async(
                    native_req.clone(),
                    body_bytes.clone(),
                    cfg.max_redirects.clamp(1, 10),
                    token_c.clone(),
                )
                .await;

                // CONSTRAINT: For lightweight 403/503 + Set-Cookie handshake gates on idempotent
                // requests, retry once inside Rust with the new cookies instead of escalating and
                // causing a redundant third HTTP round-trip on the Kotlin host side.
                if meta.ok
                    && !is_binary
                    && !has_explicit_cookie
                    && matches!(method.as_str(), "GET" | "HEAD" | "OPTIONS")
                    && matches!(meta.status, Some(403) | Some(503))
                    && !set_cookies.is_empty()
                {
                    let mut cookie_list = cfg.cookies.clone();
                    let prev_cookie_hdr = build_native_cookie_header(&cookie_list, &parsed_url);
                    for (u, v) in &set_cookies {
                        merge_set_cookie_into_list(&mut cookie_list, u, v);
                    }
                    let next_cookie_hdr = build_native_cookie_header(&cookie_list, &parsed_url);
                    let body_preview = body_opt.as_deref().unwrap_or(&[]);
                    if next_cookie_hdr.is_some()
                        && next_cookie_hdr != prev_cookie_hdr
                        && !is_human_verification_preview(meta.status.unwrap_or(0), &meta.headers, body_preview)
                    {
                        let mut retry_req = native_req;
                        if let Some(ch) = next_cookie_hdr {
                            retry_req.headers.insert("Cookie".to_string(), ch);
                        }
                        let (r_meta, r_body, r_cookies) = execute_http_with_redirects_async(
                            retry_req,
                            body_bytes,
                            cfg.max_redirects.clamp(1, 10),
                            token_c,
                        )
                        .await;
                        if r_meta.ok {
                            meta = r_meta;
                            body_opt = r_body;
                            set_cookies.extend(r_cookies);
                        }
                    }
                }

                if !meta.ok {
                    let kind = meta.error_kind.as_deref().unwrap_or("io");
                    if kind == "cancelled" {
                        return NativeEffectOutcome::Failed {
                            effect_id: effect_req.effect_id,
                            error_json: serde_json::to_string("Plugin call cancelled").unwrap_or_default(),
                        };
                    }
                    if kind == "tls" {
                        return NativeEffectOutcome::Escalated { req: effect_req, set_cookies };
                    }
                    let err_msg = meta.error.unwrap_or_else(|| "Native HTTP failed".to_string());
                    return NativeEffectOutcome::Failed {
                        effect_id: effect_req.effect_id,
                        error_json: serde_json::to_string(&err_msg).unwrap_or_default(),
                    };
                }

                let status = meta.status.unwrap_or(0);
                let body_vec = body_opt.unwrap_or_default();
                if should_escalate_http_to_host(status, &meta.headers, &body_vec) {
                    return NativeEffectOutcome::Escalated { req: effect_req, set_cookies };
                }

                let flat_headers: HashMap<String, String> = meta
                    .headers
                    .into_iter()
                    .map(|(k, vals)| (k, vals.join(", ")))
                    .collect();
                let final_url = meta.final_url.unwrap_or_else(|| raw_url.to_string());

                if is_binary {
                    NativeEffectOutcome::ResolvedBytes {
                        effect_id: effect_req.effect_id,
                        status,
                        final_url,
                        headers_flat: flat_headers,
                        bytes: body_vec,
                        set_cookies,
                    }
                } else {
                    let visited_page = if method == "GET" && (200..300).contains(&status) {
                        flat_headers
                            .iter()
                            .find(|(k, _)| k.eq_ignore_ascii_case("content-type"))
                            .and_then(|(_, ct)| {
                                let norm = ct.split(';').next().unwrap_or("").trim().to_ascii_lowercase();
                                if norm == "text/html" || norm == "application/xhtml+xml" {
                                    Some(NativeVisitedPageRecord {
                                        url: final_url.clone(),
                                        content_type: ct.clone(),
                                    })
                                } else {
                                    None
                                }
                            })
                    } else {
                        None
                    };
                    let body_text = String::from_utf8_lossy(&body_vec).into_owned();
                    let payload = serde_json::json!({
                        "status": status,
                        "body": body_text,
                        "url": final_url,
                        "headers": flat_headers,
                    })
                    .to_string();
                    NativeEffectOutcome::ResolvedText {
                        effect_id: effect_req.effect_id,
                        payload_json: payload,
                        set_cookies,
                        visited_page,
                    }
                }
            });
        }
        join_all(futs).await
    }) {
        Ok(v) => v,
        Err(e) => {
            cancel.cancel();
            cancel_watcher.abort();
            return Err(e);
        }
    };

    cancel.cancel();
    cancel_watcher.abort();

    let mut resumed_any = false;
    let mut escalated: Vec<HostEffectRequest> = Vec::new();

    for outcome in outcomes {
        match outcome {
            NativeEffectOutcome::Escalated { req, set_cookies } => {
                if !set_cookies.is_empty() {
                    let mut st = state.borrow_mut();
                    for (u, v) in set_cookies {
                        merge_set_cookie_into_list(&mut st.net_cfg.cookies, &u, &v);
                        st.native_set_cookies.push(NativeSetCookieRecord { url: u, value: v });
                    }
                }
                escalated.push(req);
            }
            NativeEffectOutcome::ResolvedBytes {
                effect_id,
                status,
                final_url,
                headers_flat,
                bytes,
                set_cookies,
            } => {
                resumed_any = true;
                {
                    let mut st = state.borrow_mut();
                    st.native_http_count = st.native_http_count.saturating_add(1);
                    for (u, v) in set_cookies {
                        merge_set_cookie_into_list(&mut st.net_cfg.cookies, &u, &v);
                        st.native_set_cookies.push(NativeSetCookieRecord { url: u, value: v });
                    }
                }
                let headers_json = serde_json::to_string(&headers_flat).unwrap_or_else(|_| "{}".to_string());
                state.borrow_mut().active_call_id = call_id;
                ctx.with(|c| -> Result<(), String> {
                    let ab = ArrayBuffer::new_copy(c.clone(), &bytes)
                        .catch(&c)
                        .map_err(|e| format!("Create ArrayBuffer failed: {}", e))?;
                    let resume_fn: Function = c
                        .globals()
                        .get("__gamanga_resume_effect_bytes")
                        .catch(&c)
                        .map_err(|e| format!("Missing __gamanga_resume_effect_bytes: {}", e))?;
                    resume_fn
                        .call::<_, bool>((effect_id as f64, status as i32, final_url.as_str(), headers_json.as_str(), ab))
                        .catch(&c)
                        .map_err(|e| format!("JS resume bytes error: {}", e))?;
                    Ok(())
                })?;
            }
            NativeEffectOutcome::ResolvedText {
                effect_id,
                payload_json,
                set_cookies,
                visited_page,
            } => {
                resumed_any = true;
                {
                    let mut st = state.borrow_mut();
                    st.native_http_count = st.native_http_count.saturating_add(1);
                    for (u, v) in set_cookies {
                        merge_set_cookie_into_list(&mut st.net_cfg.cookies, &u, &v);
                        st.native_set_cookies.push(NativeSetCookieRecord { url: u, value: v });
                    }
                    if let Some(vp) = visited_page {
                        st.native_visited_pages.push(vp);
                    }
                }
                state.borrow_mut().active_call_id = call_id;
                ctx.with(|c| -> Result<(), String> {
                    let resume_fn: Function = c
                        .globals()
                        .get("__gamanga_resume_effect")
                        .catch(&c)
                        .map_err(|e| format!("Missing resume driver: {}", e))?;
                    resume_fn
                        .call::<_, bool>((effect_id as f64, true, payload_json.as_str()))
                        .catch(&c)
                        .map_err(|e| format!("JS resume error: {}", e))?;
                    Ok(())
                })?;
            }
            NativeEffectOutcome::Failed {
                effect_id,
                error_json,
            } => {
                resumed_any = true;
                {
                    let mut st = state.borrow_mut();
                    st.native_http_count = st.native_http_count.saturating_add(1);
                    st.active_call_id = call_id;
                }
                ctx.with(|c| -> Result<(), String> {
                    let resume_fn: Function = c
                        .globals()
                        .get("__gamanga_resume_effect")
                        .catch(&c)
                        .map_err(|e| format!("Missing resume driver: {}", e))?;
                    resume_fn
                        .call::<_, bool>((effect_id as f64, false, error_json.as_str()))
                        .catch(&c)
                        .map_err(|e| format!("JS resume error: {}", e))?;
                    Ok(())
                })?;
            }
        }
    }

    if !escalated.is_empty() {
        let mut st = state.borrow_mut();
        // CONSTRAINT: Once any request escalates (e.g. 403/429/503/WAF/TLS), disable native
        // batching for the remainder of this call so subsequent requests route through Kotlin
        // SourceGuardRegistry and RateLimiterRegistry.
        st.net_cfg.enabled = false;
        for req in escalated.into_iter().rev() {
            st.pending_effects.push_front(req);
        }
    }

    Ok(resumed_any)
}

fn attach_native_net_metadata(
    poll_str: String,
    set_cookies: Vec<NativeSetCookieRecord>,
    visited_pages: Vec<NativeVisitedPageRecord>,
) -> String {
    if set_cookies.is_empty() && visited_pages.is_empty() {
        return poll_str;
    }
    let Ok(mut val) = serde_json::from_str::<serde_json::Value>(&poll_str) else {
        return poll_str;
    };
    if let Some(obj) = val.as_object_mut() {
        if !set_cookies.is_empty() {
            if let Ok(sc_val) = serde_json::to_value(set_cookies) {
                obj.insert("nativeSetCookies".to_string(), sc_val);
            }
        }
        if !visited_pages.is_empty() {
            if let Ok(vp_val) = serde_json::to_value(visited_pages) {
                obj.insert("nativeVisitedPages".to_string(), vp_val);
            }
        }
        return serde_json::to_string(&val).unwrap_or(poll_str);
    }
    poll_str
}

fn drain_and_poll(
    rt: &Runtime,
    ctx: &Context,
    state: &Rc<RefCell<WorkerState>>,
    call_id: u64,
) -> StepResponse {
    loop {
        if rt.is_job_pending() {
            let drain_res = ctx.with(|c| {
                c.drain_jobs()
                    .map_err(|e| format!("JS job drain error: {:?}", e))
            });
            if let Err(e) = drain_res {
                cleanup_call(ctx, state, call_id, &e);
                return StepResponse::err(e);
            }
            if rt.is_job_pending() {
                let msg = "Microtask queue did not drain cleanly".to_string();
                cleanup_call(ctx, state, call_id, &msg);
                return StepResponse::err(msg);
            }
        }

        let poll_json = ctx.with(|ctx| -> Result<String, String> {
            let poll_fn: Function = ctx
                .globals()
                .get("__gamanga_poll_call")
                .catch(&ctx)
                .map_err(|e| format!("Missing poll driver: {}", e))?;
            poll_fn
                .call::<_, String>((call_id as f64,))
                .catch(&ctx)
                .map_err(|e| format!("JS poll error: {}", e))
        });

        let poll_str = match poll_json {
            Ok(s) => s,
            Err(e) => {
                cleanup_call(ctx, state, call_id, &e);
                return StepResponse::err(e);
            }
        };

        if !poll_str.is_empty() {
            // CONSTRAINT: Do not abort remaining pending effects on normal call completion;
            // plugins may cache shared load-time or background Promises awaited by later calls.
            let (should_gc, set_cookies, visited_pages) = {
                let mut st = state.borrow_mut();
                let disposed = st.html_store.dispose_for_call(call_id);
                if st.active_call_id == call_id {
                    st.active_call_id = 0;
                }
                let cookies = std::mem::take(&mut st.native_set_cookies);
                let visited = std::mem::take(&mut st.native_visited_pages);
                st.calls_since_gc = st.calls_since_gc.saturating_add(1);
                let gc = if disposed > 0 || st.calls_since_gc >= CALLS_PER_GC {
                    st.calls_since_gc = 0;
                    true
                } else {
                    false
                };
                (gc, cookies, visited)
            };
            if should_gc {
                rt.run_gc();
            }
            return StepResponse::raw_json(attach_native_net_metadata(
                poll_str,
                set_cookies,
                visited_pages,
            ));
        }

        match try_run_native_http_batch(ctx, state, call_id) {
            Ok(true) => continue,
            Ok(false) => {}
            Err(e) => {
                cleanup_call(ctx, state, call_id, &e);
                return StepResponse::err(e);
            }
        }

        {
            let (effect_opt, cookies, visited) = {
                let mut st = state.borrow_mut();
                let popped = if let Some(pos) = st.pending_effects.iter().position(|r| r.call_id == call_id) {
                    st.pending_effects.remove(pos)
                } else if let Some(pos) = st.pending_effects.iter().position(|r| r.call_id == 0) {
                    // CONSTRAINT: Only drive load-time (call_id == 0) pending effects across calls so stale
                    // effects from unrelated failed/cancelled calls never pollute subsequent calls.
                    st.pending_effects.remove(pos)
                } else {
                    None
                };
                if popped.is_some() {
                    (
                        popped,
                        std::mem::take(&mut st.native_set_cookies),
                        std::mem::take(&mut st.native_visited_pages),
                    )
                } else {
                    (None, Vec::new(), Vec::new())
                }
            };
            if let Some(req) = effect_opt {
                let resp = StepResponse::effect(call_id, req);
                return StepResponse::raw_json(attach_native_net_metadata(
                    resp.into_json_string(),
                    cookies,
                    visited,
                ));
            }
        }

        cleanup_call(ctx, state, call_id, "Promise unresolved");
        return StepResponse::err("Promise remained unresolved without any pending host effect");
    }
}

fn to_js_err(ctx: &rquickjs::Ctx<'_>, msg: String) -> rquickjs::Error {
    ctx.throw(
        rquickjs::String::from_str(ctx.clone(), &msg)
            .map(rquickjs::Value::from)
            .unwrap_or_else(|_| rquickjs::Value::new_null(ctx.clone())),
    )
}

fn checked_node_idx(ctx: &rquickjs::Ctx<'_>, node_idx: i32) -> rquickjs::Result<usize> {
    usize::try_from(node_idx)
        .map_err(|_| to_js_err(ctx, format!("Invalid negative node index: {}", node_idx)))
}

fn extract_bytes<'js>(ctx: &rquickjs::Ctx<'js>, val: Value<'js>) -> rquickjs::Result<Vec<u8>> {
    if val.is_null() || val.is_undefined() {
        return Ok(Vec::new());
    }
    if let Some(s) = val.as_string() {
        return Ok(s.to_string()?.into_bytes());
    }
    if let Ok(ta) = TypedArray::<u8>::from_value(val.clone()) {
        // SAFETY: QuickJS worker thread is single-threaded and no JS executes while copying the slice.
        if let Some(slice) = unsafe { ta.as_bytes() } {
            return Ok(slice.to_vec());
        }
        return Err(to_js_err(ctx, "Detached Uint8Array buffer".to_string()));
    }
    if let Some(ab) = ArrayBuffer::from_value(val) {
        // SAFETY: QuickJS worker thread is single-threaded and no JS executes while copying the slice.
        if let Some(slice) = unsafe { ab.as_bytes() } {
            return Ok(slice.to_vec());
        }
        return Err(to_js_err(ctx, "Detached ArrayBuffer".to_string()));
    }
    Err(to_js_err(
        ctx,
        "Expected string, Uint8Array, or ArrayBuffer".to_string(),
    ))
}

fn to_array_buffer<'js>(
    ctx: &rquickjs::Ctx<'js>,
    bytes: Vec<u8>,
) -> rquickjs::Result<ArrayBuffer<'js>> {
    ArrayBuffer::new_copy(ctx.clone(), &bytes)
}

fn parse_pkcs7_padding(opt: Opt<String>) -> bool {
    match opt.0 {
        None => true,
        Some(s) => {
            let norm = s.trim().to_ascii_lowercase();
            !(norm == "nopadding" || norm == "none" || norm == "no")
        }
    }
}

fn install_native_bindings<'js>(
    ctx: &rquickjs::Ctx<'js>,
    state: Rc<RefCell<WorkerState>>,
) -> Result<(), String> {
    let globals = ctx.globals();

    // Host effect enqueue
    {
        let st = Rc::clone(&state);
        let f = Function::new(
            ctx.clone(),
            move |ctx: rquickjs::Ctx<'_>, kind: String, payload_json: String| -> rquickjs::Result<f64> {
                let mut s = st.borrow_mut();
                if s.pending_effects.len() >= s.max_pending_effects {
                    return Err(to_js_err(
                        &ctx,
                        format!(
                            "Too many pending host effects (limit {})",
                            s.max_pending_effects
                        ),
                    ));
                }
                let id = s.next_effect_id;
                s.next_effect_id = s.next_effect_id.wrapping_add(1).max(1);
                let call_id = s.active_call_id;
                s.pending_effects.push_back(HostEffectRequest {
                    call_id,
                    effect_id: id,
                    kind,
                    payload_json,
                });
                Ok(id as f64)
            },
        )
        .map_err(|e| format!("Bind __native_enqueue_effect failed: {}", e))?;
        globals
            .set("__native_enqueue_effect", f)
            .map_err(|e| format!("Set __native_enqueue_effect failed: {}", e))?;
    }
    {
        let st = Rc::clone(&state);
        let f = Function::new(
            ctx.clone(),
            move |effect_id: f64| -> bool {
                let target = effect_id as u64;
                let mut s = st.borrow_mut();
                if let Some(pos) = s.pending_effects.iter().position(|r| r.effect_id == target) {
                    s.pending_effects.remove(pos);
                    return true;
                }
                false
            },
        )
        .map_err(|e| format!("Bind __native_cancel_effect failed: {}", e))?;
        globals
            .set("__native_cancel_effect", f)
            .map_err(|e| format!("Set __native_cancel_effect failed: {}", e))?;
    }

    // Base64 / UTF-8 / Hex / Hash / HMAC / AES / Gzip
    let set_fn = |name: &str, f: Function<'js>| -> Result<(), String> {
        globals
            .set(name, f)
            .map_err(|e| format!("Set {} failed: {}", name, e))
    };

    set_fn(
        "__native_utf8_encode",
        Function::new(ctx.clone(), |ctx: rquickjs::Ctx<'js>, s: String| {
            to_array_buffer(&ctx, s.into_bytes())
        })
        .map_err(|e| e.to_string())?,
    )?;
    set_fn(
        "__native_utf8_decode",
        Function::new(ctx.clone(), |ctx: rquickjs::Ctx<'js>, val: Value<'js>| {
            let bytes = extract_bytes(&ctx, val)?;
            Ok::<String, rquickjs::Error>(String::from_utf8_lossy(&bytes).into_owned())
        })
        .map_err(|e| e.to_string())?,
    )?;
    set_fn(
        "__native_gbk_encode",
        Function::new(ctx.clone(), |ctx: rquickjs::Ctx<'js>, s: String| {
            to_array_buffer(&ctx, crypto::gbk_encode(&s))
        })
        .map_err(|e| e.to_string())?,
    )?;
    set_fn(
        "__native_gbk_decode",
        Function::new(ctx.clone(), |ctx: rquickjs::Ctx<'js>, val: Value<'js>| {
            let bytes = extract_bytes(&ctx, val)?;
            Ok::<String, rquickjs::Error>(crypto::gbk_decode(&bytes))
        })
        .map_err(|e| e.to_string())?,
    )?;
    set_fn(
        "__native_b64_encode",
        Function::new(ctx.clone(), |ctx: rquickjs::Ctx<'js>, val: Value<'js>| {
            let bytes = extract_bytes(&ctx, val)?;
            Ok::<String, rquickjs::Error>(crypto::base64_encode(&bytes))
        })
        .map_err(|e| e.to_string())?,
    )?;
    set_fn(
        "__native_b64_decode",
        Function::new(ctx.clone(), |ctx: rquickjs::Ctx<'js>, s: String| {
            let bytes = crypto::base64_decode(&s).map_err(|e| to_js_err(&ctx, e))?;
            to_array_buffer(&ctx, bytes)
        })
        .map_err(|e| e.to_string())?,
    )?;
    set_fn(
        "__native_hex_encode",
        Function::new(ctx.clone(), |ctx: rquickjs::Ctx<'js>, val: Value<'js>| {
            let bytes = extract_bytes(&ctx, val)?;
            Ok::<String, rquickjs::Error>(crypto::hex_encode(&bytes))
        })
        .map_err(|e| e.to_string())?,
    )?;
    set_fn(
        "__native_hex_decode",
        Function::new(ctx.clone(), |ctx: rquickjs::Ctx<'js>, hex_str: String| {
            let bytes = crypto::hex_decode(&hex_str).map_err(|e| to_js_err(&ctx, e))?;
            to_array_buffer(&ctx, bytes)
        })
        .map_err(|e| e.to_string())?,
    )?;
    set_fn(
        "__native_hash_bytes",
        Function::new(
            ctx.clone(),
            |ctx: rquickjs::Ctx<'js>, algo: String, val: Value<'js>| {
                let bytes = extract_bytes(&ctx, val)?;
                let digest = crypto::hash_bytes(&algo, &bytes).map_err(|e| to_js_err(&ctx, e))?;
                to_array_buffer(&ctx, digest)
            },
        )
        .map_err(|e| e.to_string())?,
    )?;
    set_fn(
        "__native_hmac_bytes",
        Function::new(
            ctx.clone(),
            |ctx: rquickjs::Ctx<'js>, algo: String, key_val: Value<'js>, data_val: Value<'js>| {
                let key = extract_bytes(&ctx, key_val)?;
                let data = extract_bytes(&ctx, data_val)?;
                let mac = crypto::hmac_bytes(&algo, &key, &data).map_err(|e| to_js_err(&ctx, e))?;
                to_array_buffer(&ctx, mac)
            },
        )
        .map_err(|e| e.to_string())?,
    )?;
    set_fn(
        "__native_hmac_hex",
        Function::new(
            ctx.clone(),
            |ctx: rquickjs::Ctx<'js>, algo: String, key_val: Value<'js>, data_val: Value<'js>| {
                let key = extract_bytes(&ctx, key_val)?;
                let data = extract_bytes(&ctx, data_val)?;
                let mac = crypto::hmac_bytes(&algo, &key, &data).map_err(|e| to_js_err(&ctx, e))?;
                Ok::<String, rquickjs::Error>(crypto::hex_encode(&mac))
            },
        )
        .map_err(|e| e.to_string())?,
    )?;
    set_fn(
        "__native_aes_cbc_decrypt",
        Function::new(
            ctx.clone(),
            |ctx: rquickjs::Ctx<'js>, ct_val: Value<'js>, key_val: Value<'js>, iv_val: Value<'js>, padding: Opt<String>| {
                let ct = extract_bytes(&ctx, ct_val)?;
                let key = extract_bytes(&ctx, key_val)?;
                let iv = extract_bytes(&ctx, iv_val)?;
                let pt = crypto::aes_cbc_decrypt_with_padding(&ct, &key, &iv, parse_pkcs7_padding(padding))
                    .map_err(|e| to_js_err(&ctx, e))?;
                to_array_buffer(&ctx, pt)
            },
        )
        .map_err(|e| e.to_string())?,
    )?;
    set_fn(
        "__native_aes_cbc_encrypt",
        Function::new(
            ctx.clone(),
            |ctx: rquickjs::Ctx<'js>, pt_val: Value<'js>, key_val: Value<'js>, iv_val: Value<'js>, padding: Opt<String>| {
                let pt = extract_bytes(&ctx, pt_val)?;
                let key = extract_bytes(&ctx, key_val)?;
                let iv = extract_bytes(&ctx, iv_val)?;
                let ct = crypto::aes_cbc_encrypt_with_padding(&pt, &key, &iv, parse_pkcs7_padding(padding))
                    .map_err(|e| to_js_err(&ctx, e))?;
                to_array_buffer(&ctx, ct)
            },
        )
        .map_err(|e| e.to_string())?,
    )?;
    set_fn(
        "__native_aes_ecb_decrypt",
        Function::new(
            ctx.clone(),
            |ctx: rquickjs::Ctx<'js>, ct_val: Value<'js>, key_val: Value<'js>, padding: Opt<String>| {
                let ct = extract_bytes(&ctx, ct_val)?;
                let key = extract_bytes(&ctx, key_val)?;
                let pt = crypto::aes_ecb_decrypt_with_padding(&ct, &key, parse_pkcs7_padding(padding))
                    .map_err(|e| to_js_err(&ctx, e))?;
                to_array_buffer(&ctx, pt)
            },
        )
        .map_err(|e| e.to_string())?,
    )?;
    set_fn(
        "__native_aes_ecb_encrypt",
        Function::new(
            ctx.clone(),
            |ctx: rquickjs::Ctx<'js>, pt_val: Value<'js>, key_val: Value<'js>, padding: Opt<String>| {
                let pt = extract_bytes(&ctx, pt_val)?;
                let key = extract_bytes(&ctx, key_val)?;
                let ct = crypto::aes_ecb_encrypt_with_padding(&pt, &key, parse_pkcs7_padding(padding))
                    .map_err(|e| to_js_err(&ctx, e))?;
                to_array_buffer(&ctx, ct)
            },
        )
        .map_err(|e| e.to_string())?,
    )?;
    set_fn(
        "__native_aes_cfb_decrypt",
        Function::new(
            ctx.clone(),
            |ctx: rquickjs::Ctx<'js>, ct_val: Value<'js>, key_val: Value<'js>, iv_val: Value<'js>| {
                let ct = extract_bytes(&ctx, ct_val)?;
                let key = extract_bytes(&ctx, key_val)?;
                let iv = extract_bytes(&ctx, iv_val)?;
                let pt = crypto::aes_cfb_decrypt(&ct, &key, &iv).map_err(|e| to_js_err(&ctx, e))?;
                to_array_buffer(&ctx, pt)
            },
        )
        .map_err(|e| e.to_string())?,
    )?;
    set_fn(
        "__native_aes_cfb_encrypt",
        Function::new(
            ctx.clone(),
            |ctx: rquickjs::Ctx<'js>, pt_val: Value<'js>, key_val: Value<'js>, iv_val: Value<'js>| {
                let pt = extract_bytes(&ctx, pt_val)?;
                let key = extract_bytes(&ctx, key_val)?;
                let iv = extract_bytes(&ctx, iv_val)?;
                let ct = crypto::aes_cfb_encrypt(&pt, &key, &iv).map_err(|e| to_js_err(&ctx, e))?;
                to_array_buffer(&ctx, ct)
            },
        )
        .map_err(|e| e.to_string())?,
    )?;
    set_fn(
        "__native_aes_ofb_crypt",
        Function::new(
            ctx.clone(),
            |ctx: rquickjs::Ctx<'js>, data_val: Value<'js>, key_val: Value<'js>, iv_val: Value<'js>| {
                let data = extract_bytes(&ctx, data_val)?;
                let key = extract_bytes(&ctx, key_val)?;
                let iv = extract_bytes(&ctx, iv_val)?;
                let out = crypto::aes_ofb_crypt(&data, &key, &iv).map_err(|e| to_js_err(&ctx, e))?;
                to_array_buffer(&ctx, out)
            },
        )
        .map_err(|e| e.to_string())?,
    )?;
    {
        let st = Rc::clone(&state);
        set_fn(
            "__native_rsa_decrypt",
            Function::new(
                ctx.clone(),
                move |ctx: rquickjs::Ctx<'js>, ct_val: Value<'js>, key_val: Value<'js>| {
                    let ct = extract_bytes(&ctx, ct_val)?;
                    if ct.len() > 512 {
                        return Err(to_js_err(
                            &ctx,
                            "RSA ciphertext exceeds 4096-bit limit".to_string(),
                        ));
                    }
                    let key = extract_bytes(&ctx, key_val)?;
                    if key.len() > 32 * 1024 {
                        return Err(to_js_err(
                            &ctx,
                            "RSA private key exceeds maximum supported size".to_string(),
                        ));
                    }
                    let interrupt = Arc::clone(&st.borrow().interrupt_check);
                    let pt = crypto::rsa_pkcs1_decrypt_interruptible(&ct, &key, &move || interrupt())
                        .map_err(|e| to_js_err(&ctx, e))?;
                    to_array_buffer(&ctx, pt)
                },
            )
            .map_err(|e| e.to_string())?,
        )?;
    }
    set_fn(
        "__native_gzip_compress",
        Function::new(ctx.clone(), |ctx: rquickjs::Ctx<'js>, val: Value<'js>| {
            let bytes = extract_bytes(&ctx, val)?;
            let out = crypto::gzip_compress(&bytes).map_err(|e| to_js_err(&ctx, e))?;
            to_array_buffer(&ctx, out)
        })
        .map_err(|e| e.to_string())?,
    )?;
    {
        let st = Rc::clone(&state);
        set_fn(
            "__native_gzip_decompress",
            Function::new(ctx.clone(), move |ctx: rquickjs::Ctx<'js>, val: Value<'js>| {
                let bytes = extract_bytes(&ctx, val)?;
                let check = Arc::clone(&st.borrow().interrupt_check);
                let out = crypto::gzip_decompress_interruptible(&bytes, check.as_ref())
                    .map_err(|e| to_js_err(&ctx, e))?;
                to_array_buffer(&ctx, out)
            })
            .map_err(|e| e.to_string())?,
        )?;
    }

    // HTML / CSS selector bindings
    {
        let st = Rc::clone(&state);
        set_fn(
            "__native_html_parse",
            Function::new(ctx.clone(), move |ctx: rquickjs::Ctx<'_>, html: String| {
                let check = Arc::clone(&st.borrow().interrupt_check);
                let id = {
                    let mut guard = st.borrow_mut();
                    let owner = guard.active_call_id;
                    guard
                        .html_store
                        .parse_for_call(owner, &html, check.as_ref())
                        .map_err(|e| to_js_err(&ctx, e))?
                };
                Ok::<f64, rquickjs::Error>(id as f64)
            })
            .map_err(|e| e.to_string())?,
        )?;
    }
    {
        let st = Rc::clone(&state);
        set_fn(
            "__native_html_dispose",
            Function::new(ctx.clone(), move |doc_id: f64| {
                st.borrow_mut().html_store.dispose(doc_id as u64);
            })
            .map_err(|e| e.to_string())?,
        )?;
    }
    {
        let st = Rc::clone(&state);
        set_fn(
            "__native_html_query_selector",
            Function::new(
                ctx.clone(),
                move |ctx: rquickjs::Ctx<'_>, doc_id: f64, scope_idx: i32, css: String| {
                    let scope = if scope_idx < 0 {
                        None
                    } else {
                        Some(scope_idx as usize)
                    };
                    let res = st
                        .borrow()
                        .html_store
                        .query_selector(doc_id as u64, scope, &css)
                        .map_err(|e| to_js_err(&ctx, e))?;
                    Ok::<i32, rquickjs::Error>(res.map(|v| v as i32).unwrap_or(-1))
                },
            )
            .map_err(|e| e.to_string())?,
        )?;
    }
    {
        let st = Rc::clone(&state);
        set_fn(
            "__native_html_query_selector_all",
            Function::new(
                ctx.clone(),
                move |ctx: rquickjs::Ctx<'_>, doc_id: f64, scope_idx: i32, css: String| {
                    let scope = if scope_idx < 0 {
                        None
                    } else {
                        Some(scope_idx as usize)
                    };
                    let res = st
                        .borrow()
                        .html_store
                        .query_selector_all(doc_id as u64, scope, &css)
                        .map_err(|e| to_js_err(&ctx, e))?;
                    Ok::<Vec<i32>, rquickjs::Error>(res.into_iter().map(|v| v as i32).collect())
                },
            )
            .map_err(|e| e.to_string())?,
        )?;
    }
    {
        let st = Rc::clone(&state);
        set_fn(
            "__native_html_text",
            Function::new(
                ctx.clone(),
                move |ctx: rquickjs::Ctx<'_>, doc_id: f64, node_idx: i32| {
                    let idx = checked_node_idx(&ctx, node_idx)?;
                    st.borrow()
                        .html_store
                        .text(doc_id as u64, idx)
                        .map_err(|e| to_js_err(&ctx, e))
                },
            )
            .map_err(|e| e.to_string())?,
        )?;
    }
    {
        let st = Rc::clone(&state);
        set_fn(
            "__native_html_inner_html",
            Function::new(
                ctx.clone(),
                move |ctx: rquickjs::Ctx<'_>, doc_id: f64, node_idx: i32| {
                    let idx = checked_node_idx(&ctx, node_idx)?;
                    st.borrow()
                        .html_store
                        .inner_html(doc_id as u64, idx)
                        .map_err(|e| to_js_err(&ctx, e))
                },
            )
            .map_err(|e| e.to_string())?,
        )?;
    }
    {
        let st = Rc::clone(&state);
        set_fn(
            "__native_html_outer_html",
            Function::new(
                ctx.clone(),
                move |ctx: rquickjs::Ctx<'_>, doc_id: f64, node_idx: i32| {
                    let idx = checked_node_idx(&ctx, node_idx)?;
                    st.borrow()
                        .html_store
                        .outer_html(doc_id as u64, idx)
                        .map_err(|e| to_js_err(&ctx, e))
                },
            )
            .map_err(|e| e.to_string())?,
        )?;
    }
    {
        let st = Rc::clone(&state);
        set_fn(
            "__native_html_attr",
            Function::new(
                ctx.clone(),
                move |ctx: rquickjs::Ctx<'_>, doc_id: f64, node_idx: i32, name: String| {
                    let idx = checked_node_idx(&ctx, node_idx)?;
                    st.borrow()
                        .html_store
                        .attr(doc_id as u64, idx, &name)
                        .map_err(|e| to_js_err(&ctx, e))
                },
            )
            .map_err(|e| e.to_string())?,
        )?;
    }
    {
        let st = Rc::clone(&state);
        set_fn(
            "__native_html_attributes",
            Function::new(
                ctx.clone(),
                move |ctx: rquickjs::Ctx<'js>, doc_id: f64, node_idx: i32| {
                    let idx = checked_node_idx(&ctx, node_idx)?;
                    let map = st
                        .borrow()
                        .html_store
                        .attributes(doc_id as u64, idx)
                        .map_err(|e| to_js_err(&ctx, e))?;
                    let obj = Object::new(ctx.clone())?;
                    for (k, v) in map {
                        obj.set(k, v)?;
                    }
                    Ok::<Object<'js>, rquickjs::Error>(obj)
                },
            )
            .map_err(|e| e.to_string())?,
        )?;
    }
    {
        let st = Rc::clone(&state);
        set_fn(
            "__native_html_children",
            Function::new(
                ctx.clone(),
                move |ctx: rquickjs::Ctx<'_>, doc_id: f64, node_idx: i32| {
                    let idx = checked_node_idx(&ctx, node_idx)?;
                    let res = st
                        .borrow()
                        .html_store
                        .children(doc_id as u64, idx)
                        .map_err(|e| to_js_err(&ctx, e))?;
                    Ok::<Vec<i32>, rquickjs::Error>(res.into_iter().map(|v| v as i32).collect())
                },
            )
            .map_err(|e| e.to_string())?,
        )?;
    }
    {
        let st = Rc::clone(&state);
        set_fn(
            "__native_html_nodes",
            Function::new(
                ctx.clone(),
                move |ctx: rquickjs::Ctx<'js>, doc_id: f64, node_idx: i32| {
                    let idx = checked_node_idx(&ctx, node_idx)?;
                    let list = st
                        .borrow()
                        .html_store
                        .nodes(doc_id as u64, idx)
                        .map_err(|e| to_js_err(&ctx, e))?;
                    let arr = Array::new(ctx.clone())?;
                    for (i, item) in list.into_iter().enumerate() {
                        let obj = Object::new(ctx.clone())?;
                        obj.set("node_type", item.node_type)?;
                        obj.set("text", item.text)?;
                        obj.set("element_idx", item.element_idx)?;
                        arr.set(i, obj)?;
                    }
                    Ok::<Array<'js>, rquickjs::Error>(arr)
                },
            )
            .map_err(|e| e.to_string())?,
        )?;
    }
    {
        let st = Rc::clone(&state);
        set_fn(
            "__native_html_local_name",
            Function::new(
                ctx.clone(),
                move |ctx: rquickjs::Ctx<'_>, doc_id: f64, node_idx: i32| {
                    let idx = checked_node_idx(&ctx, node_idx)?;
                    st.borrow()
                        .html_store
                        .local_name(doc_id as u64, idx)
                        .map_err(|e| to_js_err(&ctx, e))
                },
            )
            .map_err(|e| e.to_string())?,
        )?;
    }
    {
        let st = Rc::clone(&state);
        set_fn(
            "__native_html_parent",
            Function::new(
                ctx.clone(),
                move |ctx: rquickjs::Ctx<'_>, doc_id: f64, node_idx: i32| {
                    let idx = checked_node_idx(&ctx, node_idx)?;
                    let res = st
                        .borrow()
                        .html_store
                        .parent(doc_id as u64, idx)
                        .map_err(|e| to_js_err(&ctx, e))?;
                    Ok::<i32, rquickjs::Error>(res.map(|v| v as i32).unwrap_or(-1))
                },
            )
            .map_err(|e| e.to_string())?,
        )?;
    }
    {
        let st = Rc::clone(&state);
        set_fn(
            "__native_html_sibling",
            Function::new(
                ctx.clone(),
                move |ctx: rquickjs::Ctx<'_>, doc_id: f64, node_idx: i32, next: bool| {
                    let idx = checked_node_idx(&ctx, node_idx)?;
                    let res = st
                        .borrow()
                        .html_store
                        .sibling(doc_id as u64, idx, next)
                        .map_err(|e| to_js_err(&ctx, e))?;
                    Ok::<i32, rquickjs::Error>(res.map(|v| v as i32).unwrap_or(-1))
                },
            )
            .map_err(|e| e.to_string())?,
        )?;
    }

    Ok(())
}
