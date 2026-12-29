use anyhow::{anyhow, Result};
use image::codecs::png::{CompressionType, FilterType as PngFilterType, PngEncoder};
use image::{ImageEncoder, RgbImage};
use ort::environment::Environment;
use ort::session::Session;
use ort::value::Tensor;
use std::collections::VecDeque;
use std::fs::File;
use std::io::BufWriter;
use std::path::{Path, PathBuf};
use std::sync::Mutex;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use crate::DetectedRegion;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum ActiveProvider {
    NvRtx,
    DirectML,
    WebGpu,
    Cpu,
}

impl ActiveProvider {
    pub(crate) fn as_str(self) -> &'static str {
        match self {
            Self::NvRtx => "nvrtx",
            Self::DirectML => "directml",
            Self::WebGpu => "webgpu",
            Self::Cpu => "cpu",
        }
    }

    pub(crate) fn is_gpu(self) -> bool {
        !matches!(self, Self::Cpu)
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum GpuEpPreference {
    DirectMlFirst,
    Auto,
    WebGpuFirst,
    NvRtxFirst,
}

impl GpuEpPreference {
    fn from_env() -> Self {
        match std::env::var("GAMANGA_ORT_GPU_EP") {
            Ok(raw) => Self::parse(&raw),
            Err(_) => Self::DirectMlFirst,
        }
    }

    fn parse(raw: &str) -> Self {
        match raw.trim().to_ascii_lowercase().as_str() {
            "auto" => Self::Auto,
            "webgpu" => Self::WebGpuFirst,
            "nvrtx" | "nv_tensorrt_rtx" | "tensorrt_rtx" => Self::NvRtxFirst,
            _ => Self::DirectMlFirst,
        }
    }

    fn probe_order(self) -> &'static [ActiveProvider] {
        match self {
            Self::DirectMlFirst => &[ActiveProvider::DirectML, ActiveProvider::WebGpu],
            Self::Auto | Self::NvRtxFirst => &[
                ActiveProvider::NvRtx,
                ActiveProvider::DirectML,
                ActiveProvider::WebGpu,
            ],
            Self::WebGpuFirst => &[ActiveProvider::WebGpu, ActiveProvider::DirectML],
        }
    }
}

pub struct OcrPipeline {
    env: Environment,
    pub provider_label: String,
    last_gpu: Option<bool>,
    detector_path: Option<String>,
    detector: Option<Session>,
    detector_ep: ActiveProvider,
    ppocr_det_path: Option<String>,
    ppocr_det: Option<Session>,
    ppocr_det_ep: ActiveProvider,
    ppocr_rec_path: Option<String>,
    ppocr_rec: Option<Session>,
    ppocr_rec_ep: ActiveProvider,
    ppocr_dict: Vec<String>,
    lama_path: Option<String>,
    lama: Option<Session>,
    lama_ep: ActiveProvider,
    last_prune: Option<Instant>,
}

#[derive(Clone, Debug)]
struct RawBox {
    label: i64,
    score: f32,
    x1: f32,
    y1: f32,
    x2: f32,
    y2: f32,
}

static SHARED_ORT_ENV: Mutex<Option<Environment>> = Mutex::new(None);
static CUSTOM_ORT_DLL: Mutex<Option<PathBuf>> = Mutex::new(None);

/// Explicitly pin `onnxruntime.dll` path before first `init_ort_runtime()` call.
/// CONSTRAINT: When loaded as an in-process DLL inside `javaw.exe`, `current_exe()`
/// points to the JVM binary rather than `plugins/translate/bin/`, so callers must
/// supply the exact `onnxruntime.dll` path via FFI (`gamanga_ai_init`).
pub fn set_ort_dll_path(path: PathBuf) {
    let mut guard = CUSTOM_ORT_DLL
        .lock()
        .unwrap_or_else(|e| e.into_inner());
    *guard = Some(path);
}

fn resolve_ort_dll_path() -> Option<PathBuf> {
    if let Ok(guard) = CUSTOM_ORT_DLL.lock() {
        if let Some(p) = guard.as_ref() {
            if p.is_file() {
                return Some(p.clone());
            }
        }
    }
    if let Some(env_path) = std::env::var_os("ORT_DYLIB_PATH") {
        let p = PathBuf::from(env_path);
        if p.is_file() {
            return Some(p);
        }
    }
    if let Ok(exe) = std::env::current_exe() {
        if let Some(dir) = exe.parent() {
            let p = dir.join("onnxruntime.dll");
            if p.is_file() {
                return Some(p);
            }
        }
    }
    None
}

pub(crate) fn resolve_ort_dll_dir() -> Option<PathBuf> {
    resolve_ort_dll_path().and_then(|p| p.parent().map(Path::to_path_buf))
}

#[cfg(windows)]
fn with_pinned_windows_ort_dll_directory<T>(dll_path: &Path, init: impl FnOnce() -> Result<T>) -> Result<T> {
    use std::ffi::c_void;
    use std::os::windows::ffi::OsStrExt;

    #[link(name = "kernel32")]
    unsafe extern "system" {
        fn SetDllDirectoryW(lp_path_name: *const u16) -> i32;
        fn LoadLibraryW(lp_lib_file_name: *const u16) -> *mut c_void;
    }

    let Some(dir) = dll_path.parent() else {
        return init();
    };
    let mut wide_dir: Vec<u16> = dir.as_os_str().encode_wide().collect();
    wide_dir.push(0);
    unsafe {
        // CONSTRAINT: Temporarily pin the ORT directory and preload co-located DirectML.dll
        // so standalone workers avoid System32's older DirectML, then reset to default search
        // order so in-process hosts (JVM/CEF/Skiko) do not retain a mutated DLL search path.
        let _ = SetDllDirectoryW(wide_dir.as_ptr());
        let dml = dir.join("DirectML.dll");
        if dml.is_file() {
            let mut wide_dml: Vec<u16> = dml.as_os_str().encode_wide().collect();
            wide_dml.push(0);
            let _ = LoadLibraryW(wide_dml.as_ptr());
        }
        let result = init();
        let _ = SetDllDirectoryW(std::ptr::null());
        result
    }
}

pub fn init_ort_runtime() -> Result<Environment> {
    let mut guard = SHARED_ORT_ENV
        .lock()
        .unwrap_or_else(|e| e.into_inner());
    if let Some(env) = guard.as_ref() {
        return Ok(env.clone());
    }
    let env = if let Some(dll) = resolve_ort_dll_path() {
        #[cfg(windows)]
        {
            with_pinned_windows_ort_dll_directory(&dll, || {
                Ok(ort::init_from(&dll)?.with_name("gamanga-ocr").build()?)
            })?
        }
        #[cfg(not(windows))]
        {
            ort::init_from(&dll)?.with_name("gamanga-ocr").build()?
        }
    } else {
        ort::init().with_name("gamanga-ocr").build()?
    };
    *guard = Some(env.clone());
    Ok(env)
}

fn build_directml_default_session(
    env: &Environment,
) -> Option<ort::session::builder::SessionBuilder> {
    let b = Session::builder(env).ok()?;
    let b = b.with_config_entry("session.use_env_allocators", "1").ok()?;
    let b = b
        .with_config_entry("session.intra_op.allow_spinning", "0")
        .ok()?;
    let b = b.with_memory_pattern(false).ok()?;
    let b = b.with_parallel_execution(false).ok()?;
    let b = b
        .with_optimization_level(ort::session::builder::GraphOptimizationLevel::Level2)
        .ok()?;
    b.with_execution_providers([
        ort::ep::DirectML::default()
            .with_device_filter(ort::ep::directml::DeviceFilter::Gpu)
            .with_performance_preference(ort::ep::directml::PerformancePreference::HighPerformance)
            .build()
            .error_on_failure(),
    ])
    .ok()
}

// CONSTRAINT: DirectML requires memory_pattern=false and parallel_execution=false across
// NVIDIA/AMD/Intel iGPU drivers; Level2 avoids Level3 layout transforms that reject opset 17/18 models.
// Using `.error_on_failure()` ensures ORT never silently falls back to CPU while we report a GPU EP.
// Sharing env allocators and disabling intra-op spin keeps multi-session RAM/CPU overhead low.
fn build_gpu_session(
    env: &Environment,
    provider: ActiveProvider,
) -> Option<(ort::session::builder::SessionBuilder, bool)> {
    let b = Session::builder(env).ok()?;
    let b = b.with_config_entry("session.use_env_allocators", "1").ok()?;
    let b = b
        .with_config_entry("session.intra_op.allow_spinning", "0")
        .ok()?;
    match provider {
        ActiveProvider::DirectML => {
            let b = b.with_memory_pattern(false).ok()?;
            let b = b.with_parallel_execution(false).ok()?;
            let mut b = b
                .with_optimization_level(ort::session::builder::GraphOptimizationLevel::Level2)
                .ok()?;
            // CONSTRAINT: Prefer attaching DirectML over a dedicated D3D12_COMMAND_LIST_TYPE_COMPUTE
            // queue (DML1) so heavy ML workloads never starve DWM/Skiko/RDP on the 3D/GFX queue.
            // On failure, discard `b` and build a fresh default DirectML builder to avoid partial options state.
            if crate::dml_compute::try_append_compute_queue_dml(
                &mut b,
                resolve_ort_dll_dir().as_deref(),
            ) {
                return Some((b, true));
            }
            drop(b);
            build_directml_default_session(env).map(|b| (b, false))
        }
        ActiveProvider::WebGpu => {
            let b = b.with_memory_pattern(false).ok()?;
            let b = b
                .with_optimization_level(ort::session::builder::GraphOptimizationLevel::Level2)
                .ok()?;
            b.with_execution_providers([ort::ep::WebGPU::default().build().error_on_failure()])
                .ok()
                .map(|b| (b, false))
        }
        ActiveProvider::NvRtx => {
            let b = b
                .with_optimization_level(ort::session::builder::GraphOptimizationLevel::Level2)
                .ok()?;
            b.with_execution_providers([ort::ep::NVRTX::default().build().error_on_failure()])
                .ok()
                .map(|b| (b, false))
        }
        ActiveProvider::Cpu => None,
    }
}

fn build_cpu_session(env: &Environment) -> Result<ort::session::builder::SessionBuilder> {
    let b = Session::builder(env)
        .map_err(|e| anyhow!("{e}"))?
        .with_intra_threads(cpu_intra_threads())
        .map_err(|e| anyhow!("{e}"))?;
    let b = b
        .with_config_entry("session.use_env_allocators", "1")
        .map_err(|e| anyhow!("{e}"))?;
    b.with_config_entry("session.intra_op.allow_spinning", "0")
        .map_err(|e| anyhow!("{e}"))
}

pub(crate) fn select_ppocr_det_bucket(rw: u32, rh: u32) -> (u32, u32) {
    const BUCKETS: [u32; 5] = [192, 320, 480, 640, 960];
    let bw = BUCKETS.iter().copied().find(|&b| b >= rw).unwrap_or(960);
    let bh = BUCKETS.iter().copied().find(|&b| b >= rh).unwrap_or(960);
    (bw, bh)
}

pub(crate) fn select_ppocr_rec_bucket(target_w: u32) -> u32 {
    const BUCKETS: [u32; 7] = [128, 256, 384, 512, 768, 1024, 1280];
    BUCKETS.iter().copied().find(|&b| b >= target_w).unwrap_or(1280)
}

fn compute_valid_scaled_span(raw_len: u32, bucket_len: u32, out_len: usize) -> usize {
    if bucket_len == 0 || out_len == 0 {
        return 0;
    }
    ((raw_len as usize).saturating_mul(out_len))
        .div_ceil(bucket_len as usize)
        .clamp(1, out_len)
}

fn cpu_intra_threads() -> usize {
    std::thread::available_parallelism()
        .map(|n| (n.get() / 2).clamp(2, 6))
        .unwrap_or(4)
}

pub(crate) fn load_session_with_fallback(
    env: &Environment,
    path: &Path,
    prefer_gpu: bool,
) -> Result<(Session, ActiveProvider)> {
    if prefer_gpu && cfg!(target_os = "windows") {
        let probe = GpuEpPreference::from_env().probe_order();
        if let Some((&first_ep, rest_eps)) = probe.split_first() {
            let mut first_used_dml1 = false;
            if let Some((mut b, used_dml1)) = build_gpu_session(env, first_ep) {
                first_used_dml1 = used_dml1;
                if let Ok(sess) = b.commit_from_file(path) {
                    return Ok((sess, first_ep));
                }
            }
            if first_ep == ActiveProvider::DirectML && first_used_dml1 {
                if let Some(mut b) = build_directml_default_session(env) {
                    if let Ok(sess) = b.commit_from_file(path) {
                        return Ok((sess, ActiveProvider::DirectML));
                    }
                }
            }
            if !rest_eps.is_empty() {
                if let Ok(bytes) = std::fs::read(path) {
                    for &ep in rest_eps {
                        let mut ep_used_dml1 = false;
                        if let Some((mut b, used_dml1)) = build_gpu_session(env, ep) {
                            ep_used_dml1 = used_dml1;
                            if let Ok(sess) = b.commit_from_memory(&bytes) {
                                return Ok((sess, ep));
                            }
                        }
                        if ep == ActiveProvider::DirectML && ep_used_dml1 {
                            if let Some(mut b) = build_directml_default_session(env) {
                                if let Ok(sess) = b.commit_from_memory(&bytes) {
                                    return Ok((sess, ActiveProvider::DirectML));
                                }
                            }
                        }
                    }
                    if let Ok(mut b) = build_cpu_session(env) {
                        if let Ok(sess) = b.commit_from_memory(&bytes) {
                            return Ok((sess, ActiveProvider::Cpu));
                        }
                    }
                }
            }
        }
    }
    let sess = build_cpu_session(env)?
        .commit_from_file(path)
        .map_err(|e| anyhow!("{e}"))?;
    Ok((sess, ActiveProvider::Cpu))
}

pub(crate) fn load_session_from_bytes_with_fallback(
    env: &Environment,
    bytes: &[u8],
    prefer_gpu: bool,
) -> Result<(Session, ActiveProvider)> {
    if prefer_gpu && cfg!(target_os = "windows") {
        for &ep in GpuEpPreference::from_env().probe_order() {
            let mut ep_used_dml1 = false;
            if let Some((mut b, used_dml1)) = build_gpu_session(env, ep) {
                ep_used_dml1 = used_dml1;
                if let Ok(sess) = b.commit_from_memory(bytes) {
                    return Ok((sess, ep));
                }
            }
            if ep == ActiveProvider::DirectML && ep_used_dml1 {
                if let Some(mut b) = build_directml_default_session(env) {
                    if let Ok(sess) = b.commit_from_memory(bytes) {
                        return Ok((sess, ActiveProvider::DirectML));
                    }
                }
            }
        }
    }
    let sess = build_cpu_session(env)?
        .commit_from_memory(bytes)
        .map_err(|e| anyhow!("{e}"))?;
    Ok((sess, ActiveProvider::Cpu))
}

fn summarize_ocr_provider(providers: &[ActiveProvider]) -> String {
    let mut parts: Vec<&'static str> = Vec::new();
    let mut has_cpu = false;
    for &ep in providers {
        if ep.is_gpu() {
            let name = ep.as_str();
            if !parts.contains(&name) {
                parts.push(name);
            }
        } else {
            has_cpu = true;
        }
    }
    if parts.is_empty() {
        return "cpu".to_string();
    }
    if has_cpu {
        parts.push("cpu");
    }
    parts.join("+")
}

fn load_ppocr_dict(session: &Session) -> Vec<String> {
    let mut dict = Vec::with_capacity(18720);
    // CTC index 0 is blank
    dict.push(String::new());
    if let Ok(meta) = session.metadata() {
        if let Some(raw) = meta.custom("character") {
            for line in raw.lines() {
                dict.push(line.to_string());
            }
        }
    }
    dict.push(" ".to_string());
    dict
}

impl OcrPipeline {
    pub fn new() -> Result<Self> {
        let env = init_ort_runtime()?;
        Ok(Self {
            env,
            provider_label: "cpu".to_string(),
            last_gpu: None,
            detector_path: None,
            detector: None,
            detector_ep: ActiveProvider::Cpu,
            ppocr_det_path: None,
            ppocr_det: None,
            ppocr_det_ep: ActiveProvider::Cpu,
            ppocr_rec_path: None,
            ppocr_rec: None,
            ppocr_rec_ep: ActiveProvider::Cpu,
            ppocr_dict: Vec::new(),
            lama_path: None,
            lama: None,
            lama_ep: ActiveProvider::Cpu,
            last_prune: None,
        })
    }

    pub fn warmup(
        &mut self,
        detector_model: &str,
        _recognizer_tier: &str,
        models_dir: &str,
        gpu: bool,
        inpaint: bool,
    ) -> Result<()> {
        let det_path = Path::new(detector_model);
        if !det_path.is_file() {
            return Err(anyhow!("Detector ONNX model not found: {}", detector_model));
        }

        let gpu_changed = self.last_gpu != Some(gpu);
        if gpu_changed {
            self.detector = None;
            self.ppocr_det = None;
            self.ppocr_rec = None;
            self.lama = None;
            self.detector_ep = ActiveProvider::Cpu;
            self.ppocr_det_ep = ActiveProvider::Cpu;
            self.ppocr_rec_ep = ActiveProvider::Cpu;
            self.lama_ep = ActiveProvider::Cpu;
            self.provider_label = "cpu".to_string();
            self.last_gpu = Some(gpu);
        }

        if self.detector_path.as_deref() != Some(detector_model) || self.detector.is_none() {
            // CONSTRAINT: INT8 QDQ RT-DETR models are unsupported by DirectML on some drivers; fallback to CPU seamlessly.
            let (sess, ep) = load_session_with_fallback(&self.env, det_path, gpu)?;
            self.detector_ep = ep;
            self.detector = Some(sess);
            self.detector_path = Some(detector_model.to_string());
        }

        let pp_det_buf = Path::new(models_dir).join("models/ppocr-v6/PP-OCRv6_det_small.onnx");
        let pp_rec_buf = Path::new(models_dir).join("models/ppocr-v6/PP-OCRv6_rec_small.onnx");
        let pp_det_str = pp_det_buf.to_string_lossy().to_string();
        let pp_rec_str = pp_rec_buf.to_string_lossy().to_string();

        if !pp_det_buf.is_file() || !pp_rec_buf.is_file() {
            return Err(anyhow!(
                "PP-OCRv6 small ONNX models not found under {}",
                models_dir
            ));
        }

        if self.ppocr_det_path.as_deref() != Some(&pp_det_str) || self.ppocr_det.is_none() {
            let (sess, ep) = load_session_with_fallback(&self.env, &pp_det_buf, gpu)?;
            self.ppocr_det_ep = ep;
            self.ppocr_det = Some(sess);
            self.ppocr_det_path = Some(pp_det_str);
        }

        if self.ppocr_rec_path.as_deref() != Some(&pp_rec_str) || self.ppocr_rec.is_none() {
            let (sess, ep) = load_session_with_fallback(&self.env, &pp_rec_buf, gpu)?;
            self.ppocr_rec_ep = ep;
            self.ppocr_dict = load_ppocr_dict(&sess);
            self.ppocr_rec = Some(sess);
            self.ppocr_rec_path = Some(pp_rec_str);
        }

        if inpaint {
            // CONSTRAINT: Prefer FFT-as-MatMul FP16-weight LaMa (runs 100% on DirectML GPU across
            // NVIDIA/AMD/Intel without DFT or per-channel DequantizeLinear CPU fallback).
            let lama_gpu_buf = Path::new(models_dir).join("models/inpaint/lama-manga-512-fp16w.onnx");
            let lama_legacy_buf = Path::new(models_dir).join("models/inpaint/lama-manga_int8.onnx");
            let lama_buf = if lama_gpu_buf.is_file() {
                lama_gpu_buf
            } else {
                lama_legacy_buf
            };
            if lama_buf.is_file() {
                let lama_str = lama_buf.to_string_lossy().to_string();
                if self.lama_path.as_deref() != Some(&lama_str) || self.lama.is_none() {
                    let (sess, ep) = load_session_with_fallback(&self.env, &lama_buf, gpu)?;
                    self.lama_ep = ep;
                    self.lama = Some(sess);
                    self.lama_path = Some(lama_str);
                }
            }
        } else if self.lama.is_some() {
            // CONSTRAINT: Drop LaMa session immediately when inpaint is disabled to reclaim RAM/VRAM.
            self.lama = None;
            self.lama_path = None;
            self.lama_ep = ActiveProvider::Cpu;
        }

        let mut active_eps = vec![self.detector_ep, self.ppocr_det_ep, self.ppocr_rec_ep];
        if self.lama.is_some() {
            active_eps.push(self.lama_ep);
        }
        self.provider_label = summarize_ocr_provider(&active_eps);
        let should_prune = self
            .last_prune
            .map(|t| t.elapsed() >= Duration::from_secs(300))
            .unwrap_or(true);
        if should_prune {
            prune_inpaint_temp_dir();
            self.last_prune = Some(Instant::now());
        }
        Ok(())
    }

    #[allow(clippy::too_many_arguments)]
    pub fn analyze_page(
        &mut self,
        image_path: &str,
        detector_model: &str,
        recognizer_tier: &str,
        models_dir: &str,
        max_side: u32,
        gpu: bool,
        inpaint: bool,
        exclude_external_sfx: bool,
    ) -> Result<Vec<DetectedRegion>> {
        if !Path::new(image_path).is_file() {
            return Err(anyhow!("Image file not found: {}", image_path));
        }
        let rgb = crate::upscale::decode_input_image(image_path)?;
        self.analyze_rgb(
            &rgb,
            detector_model,
            recognizer_tier,
            models_dir,
            max_side,
            gpu,
            inpaint,
            exclude_external_sfx,
        )
    }

    #[allow(clippy::too_many_arguments)]
    pub fn analyze_rgb(
        &mut self,
        rgb: &RgbImage,
        detector_model: &str,
        recognizer_tier: &str,
        models_dir: &str,
        _max_side: u32,
        gpu: bool,
        inpaint: bool,
        exclude_external_sfx: bool,
    ) -> Result<Vec<DetectedRegion>> {
        self.warmup(detector_model, recognizer_tier, models_dir, gpu, inpaint)?;

        let (orig_w, orig_h) = rgb.dimensions();
        if orig_w < 8 || orig_h < 8 {
            return Ok(Vec::new());
        }

        let raw_boxes = self.run_bubble_detector(rgb)?;
        let bubbles: Vec<RawBox> = raw_boxes.iter().filter(|b| b.label == 0).cloned().collect();
        let mut text_candidates: Vec<RawBox> = raw_boxes
            .into_iter()
            .filter(|b| b.label == 1 || b.label == 2)
            .collect();

        // NMS across text candidates to avoid duplicate overlapping detections
        text_candidates = nms_boxes(text_candidates, 0.50);

        // Sort in manga RTL reading order (top-band then right-to-left)
        let band_h = (orig_h as f32 * 0.14).max(40.0);
        text_candidates.sort_by(|a, b| {
            let ay = ((a.y1 + a.y2) * 0.5 / band_h).floor() as i32;
            let by = ((b.y1 + b.y2) * 0.5 / band_h).floor() as i32;
            if ay != by {
                ay.cmp(&by)
            } else {
                let ax = (a.x1 + a.x2) * 0.5;
                let bx = (b.x1 + b.x2) * 0.5;
                bx.total_cmp(&ax)
            }
        });

        let mut regions = Vec::new();
        for cand in text_candidates {
            let enclosing_bubble = bubbles.iter().find(|bub| box_containment(&cand, bub) > 0.45);
            let is_white = is_clean_white_region(rgb, &cand);

            let (text, line_boxes) = self.recognize_region_text(rgb, &cand)?;
            let trimmed = text.trim();
            if trimmed.is_empty() {
                continue;
            }

            // External hand-drawn SFX filter: only skip unboxed non-white label=2 text that looks like SFX
            // (preserving unboxed dialogue/narration printed over artwork).
            if exclude_external_sfx
                && cand.label == 2
                && enclosing_bubble.is_none()
                && !is_white
                && is_likely_external_sfx(trimmed)
            {
                continue;
            }

            let kind = if cand.label == 1 || enclosing_bubble.is_some() {
                "dialogue"
            } else {
                "narration"
            };

            let patch_idx = regions.len() + 1;
            let patch_with_ink: Option<(String, i32)> = if is_white {
                // Fast CPU interior flood-fill mask: erases only inside the bubble's outline
                // so irregular/hexagonal/clipped white bubbles never cover adjacent artwork.
                build_white_bubble_erasure_patch(rgb, &cand, &line_boxes, true, patch_idx).ok().flatten()
            } else if inpaint && self.lama.is_some() {
                self.run_lama_inpaint_patch(rgb, &cand, &line_boxes, patch_idx).ok()
            } else if enclosing_bubble.is_some() {
                // Even without LaMa, irregular white bubbles with colored corners can use
                // strict interior white flood-fill instead of an opaque rectangular cover.
                build_white_bubble_erasure_patch(rgb, &cand, &line_boxes, false, patch_idx).ok().flatten()
            } else {
                None
            };
            let (inpaint_patch, ink_color_argb) = match patch_with_ink {
                Some((path, ink)) => (Some(path), Some(ink)),
                None => (None, None),
            };

            let nx1 = (cand.x1 / orig_w as f32).clamp(0.0, 1.0);
            let ny1 = (cand.y1 / orig_h as f32).clamp(0.0, 1.0);
            let nx2 = (cand.x2 / orig_w as f32).clamp(0.0, 1.0);
            let ny2 = (cand.y2 / orig_h as f32).clamp(0.0, 1.0);
            if nx2 <= nx1 || ny2 <= ny1 {
                continue;
            }

            regions.push(DetectedRegion {
                index: regions.len() + 1,
                kind: kind.to_string(),
                bbox: [nx1, ny1, nx2, ny2],
                text: trimmed.to_string(),
                confidence: cand.score,
                is_white_bubble: is_white,
                inpaint_patch,
                ink_color_argb,
            });
        }

        Ok(regions)
    }

    fn run_bubble_detector(&mut self, rgb: &RgbImage) -> Result<Vec<RawBox>> {
        let sess = self.detector.as_mut().ok_or_else(|| anyhow!("Detector not loaded"))?;
        let (orig_w, orig_h) = rgb.dimensions();
        let resized = crate::upscale::resize_rgb_bilinear(rgb, 640, 640)?;

        let mut img_data = vec![0f32; 3 * 640 * 640];
        let plane = 640 * 640;
        for (y, row) in resized.rows().enumerate() {
            for (x, px) in row.enumerate() {
                let idx = y * 640 + x;
                img_data[idx] = px[0] as f32 / 255.0;
                img_data[plane + idx] = px[1] as f32 / 255.0;
                img_data[2 * plane + idx] = px[2] as f32 / 255.0;
            }
        }

        let img_tensor = Tensor::from_array(([1usize, 3, 640, 640], img_data))?;
        let size_tensor = Tensor::from_array(([1usize, 2], vec![orig_w as i64, orig_h as i64]))?;

        let outputs = sess.run(ort::inputs![
            "images" => img_tensor,
            "orig_target_sizes" => size_tensor
        ])?;

        let (_, labels) = outputs
            .get("labels")
            .ok_or_else(|| anyhow!("Bubble detector missing 'labels' output"))?
            .try_extract_tensor::<i64>()?;
        let (_, boxes) = outputs
            .get("boxes")
            .ok_or_else(|| anyhow!("Bubble detector missing 'boxes' output"))?
            .try_extract_tensor::<f32>()?;
        let (_, scores) = outputs
            .get("scores")
            .ok_or_else(|| anyhow!("Bubble detector missing 'scores' output"))?
            .try_extract_tensor::<f32>()?;

        let count = labels.len().min(scores.len()).min(boxes.len() / 4);
        let mut results = Vec::new();
        for i in 0..count {
            let score = scores[i];
            if score < 0.35 {
                continue;
            }
            let x1 = boxes[i * 4].clamp(0.0, orig_w as f32);
            let y1 = boxes[i * 4 + 1].clamp(0.0, orig_h as f32);
            let x2 = boxes[i * 4 + 2].clamp(0.0, orig_w as f32);
            let y2 = boxes[i * 4 + 3].clamp(0.0, orig_h as f32);
            if x2 - x1 < 6.0 || y2 - y1 < 6.0 {
                continue;
            }
            results.push(RawBox {
                label: labels[i],
                score,
                x1,
                y1,
                x2,
                y2,
            });
        }
        Ok(results)
    }

    #[allow(clippy::type_complexity)]
    fn recognize_region_text(
        &mut self,
        page: &RgbImage,
        region: &RawBox,
    ) -> Result<(String, Vec<(f32, f32, f32, f32)>)> {
        let (pw, ph) = page.dimensions();
        let pad_x = ((region.x2 - region.x1) * 0.06).max(4.0);
        let pad_y = ((region.y2 - region.y1) * 0.06).max(4.0);
        let cx1 = (region.x1 - pad_x).max(0.0) as u32;
        let cy1 = (region.y1 - pad_y).max(0.0) as u32;
        let cx2 = (region.x2 + pad_x).min(pw as f32) as u32;
        let cy2 = (region.y2 + pad_y).min(ph as f32) as u32;
        if cx2 <= cx1 + 4 || cy2 <= cy1 + 4 {
            return Ok((String::new(), Vec::new()));
        }

        let crop = image::imageops::crop_imm(page, cx1, cy1, cx2 - cx1, cy2 - cy1).to_image();
        let line_boxes = self.run_ppocr_det(&crop)?;
        let page_line_boxes: Vec<(f32, f32, f32, f32)> = line_boxes
            .iter()
            .map(|(lx1, ly1, lx2, ly2)| {
                (
                    (cx1 + *lx1) as f32,
                    (cy1 + *ly1) as f32,
                    (cx1 + *lx2) as f32,
                    (cy1 + *ly2) as f32,
                )
            })
            .collect();

        let boxes_to_read = if line_boxes.is_empty() {
            vec![(0u32, 0u32, crop.width(), crop.height())]
        } else {
            line_boxes
        };

        // Determine whether this bubble is primarily vertical Japanese/Chinese text
        let vertical_votes = boxes_to_read
            .iter()
            .filter(|(x1, y1, x2, y2)| (*y2 - *y1) as f32 > (*x2 - *x1) as f32 * 1.35)
            .count();
        let is_vertical = vertical_votes * 2 >= boxes_to_read.len();

        let mut ordered = boxes_to_read;
        if is_vertical {
            // Vertical manga lines read right-to-left
            ordered.sort_by(|a, b| {
                let ax = (a.0 + a.2) / 2;
                let bx = (b.0 + b.2) / 2;
                bx.cmp(&ax)
            });
        } else {
            // Horizontal lines read top-to-bottom
            ordered.sort_by(|a, b| {
                let ay = (a.1 + a.3) / 2;
                let by = (b.1 + b.3) / 2;
                ay.cmp(&by)
            });
        }

        let mut pieces = Vec::new();
        for (lx1, ly1, lx2, ly2) in ordered {
            if lx2 <= lx1 + 2 || ly2 <= ly1 + 2 {
                continue;
            }
            let line_crop = image::imageops::crop_imm(&crop, lx1, ly1, lx2 - lx1, ly2 - ly1).to_image();
            let oriented = if (ly2 - ly1) as f32 > (lx2 - lx1) as f32 * 1.35 {
                image::imageops::rotate270(&line_crop)
            } else {
                line_crop
            };
            let line_text = self.run_ppocr_rec(&oriented)?;
            let t = line_text.trim();
            if !t.is_empty() {
                pieces.push(t.to_string());
            }
        }

        let joined = if is_vertical {
            pieces.join("")
        } else {
            pieces.join(" ")
        };
        Ok((joined, page_line_boxes))
    }

    fn run_ppocr_det(&mut self, crop: &RgbImage) -> Result<Vec<(u32, u32, u32, u32)>> {
        let sess = self.ppocr_det.as_mut().ok_or_else(|| anyhow!("PP-OCRv6 det not loaded"))?;
        let (cw, ch) = crop.dimensions();
        // Upscale tiny bubble crops so DBNet has crisp strokes; align to multiple of 32
        let min_target = 160.0f32;
        let max_target = 960.0f32;
        let max_dim = cw.max(ch) as f32;
        let scale = if max_dim < min_target {
            (min_target / max_dim).min(2.5)
        } else if max_dim > max_target {
            max_target / max_dim
        } else {
            1.0
        };
        let rw = (((cw as f32 * scale) / 32.0).round() as u32 * 32).max(32);
        let rh = (((ch as f32 * scale) / 32.0).round() as u32 * 32).max(32);

        let is_gpu = self.ppocr_det_ep.is_gpu();
        let (tensor_w, tensor_h) = if is_gpu {
            select_ppocr_det_bucket(rw, rh)
        } else {
            (rw, rh)
        };
        let rw = rw.min(tensor_w);
        let rh = rh.min(tensor_h);
        let resized = crate::upscale::resize_rgb_bilinear(crop, rw, rh)?;

        // CONSTRAINT: PaddleOCR DBNet expects BGR channel order with ImageNet normalization.
        // On GPU EPs (DirectML/WebGPU), pad into coarse shape buckets with normalized 0.0 to avoid
        // recompiling dynamic operator graphs and leaking VRAM across distinct bubble crop sizes.
        let mean = [0.485f32, 0.456, 0.406];
        let std = [0.229f32, 0.224, 0.225];
        let plane = (tensor_w * tensor_h) as usize;
        let mut data = vec![0f32; 3 * plane];
        for (y, row) in resized.rows().enumerate() {
            for (x, px) in row.enumerate() {
                let idx = y * (tensor_w as usize) + x;
                data[idx] = (px[2] as f32 / 255.0 - mean[0]) / std[0];
                data[plane + idx] = (px[1] as f32 / 255.0 - mean[1]) / std[1];
                data[2 * plane + idx] = (px[0] as f32 / 255.0 - mean[2]) / std[2];
            }
        }

        let input = Tensor::from_array(([1usize, 3, tensor_h as usize, tensor_w as usize], data))?;
        let outputs = sess.run(ort::inputs!["x" => input])?;
        let first_out = outputs
            .values()
            .next()
            .ok_or_else(|| anyhow!("PP-OCR det model produced no outputs"))?;
        let (shape, prob) = first_out.try_extract_tensor::<f32>()?;
        if shape.len() != 4 || shape[2] <= 0 || shape[3] <= 0 {
            return Ok(Vec::new());
        }
        let oh = shape[2] as usize;
        let ow = shape[3] as usize;
        if prob.len() < oh.saturating_mul(ow) {
            return Ok(Vec::new());
        }
        let valid_ow = if is_gpu {
            compute_valid_scaled_span(rw, tensor_w, ow)
        } else {
            ow
        };
        let valid_oh = if is_gpu {
            compute_valid_scaled_span(rh, tensor_h, oh)
        } else {
            oh
        };

        // Connected components on binary map (prob > 0.30) restricted to the valid unpadded region
        let mut visited = vec![false; oh * ow];
        let mut queue = VecDeque::new();
        let mut boxes = Vec::new();
        let sx = cw as f32 / valid_ow.max(1) as f32;
        let sy = ch as f32 / valid_oh.max(1) as f32;

        for y in 0..valid_oh {
            for x in 0..valid_ow {
                let idx = y * ow + x;
                if visited[idx] || prob[idx] <= 0.30 {
                    continue;
                }
                visited[idx] = true;
                queue.push_back((x, y));
                let (mut min_x, mut max_x, mut min_y, mut max_y) = (x, x, y, y);
                let mut count = 0usize;
                let mut score_sum = 0.0f32;

                while let Some((cx, cy)) = queue.pop_front() {
                    count += 1;
                    score_sum += prob[cy * ow + cx];
                    if cx < min_x { min_x = cx; }
                    if cx > max_x { max_x = cx; }
                    if cy < min_y { min_y = cy; }
                    if cy > max_y { max_y = cy; }

                    let dirs: [(isize, isize); 4] = [(-1, 0), (1, 0), (0, -1), (0, 1)];
                    for (dx, dy) in dirs {
                        let nx = cx as isize + dx;
                        let ny = cy as isize + dy;
                        if nx >= 0 && nx < valid_ow as isize && ny >= 0 && ny < valid_oh as isize {
                            let nidx = (ny as usize) * ow + (nx as usize);
                            if !visited[nidx] && prob[nidx] > 0.30 {
                                visited[nidx] = true;
                                queue.push_back((nx as usize, ny as usize));
                            }
                        }
                    }
                }

                if count < 12 || (score_sum / count as f32) < 0.45 {
                    continue;
                }
                let bw = (max_x - min_x + 1) as f32;
                let bh = (max_y - min_y + 1) as f32;
                let minor = bw.min(bh);
                let pad_x = (minor * 0.28).max(3.0);
                let pad_y = (minor * 0.28).max(3.0);
                let x1 = ((min_x as f32 - pad_x).max(0.0) * sx) as u32;
                let y1 = ((min_y as f32 - pad_y).max(0.0) * sy) as u32;
                let x2 = (((max_x as f32 + 1.0 + pad_x) * sx).min(cw as f32)) as u32;
                let y2 = (((max_y as f32 + 1.0 + pad_y) * sy).min(ch as f32)) as u32;
                if x2 > x1 + 3 && y2 > y1 + 3 {
                    boxes.push((x1, y1, x2, y2));
                }
            }
        }
        Ok(boxes)
    }

    fn run_ppocr_rec(&mut self, line: &RgbImage) -> Result<String> {
        let sess = self.ppocr_rec.as_mut().ok_or_else(|| anyhow!("PP-OCRv6 rec not loaded"))?;
        let (lw, lh) = line.dimensions();
        if lw < 2 || lh < 2 {
            return Ok(String::new());
        }
        let is_gpu = self.ppocr_rec_ep.is_gpu();
        let target_h = 48u32;
        let target_w = ((lw as f32 * (target_h as f32 / lh as f32)).round() as u32).clamp(16, 1280);
        let tensor_w = if is_gpu {
            select_ppocr_rec_bucket(target_w)
        } else {
            target_w
        };
        let resized = crate::upscale::resize_rgb_bilinear(line, target_w, target_h)?;

        // CONSTRAINT: PaddleOCR SVTR recognizer expects BGR channel order normalized to [-1, 1].
        // Pad right side with 1.0 (white paper background) into coarse width buckets on GPU EPs
        // to avoid a sharp white->gray edge step that can emit phantom CTC punctuation.
        let plane = (tensor_w * target_h) as usize;
        let fill_val = if is_gpu && tensor_w > target_w { 1.0f32 } else { 0.0f32 };
        let mut data = vec![fill_val; 3 * plane];
        for (y, row) in resized.rows().enumerate() {
            for (x, px) in row.enumerate() {
                let idx = y * (tensor_w as usize) + x;
                data[idx] = (px[2] as f32 / 255.0 - 0.5) / 0.5;
                data[plane + idx] = (px[1] as f32 / 255.0 - 0.5) / 0.5;
                data[2 * plane + idx] = (px[0] as f32 / 255.0 - 0.5) / 0.5;
            }
        }

        let input = Tensor::from_array(([1usize, 3, target_h as usize, tensor_w as usize], data))?;
        let outputs = sess.run(ort::inputs!["x" => input])?;
        let first_out = outputs
            .values()
            .next()
            .ok_or_else(|| anyhow!("PP-OCR rec model produced no outputs"))?;
        let (shape, logits) = first_out.try_extract_tensor::<f32>()?;
        if shape.len() != 3 || shape[1] <= 0 || shape[2] <= 0 {
            return Ok(String::new());
        }
        let steps = shape[1] as usize;
        let classes = shape[2] as usize;
        if logits.len() < steps.saturating_mul(classes) {
            return Ok(String::new());
        }
        let valid_steps = if is_gpu {
            compute_valid_scaled_span(target_w, tensor_w, steps)
                .saturating_add(1)
                .min(steps)
        } else {
            steps
        };

        // Greedy CTC decode restricted to valid unpadded time steps
        let mut out = String::new();
        let mut prev_idx = 0usize;
        for t in 0..valid_steps {
            let base = t * classes;
            let mut best_c = 0usize;
            let mut best_v = f32::NEG_INFINITY;
            for c in 0..classes {
                let v = logits[base + c];
                if v > best_v {
                    best_v = v;
                    best_c = c;
                }
            }
            if best_c != 0 && best_c != prev_idx {
                if let Some(ch) = self.ppocr_dict.get(best_c) {
                    out.push_str(ch);
                }
            }
            prev_idx = best_c;
        }
        Ok(out)
    }

    fn run_lama_inpaint_patch(
        &mut self,
        page: &RgbImage,
        region: &RawBox,
        text_lines: &[(f32, f32, f32, f32)],
        idx: usize,
    ) -> Result<(String, i32)> {
        let sess = self.lama.as_mut().ok_or_else(|| anyhow!("LaMa not loaded"))?;
        let (pw, ph) = page.dimensions();
        let bw = region.x2 - region.x1;
        let bh = region.y2 - region.y1;
        let ctx_side = (bw.max(bh) * 2.0).max(128.0);
        let cx = (region.x1 + region.x2) * 0.5;
        let cy = (region.y1 + region.y2) * 0.5;

        let wx1 = (cx - ctx_side * 0.5).max(0.0) as u32;
        let wy1 = (cy - ctx_side * 0.5).max(0.0) as u32;
        let wx2 = (cx + ctx_side * 0.5).min(pw as f32) as u32;
        let wy2 = (cy + ctx_side * 0.5).min(ph as f32) as u32;
        if wx2 <= wx1 + 8 || wy2 <= wy1 + 8 {
            return Err(anyhow!("Context window too small"));
        }

        let ctx_crop = image::imageops::crop_imm(page, wx1, wy1, wx2 - wx1, wy2 - wy1).to_image();
        let resized = crate::upscale::resize_rgb_bilinear(&ctx_crop, 512, 512)?;

        let sx = 512.0 / (wx2 - wx1) as f32;
        let sy = 512.0 / (wy2 - wy1) as f32;
        let mx1 = ((region.x1 - wx1 as f32) * sx).clamp(0.0, 511.0) as usize;
        let my1 = ((region.y1 - wy1 as f32) * sy).clamp(0.0, 511.0) as usize;
        let mx2 = ((region.x2 - wx1 as f32) * sx).clamp(0.0, 512.0) as usize;
        let my2 = ((region.y2 - wy1 as f32) * sy).clamp(0.0, 512.0) as usize;

        // Build precise text-line mask from PP-OCRv6 detections (dilated 5px in 512 space),
        // keeping surrounding artwork untouched; falls back to full region box if no line boxes.
        let plane = 512 * 512;
        let mut mask = vec![0u8; plane];
        let mut has_line_mask = false;
        if !text_lines.is_empty() {
            const PAD: isize = 5;
            for &(lx1, ly1, lx2, ly2) in text_lines {
                let rx1 = (((lx1 - wx1 as f32) * sx).floor() as isize - PAD).clamp(mx1 as isize, mx2 as isize) as usize;
                let ry1 = (((ly1 - wy1 as f32) * sy).floor() as isize - PAD).clamp(my1 as isize, my2 as isize) as usize;
                let rx2 = (((lx2 - wx1 as f32) * sx).ceil() as isize + PAD).clamp(mx1 as isize, mx2 as isize) as usize;
                let ry2 = (((ly2 - wy1 as f32) * sy).ceil() as isize + PAD).clamp(my1 as isize, my2 as isize) as usize;
                if rx2 > rx1 && ry2 > ry1 {
                    has_line_mask = true;
                    for y in ry1..ry2 {
                        let row_off = y * 512;
                        for x in rx1..rx2 {
                            mask[row_off + x] = 1;
                        }
                    }
                }
            }
        }
        if !has_line_mask {
            for y in my1..my2 {
                let row_off = y * 512;
                for x in mx1..mx2 {
                    mask[row_off + x] = 1;
                }
            }
        }

        let mut data = vec![0f32; 4 * plane];
        for y in 0..512 {
            for x in 0..512 {
                let i = y * 512 + x;
                if mask[i] != 0 {
                    data[3 * plane + i] = 1.0;
                } else {
                    let p = resized.get_pixel(x as u32, y as u32);
                    data[i] = p[0] as f32 / 255.0;
                    data[plane + i] = p[1] as f32 / 255.0;
                    data[2 * plane + i] = p[2] as f32 / 255.0;
                }
            }
        }

        let input = Tensor::from_array(([1usize, 4, 512, 512], data))?;
        let outputs = sess.run(ort::inputs!["input" => input])?;
        let first_out = outputs
            .values()
            .next()
            .ok_or_else(|| anyhow!("LaMa inpaint model produced no outputs"))?;
        let (_, out_slice) = first_out.try_extract_tensor::<f32>()?;
        if out_slice.len() < 3 * plane {
            return Err(anyhow!("Unexpected LaMa output size"));
        }

        let max_val = out_slice
            .iter()
            .step_by(257)
            .cloned()
            .fold(0.0f32, f32::max);
        let scale_255 = if max_val <= 1.5 { 255.0 } else { 1.0 };

        // Composite output: keep exact original sharp pixels outside the text mask,
        // apply a 2px Chebyshev feather ring computed via separable 1D dilation passes.
        let mut feather_lvl = vec![0u8; plane];
        if has_line_mask {
            // Distance 1 dilation: horizontal then vertical (3-wide box)
            let mut h1 = vec![0u8; plane];
            for y in 0..512 {
                let row = y * 512;
                for x in 0..512 {
                    if mask[row + x] != 0
                        || (x > 0 && mask[row + x - 1] != 0)
                        || (x + 1 < 512 && mask[row + x + 1] != 0)
                    {
                        h1[row + x] = 1;
                    }
                }
            }
            let mut d1 = vec![0u8; plane];
            for y in 0..512 {
                let row = y * 512;
                let y_prev = if y > 0 { (y - 1) * 512 } else { row };
                let y_next = if y + 1 < 512 { (y + 1) * 512 } else { row };
                for x in 0..512 {
                    if h1[row + x] != 0 || h1[y_prev + x] != 0 || h1[y_next + x] != 0 {
                        d1[row + x] = 1;
                    }
                }
            }
            // Distance 2 dilation from d1: horizontal then vertical
            let mut h2 = vec![0u8; plane];
            for y in 0..512 {
                let row = y * 512;
                for x in 0..512 {
                    if d1[row + x] != 0
                        || (x > 0 && d1[row + x - 1] != 0)
                        || (x + 1 < 512 && d1[row + x + 1] != 0)
                    {
                        h2[row + x] = 1;
                    }
                }
            }
            for y in 0..512 {
                let row = y * 512;
                let y_prev = if y > 0 { (y - 1) * 512 } else { row };
                let y_next = if y + 1 < 512 { (y + 1) * 512 } else { row };
                for x in 0..512 {
                    let i = row + x;
                    if d1[i] != 0 {
                        feather_lvl[i] = 1;
                    } else if h2[i] != 0 || h2[y_prev + x] != 0 || h2[y_next + x] != 0 {
                        feather_lvl[i] = 2;
                    }
                }
            }
        }

        let mut full_out = RgbImage::new(512, 512);
        let src_raw = resized.as_raw();
        let dst_raw = full_out.as_mut();
        for i in 0..plane {
            let p3 = i * 3;
            let alpha = if mask[i] != 0 {
                1.0f32
            } else if has_line_mask {
                match feather_lvl[i] {
                    1 => 0.60,
                    2 => 0.28,
                    _ => 0.0,
                }
            } else {
                1.0f32
            };
            if alpha <= 0.0 {
                dst_raw[p3] = src_raw[p3];
                dst_raw[p3 + 1] = src_raw[p3 + 1];
                dst_raw[p3 + 2] = src_raw[p3 + 2];
            } else {
                let lr = (out_slice[i] * scale_255).clamp(0.0, 255.0);
                let lg = (out_slice[plane + i] * scale_255).clamp(0.0, 255.0);
                let lb = (out_slice[2 * plane + i] * scale_255).clamp(0.0, 255.0);
                let inv = 1.0 - alpha;
                dst_raw[p3] = (lr * alpha + src_raw[p3] as f32 * inv).clamp(0.0, 255.0) as u8;
                dst_raw[p3 + 1] = (lg * alpha + src_raw[p3 + 1] as f32 * inv).clamp(0.0, 255.0) as u8;
                dst_raw[p3 + 2] = (lb * alpha + src_raw[p3 + 2] as f32 * inv).clamp(0.0, 255.0) as u8;
            }
        }

        let patch_w = (mx2.saturating_sub(mx1)).max(1) as u32;
        let patch_h = (my2.saturating_sub(my1)).max(1) as u32;
        let patch = image::imageops::crop_imm(&full_out, mx1 as u32, my1 as u32, patch_w, patch_h).to_image();

        let dir: PathBuf = std::env::temp_dir().join("gamanga-ocr-inpaint");
        std::fs::create_dir_all(&dir)?;
        let ts = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_millis())
            .unwrap_or(0);
        let out_path = dir.join(format!("patch_{}_{}.png", ts, idx));
        save_fast_png(&patch, &out_path)?;
        let ink = estimate_patch_ink_color(&patch);
        Ok((out_path.to_string_lossy().to_string(), ink))
    }
}

fn save_fast_png(img: &RgbImage, path: &Path) -> Result<()> {
    let (w, h) = img.dimensions();
    let file = File::create(path)?;
    let encoder = PngEncoder::new_with_quality(
        BufWriter::new(file),
        CompressionType::Fast,
        PngFilterType::Sub,
    );
    encoder.write_image(img.as_raw(), w, h, image::ExtendedColorType::Rgb8)?;
    Ok(())
}

pub const DARK_INK_ARGB: i32 = 0xFF14161A_u32 as i32;
pub const LIGHT_INK_ARGB: i32 = 0xFFF8FAFC_u32 as i32;

/// Estimate high-contrast foreground text ink color directly from an in-memory patch
/// using an 8x8 luma grid, avoiding redundant disk read and Skia PNG re-decode on the host.
pub fn estimate_patch_ink_color(patch: &RgbImage) -> i32 {
    let (w, h) = patch.dimensions();
    if w == 0 || h == 0 {
        return DARK_INK_ARGB;
    }
    let step_x = (w / 8).max(1);
    let step_y = (h / 8).max(1);
    let mut luma_sum = 0.0f64;
    let mut count = 0u64;
    let mut y = step_y / 2;
    while y < h {
        let mut x = step_x / 2;
        while x < w {
            let p = patch.get_pixel(x, y);
            luma_sum += 0.299 * (p[0] as f64) + 0.587 * (p[1] as f64) + 0.114 * (p[2] as f64);
            count += 1;
            x += step_x;
        }
        y += step_y;
    }
    if count > 0 && (luma_sum / count as f64) < 128.0 {
        LIGHT_INK_ARGB
    } else {
        DARK_INK_ARGB
    }
}

/// Fast CPU interior flood-fill erasure for white speech bubbles.
/// Erases only the neutral-white interior and enclosed text strokes strictly inside the bubble
/// outline, leaving all outside artwork / hair / irregular polygon borders 100% untouched.
fn build_white_bubble_erasure_patch(
    page: &RgbImage,
    region: &RawBox,
    text_lines: &[(f32, f32, f32, f32)],
    is_confirmed_white: bool,
    idx: usize,
) -> Result<Option<(String, i32)>> {
    let (pw, ph) = page.dimensions();
    let x1 = (region.x1.floor() as i32).clamp(0, pw.saturating_sub(1) as i32) as u32;
    let y1 = (region.y1.floor() as i32).clamp(0, ph.saturating_sub(1) as i32) as u32;
    let x2 = (region.x2.ceil() as i32).clamp(0, pw as i32) as u32;
    let y2 = (region.y2.ceil() as i32).clamp(0, ph as i32) as u32;
    if x2 <= x1 + 8 || y2 <= y1 + 8 {
        return Ok(None);
    }
    let w = (x2 - x1) as usize;
    let h = (y2 - y1) as usize;
    let total = w * h;
    let mut crop = image::imageops::crop_imm(page, x1, y1, w as u32, h as u32).to_image();

    // Neutral bright white check (low saturation guard prevents bleeding into skin/pastel hair)
    let mut is_white_px = vec![false; total];
    for y in 0..h {
        for x in 0..w {
            let p = crop.get_pixel(x as u32, y as u32);
            let max_c = p[0].max(p[1]).max(p[2]);
            let min_c = p[0].min(p[1]).min(p[2]);
            if min_c >= 216 && (max_c - min_c) <= 22 {
                is_white_px[y * w + x] = true;
            }
        }
    }

    // Build local text-line mask
    let mut text_mask = vec![false; total];
    let mut has_lines = false;
    for &(lx1, ly1, lx2, ly2) in text_lines {
        let rx1 = ((lx1 - x1 as f32).floor() as isize - 2).clamp(0, w as isize) as usize;
        let ry1 = ((ly1 - y1 as f32).floor() as isize - 2).clamp(0, h as isize) as usize;
        let rx2 = ((lx2 - x1 as f32).ceil() as isize + 2).clamp(0, w as isize) as usize;
        let ry2 = ((ly2 - y1 as f32).ceil() as isize + 2).clamp(0, h as isize) as usize;
        if rx2 > rx1 && ry2 > ry1 {
            has_lines = true;
            for y in ry1..ry2 {
                let row = y * w;
                for x in rx1..rx2 {
                    text_mask[row + x] = true;
                }
            }
        }
    }
    if !has_lines {
        if !is_confirmed_white {
            return Ok(None);
        }
        let mx1 = w / 6;
        let mx2 = (w * 5 / 6).max(mx1 + 1);
        let my1 = h / 6;
        let my2 = (h * 5 / 6).max(my1 + 1);
        for y in my1..my2 {
            let row = y * w;
            for x in mx1..mx2 {
                text_mask[row + x] = true;
            }
        }
    }

    // 1) Mark non-white artwork/outline connected to the outer boundary of the crop
    let mut border_artwork = vec![false; total];
    let mut q = VecDeque::new();
    for x in 0..w {
        for &y in &[0usize, h - 1] {
            let i = y * w + x;
            if !is_white_px[i] && !border_artwork[i] {
                border_artwork[i] = true;
                q.push_back((x, y));
            }
        }
    }
    for y in 0..h {
        for &x in &[0usize, w - 1] {
            let i = y * w + x;
            if !is_white_px[i] && !border_artwork[i] {
                border_artwork[i] = true;
                q.push_back((x, y));
            }
        }
    }
    let dirs: [(isize, isize); 4] = [(-1, 0), (1, 0), (0, -1), (0, 1)];
    while let Some((cx, cy)) = q.pop_front() {
        for (dx, dy) in dirs {
            let nx = cx as isize + dx;
            let ny = cy as isize + dy;
            if nx >= 0 && nx < w as isize && ny >= 0 && ny < h as isize {
                let nidx = (ny as usize) * w + (nx as usize);
                if !is_white_px[nidx] && !border_artwork[nidx] {
                    border_artwork[nidx] = true;
                    q.push_back((nx as usize, ny as usize));
                }
            }
        }
    }

    // 2) Flood-fill neutral white interior seeded from inside/around text_mask
    let mut white_interior = vec![false; total];
    let mut seed_count = 0usize;
    let mut text_area = 0usize;
    for y in 0..h {
        for x in 0..w {
            let i = y * w + x;
            if text_mask[i] {
                text_area += 1;
                if is_white_px[i] && !white_interior[i] {
                    white_interior[i] = true;
                    seed_count += 1;
                    q.push_back((x, y));
                }
            }
        }
    }
    if seed_count < 16 || (!is_confirmed_white && (seed_count as f32 / text_area.max(1) as f32) < 0.35) {
        return Ok(None);
    }

    let mut sum_r = 0u64;
    let mut sum_g = 0u64;
    let mut sum_b = 0u64;
    let mut interior_count = 0u64;
    while let Some((cx, cy)) = q.pop_front() {
        let p = crop.get_pixel(cx as u32, cy as u32);
        sum_r += p[0] as u64;
        sum_g += p[1] as u64;
        sum_b += p[2] as u64;
        interior_count += 1;
        for (dx, dy) in dirs {
            let nx = cx as isize + dx;
            let ny = cy as isize + dy;
            if nx >= 0 && nx < w as isize && ny >= 0 && ny < h as isize {
                let nidx = (ny as usize) * w + (nx as usize);
                if is_white_px[nidx] && !white_interior[nidx] {
                    white_interior[nidx] = true;
                    q.push_back((nx as usize, ny as usize));
                }
            }
        }
    }
    if interior_count < 32 {
        return Ok(None);
    }

    let fill_rgb = image::Rgb([
        (sum_r / interior_count).clamp(242, 255) as u8,
        (sum_g / interior_count).clamp(242, 255) as u8,
        (sum_b / interior_count).clamp(242, 255) as u8,
    ]);

    // 3) Paint interior text strokes (and enclosed non-border islands) with bubble white
    for y in 0..h {
        for x in 0..w {
            let i = y * w + x;
            if !border_artwork[i] && (white_interior[i] || text_mask[i]) {
                crop.put_pixel(x as u32, y as u32, fill_rgb);
            }
        }
    }

    let dir: PathBuf = std::env::temp_dir().join("gamanga-ocr-inpaint");
    std::fs::create_dir_all(&dir)?;
    let ts = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis())
        .unwrap_or(0);
    let out_path = dir.join(format!("patch_{}_{}.png", ts, idx));
    save_fast_png(&crop, &out_path)?;
    let ink = estimate_patch_ink_color(&crop);
    Ok(Some((out_path.to_string_lossy().to_string(), ink)))
}

fn box_iou(a: &RawBox, b: &RawBox) -> f32 {
    let ix1 = a.x1.max(b.x1);
    let iy1 = a.y1.max(b.y1);
    let ix2 = a.x2.min(b.x2);
    let iy2 = a.y2.min(b.y2);
    let iw = (ix2 - ix1).max(0.0);
    let ih = (iy2 - iy1).max(0.0);
    let inter = iw * ih;
    let area_a = (a.x2 - a.x1).max(0.0) * (a.y2 - a.y1).max(0.0);
    let area_b = (b.x2 - b.x1).max(0.0) * (b.y2 - b.y1).max(0.0);
    let union = area_a + area_b - inter;
    if union <= 1e-6 { 0.0 } else { inter / union }
}

fn box_containment(inner: &RawBox, outer: &RawBox) -> f32 {
    let ix1 = inner.x1.max(outer.x1);
    let iy1 = inner.y1.max(outer.y1);
    let ix2 = inner.x2.min(outer.x2);
    let iy2 = inner.y2.min(outer.y2);
    let inter = (ix2 - ix1).max(0.0) * (iy2 - iy1).max(0.0);
    let area = (inner.x2 - inner.x1).max(0.0) * (inner.y2 - inner.y1).max(0.0);
    if area <= 1e-6 { 0.0 } else { inter / area }
}

fn nms_boxes(mut boxes: Vec<RawBox>, iou_thresh: f32) -> Vec<RawBox> {
    boxes.sort_by(|a, b| b.score.total_cmp(&a.score));
    let mut kept = Vec::new();
    for cand in boxes {
        if kept.iter().all(|k| box_iou(k, &cand) < iou_thresh) {
            kept.push(cand);
        }
    }
    kept
}

fn is_clean_white_region(page: &RgbImage, b: &RawBox) -> bool {
    let (pw, ph) = page.dimensions();
    let x1 = (b.x1 as u32).min(pw.saturating_sub(1));
    let y1 = (b.y1 as u32).min(ph.saturating_sub(1));
    let x2 = (b.x2 as u32).min(pw.saturating_sub(1));
    let y2 = (b.y2 as u32).min(ph.saturating_sub(1));
    if x2 <= x1 + 2 || y2 <= y1 + 2 {
        return true;
    }
    // CONSTRAINT: Only treat a region as a clean pure-white bubble (skipping LaMa) when all 4 corners
    // and >= 88% of its perimeter are bright white; clipped/open bubbles touching characters or borders
    // must fall through to LaMa pixel-level erasure instead of drawing an opaque white oval over artwork.
    let is_bright_white = |x: u32, y: u32| -> bool {
        let p = page.get_pixel(x, y);
        p[0] >= 235 && p[1] >= 235 && p[2] >= 235
    };
    if !(is_bright_white(x1, y1)
        && is_bright_white(x2, y1)
        && is_bright_white(x1, y2)
        && is_bright_white(x2, y2))
    {
        return false;
    }
    let mut white_count = 0u32;
    let mut total = 0u32;
    let step_x = ((x2 - x1) / 12).max(1);
    let step_y = ((y2 - y1) / 12).max(1);
    let mut check = |x: u32, y: u32| {
        total += 1;
        if is_bright_white(x, y) {
            white_count += 1;
        }
    };
    let mut x = x1;
    while x <= x2 {
        check(x, y1);
        check(x, y2);
        x += step_x;
    }
    let mut y = y1;
    while y <= y2 {
        check(x1, y);
        check(x2, y);
        y += step_y;
    }
    total > 0 && (white_count as f32 / total as f32) >= 0.88
}

/// Heuristic post-OCR classifier for external hand-drawn SFX vs. unboxed dialogue/narration.
/// Keeps unboxed dialogue/monologue with sentence punctuation or multi-char CJK/Latin words,
/// while filtering pure katakana/hiragana/repetitive sound effects (e.g. "ケケケ", "タタタタタ", "ドーン").
fn is_likely_external_sfx(text: &str) -> bool {
    let mut has_sentence_punct = false;
    let mut cjk_hanzi = 0usize;
    let mut kana = 0usize;
    let mut latin = 0usize;
    let mut unique_chars = std::collections::HashSet::new();

    for ch in text.chars() {
        if ch.is_whitespace() {
            continue;
        }
        if matches!(
            ch,
            '？' | '?' | '。' | '、' | '…' | ',' | '.' | '「' | '」' | '『' | '』' | '：' | ':'
        ) {
            has_sentence_punct = true;
            continue;
        }
        if matches!(ch, '！' | '!' | 'ー' | '―' | '—' | '─' | '-' | '~' | '～' | 'っ' | 'ッ') {
            continue;
        }
        let code = ch as u32;
        if (0x4E00..=0x9FFF).contains(&code) || (0x3400..=0x4DBF).contains(&code) {
            cjk_hanzi += 1;
            unique_chars.insert(ch);
        } else if (0x3040..=0x30FF).contains(&code) || (0xFF66..=0xFF9F).contains(&code) {
            kana += 1;
            unique_chars.insert(ch);
        } else if ch.is_ascii_alphabetic() {
            latin += 1;
            unique_chars.insert(ch.to_ascii_lowercase());
        }
    }

    if has_sentence_punct {
        return false;
    }
    if cjk_hanzi == 0 && latin == 0 && kana > 0 {
        // Pure kana sound effect outside speech bubble (e.g. ケケケ, タタタタタ, ドーン)
        return true;
    }
    if unique_chars.len() <= 2 && cjk_hanzi <= 2 && latin <= 4 {
        // Single/repeated graphic character SFX (e.g. 咚咚, 轰, AHH)
        return true;
    }
    false
}

fn prune_inpaint_temp_dir() {
    let dir: PathBuf = std::env::temp_dir().join("gamanga-ocr-inpaint");
    let Ok(entries) = std::fs::read_dir(&dir) else {
        return;
    };
    let now = SystemTime::now();
    let mut files: Vec<(PathBuf, SystemTime)> = Vec::new();
    for entry in entries.flatten() {
        let path = entry.path();
        if !path.is_file() {
            continue;
        }
        let modified = entry
            .metadata()
            .and_then(|m| m.modified())
            .unwrap_or(UNIX_EPOCH);
        if now.duration_since(modified).map(|d| d.as_secs() > 1800).unwrap_or(false) {
            let _ = std::fs::remove_file(&path);
        } else {
            files.push((path, modified));
        }
    }
    const MAX_KEEP: usize = 150;
    if files.len() > MAX_KEEP {
        files.sort_by_key(|(_, t)| *t);
        for (path, _) in files.iter().take(files.len() - MAX_KEEP) {
            let _ = std::fs::remove_file(path);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn gpu_ep_preference_parsing_and_probe_order() {
        assert_eq!(
            GpuEpPreference::parse("").probe_order(),
            &[ActiveProvider::DirectML, ActiveProvider::WebGpu]
        );
        assert_eq!(
            GpuEpPreference::parse("directml").probe_order(),
            &[ActiveProvider::DirectML, ActiveProvider::WebGpu]
        );
        assert_eq!(
            GpuEpPreference::parse("WebGPU").probe_order(),
            &[ActiveProvider::WebGpu, ActiveProvider::DirectML]
        );
        assert_eq!(
            GpuEpPreference::parse("nvrtx").probe_order(),
            &[
                ActiveProvider::NvRtx,
                ActiveProvider::DirectML,
                ActiveProvider::WebGpu
            ]
        );
        assert_eq!(
            GpuEpPreference::parse("auto").probe_order(),
            &[
                ActiveProvider::NvRtx,
                ActiveProvider::DirectML,
                ActiveProvider::WebGpu
            ]
        );
        assert_eq!(
            GpuEpPreference::parse("unknown_value").probe_order(),
            &[ActiveProvider::DirectML, ActiveProvider::WebGpu]
        );
    }

    #[test]
    fn summarize_ocr_provider_formats_all_hybrid_and_cpu() {
        assert_eq!(
            summarize_ocr_provider(&[ActiveProvider::DirectML, ActiveProvider::DirectML]),
            "directml"
        );
        assert_eq!(
            summarize_ocr_provider(&[ActiveProvider::WebGpu, ActiveProvider::Cpu]),
            "webgpu+cpu"
        );
        assert_eq!(
            summarize_ocr_provider(&[ActiveProvider::NvRtx, ActiveProvider::NvRtx]),
            "nvrtx"
        );
        assert_eq!(
            summarize_ocr_provider(&[ActiveProvider::NvRtx, ActiveProvider::DirectML]),
            "nvrtx+directml"
        );
        assert_eq!(
            summarize_ocr_provider(&[
                ActiveProvider::NvRtx,
                ActiveProvider::DirectML,
                ActiveProvider::Cpu
            ]),
            "nvrtx+directml+cpu"
        );
        assert_eq!(
            summarize_ocr_provider(&[ActiveProvider::Cpu, ActiveProvider::Cpu]),
            "cpu"
        );
    }

    #[test]
    fn ppocr_gpu_shape_buckets_and_valid_spans() {
        assert_eq!(select_ppocr_det_bucket(160, 192), (192, 192));
        assert_eq!(select_ppocr_det_bucket(224, 320), (320, 320));
        assert_eq!(select_ppocr_det_bucket(352, 512), (480, 640));
        assert_eq!(select_ppocr_det_bucket(960, 1100), (960, 960));

        assert_eq!(select_ppocr_rec_bucket(16), 128);
        assert_eq!(select_ppocr_rec_bucket(128), 128);
        assert_eq!(select_ppocr_rec_bucket(129), 256);
        assert_eq!(select_ppocr_rec_bucket(600), 768);
        assert_eq!(select_ppocr_rec_bucket(1280), 1280);
        assert_eq!(select_ppocr_rec_bucket(1500), 1280);

        assert_eq!(compute_valid_scaled_span(160, 320, 320), 160);
        assert_eq!(compute_valid_scaled_span(100, 256, 64), 25);
        assert_eq!(compute_valid_scaled_span(256, 256, 64), 64);
        assert_eq!(compute_valid_scaled_span(10, 0, 64), 0);
    }
}
