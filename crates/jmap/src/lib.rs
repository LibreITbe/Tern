//! JMAP client wrapper for Tern.
//!
//! Wraps the `jmap-client` crate so the rest of the app depends on our types,
//! not the crate's. Raw requests for methods the crate lacks go here too.
//! Handles session discovery (`/.well-known/jmap`); method batching and push
//! come with later milestones.

mod calendars;
mod compose;
mod contacts;
mod error;
mod files;
mod filters;
mod later;
mod mail;
mod mdn;
mod raw;
mod server;

use std::time::Duration;

use jmap_client::client::Client;
use tern_core::{Account, AccountKey, Secret, ServerUrl};

pub use compose::{Hold, OutgoingMessage, OutgoingPart, PartContent, Submitted};
pub use contacts::{CardSet, CardSetResult};
pub use error::JmapError;
pub use filters::FilterState;
pub use mdn::Receipt;
pub use raw::Quota;
pub use server::{
    Changes, MailServer, OpOutcome, PageStart, QueryPage, Snapshot, StateChange, search_filter,
};
pub use tern_core::{BodyPart, FullEmail, InlinePart};

/// Capability a server must offer for Tern to be useful.
pub const CAP_MAIL: &str = "urn:ietf:params:jmap:mail";

const TIMEOUT: Duration = Duration::from_secs(15);

/// How to authenticate against the JMAP server.
#[derive(Debug, Clone)]
pub enum Credentials {
    Basic {
        username: String,
        password: Secret,
    },
    /// OIDC access token (milestone 8).
    Bearer(Secret),
}

impl Credentials {
    fn to_jmap(&self) -> jmap_client::client::Credentials {
        match self {
            Credentials::Basic { username, password } => {
                jmap_client::client::Credentials::basic(username, password.expose())
            }
            Credentials::Bearer(token) => jmap_client::client::Credentials::bearer(token.expose()),
        }
    }
}

/// An authenticated connection to a JMAP server.
pub struct JmapClient {
    inner: Client,
    server: ServerUrl,
    mail_account_id: String,
    /// The server's `maxConcurrentRequests` (Stalwart: 4). Sync, searches,
    /// downloads and sends can overlap; going over the limit fails requests.
    limit: std::sync::Arc<tokio::sync::Semaphore>,
}

impl std::fmt::Debug for JmapClient {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("JmapClient")
            .field("server", &self.server)
            .field("mail_account_id", &self.mail_account_id)
            .finish_non_exhaustive()
    }
}

impl JmapClient {
    /// Discover the session via `/.well-known/jmap` and authenticate.
    ///
    /// Redirects are only followed to the server's own host. Fails with
    /// [`JmapError::NoMailAccount`] if the server has no JMAP Mail account for the user.
    pub async fn connect(server: &ServerUrl, credentials: &Credentials) -> Result<Self, JmapError> {
        let mut inner = Client::new()
            .credentials(credentials.to_jmap())
            .follow_redirects([server.host()])
            .timeout(TIMEOUT)
            .connect(server.as_str())
            .await
            .map_err(JmapError::from_client)?;

        let session = inner.session();
        if !session.capabilities().any(|c| c == CAP_MAIL) {
            return Err(JmapError::NoMailAccount);
        }
        let mail_account_id = session
            .primary_accounts()
            .find(|(cap, _)| cap.as_str() == CAP_MAIL)
            .map(|(_, id)| id.clone())
            .ok_or(JmapError::NoMailAccount)?;

        // Blob downloads use the client's default account; make that the mail account.
        inner.set_default_account_id(&mail_account_id);
        let max = match inner.session().capability(jmap_client::URI::Core.as_ref()) {
            Some(jmap_client::core::session::Capabilities::Core(core)) => {
                core.max_concurrent_requests()
            }
            _ => 4,
        };
        Ok(Self {
            limit: std::sync::Arc::new(tokio::sync::Semaphore::new(max.clamp(1, 16))),
            inner,
            server: server.clone(),
            mail_account_id,
        })
    }

    /// Wait for a request slot (held for the duration of one HTTP request).
    pub(crate) async fn permit(&self) -> tokio::sync::SemaphorePermit<'_> {
        self.limit
            .acquire()
            .await
            .expect("semaphore is never closed")
    }

    /// The login name the server reports for this session.
    pub fn username(&self) -> String {
        self.inner.session().username().to_owned()
    }

    /// The JMAP `accountId` of the user's primary mail account.
    pub fn mail_account_id(&self) -> &str {
        &self.mail_account_id
    }

    /// Build the persistent [`Account`] record from the discovered session.
    pub fn account(&self, username: &str) -> Account {
        let session = self.inner.session();
        let display_name = session
            .account(&self.mail_account_id)
            .map(|a| a.name().to_owned())
            .filter(|n| !n.is_empty())
            .unwrap_or_else(|| session.username().to_owned());
        let mut capabilities: Vec<String> = session.capabilities().cloned().collect();
        capabilities.sort();
        Account {
            key: AccountKey::new(&self.server, username),
            server: self.server.clone(),
            username: username.to_owned(),
            display_name,
            jmap_account_id: self.mail_account_id.clone(),
            session_url: self.inner.session_url().to_owned(),
            api_url: session.api_url().to_owned(),
            event_source_url: session.event_source_url().to_owned(),
            upload_url: session.upload_url().to_owned(),
            download_url: session.download_url().to_owned(),
            capabilities,
            auth: Default::default(),
        }
    }
}

#[cfg(test)]
mod tests;
