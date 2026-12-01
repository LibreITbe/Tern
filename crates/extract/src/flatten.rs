//! Flattening a filled-in PDF: form fields and annotations (typed text,
//! signatures, stamps) are drawn into the page's own content and removed as
//! annotations, so the copy can't be edited any more (like printing it).
//! Follows PDF 32000 §12.5.5: an annotation's normal appearance stream, its
//! BBox transformed by its Matrix, is mapped onto the annotation's Rect.
//! Links and popups stay (they aren't content). Hidden annotations are dropped.
//!
//! May panic on broken files (lopdf): the app runs it in its helper process.

use lopdf::{Dictionary, Document, Object, ObjectId, Stream};

/// Annotation flags (PDF 32000 table 165).
const HIDDEN: i64 = 1 << 1;
const NO_VIEW: i64 = 1 << 5;

fn num(o: &Object) -> Option<f32> {
    o.as_float()
        .ok()
        .or_else(|| o.as_i64().ok().map(|v| v as f32))
}

fn rect(doc: &Document, o: &Object) -> Option<[f32; 4]> {
    let (_, o) = doc.dereference(o).ok()?;
    let a = o.as_array().ok()?;
    if a.len() != 4 {
        return None;
    }
    let v: Vec<f32> = a
        .iter()
        .filter_map(|x| doc.dereference(x).ok().and_then(|(_, x)| num(x)))
        .collect();
    (v.len() == 4).then(|| {
        [
            v[0].min(v[2]),
            v[1].min(v[3]),
            v[0].max(v[2]),
            v[1].max(v[3]),
        ]
    })
}

fn matrix(doc: &Document, o: Option<&Object>) -> [f32; 6] {
    let identity = [1.0, 0.0, 0.0, 1.0, 0.0, 0.0];
    let Some(Ok((_, o))) = o.map(|o| doc.dereference(o)) else {
        return identity;
    };
    let Ok(a) = o.as_array() else { return identity };
    let v: Vec<f32> = a.iter().filter_map(num).collect();
    if v.len() == 6 {
        [v[0], v[1], v[2], v[3], v[4], v[5]]
    } else {
        identity
    }
}

/// The normal appearance stream to draw (by appearance state for buttons).
fn appearance(doc: &Document, annot: &Dictionary) -> Option<ObjectId> {
    let (_, ap) = doc.dereference(annot.get(b"AP").ok()?).ok()?;
    let n = ap.as_dict().ok()?.get(b"N").ok()?;
    match n {
        Object::Reference(id) => match doc.get_object(*id).ok()? {
            Object::Stream(_) => Some(*id),
            Object::Dictionary(states) => {
                let state = annot.get(b"AS").ok()?.as_name().ok()?;
                states.get(state).ok()?.as_reference().ok()
            }
            _ => None,
        },
        Object::Dictionary(states) => {
            let state = annot.get(b"AS").ok()?.as_name().ok()?;
            states.get(state).ok()?.as_reference().ok()
        }
        _ => None,
    }
}

/// A field property, looked up through the field's parents (/Parent).
fn field_value<'a>(doc: &'a Document, annot: &'a Dictionary, key: &[u8]) -> Option<&'a Object> {
    let mut d = annot;
    for _ in 0..16 {
        if let Ok(v) = d.get(key) {
            return doc.dereference(v).ok().map(|(_, v)| v);
        }
        let parent = d.get(b"Parent").and_then(Object::as_reference).ok()?;
        d = doc.get_dictionary(parent).ok()?;
    }
    None
}

/// A PDF text string (PDFDocEncoding / Latin-1, or UTF-16BE with a BOM).
fn pdf_string(bytes: &[u8]) -> String {
    if bytes.starts_with(&[0xfe, 0xff]) {
        let units: Vec<u16> = bytes[2..]
            .chunks(2)
            .filter(|c| c.len() == 2)
            .map(|c| u16::from_be_bytes([c[0], c[1]]))
            .collect();
        String::from_utf16_lossy(&units)
    } else {
        bytes.iter().map(|&b| b as char).collect()
    }
}

/// A literal string for Helvetica with WinAnsiEncoding (others become "?").
fn win_ansi(text: &str) -> String {
    let mut out = String::from("(");
    for c in text.chars() {
        let b: u8 = match c {
            '€' => 0x80,
            '‘' => 0x91,
            '’' => 0x92,
            '“' => 0x93,
            '”' => 0x94,
            '–' => 0x96,
            '—' => 0x97,
            c if (0x20..0x100).contains(&(c as u32)) => c as u32 as u8,
            _ => b'?',
        };
        match b {
            b'(' | b')' | b'\\' => {
                out.push('\\');
                out.push(b as char);
            }
            0x20..=0x7e => out.push(b as char),
            _ => out.push_str(&format!("\\{b:03o}")),
        }
    }
    out.push(')');
    out
}

/// An appearance for a filled text or choice field that has none (forms that
/// ask the viewer to draw fields: NeedAppearances). Helvetica, black.
fn text_appearance(
    doc: &Document,
    annot: &Dictionary,
    r: [f32; 4],
    default_da: &str,
) -> Option<Stream> {
    let value = match field_value(doc, annot, b"V")? {
        Object::String(b, _) => pdf_string(b),
        Object::Name(n) => String::from_utf8_lossy(n).into_owned(),
        Object::Array(a) => a
            .iter()
            .filter_map(|v| v.as_str().ok().map(pdf_string))
            .collect::<Vec<_>>()
            .join(", "),
        _ => return None,
    };
    if value.trim().is_empty() {
        return None;
    }
    let da = field_value(doc, annot, b"DA")
        .and_then(|v| v.as_str().ok())
        .map(|b| String::from_utf8_lossy(b).into_owned())
        .unwrap_or_else(|| default_da.to_owned());
    let words: Vec<&str> = da.split_whitespace().collect();
    let size = words
        .iter()
        .position(|w| *w == "Tf")
        .and_then(|i| words.get(i.checked_sub(1)?)?.parse::<f32>().ok())
        .unwrap_or(0.0);
    let (w, h) = (r[2] - r[0], r[3] - r[1]);
    let multiline = field_value(doc, annot, b"Ff")
        .and_then(|v| v.as_i64().ok())
        .unwrap_or(0)
        & (1 << 12)
        != 0;
    let lines: Vec<&str> = if multiline {
        value.lines().collect()
    } else {
        vec![value.lines().next().unwrap_or("")]
    };
    let size = if size > 0.0 {
        size
    } else {
        (h * 0.7).clamp(4.0, 12.0)
    };
    let quad = field_value(doc, annot, b"Q")
        .and_then(|v| v.as_i64().ok())
        .unwrap_or(0);
    let mut ops = format!(
        "/Tx BMC q 1 1 {} {} re W n BT /Helv {size} Tf 0 g\n",
        (w - 2.0).max(0.0),
        (h - 2.0).max(0.0)
    );
    let leading = size * 1.15;
    let first_y = if multiline {
        h - 2.0 - size
    } else {
        (h - size) / 2.0 + size * 0.22
    };
    for (i, line) in lines.iter().enumerate() {
        // Rough Helvetica width for centred / right-aligned fields.
        let width = line.chars().count() as f32 * size * 0.5;
        let x = match quad {
            1 => ((w - width) / 2.0).max(2.0),
            2 => (w - width - 2.0).max(2.0),
            _ => 2.0,
        };
        ops.push_str(&format!(
            "1 0 0 1 {x} {} Tm {} Tj\n",
            first_y - i as f32 * leading,
            win_ansi(line)
        ));
    }
    ops.push_str("ET Q EMC\n");
    let mut font = Dictionary::new();
    font.set("Type", Object::Name(b"Font".to_vec()));
    font.set("Subtype", Object::Name(b"Type1".to_vec()));
    font.set("BaseFont", Object::Name(b"Helvetica".to_vec()));
    font.set("Encoding", Object::Name(b"WinAnsiEncoding".to_vec()));
    let mut fonts = Dictionary::new();
    fonts.set("Helv", Object::Dictionary(font));
    let mut resources = Dictionary::new();
    resources.set("Font", Object::Dictionary(fonts));
    let mut dict = Dictionary::new();
    dict.set("Type", Object::Name(b"XObject".to_vec()));
    dict.set("Subtype", Object::Name(b"Form".to_vec()));
    dict.set(
        "BBox",
        vec![0.into(), 0.into(), Object::Real(w), Object::Real(h)],
    );
    dict.set("Resources", Object::Dictionary(resources));
    Some(Stream::new(dict, ops.into_bytes()))
}

/// `cm` operands mapping the appearance (BBox through Matrix) onto `r`.
fn placement(bbox: [f32; 4], m: [f32; 6], r: [f32; 4]) -> Option<[f32; 6]> {
    let corners = [
        (bbox[0], bbox[1]),
        (bbox[2], bbox[1]),
        (bbox[0], bbox[3]),
        (bbox[2], bbox[3]),
    ];
    let pts: Vec<(f32, f32)> = corners
        .iter()
        .map(|&(x, y)| (m[0] * x + m[2] * y + m[4], m[1] * x + m[3] * y + m[5]))
        .collect();
    let (x0, x1) = pts
        .iter()
        .fold((f32::MAX, f32::MIN), |(a, b), p| (a.min(p.0), b.max(p.0)));
    let (y0, y1) = pts
        .iter()
        .fold((f32::MAX, f32::MIN), |(a, b), p| (a.min(p.1), b.max(p.1)));
    let (w, h) = (x1 - x0, y1 - y0);
    if w <= 0.0 || h <= 0.0 {
        return None;
    }
    let (a, d) = ((r[2] - r[0]) / w, (r[3] - r[1]) / h);
    Some([a, 0.0, 0.0, d, r[0] - x0 * a, r[1] - y0 * d])
}

/// The page's resources as a dictionary it owns (inherited or shared ones are
/// copied in), so XObjects can be added.
fn own_resources(doc: &mut Document, page: ObjectId) -> Option<()> {
    let page_dict = doc.get_dictionary(page).ok()?;
    let resources = match page_dict.get(b"Resources") {
        Ok(Object::Reference(id)) => doc.get_dictionary(*id).ok()?.clone(),
        Ok(Object::Dictionary(d)) => d.clone(),
        _ => {
            // Inherited from a Pages node.
            let mut node = page_dict.get(b"Parent").and_then(Object::as_reference).ok();
            let mut found = Dictionary::new();
            let mut steps = 0;
            while let Some(id) = node {
                steps += 1;
                if steps > 32 {
                    break;
                }
                let d = doc.get_dictionary(id).ok()?;
                if let Ok(r) = d.get(b"Resources") {
                    if let Ok((_, Object::Dictionary(r))) = doc.dereference(r) {
                        found = r.clone();
                    }
                    break;
                }
                node = d.get(b"Parent").and_then(Object::as_reference).ok();
            }
            found
        }
    };
    let mut resources = resources;
    let xobjects = match resources.get(b"XObject") {
        Ok(o) => match doc.dereference(o).ok()?.1 {
            Object::Dictionary(d) => d.clone(),
            _ => Dictionary::new(),
        },
        Err(_) => Dictionary::new(),
    };
    resources.set("XObject", Object::Dictionary(xobjects));
    doc.get_object_mut(page)
        .ok()?
        .as_dict_mut()
        .ok()?
        .set("Resources", Object::Dictionary(resources));
    Some(())
}

/// Flatten every page; None when the file can't be read or written.
pub fn flatten(bytes: &[u8]) -> Option<Vec<u8>> {
    let mut doc = Document::load_mem(bytes).ok()?;
    if doc.is_encrypted() {
        return None;
    }
    // The form's defaults: whether the viewer is to draw fields, the default
    // appearance, and resources appearances may rely on.
    let form = doc
        .catalog()
        .ok()
        .and_then(|c| c.get(b"AcroForm").ok())
        .and_then(|f| doc.dereference(f).ok())
        .and_then(|(_, f)| f.as_dict().ok())
        .cloned();
    let need_appearances = form
        .as_ref()
        .and_then(|f| f.get(b"NeedAppearances").ok())
        .and_then(|v| v.as_bool().ok())
        .unwrap_or(false);
    let default_da = form
        .as_ref()
        .and_then(|f| f.get(b"DA").ok())
        .and_then(|v| v.as_str().ok())
        .map(|b| String::from_utf8_lossy(b).into_owned())
        .unwrap_or_else(|| "/Helv 0 Tf 0 g".into());
    let form_fonts: Option<Dictionary> = form
        .as_ref()
        .and_then(|f| f.get(b"DR").ok())
        .and_then(|d| doc.dereference(d).ok())
        .and_then(|(_, d)| d.as_dict().ok())
        .and_then(|d| d.get(b"Font").ok())
        .and_then(|d| doc.dereference(d).ok())
        .and_then(|(_, d)| d.as_dict().ok())
        .cloned();
    let pages: Vec<ObjectId> = doc.get_pages().values().copied().collect();
    for (pi, page) in pages.iter().copied().enumerate() {
        let annots: Vec<Object> = match doc.get_dictionary(page).ok()?.get(b"Annots") {
            Ok(o) => match doc.dereference(o).ok()?.1 {
                Object::Array(a) => a.clone(),
                _ => continue,
            },
            Err(_) => continue,
        };
        let mut keep = Vec::new();
        let mut draw: Vec<(Vec<u8>, ObjectId, [f32; 6])> = Vec::new();
        for (ai, a) in annots.iter().enumerate() {
            let Ok((_, Object::Dictionary(annot))) = doc.dereference(a) else {
                continue;
            };
            let subtype = annot
                .get(b"Subtype")
                .and_then(Object::as_name)
                .unwrap_or(b"");
            if subtype == b"Link" || subtype == b"Popup" {
                keep.push(a.clone());
                continue;
            }
            let flags = annot.get(b"F").and_then(Object::as_i64).unwrap_or(0);
            if flags & (HIDDEN | NO_VIEW) != 0 {
                continue;
            }
            let Some(r) = annot.get(b"Rect").ok().and_then(|o| rect(&doc, o)) else {
                continue;
            };
            let is_text = matches!(
                field_value(&doc, annot, b"FT").and_then(|v| v.as_name().ok()),
                Some(b"Tx" | b"Ch")
            );
            // Text fields get our own appearance when the viewer was to draw them
            // (NeedAppearances), or when they have none.
            let own = if is_text && (need_appearances || appearance(&doc, annot).is_none()) {
                text_appearance(&doc, annot, r, &default_da)
            } else {
                None
            };
            let ap = match own {
                Some(stream) => doc.add_object(Object::Stream(stream)),
                None if is_text && need_appearances => continue, // an empty field
                None => match appearance(&doc, annot) {
                    Some(ap) => ap,
                    None => continue,
                },
            };
            let Ok(Object::Stream(stream)) = doc.get_object(ap) else {
                continue;
            };
            let bbox = stream
                .dict
                .get(b"BBox")
                .ok()
                .and_then(|o| rect(&doc, o))
                .unwrap_or([0.0, 0.0, r[2] - r[0], r[3] - r[1]]);
            let m = matrix(&doc, stream.dict.get(b"Matrix").ok());
            if let Some(cm) = placement(bbox, m, r) {
                draw.push((
                    format!("TernFlat{}x{}", pi + 1, ai + 1).into_bytes(),
                    ap,
                    cm,
                ));
            }
        }
        if !draw.is_empty() {
            own_resources(&mut doc, page)?;
            // Appearances without resources of their own use the page's: give
            // it the form's fonts too.
            if let Some(fonts) = &form_fonts {
                let page_dict = doc.get_object_mut(page).ok()?.as_dict_mut().ok()?;
                let res = page_dict.get_mut(b"Resources").ok()?.as_dict_mut().ok()?;
                if !matches!(res.get(b"Font"), Ok(Object::Reference(_))) {
                    let mut merged = match res.get(b"Font") {
                        Ok(Object::Dictionary(d)) => d.clone(),
                        _ => Dictionary::new(),
                    };
                    for (k, v) in fonts.iter() {
                        if !merged.has(k) {
                            merged.set(k.clone(), v.clone());
                        }
                    }
                    res.set("Font", Object::Dictionary(merged));
                }
            }
            let mut ops = String::from("Q\n");
            for (name, ap, cm) in &draw {
                // The appearance must be a Form XObject.
                if let Ok(Object::Stream(s)) = doc.get_object_mut(*ap) {
                    s.dict.set("Type", Object::Name(b"XObject".to_vec()));
                    s.dict.set("Subtype", Object::Name(b"Form".to_vec()));
                    if !s.dict.has(b"BBox") {
                        s.dict
                            .set("BBox", vec![0.into(), 0.into(), 1.into(), 1.into()]);
                    }
                }
                let page_dict = doc.get_object_mut(page).ok()?.as_dict_mut().ok()?;
                let res = page_dict.get_mut(b"Resources").ok()?.as_dict_mut().ok()?;
                res.get_mut(b"XObject")
                    .ok()?
                    .as_dict_mut()
                    .ok()?
                    .set(name.clone(), Object::Reference(*ap));
                ops.push_str(&format!(
                    "q {} {} {} {} {} {} cm /{} Do Q\n",
                    cm[0],
                    cm[1],
                    cm[2],
                    cm[3],
                    cm[4],
                    cm[5],
                    String::from_utf8_lossy(name)
                ));
            }
            // Existing content inside q … Q, so whatever state it leaves doesn't
            // move the drawn fields.
            let contents: Vec<Object> = match doc.get_dictionary(page).ok()?.get(b"Contents") {
                Ok(Object::Reference(id)) => match doc.get_object(*id) {
                    Ok(Object::Array(a)) => a.clone(),
                    _ => vec![Object::Reference(*id)],
                },
                Ok(Object::Array(a)) => a.clone(),
                _ => vec![],
            };
            let open = doc.add_object(Object::Stream(Stream::new(
                Dictionary::new(),
                b"q\n".to_vec(),
            )));
            let close = doc.add_object(Object::Stream(Stream::new(
                Dictionary::new(),
                ops.into_bytes(),
            )));
            let mut all = vec![Object::Reference(open)];
            all.extend(contents);
            all.push(Object::Reference(close));
            doc.get_object_mut(page)
                .ok()?
                .as_dict_mut()
                .ok()?
                .set("Contents", all);
        }
        let page_dict = doc.get_object_mut(page).ok()?.as_dict_mut().ok()?;
        if keep.is_empty() {
            page_dict.remove(b"Annots");
        } else {
            page_dict.set("Annots", keep);
        }
    }
    // No fields left to fill.
    if let Ok(catalog) = doc.catalog_mut() {
        catalog.remove(b"AcroForm");
    }
    let mut out = Vec::new();
    doc.save_to(&mut out).ok()?;
    Some(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn placing_appearances() {
        // A 100×20 appearance onto a rect at (50, 700) of 200×40: scaled ×2.
        assert_eq!(
            placement(
                [0.0, 0.0, 100.0, 20.0],
                [1.0, 0.0, 0.0, 1.0, 0.0, 0.0],
                [50.0, 700.0, 250.0, 740.0]
            ),
            Some([2.0, 0.0, 0.0, 2.0, 50.0, 700.0])
        );
        assert_eq!(
            placement(
                [0.0, 0.0, 0.0, 10.0],
                [1.0, 0.0, 0.0, 1.0, 0.0, 0.0],
                [0.0, 0.0, 1.0, 1.0]
            ),
            None
        );
    }

    #[test]
    fn a_filled_form_loses_its_fields() {
        // testdata/filled.pdf: a form saved by pdf.js with a filled text field,
        // a ticked checkbox and an ink signature.
        let flat = flatten(include_bytes!("testdata/filled.pdf")).expect("flattened");
        let doc = Document::load_mem(&flat).unwrap();
        assert!(doc.catalog().unwrap().get(b"AcroForm").is_err());
        for page in doc.get_pages().values() {
            assert!(
                doc.get_page_annotations(*page)
                    .unwrap_or_default()
                    .iter()
                    .all(|a| {
                        a.get(b"Subtype")
                            .and_then(Object::as_name)
                            .map(|s| s == b"Link")
                            .unwrap_or(false)
                    })
            );
        }
        // The name gets its own appearance (the form asked viewers to draw).
        let page = *doc.get_pages().values().next().unwrap();
        let content = String::from_utf8_lossy(&doc.get_page_content(page).unwrap()).into_owned();
        assert_eq!(content.matches(" Do Q").count(), 3, "{content}");
        let name = b"(Matija Terzic) Tj";
        assert!(doc.objects.values().any(
            |o| matches!(o, Object::Stream(s) if s.content.windows(name.len()).any(|w| w == name))
        ));
    }
}
