use super::read::{merge_vml, shape_spans};
use super::write::{NameMap, attach, part_rels_xml, remap, write_parts};
use super::*;

fn update_ctrl_prop_checked_xml(xml_str: &str, checked: bool) -> String {
    let Some(tag_pos) = xml_str.find("<formControlPr") else { return xml_str.to_string() };
    let Some(tag_end_rel) = xml_str[tag_pos..].find('>') else { return xml_str.to_string() };
    let tag_end = tag_pos + tag_end_rel;
    let tag_head = &xml_str[tag_pos..tag_end];
    // Strip any existing checked="..." attribute cleanly
    let mut cleaned = String::with_capacity(tag_head.len() + 24);
    let mut rest = tag_head;
    while let Some(idx) = rest.find("checked=\"") {
        let before = &rest[..idx];
        let is_attr_boundary = before.ends_with(char::is_whitespace);
        if !is_attr_boundary {
            cleaned.push_str(&rest[..idx + "checked=\"".len()]);
            rest = &rest[idx + "checked=\"".len()..];
            continue;
        }
        cleaned.push_str(before.trim_end_matches(' '));
        let after_quote = &rest[idx + "checked=\"".len()..];
        if let Some(end_q) = after_quote.find('"') {
            rest = &after_quote[end_q + 1..];
        } else {
            rest = "";
            break;
        }
    }
    cleaned.push_str(rest);
    let self_closing = cleaned.ends_with('/');
    if self_closing {
        cleaned.pop();
    }
    if checked {
        cleaned.push_str(" checked=\"Checked\"");
    }
    if self_closing {
        cleaned.push('/');
    }
    format!("{}{}{}", &xml_str[..tag_pos], cleaned, &xml_str[tag_end..])
}

fn strip_vml_checked_tags(shape_xml: &str) -> String {
    let mut s = shape_xml.to_string();
    for pat in ["<x:Checked/>", "<x:Checked />"] {
        s = s.replace(pat, "");
    }
    while let Some(start) = s.find("<x:Checked>") {
        if let Some(end_rel) = s[start..].find("</x:Checked>") {
            let end = start + end_rel + "</x:Checked>".len();
            s.replace_range(start..end, "");
        } else {
            break;
        }
    }
    s
}

fn update_vml_checkbox_checked_xml(vml: &str, checked_by_spid: &HashMap<u32, bool>) -> String {
    if checked_by_spid.is_empty() {
        return vml.to_string();
    }
    let spans = shape_spans(vml);
    if spans.is_empty() {
        return vml.to_string();
    }
    let mut out = String::with_capacity(vml.len() + 64);
    let mut last = 0usize;
    for (a, b) in spans {
        out.push_str(&vml[last..a]);
        let shape = &vml[a..b];
        let matched_checked = if shape.contains("ObjectType=\"Checkbox\"") || shape.contains("ObjectType=\"CheckBox\"") {
            checked_by_spid
                .iter()
                .find(|(spid, _)| shape.contains(&format!("_x0000_s{spid}\"")))
                .map(|(_, c)| *c)
        } else {
            None
        };
        if let Some(checked) = matched_checked {
            let mut updated = strip_vml_checked_tags(shape);
            if checked && let Some(cd_close) = updated.find("</x:ClientData>") {
                updated.insert_str(cd_close, "<x:Checked>1</x:Checked>");
            }
            out.push_str(&updated);
        } else {
            out.push_str(shape);
        }
        last = b;
    }
    out.push_str(&vml[last..]);
    out
}

fn build_synced_preserved_parts(sheet: &Sheet, p: &Preserved) -> (Option<Vec<PreservedPart>>, Option<Vec<u8>>) {
    let mut checked_by_spid: HashMap<u32, bool> = sheet
        .shapes
        .iter()
        .filter(|s| s.kind == gridcraft_model::ShapeKind::CheckBox)
        .filter_map(|s| s.format.control_shape_id.map(|id| (id, s.format.checked)))
        .collect();
    if checked_by_spid.is_empty() {
        return (None, None);
    }

    let mut target_checked: HashMap<String, bool> = HashMap::new();
    for elem in p.elements.iter().filter(|e| e.slot == "controls") {
        if let Ok(controls_el) = xml::parse(elem.xml.as_bytes()) {
            let ctrl_nodes: Vec<&xml::El> = controls_el
                .children
                .iter()
                .flat_map(|c| {
                    if c.name == "control" {
                        vec![c]
                    } else if c.name == "AlternateContent" {
                        c.child("Choice").or_else(|| c.child("Fallback")).map(|ch| ch.kids("control").collect()).unwrap_or_default()
                    } else {
                        vec![]
                    }
                })
                .collect();
            for ctrl in ctrl_nodes {
                if let (Some(spid), Some(rid)) = (ctrl.attr_u32("shapeId"), ctrl.attr("id"))
                    && let Some(&checked) = checked_by_spid.get(&spid)
                    && let Some(rel) = p.rels.iter().find(|r| r.id == rid && !r.external)
                {
                    target_checked.insert(normalize(&rel.target), checked);
                }
            }
        }
    }

    let updated_parts = (!target_checked.is_empty()).then(|| {
        p.parts
            .iter()
            .map(|part| {
                if let Some(&checked) = target_checked.get(&normalize(&part.name))
                    && let Ok(xml_str) = std::str::from_utf8(&part.data)
                {
                    let updated = update_ctrl_prop_checked_xml(xml_str, checked);
                    PreservedPart {
                        name: part.name.clone(),
                        content_type: part.content_type.clone(),
                        data: Arc::from(updated.into_bytes()),
                        rels: part.rels.clone(),
                    }
                } else {
                    part.clone()
                }
            })
            .collect()
    });

    let updated_vml = p.vml.as_ref().and_then(|vml| {
        let vml_str = std::str::from_utf8(&vml.data).ok()?;
        let updated = update_vml_checkbox_checked_xml(vml_str, &checked_by_spid);
        Some(updated.into_bytes())
    });

    // Suppress unused mut warning cleanly
    let _ = &mut checked_by_spid;
    (updated_parts, updated_vml)
}

/// A sheet's kept content being written.
pub struct SheetKept<'a> {
    p: Option<&'a Preserved>,
    names: NameMap,
    ids: HashMap<String, String>,
    vml_override: Option<Vec<u8>>,
}

impl<'a> SheetKept<'a> {
    /// Writes the sheet's kept parts and adds their relationships to the sheet's.
    pub fn write(sheet: &'a Sheet, rels: &mut Rels, out: &mut Out) -> SheetKept<'a> {
        let Some(p) = sheet.preserved.as_deref() else {
            return SheetKept { p: None, names: NameMap::new(), ids: HashMap::new(), vml_override: None };
        };
        let (parts_override, vml_override) = build_synced_preserved_parts(sheet, p);
        let names = match &parts_override {
            Some(parts) => write_parts(out, parts),
            None => write_parts(out, &p.parts),
        };
        let ids = attach(rels, &p.rels, &names);
        SheetKept { p: Some(p), names, ids, vml_override }
    }

    fn vml(&self) -> Option<&'a PreservedPart> {
        self.p?.vml.as_ref()
    }

    fn write_vml_rels(&self, vml: &PreservedPart, name: &str, out: &mut Out) {
        if !vml.rels.is_empty() {
            out.part(&rels_part_name(name), None, part_rels_xml(&vml.rels, &self.names).into_bytes());
        }
    }

    /// GridCraft's notes VML for part `name`, merged with the kept control and object shapes.
    pub fn notes_vml(&self, ours: String, name: &str, out: &mut Out) -> String {
        let Some(vml) = self.vml() else { return ours };
        self.write_vml_rels(vml, name, out);
        let raw_bytes = self.vml_override.as_deref().unwrap_or(&vml.data);
        merge_vml(&String::from_utf8_lossy(raw_bytes), &ours)
    }

    /// The kept VML drawing of a sheet without notes; its new relationship id.
    pub fn lone_vml(&self, rels: &mut Rels, out: &mut Out) -> Option<String> {
        let vml = self.vml()?;
        let name = out.kept.claim(&vml.name);
        let raw_bytes = self.vml_override.as_deref().unwrap_or(&vml.data);
        out.part(&name, Some(CT_VML), raw_bytes.to_vec());
        self.write_vml_rels(vml, &name, out);
        Some(rels.add("vmlDrawing", &format!("/{name}")))
    }

    /// The new relationship id for `<pageSetup r:id>` (printer settings).
    pub fn page_setup_id(&self) -> Option<&str> {
        let old = &self.p?.elements.iter().find(|e| e.slot == "pageSetup")?.xml;
        self.ids.get(old).map(String::as_str)
    }

    /// The kept sheet elements, in schema order.
    pub fn elements(&self) -> String {
        let Some(p) = self.p else { return String::new() };
        let mut s = String::new();
        for slot in SHEET_SLOTS {
            for e in p.elements.iter().filter(|e| e.slot == *slot) {
                if let Some(x) = remap(&e.xml, &self.ids) {
                    s.push_str(&x);
                }
            }
        }
        s
    }
}

// ---------------------------------------------------------------- linked workbooks

/// `wb` as it is saved into the folder `to` (absolute): the relative paths of its linked
/// workbooks, relative to the folder it was read from, are rewritten relative to `to`, as Excel
/// does on Save As, or made absolute when no relative path exists (another drive). `None` when
/// nothing changes.
pub fn rebase_links(wb: &Workbook, to: &Path) -> Option<Workbook> {
    let p = wb.preserved.as_deref()?;
    let from = Folder::of(wb.source_dir.as_deref()?)?;
    let to = Folder::of(to)?;
    if from == to {
        return None;
    }
    let mut parts = p.parts.clone();
    let mut changed = false;
    for r in parts.iter_mut().flat_map(|part| part.rels.iter_mut()) {
        if r.external
            && is_kind(r, &["externalLinkPath"])
            && let Some(target) = rebase(&r.target, &from, &to)
        {
            r.target = target;
            changed = true;
        }
    }
    if !changed {
        return None;
    }
    let mut out = wb.clone();
    out.preserved = Some(Arc::new(Preserved { parts, ..p.clone() }));
    Some(out)
}

/// An absolute folder, lexically normalized.
#[derive(PartialEq)]
struct Folder {
    /// Drive or share and root separator (`/`, `C:\`, `\\server\share\`).
    root: String,
    names: Vec<String>,
}

impl Folder {
    fn of(dir: &Path) -> Option<Folder> {
        if !dir.is_absolute() {
            return None;
        }
        let mut f = Folder { root: String::new(), names: vec![] };
        for c in dir.components() {
            match c {
                Component::Prefix(_) | Component::RootDir => f.root.push_str(&c.as_os_str().to_string_lossy()),
                Component::CurDir => {}
                Component::ParentDir => {
                    f.names.pop();
                }
                Component::Normal(n) => f.names.push(n.to_string_lossy().into_owned()),
            }
        }
        Some(f)
    }
}

/// A relative link target read from `from`, rewritten for `to`. `None` keeps it as it is: an
/// absolute path or URL, or a path that climbs above the root.
fn rebase(target: &str, from: &Folder, to: &Folder) -> Option<String> {
    if !is_relative_path(target) {
        return None;
    }
    // Each name as the file system knows it, and as it is written in a target. Names taken from
    // the original target keep their spelling.
    let mut path: Vec<(String, String)> = from.names.iter().map(|n| (n.clone(), encode_name(n))).collect();
    for seg in target.split(['/', '\\']) {
        match seg {
            "" | "." => {}
            ".." => {
                path.pop()?;
            }
            _ => path.push((decode_name(seg), seg.to_string())),
        }
    }
    let folders = path.len().checked_sub(1)?;
    if !from.root.eq_ignore_ascii_case(&to.root) {
        let sep = if from.root.contains('\\') { "\\" } else { "/" };
        let names: Vec<&str> = path.iter().map(|(name, _)| name.as_str()).collect();
        return Some(format!("file:///{}{}", from.root, names.join(sep)));
    }
    let common = to.names.iter().zip(&path).take(folders).take_while(|(a, (b, _))| *a == b).count();
    let up = "../".repeat(to.names.len().saturating_sub(common));
    let down: Vec<&str> = path.iter().skip(common).map(|(_, written)| written.as_str()).collect();
    Some(format!("{up}{}", down.join("/")))
}

/// Not empty, no root, no scheme or drive (`file:`, `http:`, `C:`).
fn is_relative_path(target: &str) -> bool {
    let scheme = target.split_once(':').is_some_and(|(s, _)| {
        s.starts_with(|c: char| c.is_ascii_alphabetic()) && s.chars().all(|c| c.is_ascii_alphanumeric() || matches!(c, '+' | '-' | '.'))
    });
    !target.is_empty() && !target.starts_with(['/', '\\']) && !scheme
}

/// A folder name as a segment of a relationship target (a URI): ASCII characters a URI path
/// can't hold are percent-encoded, other characters are written as they are.
fn encode_name(name: &str) -> String {
    let mut s = String::with_capacity(name.len());
    for c in name.chars() {
        if !c.is_ascii() || c.is_ascii_alphanumeric() || "-._~!$&'()+,;=@".contains(c) {
            s.push(c);
        } else {
            let _ = write!(s, "%{:02X}", c as u32);
        }
    }
    s
}

/// A target segment with its percent-escapes decoded; as written when they don't decode to UTF-8.
fn decode_name(seg: &str) -> String {
    let b = seg.as_bytes();
    let mut out = Vec::with_capacity(b.len());
    let mut i = 0;
    while let Some(&c) = b.get(i) {
        let hex = b.get(i + 1..i + 3).and_then(|h| std::str::from_utf8(h).ok()).and_then(|h| u8::from_str_radix(h, 16).ok());
        match hex {
            Some(byte) if c == b'%' => {
                out.push(byte);
                i += 3;
            }
            _ => {
                out.push(c);
                i += 1;
            }
        }
    }
    String::from_utf8(out).unwrap_or_else(|_| seg.to_string())
}
