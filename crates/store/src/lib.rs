//! Local storage for Tern: the SQLite cache ([`Store`]) and, for migrating
//! milestone-2 installs, the legacy `accounts.json` ([`AccountsFile`]).

mod accounts;
mod db;

pub use accounts::AccountsFile;
pub use db::{
    AttachmentHit, AttachmentToRead, CachedAvatar, CachedBrand, CachedLogo, CategoryCounts,
    CertOffer, Flock, FlockLink, FlockPerson, FrequentSender, GRAVATAR_MAX_AGE_SECS, KeyOffer,
    MailStats, MoneyMail, NudgeRow, Nudges, PendingContact, PgpKeyRow, PgpOwnKey, PgpPrefs,
    RemoteAllow, ScreenedSender, SenderCount, SmimeCertRow, SmimeOwnRow, SpaceMail, SpacePulse,
    SpaceSuggestion, SpaceText, StateKind, Store, Suggestion, TabCount, ThreadText, UnifiedView,
    WeekMail, WeekStat, fts_match,
};

#[derive(Debug, thiserror::Error)]
pub enum StoreError {
    #[error("could not read or write {path}: {source}")]
    Io {
        path: String,
        #[source]
        source: std::io::Error,
    },
    #[error("local database error: {0}")]
    Db(String),
    #[error("{path} is corrupt: {source}")]
    Corrupt {
        path: String,
        #[source]
        source: serde_json::Error,
    },
}
