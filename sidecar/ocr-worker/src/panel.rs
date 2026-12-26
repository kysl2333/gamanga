use anyhow::{anyhow, Result};
use image::RgbImage;
use ort::environment::Environment;
use ort::session::Session;
use ort::value::Tensor;
use serde::{Deserialize, Serialize};
use std::collections::VecDeque;
use std::path::Path;

use crate::pipeline::{init_ort_runtime, load_session_with_fallback, ActiveProvider};

#[derive(Debug, Clone, Deserialize)]
pub struct DetectPanelsMemRequest {
    #[serde(default)]
    pub model_path: String,
    #[serde(default = "default_true")]
    pub gpu: bool,
    #[serde(default = "default_true")]
    pub rtl: bool,
    #[serde(default = "default_confidence")]
    pub confidence_threshold: f32,
    #[serde(default = "default_panel_max_side")]
    pub max_side: u32,
}

fn default_true() -> bool {
    true
}

fn default_confidence() -> f32 {
    0.40
}

fn default_panel_max_side() -> u32 {
    1024
}

#[derive(Debug, Clone, Serialize, PartialEq)]
pub struct PanelBox {
    pub index: usize,
    /// Normalized [left, top, right, bottom] in 0..1 coordinates
    #[serde(rename = "box")]
    pub bbox: [f32; 4],
    pub confidence: f32,
}

#[derive(Debug, Clone)]
pub struct PanelDetectOutput {
    pub panels: Vec<PanelBox>,
    pub suggested_rtl: Option<bool>,
}

pub struct PanelPipeline {
    env: Environment,
    pub provider_label: String,
    model_path: Option<String>,
    last_gpu: Option<bool>,
    session: Option<Session>,
    ep: ActiveProvider,
}

impl PanelPipeline {
    pub fn new() -> Result<Self> {
        let env = init_ort_runtime()?;
        Ok(Self {
            env,
            provider_label: "classic".to_string(),
            model_path: None,
            last_gpu: None,
            session: None,
            ep: ActiveProvider::Cpu,
        })
    }

    fn clear_session(&mut self) {
        self.session = None;
        self.model_path = None;
        self.last_gpu = None;
        self.ep = ActiveProvider::Cpu;
    }

    pub fn detect_panels(
        &mut self,
        rgb: &RgbImage,
        model_path: &str,
        use_gpu: bool,
        rtl: bool,
        confidence_threshold: f32,
        max_side: u32,
    ) -> Result<PanelDetectOutput> {
        let trimmed = model_path.trim();
        let (mut panels, suggested_rtl) = if !trimmed.is_empty() && Path::new(trimmed).is_file() {
            match self.detect_with_onnx(rgb, trimmed, use_gpu, confidence_threshold) {
                Ok(out) if !out.panels.is_empty() => (out.panels, out.suggested_rtl),
                Ok(out) => {
                    self.provider_label = "classic".to_string();
                    (detect_panels_classic(rgb, max_side), out.suggested_rtl)
                }
                Err(_) => {
                    // CONSTRAINT: Drop a faulted ONNX session so VRAM and file handles are released
                    // and subsequent calls re-initialize cleanly instead of repeating errors.
                    self.clear_session();
                    self.provider_label = "classic".to_string();
                    (detect_panels_classic(rgb, max_side), None)
                }
            }
        } else {
            self.provider_label = "classic".to_string();
            (detect_panels_classic(rgb, max_side), None)
        };

        if panels.is_empty() {
            panels.push(PanelBox {
                index: 0,
                bbox: [0.0, 0.0, 1.0, 1.0],
                confidence: 1.0,
            });
        }

        sort_panels_reading_order(&mut panels, rtl);
        Ok(PanelDetectOutput {
            panels,
            suggested_rtl,
        })
    }

    fn ensure_session(&mut self, model_path: &str, use_gpu: bool) -> Result<()> {
        let needs_reload = self.session.is_none()
            || self.model_path.as_deref() != Some(model_path)
            || self.last_gpu != Some(use_gpu);
        if needs_reload {
            self.session = None;
            let (sess, ep) = load_session_with_fallback(&self.env, Path::new(model_path), use_gpu)?;
            self.ep = ep;
            self.model_path = Some(model_path.to_string());
            self.last_gpu = Some(use_gpu);
            self.session = Some(sess);
        }
        self.provider_label = self.ep.as_str().to_string();
        Ok(())
    }

    fn detect_with_onnx(
        &mut self,
        rgb: &RgbImage,
        model_path: &str,
        use_gpu: bool,
        confidence_threshold: f32,
    ) -> Result<PanelDetectOutput> {
        self.ensure_session(model_path, use_gpu)?;
        let session = self
            .session
            .as_mut()
            .ok_or_else(|| anyhow!("Panel ONNX session not initialized"))?;

        // CONSTRAINT: RF-DETR exports two outputs (`dets` [1,300,4] + `labels` [1,300,5])
        // with fixed 576x576 ImageNet-normalized NCHW input; single-output YOLO models use 640x640 [0,1].
        let is_rfdetr = session.outputs().len() >= 2;
        let target_size: u32 = if is_rfdetr { 576 } else { 640 };
        let resized = crate::upscale::resize_rgb_simd(rgb, target_size, target_size)?;
        let plane = (target_size * target_size) as usize;
        let mut nchw = vec![0.0f32; 3 * plane];
        let raw = resized.as_raw();
        if is_rfdetr {
            const MEAN: [f32; 3] = [0.485, 0.456, 0.406];
            const STD: [f32; 3] = [0.229, 0.224, 0.225];
            for i in 0..plane {
                nchw[i] = (raw[i * 3] as f32 / 255.0 - MEAN[0]) / STD[0];
                nchw[plane + i] = (raw[i * 3 + 1] as f32 / 255.0 - MEAN[1]) / STD[1];
                nchw[2 * plane + i] = (raw[i * 3 + 2] as f32 / 255.0 - MEAN[2]) / STD[2];
            }
        } else {
            for i in 0..plane {
                nchw[i] = raw[i * 3] as f32 / 255.0;
                nchw[plane + i] = raw[i * 3 + 1] as f32 / 255.0;
                nchw[2 * plane + i] = raw[i * 3 + 2] as f32 / 255.0;
            }
        }

        let input_name = session
            .inputs()
            .first()
            .map(|i| i.name().to_string())
            .ok_or_else(|| anyhow!("Panel model has no inputs"))?;
        let output_names: Vec<String> = session
            .outputs()
            .iter()
            .map(|o| o.name().to_string())
            .collect();
        let tensor = Tensor::from_array((
            [1usize, 3, target_size as usize, target_size as usize],
            nchw,
        ))?;
        let outputs = session.run(ort::inputs![input_name.as_str() => tensor])?;

        let threshold = if confidence_threshold.is_finite() {
            confidence_threshold
        } else {
            0.40
        }
        .clamp(0.05, 0.95);

        if outputs.len() >= 2 {
            let lower_names: Vec<String> =
                output_names.iter().map(|n| n.to_ascii_lowercase()).collect();
            let dets_idx = lower_names
                .iter()
                .position(|n| n == "dets" || n.contains("box"))
                .unwrap_or(0);
            let labels_idx = lower_names
                .iter()
                .enumerate()
                .find(|&(i, n)| i != dets_idx && (n == "labels" || n.contains("logit")))
                .map(|(i, _)| i)
                .unwrap_or(if dets_idx == 0 { 1 } else { 0 });
            if dets_idx == labels_idx {
                return Err(anyhow!("Ambiguous RF-DETR output tensor indices"));
            }

            let (d_shape, d_data) = outputs[dets_idx].try_extract_tensor::<f32>()?;
            let (l_shape, l_data) = outputs[labels_idx].try_extract_tensor::<f32>()?;
            let d_dims: Vec<usize> = d_shape.iter().map(|&d| d.max(0) as usize).collect();
            let l_dims: Vec<usize> = l_shape.iter().map(|&d| d.max(0) as usize).collect();
            let (panels, suggested_rtl) = decode_rfdetr_outputs(
                &d_dims,
                d_data,
                &l_dims,
                l_data,
                (rgb.width().max(1) as f32, rgb.height().max(1) as f32),
                threshold,
                0.50,
            );
            return Ok(PanelDetectOutput {
                panels,
                suggested_rtl,
            });
        }

        let mut raw_boxes: Vec<PanelBox> = Vec::new();
        // Support standard YOLO [1, 4+C, N] or [1, N, 4+C] single-tensor outputs
        if outputs.len() == 1 {
            if let Ok((shape, data)) = outputs[0].try_extract_tensor::<f32>() {
                let dims: Vec<usize> = shape.iter().map(|&d| d.max(0) as usize).collect();
                if dims.len() == 3 && dims[0] == 1 {
                    let (a, b) = (dims[1], dims[2]);
                    if data.len() >= a.saturating_mul(b) && (5..=64).contains(&a) && b > a {
                        // [1, 4+C, N]
                        let num_preds = b;
                        let num_classes = a - 4;
                        for j in 0..num_preds {
                            let cx = data[j];
                            let cy = data[num_preds + j];
                            let w = data[2 * num_preds + j];
                            let h = data[3 * num_preds + j];
                            let mut best_score = 0.0f32;
                            for c in 0..num_classes {
                                let s = data[(4 + c) * num_preds + j];
                                if s > best_score {
                                    best_score = s;
                                }
                            }
                            if best_score >= threshold {
                                push_normalized_cxcywh(
                                    &mut raw_boxes,
                                    cx,
                                    cy,
                                    w,
                                    h,
                                    target_size as f32,
                                    best_score,
                                );
                            }
                        }
                    } else if data.len() >= a.saturating_mul(b) && (5..=64).contains(&b) {
                        // [1, N, 4+C]
                        let num_preds = a;
                        let stride = b;
                        let num_classes = b - 4;
                        for i in 0..num_preds {
                            let row = &data[i * stride..(i + 1) * stride];
                            let mut best_score = 0.0f32;
                            for c in 0..num_classes {
                                if row[4 + c] > best_score {
                                    best_score = row[4 + c];
                                }
                            }
                            if best_score >= threshold {
                                push_normalized_cxcywh(
                                    &mut raw_boxes,
                                    row[0],
                                    row[1],
                                    row[2],
                                    row[3],
                                    target_size as f32,
                                    best_score,
                                );
                            }
                        }
                    }
                }
            }
        }

        let kept = nms_panels(raw_boxes, 0.45);
        Ok(PanelDetectOutput {
            panels: kept,
            suggested_rtl: None,
        })
    }
}

fn sigmoid(x: f32) -> f32 {
    1.0 / (1.0 + (-x.clamp(-30.0, 30.0)).exp())
}

/// Decodes RF-DETR `dets` ([1, Q, 4] normalized cxcywh) and `labels` ([1, Q, C] logits;
/// channel 1 = panel, channel 2 = text). Returns cleaned panels plus optional RTL hint
/// inferred from vertical vs. horizontal text box aspect ratios.
fn decode_rfdetr_outputs(
    dets_dims: &[usize],
    dets: &[f32],
    labels_dims: &[usize],
    labels: &[f32],
    orig_size: (f32, f32),
    panel_threshold: f32,
    text_threshold: f32,
) -> (Vec<PanelBox>, Option<bool>) {
    if dets_dims.len() != 3 || labels_dims.len() != 3 || dets_dims[0] != 1 || labels_dims[0] != 1 {
        return (Vec::new(), None);
    }
    let num_queries = dets_dims[1].min(labels_dims[1]);
    let det_stride = dets_dims[2];
    let num_classes = labels_dims[2];
    if det_stride < 4 || num_classes < 2 {
        return (Vec::new(), None);
    }
    let Some(dets_needed) = num_queries.checked_mul(det_stride) else {
        return (Vec::new(), None);
    };
    let Some(labels_needed) = num_queries.checked_mul(num_classes) else {
        return (Vec::new(), None);
    };
    if dets.len() < dets_needed || labels.len() < labels_needed {
        return (Vec::new(), None);
    }

    let safe_w = orig_size.0.max(1.0);
    let safe_h = orig_size.1.max(1.0);
    let mut raw_panels = Vec::new();
    let mut text_wh: Vec<(f32, f32)> = Vec::new();

    for i in 0..num_queries {
        let d_off = i * det_stride;
        let l_off = i * num_classes;
        let cx = dets[d_off];
        let cy = dets[d_off + 1];
        let w = dets[d_off + 2];
        let h = dets[d_off + 3];

        let panel_score = sigmoid(labels[l_off + 1]);
        if panel_score >= panel_threshold {
            push_normalized_cxcywh(&mut raw_panels, cx, cy, w, h, 1.0, panel_score);
        }

        if num_classes > 2 {
            let text_score = sigmoid(labels[l_off + 2]);
            if text_score >= text_threshold
                && w.is_finite()
                && h.is_finite()
                && w >= 0.008
                && h >= 0.008
            {
                // CONSTRAINT: Restore pixel aspect ratio because RF-DETR stretches input to 576x576 square.
                text_wh.push((w * safe_w, h * safe_h));
            }
        }
    }

    let cleaned = cleanup_detr_panels(raw_panels);
    let suggested_rtl = infer_suggested_rtl(&text_wh);
    (cleaned, suggested_rtl)
}

fn infer_suggested_rtl(text_boxes: &[(f32, f32)]) -> Option<bool> {
    let mut vert_weight = 0.0f32;
    let mut horiz_weight = 0.0f32;
    let mut clear_votes = 0usize;
    for &(w, h) in text_boxes {
        if w <= 1e-4 || h <= 1e-4 {
            continue;
        }
        let area = (w * h).sqrt();
        let ratio = h / w;
        if ratio >= 1.35 {
            vert_weight += area;
            clear_votes += 1;
        } else if ratio <= (1.0 / 1.35) {
            horiz_weight += area;
            clear_votes += 1;
        }
    }
    let total = vert_weight + horiz_weight;
    if clear_votes < 2 || total <= 1e-5 {
        return None;
    }
    if vert_weight / total >= 0.65 {
        Some(true)
    } else if horiz_weight / total >= 0.65 {
        Some(false)
    } else {
        None
    }
}

fn box_area(b: &[f32; 4]) -> f32 {
    (b[2] - b[0]).max(0.0) * (b[3] - b[1]).max(0.0)
}

fn intersection_area(a: &[f32; 4], b: &[f32; 4]) -> f32 {
    let iw = (a[2].min(b[2]) - a[0].max(b[0])).max(0.0);
    let ih = (a[3].min(b[3]) - a[1].max(b[1])).max(0.0);
    iw * ih
}

fn cleanup_detr_panels(mut boxes: Vec<PanelBox>) -> Vec<PanelBox> {
    boxes.sort_by(|a, b| {
        b.confidence
            .partial_cmp(&a.confidence)
            .unwrap_or(std::cmp::Ordering::Equal)
    });
    let mut kept: Vec<PanelBox> = Vec::new();
    for cand in boxes {
        let cand_area = box_area(&cand.bbox);
        if cand_area < 0.008 {
            continue;
        }
        let redundant = kept.iter().any(|k| {
            if iou(&k.bbox, &cand.bbox) >= 0.72 {
                return true;
            }
            let inter = intersection_area(&k.bbox, &cand.bbox);
            let k_area = box_area(&k.bbox).max(1e-6);
            let contained_in_k = inter / cand_area.max(1e-6);
            // Drop tiny fragments or near-identical duplicates contained in a stronger panel
            contained_in_k >= 0.88 && (cand_area / k_area < 0.12 || cand_area / k_area > 0.82)
        });
        if !redundant {
            kept.push(cand);
        }
    }
    kept
}

fn push_normalized_cxcywh(
    out: &mut Vec<PanelBox>,
    cx: f32,
    cy: f32,
    w: f32,
    h: f32,
    scale: f32,
    confidence: f32,
) {
    if !cx.is_finite() || !cy.is_finite() || !w.is_finite() || !h.is_finite() {
        return;
    }
    let denom = if cx > 2.0 || cy > 2.0 || w > 2.0 || h > 2.0 {
        scale
    } else {
        1.0
    };
    let ncx = cx / denom;
    let ncy = cy / denom;
    let nw = w / denom;
    let nh = h / denom;
    let x1 = (ncx - nw * 0.5).clamp(0.0, 1.0);
    let y1 = (ncy - nh * 0.5).clamp(0.0, 1.0);
    let x2 = (ncx + nw * 0.5).clamp(0.0, 1.0);
    let y2 = (ncy + nh * 0.5).clamp(0.0, 1.0);
    if (x2 - x1) >= 0.06 && (y2 - y1) >= 0.05 {
        out.push(PanelBox {
            index: 0,
            bbox: [x1, y1, x2, y2],
            confidence,
        });
    }
}

fn iou(a: &[f32; 4], b: &[f32; 4]) -> f32 {
    let ix1 = a[0].max(b[0]);
    let iy1 = a[1].max(b[1]);
    let ix2 = a[2].min(b[2]);
    let iy2 = a[3].min(b[3]);
    let iw = (ix2 - ix1).max(0.0);
    let ih = (iy2 - iy1).max(0.0);
    let inter = iw * ih;
    if inter <= 0.0 {
        return 0.0;
    }
    let area_a = (a[2] - a[0]).max(0.0) * (a[3] - a[1]).max(0.0);
    let area_b = (b[2] - b[0]).max(0.0) * (b[3] - b[1]).max(0.0);
    let denom = area_a + area_b - inter;
    if denom <= 1e-6 {
        0.0
    } else {
        inter / denom
    }
}

fn nms_panels(mut boxes: Vec<PanelBox>, iou_threshold: f32) -> Vec<PanelBox> {
    boxes.sort_by(|a, b| {
        b.confidence
            .partial_cmp(&a.confidence)
            .unwrap_or(std::cmp::Ordering::Equal)
    });
    let mut kept: Vec<PanelBox> = Vec::new();
    for candidate in boxes {
        if kept.iter().all(|k| iou(&k.bbox, &candidate.bbox) < iou_threshold) {
            kept.push(candidate);
        }
    }
    kept
}

/// Deterministic recursive X-Y gutter projection panel detector.
/// Handles both light (white) and dark (black) manga page gutters without external weights.
pub fn detect_panels_classic(rgb: &RgbImage, max_side: u32) -> Vec<PanelBox> {
    let (orig_w, orig_h) = rgb.dimensions();
    if orig_w < 32 || orig_h < 32 {
        return vec![PanelBox {
            index: 0,
            bbox: [0.0, 0.0, 1.0, 1.0],
            confidence: 1.0,
        }];
    }

    let capped_side = max_side.clamp(256, 1600);
    let scale = (capped_side as f32 / orig_w.max(orig_h) as f32).min(1.0);
    let w = ((orig_w as f32 * scale).round() as usize).max(32);
    let h = ((orig_h as f32 * scale).round() as usize).max(32);

    // Build grayscale buffer via fast nearest sampling
    let mut gray = vec![0u8; w * h];
    let raw = rgb.as_raw();
    for y in 0..h {
        let sy = ((y as u64 * orig_h as u64) / h as u64).min(orig_h as u64 - 1) as usize;
        for x in 0..w {
            let sx = ((x as u64 * orig_w as u64) / w as u64).min(orig_w as u64 - 1) as usize;
            let idx = (sy * orig_w as usize + sx) * 3;
            let luma = (77u32 * raw[idx] as u32
                + 150u32 * raw[idx + 1] as u32
                + 29u32 * raw[idx + 2] as u32)
                >> 8;
            gray[y * w + x] = luma as u8;
        }
    }

    let bg_luma = estimate_background_luma(&gray, w, h);

    // First attempt background flood-fill + connected-component contour detection
    // so diagonal, staggered, and L-shaped panels are segmented without full-span gutters.
    let contour_rects = detect_panels_by_contours(&gray, w, h, bg_luma);
    let rects = if (2..=14).contains(&contour_rects.len()) {
        contour_rects
    } else {
        let trimmed = trim_margins(&gray, w, h, bg_luma, RectPx { x1: 0, y1: 0, x2: w, y2: h });
        let mut proj = Vec::new();
        split_recursive(&gray, w, h, bg_luma, trimmed, 0, &mut proj);
        proj
    };

    if rects.is_empty() {
        return vec![PanelBox {
            index: 0,
            bbox: [0.0, 0.0, 1.0, 1.0],
            confidence: 1.0,
        }];
    }

    rects
        .into_iter()
        .map(|r| PanelBox {
            index: 0,
            bbox: [
                (r.x1 as f32 / w as f32).clamp(0.0, 1.0),
                (r.y1 as f32 / h as f32).clamp(0.0, 1.0),
                (r.x2 as f32 / w as f32).clamp(0.0, 1.0),
                (r.y2 as f32 / h as f32).clamp(0.0, 1.0),
            ],
            confidence: 0.9,
        })
        .collect()
}

fn detect_panels_by_contours(gray: &[u8], w: usize, h: usize, bg_luma: u8) -> Vec<RectPx> {
    let total = w * h;
    let mut is_outer_bg = vec![false; total];
    let mut queue: VecDeque<usize> = VecDeque::new();

    let try_seed = |idx: usize, is_outer_bg: &mut [bool], queue: &mut VecDeque<usize>| {
        if !is_outer_bg[idx] && is_bg_pixel(gray[idx], bg_luma) {
            is_outer_bg[idx] = true;
            queue.push_back(idx);
        }
    };

    for x in 0..w {
        try_seed(x, &mut is_outer_bg, &mut queue);
        try_seed((h - 1) * w + x, &mut is_outer_bg, &mut queue);
    }
    for y in 0..h {
        try_seed(y * w, &mut is_outer_bg, &mut queue);
        try_seed(y * w + (w - 1), &mut is_outer_bg, &mut queue);
    }

    while let Some(idx) = queue.pop_front() {
        let x = idx % w;
        let y = idx / w;
        if x > 0 {
            try_seed(idx - 1, &mut is_outer_bg, &mut queue);
        }
        if x + 1 < w {
            try_seed(idx + 1, &mut is_outer_bg, &mut queue);
        }
        if y > 0 {
            try_seed(idx - w, &mut is_outer_bg, &mut queue);
        }
        if y + 1 < h {
            try_seed(idx + w, &mut is_outer_bg, &mut queue);
        }
    }

    let mut visited = vec![false; total];
    let min_w = (w * 11 / 100).max(18);
    let min_h = (h * 8 / 100).max(18);
    let min_area = (total * 12 / 1000).max(min_w * min_h / 2);
    let mut rects: Vec<RectPx> = Vec::new();

    for start in 0..total {
        if is_outer_bg[start] || visited[start] {
            continue;
        }
        visited[start] = true;
        queue.push_back(start);
        let mut min_x = start % w;
        let mut max_x = min_x;
        let mut min_y = start / w;
        let mut max_y = min_y;
        let mut count = 0usize;

        while let Some(idx) = queue.pop_front() {
            count += 1;
            let x = idx % w;
            let y = idx / w;
            min_x = min_x.min(x);
            max_x = max_x.max(x);
            min_y = min_y.min(y);
            max_y = max_y.max(y);

            if x > 0 {
                let n = idx - 1;
                if !is_outer_bg[n] && !visited[n] {
                    visited[n] = true;
                    queue.push_back(n);
                }
            }
            if x + 1 < w {
                let n = idx + 1;
                if !is_outer_bg[n] && !visited[n] {
                    visited[n] = true;
                    queue.push_back(n);
                }
            }
            if y > 0 {
                let n = idx - w;
                if !is_outer_bg[n] && !visited[n] {
                    visited[n] = true;
                    queue.push_back(n);
                }
            }
            if y + 1 < h {
                let n = idx + w;
                if !is_outer_bg[n] && !visited[n] {
                    visited[n] = true;
                    queue.push_back(n);
                }
            }
        }

        let rect = RectPx {
            x1: min_x,
            y1: min_y,
            x2: (max_x + 1).min(w),
            y2: (max_y + 1).min(h),
        };
        if rect.width() >= min_w && rect.height() >= min_h && count >= min_area {
            rects.push(rect);
        }
    }

    // Merge heavily overlapping bounding boxes (e.g. diagonal frame overlap or spillover bubbles)
    let mut merged: Vec<RectPx> = Vec::new();
    for r in rects {
        if let Some(existing) = merged.iter_mut().find(|m| rects_heavily_overlap(**m, r)) {
            existing.x1 = existing.x1.min(r.x1);
            existing.y1 = existing.y1.min(r.y1);
            existing.x2 = existing.x2.max(r.x2);
            existing.y2 = existing.y2.max(r.y2);
        } else {
            merged.push(r);
        }
    }
    merged
}

fn rects_heavily_overlap(a: RectPx, b: RectPx) -> bool {
    let ix1 = a.x1.max(b.x1);
    let iy1 = a.y1.max(b.y1);
    let ix2 = a.x2.min(b.x2);
    let iy2 = a.y2.min(b.y2);
    if ix2 <= ix1 || iy2 <= iy1 {
        return false;
    }
    let inter = (ix2 - ix1) * (iy2 - iy1);
    let area_a = (a.width() * a.height()).max(1);
    let area_b = (b.width() * b.height()).max(1);
    let min_area = area_a.min(area_b);
    inter * 100 >= min_area * 65
}

#[derive(Clone, Copy, Debug)]
struct RectPx {
    x1: usize,
    y1: usize,
    x2: usize,
    y2: usize,
}

impl RectPx {
    fn width(self) -> usize {
        self.x2.saturating_sub(self.x1)
    }
    fn height(self) -> usize {
        self.y2.saturating_sub(self.y1)
    }
}

fn estimate_background_luma(gray: &[u8], w: usize, h: usize) -> u8 {
    let mut border_samples = Vec::with_capacity(2 * (w + h));
    for x in 0..w {
        border_samples.push(gray[x]);
        border_samples.push(gray[(h - 1) * w + x]);
    }
    for y in 0..h {
        border_samples.push(gray[y * w]);
        border_samples.push(gray[y * w + (w - 1)]);
    }
    border_samples.sort_unstable();
    let median = border_samples[border_samples.len() / 2];
    if median >= 180 {
        250
    } else if median <= 75 {
        12
    } else {
        median
    }
}

fn is_bg_pixel(luma: u8, bg_luma: u8) -> bool {
    luma.abs_diff(bg_luma) <= 28
}

fn row_is_gutter(gray: &[u8], stride: usize, rect: RectPx, y: usize, bg_luma: u8) -> bool {
    let rw = rect.width();
    if rw == 0 {
        return true;
    }
    let row_start = y * stride;
    let mut bg_count = 0usize;
    for x in rect.x1..rect.x2 {
        if is_bg_pixel(gray[row_start + x], bg_luma) {
            bg_count += 1;
        }
    }
    bg_count * 100 >= rw * 94
}

fn col_is_gutter(gray: &[u8], stride: usize, rect: RectPx, x: usize, bg_luma: u8) -> bool {
    let rh = rect.height();
    if rh == 0 {
        return true;
    }
    let mut bg_count = 0usize;
    for y in rect.y1..rect.y2 {
        if is_bg_pixel(gray[y * stride + x], bg_luma) {
            bg_count += 1;
        }
    }
    bg_count * 100 >= rh * 94
}

fn trim_margins(gray: &[u8], w: usize, h: usize, bg_luma: u8, rect: RectPx) -> RectPx {
    let mut x1 = rect.x1;
    let mut x2 = rect.x2;
    let mut y1 = rect.y1;
    let mut y2 = rect.y2;

    while y1 < y2 && row_is_gutter(gray, w, RectPx { x1, y1, x2, y2 }, y1, bg_luma) {
        y1 += 1;
    }
    while y2 > y1 && row_is_gutter(gray, w, RectPx { x1, y1, x2, y2 }, y2 - 1, bg_luma) {
        y2 -= 1;
    }
    while x1 < x2 && col_is_gutter(gray, w, RectPx { x1, y1, x2, y2 }, x1, bg_luma) {
        x1 += 1;
    }
    while x2 > x1 && col_is_gutter(gray, w, RectPx { x1, y1, x2, y2 }, x2 - 1, bg_luma) {
        x2 -= 1;
    }

    if x2 <= x1 + 4 || y2 <= y1 + 4 {
        rect
    } else {
        RectPx {
            x1: x1.min(w),
            y1: y1.min(h),
            x2: x2.min(w),
            y2: y2.min(h),
        }
    }
}

fn find_gutter_runs(flags: &[bool], min_run: usize) -> Vec<(usize, usize)> {
    let mut runs = Vec::new();
    let mut i = 0;
    while i < flags.len() {
        if flags[i] {
            let start = i;
            while i < flags.len() && flags[i] {
                i += 1;
            }
            if i - start >= min_run {
                runs.push((start, i));
            }
        } else {
            i += 1;
        }
    }
    runs
}

fn split_recursive(
    gray: &[u8],
    page_w: usize,
    page_h: usize,
    bg_luma: u8,
    rect: RectPx,
    depth: usize,
    out: &mut Vec<RectPx>,
) {
    let trimmed = trim_margins(gray, page_w, page_h, bg_luma, rect);
    let min_w = (page_w * 12 / 100).max(20);
    let min_h = (page_h * 9 / 100).max(20);
    if depth >= 5 || (trimmed.width() < min_w * 2 && trimmed.height() < min_h * 2) {
        if trimmed.width() >= min_w && trimmed.height() >= min_h {
            out.push(trimmed);
        }
        return;
    }

    let min_gutter_h = (page_h / 180).max(3);
    let min_gutter_w = (page_w / 180).max(3);

    // Check horizontal cuts (split into rows)
    let row_flags: Vec<bool> = (trimmed.y1..trimmed.y2)
        .map(|y| row_is_gutter(gray, page_w, trimmed, y, bg_luma))
        .collect();
    let h_runs = find_gutter_runs(&row_flags, min_gutter_h);
    let h_segments = build_segments(trimmed.y1, trimmed.y2, &h_runs, min_h);

    // Check vertical cuts (split into columns)
    let col_flags: Vec<bool> = (trimmed.x1..trimmed.x2)
        .map(|x| col_is_gutter(gray, page_w, trimmed, x, bg_luma))
        .collect();
    let v_runs = find_gutter_runs(&col_flags, min_gutter_w);
    let v_segments = build_segments(trimmed.x1, trimmed.x2, &v_runs, min_w);

    // Prefer horizontal cuts first (standard manga tier layout), unless only vertical cuts exist
    if h_segments.len() >= 2 {
        for (sy1, sy2) in h_segments {
            split_recursive(
                gray,
                page_w,
                page_h,
                bg_luma,
                RectPx {
                    x1: trimmed.x1,
                    y1: sy1,
                    x2: trimmed.x2,
                    y2: sy2,
                },
                depth + 1,
                out,
            );
        }
    } else if v_segments.len() >= 2 {
        for (sx1, sx2) in v_segments {
            split_recursive(
                gray,
                page_w,
                page_h,
                bg_luma,
                RectPx {
                    x1: sx1,
                    y1: trimmed.y1,
                    x2: sx2,
                    y2: trimmed.y2,
                },
                depth + 1,
                out,
            );
        }
    } else if trimmed.width() >= min_w && trimmed.height() >= min_h {
        out.push(trimmed);
    }
}

fn build_segments(
    start: usize,
    end: usize,
    runs: &[(usize, usize)],
    min_seg: usize,
) -> Vec<(usize, usize)> {
    let mut segs = Vec::new();
    let mut cursor = start;
    for &(rs, re) in runs {
        let abs_s = start + rs;
        let abs_e = start + re;
        if abs_s > cursor && abs_s - cursor >= min_seg {
            segs.push((cursor, abs_s));
        }
        cursor = abs_e;
    }
    if end > cursor && end - cursor >= min_seg {
        segs.push((cursor, end));
    }
    segs
}

/// Reading-order sort for manga panels (RTL or LTR) using Recursive XY-Cut / BSP
/// with topological blockage fallback for interlocking layouts.
pub fn sort_panels_reading_order(panels: &mut Vec<PanelBox>, rtl: bool) {
    let n = panels.len();
    if n <= 1 {
        if let Some(p) = panels.first_mut() {
            p.index = 0;
        }
        return;
    }

    let indices: Vec<usize> = (0..n).collect();
    let mut order = Vec::with_capacity(n);
    xy_cut_sort(panels, &indices, rtl, &mut order);

    let original = std::mem::take(panels);
    for (seq, idx) in order.into_iter().enumerate() {
        let mut p = original[idx].clone();
        p.index = seq;
        panels.push(p);
    }
}

fn xy_cut_sort(panels: &[PanelBox], subset: &[usize], rtl: bool, out: &mut Vec<usize>) {
    if subset.len() <= 1 {
        out.extend_from_slice(subset);
        return;
    }

    const TOL: f32 = 0.025;

    // 1. Try horizontal cut (top-to-bottom rows)
    if let Some((top, bottom)) = find_best_axis_cut(panels, subset, true, TOL) {
        xy_cut_sort(panels, &top, rtl, out);
        xy_cut_sort(panels, &bottom, rtl, out);
        return;
    }

    // 2. Try vertical cut (right-to-left for RTL manga, left-to-right for LTR)
    if let Some((left, right)) = find_best_axis_cut(panels, subset, false, TOL) {
        if rtl {
            xy_cut_sort(panels, &right, rtl, out);
            xy_cut_sort(panels, &left, rtl, out);
        } else {
            xy_cut_sort(panels, &left, rtl, out);
            xy_cut_sort(panels, &right, rtl, out);
        }
        return;
    }

    // 3. Interlocking / staggered fallback: topological blockage sort
    let topo = topological_sort_subset(panels, subset, rtl);
    out.extend(topo);
}

fn find_best_axis_cut(
    panels: &[PanelBox],
    subset: &[usize],
    horizontal: bool,
    tol: f32,
) -> Option<(Vec<usize>, Vec<usize>)> {
    let mut intervals: Vec<(f32, f32, usize)> = subset
        .iter()
        .map(|&idx| {
            let b = panels[idx].bbox;
            if horizontal {
                (b[1], b[3], idx)
            } else {
                (b[0], b[2], idx)
            }
        })
        .collect();
    intervals.sort_by(|a, b| a.0.partial_cmp(&b.0).unwrap_or(std::cmp::Ordering::Equal));

    let mut running_max_end = intervals[0].1;
    let mut best_gap = f32::NEG_INFINITY;
    let mut best_split_idx: Option<usize> = None;

    for (i, &(start, end, _)) in intervals.iter().enumerate().skip(1) {
        let gap = start - running_max_end;
        if gap >= -tol && gap > best_gap {
            best_gap = gap;
            best_split_idx = Some(i);
        }
        if end > running_max_end {
            running_max_end = end;
        }
    }

    let split = best_split_idx?;
    let first: Vec<usize> = intervals[..split].iter().map(|t| t.2).collect();
    let second: Vec<usize> = intervals[split..].iter().map(|t| t.2).collect();
    if first.is_empty() || second.is_empty() {
        None
    } else {
        Some((first, second))
    }
}

fn topological_sort_subset(panels: &[PanelBox], subset: &[usize], rtl: bool) -> Vec<usize> {
    let n = subset.len();
    let mut adj: Vec<Vec<usize>> = vec![Vec::new(); n];
    let mut indeg: Vec<usize> = vec![0; n];

    for i in 0..n {
        for j in (i + 1)..n {
            if let Some((before, after)) =
                panel_precedence(&panels[subset[i]].bbox, &panels[subset[j]].bbox, rtl)
            {
                let (u, v) = if before == 0 && after == 1 {
                    (i, j)
                } else {
                    (j, i)
                };
                adj[u].push(v);
                indeg[v] += 1;
            }
        }
    }

    let tie_key = |local_idx: usize| -> (i32, i32, i32) {
        let b = panels[subset[local_idx]].bbox;
        let row_bucket = (b[1] * 1000.0).round() as i32;
        let horiz = if rtl {
            -(b[2] * 1000.0).round() as i32
        } else {
            (b[0] * 1000.0).round() as i32
        };
        let cy = ((b[1] + b[3]) * 500.0).round() as i32;
        (row_bucket, horiz, cy)
    };

    let mut ready: Vec<usize> = (0..n).filter(|&i| indeg[i] == 0).collect();
    ready.sort_by_key(|&i| tie_key(i));
    let mut queue: VecDeque<usize> = ready.into_iter().collect();

    let mut visited = vec![false; n];
    let mut order = Vec::with_capacity(n);

    while order.len() < n {
        let u = if let Some(next) = queue.pop_front() {
            next
        } else {
            (0..n)
                .filter(|&i| !visited[i])
                .min_by_key(|&i| (indeg[i], tie_key(i)))
                .expect("at least one unvisited panel")
        };
        if visited[u] {
            continue;
        }
        visited[u] = true;
        order.push(subset[u]);

        let mut newly_ready = Vec::new();
        for &v in &adj[u] {
            if !visited[v] {
                indeg[v] = indeg[v].saturating_sub(1);
                if indeg[v] == 0 {
                    newly_ready.push(v);
                }
            }
        }
        if !newly_ready.is_empty() {
            let mut merged: Vec<usize> = queue.drain(..).chain(newly_ready).collect();
            merged.sort_by_key(|&i| tie_key(i));
            queue.extend(merged);
        }
    }
    order
}

/// Returns `Some((0, 1))` if `a` strictly precedes `b`, `Some((1, 0))` if `b` precedes `a`,
/// or `None` if neither strictly dominates.
fn panel_precedence(a: &[f32; 4], b: &[f32; 4], rtl: bool) -> Option<(usize, usize)> {
    let ah = (a[3] - a[1]).max(1e-4);
    let bh = (b[3] - b[1]).max(1e-4);
    let v_overlap = (a[3].min(b[3]) - a[1].max(b[1])).max(0.0);
    let v_ratio = v_overlap / ah.min(bh);

    // Clear vertical separation (different rows)
    if v_ratio < 0.25 {
        let acy = (a[1] + a[3]) * 0.5;
        let bcy = (b[1] + b[3]) * 0.5;
        if acy < bcy - 0.01 {
            return Some((0, 1));
        } else if bcy < acy - 0.01 {
            return Some((1, 0));
        }
    }

    // Same horizontal band -> sort by RTL or LTR
    let aw = (a[2] - a[0]).max(1e-4);
    let bw = (b[2] - b[0]).max(1e-4);
    let h_overlap = (a[2].min(b[2]) - a[0].max(b[0])).max(0.0);
    let h_ratio = h_overlap / aw.min(bw);
    if h_ratio < 0.35 {
        let acx = (a[0] + a[2]) * 0.5;
        let bcx = (b[0] + b[2]) * 0.5;
        if rtl {
            if acx > bcx + 0.01 {
                return Some((0, 1));
            } else if bcx > acx + 0.01 {
                return Some((1, 0));
            }
        } else if acx < bcx - 0.01 {
            return Some((0, 1));
        } else if bcx < acx - 0.01 {
            return Some((1, 0));
        }
    }

    None
}

#[cfg(test)]
mod tests {
    use super::*;
    use image::Rgb;

    fn make_synthetic_2x2_page(bg: u8, fg: u8) -> RgbImage {
        let mut img = RgbImage::from_pixel(400, 600, Rgb([bg, bg, bg]));
        let rects = [
            (20, 20, 185, 285),
            (215, 20, 380, 285),
            (20, 315, 185, 580),
            (215, 315, 380, 580),
        ];
        for (x1, y1, x2, y2) in rects {
            for y in y1..y2 {
                for x in x1..x2 {
                    img.put_pixel(x, y, Rgb([fg, fg, fg]));
                }
            }
        }
        img
    }

    #[test]
    fn classic_detector_finds_four_panels_on_white_and_dark_gutters() {
        let white_page = make_synthetic_2x2_page(252, 40);
        let mut panels_rtl = detect_panels_classic(&white_page, 1024);
        assert_eq!(panels_rtl.len(), 4);
        sort_panels_reading_order(&mut panels_rtl, true);
        // RTL: top-right, top-left, bottom-right, bottom-left
        assert!(panels_rtl[0].bbox[0] > 0.45 && panels_rtl[0].bbox[1] < 0.1);
        assert!(panels_rtl[1].bbox[0] < 0.15 && panels_rtl[1].bbox[1] < 0.1);
        assert!(panels_rtl[2].bbox[0] > 0.45 && panels_rtl[2].bbox[1] > 0.45);
        assert!(panels_rtl[3].bbox[0] < 0.15 && panels_rtl[3].bbox[1] > 0.45);

        let dark_page = make_synthetic_2x2_page(10, 220);
        let mut panels_ltr = detect_panels_classic(&dark_page, 1024);
        assert_eq!(panels_ltr.len(), 4);
        sort_panels_reading_order(&mut panels_ltr, false);
        // LTR: top-left, top-right, bottom-left, bottom-right
        assert!(panels_ltr[0].bbox[0] < 0.15 && panels_ltr[0].bbox[1] < 0.1);
        assert!(panels_ltr[1].bbox[0] > 0.45 && panels_ltr[1].bbox[1] < 0.1);
        assert!(panels_ltr[2].bbox[0] < 0.15 && panels_ltr[2].bbox[1] > 0.45);
        assert!(panels_ltr[3].bbox[0] > 0.45 && panels_ltr[3].bbox[1] > 0.45);
    }

    #[test]
    fn classic_detector_returns_single_full_panel_for_splash_page() {
        let splash = RgbImage::from_pixel(400, 600, Rgb([120, 120, 120]));
        let panels = detect_panels_classic(&splash, 1024);
        assert_eq!(panels.len(), 1);
        assert_eq!(panels[0].bbox, [0.0, 0.0, 1.0, 1.0]);
    }

    #[test]
    fn topological_sort_handles_tall_right_panel_in_rtl() {
        // Right tall panel (0.55..0.95, 0.05..0.95), left-top (0.05..0.50, 0.05..0.45), left-bottom (0.05..0.50, 0.50..0.95)
        let mut panels = vec![
            PanelBox { index: 0, bbox: [0.05, 0.50, 0.50, 0.95], confidence: 0.9 },
            PanelBox { index: 1, bbox: [0.05, 0.05, 0.50, 0.45], confidence: 0.9 },
            PanelBox { index: 2, bbox: [0.55, 0.05, 0.95, 0.95], confidence: 0.9 },
        ];
        sort_panels_reading_order(&mut panels, true);
        assert_eq!(panels[0].bbox, [0.55, 0.05, 0.95, 0.95]);
        assert_eq!(panels[1].bbox, [0.05, 0.05, 0.50, 0.45]);
        assert_eq!(panels[2].bbox, [0.05, 0.50, 0.50, 0.95]);
        assert_eq!(panels.iter().map(|p| p.index).collect::<Vec<_>>(), vec![0, 1, 2]);
    }

    #[test]
    fn xy_cut_handles_yonkoma_two_column_rtl() {
        // 4-koma layout: right column (top -> bottom), then left column (top -> bottom)
        let mut panels = vec![
            PanelBox { index: 0, bbox: [0.05, 0.52, 0.46, 0.95], confidence: 0.9 },
            PanelBox { index: 1, bbox: [0.05, 0.05, 0.46, 0.48], confidence: 0.9 },
            PanelBox { index: 2, bbox: [0.54, 0.52, 0.95, 0.95], confidence: 0.9 },
            PanelBox { index: 3, bbox: [0.54, 0.05, 0.95, 0.48], confidence: 0.9 },
        ];
        // Make columns have offset horizontal split so vertical cut is cleanly preferred
        panels[0].bbox = [0.05, 0.55, 0.46, 0.95];
        panels[1].bbox = [0.05, 0.05, 0.46, 0.50];
        panels[2].bbox = [0.54, 0.45, 0.95, 0.95];
        panels[3].bbox = [0.54, 0.05, 0.95, 0.40];
        sort_panels_reading_order(&mut panels, true);
        assert_eq!(panels[0].bbox, [0.54, 0.05, 0.95, 0.40]);
        assert_eq!(panels[1].bbox, [0.54, 0.45, 0.95, 0.95]);
        assert_eq!(panels[2].bbox, [0.05, 0.05, 0.46, 0.50]);
        assert_eq!(panels[3].bbox, [0.05, 0.55, 0.46, 0.95]);
    }

    #[test]
    fn rfdetr_decoder_extracts_panels_and_infers_rtl_from_vertical_text() {
        // 4 queries: 2 panels + 2 vertical text boxes
        let dets = vec![
            0.75, 0.25, 0.40, 0.40, // panel 1
            0.25, 0.75, 0.40, 0.40, // panel 2
            0.70, 0.20, 0.04, 0.14, // vertical text 1
            0.20, 0.70, 0.03, 0.12, // vertical text 2
        ];
        // labels [1, 4, 5]: class 1 = panel, class 2 = text
        let labels = vec![
            -5.0, 2.0, -5.0, -5.0, -5.0,
            -5.0, 1.5, -5.0, -5.0, -5.0,
            -5.0, -5.0, 2.5, -5.0, -5.0,
            -5.0, -5.0, 2.0, -5.0, -5.0,
        ];
        let (panels, suggested_rtl) = decode_rfdetr_outputs(
            &[1, 4, 4],
            &dets,
            &[1, 4, 5],
            &labels,
            (800.0, 1200.0),
            0.40,
            0.50,
        );
        assert_eq!(panels.len(), 2);
        assert_eq!(suggested_rtl, Some(true));

        // On a 2:3 vertical page (800x1200), a bubble with normalized w=0.10, h=0.12 has
        // normalized ratio 1.20 (< 1.35) but true pixel ratio 144/80 = 1.80 (>= 1.35 -> RTL).
        let portrait_dets = vec![
            0.70, 0.25, 0.10, 0.12,
            0.30, 0.70, 0.10, 0.12,
        ];
        let portrait_labels = vec![
            -5.0, -5.0, 2.5, -5.0, -5.0,
            -5.0, -5.0, 2.5, -5.0, -5.0,
        ];
        let (_, portrait_rtl) = decode_rfdetr_outputs(
            &[1, 2, 4],
            &portrait_dets,
            &[1, 2, 5],
            &portrait_labels,
            (800.0, 1200.0),
            0.40,
            0.50,
        );
        assert_eq!(portrait_rtl, Some(true));
    }
}
