//! Attachments that can run code when opened: the reader marks them and asks
//! before saving them.

/// Extensions Windows (or a desktop) runs, or that carry macros.
#[rustfmt::skip]
const RISKY_EXTENSIONS: &[&str] = &[
    "exe", "msi", "msp", "bat", "cmd", "com", "scr", "pif", "cpl", "js", "jse", "vbs", "vbe",
    "wsf", "wsh", "ws", "ps1", "psm1", "jar", "hta", "lnk", "url", "reg", "iso", "img", "vhd",
    "vhdx", "appx", "msix", "application", "docm", "dotm", "xlsm", "xltm", "xlam", "pptm",
    "potm", "ppam", "sldm", "sh", "desktop", "appimage", "run", "deb", "rpm",
];

/// Media types of programs, scripts and macro-enabled documents.
#[rustfmt::skip]
const RISKY_TYPES: &[&str] = &[
    "application/x-msdownload",
    "application/x-msdos-program",
    "application/x-msi",
    "application/x-ms-installer",
    "application/x-dosexec",
    "application/x-executable",
    "application/x-sh",
    "application/x-bat",
    "application/hta",
    "application/javascript",
    "text/javascript",
    "application/x-javascript",
    "text/vbscript",
    "application/java-archive",
    "application/x-java-archive",
    "application/x-iso9660-image",
    "application/vnd.ms-word.document.macroenabled.12",
    "application/vnd.ms-word.template.macroenabled.12",
    "application/vnd.ms-excel.sheet.macroenabled.12",
    "application/vnd.ms-excel.template.macroenabled.12",
    "application/vnd.ms-excel.addin.macroenabled.12",
    "application/vnd.ms-powerpoint.presentation.macroenabled.12",
    "application/vnd.ms-powerpoint.slideshow.macroenabled.12",
    "application/vnd.ms-powerpoint.addin.macroenabled.12",
];

/// Extensions people expect to be harmless documents, used to disguise
/// programs ("invoice.pdf.exe").
#[rustfmt::skip]
const DOCUMENT_EXTENSIONS: &[&str] = &[
    "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "jpg", "jpeg", "png", "gif",
    "zip", "odt", "ods", "rtf", "csv", "html", "htm", "mp3", "mp4",
];

/// Why an attachment is risky.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum RiskyAttachment {
    /// A program, script or macro document.
    RunsCode,
    /// A program pretending to be a document ("invoice.pdf.exe").
    Disguised,
}

/// Is this attachment one that can run code when opened?
pub fn risky_attachment(name: Option<&str>, mime_type: &str) -> Option<RiskyAttachment> {
    let mime = mime_type
        .split(';')
        .next()
        .unwrap_or("")
        .trim()
        .to_ascii_lowercase();
    // Invisible and direction-changing characters hide the real extension
    // ("invoice\u{202e}fdp.exe" shows as "invoiceexe.pdf").
    let name: String = name
        .unwrap_or("")
        .chars()
        .filter(|c| {
            !matches!(c, '\u{200b}'..='\u{200f}' | '\u{202a}'..='\u{202e}' | '\u{2066}'..='\u{2069}' | '\u{feff}')
        })
        .collect::<String>()
        .trim()
        .trim_end_matches(['.', ' '])
        .to_lowercase();
    let mut parts = name.rsplit('.');
    let last = parts.next().filter(|_| name.contains('.'));
    let before = parts.next().filter(|_| name.matches('.').count() >= 2);
    let runs = last.is_some_and(|ext| RISKY_EXTENSIONS.contains(&ext));
    if runs {
        // "invoice.pdf.exe" and "invoice.pdf     .exe".
        return Some(
            if before.is_some_and(|b| DOCUMENT_EXTENSIONS.contains(&b.trim_end())) {
                RiskyAttachment::Disguised
            } else {
                RiskyAttachment::RunsCode
            },
        );
    }
    RISKY_TYPES
        .contains(&mime.as_str())
        .then_some(RiskyAttachment::RunsCode)
}
