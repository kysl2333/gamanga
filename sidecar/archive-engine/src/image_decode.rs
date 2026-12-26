use jxl_oxide::{
    AllocTracker, EnumColourEncoding, ExtraChannelType, InitializeResult, JxlImage, PixelFormat,
    RenderingIntent,
};
use serde::Serialize;
use std::time::Instant;

pub const MAX_ENCODED_IMAGE_BYTES: usize = 128 * 1024 * 1024;
pub const MAX_DECODED_IMAGE_DIM: u32 = 16384;
pub const MAX_DECODED_RGBA_BYTES: usize = 256 * 1024 * 1024;
const MAX_JXL_ALLOC_BYTES: usize = 512 * 1024 * 1024;
const JXL_HEADER_CHUNK_BYTES: usize = 4096;
const JXL_STREAM_BATCH_PIXELS: usize = 16_384;

#[derive(Debug, Serialize)]
pub struct ImageDecodeResponse {
    pub ok: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub width: Option<u32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub height: Option<u32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub elapsed_ms: Option<u64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}

impl ImageDecodeResponse {
    pub fn ok(width: u32, height: u32, elapsed_ms: u64) -> Self {
        Self {
            ok: true,
            width: Some(width),
            height: Some(height),
            elapsed_ms: Some(elapsed_ms),
            error: None,
        }
    }

    pub fn err(msg: String) -> Self {
        Self {
            ok: false,
            width: None,
            height: None,
            elapsed_ms: None,
            error: Some(msg),
        }
    }
}

#[inline]
fn f32_to_u8(v: f32) -> u8 {
    if !v.is_finite() {
        return 0;
    }
    (v.clamp(0.0, 1.0) * 255.0 + 0.5) as u8
}

/// Dispatch native image decoding (JPEG XL / AVIF) to tightly packed RGBA8888 bytes.
pub fn decode_image_rgba(input: &[u8]) -> (ImageDecodeResponse, Option<Vec<u8>>) {
    if crate::avif_decode::is_avif_bytes(input) {
        return crate::avif_decode::decode_avif_rgba(input);
    }
    decode_jxl_rgba(input)
}

/// Decode a JPEG XL (`.jxl`) codestream or ISOBMFF container into tightly packed RGBA8888 bytes.
pub fn decode_jxl_rgba(input: &[u8]) -> (ImageDecodeResponse, Option<Vec<u8>>) {
    decode_jxl_rgba_with_budget(input, MAX_JXL_ALLOC_BYTES, MAX_DECODED_RGBA_BYTES)
}

fn decode_jxl_rgba_with_budget(
    input: &[u8],
    max_alloc_bytes: usize,
    max_rgba_bytes: usize,
) -> (ImageDecodeResponse, Option<Vec<u8>>) {
    if input.is_empty() {
        return (ImageDecodeResponse::err("Empty JXL input".to_string()), None);
    }
    if input.len() > MAX_ENCODED_IMAGE_BYTES {
        return (
            ImageDecodeResponse::err(format!(
                "JXL input exceeds safety limit ({} > {} bytes)",
                input.len(),
                MAX_ENCODED_IMAGE_BYTES
            )),
            None,
        );
    }

    let started = Instant::now();
    // CONSTRAINT: Parse header incrementally before feeding full frame payload so oversized
    // dimensions or channel budgets are rejected prior to plane allocation.
    let mut uninit = JxlImage::builder()
        .alloc_tracker(AllocTracker::with_limit(max_alloc_bytes))
        .build_uninit();
    let mut offset = 0usize;
    let mut image = loop {
        let end = (offset + JXL_HEADER_CHUNK_BYTES).min(input.len());
        if offset < end {
            if let Err(e) = uninit.feed_bytes(&input[offset..end]) {
                return (
                    ImageDecodeResponse::err(format!("Failed to parse JXL image: {}", e)),
                    None,
                );
            }
            offset = end;
        }
        match uninit.try_init() {
            Ok(InitializeResult::Initialized(img)) => break img,
            Ok(InitializeResult::NeedMoreData(next)) => {
                if offset >= input.len() {
                    return (
                        ImageDecodeResponse::err("Truncated JXL image header".to_string()),
                        None,
                    );
                }
                uninit = next;
            }
            Err(e) => {
                return (
                    ImageDecodeResponse::err(format!("Failed to parse JXL image: {}", e)),
                    None,
                );
            }
        }
    };

    let width = image.width();
    let height = image.height();
    if width == 0 || height == 0 || width > MAX_DECODED_IMAGE_DIM || height > MAX_DECODED_IMAGE_DIM {
        return (
            ImageDecodeResponse::err(format!(
                "JXL dimensions out of bounds ({}x{}, max {})",
                width, height, MAX_DECODED_IMAGE_DIM
            )),
            None,
        );
    }

    let rgba_len = match (width as usize)
        .checked_mul(height as usize)
        .and_then(|px| px.checked_mul(4))
    {
        Some(len) if len <= max_rgba_bytes => len,
        _ => {
            return (
                ImageDecodeResponse::err(format!(
                    "JXL decoded RGBA buffer exceeds {} bytes limit ({}x{})",
                    max_rgba_bytes, width, height
                )),
                None,
            );
        }
    };

    let ec_info = &image.image_header().metadata.ec_info;
    let ec_count = ec_info.len();
    if ec_count > 16 {
        return (
            ImageDecodeResponse::err(format!(
                "JXL extra channels exceed safety limit ({} > 16)",
                ec_count
            )),
            None,
        );
    }

    let is_cmyk = matches!(image.pixel_format(), PixelFormat::Cmyk | PixelFormat::Cmyka);
    let is_gray = matches!(image.pixel_format(), PixelFormat::Gray | PixelFormat::Graya);
    let color_channels = if is_gray { 1usize } else { 3usize };
    let mut alpha_associated: Option<bool> = None;
    let mut has_black = false;
    for ec in ec_info {
        if alpha_associated.is_none() {
            if let ExtraChannelType::Alpha {
                alpha_associated: assoc,
            } = ec.ty
            {
                alpha_associated = Some(assoc);
            }
        }
        if !has_black && is_cmyk && ec.is_black() {
            has_black = true;
        }
    }

    // Account for both the output RGBA buffer and the streaming f32 batch buffer inside max_alloc_bytes.
    let expected_stream_channels =
        color_channels + usize::from(has_black) + usize::from(alpha_associated.is_some());
    let batch_pixels = JXL_STREAM_BATCH_PIXELS.min((width as usize).saturating_mul(height as usize).max(1));
    let batch_bytes = batch_pixels
        .saturating_mul(expected_stream_channels)
        .saturating_mul(std::mem::size_of::<f32>());
    let total_planes = color_channels.saturating_add(ec_count);
    let min_plane_bytes = (width as usize)
        .saturating_mul(height as usize)
        .saturating_mul(total_planes)
        .saturating_mul(std::mem::size_of::<f32>());
    if rgba_len
        .saturating_add(batch_bytes)
        .saturating_add(min_plane_bytes)
        > max_alloc_bytes
    {
        return (
            ImageDecodeResponse::err(format!(
                "JXL working memory exceeds {} bytes budget ({}x{}, {} channels)",
                max_alloc_bytes, width, height, total_planes
            )),
            None,
        );
    }

    let has_custom_icc = image.original_icc().is_some();
    if !is_cmyk && !has_custom_icc {
        // CONSTRAINT: Request sRGB explicitly for enum-profile images (linear / Display P3 / Rec.2020),
        // but skip when custom ICC is embedded since jxl-oxide without CMS fails conversion on custom ICC profiles.
        image.request_color_encoding(EnumColourEncoding::srgb(RenderingIntent::Relative));
    }

    if offset < input.len() {
        if let Err(e) = image.feed_bytes(&input[offset..]) {
            return (
                ImageDecodeResponse::err(format!("Failed to parse JXL frame data: {}", e)),
                None,
            );
        }
    }
    if let Err(e) = image.finalize() {
        return (
            ImageDecodeResponse::err(format!("Failed to finalize JXL stream: {}", e)),
            None,
        );
    }

    let render = match image.render_frame(0) {
        Ok(r) => r,
        Err(e) => {
            return (
                ImageDecodeResponse::err(format!("Failed to render JXL frame 0: {}", e)),
                None,
            );
        }
    };

    // CONSTRAINT: Stream pixels through a fixed-size batch buffer via `render.stream()` instead of
    // `render.image_all_channels()` so full-frame f32 interleaving never bypasses the memory budget.
    let mut stream = render.stream();
    let stream_w = stream.width();
    let stream_h = stream.height();
    let channels = stream.channels() as usize;
    let black_offset = if is_cmyk && has_black {
        Some(color_channels)
    } else {
        None
    };
    let alpha_offset = alpha_associated.map(|assoc| {
        (
            color_channels + usize::from(black_offset.is_some()),
            assoc,
        )
    });

    if stream_w != width || stream_h != height || channels < color_channels {
        return (
            ImageDecodeResponse::err(format!(
                "JXL stream shape mismatch ({}x{}x{} vs {}x{})",
                stream_w, stream_h, channels, width, height
            )),
            None,
        );
    }

    let expected_pixels = (width as usize).saturating_mul(height as usize);
    let mut rgba = vec![255u8; rgba_len];
    let mut batch = vec![0.0f32; batch_pixels.saturating_mul(channels)];
    let mut written_pixels = 0usize;

    {
        let (dst_px, _) = rgba.as_chunks_mut::<4>();
        while written_pixels < expected_pixels {
            let samples_written = stream.write_to_buffer(&mut batch);
            if samples_written == 0 {
                break;
            }
            let px_count = (samples_written / channels).min(expected_pixels - written_pixels);
            let src_slice = &batch[..px_count * channels];
            let dst_slice = &mut dst_px[written_pixels..written_pixels + px_count];
            convert_jxl_batch_to_rgba(
                src_slice,
                dst_slice,
                channels,
                is_gray,
                is_cmyk,
                black_offset,
                alpha_offset,
            );
            written_pixels += px_count;
        }
    }

    if written_pixels != expected_pixels {
        return (
            ImageDecodeResponse::err(format!(
                "JXL stream truncated ({} of {} pixels)",
                written_pixels, expected_pixels
            )),
            None,
        );
    }

    let elapsed_ms = started.elapsed().as_millis() as u64;
    (ImageDecodeResponse::ok(width, height, elapsed_ms), Some(rgba))
}

fn convert_jxl_batch_to_rgba(
    samples: &[f32],
    dst_px: &mut [[u8; 4]],
    channels: usize,
    is_gray: bool,
    is_cmyk: bool,
    black_offset: Option<usize>,
    alpha_offset: Option<(usize, bool)>,
) {
    if !is_gray && !is_cmyk && alpha_offset.is_none() {
        for (px, dst) in samples.chunks_exact(channels).zip(dst_px.iter_mut()) {
            dst[0] = f32_to_u8(px[0]);
            dst[1] = f32_to_u8(px[1]);
            dst[2] = f32_to_u8(px[2]);
            dst[3] = 255;
        }
    } else {
        for (px, dst) in samples.chunks_exact(channels).zip(dst_px.iter_mut()) {
            let (mut r, mut g, mut b) = if is_gray {
                (px[0], px[0], px[0])
            } else if is_cmyk {
                let c = px[0].clamp(0.0, 1.0);
                let m = px[1].clamp(0.0, 1.0);
                let y = px[2].clamp(0.0, 1.0);
                let k = black_offset
                    .and_then(|i| px.get(i).copied())
                    .unwrap_or(0.0)
                    .clamp(0.0, 1.0);
                ((1.0 - c) * (1.0 - k), (1.0 - m) * (1.0 - k), (1.0 - y) * (1.0 - k))
            } else {
                (px[0], px[1], px[2])
            };

            let a = match alpha_offset {
                Some((idx, associated)) if idx < channels => {
                    let raw_a = px[idx].clamp(0.0, 1.0);
                    if associated {
                        if raw_a > 1e-6 {
                            r /= raw_a;
                            g /= raw_a;
                            b /= raw_a;
                        } else {
                            r = 0.0;
                            g = 0.0;
                            b = 0.0;
                        }
                    }
                    f32_to_u8(raw_a)
                }
                _ => 255,
            };
            dst[0] = f32_to_u8(r);
            dst[1] = f32_to_u8(g);
            dst[2] = f32_to_u8(b);
            dst[3] = a;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn decode_jxl_rejects_empty_and_garbage() {
        let (r_empty, b_empty) = decode_jxl_rgba(&[]);
        assert!(!r_empty.ok && b_empty.is_none());

        let (r_bad, b_bad) = decode_jxl_rgba(b"not a valid jxl image");
        assert!(!r_bad.ok && b_bad.is_none());
    }

    #[test]
    fn f32_to_u8_clamps_and_handles_nan() {
        assert_eq!(f32_to_u8(-0.5), 0);
        assert_eq!(f32_to_u8(0.0), 0);
        assert_eq!(f32_to_u8(0.5), 128);
        assert_eq!(f32_to_u8(1.0), 255);
        assert_eq!(f32_to_u8(2.0), 255);
        assert_eq!(f32_to_u8(f32::NAN), 0);
    }

    #[test]
    fn jxl_decode_rejects_oversized_encoded_input_before_parsing() {
        let oversized = vec![0u8; MAX_ENCODED_IMAGE_BYTES + 1];
        let (resp, buf) = decode_jxl_rgba(&oversized);
        assert!(!resp.ok && buf.is_none());
        assert!(resp.error.unwrap_or_default().contains("safety limit"));
    }
}
