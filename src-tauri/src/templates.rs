//! Templates ("quick replies"): emails in the server's "Templates" folder,
//! cached per account for offline use. Saving and deleting need a connection.
//! HTML is sanitized on the way in (save) and on the way out (insert).

use tern_core::Template;
use tern_sync::with_db;

use crate::accounts::AccountService;
use crate::error::{CommandError, ErrorKind};

/// Longest template name (it is the email's subject).
const MAX_NAME: usize = 200;

fn clean(mut t: Template) -> Template {
    t.html = tern_render::sanitize_compose(&t.html);
    t
}

/// The account's templates from the cache, refreshed from the server in the
/// background (the next call sees the result). Only the very first listing
/// waits for the server: the composer must not hang on a dead connection.
pub async fn list(svc: &AccountService, account: &str) -> Result<Vec<Template>, CommandError> {
    let key = svc.require(account).await?.key.as_str().to_owned();
    let k = key.clone();
    let cached = with_db(svc.db(), move |s| s.templates(&k)).await?;
    let refresh = svc.engine(account).map(|engine| {
        let db = svc.db().clone();
        async move {
            let list = engine.server().templates().await.ok()?;
            let copy = list.clone();
            with_db(&db, move |s| s.put_templates(&key, &copy))
                .await
                .ok()?;
            Some(list)
        }
    });
    let list = match (cached, refresh) {
        (Some(list), Some(refresh)) => {
            tokio::spawn(refresh);
            list
        }
        (Some(list), None) => list,
        (None, Some(refresh)) => refresh.await.unwrap_or_default(),
        (None, None) => Vec::new(),
    };
    Ok(list.into_iter().map(clean).collect())
}

/// Save composer HTML as template `name`; one of the same name is replaced.
pub async fn save(
    svc: &AccountService,
    account: &str,
    name: &str,
    html: &str,
) -> Result<Template, CommandError> {
    let name = name.trim();
    if name.is_empty() || name.chars().count() > MAX_NAME {
        return Err(CommandError::new(
            ErrorKind::InvalidInput,
            "give the template a name (up to 200 characters)",
        ));
    }
    let key = svc.require(account).await?.key.as_str().to_owned();
    let engine = svc.engine_or_offline(account)?;
    let html = tern_render::sanitize_compose(html);
    let mut list = engine.server().templates().await?;
    let same: Vec<String> = list
        .iter()
        .filter(|t| t.name.to_lowercase() == name.to_lowercase())
        .map(|t| t.id.clone())
        .collect();
    let saved = engine.server().save_template(name, &html, &same).await?;
    list.retain(|t| !same.contains(&t.id));
    list.push(saved.clone());
    list.sort_by_key(|t| t.name.to_lowercase());
    with_db(svc.db(), move |s| s.put_templates(&key, &list)).await?;
    svc.kick(account).await; // the Templates folder changed
    Ok(saved)
}

pub async fn delete(svc: &AccountService, account: &str, id: &str) -> Result<(), CommandError> {
    let key = svc.require(account).await?.key.as_str().to_owned();
    let engine = svc.engine_or_offline(account)?;
    engine.server().delete_template(id).await?;
    let id = id.to_owned();
    with_db(svc.db(), move |s| {
        let mut list = s.templates(&key)?.unwrap_or_default();
        list.retain(|t| t.id != id);
        s.put_templates(&key, &list)
    })
    .await?;
    svc.kick(account).await;
    Ok(())
}
