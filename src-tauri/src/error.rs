//! Errors as the UI sees them: a stable `kind` to branch on plus a
//! human-readable `message`. Messages never contain secrets.

use serde::Serialize;
use tern_auth::AuthError;
use tern_core::ServerUrlError;
use tern_jmap::JmapError;
use tern_store::StoreError;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub enum ErrorKind {
    InvalidInput,
    Unauthorized,
    TwoFactorRequired,
    Network,
    NotJmap,
    NoMailAccount,
    Server,
    Keyring,
    Storage,
    /// No account, or its secret is gone from the keyring: show the login form.
    NeedsLogin,
    NotConnected,
    /// The user cancelled (or let time out) a browser sign-in.
    Cancelled,
    /// The server refused a change.
    Rejected,
    /// An OpenPGP key needs its passphrase (the message ends in its fingerprint).
    PgpLocked,
    Internal,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct CommandError {
    pub kind: ErrorKind,
    pub message: String,
}

impl CommandError {
    pub fn new(kind: ErrorKind, message: impl Into<String>) -> Self {
        Self {
            kind,
            message: message.into(),
        }
    }
}

impl std::fmt::Display for CommandError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(&self.message)
    }
}

impl std::error::Error for CommandError {}

impl From<ServerUrlError> for CommandError {
    fn from(e: ServerUrlError) -> Self {
        Self::new(ErrorKind::InvalidInput, e.to_string())
    }
}

impl From<JmapError> for CommandError {
    fn from(e: JmapError) -> Self {
        let kind = match e {
            JmapError::Unauthorized => ErrorKind::Unauthorized,
            JmapError::TwoFactorRequired => ErrorKind::TwoFactorRequired,
            JmapError::Network(_) => ErrorKind::Network,
            JmapError::NotJmap(_) => ErrorKind::NotJmap,
            JmapError::NoMailAccount => ErrorKind::NoMailAccount,
            JmapError::Server(_)
            | JmapError::BlobNotFound
            | JmapError::CannotCalculateChanges
            | JmapError::AnchorNotFound => ErrorKind::Server,
            JmapError::Rejected(_) => ErrorKind::Rejected,
        };
        Self::new(kind, e.to_string())
    }
}

impl From<AuthError> for CommandError {
    fn from(e: AuthError) -> Self {
        Self::new(ErrorKind::Keyring, e.to_string())
    }
}

impl From<StoreError> for CommandError {
    fn from(e: StoreError) -> Self {
        Self::new(ErrorKind::Storage, e.to_string())
    }
}

impl From<tern_sync::SyncError> for CommandError {
    fn from(e: tern_sync::SyncError) -> Self {
        match e {
            tern_sync::SyncError::Jmap(e) => e.into(),
            tern_sync::SyncError::Store(e) => e.into(),
            tern_sync::SyncError::Internal(m) => Self::new(ErrorKind::Internal, m),
        }
    }
}

impl From<tokio::task::JoinError> for CommandError {
    fn from(e: tokio::task::JoinError) -> Self {
        Self::new(ErrorKind::Internal, e.to_string())
    }
}
