use anyhow::Result;
use std::collections::{HashMap, HashSet, VecDeque};
use std::path::Path;

// CONSTRAINT: PyTorch Real-CUGAN exports crop skip connections via F.pad(..., (-p, -p, -p, -p)).
// DirectML DML_PADDING_OPERATOR_DESC only accepts unsigned padding counts, so negative Pad nodes
// silently corrupt skip tensors into flat grey-pink output. Rewriting negative Pad nodes to
// equivalent ONNX Slice(starts=[-top, -left], ends=[bottom, right], axes=[2, 3]) in memory
// preserves exact upstream file SHA-256 while running 100% on DirectML GPU with 0.0 numerical diff.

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

/// Scans an ONNX file for negative 4-element `Pad` nodes (PyTorch `F.pad` spatial crops)
/// and returns a patched in-memory ONNX byte buffer with those nodes rewritten to `Slice`.
/// Returns `Ok(None)` if no negative `Pad` nodes exist.
pub fn rewrite_negative_pads_to_slice(path: &Path) -> Result<Option<Vec<u8>>> {
    let data = std::fs::read(path)?;
    Ok(rewrite_negative_pads_bytes(&data))
}

pub fn rewrite_negative_pads_bytes(data: &[u8]) -> Option<Vec<u8>> {
    let model_fields = iter_fields(data);
    let graph_bytes = model_fields
        .iter()
        .find(|f| f.field_num == 7 && f.wire_type == 2)
        .map(|f| f.bytes)?;

    let graph_fields = iter_fields(graph_bytes);
    let mut consts: HashMap<String, Vec<i64>> = HashMap::new();
    let mut nodes: Vec<ParsedNode> = Vec::new();

    for f in &graph_fields {
        if f.field_num != 1 || f.wire_type != 2 {
            continue;
        }
        let mut op = String::new();
        let mut name = String::new();
        let mut inputs = Vec::new();
        let mut outputs = Vec::new();
        let mut tensor_bytes: Option<&[u8]> = None;

        for nf in iter_fields(f.bytes) {
            match (nf.field_num, nf.wire_type) {
                (1, 2) => inputs.push(String::from_utf8_lossy(nf.bytes).into_owned()),
                (2, 2) => outputs.push(String::from_utf8_lossy(nf.bytes).into_owned()),
                (3, 2) => name = String::from_utf8_lossy(nf.bytes).into_owned(),
                (4, 2) => op = String::from_utf8_lossy(nf.bytes).into_owned(),
                (5, 2) => {
                    for af in iter_fields(nf.bytes) {
                        if af.field_num == 5 && af.wire_type == 2 {
                            tensor_bytes = Some(af.bytes);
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
        }
        nodes.push(ParsedNode {
            op,
            name,
            inputs,
            outputs,
        });
    }

    if consts.is_empty() {
        return None;
    }

    let mut producers: HashMap<&str, &ParsedNode> = HashMap::new();
    for n in &nodes {
        if let Some(out0) = n.outputs.first() {
            producers.insert(out0.as_str(), n);
        }
    }

    let mut neg_pads: HashMap<usize, (String, String, String, [i64; 4])> = HashMap::new();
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

    if neg_pads.is_empty() {
        return None;
    }

    let mut new_graph = Vec::with_capacity(graph_bytes.len() + neg_pads.len() * 512);
    let mut cur_node_idx = 0usize;
    for f in &graph_fields {
        if f.field_num == 1 && f.wire_type == 2 {
            let idx = cur_node_idx;
            cur_node_idx += 1;
            if let Some((node_name, data_in, out_name, [left, right, top, bottom])) =
                neg_pads.get(&idx)
            {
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
                    &[data_in.as_str(), s_out.as_str(), e_out.as_str(), a_out.as_str()],
                    out_name.as_str(),
                );
                encode_len_field(1, &c_starts, &mut new_graph);
                encode_len_field(1, &c_ends, &mut new_graph);
                encode_len_field(1, &c_axes, &mut new_graph);
                encode_len_field(1, &slice, &mut new_graph);
                continue;
            }
        }
        new_graph.extend_from_slice(f.raw);
    }

    let mut new_model = Vec::with_capacity(data.len() + neg_pads.len() * 512);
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

        let patched = rewrite_negative_pads_bytes(&model).expect("should rewrite negative Pad");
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
        assert!(rewrite_negative_pads_bytes(&patched).is_none());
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

        let patched = rewrite_negative_pads_bytes(&model).expect("should rewrite anonymous Pad");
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
