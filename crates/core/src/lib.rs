//! Domain types shared across Tern: accounts, mailboxes, threads, emails,
//! identities, and small security-relevant value types.

mod account;
mod attachments;
mod bounce;
mod cards;
mod category;
mod compose;
mod contact;
mod dupes;
mod files;
mod filters;
pub mod health;
mod invoices;
mod labels;
mod later;
mod mail;
mod mailto;
pub mod mbox;
mod merge;
mod notes;
mod ops;
mod otp;
mod pgp;
mod search;
mod secret;
mod sender_check;
mod server_url;
mod settings;
mod settings_sync;
mod shop;
mod signature;
mod spaces;
mod spam;
mod typos;
mod vcard;

pub use account::{Account, AccountKey, AuthMethod};
pub use attachments::{
    AttachmentFilter, AttachmentItem, AttachmentKind, LOGO_MAX_SIZE, classify_attachment,
    is_inline_decoration,
};
pub use bounce::{
    Bounce, BounceReason, BouncedRecipient, bounce_reason, parse_bounce, returned_headers,
};
pub use cards::{CardKind, SmartCard, smart_cards};
pub use category::{
    ListHeaders, MailCategory, Unsubscribe, UnsubscribeMethod, classify, is_automated_sender,
    unsubscribe_info, unsubscribe_method,
};
pub use compose::{
    AddressError, ComposeContext, ComposeKind, Draft, DraftAttachment, Identity, Template,
    is_valid_email, parse_addresses, prefixed_subject,
};
pub use contact::{
    AddressBook, Contact, ContactEntry, Label, PhotoRef, address_book_from_json, card_for_new,
    contact_from_card, merge_patch, new_uid, normalize_imported, parse_birthday, patch_for,
};
pub use dupes::{DuplicateReason, duplicate_groups, merge_contacts, phone_key};
pub use files::{FileNode, check_file_name, numbered_name, parse_utc};
pub use filters::{
    Action as FilterAction, Condition, Field, Filters, MaskedAddress, Op, Rule, SCREENER_FOLDER,
    SCRIPT_NAME, Screener, SenderEntry, Vacation, filters_from_script, masked_address, masked_tag,
    sender_entry, sender_rule, sieve_script, sieve_script_fitting, sieve_script_with, tag_for,
    tag_of, validate as validate_filters,
};
pub use invoices::{
    DEFAULT_INVOICE_FOLDER, INVOICE_KEYWORD, InvoiceCollector, invoice_file_name, is_invoice,
    is_pdf,
};
pub use labels::{
    ASSIGNED_PREFIX, LabelDef, MUTED, PAID, PINNED, REPLY_LATER, REPLYING_PREFIX, TEAM_NOTE,
    assigned_keyword, assignee, default_labels, is_cached_keyword, is_label_keyword, keyword_for,
    normalize_labels, resolve_label,
};
pub use later::{
    FOLLOW_UP, FOLLOW_UP_PREFIX, SNOOZE_PREFIX, follow_up_due, follow_up_keyword, format_utc,
    snooze_keyword, snooze_until,
};
pub use mail::{
    Address, Attachment, BodyPart, EmailSummary, EmailView, FullEmail, InlinePart, MailDate,
    Mailbox, MailboxRights, SignatureOffer, Thread, ThreadPage, check_mailbox_name,
};
pub use mailto::{MAX_MAILTO_LEN, Mailto, Shared, from_shared, mailto_from_args, parse_mailto};
pub use merge::{MergePerson, fill_merge, first_name_for, has_merge_fields};
pub use notes::{MAX_NOTE, NOTES_FILE, Note, NotesFile, NotesLocal};
pub use ops::{EmailOp, MailboxTarget, QueuedOp};
pub use otp::one_time_code;
pub use pgp::{PgpProblem, PgpSignature, PgpView};
pub use search::{SearchQuery, parse_date, parse_search};
pub use secret::Secret;
pub use sender_check::{CheckResult, SenderCheck, SenderVerdict, sender_check};
pub use server_url::{ServerUrl, ServerUrlError};
pub use settings::{
    ACCENTS, DEFAULT_VIDEO_SERVER, Density, MarkRead, NOTIFY_SOUNDS, ReceiptPolicy, ReplyPosition,
    SavedSearch, Settings, Theme, video_server,
};
pub use settings_sync::{
    LOOK, NOTIFY, SETTINGS_FILE, SETTINGS_FOLDER, SYNCED, SettingsFile, SyncMeta, SyncStep,
    look_part, sync_step,
};
pub use shop::{ShopOrder, shop_orders};
pub use signature::{SignatureDetails, signature_details};
pub use spaces::{
    KeepInTouch, SHARED_MAIL_DOMAINS, Space, SpaceFolder, clean_domain, normalize_keep_in_touch,
    normalize_spaces,
};
pub use spam::{SpamInfo, spam_info};
pub use typos::{fix_address, fix_domain};
pub use vcard::{cards_to_vcard, escape_text, fold_line};

/// Name of the application, used for keyring service names, data directories, etc.
pub const APP_NAME: &str = "Tern";

/// Reverse-DNS identifier; also the keyring service name.
pub const APP_ID: &str = "dev.tern.app";

/// Version of the Tern core crates.
pub const VERSION: &str = env!("CARGO_PKG_VERSION");

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn version_is_set() {
        assert!(!VERSION.is_empty());
    }
}
