use anyhow::{anyhow, Result};
use fast_image_resize::images::Image as FirImage;
use fast_image_resize::{FilterType as FirFilterType, PixelType, ResizeAlg, ResizeOptions, Resizer};
use image::codecs::png::{CompressionType, FilterType as PngFilterType, PngEncoder};
use image::{GrayImage, ImageEncoder, RgbImage};
use ort::environment::Environment;
use ort::session::Session;
use ort::value::TensorRef;
use std::fs::File;
use std::io::{BufWriter, Cursor, Write};
use std::path::Path;
use std::time::{Duration, Instant};

use crate::onnx_dml_fix::rewrite_negative_pads_to_slice;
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
    gpu_fallback_model: Option<String>,
    gpu_max_tile: Option<u32>,
    gpu_cooldown_until: Option<Instant>,
    session: Option<Session>,
}

const MIB: u64 = 1024 * 1024;
const REAL_CUGAN_MIN_VRAM_BYTES: u64 = 1024 * MIB;
const SPAN_MIN_VRAM_BYTES: u64 = 640 * MIB;
const GPU_FIRST_TILE_THRASH_MS: u128 = 5500;
const GPU_SUBSEQUENT_TILE_THRASH_MS: u128 = 2500;
const GPU_PAGE_CUMULATIVE_THRASH_MS: u128 = 9000;
const GPU_VRAM_PRECHECK_COOLDOWN_SECS: u64 = 30;
const GPU_THRASH_COOLDOWN_SECS: u64 = 60;

pub(crate) fn vram_threshold_bytes(range_255: bool) -> u64 {
    if range_255 {
        REAL_CUGAN_MIN_VRAM_BYTES
    } else {
        SPAN_MIN_VRAM_BYTES
    }
}

pub(crate) fn is_gpu_tile_thrashing(
    tile_idx: usize,
    tile_elapsed_ms: u128,
    page_elapsed_ms: u128,
    has_remaining_tiles: bool,
) -> bool {
    if tile_idx == 0 {
        if tile_elapsed_ms > GPU_FIRST_TILE_THRASH_MS {
            return true;
        }
    } else if tile_elapsed_ms > GPU_SUBSEQUENT_TILE_THRASH_MS {
        return true;
    }
    has_remaining_tiles && page_elapsed_ms > GPU_PAGE_CUMULATIVE_THRASH_MS
}

#[cfg(all(target_os = "windows", target_pointer_width = "64"))]
mod dxgi_vram {
    use std::ffi::c_void;
    use std::sync::OnceLock;

    #[repr(C)]
    struct Guid {
        data1: u32,
        data2: u16,
        data3: u16,
        data4: [u8; 8],
    }

    #[repr(C)]
    struct DxgiAdapterDesc1 {
        description: [u16; 128],
        vendor_id: u32,
        device_id: u32,
        sub_sys_id: u32,
        revision: u32,
        dedicated_video_memory: usize,
        dedicated_system_memory: usize,
        shared_system_memory: usize,
        adapter_luid_low: u32,
        adapter_luid_high: i32,
        flags: u32,
    }

    #[repr(C)]
    struct DxgiQueryVideoMemoryInfo {
        budget: u64,
        current_usage: u64,
        available_for_reservation: u64,
        current_reservation: u64,
    }

    const IID_IDXGIFACTORY1: Guid = Guid {
        data1: 0x770aae78,
        data2: 0xf26f,
        data3: 0x4dba,
        data4: [0xa8, 0x29, 0x25, 0x3c, 0x83, 0xd1, 0xb3, 0x87],
    };
    const IID_IDXGIADAPTER3: Guid = Guid {
        data1: 0x645967a4,
        data2: 0x1392,
        data3: 0x4310,
        data4: [0xa7, 0x98, 0x80, 0x53, 0xce, 0x3e, 0x93, 0xfd],
    };
    const DXGI_ADAPTER_FLAG_SOFTWARE: u32 = 2;
    const DXGI_MEMORY_SEGMENT_GROUP_LOCAL: u32 = 0;
    const LOAD_LIBRARY_SEARCH_SYSTEM32: u32 = 0x0000_0800;

    #[link(name = "kernel32")]
    unsafe extern "system" {
        fn LoadLibraryExW(
            lp_lib_file_name: *const u16,
            h_file: *mut c_void,
            dw_flags: u32,
        ) -> *mut c_void;
        fn GetProcAddress(h_module: *mut c_void, lp_proc_name: *const u8) -> *const c_void;
    }

    type CreateDxgiFactory1Fn = unsafe extern "system" fn(*const Guid, *mut *mut c_void) -> i32;
    type QueryInterfaceFn = unsafe extern "system" fn(*mut c_void, *const Guid, *mut *mut c_void) -> i32;
    type ReleaseFn = unsafe extern "system" fn(*mut c_void) -> u32;
    type EnumAdapters1Fn = unsafe extern "system" fn(*mut c_void, u32, *mut *mut c_void) -> i32;
    type GetDesc1Fn = unsafe extern "system" fn(*mut c_void, *mut DxgiAdapterDesc1) -> i32;
    type QueryVideoMemoryInfoFn =
        unsafe extern "system" fn(*mut c_void, u32, u32, *mut DxgiQueryVideoMemoryInfo) -> i32;

    static CREATE_DXGI_FACTORY1: OnceLock<Option<CreateDxgiFactory1Fn>> = OnceLock::new();

    fn get_create_dxgi_factory1() -> Option<CreateDxgiFactory1Fn> {
        *CREATE_DXGI_FACTORY1.get_or_init(|| {
            let dll_name: [u16; 9] = [
                b'd' as u16, b'x' as u16, b'g' as u16, b'i' as u16, b'.' as u16,
                b'd' as u16, b'l' as u16, b'l' as u16, 0,
            ];
            unsafe {
                let module = LoadLibraryExW(
                    dll_name.as_ptr(),
                    std::ptr::null_mut(),
                    LOAD_LIBRARY_SEARCH_SYSTEM32,
                );
                if module.is_null() {
                    return None;
                }
                let proc = GetProcAddress(module, c"CreateDXGIFactory1".as_ptr().cast::<u8>());
                if proc.is_null() {
                    return None;
                }
                Some(std::mem::transmute::<*const c_void, CreateDxgiFactory1Fn>(proc))
            }
        })
    }

    unsafe fn vtable_slot(com_ptr: *mut c_void, idx: usize) -> *const c_void {
        unsafe {
            let vtable = *(com_ptr as *const *const *const c_void);
            *vtable.add(idx)
        }
    }

    unsafe fn com_release(com_ptr: *mut c_void) {
        if !com_ptr.is_null() {
            unsafe {
                let release: ReleaseFn = std::mem::transmute(vtable_slot(com_ptr, 2));
                release(com_ptr);
            }
        }
    }

    pub(crate) fn query_available_vram_info() -> Option<(u64, usize)> {
        // CONSTRAINT: Query DXGI 1.4 per-process local VRAM budget dynamically via dxgi.dll so
        // external GPU workloads filling VRAM trigger a safe CPU fallback before DirectML pages
        // into Shared GPU Memory and stalls desktop rendering. Prefer adapter 0 to match DirectML.
        let create_factory = get_create_dxgi_factory1()?;
        unsafe {
            let mut factory: *mut c_void = std::ptr::null_mut();
            if create_factory(&IID_IDXGIFACTORY1, &mut factory) < 0 || factory.is_null() {
                return None;
            }
            let enum_adapters1: EnumAdapters1Fn = std::mem::transmute(vtable_slot(factory, 12));
            let mut best_dedicated: usize = 0;
            let mut best_info: Option<(u64, usize)> = None;
            for idx in 0..16u32 {
                let mut adapter1: *mut c_void = std::ptr::null_mut();
                if enum_adapters1(factory, idx, &mut adapter1) < 0 || adapter1.is_null() {
                    break;
                }
                let get_desc1: GetDesc1Fn = std::mem::transmute(vtable_slot(adapter1, 10));
                let mut desc: DxgiAdapterDesc1 = std::mem::zeroed();
                if get_desc1(adapter1, &mut desc) >= 0
                    && (desc.flags & DXGI_ADAPTER_FLAG_SOFTWARE) == 0
                    && desc.dedicated_video_memory > 0
                    && (idx == 0 || desc.dedicated_video_memory > best_dedicated)
                {
                    let qi: QueryInterfaceFn = std::mem::transmute(vtable_slot(adapter1, 0));
                    let mut adapter3: *mut c_void = std::ptr::null_mut();
                    if qi(adapter1, &IID_IDXGIADAPTER3, &mut adapter3) >= 0 && !adapter3.is_null() {
                        let query_mem: QueryVideoMemoryInfoFn =
                            std::mem::transmute(vtable_slot(adapter3, 14));
                        let mut info: DxgiQueryVideoMemoryInfo = std::mem::zeroed();
                        if query_mem(adapter3, 0, DXGI_MEMORY_SEGMENT_GROUP_LOCAL, &mut info) >= 0 {
                            let sample = (
                                info.budget.saturating_sub(info.current_usage),
                                desc.dedicated_video_memory,
                            );
                            if idx == 0 {
                                com_release(adapter3);
                                com_release(adapter1);
                                com_release(factory);
                                return Some(sample);
                            }
                            best_dedicated = desc.dedicated_video_memory;
                            best_info = Some(sample);
                        }
                        com_release(adapter3);
                    }
                }
                com_release(adapter1);
            }
            com_release(factory);
            best_info
        }
    }
}

#[cfg(not(all(target_os = "windows", target_pointer_width = "64")))]
mod dxgi_vram {
    pub(crate) fn query_available_vram_info() -> Option<(u64, usize)> {
        None
    }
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
            gpu_fallback_model: None,
            gpu_max_tile: None,
            gpu_cooldown_until: None,
            session: None,
        })
    }

    fn ensure_model(&mut self, model_path: &str, gpu: bool) -> Result<()> {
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
        self.active_ep = ActiveProvider::Cpu;
        self.provider_label = "cpu".to_string();
        let (sess, ep) = if effective_gpu && cfg!(target_os = "windows") {
            match rewrite_negative_pads_to_slice(path) {
                Ok(Some(patched)) => {
                    match load_session_from_bytes_with_fallback(&self.env, &patched, true) {
                        Ok(res) => res,
                        Err(_) => load_session_with_fallback(&self.env, path, true)?,
                    }
                }
                _ => load_session_with_fallback(&self.env, path, true)?,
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
    ) -> Result<(u32, u32)> {
        let decoded = decode_input_image_with_alpha(image_path)?;
        let (final_img, lut) = self.run_inference_with_lut(
            &decoded.rgb,
            model_path,
            range_255,
            tile_size,
            tile_pad,
            gpu,
        )?;
        let (ow, oh) = final_img.dimensions();
        let upscaled_alpha = match decoded.alpha {
            Some(a) => Some(resize_gray_simd(&a, ow, oh)?),
            None => None,
        };
        drop(decoded.rgb);
        write_upscaled_output_with_lut_and_alpha(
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

    pub fn run_inference_with_lut(
        &mut self,
        img: &RgbImage,
        model_path: &str,
        range_255: bool,
        tile_size: u32,
        tile_pad: u32,
        gpu: bool,
    ) -> Result<(RgbImage, Option<[u8; 256]>)> {
        let mut effective_gpu = gpu;
        if effective_gpu {
            if let Some(until) = self.gpu_cooldown_until {
                if Instant::now() < until {
                    effective_gpu = false;
                } else {
                    self.gpu_cooldown_until = None;
                }
            }
        }
        if effective_gpu {
            if let Some((avail, dedicated)) = dxgi_vram::query_available_vram_info() {
                let min_vram = vram_threshold_bytes(range_255);
                if dedicated >= min_vram as usize && avail < min_vram {
                    effective_gpu = false;
                    self.gpu_cooldown_until =
                        Some(Instant::now() + Duration::from_secs(GPU_VRAM_PRECHECK_COOLDOWN_SECS));
                }
            }
        }
        self.ensure_model(model_path, effective_gpu)?;
        let mut tile = tile_size.clamp(64, 768);
        if self.active_ep.is_gpu() {
            if let Some(cap) = self.gpu_max_tile {
                tile = tile.min(cap);
            }
        }
        let pad = tile_pad.clamp(4, 32);
        let dynamic_tile = !self.session_has_fixed_hw();

        let mut out = match self.run_tiled(img, range_255, tile, pad) {
            Ok((out, thrashed)) => {
                if thrashed && self.active_ep.is_gpu() {
                    self.session = None;
                    self.gpu_cooldown_until =
                        Some(Instant::now() + Duration::from_secs(GPU_THRASH_COOLDOWN_SECS));
                }
                out
            }
            Err(TiledError::Fatal(e)) => return Err(e),
            Err(TiledError::VramThrashing(_)) if self.active_ep.is_gpu() => {
                // CONSTRAINT: WDDM shared-memory paging stalls desktop rendering; do not retry
                // smaller GPU tiles. Drop the GPU session immediately, arm a cooldown, and finish on CPU.
                self.session = None;
                self.gpu_cooldown_until =
                    Some(Instant::now() + Duration::from_secs(GPU_THRASH_COOLDOWN_SECS));
                self.ensure_model(model_path, false)?;
                self.run_tiled(img, range_255, tile.min(256), pad)
                    .map(|(o, _)| o)
                    .map_err(TiledError::into_anyhow)?
            }
            Err(TiledError::Retryable(_)) if self.active_ep.is_gpu() && dynamic_tile && tile > 256 => {
                // CONSTRAINT: On GPU OOM/TDR, drop and reload the session before stepping down
                // tile size so DirectML releases the failed larger-tile VRAM pool first, and
                // remember the working cap so subsequent pages do not repeat allocation failures.
                let mut fallback_out = None;
                let mut thrashed = false;
                for &cand in &[512u32, 384u32, 256u32] {
                    if cand < tile {
                        self.session = None;
                        if self.ensure_model(model_path, true).is_err() || !self.active_ep.is_gpu() {
                            break;
                        }
                        match self.run_tiled(img, range_255, cand, pad) {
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
                            Err(TiledError::Fatal(e)) => return Err(e),
                            Err(TiledError::VramThrashing(_)) => {
                                thrashed = true;
                                break;
                            }
                            Err(TiledError::Retryable(_)) => {}
                        }
                    }
                }
                match fallback_out {
                    Some(o) => {
                        if thrashed {
                            self.gpu_cooldown_until = Some(
                                Instant::now() + Duration::from_secs(GPU_THRASH_COOLDOWN_SECS),
                            );
                        }
                        o
                    }
                    None => {
                        if thrashed {
                            self.gpu_cooldown_until = Some(
                                Instant::now() + Duration::from_secs(GPU_THRASH_COOLDOWN_SECS),
                            );
                        } else {
                            self.gpu_fallback_model = Some(model_path.to_string());
                        }
                        self.ensure_model(model_path, false)?;
                        self.run_tiled(img, range_255, 256, pad)
                            .map(|(o, _)| o)
                            .map_err(TiledError::into_anyhow)?
                    }
                }
            }
            Err(TiledError::Retryable(_)) if self.active_ep.is_gpu() => {
                self.gpu_fallback_model = Some(model_path.to_string());
                self.ensure_model(model_path, false)?;
                self.run_tiled(img, range_255, tile.min(256), pad)
                    .map(|(o, _)| o)
                    .map_err(TiledError::into_anyhow)?
            }
            Err(TiledError::VramThrashing(e)) | Err(TiledError::Retryable(e)) => return Err(e),
        };
        let grayscale = is_grayscale_manga(img);
        if grayscale {
            neutralize_grayscale_chroma(&mut out);
        }
        let lut = compute_tonal_lut(img, &out, grayscale);
        Ok((out, lut))
    }

    fn run_tiled(
        &mut self,
        img: &RgbImage,
        range_255: bool,
        tile: u32,
        pad: u32,
    ) -> std::result::Result<(RgbImage, bool), TiledError> {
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
        let max_h = fixed_hw
            .map(|(fh, _)| fh)
            .unwrap_or((tile_h + eff_pad * 2) as usize);
        let max_w = fixed_hw
            .map(|(_, fw)| fw)
            .unwrap_or((tile_w + eff_pad * 2) as usize);
        let mut input_scratch = Vec::<f32>::with_capacity(3 * max_h * max_w);
        let img_raw = img.as_raw();
        let img_stride = (w as usize) * 3;
        let page_start = Instant::now();
        let mut tile_idx: usize = 0;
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

                let plane = in_w * in_h;
                input_scratch.resize(3 * plane, 0f32);
                let norm = if range_255 { 1.0f32 } else { 1.0f32 / 255.0f32 };
                let (r_plane, gb_planes) = input_scratch.split_at_mut(plane);
                let (g_plane, b_plane) = gb_planes.split_at_mut(plane);
                let px0_usize = px0 as usize;
                let py0_usize = py0 as usize;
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

                let tensor = TensorRef::from_array_view(([1usize, 3, in_h, in_w], input_scratch.as_slice()))
                    .map_err(|e| TiledError::Fatal(e.into()))?;
                let tile_start = Instant::now();
                let outputs = sess
                    .run(ort::inputs![input_name.as_str() => tensor])
                    .map_err(|e| TiledError::Retryable(e.into()))?;
                if is_gpu {
                    let tile_ms = tile_start.elapsed().as_millis();
                    let page_ms = page_start.elapsed().as_millis();
                    let has_remaining = x1 < w || y1 < h;
                    if is_gpu_tile_thrashing(tile_idx, tile_ms, page_ms, has_remaining) {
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
                if shape.len() != 4 || shape[1] < 3 {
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
                let dst = out_img.get_or_insert_with(|| RgbImage::new(out_total_w, out_total_h));

                let out_plane = out_w * out_h;
                if out_slice.len() < 3 * out_plane {
                    return Err(TiledError::Fatal(anyhow!("Truncated upscale output tensor")));
                }

                let crop_x0 = ((x0 - px0) * s) as usize;
                let crop_y0 = ((y0 - py0) * s) as usize;
                let copy_w = ((x1 - x0) * s) as usize;
                let copy_h = ((y1 - y0) * s) as usize;
                let dst_x0 = (x0 * s) as usize;
                let dst_y0 = (y0 * s) as usize;
                let dst_stride = (out_total_w as usize) * 3;
                let dst_raw = dst.as_mut();
                let denorm = if range_255 { 1.0f32 } else { 255.0f32 };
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

                x0 = x1;
            }
            y0 = y1;
        }

        let out = out_img.ok_or_else(|| TiledError::Fatal(anyhow!("Upscale produced no output")))?;
        Ok((out, page_thrashed))
    }
}

enum TiledError {
    Retryable(anyhow::Error),
    VramThrashing(anyhow::Error),
    Fatal(anyhow::Error),
}

impl TiledError {
    fn into_anyhow(self) -> anyhow::Error {
        match self {
            Self::Retryable(e) | Self::VramThrashing(e) | Self::Fatal(e) => e,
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

/// Compute an optional 256-entry tonal-range LUT when an upscale model (such as LUDVAE-trained
/// SPAN) lifts dark blacks or compresses paper whites, creating a washed-out haze on manga pages.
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
    let mut in_hist = [0u64; 256];
    for px in input.as_raw().as_chunks::<3>().0 {
        let luma = ((77u32 * px[0] as u32 + 150u32 * px[1] as u32 + 29u32 * px[2] as u32) >> 8) as usize;
        in_hist[luma] += 1;
    }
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
    // CONSTRAINT: Avoid libm roundf calls on baseline SSE2 x86_64-msvc so LLVM auto-vectorizes tile stitching.
    ((v * denorm).clamp(0.0, 255.0) + 0.5) as u8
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
    let options = ResizeOptions::new()
        .resize_alg(ResizeAlg::Convolution(filter));
    THREAD_RESIZER.with(|cell| {
        let mut resizer = cell.borrow_mut();
        let res = resizer.resize(&src_image, &mut dst_image, Some(&options));
        if resizer.size_of_internal_buffers() > THREAD_RESIZER_RETAIN_LIMIT_BYTES {
            resizer.reset_internal_buffers();
        }
        res
    })
    .map_err(|e| anyhow!("SIMD resize failed: {}", e))?;
    RgbImage::from_raw(target_w, target_h, dst_image.into_vec())
        .ok_or_else(|| anyhow!("Invalid resized RGB buffer length"))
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
    let options = ResizeOptions::new()
        .resize_alg(ResizeAlg::Convolution(FirFilterType::Bilinear));
    THREAD_RESIZER.with(|cell| {
        let mut resizer = cell.borrow_mut();
        let res = resizer.resize(&src_image, &mut dst_image, Some(&options));
        if resizer.size_of_internal_buffers() > THREAD_RESIZER_RETAIN_LIMIT_BYTES {
            resizer.reset_internal_buffers();
        }
        res
    })
    .map_err(|e| anyhow!("SIMD alpha resize failed: {}", e))?;
    GrayImage::from_raw(target_w, target_h, dst_image.into_vec())
        .ok_or_else(|| anyhow!("Invalid resized alpha buffer length"))
}

#[cfg(test)]
pub fn pack_rgb_to_rgba(img: &RgbImage) -> Vec<u8> {
    pack_rgb_to_rgba_with_lut(img, None)
}

pub fn pack_rgb_to_rgba_with_lut(img: &RgbImage, lut: Option<&[u8; 256]>) -> Vec<u8> {
    pack_rgb_to_rgba_with_lut_and_alpha(img, None, lut)
}

pub fn pack_rgb_to_rgba_with_lut_and_alpha(
    img: &RgbImage,
    alpha: Option<&GrayImage>,
    lut: Option<&[u8; 256]>,
) -> Vec<u8> {
    let (w, h) = img.dimensions();
    let pixel_count = (w as usize).saturating_mul(h as usize);
    let mut rgba = vec![0u8; pixel_count.saturating_mul(4)];
    let (src_px, _) = img.as_raw().as_chunks::<3>();
    let (dst_px, _) = rgba.as_chunks_mut::<4>();
    let alpha_raw = alpha
        .filter(|a| a.dimensions() == (w, h))
        .map(|a| a.as_raw().as_slice());
    match (lut, alpha_raw) {
        (Some(table), Some(a_slice)) => {
            for ((src, &a), dst) in src_px.iter().zip(a_slice.iter()).zip(dst_px.iter_mut()) {
                dst[0] = table[src[0] as usize];
                dst[1] = table[src[1] as usize];
                dst[2] = table[src[2] as usize];
                dst[3] = a;
            }
        }
        (Some(table), None) => {
            for (src, dst) in src_px.iter().zip(dst_px.iter_mut()) {
                dst[0] = table[src[0] as usize];
                dst[1] = table[src[1] as usize];
                dst[2] = table[src[2] as usize];
                dst[3] = 255;
            }
        }
        (None, Some(a_slice)) => {
            for ((src, &a), dst) in src_px.iter().zip(a_slice.iter()).zip(dst_px.iter_mut()) {
                dst[0] = src[0];
                dst[1] = src[1];
                dst[2] = src[2];
                dst[3] = a;
            }
        }
        (None, None) => {
            for (src, dst) in src_px.iter().zip(dst_px.iter_mut()) {
                dst[0] = src[0];
                dst[1] = src[1];
                dst[2] = src[2];
                dst[3] = 255;
            }
        }
    }
    rgba
}

#[cfg(test)]
pub fn write_upscaled_output(final_img: &RgbImage, output_path: &str) -> Result<(u32, u32)> {
    write_upscaled_output_with_lut(final_img, output_path, None)
}

pub fn write_upscaled_output_with_lut(
    final_img: &RgbImage,
    output_path: &str,
    lut: Option<&[u8; 256]>,
) -> Result<(u32, u32)> {
    write_upscaled_output_with_lut_and_alpha(final_img, None, output_path, lut)
}

pub fn write_upscaled_output_with_lut_and_alpha(
    final_img: &RgbImage,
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
        let raw = final_img.as_raw();
        let row_rgb_len = (fw as usize) * 3;
        let row_alpha_len = fw as usize;
        let mut row_rgba = vec![255u8; (fw as usize) * 4];
        for (row_idx, row) in raw.chunks_exact(row_rgb_len).enumerate() {
            let (src_px, _) = row.as_chunks::<3>();
            let (dst_px, _) = row_rgba.as_chunks_mut::<4>();
            let alpha_row = valid_alpha.map(|a| {
                let start = row_idx * row_alpha_len;
                &a.as_raw()[start..start + row_alpha_len]
            });
            match (lut, alpha_row) {
                (Some(table), Some(a_row)) => {
                    for ((src, &a), dst) in src_px.iter().zip(a_row.iter()).zip(dst_px.iter_mut()) {
                        dst[0] = table[src[0] as usize];
                        dst[1] = table[src[1] as usize];
                        dst[2] = table[src[2] as usize];
                        dst[3] = a;
                    }
                }
                (Some(table), None) => {
                    for (src, dst) in src_px.iter().zip(dst_px.iter_mut()) {
                        dst[0] = table[src[0] as usize];
                        dst[1] = table[src[1] as usize];
                        dst[2] = table[src[2] as usize];
                    }
                }
                (None, Some(a_row)) => {
                    for ((src, &a), dst) in src_px.iter().zip(a_row.iter()).zip(dst_px.iter_mut()) {
                        dst[0] = src[0];
                        dst[1] = src[1];
                        dst[2] = src[2];
                        dst[3] = a;
                    }
                }
                (None, None) => {
                    for (src, dst) in src_px.iter().zip(dst_px.iter_mut()) {
                        dst[0] = src[0];
                        dst[1] = src[1];
                        dst[2] = src[2];
                    }
                }
            }
            writer.write_all(&row_rgba)?;
        }
        writer.flush()?;
    } else {
        let file = File::create(output_path)?;
        let encoder = PngEncoder::new_with_quality(
            BufWriter::new(file),
            CompressionType::Fast,
            PngFilterType::Sub,
        );
        if let Some(a) = valid_alpha {
            let rgba = pack_rgb_to_rgba_with_lut_and_alpha(final_img, Some(a), lut);
            encoder.write_image(&rgba, fw, fh, image::ExtendedColorType::Rgba8)?;
        } else if let Some(table) = lut {
            let mapped: Vec<u8> = final_img.as_raw().iter().map(|&b| table[b as usize]).collect();
            encoder.write_image(&mapped, fw, fh, image::ExtendedColorType::Rgb8)?;
        } else {
            encoder.write_image(
                final_img.as_raw(),
                fw,
                fh,
                image::ExtendedColorType::Rgb8,
            )?;
        }
    }
    Ok((fw, fh))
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
        assert!(!is_gpu_tile_thrashing(0, 2000, 2000, true));
        assert!(is_gpu_tile_thrashing(0, 5600, 5600, true));
        assert!(!is_gpu_tile_thrashing(1, 1500, 3500, true));
        assert!(is_gpu_tile_thrashing(1, 2600, 4600, true));
        assert!(is_gpu_tile_thrashing(3, 1200, 9200, true));
        assert!(!is_gpu_tile_thrashing(3, 1200, 9200, false));
        if let Some((avail, dedicated)) = dxgi_vram::query_available_vram_info() {
            assert!(avail <= 256 * 1024 * 1024 * 1024);
            assert!(dedicated <= 256 * 1024 * 1024 * 1024);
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
        let rgba = pack_rgb_to_rgba_with_lut(&img, None);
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
}
