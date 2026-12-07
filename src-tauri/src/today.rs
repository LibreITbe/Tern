//! Today's "Back today": snoozed mail that wakes up and mail scheduled to go out
//! later today, asked from each own account's server (online only).

use serde::Serialize;
use tern_sync::with_db;

use crate::accounts::AccountService;
use crate::error::CommandError;

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ComingBackRow {
    pub account: String,
    #[serde(flatten)]
    pub item: tern_jmap::ComingBack,
}

/// Everything coming back or going out in `[from, until)`, soonest first.
/// Accounts that are offline are skipped.
pub async fn coming_back(
    svc: &AccountService,
    from: i64,
    until: i64,
) -> Result<Vec<ComingBackRow>, CommandError> {
    let accounts = with_db(svc.db(), |s| s.accounts()).await?;
    let mut out = Vec::new();
    for a in accounts.into_iter().filter(|a| a.shared_from.is_none()) {
        let key = a.key.as_str().to_owned();
        let Some(engine) = svc.engine(&key).filter(|e| e.server().supports_mail()) else {
            continue;
        };
        if let Ok(list) = engine.server().coming_back(from, until).await {
            out.extend(list.into_iter().map(|item| ComingBackRow {
                account: key.clone(),
                item,
            }));
        }
    }
    out.sort_by_key(|r| r.item.at);
    Ok(out)
}
