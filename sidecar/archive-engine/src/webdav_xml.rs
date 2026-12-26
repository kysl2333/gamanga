use quick_xml::events::Event;
use quick_xml::{Reader, XmlVersion};
use serde::Serialize;

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
pub struct PropfindResource {
    pub name: String,
    pub is_directory: bool,
    pub size_bytes: u64,
    pub last_modified: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub etag: Option<String>,
}

#[derive(Debug, Serialize)]
pub struct PropfindParseResponse {
    pub ok: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub resources: Option<Vec<PropfindResource>>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}

impl PropfindParseResponse {
    pub fn err(msg: impl Into<String>) -> Self {
        Self {
            ok: false,
            resources: None,
            error: Some(msg.into()),
        }
    }
}

fn local_name_of(raw: &str) -> &str {
    match raw.rfind(':') {
        Some(pos) => &raw[pos + 1..],
        None => raw,
    }
}

fn percent_decode_lossy(input: &str) -> String {
    let bytes = input.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0usize;
    while i < bytes.len() {
        if bytes[i] == b'%' && i + 2 < bytes.len() {
            if let (Some(hi), Some(lo)) = (hex_val(bytes[i + 1]), hex_val(bytes[i + 2])) {
                out.push((hi << 4) | lo);
                i += 3;
                continue;
            }
        }
        out.push(bytes[i]);
        i += 1;
    }
    String::from_utf8_lossy(&out).into_owned()
}

fn hex_val(b: u8) -> Option<u8> {
    match b {
        b'0'..=b'9' => Some(b - b'0'),
        b'a'..=b'f' => Some(b - b'a' + 10),
        b'A'..=b'F' => Some(b - b'A' + 10),
        _ => None,
    }
}

fn normalize_href_path(href_or_url: &str) -> String {
    let trimmed = href_or_url.trim();
    let path_part = if let Some(scheme_idx) = trimmed.find("://") {
        let after = &trimmed[scheme_idx + 3..];
        match after.find('/') {
            Some(slash) => &after[slash..],
            None => "/",
        }
    } else {
        trimmed
    };
    let decoded = percent_decode_lossy(path_part);
    let trimmed_end = decoded.trim_end_matches('/');
    if trimmed_end.is_empty() {
        "/".to_string()
    } else {
        trimmed_end.to_string()
    }
}

#[derive(Default)]
struct ResponseDraft {
    href: Option<String>,
    size_bytes: u64,
    last_modified: String,
    etag: Option<String>,
    is_collection: bool,
}

#[derive(Default)]
struct PropstatDraft {
    status_line: Option<String>,
    size_bytes: Option<u64>,
    last_modified: Option<String>,
    etag: Option<String>,
    is_collection: bool,
}

impl PropstatDraft {
    fn is_ok_status(&self) -> bool {
        let Some(ref line) = self.status_line else {
            return true;
        };
        let mut parts = line.split_whitespace();
        let _http = parts.next();
        match parts.next().and_then(|s| s.parse::<u16>().ok()) {
            Some(code) => (200..=299).contains(&code),
            None => false,
        }
    }
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum ActiveField {
    None,
    Href,
    Status,
    ContentLength,
    LastModified,
    Etag,
}

/// Parses a WebDAV PROPFIND XML body in streaming mode without constructing a DOM tree.
/// Rejects DTD declarations to prevent XXE and entity-expansion attacks.
pub fn parse_propfind_resources(xml: &[u8], request_url: &str) -> PropfindParseResponse {
    if xml.is_empty() {
        return PropfindParseResponse::err("Empty PROPFIND XML");
    }
    let req_path = normalize_href_path(request_url);
    let mut reader = Reader::from_reader(xml);
    reader.config_mut().trim_text(false);

    let mut xml_version = XmlVersion::Explicit1_0;
    let mut out = Vec::new();
    let mut in_response = false;
    let mut in_propstat = false;
    let mut in_resourcetype = false;
    let mut active_field = ActiveField::None;
    let mut text_buf = String::new();
    let mut draft = ResponseDraft::default();
    let mut propstat = PropstatDraft::default();
    let mut buf = Vec::with_capacity(1024);

    let flush_draft = |d: ResponseDraft, out: &mut Vec<PropfindResource>| {
        let Some(href) = d.href else {
            return;
        };
        let href_path = normalize_href_path(&href);
        if !request_url.is_empty() && href_path == req_path {
            return;
        }
        let is_dir = d.is_collection || href.trim_end().ends_with('/');
        let trimmed = href_path.trim_end_matches('/');
        let raw_name = trimmed.rsplit('/').next().unwrap_or("");
        let name = raw_name.trim();
        if name.is_empty() || name == "." || name == ".." || name.contains('/') || name.contains('\\') {
            return;
        }
        out.push(PropfindResource {
            name: name.to_string(),
            is_directory: is_dir,
            size_bytes: d.size_bytes,
            last_modified: d.last_modified,
            etag: d.etag,
        });
    };

    let apply_field = |field: ActiveField, text: &str, d: &mut ResponseDraft, ps: &mut PropstatDraft, in_ps: bool| {
        let trimmed = text.trim();
        match field {
            ActiveField::Href if d.href.is_none() && !trimmed.is_empty() => {
                d.href = Some(trimmed.to_string());
            }
            ActiveField::Status if in_ps && !trimmed.is_empty() => {
                ps.status_line = Some(trimmed.to_string());
            }
            ActiveField::ContentLength => {
                if let Ok(v) = trimmed.parse::<u64>() {
                    if in_ps {
                        ps.size_bytes = Some(v);
                    } else {
                        d.size_bytes = v;
                    }
                }
            }
            ActiveField::LastModified => {
                if in_ps {
                    ps.last_modified = Some(trimmed.to_string());
                } else {
                    d.last_modified = trimmed.to_string();
                }
            }
            ActiveField::Etag if !trimmed.is_empty() => {
                if in_ps {
                    ps.etag = Some(trimmed.to_string());
                } else {
                    d.etag = Some(trimmed.to_string());
                }
            }
            _ => {}
        }
    };

    loop {
        buf.clear();
        match reader.read_event_into(&mut buf) {
            Ok(Event::Decl(d)) => {
                if let Ok(ver) = d.xml_version() {
                    xml_version = ver;
                }
            }
            Ok(Event::DocType(_)) => {
                return PropfindParseResponse::err("DOCTYPE/DTD declarations are forbidden in WebDAV XML");
            }
            Ok(Event::Start(e)) => {
                let qname = e.name();
                let lname = local_name_of(qname.as_ref());
                if !in_response && lname == "response" {
                    in_response = true;
                    in_propstat = false;
                    in_resourcetype = false;
                    active_field = ActiveField::None;
                    draft = ResponseDraft::default();
                    propstat = PropstatDraft::default();
                } else if in_response {
                    if lname == "propstat" {
                        in_propstat = true;
                        propstat = PropstatDraft::default();
                    } else if lname == "resourcetype" {
                        in_resourcetype = true;
                    } else if in_resourcetype && lname == "collection" {
                        if in_propstat {
                            propstat.is_collection = true;
                        } else {
                            draft.is_collection = true;
                        }
                    } else {
                        let next_field = match lname {
                            "href" => ActiveField::Href,
                            "status" if in_propstat => ActiveField::Status,
                            "getcontentlength" => ActiveField::ContentLength,
                            "getlastmodified" => ActiveField::LastModified,
                            "getetag" => ActiveField::Etag,
                            _ => ActiveField::None,
                        };
                        if next_field != ActiveField::None {
                            active_field = next_field;
                            text_buf.clear();
                        }
                    }
                }
            }
            Ok(Event::Empty(e)) => {
                let qname = e.name();
                let lname = local_name_of(qname.as_ref());
                if in_response && in_resourcetype && lname == "collection" {
                    if in_propstat {
                        propstat.is_collection = true;
                    } else {
                        draft.is_collection = true;
                    }
                }
            }
            Ok(Event::Text(e)) => {
                if in_response && active_field != ActiveField::None {
                    text_buf.push_str(&e.xml_content(xml_version));
                }
            }
            Ok(Event::CData(e)) => {
                if in_response && active_field != ActiveField::None {
                    text_buf.push_str(e.as_ref());
                }
            }
            Ok(Event::GeneralRef(e)) => {
                if in_response && active_field != ActiveField::None {
                    let ref_name: &str = e.as_ref();
                    if let Some(ch) = match ref_name {
                        "amp" => Some("&"),
                        "lt" => Some("<"),
                        "gt" => Some(">"),
                        "quot" => Some("\""),
                        "apos" => Some("'"),
                        _ => None,
                    } {
                        text_buf.push_str(ch);
                    } else if let Some(num) = ref_name.strip_prefix("#x") {
                        if let Ok(code) = u32::from_str_radix(num, 16) {
                            if let Some(c) = char::from_u32(code) {
                                text_buf.push(c);
                            }
                        }
                    } else if let Some(num) = ref_name.strip_prefix('#') {
                        if let Ok(code) = num.parse::<u32>() {
                            if let Some(c) = char::from_u32(code) {
                                text_buf.push(c);
                            }
                        }
                    } else {
                        return PropfindParseResponse::err(format!(
                            "Forbidden XML entity reference: &{};",
                            ref_name
                        ));
                    }
                }
            }
            Ok(Event::End(e)) => {
                let qname = e.name();
                let lname = local_name_of(qname.as_ref());
                if in_response {
                    if lname == "response" {
                        flush_draft(std::mem::take(&mut draft), &mut out);
                        in_response = false;
                        in_propstat = false;
                        in_resourcetype = false;
                        active_field = ActiveField::None;
                    } else if lname == "propstat" {
                        if propstat.is_ok_status() {
                            if let Some(sz) = propstat.size_bytes {
                                draft.size_bytes = sz;
                            }
                            if let Some(lm) = propstat.last_modified.take() {
                                draft.last_modified = lm;
                            }
                            if let Some(et) = propstat.etag.take() {
                                draft.etag = Some(et);
                            }
                            if propstat.is_collection {
                                draft.is_collection = true;
                            }
                        }
                        in_propstat = false;
                        in_resourcetype = false;
                        propstat = PropstatDraft::default();
                    } else if lname == "resourcetype" {
                        in_resourcetype = false;
                    } else if active_field != ActiveField::None
                        && matches!(
                            (active_field, lname),
                            (ActiveField::Href, "href")
                                | (ActiveField::Status, "status")
                                | (ActiveField::ContentLength, "getcontentlength")
                                | (ActiveField::LastModified, "getlastmodified")
                                | (ActiveField::Etag, "getetag")
                        )
                    {
                        apply_field(active_field, &text_buf, &mut draft, &mut propstat, in_propstat);
                        active_field = ActiveField::None;
                        text_buf.clear();
                    }
                }
            }
            Ok(Event::Eof) => break,
            Err(e) => {
                return PropfindParseResponse::err(format!("Malformed WebDAV XML: {}", e));
            }
            _ => {}
        }
    }

    PropfindParseResponse {
        ok: true,
        resources: Some(out),
        error: None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_multinamespace_excludes_self_and_filters_traversal() {
        let xml = r#"<?xml version="1.0" encoding="utf-8"?>
        <D:multistatus xmlns:D="DAV:" xmlns:x1="DAV:">
          <D:response>
            <D:href>/manga/lib/</D:href>
            <D:propstat><D:prop><D:resourcetype><D:collection/></D:resourcetype></D:prop></D:propstat>
          </D:response>
          <x1:response>
            <x1:href>/manga/lib/Vol%201%20%26%202/</x1:href>
            <x1:propstat><x1:prop><x1:resourcetype><x1:collection/></x1:resourcetype></x1:prop></x1:propstat>
          </x1:response>
          <D:response>
            <D:href>/manga/lib/sub_no_slash</D:href>
            <D:propstat><D:prop><D:resourcetype><D:collection/></D:resourcetype></D:prop></D:propstat>
          </D:response>
          <D:response>
            <D:href>/manga/lib/chapter%2001.cbz</D:href>
            <D:propstat><D:prop>
              <D:getcontentlength>123456</D:getcontentlength>
              <D:getetag>"abc-1"</D:getetag>
              <D:getlastmodified>Mon, 01 Jan 2024 00:00:00 GMT</D:getlastmodified>
              <D:resourcetype/>
            </D:prop></D:propstat>
          </D:response>
          <D:response>
            <D:href>/manga/lib/%2e%2e</D:href>
            <D:propstat><D:prop><D:resourcetype/></D:prop></D:propstat>
          </D:response>
        </D:multistatus>"#;

        let resp = parse_propfind_resources(xml.as_bytes(), "https://nas.example/manga/lib/");
        assert!(resp.ok, "unexpected error: {:?}", resp.error);
        let items = resp.resources.unwrap();
        assert_eq!(items.len(), 3);
        assert_eq!(items[0].name, "Vol 1 & 2");
        assert!(items[0].is_directory);
        assert_eq!(items[1].name, "sub_no_slash");
        assert!(items[1].is_directory);
        assert_eq!(items[2].name, "chapter 01.cbz");
        assert!(!items[2].is_directory);
        assert_eq!(items[2].size_bytes, 123456);
        assert_eq!(items[2].etag.as_deref(), Some("\"abc-1\""));
    }

    #[test]
    fn rejects_dtd_and_external_entities() {
        let xxe = r#"<!DOCTYPE foo [<!ENTITY xxe SYSTEM "file:///etc/passwd">]>
        <D:multistatus xmlns:D="DAV:"><D:response><D:href>&xxe;</D:href></D:response></D:multistatus>"#;
        let resp = parse_propfind_resources(xxe.as_bytes(), "https://nas.example/");
        assert!(!resp.ok);
    }

    #[test]
    fn ignores_non_2xx_propstat_overrides() {
        let xml = r#"<?xml version="1.0" encoding="utf-8"?>
        <D:multistatus xmlns:D="DAV:">
          <D:response>
            <D:href>/manga/vol1.cbz</D:href>
            <D:propstat>
              <D:prop>
                <D:getcontentlength>9999</D:getcontentlength>
                <D:getetag>"good"</D:getetag>
              </D:prop>
              <D:status>HTTP/1.1 200 OK</D:status>
            </D:propstat>
            <D:propstat>
              <D:prop>
                <D:getcontentlength>0</D:getcontentlength>
                <D:getetag>"stale"</D:getetag>
                <D:resourcetype><D:collection/></D:resourcetype>
              </D:prop>
              <D:status>HTTP/1.1 404 Not Found</D:status>
            </D:propstat>
          </D:response>
        </D:multistatus>"#;
        let resp = parse_propfind_resources(xml.as_bytes(), "https://nas.example/manga/");
        assert!(resp.ok);
        let items = resp.resources.unwrap();
        assert_eq!(items.len(), 1);
        assert!(!items[0].is_directory);
        assert_eq!(items[0].size_bytes, 9999);
        assert_eq!(items[0].etag.as_deref(), Some("\"good\""));
    }
}
