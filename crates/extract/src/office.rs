//! Office Open XML (Word, Excel, PowerPoint) and OpenDocument: the text of
//! their XML parts, paragraphs (and cells, slides) on lines of their own.

use quick_xml::Reader;
use quick_xml::events::Event;

use crate::zip::Zip;

/// Text inside elements whose local name is in `text` (all text when empty);
/// a new line after elements in `breaks`, a space after those in `spaces`.
fn xml_text(xml: &[u8], text: &[&str], breaks: &[&str], spaces: &[&str]) -> String {
    let mut reader = Reader::from_reader(xml);
    let mut out = String::new();
    let mut depth = 0usize; // inside a text element
    let mut buf = Vec::new();
    loop {
        match reader.read_event_into(&mut buf) {
            Ok(Event::Start(e)) => {
                if text.contains(&e.local_name().into_inner()) {
                    depth += 1;
                }
            }
            Ok(Event::Empty(e)) => {
                let name = e.local_name().into_inner();
                if breaks.contains(&name) {
                    out.push('\n');
                } else if spaces.contains(&name) {
                    out.push(' ');
                }
            }
            Ok(Event::End(e)) => {
                let name = e.local_name().into_inner();
                if text.contains(&name) {
                    depth = depth.saturating_sub(1);
                }
                if breaks.contains(&name) {
                    out.push('\n');
                } else if spaces.contains(&name) {
                    out.push(' ');
                }
            }
            Ok(Event::Text(e)) if text.is_empty() || depth > 0 => out.push_str(&e.xml10_content()),
            Ok(Event::CData(e)) if text.is_empty() || depth > 0 => out.push_str(&e.xml10_content()),
            Ok(Event::GeneralRef(e)) if text.is_empty() || depth > 0 => {
                if let Ok(Some(c)) = e.resolve_char_ref() {
                    out.push(c);
                } else {
                    match e.xml10_content().as_ref() {
                        "amp" => out.push('&'),
                        "lt" => out.push('<'),
                        "gt" => out.push('>'),
                        "quot" => out.push('"'),
                        "apos" => out.push('\''),
                        _ => {}
                    }
                }
            }
            Ok(Event::Eof) | Err(_) => break,
            _ => {}
        }
        buf.clear();
        if out.len() > crate::MAX_TEXT * 4 {
            break;
        }
    }
    out
}

/// Parts whose name starts with `prefix` and ends in `.xml`, in natural order
/// (slide2 before slide10).
fn parts<'z>(zip: &'z Zip<'_>, prefix: &str) -> Vec<&'z crate::zip::Entry> {
    let mut found: Vec<_> = zip
        .entries
        .iter()
        .filter(|e| e.name.starts_with(prefix) && e.name.ends_with(".xml"))
        .collect();
    let number = |n: &str| -> u32 {
        n.chars()
            .filter(char::is_ascii_digit)
            .collect::<String>()
            .parse()
            .unwrap_or(0)
    };
    found.sort_by_key(|e| (number(&e.name), e.name.clone()));
    found
}

pub fn word(bytes: &[u8]) -> Option<String> {
    let zip = Zip::open(bytes)?;
    let body = zip.read("word/document.xml")?;
    let mut text = xml_text(&body, &["t"], &["p", "br", "tr"], &["tab", "tc"]);
    for part in ["word/footnotes.xml", "word/endnotes.xml"] {
        if let Some(x) = zip.read(part) {
            text.push('\n');
            text.push_str(&xml_text(&x, &["t"], &["p"], &["tab"]));
        }
    }
    Some(text)
}

pub fn excel(bytes: &[u8]) -> Option<String> {
    let zip = Zip::open(bytes)?;
    let mut text = String::new();
    // Text cells live in the shared strings; inline strings in the sheets.
    if let Some(x) = zip.read("xl/sharedStrings.xml") {
        text.push_str(&xml_text(&x, &["t"], &["si"], &[]));
    }
    for e in parts(&zip, "xl/worksheets/sheet") {
        if let Some(x) = zip.read_entry(e) {
            text.push_str(&xml_text(&x, &["t", "v"], &["row"], &["c"]));
        }
    }
    (!zip.entries.is_empty()).then_some(text)
}

pub fn powerpoint(bytes: &[u8]) -> Option<String> {
    let zip = Zip::open(bytes)?;
    let mut text = String::new();
    for e in parts(&zip, "ppt/slides/slide")
        .into_iter()
        .chain(parts(&zip, "ppt/notesSlides/notesSlide"))
    {
        if let Some(x) = zip.read_entry(e) {
            text.push_str(&xml_text(&x, &["t"], &["p"], &[]));
            text.push('\n');
        }
    }
    (!zip.entries.is_empty()).then_some(text)
}

pub fn open_document(bytes: &[u8]) -> Option<String> {
    let zip = Zip::open(bytes)?;
    let content = zip.read("content.xml")?;
    Some(xml_text(
        &content,
        &[],
        &["p", "h", "table-row", "line-break"],
        &["s", "tab", "table-cell"],
    ))
}

#[cfg(test)]
mod tests {
    use crate::zip::tests::make;
    use crate::{Kind, extract};

    #[test]
    fn word_document() {
        let doc = make(&[(
            "word/document.xml",
            r#"<?xml version="1.0"?><w:document xmlns:w="w"><w:body>
               <w:p><w:r><w:t>The notice period</w:t></w:r><w:r><w:t xml:space="preserve"> is three months.</w:t></w:r></w:p>
               <w:p><w:r><w:t>Fees &amp; costs: &#8364;1.200</w:t></w:r></w:p></w:body></w:document>"#,
        )]);
        assert_eq!(
            extract(Kind::Word, &doc).unwrap(),
            "The notice period is three months.\nFees & costs: €1.200"
        );
    }

    #[test]
    fn excel_sheet() {
        let doc = make(&[
            (
                "xl/sharedStrings.xml",
                r#"<sst><si><t>IBAN</t></si><si><t>BE71 0961 2345 6769</t></si></sst>"#,
            ),
            (
                "xl/worksheets/sheet1.xml",
                r#"<worksheet><sheetData><row><c t="s"><v>0</v></c><c><v>1250.5</v></c></row></sheetData></worksheet>"#,
            ),
        ]);
        let text = extract(Kind::Excel, &doc).unwrap();
        assert!(text.contains("IBAN\nBE71 0961 2345 6769"), "{text}");
        assert!(text.contains("1250.5"), "{text}");
    }

    #[test]
    fn slides_in_order() {
        let doc = make(&[
            (
                "ppt/slides/slide10.xml",
                r#"<p:sld><a:p><a:r><a:t>Ten</a:t></a:r></a:p></p:sld>"#,
            ),
            (
                "ppt/slides/slide2.xml",
                r#"<p:sld><a:p><a:r><a:t>Two</a:t></a:r></a:p></p:sld>"#,
            ),
        ]);
        assert_eq!(extract(Kind::PowerPoint, &doc).unwrap(), "Two\n\nTen");
    }

    #[test]
    fn open_document_text() {
        let doc = make(&[
            ("mimetype", "application/vnd.oasis.opendocument.text"),
            (
                "content.xml",
                r#"<office:document-content><office:body><office:text><text:h>Contract</text:h><text:p>Opzegtermijn<text:s/>drie maanden.</text:p></office:text></office:body></office:document-content>"#,
            ),
        ]);
        assert_eq!(
            extract(Kind::OpenDocument, &doc).unwrap(),
            "Contract\nOpzegtermijn drie maanden."
        );
    }
}
