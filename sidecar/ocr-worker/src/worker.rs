use anyhow::Result;
use serde::{Deserialize, Serialize};
use std::path::Path;
use std::sync::Mutex;
use std::time::Instant;

use crate::pipeline::{init_ort_runtime, load_session_with_fallback, OcrPipeline};
use crate::upscale::{
    compute_downscale_target, decode_input_bytes, decode_input_image, pack_rgb_to_rgba_with_lut,
    resize_rgb_simd, write_upscaled_output_with_lut, UpscalePipeline,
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
}

impl WorkerState {
    pub fn unload_all(&mut self) {
        self.ocr = None;
        self.upscale = None;
    }

    fn current_provider(&self) -> Option<String> {
        self.ocr
            .as_ref()
            .map(|p| p.provider_label.clone())
            .or_else(|| self.upscale.as_ref().map(|p| p.provider_label.clone()))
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
    let decoded = match decode_input_bytes(img_bytes) {
        Ok(i) => i,
        Err(e) => {
            return (
                serialize_response(&WorkerResponse::err(
                    Some(started.elapsed().as_millis()),
                    e.to_string(),
                )),
                None,
            );
        }
    };
    let (orig_w, orig_h) = decoded.dimensions();
    if orig_w < 64 || orig_h < 64 {
        return (
            serialize_response(&WorkerResponse::err(
                Some(started.elapsed().as_millis()),
                format!("Input image too small for upscaling: {}x{}", orig_w, orig_h),
            )),
            None,
        );
    }
    let (img, downscaled_from) = if let Some((tw, th)) =
        compute_downscale_target(orig_w, orig_h, req.max_input_long_side, req.max_input_pixels)
    {
        match resize_rgb_simd(&decoded, tw, th) {
            Ok(resized) => (resized, Some((orig_w, orig_h))),
            Err(e) => {
                return (
                    serialize_response(&WorkerResponse::err(
                        Some(started.elapsed().as_millis()),
                        e.to_string(),
                    )),
                    None,
                );
            }
        }
    } else {
        (decoded, None)
    };
    let (in_w, in_h) = img.dimensions();

    let infer_res = {
        let mut guard = state_mutex.lock().unwrap_or_else(|poisoned| {
            let mut inner = poisoned.into_inner();
            inner.unload_all();
            inner
        });
        match guard.ensure_upscale() {
            Ok(up) => {
                let out = up.run_inference_with_lut(
                    &img,
                    &req.model_path,
                    req.range_255,
                    req.tile_size,
                    req.tile_pad,
                    req.gpu,
                );
                let provider = up.provider_label.clone();
                out.map(|(o, lut)| (o, lut, provider))
            }
            Err(e) => Err(e),
        }
    };
    drop(img);

    let (final_img, lut, provider) = match infer_res {
        Ok(triple) => triple,
        Err(e) => {
            return (
                serialize_response(&WorkerResponse::err(
                    Some(started.elapsed().as_millis()),
                    e.to_string(),
                )),
                None,
            );
        }
    };
    let (ow, oh) = final_img.dimensions();
    let rgba = pack_rgb_to_rgba_with_lut(&final_img, lut.as_ref());
    let resp = WorkerResponse {
        ok: true,
        provider: Some(provider),
        elapsed_ms: Some(started.elapsed().as_millis()),
        regions: None,
        output_width: Some(ow),
        output_height: Some(oh),
        input_width: Some(in_w),
        input_height: Some(in_h),
        downscaled_from_width: downscaled_from.map(|(w, _)| w),
        downscaled_from_height: downscaled_from.map(|(_, h)| h),
        error: None,
    };
    (serialize_response(&resp), Some(rgba))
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
    let mut guard = state_mutex.lock().unwrap_or_else(|poisoned| {
        let mut inner = poisoned.into_inner();
        inner.unload_all();
        inner
    });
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

    if let WorkerCommand::UpscalePage {
        image_path,
        output_path,
        model_path,
        range_255,
        tile_size,
        tile_pad,
        gpu,
    } = cmd
    {
        let started = Instant::now();
        let img = match decode_input_image(&image_path) {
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
        let infer_res = {
            let mut guard = state_mutex.lock().unwrap_or_else(|poisoned| {
                let mut inner = poisoned.into_inner();
                inner.unload_all();
                inner
            });
            match guard.ensure_upscale() {
                Ok(up) => {
                    let out = up.run_inference_with_lut(
                        &img,
                        &model_path,
                        range_255,
                        tile_size,
                        tile_pad,
                        gpu,
                    );
                    let provider = up.provider_label.clone();
                    out.map(|(o, lut)| (o, lut, provider))
                }
                Err(e) => Err(e),
            }
        };
        drop(img);
        let (final_img, lut, provider) = match infer_res {
            Ok(triple) => triple,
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
        let resp = match write_upscaled_output_with_lut(&final_img, &output_path, lut.as_ref()) {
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
        let mut guard = state_mutex.lock().unwrap_or_else(|poisoned| {
            let mut inner = poisoned.into_inner();
            inner.unload_all();
            inner
        });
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

    let mut guard = state_mutex.lock().unwrap_or_else(|poisoned| {
        let mut inner = poisoned.into_inner();
        inner.unload_all();
        inner
    });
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
        WorkerCommand::Unload { target } => {
            match target.as_str() {
                "upscale" => {
                    state.upscale = None;
                }
                "ocr" => {
                    state.ocr = None;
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
        WorkerCommand::Shutdown => {
            let provider = state.current_provider();
            state.unload_all();
            (WorkerResponse::ok(provider, Some(0)), true)
        }
    };

    (serialize_response(&resp), should_exit)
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
