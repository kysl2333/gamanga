use std::collections::{HashMap, HashSet, VecDeque};

// CONSTRAINT: PyTorch Real-CUGAN exports crop skip connections via F.pad(..., (-p, -p, -p, -p)).
// DirectML DML_PADDING_OPERATOR_DESC only accepts unsigned padding counts, so negative Pad nodes
// silently corrupt skip tensors into flat grey-pink output. Rewriting negative Pad nodes to
// equivalent ONNX Slice(starts=[-top, -left], ends=[bottom, right], axes=[2, 3]) and optionally
// converting FP32 weights/internal ops to IEEE-754 FP16 (with FP32 boundary Casts) in a single
// in-memory pass preserves exact upstream file SHA-256 while cutting DirectML iGPU VRAM & latency.

const ONNX_DTYPE_FLOAT: u64 = 1;
const ONNX_DTYPE_FLOAT16: u64 = 10;

fn f32_to_f16_bits(v: f32) -> u16 {
    let bits = v.to_bits();
    let sign = ((bits >> 16) & 0x8000) as u16;
    let exp = ((bits >> 23) & 0xff) as i32;
    let mant = bits & 0x007f_ffff;
    if exp == 255 {
        return if mant != 0 { sign | 0x7e00 } else { sign | 0x7c00 };
    }
    let half_exp = exp - 112;
    if half_exp >= 31 {
        // Clamp finite overflow to max finite FP16 (65504.0) so weights/constants never become Inf.
        return sign | 0x7bff;
    }
    if half_exp <= 0 {
        if half_exp < -10 {
            return sign;
        }
        let full_mant = mant | 0x0080_0000;
        let shift = (14 - half_exp) as u32;
        let half_mant = full_mant >> shift;
        let rem_mask = (1u32 << shift) - 1;
        let half_way = 1u32 << (shift - 1);
        let rem = full_mant & rem_mask;
        let rounded = if rem > half_way || (rem == half_way && (half_mant & 1) != 0) {
            half_mant + 1
        } else {
            half_mant
        };
        return sign | (rounded as u16);
    }
    let round_bit = (mant >> 12) & 1;
    let sticky = (mant & 0x0fff) != 0;
    let mut half_mant = (mant >> 13) as u16;
    if round_bit != 0 && (sticky || (half_mant & 1) != 0) {
        half_mant += 1;
        if half_mant == 0x0400 {
            let next_exp = half_exp + 1;
            return if next_exp >= 31 {
                sign | 0x7bff
            } else {
                sign | ((next_exp as u16) << 10)
            };
        }
    }
    sign | ((half_exp as u16) << 10) | half_mant
}

fn convert_tensor_proto_f32_to_f16(tb: &[u8]) -> Option<Vec<u8>> {
    let fields = iter_fields(tb);
    let dtype = fields
        .iter()
        .find(|f| f.field_num == 2 && f.wire_type == 0)
        .map(|f| f.varint)?;
    if dtype != ONNX_DTYPE_FLOAT {
        return None;
    }
    let mut f16_raw = Vec::with_capacity(tb.len() / 2);
    for f in &fields {
        match (f.field_num, f.wire_type) {
            (9, 2) | (4, 2) => {
                f16_raw.reserve(f.bytes.len() / 2);
                for chunk in f.bytes.as_chunks::<4>().0 {
                    f16_raw.extend_from_slice(
                        &f32_to_f16_bits(f32::from_le_bytes(*chunk)).to_le_bytes(),
                    );
                }
            }
            (4, 5) => {
                if let Ok(arr) = <[u8; 4]>::try_from(f.bytes) {
                    f16_raw.extend_from_slice(
                        &f32_to_f16_bits(f32::from_le_bytes(arr)).to_le_bytes(),
                    );
                }
            }
            _ => {}
        }
    }
    let mut out = Vec::with_capacity(tb.len() / 2 + 32);
    for f in &fields {
        match (f.field_num, f.wire_type) {
            (2, 0) => encode_varint_field(2, ONNX_DTYPE_FLOAT16, &mut out),
            (4, _) | (9, _) => {}
            _ => out.extend_from_slice(f.raw),
        }
    }
    encode_len_field(9, &f16_raw, &mut out);
    Some(out)
}

fn make_cast_node(name: &str, input: &str, output: &str, to_dtype: u64) -> Vec<u8> {
    let mut attr = Vec::new();
    encode_len_field(1, b"to", &mut attr);
    encode_varint_field(3, to_dtype, &mut attr);
    encode_varint_field(20, 2, &mut attr); // INT

    let mut node = Vec::new();
    encode_len_field(1, input.as_bytes(), &mut node);
    encode_len_field(2, output.as_bytes(), &mut node);
    encode_len_field(3, name.as_bytes(), &mut node);
    encode_len_field(4, b"Cast", &mut node);
    encode_len_field(5, &attr, &mut node);
    node
}

fn parse_float_value_info_name(vi: &[u8]) -> Option<String> {
    let mut name = String::new();
    let mut elem_type = 0u64;
    for f in iter_fields(vi) {
        match (f.field_num, f.wire_type) {
            (1, 2) => name = String::from_utf8_lossy(f.bytes).into_owned(),
            (2, 2) => {
                for tf in iter_fields(f.bytes) {
                    if tf.field_num == 1 && tf.wire_type == 2 {
                        for ttf in iter_fields(tf.bytes) {
                            if ttf.field_num == 1 && ttf.wire_type == 0 {
                                elem_type = ttf.varint;
                            }
                        }
                    }
                }
            }
            _ => {}
        }
    }
    if !name.is_empty() && elem_type == ONNX_DTYPE_FLOAT {
        Some(name)
    } else {
        None
    }
}

fn rewrite_node_for_fp16(
    node_bytes: &[u8],
    is_const_op: bool,
    in_name: &str,
    in_fp16: &str,
    out_name: &str,
    out_fp16: &str,
) -> Vec<u8> {
    let mut out = Vec::with_capacity(node_bytes.len());
    for nf in iter_fields(node_bytes) {
        match (nf.field_num, nf.wire_type) {
            (1, 2) if nf.bytes == in_name.as_bytes() => {
                encode_len_field(1, in_fp16.as_bytes(), &mut out);
            }
            (2, 2) if nf.bytes == out_name.as_bytes() => {
                encode_len_field(2, out_fp16.as_bytes(), &mut out);
            }
            (5, 2) if is_const_op => {
                let mut attr_changed = false;
                let mut attr_out = Vec::with_capacity(nf.bytes.len());
                for af in iter_fields(nf.bytes) {
                    if af.field_num == 5 && af.wire_type == 2 {
                        if let Some(f16_tp) = convert_tensor_proto_f32_to_f16(af.bytes) {
                            encode_len_field(5, &f16_tp, &mut attr_out);
                            attr_changed = true;
                            continue;
                        }
                    }
                    attr_out.extend_from_slice(af.raw);
                }
                if attr_changed {
                    encode_len_field(5, &attr_out, &mut out);
                } else {
                    out.extend_from_slice(nf.raw);
                }
            }
            _ => out.extend_from_slice(nf.raw),
        }
    }
    out
}

fn read_varint(buf: &[u8], mut i: usize) -> Option<(u64, usize)> {
    let mut res = 0u64;
    let mut shift = 0u32;
    while i < buf.len() && shift < 64 {
        let b = buf[i];
        i += 1;
        res |= ((b & 0x7f) as u64) << shift;
        if (b & 0x80) == 0 {
            return Some((res, i));
        }
        shift += 7;
    }
    None
}

fn encode_varint(mut v: u64, out: &mut Vec<u8>) {
    loop {
        let b = (v & 0x7f) as u8;
        v >>= 7;
        if v != 0 {
            out.push(b | 0x80);
        } else {
            out.push(b);
            break;
        }
    }
}

fn encode_len_field(field_num: u64, payload: &[u8], out: &mut Vec<u8>) {
    encode_varint((field_num << 3) | 2, out);
    encode_varint(payload.len() as u64, out);
    out.extend_from_slice(payload);
}

fn encode_varint_field(field_num: u64, val: u64, out: &mut Vec<u8>) {
    encode_varint(field_num << 3, out);
    encode_varint(val, out);
}

struct ProtoField<'a> {
    field_num: u64,
    wire_type: u64,
    varint: u64,
    bytes: &'a [u8],
    raw: &'a [u8],
}

fn iter_fields(buf: &[u8]) -> Vec<ProtoField<'_>> {
    let mut out = Vec::new();
    let mut i = 0usize;
    while i < buf.len() {
        let start = i;
        let Some((tag, next)) = read_varint(buf, i) else {
            break;
        };
        i = next;
        let field_num = tag >> 3;
        let wire_type = tag & 7;
        match wire_type {
            0 => {
                let Some((v, next)) = read_varint(buf, i) else {
                    break;
                };
                i = next;
                out.push(ProtoField {
                    field_num,
                    wire_type,
                    varint: v,
                    bytes: &[],
                    raw: &buf[start..i],
                });
            }
            1 => {
                let Some(end) = i.checked_add(8) else {
                    break;
                };
                if end > buf.len() {
                    break;
                }
                let bytes = &buf[i..end];
                i = end;
                out.push(ProtoField {
                    field_num,
                    wire_type,
                    varint: 0,
                    bytes,
                    raw: &buf[start..i],
                });
            }
            2 => {
                let Some((len, next)) = read_varint(buf, i) else {
                    break;
                };
                let Ok(len) = usize::try_from(len) else {
                    break;
                };
                // CONSTRAINT: Must use checked_add so malformed huge varints cannot wrap around usize::MAX and panic.
                let Some(end) = next.checked_add(len) else {
                    break;
                };
                if end > buf.len() {
                    break;
                }
                let bytes = &buf[next..end];
                i = end;
                out.push(ProtoField {
                    field_num,
                    wire_type,
                    varint: 0,
                    bytes,
                    raw: &buf[start..i],
                });
            }
            5 => {
                let Some(end) = i.checked_add(4) else {
                    break;
                };
                if end > buf.len() {
                    break;
                }
                let bytes = &buf[i..end];
                i = end;
                out.push(ProtoField {
                    field_num,
                    wire_type,
                    varint: 0,
                    bytes,
                    raw: &buf[start..i],
                });
            }
            _ => break,
        }
    }
    out
}

fn decode_tensor_i64(tb: &[u8]) -> Vec<i64> {
    let mut dtype = 0u64;
    let mut raw: &[u8] = &[];
    let mut vals = Vec::new();
    for f in iter_fields(tb) {
        match (f.field_num, f.wire_type) {
            (2, 0) => dtype = f.varint,
            (7, 0) => vals.push(f.varint as i64),
            (7, 2) => {
                let mut j = 0;
                while j < f.bytes.len() {
                    let Some((v, next)) = read_varint(f.bytes, j) else {
                        break;
                    };
                    vals.push(v as i64);
                    j = next;
                }
            }
            (9, 2) => raw = f.bytes,
            _ => {}
        }
    }
    if !raw.is_empty() && dtype == 7 {
        vals.clear();
        for chunk in raw.as_chunks::<8>().0 {
            vals.push(i64::from_le_bytes(*chunk));
        }
    }
    vals
}

fn make_const_i64_node(name: &str, out_name: &str, vals: &[i64]) -> Vec<u8> {
    let mut raw = Vec::with_capacity(vals.len() * 8);
    for &v in vals {
        raw.extend_from_slice(&v.to_le_bytes());
    }
    let mut tp = Vec::new();
    encode_varint_field(1, vals.len() as u64, &mut tp);
    encode_varint_field(2, 7, &mut tp); // INT64
    encode_len_field(9, &raw, &mut tp);

    let mut attr = Vec::new();
    encode_len_field(1, b"value", &mut attr);
    encode_len_field(5, &tp, &mut attr);
    encode_varint_field(20, 4, &mut attr); // TENSOR

    let mut node = Vec::new();
    encode_len_field(2, out_name.as_bytes(), &mut node);
    encode_len_field(3, name.as_bytes(), &mut node);
    encode_len_field(4, b"Constant", &mut node);
    encode_len_field(5, &attr, &mut node);
    node
}

fn make_slice_node(name: &str, inputs: &[&str], out_name: &str) -> Vec<u8> {
    let mut node = Vec::new();
    for inp in inputs {
        encode_len_field(1, inp.as_bytes(), &mut node);
    }
    encode_len_field(2, out_name.as_bytes(), &mut node);
    encode_len_field(3, name.as_bytes(), &mut node);
    encode_len_field(4, b"Slice", &mut node);
    node
}

struct ParsedNode {
    op: String,
    name: String,
    inputs: Vec<String>,
    outputs: Vec<String>,
}

/// Prepares an ONNX model in memory for DirectML GPU execution in a single pass:
/// 1) Rewrites negative 4-element `Pad` nodes (PyTorch `F.pad` spatial crops) to `Slice`.
/// 2) When `convert_fp16` is true and the graph is a single-input/single-output FP32 graph
///    without conflicting float `Cast`/`ConstantOfShape` ops, converts FP32 initializers and
///    float `Constant` nodes to IEEE-754 FP16 with FP32 boundary `Cast` nodes.
///
/// Returns `None` when no rewrite is needed.
pub fn prepare_directml_model_bytes(data: &[u8], convert_fp16: bool) -> Option<Vec<u8>> {
    let model_fields = iter_fields(data);
    let graph_bytes = model_fields
        .iter()
        .find(|f| f.field_num == 7 && f.wire_type == 2)
        .map(|f| f.bytes)?;

    let graph_fields = iter_fields(graph_bytes);
    let mut consts: HashMap<String, Vec<i64>> = HashMap::new();
    let mut nodes: Vec<ParsedNode> = Vec::new();
    let mut has_fp16_blocker = false;
    let mut float_init_count = 0usize;
    let mut graph_inputs: Vec<Option<String>> = Vec::new();
    let mut graph_outputs: Vec<Option<String>> = Vec::new();

    for f in &graph_fields {
        match (f.field_num, f.wire_type) {
            (5, 2) => {
                if iter_fields(f.bytes)
                    .iter()
                    .any(|tf| tf.field_num == 2 && tf.wire_type == 0 && tf.varint == ONNX_DTYPE_FLOAT)
                {
                    float_init_count += 1;
                }
            }
            (11, 2) => graph_inputs.push(parse_float_value_info_name(f.bytes)),
            (12, 2) => graph_outputs.push(parse_float_value_info_name(f.bytes)),
            (1, 2) => {
                let mut op = String::new();
                let mut name = String::new();
                let mut inputs = Vec::new();
                let mut outputs = Vec::new();
                let mut tensor_bytes: Option<&[u8]> = None;
                let mut cast_to: Option<u64> = None;

                for nf in iter_fields(f.bytes) {
                    match (nf.field_num, nf.wire_type) {
                        (1, 2) => inputs.push(String::from_utf8_lossy(nf.bytes).into_owned()),
                        (2, 2) => outputs.push(String::from_utf8_lossy(nf.bytes).into_owned()),
                        (3, 2) => name = String::from_utf8_lossy(nf.bytes).into_owned(),
                        (4, 2) => op = String::from_utf8_lossy(nf.bytes).into_owned(),
                        (5, 2) => {
                            for af in iter_fields(nf.bytes) {
                                match (af.field_num, af.wire_type) {
                                    (3, 0) => cast_to = Some(af.varint),
                                    (5, 2) => tensor_bytes = Some(af.bytes),
                                    _ => {}
                                }
                            }
                        }
                        _ => {}
                    }
                }
                if op == "Constant" {
                    if let (Some(tb), Some(out0)) = (tensor_bytes, outputs.first()) {
                        let vals = decode_tensor_i64(tb);
                        if vals.len() == 4 && vals.iter().all(|&v| v < 0) {
                            consts.insert(out0.clone(), vals);
                        }
                    }
                } else if op == "Cast" && cast_to == Some(ONNX_DTYPE_FLOAT) {
                    has_fp16_blocker = true;
                } else if op == "ConstantOfShape" {
                    // CONSTRAINT: Per ONNX spec, omitted `value` attribute defaults to float32(0.0).
                    if tensor_bytes.is_none_or(|tb| {
                        iter_fields(tb).iter().any(|tf| {
                            tf.field_num == 2 && tf.wire_type == 0 && tf.varint == ONNX_DTYPE_FLOAT
                        })
                    }) {
                        has_fp16_blocker = true;
                    }
                }
                nodes.push(ParsedNode {
                    op,
                    name,
                    inputs,
                    outputs,
                });
            }
            _ => {}
        }
    }

    let fp16_io: Option<(String, String)> = if convert_fp16
        && !has_fp16_blocker
        && float_init_count > 0
        && graph_inputs.len() == 1
        && graph_outputs.len() == 1
    {
        match (graph_inputs[0].clone(), graph_outputs[0].clone()) {
            (Some(i), Some(o)) => Some((i, o)),
            _ => None,
        }
    } else {
        None
    };

    let mut neg_pads: HashMap<usize, (String, String, String, [i64; 4])> = HashMap::new();
    if !consts.is_empty() {
        let mut producers: HashMap<&str, &ParsedNode> = HashMap::new();
        for n in &nodes {
            if let Some(out0) = n.outputs.first() {
                producers.insert(out0.as_str(), n);
            }
        }
        for (node_idx, n) in nodes.iter().enumerate() {
            if n.op != "Pad" || n.inputs.len() < 2 || n.outputs.is_empty() {
                continue;
            }
            let mut seen = HashSet::new();
            let mut queue = VecDeque::new();
            queue.push_back(n.inputs[1].as_str());
            let mut found: Option<[i64; 4]> = None;
            while let Some(cur) = queue.pop_front() {
                if !seen.insert(cur) || seen.len() > 24 {
                    continue;
                }
                if let Some(v) = consts.get(cur) {
                    if v.len() == 4 {
                        found = Some([v[0], v[1], v[2], v[3]]);
                        break;
                    }
                }
                if let Some(prod) = producers.get(cur) {
                    if matches!(
                        prod.op.as_str(),
                        "Cast" | "Reshape" | "Transpose" | "Slice" | "Concat"
                    ) {
                        for inp in &prod.inputs {
                            queue.push_back(inp.as_str());
                        }
                    }
                }
            }
            if let Some(vals) = found {
                let safe_name = if n.name.is_empty() {
                    format!("__pad_{node_idx}")
                } else {
                    n.name.clone()
                };
                neg_pads.insert(
                    node_idx,
                    (safe_name, n.inputs[0].clone(), n.outputs[0].clone(), vals),
                );
            }
        }
    }

    if neg_pads.is_empty() && fp16_io.is_none() {
        return None;
    }

    let fp16_names = fp16_io.as_ref().map(|(i, o)| {
        (
            i.as_str(),
            format!("{i}__dml_fp16"),
            o.as_str(),
            format!("{o}__dml_fp16"),
        )
    });

    let graph_cap = if fp16_names.is_some() {
        graph_bytes.len() / 2
    } else {
        graph_bytes.len()
    };
    let mut new_graph = Vec::with_capacity(graph_cap + neg_pads.len() * 512 + 256);
    let mut inserted_input_cast = false;
    let mut cur_node_idx = 0usize;
    let total_nodes = nodes.len();

    for f in &graph_fields {
        match (f.field_num, f.wire_type) {
            (1, 2) => {
                if !inserted_input_cast {
                    if let Some((in_name, in_fp16, _, _)) = &fp16_names {
                        let cast_in = make_cast_node(
                            "__dml_cast_in_fp16",
                            in_name,
                            in_fp16,
                            ONNX_DTYPE_FLOAT16,
                        );
                        encode_len_field(1, &cast_in, &mut new_graph);
                    }
                    inserted_input_cast = true;
                }
                let idx = cur_node_idx;
                cur_node_idx += 1;
                if let Some((node_name, data_in, out_name, [left, right, top, bottom])) =
                    neg_pads.get(&idx)
                {
                    let eff_in = match &fp16_names {
                        Some((in_name, in_fp16, _, _)) if data_in == in_name => in_fp16.as_str(),
                        _ => data_in.as_str(),
                    };
                    let eff_out = match &fp16_names {
                        Some((_, _, g_out, out_fp16)) if out_name == g_out => out_fp16.as_str(),
                        _ => out_name.as_str(),
                    };
                    let s_out = format!("{node_name}__dml_starts");
                    let e_out = format!("{node_name}__dml_ends");
                    let a_out = format!("{node_name}__dml_axes");
                    let c_starts = make_const_i64_node(
                        &format!("{node_name}__c_starts"),
                        &s_out,
                        &[-*top, -*left],
                    );
                    let c_ends = make_const_i64_node(
                        &format!("{node_name}__c_ends"),
                        &e_out,
                        &[*bottom, *right],
                    );
                    let c_axes =
                        make_const_i64_node(&format!("{node_name}__c_axes"), &a_out, &[2, 3]);
                    let slice = make_slice_node(
                        &format!("{node_name}__slice"),
                        &[eff_in, s_out.as_str(), e_out.as_str(), a_out.as_str()],
                        eff_out,
                    );
                    encode_len_field(1, &c_starts, &mut new_graph);
                    encode_len_field(1, &c_ends, &mut new_graph);
                    encode_len_field(1, &c_axes, &mut new_graph);
                    encode_len_field(1, &slice, &mut new_graph);
                } else if let Some((in_name, in_fp16, out_name, out_fp16)) = &fp16_names {
                    let rewritten = rewrite_node_for_fp16(
                        f.bytes,
                        nodes[idx].op == "Constant",
                        in_name,
                        in_fp16,
                        out_name,
                        out_fp16,
                    );
                    encode_len_field(1, &rewritten, &mut new_graph);
                } else {
                    new_graph.extend_from_slice(f.raw);
                }
                if cur_node_idx == total_nodes {
                    if let Some((_, _, out_name, out_fp16)) = &fp16_names {
                        let cast_out = make_cast_node(
                            "__dml_cast_out_fp32",
                            out_fp16,
                            out_name,
                            ONNX_DTYPE_FLOAT,
                        );
                        encode_len_field(1, &cast_out, &mut new_graph);
                    }
                }
            }
            (5, 2) if fp16_names.is_some() => {
                if let Some(f16_init) = convert_tensor_proto_f32_to_f16(f.bytes) {
                    encode_len_field(5, &f16_init, &mut new_graph);
                } else {
                    new_graph.extend_from_slice(f.raw);
                }
            }
            (13, 2) if fp16_names.is_some() => {
                // Drop stale FP32 intermediate value_info so ORT re-infers FP16 cleanly.
            }
            _ => new_graph.extend_from_slice(f.raw),
        }
    }

    let mut new_model = Vec::with_capacity(new_graph.len() + 256);
    for f in &model_fields {
        if f.field_num == 7 && f.wire_type == 2 {
            encode_len_field(7, &new_graph, &mut new_model);
        } else {
            new_model.extend_from_slice(f.raw);
        }
    }
    Some(new_model)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rewrites_negative_pad_to_slice_and_ignores_positive_models() {
        let mut graph = Vec::new();
        let c_neg = make_const_i64_node("/c_neg", "/neg_pads", &[-20, -20, -20, -20]);
        encode_len_field(1, &c_neg, &mut graph);

        let mut pad_node = Vec::new();
        encode_len_field(1, b"/x", &mut pad_node);
        encode_len_field(1, b"/neg_pads", &mut pad_node);
        encode_len_field(2, b"/y", &mut pad_node);
        encode_len_field(3, b"/Pad_4", &mut pad_node);
        encode_len_field(4, b"Pad", &mut pad_node);
        encode_len_field(1, &pad_node, &mut graph);

        let mut model = Vec::new();
        encode_varint_field(1, 8, &mut model);
        encode_len_field(7, &graph, &mut model);

        let patched =
            prepare_directml_model_bytes(&model, false).expect("should rewrite negative Pad");
        let graph_bytes = iter_fields(&patched)
            .into_iter()
            .find(|f| f.field_num == 7 && f.wire_type == 2)
            .expect("patched model should contain graph")
            .bytes;
        let ops: Vec<String> = iter_fields(graph_bytes)
            .into_iter()
            .filter(|f| f.field_num == 1 && f.wire_type == 2)
            .filter_map(|f| {
                iter_fields(f.bytes)
                    .into_iter()
                    .find(|nf| nf.field_num == 4 && nf.wire_type == 2)
                    .map(|nf| String::from_utf8_lossy(nf.bytes).into_owned())
            })
            .collect();
        assert!(ops.iter().any(|op| op == "Slice"));
        assert!(ops.iter().all(|op| op != "Pad"));
        // Re-running on patched model should be a no-op (no negative Pad left)
        assert!(prepare_directml_model_bytes(&patched, false).is_none());
    }

    #[test]
    fn preserves_anonymous_non_pad_nodes_when_anonymous_pad_exists() {
        let mut graph = Vec::new();
        let c_neg = make_const_i64_node("", "/neg_pads", &[-4, -4, -4, -4]);
        encode_len_field(1, &c_neg, &mut graph);

        // Anonymous Conv node (empty name) must not be touched.
        let mut conv_node = Vec::new();
        encode_len_field(1, b"/in", &mut conv_node);
        encode_len_field(2, b"/x", &mut conv_node);
        encode_len_field(4, b"Conv", &mut conv_node);
        encode_len_field(1, &conv_node, &mut graph);

        // Anonymous negative Pad node (empty name) must be rewritten to Slice.
        let mut pad_node = Vec::new();
        encode_len_field(1, b"/x", &mut pad_node);
        encode_len_field(1, b"/neg_pads", &mut pad_node);
        encode_len_field(2, b"/y", &mut pad_node);
        encode_len_field(4, b"Pad", &mut pad_node);
        encode_len_field(1, &pad_node, &mut graph);

        let mut model = Vec::new();
        encode_varint_field(1, 8, &mut model);
        encode_len_field(7, &graph, &mut model);

        let patched =
            prepare_directml_model_bytes(&model, false).expect("should rewrite anonymous Pad");
        let graph_bytes = iter_fields(&patched)
            .into_iter()
            .find(|f| f.field_num == 7 && f.wire_type == 2)
            .unwrap()
            .bytes;
        let ops: Vec<String> = iter_fields(graph_bytes)
            .into_iter()
            .filter(|f| f.field_num == 1 && f.wire_type == 2)
            .filter_map(|f| {
                iter_fields(f.bytes)
                    .into_iter()
                    .find(|nf| nf.field_num == 4 && nf.wire_type == 2)
                    .map(|nf| String::from_utf8_lossy(nf.bytes).into_owned())
            })
            .collect();
        assert!(ops.iter().any(|op| op == "Conv"));
        assert!(ops.iter().any(|op| op == "Slice"));
        assert!(ops.iter().all(|op| op != "Pad"));
    }

    #[test]
    fn f32_to_f16_bits_handles_normal_constants_and_clamps_overflow() {
        assert_eq!(f32_to_f16_bits(0.0), 0x0000);
        assert_eq!(f32_to_f16_bits(-0.0), 0x8000);
        assert_eq!(f32_to_f16_bits(1.0), 0x3c00);
        assert_eq!(f32_to_f16_bits(-2.0), 0xc000);
        assert_eq!(f32_to_f16_bits(255.0), 0x5bf8);
        assert_eq!(f32_to_f16_bits(65504.0), 0x7bff);
        assert_eq!(f32_to_f16_bits(100_000.0), 0x7bff);
        assert_eq!(f32_to_f16_bits(-100_000.0), 0xfbff);
        assert_eq!(f32_to_f16_bits(f32::NAN), 0x7e00);
        // Subnormal & underflow rounding
        assert_eq!(f32_to_f16_bits(5.960_464_5e-8), 0x0001);
        assert_eq!(f32_to_f16_bits(1.0e-10), 0x0000);
        assert_eq!(f32_to_f16_bits(-1.0e-10), 0x8000);
    }

    #[test]
    fn converts_fp32_graph_weights_to_fp16_with_boundary_casts() {
        fn make_vi(name: &str) -> Vec<u8> {
            let mut tensor_t = Vec::new();
            encode_varint_field(1, ONNX_DTYPE_FLOAT, &mut tensor_t);
            let mut type_p = Vec::new();
            encode_len_field(1, &tensor_t, &mut type_p);
            let mut vi = Vec::new();
            encode_len_field(1, name.as_bytes(), &mut vi);
            encode_len_field(2, &type_p, &mut vi);
            vi
        }

        let mut graph = Vec::new();
        let mut conv = Vec::new();
        encode_len_field(1, b"input", &mut conv);
        encode_len_field(1, b"w", &mut conv);
        encode_len_field(2, b"output", &mut conv);
        encode_len_field(4, b"Conv", &mut conv);
        encode_len_field(1, &conv, &mut graph);

        let mut init_w = Vec::new();
        encode_varint_field(1, 2, &mut init_w);
        encode_varint_field(2, ONNX_DTYPE_FLOAT, &mut init_w);
        encode_len_field(8, b"w", &mut init_w);
        let mut raw = Vec::new();
        raw.extend_from_slice(&1.0f32.to_le_bytes());
        raw.extend_from_slice(&255.0f32.to_le_bytes());
        encode_len_field(9, &raw, &mut init_w);
        encode_len_field(5, &init_w, &mut graph);
        encode_len_field(11, &make_vi("input"), &mut graph);
        encode_len_field(12, &make_vi("output"), &mut graph);

        let mut model = Vec::new();
        encode_varint_field(1, 8, &mut model);
        encode_len_field(7, &graph, &mut model);

        let patched =
            prepare_directml_model_bytes(&model, true).expect("should convert weights to fp16");
        let gb = iter_fields(&patched)
            .into_iter()
            .find(|f| f.field_num == 7 && f.wire_type == 2)
            .unwrap()
            .bytes;
        let ops: Vec<String> = iter_fields(gb)
            .into_iter()
            .filter(|f| f.field_num == 1 && f.wire_type == 2)
            .filter_map(|f| {
                iter_fields(f.bytes)
                    .into_iter()
                    .find(|nf| nf.field_num == 4 && nf.wire_type == 2)
                    .map(|nf| String::from_utf8_lossy(nf.bytes).into_owned())
            })
            .collect();
        assert_eq!(ops, vec!["Cast", "Conv", "Cast"]);
        let init = iter_fields(gb)
            .into_iter()
            .find(|f| f.field_num == 5 && f.wire_type == 2)
            .unwrap()
            .bytes;
        let init_dtype = iter_fields(init)
            .into_iter()
            .find(|f| f.field_num == 2 && f.wire_type == 0)
            .unwrap()
            .varint;
        assert_eq!(init_dtype, ONNX_DTYPE_FLOAT16);

        // ConstantOfShape with omitted `value` attribute defaults to FP32 and blocks FP16 rewrite.
        let mut cos_node = Vec::new();
        encode_len_field(1, b"shape", &mut cos_node);
        encode_len_field(2, b"zeros", &mut cos_node);
        encode_len_field(4, b"ConstantOfShape", &mut cos_node);
        encode_len_field(1, &cos_node, &mut graph);
        let mut blocked_model = Vec::new();
        encode_varint_field(1, 8, &mut blocked_model);
        encode_len_field(7, &graph, &mut blocked_model);
        assert!(prepare_directml_model_bytes(&blocked_model, true).is_none());
    }

    #[test]
    fn iter_fields_handles_huge_varint_length_without_overflow_panic() {
        // Field 1, wire type 2 (0x0A), followed by u64::MAX varint (10 bytes: 9x0xFF + 0x01)
        let mut malformed = vec![0x0A];
        malformed.extend_from_slice(&[0xFF; 9]);
        malformed.push(0x01);
        malformed.push(0x41);
        let fields = iter_fields(&malformed);
        assert!(fields.is_empty());
    }
}
