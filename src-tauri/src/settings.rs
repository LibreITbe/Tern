//! Preferences, signatures, remote-content permissions and cache reset.

use tern_core::Settings;
use tern_store::RemoteAllow;
use tern_sync::with_db;

use crate::accounts::AccountService;
use crate::error::CommandError;

pub async fn get(svc: &AccountService) -> Result<Settings, CommandError> {
    Ok(with_db(svc.db(), |s| s.settings()).await?)
}

pub async fn save(svc: &AccountService, settings: Settings) -> Result<Settings, CommandError> {
    let settings = settings.normalized();
    let stored = settings.clone();
    with_db(svc.db(), move |s| s.save_settings(&stored)).await?;
    Ok(settings)
}

/// Stalwart (v1.2, verified) refuses `htmlSignature` / `textSignature` of
/// 2048 bytes or more (`invalidProperties`), which would only show up later
/// as a failed background sync: refuse it here.
const SIGNATURE_MAX_BYTES: usize = 2047;

/// Set an identity's signature (sanitized HTML; plain text derived from it).
/// Saved locally at once and pushed to the server by the session.
pub async fn set_signature(
    svc: &AccountService,
    account: &str,
    identity_id: &str,
    html: &str,
) -> Result<(), CommandError> {
    let key = svc.require(account).await?.key.as_str().to_owned();
    let html = tern_render::sanitize_compose(html);
    let text = tern_render::html_to_text(&html);
    if html.len() > SIGNATURE_MAX_BYTES || text.len() > SIGNATURE_MAX_BYTES {
        return Err(CommandError::new(
            crate::error::ErrorKind::InvalidInput,
            "the signature is too long for the mail server (at most 2 KB including formatting)",
        ));
    }
    let id = identity_id.to_owned();
    let found = with_db(svc.db(), move |s| {
        s.set_identity_signature(&key, &id, &html, &text)
    })
    .await?;
    if !found {
        return Err(CommandError::new(
            crate::error::ErrorKind::InvalidInput,
            "unknown sending address",
        ));
    }
    svc.kick(account).await;
    Ok(())
}

pub async fn allowed_senders(
    svc: &AccountService,
    account: &str,
) -> Result<Vec<String>, CommandError> {
    let key = svc.require(account).await?.key.as_str().to_owned();
    Ok(with_db(svc.db(), move |s| s.allowed_senders(&key)).await?)
}

pub async fn remove_allowed_sender(
    svc: &AccountService,
    account: &str,
    sender: &str,
) -> Result<(), CommandError> {
    let (key, sender) = (
        svc.require(account).await?.key.as_str().to_owned(),
        sender.to_owned(),
    );
    Ok(with_db(svc.db(), move |s| {
        s.disallow_remote(&key, RemoteAllow::Sender, &sender)
    })
    .await?)
}
