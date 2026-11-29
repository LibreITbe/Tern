//! Mail filters, out-of-office reply and the screener (stored on the server;
//! online only).

use tern_core::{EmailOp, Filters, MailboxTarget, sender_entry};
use tern_jmap::{FilterState, ListedSender, SenderList};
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
    let acc = svc.require(account).await?;
    let engine = svc.engine(account).ok_or_else(offline)?;
    let state = engine.server().load_filters().await?;
    if state.filters.screener.blocked.is_empty() || !has_sender_lists(&acc) {
        return Ok(state);
    }
    migrate_blocked(svc, account, state).await
}

fn has_sender_lists(account: &tern_core::Account) -> bool {
    account.shared_from.is_none()
        && account
            .capabilities
            .iter()
            .any(|c| c == tern_jmap::health::CAP_STALWART)
}

/// Blocked senders used to live in Tern's filter script (Trash). They now go on
/// Stalwart's own block list (Junk; beats the script, and other apps see it):
/// moved over once, then the script is saved without them. Entries the server
/// refuses stay in the script.
async fn migrate_blocked(
    svc: &AccountService,
    account: &str,
    state: FilterState,
) -> Result<FilterState, CommandError> {
    let engine = svc.engine(account).ok_or_else(offline)?;
    let mut filters = state.filters.clone();
    let refused = engine
        .server()
        .add_senders(SenderList::Blocked, &filters.screener.blocked)
        .await?;
    let kept: Vec<String> = filters
        .screener
        .blocked
        .iter()
        .filter(|e| refused.iter().any(|r| r.starts_with(&format!("{e}:"))))
        .cloned()
        .collect();
    filters.screener.blocked = kept;
    save(svc, account, filters).await
}

/// Stalwart's blocked (Junk) and trusted (never Junk) senders.
#[derive(Debug, serde::Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SenderLists {
    pub blocked: Vec<ListedSender>,
    pub safe: Vec<ListedSender>,
}

pub async fn sender_lists(
    svc: &AccountService,
    account: &str,
) -> Result<SenderLists, CommandError> {
    svc.require(account).await?;
    let engine = svc.engine(account).ok_or_else(offline)?;
    let (blocked, safe) = futures_util::join!(
        engine.server().sender_list(SenderList::Blocked),
        engine.server().sender_list(SenderList::Safe)
    );
    Ok(SenderLists {
        blocked: blocked?,
        safe: safe?,
    })
}

/// Put an address or domain on a list (taking it off the other one).
pub async fn add_sender(
    svc: &AccountService,
    account: &str,
    list: SenderList,
    entry: &str,
) -> Result<SenderLists, CommandError> {
    let Some(address) = tern_jmap::stalwart_address(entry) else {
        return Err(CommandError::new(
            ErrorKind::InvalidInput,
            format!("not an address or domain: {}", entry.trim()),
        ));
    };
    svc.require(account).await?;
    let engine = svc.engine(account).ok_or_else(offline)?;
    let other = match list {
        SenderList::Blocked => SenderList::Safe,
        SenderList::Safe => SenderList::Blocked,
    };
    for s in engine.server().sender_list(other).await? {
        if s.address == address {
            engine.server().remove_sender(other, &s.id).await?;
        }
    }
    let refused = engine.server().add_senders(list, &[address]).await?;
    if let Some(reason) = refused.first() {
        return Err(CommandError::new(ErrorKind::InvalidInput, reason.clone()));
    }
    sender_lists(svc, account).await
}

pub async fn remove_sender(
    svc: &AccountService,
    account: &str,
    list: SenderList,
    id: &str,
) -> Result<SenderLists, CommandError> {
    svc.require(account).await?;
    let engine = svc.engine(account).ok_or_else(offline)?;
    engine.server().remove_sender(list, id).await?;
    sender_lists(svc, account).await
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

/// Save from the filters editor. Masked addresses are changed only through
/// their own commands, so the server's current list is kept: the editor's
/// copy may be older (a masked address made since would be lost).
pub async fn save_from_editor(
    svc: &AccountService,
    account: &str,
    mut filters: Filters,
) -> Result<FilterState, CommandError> {
    filters.masked = load(svc, account).await?.filters.masked;
    save(svc, account, filters).await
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
/// block them (Stalwart's block list where the server has one, else Tern's
/// script; their mail moves to Junk / Trash, marked read). Changes the server
/// first (online only), then moves the mail (queued).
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
    let acc = svc.require(account).await?;
    let key = acc.key.as_str().to_owned();
    let state = load(svc, account).await?;
    let mut filters = state.filters.clone();
    let mailbox = filters.screener.mailbox_id.clone();
    let stalwart_block = !allow && has_sender_lists(&acc);
    let saved = if stalwart_block {
        add_sender(svc, account, SenderList::Blocked, &address).await?;
        // Off the allow-list too (only then is the script saved again).
        let before = filters.screener.allowed.len();
        let norm = tern_jmap::stalwart_address(&address).unwrap_or_default();
        filters
            .screener
            .allowed
            .retain(|s| tern_jmap::stalwart_address(s).as_deref() != Some(norm.as_str()));
        if filters.screener.allowed.len() != before {
            save(svc, account, filters).await?
        } else {
            state
        }
    } else {
        filters.screener.decide(&address, allow);
        save(svc, account, filters).await?
    };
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
        } else if stalwart_block {
            ("junk", "Junk")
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

/// A masked address as the UI shows it.
#[derive(Debug, Clone, serde::Serialize)]
#[serde(rename_all = "camelCase")]
pub struct MaskedRow {
    #[serde(flatten)]
    pub masked: tern_core::MaskedAddress,
    pub address: String,
}

/// The account's masked addresses and the address they're made from.
#[derive(Debug, Clone, serde::Serialize)]
#[serde(rename_all = "camelCase")]
pub struct MaskedList {
    pub base: String,
    pub list: Vec<MaskedRow>,
}

/// The address masked addresses are made from: the identity matching the
/// login, else the first identity, else the login itself.
async fn base_address(svc: &AccountService, account: &str) -> Result<String, CommandError> {
    let acc = svc.require(account).await?;
    if acc.shared_from.is_some() {
        return Err(CommandError::new(
            ErrorKind::InvalidInput,
            "masked addresses: only for your own accounts",
        ));
    }
    let key = acc.key.as_str().to_owned();
    let login = acc.username.trim().to_lowercase();
    let ids = with_db(svc.db(), move |s| s.identities(&key)).await?;
    let base = ids
        .iter()
        .find(|i| i.email.eq_ignore_ascii_case(&login))
        .or_else(|| ids.first())
        .map(|i| i.email.to_lowercase())
        .unwrap_or(login);
    if !base.contains('@') {
        return Err(CommandError::new(
            ErrorKind::InvalidInput,
            "masked addresses: this account has no email address",
        ));
    }
    Ok(base)
}

fn now_secs() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |d| d.as_secs() as i64)
}

fn rows(base: &str, filters: &Filters) -> MaskedList {
    let mut list: Vec<MaskedRow> = filters
        .masked
        .iter()
        .map(|m| MaskedRow {
            address: tern_core::masked_address(base, &m.tag).unwrap_or_default(),
            masked: m.clone(),
        })
        .collect();
    list.sort_by_key(|m| std::cmp::Reverse(m.masked.created));
    MaskedList {
        base: base.to_owned(),
        list,
    }
}

pub async fn masked(svc: &AccountService, account: &str) -> Result<MaskedList, CommandError> {
    let base = base_address(svc, account).await?;
    Ok(rows(&base, &load(svc, account).await?.filters))
}

/// Five random letters/digits for a new tag.
fn random_suffix() -> String {
    use ring::rand::SecureRandom;
    const CHARS: &[u8] = b"abcdefghjkmnpqrstuvwxyz23456789";
    let mut bytes = [0u8; 5];
    ring::rand::SystemRandom::new()
        .fill(&mut bytes)
        .expect("system random");
    bytes
        .iter()
        .map(|b| CHARS[*b as usize % CHARS.len()] as char)
        .collect()
}

/// A new masked address for `note` (what it's for); saved on the server.
pub async fn create_masked(
    svc: &AccountService,
    account: &str,
    note: String,
) -> Result<MaskedList, CommandError> {
    let base = base_address(svc, account).await?;
    let mut filters = load(svc, account).await?.filters;
    let note: String = note.trim().chars().take(80).collect();
    let mut tag = tern_core::tag_for(&note, &random_suffix());
    while filters.masked.iter().any(|m| m.tag == tag) {
        tag = tern_core::tag_for(&note, &random_suffix());
    }
    filters.masked.push(tern_core::MaskedAddress {
        tag,
        note,
        created: now_secs(),
        blocked: false,
    });
    let saved = save(svc, account, filters).await?;
    Ok(rows(&base, &saved.filters))
}

/// Switch a masked address off/on, rename what it's for, or forget it
/// (`remove`). A tag Tern doesn't know yet (made by hand) is added.
pub async fn update_masked(
    svc: &AccountService,
    account: &str,
    tag: String,
    blocked: Option<bool>,
    note: Option<String>,
    remove: bool,
) -> Result<MaskedList, CommandError> {
    let Some(tag) = tern_core::masked_tag(&tag) else {
        return Err(CommandError::new(
            ErrorKind::InvalidInput,
            format!("Masked address: not a valid tag: {tag}"),
        ));
    };
    let base = base_address(svc, account).await?;
    let mut filters = load(svc, account).await?.filters;
    if remove {
        filters.masked.retain(|m| m.tag != tag);
    } else {
        if !filters.masked.iter().any(|m| m.tag == tag) {
            filters.masked.push(tern_core::MaskedAddress {
                tag: tag.clone(),
                created: now_secs(),
                ..Default::default()
            });
        }
        let m = filters
            .masked
            .iter_mut()
            .find(|m| m.tag == tag)
            .expect("just added");
        if let Some(b) = blocked {
            m.blocked = b;
        }
        if let Some(n) = note {
            m.note = n.trim().chars().take(80).collect();
        }
    }
    let saved = save(svc, account, filters).await?;
    Ok(rows(&base, &saved.filters))
}

// --- Stalwart's own masked addresses (x:MaskedEmail) ---------------------------
// Real addresses made by the server; switched off, their mail isn't delivered.
// The older `+tag` addresses above keep working through the filter script.

fn stalwart_engine(
    acc: &tern_core::Account,
    svc: &AccountService,
) -> Result<crate::accounts::Engine, CommandError> {
    if !has_sender_lists(acc) {
        return Err(CommandError::new(
            ErrorKind::InvalidInput,
            "this mail server doesn't make masked addresses",
        ));
    }
    svc.engine(acc.key.as_str()).ok_or_else(offline)
}

pub async fn server_masked(
    svc: &AccountService,
    account: &str,
) -> Result<Vec<tern_jmap::MaskedEmail>, CommandError> {
    let acc = svc.require(account).await?;
    Ok(stalwart_engine(&acc, svc)?.server().masked_emails().await?)
}

pub async fn create_server_masked(
    svc: &AccountService,
    account: &str,
    description: &str,
) -> Result<tern_jmap::MaskedEmail, CommandError> {
    let description = description.trim();
    if description.is_empty() || description.chars().count() > 80 {
        return Err(CommandError::new(
            ErrorKind::InvalidInput,
            "say what the address is for (up to 80 characters)",
        ));
    }
    let acc = svc.require(account).await?;
    Ok(stalwart_engine(&acc, svc)?
        .server()
        .create_masked_email(description, None, None)
        .await?)
}

/// Switch one on or off, or delete it; returns the new list.
pub async fn update_server_masked(
    svc: &AccountService,
    account: &str,
    id: &str,
    enabled: Option<bool>,
    remove: bool,
) -> Result<Vec<tern_jmap::MaskedEmail>, CommandError> {
    let acc = svc.require(account).await?;
    let engine = stalwart_engine(&acc, svc)?;
    if remove {
        engine.server().delete_masked_email(id).await?;
    } else if let Some(on) = enabled {
        engine.server().set_masked_enabled(id, on).await?;
    }
    Ok(engine.server().masked_emails().await?)
}
