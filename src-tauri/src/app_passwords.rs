//! Settings › Accounts › App passwords (Stalwart `x:AppPassword`, the user's own).
//! Online only. A new password's secret goes to the UI once, to be shown and
//! copied; it is never stored or logged by Tern.

use serde::Serialize;
use tern_jmap::AppPassword;

use crate::accounts::AccountService;
use crate::error::{CommandError, ErrorKind};

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct CreatedAppPassword {
    pub id: String,
    /// Shown once; the server keeps only a hash.
    pub secret: String,
}

fn offline() -> CommandError {
    CommandError::new(
        ErrorKind::NotConnected,
        "app passwords are managed on your mail server: connect first",
    )
}

async fn engine(
    svc: &AccountService,
    account: &str,
) -> Result<crate::accounts::Engine, CommandError> {
    let acc = svc.require(account).await?;
    if acc.shared_from.is_some() {
        return Err(CommandError::new(
            ErrorKind::InvalidInput,
            "that isn't possible for a shared account",
        ));
    }
    svc.engine(account).ok_or_else(offline)
}

pub async fn list(svc: &AccountService, account: &str) -> Result<Vec<AppPassword>, CommandError> {
    Ok(engine(svc, account).await?.server().app_passwords().await?)
}

pub async fn create(
    svc: &AccountService,
    account: &str,
    description: &str,
) -> Result<CreatedAppPassword, CommandError> {
    let description = description.trim();
    if description.is_empty() || description.chars().count() > 100 {
        return Err(CommandError::new(
            ErrorKind::InvalidInput,
            "give the app password a name (up to 100 characters)",
        ));
    }
    let created = engine(svc, account)
        .await?
        .server()
        .create_app_password(description)
        .await?;
    Ok(CreatedAppPassword {
        id: created.id,
        secret: created.secret.expose().to_owned(),
    })
}

pub async fn delete(svc: &AccountService, account: &str, id: &str) -> Result<(), CommandError> {
    Ok(engine(svc, account)
        .await?
        .server()
        .delete_app_password(id)
        .await?)
}
