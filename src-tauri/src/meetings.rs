//! The meeting companion: what Tern knows about the people in a meeting, from the
//! cache of the own accounts (nothing is asked from a server). The UI adds the
//! event itself, attachments, the notes pad and what happens afterwards.

use serde::Serialize;
use tern_calendar::ParticipationStatus;
use tern_core::Space;
use tern_store::NudgeRow;
use tern_sync::with_db;

use crate::accounts::AccountService;
use crate::calendar::own_addresses;
use crate::contacts::ContactRow;
use crate::error::{CommandError, ErrorKind};
use crate::unified::UnifiedRow;

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Attendee {
    pub name: String,
    pub email: String,
    /// Their answer to the invitation (the organizer: none).
    pub status: Option<ParticipationStatus>,
    pub organizer: bool,
    /// One of your own addresses.
    pub me: bool,
    pub contact: Option<ContactRow>,
    /// Ids of the spaces they belong to.
    pub spaces: Vec<String>,
    /// Newest message with them (unix seconds).
    pub last: Option<i64>,
    /// Conversations with them in the cache.
    pub conversations: u32,
    /// Their conversations waiting for your answer.
    pub waiting: Vec<NudgeRow>,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct MeetingContext {
    pub attendees: Vec<Attendee>,
    /// Recent conversations with any of the others, newest first (≤ 10).
    pub conversations: Vec<UnifiedRow>,
}

fn now() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or_default()
}

pub async fn context(
    svc: &AccountService,
    account: &str,
    event_id: &str,
) -> Result<MeetingContext, CommandError> {
    let Some(event) = crate::calendar::get(svc, account, event_id).await? else {
        return Err(CommandError::new(
            ErrorKind::InvalidInput,
            "that event is gone",
        ));
    };
    let own = own_addresses(svc, account).await?;
    let spaces = crate::settings::get(svc).await.unwrap_or_default().spaces;

    // Everyone: participants, plus the organizer when they aren't listed.
    let mut people: Vec<(String, String, Option<ParticipationStatus>, bool)> = event
        .participants
        .iter()
        .map(|p| {
            let organizer = event
                .organizer
                .as_deref()
                .is_some_and(|o| o.eq_ignore_ascii_case(&p.email));
            (
                p.name.clone(),
                p.email.to_lowercase(),
                (!organizer).then_some(p.status),
                organizer,
            )
        })
        .collect();
    if let Some(o) = &event.organizer
        && !people.iter().any(|(_, e, _, _)| e.eq_ignore_ascii_case(o))
    {
        people.insert(0, (String::new(), o.to_lowercase(), None, true));
    }
    people.retain(|(_, e, _, _)| e.contains('@'));
    let mut seen = std::collections::HashSet::new();
    people.retain(|p| seen.insert(p.1.clone()));

    let accounts: Vec<String> = with_db(svc.db(), |s| {
        Ok(s.accounts()?
            .into_iter()
            .filter(|a| a.shared_from.is_none())
            .map(|a| a.key.as_str().to_owned())
            .collect::<Vec<_>>())
    })
    .await?;
    let now = now();
    let year_start = tern_calendar::year_start_local(now);
    let others: Vec<String> = people
        .iter()
        .filter(|p| !own.contains(&p.1))
        .map(|p| p.1.clone())
        .collect();
    let (acc, list, oth) = (accounts.clone(), people.clone(), others.clone());
    let (per_person, together, nudges, contacts) = with_db(svc.db(), move |s| {
        let mut per = Vec::new();
        for (_, email, _, _) in &list {
            let sp = Space {
                id: "p".into(),
                name: "p".into(),
                addresses: vec![email.clone()],
                ..Default::default()
            };
            per.push(s.space_mail(&acc, &sp, 0, year_start)?);
        }
        let all = Space {
            id: "m".into(),
            name: "m".into(),
            addresses: oth,
            ..Default::default()
        };
        let together = if all.addresses.is_empty() {
            Default::default()
        } else {
            s.space_mail(&acc, &all, 10, year_start)?
        };
        Ok((
            per,
            together,
            s.nudges(&acc, now, 1)?,
            s.contacts(None, None, "", 100_000)?,
        ))
    })
    .await?;

    let attendees = people
        .into_iter()
        .zip(per_person)
        .map(|((name, email, status, organizer), mail)| {
            let me = own.contains(&email);
            let contact = contacts
                .iter()
                .find(|(a, c)| {
                    accounts.contains(a)
                        && c.emails
                            .iter()
                            .any(|e| e.value.eq_ignore_ascii_case(&email))
                })
                .map(|(account, contact)| ContactRow {
                    account: account.clone(),
                    contact: contact.clone(),
                });
            let name = if !name.trim().is_empty() {
                name
            } else {
                contact
                    .as_ref()
                    .map(|c| c.contact.display_name.clone())
                    .unwrap_or_default()
            };
            Attendee {
                spaces: spaces
                    .iter()
                    .filter(|s| s.matches(&email))
                    .map(|s| s.id.clone())
                    .collect(),
                waiting: if me {
                    Vec::new()
                } else {
                    nudges
                        .waiting
                        .iter()
                        .filter(|r| {
                            r.email
                                .from
                                .iter()
                                .any(|a| a.email.eq_ignore_ascii_case(&email))
                        })
                        .cloned()
                        .collect()
                },
                last: if me { None } else { mail.last },
                conversations: if me { 0 } else { mail.total },
                name,
                email,
                status,
                organizer,
                me,
                contact,
            }
        })
        .collect();
    Ok(MeetingContext {
        attendees,
        conversations: together
            .threads
            .into_iter()
            .map(|(account, email)| UnifiedRow { account, email })
            .collect(),
    })
}

/// "Running late": a short note to everyone else in the meeting ("I'm running about
/// 10 minutes late for Design sync. See you soon."), from the identity that is my
/// participant address (else the default one), sent like any message: held for undo
/// send, so the Sent toast's Undo stops it. `dutch` words it in Dutch. Returns the
/// send result and how many people it goes to.
pub async fn running_late(
    svc: &AccountService,
    account: &str,
    event_id: &str,
    minutes: u32,
    dutch: bool,
) -> Result<(crate::compose::SendResult, usize, String), CommandError> {
    let Some(event) = crate::calendar::get(svc, account, event_id).await? else {
        return Err(CommandError::new(
            ErrorKind::InvalidInput,
            "that event is gone",
        ));
    };
    let own = own_addresses(svc, account).await?;
    let mine = |e: &str| own.iter().any(|o| o.eq_ignore_ascii_case(e));
    let mut to: Vec<tern_core::Address> = Vec::new();
    let mut add = |name: Option<String>, email: &str| {
        if !mine(email) && !to.iter().any(|a| a.email.eq_ignore_ascii_case(email)) {
            to.push(tern_core::Address {
                name: name.filter(|n| !n.trim().is_empty()),
                email: email.to_owned(),
            });
        }
    };
    for p in &event.participants {
        add(Some(p.name.clone()), &p.email);
    }
    if let Some(o) = &event.organizer {
        add(None, o);
    }
    if to.is_empty() {
        return Err(CommandError::new(
            ErrorKind::InvalidInput,
            "nobody else is in this meeting",
        ));
    }
    let title = if event.title.trim().is_empty() {
        if dutch {
            "de afspraak".to_owned()
        } else {
            "the meeting".to_owned()
        }
    } else {
        event.title.trim().to_owned()
    };
    let (subject, text) = if dutch {
        (
            format!("Later: {title}"),
            format!("Ik ben ongeveer {minutes} minuten later voor {title}. Tot zo."),
        )
    } else {
        (
            format!("Running late: {title}"),
            format!("I'm running about {minutes} minutes late for {title}. See you soon."),
        )
    };
    let mut nd = crate::compose::new_draft(svc, account, None, None, None).await?;
    // Write from the address the invitation went to, when it is one of my identities.
    let me = event
        .participants
        .iter()
        .find(|p| mine(&p.email))
        .map(|p| p.email.to_lowercase());
    if let Some(me) = me {
        let ids = crate::compose::identities(svc, &nd.account)
            .await
            .unwrap_or_default();
        if let Some(i) = ids.iter().find(|i| i.email.eq_ignore_ascii_case(&me)) {
            nd.draft.identity_id = Some(i.id.clone());
        }
    }
    nd.draft.html = crate::compose::text_with_signature(svc, &nd, &text).await;
    let n = to.len();
    nd.draft.to = to;
    nd.draft.subject = subject;
    let saved = crate::compose::save_draft(svc, &nd.account, nd.draft).await?;
    let sent = crate::compose::send_draft(svc, &nd.account, &saved.id, None).await?;
    Ok((sent, n, nd.account))
}
