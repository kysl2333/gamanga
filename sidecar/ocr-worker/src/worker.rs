use anyhow::Result;
use serde::{Deserialize, Serialize};
use std::path::Path;
use std::sync::Mutex;
use std::time::Instant;

use crate::panel::{DetectPanelsMemRequest, PanelBox, PanelPipeline};
use crate::pipeline::{init_ort_runtime, load_session_with_fallback, OcrPipeline};
use crate::upscale::{
    clear_upscale_task_cancelled, compute_downscale_target, decode_input_bytes, decode_input_image,
    is_upscale_task_cancelled, resize_rgb_simd, UpscalePipeline, UpscaleRunError,
};

#[derive(Debug, Deserialize)]
#[serde(tag = "cmd", rename_all = "snake_case")]
pub enum WorkerCommand {
    Ping,
    Warmup {
        detector_model: String,
        recognizer_tier: String,
        models_dir: String,
        #[serde(default = "default_true")]
        gpu: bool,
        #[serde(default)]
        inpaint: bool,
    },
    AnalyzePage {
        image_path: String,
        detector_model: String,
        recognizer_tier: String,
        models_dir: String,
        #[serde(default = "default_max_side")]
        max_side: u32,
        #[serde(default = "default_true")]
        gpu: bool,
        #[serde(default)]
        inpaint: bool,
        #[serde(default = "default_true")]
        exclude_external_sfx: bool,
    },
    UpscalePage {
        image_path: String,
        output_path: String,
        model_path: String,
        #[serde(default)]
        range_255: bool,
        #[serde(default = "default_tile_size")]
        tile_size: u32,
        #[serde(default = "default_tile_pad")]
        tile_pad: u32,
        #[serde(default = "default_true")]
        gpu: bool,
        #[serde(default)]
        ultra_light: bool,
        #[serde(default)]
        task_id: u64,
        #[serde(default = "default_true")]
        allow_cpu_fallback: bool,
    },
    UpscalePageShm {
        in_shm_name: String,
        in_len: usize,
        out_shm_name: String,
        out_cap: usize,
        model_path: String,
        #[serde(default)]
        range_255: bool,
        #[serde(default = "default_tile_size")]
        tile_size: u32,
        #[serde(default = "default_tile_pad")]
        tile_pad: u32,
        #[serde(default = "default_true")]
        gpu: bool,
        #[serde(default)]
        max_input_long_side: u32,
        #[serde(default)]
        max_input_pixels: u64,
        #[serde(default)]
        ultra_light: bool,
        #[serde(default)]
        task_id: u64,
        #[serde(default = "default_true")]
        allow_cpu_fallback: bool,
    },
    DetectPanels {
        image_path: String,
        #[serde(default)]
        model_path: String,
        #[serde(default = "default_true")]
        gpu: bool,
        #[serde(default = "default_true")]
        rtl: bool,
        #[serde(default = "default_panel_confidence")]
        confidence_threshold: f32,
        #[serde(default = "default_panel_max_side")]
        max_side: u32,
    },
    CancelUpscale {
        #[serde(default)]
        task_id: u64,
    },
    Unload {
        #[serde(default)]
        target: String,
    },
    Shutdown,
}

fn default_true() -> bool {
    true
}

fn default_max_side() -> u32 {
    1600
}

fn default_tile_size() -> u32 {
    256
}

fn default_tile_pad() -> u32 {
    16
}

fn default_panel_confidence() -> f32 {
    0.40
}

fn default_panel_max_side() -> u32 {
    1024
}

#[derive(Debug, Deserialize)]
pub struct UpscaleMemRequest {
    pub model_path: String,
    #[serde(default)]
    pub range_255: bool,
    #[serde(default = "default_tile_size")]
    pub tile_size: u32,
    #[serde(default = "default_tile_pad")]
    pub tile_pad: u32,
    #[serde(default = "default_true")]
    pub gpu: bool,
    #[serde(default)]
    pub max_input_long_side: u32,
    #[serde(default)]
    pub max_input_pixels: u64,
    #[serde(default)]
    pub ultra_light: bool,
    #[serde(default)]
    pub task_id: u64,
    #[serde(default = "default_true")]
    pub allow_cpu_fallback: bool,
}

#[derive(Debug, Deserialize)]
pub struct AnalyzeMemRequest {
    pub detector_model: String,
    pub recognizer_tier: String,
    pub models_dir: String,
    #[serde(default = "default_max_side")]
    pub max_side: u32,
    #[serde(default = "default_true")]
    pub gpu: bool,
    #[serde(default)]
    pub inpaint: bool,
    #[serde(default = "default_true")]
    pub exclude_external_sfx: bool,
}

#[derive(Debug, Serialize)]
pub struct DetectedRegion {
    pub index: usize,
    pub kind: String,
    /// Normalized [left, top, right, bottom] in 0..1 coordinates
    #[serde(rename = "box")]
    pub bbox: [f32; 4],
    pub text: String,
    pub confidence: f32,
    pub is_white_bubble: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub inpaint_patch: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub ink_color_argb: Option<i32>,
}

#[derive(Debug, Default, Serialize)]
pub struct WorkerResponse {
    pub ok: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub provider: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub elapsed_ms: Option<u128>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub regions: Option<Vec<DetectedRegion>>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub panels: Option<Vec<PanelBox>>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub suggested_rtl: Option<bool>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub output_width: Option<u32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub output_height: Option<u32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub input_width: Option<u32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub input_height: Option<u32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub downscaled_from_width: Option<u32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub downscaled_from_height: Option<u32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub cancelled: Option<bool>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub gpu_throttled: Option<bool>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}

impl WorkerResponse {
    pub fn ok(provider: Option<String>, elapsed_ms: Option<u128>) -> Self {
        Self {
            ok: true,
            provider,
            elapsed_ms,
            ..Self::default()
        }
    }

    pub fn err(elapsed_ms: Option<u128>, error: String) -> Self {
        Self {
            ok: false,
            elapsed_ms,
            error: Some(error),
            ..Self::default()
        }
    }
}

#[derive(Default)]
pub struct WorkerState {
    pub ocr: Option<OcrPipeline>,
    pub upscale: Option<UpscalePipeline>,
    pub panel: Option<PanelPipeline>,
}

impl WorkerState {
    pub fn unload_all(&mut self) {
        self.ocr = None;
        self.upscale = None;
        self.panel = None;
        crate::upscale::reset_thread_resizer();
        crate::dml_compute::reset_shared_dml_context();
    }

    fn current_provider(&self) -> Option<String> {
        self.ocr
            .as_ref()
            .map(|p| p.provider_label.clone())
            .or_else(|| self.upscale.as_ref().map(|p| p.provider_label.clone()))
            .or_else(|| self.panel.as_ref().map(|p| p.provider_label.clone()))
    }

    fn ensure_ocr(&mut self) -> Result<&mut OcrPipeline> {
        if self.ocr.is_none() {
            self.ocr = Some(OcrPipeline::new()?);
        }
        Ok(self.ocr.as_mut().expect("ocr initialized"))
    }

    fn ensure_upscale(&mut self) -> Result<&mut UpscalePipeline> {
        if self.upscale.is_none() {
            self.upscale = Some(UpscalePipeline::new()?);
        }
        Ok(self.upscale.as_mut().expect("upscale initialized"))
    }

    fn ensure_panel(&mut self) -> Result<&mut PanelPipeline> {
        if self.panel.is_none() {
            self.panel = Some(PanelPipeline::new()?);
        }
        Ok(self.panel.as_mut().expect("panel initialized"))
    }
}

/// Acquire the shared worker mutex, recovering once from panic poison by unloading stale sessions
/// and clearing the poison flag so subsequent inferences do not repeatedly tear down healthy models.
pub(crate) fn lock_worker_state(
    state_mutex: &Mutex<WorkerState>,
) -> std::sync::MutexGuard<'_, WorkerState> {
    match state_mutex.lock() {
        Ok(guard) => guard,
        Err(poisoned) => {
            let mut inner = poisoned.into_inner();
            inner.unload_all();
            state_mutex.clear_poison();
            inner
        }
    }
}

fn upscale_err_response(started: Instant, err: UpscaleRunError) -> WorkerResponse {
    let elapsed = Some(started.elapsed().as_millis());
    match err {
        UpscaleRunError::Cancelled => WorkerResponse {
            cancelled: Some(true),
            ..WorkerResponse::err(elapsed, "Upscale task cancelled".to_string())
        },
        UpscaleRunError::GpuThrottled(e) => WorkerResponse {
            gpu_throttled: Some(true),
            ..WorkerResponse::err(elapsed, e.to_string())
        },
        UpscaleRunError::Other(e) => WorkerResponse::err(elapsed, e.to_string()),
    }
}

const LOW_DEDICATED_VRAM_EVICT_BYTES: u64 = 3 * 1024 * 1024 * 1024;

struct CancelTaskGuard(u64);

impl Drop for CancelTaskGuard {
    fn drop(&mut self) {
        clear_upscale_task_cancelled(self.0);
    }
}

fn is_constrained_vram_adapter(adapter_info: Option<&crate::dxgi::GpuAdapterInfo>) -> bool {
    adapter_info
        .is_some_and(|info| info.is_integrated_uma || info.dedicated_bytes <= LOW_DEDICATED_VRAM_EVICT_BYTES)
}

fn should_evict_other_gpu_sessions(
    gpu: bool,
    range_255: bool,
    ultra_light: bool,
    adapter_info: Option<&crate::dxgi::GpuAdapterInfo>,
) -> bool {
    if !gpu || !range_255 || ultra_light {
        return false;
    }
    is_constrained_vram_adapter(adapter_info)
}

fn should_evict_heavy_upscale_for_gpu_workload(
    gpu: bool,
    adapter_info: Option<&crate::dxgi::GpuAdapterInfo>,
) -> bool {
    gpu && is_constrained_vram_adapter(adapter_info)
}

fn evict_heavy_upscale_if_needed(state: &mut WorkerState, gpu: bool) {
    // CONSTRAINT: On UMA iGPUs and <=3 GiB VRAM GPUs, heavy upscale (Real-CUGAN) and
    // OCR/LaMa/panel DirectML sessions must never coexist in VRAM or WDDM TDR will reset the driver.
    // Short-circuit before DXGI enumeration whenever no heavy GPU upscale session is resident.
    if !gpu
        || !state
            .upscale
            .as_ref()
            .is_some_and(|u| u.is_heavy_gpu_loaded())
    {
        return;
    }
    let adapter_info = crate::dxgi::query_primary_gpu_adapter();
    if should_evict_heavy_upscale_for_gpu_workload(gpu, adapter_info.as_ref()) {
        state.upscale = None;
    }
}

#[allow(clippy::too_many_arguments)]
fn run_upscale_infer_locked(
    state_mutex: &Mutex<WorkerState>,
    img: &image::RgbImage,
    grayscale: bool,
    model_path: &str,
    range_255: bool,
    tile_size: u32,
    tile_pad: u32,
    gpu: bool,
    ultra_light: bool,
    task_id: u64,
    allow_cpu_fallback: bool,
) -> std::result::Result<(crate::upscale::RawUpscaledImage, String), UpscaleRunError> {
    let adapter_info = if gpu {
        crate::dxgi::query_primary_gpu_adapter()
    } else {
        None
    };
    let evict_siblings =
        should_evict_other_gpu_sessions(gpu, range_255, ultra_light, adapter_info.as_ref());
    let mut guard = lock_worker_state(state_mutex);
    if is_upscale_task_cancelled(task_id) {
        return Err(UpscaleRunError::Cancelled);
    }
    let up = guard.ensure_upscale().map_err(UpscaleRunError::Other)?;
    // CONSTRAINT: Release OCR/panel sessions whenever heavy GPU upscale runs on iGPUs/low-VRAM
    // cards so they never remain resident alongside Real-CUGAN.
    if evict_siblings
        && (up.needs_gpu_reload(model_path, gpu)
            || guard.ocr.is_some()
            || guard.panel.is_some())
    {
        guard.ocr = None;
        guard.panel = None;
    }
    let up = guard.ensure_upscale().map_err(UpscaleRunError::Other)?;
    let raw_out = up.run_inference_raw(
        img,
        grayscale,
        model_path,
        range_255,
        tile_size,
        tile_pad,
        gpu,
        ultra_light,
        task_id,
        allow_cpu_fallback,
        adapter_info.as_ref(),
    )?;
    let provider = up.provider_label.clone();
    Ok((raw_out, provider))
}

/// In-memory zero-disk upscale: decodes encoded image bytes and runs optional SIMD pre-downscale
/// outside the GPU inference mutex, returning contiguous RGBA8888 bytes for direct Skia ingestion.
pub fn handle_upscale_mem_locked(
    state_mutex: &Mutex<WorkerState>,
    raw_json: &str,
    img_bytes: &[u8],
) -> (String, Option<Vec<u8>>) {
    let started = Instant::now();
    let req: UpscaleMemRequest = match serde_json::from_str(raw_json) {
        Ok(r) => r,
        Err(e) => {
            return (
                serialize_response(&WorkerResponse::err(
                    Some(started.elapsed().as_millis()),
                    format!("Invalid upscale_mem JSON: {}", e),
                )),
                None,
            );
        }
    };
    let (resp, rgba) = run_upscale_mem_core(state_mutex, &req, img_bytes, started);
    (serialize_response(&resp), rgba)
}

fn run_upscale_mem_core(
    state_mutex: &Mutex<WorkerState>,
    req: &UpscaleMemRequest,
    img_bytes: &[u8],
    started: Instant,
) -> (WorkerResponse, Option<Vec<u8>>) {
    let _cancel_guard = CancelTaskGuard(req.task_id);
    if is_upscale_task_cancelled(req.task_id) {
        return (upscale_err_response(started, UpscaleRunError::Cancelled), None);
    }
    let decoded = match crate::upscale::decode_input_bytes_with_alpha(img_bytes) {
        Ok(i) => i,
        Err(e) => {
            return (
                WorkerResponse::err(Some(started.elapsed().as_millis()), e.to_string()),
                None,
            );
        }
    };
    let alpha_orig = decoded.alpha;
    let decoded_rgb = decoded.rgb;
    let (orig_w, orig_h) = decoded_rgb.dimensions();
    if !is_upscale_input_size_valid(orig_w, orig_h) {
        return (
            WorkerResponse::err(
                Some(started.elapsed().as_millis()),
                format!("Input image too small for upscaling: {}x{}", orig_w, orig_h),
            ),
            None,
        );
    }
    let (img, downscaled_from) = if let Some((tw, th)) =
        compute_downscale_target(orig_w, orig_h, req.max_input_long_side, req.max_input_pixels)
    {
        match resize_rgb_simd(&decoded_rgb, tw, th) {
            Ok(resized) => (resized, Some((orig_w, orig_h))),
            Err(e) => {
                return (
                    WorkerResponse::err(Some(started.elapsed().as_millis()), e.to_string()),
                    None,
                );
            }
        }
    } else {
        (decoded_rgb, None)
    };
    let (in_w, in_h) = img.dimensions();
    let grayscale = crate::upscale::is_grayscale_manga(&img);

    let (raw_out, provider) = match run_upscale_infer_locked(
        state_mutex,
        &img,
        grayscale,
        &req.model_path,
        req.range_255,
        req.tile_size,
        req.tile_pad,
        req.gpu,
        req.ultra_light,
        req.task_id,
        req.allow_cpu_fallback,
    ) {
        Ok(pair) => pair,
        Err(e) => return (upscale_err_response(started, e), None),
    };
    if is_upscale_task_cancelled(req.task_id) {
        return (upscale_err_response(started, UpscaleRunError::Cancelled), None);
    }
    let (ow, oh, rgba) = match raw_out {
        crate::upscale::RawUpscaledImage::Luma(y_img) if !grayscale => {
            let (ow, oh) = y_img.dimensions();
            let upscaled_alpha = match alpha_orig {
                Some(a) => match crate::upscale::resize_gray_simd(&a, ow, oh) {
                    Ok(resized) => Some(resized),
                    Err(e) => {
                        return (
                            WorkerResponse::err(Some(started.elapsed().as_millis()), e.to_string()),
                            None,
                        );
                    }
                },
                None => None,
            };
            match crate::upscale::finalize_luma_color_to_rgba(img, y_img, upscaled_alpha.as_ref()) {
                Ok(buf) => (ow, oh, buf),
                Err(e) => {
                    return (
                        WorkerResponse::err(Some(started.elapsed().as_millis()), e.to_string()),
                        None,
                    );
                }
            }
        }
        other => {
            let (final_img, lut) = match crate::upscale::finalize_upscaled_output(&img, other, grayscale) {
                Ok(pair) => pair,
                Err(e) => {
                    return (
                        WorkerResponse::err(Some(started.elapsed().as_millis()), e.to_string()),
                        None,
                    );
                }
            };
            drop(img);
            let (ow, oh) = final_img.dimensions();
            let upscaled_alpha = match alpha_orig {
                Some(a) => match crate::upscale::resize_gray_simd(&a, ow, oh) {
                    Ok(resized) => Some(resized),
                    Err(e) => {
                        return (
                            WorkerResponse::err(Some(started.elapsed().as_millis()), e.to_string()),
                            None,
                        );
                    }
                },
                None => None,
            };
            let rgba = crate::upscale::pack_output_to_rgba_with_lut_and_alpha(
                &final_img,
                upscaled_alpha.as_ref(),
                lut.as_ref(),
            );
            (ow, oh, rgba)
        }
    };
    let resp = WorkerResponse {
        ok: true,
        provider: Some(provider),
        elapsed_ms: Some(started.elapsed().as_millis()),
        regions: None,
        panels: None,
        suggested_rtl: None,
        output_width: Some(ow),
        output_height: Some(oh),
        input_width: Some(in_w),
        input_height: Some(in_h),
        downscaled_from_width: downscaled_from.map(|(w, _)| w),
        downscaled_from_height: downscaled_from.map(|(_, h)| h),
        cancelled: None,
        gpu_throttled: None,
        error: None,
    };
    (resp, Some(rgba))
}

#[allow(clippy::too_many_arguments)]
fn run_detect_panels_on_rgb(
    state: &mut WorkerState,
    rgb: &image::RgbImage,
    model_path: &str,
    gpu: bool,
    rtl: bool,
    confidence_threshold: f32,
    max_side: u32,
    started: Instant,
) -> WorkerResponse {
    let trimmed = model_path.trim();
    if trimmed.is_empty() || !Path::new(trimmed).is_file() {
        let mut panels = crate::panel::detect_panels_classic(rgb, max_side);
        crate::panel::sort_panels_reading_order(&mut panels, rtl);
        return WorkerResponse {
            panels: Some(panels),
            ..WorkerResponse::ok(
                Some("classic".to_string()),
                Some(started.elapsed().as_millis()),
            )
        };
    }
    evict_heavy_upscale_if_needed(state, gpu);
    let p = match state.ensure_panel() {
        Ok(p) => p,
        Err(e) => return WorkerResponse::err(Some(started.elapsed().as_millis()), e.to_string()),
    };
    match p.detect_panels(rgb, model_path, gpu, rtl, confidence_threshold, max_side) {
        Ok(out) => WorkerResponse {
            panels: Some(out.panels),
            suggested_rtl: out.suggested_rtl,
            ..WorkerResponse::ok(
                Some(p.provider_label.clone()),
                Some(started.elapsed().as_millis()),
            )
        },
        Err(e) => WorkerResponse::err(Some(started.elapsed().as_millis()), e.to_string()),
    }
}

/// In-memory zero-disk manga panel detection for Guided View.
pub fn handle_detect_panels_mem_locked(
    state_mutex: &Mutex<WorkerState>,
    raw_json: &str,
    img_bytes: &[u8],
) -> String {
    let started = Instant::now();
    let req: DetectPanelsMemRequest = match serde_json::from_str(raw_json) {
        Ok(r) => r,
        Err(e) => {
            return serialize_response(&WorkerResponse::err(
                Some(started.elapsed().as_millis()),
                format!("Invalid detect_panels_mem JSON: {}", e),
            ));
        }
    };
    let rgb = match decode_input_bytes(img_bytes) {
        Ok(i) => i,
        Err(e) => {
            return serialize_response(&WorkerResponse::err(
                Some(started.elapsed().as_millis()),
                e.to_string(),
            ));
        }
    };
    let trimmed = req.model_path.trim();
    if trimmed.is_empty() || !Path::new(trimmed).is_file() {
        let mut panels = crate::panel::detect_panels_classic(&rgb, req.max_side);
        crate::panel::sort_panels_reading_order(&mut panels, req.rtl);
        let resp = WorkerResponse {
            panels: Some(panels),
            ..WorkerResponse::ok(
                Some("classic".to_string()),
                Some(started.elapsed().as_millis()),
            )
        };
        return serialize_response(&resp);
    }
    let mut guard = lock_worker_state(state_mutex);
    let resp = run_detect_panels_on_rgb(
        &mut guard,
        &rgb,
        &req.model_path,
        req.gpu,
        req.rtl,
        req.confidence_threshold,
        req.max_side,
        started,
    );
    serialize_response(&resp)
}

/// In-memory zero-disk OCR analysis: decodes image bytes outside the inference mutex.
pub fn handle_analyze_mem_locked(
    state_mutex: &Mutex<WorkerState>,
    raw_json: &str,
    img_bytes: &[u8],
) -> String {
    let started = Instant::now();
    let req: AnalyzeMemRequest = match serde_json::from_str(raw_json) {
        Ok(r) => r,
        Err(e) => {
            return serialize_response(&WorkerResponse::err(
                Some(started.elapsed().as_millis()),
                format!("Invalid analyze_mem JSON: {}", e),
            ));
        }
    };
    let rgb = match decode_input_bytes(img_bytes) {
        Ok(i) => i,
        Err(e) => {
            return serialize_response(&WorkerResponse::err(
                Some(started.elapsed().as_millis()),
                e.to_string(),
            ));
        }
    };
    let mut guard = lock_worker_state(state_mutex);
    evict_heavy_upscale_if_needed(&mut guard, req.gpu);
    let p = match guard.ensure_ocr() {
        Ok(p) => p,
        Err(e) => {
            return serialize_response(&WorkerResponse::err(
                Some(started.elapsed().as_millis()),
                e.to_string(),
            ));
        }
    };
    let resp = match p.analyze_rgb(
        &rgb,
        &req.detector_model,
        &req.recognizer_tier,
        &req.models_dir,
        req.max_side,
        req.gpu,
        req.inpaint,
        req.exclude_external_sfx,
    ) {
        Ok(regions) => WorkerResponse {
            regions: Some(regions),
            ..WorkerResponse::ok(
                Some(p.provider_label.clone()),
                Some(started.elapsed().as_millis()),
            )
        },
        Err(e) => WorkerResponse::err(Some(started.elapsed().as_millis()), e.to_string()),
    };
    serialize_response(&resp)
}

/// Dispatch one JSON-RPC request with fine-grained locking so upscale image decode
/// and output file write run outside the GPU inference mutex (CPU/GPU pipeline overlap).
pub fn handle_json_command_locked(state_mutex: &Mutex<WorkerState>, raw_json: &str) -> (String, bool) {
    let cmd: WorkerCommand = match serde_json::from_str(raw_json) {
        Ok(c) => c,
        Err(e) => {
            let resp = WorkerResponse::err(None, format!("Invalid JSON command: {}", e));
            return (serialize_response(&resp), false);
        }
    };

    if let WorkerCommand::UpscalePageShm {
        in_shm_name,
        in_len,
        out_shm_name,
        out_cap,
        model_path,
        range_255,
        tile_size,
        tile_pad,
        gpu,
        max_input_long_side,
        max_input_pixels,
        ultra_light,
        task_id,
        allow_cpu_fallback,
    } = cmd
    {
        let started = Instant::now();
        if is_upscale_task_cancelled(task_id) {
            clear_upscale_task_cancelled(task_id);
            return (
                serialize_response(&upscale_err_response(started, UpscaleRunError::Cancelled)),
                false,
            );
        }
        let req = UpscaleMemRequest {
            model_path,
            range_255,
            tile_size,
            tile_pad,
            gpu,
            max_input_long_side,
            max_input_pixels,
            ultra_light,
            task_id,
            allow_cpu_fallback,
        };
        let (resp, rgba_opt) = match crate::shm::with_shm_bytes(&in_shm_name, in_len, |img_bytes| {
            run_upscale_mem_core(state_mutex, &req, img_bytes, started)
        }) {
            Ok(pair) => pair,
            Err(e) => {
                return (
                    serialize_response(&WorkerResponse::err(
                        Some(started.elapsed().as_millis()),
                        e.to_string(),
                    )),
                    false,
                );
            }
        };
        if let Some(rgba) = rgba_opt {
            if let Err(e) = crate::shm::write_shm_bytes(&out_shm_name, out_cap, &rgba) {
                return (
                    serialize_response(&WorkerResponse::err(
                        Some(started.elapsed().as_millis()),
                        e.to_string(),
                    )),
                    false,
                );
            }
        }
        return (serialize_response(&resp), false);
    }

    if let WorkerCommand::UpscalePage {
        image_path,
        output_path,
        model_path,
        range_255,
        tile_size,
        tile_pad,
        gpu,
        ultra_light,
        task_id,
        allow_cpu_fallback,
    } = cmd
    {
        let started = Instant::now();
        let _cancel_guard = CancelTaskGuard(task_id);
        if is_upscale_task_cancelled(task_id) {
            return (
                serialize_response(&upscale_err_response(started, UpscaleRunError::Cancelled)),
                false,
            );
        }
        let decoded = match crate::upscale::decode_input_image_with_alpha(&image_path) {
            Ok(i) => i,
            Err(e) => {
                return (
                    serialize_response(&WorkerResponse::err(
                        Some(started.elapsed().as_millis()),
                        e.to_string(),
                    )),
                    false,
                );
            }
        };
        let grayscale = crate::upscale::is_grayscale_manga(&decoded.rgb);
        let (raw_out, provider) = match run_upscale_infer_locked(
            state_mutex,
            &decoded.rgb,
            grayscale,
            &model_path,
            range_255,
            tile_size,
            tile_pad,
            gpu,
            ultra_light,
            task_id,
            allow_cpu_fallback,
        ) {
            Ok(pair) => pair,
            Err(e) => return (serialize_response(&upscale_err_response(started, e)), false),
        };
        if is_upscale_task_cancelled(task_id) {
            return (
                serialize_response(&upscale_err_response(started, UpscaleRunError::Cancelled)),
                false,
            );
        }
        let (final_img, lut) = match crate::upscale::finalize_upscaled_output(&decoded.rgb, raw_out, grayscale) {
            Ok(pair) => pair,
            Err(e) => {
                return (
                    serialize_response(&WorkerResponse::err(
                        Some(started.elapsed().as_millis()),
                        e.to_string(),
                    )),
                    false,
                );
            }
        };
        drop(decoded.rgb);
        let (ow, oh) = final_img.dimensions();
        let upscaled_alpha = match decoded.alpha {
            Some(a) => match crate::upscale::resize_gray_simd(&a, ow, oh) {
                Ok(resized) => Some(resized),
                Err(e) => {
                    return (
                        serialize_response(&WorkerResponse::err(
                            Some(started.elapsed().as_millis()),
                            e.to_string(),
                        )),
                        false,
                    );
                }
            },
            None => None,
        };
        let resp = match crate::upscale::write_upscaled_image_with_lut_and_alpha(
            &final_img,
            upscaled_alpha.as_ref(),
            &output_path,
            lut.as_ref(),
        ) {
            Ok((ow, oh)) => WorkerResponse {
                output_width: Some(ow),
                output_height: Some(oh),
                ..WorkerResponse::ok(Some(provider), Some(started.elapsed().as_millis()))
            },
            Err(e) => WorkerResponse::err(Some(started.elapsed().as_millis()), e.to_string()),
        };
        return (serialize_response(&resp), false);
    }

    if let WorkerCommand::AnalyzePage {
        image_path,
        detector_model,
        recognizer_tier,
        models_dir,
        max_side,
        gpu,
        inpaint,
        exclude_external_sfx,
    } = cmd
    {
        let started = Instant::now();
        let rgb = match decode_input_image(&image_path) {
            Ok(i) => i,
            Err(e) => {
                return (
                    serialize_response(&WorkerResponse::err(
                        Some(started.elapsed().as_millis()),
                        e.to_string(),
                    )),
                    false,
                );
            }
        };
        let mut guard = lock_worker_state(state_mutex);
        evict_heavy_upscale_if_needed(&mut guard, gpu);
        let p = match guard.ensure_ocr() {
            Ok(p) => p,
            Err(e) => {
                return (
                    serialize_response(&WorkerResponse::err(
                        Some(started.elapsed().as_millis()),
                        e.to_string(),
                    )),
                    false,
                );
            }
        };
        let resp = match p.analyze_rgb(
            &rgb,
            &detector_model,
            &recognizer_tier,
            &models_dir,
            max_side,
            gpu,
            inpaint,
            exclude_external_sfx,
        ) {
            Ok(regions) => WorkerResponse {
                regions: Some(regions),
                ..WorkerResponse::ok(
                    Some(p.provider_label.clone()),
                    Some(started.elapsed().as_millis()),
                )
            },
            Err(e) => WorkerResponse::err(Some(started.elapsed().as_millis()), e.to_string()),
        };
        return (serialize_response(&resp), false);
    }

    if let WorkerCommand::DetectPanels {
        image_path,
        model_path,
        gpu,
        rtl,
        confidence_threshold,
        max_side,
    } = cmd
    {
        let started = Instant::now();
        let rgb = match decode_input_image(&image_path) {
            Ok(i) => i,
            Err(e) => {
                return (
                    serialize_response(&WorkerResponse::err(
                        Some(started.elapsed().as_millis()),
                        e.to_string(),
                    )),
                    false,
                );
            }
        };
        let mut guard = lock_worker_state(state_mutex);
        let resp = run_detect_panels_on_rgb(
            &mut guard,
            &rgb,
            &model_path,
            gpu,
            rtl,
            confidence_threshold,
            max_side,
            started,
        );
        return (serialize_response(&resp), false);
    }

    let mut guard = lock_worker_state(state_mutex);
    handle_parsed_command(&mut guard, cmd)
}

/// Dispatch one JSON-RPC request and return `(response_json, should_exit)`.
pub fn handle_json_command(state: &mut WorkerState, raw_json: &str) -> (String, bool) {
    let cmd: WorkerCommand = match serde_json::from_str(raw_json) {
        Ok(c) => c,
        Err(e) => {
            let resp = WorkerResponse::err(None, format!("Invalid JSON command: {}", e));
            return (serialize_response(&resp), false);
        }
    };
    handle_parsed_command(state, cmd)
}

fn handle_parsed_command(state: &mut WorkerState, cmd: WorkerCommand) -> (String, bool) {

    let started = Instant::now();
    let (resp, should_exit) = match cmd {
        WorkerCommand::Ping => {
            let provider = state
                .current_provider()
                .unwrap_or_else(|| "cpu".to_string());
            (
                WorkerResponse::ok(Some(provider), Some(started.elapsed().as_millis())),
                false,
            )
        }
        WorkerCommand::Warmup {
            detector_model,
            recognizer_tier,
            models_dir,
            gpu,
            inpaint,
        } => {
            evict_heavy_upscale_if_needed(state, gpu);
            let p = match state.ensure_ocr() {
                Ok(p) => p,
                Err(e) => {
                    return (
                        serialize_response(&WorkerResponse::err(
                            Some(started.elapsed().as_millis()),
                            e.to_string(),
                        )),
                        false,
                    );
                }
            };
            let r = match p.warmup(&detector_model, &recognizer_tier, &models_dir, gpu, inpaint) {
                Ok(()) => WorkerResponse::ok(
                    Some(p.provider_label.clone()),
                    Some(started.elapsed().as_millis()),
                ),
                Err(e) => WorkerResponse::err(Some(started.elapsed().as_millis()), e.to_string()),
            };
            (r, false)
        }
        WorkerCommand::AnalyzePage {
            image_path,
            detector_model,
            recognizer_tier,
            models_dir,
            max_side,
            gpu,
            inpaint,
            exclude_external_sfx,
        } => {
            evict_heavy_upscale_if_needed(state, gpu);
            let p = match state.ensure_ocr() {
                Ok(p) => p,
                Err(e) => {
                    return (
                        serialize_response(&WorkerResponse::err(
                            Some(started.elapsed().as_millis()),
                            e.to_string(),
                        )),
                        false,
                    );
                }
            };
            let r = match p.analyze_page(
                &image_path,
                &detector_model,
                &recognizer_tier,
                &models_dir,
                max_side,
                gpu,
                inpaint,
                exclude_external_sfx,
            ) {
                Ok(regions) => WorkerResponse {
                    regions: Some(regions),
                    ..WorkerResponse::ok(
                        Some(p.provider_label.clone()),
                        Some(started.elapsed().as_millis()),
                    )
                },
                Err(e) => WorkerResponse::err(Some(started.elapsed().as_millis()), e.to_string()),
            };
            (r, false)
        }
        WorkerCommand::UpscalePage {
            image_path,
            output_path,
            model_path,
            range_255,
            tile_size,
            tile_pad,
            gpu,
            ultra_light,
            ..
        } => {
            let up = match state.ensure_upscale() {
                Ok(up) => up,
                Err(e) => {
                    return (
                        serialize_response(&WorkerResponse::err(
                            Some(started.elapsed().as_millis()),
                            e.to_string(),
                        )),
                        false,
                    );
                }
            };
            let r = match up.upscale_page(
                &image_path,
                &output_path,
                &model_path,
                range_255,
                tile_size,
                tile_pad,
                gpu,
                ultra_light,
            ) {
                Ok((ow, oh)) => WorkerResponse {
                    output_width: Some(ow),
                    output_height: Some(oh),
                    ..WorkerResponse::ok(
                        Some(up.provider_label.clone()),
                        Some(started.elapsed().as_millis()),
                    )
                },
                Err(e) => WorkerResponse::err(Some(started.elapsed().as_millis()), e.to_string()),
            };
            (r, false)
        }
        WorkerCommand::DetectPanels {
            image_path,
            model_path,
            gpu,
            rtl,
            confidence_threshold,
            max_side,
        } => {
            let r = match decode_input_image(&image_path) {
                Ok(rgb) => run_detect_panels_on_rgb(
                    state,
                    &rgb,
                    &model_path,
                    gpu,
                    rtl,
                    confidence_threshold,
                    max_side,
                    started,
                ),
                Err(e) => WorkerResponse::err(Some(started.elapsed().as_millis()), e.to_string()),
            };
            (r, false)
        }
        WorkerCommand::CancelUpscale { task_id } => {
            crate::upscale::mark_upscale_task_cancelled(task_id);
            (
                WorkerResponse::ok(state.current_provider(), Some(started.elapsed().as_millis())),
                false,
            )
        }
        WorkerCommand::Unload { target } => {
            match target.as_str() {
                "upscale" => {
                    state.upscale = None;
                    crate::upscale::reset_thread_resizer();
                }
                "ocr" => {
                    state.ocr = None;
                }
                "panel" => {
                    state.panel = None;
                }
                _ => {
                    state.unload_all();
                }
            }
            (
                WorkerResponse::ok(
                    state.current_provider(),
                    Some(started.elapsed().as_millis()),
                ),
                false,
            )
        }
        WorkerCommand::UpscalePageShm { .. } => (
            WorkerResponse::err(
                Some(started.elapsed().as_millis()),
                "upscale_page_shm requires handle_json_command_locked".to_string(),
            ),
            false,
        ),
        WorkerCommand::Shutdown => {
            let provider = state.current_provider();
            state.unload_all();
            (WorkerResponse::ok(provider, Some(0)), true)
        }
    };

    (serialize_response(&resp), should_exit)
}

/// Reject tiny icon/empty inputs while allowing slender webtoon strips whose short edge
/// may be below 64px after aspect-preserving pre-downscale.
pub(crate) fn is_upscale_input_size_valid(orig_w: u32, orig_h: u32) -> bool {
    orig_w > 0 && orig_h > 0 && orig_w.max(orig_h) >= 64
}

fn serialize_response(resp: &WorkerResponse) -> String {
    serde_json::to_string(resp).unwrap_or_else(|_| {
        "{\"ok\":false,\"error\":\"Failed to serialize worker response\"}".to_string()
    })
}

pub fn inspect_model(path: &str, use_gpu: bool) -> Result<()> {
    let env = init_ort_runtime()?;
    let (session, ep) = load_session_with_fallback(&env, Path::new(path), use_gpu)?;
    println!("MODEL: {} (provider={})", path, ep.as_str());
    for inp in session.inputs() {
        println!("  IN : {} -> {:?}", inp.name(), inp.dtype());
    }
    for out in session.outputs() {
        println!("  OUT: {} -> {:?}", out.name(), out.dtype());
    }
    if let Ok(meta) = session.metadata() {
        if let Ok(keys) = meta.custom_keys() {
            for k in keys {
                let val_len = meta.custom(&k).map(|v| v.len()).unwrap_or(0);
                println!("  META: {} (len={})", k, val_len);
            }
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use image::codecs::png::PngEncoder;
    use image::{ImageEncoder, Rgb, RgbImage};

    #[test]
    fn upscale_input_size_check_allows_slender_strips_and_rejects_tiny_icons() {
        assert!(is_upscale_input_size_valid(19, 1920));
        assert!(is_upscale_input_size_valid(61, 1920));
        assert!(is_upscale_input_size_valid(1920, 19));
        assert!(is_upscale_input_size_valid(1, 64));
        assert!(is_upscale_input_size_valid(64, 64));

        assert!(!is_upscale_input_size_valid(0, 1920));
        assert!(!is_upscale_input_size_valid(1920, 0));
        assert!(!is_upscale_input_size_valid(63, 63));
        assert!(!is_upscale_input_size_valid(32, 48));
    }

    #[test]
    fn handle_upscale_mem_rejects_tiny_icon_but_accepts_slender_strip_past_size_gate() {
        let state = Mutex::new(WorkerState::default());
        let req = r#"{"model_path":"nonexistent-upscale-model.onnx","range_255":false,"tile_size":256,"tile_pad":16,"gpu":false}"#;

        let tiny = RgbImage::from_pixel(32, 48, Rgb([120, 120, 120]));
        let mut tiny_png = Vec::new();
        PngEncoder::new(&mut tiny_png)
            .write_image(tiny.as_raw(), 32, 48, image::ExtendedColorType::Rgb8)
            .unwrap();
        let (tiny_resp, tiny_out) = handle_upscale_mem_locked(&state, req, &tiny_png);
        assert!(tiny_out.is_none());
        assert!(
            tiny_resp.contains("Input image too small for upscaling"),
            "unexpected response for tiny image: {}",
            tiny_resp
        );

        let slender = RgbImage::from_pixel(19, 1920, Rgb([120, 120, 120]));
        let mut slender_png = Vec::new();
        PngEncoder::new(&mut slender_png)
            .write_image(slender.as_raw(), 19, 1920, image::ExtendedColorType::Rgb8)
            .unwrap();
        let (slender_resp, slender_out) = handle_upscale_mem_locked(&state, req, &slender_png);
        assert!(slender_out.is_none());
        assert!(
            !slender_resp.contains("Input image too small for upscaling"),
            "slender webtoon strip must pass the input size gate: {}",
            slender_resp
        );
    }

    #[test]
    fn constrained_vram_triggers_bidirectional_gpu_eviction() {
        let igpu = crate::dxgi::GpuAdapterInfo {
            description: "AMD Radeon(TM) Graphics".to_string(),
            vendor_id: 0x1002,
            dedicated_bytes: 2021 * 1024 * 1024,
            shared_bytes: 15 * 1024 * 1024 * 1024,
            available_local_bytes: Some(14 * 1024 * 1024 * 1024),
            is_integrated_uma: true,
        };
        let high_dgpu = crate::dxgi::GpuAdapterInfo {
            description: "NVIDIA GeForce RTX 4060".to_string(),
            vendor_id: 0x10DE,
            dedicated_bytes: 8 * 1024 * 1024 * 1024,
            shared_bytes: 16 * 1024 * 1024 * 1024,
            available_local_bytes: Some(7 * 1024 * 1024 * 1024),
            is_integrated_uma: false,
        };

        assert!(should_evict_other_gpu_sessions(true, true, false, Some(&igpu)));
        assert!(!should_evict_other_gpu_sessions(true, false, true, Some(&igpu)));
        assert!(!should_evict_other_gpu_sessions(true, true, false, Some(&high_dgpu)));

        assert!(should_evict_heavy_upscale_for_gpu_workload(true, Some(&igpu)));
        assert!(!should_evict_heavy_upscale_for_gpu_workload(false, Some(&igpu)));
        assert!(!should_evict_heavy_upscale_for_gpu_workload(true, Some(&high_dgpu)));
    }

    #[test]
    fn detect_panels_json_command_runs_classic_fallback_when_model_absent() {
        let state = Mutex::new(WorkerState::default());
        let tmp = std::env::temp_dir().join(format!(
            "gamanga-detect-panels-test-{}.png",
            std::process::id()
        ));
        let img = RgbImage::from_pixel(256, 256, Rgb([240, 240, 240]));
        img.save(&tmp).unwrap();
        let req = serde_json::json!({
            "cmd": "detect_panels",
            "image_path": tmp.to_string_lossy(),
            "model_path": "",
            "gpu": false,
            "rtl": true
        })
        .to_string();
        let (resp, should_exit) = handle_json_command_locked(&state, &req);
        let _ = std::fs::remove_file(&tmp);
        assert!(!should_exit);
        let parsed: serde_json::Value = serde_json::from_str(&resp).unwrap();
        assert_eq!(parsed["ok"].as_bool(), Some(true));
        assert_eq!(parsed["provider"].as_str(), Some("classic"));
        assert!(parsed["panels"].is_array());
    }

    #[test]
    fn cancel_upscale_command_marks_task_cancelled() {
        let state = Mutex::new(WorkerState::default());
        let tid = 987654321u64;
        clear_upscale_task_cancelled(tid);
        let req = serde_json::json!({ "cmd": "cancel_upscale", "task_id": tid }).to_string();
        let (resp, should_exit) = handle_json_command_locked(&state, &req);
        assert!(!should_exit);
        let parsed: serde_json::Value = serde_json::from_str(&resp).unwrap();
        assert_eq!(parsed["ok"].as_bool(), Some(true));
        assert!(is_upscale_task_cancelled(tid));
        clear_upscale_task_cancelled(tid);
    }
}
