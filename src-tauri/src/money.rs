//! Bills to pay and contracts that renew (Place `bills`, Today, the Due
//! calendar): candidate mail from the cache (`Store::money_candidates`), read
//! with `tern_calendar::parse_bill` / `parse_renewal` over the body's text and
//! its attachments' text (`attach_index`). Paid = keyword `$tern-paid` on the
//! conversation (any device sees it). Everything is read on this device.

use serde::Serialize;
use tern_calendar::{Bill, Renewal};
use tern_core::Address;
use tern_sync::with_db;

use crate::accounts::AccountService;
use crate::error::CommandError;

/// Words in a subject or attachment name that make a message a possible bill.
const BILL_WORDS: &[&str] = &[
    "factuur",
    "facturen",
    "invoice",
    "rechnung",
    "facture",
    "nota ",
    "betalingsherinnering",
    "herinnering",
    "aanmaning",
    "payment reminder",
    "rappel",
    "mahnung",
    "afrekening",
    "te betalen",
    "amount due",
];
/// … and a possible contract or subscription.
const CONTRACT_WORDS: &[&str] = &[
    "contract",
    "overeenkomst",
    "agreement",
    "abonnement",
    "subscription",
    "renewal",
    "verlenging",
    "vernieuwing",
    "polis",
    "verzekering",
    "insurance",
    "lidmaatschap",
    "membership",
    "licentie",
    "license",
    "licence",
    "warranty",
    "garantie",
    "vertrag",
    "contrat",
];
const BILL_DAYS: i64 = 180;
const CONTRACT_DAYS: i64 = 400;

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct BillRow {
    pub account: String,
    pub email_id: String,
    pub thread_id: String,
    pub subject: String,
    pub from: Option<Address>,
    pub received_at: i64,
    pub paid: bool,
    #[serde(flatten)]
    pub bill: Bill,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct RenewalRow {
    pub account: String,
    pub email_id: String,
    pub thread_id: String,
    pub subject: String,
    pub from: Option<Address>,
    pub received_at: i64,
    #[serde(flatten)]
    pub renewal: Renewal,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Money {
    pub bills: Vec<BillRow>,
    pub renewals: Vec<RenewalRow>,
    /// Candidates whose contents aren't on this device yet (`money_refresh` reads them).
    pub unread: u32,
}

fn now() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |d| d.as_secs() as i64)
}

async fn own_keys(svc: &AccountService) -> Result<Vec<String>, CommandError> {
    Ok(with_db(svc.db(), |s| s.accounts())
        .await?
        .into_iter()
        .filter(|a| a.shared_from.is_none())
        .map(|a| a.key.as_str().to_owned())
        .collect())
}

/// What the cache knows (works offline).
pub async fn money(svc: &AccountService) -> Result<Money, CommandError> {
    let today = tern_calendar::local_date(now()).unwrap_or_default();
    let mut out = Money {
        bills: Vec::new(),
        renewals: Vec::new(),
        unread: 0,
    };
    for key in own_keys(svc).await? {
        let k = key.clone();
        let t = now();
        let (bills, contracts, texts) = with_db(svc.db(), move |s| {
            let bills = s.money_candidates(&k, t - BILL_DAYS * 86_400, BILL_WORDS, 200)?;
            let contracts =
                s.money_candidates(&k, t - CONTRACT_DAYS * 86_400, CONTRACT_WORDS, 200)?;
            let mut texts = std::collections::HashMap::new();
            for m in bills.iter().chain(&contracts).filter(|m| m.has_body) {
                if !texts.contains_key(&m.id) {
                    texts.insert(
                        m.id.clone(),
                        format!("{}\n{}", m.subject, s.email_full_text(&k, &m.id)?),
                    );
                }
            }
            Ok((bills, contracts, texts))
        })
        .await?;
        let mut seen = std::collections::HashSet::new();
        for m in bills.iter().chain(&contracts).filter(|m| !m.has_body) {
            if seen.insert(m.id.clone()) {
                out.unread += 1;
            }
        }
        for m in bills.iter().filter(|m| m.has_body) {
            let Some(bill) = texts.get(&m.id).and_then(|t| tern_calendar::parse_bill(t)) else {
                continue;
            };
            out.bills.push(BillRow {
                account: key.clone(),
                email_id: m.id.clone(),
                thread_id: m.thread_id.clone(),
                subject: m.subject.clone(),
                from: m.from.first().cloned(),
                received_at: m.received_at,
                paid: m
                    .labels
                    .iter()
                    .any(|l| l.eq_ignore_ascii_case(tern_core::PAID)),
                bill,
            });
        }
        for m in contracts.iter().filter(|m| m.has_body) {
            let Some(renewal) = texts
                .get(&m.id)
                .and_then(|t| tern_calendar::parse_renewal(t))
            else {
                continue;
            };
            // Past ones are no longer actionable (a week's grace).
            let last = renewal
                .cancel_by
                .clone()
                .unwrap_or_else(|| renewal.date.clone());
            if renewal.date < today && last < today {
                continue;
            }
            // The same renewal mailed twice (reminders): keep the newest.
            if out.renewals.iter().any(|r| {
                r.renewal.date == renewal.date
                    && r.from.as_ref().map(|a| a.email.to_lowercase())
                        == m.from.first().map(|a| a.email.to_lowercase())
            }) {
                continue;
            }
            out.renewals.push(RenewalRow {
                account: key.clone(),
                email_id: m.id.clone(),
                thread_id: m.thread_id.clone(),
                subject: m.subject.clone(),
                from: m.from.first().cloned(),
                received_at: m.received_at,
                renewal,
            });
        }
    }
    // Soonest first; without a date by when it came.
    out.bills.sort_by(|a, b| match (&a.bill.due, &b.bill.due) {
        (Some(x), Some(y)) => x.cmp(y),
        (Some(_), None) => std::cmp::Ordering::Less,
        (None, Some(_)) => std::cmp::Ordering::Greater,
        (None, None) => b.received_at.cmp(&a.received_at),
    });
    out.renewals.sort_by(|a, b| {
        let key = |r: &RenewalRow| {
            r.renewal
                .cancel_by
                .clone()
                .unwrap_or_else(|| r.renewal.date.clone())
        };
        key(a).cmp(&key(b))
    });
    Ok(out)
}

/// Fetch and read candidates not on this device yet (online; ≤ 15 per account),
/// then what the cache knows.
pub async fn refresh(svc: &AccountService) -> Result<Money, CommandError> {
    const FETCH: usize = 15;
    for key in own_keys(svc).await? {
        if svc.engine(&key).is_none() {
            continue;
        }
        let k = key.clone();
        let t = now();
        let missing: Vec<String> = with_db(svc.db(), move |s| {
            let mut ids = Vec::new();
            for (words, days) in [(BILL_WORDS, BILL_DAYS), (CONTRACT_WORDS, CONTRACT_DAYS)] {
                let found = s.money_candidates(&k, t - days * 86_400, words, 200)?;
                // With attachments not read yet (the background may not have got there).
                let with_files: Vec<String> = found
                    .iter()
                    .filter(|m| m.has_body && m.has_attachment)
                    .map(|m| m.id.clone())
                    .collect();
                let unread = s.attachments_unread(&k, &with_files)?;
                for m in found {
                    if (!m.has_body || unread.contains(&m.id)) && !ids.contains(&m.id) {
                        ids.push(m.id);
                    }
                }
            }
            Ok(ids)
        })
        .await?;
        let take: Vec<String> = missing.into_iter().take(FETCH).collect();
        crate::attach_index::fetch_and_read(svc, &key, &key, &take).await;
    }
    money(svc).await
}
