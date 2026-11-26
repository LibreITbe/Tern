//! Mail folder management from the sidebar: create, rename and delete are
//! online changes (`Mailbox/set`), after which the session is woken to
//! refresh the cache; "mark all as read" goes through the offline queue for
//! the cached mail and, when online, also marks the uncached rest on the server.

use tern_core::{EmailOp, Mailbox, MailboxRights, check_mailbox_name};
use tern_sync::with_db;

use crate::accounts::{AccountService, AppEvent};
use crate::error::{CommandError, ErrorKind};

/// Emails per queued operation (one `Email/set` each when replayed).
const OP_CHUNK: usize = 500;

fn offline() -> CommandError {
    CommandError::new(
        ErrorKind::NotConnected,
        "folders are changed on your mail server: connect to change them",
    )
}

fn refused() -> CommandError {
    CommandError::new(
        ErrorKind::InvalidInput,
        "you aren't allowed to change this folder",
    )
}

/// May the user do `what` with a folder? Known rights decide; without them
/// (cached before rights were stored) a shared account's folders are treated
/// as read-only and the user's own as fully theirs.
fn allowed(shared: bool, rights: Option<MailboxRights>, what: fn(&MailboxRights) -> bool) -> bool {
    rights.as_ref().map_or(!shared, what)
}

/// The folder and all folders below it, deepest first (the order the server
/// can delete them in).
fn subtree(all: &[Mailbox], id: &str) -> Vec<String> {
    let mut levels: Vec<Vec<String>> = vec![vec![id.to_owned()]];
    loop {
        let last = levels.last().unwrap();
        let next: Vec<String> = all
            .iter()
            .filter(|m| {
                m.parent_id
                    .as_deref()
                    .is_some_and(|p| last.iter().any(|l| l == p))
            })
            .map(|m| m.id.clone())
            .filter(|c| !levels.iter().flatten().any(|seen| seen == c))
            .collect();
        if next.is_empty() {
            break;
        }
        levels.push(next);
    }
    levels.into_iter().rev().flatten().collect()
}

/// Is `name` already used by a sibling (other than `except`)?
fn name_taken(all: &[Mailbox], parent: Option<&str>, name: &str, except: Option<&str>) -> bool {
    all.iter().any(|m| {
        m.parent_id.as_deref() == parent
            && Some(m.id.as_str()) != except
            && m.name.to_lowercase() == name.to_lowercase()
    })
}

fn check_name(
    all: &[Mailbox],
    parent: Option<&str>,
    name: &str,
    except: Option<&str>,
) -> Result<String, CommandError> {
    let n = check_mailbox_name(name).map_err(|m| CommandError::new(ErrorKind::InvalidInput, m))?;
    if name_taken(all, parent, &n, except) {
        return Err(CommandError::new(
            ErrorKind::InvalidInput,
            "a folder with that name already exists here",
        ));
    }
    Ok(n)
}

/// The account key, whether it is shared, and its cached folders.
async fn context(
    svc: &AccountService,
    account: &str,
) -> Result<(String, bool, Vec<Mailbox>), CommandError> {
    let acc = svc.require(account).await?;
    let key = acc.key.as_str().to_owned();
    let k = key.clone();
    let all = with_db(svc.db(), move |s| s.mailboxes(&k)).await?;
    Ok((key, acc.shared_from.is_some(), all))
}

fn find<'a>(all: &'a [Mailbox], id: &str) -> Result<&'a Mailbox, CommandError> {
    all.iter()
        .find(|m| m.id == id)
        .ok_or_else(|| CommandError::new(ErrorKind::InvalidInput, "that folder no longer exists"))
}

fn changed(svc: &AccountService, account: &str) {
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
}

/// New folder below `parent` (None = top level); returns its id.
pub async fn create(
    svc: &AccountService,
    account: &str,
    parent: Option<String>,
    name: &str,
) -> Result<String, CommandError> {
    let (_, shared, all) = context(svc, account).await?;
    let ok = match &parent {
        Some(p) => allowed(shared, find(&all, p)?.rights, |r| r.may_create_child),
        // Top-level folders of a shared account would be the owner's.
        None => !shared,
    };
    if !ok {
        return Err(refused());
    }
    let n = check_name(&all, parent.as_deref(), name, None)?;
    let engine = svc.engine(account).ok_or_else(offline)?;
    let id = engine
        .server()
        .create_mailbox(parent.as_deref(), &n)
        .await?;
    svc.kick(account).await;
    Ok(id)
}

pub async fn rename(
    svc: &AccountService,
    account: &str,
    id: &str,
    name: &str,
) -> Result<(), CommandError> {
    let (_, shared, all) = context(svc, account).await?;
    let m = find(&all, id)?;
    if m.role.is_some() || !allowed(shared, m.rights, |r| r.may_rename) {
        return Err(refused());
    }
    let n = check_name(&all, m.parent_id.as_deref(), name, Some(id))?;
    if n == m.name {
        return Ok(());
    }
    let engine = svc.engine(account).ok_or_else(offline)?;
    engine.server().rename_mailbox(id, &n).await?;
    svc.kick(account).await;
    Ok(())
}

/// Delete a folder, its subfolders and the mail in them.
pub async fn delete(svc: &AccountService, account: &str, id: &str) -> Result<(), CommandError> {
    let (_, shared, all) = context(svc, account).await?;
    let ids = subtree(&all, id);
    for each in &ids {
        let m = find(&all, each)?;
        if m.role.is_some() || !allowed(shared, m.rights, |r| r.may_delete) {
            return Err(refused());
        }
    }
    let engine = svc.engine(account).ok_or_else(offline)?;
    engine.server().destroy_mailboxes(&ids, true).await?;
    svc.kick(account).await;
    Ok(())
}

/// Mark everything in a folder as read: queued for the cached mail (works
/// offline, counters update at once); online, the server also marks mail
/// that isn't cached yet.
pub async fn mark_read(svc: &AccountService, account: &str, id: &str) -> Result<(), CommandError> {
    let (key, _, all) = context(svc, account).await?;
    // Unknown rights: try (the queue rolls back what the server refuses).
    if find(&all, id)?.rights.is_some_and(|r| !r.may_set_seen) {
        return Err(refused());
    }
    let mailbox = id.to_owned();
    let (queued, left) = with_db(svc.db(), move |s| {
        let ids = s.unread_in_mailbox(&key, &mailbox)?;
        for chunk in ids.chunks(OP_CHUNK) {
            s.enqueue(
                &key,
                &EmailOp::SetKeyword {
                    email_ids: chunk.to_vec(),
                    keyword: "$seen".into(),
                    value: true,
                },
            )?;
        }
        let left = s.mailbox(&key, &mailbox)?.map_or(0, |m| m.unread_emails);
        Ok((!ids.is_empty(), left))
    })
    .await?;
    if queued {
        changed(svc, account);
    }
    if left > 0
        && let Some(engine) = svc.engine(account)
    {
        engine.server().mark_mailbox_read(id).await?;
    }
    svc.kick(account).await;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn mb(id: &str, parent: Option<&str>, name: &str) -> Mailbox {
        Mailbox {
            id: id.into(),
            name: name.into(),
            parent_id: parent.map(Into::into),
            role: None,
            sort_order: 0,
            total_emails: 0,
            unread_emails: 0,
            total_threads: 0,
            unread_threads: 0,
            rights: None,
        }
    }

    #[test]
    fn subtree_lists_children_before_parents() {
        let all = vec![
            mb("a", None, "A"),
            mb("b", Some("a"), "B"),
            mb("c", Some("b"), "C"),
            mb("d", Some("a"), "D"),
            mb("e", None, "E"),
        ];
        let t = subtree(&all, "a");
        assert_eq!(t.len(), 4);
        let pos = |x: &str| t.iter().position(|i| i == x).unwrap();
        assert!(pos("c") < pos("b") && pos("b") < pos("a") && pos("d") < pos("a"));
        assert_eq!(subtree(&all, "e"), ["e"]);
    }

    #[test]
    fn names_must_be_unique_among_siblings() {
        let all = vec![mb("a", None, "Work"), mb("b", Some("a"), "Projects")];
        assert!(check_name(&all, None, "work ", None).is_err());
        assert_eq!(check_name(&all, Some("a"), " Work ", None).unwrap(), "Work");
        assert!(check_name(&all, Some("a"), "projects", None).is_err());
        // Renaming a folder to (a different case of) its own name is fine.
        assert!(check_name(&all, Some("a"), "projects", Some("b")).is_ok());
        assert!(check_name(&all, None, "a/b", None).is_err());
        assert!(check_name(&all, None, "  ", None).is_err());
    }

    #[test]
    fn rights_decide_and_unknown_rights_mean_read_only_when_shared() {
        let none = MailboxRights {
            may_set_seen: false,
            may_create_child: false,
            may_rename: false,
            may_delete: false,
        };
        let all = MailboxRights {
            may_set_seen: true,
            may_create_child: true,
            may_rename: true,
            may_delete: true,
        };
        assert!(allowed(false, None, |r| r.may_rename));
        assert!(!allowed(true, None, |r| r.may_rename));
        assert!(allowed(true, Some(all), |r| r.may_rename));
        assert!(!allowed(false, Some(none), |r| r.may_rename));
    }
}
