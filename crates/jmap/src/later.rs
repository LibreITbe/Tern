//! Undo send, send later and snooze on the server.
//!
//! A held submission (`HOLDFOR` / `HOLDUNTIL`) can be cancelled until it leaves;
//! the message then goes back to Drafts. Messages sent later wait in the
//! "scheduled" mailbox, snoozed ones in "snoozed" with a `$snoozed-<time>`
//! keyword; [`JmapClient::move_due_mail`] (run by any Tern that is online)
//! moves them on when their time has come.

use serde_json::{Map, Value, json};
use tern_core::{FOLLOW_UP, MailboxTarget, follow_up_due, snooze_until};

use crate::{JmapClient, JmapError};

const USING: [&str; 3] = [
    "urn:ietf:params:jmap:core",
    "urn:ietf:params:jmap:mail",
    "urn:ietf:params:jmap:submission",
];

pub(crate) fn rfc3339(t: i64) -> String {
    tern_core::format_utc(t)
}

fn ids(v: &Value) -> Vec<String> {
    v.as_array()
        .map(|a| {
            a.iter()
                .filter_map(|x| x.as_str().map(str::to_owned))
                .collect()
        })
        .unwrap_or_default()
}

impl JmapClient {
    /// How far ahead the server accepts a held message (seconds; 0 = not at all).
    /// Read from the session document: jmap-client can't parse Stalwart's
    /// `submissionExtensions` (an object, not a list) and drops the capability.
    pub async fn max_delayed_send(&self) -> Result<i64, JmapError> {
        let session = self.raw_get(self.inner.session_url()).await?;
        Ok(session["accounts"][&self.mail_account_id]["accountCapabilities"]
            ["urn:ietf:params:jmap:submission"]["maxDelayedSend"]
            .as_i64()
            .unwrap_or(0))
    }

    /// Can a message be held until `at` (unix seconds)?
    pub async fn can_hold_until(&self, at: i64) -> Result<bool, JmapError> {
        let now = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map_or(0, |d| d.as_secs() as i64);
        Ok(at - now <= self.max_delayed_send().await?)
    }

    fn role_target(role: &str, name: &str) -> MailboxTarget {
        MailboxTarget::Role {
            role: role.into(),
            name: name.into(),
        }
    }

    /// Pending (not yet sent) submissions of an email: `(id, sendAt)`.
    pub async fn pending_submissions(
        &self,
        email_id: &str,
    ) -> Result<Vec<(String, i64)>, JmapError> {
        let account = &self.mail_account_id;
        let r = self
            .raw_call(
                &USING,
                vec![
                    (
                        "EmailSubmission/query",
                        json!({"accountId": account,
                            "filter": {"emailIds": [email_id], "undoStatus": "pending"}}),
                    ),
                    (
                        "EmailSubmission/get",
                        json!({"accountId": account, "properties": ["id", "sendAt", "undoStatus"],
                            "#ids": {"resultOf": "c0", "name": "EmailSubmission/query", "path": "/ids"}}),
                    ),
                ],
            )
            .await?;
        Ok(r[1]["list"]
            .as_array()
            .into_iter()
            .flatten()
            .filter(|s| s["undoStatus"] == "pending")
            .filter_map(|s| {
                Some((
                    s["id"].as_str()?.to_owned(),
                    s["sendAt"].as_str().map(tern_core::parse_utc).unwrap_or(0),
                ))
            })
            .collect())
    }

    /// Stop held messages (a mail merge's copies) and delete them. Returns
    /// how many were stopped; ones that already left are counted out.
    pub async fn cancel_and_destroy(&self, sent: &[(String, String)]) -> Result<usize, JmapError> {
        if sent.is_empty() {
            return Ok(0);
        }
        let account = &self.mail_account_id;
        let update: Map<String, Value> = sent
            .iter()
            .map(|(_, sub)| (sub.clone(), json!({"undoStatus": "canceled"})))
            .collect();
        let r = self
            .raw_call(
                &USING,
                vec![(
                    "EmailSubmission/set",
                    json!({"accountId": account, "update": update}),
                )],
            )
            .await?;
        let stopped: Vec<String> = sent
            .iter()
            .filter(|(_, sub)| r[0]["notUpdated"].get(sub).is_none())
            .map(|(email, _)| email.clone())
            .collect();
        if !stopped.is_empty() {
            self.raw_call(
                &USING,
                vec![(
                    "Email/set",
                    json!({"accountId": account, "destroy": stopped}),
                )],
            )
            .await?;
        }
        Ok(stopped.len())
    }

    /// Stop a held message from going out and put it back in Drafts.
    /// `submission` is known right after sending; otherwise it is looked up.
    /// Fails with `Rejected` when it has already left.
    pub async fn cancel_send(
        &self,
        email_id: &str,
        submission: Option<&str>,
    ) -> Result<(), JmapError> {
        let submissions: Vec<String> = match submission {
            Some(s) => vec![s.to_owned()],
            None => self
                .pending_submissions(email_id)
                .await?
                .into_iter()
                .map(|(id, _)| id)
                .collect(),
        };
        if submissions.is_empty() {
            return Err(JmapError::Rejected("it has already been sent".into()));
        }
        let account = &self.mail_account_id;
        let update: Map<String, Value> = submissions
            .iter()
            .map(|id| (id.clone(), json!({"undoStatus": "canceled"})))
            .collect();
        let r = self
            .raw_call(
                &USING,
                vec![(
                    "EmailSubmission/set",
                    json!({"accountId": account, "update": update}),
                )],
            )
            .await?;
        if r[0]["notUpdated"]
            .as_object()
            .is_some_and(|m| !m.is_empty())
        {
            return Err(JmapError::Rejected("it has already been sent".into()));
        }
        let drafts = self
            .resolve_target(&Self::role_target("drafts", "Drafts"))
            .await?;
        let r = self
            .raw_call(
                &USING,
                vec![(
                    "Email/set",
                    json!({"accountId": account, "update": {email_id: {
                        "mailboxIds": {drafts: true},
                        "keywords/$draft": true,
                    }}}),
                )],
            )
            .await?;
        if let Some((_, e)) = r[0]["notUpdated"].as_object().and_then(|m| m.iter().next()) {
            return Err(JmapError::Rejected(format!(
                "it wasn't sent, but couldn't go back to Drafts: {}",
                e["description"].as_str().unwrap_or("refused")
            )));
        }
        Ok(())
    }

    /// Move on what is due: sent "later" messages from Scheduled to Sent, and
    /// snoozed ones whose time has come back to the Inbox (unread). Returns how
    /// many messages moved.
    pub async fn move_due_mail(&self, now: i64) -> Result<u32, JmapError> {
        let boxes = crate::MailServer::mailboxes(self).await?.list;
        let find = |role: &str| {
            boxes
                .iter()
                .find(|m| m.role.as_deref() == Some(role))
                .filter(|m| m.total_emails > 0)
                .map(|m| m.id.clone())
        };
        let (scheduled, snoozed) = (find("scheduled"), find("snoozed"));
        let account = &self.mail_account_id;
        let mut update = Map::new();

        if let Some(scheduled) = &scheduled {
            let r = self
                .raw_call(
                    &USING,
                    vec![(
                        "Email/query",
                        json!({"accountId": account, "filter": {"inMailbox": scheduled}, "limit": 500}),
                    )],
                )
                .await?;
            let emails = ids(&r[0]["ids"]);
            if !emails.is_empty() {
                let r = self
                    .raw_call(
                        &USING,
                        vec![
                            (
                                "EmailSubmission/query",
                                json!({"accountId": account, "filter": {"emailIds": emails}}),
                            ),
                            (
                                "EmailSubmission/get",
                                json!({"accountId": account, "properties": ["emailId", "undoStatus"],
                                    "#ids": {"resultOf": "c0", "name": "EmailSubmission/query", "path": "/ids"}}),
                            ),
                        ],
                    )
                    .await?;
                let subs = r[1]["list"].as_array().cloned().unwrap_or_default();
                let status = |email: &str, s: &str| {
                    subs.iter()
                        .any(|x| x["emailId"] == email && x["undoStatus"] == s)
                };
                let mut sent = None;
                let mut drafts = None;
                for e in &emails {
                    if status(e, "pending") {
                        continue;
                    }
                    let target = if status(e, "final") {
                        if sent.is_none() {
                            sent = Some(
                                self.resolve_target(&Self::role_target("sent", "Sent"))
                                    .await?,
                            );
                        }
                        sent.clone().unwrap()
                    } else if status(e, "canceled") {
                        // Cancelled elsewhere without being put back.
                        if drafts.is_none() {
                            drafts = Some(
                                self.resolve_target(&Self::role_target("drafts", "Drafts"))
                                    .await?,
                            );
                        }
                        update.insert(e.clone(), json!({"mailboxIds": {drafts.clone().unwrap(): true}, "keywords/$draft": true}));
                        continue;
                    } else {
                        continue; // no submission: someone filed it here by hand
                    };
                    update.insert(e.clone(), json!({ "mailboxIds": { target: true } }));
                }
            }
        }

        if let Some(snoozed) = &snoozed {
            let r = self
                .raw_call(
                    &USING,
                    vec![
                        (
                            "Email/query",
                            json!({"accountId": account, "filter": {"inMailbox": snoozed}, "limit": 500}),
                        ),
                        (
                            "Email/get",
                            json!({"accountId": account, "properties": ["keywords"],
                                "#ids": {"resultOf": "c0", "name": "Email/query", "path": "/ids"}}),
                        ),
                    ],
                )
                .await?;
            let mut inbox = None;
            for e in r[1]["list"].as_array().into_iter().flatten() {
                let Some(id) = e["id"].as_str() else { continue };
                // Normally one; a message snoozed again after being moved out by
                // hand keeps the old one too: wake at the latest, clear them all.
                let marks: Vec<(String, i64)> = e["keywords"]
                    .as_object()
                    .into_iter()
                    .flatten()
                    .filter_map(|(k, _)| snooze_until(k).map(|t| (k.clone(), t)))
                    .collect();
                match marks.iter().map(|(_, t)| *t).max() {
                    Some(until) if until <= now => {}
                    _ => continue,
                }
                if inbox.is_none() {
                    inbox = Some(
                        self.resolve_target(&Self::role_target("inbox", "Inbox"))
                            .await?,
                    );
                }
                let mut patch = Map::new();
                patch.insert("mailboxIds".into(), json!({ inbox.clone().unwrap(): true }));
                for (keyword, _) in &marks {
                    patch.insert(format!("keywords/{keyword}"), Value::Null);
                }
                patch.insert("keywords/$seen".into(), Value::Null);
                update.insert(id.to_owned(), Value::Object(patch));
            }
        }

        if update.is_empty() {
            return Ok(0);
        }
        let n = update.len() as u32;
        let r = self
            .raw_call(
                &USING,
                vec![("Email/set", json!({"accountId": account, "update": update}))],
            )
            .await?;
        let failed = r[0]["notUpdated"].as_object().map_or(0, |m| m.len()) as u32;
        Ok(n - failed)
    }

    /// Sender addresses (lowercase) and `receivedAt` of every email in a thread.
    pub async fn thread_senders(
        &self,
        thread_id: &str,
    ) -> Result<Vec<(Vec<String>, i64)>, JmapError> {
        let account = &self.mail_account_id;
        let r = self
            .raw_call(
                &USING,
                vec![
                    ("Thread/get", json!({"accountId": account, "ids": [thread_id]})),
                    (
                        "Email/get",
                        json!({"accountId": account, "properties": ["from", "receivedAt"],
                            "#ids": {"resultOf": "c0", "name": "Thread/get", "path": "/list/*/emailIds"}}),
                    ),
                ],
            )
            .await?;
        Ok(r[1]["list"]
            .as_array()
            .into_iter()
            .flatten()
            .map(|e| {
                let from = e["from"]
                    .as_array()
                    .into_iter()
                    .flatten()
                    .filter_map(|a| a["email"].as_str().map(str::to_lowercase))
                    .collect();
                let at = e["receivedAt"]
                    .as_str()
                    .map(tern_core::parse_utc)
                    .unwrap_or(0);
                (from, at)
            })
            .collect())
    }

    /// Settle a due follow-up reminder (see [`crate::MailServer::finish_follow_up`]).
    /// Re-reads the keywords first: another device may have done it already.
    pub async fn finish_follow_up(
        &self,
        email_id: &str,
        now: i64,
        back_to_inbox: bool,
    ) -> Result<bool, JmapError> {
        let account = &self.mail_account_id;
        let r = self
            .raw_call(
                &USING,
                vec![(
                    "Email/get",
                    json!({"accountId": account, "ids": [email_id], "properties": ["keywords"]}),
                )],
            )
            .await?;
        let marks: Vec<(String, i64)> = r[0]["list"][0]["keywords"]
            .as_object()
            .into_iter()
            .flatten()
            .filter_map(|(k, _)| follow_up_due(k).map(|t| (k.clone(), t)))
            .collect();
        if !marks.iter().any(|(_, t)| *t <= now) {
            return Ok(false);
        }
        let mut patch = Map::new();
        for (keyword, _) in &marks {
            patch.insert(format!("keywords/{keyword}"), Value::Null);
        }
        if back_to_inbox {
            let inbox = self
                .resolve_target(&Self::role_target("inbox", "Inbox"))
                .await?;
            patch.insert(format!("mailboxIds/{inbox}"), Value::Bool(true));
            patch.insert("keywords/$seen".into(), Value::Null);
            patch.insert(format!("keywords/{FOLLOW_UP}"), Value::Bool(true));
        }
        let r = self
            .raw_call(
                &USING,
                vec![(
                    "Email/set",
                    json!({"accountId": account, "update": {email_id: Value::Object(patch)}}),
                )],
            )
            .await?;
        if let Some((_, e)) = r[0]["notUpdated"].as_object().and_then(|m| m.iter().next()) {
            return Err(JmapError::Rejected(format!(
                "the follow-up reminder couldn't be handled: {}",
                e["description"].as_str().unwrap_or("refused")
            )));
        }
        Ok(true)
    }
}

/// A message that comes back or goes out between two times (Today's "Back today").
#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ComingBack {
    pub email_id: String,
    pub thread_id: String,
    pub subject: String,
    pub from: Vec<tern_core::Address>,
    pub to: Vec<tern_core::Address>,
    /// When it wakes up (snoozed) or is sent (scheduled), unix seconds.
    pub at: i64,
    /// "snoozed" or "scheduled".
    pub kind: &'static str,
}

fn addresses(v: &Value) -> Vec<tern_core::Address> {
    serde_json::from_value(v.clone()).unwrap_or_default()
}

impl JmapClient {
    /// Snoozed mail waking up and mail scheduled to be sent in `[from, until)`,
    /// soonest first. Undo-send holds (a few seconds) aren't "scheduled".
    pub async fn coming_back(&self, from: i64, until: i64) -> Result<Vec<ComingBack>, JmapError> {
        let boxes = crate::MailServer::mailboxes(self).await?.list;
        let find = |role: &str| {
            boxes
                .iter()
                .find(|m| m.role.as_deref() == Some(role))
                .filter(|m| m.total_emails > 0)
                .map(|m| m.id.clone())
        };
        let account = &self.mail_account_id;
        let mut out = Vec::new();
        const PROPS: [&str; 5] = ["threadId", "subject", "from", "to", "keywords"];

        if let Some(snoozed) = find("snoozed") {
            let r = self
                .raw_call(
                    &USING,
                    vec![
                        (
                            "Email/query",
                            json!({"accountId": account, "filter": {"inMailbox": snoozed}, "limit": 500}),
                        ),
                        (
                            "Email/get",
                            json!({"accountId": account, "properties": PROPS,
                                "#ids": {"resultOf": "c0", "name": "Email/query", "path": "/ids"}}),
                        ),
                    ],
                )
                .await?;
            for e in r[1]["list"].as_array().into_iter().flatten() {
                let at = e["keywords"]
                    .as_object()
                    .into_iter()
                    .flatten()
                    .filter_map(|(k, _)| snooze_until(k))
                    .max();
                let Some(at) = at.filter(|t| *t >= from && *t < until) else {
                    continue;
                };
                out.push(ComingBack {
                    email_id: e["id"].as_str().unwrap_or_default().to_owned(),
                    thread_id: e["threadId"].as_str().unwrap_or_default().to_owned(),
                    subject: e["subject"].as_str().unwrap_or_default().to_owned(),
                    from: addresses(&e["from"]),
                    to: addresses(&e["to"]),
                    at,
                    kind: "snoozed",
                });
            }
        }

        if find("scheduled").is_some() {
            let r = self
                .raw_call(
                    &USING,
                    vec![
                        (
                            "EmailSubmission/query",
                            json!({"accountId": account, "filter": {"undoStatus": "pending",
                                "after": rfc3339(from.max(0)), "before": rfc3339(until)}}),
                        ),
                        (
                            "EmailSubmission/get",
                            json!({"accountId": account, "properties": ["emailId", "sendAt"],
                                "#ids": {"resultOf": "c0", "name": "EmailSubmission/query", "path": "/ids"}}),
                        ),
                        (
                            "Email/get",
                            json!({"accountId": account, "properties": PROPS,
                                "#ids": {"resultOf": "c1", "name": "EmailSubmission/get", "path": "/list/*/emailId"}}),
                        ),
                    ],
                )
                .await?;
            let emails = r[2]["list"].as_array().cloned().unwrap_or_default();
            for s in r[1]["list"].as_array().into_iter().flatten() {
                let Some(at) = s["sendAt"].as_str().map(tern_core::parse_utc) else {
                    continue;
                };
                // A held "undo send" leaves within seconds: not something to plan around.
                if at < from + 60 || at >= until {
                    continue;
                }
                let Some(e) = emails.iter().find(|e| e["id"] == s["emailId"]) else {
                    continue;
                };
                out.push(ComingBack {
                    email_id: e["id"].as_str().unwrap_or_default().to_owned(),
                    thread_id: e["threadId"].as_str().unwrap_or_default().to_owned(),
                    subject: e["subject"].as_str().unwrap_or_default().to_owned(),
                    from: addresses(&e["from"]),
                    to: addresses(&e["to"]),
                    at,
                    kind: "scheduled",
                });
            }
        }
        out.sort_by_key(|c| c.at);
        Ok(out)
    }
}
