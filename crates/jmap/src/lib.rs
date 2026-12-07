//! JMAP client wrapper for Tern.
//!
//! Wraps the `jmap-client` crate so the rest of the app depends on our types,
//! not the crate's. Raw requests for methods the crate lacks go here too.
//! Handles session discovery (`/.well-known/jmap`); method batching and push
//! come with later milestones.

mod account_security;
mod app_passwords;
mod archived;
mod attachments;
mod autodiscover;
mod bounce;
mod calendars;
mod cleanup;
mod compose;
mod contacts;
mod error;
mod feeds;
mod files;
mod filters;
mod folders;
pub mod health;
mod identities;
mod later;
pub use later::ComingBack;
mod mail;
mod masked_email;
mod mdn;
mod notices;
mod pgp;
mod raw;
mod sender_lists;
mod server;
mod sharing;
mod templates;
mod transfer;

use std::time::Duration;

use jmap_client::client::Client;
use tern_core::{Account, AccountKey, Secret, ServerUrl};

pub use account_security::{OAuthGrant, Passkey, SecurityOverview};
pub use app_passwords::{AppPassword, NewAppPassword};
pub use archived::{Archive, ArchivedItem};
pub use attachments::{AttachmentPage, InvoiceMail, OrderMail};
pub use autodiscover::{Discovered, SignIn, Via, discover as discover_server, email_domain};
pub use calendars::EventBatch;
pub use cleanup::{BigAttachment, BigEmail, SenderStat};
pub use compose::{Hold, OutgoingMessage, OutgoingPart, PartContent, Submitted};
pub use contacts::{CardSet, CardSetResult};
pub use error::JmapError;
pub use feeds::{MAX_FEED, fetch_feed};
pub use filters::FilterState;
pub use identities::IdentityEdit;
pub use masked_email::{MaskedEmail, masked_prefix};
pub use mdn::Receipt;
pub use notices::{Actor, EventChange, EventNotice, ShareNotice};
pub use pgp::{AtRest, set_send_headers};
pub use raw::Quota;
pub use sender_lists::{ListedSender, SenderList, stalwart_address};
pub use server::{
    Changes, MailServer, OpOutcome, PageStart, QueryPage, Snapshot, StateChange, search_filter,
};
pub use sharing::{Access, Share, ShareKind};
pub use templates::TEMPLATES_FOLDER;
pub use tern_core::{BodyPart, FullEmail, InlinePart};
pub use transfer::{ExportEmail, ImportItem, Imported, Upload};

/// Capability a server must offer for Tern to be useful.
pub const CAP_MAIL: &str = "urn:ietf:params:jmap:mail";
pub const CAP_CORE: &str = "urn:ietf:params:jmap:core";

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
    /// Shared by every client of the same user on the same server (the limit
    /// is per user, and shared mail runs as its own session).
    limit: std::sync::Arc<tokio::sync::Semaphore>,
    /// A shared (not the user's own) account: mail and/or calendars only,
    /// no sending (named for its first use: shared mail).
    mail_only: bool,
    /// What a shared account actually holds (see [`JmapClient::probe_shared`]).
    shared_mail: bool,
    shared_calendars: bool,
}

/// Mail accounts others shared with this user (from the session).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SharedAccount {
    pub id: String,
    pub name: String,
    pub read_only: bool,
    /// Mail folders / calendars are shared through it (filled in by
    /// [`JmapClient::probe_shared`]; Stalwart lists every capability anyway).
    pub mail: bool,
    pub calendars: bool,
}

/// One request limiter per user and server.
fn limiter(server: &ServerUrl, user: &str, max: usize) -> std::sync::Arc<tokio::sync::Semaphore> {
    use std::collections::HashMap;
    use std::sync::{Arc, Mutex, OnceLock};
    static LIMITS: OnceLock<Mutex<HashMap<String, Arc<tokio::sync::Semaphore>>>> = OnceLock::new();
    let mut map = LIMITS.get_or_init(Default::default).lock().unwrap();
    map.entry(format!("{user}@{}", server.as_str()))
        .or_insert_with(|| Arc::new(tokio::sync::Semaphore::new(max.clamp(1, 16))))
        .clone()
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
        let user = inner.session().username().to_owned();
        Ok(Self {
            limit: limiter(server, &user, max),
            inner,
            server: server.clone(),
            mail_account_id,
            mail_only: false,
            shared_mail: false,
            shared_calendars: false,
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

    /// Mail accounts others shared with this user.
    pub fn shared_accounts(&self) -> Vec<SharedAccount> {
        let session = self.inner.session();
        let mut list: Vec<SharedAccount> = session
            .accounts()
            .filter_map(|id| {
                let a = session.account(id)?;
                (!a.is_personal() && a.capabilities().any(|c| c == CAP_MAIL)).then(|| {
                    SharedAccount {
                        id: id.clone(),
                        name: a.name().to_owned(),
                        read_only: a.is_read_only(),
                        mail: false,
                        calendars: false,
                    }
                })
            })
            .collect();
        list.sort_by(|a, b| a.name.cmp(&b.name));
        list
    }

    /// Shared accounts as the server lists them *now* (the session read at
    /// connecting goes stale when someone shares or stops sharing).
    pub async fn current_shared_accounts(&self) -> Result<Vec<SharedAccount>, JmapError> {
        let session = self.raw_get(self.inner.session_url()).await?;
        let mut list: Vec<SharedAccount> = session["accounts"]
            .as_object()
            .into_iter()
            .flatten()
            .filter(|(_, a)| {
                a["isPersonal"] == false && a["accountCapabilities"].get(CAP_MAIL).is_some()
            })
            .map(|(id, a)| SharedAccount {
                id: id.clone(),
                name: a["name"].as_str().unwrap_or(id).to_owned(),
                read_only: a["isReadOnly"] == true,
                mail: false,
                calendars: false,
            })
            .collect();
        list.sort_by(|a, b| a.name.cmp(&b.name));
        Ok(list)
    }

    /// Work on a shared account instead of the user's own, holding mail
    /// and/or calendars (as [`Self::probe_shared`] found).
    pub fn use_shared(
        mut self,
        account_id: &str,
        mail: bool,
        calendars: bool,
    ) -> Result<Self, JmapError> {
        if !self.shared_accounts().iter().any(|a| a.id == account_id) {
            return Err(JmapError::NoMailAccount);
        }
        self.inner.set_default_account_id(account_id);
        self.mail_account_id = account_id.to_owned();
        self.mail_only = true;
        self.shared_mail = mail;
        self.shared_calendars = calendars;
        Ok(self)
    }

    /// Does this client sync mail (own accounts always; shared ones if folders are shared)?
    pub fn supports_mail(&self) -> bool {
        !self.mail_only || self.shared_mail
    }

    /// What is really shared through a shared account: (mail folders, calendars).
    /// Stalwart lists every capability on it but refuses the methods
    /// (`accountNotSupportedByMethod`) for kinds with nothing shared.
    pub async fn probe_shared(&self, account_id: &str) -> Result<(bool, bool), JmapError> {
        let has = |object: &'static str, cap: &'static str| async move {
            match self
                .raw_call(
                    &["urn:ietf:params:jmap:core", cap],
                    vec![(
                        &format!("{object}/get"),
                        serde_json::json!({"accountId": account_id, "properties": ["id"]}),
                    )],
                )
                .await
            {
                Ok(r) => Ok(r[0]["list"].as_array().is_some_and(|l| !l.is_empty())),
                Err(JmapError::Rejected(_)) => Ok(false),
                Err(e) => Err(e),
            }
        };
        Ok((
            has("Mailbox", CAP_MAIL).await?,
            has("Calendar", "urn:ietf:params:jmap:calendars").await?,
        ))
    }

    pub fn is_shared(&self) -> bool {
        self.mail_only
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
        // Session-wide plus the mail account's own (Stalwart lists e.g.
        // `mail:share` only per account).
        let mut capabilities: Vec<String> = session.capabilities().cloned().collect();
        if let Some(a) = session.account(&self.mail_account_id) {
            capabilities.extend(a.capabilities().cloned());
        }
        capabilities.sort();
        capabilities.dedup();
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
            shared_from: None,
        }
    }

    /// The [`Account`] record of a shared account, seen through `parent`.
    pub fn shared_account(parent: &Account, shared: &SharedAccount) -> Account {
        Account {
            key: AccountKey::shared(&parent.key, &shared.id),
            display_name: shared.name.clone(),
            jmap_account_id: shared.id.clone(),
            // Mail, and calendars when the account offers them (shared calendars).
            capabilities: std::iter::once(CAP_CORE)
                .chain(shared.mail.then_some(CAP_MAIL))
                .chain(shared.calendars.then_some("urn:ietf:params:jmap:calendars"))
                .map(str::to_owned)
                .collect(),
            shared_from: Some(parent.key.clone()),
            ..parent.clone()
        }
    }
}

#[cfg(test)]
mod tests;
