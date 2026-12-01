//! Inbox clean-up: who fills the Inbox (counted on the server, newest first).

use serde::Serialize;
use serde_json::{Value, json};

use crate::{JmapClient, JmapError};

const CORE: &str = "urn:ietf:params:jmap:core";
const MAIL: &str = "urn:ietf:params:jmap:mail";

/// One sender's mail in the Inbox.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SenderStat {
    pub email: String,
    pub name: Option<String>,
    pub count: u32,
    pub unread: u32,
    /// Newest message (unix seconds) and its id (for unsubscribing).
    pub newest_at: i64,
    pub newest_id: String,
    /// The newest message says how to unsubscribe (`List-Unsubscribe`).
    pub list: bool,
}

/// Count `Email/get` results per sender (input newest first).
pub fn tally(emails: &[Value]) -> Vec<SenderStat> {
    let mut out: Vec<SenderStat> = Vec::new();
    for e in emails {
        let Some(from) = e["from"].as_array().and_then(|a| a.first()) else {
            continue;
        };
        let Some(email) = from["email"].as_str().map(|s| s.trim().to_lowercase()) else {
            continue;
        };
        if email.is_empty() {
            continue;
        }
        let unread = e["keywords"]["$seen"].as_bool() != Some(true);
        let at = e["receivedAt"]
            .as_str()
            .and_then(utc_seconds)
            .unwrap_or_default();
        match out.iter_mut().find(|s| s.email == email) {
            Some(s) => {
                s.count += 1;
                s.unread += unread as u32;
            }
            None => out.push(SenderStat {
                name: from["name"]
                    .as_str()
                    .filter(|n| !n.trim().is_empty())
                    .map(str::to_owned),
                email,
                count: 1,
                unread: unread as u32,
                newest_at: at,
                newest_id: e["id"].as_str().unwrap_or_default().to_owned(),
                list: e["header:List-Unsubscribe:asURLs"]
                    .as_array()
                    .is_some_and(|a| !a.is_empty()),
            }),
        }
    }
    out.sort_by(|a, b| b.count.cmp(&a.count).then(b.newest_at.cmp(&a.newest_at)));
    out
}

/// RFC 3339 UTC date → unix seconds (JMAP `UTCDate`, e.g. `2026-11-26T08:13:00Z`).
fn utc_seconds(s: &str) -> Option<i64> {
    let date = tern_core::parse_date(s.get(..10)?)?;
    let h: i64 = s.get(11..13)?.parse().ok()?;
    let m: i64 = s.get(14..16)?.parse().ok()?;
    let sec: i64 = s.get(17..19)?.parse().ok()?;
    Some(date + h * 3600 + m * 60 + sec)
}

impl JmapClient {
    /// Senders of the newest `max` messages in `inbox`, most mail first.
    pub async fn inbox_senders(
        &self,
        inbox: &str,
        max: usize,
    ) -> Result<Vec<SenderStat>, JmapError> {
        const PAGE: usize = 500;
        let mut emails = Vec::new();
        let mut position = 0;
        while emails.len() < max {
            let r = self
                .raw_call(
                    &[CORE, MAIL],
                    vec![
                        (
                            "Email/query",
                            json!({"accountId": self.mail_account_id, "filter": {"inMailbox": inbox},
                                   "sort": [{"property": "receivedAt", "isAscending": false}],
                                   "position": position, "limit": PAGE}),
                        ),
                        (
                            "Email/get",
                            json!({"accountId": self.mail_account_id,
                                   "#ids": {"resultOf": "c0", "name": "Email/query", "path": "/ids"},
                                   "properties": ["from", "receivedAt", "keywords", "header:List-Unsubscribe:asURLs"]}),
                        ),
                    ],
                )
                .await?;
            let found = r[0]["ids"].as_array().map_or(0, Vec::len);
            emails.extend(r[1]["list"].as_array().cloned().unwrap_or_default());
            if found < PAGE {
                break;
            }
            position += PAGE;
        }
        emails.truncate(max);
        Ok(tally(&emails))
    }
}

impl JmapClient {
    /// The `Date` header (JMAP `sentAt`, with the sender's UTC offset) of the newest
    /// message from `address`, if any.
    pub async fn last_sent_at(&self, address: &str) -> Result<Option<String>, JmapError> {
        let address = address.trim().to_lowercase();
        let r = self
            .raw_call(
                &[CORE, MAIL],
                vec![
                    (
                        "Email/query",
                        json!({"accountId": self.mail_account_id, "filter": {"from": address},
                               "sort": [{"property": "receivedAt", "isAscending": false}], "limit": 5}),
                    ),
                    (
                        "Email/get",
                        json!({"accountId": self.mail_account_id,
                               "#ids": {"resultOf": "c0", "name": "Email/query", "path": "/ids"},
                               "properties": ["from", "sentAt"]}),
                    ),
                ],
            )
            .await?;
        Ok(r[1]["list"]
            .as_array()
            .into_iter()
            .flatten()
            .find(|e| {
                e["from"].as_array().is_some_and(|f| {
                    f.iter().any(|a| {
                        a["email"]
                            .as_str()
                            .is_some_and(|x| x.trim().to_lowercase() == address)
                    })
                })
            })
            .and_then(|e| e["sentAt"].as_str())
            .map(str::to_owned))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn senders_are_counted_newest_first() {
        let mail = |id: &str, from: &str, at: &str, seen: bool, list: bool| {
            json!({"id": id, "from": [{"name": "N", "email": from}], "receivedAt": at,
                   "keywords": if seen { json!({"$seen": true}) } else { json!({}) },
                   "header:List-Unsubscribe:asURLs": if list { json!(["https://x/u"]) } else { Value::Null }})
        };
        let stats = tally(&[
            mail(
                "3",
                "News@Shop.example",
                "2026-11-26T08:00:00Z",
                false,
                true,
            ),
            mail("2", "carol@x.example", "2026-11-25T08:00:00Z", true, false),
            mail("1", "news@shop.example", "2026-11-20T08:00:00Z", true, true),
        ]);
        assert_eq!(stats.len(), 2);
        assert_eq!(stats[0].email, "news@shop.example");
        assert_eq!(
            (stats[0].count, stats[0].unread, stats[0].newest_id.as_str()),
            (2, 1, "3")
        );
        assert!(stats[0].list && !stats[1].list);
        assert_eq!(stats[0].newest_at, 1_795_651_200 + 8 * 3600);
    }
}

/// A big message, for freeing storage.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct BigEmail {
    pub id: String,
    pub thread_id: String,
    pub subject: String,
    pub from_name: Option<String>,
    pub from_email: String,
    pub received_at: i64,
    pub size: u64,
    pub mailbox_ids: Vec<String>,
    /// Its attachments, biggest first.
    pub attachments: Vec<BigAttachment>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct BigAttachment {
    pub name: Option<String>,
    pub mime_type: String,
    pub size: u64,
}

/// `Email/get` results → big messages.
pub fn big_emails(list: &[Value]) -> Vec<BigEmail> {
    list.iter()
        .filter_map(|e| {
            let from = e["from"].as_array().and_then(|a| a.first());
            let mut attachments: Vec<BigAttachment> = e["attachments"]
                .as_array()
                .into_iter()
                .flatten()
                .map(|a| BigAttachment {
                    name: a["name"]
                        .as_str()
                        .filter(|n| !n.trim().is_empty())
                        .map(str::to_owned),
                    mime_type: a["type"]
                        .as_str()
                        .unwrap_or("application/octet-stream")
                        .to_owned(),
                    size: a["size"].as_u64().unwrap_or(0),
                })
                .collect();
            attachments.sort_by_key(|a| std::cmp::Reverse(a.size));
            Some(BigEmail {
                id: e["id"].as_str()?.to_owned(),
                thread_id: e["threadId"].as_str().unwrap_or_default().to_owned(),
                subject: e["subject"].as_str().unwrap_or_default().to_owned(),
                from_name: from
                    .and_then(|f| f["name"].as_str())
                    .filter(|n| !n.trim().is_empty())
                    .map(str::to_owned),
                from_email: from
                    .and_then(|f| f["email"].as_str())
                    .unwrap_or_default()
                    .to_owned(),
                received_at: e["receivedAt"]
                    .as_str()
                    .and_then(utc_seconds)
                    .unwrap_or_default(),
                size: e["size"].as_u64().unwrap_or(0),
                mailbox_ids: e["mailboxIds"]
                    .as_object()
                    .map(|m| {
                        m.iter()
                            .filter(|(_, v)| v.as_bool() == Some(true))
                            .map(|(k, _)| k.clone())
                            .collect()
                    })
                    .unwrap_or_default(),
                attachments,
            })
        })
        .collect()
}

impl JmapClient {
    /// The `limit` biggest messages in every folder, biggest first.
    pub async fn largest_emails(&self, limit: usize) -> Result<Vec<BigEmail>, JmapError> {
        let r = self
            .raw_call(
                &[CORE, MAIL],
                vec![
                    (
                        "Email/query",
                        json!({"accountId": self.mail_account_id,
                               "sort": [{"property": "size", "isAscending": false}],
                               "limit": limit}),
                    ),
                    (
                        "Email/get",
                        json!({"accountId": self.mail_account_id,
                               "#ids": {"resultOf": "c0", "name": "Email/query", "path": "/ids"},
                               "properties": ["threadId", "subject", "from", "receivedAt", "size", "mailboxIds", "attachments"]}),
                    ),
                ],
            )
            .await?;
        let mut out = big_emails(r[1]["list"].as_array().map_or(&[][..], Vec::as_slice));
        out.sort_by_key(|e| std::cmp::Reverse(e.size));
        Ok(out)
    }
}
