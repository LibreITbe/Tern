//! Mail filters, out-of-office reply and the screener (stored on the server;
//! online only).

use tern_core::{EmailOp, Filters, MailboxTarget, sender_entry};
use tern_jmap::FilterState;
use tern_store::ScreenedSender;
use tern_sync::with_db;

use crate::accounts::{AccountService, AppEvent};
use crate::error::{CommandError, ErrorKind};

/// At most this many known people (contacts, people written to) go into the
/// screener's script; the script is trimmed further to the server's limit.
const MAX_KNOWN: usize = 5000;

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
    // The out-of-office reply only answers mail sent to this account's
    // addresses; the screener lets them and the known people in.
    let screening = filters.screener.enabled;
    let (own, known) = with_db(svc.db(), move |s| {
        let own: Vec<String> = s.identities(&key)?.into_iter().map(|i| i.email).collect();
        let known = if screening {
            s.screener_known(&key, MAX_KNOWN)?
        } else {
            vec![]
        };
        Ok((own, known))
    })
    .await?;
    engine
        .server()
        .save_filters_with(&filters, &own, &known)
        .await?;
    Ok(engine.server().load_filters().await?)
}

/// Senders waiting in the Screener folder (from the cache, works offline).
pub async fn screened(
    svc: &AccountService,
    account: &str,
    mailbox_id: String,
) -> Result<Vec<ScreenedSender>, CommandError> {
    let key = svc.require(account).await?.key.as_str().to_owned();
    Ok(with_db(svc.db(), move |s| s.screened_senders(&key, &mailbox_id)).await?)
}

/// Let a sender in (allow-list; their waiting mail moves to the Inbox) or
/// block them (block-list; their mail moves to Trash, marked read). Saves the
/// filters first (online only), then moves the mail (queued).
pub async fn screen_sender(
    svc: &AccountService,
    account: &str,
    address: String,
    allow: bool,
) -> Result<FilterState, CommandError> {
    if sender_entry(&address).is_none() {
        return Err(CommandError::new(
            ErrorKind::InvalidInput,
            format!("Screener: not an address or domain: {address}"),
        ));
    }
    let key = svc.require(account).await?.key.as_str().to_owned();
    let mut filters = load(svc, account).await?.filters;
    let mailbox = filters.screener.mailbox_id.clone();
    filters.screener.decide(&address, allow);
    let saved = save(svc, account, filters).await?;
    let address = address.trim().to_lowercase();
    let queued = with_db(svc.db(), move |s| {
        let ids: Vec<String> = s
            .screened_senders(&key, &mailbox)?
            .into_iter()
            .filter(|x| x.address == address)
            .flat_map(|x| x.email_ids)
            .collect();
        if ids.is_empty() {
            return Ok(false);
        }
        if !allow {
            s.enqueue(
                &key,
                &EmailOp::SetKeyword {
                    email_ids: ids.clone(),
                    keyword: "$seen".into(),
                    value: true,
                },
            )?;
        }
        let (role, name) = if allow {
            ("inbox", "Inbox")
        } else {
            ("trash", "Trash")
        };
        s.enqueue(
            &key,
            &EmailOp::Move {
                email_ids: ids,
                from: mailbox,
                to: MailboxTarget::Role {
                    role: role.into(),
                    name: name.into(),
                },
            },
        )?;
        Ok(true)
    })
    .await?;
    if queued {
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
    }
    Ok(saved)
}

/// What "Always … mail from {sender}" did.
#[derive(Debug, serde::Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SenderRuleResult {
    /// The rule was new (an identical one already existed otherwise).
    pub added: bool,
    /// Existing emails moved / marked ("also apply to existing mail").
    pub applied: u32,
}

/// Make a filter rule from a message: mail from `address` is moved to a
/// folder, marked read or deleted (saved with the other filters; online
/// only). With `apply_existing`, the sender's mail already in the Inbox is
/// moved / deleted, or all their unread mail marked read (found on the
/// server, queued like any action).
pub async fn rule_from_sender(
    svc: &AccountService,
    account: &str,
    address: String,
    name: String,
    action: tern_core::FilterAction,
    apply_existing: bool,
) -> Result<SenderRuleResult, CommandError> {
    use tern_core::FilterAction;
    let acc = svc.require(account).await?;
    if acc.shared_from.is_some() {
        return Err(CommandError::new(
            ErrorKind::InvalidInput,
            "that isn't possible in a shared folder",
        ));
    }
    let rule = tern_core::sender_rule(&name, &address, action.clone()).ok_or_else(|| {
        CommandError::new(
            ErrorKind::InvalidInput,
            format!("not a valid email address: {address}"),
        )
    })?;
    let address = rule.conditions[0].value.clone();
    let mut filters = load(svc, account).await?.filters;
    let added = filters.add_rule_once(rule);
    if added {
        save(svc, account, filters).await?;
    }
    if !apply_existing {
        return Ok(SenderRuleResult { added, applied: 0 });
    }
    let key = acc.key.as_str().to_owned();
    let engine = svc.engine(account).ok_or_else(offline)?;
    let k = key.clone();
    let inbox = with_db(svc.db(), move |s| s.role_mailbox(&k, "inbox"))
        .await?
        .ok_or_else(|| CommandError::new(ErrorKind::InvalidInput, "this account has no Inbox"))?;
    let read = matches!(action, FilterAction::MarkRead);
    let ids = engine
        .server()
        .emails_from(&address, (!read).then_some(inbox.as_str()), read)
        .await?;
    let applied = ids.len() as u32;
    if ids.is_empty() {
        return Ok(SenderRuleResult { added, applied });
    }
    with_db(svc.db(), move |s| {
        // Within the server's objects-per-request limit.
        for chunk in ids.chunks(250) {
            let email_ids = chunk.to_vec();
            let op = match &action {
                FilterAction::MarkRead => EmailOp::SetKeyword {
                    email_ids,
                    keyword: "$seen".into(),
                    value: true,
                },
                FilterAction::Move { mailbox_id, .. } => EmailOp::Move {
                    email_ids,
                    from: inbox.clone(),
                    to: MailboxTarget::Id {
                        id: mailbox_id.clone(),
                    },
                },
                _ => EmailOp::Move {
                    email_ids,
                    from: inbox.clone(),
                    to: MailboxTarget::Role {
                        role: "trash".into(),
                        name: "Trash".into(),
                    },
                },
            };
            s.enqueue(&key, &op)?;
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
    Ok(SenderRuleResult { added, applied })
}
