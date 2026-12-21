//! Mail domain types as the UI sees them.

use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Mailbox {
    pub id: String,
    pub name: String,
    pub parent_id: Option<String>,
    /// JMAP role in lower case (`inbox`, `sent`, `trash`, ...), if any.
    pub role: Option<String>,
    pub sort_order: u32,
    pub total_emails: u32,
    pub unread_emails: u32,
    pub total_threads: u32,
    pub unread_threads: u32,
    /// What the user may do with the folder (`myRights`); `None` = unknown
    /// (cached before rights were stored).
    #[serde(default)]
    pub rights: Option<MailboxRights>,
}

/// A folder name as typed, trimmed and checked. `/` is refused: IMAP
/// clients of the same server show it as a folder separator.
pub fn check_mailbox_name(name: &str) -> Result<String, String> {
    let n = name.trim();
    if n.is_empty() {
        return Err("give it a name".into());
    }
    if let Some(c) = n.chars().find(|c| *c == '/' || c.is_control()) {
        return Err(format!("names can't contain this character: {c}"));
    }
    if n.chars().count() > 255 {
        return Err("that name is too long".into());
    }
    Ok(n.to_owned())
}

/// The parts of a mailbox's `myRights` that Tern acts on.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MailboxRights {
    pub may_set_seen: bool,
    pub may_create_child: bool,
    pub may_rename: bool,
    pub may_delete: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Address {
    pub name: Option<String>,
    pub email: String,
}

/// One row of the message list: the newest email of a thread in the mailbox.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct EmailSummary {
    pub id: String,
    pub thread_id: String,
    pub mailbox_ids: Vec<String>,
    pub from: Vec<Address>,
    pub to: Vec<Address>,
    pub subject: String,
    pub preview: String,
    /// Unix timestamp (seconds).
    pub received_at: i64,
    pub seen: bool,
    pub flagged: bool,
    pub answered: bool,
    pub has_attachment: bool,
    /// Number of emails in the whole thread (all mailboxes).
    pub thread_size: u32,
    /// Sent mail that came back because nobody replied (`$followup`).
    #[serde(default)]
    pub follow_up: bool,
    /// A follow-up reminder waits until then (`$followup-<time>`, unix seconds).
    #[serde(default)]
    pub follow_up_at: Option<i64>,
    /// Inbox tab (people / newsletters / notifications).
    #[serde(default)]
    pub category: crate::MailCategory,
    /// How to leave the mailing list (`List-Unsubscribe`), if it says.
    #[serde(default)]
    pub unsubscribe: Option<crate::Unsubscribe>,
    /// Label keywords on the email (`tern_core::is_label_keyword`), sorted.
    #[serde(default)]
    pub labels: Vec<String>,
    /// A one-time code in the subject or preview (`one_time_code`).
    #[serde(default)]
    pub code: Option<String>,
    /// The From domain when the server's DMARC check passed for it
    /// ([`crate::SenderCheck::brand_domain`]): only then may a brand logo show.
    /// Known once the body is cached (`Store::put_body`); list fetches leave it empty.
    #[serde(default)]
    pub brand: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ThreadPage {
    pub position: u32,
    pub total: Option<u32>,
    pub items: Vec<EmailSummary>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Attachment {
    pub blob_id: String,
    pub name: Option<String>,
    pub mime_type: String,
    pub size: u64,
}

/// A fully rendered email for the reader.
/// Details from a sender's signature to offer for their contact.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct SignatureOffer {
    /// The sender's contact in this account (None: not a contact yet).
    pub contact_id: Option<String>,
    pub phones: Vec<crate::ContactEntry>,
    pub title: Option<String>,
    pub organization: Option<String>,
}

/// A date mentioned in a mail (found by `tern_calendar::find_dates`).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct MailDate {
    pub phrase: String,
    pub start_utc: i64,
    pub end_utc: i64,
    pub all_day: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct EmailView {
    pub id: String,
    pub thread_id: String,
    pub from: Vec<Address>,
    pub to: Vec<Address>,
    pub cc: Vec<Address>,
    pub reply_to: Vec<Address>,
    pub subject: String,
    pub preview: String,
    pub received_at: i64,
    pub sent_at: Option<i64>,
    pub seen: bool,
    pub flagged: bool,
    /// Sanitized, self-contained HTML document for a sandboxed iframe.
    pub body_document: String,
    pub remote_blocked: u32,
    /// Remote content is allowed for this message (or its sender) and was loaded.
    pub remote_allowed: bool,
    /// The server cut the body short (very large message).
    pub truncated: bool,
    pub attachments: Vec<Attachment>,
    /// SPF / DKIM / DMARC as the server recorded them (none for local or old cached mail).
    pub sender_check: Option<crate::SenderCheck>,
    /// The sender asks for a read receipt, not yet answered: send it to this address.
    pub receipt_requested: Option<Address>,
    /// Sent to one of my masked addresses: its tag (`me+tag@…`).
    #[serde(default)]
    pub masked_tag: Option<String>,
    /// Dates mentioned in the text ("Thursday at 3 pm"), to add to the calendar.
    #[serde(default)]
    pub dates: Vec<MailDate>,
    /// Contact details from the sender's signature that their contact doesn't
    /// have yet (or all of them when they aren't a contact).
    #[serde(default)]
    pub signature: Option<SignatureOffer>,
    /// This message is a read receipt (parse it with `read_receipt`).
    pub is_receipt: bool,
    /// This message is a bounce: who wasn't reached and why.
    #[serde(default)]
    pub bounce: Option<crate::Bounce>,
    /// `Message-ID` and `References` (without `<>`): the conversation's reply tree.
    #[serde(default)]
    pub message_id: Option<String>,
    #[serde(default)]
    pub references: Vec<String>,
    /// The message lies in Drafts (e.g. an unsent reply in this conversation).
    #[serde(default)]
    pub is_draft: bool,
    /// An internal team note (imported by Tern with `$tern-note`).
    #[serde(default)]
    pub team_note: bool,
    /// The message sets its own colours (designed mail): always shown on white.
    #[serde(default)]
    pub own_colors: bool,
    /// How Tern would unsubscribe from the list this came from (`List-Unsubscribe`).
    #[serde(default)]
    pub unsubscribe: Option<crate::UnsubscribeMethod>,
    /// Sent mail that came back because nobody replied (`$followup`).
    #[serde(default)]
    pub follow_up: bool,
    /// Links whose text names another site than they open, or that go to a
    /// raw IP address or a lookalike name (marked in the body).
    #[serde(default)]
    pub link_warnings: u32,
    /// Domains of tracking pixels in the message (never loaded).
    #[serde(default)]
    pub trackers: Vec<String>,
    /// A one-time code in the message ("Copy code").
    #[serde(default)]
    pub code: Option<String>,
    /// Reservations, parcels and events the sender described (schema.org).
    #[serde(default)]
    pub cards: Vec<crate::SmartCard>,
    /// A scheduling poll Tern sent (the reader shows the answers).
    #[serde(default)]
    pub poll: bool,
    /// Stalwart's spam verdict.
    #[serde(default)]
    pub spam: Option<crate::SpamInfo>,
    /// Blob ids of attachments that can run code when opened (programs,
    /// scripts, macro documents, "invoice.pdf.exe").
    #[serde(default)]
    pub risky_attachments: Vec<String>,
    /// OpenPGP encryption / signature of the message, if it has any.
    #[serde(default)]
    pub pgp: Option<crate::PgpView>,
}

// --- Raw (unsanitized) email for the reader pipeline and the body cache ---

/// One piece of the displayable body, in order.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum BodyPart {
    Html(String),
    Text(String),
    /// An image that is itself part of the body sequence.
    Image {
        blob_id: String,
        mime_type: String,
        size: u64,
    },
}

/// A non-body part with a Content-ID, potentially referenced as `cid:` from HTML.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct InlinePart {
    /// Content-ID without angle brackets.
    pub cid: String,
    pub blob_id: String,
    pub mime_type: String,
    pub size: u64,
}

/// An email with everything the reader needs, before sanitizing.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FullEmail {
    pub id: String,
    pub thread_id: String,
    /// `Message-ID` / `References` (without `<>`), for replying. Absent in
    /// bodies cached before milestone 6, hence the defaults.
    #[serde(default)]
    pub message_id: Vec<String>,
    #[serde(default)]
    pub references: Vec<String>,
    #[serde(default)]
    pub bcc: Vec<Address>,
    pub from: Vec<Address>,
    pub to: Vec<Address>,
    pub cc: Vec<Address>,
    pub reply_to: Vec<Address>,
    pub subject: String,
    pub preview: String,
    pub received_at: i64,
    pub sent_at: Option<i64>,
    pub seen: bool,
    pub flagged: bool,
    pub body: Vec<BodyPart>,
    pub inline_parts: Vec<InlinePart>,
    /// All non-body parts, including inline ones (the app hides those it embedded).
    pub attachments: Vec<(Attachment, Option<String>)>,
    pub truncated: bool,
    /// Stalwart's spam verdict (topmost X-Spam-* headers); none for local or old cached mail.
    #[serde(default)]
    pub spam: Option<crate::SpamInfo>,
    /// From the topmost `Authentication-Results` header (see [`crate::sender_check`]).
    #[serde(default)]
    pub sender_check: Option<crate::SenderCheck>,
    /// The check only counted the server's own headers (above the first
    /// `Return-Path`). Bodies cached before 0.1.38 lack this and are fetched again
    /// when they claim a DMARC pass ([`FullEmail::needs_recheck`]).
    #[serde(default)]
    pub trusted_check: bool,
    /// Where the sender wants a read receipt (Disposition-Notification-To).
    #[serde(default)]
    pub receipt_to: Vec<Address>,
    /// A receipt was sent or declined (`$mdnsent`).
    #[serde(default)]
    pub mdn_sent: bool,
    /// The whole message's blob when it *is* a read receipt (multipart/report
    /// with a disposition notification), for `MDN/parse`.
    #[serde(default)]
    pub receipt_report: Option<String>,
    /// The whole message's blob (raw RFC 5322), to check a PGP/MIME
    /// signature. Absent in bodies cached before PGP support.
    #[serde(default)]
    pub blob_id: Option<String>,
    /// The `Autocrypt` header (sender's public key), if any.
    #[serde(default)]
    pub autocrypt: Option<String>,
    /// A scheduling poll's times (`X-Tern-Poll`, see `tern_calendar::decode_poll`).
    #[serde(default)]
    pub poll: Option<String>,
}

impl FullEmail {
    /// A body cached before the sender check ignored forged headers that claims a
    /// DMARC pass: fetch it again before trusting it (brand logos, "Verified").
    pub fn needs_recheck(&self) -> bool {
        !self.trusted_check
            && self
                .sender_check
                .as_ref()
                .and_then(|c| c.dmarc.as_ref())
                .is_some_and(|d| d.result == "pass")
    }
}

/// A JMAP thread: the ids of its emails, oldest first.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Thread {
    pub id: String,
    pub email_ids: Vec<String>,
}
