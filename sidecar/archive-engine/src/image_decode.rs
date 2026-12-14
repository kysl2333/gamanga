use jxl_oxide::{
    AllocTracker, EnumColourEncoding, ExtraChannelType, JxlImage, PixelFormat, RenderingIntent,
};
use serde::Serialize;
use std::io::Cursor;
use std::time::Instant;

pub const MAX_ENCODED_IMAGE_BYTES: usize = 128 * 1024 * 1024;
const MAX_DECODED_IMAGE_DIM: u32 = 16384;
const MAX_DECODED_RGBA_BYTES: usize = 256 * 1024 * 1024;
const MAX_JXL_ALLOC_BYTES: usize = 512 * 1024 * 1024;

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

/// Decode a JPEG XL (`.jxl`) codestream or ISOBMFF container into tightly packed RGBA8888 bytes.
pub fn decode_jxl_rgba(input: &[u8]) -> (ImageDecodeResponse, Option<Vec<u8>>) {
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
    let mut image = match JxlImage::builder()
        .alloc_tracker(AllocTracker::with_limit(MAX_JXL_ALLOC_BYTES))
        .read(Cursor::new(input))
    {
        Ok(img) => img,
        Err(e) => {
            return (
                ImageDecodeResponse::err(format!("Failed to parse JXL image: {}", e)),
                None,
            );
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
        Some(len) if len <= MAX_DECODED_RGBA_BYTES => len,
        _ => {
            return (
                ImageDecodeResponse::err(format!(
                    "JXL decoded RGBA buffer exceeds {} bytes limit ({}x{})",
                    MAX_DECODED_RGBA_BYTES, width, height
                )),
                None,
            );
        }
    };

    let ec_count = image.image_header().metadata.ec_info.len();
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
    let has_custom_icc = image.original_icc().is_some();
    if !is_cmyk && !has_custom_icc {
        // CONSTRAINT: Request sRGB explicitly for enum-profile images (linear / Display P3 / Rec.2020),
        // but skip when custom ICC is embedded since jxl-oxide without CMS fails conversion on custom ICC profiles.
        image.request_color_encoding(EnumColourEncoding::srgb(RenderingIntent::Relative));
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

    let fb = render.image_all_channels();
    let fb_w = fb.width();
    let fb_h = fb.height();
    let channels = fb.channels();
    let samples = fb.buf();
    let is_gray = matches!(image.pixel_format(), PixelFormat::Gray | PixelFormat::Graya)
        || (channels > 0 && channels < 3);
    let color_channels = if is_gray { 1usize } else { 3usize };
    let ec_info = &image.image_header().metadata.ec_info;
    let mut alpha_offset: Option<(usize, bool)> = None;
    let mut black_offset: Option<usize> = None;
    for (idx, ec) in ec_info.iter().enumerate() {
        if alpha_offset.is_none() {
            if let ExtraChannelType::Alpha { alpha_associated } = ec.ty {
                alpha_offset = Some((color_channels + idx, alpha_associated));
            }
        }
        if black_offset.is_none() && ec.is_black() {
            black_offset = Some(color_channels + idx);
        }
    }

    let expected_pixels = fb_w.saturating_mul(fb_h);
    if fb_w != width as usize || fb_h != height as usize || channels < color_channels {
        return (
            ImageDecodeResponse::err(format!(
                "JXL framebuffer shape mismatch ({}x{}x{} vs {}x{})",
                fb_w, fb_h, channels, width, height
            )),
            None,
        );
    }
    if samples.len() < expected_pixels.saturating_mul(channels) {
        return (
            ImageDecodeResponse::err("JXL framebuffer truncated".to_string()),
            None,
        );
    }

    let mut rgba = vec![255u8; rgba_len];
    if !is_gray && !is_cmyk && alpha_offset.is_none() {
        let (dst_px, _) = rgba.as_chunks_mut::<4>();
        for (px, dst) in samples
            .chunks_exact(channels)
            .take(expected_pixels)
            .zip(dst_px.iter_mut())
        {
            dst[0] = f32_to_u8(px[0]);
            dst[1] = f32_to_u8(px[1]);
            dst[2] = f32_to_u8(px[2]);
        }
    } else {
        let (dst_px, _) = rgba.as_chunks_mut::<4>();
        for (px, dst) in samples
            .chunks_exact(channels)
            .take(expected_pixels)
            .zip(dst_px.iter_mut())
        {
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

    let elapsed_ms = started.elapsed().as_millis() as u64;
    (ImageDecodeResponse::ok(width, height, elapsed_ms), Some(rgba))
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
}
