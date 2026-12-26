use futures_util::StreamExt;
use hickory_resolver::TokioResolver;
use http::header::{HeaderMap, HeaderName, HeaderValue, CONTENT_ENCODING, CONTENT_LENGTH, CONTENT_RANGE, CONTENT_TYPE, RANGE};
use http::{Method, StatusCode};
use serde::{Deserialize, Serialize};
use std::collections::{HashMap, VecDeque};
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};
use std::path::{Path, PathBuf};
use std::str::FromStr;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Mutex, OnceLock};
use std::time::{Duration, Instant};
use tokio::io::AsyncWriteExt;
use tokio::runtime::Runtime;
use tokio_util::sync::CancellationToken;
use url::Url;
use wreq::dns::{Addrs, Name, Resolve, Resolving};
use wreq::{Client, Proxy};
use wreq_util::{Emulation, Platform, Profile};

const MAX_CLIENT_POOL_SIZE: usize = 16;
const DEFAULT_CONNECT_TIMEOUT_SECS: u64 = 15;
const DEFAULT_TIMEOUT_MS: u64 = 30_000;
const DEFAULT_IDLE_TIMEOUT_MS: u64 = 30_000;
const DEFAULT_MAX_BODY_BYTES: u64 = 64 * 1024 * 1024;
const MAX_HARD_BODY_BYTES: u64 = 256 * 1024 * 1024;
const MAX_HARD_DOWNLOAD_BYTES: u64 = 4 * 1024 * 1024 * 1024;

const MAX_EARLY_CANCEL_ENTRIES: usize = 1024;

#[derive(Default)]
struct CancelState {
    in_flight: HashMap<u64, CancellationToken>,
    early_cancelled: VecDeque<u64>,
}

static NET_RUNTIME: OnceLock<Result<Runtime, String>> = OnceLock::new();
static HICKORY_RESOLVER: OnceLock<Option<TokioResolver>> = OnceLock::new();
static CLIENT_POOL: OnceLock<Mutex<ClientPool>> = OnceLock::new();
static CANCEL_REGISTRY: OnceLock<Mutex<CancelState>> = OnceLock::new();
static INTERNAL_REQ_ID: AtomicU64 = AtomicU64::new(1_000_000_000_000);

pub fn shared_runtime() -> Result<&'static Runtime, String> {
    match NET_RUNTIME.get_or_init(|| {
        let workers = std::thread::available_parallelism()
            .map(|n| n.get().clamp(4, 8))
            .unwrap_or(4);
        tokio::runtime::Builder::new_multi_thread()
            .worker_threads(workers)
            .thread_name("gamanga-net-rt")
            // CONSTRAINT: BoringSSL/wreq/HTTP2 async state machines can consume hundreds of KiB
            // per nested poll; give runtime workers an 8 MiB stack and always spawn onto them so
            // JVM/FFM caller threads (1 MiB default on Windows) never hit _alloca_probe overflows.
            .thread_stack_size(8 * 1024 * 1024)
            .enable_all()
            .build()
            .map_err(|e| format!("Failed to create tokio runtime: {}", e))
    }) {
        Ok(rt) => Ok(rt),
        Err(e) => Err(e.clone()),
    }
}

/// Executes an async future on the dedicated 8 MiB-stack tokio worker pool instead of the
/// calling thread, preventing native stack overflows across JVM/FFM/upcall call stacks.
pub fn run_on_runtime<F, T>(fut: F) -> Result<T, String>
where
    F: std::future::Future<Output = T> + Send + 'static,
    T: Send + 'static,
{
    let rt = shared_runtime()?;
    let (tx, rx) = std::sync::mpsc::sync_channel(1);
    rt.spawn(Box::pin(async move {
        let out = fut.await;
        let _ = tx.send(out);
    }));
    rx.recv()
        .map_err(|_| "Network runtime task terminated unexpectedly".to_string())
}

fn shared_hickory_resolver() -> Option<&'static TokioResolver> {
    HICKORY_RESOLVER
        .get_or_init(|| TokioResolver::builder_tokio().ok().and_then(|b| b.build().ok()))
        .as_ref()
}

fn cancel_registry() -> &'static Mutex<CancelState> {
    CANCEL_REGISTRY.get_or_init(|| Mutex::new(CancelState::default()))
}

struct CancelGuard {
    request_id: u64,
    registered: bool,
}

impl CancelGuard {
    fn register(request_id: u64) -> (Self, CancellationToken) {
        let token = CancellationToken::new();
        if request_id != 0 {
            let mut st = cancel_registry().lock().unwrap_or_else(|e| e.into_inner());
            if let Some(pos) = st.early_cancelled.iter().position(|&id| id == request_id) {
                st.early_cancelled.remove(pos);
                token.cancel();
                return (
                    Self {
                        request_id: 0,
                        registered: false,
                    },
                    token,
                );
            }
            st.in_flight.insert(request_id, token.clone());
            (
                Self {
                    request_id,
                    registered: true,
                },
                token,
            )
        } else {
            (
                Self {
                    request_id: 0,
                    registered: false,
                },
                token,
            )
        }
    }
}

impl Drop for CancelGuard {
    fn drop(&mut self) {
        if self.registered {
            let mut st = cancel_registry().lock().unwrap_or_else(|e| e.into_inner());
            st.in_flight.remove(&self.request_id);
        }
    }
}

pub fn cancel_request(request_id: u64) -> bool {
    if request_id == 0 {
        return false;
    }
    let token = {
        let mut st = cancel_registry().lock().unwrap_or_else(|e| e.into_inner());
        if let Some(t) = st.in_flight.get(&request_id) {
            Some(t.clone())
        } else {
            // CONSTRAINT: Remember cancellations arriving before CancelGuard::register runs so
            // pre-flight coroutine cancellations are never dropped into a timeout wait.
            if !st.early_cancelled.contains(&request_id) {
                if st.early_cancelled.len() >= MAX_EARLY_CANCEL_ENTRIES {
                    st.early_cancelled.pop_front();
                }
                st.early_cancelled.push_back(request_id);
            }
            None
        }
    };
    if let Some(t) = token {
        t.cancel();
        true
    } else {
        true
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Deserialize, Serialize, Default)]
#[serde(rename_all = "snake_case")]
pub enum SsrfMode {
    #[default]
    None,
    Strict,
    AllowLoopback,
}

#[derive(Debug, Clone, Deserialize)]
pub struct NativeHttpRequest {
    #[serde(default = "default_get")]
    pub method: String,
    pub url: String,
    #[serde(default)]
    pub headers: HashMap<String, String>,
    #[serde(default)]
    pub proxy_url: Option<String>,
    #[serde(default)]
    pub ssrf_mode: SsrfMode,
    #[serde(default = "default_true")]
    pub chrome_emulation: bool,
    #[serde(default = "default_true")]
    pub auto_decompress: bool,
    #[serde(default)]
    pub discard_body: bool,
    #[serde(default = "default_timeout_ms")]
    pub timeout_ms: u64,
    #[serde(default = "default_max_body_bytes")]
    pub max_body_bytes: u64,
    #[serde(default)]
    pub request_id: u64,
}

fn default_get() -> String {
    "GET".to_string()
}

fn default_true() -> bool {
    true
}

fn default_timeout_ms() -> u64 {
    DEFAULT_TIMEOUT_MS
}

fn default_max_body_bytes() -> u64 {
    DEFAULT_MAX_BODY_BYTES
}

#[derive(Debug, Clone, Serialize)]
pub struct NativeHttpResponseMeta {
    pub ok: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub status: Option<u16>,
    #[serde(default)]
    pub headers: HashMap<String, Vec<String>>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub final_url: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub body_len: Option<u64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error_kind: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
    #[serde(default)]
    pub protocol: String,
}

impl NativeHttpResponseMeta {
    pub fn err(kind: &str, msg: impl Into<String>) -> Self {
        Self {
            ok: false,
            status: None,
            headers: HashMap::new(),
            final_url: None,
            body_len: None,
            error_kind: Some(kind.to_string()),
            error: Some(msg.into()),
            protocol: String::new(),
        }
    }
}

#[derive(Debug, Clone, Deserialize)]
pub struct NativeDownloadRequest {
    pub url: String,
    #[serde(default)]
    pub headers: HashMap<String, String>,
    #[serde(default)]
    pub proxy_url: Option<String>,
    #[serde(default)]
    pub ssrf_mode: SsrfMode,
    #[serde(default = "default_true")]
    pub chrome_emulation: bool,
    pub target_path: String,
    #[serde(default)]
    pub part_path: Option<String>,
    #[serde(default = "default_true")]
    pub resume: bool,
    #[serde(default = "default_max_body_bytes")]
    pub max_bytes: u64,
    #[serde(default = "default_timeout_ms")]
    pub timeout_ms: u64,
    #[serde(default = "default_idle_timeout_ms")]
    pub idle_timeout_ms: u64,
    #[serde(default = "default_true")]
    pub verify_image_magic: bool,
    #[serde(default)]
    pub keep_part_on_error: bool,
    #[serde(default)]
    pub request_id: u64,
}

fn default_idle_timeout_ms() -> u64 {
    DEFAULT_IDLE_TIMEOUT_MS
}

#[derive(Debug, Clone, Serialize)]
pub struct NativeDownloadResponse {
    pub ok: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub status: Option<u16>,
    #[serde(default)]
    pub headers: HashMap<String, Vec<String>>,
    #[serde(default)]
    pub bytes_written: u64,
    #[serde(default)]
    pub resumed_from: u64,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error_kind: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}

impl NativeDownloadResponse {
    fn err(kind: &str, status: Option<u16>, headers: HashMap<String, Vec<String>>, msg: impl Into<String>) -> Self {
        Self {
            ok: false,
            status,
            headers,
            bytes_written: 0,
            resumed_from: 0,
            error_kind: Some(kind.to_string()),
            error: Some(msg.into()),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Hash)]
struct ClientKey {
    proxy_url: Option<String>,
    ssrf_mode: SsrfMode,
    chrome_emulation: bool,
    auto_decompress: bool,
}

struct ClientPool {
    map: HashMap<ClientKey, Client>,
    order: VecDeque<ClientKey>,
}

impl ClientPool {
    fn new() -> Self {
        Self {
            map: HashMap::new(),
            order: VecDeque::new(),
        }
    }

    fn get_or_build(&mut self, key: ClientKey) -> Result<Client, String> {
        if let Some(c) = self.map.get(&key).cloned() {
            if let Some(pos) = self.order.iter().position(|k| k == &key) {
                self.order.remove(pos);
                self.order.push_back(key);
            }
            return Ok(c);
        }
        let client = build_wreq_client(&key)?;
        if self.map.len() >= MAX_CLIENT_POOL_SIZE {
            if let Some(oldest) = self.order.pop_front() {
                self.map.remove(&oldest);
            }
        }
        self.order.push_back(key.clone());
        self.map.insert(key, client.clone());
        Ok(client)
    }
}

fn client_pool() -> &'static Mutex<ClientPool> {
    CLIENT_POOL.get_or_init(|| Mutex::new(ClientPool::new()))
}

fn normalize_proxy_url(raw: &str) -> Result<String, String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Err("Empty proxy URL".to_string());
    }
    let lowered = trimmed.to_ascii_lowercase();
    if lowered.starts_with("socks5://") {
        return Ok(format!("socks5h://{}", &trimmed[9..]));
    }
    if lowered.starts_with("socks://") {
        return Ok(format!("socks5h://{}", &trimmed[8..]));
    }
    Ok(trimmed.to_string())
}

fn build_wreq_client(key: &ClientKey) -> Result<Client, String> {
    let mut builder = Client::builder()
        .redirect(wreq::redirect::Policy::none())
        .connect_timeout(Duration::from_secs(DEFAULT_CONNECT_TIMEOUT_SECS))
        .pool_max_idle_per_host(16)
        .gzip(key.auto_decompress)
        .brotli(key.auto_decompress)
        .zstd(key.auto_decompress)
        .deflate(key.auto_decompress);

    if key.chrome_emulation {
        // CONSTRAINT: Keep headers(false) so browser TLS/HTTP2 fingerprints apply without clobbering caller headers.
        let emu = Emulation::builder()
            .profile(Profile::Chrome136)
            .platform(Platform::Windows)
            .http2(true)
            .headers(false)
            .build();
        builder = builder.emulation(emu);
    }

    if let Some(proxy_raw) = &key.proxy_url {
        let normalized = normalize_proxy_url(proxy_raw)?;
        let proxy = Proxy::all(&normalized).map_err(|e| format!("Invalid proxy URL: {}", e))?;
        builder = builder.proxy(proxy);
    } else {
        builder = builder.no_proxy();
        if key.ssrf_mode != SsrfMode::None {
            let resolver = SsrfSafeResolver {
                allow_loopback: key.ssrf_mode == SsrfMode::AllowLoopback,
            };
            builder = builder.dns_resolver(resolver);
        }
    }

    builder.build().map_err(|e| format!("Failed to build HTTP client: {}", e))
}

fn get_client(
    proxy_url: Option<&str>,
    ssrf_mode: SsrfMode,
    chrome_emulation: bool,
    auto_decompress: bool,
) -> Result<Client, String> {
    let normalized_proxy = match proxy_url.map(str::trim).filter(|s| !s.is_empty()) {
        Some(p) => Some(normalize_proxy_url(p)?),
        None => None,
    };
    let key = ClientKey {
        proxy_url: normalized_proxy,
        ssrf_mode,
        chrome_emulation,
        auto_decompress,
    };
    let mut pool = client_pool().lock().unwrap_or_else(|e| e.into_inner());
    pool.get_or_build(key)
}

pub fn is_forbidden_domain(host: &str, allow_loopback: bool) -> bool {
    let h = host.trim().trim_end_matches('.').to_ascii_lowercase();
    if h.is_empty() {
        return true;
    }
    if h == "localhost" || h.ends_with(".localhost") || h.ends_with(".local") || h.ends_with(".internal") {
        return !allow_loopback;
    }
    false
}

pub fn is_forbidden_ip(ip: IpAddr, allow_loopback: bool) -> bool {
    match ip {
        IpAddr::V4(v4) => is_forbidden_ipv4(v4, allow_loopback),
        IpAddr::V6(v6) => is_forbidden_ipv6(v6, allow_loopback),
    }
}

fn is_forbidden_ipv4(ip: Ipv4Addr, allow_loopback: bool) -> bool {
    let o = ip.octets();
    let a = o[0];
    let b = o[1];
    let c = o[2];
    if a == 0 {
        return true;
    }
    if a == 127 {
        return !allow_loopback;
    }
    if a == 10 {
        return true;
    }
    if a == 100 && (64..=127).contains(&b) {
        return true; // CGNAT 100.64.0.0/10
    }
    if a == 169 && b == 254 {
        return true; // link-local / cloud metadata
    }
    if a == 172 && (16..=31).contains(&b) {
        return true;
    }
    if a == 192 && b == 0 && (c == 0 || c == 2) {
        return true;
    }
    if a == 192 && b == 168 {
        return true;
    }
    if a == 198 && (b == 18 || b == 19) {
        return true;
    }
    if a == 198 && b == 51 && c == 100 {
        return true;
    }
    if a == 203 && b == 0 && c == 113 {
        return true;
    }
    if a >= 224 {
        return true; // multicast + reserved + broadcast
    }
    false
}

fn is_forbidden_ipv6(ip: Ipv6Addr, allow_loopback: bool) -> bool {
    if ip.is_unspecified() {
        return true;
    }
    if ip.is_loopback() {
        return !allow_loopback;
    }
    if let Some(mapped) = ip.to_ipv4_mapped() {
        return is_forbidden_ipv4(mapped, allow_loopback);
    }
    let segs = ip.segments();
    // IPv4-compatible deprecated ::a.b.c.d
    if segs[0..6] == [0, 0, 0, 0, 0, 0] {
        return is_forbidden_ipv4(Ipv4Addr::from(((segs[6] as u32) << 16) | (segs[7] as u32)), allow_loopback);
    }
    // NAT64 64:ff9b::/96 and 64:ff9b:1::/48
    if segs[0] == 0x0064 && segs[1] == 0xff9b {
        return true;
    }
    // Discard-Only 0100::/64
    if segs[0] == 0x0100 && segs[1] == 0 && segs[2] == 0 && segs[3] == 0 {
        return true;
    }
    // Documentation 2001:db8::/32 & Teredo 2001::/32
    if segs[0] == 0x2001 && (segs[1] == 0x0db8 || segs[1] == 0x0000) {
        return true;
    }
    // 6to4 2002::/16
    if segs[0] == 0x2002 {
        return true;
    }
    // Unique local fc00::/7
    if (segs[0] & 0xfe00) == 0xfc00 {
        return true;
    }
    // Link-local fe80::/10
    if (segs[0] & 0xffc0) == 0xfe80 {
        return true;
    }
    // Multicast ff00::/8
    if (segs[0] & 0xff00) == 0xff00 {
        return true;
    }
    false
}

fn validate_url_syntax(raw_url: &str, ssrf_mode: SsrfMode) -> Result<Url, (String, String)> {
    let trimmed = raw_url.trim();
    if trimmed.is_empty() {
        return Err(("ssrf".to_string(), "URL is empty".to_string()));
    }
    let parsed = Url::parse(trimmed).map_err(|e| ("ssrf".to_string(), format!("Invalid URL: {}", e)))?;
    let scheme = parsed.scheme();
    if scheme != "http" && scheme != "https" {
        return Err(("ssrf".to_string(), format!("Disallowed URL scheme: {}", scheme)));
    }
    if ssrf_mode != SsrfMode::None && (!parsed.username().is_empty() || parsed.password().is_some()) {
        return Err(("ssrf".to_string(), "Embedded URL credentials are forbidden".to_string()));
    }
    let host_str = parsed
        .host_str()
        .map(|s| s.trim_matches(|c| c == '[' || c == ']').trim_end_matches('.'))
        .filter(|s| !s.is_empty())
        .ok_or_else(|| ("ssrf".to_string(), "URL is missing a valid host".to_string()))?;

    if ssrf_mode != SsrfMode::None {
        let allow_loopback = ssrf_mode == SsrfMode::AllowLoopback;
        if is_forbidden_domain(host_str, allow_loopback) {
            return Err(("ssrf".to_string(), format!("SSRF_BLOCKED: forbidden domain {}", host_str)));
        }
        if let Ok(ip) = IpAddr::from_str(host_str) {
            if is_forbidden_ip(ip, allow_loopback) {
                return Err(("ssrf".to_string(), format!("SSRF_BLOCKED: forbidden IP {}", ip)));
            }
        }
    }
    Ok(parsed)
}

#[derive(Clone)]
struct SsrfSafeResolver {
    allow_loopback: bool,
}

impl Resolve for SsrfSafeResolver {
    fn resolve(&self, name: Name) -> Resolving {
        let allow_loopback = self.allow_loopback;
        Box::pin(async move {
            let host = name.as_str().trim().trim_matches(|c| c == '[' || c == ']').trim_end_matches('.');
            if is_forbidden_domain(host, allow_loopback) {
                return Err(Box::new(std::io::Error::new(
                    std::io::ErrorKind::PermissionDenied,
                    format!("SSRF_BLOCKED: forbidden domain {}", host),
                )) as Box<dyn std::error::Error + Send + Sync>);
            }
            if let Ok(ip) = IpAddr::from_str(host) {
                if is_forbidden_ip(ip, allow_loopback) {
                    return Err(Box::new(std::io::Error::new(
                        std::io::ErrorKind::PermissionDenied,
                        format!("SSRF_BLOCKED: forbidden IP {}", ip),
                    )) as Box<dyn std::error::Error + Send + Sync>);
                }
                let addrs: Addrs = Box::new(std::iter::once(SocketAddr::new(ip, 0)));
                return Ok(addrs);
            }

            let ips: Vec<IpAddr> = if let Some(resolver) = shared_hickory_resolver() {
                match resolver.lookup_ip(host).await {
                    Ok(lookup) => lookup.iter().collect(),
                    Err(e) => {
                        return Err(Box::new(std::io::Error::new(
                            std::io::ErrorKind::NotFound,
                            format!("DNS lookup failed for {}: {}", host, e),
                        )) as Box<dyn std::error::Error + Send + Sync>);
                    }
                }
            } else {
                tokio::net::lookup_host((host, 0u16))
                    .await
                    .map_err(|e| {
                        Box::new(std::io::Error::new(
                            std::io::ErrorKind::NotFound,
                            format!("DNS lookup failed for {}: {}", host, e),
                        )) as Box<dyn std::error::Error + Send + Sync>
                    })?
                    .map(|sa| sa.ip())
                    .collect()
            };

            if ips.is_empty() {
                return Err(Box::new(std::io::Error::new(
                    std::io::ErrorKind::NotFound,
                    format!("DNS returned no addresses for {}", host),
                )) as Box<dyn std::error::Error + Send + Sync>);
            }

            // CONSTRAINT: Reject the entire lookup if any returned IP hits a restricted range,
            // binding the verified SocketAddrs atomically before TCP connect to prevent DNS rebinding.
            for ip in &ips {
                if is_forbidden_ip(*ip, allow_loopback) {
                    return Err(Box::new(std::io::Error::new(
                        std::io::ErrorKind::PermissionDenied,
                        format!("SSRF_BLOCKED: {} resolved to forbidden IP {}", host, ip),
                    )) as Box<dyn std::error::Error + Send + Sync>);
                }
            }

            let addrs: Vec<SocketAddr> = ips.into_iter().map(|ip| SocketAddr::new(ip, 0)).collect();
            let iter: Addrs = Box::new(addrs.into_iter());
            Ok(iter)
        })
    }
}

fn has_control_chars(s: &str) -> bool {
    s.bytes().any(|b| b < 0x20 || b == 0x7f)
}

pub(crate) fn is_restricted_header(lower_name: &str) -> bool {
    matches!(
        lower_name,
        "connection"
            | "content-length"
            | "expect"
            | "host"
            | "keep-alive"
            | "proxy-connection"
            | "te"
            | "trailer"
            | "transfer-encoding"
            | "upgrade"
    )
}

fn build_header_map(raw: &HashMap<String, String>) -> HeaderMap {
    let mut map = HeaderMap::new();
    for (k, v) in raw {
        let name = k.trim();
        if name.is_empty() || has_control_chars(name) || has_control_chars(v) {
            continue;
        }
        let lower = name.to_ascii_lowercase();
        if is_restricted_header(&lower) {
            continue;
        }
        if let (Ok(hn), Ok(hv)) = (HeaderName::from_str(&lower), HeaderValue::from_str(v)) {
            map.insert(hn, hv);
        }
    }
    map
}

fn headers_to_map(headers: &HeaderMap, strip_content_encoding: bool) -> HashMap<String, Vec<String>> {
    let mut out: HashMap<String, Vec<String>> = HashMap::new();
    for (k, v) in headers.iter() {
        let name = k.as_str();
        if strip_content_encoding && (k == CONTENT_ENCODING || k == CONTENT_LENGTH) {
            continue;
        }
        if let Ok(val) = v.to_str() {
            out.entry(name.to_string()).or_default().push(val.to_string());
        }
    }
    out
}

fn classify_wreq_error(e: &wreq::Error) -> (&'static str, String) {
    let msg = e.to_string();
    if msg.contains("SSRF_BLOCKED:") {
        return ("ssrf", msg);
    }
    if e.is_timeout() {
        return ("timeout", msg);
    }
    if e.is_tls() {
        return ("tls", msg);
    }
    if e.is_dns() {
        return ("dns", msg);
    }
    if e.is_connect() || e.is_proxy_connect() || e.is_connection_reset() {
        return ("connect", msg);
    }
    let lower = msg.to_ascii_lowercase();
    if lower.contains("handshake") || lower.contains("certificate") || lower.contains("ssl") || lower.contains("tls") {
        return ("tls", msg);
    }
    ("io", msg)
}

fn protocol_label(ver: http::Version) -> &'static str {
    match ver {
        http::Version::HTTP_09 => "HTTP/0.9",
        http::Version::HTTP_10 => "HTTP/1.0",
        http::Version::HTTP_11 => "HTTP/1.1",
        http::Version::HTTP_2 => "HTTP/2",
        http::Version::HTTP_3 => "HTTP/3",
        _ => "HTTP",
    }
}

pub fn execute_http(
    req: &NativeHttpRequest,
    body_bytes: Option<&[u8]>,
) -> (NativeHttpResponseMeta, Option<Vec<u8>>) {
    let req_id = if req.request_id != 0 {
        req.request_id
    } else {
        INTERNAL_REQ_ID.fetch_add(1, Ordering::Relaxed)
    };
    let req_owned = req.clone();
    let owned_body = body_bytes.map(|b| b.to_vec());
    let (guard, token) = CancelGuard::register(req_id);
    let res = match run_on_runtime(async move { execute_http_async(&req_owned, owned_body, token).await }) {
        Ok(res) => res,
        Err(e) => (NativeHttpResponseMeta::err("io", e), None),
    };
    drop(guard);
    res
}

pub async fn execute_http_async(
    req: &NativeHttpRequest,
    body_bytes: Option<Vec<u8>>,
    cancel: CancellationToken,
) -> (NativeHttpResponseMeta, Option<Vec<u8>>) {
    let parsed_url = match validate_url_syntax(&req.url, req.ssrf_mode) {
        Ok(u) => u,
        Err((kind, msg)) => return (NativeHttpResponseMeta::err(&kind, msg), None),
    };
    let method = match Method::from_bytes(req.method.trim().to_ascii_uppercase().as_bytes()) {
        Ok(m) => m,
        Err(_) => {
            return (
                NativeHttpResponseMeta::err("io", format!("Invalid HTTP method: {}", req.method)),
                None,
            );
        }
    };
    let client = match get_client(
        req.proxy_url.as_deref(),
        req.ssrf_mode,
        req.chrome_emulation,
        req.auto_decompress,
    ) {
        Ok(c) => c,
        Err(e) => return (NativeHttpResponseMeta::err("connect", e), None),
    };

    let timeout = Duration::from_millis(req.timeout_ms.clamp(100, 300_000));
    let max_body = req.max_body_bytes.clamp(1, MAX_HARD_BODY_BYTES);
    let headers = build_header_map(&req.headers);

    let mut builder = client.request(method.clone(), parsed_url.as_str()).headers(headers).timeout(timeout);
    if let Some(body) = body_bytes {
        builder = builder.body(body);
    }

    let resp = tokio::select! {
        _ = cancel.cancelled() => {
            return (NativeHttpResponseMeta::err("cancelled", "HTTP request cancelled"), None);
        }
        res = tokio::time::timeout(timeout, builder.send()) => {
            match res {
                Ok(Ok(r)) => r,
                Ok(Err(e)) => {
                    let (kind, msg) = classify_wreq_error(&e);
                    return (NativeHttpResponseMeta::err(kind, msg), None);
                }
                Err(_) => {
                    return (NativeHttpResponseMeta::err("timeout", "HTTP request timed out"), None);
                }
            }
        }
    };

    let status = resp.status();
    let proto = protocol_label(resp.version()).to_string();
    let has_content_encoding = resp.headers().contains_key(CONTENT_ENCODING);
    let content_len = resp.content_length();
    let resp_headers = headers_to_map(resp.headers(), req.auto_decompress && has_content_encoding);
    let final_url = resp.uri().to_string();

    if req.discard_body || method == Method::HEAD {
        drop(resp);
        return (
            NativeHttpResponseMeta {
                ok: true,
                status: Some(status.as_u16()),
                headers: resp_headers,
                final_url: Some(final_url),
                body_len: Some(0),
                error_kind: None,
                error: None,
                protocol: proto,
            },
            Some(Vec::new()),
        );
    }

    if let Some(cl) = content_len {
        if !(req.auto_decompress && has_content_encoding) && cl > max_body {
            return (
                NativeHttpResponseMeta::err(
                    "limit_exceeded",
                    format!("Response Content-Length exceeds limit ({} > {})", cl, max_body),
                ),
                None,
            );
        }
    }

    let deadline = Instant::now() + timeout;
    let mut stream = resp.bytes_stream();
    let mut buf: Vec<u8> = Vec::with_capacity(
        content_len
            .filter(|&cl| cl > 0 && cl <= max_body)
            .map(|cl| cl.min(256 * 1024) as usize)
            .unwrap_or(0),
    );

    loop {
        let remain = deadline.saturating_duration_since(Instant::now());
        if remain.is_zero() {
            return (NativeHttpResponseMeta::err("timeout", "HTTP body read timed out"), None);
        }
        let next_item = tokio::select! {
            _ = cancel.cancelled() => {
                return (NativeHttpResponseMeta::err("cancelled", "HTTP request cancelled"), None);
            }
            item = tokio::time::timeout(remain, stream.next()) => {
                match item {
                    Ok(opt) => opt,
                    Err(_) => {
                        return (NativeHttpResponseMeta::err("timeout", "HTTP body read timed out"), None);
                    }
                }
            }
        };
        match next_item {
            Some(Ok(chunk)) => {
                let new_len = (buf.len() as u64).saturating_add(chunk.len() as u64);
                if new_len > max_body {
                    return (
                        NativeHttpResponseMeta::err(
                            "limit_exceeded",
                            format!("Response body exceeds limit (>{} bytes)", max_body),
                        ),
                        None,
                    );
                }
                buf.extend_from_slice(&chunk);
            }
            Some(Err(e)) => {
                let (kind, msg) = classify_wreq_error(&e);
                return (NativeHttpResponseMeta::err(kind, msg), None);
            }
            None => break,
        }
    }

    let body_len = buf.len() as u64;
    (
        NativeHttpResponseMeta {
            ok: true,
            status: Some(status.as_u16()),
            headers: resp_headers,
            final_url: Some(final_url),
            body_len: Some(body_len),
            error_kind: None,
            error: None,
            protocol: proto,
        },
        Some(buf),
    )
}

fn is_sensitive_header(lower_name: &str) -> bool {
    matches!(
        lower_name,
        "authorization" | "x-api-key" | "cookie" | "proxy-authorization"
    )
}

fn is_sensitive_query_param(name: &str) -> bool {
    matches!(
        name.trim().to_ascii_lowercase().as_str(),
        "apikey" | "api_key" | "token" | "access_token" | "auth_key" | "authkey" | "password" | "passwd" | "secret"
    )
}

fn strip_sensitive_query_params(url: &Url) -> Url {
    if url.query().is_none() {
        return url.clone();
    }
    let mut changed = false;
    let kept: Vec<(String, String)> = url
        .query_pairs()
        .filter(|(k, _)| {
            let drop = is_sensitive_query_param(k);
            if drop {
                changed = true;
            }
            !drop
        })
        .map(|(k, v)| (k.into_owned(), v.into_owned()))
        .collect();
    if !changed {
        return url.clone();
    }
    let mut out = url.clone();
    if kept.is_empty() {
        out.set_query(None);
    } else {
        out.query_pairs_mut().clear().extend_pairs(kept);
    }
    out
}

pub fn canonical_origin(url: &Url) -> Option<String> {
    let scheme = url.scheme();
    if scheme != "http" && scheme != "https" {
        return None;
    }
    let host = url.host_str()?.trim().trim_end_matches('.').to_ascii_lowercase();
    if host.is_empty() {
        return None;
    }
    let default_port = (scheme == "http" && url.port() == Some(80)) || (scheme == "https" && url.port() == Some(443));
    if let Some(p) = url.port() {
        if !default_port {
            return Some(format!("{}://{}:{}", scheme, host, p));
        }
    }
    Some(format!("{}://{}", scheme, host))
}

pub async fn execute_http_with_redirects_async(
    initial_req: NativeHttpRequest,
    initial_body: Option<Vec<u8>>,
    max_redirects: usize,
    cancel: CancellationToken,
) -> (NativeHttpResponseMeta, Option<Vec<u8>>, Vec<(String, String)>) {
    let mut cur_url = initial_req.url.clone();
    let mut cur_method = initial_req.method.clone();
    let mut cur_headers = initial_req.headers.clone();
    let mut cur_body = initial_body;
    let mut collected_set_cookies: Vec<(String, String)> = Vec::new();
    let mut hops = 0usize;

    loop {
        let mut step_req = initial_req.clone();
        step_req.url = cur_url.clone();
        step_req.method = cur_method.clone();
        step_req.headers = cur_headers.clone();

        let (meta, body) = execute_http_async(&step_req, cur_body.clone(), cancel.clone()).await;
        if !meta.ok {
            return (meta, body, collected_set_cookies);
        }
        let status = meta.status.unwrap_or(0);
        for (hk, vals) in &meta.headers {
            if hk.eq_ignore_ascii_case("set-cookie") {
                for v in vals {
                    collected_set_cookies.push((cur_url.clone(), v.clone()));
                }
            }
        }
        let is_redirect = matches!(status, 301 | 302 | 303 | 307 | 308);
        if is_redirect {
            let loc = meta
                .headers
                .iter()
                .find(|(k, _)| k.eq_ignore_ascii_case("location"))
                .and_then(|(_, vals)| vals.first())
                .map(|s| s.trim().to_string())
                .filter(|s| !s.is_empty());
            if let Some(location) = loc {
                if hops >= max_redirects {
                    return (
                        NativeHttpResponseMeta::err("io", format!("Too many redirects (>{})", max_redirects)),
                        None,
                        collected_set_cookies,
                    );
                }
                let base_parsed = match Url::parse(&cur_url) {
                    Ok(u) => u,
                    Err(e) => return (NativeHttpResponseMeta::err("ssrf", e.to_string()), None, collected_set_cookies),
                };
                let next_parsed = match base_parsed.join(&location) {
                    Ok(u) => u,
                    Err(e) => {
                        return (
                            NativeHttpResponseMeta::err("ssrf", format!("Invalid redirect location: {}", e)),
                            None,
                            collected_set_cookies,
                        );
                    }
                };
                if base_parsed.scheme() == "https" && next_parsed.scheme() == "http" {
                    return (
                        NativeHttpResponseMeta::err("ssrf", "HTTPS to HTTP redirect downgrade blocked"),
                        None,
                        collected_set_cookies,
                    );
                }
                if let Err((kind, msg)) = validate_url_syntax(next_parsed.as_str(), initial_req.ssrf_mode) {
                    return (NativeHttpResponseMeta::err(&kind, msg), None, collected_set_cookies);
                }
                let same_origin = canonical_origin(&base_parsed) == canonical_origin(&next_parsed);
                let final_next_url = if same_origin {
                    next_parsed
                } else {
                    cur_headers.retain(|k, _| !is_sensitive_header(&k.trim().to_ascii_lowercase()));
                    strip_sensitive_query_params(&next_parsed)
                };
                if status == 303 || (matches!(status, 301 | 302) && cur_method.eq_ignore_ascii_case("POST")) {
                    cur_method = "GET".to_string();
                    cur_body = None;
                    cur_headers.retain(|k, _| !k.trim().eq_ignore_ascii_case("content-type"));
                }
                cur_url = final_next_url.to_string();
                hops += 1;
                continue;
            }
        }
        return (meta, body, collected_set_cookies);
    }
}

fn looks_like_image_magic(bytes: &[u8]) -> bool {
    if bytes.len() < 4 {
        return false;
    }
    let is_jpeg = bytes[0] == 0xff && bytes[1] == 0xd8 && bytes[2] == 0xff;
    let is_png = bytes.starts_with(&[0x89, 0x50, 0x4e, 0x47]);
    let is_gif = bytes.starts_with(b"GIF8");
    let is_bmp = bytes[0] == 0x42 && bytes[1] == 0x4d;
    let is_webp = bytes.len() >= 12 && &bytes[0..4] == b"RIFF" && &bytes[8..12] == b"WEBP";
    let is_jxl = bytes.starts_with(&[0xff, 0x0a])
        || (bytes.len() >= 12 && &bytes[4..12] == b"JXL \r\n\x87\n");
    let is_avif = bytes.len() >= 12
        && &bytes[4..8] == b"ftyp"
        && matches!(&bytes[8..12], b"avif" | b"avis" | b"heic" | b"heix" | b"hevc" | b"hevx" | b"mif1" | b"msf1");
    let is_grgb = bytes.len() >= 16 && &bytes[0..4] == b"GRGB";
    is_jpeg || is_png || is_gif || is_bmp || is_webp || is_jxl || is_avif || is_grgb
}

fn parse_content_range_start(val: &str) -> Option<u64> {
    let trimmed = val.trim();
    let rest = trimmed.strip_prefix("bytes ")?;
    let start_str = rest.split('-').next()?.trim();
    start_str.parse::<u64>().ok()
}

pub fn download_to_file(req: &NativeDownloadRequest) -> NativeDownloadResponse {
    let req_id = if req.request_id != 0 {
        req.request_id
    } else {
        INTERNAL_REQ_ID.fetch_add(1, Ordering::Relaxed)
    };
    let req_owned = req.clone();
    let (guard, token) = CancelGuard::register(req_id);
    let res = match run_on_runtime(async move { download_to_file_async(&req_owned, token).await }) {
        Ok(res) => res,
        Err(e) => NativeDownloadResponse::err("io", None, HashMap::new(), e),
    };
    drop(guard);
    res
}

async fn download_to_file_async(
    req: &NativeDownloadRequest,
    cancel: CancellationToken,
) -> NativeDownloadResponse {
    let parsed_url = match validate_url_syntax(&req.url, req.ssrf_mode) {
        Ok(u) => u,
        Err((kind, msg)) => return NativeDownloadResponse::err(&kind, None, HashMap::new(), msg),
    };
    let target_path = PathBuf::from(&req.target_path);
    let part_path = req
        .part_path
        .as_deref()
        .filter(|s| !s.trim().is_empty())
        .map(PathBuf::from)
        .unwrap_or_else(|| PathBuf::from(format!("{}.part", req.target_path)));

    if let Some(parent) = part_path.parent() {
        if !parent.as_os_str().is_empty() {
            if let Err(e) = tokio::fs::create_dir_all(parent).await {
                return NativeDownloadResponse::err("io", None, HashMap::new(), format!("Create dir failed: {}", e));
            }
        }
    }
    if let Some(parent) = target_path.parent() {
        if !parent.as_os_str().is_empty() {
            if let Err(e) = tokio::fs::create_dir_all(parent).await {
                return NativeDownloadResponse::err("io", None, HashMap::new(), format!("Create target dir failed: {}", e));
            }
        }
    }

    let client = match get_client(req.proxy_url.as_deref(), req.ssrf_mode, req.chrome_emulation, false) {
        Ok(c) => c,
        Err(e) => return NativeDownloadResponse::err("connect", None, HashMap::new(), e),
    };

    let max_bytes = req.max_bytes.clamp(1, MAX_HARD_DOWNLOAD_BYTES);
    let total_timeout = Duration::from_millis(req.timeout_ms.clamp(500, 600_000));
    let idle_timeout = Duration::from_millis(req.idle_timeout_ms.clamp(500, 180_000));
    let deadline = Instant::now() + total_timeout;

    let mut allow_range_attempt = req.resume;
    let mut retried_416 = false;

    loop {
        let existing_len = if allow_range_attempt {
            match tokio::fs::metadata(&part_path).await {
                Ok(m) if m.is_file() && m.len() > 0 && m.len() < max_bytes => m.len(),
                _ => 0,
            }
        } else {
            0
        };

        let mut headers = build_header_map(&req.headers);
        if existing_len > 0 {
            if let Ok(hv) = HeaderValue::from_str(&format!("bytes={}-", existing_len)) {
                headers.insert(RANGE, hv);
            }
        }

        let remain = deadline.saturating_duration_since(Instant::now());
        if remain.is_zero() {
            return NativeDownloadResponse::err("timeout", None, HashMap::new(), "Download timed out");
        }

        let resp = tokio::select! {
            _ = cancel.cancelled() => {
                if !req.keep_part_on_error {
                    let _ = tokio::fs::remove_file(&part_path).await;
                }
                return NativeDownloadResponse::err("cancelled", None, HashMap::new(), "Download cancelled");
            }
            r = tokio::time::timeout(remain, client.get(parsed_url.as_str()).headers(headers).timeout(remain).send()) => {
                match r {
                    Ok(Ok(resp)) => resp,
                    Ok(Err(e)) => {
                        let (kind, msg) = classify_wreq_error(&e);
                        return NativeDownloadResponse::err(kind, None, HashMap::new(), msg);
                    }
                    Err(_) => {
                        return NativeDownloadResponse::err("timeout", None, HashMap::new(), "Download timed out");
                    }
                }
            }
        };

        let status = resp.status();
        let resp_headers = headers_to_map(resp.headers(), false);

        if status == StatusCode::RANGE_NOT_SATISFIABLE && existing_len > 0 && !retried_416 {
            let _ = tokio::fs::remove_file(&part_path).await;
            allow_range_attempt = false;
            retried_416 = true;
            continue;
        }

        if !status.is_success() {
            return NativeDownloadResponse::err(
                "http_status",
                Some(status.as_u16()),
                resp_headers,
                format!("HTTP {}", status.as_u16()),
            );
        }

        let resume_offset = if status == StatusCode::PARTIAL_CONTENT && existing_len > 0 {
            let cr = resp.headers().get(CONTENT_RANGE).and_then(|v| v.to_str().ok());
            match cr.and_then(parse_content_range_start) {
                Some(start) if start == existing_len => existing_len,
                _ => 0,
            }
        } else {
            0
        };

        if let Some(cl) = resp.content_length() {
            if resume_offset.saturating_add(cl) > max_bytes {
                let _ = tokio::fs::remove_file(&part_path).await;
                return NativeDownloadResponse::err(
                    "limit_exceeded",
                    Some(status.as_u16()),
                    resp_headers,
                    format!("Download exceeds size limit ({} > {})", resume_offset.saturating_add(cl), max_bytes),
                );
            }
        }

        let is_html_ct = resp
            .headers()
            .get(CONTENT_TYPE)
            .and_then(|v| v.to_str().ok())
            .map(|ct| ct.trim().to_ascii_lowercase().starts_with("text/html"))
            .unwrap_or(false);

        let mut file = match if resume_offset > 0 {
            tokio::fs::OpenOptions::new().create(true).append(true).open(&part_path).await
        } else {
            tokio::fs::OpenOptions::new().create(true).write(true).truncate(true).open(&part_path).await
        } {
            Ok(f) => f,
            Err(e) => {
                return NativeDownloadResponse::err(
                    "io",
                    Some(status.as_u16()),
                    resp_headers,
                    format!("Open part file failed: {}", e),
                );
            }
        };

        let mut stream = resp.bytes_stream();
        let mut written = resume_offset;
        let mut first_magic_checked = resume_offset > 0 || !req.verify_image_magic;
        let mut first_probe_buf: Vec<u8> = Vec::new();

        loop {
            let total_remain = deadline.saturating_duration_since(Instant::now());
            if total_remain.is_zero() {
                drop(file);
                if !req.keep_part_on_error {
                    let _ = tokio::fs::remove_file(&part_path).await;
                }
                return NativeDownloadResponse::err("timeout", Some(status.as_u16()), resp_headers, "Download timed out");
            }
            let step_timeout = total_remain.min(idle_timeout);
            let next_item = tokio::select! {
                _ = cancel.cancelled() => {
                    drop(file);
                    if !req.keep_part_on_error {
                        let _ = tokio::fs::remove_file(&part_path).await;
                    }
                    return NativeDownloadResponse::err("cancelled", Some(status.as_u16()), resp_headers, "Download cancelled");
                }
                r = tokio::time::timeout(step_timeout, stream.next()) => {
                    match r {
                        Ok(opt) => opt,
                        Err(_) => {
                            drop(file);
                            if !req.keep_part_on_error {
                                let _ = tokio::fs::remove_file(&part_path).await;
                            }
                            return NativeDownloadResponse::err("timeout", Some(status.as_u16()), resp_headers, "Download stalled or timed out");
                        }
                    }
                }
            };
            match next_item {
                Some(Ok(chunk)) => {
                    if chunk.is_empty() {
                        continue;
                    }
                    if !first_magic_checked {
                        let need = 16usize.saturating_sub(first_probe_buf.len());
                        let take = chunk.len().min(need);
                        first_probe_buf.extend_from_slice(&chunk[..take]);
                        if first_probe_buf.len() >= 12 || (is_html_ct && !first_probe_buf.is_empty()) {
                            first_magic_checked = true;
                            if !looks_like_image_magic(&first_probe_buf) {
                                drop(file);
                                let _ = tokio::fs::remove_file(&part_path).await;
                                let (kind, msg) = if is_html_ct {
                                    ("non_image_html", "html-response: non-image Content-Type text/html")
                                } else {
                                    ("non_image_magic", "non-image response bytes rejected by magic check")
                                };
                                return NativeDownloadResponse::err(
                                    kind,
                                    Some(status.as_u16()),
                                    resp_headers,
                                    msg,
                                );
                            }
                        }
                    }
                    let next_total = written.saturating_add(chunk.len() as u64);
                    if next_total > max_bytes {
                        drop(file);
                        let _ = tokio::fs::remove_file(&part_path).await;
                        return NativeDownloadResponse::err(
                            "limit_exceeded",
                            Some(status.as_u16()),
                            resp_headers,
                            format!("Download exceeds size limit (>{})", max_bytes),
                        );
                    }
                    if let Err(e) = file.write_all(&chunk).await {
                        drop(file);
                        if !req.keep_part_on_error {
                            let _ = tokio::fs::remove_file(&part_path).await;
                        }
                        return NativeDownloadResponse::err(
                            "io",
                            Some(status.as_u16()),
                            resp_headers,
                            format!("Write part file failed: {}", e),
                        );
                    }
                    written = next_total;
                }
                Some(Err(e)) => {
                    drop(file);
                    let (kind, msg) = classify_wreq_error(&e);
                    if !req.keep_part_on_error {
                        let _ = tokio::fs::remove_file(&part_path).await;
                    }
                    return NativeDownloadResponse::err(kind, Some(status.as_u16()), resp_headers, msg);
                }
                None => break,
            }
        }

        if !first_magic_checked && !looks_like_image_magic(&first_probe_buf) {
            drop(file);
            let _ = tokio::fs::remove_file(&part_path).await;
            let (kind, msg) = if is_html_ct {
                ("non_image_html", "html-response: non-image Content-Type text/html")
            } else {
                ("non_image_magic", "non-image response bytes rejected by magic check")
            };
            return NativeDownloadResponse::err(
                kind,
                Some(status.as_u16()),
                resp_headers,
                msg,
            );
        }

        if let Err(e) = file.flush().await {
            drop(file);
            return NativeDownloadResponse::err("io", Some(status.as_u16()), resp_headers, format!("Flush failed: {}", e));
        }
        if let Err(e) = file.sync_data().await {
            drop(file);
            return NativeDownloadResponse::err("io", Some(status.as_u16()), resp_headers, format!("Sync failed: {}", e));
        }
        drop(file);

        if let Err(e) = atomic_replace_file(&part_path, &target_path).await {
            return NativeDownloadResponse::err(
                "io",
                Some(status.as_u16()),
                resp_headers,
                format!("Atomic rename failed: {}", e),
            );
        }

        return NativeDownloadResponse {
            ok: true,
            status: Some(status.as_u16()),
            headers: resp_headers,
            bytes_written: written,
            resumed_from: resume_offset,
            error_kind: None,
            error: None,
        };
    }
}

async fn atomic_replace_file(part: &Path, target: &Path) -> std::io::Result<()> {
    // CONSTRAINT: Rely on OS-level atomic replacement semantics without deleting an existing
    // target beforehand; deleting first risks losing the previous file on crash or rename failure.
    tokio::fs::rename(part, target).await
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::Arc;
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    use tokio::net::TcpListener;

    async fn spawn_one_shot_server(
        handler: impl Fn(String) -> Vec<u8> + Send + Sync + 'static,
    ) -> (String, tokio::task::JoinHandle<()>) {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let url = format!("http://127.0.0.1:{}", addr.port());
        let handler = Arc::new(handler);
        let handle = tokio::spawn(async move {
            for _ in 0..4 {
                let Ok((mut sock, _)) = listener.accept().await else {
                    break;
                };
                let h = Arc::clone(&handler);
                tokio::spawn(async move {
                    let mut buf = vec![0u8; 8192];
                    let Ok(n) = sock.read(&mut buf).await else {
                        return;
                    };
                    if n == 0 {
                        return;
                    }
                    let req_str = String::from_utf8_lossy(&buf[..n]).to_string();
                    let resp = h(req_str);
                    let _ = sock.write_all(&resp).await;
                    let _ = sock.shutdown().await;
                });
            }
        });
        (url, handle)
    }

    #[test]
    fn ssrf_blocks_private_loopback_nat64_and_allows_public() {
        assert!(is_forbidden_ip("127.0.0.1".parse().unwrap(), false));
        assert!(!is_forbidden_ip("127.0.0.1".parse().unwrap(), true));
        assert!(is_forbidden_ip("10.0.0.1".parse().unwrap(), true));
        assert!(is_forbidden_ip("100.64.1.2".parse().unwrap(), true));
        assert!(is_forbidden_ip(IpAddr::V4(Ipv4Addr::new(169, 254, 169, 254)), true));
        assert!(is_forbidden_ip("172.16.0.1".parse().unwrap(), true));
        assert!(is_forbidden_ip("192.168.1.1".parse().unwrap(), true));
        assert!(is_forbidden_ip("::1".parse().unwrap(), false));
        assert!(!is_forbidden_ip("::1".parse().unwrap(), true));
        assert!(is_forbidden_ip("::ffff:127.0.0.1".parse().unwrap(), false));
        assert!(is_forbidden_ip("64:ff9b::127.0.0.1".parse().unwrap(), true));
        assert!(is_forbidden_ip("fc00::1".parse().unwrap(), true));
        assert!(is_forbidden_ip("fe80::1".parse().unwrap(), true));
        assert!(!is_forbidden_ip("1.1.1.1".parse().unwrap(), false));
        assert!(!is_forbidden_ip("2606:4700:4700::1111".parse().unwrap(), false));
        assert!(is_forbidden_domain("localhost", false));
        assert!(is_forbidden_domain("api.internal", false));
        assert!(!is_forbidden_domain("example.com", false));
    }

    #[test]
    fn execute_http_supports_loopback_and_blocks_ssrf_strict() {
        let rt = shared_runtime().unwrap();
        let (base, server) = rt.block_on(spawn_one_shot_server(|_| {
            b"HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 5\r\n\r\nhello".to_vec()
        }));

        let blocked = execute_http(
            &NativeHttpRequest {
                method: "GET".to_string(),
                url: format!("{}/a", base),
                headers: HashMap::new(),
                proxy_url: None,
                ssrf_mode: SsrfMode::Strict,
                chrome_emulation: false,
                auto_decompress: true,
                discard_body: false,
                timeout_ms: 5_000,
                max_body_bytes: 1024,
                request_id: 0,
            },
            None,
        );
        assert!(!blocked.0.ok);
        assert_eq!(blocked.0.error_kind.as_deref(), Some("ssrf"));

        let ok = execute_http(
            &NativeHttpRequest {
                method: "GET".to_string(),
                url: format!("{}/a", base),
                headers: HashMap::new(),
                proxy_url: None,
                ssrf_mode: SsrfMode::AllowLoopback,
                chrome_emulation: true,
                auto_decompress: true,
                discard_body: false,
                timeout_ms: 5_000,
                max_body_bytes: 1024,
                request_id: 0,
            },
            None,
        );
        assert!(ok.0.ok, "unexpected error: {:?}", ok.0.error);
        assert_eq!(ok.0.status, Some(200));
        assert_eq!(ok.1.as_deref(), Some(&b"hello"[..]));
        server.abort();
    }

    #[test]
    fn download_to_file_supports_range_resume_and_rejects_html() {
        let rt = shared_runtime().unwrap();
        let payload = b"\x89PNG\r\n\x1a\n0123456789ABCDEF".to_vec();
        let payload_clone = payload.clone();
        let (base, server) = rt.block_on(spawn_one_shot_server(move |req| {
            if req.contains("html") {
                return b"HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nContent-Length: 13\r\n\r\n<html></html>".to_vec();
            }
            if req.contains("fake") {
                return b"HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 16\r\n\r\nnot-an-image-byt".to_vec();
            }
            if let Some(pos) = req.to_ascii_lowercase().find("range: bytes=") {
                let tail = &req[pos + 13..];
                let start: usize = tail.split('-').next().unwrap_or("0").trim().parse().unwrap_or(0);
                let slice = &payload_clone[start..];
                let hdr = format!(
                    "HTTP/1.1 206 Partial Content\r\nContent-Type: image/png\r\nContent-Range: bytes {}-{}/{}\r\nContent-Length: {}\r\n\r\n",
                    start,
                    payload_clone.len() - 1,
                    payload_clone.len(),
                    slice.len()
                );
                let mut out = hdr.into_bytes();
                out.extend_from_slice(slice);
                out
            } else {
                let hdr = format!(
                    "HTTP/1.1 200 OK\r\nContent-Type: image/png\r\nContent-Length: {}\r\n\r\n",
                    payload_clone.len()
                );
                let mut out = hdr.into_bytes();
                out.extend_from_slice(&payload_clone);
                out
            }
        }));

        let tmp = std::env::temp_dir().join(format!("gamanga-net-test-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&tmp);
        std::fs::create_dir_all(&tmp).unwrap();

        let target = tmp.join("page.png");
        let part = tmp.join("page.png.part");
        std::fs::write(&part, &payload[..8]).unwrap();

        let res = download_to_file(&NativeDownloadRequest {
            url: format!("{}/page.png", base),
            headers: HashMap::new(),
            proxy_url: None,
            ssrf_mode: SsrfMode::AllowLoopback,
            chrome_emulation: false,
            target_path: target.to_string_lossy().to_string(),
            part_path: Some(part.to_string_lossy().to_string()),
            resume: true,
            max_bytes: 1024 * 1024,
            timeout_ms: 5_000,
            idle_timeout_ms: 5_000,
            verify_image_magic: true,
            keep_part_on_error: true,
            request_id: 0,
        });
        assert!(res.ok, "resume download failed: {:?}", res.error);
        assert_eq!(res.status, Some(206));
        assert_eq!(res.resumed_from, 8);
        assert_eq!(std::fs::read(&target).unwrap(), payload);

        // Overwriting an existing target atomically succeeds without losing data.
        let overwrite_res = download_to_file(&NativeDownloadRequest {
            url: format!("{}/page.png", base),
            headers: HashMap::new(),
            proxy_url: None,
            ssrf_mode: SsrfMode::AllowLoopback,
            chrome_emulation: false,
            target_path: target.to_string_lossy().to_string(),
            part_path: None,
            resume: false,
            max_bytes: 1024 * 1024,
            timeout_ms: 5_000,
            idle_timeout_ms: 5_000,
            verify_image_magic: true,
            keep_part_on_error: false,
            request_id: 0,
        });
        assert!(overwrite_res.ok, "atomic overwrite failed: {:?}", overwrite_res.error);
        assert_eq!(std::fs::read(&target).unwrap(), payload);

        let fake_target = tmp.join("fake.png");
        let fake_res = download_to_file(&NativeDownloadRequest {
            url: format!("{}/fake", base),
            headers: HashMap::new(),
            proxy_url: None,
            ssrf_mode: SsrfMode::AllowLoopback,
            chrome_emulation: false,
            target_path: fake_target.to_string_lossy().to_string(),
            part_path: None,
            resume: false,
            max_bytes: 1024 * 1024,
            timeout_ms: 5_000,
            idle_timeout_ms: 5_000,
            verify_image_magic: true,
            keep_part_on_error: false,
            request_id: 0,
        });
        assert!(!fake_res.ok);
        assert_eq!(fake_res.error_kind.as_deref(), Some("non_image_magic"));
        assert!(!fake_target.exists());

        let html_target = tmp.join("bad.png");
        let html_res = download_to_file(&NativeDownloadRequest {
            url: format!("{}/html", base),
            headers: HashMap::new(),
            proxy_url: None,
            ssrf_mode: SsrfMode::AllowLoopback,
            chrome_emulation: false,
            target_path: html_target.to_string_lossy().to_string(),
            part_path: None,
            resume: false,
            max_bytes: 1024 * 1024,
            timeout_ms: 5_000,
            idle_timeout_ms: 5_000,
            verify_image_magic: true,
            keep_part_on_error: false,
            request_id: 0,
        });
        assert!(!html_res.ok);
        assert_eq!(html_res.error_kind.as_deref(), Some("non_image_html"));
        assert!(!html_target.exists());

        let _ = std::fs::remove_dir_all(&tmp);
        server.abort();
    }

    #[test]
    fn execute_http_auto_decompresses_gzip_and_strips_encoding_header() {
        use flate2::write::GzEncoder;
        use flate2::Compression;
        use std::io::Write;

        let mut enc = GzEncoder::new(Vec::new(), Compression::default());
        enc.write_all(b"compressed-manga-payload").unwrap();
        let gz = enc.finish().unwrap();

        let rt = shared_runtime().unwrap();
        let (base, server) = rt.block_on(spawn_one_shot_server(move |_| {
            let hdr = format!(
                "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Encoding: gzip\r\nContent-Length: {}\r\n\r\n",
                gz.len()
            );
            let mut out = hdr.into_bytes();
            out.extend_from_slice(&gz);
            out
        }));

        let (meta, body) = execute_http(
            &NativeHttpRequest {
                method: "GET".to_string(),
                url: format!("{}/gz", base),
                headers: HashMap::new(),
                proxy_url: None,
                ssrf_mode: SsrfMode::AllowLoopback,
                chrome_emulation: false,
                auto_decompress: true,
                discard_body: false,
                timeout_ms: 5_000,
                max_body_bytes: 4096,
                request_id: 0,
            },
            None,
        );
        assert!(meta.ok, "gzip request failed: {:?}", meta.error);
        assert_eq!(body.as_deref(), Some(&b"compressed-manga-payload"[..]));
        assert!(meta.headers.keys().all(|k| !k.eq_ignore_ascii_case("content-encoding")));
        server.abort();
    }

    #[test]
    fn execute_http_rejects_oversized_body_and_supports_cancellation() {
        let rt = shared_runtime().unwrap();
        let (base, server) = rt.block_on(spawn_one_shot_server(|_| {
            let body = vec![b'x'; 2048];
            let hdr = format!(
                "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Length: {}\r\n\r\n",
                body.len()
            );
            let mut out = hdr.into_bytes();
            out.extend_from_slice(&body);
            out
        }));

        let (meta, body) = execute_http(
            &NativeHttpRequest {
                method: "GET".to_string(),
                url: format!("{}/big", base),
                headers: HashMap::new(),
                proxy_url: None,
                ssrf_mode: SsrfMode::AllowLoopback,
                chrome_emulation: false,
                auto_decompress: false,
                discard_body: false,
                timeout_ms: 5_000,
                max_body_bytes: 256,
                request_id: 0,
            },
            None,
        );
        assert!(!meta.ok);
        assert!(body.is_none());
        assert_eq!(meta.error_kind.as_deref(), Some("limit_exceeded"));
        server.abort();

        let (slow_base, slow_server) = rt.block_on(async {
            let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
            let addr = listener.local_addr().unwrap();
            let handle = tokio::spawn(async move {
                if let Ok((_sock, _)) = listener.accept().await {
                    tokio::time::sleep(Duration::from_secs(10)).await;
                }
            });
            (format!("http://127.0.0.1:{}", addr.port()), handle)
        });

        let req_id = 987_654_321u64;
        let cancel_thread = std::thread::spawn(move || {
            std::thread::sleep(Duration::from_millis(120));
            cancel_request(req_id)
        });
        let (c_meta, c_body) = execute_http(
            &NativeHttpRequest {
                method: "GET".to_string(),
                url: format!("{}/slow", slow_base),
                headers: HashMap::new(),
                proxy_url: None,
                ssrf_mode: SsrfMode::AllowLoopback,
                chrome_emulation: false,
                auto_decompress: true,
                discard_body: false,
                timeout_ms: 10_000,
                max_body_bytes: 1024,
                request_id: req_id,
            },
            None,
        );
        assert!(cancel_thread.join().unwrap());
        assert!(!c_meta.ok);
        assert!(c_body.is_none());
        assert_eq!(c_meta.error_kind.as_deref(), Some("cancelled"));
        slow_server.abort();
    }

    #[test]
    fn run_on_runtime_offloads_concurrent_and_nested_work_cleanly() {
        let handles: Vec<_> = (0..8)
            .map(|i| {
                std::thread::spawn(move || {
                    let res = run_on_runtime(async move {
                        let inner = tokio::spawn(async move { i * 10 + 1 }).await.unwrap();
                        inner + 2
                    })
                    .unwrap();
                    assert_eq!(res, i * 10 + 3);
                })
            })
            .collect();
        for h in handles {
            h.join().unwrap();
        }
    }
}
