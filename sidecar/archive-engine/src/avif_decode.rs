use crate::image_decode::{
    ImageDecodeResponse, MAX_DECODED_IMAGE_DIM, MAX_DECODED_RGBA_BYTES, MAX_ENCODED_IMAGE_BYTES,
};
use rav1d::include::dav1d::data::Dav1dData;
use rav1d::include::dav1d::dav1d::{Dav1dContext, Dav1dSettings};
use rav1d::include::dav1d::headers::{
    DAV1D_MC_BT2020_NCL, DAV1D_MC_BT601, DAV1D_MC_BT709, DAV1D_MC_FCC, DAV1D_MC_IDENTITY,
    DAV1D_MC_SMPTE240, DAV1D_PIXEL_LAYOUT_I400, DAV1D_PIXEL_LAYOUT_I420, DAV1D_PIXEL_LAYOUT_I422,
    DAV1D_PIXEL_LAYOUT_I444,
};
use rav1d::include::dav1d::picture::Dav1dPicture;
use rav1d::src::lib::{
    dav1d_close, dav1d_data_create, dav1d_data_unref, dav1d_default_settings, dav1d_get_picture,
    dav1d_open, dav1d_picture_unref, dav1d_send_data,
};
use std::io::Cursor;
use std::mem::MaybeUninit;
use std::ptr::{self, NonNull};
use std::time::Instant;
use yuv::{YuvPlanarImage, YuvRange, YuvStandardMatrix};

/// Detect whether `input` starts with an ISOBMFF `ftyp` box declaring an AVIF brand (`avif` / `avis`).
pub fn is_avif_bytes(input: &[u8]) -> bool {
    if input.len() < 12 || &input[4..8] != b"ftyp" {
        return false;
    }
    let raw_size = u32::from_be_bytes([input[0], input[1], input[2], input[3]]) as usize;
    let (brand_offset, box_end) = if raw_size == 1 {
        if input.len() < 24 {
            return false;
        }
        let ext = u64::from_be_bytes([
            input[8], input[9], input[10], input[11], input[12], input[13], input[14], input[15],
        ]);
        let end = usize::try_from(ext).unwrap_or(input.len()).min(input.len()).min(256);
        (16usize, end)
    } else if raw_size == 0 {
        (8usize, input.len().min(256))
    } else if raw_size < 12 {
        return false;
    } else {
        (8usize, raw_size.min(input.len()).min(256))
    };

    if brand_offset + 4 > box_end {
        return false;
    }
    let major = &input[brand_offset..brand_offset + 4];
    if major == b"avif" || major == b"avis" {
        return true;
    }
    let mut pos = brand_offset + 8; // skip major_brand (4) + minor_version (4)
    while pos + 4 <= box_end {
        let compat = &input[pos..pos + 4];
        if compat == b"avif" || compat == b"avis" {
            return true;
        }
        pos += 4;
    }
    false
}

struct OwnedRav1d {
    ctx: Option<Dav1dContext>,
}

struct OwnedPicture(Dav1dPicture);

impl Drop for OwnedPicture {
    fn drop(&mut self) {
        unsafe {
            dav1d_picture_unref(Some(NonNull::from(&mut self.0)));
        }
    }
}

impl Drop for OwnedRav1d {
    fn drop(&mut self) {
        if self.ctx.is_some() {
            unsafe {
                dav1d_close(Some(NonNull::from(&mut self.ctx)));
            }
        }
    }
}

impl OwnedRav1d {
    fn new(threads: usize) -> Result<Self, String> {
        unsafe {
            let mut settings = MaybeUninit::<Dav1dSettings>::uninit();
            dav1d_default_settings(NonNull::from(&mut settings).cast());
            let settings = settings.assume_init_mut();
            settings.n_threads = threads.clamp(1, 32) as _;
            settings.max_frame_delay = 1;
            settings.apply_grain = 1;
            // CONSTRAINT: Cap AV1 decoded pixel area to MAX_DECODED_RGBA_BYTES/4 before rav1d allocates frame planes.
            settings.frame_size_limit = (MAX_DECODED_RGBA_BYTES / 4) as u32;
            let mut ctx = None;
            let res = dav1d_open(Some(NonNull::from(&mut ctx)), Some(NonNull::from(settings)));
            if res.0 != 0 || ctx.is_none() {
                return Err(format!("rav1d open failed ({})", res.0));
            }
            Ok(Self { ctx })
        }
    }

    fn decode_single_item(&mut self, av1_data: &[u8]) -> Result<OwnedPicture, String> {
        if av1_data.is_empty() {
            return Err("Empty AV1 item payload".to_string());
        }
        let ctx = self.ctx.ok_or_else(|| "rav1d context closed".to_string())?;
        unsafe {
            let mut data = Dav1dData::default();
            let buf = dav1d_data_create(Some(NonNull::from(&mut data)), av1_data.len());
            let Some(buf) = NonNull::new(buf) else {
                return Err("rav1d failed to allocate input buffer".to_string());
            };
            ptr::copy_nonoverlapping(av1_data.as_ptr(), buf.as_ptr(), av1_data.len());

            let mut last_pic: Option<OwnedPicture> = None;
            let send_outcome = (|| -> Result<(), String> {
                loop {
                    let res = dav1d_send_data(Some(ctx), Some(NonNull::from(&mut data)));
                    if res.0 == 0 {
                        return Ok(());
                    }
                    let mut pending = Dav1dPicture::default();
                    let drain = dav1d_get_picture(Some(ctx), Some(NonNull::from(&mut pending)));
                    if drain.0 != 0 {
                        dav1d_picture_unref(Some(NonNull::from(&mut pending)));
                        return Err(format!("rav1d send_data failed ({})", res.0));
                    }
                    last_pic = Some(OwnedPicture(pending));
                }
            })();
            dav1d_data_unref(Some(NonNull::from(&mut data)));
            send_outcome?;

            loop {
                let mut pic = Dav1dPicture::default();
                let res = dav1d_get_picture(Some(ctx), Some(NonNull::from(&mut pic)));
                if res.0 == 0 {
                    last_pic = Some(OwnedPicture(pic));
                } else {
                    dav1d_picture_unref(Some(NonNull::from(&mut pic)));
                    break;
                }
            }

            last_pic.ok_or_else(|| "rav1d produced no picture".to_string())
        }
    }
}

#[derive(Clone, Copy)]
enum MatrixKind {
    Identity,
    YCgCo,
    Standard(YuvStandardMatrix),
}

fn picture_matrix(pic: &Dav1dPicture) -> MatrixKind {
    let mc = pic
        .seq_hdr
        .map(|p| unsafe { p.as_ref().mtrx })
        .unwrap_or(DAV1D_MC_BT601);
    match mc {
        DAV1D_MC_IDENTITY => MatrixKind::Identity,
        8 => MatrixKind::YCgCo, // AV1 MatrixCoefficients::YCgCo = 8
        DAV1D_MC_BT709 => MatrixKind::Standard(YuvStandardMatrix::Bt709),
        DAV1D_MC_FCC => MatrixKind::Standard(YuvStandardMatrix::Fcc),
        DAV1D_MC_SMPTE240 => MatrixKind::Standard(YuvStandardMatrix::Smpte240),
        DAV1D_MC_BT2020_NCL => MatrixKind::Standard(YuvStandardMatrix::Bt2020),
        _ => MatrixKind::Standard(YuvStandardMatrix::Bt601),
    }
}

fn picture_range(pic: &Dav1dPicture) -> YuvRange {
    let color_range = pic
        .seq_hdr
        .map(|p| unsafe { p.as_ref().color_range })
        .unwrap_or(0);
    if color_range != 0 {
        YuvRange::Full
    } else {
        YuvRange::Limited
    }
}

fn plane_slice_u8(
    _pic: &Dav1dPicture,
    ptr_opt: Option<NonNull<std::ffi::c_void>>,
    stride_bytes: isize,
    height: usize,
    min_row_bytes: usize,
) -> Result<(&[u8], u32), String> {
    let ptr = ptr_opt.ok_or_else(|| "Missing AV1 plane pointer".to_string())?;
    if stride_bytes <= 0 {
        return Err(format!("Invalid AV1 plane stride: {}", stride_bytes));
    }
    let stride = stride_bytes as usize;
    if stride < min_row_bytes {
        return Err("AV1 plane stride smaller than row".to_string());
    }
    let total = stride
        .checked_mul(height)
        .ok_or_else(|| "AV1 plane byte size overflow".to_string())?;
    let stride_u32 = u32::try_from(stride).map_err(|_| "AV1 stride exceeds u32".to_string())?;
    let slice = unsafe { std::slice::from_raw_parts(ptr.as_ptr().cast::<u8>(), total) };
    Ok((slice, stride_u32))
}

fn copy_plane_u16(
    pic: &Dav1dPicture,
    ptr_opt: Option<NonNull<std::ffi::c_void>>,
    stride_bytes: isize,
    width: usize,
    height: usize,
) -> Result<(Vec<u16>, u32), String> {
    let row_bytes = width
        .checked_mul(2)
        .ok_or_else(|| "AV1 16-bit row overflow".to_string())?;
    let (raw, stride_u32) = plane_slice_u8(pic, ptr_opt, stride_bytes, height, row_bytes)?;
    let stride = stride_u32 as usize;
    let px_count = width
        .checked_mul(height)
        .ok_or_else(|| "AV1 16-bit pixel count overflow".to_string())?;
    let mut out = vec![0u16; px_count];
    for row in 0..height {
        let src_row = &raw[row * stride..row * stride + row_bytes];
        let dst_row = &mut out[row * width..(row + 1) * width];
        for (x, &chunk) in src_row.as_chunks::<2>().0.iter().enumerate() {
            dst_row[x] = u16::from_ne_bytes(chunk);
        }
    }
    let out_stride = u32::try_from(width).map_err(|_| "AV1 width exceeds u32".to_string())?;
    Ok((out, out_stride))
}

#[inline]
fn luma8_to_alpha(v: u8, range: YuvRange) -> u8 {
    match range {
        YuvRange::Full => v,
        YuvRange::Limited => {
            let scaled = (i32::from(v) - 16).clamp(0, 219) * 255 + 109;
            (scaled / 219).clamp(0, 255) as u8
        }
    }
}

#[inline]
fn luma16_to_alpha(v: u16, bpc: u32, range: YuvRange) -> u8 {
    let shift = bpc.saturating_sub(8);
    let max_val = (1u32 << bpc) - 1;
    let clamped = u32::from(v).min(max_val);
    match range {
        YuvRange::Full => ((clamped * 255 + (max_val / 2)) / max_val).min(255) as u8,
        YuvRange::Limited => {
            let min_l = 16u32 << shift;
            let span = 219u32 << shift;
            let adj = clamped.saturating_sub(min_l).min(span);
            ((adj * 255 + (span / 2)) / span).min(255) as u8
        }
    }
}

fn convert_picture_to_rgba(pic: &Dav1dPicture) -> Result<(u32, u32, Vec<u8>), String> {
    let w_i32 = pic.p.w;
    let h_i32 = pic.p.h;
    if w_i32 <= 0 || h_i32 <= 0 {
        return Err(format!("Invalid AVIF dimensions: {}x{}", w_i32, h_i32));
    }
    let width = w_i32 as u32;
    let height = h_i32 as u32;
    if width > MAX_DECODED_IMAGE_DIM || height > MAX_DECODED_IMAGE_DIM {
        return Err(format!(
            "AVIF dimensions out of bounds ({}x{}, max {})",
            width, height, MAX_DECODED_IMAGE_DIM
        ));
    }
    let rgba_len = (width as usize)
        .checked_mul(height as usize)
        .and_then(|px| px.checked_mul(4))
        .filter(|&len| len <= MAX_DECODED_RGBA_BYTES)
        .ok_or_else(|| {
            format!(
                "AVIF decoded RGBA buffer exceeds {} bytes limit ({}x{})",
                MAX_DECODED_RGBA_BYTES, width, height
            )
        })?;

    let layout = pic.p.layout;
    let bpc = pic.p.bpc as u32;
    let range = picture_range(pic);
    let matrix = picture_matrix(pic);
    let dst_stride = width
        .checked_mul(4)
        .ok_or_else(|| "AVIF destination stride overflow".to_string())?;

    if bpc == 8 {
        let (y_plane, y_stride) =
            plane_slice_u8(pic, pic.data[0], pic.stride[0], height as usize, width as usize)?;
        let mut rgba = vec![255u8; rgba_len];
        if layout == DAV1D_PIXEL_LAYOUT_I400 {
            let y_s = y_stride as usize;
            let w_us = width as usize;
            for row in 0..(height as usize) {
                let src = &y_plane[row * y_s..row * y_s + w_us];
                let dst = &mut rgba[row * w_us * 4..(row + 1) * w_us * 4];
                for (x, &luma) in src.iter().enumerate() {
                    let g = luma8_to_alpha(luma, range);
                    let o = x * 4;
                    dst[o] = g;
                    dst[o + 1] = g;
                    dst[o + 2] = g;
                    dst[o + 3] = 255;
                }
            }
            return Ok((width, height, rgba));
        }

        let (chroma_w, chroma_h) = match layout {
            DAV1D_PIXEL_LAYOUT_I420 => ((width as usize).div_ceil(2), (height as usize).div_ceil(2)),
            DAV1D_PIXEL_LAYOUT_I422 => ((width as usize).div_ceil(2), height as usize),
            DAV1D_PIXEL_LAYOUT_I444 => (width as usize, height as usize),
            _ => return Err("Unsupported 8-bit AVIF pixel layout".to_string()),
        };
        let (u_plane, u_stride) = plane_slice_u8(pic, pic.data[1], pic.stride[1], chroma_h, chroma_w)?;
        let (v_plane, v_stride) = plane_slice_u8(pic, pic.data[2], pic.stride[1], chroma_h, chroma_w)?;
        let planar = YuvPlanarImage {
            y_plane,
            y_stride,
            u_plane,
            u_stride,
            v_plane,
            v_stride,
            width,
            height,
        };

        let yuv_res = match (matrix, layout) {
            (MatrixKind::Identity, DAV1D_PIXEL_LAYOUT_I444) => {
                yuv::gbr_to_rgba(&planar, &mut rgba, dst_stride, range)
            }
            (MatrixKind::YCgCo, DAV1D_PIXEL_LAYOUT_I444) => {
                yuv::ycgco444_to_rgba(&planar, &mut rgba, dst_stride, range)
            }
            (MatrixKind::YCgCo, DAV1D_PIXEL_LAYOUT_I422) => {
                yuv::ycgco422_to_rgba(&planar, &mut rgba, dst_stride, range)
            }
            (MatrixKind::YCgCo, DAV1D_PIXEL_LAYOUT_I420) => {
                yuv::ycgco420_to_rgba(&planar, &mut rgba, dst_stride, range)
            }
            (MatrixKind::Standard(m), DAV1D_PIXEL_LAYOUT_I444) => {
                yuv::yuv444_to_rgba(&planar, &mut rgba, dst_stride, range, m)
            }
            (MatrixKind::Standard(m), DAV1D_PIXEL_LAYOUT_I422) => {
                yuv::yuv422_to_rgba(&planar, &mut rgba, dst_stride, range, m)
            }
            (MatrixKind::Standard(m), DAV1D_PIXEL_LAYOUT_I420) => {
                yuv::yuv420_to_rgba(&planar, &mut rgba, dst_stride, range, m)
            }
            _ => return Err("Unsupported 8-bit AVIF pixel layout/matrix".to_string()),
        };
        yuv_res.map_err(|e| format!("AVIF 8-bit YUV conversion failed: {:?}", e))?;
        return Ok((width, height, rgba));
    }

    if bpc == 10 || bpc == 12 {
        let (y_u16, y_stride) =
            copy_plane_u16(pic, pic.data[0], pic.stride[0], width as usize, height as usize)?;
        if layout == DAV1D_PIXEL_LAYOUT_I400 {
            let mut rgba = vec![255u8; rgba_len];
            for (idx, &luma) in y_u16.iter().enumerate() {
                let g = luma16_to_alpha(luma, bpc, range);
                let o = idx * 4;
                rgba[o] = g;
                rgba[o + 1] = g;
                rgba[o + 2] = g;
                rgba[o + 3] = 255;
            }
            return Ok((width, height, rgba));
        }

        let (chroma_w, chroma_h) = match layout {
            DAV1D_PIXEL_LAYOUT_I420 => ((width as usize).div_ceil(2), (height as usize).div_ceil(2)),
            DAV1D_PIXEL_LAYOUT_I422 => ((width as usize).div_ceil(2), height as usize),
            DAV1D_PIXEL_LAYOUT_I444 => (width as usize, height as usize),
            _ => return Err("Unsupported 10/12-bit AVIF pixel layout".to_string()),
        };
        let (u_u16, u_stride) = copy_plane_u16(pic, pic.data[1], pic.stride[1], chroma_w, chroma_h)?;
        let (v_u16, v_stride) = copy_plane_u16(pic, pic.data[2], pic.stride[1], chroma_w, chroma_h)?;
        let planar = YuvPlanarImage {
            y_plane: &y_u16,
            y_stride,
            u_plane: &u_u16,
            u_stride,
            v_plane: &v_u16,
            v_stride,
            width,
            height,
        };
        let mut rgba16 = vec![0u16; rgba_len];
        let yuv_res = match (matrix, layout, bpc) {
            (MatrixKind::Identity, DAV1D_PIXEL_LAYOUT_I444, 10) => {
                yuv::gb10_to_rgba10(&planar, &mut rgba16, dst_stride, range)
            }
            (MatrixKind::Identity, DAV1D_PIXEL_LAYOUT_I444, 12) => {
                yuv::gb12_to_rgba12(&planar, &mut rgba16, dst_stride, range)
            }
            (MatrixKind::YCgCo, DAV1D_PIXEL_LAYOUT_I444, 10) => {
                yuv::icgc410_to_rgba10(&planar, &mut rgba16, dst_stride, range)
            }
            (MatrixKind::YCgCo, DAV1D_PIXEL_LAYOUT_I422, 10) => {
                yuv::icgc210_to_rgba10(&planar, &mut rgba16, dst_stride, range)
            }
            (MatrixKind::YCgCo, DAV1D_PIXEL_LAYOUT_I420, 10) => {
                yuv::icgc010_to_rgba10(&planar, &mut rgba16, dst_stride, range)
            }
            (MatrixKind::YCgCo, DAV1D_PIXEL_LAYOUT_I444, 12) => {
                yuv::icgc412_to_rgba12(&planar, &mut rgba16, dst_stride, range)
            }
            (MatrixKind::YCgCo, DAV1D_PIXEL_LAYOUT_I422, 12) => {
                yuv::icgc212_to_rgba12(&planar, &mut rgba16, dst_stride, range)
            }
            (MatrixKind::YCgCo, DAV1D_PIXEL_LAYOUT_I420, 12) => {
                yuv::icgc012_to_rgba12(&planar, &mut rgba16, dst_stride, range)
            }
            (MatrixKind::Standard(m), DAV1D_PIXEL_LAYOUT_I444, 10) => {
                yuv::i410_to_rgba10(&planar, &mut rgba16, dst_stride, range, m)
            }
            (MatrixKind::Standard(m), DAV1D_PIXEL_LAYOUT_I422, 10) => {
                yuv::i210_to_rgba10(&planar, &mut rgba16, dst_stride, range, m)
            }
            (MatrixKind::Standard(m), DAV1D_PIXEL_LAYOUT_I420, 10) => {
                yuv::i010_to_rgba10(&planar, &mut rgba16, dst_stride, range, m)
            }
            (MatrixKind::Standard(m), DAV1D_PIXEL_LAYOUT_I444, 12) => {
                yuv::i412_to_rgba12(&planar, &mut rgba16, dst_stride, range, m)
            }
            (MatrixKind::Standard(m), DAV1D_PIXEL_LAYOUT_I422, 12) => {
                yuv::i212_to_rgba12(&planar, &mut rgba16, dst_stride, range, m)
            }
            (MatrixKind::Standard(m), DAV1D_PIXEL_LAYOUT_I420, 12) => {
                yuv::i012_to_rgba12(&planar, &mut rgba16, dst_stride, range, m)
            }
            _ => return Err("Unsupported 10/12-bit AVIF layout/matrix".to_string()),
        };
        yuv_res.map_err(|e| format!("AVIF {}-bit YUV conversion failed: {:?}", bpc, e))?;
        drop(y_u16);
        drop(u_u16);
        drop(v_u16);
        let mut rgba = vec![255u8; rgba_len];
        let shift = bpc - 8;
        let round = 1u32 << (shift - 1);
        let max_v = (1u32 << bpc) - 1;
        for (dst, &src) in rgba.iter_mut().zip(rgba16.iter()) {
            let v = (u32::from(src).min(max_v) + round) >> shift;
            *dst = v.min(255) as u8;
        }
        return Ok((width, height, rgba));
    }

    Err(format!("Unsupported AVIF bit depth: {}", bpc))
}

fn apply_alpha_plane(
    rgba: &mut [u8],
    width: u32,
    height: u32,
    alpha_pic: &Dav1dPicture,
    premultiplied: bool,
) -> Result<(), String> {
    if alpha_pic.p.w <= 0
        || alpha_pic.p.h <= 0
        || alpha_pic.p.w as u32 != width
        || alpha_pic.p.h as u32 != height
    {
        return Err(format!(
            "AVIF alpha dimensions mismatch ({}x{} vs {}x{})",
            alpha_pic.p.w, alpha_pic.p.h, width, height
        ));
    }
    let bpc = alpha_pic.p.bpc as u32;
    let range = picture_range(alpha_pic);
    let w_us = width as usize;
    let h_us = height as usize;

    if bpc == 8 {
        let (y_plane, y_stride) =
            plane_slice_u8(alpha_pic, alpha_pic.data[0], alpha_pic.stride[0], h_us, w_us)?;
        let y_s = y_stride as usize;
        for row in 0..h_us {
            let src = &y_plane[row * y_s..row * y_s + w_us];
            let dst = &mut rgba[row * w_us * 4..(row + 1) * w_us * 4];
            for (x, &raw_a) in src.iter().enumerate() {
                let a = luma8_to_alpha(raw_a, range);
                let o = x * 4;
                dst[o + 3] = a;
                if premultiplied {
                    unpremultiply_px(&mut dst[o..o + 4]);
                }
            }
        }
        Ok(())
    } else if bpc == 10 || bpc == 12 {
        let (y_u16, _) =
            copy_plane_u16(alpha_pic, alpha_pic.data[0], alpha_pic.stride[0], w_us, h_us)?;
        for (idx, &raw_a) in y_u16.iter().enumerate() {
            let a = luma16_to_alpha(raw_a, bpc, range);
            let o = idx * 4;
            rgba[o + 3] = a;
            if premultiplied {
                unpremultiply_px(&mut rgba[o..o + 4]);
            }
        }
        Ok(())
    } else {
        Err(format!("Unsupported AVIF alpha bit depth: {}", bpc))
    }
}

#[inline]
fn unpremultiply_px(px: &mut [u8]) {
    let a = u32::from(px[3]);
    if a == 0 {
        px[0] = 0;
        px[1] = 0;
        px[2] = 0;
    } else if a < 255 {
        px[0] = ((u32::from(px[0]) * 255 + a / 2) / a).min(255) as u8;
        px[1] = ((u32::from(px[1]) * 255 + a / 2) / a).min(255) as u8;
        px[2] = ((u32::from(px[2]) * 255 + a / 2) / a).min(255) as u8;
    }
}

/// Decode an AVIF container into tightly packed RGBA8888 bytes using pure-Rust `avif-parse` + `rav1d`.
pub fn decode_avif_rgba(input: &[u8]) -> (ImageDecodeResponse, Option<Vec<u8>>) {
    if input.is_empty() {
        return (ImageDecodeResponse::err("Empty AVIF input".to_string()), None);
    }
    if input.len() > MAX_ENCODED_IMAGE_BYTES {
        return (
            ImageDecodeResponse::err(format!(
                "AVIF input exceeds safety limit ({} > {} bytes)",
                input.len(),
                MAX_ENCODED_IMAGE_BYTES
            )),
            None,
        );
    }

    let started = Instant::now();
    let mut cursor = Cursor::new(input);
    let avif = match avif_parse::read_avif(&mut cursor) {
        Ok(data) => data,
        Err(e) => {
            return (
                ImageDecodeResponse::err(format!("Failed to parse AVIF container: {}", e)),
                None,
            );
        }
    };

    let threads = std::thread::available_parallelism()
        .map_or(4, |n| n.get())
        .min(8);
    let mut decoder = match OwnedRav1d::new(threads) {
        Ok(d) => d,
        Err(e) => return (ImageDecodeResponse::err(e), None),
    };

    let primary = match decoder.decode_single_item(&avif.primary_item) {
        Ok(p) => p,
        Err(e) => {
            return (
                ImageDecodeResponse::err(format!("Failed to decode AVIF primary frame: {}", e)),
                None,
            );
        }
    };

    let (width, height, mut rgba) = match convert_picture_to_rgba(&primary.0) {
        Ok(res) => res,
        Err(e) => return (ImageDecodeResponse::err(e), None),
    };
    drop(primary);

    if let Some(alpha_item) = avif.alpha_item.as_deref() {
        let alpha_pic = match decoder.decode_single_item(alpha_item) {
            Ok(p) => p,
            Err(e) => {
                return (
                    ImageDecodeResponse::err(format!("Failed to decode AVIF alpha frame: {}", e)),
                    None,
                );
            }
        };
        if let Err(e) =
            apply_alpha_plane(&mut rgba, width, height, &alpha_pic.0, avif.premultiplied_alpha)
        {
            return (ImageDecodeResponse::err(e), None);
        }
    }

    let elapsed_ms = started.elapsed().as_millis() as u64;
    (ImageDecodeResponse::ok(width, height, elapsed_ms), Some(rgba))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn is_avif_bytes_detects_major_and_compatible_brands() {
        let mut major_avif = vec![0u8; 20];
        major_avif[3] = 20;
        major_avif[4..8].copy_from_slice(b"ftyp");
        major_avif[8..12].copy_from_slice(b"avif");
        assert!(is_avif_bytes(&major_avif));

        let mut compat_avif = vec![0u8; 24];
        compat_avif[3] = 24;
        compat_avif[4..8].copy_from_slice(b"ftyp");
        compat_avif[8..12].copy_from_slice(b"mif1");
        compat_avif[16..20].copy_from_slice(b"miaf");
        compat_avif[20..24].copy_from_slice(b"avif");
        assert!(is_avif_bytes(&compat_avif));

        let mut mp4 = vec![0u8; 20];
        mp4[3] = 20;
        mp4[4..8].copy_from_slice(b"ftyp");
        mp4[8..12].copy_from_slice(b"isom");
        assert!(!is_avif_bytes(&mp4));
        assert!(!is_avif_bytes(b"\xFF\xD8\xFF\xE0"));
        assert!(!is_avif_bytes(&[]));
    }

    #[test]
    fn decode_avif_rejects_empty_garbage_and_oversized() {
        let (r0, b0) = decode_avif_rgba(&[]);
        assert!(!r0.ok && b0.is_none());

        let (r1, b1) = decode_avif_rgba(b"not an avif file");
        assert!(!r1.ok && b1.is_none());

        let big = vec![0u8; MAX_ENCODED_IMAGE_BYTES + 1];
        let (r2, b2) = decode_avif_rgba(&big);
        assert!(!r2.ok && b2.is_none());
        assert!(r2.error.unwrap_or_default().contains("safety limit"));
    }
}
