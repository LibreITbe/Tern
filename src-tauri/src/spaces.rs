//! Spaces (`tern_core::Space`): everything about one client or project, from the
//! cache of the own accounts. The UI adds attachments (`list_attachments`), notes,
//! tasks and the linked Files folder, which it already has commands for.

use serde::Serialize;
use tern_calendar::event_from_json;
use tern_core::Space;
use tern_store::{NudgeRow, SpaceSuggestion};
use tern_sync::with_db;

use crate::accounts::AccountService;
use crate::calendar::{OccurrenceRow, my_status, own_addresses};
use crate::contacts::ContactRow;
use crate::error::CommandError;
use crate::unified::UnifiedRow;

const DAY: i64 = 86_400;

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SpaceOverview {
    /// Conversations with them, newest first (at most 60).
    pub threads: Vec<UnifiedRow>,
    /// Conversations in the cache, and those with mail this year.
    pub total: u32,
    pub this_year: u32,
    /// Newest message with them (unix seconds).
    pub last: Option<i64>,
    /// Their conversations waiting for your answer (Today's nudges).
    pub waiting: Vec<NudgeRow>,
    /// Meetings with them, from 90 days ago to 90 days ahead.
    pub meetings: Vec<OccurrenceRow>,
    /// Contacts with an address in the space.
    pub contacts: Vec<ContactRow>,
}

fn now() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or_default()
}

/// Own accounts (a shared team inbox isn't one client's history).
async fn own_accounts(svc: &AccountService) -> Result<Vec<String>, CommandError> {
    Ok(with_db(svc.db(), |s| {
        Ok(s.accounts()?
            .into_iter()
            .filter(|a| a.shared_from.is_none())
            .map(|a| a.key.as_str().to_owned())
            .collect::<Vec<_>>())
    })
    .await?)
}

pub async fn overview(svc: &AccountService, space: Space) -> Result<SpaceOverview, CommandError> {
    let Some(space) = space.normalized() else {
        return Err(CommandError::new(
            crate::error::ErrorKind::InvalidInput,
            "this space has no domains or addresses",
        ));
    };
    let accounts = own_accounts(svc).await?;
    let now = now();
    let year_start = tern_calendar::year_start_local(now);
    let (acc, sp) = (accounts.clone(), space.clone());
    let (mail, nudges, contacts) = with_db(svc.db(), move |s| {
        let mail = s.space_mail(&acc, &sp, 60, year_start)?;
        let nudges = s.nudges(&acc, now, 1)?;
        let contacts = s.contacts(None, None, "", 100_000)?;
        Ok((mail, nudges, contacts))
    })
    .await?;
    let waiting = nudges
        .waiting
        .into_iter()
        .filter(|r| r.email.from.iter().any(|a| space.matches(&a.email)))
        .collect();
    let contacts = contacts
        .into_iter()
        .filter(|(a, c)| accounts.contains(a) && c.emails.iter().any(|e| space.matches(&e.value)))
        .map(|(account, contact)| ContactRow { account, contact })
        .collect();

    // Meetings: cached events where one of them takes part (or organises).
    let mut meetings = Vec::new();
    let (from, to) = (now - 90 * DAY, now + 90 * DAY);
    for k in &accounts {
        let own = own_addresses(svc, k).await?;
        let k2 = k.clone();
        let events = with_db(svc.db(), move |s| s.events(&k2)).await?;
        let sp = space.clone();
        let rows = tokio::task::spawn_blocking(move || {
            let mut rows = Vec::new();
            for e in &events {
                let view = event_from_json(e);
                let with_them = view.participants.iter().any(|p| sp.matches(&p.email))
                    || view.organizer.as_deref().is_some_and(|o| sp.matches(o));
                if !with_them {
                    continue;
                }
                let status = my_status(&view, &own);
                let calendar_id = view.calendar_ids.first().cloned().unwrap_or_default();
                for occurrence in tern_calendar::occurrences(e, from, to) {
                    rows.push(OccurrenceRow {
                        account: String::new(),
                        calendar_id: calendar_id.clone(),
                        occurrence,
                        my_status: status,
                    });
                }
            }
            rows
        })
        .await?;
        meetings.extend(rows.into_iter().map(|mut r| {
            r.account = k.clone();
            r
        }));
    }
    meetings.sort_by_key(|r| (r.occurrence.start_utc, r.occurrence.end_utc));

    Ok(SpaceOverview {
        threads: mail
            .threads
            .into_iter()
            .map(|(account, email)| UnifiedRow { account, email })
            .collect(),
        total: mail.total,
        this_year: mail.this_year,
        last: mail.last,
        waiting,
        meetings,
        contacts,
    })
}

/// Domains you mail with a lot (last 180 days) that aren't your own or a space yet.
pub async fn suggestions(
    svc: &AccountService,
    existing: Vec<Space>,
) -> Result<Vec<SpaceSuggestion>, CommandError> {
    let accounts = own_accounts(svc).await?;
    let mut skip: Vec<String> = existing.iter().flat_map(|s| s.domains.clone()).collect();
    for k in &accounts {
        for a in own_addresses(svc, k).await? {
            if let Some((_, d)) = a.rsplit_once('@') {
                skip.push(d.to_owned());
            }
        }
    }
    let since = now() - 180 * DAY;
    Ok(with_db(svc.db(), move |s| {
        s.space_suggestions(&accounts, since, &skip)
    })
    .await?)
}

/// The Pulse tab: activity per week (a year) and reply times both ways.
pub async fn pulse(
    svc: &AccountService,
    space: Space,
) -> Result<tern_store::SpacePulse, CommandError> {
    let space = normalized(space)?;
    let accounts = own_accounts(svc).await?;
    let now = now();
    let weeks = tern_calendar::week_starts(now, 52);
    Ok(with_db(svc.db(), move |s| {
        s.space_pulse(&accounts, &space, &weeks, now)
    })
    .await?)
}

fn normalized(space: Space) -> Result<Space, CommandError> {
    space.normalized().ok_or_else(|| {
        CommandError::new(
            crate::error::ErrorKind::InvalidInput,
            "this space has no domains or addresses",
        )
    })
}

/// A promise found in mail with a space (`tern_calendar::find_promises`).
#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SpacePromise {
    pub account: String,
    pub email_id: String,
    pub thread_id: String,
    pub subject: String,
    /// When the mail was sent (unix seconds).
    pub at: i64,
    /// You promised (in mail you sent), or they did.
    pub mine: bool,
    pub from: Option<tern_core::Address>,
    pub text: String,
    pub due: Option<i64>,
}

/// Promises in the last 120 days of mail with a space whose text is cached
/// (opened, or kept offline), newest first, at most 40.
pub async fn promises(
    svc: &AccountService,
    space: Space,
) -> Result<Vec<SpacePromise>, CommandError> {
    let space = normalized(space)?;
    let accounts = own_accounts(svc).await?;
    let since = now() - 120 * DAY;
    let texts = with_db(svc.db(), move |s| s.space_texts(&accounts, &space, since)).await?;
    Ok(tokio::task::spawn_blocking(move || {
        let mut out = Vec::new();
        for t in texts {
            for p in tern_calendar::find_promises(&t.text, t.at, 3) {
                out.push(SpacePromise {
                    account: t.account.clone(),
                    email_id: t.email_id.clone(),
                    thread_id: t.thread_id.clone(),
                    subject: t.subject.clone(),
                    at: t.at,
                    mine: t.mine,
                    from: t.from.first().cloned(),
                    text: p.text,
                    due: p.due,
                });
            }
            if out.len() >= 40 {
                break;
            }
        }
        out.truncate(40);
        out
    })
    .await?)
}
