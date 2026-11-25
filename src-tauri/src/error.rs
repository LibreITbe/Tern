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
    AlreadySignedIn,
    NotConnected,
    Internal,
}

#[derive(Debug, Clone, Serialize)]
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
            JmapError::Server(_) => ErrorKind::Server,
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

impl From<tokio::task::JoinError> for CommandError {
    fn from(e: tokio::task::JoinError) -> Self {
        Self::new(ErrorKind::Internal, e.to_string())
    }
}
