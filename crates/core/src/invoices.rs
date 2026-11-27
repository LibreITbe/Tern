//! Invoice collector: which incoming mail is an invoice (a PDF attachment and
//! an invoice word in the subject or the file name), and where its PDF goes
//! in Files (`<folder>/<year>/<month>`). Done mail gets the keyword
//! [`INVOICE_KEYWORD`], so another device doesn't file or forward it again.

use serde::{Deserialize, Serialize};

pub const INVOICE_KEYWORD: &str = "$tern-invoice";
pub const DEFAULT_INVOICE_FOLDER: &str = "Invoices";

/// The collector's preferences (synced).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct InvoiceCollector {
    pub enabled: bool,
    /// Top-level folder in Files.
    pub folder: String,
    /// Also forward each invoice here (an accountant or bookkeeping tool); "" = no.
    pub forward_to: String,
}

impl Default for InvoiceCollector {
    fn default() -> Self {
        InvoiceCollector {
            enabled: false,
            folder: DEFAULT_INVOICE_FOLDER.into(),
            forward_to: String::new(),
        }
    }
}

impl InvoiceCollector {
    pub fn normalized(mut self) -> Self {
        let f: String = self
            .folder
            .trim()
            .chars()
            .filter(|c| !c.is_control() && !matches!(c, '/' | '\\'))
            .take(60)
            .collect();
        self.folder = if f.is_empty() || f.starts_with('.') {
            DEFAULT_INVOICE_FOLDER.into()
        } else {
            f
        };
        let to = self.forward_to.trim();
        self.forward_to = match crate::parse_addresses(to) {
            Ok(list) if list.len() == 1 => list[0].email.clone(),
            _ => String::new(),
        };
        self
    }
}

/// Words that make a PDF an invoice (whole words, any case).
const WORDS: &[&str] = &[
    "invoice",
    "invoices",
    "factuur",
    "facturen",
    "faktuur",
    "facture",
    "factures",
    "rechnung",
    "fattura",
    "factura",
    "creditnota",
    "creditnote",
    "kreditnota",
    "receipt",
    "kwitantie",
    "betalingsbewijs",
    "aanslagbiljet",
];

fn has_word(text: &str) -> bool {
    let lower = text.to_lowercase();
    let words: Vec<&str> = lower
        .split(|c: char| !c.is_alphanumeric())
        .filter(|w| !w.is_empty())
        .collect();
    words.iter().any(|w| WORDS.contains(w))
        || lower.contains("credit note")
        // "Factuur2026-001.pdf", "INV-2026-01"
        || words.iter().any(|w| {
            WORDS.iter().any(|k| w.starts_with(k) && w[k.len()..].chars().all(|c| c.is_ascii_digit()))
                || (w.starts_with("inv") && w.len() > 3 && w[3..].chars().all(|c| c.is_ascii_digit()))
        })
}

pub fn is_pdf(media_type: &str, name: Option<&str>) -> bool {
    media_type.eq_ignore_ascii_case("application/pdf")
        || name.is_some_and(|n| n.to_lowercase().ends_with(".pdf"))
}

/// Whether a mail with this subject and these attachments (media type,
/// name) is an invoice: a PDF, and an invoice word in the subject or in a
/// PDF's name.
pub fn is_invoice(subject: &str, attachments: &[(String, Option<String>)]) -> bool {
    let pdfs: Vec<&Option<String>> = attachments
        .iter()
        .filter(|(t, n)| is_pdf(t, n.as_deref()))
        .map(|(_, n)| n)
        .collect();
    !pdfs.is_empty()
        && (has_word(subject) || pdfs.iter().any(|n| n.as_deref().is_some_and(has_word)))
}

/// The file name in Files: the received date first, so a month's folder sorts
/// by date ("2026-11-27 factuur-123.pdf").
pub fn invoice_file_name(date: &str, original: Option<&str>, sender: &str) -> String {
    let base = original
        .map(str::trim)
        .filter(|n| !n.is_empty())
        .map(str::to_owned)
        .unwrap_or_else(|| format!("{sender}.pdf"));
    let base = if base.to_lowercase().ends_with(".pdf") {
        base
    } else {
        format!("{base}.pdf")
    };
    let clean: String = base
        .chars()
        .map(|c| {
            if c.is_control() || matches!(c, '/' | '\\') {
                '_'
            } else {
                c
            }
        })
        .collect();
    format!("{date} {clean}")
}

#[cfg(test)]
mod tests {
    use super::*;

    fn pdf(name: &str) -> (String, Option<String>) {
        ("application/pdf".into(), Some(name.into()))
    }

    #[test]
    fn recognises_invoices() {
        assert!(is_invoice(
            "Uw factuur van november",
            &[pdf("document.pdf")]
        ));
        assert!(is_invoice("Your order", &[pdf("Invoice-2026-001.pdf")]));
        assert!(is_invoice("Documents", &[pdf("Factuur2026001.pdf")]));
        assert!(is_invoice("Docs", &[pdf("INV12345.pdf")]));
        assert!(is_invoice(
            "Creditnota 12",
            &[("application/octet-stream".into(), Some("cn.PDF".into()))]
        ));
        assert!(is_invoice("Your Credit Note", &[pdf("x.pdf")]));
        // No PDF, or no invoice word, or a word that only contains one.
        assert!(!is_invoice(
            "Factuur",
            &[("image/png".into(), Some("factuur.png".into()))]
        ));
        assert!(!is_invoice("Meeting notes", &[pdf("notes.pdf")]));
        assert!(!is_invoice(
            "Invoiced items overview",
            &[pdf("overview.pdf")]
        ));
        assert!(!is_invoice("Inventory list", &[pdf("inventory.pdf")]));
    }

    #[test]
    fn names_and_settings() {
        assert_eq!(
            invoice_file_name("2026-11-27", Some("factuur 12/2026.pdf"), "Shop"),
            "2026-11-27 factuur 12_2026.pdf"
        );
        assert_eq!(
            invoice_file_name("2026-11-27", None, "Coolblue"),
            "2026-11-27 Coolblue.pdf"
        );
        assert_eq!(
            invoice_file_name("2026-11-27", Some("scan"), "X"),
            "2026-11-27 scan.pdf"
        );
        let c = InvoiceCollector {
            enabled: true,
            folder: " Boek/houding ".into(),
            forward_to: "Boekhouder <invoices@billit.example>".into(),
        }
        .normalized();
        assert_eq!(c.folder, "Boekhouding");
        assert_eq!(c.forward_to, "invoices@billit.example");
        let bad = InvoiceCollector {
            enabled: true,
            folder: ".hidden".into(),
            forward_to: "not an address".into(),
        }
        .normalized();
        assert_eq!(
            (bad.folder.as_str(), bad.forward_to.as_str()),
            ("Invoices", "")
        );
    }
}
