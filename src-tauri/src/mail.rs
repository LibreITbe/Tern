//! Reader pipeline: fetch from JMAP, download inline images, sanitize with
//! `tern-render`, and hand the UI ready-to-display [`EmailView`]s.

use std::collections::HashMap;

use tern_core::{Attachment, EmailView};
use tern_jmap::{BodyPart, FullEmail, JmapClient};
use tern_render::{BodyChunk, InlineImage};

use crate::error::CommandError;

/// Inline images bigger than this aren't embedded (they stay downloadable).
const MAX_INLINE_IMAGE: u64 = 5 * 1024 * 1024;
/// Budget for all inline images of one email.
const MAX_INLINE_TOTAL: u64 = 20 * 1024 * 1024;

pub async fn render_email(
    client: &JmapClient,
    email: FullEmail,
) -> Result<EmailView, CommandError> {
    let mut chunks = Vec::with_capacity(email.body.len());
    let mut wanted: Vec<(String, String, String, u64)> = Vec::new(); // key, blob, mime, size
    for part in &email.body {
        match part {
            BodyPart::Html(h) => chunks.push(BodyChunk::Html(h.clone())),
            BodyPart::Text(t) => chunks.push(BodyChunk::Text(t.clone())),
            BodyPart::Image {
                blob_id,
                mime_type,
                size,
            } => {
                let key = format!("blob:{blob_id}");
                wanted.push((key.clone(), blob_id.clone(), mime_type.clone(), *size));
                chunks.push(BodyChunk::Image { cid_key: key });
            }
        }
    }

    let referenced = tern_render::referenced_cids(&chunks);
    for part in &email.inline_parts {
        if referenced.contains(&part.cid) {
            wanted.push((
                part.cid.clone(),
                part.blob_id.clone(),
                part.mime_type.clone(),
                part.size,
            ));
        }
    }

    let mut images = HashMap::new();
    let mut budget = MAX_INLINE_TOTAL;
    for (key, blob_id, mime_type, size) in wanted {
        if !tern_render::is_safe_image_type(&mime_type) || size > MAX_INLINE_IMAGE || size > budget
        {
            continue;
        }
        // A failed inline image shouldn't make the whole message unreadable.
        if let Ok(data) = client.download(&blob_id).await {
            budget = budget.saturating_sub(data.len() as u64);
            images.insert(key, InlineImage { mime_type, data });
        }
    }

    let rendered = tern_render::render(&chunks, &images);
    let attachments: Vec<Attachment> = email
        .attachments
        .into_iter()
        .filter(|(_, cid)| !cid.as_ref().is_some_and(|c| rendered.used_cids.contains(c)))
        .map(|(a, _)| a)
        .collect();

    Ok(EmailView {
        id: email.id,
        thread_id: email.thread_id,
        from: email.from,
        to: email.to,
        cc: email.cc,
        reply_to: email.reply_to,
        subject: email.subject,
        preview: email.preview,
        received_at: email.received_at,
        sent_at: email.sent_at,
        seen: email.seen,
        flagged: email.flagged,
        body_document: rendered.document,
        remote_blocked: rendered.remote_blocked,
        truncated: email.truncated,
        attachments,
    })
}

/// A safe file name for the save dialog: no path separators, reserved or
/// control characters, no leading dots, bounded length.
pub fn safe_file_name(name: Option<&str>) -> String {
    let raw = name.unwrap_or("").trim();
    let mut out: String = raw
        .chars()
        .map(|c| match c {
            '/' | '\\' | ':' | '*' | '?' | '"' | '<' | '>' | '|' => '_',
            c if c.is_control() => '_',
            c => c,
        })
        .collect();
    out = out
        .trim_start_matches(['.', ' '])
        .trim_end_matches(['.', ' '])
        .to_owned();
    if out.chars().count() > 200 {
        out = out.chars().take(200).collect();
    }
    // Windows reserved device names.
    let stem = out.split('.').next().unwrap_or("").to_ascii_uppercase();
    let reserved = matches!(stem.as_str(), "CON" | "PRN" | "AUX" | "NUL")
        || (stem.len() == 4
            && (stem.starts_with("COM") || stem.starts_with("LPT"))
            && stem.as_bytes()[3].is_ascii_digit());
    if out.is_empty() || reserved {
        format!(
            "attachment{}",
            if out.is_empty() {
                String::new()
            } else {
                format!("-{out}")
            }
        )
    } else {
        out
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn file_names_are_made_safe() {
        assert_eq!(safe_file_name(Some("report.pdf")), "report.pdf");
        assert_eq!(safe_file_name(Some("../../etc/passwd")), "_.._etc_passwd");
        assert_eq!(safe_file_name(Some("..\\..\\win.ini")), "_.._win.ini");
        assert_eq!(safe_file_name(Some("a\u{0}b\nc.txt")), "a_b_c.txt");
        assert_eq!(safe_file_name(Some("  .hidden ")), "hidden");
        assert_eq!(safe_file_name(Some("CON.txt")), "attachment-CON.txt");
        assert_eq!(safe_file_name(Some("com1")), "attachment-com1");
        assert_eq!(safe_file_name(None), "attachment");
        assert_eq!(safe_file_name(Some("...")), "attachment");
        assert_eq!(safe_file_name(Some(&"x".repeat(300))).len(), 200);
    }
}
