//! Mail filters and out-of-office reply (stored on the server; online only).

use tern_core::Filters;
use tern_jmap::FilterState;
use tern_sync::with_db;

use crate::accounts::AccountService;
use crate::error::{CommandError, ErrorKind};

fn offline() -> CommandError {
    CommandError::new(
        ErrorKind::NotConnected,
        "filters and the out-of-office reply are stored on your mail server: connect to change them",
    )
}

pub async fn load(svc: &AccountService, account: &str) -> Result<FilterState, CommandError> {
    svc.require(account).await?;
    let engine = svc.engine(account).ok_or_else(offline)?;
    Ok(engine.server().load_filters().await?)
}

pub async fn save(
    svc: &AccountService,
    account: &str,
    filters: Filters,
) -> Result<FilterState, CommandError> {
    let key = svc.require(account).await?.key.as_str().to_owned();
    tern_core::validate_filters(&filters)
        .map_err(|m| CommandError::new(ErrorKind::InvalidInput, m))?;
    let engine = svc.engine(account).ok_or_else(offline)?;
    // The out-of-office reply only answers mail sent to this account's addresses.
    let own: Vec<String> = with_db(svc.db(), move |s| s.identities(&key))
        .await?
        .into_iter()
        .map(|i| i.email)
        .collect();
    engine.server().save_filters(&filters, &own).await?;
    Ok(engine.server().load_filters().await?)
}
