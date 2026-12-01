//! Text out of attachments, for searching inside them on the device: PDF
//! (`pdf-extract`, feature `pdf`), Word / Excel / PowerPoint (OOXML), OpenDocument
//! and plain text. Pure (bytes in, text out). Office files are zip archives of
//! XML: read with our own small zip reader (`zip.rs`, flate2) and quick-xml.
//!
//! PDF parsing can panic on broken files and release builds abort on panic, so
//! the app runs [`pdf_text`] in a helper process (desktop) with a time limit.

#[cfg(feature = "pdf")]
mod flatten;
mod office;
mod zip;

/// At most this many characters of text per attachment are kept.
pub const MAX_TEXT: usize = 300_000;
/// Attachments bigger than this aren't read.
pub const MAX_BYTES: u64 = 25 * 1024 * 1024;

/// What kind of file, as far as reading its text goes.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Kind {
    Pdf,
    Word,
    Excel,
    PowerPoint,
    OpenDocument,
    Text,
}

/// The kind of an attachment from its name (first) or MIME type; None: not readable.
pub fn kind_of(name: Option<&str>, mime: &str) -> Option<Kind> {
    let ext = name
        .and_then(|n| n.rsplit_once('.'))
        .map(|(_, e)| e.trim().to_ascii_lowercase());
    let by_ext = match ext.as_deref() {
        Some("pdf") => Some(Kind::Pdf),
        Some("docx" | "docm" | "dotx") => Some(Kind::Word),
        Some("xlsx" | "xlsm") => Some(Kind::Excel),
        Some("pptx" | "pptm") => Some(Kind::PowerPoint),
        Some("odt" | "ods" | "odp" | "ott") => Some(Kind::OpenDocument),
        Some("txt" | "csv" | "md" | "log" | "tsv") => Some(Kind::Text),
        _ => None,
    };
    if by_ext.is_some() {
        return by_ext;
    }
    let mime = mime.trim().to_ascii_lowercase();
    match mime.as_str() {
        "application/pdf" => Some(Kind::Pdf),
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document" => {
            Some(Kind::Word)
        }
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" => Some(Kind::Excel),
        "application/vnd.openxmlformats-officedocument.presentationml.presentation" => {
            Some(Kind::PowerPoint)
        }
        m if m.starts_with("application/vnd.oasis.opendocument.") => Some(Kind::OpenDocument),
        "text/plain" | "text/csv" | "text/markdown" => Some(Kind::Text),
        _ => None,
    }
}

/// The text of a non-PDF attachment (PDFs: [`pdf_text`]). Never panics on bad input.
pub fn extract(kind: Kind, bytes: &[u8]) -> Option<String> {
    let text = match kind {
        Kind::Pdf => return None,
        Kind::Text => String::from_utf8_lossy(bytes).into_owned(),
        Kind::Word => office::word(bytes)?,
        Kind::Excel => office::excel(bytes)?,
        Kind::PowerPoint => office::powerpoint(bytes)?,
        Kind::OpenDocument => office::open_document(bytes)?,
    };
    Some(tidy(&text)).filter(|t| !t.is_empty())
}

/// The text of a PDF. May panic on broken files: run it in a helper process.
#[cfg(feature = "pdf")]
pub fn pdf_text(bytes: &[u8]) -> Option<String> {
    let text = pdf_extract::extract_text_from_mem(bytes).ok()?;
    Some(tidy(&text)).filter(|t| !t.is_empty())
}

/// A filled-in PDF with its fields and annotations drawn into the pages (can't
/// be edited any more). May panic on broken files: run it in a helper process.
#[cfg(feature = "pdf")]
pub fn flatten_pdf(bytes: &[u8]) -> Option<Vec<u8>> {
    flatten::flatten(bytes)
}

/// Spaces collapsed, at most one empty line in a row, capped at [`MAX_TEXT`].
pub fn tidy(text: &str) -> String {
    let mut out = String::new();
    let mut blank = 0;
    for line in text.lines() {
        let line = line.split_whitespace().collect::<Vec<_>>().join(" ");
        if line.is_empty() {
            blank += 1;
            if blank > 1 || out.is_empty() {
                continue;
            }
        } else {
            blank = 0;
        }
        out.push_str(&line);
        out.push('\n');
        if out.len() > MAX_TEXT * 4 {
            break;
        }
    }
    let out: String = out.trim_end().chars().take(MAX_TEXT).collect();
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn kinds() {
        assert_eq!(
            kind_of(Some("Contract.PDF"), "application/octet-stream"),
            Some(Kind::Pdf)
        );
        assert_eq!(
            kind_of(None, "application/vnd.oasis.opendocument.text"),
            Some(Kind::OpenDocument)
        );
        assert_eq!(kind_of(Some("photo.jpg"), "image/jpeg"), None);
        assert_eq!(kind_of(Some("notes"), "text/plain"), Some(Kind::Text));
    }

    #[test]
    fn tidy_text() {
        assert_eq!(tidy("\n\n a   b \n\n\n\nc\t d\n"), "a b\n\nc d");
    }

    #[cfg(feature = "pdf")]
    #[test]
    fn pdf() {
        // Made like the demo data's PDFs (tests/seed_showcase.py `pdf`).
        let text = pdf_text(include_bytes!("testdata/agreement.pdf")).unwrap();
        assert!(text.contains("Service agreement"), "{text}");
        assert!(text.contains("the notice period is three months"), "{text}");
        assert!(text.contains("BE71 0961 2345 6769"), "{text}");
    }

    #[test]
    fn garbage_is_no_text() {
        for kind in [
            Kind::Word,
            Kind::Excel,
            Kind::PowerPoint,
            Kind::OpenDocument,
        ] {
            assert_eq!(extract(kind, b"PK\x03\x04 not really a zip"), None);
            assert_eq!(extract(kind, &[]), None);
        }
    }
}
