//! Account lifecycle: sign in with basic auth, reconnect on start-up, sign out.
//!
//! The MVP supports a single account; the storage format already holds a list
//! so multiple accounts can come later.

use std::sync::Arc;

use tern_auth::SecretStore;
use tern_core::{Account, Secret, ServerUrl};
use tern_jmap::{Credentials, JmapClient};
use tern_store::AccountsFile;
use tokio::sync::Mutex;

use crate::error::{CommandError, ErrorKind};

pub struct AccountService {
    file: AccountsFile,
    secrets: Arc<dyn SecretStore>,
    client: Mutex<Option<Arc<JmapClient>>>,
}

impl AccountService {
    pub fn new(file: AccountsFile, secrets: Arc<dyn SecretStore>) -> Self {
        Self {
            file,
            secrets,
            client: Mutex::new(None),
        }
    }

    /// The configured account, if any. Does not touch the network.
    pub async fn current(&self) -> Result<Option<Account>, CommandError> {
        let file = self.file.clone();
        let accounts = tokio::task::spawn_blocking(move || file.load()).await??;
        Ok(accounts.into_iter().next())
    }

    /// Verify credentials against the server, then store the account and its
    /// password. Nothing is stored if the server rejects the login.
    pub async fn login_basic(
        &self,
        server: &str,
        username: &str,
        password: Secret,
    ) -> Result<Account, CommandError> {
        let server = ServerUrl::parse(server)?;
        let username = username.trim();
        if username.is_empty() {
            return Err(CommandError::new(
                ErrorKind::InvalidInput,
                "enter a username",
            ));
        }
        if password.is_empty() {
            return Err(CommandError::new(
                ErrorKind::InvalidInput,
                "enter a password",
            ));
        }
        if let Some(existing) = self.current().await? {
            return Err(CommandError::new(
                ErrorKind::AlreadySignedIn,
                format!("already signed in as {}; sign out first", existing.key),
            ));
        }

        let creds = Credentials::Basic {
            username: username.to_owned(),
            password: password.clone(),
        };
        let client = JmapClient::connect(&server, &creds).await?;
        let account = client.account(username);

        let (secrets, file, acc) = (self.secrets.clone(), self.file.clone(), account.clone());
        tokio::task::spawn_blocking(move || -> Result<(), CommandError> {
            secrets.set(&acc.key, &password)?;
            if let Err(e) = file.upsert(&acc) {
                // Don't leave an orphaned secret behind.
                let _ = secrets.delete(&acc.key);
                return Err(e.into());
            }
            Ok(())
        })
        .await??;

        *self.client.lock().await = Some(Arc::new(client));
        Ok(account)
    }

    /// Reconnect the stored account with the password from the keyring,
    /// refreshing the stored session URLs and capabilities.
    pub async fn connect(&self) -> Result<Account, CommandError> {
        let account = self
            .current()
            .await?
            .ok_or_else(|| CommandError::new(ErrorKind::NeedsLogin, "no account configured"))?;

        let (secrets, key) = (self.secrets.clone(), account.key.clone());
        let password = tokio::task::spawn_blocking(move || secrets.get(&key))
            .await??
            .ok_or_else(|| {
                CommandError::new(
                    ErrorKind::NeedsLogin,
                    "the saved password is missing from the keyring; sign in again",
                )
            })?;

        let creds = Credentials::Basic {
            username: account.username.clone(),
            password,
        };
        let client = JmapClient::connect(&account.server, &creds).await?;
        let refreshed = client.account(&account.username);
        if refreshed != account {
            let (file, acc) = (self.file.clone(), refreshed.clone());
            tokio::task::spawn_blocking(move || file.upsert(&acc)).await??;
        }
        *self.client.lock().await = Some(Arc::new(client));
        Ok(refreshed)
    }

    /// Forget the account: drop the connection, delete the secret and the record.
    pub async fn logout(&self) -> Result<(), CommandError> {
        *self.client.lock().await = None;
        let Some(account) = self.current().await? else {
            return Ok(());
        };
        let (secrets, file) = (self.secrets.clone(), self.file.clone());
        tokio::task::spawn_blocking(move || -> Result<(), CommandError> {
            secrets.delete(&account.key)?;
            file.remove(&account.key)?;
            Ok(())
        })
        .await?
    }

    /// The live connection, for mail commands.
    pub async fn client(&self) -> Result<Arc<JmapClient>, CommandError> {
        self.client.lock().await.clone().ok_or_else(|| {
            CommandError::new(ErrorKind::NotConnected, "not connected to the mail server")
        })
    }

    #[cfg(test)]
    pub async fn is_connected(&self) -> bool {
        self.client.lock().await.is_some()
    }
}

#[cfg(test)]
mod tests;
