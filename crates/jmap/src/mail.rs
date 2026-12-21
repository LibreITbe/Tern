//! Read-side JMAP Mail calls: mailboxes, thread-collapsed message lists,
//! full threads with body values, and blob downloads.

use jmap_client::email::{self, Email, EmailBodyPart};
use jmap_client::mailbox::Role;
use jmap_client::thread;
use tern_core::{Address, Attachment, BodyPart, EmailSummary, FullEmail, InlinePart, Mailbox};

use crate::{JmapClient, JmapError};

/// Bodies larger than this are truncated by the server (flagged in [`FullEmail::truncated`]).
const MAX_BODY_VALUE_BYTES: usize = 2 * 1024 * 1024;

/// Email properties for list rows (no bodies); with [`list_properties`] the
/// headers the inbox split and unsubscribe need.
const BASE_LIST_PROPERTIES: [email::Property; 10] = [
    email::Property::Id,
    email::Property::ThreadId,
    email::Property::MailboxIds,
    email::Property::Keywords,
    email::Property::From,
    email::Property::To,
    email::Property::Subject,
    email::Property::Preview,
    email::Property::ReceivedAt,
    email::Property::HasAttachment,
];

/// Headers fetched with every list row (`header:…:asText` / `asURLs`). Absent
/// headers come back as `null`: about 300 bytes per email.
fn list_headers() -> [email::Header; 7] {
    [
        email::Header::as_urls("List-Unsubscribe", false),
        email::Header::as_text("List-Unsubscribe-Post", false),
        email::Header::as_text("List-Id", false),
        email::Header::as_text("Precedence", false),
        email::Header::as_text("Auto-Submitted", false),
        email::Header::as_text("X-Auto-Response-Suppress", false),
        email::Header::as_text("Feedback-ID", false),
    ]
}

pub(crate) fn list_properties() -> Vec<email::Property> {
    BASE_LIST_PROPERTIES
        .into_iter()
        .chain(list_headers().into_iter().map(email::Property::Header))
        .collect()
}

/// The `Authentication-Results` headers the receiving server wrote, topmost
/// first. Stalwart (v1.2, verified) writes its own above the `Return-Path` it
/// adds on delivery; mail from a local user gets only the `Return-Path` (on
/// top), so any check header below the first `Return-Path` came from the
/// sender and is ignored. Without the header order (or a `Return-Path`, e.g.
/// imported mail) all are returned, topmost first.
fn auth_results(e: &Email) -> Vec<String> {
    let all = match e.header(&auth_results_header()) {
        Some(email::HeaderValue::AsTextAll(all)) => all.clone(),
        _ => Vec::new(),
    };
    let Some(headers) = e.body_structure().and_then(|b| b.headers()) else {
        return all;
    };
    trusted_prefix(all, headers.iter().map(|h| h.name()))
}

fn trusted_prefix<'a>(mut all: Vec<String>, names: impl Iterator<Item = &'a str>) -> Vec<String> {
    let mut above = 0;
    for name in names {
        if name.eq_ignore_ascii_case("Return-Path") {
            all.truncate(above);
            return all;
        }
        if name.eq_ignore_ascii_case("Authentication-Results") {
            above += 1;
        }
    }
    all
}

/// Body part properties for full emails: the defaults, plus `headers` so the
/// root of `bodyStructure` (asked without sub-parts) gives the message's
/// headers in order (see [`auth_results`]).
fn full_body_properties() -> [email::BodyProperty; 11] {
    use email::BodyProperty as P;
    [
        P::PartId,
        P::BlobId,
        P::Size,
        P::Name,
        P::Type,
        P::Charset,
        P::Disposition,
        P::Cid,
        P::Language,
        P::Location,
        P::Headers,
    ]
}

fn header_text(e: &Email, h: &email::Header) -> Option<String> {
    match e.header(h) {
        Some(email::HeaderValue::AsText(t)) => Some(t.clone()),
        _ => None,
    }
}

fn header_urls(e: &Email, h: &email::Header) -> Vec<String> {
    match e.header(h) {
        Some(email::HeaderValue::AsTextAll(list)) => list.clone(),
        Some(email::HeaderValue::AsText(one)) => vec![one.clone()],
        _ => Vec::new(),
    }
}

fn list_header_values(e: &Email) -> tern_core::ListHeaders {
    let [unsub, post, id, precedence, auto, suppress, feedback] = list_headers();
    tern_core::ListHeaders {
        list_unsubscribe: header_urls(e, &unsub),
        list_unsubscribe_post: header_text(e, &post),
        list_id: header_text(e, &id),
        precedence: header_text(e, &precedence),
        auto_submitted: header_text(e, &auto),
        auto_response_suppress: header_text(e, &suppress),
        feedback_id: header_text(e, &feedback),
    }
}

impl JmapClient {
    /// All emails of a thread, oldest first, with body values.
    pub async fn thread_emails(&self, thread_id: &str) -> Result<Vec<FullEmail>, JmapError> {
        let account = self.mail_account_id.as_str();
        let mut req = self.inner.build();

        let get_thread = req.get_thread();
        get_thread.account_id(account).ids([thread_id]);
        let email_ids_ref = get_thread.result_reference(thread::Property::EmailIds);

        let get = req.get_email();
        get.account_id(account)
            .ids_ref(email_ids_ref)
            .properties(full_properties());
        get.arguments()
            .fetch_html_body_values(true)
            .fetch_text_body_values(true)
            .max_body_value_bytes(MAX_BODY_VALUE_BYTES)
            .body_properties(full_body_properties());

        let _permit = self.permit().await;
        let mut responses = req
            .send()
            .await
            .map_err(JmapError::from_client)?
            .unwrap_method_responses();
        if responses.len() != 2 {
            return Err(JmapError::Server(format!(
                "expected 2 method responses, got {}",
                responses.len()
            )));
        }
        let mut emails = responses
            .pop()
            .unwrap()
            .unwrap_get_email()
            .map_err(JmapError::from_client)?;
        let mut list: Vec<FullEmail> = emails.take_list().iter().map(convert_full).collect();
        list.sort_by_key(|e| e.received_at);
        Ok(list)
    }

    /// Full emails by id (offline copies), in no particular order. Ids the server
    /// doesn't know any more are left out.
    pub async fn emails_full(&self, ids: &[String]) -> Result<Vec<FullEmail>, JmapError> {
        if ids.is_empty() {
            return Ok(Vec::new());
        }
        let mut req = self.inner.build();
        let get = req.get_email();
        get.account_id(self.mail_account_id.as_str())
            .ids(ids.iter().map(String::as_str))
            .properties(full_properties());
        get.arguments()
            .fetch_html_body_values(true)
            .fetch_text_body_values(true)
            .max_body_value_bytes(MAX_BODY_VALUE_BYTES)
            .body_properties(full_body_properties());
        let _permit = self.permit().await;
        let mut emails = req.send_get_email().await.map_err(JmapError::from_client)?;
        Ok(emails.take_list().iter().map(convert_full).collect())
    }

    /// Download a blob of the mail account (attachment or inline part).
    pub async fn download(&self, blob_id: &str) -> Result<Vec<u8>, JmapError> {
        let _permit = self.permit().await;
        // A 404 here is the blob, not the server: it isn't "not a JMAP server".
        self.inner
            .download(blob_id)
            .await
            .map_err(|e| match JmapError::from_client(e) {
                JmapError::NotJmap(_) => JmapError::BlobNotFound,
                other => other,
            })
    }
}

/// What a full email (reader, offline copy) is fetched with.
fn full_properties() -> Vec<email::Property> {
    vec![
        email::Property::Id,
        email::Property::ThreadId,
        email::Property::Keywords,
        email::Property::From,
        email::Property::To,
        email::Property::Cc,
        email::Property::ReplyTo,
        email::Property::Subject,
        email::Property::Preview,
        email::Property::ReceivedAt,
        email::Property::SentAt,
        email::Property::MessageId,
        email::Property::Bcc,
        email::Property::References,
        email::Property::TextBody,
        email::Property::HtmlBody,
        email::Property::Attachments,
        email::Property::BodyValues,
        email::Property::BodyStructure,
        email::Property::Header(auth_results_header()),
        email::Property::Header(spam_header("X-Spam-Status")),
        email::Property::Header(spam_header("X-Spam-Score")),
        email::Property::Header(spam_header("X-Spam-Result")),
        email::Property::Header(receipt_to_header()),
        email::Property::Header(autocrypt_header()),
        email::Property::Header(poll_header()),
        email::Property::BlobId,
    ]
}

pub(crate) fn convert_mailbox(m: &jmap_client::mailbox::Mailbox) -> Mailbox {
    let role = match m.role() {
        Role::None => None,
        Role::Other(s) => Some(s.to_lowercase()),
        r => Some(format!("{r:?}").to_lowercase()),
    };
    Mailbox {
        id: m.id().unwrap_or_default().to_owned(),
        name: m.name().unwrap_or_default().to_owned(),
        parent_id: m.parent_id().map(str::to_owned),
        role,
        sort_order: m.sort_order(),
        total_emails: m.total_emails() as u32,
        unread_emails: m.unread_emails() as u32,
        total_threads: m.total_threads() as u32,
        unread_threads: m.unread_threads() as u32,
        rights: m.my_rights().map(|r| tern_core::MailboxRights {
            may_set_seen: r.may_set_seen(),
            may_create_child: r.may_create_child(),
            may_rename: r.may_rename(),
            may_delete: r.may_delete(),
        }),
    }
}

fn addresses(list: Option<&[email::EmailAddress]>) -> Vec<Address> {
    list.unwrap_or_default()
        .iter()
        .map(|a| Address {
            name: a.name().map(str::to_owned).filter(|n| !n.trim().is_empty()),
            email: a.email().to_owned(),
        })
        .collect()
}

fn has_keyword(e: &Email, keyword: &str) -> bool {
    e.keywords().iter().any(|k| k.eq_ignore_ascii_case(keyword))
}

pub(crate) fn convert_summary(e: &Email, thread_size: u32) -> EmailSummary {
    let headers = list_header_values(e);
    let from = addresses(e.from());
    let subject = e.subject().unwrap_or_default().to_owned();
    let preview = e.preview().unwrap_or_default().to_owned();
    EmailSummary {
        brand: tern_core::sender_check(&auth_results(e), from.first().map(|a| a.email.as_str()))
            .and_then(|c| c.brand_domain()),
        code: tern_core::one_time_code(&subject, &preview),
        category: tern_core::classify(&headers, from.first().map(|a| a.email.as_str())),
        unsubscribe: tern_core::unsubscribe_info(&headers),
        id: e.id().unwrap_or_default().to_owned(),
        thread_id: e.thread_id().unwrap_or_default().to_owned(),
        mailbox_ids: e.mailbox_ids().into_iter().map(str::to_owned).collect(),
        from,
        to: addresses(e.to()),
        subject,
        preview,
        received_at: e.received_at().unwrap_or_default(),
        seen: has_keyword(e, "$seen"),
        flagged: has_keyword(e, "$flagged"),
        answered: has_keyword(e, "$answered"),
        has_attachment: e.has_attachment(),
        thread_size,
        follow_up: has_keyword(e, tern_core::FOLLOW_UP),
        follow_up_at: e
            .keywords()
            .iter()
            .filter_map(|k| tern_core::follow_up_due(k))
            .max(),
        labels: {
            let mut l: Vec<String> = e
                .keywords()
                .iter()
                .filter(|k| tern_core::is_cached_keyword(k))
                .map(|k| k.to_ascii_lowercase())
                .collect();
            l.sort();
            l.dedup();
            l
        },
    }
}

fn mime(part: &EmailBodyPart) -> String {
    part.content_type()
        .unwrap_or("application/octet-stream")
        .to_ascii_lowercase()
}

fn auth_results_header() -> email::Header {
    email::Header::as_text("Authentication-Results", true)
}

/// All instances (the topmost is Stalwart's own; later ones came with the message).
fn spam_header(name: &str) -> email::Header {
    email::Header::as_text(name, true)
}

fn first_header(e: &Email, name: &str) -> Option<String> {
    match e.header(&spam_header(name)) {
        Some(email::HeaderValue::AsTextAll(all)) => all.first().cloned(),
        _ => None,
    }
}

fn receipt_to_header() -> email::Header {
    email::Header::as_addresses("Disposition-Notification-To", false)
}

/// The sender's key (Autocrypt Level 1), stored as an unverified key when the reader opens it.
fn autocrypt_header() -> email::Header {
    email::Header::as_text("Autocrypt", false)
}

/// A scheduling poll's times on a message sent by Tern.
fn poll_header() -> email::Header {
    email::Header::as_text("X-Tern-Poll", false)
}

fn convert_full(e: &Email) -> FullEmail {
    let html = e.html_body().unwrap_or_default();
    let text = e.text_body().unwrap_or_default();
    let use_html = html.iter().any(|p| mime(p) == "text/html");
    let parts = if use_html { html } else { text };

    let mut truncated = false;
    let mut body = Vec::new();
    for part in parts {
        let ty = mime(part);
        if ty.starts_with("text/") {
            let Some(value) = part.part_id().and_then(|id| e.body_value(id)) else {
                continue;
            };
            truncated |= value.is_truncated();
            body.push(if ty == "text/html" {
                BodyPart::Html(value.value().to_owned())
            } else {
                BodyPart::Text(value.value().to_owned())
            });
        } else if ty.starts_with("image/")
            && let Some(blob_id) = part.blob_id()
        {
            body.push(BodyPart::Image {
                blob_id: blob_id.to_owned(),
                mime_type: ty,
                size: part.size() as u64,
            });
        }
    }

    let mut inline_parts = Vec::new();
    let mut attachments = Vec::new();
    for part in e.attachments().unwrap_or_default() {
        let Some(blob_id) = part.blob_id() else {
            continue;
        };
        let cid = part
            .content_id()
            .map(|c| {
                c.trim()
                    .trim_start_matches('<')
                    .trim_end_matches('>')
                    .to_owned()
            })
            .filter(|c| !c.is_empty());
        if let Some(cid) = &cid {
            inline_parts.push(InlinePart {
                cid: cid.clone(),
                blob_id: blob_id.to_owned(),
                mime_type: mime(part),
                size: part.size() as u64,
            });
        }
        attachments.push((
            Attachment {
                blob_id: blob_id.to_owned(),
                name: part.name().map(str::to_owned),
                mime_type: mime(part),
                size: part.size() as u64,
            },
            cid,
        ));
    }

    FullEmail {
        id: e.id().unwrap_or_default().to_owned(),
        thread_id: e.thread_id().unwrap_or_default().to_owned(),
        from: addresses(e.from()),
        to: addresses(e.to()),
        cc: addresses(e.cc()),
        reply_to: addresses(e.reply_to()),
        subject: e.subject().unwrap_or_default().to_owned(),
        preview: e.preview().unwrap_or_default().to_owned(),
        received_at: e.received_at().unwrap_or_default(),
        sent_at: e.sent_at(),
        message_id: e.message_id().unwrap_or_default().to_vec(),
        references: e.references().unwrap_or_default().to_vec(),
        bcc: addresses(e.bcc()),
        seen: has_keyword(e, "$seen"),
        flagged: has_keyword(e, "$flagged"),
        body,
        inline_parts,
        attachments,
        truncated,
        receipt_to: match e.header(&receipt_to_header()) {
            Some(email::HeaderValue::AsAddresses(list)) => addresses(Some(list.as_slice())),
            _ => Vec::new(),
        },
        mdn_sent: has_keyword(e, "$mdnsent"),
        blob_id: e.blob_id().map(str::to_owned),
        autocrypt: header_text(e, &autocrypt_header()),
        poll: header_text(e, &poll_header()),
        receipt_report: e
            .attachments()
            .unwrap_or_default()
            .iter()
            .any(|p| mime(p) == "message/disposition-notification")
            .then(|| e.blob_id().map(str::to_owned))
            .flatten(),
        spam: tern_core::spam_info(
            first_header(e, "X-Spam-Status").as_deref(),
            first_header(e, "X-Spam-Score").as_deref(),
            first_header(e, "X-Spam-Result").as_deref(),
        ),
        trusted_check: true,
        sender_check: tern_core::sender_check(
            &auth_results(e),
            e.from().and_then(|f| f.first()).map(|a| a.email()),
        ),
    }
}

#[cfg(test)]
mod split_tests {
    use super::*;

    /// A list row as Stalwart returns it: absent headers are `null`, `asURLs` a list.
    #[test]
    fn list_rows_carry_category_and_unsubscribe_info() {
        let email: Email = serde_json::from_value(serde_json::json!({
            "id": "e1", "threadId": "t1", "mailboxIds": {"inbox": true}, "keywords": {},
            "from": [{"name": "Shop", "email": "news@shop.example"}], "to": [],
            "subject": "Sale", "preview": "", "receivedAt": "2026-01-02T03:04:05Z",
            "hasAttachment": false,
            "header:List-Unsubscribe:asURLs": ["mailto:u@shop.example", "https://shop.example/u"],
            "header:List-Unsubscribe-Post:asText": "List-Unsubscribe=One-Click",
            "header:List-Id:asText": null,
            "header:Precedence:asText": "bulk",
            "header:Auto-Submitted:asText": null,
            "header:X-Auto-Response-Suppress:asText": null,
            "header:Feedback-ID:asText": null
        }))
        .unwrap();
        let row = convert_summary(&email, 1);
        assert_eq!(row.category, tern_core::MailCategory::Newsletters);
        let unsub = row.unsubscribe.unwrap();
        assert!(unsub.one_click);
        assert_eq!(
            unsub.urls,
            ["mailto:u@shop.example", "https://shop.example/u"]
        );

        let robot: Email = serde_json::from_value(serde_json::json!({
            "id": "e2", "threadId": "t2", "mailboxIds": {}, "keywords": {},
            "from": [{"name": null, "email": "alerts@bank.example"}],
            "header:Auto-Submitted:asText": "auto-generated",
            "header:List-Unsubscribe:asURLs": null
        }))
        .unwrap();
        let row = convert_summary(&robot, 1);
        assert_eq!(row.category, tern_core::MailCategory::Notifications);
        assert_eq!(row.unsubscribe, None);
    }
}

#[cfg(test)]
mod trust_tests {
    use super::trusted_prefix;

    fn v(n: usize) -> Vec<String> {
        (0..n).map(|i| format!("ar{i}")).collect()
    }

    #[test]
    fn only_check_headers_above_the_return_path_count() {
        // Over SMTP: the server's own above its Return-Path, the sender's below.
        let names = [
            "Delivered-To",
            "Received",
            "Authentication-Results",
            "Return-Path",
            "From",
            "Authentication-Results",
        ];
        assert_eq!(trusted_prefix(v(2), names.into_iter()), vec!["ar0"]);
        // From a local user: Return-Path on top, everything below is theirs.
        let names = [
            "Return-Path",
            "Delivered-To",
            "DKIM-Signature",
            "Authentication-Results",
        ];
        assert!(trusted_prefix(v(1), names.into_iter()).is_empty());
        // No Return-Path (imported mail): as before.
        let names = ["Authentication-Results", "From"];
        assert_eq!(trusted_prefix(v(1), names.into_iter()), vec!["ar0"]);
    }
}
