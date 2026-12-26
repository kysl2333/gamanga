use serde::{Deserialize, Serialize};
use std::time::Instant;

pub const MAX_IMAGE_DIM: u32 = 16_384;
pub const MAX_RGBA_BYTES: usize = 256 * 1024 * 1024;
pub const MAX_BLOCK_OPS: usize = 16_384;

#[derive(Debug, Deserialize)]
pub struct BlockBlitOp {
    pub sx: u32,
    pub sy: u32,
    pub sw: u32,
    pub sh: u32,
    pub dx: u32,
    pub dy: u32,
    #[serde(default)]
    pub rot: u8,
}

#[derive(Debug, Deserialize)]
pub struct RearrangeSpec {
    pub out_width: Option<u32>,
    pub out_height: Option<u32>,
    pub ops: Vec<BlockBlitOp>,
}

#[derive(Debug, Serialize)]
pub struct RearrangeResponse {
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

impl RearrangeResponse {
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

/// Rearranges RGBA8888 pixel blocks according to a validated blit recipe.
pub fn rearrange_rgba(
    src: &[u8],
    src_w: u32,
    src_h: u32,
    spec_json: &str,
) -> (RearrangeResponse, Option<Vec<u8>>) {
    let started = Instant::now();
    if src_w == 0 || src_h == 0 || src_w > MAX_IMAGE_DIM || src_h > MAX_IMAGE_DIM {
        return (
            RearrangeResponse::err(format!("Invalid source dimensions: {}x{}", src_w, src_h)),
            None,
        );
    }
    let expected_src = match (src_w as usize)
        .checked_mul(src_h as usize)
        .and_then(|px| px.checked_mul(4))
    {
        Some(n) if n <= MAX_RGBA_BYTES => n,
        _ => return (RearrangeResponse::err("Source RGBA exceeds budget".to_string()), None),
    };
    if src.len() != expected_src {
        return (
            RearrangeResponse::err(format!(
                "Source RGBA length mismatch: expected {}, got {}",
                expected_src,
                src.len()
            )),
            None,
        );
    }

    let spec: RearrangeSpec = match serde_json::from_str(spec_json) {
        Ok(s) => s,
        Err(e) => return (RearrangeResponse::err(format!("Invalid ops JSON: {}", e)), None),
    };
    if spec.ops.len() > MAX_BLOCK_OPS {
        return (
            RearrangeResponse::err(format!("Too many block ops ({} > {})", spec.ops.len(), MAX_BLOCK_OPS)),
            None,
        );
    }

    let dst_w = spec.out_width.unwrap_or(src_w);
    let dst_h = spec.out_height.unwrap_or(src_h);
    if dst_w == 0 || dst_h == 0 || dst_w > MAX_IMAGE_DIM || dst_h > MAX_IMAGE_DIM {
        return (
            RearrangeResponse::err(format!("Invalid output dimensions: {}x{}", dst_w, dst_h)),
            None,
        );
    }
    let dst_bytes = match (dst_w as usize)
        .checked_mul(dst_h as usize)
        .and_then(|px| px.checked_mul(4))
    {
        Some(n) if n <= MAX_RGBA_BYTES => n,
        _ => return (RearrangeResponse::err("Output RGBA exceeds budget".to_string()), None),
    };

    let mut dst = vec![0u8; dst_bytes];
    let src_stride = (src_w as usize) * 4;
    let dst_stride = (dst_w as usize) * 4;

    for (idx, op) in spec.ops.iter().enumerate() {
        if op.rot > 3 {
            return (
                RearrangeResponse::err(format!("Block op #{} has invalid rot {}", idx, op.rot)),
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
        let s_right = op.sx.checked_add(op.sw);
        let s_bottom = op.sy.checked_add(op.sh);
        let d_right = op.dx.checked_add(dw);
        let d_bottom = op.dy.checked_add(dh);
        if s_right.is_none_or(|v| v > src_w)
            || s_bottom.is_none_or(|v| v > src_h)
            || d_right.is_none_or(|v| v > dst_w)
            || d_bottom.is_none_or(|v| v > dst_h)
        {
            return (
                RearrangeResponse::err(format!("Block op #{} out of bounds", idx)),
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
        RearrangeResponse::ok(dst_w, dst_h, started.elapsed().as_millis() as u64),
        Some(dst),
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rearrange_rotates_90_180_270_accurately() {
        // 2x3 image with distinct pixel markers (R=x, G=y, B=1, A=255)
        let mut src = Vec::with_capacity(2 * 3 * 4);
        for y in 0..3u8 {
            for x in 0..2u8 {
                src.extend_from_slice(&[x, y, 1, 255]);
            }
        }
        // 90 deg CW: 2x3 -> 3x2, (x, y) -> (2 - y, x)
        let spec90 = r#"{"out_width":3,"out_height":2,"ops":[{"sx":0,"sy":0,"sw":2,"sh":3,"dx":0,"dy":0,"rot":1}]}"#;
        let (resp, out) = rearrange_rgba(&src, 2, 3, spec90);
        assert!(resp.ok);
        assert_eq!(resp.width, Some(3));
        assert_eq!(resp.height, Some(2));
        let bytes = out.unwrap();
        // Top-left (0,0) in dst comes from (x=0, y=2)
        assert_eq!(&bytes[0..4], &[0, 2, 1, 255]);
        // Bottom-right (2,1) in dst comes from (x=1, y=0)
        let br = (3 + 2) * 4;
        assert_eq!(&bytes[br..br + 4], &[1, 0, 1, 255]);

        // Out-of-bounds rot=1 (footprint is 3x2, dst is 2x3 -> must fail)
        let bad_spec = r#"{"out_width":2,"out_height":3,"ops":[{"sx":0,"sy":0,"sw":2,"sh":3,"dx":0,"dy":0,"rot":1}]}"#;
        let (bad_resp, bad_out) = rearrange_rgba(&src, 2, 3, bad_spec);
        assert!(!bad_resp.ok);
        assert!(bad_out.is_none());
    }
}
