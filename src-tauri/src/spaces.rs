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
    /// The promiser wrote again in the conversation after it (unix seconds):
    /// probably kept, or at least answered.
    pub followed: Option<i64>,
}

/// Every own address (identities and logins of the own accounts), lower case.
async fn own_set(
    svc: &AccountService,
    accounts: &[String],
) -> Result<std::collections::HashSet<String>, CommandError> {
    let mut own = std::collections::HashSet::new();
    for k in accounts {
        for a in own_addresses(svc, k).await? {
            own.insert(a.to_lowercase());
        }
    }
    Ok(own)
}

/// Promises in mail since `since` whose text is cached (opened, or kept offline),
/// newest first, at most `max`: with a space only mail with its people.
async fn find(
    svc: &AccountService,
    space: Option<Space>,
    since: i64,
    max: usize,
) -> Result<Vec<SpacePromise>, CommandError> {
    let accounts = own_accounts(svc).await?;
    let own = own_set(svc, &accounts).await?;
    let texts = with_db(svc.db(), move |s| {
        s.promise_texts(&accounts, space.as_ref(), &own, since)
    })
    .await?;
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
                    followed: t.followed,
                });
            }
            if out.len() >= max {
                break;
            }
        }
        out.truncate(max);
        out
    })
    .await?)
}

/// Promises in the last 120 days of mail with a space, at most 40.
pub async fn promises(
    svc: &AccountService,
    space: Space,
) -> Result<Vec<SpacePromise>, CommandError> {
    let space = normalized(space)?;
    find(svc, Some(space), now() - 120 * DAY, 40).await
}

/// Promises in all own mail of the last 60 days (Today's promise keeper), at most 80.
pub async fn all_promises(svc: &AccountService) -> Result<Vec<SpacePromise>, CommandError> {
    find(svc, None, now() - 60 * DAY, 80).await
}

/// Someone (a space, or one person) you wanted to keep in touch with, now due.
#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct TouchDue {
    /// A space id, or (for a person) their address.
    pub id: String,
    pub is_space: bool,
    pub name: String,
    pub email: Option<String>,
    /// The rhythm asked for, and days since the last mail (None: none in the cache).
    pub days: u32,
    pub since_days: Option<u32>,
    /// The newest conversation with them (its subject is a natural opener).
    pub last: Option<UnifiedRow>,
}

/// Spaces and people with a keep-in-touch rhythm whose last mail is older than
/// it, most overdue first. Cache only, own accounts.
pub async fn keep_in_touch(svc: &AccountService) -> Result<Vec<TouchDue>, CommandError> {
    let prefs = crate::settings::get(svc).await.unwrap_or_default();
    let accounts = own_accounts(svc).await?;
    let now = now();
    let mut wanted: Vec<(Space, bool, Option<String>, u32)> = Vec::new();
    for s in prefs.spaces.iter().filter(|s| s.cadence_days > 0) {
        wanted.push((s.clone(), true, None, s.cadence_days));
    }
    for k in &prefs.keep_in_touch {
        let person = Space {
            id: k.email.clone(),
            name: k.name.clone().unwrap_or_else(|| k.email.clone()),
            addresses: vec![k.email.clone()],
            ..Default::default()
        };
        wanted.push((person, false, Some(k.email.clone()), k.days));
    }
    if wanted.is_empty() {
        return Ok(Vec::new());
    }
    let mut out = with_db(svc.db(), move |s| {
        let mut out = Vec::new();
        for (space, is_space, email, days) in wanted {
            let mail = s.space_mail(&accounts, &space, 1, 0)?;
            let since_days = mail.last.map(|l| ((now - l).max(0) / DAY) as u32);
            if since_days.is_some_and(|d| d < days) {
                continue;
            }
            out.push(TouchDue {
                id: space.id.clone(),
                is_space,
                name: space.name.clone(),
                email,
                days,
                since_days,
                last: mail
                    .threads
                    .into_iter()
                    .next()
                    .map(|(account, email)| UnifiedRow { account, email }),
            });
        }
        Ok(out)
    })
    .await?;
    // Most overdue (relative to the rhythm) first; never-mailed last.
    out.sort_by(|a, b| {
        let over = |t: &TouchDue| {
            t.since_days
                .map_or(-1.0, |d| d as f64 / t.days.max(1) as f64)
        };
        over(b).total_cmp(&over(a))
    });
    Ok(out)
}

/// The digest of a conversation (cache only): open questions, promises, dates,
/// who joined. Reader shows it on long conversations.
pub async fn thread_digest(
    svc: &AccountService,
    account: &str,
    thread_id: &str,
) -> Result<tern_calendar::Digest, CommandError> {
    let key = svc.require(account).await?.key.as_str().to_owned();
    let own: std::collections::HashSet<String> = own_addresses(svc, &key)
        .await?
        .into_iter()
        .map(|a| a.to_lowercase())
        .collect();
    let (k, t) = (key.clone(), thread_id.to_owned());
    let texts = with_db(svc.db(), move |s| s.thread_texts(&k, &t)).await?;
    let now = now();
    Ok(tokio::task::spawn_blocking(move || {
        let messages = digest_messages(texts, &own);
        tern_calendar::digest(&messages, &own, now)
    })
    .await?)
}

/// One space's week (Week in review).
#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SpaceWeek {
    pub id: String,
    pub received: u32,
    pub sent: u32,
}

/// Week in review: mail against your usual, each space's week, meetings that
/// got no mail afterwards, and who's been waiting since the week began.
#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct WeekReview {
    /// Monday 00:00 (local) and the end of the period (unix seconds).
    pub from: i64,
    pub until: i64,
    pub mail: tern_store::WeekMail,
    pub spaces: Vec<SpaceWeek>,
    pub meetings_without_follow_up: Vec<OccurrenceRow>,
    pub meetings: u32,
    pub waiting: Vec<NudgeRow>,
}

/// The review of the week `weeks_back` weeks ago (0 = this week, up to now).
pub async fn week_review(
    svc: &AccountService,
    weeks_back: u32,
) -> Result<WeekReview, CommandError> {
    let prefs = crate::settings::get(svc).await.unwrap_or_default();
    let accounts = own_accounts(svc).await?;
    let now = now();
    let monday = tern_calendar::week_starts(now, 1)
        .first()
        .copied()
        .unwrap_or(now);
    let from = monday - weeks_back.min(52) as i64 * 7 * DAY;
    let until = (from + 7 * DAY).min(now);
    let spaces = prefs.spaces.clone();
    let (acc, sp) = (accounts.clone(), spaces.clone());
    let (mail, space_weeks, nudges) = with_db(svc.db(), move |s| {
        let mail = s.week_mail(&acc, from, until)?;
        let mut weeks = Vec::new();
        for space in &sp {
            let p = s.space_pulse(&acc, space, &[from], now)?;
            if let Some(w) = p.weeks.first()
                && w.received + w.sent > 0
            {
                weeks.push(SpaceWeek {
                    id: space.id.clone(),
                    received: w.received,
                    sent: w.sent,
                });
            }
        }
        weeks.sort_by_key(|a| std::cmp::Reverse(a.received + a.sent));
        let nudges = s.nudges(&acc, now, 1)?;
        Ok((mail, weeks, nudges))
    })
    .await?;
    let waiting = nudges
        .waiting
        .into_iter()
        .filter(|r| r.email.received_at >= from && r.email.received_at < until)
        .take(8)
        .collect();

    // Meetings with others in the period (ended), and whether any mail with
    // them came after.
    let mut ended: Vec<(OccurrenceRow, Vec<String>)> = Vec::new();
    for k in &accounts {
        let own = own_addresses(svc, k).await?;
        let k2 = k.clone();
        let events = with_db(svc.db(), move |s| s.events(&k2)).await?;
        let rows = tokio::task::spawn_blocking(move || {
            let mut rows = Vec::new();
            for e in &events {
                let view = event_from_json(e);
                let others: Vec<String> = view
                    .participants
                    .iter()
                    .map(|p| p.email.to_lowercase())
                    .filter(|e| e.contains('@') && !own.contains(e))
                    .collect();
                let status = my_status(&view, &own);
                if others.is_empty() || status == Some(tern_calendar::ParticipationStatus::Declined)
                {
                    continue;
                }
                let calendar_id = view.calendar_ids.first().cloned().unwrap_or_default();
                for occurrence in tern_calendar::occurrences(e, from, until) {
                    if occurrence.all_day
                        || occurrence.status == "cancelled"
                        || occurrence.end_utc > now
                    {
                        continue;
                    }
                    rows.push((
                        OccurrenceRow {
                            account: String::new(),
                            calendar_id: calendar_id.clone(),
                            occurrence,
                            my_status: status,
                        },
                        others.clone(),
                    ));
                }
            }
            rows
        })
        .await?;
        ended.extend(rows.into_iter().map(|(mut r, o)| {
            r.account = k.clone();
            (r, o)
        }));
    }
    let meetings = ended.len() as u32;
    let acc = accounts.clone();
    let mut without = with_db(svc.db(), move |s| {
        let mut out = Vec::new();
        for (row, others) in ended {
            let people = Space {
                id: "meeting".into(),
                name: "meeting".into(),
                addresses: others,
                ..Default::default()
            };
            let last = s.space_mail(&acc, &people, 1, 0)?.last;
            if last.is_none_or(|l| l < row.occurrence.end_utc) {
                out.push(row);
            }
        }
        Ok(out)
    })
    .await?;
    without.sort_by_key(|r| r.occurrence.start_utc);
    Ok(WeekReview {
        from,
        until,
        mail,
        spaces: space_weeks,
        meetings_without_follow_up: without,
        meetings,
        waiting,
    })
}

/// A conversation's cached messages as the digest's input.
fn digest_messages(
    texts: Vec<tern_store::ThreadText>,
    own: &std::collections::HashSet<String>,
) -> Vec<tern_calendar::DigestMessage> {
    texts
        .into_iter()
        .map(|m| {
            let from = m.from.first().cloned();
            let from_email = from
                .as_ref()
                .map(|a| a.email.to_lowercase())
                .unwrap_or_default();
            tern_calendar::DigestMessage {
                mine: m.sent || own.contains(&from_email),
                id: m.id,
                at: m.at,
                from_name: from.and_then(|a| a.name).filter(|n| !n.trim().is_empty()),
                from_email,
                people: m
                    .recipients
                    .into_iter()
                    .map(|a| {
                        (
                            a.name.filter(|n| !n.trim().is_empty()),
                            a.email.to_lowercase(),
                        )
                    })
                    .collect(),
                text: m.text,
            }
        })
        .collect()
}

/// One conversation in Welcome back.
#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct CatchItem {
    pub row: UnifiedRow,
    #[serde(flatten)]
    pub verdict: tern_calendar::Verdict,
}

/// Welcome back: everything that came into the inboxes since `since`, sorted into
/// needs you / solved without you / for your information, plus meetings that
/// were planned or moved meanwhile (still ahead). Cache only, own accounts.
#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct CatchUp {
    pub since: i64,
    pub needs: Vec<CatchItem>,
    pub solved: Vec<CatchItem>,
    pub fyi: Vec<CatchItem>,
    pub meetings: Vec<OccurrenceRow>,
}

pub async fn catch_up(svc: &AccountService, since: i64) -> Result<CatchUp, CommandError> {
    let accounts = own_accounts(svc).await?;
    let own = own_set(svc, &accounts).await?;
    let acc = accounts.clone();
    let items = with_db(svc.db(), move |s| {
        let mut out = Vec::new();
        for (account, thread, email) in s.inbox_threads_since(&acc, since, 600)? {
            let texts = s.thread_texts(&account, &thread)?;
            out.push((account, email, texts));
        }
        Ok(out)
    })
    .await?;
    let (mut needs, mut solved, mut fyi) = (Vec::new(), Vec::new(), Vec::new());
    let own2 = own;
    let classified = tokio::task::spawn_blocking(move || {
        let mut out = Vec::new();
        for (account, email, texts) in items {
            let category = email.category;
            let messages = digest_messages(texts, &own2);
            let category = match category {
                tern_core::MailCategory::People => "people",
                tern_core::MailCategory::Newsletters => "newsletters",
                tern_core::MailCategory::Notifications => "notifications",
            };
            if let Some(v) = tern_calendar::classify(&messages, &own2, since, category) {
                out.push(CatchItem {
                    row: UnifiedRow { account, email },
                    verdict: v,
                });
            }
        }
        out
    })
    .await?;
    for item in classified {
        match item.verdict.bucket {
            tern_calendar::Bucket::Needs => needs.push(item),
            tern_calendar::Bucket::Solved => solved.push(item),
            tern_calendar::Bucket::Fyi => fyi.push(item),
        }
    }
    // Questions first, then mail to you alone; newest first within each.
    needs.sort_by_key(|i| {
        (
            i.verdict.reason != "question",
            std::cmp::Reverse(i.row.email.received_at),
        )
    });

    // Meetings changed meanwhile and still ahead.
    let now = now();
    let mut meetings = Vec::new();
    for k in &accounts {
        let own_k = own_addresses(svc, k).await?;
        let k2 = k.clone();
        let events = with_db(svc.db(), move |s| s.events(&k2)).await?;
        let rows = tokio::task::spawn_blocking(move || {
            let mut rows = Vec::new();
            for e in &events {
                let updated = e["updated"].as_str().map(tern_core::parse_utc).unwrap_or(0);
                if updated < since {
                    continue;
                }
                let view = event_from_json(e);
                let status = my_status(&view, &own_k);
                // Only invitations (someone else planned or moved it), not your own events.
                if status.is_none() {
                    continue;
                }
                let calendar_id = view.calendar_ids.first().cloned().unwrap_or_default();
                if let Some(occurrence) = tern_calendar::occurrences(e, now, now + 60 * DAY)
                    .into_iter()
                    .find(|o| o.status != "cancelled")
                {
                    rows.push(OccurrenceRow {
                        account: String::new(),
                        calendar_id,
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
    meetings.sort_by_key(|r| r.occurrence.start_utc);
    meetings.truncate(12);
    Ok(CatchUp {
        since,
        needs,
        solved,
        fyi,
        meetings,
    })
}
