//! Read receipts: answer a request, or read one that came back.

use tern_jmap::Receipt;
use tern_sync::with_db;

use crate::accounts::AccountService;
use crate::error::{CommandError, ErrorKind};

fn offline() -> CommandError {
    CommandError::new(ErrorKind::NotConnected, "you're offline")
}

/// Remember locally that the request was answered (the cached body keeps
/// fetch-time keywords).
async fn mark_answered(svc: &AccountService, key: &str, email_id: &str) {
    let (k, id) = (key.to_owned(), email_id.to_owned());
    let _ = with_db(svc.db(), move |s| {
        if let Some(mut body) = s.body(&k, &id)? {
            body.mdn_sent = true;
            s.put_body(&k, &body)?;
        }
        Ok(())
    })
    .await;
}

/// Send a read receipt (`send`) or decline it; either way, don't ask again.
pub async fn answer(
    svc: &AccountService,
    account: &str,
    email_id: &str,
    send: bool,
) -> Result<(), CommandError> {
    let key = svc.require(account).await?.key.as_str().to_owned();
    let engine = svc.engine(account).ok_or_else(offline)?;
    let server = engine.server();
    if send {
        let (k, id) = (key.clone(), email_id.to_owned());
        let body = with_db(svc.db(), move |s| s.body(&k, &id)).await?;
        let k = key.clone();
        let identities = with_db(svc.db(), move |s| s.identities(&k)).await?;
        // Answer from the address it was sent to, if it's one of ours.
        let to: Vec<String> = body
            .as_ref()
            .map(|b| {
                b.to.iter()
                    .chain(&b.cc)
                    .map(|a| a.email.to_lowercase())
                    .collect()
            })
            .unwrap_or_default();
        let identity = identities
            .iter()
            .find(|i| to.contains(&i.email.to_lowercase()))
            .or_else(|| identities.first())
            .ok_or_else(|| CommandError::new(ErrorKind::Rejected, "no sending address"))?;
        let subject = body.map(|b| b.subject).unwrap_or_default();
        server
            .send_receipt(email_id, &identity.id, &subject)
            .await?;
    } else {
        server.decline_receipt(email_id).await?;
    }
    mark_answered(svc, &key, email_id).await;
    Ok(())
}

/// What a read receipt says (None offline or when it can't be read).
pub async fn read(
    svc: &AccountService,
    account: &str,
    email_id: &str,
) -> Result<Option<Receipt>, CommandError> {
    let key = svc.require(account).await?.key.as_str().to_owned();
    let Some(engine) = svc.engine(account) else {
        return Ok(None);
    };
    let id = email_id.to_owned();
    let Some(blob) = with_db(svc.db(), move |s| s.body(&key, &id))
        .await?
        .and_then(|b| b.receipt_report)
    else {
        return Ok(None);
    };
    Ok(engine.server().parse_receipt(&blob).await.unwrap_or(None))
}
