use scraper::{ElementRef, Html, Node, Selector};
use serde::Serialize;
use std::collections::{HashMap, VecDeque};
use std::hash::Hash;

#[derive(Debug, Clone, Serialize)]
pub struct HtmlChildNode {
    pub node_type: &'static str,
    pub text: String,
    pub element_idx: i32,
}

// CONSTRAINT: Bound resident parsed DOM documents per plugin instance to prevent unbounded native memory growth.
const MAX_OPEN_DOCS: usize = 64;
const MAX_HTML_INPUT_BYTES: usize = 16 * 1024 * 1024;
const MAX_TOTAL_HTML_BYTES: usize = 64 * 1024 * 1024;

trait HtmlDocOps {
    fn query_selector(&self, scope_node: Option<usize>, css: &str) -> Result<Option<usize>, String>;
    fn query_selector_all(&self, scope_node: Option<usize>, css: &str) -> Result<Vec<usize>, String>;
    fn text(&self, node_idx: usize) -> Result<String, String>;
    fn inner_html(&self, node_idx: usize) -> Result<String, String>;
    fn outer_html(&self, node_idx: usize) -> Result<String, String>;
    fn attr(&self, node_idx: usize, name: &str) -> Result<Option<String>, String>;
    fn attributes(&self, node_idx: usize) -> Result<HashMap<String, String>, String>;
    fn children(&self, node_idx: usize) -> Result<Vec<usize>, String>;
    fn nodes(&self, node_idx: usize) -> Result<Vec<HtmlChildNode>, String>;
    fn local_name(&self, node_idx: usize) -> Result<String, String>;
    fn parent(&self, node_idx: usize) -> Result<Option<usize>, String>;
    fn sibling(&self, node_idx: usize, next: bool) -> Result<Option<usize>, String>;
}

struct IndexedHtml<Id> {
    doc: Html,
    idx_to_id: Vec<Id>,
    id_to_idx: HashMap<Id, usize>,
    get_el: fn(&Html, Id) -> Option<ElementRef<'_>>,
    id_of: fn(ElementRef<'_>) -> Id,
}

impl<Id: Copy + Eq + Hash> IndexedHtml<Id> {
    fn resolve_element(&self, node_idx: usize) -> Option<ElementRef<'_>> {
        let nid = *self.idx_to_id.get(node_idx)?;
        (self.get_el)(&self.doc, nid)
    }

    fn node_index_of(&self, target: ElementRef<'_>) -> Option<usize> {
        self.id_to_idx.get(&(self.id_of)(target)).copied()
    }
}

impl<Id: Copy + Eq + Hash> HtmlDocOps for IndexedHtml<Id> {
    fn query_selector(&self, scope_node: Option<usize>, css: &str) -> Result<Option<usize>, String> {
        let sel = Selector::parse(css).map_err(|e| format!("Invalid CSS selector '{}': {:?}", css, e))?;
        let found = match scope_node {
            Some(idx) => {
                let scope = self
                    .resolve_element(idx)
                    .ok_or_else(|| "Invalid HtmlElement reference".to_string())?;
                scope.select(&sel).next()
            }
            None => self.doc.select(&sel).next(),
        };
        Ok(found.and_then(|el| self.node_index_of(el)))
    }

    fn query_selector_all(&self, scope_node: Option<usize>, css: &str) -> Result<Vec<usize>, String> {
        let sel = Selector::parse(css).map_err(|e| format!("Invalid CSS selector '{}': {:?}", css, e))?;
        let mut indices = Vec::new();
        match scope_node {
            Some(idx) => {
                let scope = self
                    .resolve_element(idx)
                    .ok_or_else(|| "Invalid HtmlElement reference".to_string())?;
                for el in scope.select(&sel) {
                    if let Some(pos) = self.node_index_of(el) {
                        indices.push(pos);
                    }
                }
            }
            None => {
                for el in self.doc.select(&sel) {
                    if let Some(pos) = self.node_index_of(el) {
                        indices.push(pos);
                    }
                }
            }
        }
        Ok(indices)
    }

    fn text(&self, node_idx: usize) -> Result<String, String> {
        let el = self
            .resolve_element(node_idx)
            .ok_or_else(|| "Invalid HtmlElement reference".to_string())?;
        Ok(el.text().collect::<String>())
    }

    fn inner_html(&self, node_idx: usize) -> Result<String, String> {
        let el = self
            .resolve_element(node_idx)
            .ok_or_else(|| "Invalid HtmlElement reference".to_string())?;
        Ok(el.inner_html())
    }

    fn outer_html(&self, node_idx: usize) -> Result<String, String> {
        let el = self
            .resolve_element(node_idx)
            .ok_or_else(|| "Invalid HtmlElement reference".to_string())?;
        Ok(el.html())
    }

    fn attr(&self, node_idx: usize, name: &str) -> Result<Option<String>, String> {
        let el = self
            .resolve_element(node_idx)
            .ok_or_else(|| "Invalid HtmlElement reference".to_string())?;
        let lower = name.to_ascii_lowercase();
        Ok(el.value().attr(&lower).map(str::to_string))
    }

    fn attributes(&self, node_idx: usize) -> Result<HashMap<String, String>, String> {
        let el = self
            .resolve_element(node_idx)
            .ok_or_else(|| "Invalid HtmlElement reference".to_string())?;
        Ok(el
            .value()
            .attrs()
            .map(|(k, v)| (k.to_string(), v.to_string()))
            .collect())
    }

    fn children(&self, node_idx: usize) -> Result<Vec<usize>, String> {
        let el = self
            .resolve_element(node_idx)
            .ok_or_else(|| "Invalid HtmlElement reference".to_string())?;
        let mut out = Vec::new();
        for child in el.children() {
            if let Some(child_el) = ElementRef::wrap(child) {
                if let Some(pos) = self.node_index_of(child_el) {
                    out.push(pos);
                }
            }
        }
        Ok(out)
    }

    fn nodes(&self, node_idx: usize) -> Result<Vec<HtmlChildNode>, String> {
        let el = self
            .resolve_element(node_idx)
            .ok_or_else(|| "Invalid HtmlElement reference".to_string())?;
        let mut out = Vec::new();
        for child in el.children() {
            match child.value() {
                Node::Element(_) => {
                    if let Some(child_el) = ElementRef::wrap(child) {
                        let element_idx = self
                            .node_index_of(child_el)
                            .map(|pos| pos as i32)
                            .unwrap_or(-1);
                        out.push(HtmlChildNode {
                            node_type: "element",
                            text: String::new(),
                            element_idx,
                        });
                    }
                }
                Node::Text(t) => out.push(HtmlChildNode {
                    node_type: "text",
                    text: t.text.to_string(),
                    element_idx: -1,
                }),
                Node::Comment(c) => out.push(HtmlChildNode {
                    node_type: "comment",
                    text: c.comment.to_string(),
                    element_idx: -1,
                }),
                _ => out.push(HtmlChildNode {
                    node_type: "other",
                    text: String::new(),
                    element_idx: -1,
                }),
            }
        }
        Ok(out)
    }

    fn local_name(&self, node_idx: usize) -> Result<String, String> {
        let el = self
            .resolve_element(node_idx)
            .ok_or_else(|| "Invalid HtmlElement reference".to_string())?;
        Ok(el.value().name().to_string())
    }

    fn parent(&self, node_idx: usize) -> Result<Option<usize>, String> {
        let el = self
            .resolve_element(node_idx)
            .ok_or_else(|| "Invalid HtmlElement reference".to_string())?;
        Ok(el
            .parent()
            .and_then(ElementRef::wrap)
            .and_then(|p| self.node_index_of(p)))
    }

    fn sibling(&self, node_idx: usize, next: bool) -> Result<Option<usize>, String> {
        let el = self
            .resolve_element(node_idx)
            .ok_or_else(|| "Invalid HtmlElement reference".to_string())?;
        let mut cur = if next { el.next_sibling() } else { el.prev_sibling() };
        while let Some(node) = cur {
            if matches!(node.value(), Node::Element(_)) {
                if let Some(sib_el) = ElementRef::wrap(node) {
                    return Ok(self.node_index_of(sib_el));
                }
            }
            cur = if next {
                node.next_sibling()
            } else {
                node.prev_sibling()
            };
        }
        Ok(None)
    }
}

fn build_indexed_html(
    html: &str,
    should_interrupt: &dyn Fn() -> bool,
) -> Result<(Box<dyn HtmlDocOps>, usize), String> {
    if should_interrupt() {
        return Err("HTML parse interrupted".to_string());
    }
    let doc = Html::parse_document(html);
    let mut idx_to_id = Vec::new();
    let mut id_to_idx = HashMap::new();
    for (idx, node) in doc.tree.nodes().enumerate() {
        if (idx & 0x0FFF) == 0 && should_interrupt() {
            return Err("HTML parse interrupted".to_string());
        }
        let nid = node.id();
        idx_to_id.push(nid);
        id_to_idx.insert(nid, idx);
    }
    let node_count = idx_to_id.len();
    Ok((
        Box::new(IndexedHtml {
            doc,
            idx_to_id,
            id_to_idx,
            get_el: |d, id| d.tree.get(id).and_then(ElementRef::wrap),
            id_of: |el| el.id(),
        }),
        node_count,
    ))
}

struct StoredDoc {
    ops: Box<dyn HtmlDocOps>,
    approx_bytes: usize,
    owner_call_id: u64,
}

pub struct HtmlStore {
    next_id: u64,
    docs: HashMap<u64, StoredDoc>,
    order: VecDeque<u64>,
    total_bytes: usize,
}

impl HtmlStore {
    pub fn new() -> Self {
        Self {
            next_id: 1,
            docs: HashMap::new(),
            order: VecDeque::new(),
            total_bytes: 0,
        }
    }

    pub fn parse_for_call(
        &mut self,
        owner_call_id: u64,
        html: &str,
        should_interrupt: &dyn Fn() -> bool,
    ) -> Result<u64, String> {
        let html_bytes = html.len();
        if html_bytes > MAX_HTML_INPUT_BYTES {
            return Err(format!(
                "HTML input exceeds limit ({} > {} bytes)",
                html_bytes,
                MAX_HTML_INPUT_BYTES
            ));
        }
        let (indexed, node_count) = build_indexed_html(html, should_interrupt)?;
        // CONSTRAINT: Account for DOM node arena overhead (not just raw HTML length) to bound resident native memory.
        let approx_bytes = html_bytes.max(node_count.saturating_mul(256));
        while self.docs.len() >= MAX_OPEN_DOCS
            || (!self.docs.is_empty()
                && self.total_bytes.saturating_add(approx_bytes) > MAX_TOTAL_HTML_BYTES)
        {
            if let Some(oldest) = self.order.pop_front() {
                if let Some(removed) = self.docs.remove(&oldest) {
                    self.total_bytes = self.total_bytes.saturating_sub(removed.approx_bytes);
                }
            } else {
                break;
            }
        }
        let id = self.next_id;
        self.next_id = self.next_id.wrapping_add(1).max(1);
        self.docs.insert(
            id,
            StoredDoc {
                ops: indexed,
                approx_bytes,
                owner_call_id,
            },
        );
        self.total_bytes = self.total_bytes.saturating_add(approx_bytes);
        self.order.push_back(id);
        Ok(id)
    }

    pub fn dispose_for_call(&mut self, call_id: u64) -> usize {
        if call_id == 0 {
            return 0;
        }
        let ids: Vec<u64> = self
            .docs
            .iter()
            .filter_map(|(&id, doc)| (doc.owner_call_id == call_id).then_some(id))
            .collect();
        let count = ids.len();
        for id in ids {
            self.dispose(id);
        }
        count
    }

    pub fn dispose(&mut self, doc_id: u64) {
        if let Some(removed) = self.docs.remove(&doc_id) {
            self.total_bytes = self.total_bytes.saturating_sub(removed.approx_bytes);
        }
        self.order.retain(|&id| id != doc_id);
    }

    pub fn clear(&mut self) {
        self.docs.clear();
        self.order.clear();
        self.total_bytes = 0;
    }

    fn get_doc(&self, doc_id: u64) -> Result<&dyn HtmlDocOps, String> {
        self.docs
            .get(&doc_id)
            .map(|b| b.ops.as_ref())
            .ok_or_else(|| "HtmlDocument has been disposed".to_string())
    }

    pub fn query_selector(
        &self,
        doc_id: u64,
        scope_node: Option<usize>,
        css: &str,
    ) -> Result<Option<usize>, String> {
        self.get_doc(doc_id)?.query_selector(scope_node, css)
    }

    pub fn query_selector_all(
        &self,
        doc_id: u64,
        scope_node: Option<usize>,
        css: &str,
    ) -> Result<Vec<usize>, String> {
        self.get_doc(doc_id)?.query_selector_all(scope_node, css)
    }

    pub fn text(&self, doc_id: u64, node_idx: usize) -> Result<String, String> {
        self.get_doc(doc_id)?.text(node_idx)
    }

    pub fn inner_html(&self, doc_id: u64, node_idx: usize) -> Result<String, String> {
        self.get_doc(doc_id)?.inner_html(node_idx)
    }

    pub fn outer_html(&self, doc_id: u64, node_idx: usize) -> Result<String, String> {
        self.get_doc(doc_id)?.outer_html(node_idx)
    }

    pub fn attr(&self, doc_id: u64, node_idx: usize, name: &str) -> Result<Option<String>, String> {
        self.get_doc(doc_id)?.attr(node_idx, name)
    }

    pub fn attributes(&self, doc_id: u64, node_idx: usize) -> Result<HashMap<String, String>, String> {
        self.get_doc(doc_id)?.attributes(node_idx)
    }

    pub fn children(&self, doc_id: u64, node_idx: usize) -> Result<Vec<usize>, String> {
        self.get_doc(doc_id)?.children(node_idx)
    }

    pub fn nodes(&self, doc_id: u64, node_idx: usize) -> Result<Vec<HtmlChildNode>, String> {
        self.get_doc(doc_id)?.nodes(node_idx)
    }

    pub fn local_name(&self, doc_id: u64, node_idx: usize) -> Result<String, String> {
        self.get_doc(doc_id)?.local_name(node_idx)
    }

    pub fn parent(&self, doc_id: u64, node_idx: usize) -> Result<Option<usize>, String> {
        self.get_doc(doc_id)?.parent(node_idx)
    }

    pub fn sibling(&self, doc_id: u64, node_idx: usize, next: bool) -> Result<Option<usize>, String> {
        self.get_doc(doc_id)?.sibling(node_idx, next)
    }
}
