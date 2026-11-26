//! The attachments view: every file people sent, across mail. Types for the
//! cache and the UI, plus the two decisions that need tests: which kind of
//! file a part is (the type chips) and which parts are inline decoration
//! (signature logos, tracking images) rather than files someone sent.

use serde::{Deserialize, Serialize};

use crate::Address;

/// The type chips of the attachments view.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum AttachmentKind {
    Image,
    Pdf,
    Document,
    Spreadsheet,
    Archive,
    Other,
}

impl AttachmentKind {
    pub fn as_str(self) -> &'static str {
        match self {
            AttachmentKind::Image => "image",
            AttachmentKind::Pdf => "pdf",
            AttachmentKind::Document => "document",
            AttachmentKind::Spreadsheet => "spreadsheet",
            AttachmentKind::Archive => "archive",
            AttachmentKind::Other => "other",
        }
    }

    pub fn parse(s: &str) -> Option<Self> {
        Some(match s {
            "image" => AttachmentKind::Image,
            "pdf" => AttachmentKind::Pdf,
            "document" => AttachmentKind::Document,
            "spreadsheet" => AttachmentKind::Spreadsheet,
            "archive" => AttachmentKind::Archive,
            "other" => AttachmentKind::Other,
            _ => return None,
        })
    }
}

/// Inline images below this size that carry a `cid` are taken for logos.
pub const LOGO_MAX_SIZE: u64 = 20 * 1024;

fn extension(name: Option<&str>) -> String {
    name.and_then(|n| n.rsplit_once('.'))
        .map(|(_, ext)| ext.to_ascii_lowercase())
        .unwrap_or_default()
}

/// The kind of a part from its MIME type, or its file name's extension when
/// the type says little (`application/octet-stream` is common).
pub fn classify_attachment(media_type: &str, name: Option<&str>) -> AttachmentKind {
    use AttachmentKind::*;
    let mime = media_type
        .split(';')
        .next()
        .unwrap_or_default()
        .trim()
        .to_ascii_lowercase();
    let by_mime = match mime.as_str() {
        m if m.starts_with("image/") => Some(Image),
        "application/pdf" | "application/x-pdf" => Some(Pdf),
        "text/csv" | "text/tab-separated-values" | "application/vnd.ms-excel" => Some(Spreadsheet),
        m if m.contains("spreadsheet") || m.contains("excel") => Some(Spreadsheet),
        "application/msword"
        | "application/rtf"
        | "text/rtf"
        | "text/plain"
        | "text/markdown"
        | "application/vnd.oasis.opendocument.text" => Some(Document),
        m if m.contains("wordprocessing") || m.contains("presentation") => Some(Document),
        m if m.contains("powerpoint") || m.starts_with("application/vnd.ms-word") => Some(Document),
        "application/zip"
        | "application/x-zip-compressed"
        | "application/gzip"
        | "application/x-gzip"
        | "application/x-tar"
        | "application/x-7z-compressed"
        | "application/x-rar-compressed"
        | "application/vnd.rar"
        | "application/x-bzip2"
        | "application/x-xz"
        | "application/zstd" => Some(Archive),
        _ => None,
    };
    if let Some(k) = by_mime {
        return k;
    }
    match extension(name).as_str() {
        "png" | "jpg" | "jpeg" | "gif" | "webp" | "bmp" | "heic" | "heif" | "tif" | "tiff"
        | "svg" | "avif" => Image,
        "pdf" => Pdf,
        "csv" | "tsv" | "xls" | "xlsx" | "xlsm" | "ods" | "numbers" => Spreadsheet,
        "doc" | "docx" | "odt" | "rtf" | "txt" | "md" | "pages" | "ppt" | "pptx" | "odp"
        | "key" | "epub" => Document,
        "zip" | "gz" | "tgz" | "tar" | "7z" | "rar" | "bz2" | "xz" | "zst" => Archive,
        _ => Other,
    }
}

/// Is this part decoration rather than a file someone sent? Images with a
/// `cid` are referenced by the HTML (logos, signature pictures): skipped
/// unless explicitly marked as an attachment and big enough to be a photo.
/// Read receipts' report parts aren't files either.
pub fn is_inline_decoration(
    media_type: &str,
    size: u64,
    cid: Option<&str>,
    disposition: Option<&str>,
) -> bool {
    let mime = media_type.to_ascii_lowercase();
    if mime.starts_with("message/disposition-notification")
        || mime.starts_with("message/delivery-status")
    {
        return true;
    }
    let image = mime.starts_with("image/");
    let has_cid = cid.is_some_and(|c| !c.trim().is_empty());
    if !(image && has_cid) {
        return false;
    }
    let attachment = disposition.is_some_and(|d| d.eq_ignore_ascii_case("attachment"));
    !attachment || size < LOGO_MAX_SIZE
}

/// One attachment of one email, as cached and shown.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AttachmentItem {
    pub email_id: String,
    pub thread_id: String,
    /// The part's id within the email (unique per email).
    pub part_id: String,
    pub blob_id: String,
    pub name: Option<String>,
    pub media_type: String,
    pub size: u64,
    pub kind: AttachmentKind,
    pub from: Option<Address>,
    pub subject: String,
    /// Unix seconds.
    pub received_at: i64,
    pub mailbox_ids: Vec<String>,
}

/// What the attachments view asks the cache for.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct AttachmentFilter {
    /// Only these accounts (empty = all).
    pub accounts: Vec<String>,
    /// All must occur (case-insensitively) in file name, sender or subject.
    pub text: Vec<String>,
    /// All must occur in the sender's name or address.
    pub from: Vec<String>,
    /// All must occur in the subject.
    pub subject: Vec<String>,
    pub kind: Option<AttachmentKind>,
    /// Unix seconds: received before / at-or-after.
    pub before: Option<i64>,
    pub after: Option<i64>,
}

impl AttachmentFilter {
    /// From the search box (`tern_core::parse_search` syntax; operators the
    /// view can't apply, like `is:unread`, are ignored, `to:` is kept as text).
    pub fn from_search(input: &str) -> Self {
        let q = crate::parse_search(input);
        let lower = |v: Vec<String>| v.into_iter().map(|s| s.to_lowercase()).collect();
        let mut text: Vec<String> = lower(q.text);
        text.extend(q.to.into_iter().map(|s| s.to_lowercase()));
        AttachmentFilter {
            accounts: vec![],
            text,
            from: lower(q.from),
            subject: lower(q.subject),
            kind: None,
            before: q.before,
            after: q.after,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use AttachmentKind::*;

    #[test]
    fn classifies_by_type_then_extension() {
        let cases = [
            ("image/png", "x.png", Image),
            ("application/pdf", "report", Pdf),
            ("text/csv", "data.csv", Spreadsheet),
            (
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                "a.xlsx",
                Spreadsheet,
            ),
            (
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                "a.docx",
                Document,
            ),
            (
                "application/vnd.oasis.opendocument.spreadsheet",
                "a",
                Spreadsheet,
            ),
            ("application/zip", "a.zip", Archive),
            ("application/octet-stream", "Scan.PDF", Pdf),
            ("application/octet-stream", "photos.tar.gz", Archive),
            ("application/octet-stream", "budget.xlsx", Spreadsheet),
            ("application/octet-stream", "notes.odt", Document),
            ("application/octet-stream", "setup.exe", Other),
            ("application/octet-stream", "noext", Other),
            ("IMAGE/JPEG; name=a.jpg", "a", Image),
            ("text/calendar", "invite.ics", Other),
        ];
        for (mime, name, kind) in cases {
            assert_eq!(classify_attachment(mime, Some(name)), kind, "{mime} {name}");
        }
        assert_eq!(classify_attachment("application/octet-stream", None), Other);
    }

    #[test]
    fn kinds_round_trip() {
        for k in [Image, Pdf, Document, Spreadsheet, Archive, Other] {
            assert_eq!(AttachmentKind::parse(k.as_str()), Some(k));
        }
        assert_eq!(AttachmentKind::parse("all"), None);
    }

    #[test]
    fn skips_inline_logos_but_keeps_real_files() {
        // Logo referenced by the HTML.
        assert!(is_inline_decoration(
            "image/png",
            4_000,
            Some("logo@x"),
            None
        ));
        assert!(is_inline_decoration(
            "image/png",
            300_000,
            Some("pic@x"),
            Some("inline")
        ));
        // Small "attachment" image with a cid: still a logo.
        assert!(is_inline_decoration(
            "image/gif",
            900,
            Some("a@b"),
            Some("attachment")
        ));
        // A photo attached with a cid (some clients add one to everything).
        assert!(!is_inline_decoration(
            "image/jpeg",
            300_000,
            Some("p@x"),
            Some("attachment")
        ));
        // No cid: a real attachment, whatever its size.
        assert!(!is_inline_decoration("image/png", 1_000, None, None));
        assert!(!is_inline_decoration("image/png", 1_000, Some("  "), None));
        // Documents with a cid are still files.
        assert!(!is_inline_decoration(
            "application/pdf",
            1_000,
            Some("d@x"),
            None
        ));
        // Read-receipt reports.
        assert!(is_inline_decoration(
            "message/disposition-notification",
            300,
            None,
            None
        ));
    }

    #[test]
    fn filter_from_search_box() {
        let f = AttachmentFilter::from_search(r#"Invoice from:Carol subject:"Q3 plan" is:unread"#);
        assert_eq!(f.text, ["invoice"]);
        assert_eq!(f.from, ["carol"]);
        assert_eq!(f.subject, ["q3 plan"]);
        assert_eq!(f.kind, None);
    }
}
