//! Sharing a mail folder with other people on the same server.

use tern_core::is_valid_email;
use tern_jmap::{Access, Share, ShareKind};

use crate::accounts::AccountService;
use crate::error::{CommandError, ErrorKind};

fn engine(
    svc: &AccountService,
    account: &str,
) -> Result<std::sync::Arc<tern_sync::SyncEngine<tern_jmap::JmapClient>>, CommandError> {
    svc.engine(account).ok_or_else(|| {
        CommandError::new(
            ErrorKind::NotConnected,
            "sharing needs a connection to your mail server",
        )
    })
}

pub async fn list(
    svc: &AccountService,
    account: &str,
    kind: ShareKind,
    id: &str,
) -> Result<Vec<Share>, CommandError> {
    Ok(engine(svc, account)?.server().shares(kind, id).await?)
}

/// Share with someone by address.
pub async fn add(
    svc: &AccountService,
    account: &str,
    kind: ShareKind,
    mailbox_id: &str,
    email: &str,
    access: Access,
) -> Result<Vec<Share>, CommandError> {
    if !is_valid_email(email.trim()) {
        return Err(CommandError::new(
            ErrorKind::InvalidInput,
            "enter an email address",
        ));
    }
    let engine = engine(svc, account)?;
    let server = engine.server();
    let found = server.find_principal(email).await.map_err(|e| match e {
        // Already a complete explanation.
        tern_jmap::JmapError::Rejected(m) => CommandError::new(ErrorKind::Rejected, m),
        other => other.into(),
    })?;
    let Some(principal) = found else {
        return Err(CommandError::new(
            ErrorKind::Rejected,
            format!("{} has no account on this mail server", email.trim()),
        ));
    };
    if principal == server.mail_account_id() {
        return Err(CommandError::new(ErrorKind::InvalidInput, "that's you"));
    }
    server
        .set_share(kind, mailbox_id, &principal, Some(access))
        .await?;
    Ok(server.shares(kind, mailbox_id).await?)
}

/// Change what someone may do, or stop sharing (`None`).
pub async fn set(
    svc: &AccountService,
    account: &str,
    kind: ShareKind,
    mailbox_id: &str,
    principal_id: &str,
    access: Option<Access>,
) -> Result<Vec<Share>, CommandError> {
    let engine = engine(svc, account)?;
    let server = engine.server();
    server
        .set_share(kind, mailbox_id, principal_id, access)
        .await?;
    Ok(server.shares(kind, mailbox_id).await?)
}
