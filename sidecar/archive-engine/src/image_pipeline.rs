use crate::avif_decode::{decode_avif_rgba, is_avif_bytes};
use crate::image_decode::{
    decode_jxl_rgba, ImageDecodeResponse, MAX_DECODED_RGBA_BYTES, MAX_ENCODED_IMAGE_BYTES,
};
use fast_image_resize::images::{Image as FirImage, ImageRef as FirImageRef};
use fast_image_resize::{FilterType, PixelType, ResizeAlg, ResizeOptions, Resizer};
use image::codecs::jpeg::JpegEncoder;
use image::ExtendedColorType;
use image_webp::WebPDecoder;
use jxl_oxide::{AllocTracker, InitializeResult, JxlImage};
use png::{ColorType as PngColorType, Decoder as PngDecoder, Transformations};
use serde::{Deserialize, Serialize};
use std::io::Cursor;
use std::time::Instant;
use zune_core::bytestream::ZCursor;
use zune_core::colorspace::ColorSpace;
use zune_core::options::DecoderOptions;
use zune_jpeg::{JpegDecoder, ScanlineReadStatus, ScanlineStatus};

pub const MAX_PIPELINE_DIM: u32 = 16_384;
pub const MAX_WEBTOON_HEIGHT: u32 = 65_536;
pub const MAX_BLOCK_OPS: usize = 16_384;
const JXL_HEADER_CHUNK_BYTES: usize = 4096;
const MAX_JXL_PROBE_ALLOC_BYTES: usize = 16 * 1024 * 1024;
const GRGB_MAGIC: &[u8; 4] = b"GRGB";
const GRGB_FORMAT_RGBA8888: u32 = 1;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "lowercase")]
pub enum ImageFormatKind {
    Grgb,
    Jpeg,
    Png,
    Webp,
    Jxl,
    Avif,
}

#[derive(Debug, Serialize)]
pub struct ImageProbeResponse {
    pub ok: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub width: Option<u32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub height: Option<u32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub format: Option<ImageFormatKind>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub orientation: Option<u8>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}

impl ImageProbeResponse {
    fn ok(width: u32, height: u32, format: ImageFormatKind, orientation: u8) -> Self {
        Self {
            ok: true,
            width: Some(width),
            height: Some(height),
            format: Some(format),
            orientation: Some(orientation),
            error: None,
        }
    }

    pub fn err(msg: String) -> Self {
        Self {
            ok: false,
            width: None,
            height: None,
            format: None,
            orientation: None,
            error: Some(msg),
        }
    }
}

#[derive(Debug, Serialize)]
pub struct CoverCompactResponse {
    pub ok: bool,
    pub passthrough: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub width: Option<u32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub height: Option<u32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub elapsed_ms: Option<u64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}

impl CoverCompactResponse {
    fn passthrough(width: u32, height: u32, elapsed_ms: u64) -> Self {
        Self {
            ok: true,
            passthrough: true,
            width: Some(width),
            height: Some(height),
            elapsed_ms: Some(elapsed_ms),
            error: None,
        }
    }

    fn encoded(width: u32, height: u32, elapsed_ms: u64) -> Self {
        Self {
            ok: true,
            passthrough: false,
            width: Some(width),
            height: Some(height),
            elapsed_ms: Some(elapsed_ms),
            error: None,
        }
    }

    pub fn err(msg: String) -> Self {
        Self {
            ok: false,
            passthrough: false,
            width: None,
            height: None,
            elapsed_ms: None,
            error: Some(msg),
        }
    }
}

#[derive(Debug, Deserialize)]
pub struct TileDecodeSpec {
    pub max_side: u32,
    pub max_pixels: u64,
    #[serde(default)]
    pub allow_vertical_tiling: bool,
    #[serde(default = "default_tile_height")]
    pub tile_height: u32,
    #[serde(default = "default_tile_max_width")]
    pub tile_max_width: u32,
    #[serde(default = "default_tile_max_total_pixels")]
    pub tile_max_total_pixels: u64,
    #[serde(default = "default_decode_max_side")]
    pub decode_max_side: u32,
}

fn default_tile_height() -> u32 {
    2048
}
fn default_tile_max_width() -> u32 {
    2048
}
fn default_tile_max_total_pixels() -> u64 {
    24_000_000
}
fn default_decode_max_side() -> u32 {
    6144
}

#[derive(Debug, Serialize)]
pub struct TileMeta {
    pub width: u32,
    pub height: u32,
    pub byte_offset: u64,
    pub byte_len: u64,
}

#[derive(Debug, Serialize)]
pub struct TileDecodeResponse {
    pub ok: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub orig_width: Option<u32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub orig_height: Option<u32>,
    pub capped_by_budget: bool,
    pub needs_vertical_tile_recheck: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub tiles: Option<Vec<TileMeta>>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub elapsed_ms: Option<u64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}

impl TileDecodeResponse {
    pub fn err(msg: String) -> Self {
        Self {
            ok: false,
            orig_width: None,
            orig_height: None,
            capped_by_budget: false,
            needs_vertical_tile_recheck: false,
            tiles: None,
            elapsed_ms: None,
            error: Some(msg),
        }
    }
}

#[derive(Debug, Deserialize)]
struct BlockBlitOp {
    sx: u32,
    sy: u32,
    sw: u32,
    sh: u32,
    dx: u32,
    dy: u32,
    #[serde(default)]
    rot: u8,
}

#[derive(Debug, Deserialize)]
struct RearrangeSpec {
    out_width: Option<u32>,
    out_height: Option<u32>,
    ops: Vec<BlockBlitOp>,
}

fn is_jxl_bytes(input: &[u8]) -> bool {
    if input.len() >= 2 && input[0] == 0xFF && input[1] == 0x0A {
        return true;
    }
    input.len() >= 12
        && input[0..12]
            == [
                0x00, 0x00, 0x00, 0x0C, 0x4A, 0x58, 0x4C, 0x20, 0x0D, 0x0A, 0x87, 0x0A,
            ]
}

fn parse_grgb_header(input: &[u8]) -> Option<(u32, u32)> {
    if input.len() < 16 || &input[0..4] != GRGB_MAGIC {
        return None;
    }
    let w = u32::from_le_bytes([input[4], input[5], input[6], input[7]]);
    let h = u32::from_le_bytes([input[8], input[9], input[10], input[11]]);
    let fmt = u32::from_le_bytes([input[12], input[13], input[14], input[15]]);
    if fmt != GRGB_FORMAT_RGBA8888 || w == 0 || h == 0 {
        return None;
    }
    Some((w, h))
}

fn detect_format(input: &[u8]) -> Option<ImageFormatKind> {
    if parse_grgb_header(input).is_some() {
        return Some(ImageFormatKind::Grgb);
    }
    if input.len() >= 3 && input[0] == 0xFF && input[1] == 0xD8 && input[2] == 0xFF {
        return Some(ImageFormatKind::Jpeg);
    }
    if input.len() >= 8 && &input[0..8] == b"\x89PNG\r\n\x1a\n" {
        return Some(ImageFormatKind::Png);
    }
    if input.len() >= 12 && &input[0..4] == b"RIFF" && &input[8..12] == b"WEBP" {
        return Some(ImageFormatKind::Webp);
    }
    if is_jxl_bytes(input) {
        return Some(ImageFormatKind::Jxl);
    }
    if is_avif_bytes(input) {
        return Some(ImageFormatKind::Avif);
    }
    None
}

/// Parse JPEG APP1 Exif TIFF IFD0 orientation tag (0x0112), returning 1..=8 (defaults to 1).
pub fn parse_jpeg_exif_orientation(bytes: &[u8]) -> u8 {
    if bytes.len() < 4 || bytes[0] != 0xFF || bytes[1] != 0xD8 {
        return 1;
    }
    let u16_be = |off: usize| -> u16 { u16::from_be_bytes([bytes[off], bytes[off + 1]]) };
    let u16_e = |off: usize, le: bool| -> u16 {
        if le {
            u16::from_le_bytes([bytes[off], bytes[off + 1]])
        } else {
            u16::from_be_bytes([bytes[off], bytes[off + 1]])
        }
    };
    let u32_e = |off: usize, le: bool| -> u32 {
        if le {
            u32::from_le_bytes([bytes[off], bytes[off + 1], bytes[off + 2], bytes[off + 3]])
        } else {
            u32::from_be_bytes([bytes[off], bytes[off + 1], bytes[off + 2], bytes[off + 3]])
        }
    };

    let mut pos = 2usize;
    while pos + 2 <= bytes.len() {
        if bytes[pos] != 0xFF {
            return 1;
        }
        while pos < bytes.len() && bytes[pos] == 0xFF {
            pos += 1;
        }
        if pos >= bytes.len() {
            return 1;
        }
        let marker = bytes[pos];
        pos += 1;
        if marker == 0xDA || marker == 0xD9 {
            return 1;
        }
        if marker == 0x01 || (0xD0..=0xD7).contains(&marker) {
            continue;
        }
        if pos + 2 > bytes.len() {
            return 1;
        }
        let seg_len = u16_be(pos) as usize;
        if seg_len < 2 || pos.saturating_add(seg_len) > bytes.len() {
            return 1;
        }
        if marker == 0xE1 && seg_len >= 16 && &bytes[pos + 2..pos + 8] == b"Exif\0\0" {
            let tiff_start = pos + 8;
            let tiff_end = pos + seg_len;
            if tiff_start + 8 > tiff_end {
                return 1;
            }
            let le = match &bytes[tiff_start..tiff_start + 2] {
                b"II" => true,
                b"MM" => false,
                _ => return 1,
            };
            if u16_e(tiff_start + 2, le) != 42 {
                return 1;
            }
            let ifd_offset = u32_e(tiff_start + 4, le) as usize;
            let Some(ifd_pos) = tiff_start.checked_add(ifd_offset) else {
                return 1;
            };
            if ifd_offset < 8 || ifd_pos + 2 > tiff_end {
                return 1;
            }
            let count = u16_e(ifd_pos, le) as usize;
            for i in 0..count {
                let Some(entry) = ifd_pos.checked_add(2).and_then(|b| b.checked_add(i * 12)) else {
                    break;
                };
                if entry + 12 > tiff_end {
                    break;
                }
                if u16_e(entry, le) == 0x0112 {
                    let raw = u16_e(entry + 8, le);
                    return if (1..=8).contains(&raw) {
                        raw as u8
                    } else {
                        1
                    };
                }
            }
            return 1;
        }
        pos += seg_len;
    }
    1
}

fn orient_dims(w: u32, h: u32, orientation: u8) -> (u32, u32) {
    if matches!(orientation, 5..=8) {
        (h, w)
    } else {
        (w, h)
    }
}

fn apply_exif_orientation_rgba(rgba: Vec<u8>, w: u32, h: u32, orientation: u8) -> (Vec<u8>, u32, u32) {
    if orientation <= 1 || orientation > 8 {
        return (rgba, w, h);
    }
    let sw = w as usize;
    let sh = h as usize;
    let (dw, dh) = orient_dims(w, h, orientation);
    let dw_u = dw as usize;
    let mut dst = vec![0u8; rgba.len()];
    for y in 0..sh {
        for x in 0..sw {
            let (tx, ty) = match orientation {
                2 => (sw - 1 - x, y),
                3 => (sw - 1 - x, sh - 1 - y),
                4 => (x, sh - 1 - y),
                5 => (y, x),
                6 => (sh - 1 - y, x),
                7 => (sh - 1 - y, sw - 1 - x),
                8 => (y, sw - 1 - x),
                _ => (x, y),
            };
            let s_off = (y * sw + x) * 4;
            let d_off = (ty * dw_u + tx) * 4;
            dst[d_off..d_off + 4].copy_from_slice(&rgba[s_off..s_off + 4]);
        }
    }
    (dst, dw, dh)
}

fn decode_target_size(w: u32, h: u32, max_side: u32, max_pixels: u64) -> (u32, u32) {
    if w == 0 || h == 0 {
        return (w.max(1), h.max(1));
    }
    let long_side = w.max(h);
    let side_scale = if max_side > 0 && long_side > max_side {
        max_side as f32 / long_side as f32
    } else {
        1.0f32
    };
    let pixels = (w as u64).saturating_mul(h as u64);
    let pixel_scale = if max_pixels > 0 && pixels > max_pixels {
        (max_pixels as f64 / pixels as f64).sqrt() as f32
    } else {
        1.0f32
    };
    let scale = side_scale.min(pixel_scale);
    if scale >= 1.0f32 {
        return (w, h);
    }
    let tw = ((w as f32 * scale) as u32).max(1);
    let th = ((h as f32 * scale) as u32).max(1);
    (tw, th)
}

fn should_tile_vertically(w: u32, h: u32, max_side: u32) -> bool {
    w > 0 && h > max_side && (h as u64) >= (w as u64).saturating_mul(3)
}

fn plan_vertical_tiles(w: u32, h: u32, tile_height: u32, max_side: u32) -> Vec<(u32, u32)> {
    if !should_tile_vertically(w, h, max_side) {
        return Vec::new();
    }
    let step = tile_height.max(256);
    let mut slices = Vec::new();
    let mut top = 0u32;
    while top < h {
        let slice_h = step.min(h - top);
        slices.push((top, slice_h));
        top += slice_h;
    }
    slices
}

fn vertical_tile_scale(w: u32, h: u32, max_width: u32, max_total_pixels: u64) -> f32 {
    if w == 0 || h == 0 {
        return 1.0f32;
    }
    let width_scale = if max_width > 0 && w > max_width {
        max_width as f32 / w as f32
    } else {
        1.0f32
    };
    let raw_pixels = (w as u64).saturating_mul(h as u64);
    let pixel_scale = if max_total_pixels > 0 && raw_pixels > max_total_pixels {
        (max_total_pixels as f64 / raw_pixels as f64).sqrt() as f32
    } else {
        1.0f32
    };
    width_scale.min(pixel_scale).min(1.0f32)
}

fn validate_dims_for_format(w: u32, h: u32, allow_tall: bool) -> Result<(), String> {
    let max_h = if allow_tall {
        MAX_WEBTOON_HEIGHT
    } else {
        MAX_PIPELINE_DIM
    };
    if w == 0 || h == 0 || w > MAX_PIPELINE_DIM || h > max_h {
        return Err(format!("Image dimensions out of bounds: {}x{}", w, h));
    }
    Ok(())
}

fn jpeg_options() -> DecoderOptions {
    DecoderOptions::default()
        .jpeg_set_out_colorspace(ColorSpace::RGBA)
        .set_max_width(MAX_PIPELINE_DIM as usize)
        .set_max_height(MAX_WEBTOON_HEIGHT as usize)
}

fn probe_jxl_dims(input: &[u8]) -> Result<(u32, u32), String> {
    let mut uninit = JxlImage::builder()
        .alloc_tracker(AllocTracker::with_limit(MAX_JXL_PROBE_ALLOC_BYTES))
        .build_uninit();
    let mut offset = 0usize;
    let image = loop {
        let end = (offset + JXL_HEADER_CHUNK_BYTES).min(input.len());
        if offset < end {
            uninit
                .feed_bytes(&input[offset..end])
                .map_err(|e| format!("JXL header parse error: {}", e))?;
            offset = end;
        }
        match uninit.try_init() {
            Ok(InitializeResult::Initialized(img)) => break img,
            Ok(InitializeResult::NeedMoreData(next)) => {
                if offset >= input.len() {
                    return Err("Truncated JXL header".to_string());
                }
                uninit = next;
            }
            Err(e) => return Err(format!("JXL header init error: {}", e)),
        }
    };
    Ok((image.width(), image.height()))
}

fn probe_avif_dims(input: &[u8]) -> Result<(u32, u32), String> {
    let mut cursor = Cursor::new(input);
    let avif = avif_parse::read_avif(&mut cursor)
        .map_err(|e| format!("AVIF header parse error: {}", e))?;
    let meta = avif.primary_item_metadata().map_err(|e| format!("AVIF metadata error: {}", e))?;
    Ok((meta.max_frame_width.get(), meta.max_frame_height.get()))
}

/// Probe image header dimensions, format and EXIF orientation without decoding pixels.
pub fn probe_image(input: &[u8]) -> ImageProbeResponse {
    if input.is_empty() {
        return ImageProbeResponse::err("Empty image input".to_string());
    }
    if input.len() > MAX_ENCODED_IMAGE_BYTES {
        return ImageProbeResponse::err(format!(
            "Image input exceeds limit ({} > {})",
            input.len(),
            MAX_ENCODED_IMAGE_BYTES
        ));
    }
    let Some(format) = detect_format(input) else {
        return ImageProbeResponse::err("Unsupported image format".to_string());
    };
    match format {
        ImageFormatKind::Grgb => {
            let Some((w, h)) = parse_grgb_header(input) else {
                return ImageProbeResponse::err("Invalid GRGB header".to_string());
            };
            let expected = (w as usize)
                .checked_mul(h as usize)
                .and_then(|px| px.checked_mul(4))
                .and_then(|b| b.checked_add(16));
            if expected != Some(input.len()) {
                return ImageProbeResponse::err("GRGB length mismatch".to_string());
            }
            if let Err(e) = validate_dims_for_format(w, h, true) {
                return ImageProbeResponse::err(e);
            }
            ImageProbeResponse::ok(w, h, format, 1)
        }
        ImageFormatKind::Jpeg => {
            let mut dec = JpegDecoder::new_with_options(ZCursor::new(input), jpeg_options());
            if let Err(e) = dec.decode_headers() {
                return ImageProbeResponse::err(format!("JPEG header error: {}", e));
            }
            let Some(info) = dec.info() else {
                return ImageProbeResponse::err("JPEG missing image info".to_string());
            };
            let orient = parse_jpeg_exif_orientation(input);
            let (w, h) = orient_dims(info.width as u32, info.height as u32, orient);
            if let Err(e) = validate_dims_for_format(w, h, true) {
                return ImageProbeResponse::err(e);
            }
            ImageProbeResponse::ok(w, h, format, orient)
        }
        ImageFormatKind::Png => {
            let mut dec = PngDecoder::new(Cursor::new(input));
            dec.set_transformations(Transformations::EXPAND | Transformations::STRIP_16);
            match dec.read_info() {
                Ok(reader) => {
                    let info = reader.info();
                    if let Err(e) = validate_dims_for_format(info.width, info.height, true) {
                        return ImageProbeResponse::err(e);
                    }
                    ImageProbeResponse::ok(info.width, info.height, format, 1)
                }
                Err(e) => ImageProbeResponse::err(format!("PNG header error: {}", e)),
            }
        }
        ImageFormatKind::Webp => match WebPDecoder::new(Cursor::new(input)) {
            Ok(dec) => {
                let (w, h) = dec.dimensions();
                if let Err(e) = validate_dims_for_format(w, h, true) {
                    return ImageProbeResponse::err(e);
                }
                ImageProbeResponse::ok(w, h, format, 1)
            }
            Err(e) => ImageProbeResponse::err(format!("WebP header error: {}", e)),
        },
        ImageFormatKind::Jxl => match probe_jxl_dims(input) {
            Ok((w, h)) => {
                if let Err(e) = validate_dims_for_format(w, h, false) {
                    return ImageProbeResponse::err(e);
                }
                ImageProbeResponse::ok(w, h, format, 1)
            }
            Err(e) => ImageProbeResponse::err(e),
        },
        ImageFormatKind::Avif => match probe_avif_dims(input) {
            Ok((w, h)) => {
                if let Err(e) = validate_dims_for_format(w, h, false) {
                    return ImageProbeResponse::err(e);
                }
                ImageProbeResponse::ok(w, h, format, 1)
            }
            Err(e) => ImageProbeResponse::err(e),
        },
    }
}

fn check_rgba_budget(w: u32, h: u32, max_bytes: usize) -> Result<usize, String> {
    let bytes = (w as usize)
        .checked_mul(h as usize)
        .and_then(|px| px.checked_mul(4))
        .ok_or_else(|| format!("RGBA byte count overflow for {}x{}", w, h))?;
    if bytes > max_bytes {
        return Err(format!(
            "Decoded RGBA exceeds budget ({} > {} bytes for {}x{})",
            bytes, max_bytes, w, h
        ));
    }
    Ok(bytes)
}

fn rgb_to_rgba_row(rgb: &[u8], out_rgba: &mut [u8], width: usize) {
    for x in 0..width {
        let s = x * 3;
        let d = x * 4;
        out_rgba[d] = rgb[s];
        out_rgba[d + 1] = rgb[s + 1];
        out_rgba[d + 2] = rgb[s + 2];
        out_rgba[d + 3] = 255;
    }
}

fn gray_to_rgba_row(gray: &[u8], out_rgba: &mut [u8], width: usize) {
    for (x, &v) in gray.iter().enumerate().take(width) {
        let d = x * 4;
        out_rgba[d] = v;
        out_rgba[d + 1] = v;
        out_rgba[d + 2] = v;
        out_rgba[d + 3] = 255;
    }
}

fn gray_alpha_to_rgba_row(ga: &[u8], out_rgba: &mut [u8], width: usize) {
    for x in 0..width {
        let v = ga[x * 2];
        let a = ga[x * 2 + 1];
        let d = x * 4;
        out_rgba[d] = v;
        out_rgba[d + 1] = v;
        out_rgba[d + 2] = v;
        out_rgba[d + 3] = a;
    }
}

fn write_png_row_as_rgba(
    color_type: PngColorType,
    row_data: &[u8],
    dst_row: &mut [u8],
    width: usize,
) -> Result<(), String> {
    match color_type {
        PngColorType::Rgba => {
            if row_data.len() < width * 4 {
                return Err("Truncated RGBA PNG row".to_string());
            }
            dst_row[..width * 4].copy_from_slice(&row_data[..width * 4]);
        }
        PngColorType::Rgb => {
            if row_data.len() < width * 3 {
                return Err("Truncated RGB PNG row".to_string());
            }
            rgb_to_rgba_row(row_data, dst_row, width);
        }
        PngColorType::Grayscale => {
            if row_data.len() < width {
                return Err("Truncated Grayscale PNG row".to_string());
            }
            gray_to_rgba_row(row_data, dst_row, width);
        }
        PngColorType::GrayscaleAlpha => {
            if row_data.len() < width * 2 {
                return Err("Truncated GrayscaleAlpha PNG row".to_string());
            }
            gray_alpha_to_rgba_row(row_data, dst_row, width);
        }
        PngColorType::Indexed => {
            return Err("Unexpected unexpanded Indexed PNG row".to_string());
        }
    }
    Ok(())
}

fn decode_full_rgba(input: &[u8], format: ImageFormatKind, orientation: u8) -> Result<(Vec<u8>, u32, u32), String> {
    let (raw, w, h) = match format {
        ImageFormatKind::Grgb => {
            let (gw, gh) = parse_grgb_header(input).ok_or_else(|| "Invalid GRGB header".to_string())?;
            let expected = check_rgba_budget(gw, gh, MAX_DECODED_RGBA_BYTES)?;
            if input.len() != expected.saturating_add(16) {
                return Err("GRGB byte length mismatch".to_string());
            }
            (input[16..].to_vec(), gw, gh)
        }
        ImageFormatKind::Jpeg => {
            let mut dec = JpegDecoder::new_with_options(ZCursor::new(input), jpeg_options());
            dec.decode_headers().map_err(|e| format!("JPEG header error: {}", e))?;
            let info = dec.info().ok_or_else(|| "JPEG missing image info".to_string())?;
            let w = info.width as u32;
            let h = info.height as u32;
            let expected = check_rgba_budget(w, h, MAX_DECODED_RGBA_BYTES)?;
            let mut buf = vec![0u8; expected];
            dec.decode_into(&mut buf).map_err(|e| format!("JPEG decode error: {}", e))?;
            (buf, w, h)
        }
        ImageFormatKind::Png => {
            let mut dec = PngDecoder::new(Cursor::new(input));
            dec.set_transformations(Transformations::EXPAND | Transformations::STRIP_16);
            let mut reader = dec.read_info().map_err(|e| format!("PNG info error: {}", e))?;
            let w = reader.info().width;
            let h = reader.info().height;
            let color_type = reader.info().color_type;
            let expected = check_rgba_budget(w, h, MAX_DECODED_RGBA_BYTES)?;
            let row_bytes = (w as usize) * 4;
            let mut out = vec![0u8; expected];
            let mut row_idx = 0usize;
            while let Some(row) = reader.next_row().map_err(|e| format!("PNG row decode error: {}", e))? {
                if row_idx >= h as usize {
                    break;
                }
                let dst_off = row_idx * row_bytes;
                write_png_row_as_rgba(color_type, row.data(), &mut out[dst_off..dst_off + row_bytes], w as usize)?;
                row_idx += 1;
            }
            if row_idx != h as usize {
                return Err(format!("Truncated PNG rows: {} < {}", row_idx, h));
            }
            (out, w, h)
        }
        ImageFormatKind::Webp => {
            let mut dec = WebPDecoder::new(Cursor::new(input)).map_err(|e| format!("WebP open error: {}", e))?;
            let (w, h) = dec.dimensions();
            let has_alpha = dec.has_alpha();
            let expected_rgba = check_rgba_budget(w, h, MAX_DECODED_RGBA_BYTES)?;
            if has_alpha {
                let mut out = vec![0u8; expected_rgba];
                dec.read_image(&mut out).map_err(|e| format!("WebP decode error: {}", e))?;
                (out, w, h)
            } else {
                let rgb_len = (w as usize)
                    .checked_mul(h as usize)
                    .and_then(|px| px.checked_mul(3))
                    .ok_or_else(|| "WebP RGB size overflow".to_string())?;
                let mut rgb = vec![0u8; rgb_len];
                dec.read_image(&mut rgb).map_err(|e| format!("WebP decode error: {}", e))?;
                let mut out = vec![0u8; expected_rgba];
                let row_rgb = (w as usize) * 3;
                let row_rgba = (w as usize) * 4;
                for y in 0..h as usize {
                    rgb_to_rgba_row(
                        &rgb[y * row_rgb..(y + 1) * row_rgb],
                        &mut out[y * row_rgba..(y + 1) * row_rgba],
                        w as usize,
                    );
                }
                (out, w, h)
            }
        }
        ImageFormatKind::Jxl => {
            let (resp, maybe_rgba) = decode_jxl_rgba(input);
            if !resp.ok {
                return Err(resp.error.unwrap_or_else(|| "JXL decode failed".to_string()));
            }
            let rgba = maybe_rgba.ok_or_else(|| "JXL missing output pixels".to_string())?;
            (rgba, resp.width.unwrap_or(0), resp.height.unwrap_or(0))
        }
        ImageFormatKind::Avif => {
            let (resp, maybe_rgba) = decode_avif_rgba(input);
            if !resp.ok {
                return Err(resp.error.unwrap_or_else(|| "AVIF decode failed".to_string()));
            }
            let rgba = maybe_rgba.ok_or_else(|| "AVIF missing output pixels".to_string())?;
            (rgba, resp.width.unwrap_or(0), resp.height.unwrap_or(0))
        }
    };
    if format == ImageFormatKind::Jpeg && orientation > 1 {
        Ok(apply_exif_orientation_rgba(raw, w, h, orientation))
    } else {
        Ok((raw, w, h))
    }
}

fn resize_rgba_simd(
    src: &[u8],
    sw: u32,
    sh: u32,
    crop: Option<(f64, f64, f64, f64)>,
    dw: u32,
    dh: u32,
) -> Result<Vec<u8>, String> {
    if crop.is_none() && sw == dw && sh == dh {
        return Ok(src.to_vec());
    }
    let dst_len = check_rgba_budget(dw, dh, MAX_DECODED_RGBA_BYTES)?;
    let src_img = FirImageRef::new(sw, sh, src, PixelType::U8x4)
        .map_err(|e| format!("fast_image_resize src error: {}", e))?;
    let mut dst_img = FirImage::from_vec_u8(dw, dh, vec![0u8; dst_len], PixelType::U8x4)
        .map_err(|e| format!("fast_image_resize dst error: {}", e))?;
    let mut options = ResizeOptions::new()
        .resize_alg(ResizeAlg::Convolution(FilterType::Bilinear))
        .use_alpha(true);
    if let Some((left, top, cw, ch)) = crop {
        options = options.crop(left, top, cw, ch);
    }
    let mut resizer = Resizer::new();
    resizer
        .resize(&src_img, &mut dst_img, &options)
        .map_err(|e| format!("fast_image_resize error: {}", e))?;
    Ok(dst_img.into_vec())
}

fn append_tile_resized(
    strip: &[u8],
    strip_w: u32,
    strip_h: u32,
    dst_w: u32,
    dst_h: u32,
    out_buf: &mut Vec<u8>,
    tiles: &mut Vec<TileMeta>,
) -> Result<(), String> {
    let tile_bytes = check_rgba_budget(dst_w, dst_h, MAX_DECODED_RGBA_BYTES)?;
    let next_total = out_buf.len().checked_add(tile_bytes).ok_or_else(|| "Tile buffer overflow".to_string())?;
    if next_total > MAX_DECODED_RGBA_BYTES {
        return Err("Packed tile output exceeds 256 MiB budget".to_string());
    }
    let byte_offset = out_buf.len() as u64;
    if strip_w == dst_w && strip_h == dst_h {
        out_buf.extend_from_slice(&strip[..tile_bytes]);
    } else {
        let resized = resize_rgba_simd(strip, strip_w, strip_h, None, dst_w, dst_h)?;
        out_buf.extend_from_slice(&resized);
    }
    tiles.push(TileMeta {
        width: dst_w,
        height: dst_h,
        byte_offset,
        byte_len: tile_bytes as u64,
    });
    Ok(())
}

fn decode_jpeg_tiles_streaming(
    input: &[u8],
    slices: &[(u32, u32)],
    scale: f32,
) -> Result<(Vec<TileMeta>, Vec<u8>), String> {
    let mut dec = JpegDecoder::new_with_options(ZCursor::new(input), jpeg_options());
    dec.decode_headers().map_err(|e| format!("JPEG header error: {}", e))?;
    let info = dec.info().ok_or_else(|| "JPEG missing info".to_string())?;
    let orig_w = info.width as u32;
    let dst_w = ((orig_w as f32 * scale) as u32).max(1);
    let max_slice_h = slices.iter().map(|s| s.1).max().unwrap_or(1);
    let strip_cap = check_rgba_budget(orig_w, max_slice_h, MAX_DECODED_RGBA_BYTES)?;
    let mut strip_buf = vec![0u8; strip_cap];
    let mut out_buf = Vec::new();
    let mut tiles = Vec::with_capacity(slices.len());

    let mut session = dec.scanline_output();
    match session.start().map_err(|e| format!("JPEG scanline start error: {}", e))? {
        ScanlineStatus::Ready => {}
        ScanlineStatus::NeedMoreInput => return Err("Truncated JPEG stream".to_string()),
        ScanlineStatus::Complete => return Err("Empty JPEG stream".to_string()),
        _ => return Err("Unsupported JPEG scanline status".to_string()),
    }
    let row_bytes = session
        .output_row_bytes()
        .ok_or_else(|| "JPEG scanline row size overflow".to_string())?;
    let expected_row_bytes = (orig_w as usize).checked_mul(4).ok_or_else(|| "Row bytes overflow".to_string())?;
    if row_bytes != expected_row_bytes {
        return Err(format!("Unexpected JPEG RGBA row bytes: {} != {}", row_bytes, expected_row_bytes));
    }

    for &(_top, slice_h) in slices {
        let target_rows = slice_h as usize;
        let mut filled = 0usize;
        while filled < target_rows {
            let dst_slice = &mut strip_buf[filled * row_bytes..target_rows * row_bytes];
            match session
                .read_scanlines(dst_slice, row_bytes)
                .map_err(|e| format!("JPEG scanline read error: {}", e))?
            {
                ScanlineReadStatus::RowsProcessed { rows } => {
                    if rows == 0 {
                        return Err("JPEG scanline decoder stalled".to_string());
                    }
                    filled += rows;
                }
                ScanlineReadStatus::NeedMoreInput => return Err("Truncated JPEG scanlines".to_string()),
                ScanlineReadStatus::Complete => return Err("JPEG ended before expected height".to_string()),
                _ => return Err("Unsupported JPEG scanline read status".to_string()),
            }
        }
        let dst_h = ((slice_h as f32 * scale) as u32).max(1);
        append_tile_resized(
            &strip_buf[..target_rows * row_bytes],
            orig_w,
            slice_h,
            dst_w,
            dst_h,
            &mut out_buf,
            &mut tiles,
        )?;
    }
    Ok((tiles, out_buf))
}

fn decode_png_tiles_streaming(
    input: &[u8],
    slices: &[(u32, u32)],
    scale: f32,
) -> Result<(Vec<TileMeta>, Vec<u8>), String> {
    let mut dec = PngDecoder::new(Cursor::new(input));
    dec.set_transformations(Transformations::EXPAND | Transformations::STRIP_16);
    let mut reader = dec.read_info().map_err(|e| format!("PNG info error: {}", e))?;
    let orig_w = reader.info().width;
    let color_type = reader.info().color_type;
    let dst_w = ((orig_w as f32 * scale) as u32).max(1);
    let max_slice_h = slices.iter().map(|s| s.1).max().unwrap_or(1);
    let row_bytes = (orig_w as usize).checked_mul(4).ok_or_else(|| "PNG row bytes overflow".to_string())?;
    let strip_cap = check_rgba_budget(orig_w, max_slice_h, MAX_DECODED_RGBA_BYTES)?;
    let mut strip_buf = vec![0u8; strip_cap];
    let mut out_buf = Vec::new();
    let mut tiles = Vec::with_capacity(slices.len());

    for &(_top, slice_h) in slices {
        let target_rows = slice_h as usize;
        for row_idx in 0..target_rows {
            let row = reader
                .next_row()
                .map_err(|e| format!("PNG row decode error: {}", e))?
                .ok_or_else(|| "PNG ended before expected height".to_string())?;
            let off = row_idx * row_bytes;
            write_png_row_as_rgba(color_type, row.data(), &mut strip_buf[off..off + row_bytes], orig_w as usize)?;
        }
        let dst_h = ((slice_h as f32 * scale) as u32).max(1);
        append_tile_resized(
            &strip_buf[..target_rows * row_bytes],
            orig_w,
            slice_h,
            dst_w,
            dst_h,
            &mut out_buf,
            &mut tiles,
        )?;
    }
    Ok((tiles, out_buf))
}

fn can_stream_jpeg(input: &[u8], orientation: u8) -> bool {
    if orientation != 1 || input.len() < 4 || input[0] != 0xFF || input[1] != 0xD8 {
        return false;
    }
    let mut pos = 2usize;
    while pos + 2 <= input.len() {
        if input[pos] != 0xFF {
            return false;
        }
        while pos < input.len() && input[pos] == 0xFF {
            pos += 1;
        }
        if pos >= input.len() {
            return false;
        }
        let marker = input[pos];
        pos += 1;
        if marker == 0xDA || marker == 0xD9 {
            return false;
        }
        if marker == 0x01 || (0xD0..=0xD7).contains(&marker) {
            continue;
        }
        if marker == 0xC0 || marker == 0xC1 {
            return true;
        }
        if (0xC2..=0xCF).contains(&marker) && marker != 0xC4 && marker != 0xC8 && marker != 0xCC {
            return false;
        }
        if pos + 2 > input.len() {
            return false;
        }
        let seg_len = u16::from_be_bytes([input[pos], input[pos + 1]]) as usize;
        if seg_len < 2 || pos.saturating_add(seg_len) > input.len() {
            return false;
        }
        pos += seg_len;
    }
    false
}

fn can_stream_png(input: &[u8]) -> bool {
    let mut dec = PngDecoder::new(Cursor::new(input));
    dec.set_transformations(Transformations::EXPAND | Transformations::STRIP_16);
    match dec.read_info() {
        Ok(r) => !r.info().interlaced,
        Err(_) => false,
    }
}

/// Decode and optionally slice a tall webtoon into tightly packed RGBA8888 tiles.
/// Sequential baseline JPEGs and non-interlaced PNGs stream strip-by-strip reusing one strip buffer.
pub fn decode_tiles_streaming(input: &[u8], spec: &TileDecodeSpec) -> (TileDecodeResponse, Option<Vec<u8>>) {
    let started = Instant::now();
    let probe = probe_image(input);
    if !probe.ok {
        return (
            TileDecodeResponse::err(probe.error.unwrap_or_else(|| "Probe failed".to_string())),
            None,
        );
    }
    let Some(format) = probe.format else {
        return (TileDecodeResponse::err("Missing probed format".to_string()), None);
    };
    let orig_w = probe.width.unwrap_or(0);
    let orig_h = probe.height.unwrap_or(0);
    let orientation = probe.orientation.unwrap_or(1);
    let is_cover = spec.max_side <= 512;

    let slices = if spec.allow_vertical_tiling && !is_cover {
        plan_vertical_tiles(orig_w, orig_h, spec.tile_height, spec.decode_max_side)
    } else {
        Vec::new()
    };

    if slices.is_empty() {
        let (target_w, target_h) = decode_target_size(orig_w, orig_h, spec.max_side, spec.max_pixels);
        let capped = target_w != orig_w || target_h != orig_h;
        let needs_recheck = !spec.allow_vertical_tiling
            && !is_cover
            && should_tile_vertically(orig_w, orig_h, spec.decode_max_side);

        let (rgba, fw, fh) = match decode_full_rgba(input, format, orientation) {
            Ok(v) => v,
            Err(e) => return (TileDecodeResponse::err(e), None),
        };
        let out_bytes = if fw == target_w && fh == target_h {
            rgba
        } else {
            match resize_rgba_simd(&rgba, fw, fh, None, target_w, target_h) {
                Ok(v) => v,
                Err(e) => return (TileDecodeResponse::err(e), None),
            }
        };
        let tile_len = out_bytes.len() as u64;
        return (
            TileDecodeResponse {
                ok: true,
                orig_width: Some(orig_w),
                orig_height: Some(orig_h),
                capped_by_budget: capped,
                needs_vertical_tile_recheck: needs_recheck,
                tiles: Some(vec![TileMeta {
                    width: target_w,
                    height: target_h,
                    byte_offset: 0,
                    byte_len: tile_len,
                }]),
                elapsed_ms: Some(started.elapsed().as_millis() as u64),
                error: None,
            },
            Some(out_bytes),
        );
    }

    let tile_max_w = spec.max_side.min(spec.tile_max_width);
    let scale = vertical_tile_scale(orig_w, orig_h, tile_max_w, spec.tile_max_total_pixels);
    let dst_w = ((orig_w as f32 * scale) as u32).max(1);

    let tiled_result = if format == ImageFormatKind::Jpeg && can_stream_jpeg(input, orientation) {
        decode_jpeg_tiles_streaming(input, &slices, scale)
    } else if format == ImageFormatKind::Png && can_stream_png(input) {
        decode_png_tiles_streaming(input, &slices, scale)
    } else {
        decode_full_rgba(input, format, orientation).and_then(|(rgba, fw, fh)| {
            let mut out_buf = Vec::new();
            let mut tiles = Vec::with_capacity(slices.len());
            for &(top, slice_h) in &slices {
                let dst_h = ((slice_h as f32 * scale) as u32).max(1);
                let tile_bytes = check_rgba_budget(dst_w, dst_h, MAX_DECODED_RGBA_BYTES)?;
                let next_total = out_buf
                    .len()
                    .checked_add(tile_bytes)
                    .ok_or_else(|| "Tile buffer overflow".to_string())?;
                if next_total > MAX_DECODED_RGBA_BYTES {
                    return Err("Packed tile output exceeds 256 MiB budget".to_string());
                }
                let resized = resize_rgba_simd(
                    &rgba,
                    fw,
                    fh,
                    Some((0.0, top as f64, fw as f64, slice_h as f64)),
                    dst_w,
                    dst_h,
                )?;
                let byte_offset = out_buf.len() as u64;
                out_buf.extend_from_slice(&resized);
                tiles.push(TileMeta {
                    width: dst_w,
                    height: dst_h,
                    byte_offset,
                    byte_len: tile_bytes as u64,
                });
            }
            Ok((tiles, out_buf))
        })
    };

    match tiled_result {
        Ok((tiles, out_buf)) => (
            TileDecodeResponse {
                ok: true,
                orig_width: Some(orig_w),
                orig_height: Some(orig_h),
                capped_by_budget: false,
                needs_vertical_tile_recheck: false,
                tiles: Some(tiles),
                elapsed_ms: Some(started.elapsed().as_millis() as u64),
                error: None,
            },
            Some(out_buf),
        ),
        Err(e) => (TileDecodeResponse::err(e), None),
    }
}

/// Single-pass cover thumbnail compaction: returns `passthrough = true` when small & properly oriented,
/// otherwise decodes once, downscales via SIMD and encodes RGB JPEG composited over white.
pub fn compact_cover(
    input: &[u8],
    max_side: u32,
    quality: u8,
    pass_through_max_bytes: usize,
) -> (CoverCompactResponse, Option<Vec<u8>>) {
    let started = Instant::now();
    let probe = probe_image(input);
    if !probe.ok {
        return (
            CoverCompactResponse::err(probe.error.unwrap_or_else(|| "Probe failed".to_string())),
            None,
        );
    }
    let Some(format) = probe.format else {
        return (CoverCompactResponse::err("Missing probed format".to_string()), None);
    };
    let orig_w = probe.width.unwrap_or(0);
    let orig_h = probe.height.unwrap_or(0);
    let orientation = probe.orientation.unwrap_or(1);
    let (target_w, target_h) = decode_target_size(orig_w, orig_h, max_side.max(1), 24_000_000);
    let is_passthrough_fmt = matches!(
        format,
        ImageFormatKind::Jpeg | ImageFormatKind::Png | ImageFormatKind::Webp
    );
    if is_passthrough_fmt
        && orientation == 1
        && input.len() <= pass_through_max_bytes
        && target_w == orig_w
        && target_h == orig_h
    {
        return (
            CoverCompactResponse::passthrough(orig_w, orig_h, started.elapsed().as_millis() as u64),
            None,
        );
    }

    let (rgba, fw, fh) = match decode_full_rgba(input, format, orientation) {
        Ok(v) => v,
        Err(e) => return (CoverCompactResponse::err(e), None),
    };
    let resized = if fw == target_w && fh == target_h {
        rgba
    } else {
        match resize_rgba_simd(&rgba, fw, fh, None, target_w, target_h) {
            Ok(v) => v,
            Err(e) => return (CoverCompactResponse::err(e), None),
        }
    };
    let px_count = (target_w as usize).saturating_mul(target_h as usize);
    let mut rgb = Vec::with_capacity(px_count.saturating_mul(3));
    for chunk in resized.as_chunks::<4>().0 {
        let a = chunk[3] as u32;
        if a == 255 {
            rgb.push(chunk[0]);
            rgb.push(chunk[1]);
            rgb.push(chunk[2]);
        } else {
            // CONSTRAINT: Composite transparent cover pixels over white to match Skia JPEG output.
            let inv = 255 - a;
            rgb.push(((chunk[0] as u32 * a + 255 * inv + 127) / 255) as u8);
            rgb.push(((chunk[1] as u32 * a + 255 * inv + 127) / 255) as u8);
            rgb.push(((chunk[2] as u32 * a + 255 * inv + 127) / 255) as u8);
        }
    }

    let mut encoded = Vec::new();
    let mut enc = JpegEncoder::new_with_quality(&mut encoded, quality.clamp(1, 100));
    if let Err(e) = enc.encode(&rgb, target_w, target_h, ExtendedColorType::Rgb8) {
        return (
            CoverCompactResponse::err(format!("JPEG encode error: {}", e)),
            None,
        );
    }
    (
        CoverCompactResponse::encoded(target_w, target_h, started.elapsed().as_millis() as u64),
        Some(encoded),
    )
}

/// Single-step native image decode + block rearrangement/rotation directly into RGBA8888 bytes.
pub fn descramble_encoded_to_rgba(
    input: &[u8],
    ops_json: &str,
) -> (ImageDecodeResponse, Option<Vec<u8>>) {
    let started = Instant::now();
    let probe = probe_image(input);
    if !probe.ok {
        return (
            ImageDecodeResponse::err(probe.error.unwrap_or_else(|| "Probe failed".to_string())),
            None,
        );
    }
    let Some(format) = probe.format else {
        return (ImageDecodeResponse::err("Missing probed format".to_string()), None);
    };
    let orientation = probe.orientation.unwrap_or(1);
    let spec: RearrangeSpec = match serde_json::from_str(ops_json) {
        Ok(s) => s,
        Err(e) => return (ImageDecodeResponse::err(format!("Invalid ops JSON: {}", e)), None),
    };
    if spec.ops.len() > MAX_BLOCK_OPS {
        return (
            ImageDecodeResponse::err(format!(
                "Too many block ops ({} > {})",
                spec.ops.len(),
                MAX_BLOCK_OPS
            )),
            None,
        );
    }

    let (src, src_w, src_h) = match decode_full_rgba(input, format, orientation) {
        Ok(v) => v,
        Err(e) => return (ImageDecodeResponse::err(e), None),
    };
    let dst_w = spec.out_width.unwrap_or(src_w);
    let dst_h = spec.out_height.unwrap_or(src_h);
    if dst_w == 0 || dst_h == 0 || dst_w > MAX_PIPELINE_DIM || dst_h > MAX_PIPELINE_DIM {
        return (
            ImageDecodeResponse::err(format!("Invalid output dimensions: {}x{}", dst_w, dst_h)),
            None,
        );
    }
    let dst_bytes = match check_rgba_budget(dst_w, dst_h, MAX_DECODED_RGBA_BYTES) {
        Ok(n) => n,
        Err(e) => return (ImageDecodeResponse::err(e), None),
    };

    let mut dst = vec![0u8; dst_bytes];
    let src_stride = (src_w as usize) * 4;
    let dst_stride = (dst_w as usize) * 4;

    for (idx, op) in spec.ops.iter().enumerate() {
        if op.rot > 3 {
            return (
                ImageDecodeResponse::err(format!("Block op #{} has invalid rot {}", idx, op.rot)),
                None,
            );
        }
        if op.sw == 0 || op.sh == 0 {
            continue;
        }
        let (dw, dh) = if op.rot % 2 == 1 {
            (op.sh, op.sw)
        } else {
            (op.sw, op.sh)
        };
        if op.sx.checked_add(op.sw).is_none_or(|v| v > src_w)
            || op.sy.checked_add(op.sh).is_none_or(|v| v > src_h)
            || op.dx.checked_add(dw).is_none_or(|v| v > dst_w)
            || op.dy.checked_add(dh).is_none_or(|v| v > dst_h)
        {
            return (
                ImageDecodeResponse::err(format!("Block op #{} out of bounds", idx)),
                None,
            );
        }
        if op.rot == 0 {
            if op.sx == 0 && op.dx == 0 && op.sw == src_w && src_w == dst_w {
                let total_bytes = (op.sh as usize) * src_stride;
                let s_off = (op.sy as usize) * src_stride;
                let d_off = (op.dy as usize) * dst_stride;
                dst[d_off..d_off + total_bytes].copy_from_slice(&src[s_off..s_off + total_bytes]);
            } else {
                let row_bytes = (op.sw as usize) * 4;
                let sx_bytes = (op.sx as usize) * 4;
                let dx_bytes = (op.dx as usize) * 4;
                for row in 0..(op.sh as usize) {
                    let s_off = (op.sy as usize + row) * src_stride + sx_bytes;
                    let d_off = (op.dy as usize + row) * dst_stride + dx_bytes;
                    dst[d_off..d_off + row_bytes].copy_from_slice(&src[s_off..s_off + row_bytes]);
                }
            }
        } else {
            let sw = op.sw as usize;
            let sh = op.sh as usize;
            let sx = op.sx as usize;
            let sy = op.sy as usize;
            let dx = op.dx as usize;
            let dy = op.dy as usize;
            for v in 0..sh {
                let s_row = (sy + v) * src_stride;
                for u in 0..sw {
                    let s_off = s_row + (sx + u) * 4;
                    let (tx, ty) = match op.rot {
                        1 => (dx + (sh - 1 - v), dy + u),
                        2 => (dx + (sw - 1 - u), dy + (sh - 1 - v)),
                        _ => (dx + v, dy + (sw - 1 - u)),
                    };
                    let d_off = ty * dst_stride + tx * 4;
                    dst[d_off..d_off + 4].copy_from_slice(&src[s_off..s_off + 4]);
                }
            }
        }
    }

    (
        ImageDecodeResponse::ok(dst_w, dst_h, started.elapsed().as_millis() as u64),
        Some(dst),
    )
}

#[cfg(test)]
mod tests {
    use super::*;
    use png::Encoder as PngEncoder;

    fn make_png(w: u32, h: u32, rgba: &[u8]) -> Vec<u8> {
        let mut buf = Vec::new();
        {
            let mut enc = PngEncoder::new(&mut buf, w, h);
            enc.set_color(PngColorType::Rgba);
            enc.set_depth(png::BitDepth::Eight);
            let mut writer = enc.write_header().unwrap();
            writer.write_image_data(rgba).unwrap();
        }
        buf
    }

    fn make_jpeg(w: u32, h: u32, rgb: &[u8], quality: u8) -> Vec<u8> {
        let mut buf = Vec::new();
        let mut enc = JpegEncoder::new_with_quality(&mut buf, quality);
        enc.encode(rgb, w, h, ExtendedColorType::Rgb8).unwrap();
        buf
    }

    #[test]
    fn probe_and_exif_orientation_handle_valid_and_rotated_jpegs() {
        let rgb = vec![120u8; 4 * 2 * 3];
        let jpg = make_jpeg(4, 2, &rgb, 90);
        let p = probe_image(&jpg);
        assert!(p.ok);
        assert_eq!(p.format, Some(ImageFormatKind::Jpeg));
        assert_eq!(p.width, Some(4));
        assert_eq!(p.height, Some(2));
        assert_eq!(p.orientation, Some(1));

        // Inject minimal APP1 Exif IFD0 with Orientation = 6 (90° CW -> swaps 4x2 to 2x4)
        let app1_payload: [u8; 28] = [
            0xFF, 0xE1, 0x00, 0x1A,
            b'E', b'x', b'i', b'f', 0, 0,
            b'I', b'I', 0x2A, 0x00, 0x08, 0x00, 0x00, 0x00,
            0x01, 0x00,
            0x12, 0x01, 0x03, 0x00, 0x01, 0x00, 0x00, 0x00,
        ];
        let mut exif_jpg = Vec::new();
        exif_jpg.extend_from_slice(&jpg[..2]);
        exif_jpg.extend_from_slice(&app1_payload);
        // Set length to 0x20 (32 bytes incl 2 length bytes -> 30 payload bytes: 6 Exif + 8 TIFF + 2 count + 12 entry + 4 next)
        exif_jpg[4] = 0x00;
        exif_jpg[5] = 0x20;
        exif_jpg.extend_from_slice(&[6, 0, 0, 0, 0, 0, 0, 0]);
        exif_jpg.extend_from_slice(&jpg[2..]);
        assert_eq!(parse_jpeg_exif_orientation(&exif_jpg), 6);
        let p_rot = probe_image(&exif_jpg);
        assert!(p_rot.ok);
        assert_eq!((p_rot.width, p_rot.height), (Some(2), Some(4)));

        let mut bad_orient_jpg = exif_jpg.clone();
        bad_orient_jpg[30] = 99;
        assert_eq!(parse_jpeg_exif_orientation(&bad_orient_jpg), 1);
    }

    #[test]
    fn streaming_png_and_jpeg_tiles_match_expected_slices_and_pixels() {
        // 160x6400 tall webtoon (h > 6144 and h >= 3*w -> 4 slices of 2048/2048/2048/256)
        let w = 160u32;
        let h = 6400u32;
        let mut rgba = Vec::with_capacity((w * h * 4) as usize);
        let mut rgb = Vec::with_capacity((w * h * 3) as usize);
        for y in 0..h {
            let color = match y / 2048 {
                0 => [240u8, 20, 20, 255],
                1 => [20, 220, 20, 255],
                2 => [20, 40, 240, 255],
                _ => [240, 220, 20, 255],
            };
            for _x in 0..w {
                rgba.extend_from_slice(&color);
                rgb.extend_from_slice(&color[..3]);
            }
        }
        let spec = TileDecodeSpec {
            max_side: 2560,
            max_pixels: 6_400_000,
            allow_vertical_tiling: true,
            tile_height: 2048,
            tile_max_width: 2048,
            tile_max_total_pixels: 24_000_000,
            decode_max_side: 6144,
        };

        let png_bytes = make_png(w, h, &rgba);
        let (pr, pbuf) = decode_tiles_streaming(&png_bytes, &spec);
        assert!(pr.ok, "{:?}", pr.error);
        let ptiles = pr.tiles.unwrap();
        assert_eq!(ptiles.len(), 4);
        let pdata = pbuf.unwrap();
        assert_eq!(ptiles[3].height, 256);
        assert_eq!(&pdata[0..4], &[240, 20, 20, 255]);
        assert_eq!(&pdata[ptiles[1].byte_offset as usize..ptiles[1].byte_offset as usize + 4], &[20, 220, 20, 255]);
        assert_eq!(&pdata[ptiles[3].byte_offset as usize..ptiles[3].byte_offset as usize + 4], &[240, 220, 20, 255]);

        let jpg_bytes = make_jpeg(w, h, &rgb, 95);
        let (jr, jbuf) = decode_tiles_streaming(&jpg_bytes, &spec);
        assert!(jr.ok, "{:?}", jr.error);
        let jtiles = jr.tiles.unwrap();
        assert_eq!(jtiles.len(), 4);
        let jdata = jbuf.unwrap();
        // Verify dominant color of slice 0 (red) and slice 2 (blue)
        assert!(jdata[0] > 200 && jdata[1] < 50);
        let s2 = jtiles[2].byte_offset as usize;
        assert!(jdata[s2 + 2] > 200 && jdata[s2] < 50);
    }

    #[test]
    fn compact_cover_passthrough_and_downscale_composite_white() {
        let small_png = make_png(120, 160, &vec![255u8; 120 * 160 * 4]);
        let (pass_resp, pass_buf) = compact_cover(&small_png, 512, 85, 96 * 1024);
        assert!(pass_resp.ok && pass_resp.passthrough);
        assert!(pass_buf.is_none());

        // 800x1000 fully transparent PNG -> composited onto white, downscaled to 409x512 JPEG
        let big_png = make_png(800, 1000, &vec![0u8; 800 * 1000 * 4]);
        let (enc_resp, enc_buf) = compact_cover(&big_png, 512, 85, 96 * 1024);
        assert!(enc_resp.ok && !enc_resp.passthrough, "{:?}", enc_resp.error);
        assert!(enc_resp.width.unwrap().max(enc_resp.height.unwrap()) <= 512);
        let jpeg = enc_buf.unwrap();
        assert!(jpeg.starts_with(&[0xFF, 0xD8, 0xFF]));
        let (decoded, dw, dh) = decode_full_rgba(&jpeg, ImageFormatKind::Jpeg, 1).unwrap();
        assert_eq!((dw, dh), (enc_resp.width.unwrap(), enc_resp.height.unwrap()));
        assert!(decoded[0] > 245 && decoded[1] > 245 && decoded[2] > 245);
    }

    #[test]
    fn descramble_single_step_swaps_strips_and_rotates() {
        let mut rgba = Vec::with_capacity(2 * 4 * 4);
        for y in 0..4u8 {
            for x in 0..2u8 {
                rgba.extend_from_slice(&[x * 100, y * 60, 10, 255]);
            }
        }
        let png = make_png(2, 4, &rgba);
        let spec = r#"{"out_width":4,"out_height":2,"ops":[{"sx":0,"sy":0,"sw":2,"sh":4,"dx":0,"dy":0,"rot":1}]}"#;
        let (resp, out) = descramble_encoded_to_rgba(&png, spec);
        assert!(resp.ok, "{:?}", resp.error);
        assert_eq!((resp.width, resp.height), (Some(4), Some(2)));
        let pixels = out.unwrap();
        // Top-left (0,0) comes from (x=0, y=3) -> [0, 180, 10, 255]
        assert_eq!(&pixels[0..4], &[0, 180, 10, 255]);
        // Bottom-right (3,1) comes from (x=1, y=0) -> [100, 0, 10, 255]
        let br = (4 + 3) * 4;
        assert_eq!(&pixels[br..br + 4], &[100, 0, 10, 255]);

        // Invalid rotation rejected
        let (bad, bad_out) = descramble_encoded_to_rgba(&png, r#"{"ops":[{"sx":0,"sy":0,"sw":1,"sh":1,"dx":0,"dy":0,"rot":9}]}"#);
        assert!(!bad.ok);
        assert!(bad_out.is_none());
    }
}
