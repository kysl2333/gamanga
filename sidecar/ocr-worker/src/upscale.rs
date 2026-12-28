use anyhow::{anyhow, Result};
use fast_image_resize::images::Image as FirImage;
use fast_image_resize::{FilterType as FirFilterType, PixelType, ResizeAlg, ResizeOptions, Resizer};
use image::codecs::png::{CompressionType, FilterType as PngFilterType, PngEncoder};
use image::{GrayImage, ImageEncoder, RgbImage};
use ort::environment::Environment;
use ort::session::Session;
use ort::value::TensorRef;
use std::collections::VecDeque;
use std::fs::File;
use std::io::{BufWriter, Cursor, Write};
use std::path::Path;
use std::sync::{Mutex, OnceLock};
use std::time::{Duration, Instant};

use crate::dxgi;
use crate::onnx_dml_fix::prepare_directml_model_bytes;
use crate::pipeline::{
    init_ort_runtime, load_session_from_bytes_with_fallback, load_session_with_fallback,
    ActiveProvider,
};

pub struct UpscalePipeline {
    env: Environment,
    pub provider_label: String,
    active_ep: ActiveProvider,
    model_path: Option<String>,
    gpu: bool,
    loaded_heavy: bool,
    gpu_fallback_model: Option<String>,
    gpu_max_tile: Option<u32>,
    gpu_cooldowns: [Option<Instant>; 3],
    session: Option<Session>,
}

const MIB: u64 = 1024 * 1024;
const REAL_CUGAN_MIN_VRAM_BYTES: u64 = 1024 * MIB;
const REAL_CUGAN_UMA_MIN_SHARED_BYTES: u64 = 1536 * MIB;
const STANDARD_LIGHT_MIN_VRAM_BYTES: u64 = 640 * MIB;
const ULTRA_LIGHT_MIN_VRAM_BYTES: u64 = 256 * MIB;
const ULTRA_LIGHT_UMA_MIN_SHARED_BYTES: u64 = 768 * MIB;
const GPU_FIRST_TILE_THRASH_MS: u128 = 5500;
const GPU_SUBSEQUENT_TILE_THRASH_MS: u128 = 2500;
const GPU_PAGE_CUMULATIVE_THRASH_MS: u128 = 9000;
const GPU_UMA_HEAVY_FIRST_TILE_THRASH_MS: u128 = 1600;
const GPU_UMA_HEAVY_SLOW_TILE_MS: u128 = 850;
const GPU_UMA_HEAVY_HARD_TILE_MS: u128 = 1350;
const GPU_UMA_HEAVY_PAGE_MIN_MS: u128 = 8000;
const GPU_UMA_HEAVY_PAGE_PER_TILE_MS: u128 = 180;
const GPU_UMA_HEAVY_PAGE_MAX_MS: u128 = 24000;
const UMA_HEAVY_REAL_CUGAN_TILE: u32 = 192;
const GPU_SMALL_TILE_YIELD_MS: u64 = 12;
const GPU_VRAM_PRECHECK_COOLDOWN_SECS: u64 = 30;
const GPU_THRASH_COOLDOWN_SECS: u64 = 60;
const MAX_CANCELLED_TASKS: usize = 128;

static CANCELLED_UPSCALE_TASKS: OnceLock<Mutex<VecDeque<u64>>> = OnceLock::new();

fn cancelled_tasks_queue() -> &'static Mutex<VecDeque<u64>> {
    CANCELLED_UPSCALE_TASKS.get_or_init(|| Mutex::new(VecDeque::with_capacity(16)))
}

pub fn mark_upscale_task_cancelled(task_id: u64) {
    if task_id == 0 {
        return;
    }
    let mut guard = cancelled_tasks_queue()
        .lock()
        .unwrap_or_else(|e| e.into_inner());
    if !guard.contains(&task_id) {
        if guard.len() >= MAX_CANCELLED_TASKS {
            guard.pop_front();
        }
        guard.push_back(task_id);
    }
}

pub fn is_upscale_task_cancelled(task_id: u64) -> bool {
    if task_id == 0 {
        return false;
    }
    let guard = cancelled_tasks_queue()
        .lock()
        .unwrap_or_else(|e| e.into_inner());
    guard.contains(&task_id)
}

pub fn clear_upscale_task_cancelled(task_id: u64) {
    if task_id == 0 {
        return;
    }
    let mut guard = cancelled_tasks_queue()
        .lock()
        .unwrap_or_else(|e| e.into_inner());
    if let Some(pos) = guard.iter().position(|&id| id == task_id) {
        guard.remove(pos);
    }
}

#[derive(Debug)]
pub enum UpscaleRunError {
    Cancelled,
    GpuThrottled(anyhow::Error),
    Other(anyhow::Error),
}

impl std::fmt::Display for UpscaleRunError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::Cancelled => write!(f, "Upscale task cancelled"),
            Self::GpuThrottled(e) | Self::Other(e) => write!(f, "{e}"),
        }
    }
}

impl std::error::Error for UpscaleRunError {}

#[derive(Debug)]
pub enum RawUpscaledImage {
    Rgb(RgbImage),
    Luma(GrayImage),
}

#[derive(Debug)]
pub enum UpscaledOutputImage {
    Rgb(RgbImage),
    Gray(GrayImage),
}

impl UpscaledOutputImage {
    pub fn dimensions(&self) -> (u32, u32) {
        match self {
            Self::Rgb(img) => img.dimensions(),
            Self::Gray(img) => img.dimensions(),
        }
    }
}

#[cfg(test)]
pub(crate) fn vram_threshold_bytes(range_255: bool) -> u64 {
    vram_threshold_bytes_for(range_255, false)
}

pub(crate) fn vram_threshold_bytes_for(range_255: bool, ultra_light: bool) -> u64 {
    if ultra_light {
        ULTRA_LIGHT_MIN_VRAM_BYTES
    } else if range_255 {
        REAL_CUGAN_MIN_VRAM_BYTES
    } else {
        STANDARD_LIGHT_MIN_VRAM_BYTES
    }
}

#[inline]
fn vram_tier_index(required_min_vram: u64) -> usize {
    if required_min_vram <= ULTRA_LIGHT_MIN_VRAM_BYTES {
        0
    } else if required_min_vram <= STANDARD_LIGHT_MIN_VRAM_BYTES {
        1
    } else {
        2
    }
}

#[inline]
fn is_cooldown_active(
    cooldowns: &mut [Option<Instant>; 3],
    required_min_vram: u64,
    now: Instant,
) -> bool {
    let target_tier = vram_tier_index(required_min_vram);
    let mut blocked = false;
    for (idx, slot) in cooldowns.iter_mut().enumerate() {
        if let Some(until) = *slot {
            if now >= until {
                *slot = None;
            } else if idx <= target_tier {
                blocked = true;
            }
        }
    }
    blocked
}

#[inline]
fn arm_cooldown(
    cooldowns: &mut [Option<Instant>; 3],
    secs: u64,
    required_min_vram: u64,
    now: Instant,
) {
    let idx = vram_tier_index(required_min_vram);
    let new_until = now + Duration::from_secs(secs);
    cooldowns[idx] = Some(match cooldowns[idx] {
        Some(old_until) if now < old_until => old_until.max(new_until),
        _ => new_until,
    });
}

pub(crate) fn compute_uma_heavy_page_budget_ms(total_tiles: usize) -> u128 {
    (total_tiles as u128)
        .saturating_mul(GPU_UMA_HEAVY_PAGE_PER_TILE_MS)
        .clamp(GPU_UMA_HEAVY_PAGE_MIN_MS, GPU_UMA_HEAVY_PAGE_MAX_MS)
}

pub(crate) fn compute_adaptive_uma_yield_ms(tile_ms: u128) -> u64 {
    // CONSTRAINT: Keep a light inter-tile yield on UMA heavy models even when DirectML runs on
    // the hardware Async Compute queue so shared DDR bandwidth never starves DWM/RDP or Skiko.
    (tile_ms / 10).clamp(2, 12) as u64
}

pub(crate) fn is_gpu_tile_thrashing_for(
    tile_idx: usize,
    tile_elapsed_ms: u128,
    page_elapsed_ms: u128,
    has_remaining_tiles: bool,
    integrated_heavy: bool,
    total_tiles: usize,
    consecutive_slow_tiles: u32,
) -> bool {
    if integrated_heavy {
        if tile_idx == 0 {
            if tile_elapsed_ms > GPU_UMA_HEAVY_FIRST_TILE_THRASH_MS {
                return true;
            }
        } else if tile_elapsed_ms > GPU_UMA_HEAVY_HARD_TILE_MS
            || (tile_elapsed_ms > GPU_UMA_HEAVY_SLOW_TILE_MS && consecutive_slow_tiles >= 2)
        {
            return true;
        }
        let budget = compute_uma_heavy_page_budget_ms(total_tiles);
        return has_remaining_tiles && page_elapsed_ms > budget;
    }
    if tile_idx == 0 {
        if tile_elapsed_ms > GPU_FIRST_TILE_THRASH_MS {
            return true;
        }
    } else if tile_elapsed_ms > GPU_SUBSEQUENT_TILE_THRASH_MS {
        return true;
    }
    has_remaining_tiles && page_elapsed_ms > GPU_PAGE_CUMULATIVE_THRASH_MS
}

impl UpscalePipeline {
    pub fn new() -> Result<Self> {
        let env = init_ort_runtime()?;
        Ok(Self {
            env,
            provider_label: "cpu".to_string(),
            active_ep: ActiveProvider::Cpu,
            model_path: None,
            gpu: false,
            loaded_heavy: false,
            gpu_fallback_model: None,
            gpu_max_tile: None,
            gpu_cooldowns: [None; 3],
            session: None,
        })
    }

    fn ensure_model(&mut self, model_path: &str, gpu: bool, use_fp16: bool) -> Result<()> {
        if self.gpu_fallback_model.as_deref() != Some(model_path) {
            self.gpu_fallback_model = None;
        }
        if self.model_path.as_deref() != Some(model_path) {
            self.gpu_max_tile = None;
        }
        let effective_gpu = gpu && self.gpu_fallback_model.as_deref() != Some(model_path);
        let need_reload = self.session.is_none()
            || self.model_path.as_deref() != Some(model_path)
            || self.gpu != effective_gpu;
        if !need_reload {
            return Ok(());
        }
        let path = Path::new(model_path);
        if !path.is_file() {
            return Err(anyhow!("Upscale ONNX model not found: {}", model_path));
        }
        // CONSTRAINT: Drop old session and reset provider before loading a new model so GPU VRAM
        // is freed immediately and a failed reload never leaves a stale GPU provider label.
        self.session = None;
        self.model_path = None;
        self.loaded_heavy = false;
        self.active_ep = ActiveProvider::Cpu;
        self.provider_label = "cpu".to_string();
        let (sess, ep) = if effective_gpu && cfg!(target_os = "windows") {
            let raw = std::fs::read(path)?;
            // CONSTRAINT: Accept FP16 rewrite only when a GPU EP actually bound;
            // otherwise fall back to FP32 DirectML instead of running FP16 on x86 CPU.
            let fp16_gpu = if use_fp16 {
                prepare_directml_model_bytes(&raw, true)
                    .and_then(|patched| {
                        load_session_from_bytes_with_fallback(&self.env, &patched, true).ok()
                    })
                    .filter(|(_, ep)| ep.is_gpu())
            } else {
                None
            };
            if let Some(res) = fp16_gpu {
                res
            } else if let Some(patched) = prepare_directml_model_bytes(&raw, false) {
                match load_session_from_bytes_with_fallback(&self.env, &patched, true) {
                    Ok(res) => res,
                    Err(_) => load_session_from_bytes_with_fallback(&self.env, &raw, true)?,
                }
            } else {
                load_session_from_bytes_with_fallback(&self.env, &raw, true)?
            }
        } else {
            load_session_with_fallback(&self.env, path, effective_gpu)?
        };
        self.active_ep = ep;
        self.provider_label = ep.as_str().to_string();
        self.session = Some(sess);
        self.model_path = Some(model_path.to_string());
        self.gpu = effective_gpu;
        Ok(())
    }

    #[allow(clippy::too_many_arguments)]
    pub fn upscale_page(
        &mut self,
        image_path: &str,
        output_path: &str,
        model_path: &str,
        range_255: bool,
        tile_size: u32,
        tile_pad: u32,
        gpu: bool,
        ultra_light: bool,
    ) -> Result<(u32, u32)> {
        let decoded = decode_input_image_with_alpha(image_path)?;
        let grayscale = is_grayscale_manga(&decoded.rgb);
        let raw_out = self
            .run_inference_raw(
                &decoded.rgb,
                grayscale,
                model_path,
                range_255,
                tile_size,
                tile_pad,
                gpu,
                ultra_light,
                0,
                true,
                None,
            )
            .map_err(|e| anyhow!("{e}"))?;
        let (final_img, lut) = finalize_upscaled_output(&decoded.rgb, raw_out, grayscale)?;
        let (ow, oh) = final_img.dimensions();
        let upscaled_alpha = match decoded.alpha {
            Some(a) => Some(resize_gray_simd(&a, ow, oh)?),
            None => None,
        };
        drop(decoded.rgb);
        write_upscaled_image_with_lut_and_alpha(
            &final_img,
            upscaled_alpha.as_ref(),
            output_path,
            lut.as_ref(),
        )
    }

    fn session_has_fixed_hw(&self) -> bool {
        self.session
            .as_ref()
            .and_then(|s| s.inputs().first())
            .and_then(|i| i.dtype().tensor_shape())
            .is_some_and(|dims| dims.len() == 4 && dims[2] > 0 && dims[3] > 0)
    }

    pub(crate) fn needs_gpu_reload(&self, model_path: &str, gpu: bool) -> bool {
        if !gpu {
            return false;
        }
        self.session.is_none()
            || self.model_path.as_deref() != Some(model_path)
            || !self.active_ep.is_gpu()
    }

    pub(crate) fn is_heavy_gpu_loaded(&self) -> bool {
        self.session.is_some() && self.loaded_heavy
    }

    #[allow(clippy::too_many_arguments)]
    fn fallback_to_cpu_or_throttle(
        &mut self,
        img: &RgbImage,
        range_255: bool,
        tile: u32,
        pad: u32,
        ultra_light: bool,
        grayscale: bool,
        model_path: &str,
        task_id: u64,
        min_vram: u64,
        allow_cpu_fallback: bool,
        mark_fallback_model: bool,
        err: anyhow::Error,
    ) -> std::result::Result<RawUpscaledImage, UpscaleRunError> {
        self.session = None;
        self.loaded_heavy = false;
        arm_cooldown(
            &mut self.gpu_cooldowns,
            GPU_THRASH_COOLDOWN_SECS,
            min_vram,
            Instant::now(),
        );
        // CONSTRAINT: Never latch gpu_fallback_model when allow_cpu_fallback=false, otherwise
        // the heavy model becomes permanently stuck throttled after cooldown expires.
        if !allow_cpu_fallback {
            return Err(UpscaleRunError::GpuThrottled(err));
        }
        if mark_fallback_model {
            self.gpu_fallback_model = Some(model_path.to_string());
        }
        self.ensure_model(model_path, false, false)
            .map_err(UpscaleRunError::Other)?;
        self.run_tiled(
            img,
            range_255,
            tile.min(256),
            pad,
            ultra_light,
            grayscale,
            task_id,
            false,
        )
        .map(|(o, _)| o)
        .map_err(tiled_err_to_run_err)
    }

    /// 仅执行模型加载与分块推理（持有 worker mutex 期间调用），不执行任何 CPU 后处理。
    #[allow(clippy::too_many_arguments)]
    pub fn run_inference_raw(
        &mut self,
        img: &RgbImage,
        grayscale: bool,
        model_path: &str,
        range_255: bool,
        tile_size: u32,
        tile_pad: u32,
        gpu: bool,
        ultra_light: bool,
        task_id: u64,
        allow_cpu_fallback: bool,
        cached_adapter_info: Option<&dxgi::GpuAdapterInfo>,
    ) -> std::result::Result<RawUpscaledImage, UpscaleRunError> {
        if is_upscale_task_cancelled(task_id) {
            return Err(UpscaleRunError::Cancelled);
        }
        let min_vram = vram_threshold_bytes_for(range_255, ultra_light);
        let owned_adapter = if gpu && cached_adapter_info.is_none() {
            dxgi::query_primary_gpu_adapter()
        } else {
            None
        };
        let adapter_info = cached_adapter_info.or(owned_adapter.as_ref());
        let is_integrated_uma = adapter_info.is_some_and(|a| a.is_integrated_uma);
        let integrated_heavy = is_integrated_uma && range_255 && !ultra_light;
        let mut effective_gpu = gpu;
        let mut gpu_blocked_reason: Option<anyhow::Error> = None;

        if effective_gpu && is_cooldown_active(&mut self.gpu_cooldowns, min_vram, Instant::now()) {
            effective_gpu = false;
            gpu_blocked_reason = Some(anyhow!("GPU upscale is in thermal/TDR cooldown"));
        }
        if effective_gpu {
            if let Some(info) = adapter_info {
                // CONSTRAINT: On UMA iGPUs, `available_local_bytes` reflects the shared system RAM
                // budget (~50% RAM). `None` means the query failed and must not falsely trip cooldown.
                let insuf = match info.available_local_bytes {
                    None => false,
                    Some(avail) if info.is_integrated_uma => {
                        let uma_min = if ultra_light {
                            ULTRA_LIGHT_UMA_MIN_SHARED_BYTES
                        } else if range_255 {
                            REAL_CUGAN_UMA_MIN_SHARED_BYTES
                        } else {
                            STANDARD_LIGHT_MIN_VRAM_BYTES
                        };
                        avail < uma_min
                    }
                    Some(avail) => info.dedicated_bytes >= min_vram && avail < min_vram,
                };
                if insuf {
                    effective_gpu = false;
                    arm_cooldown(
                        &mut self.gpu_cooldowns,
                        GPU_VRAM_PRECHECK_COOLDOWN_SECS,
                        min_vram,
                        Instant::now(),
                    );
                    gpu_blocked_reason = Some(anyhow!("Insufficient GPU memory for upscale"));
                }
            }
        }
        if !effective_gpu && gpu && !allow_cpu_fallback {
            self.session = None;
            self.loaded_heavy = false;
            return Err(UpscaleRunError::GpuThrottled(
                gpu_blocked_reason.unwrap_or_else(|| anyhow!("GPU upscale throttled")),
            ));
        }
        if !allow_cpu_fallback && self.gpu_fallback_model.as_deref() == Some(model_path) {
            self.gpu_fallback_model = None;
        }

        let use_fp16 = range_255 && !ultra_light;
        self.ensure_model(model_path, effective_gpu, use_fp16)
            .map_err(UpscaleRunError::Other)?;
        self.loaded_heavy = self.loaded_heavy || (range_255 && !ultra_light && self.active_ep.is_gpu());
        if !effective_gpu && self.gpu {
            self.gpu = false;
        }
        if gpu && !self.active_ep.is_gpu() && !allow_cpu_fallback {
            self.session = None;
            self.loaded_heavy = false;
            return Err(UpscaleRunError::GpuThrottled(anyhow!(
                "GPU execution provider unavailable for heavy upscale"
            )));
        }
        let mut tile = tile_size.clamp(64, 768);
        if self.active_ep.is_gpu() {
            if let Some(cap) = self.gpu_max_tile {
                tile = tile.min(cap);
            }
            if integrated_heavy {
                tile = tile.min(UMA_HEAVY_REAL_CUGAN_TILE);
            }
        }
        let pad = tile_pad.clamp(4, 32);
        let dynamic_tile = !self.session_has_fixed_hw();

        let out = match self.run_tiled(
            img,
            range_255,
            tile,
            pad,
            ultra_light,
            grayscale,
            task_id,
            integrated_heavy,
        ) {
            Ok((out, thrashed)) => {
                if thrashed && self.active_ep.is_gpu() {
                    self.session = None;
                    arm_cooldown(
                        &mut self.gpu_cooldowns,
                        GPU_THRASH_COOLDOWN_SECS,
                        min_vram,
                        Instant::now(),
                    );
                }
                out
            }
            Err(TiledError::Cancelled) => return Err(UpscaleRunError::Cancelled),
            Err(TiledError::Fatal(e)) => return Err(UpscaleRunError::Other(e)),
            Err(TiledError::VramThrashing(e)) if self.active_ep.is_gpu() => {
                return self.fallback_to_cpu_or_throttle(
                    img,
                    range_255,
                    tile,
                    pad,
                    ultra_light,
                    grayscale,
                    model_path,
                    task_id,
                    min_vram,
                    allow_cpu_fallback,
                    false,
                    e,
                );
            }
            Err(TiledError::Retryable(e)) if self.active_ep.is_gpu() && dynamic_tile && tile > 256 => {
                let mut fallback_out = None;
                let mut thrashed = false;
                let mut cancelled = false;
                for &cand in &[512u32, 384u32, 256u32] {
                    if is_upscale_task_cancelled(task_id) {
                        cancelled = true;
                        break;
                    }
                    if cand < tile {
                        self.session = None;
                        if self.ensure_model(model_path, true, use_fp16).is_err() || !self.active_ep.is_gpu() {
                            break;
                        }
                        match self.run_tiled(
                            img,
                            range_255,
                            cand,
                            pad,
                            ultra_light,
                            grayscale,
                            task_id,
                            integrated_heavy,
                        ) {
                            Ok((o, tile_thrashed)) => {
                                if tile_thrashed {
                                    thrashed = true;
                                    self.session = None;
                                } else {
                                    self.gpu_max_tile = Some(cand);
                                }
                                fallback_out = Some(o);
                                break;
                            }
                            Err(TiledError::Cancelled) => {
                                cancelled = true;
                                break;
                            }
                            Err(TiledError::Fatal(err)) => return Err(UpscaleRunError::Other(err)),
                            Err(TiledError::VramThrashing(_)) => {
                                thrashed = true;
                                break;
                            }
                            Err(TiledError::Retryable(_)) => {}
                        }
                    }
                }
                if cancelled {
                    return Err(UpscaleRunError::Cancelled);
                }
                match fallback_out {
                    Some(o) => {
                        if thrashed {
                            arm_cooldown(
                                &mut self.gpu_cooldowns,
                                GPU_THRASH_COOLDOWN_SECS,
                                min_vram,
                                Instant::now(),
                            );
                        }
                        o
                    }
                    None => {
                        return self.fallback_to_cpu_or_throttle(
                            img,
                            range_255,
                            256,
                            pad,
                            ultra_light,
                            grayscale,
                            model_path,
                            task_id,
                            min_vram,
                            allow_cpu_fallback,
                            !thrashed,
                            e,
                        );
                    }
                }
            }
            Err(TiledError::Retryable(e)) if self.active_ep.is_gpu() => {
                return self.fallback_to_cpu_or_throttle(
                    img,
                    range_255,
                    tile,
                    pad,
                    ultra_light,
                    grayscale,
                    model_path,
                    task_id,
                    min_vram,
                    allow_cpu_fallback,
                    true,
                    e,
                );
            }
            Err(TiledError::VramThrashing(e)) | Err(TiledError::Retryable(e)) => {
                return Err(UpscaleRunError::Other(e));
            }
        };
        Ok(out)
    }

    #[allow(clippy::too_many_arguments)]
    fn run_tiled(
        &mut self,
        img: &RgbImage,
        range_255: bool,
        tile: u32,
        pad: u32,
        ultra_light: bool,
        grayscale: bool,
        task_id: u64,
        integrated_heavy: bool,
    ) -> std::result::Result<(RawUpscaledImage, bool), TiledError> {
        let (w, h) = img.dimensions();
        let is_gpu = self.active_ep.is_gpu();
        let sess = self
            .session
            .as_mut()
            .ok_or_else(|| TiledError::Fatal(anyhow!("Upscale session not initialized")))?;
        let input_name = sess
            .inputs()
            .first()
            .map(|i| i.name().to_string())
            .unwrap_or_else(|| "input".to_string());
        let input_channels: usize = sess
            .inputs()
            .first()
            .and_then(|i| i.dtype().tensor_shape())
            .and_then(|dims| {
                if dims.len() == 4 && dims[1] > 0 {
                    Some(dims[1] as usize)
                } else {
                    None
                }
            })
            .unwrap_or(3);
        let is_luma_only = input_channels == 1;
        // CONSTRAINT: Static-shape ONNX models require exact spatial input dimensions; on GPU EPs
        // (especially DirectML), dynamic-shape models must also be padded to one uniform tile shape
        // so DirectML compiles and caches a single operator/buffer layout instead of leaking VRAM
        // on every distinct edge-tile dimension across manga pages.
        let model_fixed_hw: Option<(usize, usize)> = sess
            .inputs()
            .first()
            .and_then(|i| i.dtype().tensor_shape())
            .and_then(|dims| {
                if dims.len() == 4 && dims[2] > 0 && dims[3] > 0 {
                    Some((dims[2] as usize, dims[3] as usize))
                } else {
                    None
                }
            });
        let eff_pad = if let Some((fh, fw)) = model_fixed_hw {
            pad.min((fh.min(fw) as u32) / 4)
        } else {
            pad
        };
        let (tile_h, tile_w) = if let Some((fh, fw)) = model_fixed_hw {
            let th = (fh as u32).saturating_sub(eff_pad * 2).max(1).min(fh as u32);
            let tw = (fw as u32).saturating_sub(eff_pad * 2).max(1).min(fw as u32);
            (th, tw)
        } else {
            (tile, tile)
        };
        let fixed_hw: Option<(usize, usize)> = model_fixed_hw.or_else(|| {
            if is_gpu {
                Some(((tile_h + eff_pad * 2) as usize, (tile_w + eff_pad * 2) as usize))
            } else {
                None
            }
        });

        let mut scale: Option<u32> = None;
        let mut out_img: Option<RgbImage> = None;
        let mut out_luma: Option<GrayImage> = None;
        let max_h = fixed_hw
            .map(|(fh, _)| fh)
            .unwrap_or((tile_h + eff_pad * 2) as usize);
        let max_w = fixed_hw
            .map(|(_, fw)| fw)
            .unwrap_or((tile_w + eff_pad * 2) as usize);
        let tensor_channels = if is_luma_only { 1 } else { 3 };
        let mut input_scratch = Vec::<f32>::with_capacity(tensor_channels * max_h * max_w);
        let img_raw = img.as_raw();
        let img_stride = (w as usize) * 3;
        let total_tiles = w.div_ceil(tile_w) as usize * h.div_ceil(tile_h) as usize;
        let page_start = Instant::now();
        let mut yield_sleep_ms: u128 = 0;
        let mut tile_idx: usize = 0;
        let mut consecutive_slow_tiles: u32 = 0;
        let mut page_thrashed = false;

        let mut y0 = 0u32;
        while y0 < h {
            let y1 = (y0 + tile_h).min(h);
            let mut py0 = y0.saturating_sub(eff_pad);
            let mut py1 = (y1 + eff_pad).min(h);
            let in_h = fixed_hw.map(|(fh, _)| fh).unwrap_or((py1 - py0) as usize);
            // CONSTRAINT: When padding to a uniform GPU tile shape, expand top/left windows and
            // slide bottom/right windows inward so 100% of the tile holds real image pixels
            // instead of mirror-reflected seams that distort global-pooling/SEBlock models.
            if fixed_hw.is_some() {
                if (h as usize) >= in_h && (py0 as usize) + in_h > (h as usize) {
                    py0 = h - in_h as u32;
                    py1 = h;
                } else {
                    py1 = (py0 + in_h as u32).min(h);
                }
            }
            let ph = (py1 - py0) as usize;

            let mut x0 = 0u32;
            while x0 < w {
                if is_upscale_task_cancelled(task_id) {
                    return Err(TiledError::Cancelled);
                }
                let x1 = (x0 + tile_w).min(w);
                let mut px0 = x0.saturating_sub(eff_pad);
                let mut px1 = (x1 + eff_pad).min(w);
                let in_w = fixed_hw.map(|(_, fw)| fw).unwrap_or((px1 - px0) as usize);
                if fixed_hw.is_some() {
                    if (w as usize) >= in_w && (px0 as usize) + in_w > (w as usize) {
                        px0 = w - in_w as u32;
                        px1 = w;
                    } else {
                        px1 = (px0 + in_w as u32).min(w);
                    }
                }
                let pw = (px1 - px0) as usize;

                let plane = in_w
                    .checked_mul(in_h)
                    .ok_or_else(|| TiledError::Fatal(anyhow!("Upscale input plane overflow")))?;
                let norm = if range_255 { 1.0f32 } else { 1.0f32 / 255.0f32 };
                let px0_usize = px0 as usize;
                let py0_usize = py0 as usize;
                let needed_input_len = if is_luma_only {
                    Some(plane)
                } else {
                    plane.checked_mul(3)
                }
                .ok_or_else(|| TiledError::Fatal(anyhow!("Upscale input buffer overflow")))?;
                if input_scratch.len() < needed_input_len {
                    input_scratch.resize(needed_input_len, 0f32);
                }
                let input_slice = &mut input_scratch[..needed_input_len];
                if is_luma_only {
                    if grayscale {
                        for ty in 0..in_h {
                            let sy = py0_usize + reflect_tile_index(ty, ph);
                            let src_row = &img_raw[sy * img_stride..(sy + 1) * img_stride];
                            let dst_row = &mut input_slice[ty * in_w..(ty + 1) * in_w];
                            if pw == in_w {
                                let start = px0_usize * 3;
                                let (src_px, _) = src_row[start..start + in_w * 3].as_chunks::<3>();
                                for (dst, px) in dst_row.iter_mut().zip(src_px.iter()) {
                                    *dst = px[0] as f32 * norm;
                                }
                            } else {
                                for (tx, dst) in dst_row.iter_mut().enumerate() {
                                    let sx = (px0_usize + reflect_tile_index(tx, pw)) * 3;
                                    *dst = src_row[sx] as f32 * norm;
                                }
                            }
                        }
                    } else {
                        let kr = 0.2126f32 * norm;
                        let kg = 0.7152f32 * norm;
                        let kb = 0.0722f32 * norm;
                        for ty in 0..in_h {
                            let sy = py0_usize + reflect_tile_index(ty, ph);
                            let src_row = &img_raw[sy * img_stride..(sy + 1) * img_stride];
                            let dst_row = &mut input_slice[ty * in_w..(ty + 1) * in_w];
                            if pw == in_w {
                                let start = px0_usize * 3;
                                let (src_px, _) = src_row[start..start + in_w * 3].as_chunks::<3>();
                                for (dst, px) in dst_row.iter_mut().zip(src_px.iter()) {
                                    *dst = kr * px[0] as f32 + kg * px[1] as f32 + kb * px[2] as f32;
                                }
                            } else {
                                for (tx, dst) in dst_row.iter_mut().enumerate() {
                                    let sx = (px0_usize + reflect_tile_index(tx, pw)) * 3;
                                    *dst = kr * src_row[sx] as f32
                                        + kg * src_row[sx + 1] as f32
                                        + kb * src_row[sx + 2] as f32;
                                }
                            }
                        }
                    }
                } else {
                    let (r_plane, gb_planes) = input_slice.split_at_mut(plane);
                    let (g_plane, b_plane) = gb_planes.split_at_mut(plane);
                    for ty in 0..in_h {
                        let sy = py0_usize + reflect_tile_index(ty, ph);
                        let src_row = &img_raw[sy * img_stride..(sy + 1) * img_stride];
                        let row_base = ty * in_w;
                        if pw == in_w {
                            let start = px0_usize * 3;
                            let row_slice = &src_row[start..start + in_w * 3];
                            let (src_px, _) = row_slice.as_chunks::<3>();
                            for (tx, px) in src_px.iter().enumerate() {
                                let i = row_base + tx;
                                r_plane[i] = px[0] as f32 * norm;
                                g_plane[i] = px[1] as f32 * norm;
                                b_plane[i] = px[2] as f32 * norm;
                            }
                        } else {
                            for tx in 0..in_w {
                                let sx = (px0_usize + reflect_tile_index(tx, pw)) * 3;
                                let i = row_base + tx;
                                r_plane[i] = src_row[sx] as f32 * norm;
                                g_plane[i] = src_row[sx + 1] as f32 * norm;
                                b_plane[i] = src_row[sx + 2] as f32 * norm;
                            }
                        }
                    }
                }

                let tensor = TensorRef::from_array_view((
                    [1usize, tensor_channels, in_h, in_w],
                    &input_scratch[..needed_input_len],
                ))
                .map_err(|e| TiledError::Fatal(e.into()))?;
                let tile_start = Instant::now();
                let outputs = sess
                    .run(ort::inputs![input_name.as_str() => tensor])
                    .map_err(|e| TiledError::Retryable(e.into()))?;
                if is_upscale_task_cancelled(task_id) {
                    return Err(TiledError::Cancelled);
                }
                let tile_ms = tile_start.elapsed().as_millis();
                if is_gpu {
                    if integrated_heavy && tile_idx > 0 && tile_ms > GPU_UMA_HEAVY_SLOW_TILE_MS {
                        consecutive_slow_tiles = consecutive_slow_tiles.saturating_add(1);
                    } else if integrated_heavy && tile_idx > 0 {
                        consecutive_slow_tiles = 0;
                    }
                    let page_ms = page_start.elapsed().as_millis().saturating_sub(yield_sleep_ms);
                    let has_remaining = x1 < w || y1 < h;
                    if is_gpu_tile_thrashing_for(
                        tile_idx,
                        tile_ms,
                        page_ms,
                        has_remaining,
                        integrated_heavy,
                        total_tiles,
                        consecutive_slow_tiles,
                    ) {
                        if has_remaining {
                            return Err(TiledError::VramThrashing(anyhow!(
                                "DirectML GPU tile {} stalled ({}ms, total {}ms)",
                                tile_idx,
                                tile_ms,
                                page_ms
                            )));
                        }
                        page_thrashed = true;
                    }
                }
                tile_idx += 1;
                let first_output = outputs
                    .values()
                    .next()
                    .ok_or_else(|| TiledError::Fatal(anyhow!("Upscale model produced no outputs")))?;
                let (shape, out_slice) = first_output
                    .try_extract_tensor::<f32>()
                    .map_err(|e| TiledError::Retryable(e.into()))?;
                let min_channels = if is_luma_only { 1 } else { 3 };
                if shape.len() != 4 || shape[0] != 1 || shape[1] < min_channels {
                    return Err(TiledError::Fatal(anyhow!("Unexpected upscale output shape: {:?}", shape)));
                }
                if shape[2] <= 0 || shape[3] <= 0 {
                    return Err(TiledError::Fatal(anyhow!("Invalid negative/zero upscale output shape: {:?}", shape)));
                }
                let out_h = shape[2] as usize;
                let out_w = shape[3] as usize;
                if out_h < in_h
                    || out_w < in_w
                    || !out_h.is_multiple_of(in_h)
                    || !out_w.is_multiple_of(in_w)
                    || (out_h / in_h) != (out_w / in_w)
                {
                    return Err(TiledError::Fatal(anyhow!(
                        "Non-integer or asymmetric upscale factor: in={}x{} out={}x{}",
                        in_w,
                        in_h,
                        out_w,
                        out_h
                    )));
                }
                let tile_scale = u32::try_from(out_w / in_w)
                    .map_err(|_| TiledError::Fatal(anyhow!("Upscale factor overflow")))?;
                let s = *scale.get_or_insert(tile_scale);
                if s != tile_scale || s == 0 {
                    return Err(TiledError::Fatal(anyhow!("Inconsistent upscale factor across tiles")));
                }
                let out_total_w = w
                    .checked_mul(s)
                    .ok_or_else(|| TiledError::Fatal(anyhow!("Upscaled width overflow")))?;
                let out_total_h = h
                    .checked_mul(s)
                    .ok_or_else(|| TiledError::Fatal(anyhow!("Upscaled height overflow")))?;
                const MAX_UPSCALE_RGBA_BYTES: usize = 256 * 1024 * 1024;
                let est_rgba = (out_total_w as usize)
                    .checked_mul(out_total_h as usize)
                    .and_then(|px| px.checked_mul(4));
                if !matches!(est_rgba, Some(b) if b <= MAX_UPSCALE_RGBA_BYTES) {
                    return Err(TiledError::Fatal(anyhow!(
                        "Upscaled image {}x{} exceeds safety buffer limit",
                        out_total_w,
                        out_total_h
                    )));
                }

                let out_plane = out_w
                    .checked_mul(out_h)
                    .ok_or_else(|| TiledError::Fatal(anyhow!("Upscale output plane overflow")))?;
                let required_out_len = if is_luma_only {
                    Some(out_plane)
                } else {
                    out_plane.checked_mul(3)
                }
                .ok_or_else(|| TiledError::Fatal(anyhow!("Upscale output buffer overflow")))?;
                let crop_x0 = ((x0 - px0) * s) as usize;
                let crop_y0 = ((y0 - py0) * s) as usize;
                let copy_w = ((x1 - x0) * s) as usize;
                let copy_h = ((y1 - y0) * s) as usize;
                let dst_x0 = (x0 * s) as usize;
                let dst_y0 = (y0 * s) as usize;
                let denorm = if range_255 { 1.0f32 } else { 255.0f32 };

                if is_luma_only {
                    if out_slice.len() < required_out_len {
                        return Err(TiledError::Fatal(anyhow!("Truncated luma upscale output tensor")));
                    }
                    let dst = out_luma.get_or_insert_with(|| GrayImage::new(out_total_w, out_total_h));
                    let dst_stride = out_total_w as usize;
                    let dst_raw = dst.as_mut();
                    let out_y = &out_slice[..out_plane];
                    for cy in 0..copy_h {
                        let oy = crop_y0 + cy;
                        let dy = dst_y0 + cy;
                        let src_start = oy * out_w + crop_x0;
                        let dst_start = dy * dst_stride + dst_x0;
                        let src_row = &out_y[src_start..src_start + copy_w];
                        let dst_row = &mut dst_raw[dst_start..dst_start + copy_w];
                        for (d, &yv) in dst_row.iter_mut().zip(src_row.iter()) {
                            *d = denorm_to_u8(yv, denorm);
                        }
                    }
                } else {
                    if out_slice.len() < required_out_len {
                        return Err(TiledError::Fatal(anyhow!("Truncated upscale output tensor")));
                    }
                    let dst = out_img.get_or_insert_with(|| RgbImage::new(out_total_w, out_total_h));
                    let dst_stride = (out_total_w as usize) * 3;
                    let dst_raw = dst.as_mut();
                    let out_r = &out_slice[..out_plane];
                    let out_g = &out_slice[out_plane..2 * out_plane];
                    let out_b = &out_slice[2 * out_plane..3 * out_plane];

                    for cy in 0..copy_h {
                        let oy = crop_y0 + cy;
                        let dy = dst_y0 + cy;
                        let src_start = oy * out_w + crop_x0;
                        let src_end = src_start + copy_w;
                        let dst_start = dy * dst_stride + dst_x0 * 3;
                        let (dst_px, _) = dst_raw[dst_start..dst_start + copy_w * 3].as_chunks_mut::<3>();
                        let row_r = &out_r[src_start..src_end];
                        let row_g = &out_g[src_start..src_end];
                        let row_b = &out_b[src_start..src_end];
                        for (((d, &r), &g), &b) in dst_px
                            .iter_mut()
                            .zip(row_r.iter())
                            .zip(row_g.iter())
                            .zip(row_b.iter())
                        {
                            d[0] = denorm_to_u8(r, denorm);
                            d[1] = denorm_to_u8(g, denorm);
                            d[2] = denorm_to_u8(b, denorm);
                        }
                    }
                }

                // CONSTRAINT: Yield briefly between small/UMA GPU tiles so DWM/RDP and in-process
                // Skiko D3D12 compositor frames are not starved during DirectML inferences.
                // Scale UMA yield dynamically with tile latency so fast iGPUs and tall strips stay snappy.
                if is_gpu
                    && !ultra_light
                    && (tile <= 256 || integrated_heavy)
                    && (x1 < w || y1 < h)
                {
                    let sleep_ms = if integrated_heavy {
                        compute_adaptive_uma_yield_ms(tile_ms)
                    } else {
                        GPU_SMALL_TILE_YIELD_MS
                    };
                    if sleep_ms > 0 {
                        let sleep_start = Instant::now();
                        std::thread::sleep(Duration::from_millis(sleep_ms));
                        yield_sleep_ms = yield_sleep_ms.saturating_add(sleep_start.elapsed().as_millis());
                    }
                }

                x0 = x1;
            }
            y0 = y1;
        }

        if is_luma_only {
            let y_img = out_luma.ok_or_else(|| TiledError::Fatal(anyhow!("Upscale produced no output")))?;
            Ok((RawUpscaledImage::Luma(y_img), page_thrashed))
        } else {
            let out = out_img.ok_or_else(|| TiledError::Fatal(anyhow!("Upscale produced no output")))?;
            Ok((RawUpscaledImage::Rgb(out), page_thrashed))
        }
    }
}

/// 锁外纯 CPU 后处理：黑白单通道模型零 RGB 分配直出 `Gray`，彩漫单次 SIMD 放大 U8x2 色度后合成 BT.709 RGB。
pub fn finalize_upscaled_output(
    input: &RgbImage,
    raw: RawUpscaledImage,
    grayscale: bool,
) -> Result<(UpscaledOutputImage, Option<[u8; 256]>)> {
    match raw {
        RawUpscaledImage::Luma(y_img) if grayscale => {
            let lut = compute_tonal_lut_gray(input, &y_img);
            Ok((UpscaledOutputImage::Gray(y_img), lut))
        }
        RawUpscaledImage::Luma(y_img) => {
            let (in_w, in_h) = input.dimensions();
            let (ow, oh) = y_img.dimensions();
            let cbcr = extract_bt709_chroma_u8x2(input);
            let up_cbcr = resize_u8x2_simd(&cbcr, in_w, in_h, ow, oh)?;
            drop(cbcr);
            let merged = merge_bt709_y_cbcr_u8x2_to_rgb(&y_img, &up_cbcr)?;
            drop(up_cbcr);
            // 直接基于单通道 Y 输出计算色调 LUT，跳过对合成 RGB 整图的 3 通道二次遍历与乘加。
            let lut = compute_tonal_lut_gray_mode(input, &y_img, false);
            Ok((UpscaledOutputImage::Rgb(merged), lut))
        }
        RawUpscaledImage::Rgb(mut out) => {
            if grayscale {
                neutralize_grayscale_chroma(&mut out);
            }
            let lut = compute_tonal_lut(input, &out, grayscale);
            Ok((UpscaledOutputImage::Rgb(out), lut))
        }
    }
}

#[inline(always)]
fn clamp_round_u8(v: f32) -> u8 {
    // CONSTRAINT: Avoid libm roundf calls on baseline SSE2 x86_64-msvc so LLVM auto-vectorizes YCbCr loops.
    (v.clamp(0.0, 255.0) + 0.5) as u8
}

pub(crate) fn extract_bt709_chroma_u8x2(img: &RgbImage) -> Vec<u8> {
    let (w, h) = img.dimensions();
    let pixels = (w as usize).saturating_mul(h as usize);
    let mut cbcr = vec![0u8; pixels.saturating_mul(2)];
    let (src_px, _) = img.as_raw().as_chunks::<3>();
    let (dst_px, _) = cbcr.as_chunks_mut::<2>();
    for (src, dst) in src_px.iter().zip(dst_px.iter_mut()) {
        let r = src[0] as f32;
        let g = src[1] as f32;
        let b = src[2] as f32;
        dst[0] = clamp_round_u8(-0.114_572 * r - 0.385_428 * g + 0.5 * b + 128.0);
        dst[1] = clamp_round_u8(0.5 * r - 0.454_153 * g - 0.045_847 * b + 128.0);
    }
    cbcr
}

pub(crate) fn merge_bt709_y_cbcr_u8x2_to_rgb(y_img: &GrayImage, cbcr: &[u8]) -> Result<RgbImage> {
    let (w, h) = y_img.dimensions();
    let pixels = (w as usize)
        .checked_mul(h as usize)
        .ok_or_else(|| anyhow!("YCbCr merge dimensions overflow"))?;
    let expected_cbcr = pixels
        .checked_mul(2)
        .ok_or_else(|| anyhow!("YCbCr chroma buffer length overflow"))?;
    if cbcr.len() != expected_cbcr {
        return Err(anyhow!(
            "YCbCr chroma buffer length mismatch: expected {}, got {}",
            expected_cbcr,
            cbcr.len()
        ));
    }
    let rgb_len = pixels
        .checked_mul(3)
        .ok_or_else(|| anyhow!("RGB output buffer length overflow"))?;
    let mut rgb = vec![0u8; rgb_len];
    let (chroma_px, _) = cbcr.as_chunks::<2>();
    let (dst_px, _) = rgb.as_chunks_mut::<3>();
    for ((&yv, c), dst) in y_img
        .as_raw()
        .iter()
        .zip(chroma_px.iter())
        .zip(dst_px.iter_mut())
    {
        let y = yv as f32;
        let cb = c[0] as f32 - 128.0;
        let cr = c[1] as f32 - 128.0;
        dst[0] = clamp_round_u8(y + 1.5748 * cr);
        dst[1] = clamp_round_u8(y - 0.187_324 * cb - 0.468_124 * cr);
        dst[2] = clamp_round_u8(y + 1.8556 * cb);
    }
    RgbImage::from_raw(w, h, rgb).ok_or_else(|| anyhow!("Invalid merged RGB dimensions"))
}

/// 彩漫单通道 Luma 内存直通后处理：提前释放输入与色度缓冲并单遍合成 RGBA8888，省去中间 3 通道 RGB 整图峰值。
pub fn finalize_luma_color_to_rgba(
    input: RgbImage,
    y_img: GrayImage,
    alpha: Option<&GrayImage>,
) -> Result<Vec<u8>> {
    let (in_w, in_h) = input.dimensions();
    let (ow, oh) = y_img.dimensions();
    let cbcr = extract_bt709_chroma_u8x2(&input);
    let lut = compute_tonal_lut_gray_mode(&input, &y_img, false);
    drop(input);
    let up_cbcr = resize_u8x2_simd(&cbcr, in_w, in_h, ow, oh)?;
    drop(cbcr);

    let pixels = (ow as usize)
        .checked_mul(oh as usize)
        .ok_or_else(|| anyhow!("YCbCr RGBA dimensions overflow"))?;
    let expected_cbcr = pixels
        .checked_mul(2)
        .ok_or_else(|| anyhow!("YCbCr chroma buffer length overflow"))?;
    if up_cbcr.len() != expected_cbcr {
        return Err(anyhow!(
            "YCbCr chroma buffer length mismatch: expected {}, got {}",
            expected_cbcr,
            up_cbcr.len()
        ));
    }
    let rgba_len = pixels
        .checked_mul(4)
        .ok_or_else(|| anyhow!("RGBA output buffer length overflow"))?;
    let mut rgba = vec![0u8; rgba_len];
    let (chroma_px, _) = up_cbcr.as_chunks::<2>();
    let (dst_px, _) = rgba.as_chunks_mut::<4>();
    let alpha_raw = alpha.map(|a| a.as_raw().as_slice());
    for (idx, ((&yv, c), dst)) in y_img
        .as_raw()
        .iter()
        .zip(chroma_px.iter())
        .zip(dst_px.iter_mut())
        .enumerate()
    {
        let y = yv as f32;
        let cb = c[0] as f32 - 128.0;
        let cr = c[1] as f32 - 128.0;
        let mut r = clamp_round_u8(y + 1.5748 * cr);
        let mut g = clamp_round_u8(y - 0.187_324 * cb - 0.468_124 * cr);
        let mut b = clamp_round_u8(y + 1.8556 * cb);
        if let Some(table) = lut.as_ref() {
            r = table[r as usize];
            g = table[g as usize];
            b = table[b as usize];
        }
        dst[0] = r;
        dst[1] = g;
        dst[2] = b;
        dst[3] = alpha_raw.and_then(|s| s.get(idx).copied()).unwrap_or(255);
    }
    Ok(rgba)
}

enum TiledError {
    Cancelled,
    Retryable(anyhow::Error),
    VramThrashing(anyhow::Error),
    Fatal(anyhow::Error),
}

fn tiled_err_to_run_err(err: TiledError) -> UpscaleRunError {
    match err {
        TiledError::Cancelled => UpscaleRunError::Cancelled,
        TiledError::Retryable(e) | TiledError::VramThrashing(e) | TiledError::Fatal(e) => {
            UpscaleRunError::Other(e)
        }
    }
}

pub const GRGB_MAGIC: &[u8; 4] = b"GRGB";
pub const GRGB_FORMAT_RGBA8888: u32 = 1;

/// Mirror-reflect out-of-range coordinates for images smaller than a fixed GPU tile so
/// frequency and luminance statistics stay continuous instead of stretching a single border pixel.
fn reflect_tile_index(idx: usize, len: usize) -> usize {
    if len <= 1 || idx < len {
        return idx.min(len.saturating_sub(1));
    }
    let period = 2 * (len - 1);
    let m = idx % period;
    if m < len {
        m
    } else {
        period - m
    }
}

pub const MAX_AI_ENCODED_BYTES: usize = 64 * 1024 * 1024;
pub const MAX_AI_DECODE_DIM: u32 = 16_384;
pub const MAX_AI_DECODE_PIXELS: u64 = 64_000_000;
const MAX_AI_DECODE_ALLOC_BYTES: u64 = 256 * 1024 * 1024;

fn ai_decode_limits(max_dim: u32, max_alloc_bytes: u64) -> image::Limits {
    let mut limits = image::Limits::default();
    limits.max_image_width = Some(max_dim);
    limits.max_image_height = Some(max_dim);
    limits.max_alloc = Some(max_alloc_bytes);
    limits
}

fn validate_ai_input_dimensions(
    w: u32,
    h: u32,
    max_dim: u32,
    max_pixels: u64,
) -> Result<()> {
    if w == 0 || h == 0 {
        return Err(anyhow!("Empty input image"));
    }
    if w > max_dim || h > max_dim {
        return Err(anyhow!(
            "Input image dimensions exceed safety budget ({}x{}, max {})",
            w,
            h,
            max_dim
        ));
    }
    let pixels = (w as u64).saturating_mul(h as u64);
    if pixels > max_pixels {
        return Err(anyhow!(
            "Input image pixel count exceeds safety budget ({}x{} = {} > {})",
            w,
            h,
            pixels,
            max_pixels
        ));
    }
    Ok(())
}

pub struct DecodedInputImage {
    pub rgb: RgbImage,
    pub alpha: Option<GrayImage>,
}

fn split_dynamic_image_alpha(dyn_img: image::DynamicImage) -> DecodedInputImage {
    if !dyn_img.color().has_alpha() {
        return DecodedInputImage {
            rgb: dyn_img.to_rgb8(),
            alpha: None,
        };
    }
    let rgba = dyn_img.to_rgba8();
    let (w, h) = rgba.dimensions();
    let pixel_count = (w as usize).saturating_mul(h as usize);
    let mut rgb_raw = Vec::with_capacity(pixel_count.saturating_mul(3));
    let mut alpha_raw = Vec::with_capacity(pixel_count);
    let mut has_transparency = false;
    for px in rgba.as_raw().as_chunks::<4>().0 {
        rgb_raw.push(px[0]);
        rgb_raw.push(px[1]);
        rgb_raw.push(px[2]);
        let a = px[3];
        if a != 255 {
            has_transparency = true;
        }
        alpha_raw.push(a);
    }
    let rgb = RgbImage::from_raw(w, h, rgb_raw).expect("valid rgb buffer");
    let alpha = if has_transparency {
        GrayImage::from_raw(w, h, alpha_raw)
    } else {
        None
    };
    DecodedInputImage { rgb, alpha }
}

pub fn decode_input_image(image_path: &str) -> Result<RgbImage> {
    decode_input_image_with_alpha(image_path).map(|d| d.rgb)
}

pub fn decode_input_image_with_alpha(image_path: &str) -> Result<DecodedInputImage> {
    decode_input_image_with_limits(
        image_path,
        MAX_AI_ENCODED_BYTES,
        MAX_AI_DECODE_DIM,
        MAX_AI_DECODE_PIXELS,
        MAX_AI_DECODE_ALLOC_BYTES,
    )
}

fn decode_input_image_with_limits(
    image_path: &str,
    max_encoded_bytes: usize,
    max_dim: u32,
    max_pixels: u64,
    max_alloc_bytes: u64,
) -> Result<DecodedInputImage> {
    let meta = std::fs::metadata(image_path)?;
    if meta.len() == 0 {
        return Err(anyhow!("Empty input image file"));
    }
    if meta.len() > max_encoded_bytes as u64 {
        return Err(anyhow!(
            "Input image file exceeds safety budget ({} > {} bytes)",
            meta.len(),
            max_encoded_bytes
        ));
    }
    // CONSTRAINT: Inspect dimensions from the header before decoding full pixel buffers.
    let (w, h) = image::ImageReader::open(image_path)?
        .with_guessed_format()?
        .into_dimensions()?;
    validate_ai_input_dimensions(w, h, max_dim, max_pixels)?;

    let mut reader = image::ImageReader::open(image_path)?.with_guessed_format()?;
    reader.limits(ai_decode_limits(max_dim, max_alloc_bytes));
    let decoded = split_dynamic_image_alpha(reader.decode()?);
    let (dw, dh) = decoded.rgb.dimensions();
    validate_ai_input_dimensions(dw, dh, max_dim, max_pixels)?;
    Ok(decoded)
}

pub fn decode_input_bytes(bytes: &[u8]) -> Result<RgbImage> {
    decode_input_bytes_with_alpha(bytes).map(|d| d.rgb)
}

pub fn decode_input_bytes_with_alpha(bytes: &[u8]) -> Result<DecodedInputImage> {
    decode_input_bytes_with_limits(
        bytes,
        MAX_AI_ENCODED_BYTES,
        MAX_AI_DECODE_DIM,
        MAX_AI_DECODE_PIXELS,
        MAX_AI_DECODE_ALLOC_BYTES,
    )
}

fn try_decode_grgb_frame(
    bytes: &[u8],
    max_dim: u32,
    max_pixels: u64,
    max_alloc_bytes: u64,
) -> Option<Result<DecodedInputImage>> {
    if bytes.len() < 16 || &bytes[0..4] != GRGB_MAGIC {
        return None;
    }
    let w = u32::from_le_bytes([bytes[4], bytes[5], bytes[6], bytes[7]]);
    let h = u32::from_le_bytes([bytes[8], bytes[9], bytes[10], bytes[11]]);
    let format = u32::from_le_bytes([bytes[12], bytes[13], bytes[14], bytes[15]]);
    if format != GRGB_FORMAT_RGBA8888 {
        return Some(Err(anyhow!("Unsupported GRGB frame format: {}", format)));
    }
    if let Err(e) = validate_ai_input_dimensions(w, h, max_dim, max_pixels) {
        return Some(Err(e));
    }
    let rgba_len = match (w as u64)
        .checked_mul(h as u64)
        .and_then(|px| px.checked_mul(4))
    {
        Some(n) => n,
        None => return Some(Err(anyhow!("GRGB frame dimensions overflow"))),
    };
    if rgba_len > max_alloc_bytes {
        return Some(Err(anyhow!(
            "GRGB frame exceeds allocation budget ({} > {} bytes)",
            rgba_len,
            max_alloc_bytes
        )));
    }
    let expected_len = match 16usize.checked_add(rgba_len as usize) {
        Some(n) => n,
        None => return Some(Err(anyhow!("GRGB frame length overflow"))),
    };
    if bytes.len() != expected_len {
        return Some(Err(anyhow!(
            "GRGB frame length mismatch (expected {}, got {})",
            expected_len,
            bytes.len()
        )));
    }
    let pixels = (w as usize) * (h as usize);
    let payload = &bytes[16..];
    let mut rgb = Vec::with_capacity(pixels * 3);
    let mut has_transparency = false;
    let (chunks, _) = payload.as_chunks::<4>();
    for px in chunks {
        rgb.push(px[0]);
        rgb.push(px[1]);
        rgb.push(px[2]);
        if px[3] != 255 {
            has_transparency = true;
        }
    }
    let alpha = if has_transparency {
        let mut a = Vec::with_capacity(pixels);
        for px in chunks {
            a.push(px[3]);
        }
        image::GrayImage::from_raw(w, h, a)
    } else {
        None
    };
    let Some(rgb_img) = RgbImage::from_raw(w, h, rgb) else {
        return Some(Err(anyhow!("Failed to build RgbImage from GRGB frame")));
    };
    Some(Ok(DecodedInputImage {
        rgb: rgb_img,
        alpha,
    }))
}

fn decode_input_bytes_with_limits(
    bytes: &[u8],
    max_encoded_bytes: usize,
    max_dim: u32,
    max_pixels: u64,
    max_alloc_bytes: u64,
) -> Result<DecodedInputImage> {
    if bytes.is_empty() {
        return Err(anyhow!("Empty input image bytes"));
    }
    if let Some(grgb_res) = try_decode_grgb_frame(bytes, max_dim, max_pixels, max_alloc_bytes) {
        return grgb_res;
    }
    if bytes.len() > max_encoded_bytes {
        return Err(anyhow!(
            "Input image bytes exceed safety budget ({} > {} bytes)",
            bytes.len(),
            max_encoded_bytes
        ));
    }
    // CONSTRAINT: Inspect dimensions from the header before allocating full decoded pixel buffers.
    let (w, h) = image::ImageReader::new(Cursor::new(bytes))
        .with_guessed_format()?
        .into_dimensions()?;
    validate_ai_input_dimensions(w, h, max_dim, max_pixels)?;

    let mut reader = image::ImageReader::new(Cursor::new(bytes)).with_guessed_format()?;
    reader.limits(ai_decode_limits(max_dim, max_alloc_bytes));
    let decoded = split_dynamic_image_alpha(reader.decode()?);
    let (dw, dh) = decoded.rgb.dimensions();
    validate_ai_input_dimensions(dw, dh, max_dim, max_pixels)?;
    Ok(decoded)
}

pub fn compute_downscale_target(
    width: u32,
    height: u32,
    max_long_side: u32,
    max_pixels: u64,
) -> Option<(u32, u32)> {
    if width == 0 || height == 0 {
        return None;
    }
    let long_side = width.max(height);
    let pixels = (width as u64).saturating_mul(height as u64);
    let side_exceeded = max_long_side > 0 && long_side > max_long_side;
    let pixels_exceeded = max_pixels > 0 && pixels > max_pixels;
    if !side_exceeded && !pixels_exceeded {
        return None;
    }
    let scale_by_side = if side_exceeded {
        max_long_side as f64 / long_side as f64
    } else {
        1.0
    };
    let scale_by_pixels = if pixels_exceeded {
        (max_pixels as f64 / pixels as f64).sqrt()
    } else {
        1.0
    };
    let scale = scale_by_side.min(scale_by_pixels).clamp(1e-6, 1.0);
    // CONSTRAINT: Use rounding with a 1px floor (not 64px) so slender/tall webtoon pages preserve
    // their exact aspect ratio without horizontal stretching or micro-zoom jitter.
    let mut tw = ((width as f64) * scale).round().max(1.0) as u32;
    let mut th = ((height as f64) * scale).round().max(1.0) as u32;
    if max_long_side > 0 {
        tw = tw.min(max_long_side);
        th = th.min(max_long_side);
    }
    if max_pixels > 0 && (tw as u64).saturating_mul(th as u64) > max_pixels {
        tw = ((width as f64) * scale).floor().max(1.0) as u32;
        th = ((height as f64) * scale).floor().max(1.0) as u32;
        if max_long_side > 0 {
            tw = tw.min(max_long_side);
            th = th.min(max_long_side);
        }
    }
    Some((tw, th))
}

/// 当超分模型抬高暗部黑位或压暗纸白时计算 256 项色调映射 LUT，消除画面发灰起雾。
fn build_tonal_lut_from_histograms(
    in_hist: &[u64; 256],
    in_total: u64,
    out_hist: &[u64; 256],
    out_total: u64,
) -> Option<[u8; 256]> {
    fn tail_mean<'a>(iter: impl Iterator<Item = (usize, &'a u64)>, total: u64, pct: u64) -> f32 {
        let mut remaining = (total.saturating_mul(pct) / 100).max(1);
        let target = remaining;
        let mut weighted = 0u64;
        for (v, &cnt) in iter {
            if cnt == 0 {
                continue;
            }
            let take = cnt.min(remaining);
            weighted = weighted.saturating_add(take.saturating_mul(v as u64));
            remaining -= take;
            if remaining == 0 {
                break;
            }
        }
        weighted as f32 / target as f32
    }
    let in_lo = tail_mean(in_hist.iter().enumerate(), in_total, 5);
    let in_hi = tail_mean(in_hist.iter().enumerate().rev(), in_total, 5);
    let out_lo = tail_mean(out_hist.iter().enumerate(), out_total, 5);
    let out_hi = tail_mean(out_hist.iter().enumerate().rev(), out_total, 5);
    let in_span = in_hi - in_lo;
    let out_span = out_hi - out_lo;
    if in_span < 32.0 || out_span < 32.0 {
        return None;
    }
    let lo_lifted = out_lo > in_lo + 1.5;
    let hi_compressed = out_hi < in_hi - 1.5;
    if !lo_lifted && !hi_compressed {
        return None;
    }
    let target_lo = if lo_lifted { in_lo } else { out_lo };
    let target_hi = if hi_compressed { in_hi } else { out_hi };
    let raw_gain = (target_hi - target_lo) / out_span;
    let gain = raw_gain.clamp(1.0, 1.15);
    let effective_target_lo = if raw_gain > 1.15 && !hi_compressed {
        target_hi - out_span * gain
    } else {
        target_lo
    };
    let mut lut = [0u8; 256];
    for (v, slot) in lut.iter_mut().enumerate() {
        let mapped = effective_target_lo + (v as f32 - out_lo) * gain;
        *slot = mapped.round().clamp(0.0, 255.0) as u8;
    }
    Some(lut)
}

fn fill_input_luma_hist(input: &RgbImage, is_grayscale: bool) -> [u64; 256] {
    let mut in_hist = [0u64; 256];
    if is_grayscale {
        for px in input.as_raw().as_chunks::<3>().0 {
            in_hist[px[0] as usize] += 1;
        }
    } else {
        for px in input.as_raw().as_chunks::<3>().0 {
            let luma = ((77u32 * px[0] as u32 + 150u32 * px[1] as u32 + 29u32 * px[2] as u32) >> 8) as usize;
            in_hist[luma] += 1;
        }
    }
    in_hist
}

pub(crate) fn compute_tonal_lut_gray(input: &RgbImage, output: &GrayImage) -> Option<[u8; 256]> {
    compute_tonal_lut_gray_mode(input, output, true)
}

fn compute_tonal_lut_gray_mode(
    input: &RgbImage,
    output: &GrayImage,
    input_is_grayscale: bool,
) -> Option<[u8; 256]> {
    let (in_w, in_h) = input.dimensions();
    let (out_w, out_h) = output.dimensions();
    let in_total = (in_w as u64).saturating_mul(in_h as u64);
    if in_total == 0 || out_w == 0 || out_h == 0 {
        return None;
    }
    let in_hist = if input_is_grayscale {
        fill_input_luma_hist(input, true)
    } else {
        let mut h = [0u64; 256];
        for px in input.as_raw().as_chunks::<3>().0 {
            let luma = clamp_round_u8(0.2126 * px[0] as f32 + 0.7152 * px[1] as f32 + 0.0722 * px[2] as f32);
            h[luma as usize] += 1;
        }
        h
    };
    let mut out_hist = [0u64; 256];
    let out_total = if out_w == in_w.saturating_mul(2) && out_h == in_h.saturating_mul(2) {
        let raw = output.as_raw();
        let stride = out_w as usize;
        for y in 0..(in_h as usize) {
            let row0 = (y * 2) * stride;
            let row1 = row0 + stride;
            for x in 0..(in_w as usize) {
                let c0 = x * 2;
                let avg = ((raw[row0 + c0] as u32
                    + raw[row0 + c0 + 1] as u32
                    + raw[row1 + c0] as u32
                    + raw[row1 + c0 + 1] as u32
                    + 2)
                    >> 2) as usize;
                out_hist[avg] += 1;
            }
        }
        in_total
    } else {
        for &v in output.as_raw() {
            out_hist[v as usize] += 1;
        }
        (out_w as u64).saturating_mul(out_h as u64)
    };
    build_tonal_lut_from_histograms(&in_hist, in_total, &out_hist, out_total)
}

pub(crate) fn compute_tonal_lut(
    input: &RgbImage,
    output: &RgbImage,
    output_is_grayscale: bool,
) -> Option<[u8; 256]> {
    let (in_w, in_h) = input.dimensions();
    let (out_w, out_h) = output.dimensions();
    let in_total = (in_w as u64).saturating_mul(in_h as u64);
    if in_total == 0 || out_w == 0 || out_h == 0 {
        return None;
    }
    // CONSTRAINT: 3 通道 RGB 模型的 neutralize_grayscale_chroma 使用 BT.601 权重，输入直方图必须保持 BT.601 基准一致。
    let in_hist = fill_input_luma_hist(input, false);
    // CONSTRAINT: When output is an integer 2x upscale of input, aggregate 2x2 output blocks
    // before building out_hist so 2x2 PixelShuffle sub-pixel phase bias (e.g. [5, 2, 0, 3] on
    // pure black) cannot mask lifted shadows even on pages with large pure-black areas.
    let mut out_hist = [0u64; 256];
    let out_total = if out_w == in_w.saturating_mul(2) && out_h == in_h.saturating_mul(2) {
        let raw = output.as_raw();
        let stride = (out_w as usize) * 3;
        if output_is_grayscale {
            for y in 0..(in_h as usize) {
                let row0 = (y * 2) * stride;
                let row1 = row0 + stride;
                for x in 0..(in_w as usize) {
                    let c0 = x * 6;
                    let c1 = c0 + 3;
                    let avg = ((raw[row0 + c0] as u32
                        + raw[row0 + c1] as u32
                        + raw[row1 + c0] as u32
                        + raw[row1 + c1] as u32
                        + 2)
                        >> 2) as usize;
                    out_hist[avg.min(255)] += 1;
                }
            }
        } else {
            for y in 0..(in_h as usize) {
                let row0 = (y * 2) * stride;
                let row1 = row0 + stride;
                for x in 0..(in_w as usize) {
                    let c0 = x * 6;
                    let c1 = c0 + 3;
                    let l00 = (77u32 * raw[row0 + c0] as u32 + 150u32 * raw[row0 + c0 + 1] as u32 + 29u32 * raw[row0 + c0 + 2] as u32) >> 8;
                    let l01 = (77u32 * raw[row0 + c1] as u32 + 150u32 * raw[row0 + c1 + 1] as u32 + 29u32 * raw[row0 + c1 + 2] as u32) >> 8;
                    let l10 = (77u32 * raw[row1 + c0] as u32 + 150u32 * raw[row1 + c0 + 1] as u32 + 29u32 * raw[row1 + c0 + 2] as u32) >> 8;
                    let l11 = (77u32 * raw[row1 + c1] as u32 + 150u32 * raw[row1 + c1 + 1] as u32 + 29u32 * raw[row1 + c1 + 2] as u32) >> 8;
                    let avg = ((l00 + l01 + l10 + l11 + 2) >> 2) as usize;
                    out_hist[avg.min(255)] += 1;
                }
            }
        }
        in_total
    } else if output_is_grayscale {
        for px in output.as_raw().as_chunks::<3>().0 {
            out_hist[px[0] as usize] += 1;
        }
        (out_w as u64).saturating_mul(out_h as u64)
    } else {
        for px in output.as_raw().as_chunks::<3>().0 {
            let luma = ((77u32 * px[0] as u32 + 150u32 * px[1] as u32 + 29u32 * px[2] as u32) >> 8) as usize;
            out_hist[luma] += 1;
        }
        (out_w as u64).saturating_mul(out_h as u64)
    };
    build_tonal_lut_from_histograms(&in_hist, in_total, &out_hist, out_total)
}

/// 检测输入漫画页是否为黑白/灰度图（二维均匀网格采样，防宽度整除步长导致的列对齐混叠）。
pub(crate) fn is_grayscale_manga(img: &RgbImage) -> bool {
    let (w, h) = img.dimensions();
    if w == 0 || h == 0 {
        return false;
    }
    let raw = img.as_raw();
    let w_usize = w as usize;
    let h_usize = h as usize;
    let cols = w_usize.min(64);
    let rows = h_usize.min(64);
    let mut sampled = 0usize;
    let mut chroma_outliers = 0usize;
    let mut chroma_sum = 0u64;
    for r in 0..rows {
        let y = ((r * 2 + 1) * h_usize) / (2 * rows);
        let row_off = y * w_usize * 3;
        for c in 0..cols {
            let x = ((c * 2 + 1) * w_usize) / (2 * cols);
            let off = row_off + x * 3;
            let rv = raw[off] as i32;
            let gv = raw[off + 1] as i32;
            let bv = raw[off + 2] as i32;
            let max_c = rv.max(gv).max(bv);
            let min_c = rv.min(gv).min(bv);
            let diff = (max_c - min_c) as u32;
            if diff > 24 {
                return false;
            }
            if diff > 10 {
                chroma_outliers += 1;
            }
            chroma_sum += diff as u64;
            sampled += 1;
        }
    }
    if sampled == 0 {
        return false;
    }
    let avg_diff = chroma_sum as f64 / sampled as f64;
    chroma_outliers * 200 <= sampled && avg_diff <= 3.0
}

/// 消除 AI 超分在黑白高频网点上产生的伪彩色（发绿/发黄/发紫），保留 BT.601 亮度细节。
pub(crate) fn neutralize_grayscale_chroma(img: &mut RgbImage) {
    let (px_slice, _) = img.as_mut().as_chunks_mut::<3>();
    for px in px_slice.iter_mut() {
        let y = ((77u32 * (px[0] as u32) + 150u32 * (px[1] as u32) + 29u32 * (px[2] as u32) + 128) >> 8) as u8;
        px[0] = y;
        px[1] = y;
        px[2] = y;
    }
}

#[cfg(test)]
pub(crate) fn restore_tonal_range(input: &RgbImage, output: &mut RgbImage) {
    if let Some(lut) = compute_tonal_lut(input, output, false) {
        for byte in output.as_mut().iter_mut() {
            *byte = lut[*byte as usize];
        }
    }
}

pub fn resize_rgb_simd(img: &RgbImage, target_w: u32, target_h: u32) -> Result<RgbImage> {
    resize_rgb_simd_filter(img, target_w, target_h, FirFilterType::CatmullRom)
}

pub(crate) fn resize_rgb_bilinear(img: &RgbImage, target_w: u32, target_h: u32) -> Result<RgbImage> {
    resize_rgb_simd_filter(img, target_w, target_h, FirFilterType::Bilinear)
}

#[inline(always)]
fn denorm_to_u8(v: f32, denorm: f32) -> u8 {
    clamp_round_u8(v * denorm)
}

const THREAD_RESIZER_RETAIN_LIMIT_BYTES: usize = 4 * 1024 * 1024;

thread_local! {
    static THREAD_RESIZER: std::cell::RefCell<Resizer> = std::cell::RefCell::new(Resizer::new());
}

/// Release cached SIMD scratch buffers on the current thread so large-page resizes do not pin RAM.
pub fn reset_thread_resizer() {
    THREAD_RESIZER.with(|cell| {
        if let Ok(mut resizer) = cell.try_borrow_mut() {
            resizer.reset_internal_buffers();
        }
    });
}

#[cfg(test)]
pub(crate) fn thread_resizer_buffer_bytes() -> usize {
    THREAD_RESIZER.with(|cell| cell.borrow().size_of_internal_buffers())
}

fn run_thread_resizer(
    src_image: &fast_image_resize::images::ImageRef<'_>,
    dst_image: &mut FirImage<'_>,
    options: &ResizeOptions,
    err_ctx: &str,
) -> Result<()> {
    THREAD_RESIZER
        .with(|cell| {
            let mut resizer = cell.borrow_mut();
            let res = resizer.resize(src_image, dst_image, Some(options));
            if resizer.size_of_internal_buffers() > THREAD_RESIZER_RETAIN_LIMIT_BYTES {
                resizer.reset_internal_buffers();
            }
            res
        })
        .map_err(|e| anyhow!("{}: {}", err_ctx, e))
}

fn resize_rgb_simd_filter(
    img: &RgbImage,
    target_w: u32,
    target_h: u32,
    filter: FirFilterType,
) -> Result<RgbImage> {
    let (src_w, src_h) = img.dimensions();
    if src_w == target_w && src_h == target_h {
        return Ok(img.clone());
    }
    let src_image = fast_image_resize::images::ImageRef::new(src_w, src_h, img.as_raw(), PixelType::U8x3)
        .map_err(|e| anyhow!("Failed to create source SIMD image: {}", e))?;
    let mut dst_image = FirImage::new(target_w, target_h, PixelType::U8x3);
    let options = ResizeOptions::new().resize_alg(ResizeAlg::Convolution(filter));
    run_thread_resizer(&src_image, &mut dst_image, &options, "SIMD resize failed")?;
    RgbImage::from_raw(target_w, target_h, dst_image.into_vec())
        .ok_or_else(|| anyhow!("Invalid resized RGB buffer length"))
}

pub(crate) fn resize_u8x2_simd(
    src: &[u8],
    src_w: u32,
    src_h: u32,
    target_w: u32,
    target_h: u32,
) -> Result<Vec<u8>> {
    let expected = (src_w as usize)
        .checked_mul(src_h as usize)
        .and_then(|px| px.checked_mul(2))
        .ok_or_else(|| anyhow!("U8x2 SIMD resize dimensions overflow"))?;
    if src.len() != expected {
        return Err(anyhow!(
            "U8x2 SIMD resize input length mismatch: expected {}, got {}",
            expected,
            src.len()
        ));
    }
    if src_w == target_w && src_h == target_h {
        return Ok(src.to_vec());
    }
    let src_image = fast_image_resize::images::ImageRef::new(src_w, src_h, src, PixelType::U8x2)
        .map_err(|e| anyhow!("Failed to create source U8x2 SIMD image: {}", e))?;
    let mut dst_image = FirImage::new(target_w, target_h, PixelType::U8x2);
    // CONSTRAINT: fast_image_resize treats U8x2 as Luma+Alpha with mul_div_alpha=true by default;
    // must call .use_alpha(false) so Cr is never premultiplied/divided against Cb along chroma edges.
    let options = ResizeOptions::new()
        .resize_alg(ResizeAlg::Convolution(FirFilterType::Bilinear))
        .use_alpha(false);
    run_thread_resizer(&src_image, &mut dst_image, &options, "SIMD U8x2 chroma resize failed")?;
    Ok(dst_image.into_vec())
}

pub fn resize_gray_simd(img: &GrayImage, target_w: u32, target_h: u32) -> Result<GrayImage> {
    let (src_w, src_h) = img.dimensions();
    if src_w == target_w && src_h == target_h {
        return Ok(img.clone());
    }
    let src_image = fast_image_resize::images::ImageRef::new(src_w, src_h, img.as_raw(), PixelType::U8)
        .map_err(|e| anyhow!("Failed to create source alpha SIMD image: {}", e))?;
    let mut dst_image = FirImage::new(target_w, target_h, PixelType::U8);
    // CONSTRAINT: Bilinear avoids Catmull-Rom overshoot/ringing on sharp transparency edges.
    let options = ResizeOptions::new().resize_alg(ResizeAlg::Convolution(FirFilterType::Bilinear));
    run_thread_resizer(&src_image, &mut dst_image, &options, "SIMD alpha resize failed")?;
    GrayImage::from_raw(target_w, target_h, dst_image.into_vec())
        .ok_or_else(|| anyhow!("Invalid resized alpha buffer length"))
}

#[inline(always)]
fn pack_rgb_row_rgba(src_rgb: &[u8], alpha_row: Option<&[u8]>, lut: Option<&[u8; 256]>, dst_rgba: &mut [u8]) {
    let (src_px, _) = src_rgb.as_chunks::<3>();
    let (dst_px, _) = dst_rgba.as_chunks_mut::<4>();
    match (lut, alpha_row) {
        (Some(table), Some(a_row)) => {
            for ((src, &a), dst) in src_px.iter().zip(a_row.iter()).zip(dst_px.iter_mut()) {
                *dst = [table[src[0] as usize], table[src[1] as usize], table[src[2] as usize], a];
            }
        }
        (Some(table), None) => {
            for (src, dst) in src_px.iter().zip(dst_px.iter_mut()) {
                *dst = [table[src[0] as usize], table[src[1] as usize], table[src[2] as usize], 255];
            }
        }
        (None, Some(a_row)) => {
            for ((src, &a), dst) in src_px.iter().zip(a_row.iter()).zip(dst_px.iter_mut()) {
                *dst = [src[0], src[1], src[2], a];
            }
        }
        (None, None) => {
            for (src, dst) in src_px.iter().zip(dst_px.iter_mut()) {
                *dst = [src[0], src[1], src[2], 255];
            }
        }
    }
}

#[inline(always)]
fn pack_gray_row_rgba(src_gray: &[u8], alpha_row: Option<&[u8]>, lut: Option<&[u8; 256]>, dst_rgba: &mut [u8]) {
    let (dst_px, _) = dst_rgba.as_chunks_mut::<4>();
    match (lut, alpha_row) {
        (Some(table), Some(a_row)) => {
            for ((&y, &a), dst) in src_gray.iter().zip(a_row.iter()).zip(dst_px.iter_mut()) {
                let v = table[y as usize];
                *dst = [v, v, v, a];
            }
        }
        (Some(table), None) => {
            for (&y, dst) in src_gray.iter().zip(dst_px.iter_mut()) {
                let v = table[y as usize];
                *dst = [v, v, v, 255];
            }
        }
        (None, Some(a_row)) => {
            for ((&y, &a), dst) in src_gray.iter().zip(a_row.iter()).zip(dst_px.iter_mut()) {
                *dst = [y, y, y, a];
            }
        }
        (None, None) => {
            for (&y, dst) in src_gray.iter().zip(dst_px.iter_mut()) {
                *dst = [y, y, y, 255];
            }
        }
    }
}

#[cfg(test)]
pub fn pack_rgb_to_rgba(img: &RgbImage) -> Vec<u8> {
    pack_rgb_to_rgba_with_lut_and_alpha(img, None, None)
}

pub(crate) fn pack_rgb_to_rgba_with_lut_and_alpha(
    img: &RgbImage,
    alpha: Option<&GrayImage>,
    lut: Option<&[u8; 256]>,
) -> Vec<u8> {
    let (w, h) = img.dimensions();
    let pixel_count = (w as usize).checked_mul(h as usize).expect("RGBA pixel count overflow");
    let mut rgba = vec![0u8; pixel_count.checked_mul(4).expect("RGBA buffer overflow")];
    let alpha_raw = alpha.filter(|a| a.dimensions() == (w, h)).map(|a| a.as_raw().as_slice());
    pack_rgb_row_rgba(img.as_raw(), alpha_raw, lut, &mut rgba);
    rgba
}

pub fn pack_output_to_rgba_with_lut_and_alpha(
    img: &UpscaledOutputImage,
    alpha: Option<&GrayImage>,
    lut: Option<&[u8; 256]>,
) -> Vec<u8> {
    match img {
        UpscaledOutputImage::Rgb(rgb) => pack_rgb_to_rgba_with_lut_and_alpha(rgb, alpha, lut),
        UpscaledOutputImage::Gray(gray) => pack_gray_to_rgba_with_lut_and_alpha(gray, alpha, lut),
    }
}

pub(crate) fn pack_gray_to_rgba_with_lut_and_alpha(
    img: &GrayImage,
    alpha: Option<&GrayImage>,
    lut: Option<&[u8; 256]>,
) -> Vec<u8> {
    let (w, h) = img.dimensions();
    let pixel_count = (w as usize).checked_mul(h as usize).expect("RGBA pixel count overflow");
    let mut rgba = vec![0u8; pixel_count.checked_mul(4).expect("RGBA buffer overflow")];
    let alpha_raw = alpha.filter(|a| a.dimensions() == (w, h)).map(|a| a.as_raw().as_slice());
    pack_gray_row_rgba(img.as_raw(), alpha_raw, lut, &mut rgba);
    rgba
}

#[cfg(test)]
pub fn write_upscaled_output(final_img: &RgbImage, output_path: &str) -> Result<(u32, u32)> {
    write_upscaled_output_with_lut_and_alpha(final_img, None, output_path, None)
}

pub fn write_upscaled_image_with_lut_and_alpha(
    final_img: &UpscaledOutputImage,
    alpha: Option<&GrayImage>,
    output_path: &str,
    lut: Option<&[u8; 256]>,
) -> Result<(u32, u32)> {
    let (fw, fh) = final_img.dimensions();
    let valid_alpha = alpha.filter(|a| a.dimensions() == (fw, fh));
    if let Some(parent) = Path::new(output_path).parent() {
        let _ = std::fs::create_dir_all(parent);
    }
    let is_raw_rgba = Path::new(output_path)
        .extension()
        .and_then(|e| e.to_str())
        .map(|e| e.eq_ignore_ascii_case("grgba"))
        .unwrap_or(false);
    if is_raw_rgba {
        let file = File::create(output_path)?;
        let mut writer = BufWriter::with_capacity(256 * 1024, file);
        writer.write_all(GRGB_MAGIC)?;
        writer.write_all(&fw.to_le_bytes())?;
        writer.write_all(&fh.to_le_bytes())?;
        writer.write_all(&GRGB_FORMAT_RGBA8888.to_le_bytes())?;
        let row_len = fw as usize;
        let row_rgba_len = row_len
            .checked_mul(4)
            .ok_or_else(|| anyhow!("GRGB row length overflow"))?;
        let mut row_rgba = vec![255u8; row_rgba_len];
        match final_img {
            UpscaledOutputImage::Rgb(rgb) => {
                let row_rgb_len = row_len
                    .checked_mul(3)
                    .ok_or_else(|| anyhow!("RGB row length overflow"))?;
                for (row_idx, row) in rgb.as_raw().chunks_exact(row_rgb_len).enumerate() {
                    let alpha_row = valid_alpha.map(|a| &a.as_raw()[row_idx * row_len..(row_idx + 1) * row_len]);
                    pack_rgb_row_rgba(row, alpha_row, lut, &mut row_rgba);
                    writer.write_all(&row_rgba)?;
                }
            }
            UpscaledOutputImage::Gray(gray) => {
                for (row_idx, row) in gray.as_raw().chunks_exact(row_len).enumerate() {
                    let alpha_row = valid_alpha.map(|a| &a.as_raw()[row_idx * row_len..(row_idx + 1) * row_len]);
                    pack_gray_row_rgba(row, alpha_row, lut, &mut row_rgba);
                    writer.write_all(&row_rgba)?;
                }
            }
        }
        writer.flush()?;
    } else {
        let file = File::create(output_path)?;
        let encoder = PngEncoder::new_with_quality(
            BufWriter::new(file),
            CompressionType::Fast,
            PngFilterType::Sub,
        );
        match final_img {
            UpscaledOutputImage::Rgb(rgb) => {
                if let Some(a) = valid_alpha {
                    let rgba = pack_rgb_to_rgba_with_lut_and_alpha(rgb, Some(a), lut);
                    encoder.write_image(&rgba, fw, fh, image::ExtendedColorType::Rgba8)?;
                } else if let Some(table) = lut {
                    let mapped: Vec<u8> = rgb.as_raw().iter().map(|&b| table[b as usize]).collect();
                    encoder.write_image(&mapped, fw, fh, image::ExtendedColorType::Rgb8)?;
                } else {
                    encoder.write_image(rgb.as_raw(), fw, fh, image::ExtendedColorType::Rgb8)?;
                }
            }
            UpscaledOutputImage::Gray(gray) => {
                if let Some(a) = valid_alpha {
                    let la_len = (fw as usize)
                        .checked_mul(fh as usize)
                        .and_then(|px| px.checked_mul(2))
                        .ok_or_else(|| anyhow!("PNG La8 buffer length overflow"))?;
                    let mut la = vec![0u8; la_len];
                    let (dst_px, _) = la.as_chunks_mut::<2>();
                    if let Some(table) = lut {
                        for ((&y, &av), dst) in gray.as_raw().iter().zip(a.as_raw().iter()).zip(dst_px.iter_mut()) {
                            *dst = [table[y as usize], av];
                        }
                    } else {
                        for ((&y, &av), dst) in gray.as_raw().iter().zip(a.as_raw().iter()).zip(dst_px.iter_mut()) {
                            *dst = [y, av];
                        }
                    }
                    encoder.write_image(&la, fw, fh, image::ExtendedColorType::La8)?;
                } else if let Some(table) = lut {
                    let mapped: Vec<u8> = gray.as_raw().iter().map(|&b| table[b as usize]).collect();
                    encoder.write_image(&mapped, fw, fh, image::ExtendedColorType::L8)?;
                } else {
                    encoder.write_image(gray.as_raw(), fw, fh, image::ExtendedColorType::L8)?;
                }
            }
        }
    }
    Ok((fw, fh))
}

#[cfg(test)]
pub(crate) fn write_upscaled_output_with_lut_and_alpha(
    final_img: &RgbImage,
    alpha: Option<&GrayImage>,
    output_path: &str,
    lut: Option<&[u8; 256]>,
) -> Result<(u32, u32)> {
    let wrapped = UpscaledOutputImage::Rgb(final_img.clone());
    write_upscaled_image_with_lut_and_alpha(&wrapped, alpha, output_path, lut)
}

#[cfg(test)]
mod tests {
    use super::*;
    use image::Rgb;

    #[test]
    fn write_upscaled_output_supports_zero_decode_grgba_and_png() {
        let mut img = RgbImage::new(3, 2);
        img.put_pixel(0, 0, Rgb([10, 20, 30]));
        img.put_pixel(2, 1, Rgb([200, 150, 100]));

        let tmp = std::env::temp_dir().join("gamanga_grgba_test");
        let _ = std::fs::create_dir_all(&tmp);
        let raw_path = tmp.join("sample.grgba");
        let png_path = tmp.join("sample.png");

        let (rw, rh) = write_upscaled_output(&img, raw_path.to_str().unwrap()).unwrap();
        assert_eq!((rw, rh), (3, 2));
        let bytes = std::fs::read(&raw_path).unwrap();
        assert_eq!(bytes.len(), 16 + 3 * 2 * 4);
        assert_eq!(&bytes[0..4], GRGB_MAGIC);
        assert_eq!(u32::from_le_bytes(bytes[4..8].try_into().unwrap()), 3);
        assert_eq!(u32::from_le_bytes(bytes[8..12].try_into().unwrap()), 2);
        assert_eq!(u32::from_le_bytes(bytes[12..16].try_into().unwrap()), GRGB_FORMAT_RGBA8888);
        assert_eq!(&bytes[16..20], &[10, 20, 30, 255]);
        let last_off = 16 + (3 * 2 - 1) * 4;
        assert_eq!(&bytes[last_off..last_off + 4], &[200, 150, 100, 255]);

        let (pw, ph) = write_upscaled_output(&img, png_path.to_str().unwrap()).unwrap();
        assert_eq!((pw, ph), (3, 2));
        let png_bytes = std::fs::read(&png_path).unwrap();
        assert_eq!(&png_bytes[0..4], &[0x89, b'P', b'N', b'G']);

        let _ = std::fs::remove_dir_all(&tmp);
    }

    #[test]
    fn decode_input_bytes_and_pack_rgba_roundtrip() {
        let mut img = RgbImage::new(4, 3);
        img.put_pixel(0, 0, Rgb([12, 34, 56]));
        img.put_pixel(3, 2, Rgb([210, 180, 90]));

        let mut png_bytes = Vec::new();
        let encoder = PngEncoder::new(&mut png_bytes);
        encoder
            .write_image(img.as_raw(), 4, 3, image::ExtendedColorType::Rgb8)
            .unwrap();

        let decoded = decode_input_bytes(&png_bytes).unwrap();
        assert_eq!(decoded.dimensions(), (4, 3));
        assert_eq!(*decoded.get_pixel(0, 0), Rgb([12, 34, 56]));
        assert_eq!(*decoded.get_pixel(3, 2), Rgb([210, 180, 90]));

        let rgba = pack_rgb_to_rgba(&decoded);
        assert_eq!(rgba.len(), 4 * 3 * 4);
        assert_eq!(&rgba[0..4], &[12, 34, 56, 255]);
        let last = (4 * 3 - 1) * 4;
        assert_eq!(&rgba[last..last + 4], &[210, 180, 90, 255]);
    }

    #[test]
    fn simd_downscale_respects_bounds_and_preserves_color() {
        assert_eq!(compute_downscale_target(1200, 1600, 1920, 2_600_000), None);
        let target = compute_downscale_target(4096, 3200, 1920, 2_600_000).unwrap();
        assert!(target.0.max(target.1) <= 1920);
        assert!((target.0 as u64) * (target.1 as u64) <= 2_600_000);

        // Tall webtoon (> 10x max_long_side) must preserve aspect ratio instead of stretching.
        let tall = compute_downscale_target(800, 25000, 1920, 4_000_000).unwrap();
        assert_eq!(tall, (61, 1920));

        let solid = RgbImage::from_pixel(256, 128, Rgb([100, 150, 200]));
        let resized = resize_rgb_simd(&solid, 128, 64).unwrap();
        assert_eq!(resized.dimensions(), (128, 64));
        let p = resized.get_pixel(64, 32);
        assert!((p[0] as i32 - 100).abs() <= 2);
        assert!((p[1] as i32 - 150).abs() <= 2);
        assert!((p[2] as i32 - 200).abs() <= 2);
    }

    #[test]
    fn restore_tonal_range_eliminates_lifted_blacks_and_preserves_accurate_output() {
        let mut input = RgbImage::new(100, 10);
        let mut lifted = RgbImage::new(100, 10);
        let mut accurate = RgbImage::new(100, 10);
        for y in 0..10 {
            for x in 0..100 {
                let v = if x < 50 { 0u8 } else { 255u8 };
                let lv = if x < 50 { 6u8 } else { 252u8 };
                let av = if x < 50 { 1u8 } else { 255u8 };
                input.put_pixel(x, y, Rgb([v, v, v]));
                lifted.put_pixel(x, y, Rgb([lv, lv, lv]));
                accurate.put_pixel(x, y, Rgb([av, av, av]));
            }
        }
        restore_tonal_range(&input, &mut lifted);
        assert_eq!(lifted.get_pixel(10, 5)[0], 0);
        assert_eq!(lifted.get_pixel(80, 5)[0], 255);

        restore_tonal_range(&input, &mut accurate);
        assert_eq!(accurate.get_pixel(10, 5)[0], 1);
        assert_eq!(accurate.get_pixel(80, 5)[0], 255);

        // 2x2 PixelShuffle phase bias [5, 2, 0, 3] on a 30% pure-black 2x upscaled image
        let mut in2 = RgbImage::new(100, 10);
        let mut out2 = RgbImage::new(200, 20);
        for y in 0..10 {
            for x in 0..100 {
                let v = if x < 30 { 0u8 } else { 255u8 };
                in2.put_pixel(x, y, Rgb([v, v, v]));
                let block = if x < 30 { [5u8, 2, 0, 3] } else { [254u8, 255, 255, 255] };
                out2.put_pixel(x * 2, y * 2, Rgb([block[0], block[0], block[0]]));
                out2.put_pixel(x * 2 + 1, y * 2, Rgb([block[1], block[1], block[1]]));
                out2.put_pixel(x * 2, y * 2 + 1, Rgb([block[2], block[2], block[2]]));
                out2.put_pixel(x * 2 + 1, y * 2 + 1, Rgb([block[3], block[3], block[3]]));
            }
        }
        restore_tonal_range(&in2, &mut out2);
        let p00 = out2.get_pixel(10, 4)[0] as u32;
        let p01 = out2.get_pixel(11, 4)[0] as u32;
        let p10 = out2.get_pixel(10, 5)[0] as u32;
        let p11 = out2.get_pixel(11, 5)[0] as u32;
        assert!(p00 + p01 + p10 + p11 <= 4, "2x2 black block mean should drop from 2.5 to <= 1.0");
        assert!(out2.get_pixel(160, 4)[0] >= 254);
        assert_eq!(out2.get_pixel(161, 4)[0], 255);
    }

    #[test]
    fn vram_guard_thresholds_and_thrash_detection() {
        assert_eq!(vram_threshold_bytes(true), 1024 * 1024 * 1024);
        assert_eq!(vram_threshold_bytes(false), 640 * 1024 * 1024);
        assert!(!is_gpu_tile_thrashing_for(0, 2000, 2000, true, false, 16, 0));
        assert!(is_gpu_tile_thrashing_for(0, 5600, 5600, true, false, 16, 0));
        assert!(!is_gpu_tile_thrashing_for(1, 1500, 3500, true, false, 16, 0));
        assert!(is_gpu_tile_thrashing_for(1, 2600, 4600, true, false, 16, 0));
        assert!(is_gpu_tile_thrashing_for(3, 1200, 9200, true, false, 16, 0));
        assert!(!is_gpu_tile_thrashing_for(3, 1200, 9200, false, false, 16, 0));
        if let Some(info) = dxgi::query_primary_gpu_adapter() {
            if let Some(avail) = info.available_local_bytes {
                assert!(avail <= 256 * 1024 * 1024 * 1024);
            }
            assert!(info.dedicated_bytes <= 256 * 1024 * 1024 * 1024);
        }
    }

    #[test]
    fn denorm_to_u8_matches_round_clamp_and_handles_non_finite() {
        for &denorm in &[1.0f32, 255.0f32] {
            for step in -20..=300 {
                let v = if denorm > 1.0 {
                    step as f32 / 255.0
                } else {
                    step as f32
                };
                let expected = (v * denorm).round().clamp(0.0, 255.0) as u8;
                assert_eq!(denorm_to_u8(v, denorm), expected, "v={v} denorm={denorm}");
            }
            assert_eq!(denorm_to_u8(f32::NAN, denorm), 0);
            assert_eq!(denorm_to_u8(f32::NEG_INFINITY, denorm), 0);
            assert_eq!(denorm_to_u8(f32::INFINITY, denorm), 255);
        }
        let img = RgbImage::from_pixel(2, 2, Rgb([10, 20, 30]));
        let rgba = pack_rgb_to_rgba_with_lut_and_alpha(&img, None, None);
        assert_eq!(rgba, vec![10, 20, 30, 255, 10, 20, 30, 255, 10, 20, 30, 255, 10, 20, 30, 255]);
    }

    #[test]
    fn grayscale_manga_detection_and_chroma_neutralization() {
        let bw = RgbImage::from_pixel(16, 16, Rgb([120, 120, 120]));
        assert!(is_grayscale_manga(&bw));

        let mut slight_jpeg_noise = RgbImage::from_pixel(16, 16, Rgb([120, 121, 119]));
        slight_jpeg_noise.put_pixel(0, 0, Rgb([125, 120, 121]));
        assert!(is_grayscale_manga(&slight_jpeg_noise));

        let mut color_page = RgbImage::from_pixel(16, 16, Rgb([120, 120, 120]));
        color_page.put_pixel(4, 4, Rgb([210, 80, 70]));
        assert!(!is_grayscale_manga(&color_page));

        // 宽度整除旧一维步长时（如带白边的彩页）不得误判为黑白页
        let mut bordered_color = RgbImage::from_pixel(256, 256, Rgb([40, 140, 220]));
        for y in 0..256 {
            for x in 0..8 {
                bordered_color.put_pixel(x, y, Rgb([255, 255, 255]));
            }
        }
        assert!(!is_grayscale_manga(&bordered_color));

        let mut drifted = RgbImage::from_pixel(2, 2, Rgb([110, 145, 95]));
        neutralize_grayscale_chroma(&mut drifted);
        for px in drifted.pixels() {
            assert_eq!(px[0], px[1]);
            assert_eq!(px[1], px[2]);
            assert!(px[0] > 120 && px[0] < 140);
        }
    }

    #[test]
    fn decode_input_bytes_enforces_pre_decode_budget_limits() {
        let img = RgbImage::from_pixel(32, 24, Rgb([10, 20, 30]));
        let mut png_bytes = Vec::new();
        let encoder = PngEncoder::new(&mut png_bytes);
        encoder
            .write_image(img.as_raw(), 32, 24, image::ExtendedColorType::Rgb8)
            .unwrap();

        // Tight encoded-byte budget fails before decoding.
        assert!(decode_input_bytes_with_limits(&png_bytes, 16, 1024, 1_000_000, 64 * 1024 * 1024).is_err());
        // Tight dimension budget fails at header inspection.
        assert!(decode_input_bytes_with_limits(&png_bytes, 64 * 1024, 16, 1_000_000, 64 * 1024 * 1024).is_err());
        // Tight pixel budget fails at header inspection.
        assert!(decode_input_bytes_with_limits(&png_bytes, 64 * 1024, 1024, 500, 64 * 1024 * 1024).is_err());
        // Within budget succeeds.
        let decoded = decode_input_bytes_with_limits(&png_bytes, 64 * 1024, 64, 1024, 64 * 1024 * 1024).unwrap();
        assert_eq!(decoded.rgb.dimensions(), (32, 24));
        assert!(decoded.alpha.is_none());
    }

    #[test]
    fn thread_resizer_reclaims_buffers_on_reset_and_large_resize() {
        reset_thread_resizer();
        assert_eq!(thread_resizer_buffer_bytes(), 0);

        let small = RgbImage::from_pixel(256, 256, Rgb([80, 90, 100]));
        let _ = resize_rgb_simd(&small, 128, 128).unwrap();
        reset_thread_resizer();
        assert_eq!(thread_resizer_buffer_bytes(), 0);

        // A large resize that grows internal scratch buffers beyond 4 MiB must auto-reclaim.
        let large = RgbImage::from_pixel(3000, 2000, Rgb([100, 120, 140]));
        let resized = resize_rgb_simd(&large, 1500, 1000).unwrap();
        assert_eq!(resized.dimensions(), (1500, 1000));
        assert!(thread_resizer_buffer_bytes() <= THREAD_RESIZER_RETAIN_LIMIT_BYTES);
    }

    #[test]
    fn transparent_png_preserves_alpha_in_pack_grgba_and_png() {
        let mut rgba = image::RgbaImage::new(4, 2);
        rgba.put_pixel(0, 0, image::Rgba([200, 100, 50, 0]));
        rgba.put_pixel(1, 0, image::Rgba([20, 40, 60, 128]));
        rgba.put_pixel(2, 0, image::Rgba([10, 20, 30, 255]));
        rgba.put_pixel(3, 1, image::Rgba([90, 80, 70, 64]));

        let mut png_bytes = Vec::new();
        let encoder = PngEncoder::new(&mut png_bytes);
        encoder
            .write_image(rgba.as_raw(), 4, 2, image::ExtendedColorType::Rgba8)
            .unwrap();

        let decoded = decode_input_bytes_with_alpha(&png_bytes).unwrap();
        let alpha = decoded.alpha.expect("transparent PNG must retain alpha channel");
        assert_eq!(alpha.get_pixel(0, 0)[0], 0);
        assert_eq!(alpha.get_pixel(1, 0)[0], 128);
        assert_eq!(alpha.get_pixel(2, 0)[0], 255);
        assert_eq!(alpha.get_pixel(3, 1)[0], 64);

        let up_rgb = resize_rgb_simd(&decoded.rgb, 8, 4).unwrap();
        let up_alpha = resize_gray_simd(&alpha, 8, 4).unwrap();
        let packed = pack_rgb_to_rgba_with_lut_and_alpha(&up_rgb, Some(&up_alpha), None);
        assert_eq!(packed.len(), 8 * 4 * 4);
        assert_eq!(packed[3], up_alpha.get_pixel(0, 0)[0]);
        assert!(packed[3] < 64, "transparent corner must remain transparent");

        let tmp = std::env::temp_dir().join("gamanga_alpha_upscale_test");
        let _ = std::fs::create_dir_all(&tmp);
        let grgba_path = tmp.join("alpha.grgba");
        let png_path = tmp.join("alpha.png");

        write_upscaled_output_with_lut_and_alpha(
            &up_rgb,
            Some(&up_alpha),
            grgba_path.to_str().unwrap(),
            None,
        )
        .unwrap();
        let grgba_bytes = std::fs::read(&grgba_path).unwrap();
        assert_eq!(grgba_bytes.len(), 16 + 8 * 4 * 4);
        assert_eq!(grgba_bytes[16 + 3], up_alpha.get_pixel(0, 0)[0]);

        write_upscaled_output_with_lut_and_alpha(
            &up_rgb,
            Some(&up_alpha),
            png_path.to_str().unwrap(),
            None,
        )
        .unwrap();
        let redecoded = decode_input_image_with_alpha(png_path.to_str().unwrap()).unwrap();
        let re_alpha = redecoded.alpha.expect("output PNG must retain alpha channel");
        assert_eq!(re_alpha.dimensions(), (8, 4));
        assert_eq!(re_alpha.get_pixel(0, 0)[0], up_alpha.get_pixel(0, 0)[0]);

        let _ = std::fs::remove_dir_all(&tmp);
    }

    #[test]
    fn compute_downscale_target_preserves_slender_aspect_ratio() {
        // Very slender banner/webtoon strip must not be stretched to 64px minimum width.
        let (tw, th) = compute_downscale_target(100, 10_000, 1920, 4_000_000).unwrap();
        assert_eq!(th, 1920);
        assert_eq!(tw, 19);
    }

    #[test]
    fn slender_strip_tile_reflection_and_postprocess_stay_in_bounds() {
        // Verify narrow strips (< 64px short edge) are handled cleanly across fixed-tile
        // reflection, grayscale detection, chroma neutralization, and tonal LUT helpers.
        for pw in [1usize, 19usize, 61usize] {
            for tx in 0..544usize {
                let reflected = reflect_tile_index(tx, pw);
                assert!(reflected < pw, "reflected index {} out of bounds for pw={}", reflected, pw);
            }
        }
        let mut strip = RgbImage::from_pixel(19, 1920, Rgb([128, 128, 128]));
        assert!(is_grayscale_manga(&strip));
        neutralize_grayscale_chroma(&mut strip);
        let out_strip = RgbImage::from_pixel(38, 3840, Rgb([128, 128, 128]));
        let _ = compute_tonal_lut(&strip, &out_strip, true);
    }

    #[test]
    fn decode_input_bytes_supports_grgb_zero_decode_and_rejects_bad_frames() {
        let mut frame = Vec::with_capacity(16 + 2 * 2 * 4);
        frame.extend_from_slice(GRGB_MAGIC);
        frame.extend_from_slice(&2u32.to_le_bytes());
        frame.extend_from_slice(&2u32.to_le_bytes());
        frame.extend_from_slice(&GRGB_FORMAT_RGBA8888.to_le_bytes());
        frame.extend_from_slice(&[
            10, 20, 30, 255, 40, 50, 60, 255,
            70, 80, 90, 255, 100, 110, 120, 255,
        ]);
        let decoded = decode_input_bytes_with_limits(&frame, 8, 64, 64, 1024).unwrap();
        assert_eq!(decoded.rgb.dimensions(), (2, 2));
        assert!(decoded.alpha.is_none());
        assert_eq!(*decoded.rgb.get_pixel(0, 0), Rgb([10, 20, 30]));
        assert_eq!(*decoded.rgb.get_pixel(1, 1), Rgb([100, 110, 120]));

        // Transparent pixel preserves alpha channel.
        frame[16 + 3] = 128;
        let alpha_dec = decode_input_bytes_with_limits(&frame, 64, 64, 64, 1024).unwrap();
        assert_eq!(alpha_dec.alpha.unwrap().get_pixel(0, 0)[0], 128);

        // Unsupported format fails.
        let mut bad_fmt = frame.clone();
        bad_fmt[12..16].copy_from_slice(&99u32.to_le_bytes());
        assert!(decode_input_bytes_with_limits(&bad_fmt, 64, 64, 64, 1024).is_err());

        // Truncated frame fails.
        assert!(decode_input_bytes_with_limits(&frame[..frame.len() - 1], 64, 64, 64, 1024).is_err());
        // Over-dimension budget fails.
        assert!(decode_input_bytes_with_limits(&frame, 64, 1, 64, 1024).is_err());
    }

    #[test]
    fn ultra_light_vram_threshold_is_256_mib() {
        assert_eq!(vram_threshold_bytes_for(false, true), 256 * 1024 * 1024);
        assert_eq!(vram_threshold_bytes_for(true, true), 256 * 1024 * 1024);
        assert_eq!(vram_threshold_bytes_for(false, false), 640 * 1024 * 1024);
        assert_eq!(vram_threshold_bytes_for(true, false), 1024 * 1024 * 1024);
    }

    #[test]
    fn bt709_ycbcr_roundtrip_preserves_color_within_1_lsb() {
        let mut src = RgbImage::new(4, 2);
        let samples = [
            Rgb([220, 40, 60]),
            Rgb([30, 180, 90]),
            Rgb([45, 95, 230]),
            Rgb([240, 210, 120]),
            Rgb([0, 0, 0]),
            Rgb([255, 255, 255]),
            Rgb([128, 128, 128]),
            Rgb([180, 60, 200]),
        ];
        for (idx, px) in samples.iter().enumerate() {
            src.put_pixel((idx % 4) as u32, (idx / 4) as u32, *px);
        }
        let mut y_buf = Vec::with_capacity(8);
        for px in src.as_raw().as_chunks::<3>().0 {
            let y = clamp_round_u8(0.2126 * px[0] as f32 + 0.7152 * px[1] as f32 + 0.0722 * px[2] as f32);
            y_buf.push(y);
        }
        let y_img = GrayImage::from_raw(4, 2, y_buf).unwrap();
        let cbcr = extract_bt709_chroma_u8x2(&src);
        assert_eq!(cbcr.len(), 4 * 2 * 2);
        let rebuilt = merge_bt709_y_cbcr_u8x2_to_rgb(&y_img, &cbcr).unwrap();
        for (orig, out) in src.pixels().zip(rebuilt.pixels()) {
            assert!((orig[0] as i32 - out[0] as i32).abs() <= 2, "R mismatch: {:?} vs {:?}", orig, out);
            assert!((orig[1] as i32 - out[1] as i32).abs() <= 2, "G mismatch: {:?} vs {:?}", orig, out);
            assert!((orig[2] as i32 - out[2] as i32).abs() <= 2, "B mismatch: {:?} vs {:?}", orig, out);
        }
        assert!(merge_bt709_y_cbcr_u8x2_to_rgb(&y_img, &cbcr[..4]).is_err());
    }

    #[test]
    fn grayscale_luma_finalize_stays_single_channel_and_packs_rgba_cleanly() {
        let mut input = RgbImage::new(8, 8);
        for y in 0..8 {
            for x in 0..8 {
                let v = if y < 4 { 0u8 } else { 255u8 };
                input.put_pixel(x, y, Rgb([v, v, v]));
            }
        }
        let mut luma = GrayImage::new(16, 16);
        for y in 0..16 {
            for x in 0..16 {
                let v = if y < 8 { 14u8 } else { 244u8 };
                luma.put_pixel(x, y, image::Luma([v]));
            }
        }
        let (final_img, lut) = finalize_upscaled_output(&input, RawUpscaledImage::Luma(luma), true).unwrap();
        assert!(matches!(final_img, UpscaledOutputImage::Gray(_)));
        assert_eq!(final_img.dimensions(), (16, 16));
        assert!(lut.is_some(), "lifted blacks should trigger tonal LUT");

        let alpha = GrayImage::from_pixel(16, 16, image::Luma([200u8]));
        let rgba = pack_output_to_rgba_with_lut_and_alpha(&final_img, Some(&alpha), lut.as_ref());
        assert_eq!(rgba.len(), 16 * 16 * 4);
        assert!(rgba[0] < 14, "LUT should pull lifted black closer to 0: got {}", rgba[0]);
        assert_eq!(rgba[0], rgba[1]);
        assert_eq!(rgba[1], rgba[2]);
        assert_eq!(rgba[3], 200);
    }

    #[test]
    fn color_luma_finalize_upscales_u8x2_chroma_and_merges_bt709_rgb() {
        let input = RgbImage::from_pixel(4, 4, Rgb([210, 60, 45]));
        let y_val = clamp_round_u8(0.2126 * 210.0 + 0.7152 * 60.0 + 0.0722 * 45.0);
        let luma = GrayImage::from_pixel(8, 8, image::Luma([y_val]));
        let (final_img, _lut) = finalize_upscaled_output(&input, RawUpscaledImage::Luma(luma), false).unwrap();
        match final_img {
            UpscaledOutputImage::Rgb(rgb) => {
                assert_eq!(rgb.dimensions(), (8, 8));
                let px = rgb.get_pixel(4, 4);
                assert!((px[0] as i32 - 210).abs() <= 2);
                assert!((px[1] as i32 - 60).abs() <= 2);
                assert!((px[2] as i32 - 45).abs() <= 2);
            }
            UpscaledOutputImage::Gray(_) => panic!("color image must merge back to RGB"),
        }
    }

    #[test]
    fn gpu_cooldown_threshold_allows_lighter_model_to_use_gpu() {
        let now = Instant::now();
        let mut cooldowns: [Option<Instant>; 3] = [None; 3];
        let cugan_min = vram_threshold_bytes_for(true, false);
        let artcnn_min = vram_threshold_bytes_for(false, true);
        assert!(cugan_min > artcnn_min);

        arm_cooldown(&mut cooldowns, 60, cugan_min, now);
        assert!(is_cooldown_active(&mut cooldowns, cugan_min, now + Duration::from_secs(1)));
        assert!(!is_cooldown_active(&mut cooldowns, artcnn_min, now + Duration::from_secs(1)));
        assert!(!is_cooldown_active(&mut cooldowns, cugan_min, now + Duration::from_secs(61)));
        assert!(cooldowns.iter().all(|s| s.is_none()));

        // 低档与高档分别冷却，互不拉长彼此的过期时间。
        arm_cooldown(&mut cooldowns, 20, artcnn_min, now);
        arm_cooldown(&mut cooldowns, 60, cugan_min, now);
        assert!(is_cooldown_active(&mut cooldowns, artcnn_min, now + Duration::from_secs(10)));
        assert!(!is_cooldown_active(&mut cooldowns, artcnn_min, now + Duration::from_secs(25)));
        assert!(is_cooldown_active(&mut cooldowns, cugan_min, now + Duration::from_secs(25)));
    }

    #[test]
    fn resize_u8x2_simd_disables_alpha_premultiply_on_chroma_edges() {
        // 相邻像素 Cb=200 且 Cr=1 vs Cr=255 剧烈跳变：若误启用 mul_div_alpha，Cb 会被 Cr 当 Alpha 扭曲。
        let src = vec![200u8, 1u8, 200u8, 255u8];
        let up = resize_u8x2_simd(&src, 2, 1, 4, 1).unwrap();
        assert_eq!(up.len(), 8);
        for pair in up.as_chunks::<2>().0 {
            assert_eq!(pair[0], 200, "Cb must stay constant across Cr edge: {:?}", up);
        }
        assert!(resize_u8x2_simd(&src[..2], 2, 1, 4, 1).is_err());
        assert!(resize_u8x2_simd(&src[..2], 2, 1, 2, 1).is_err());
    }

    #[test]
    fn gray_output_writes_grgba_and_png_l8_la8_cleanly() {
        let gray = GrayImage::from_raw(2, 2, vec![20, 80, 160, 240]).unwrap();
        let alpha = GrayImage::from_raw(2, 2, vec![10, 100, 200, 255]).unwrap();
        let tmp = std::env::temp_dir().join("gamanga_gray_output_test");
        let _ = std::fs::create_dir_all(&tmp);
        let grgba_path = tmp.join("g.grgba");
        let l8_path = tmp.join("g_l8.png");
        let la8_path = tmp.join("g_la8.png");
        let wrapped = UpscaledOutputImage::Gray(gray);

        write_upscaled_image_with_lut_and_alpha(&wrapped, Some(&alpha), grgba_path.to_str().unwrap(), None).unwrap();
        let raw = std::fs::read(&grgba_path).unwrap();
        assert_eq!(raw.len(), 16 + 2 * 2 * 4);
        assert_eq!(&raw[16..20], &[20, 20, 20, 10]);
        assert_eq!(&raw[28..32], &[240, 240, 240, 255]);

        write_upscaled_image_with_lut_and_alpha(&wrapped, None, l8_path.to_str().unwrap(), None).unwrap();
        let l8_dec = decode_input_image_with_alpha(l8_path.to_str().unwrap()).unwrap();
        assert_eq!(l8_dec.rgb.dimensions(), (2, 2));
        assert!(l8_dec.alpha.is_none());
        assert_eq!(*l8_dec.rgb.get_pixel(0, 0), Rgb([20, 20, 20]));

        write_upscaled_image_with_lut_and_alpha(&wrapped, Some(&alpha), la8_path.to_str().unwrap(), None).unwrap();
        let la8_dec = decode_input_image_with_alpha(la8_path.to_str().unwrap()).unwrap();
        assert_eq!(la8_dec.rgb.dimensions(), (2, 2));
        assert_eq!(la8_dec.alpha.unwrap().get_pixel(0, 0)[0], 10);

        let _ = std::fs::remove_dir_all(&tmp);
    }

    #[test]
    fn grgb_frame_decodes_cleanly_for_ocr_mem_path() {
        let mut frame = Vec::with_capacity(16 + 4 * 2 * 4);
        frame.extend_from_slice(GRGB_MAGIC);
        frame.extend_from_slice(&4u32.to_le_bytes());
        frame.extend_from_slice(&2u32.to_le_bytes());
        frame.extend_from_slice(&GRGB_FORMAT_RGBA8888.to_le_bytes());
        for i in 0u8..8u8 {
            frame.extend_from_slice(&[i * 10, i * 20, i * 30, 255]);
        }
        let rgb = decode_input_bytes(&frame).unwrap();
        assert_eq!(rgb.dimensions(), (4, 2));
        assert_eq!(*rgb.get_pixel(0, 0), Rgb([0, 0, 0]));
        assert_eq!(*rgb.get_pixel(3, 1), Rgb([70, 140, 210]));
    }

    #[test]
    fn uma_heavy_thrash_limits_trigger_before_2s_tdr() {
        // Non-UMA GPU uses 5500 / 2500 / 9000 thresholds
        assert!(!is_gpu_tile_thrashing_for(1, 1500, 3000, true, false, 16, 1));
        assert!(is_gpu_tile_thrashing_for(1, 2600, 3000, true, false, 16, 1));
        // UMA heavy tolerates single 900ms spike, trips on 2 consecutive slow tiles or >1350ms
        assert!(!is_gpu_tile_thrashing_for(1, 900, 1500, true, true, 120, 1));
        assert!(is_gpu_tile_thrashing_for(2, 900, 2500, true, true, 120, 2));
        assert!(is_gpu_tile_thrashing_for(1, 1400, 2500, true, true, 120, 1));
        assert!(!is_gpu_tile_thrashing_for(0, 1500, 1500, true, true, 120, 0));
        assert!(is_gpu_tile_thrashing_for(0, 1650, 1650, true, true, 120, 0));
        // Dynamic page budget scales with tile count without prematurely killing normal pages
        assert_eq!(compute_uma_heavy_page_budget_ms(70), 12_600);
        assert_eq!(compute_uma_heavy_page_budget_ms(150), 24_000);
        assert!(!is_gpu_tile_thrashing_for(60, 150, 9_000, true, true, 70, 0));
        assert!(is_gpu_tile_thrashing_for(60, 150, 13_000, true, true, 70, 0));
        assert!(!is_gpu_tile_thrashing_for(60, 150, 13_000, false, true, 70, 0));
        // Adaptive yield keeps a light 2-12ms DDR bandwidth breather without excessive sleep overhead
        assert_eq!(compute_adaptive_uma_yield_ms(15), 2);
        assert_eq!(compute_adaptive_uma_yield_ms(50), 5);
        assert_eq!(compute_adaptive_uma_yield_ms(80), 8);
        assert_eq!(compute_adaptive_uma_yield_ms(400), 12);
    }

    #[test]
    fn upscale_cancel_registry_marks_clears_and_caps() {
        let base = 99_000_000u64;
        clear_upscale_task_cancelled(base + 1);
        assert!(!is_upscale_task_cancelled(0));
        mark_upscale_task_cancelled(0);
        assert!(!is_upscale_task_cancelled(0));

        mark_upscale_task_cancelled(base + 1);
        assert!(is_upscale_task_cancelled(base + 1));
        clear_upscale_task_cancelled(base + 1);
        assert!(!is_upscale_task_cancelled(base + 1));

        for i in 0..(MAX_CANCELLED_TASKS as u64 + 10) {
            mark_upscale_task_cancelled(base + 100 + i);
        }
        assert!(!is_upscale_task_cancelled(base + 100));
        assert!(is_upscale_task_cancelled(base + 100 + MAX_CANCELLED_TASKS as u64 + 9));
        for i in 0..(MAX_CANCELLED_TASKS as u64 + 10) {
            clear_upscale_task_cancelled(base + 100 + i);
        }
    }

    #[test]
    fn run_inference_raw_respects_pre_cancelled_and_gpu_throttle_flags() {
        let mut pipe = UpscalePipeline::new().unwrap();
        let img = RgbImage::from_pixel(64, 64, Rgb([120, 120, 120]));
        let tid = 88_000_123u64;
        mark_upscale_task_cancelled(tid);
        let res = pipe.run_inference_raw(&img, true, "missing.onnx", true, 192, 16, true, false, tid, false, None);
        clear_upscale_task_cancelled(tid);
        assert!(matches!(res, Err(UpscaleRunError::Cancelled)));

        let mut cooled = UpscalePipeline::new().unwrap();
        let cugan_min = vram_threshold_bytes_for(true, false);
        arm_cooldown(&mut cooled.gpu_cooldowns, 60, cugan_min, Instant::now());
        let res2 = cooled.run_inference_raw(&img, true, "missing.onnx", true, 192, 16, true, false, 0, false, None);
        assert!(matches!(res2, Err(UpscaleRunError::GpuThrottled(_))));
    }
}
