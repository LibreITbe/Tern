//! Inbox clean-up (Mail › Clean up): who fills the Inbox, and one-click
//! archive / delete of everything from a sender. Counted on the server
//! (the cache holds only the newest pages); actions are queued like any other.

use serde::Serialize;
use tern_core::{EmailOp, MailboxTarget};
use tern_jmap::SenderStat;
use tern_sync::with_db;

use crate::accounts::{AccountService, AppEvent};
use crate::error::{CommandError, ErrorKind};

/// Messages per account that are looked at (newest first).
const SCAN: usize = 3000;

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SenderRow {
    pub account: String,
    #[serde(flatten)]
    pub stat: SenderStat,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct CleanupList {
    pub senders: Vec<SenderRow>,
    /// Inbox messages looked at.
    pub scanned: u32,
    /// Accounts that couldn't be asked (offline).
    pub offline: Vec<String>,
}

fn offline() -> CommandError {
    CommandError::new(
        ErrorKind::NotConnected,
        "cleaning up needs a connection to your mail server",
    )
}

pub async fn senders(
    svc: &AccountService,
    only: Option<String>,
) -> Result<CleanupList, CommandError> {
    let accounts = with_db(svc.db(), |s| s.accounts()).await?;
    let mut senders = Vec::new();
    let mut scanned = 0;
    let mut offline_accounts = Vec::new();
    for a in accounts.into_iter().filter(|a| a.shared_from.is_none()) {
        let key = a.key.as_str().to_owned();
        if only.as_deref().is_some_and(|o| o != key) {
            continue;
        }
        let Some(engine) = svc.engine(&key).filter(|e| e.server().supports_mail()) else {
            offline_accounts.push(key);
            continue;
        };
        let k = key.clone();
        let Some(inbox) = with_db(svc.db(), move |s| s.role_mailbox(&k, "inbox")).await? else {
            continue;
        };
        match engine.server().inbox_senders(&inbox, SCAN).await {
            Ok(stats) => {
                scanned += stats.iter().map(|s| s.count).sum::<u32>();
                senders.extend(stats.into_iter().map(|stat| SenderRow {
                    account: key.clone(),
                    stat,
                }));
            }
            Err(_) => offline_accounts.push(key),
        }
    }
    senders.sort_by(|a, b| {
        b.stat
            .count
            .cmp(&a.stat.count)
            .then(b.stat.newest_at.cmp(&a.stat.newest_at))
    });
    senders.truncate(80);
    Ok(CleanupList {
        senders,
        scanned,
        offline: offline_accounts,
    })
}

/// Archive or delete every Inbox message from `address` (queued, like any action).
/// Returns how many messages.
pub async fn clear_sender(
    svc: &AccountService,
    account: &str,
    address: &str,
    delete: bool,
) -> Result<u32, CommandError> {
    let acc = svc.require(account).await?;
    if acc.shared_from.is_some() {
        return Err(CommandError::new(
            ErrorKind::InvalidInput,
            "that isn't possible in a shared folder",
        ));
    }
    let key = acc.key.as_str().to_owned();
    let engine = svc.engine(account).ok_or_else(offline)?;
    let k = key.clone();
    let inbox = with_db(svc.db(), move |s| s.role_mailbox(&k, "inbox"))
        .await?
        .ok_or_else(|| CommandError::new(ErrorKind::InvalidInput, "this account has no Inbox"))?;
    let ids = engine
        .server()
        .emails_from(address, Some(&inbox), false)
        .await?;
    let n = ids.len() as u32;
    if ids.is_empty() {
        return Ok(0);
    }
    let (role, name) = if delete {
        ("trash", "Trash")
    } else {
        ("archive", "Archive")
    };
    with_db(svc.db(), move |s| {
        for chunk in ids.chunks(250) {
            s.enqueue(
                &key,
                &EmailOp::Move {
                    email_ids: chunk.to_vec(),
                    from: inbox.clone(),
                    to: MailboxTarget::Role {
                        role: role.into(),
                        name: name.into(),
                    },
                },
            )?;
        }
        Ok(())
    })
    .await?;
    svc.emit(AppEvent::Synced {
        account: account.to_owned(),
        mailboxes: true,
        emails: true,
        threads: false,
        contacts: false,
        files: false,
        calendars: false,
        identities: false,
    });
    svc.kick(account).await;
    Ok(n)
}

/// Leave the list a sender mails from: their newest Inbox message is fetched
/// (and cached with its `List-Unsubscribe` info), then unsubscribed from as the
/// reader would (the UI asked first).
pub async fn unsubscribe_sender(
    svc: &AccountService,
    account: &str,
    address: &str,
) -> Result<crate::unsubscribe::Outcome, CommandError> {
    let acc = svc.require(account).await?;
    let key = acc.key.as_str().to_owned();
    let engine = svc.engine(account).ok_or_else(offline)?;
    let inbox = with_db(svc.db(), move |s| s.role_mailbox(&key, "inbox")).await?;
    let query = tern_core::SearchQuery {
        from: vec![address.to_owned()],
        ..Default::default()
    };
    let (rows, _) = engine.search_server(&query, inbox.as_deref(), 0, 5).await?;
    let wanted = address.trim().to_lowercase();
    let newest = rows
        .iter()
        .find(|e| {
            e.from
                .iter()
                .any(|f| f.email.trim().to_lowercase() == wanted)
                && e.unsubscribe.is_some()
        })
        .ok_or_else(|| {
            CommandError::new(
                ErrorKind::InvalidInput,
                "this sender's mail has no unsubscribe link",
            )
        })?;
    crate::unsubscribe::unsubscribe(svc, account, &newest.id).await
}

/// A big message of one account.
#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct BigRow {
    pub account: String,
    #[serde(flatten)]
    pub email: tern_jmap::BigEmail,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct LargeList {
    pub mail: Vec<BigRow>,
    /// Accounts that couldn't be asked (offline).
    pub offline: Vec<String>,
}

/// The biggest messages of every own account (or `only`), biggest first.
pub async fn largest(
    svc: &AccountService,
    only: Option<String>,
) -> Result<LargeList, CommandError> {
    const PER_ACCOUNT: usize = 150;
    let accounts = with_db(svc.db(), |s| s.accounts()).await?;
    let mut mail = Vec::new();
    let mut offline_accounts = Vec::new();
    for a in accounts.into_iter().filter(|a| a.shared_from.is_none()) {
        let key = a.key.as_str().to_owned();
        if only.as_deref().is_some_and(|o| o != key) {
            continue;
        }
        let Some(engine) = svc.engine(&key).filter(|e| e.server().supports_mail()) else {
            offline_accounts.push(key);
            continue;
        };
        match engine.server().largest_emails(PER_ACCOUNT).await {
            Ok(list) => mail.extend(list.into_iter().map(|email| BigRow {
                account: key.clone(),
                email,
            })),
            Err(_) => offline_accounts.push(key),
        }
    }
    mail.sort_by_key(|r| std::cmp::Reverse(r.email.size));
    mail.truncate(PER_ACCOUNT);
    Ok(LargeList {
        mail,
        offline: offline_accounts,
    })
}

/// A message to remove: in Trash it goes for good, elsewhere to Trash.
#[derive(Debug, Clone, serde::Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Removal {
    pub id: String,
    pub mailbox_id: String,
}

/// Remove big messages (queued like any action). Returns how many went for good.
pub async fn remove_large(
    svc: &AccountService,
    account: &str,
    items: Vec<Removal>,
) -> Result<u32, CommandError> {
    let acc = svc.require(account).await?;
    if acc.shared_from.is_some() {
        return Err(CommandError::new(
            ErrorKind::InvalidInput,
            "that isn't possible in a shared folder",
        ));
    }
    let key = acc.key.as_str().to_owned();
    let k = key.clone();
    let trash = with_db(svc.db(), move |s| s.role_mailbox(&k, "trash")).await?;
    let gone = items
        .iter()
        .filter(|i| Some(&i.mailbox_id) == trash.as_ref())
        .count() as u32;
    with_db(svc.db(), move |s| {
        let (forever, to_trash): (Vec<Removal>, Vec<Removal>) = items
            .into_iter()
            .partition(|i| Some(&i.mailbox_id) == trash.as_ref());
        if !forever.is_empty() {
            s.enqueue(
                &key,
                &EmailOp::Destroy {
                    email_ids: forever.into_iter().map(|i| i.id).collect(),
                },
            )?;
        }
        let mut by_box: std::collections::BTreeMap<String, Vec<String>> = Default::default();
        for i in to_trash {
            by_box.entry(i.mailbox_id).or_default().push(i.id);
        }
        for (from, ids) in by_box {
            s.enqueue(
                &key,
                &EmailOp::Move {
                    email_ids: ids,
                    from,
                    to: MailboxTarget::Role {
                        role: "trash".into(),
                        name: "Trash".into(),
                    },
                },
            )?;
        }
        Ok(())
    })
    .await?;
    svc.emit(AppEvent::Synced {
        account: account.to_owned(),
        mailboxes: true,
        emails: true,
        threads: false,
        contacts: false,
        files: false,
        calendars: false,
        identities: false,
    });
    svc.kick(account).await;
    Ok(gone)
}
