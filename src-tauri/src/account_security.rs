//! Settings › Accounts › Sign-in and security (Stalwart's own objects; see
//! `tern_jmap::account_security`). Online only. Two-step verification and new
//! passkeys are handled on the server's own account page (opened in the browser),
//! never here: Stalwart doesn't check the first code when 2FA is switched on.

use serde::Serialize;
use tern_core::{AuthMethod, Secret};
use tern_jmap::SecurityOverview;

use crate::accounts::AccountService;
use crate::error::{CommandError, ErrorKind};

/// The overview plus what only the app knows.
#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Security {
    #[serde(flatten)]
    pub overview: SecurityOverview,
    /// OAuth client id of this Tern's own sign-in (to mark "this device").
    pub own_client_id: Option<String>,
    /// Tern signs in to this account with a password (a 2FA switch would stop it).
    pub signs_in_with_password: bool,
    /// The server's own account page (Stalwart: `/account`).
    pub manage_url: String,
}

fn offline() -> CommandError {
    CommandError::new(
        ErrorKind::NotConnected,
        "sign-in settings are managed on your mail server: connect first",
    )
}

async fn engine(
    svc: &AccountService,
    account: &str,
) -> Result<(tern_core::Account, crate::accounts::Engine), CommandError> {
    let acc = svc.require(account).await?;
    if acc.shared_from.is_some() {
        return Err(CommandError::new(
            ErrorKind::InvalidInput,
            "that isn't possible for a shared account",
        ));
    }
    let engine = svc.engine(account).ok_or_else(offline)?;
    Ok((acc, engine))
}

pub async fn overview(svc: &AccountService, account: &str) -> Result<Security, CommandError> {
    let (acc, engine) = engine(svc, account).await?;
    let overview = engine.server().security_overview().await?;
    let own_client_id = match &acc.auth {
        AuthMethod::OAuth { client_id, .. } => Some(client_id.clone()),
        AuthMethod::Basic => None,
    };
    Ok(Security {
        overview,
        own_client_id,
        signs_in_with_password: matches!(acc.auth, AuthMethod::Basic),
        manage_url: format!("{}/account", acc.server.as_str()),
    })
}

/// Change the password; returns whether Tern's own stored sign-in was updated.
pub async fn change_password(
    svc: &AccountService,
    account: &str,
    current: Secret,
    new: Secret,
) -> Result<bool, CommandError> {
    if current.is_empty() {
        return Err(CommandError::new(
            ErrorKind::InvalidInput,
            "enter your current password",
        ));
    }
    if new.expose().chars().count() < 8 {
        return Err(CommandError::new(
            ErrorKind::InvalidInput,
            "the new password needs at least 8 characters",
        ));
    }
    let (_, engine) = engine(svc, account).await?;
    engine
        .server()
        .change_password(&current, &new)
        .await
        .map_err(|e| match e {
            tern_jmap::JmapError::Rejected(m) if m.contains("Current secret is incorrect") => {
                CommandError::new(ErrorKind::InvalidInput, "the current password is wrong")
            }
            other => other.into(),
        })?;
    svc.password_changed(account, &current, &new).await
}

pub async fn revoke_grant(
    svc: &AccountService,
    account: &str,
    id: &str,
) -> Result<(), CommandError> {
    let (_, engine) = engine(svc, account).await?;
    Ok(engine.server().revoke_grant(id).await?)
}

pub async fn delete_passkey(
    svc: &AccountService,
    account: &str,
    id: &str,
) -> Result<(), CommandError> {
    let (_, engine) = engine(svc, account).await?;
    Ok(engine.server().delete_passkey(id).await?)
}

/// Deleted items the server keeps (Stalwart Enterprise; `Unavailable` elsewhere).
pub async fn archived(
    svc: &AccountService,
    account: &str,
) -> Result<tern_jmap::Archive, CommandError> {
    let (_, engine) = engine(svc, account).await?;
    Ok(engine.server().archived_items().await?)
}

/// Ask the server to put an item back; the account syncs soon after.
pub async fn restore_archived(
    svc: &AccountService,
    account: &str,
    id: &str,
) -> Result<(), CommandError> {
    let (_, engine) = engine(svc, account).await?;
    engine.server().restore_archived(id).await?;
    svc.kick(account).await;
    Ok(())
}
