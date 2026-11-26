//! Follow-up reminders: a sent message carrying `$followup-<time>` comes back
//! to the Inbox (unread, marked `$followup`) when its time has come and nobody
//! else has written in the conversation since. Any online Tern does it.

use tern_jmap::{JmapError, MailServer};

use crate::{SyncEngine, SyncError, with_db};

impl<S: MailServer + 'static> SyncEngine<S> {
    /// Handle due reminders. Costs one indexed cache query when none are due;
    /// the server is asked about the thread only when the cache lacks some of it.
    pub(crate) async fn settle_follow_ups(&self, now: i64) -> Result<bool, SyncError> {
        let account = self.account.clone();
        let due = with_db(&self.db, move |s| s.due_follow_ups(&account, now)).await?;
        if due.is_empty() {
            return Ok(false);
        }
        let account = self.account.clone();
        let identities = with_db(&self.db, move |s| s.identities(&account)).await?;
        let mut changed = false;
        for sent in due {
            let mut own: Vec<String> = identities.iter().map(|i| i.email.to_lowercase()).collect();
            own.extend(sent.from.iter().map(|a| a.email.to_lowercase()));
            let (account, thread_id) = (self.account.clone(), sent.thread_id.clone());
            let cached = with_db(&self.db, move |s| {
                let members =
                    s.emails_for_threads(&account, std::slice::from_ref(&thread_id), None)?;
                let complete = s.thread(&account, &thread_id)?.is_some_and(|t| {
                    t.email_ids
                        .iter()
                        .all(|id| members.iter().any(|m| &m.id == id))
                });
                Ok(complete.then(|| {
                    members
                        .into_iter()
                        .map(|m| {
                            let from = m.from.iter().map(|a| a.email.to_lowercase()).collect();
                            (from, m.received_at)
                        })
                        .collect::<Vec<(Vec<String>, i64)>>()
                }))
            })
            .await?;
            let senders = match cached {
                Some(list) => list,
                None => self.server.thread_senders(&sent.thread_id).await?,
            };
            let replied = senders.iter().any(|(from, at)| {
                *at > sent.received_at && !from.is_empty() && from.iter().all(|f| !own.contains(f))
            });
            match self.server.finish_follow_up(&sent.id, now, !replied).await {
                Ok(_) | Err(JmapError::Rejected(_)) => {}
                Err(e) => return Err(e.into()),
            }
            let (account, id) = (self.account.clone(), sent.id.clone());
            with_db(&self.db, move |s| {
                s.finish_follow_up(&account, &id, !replied)
            })
            .await?;
            changed |= !replied;
        }
        Ok(changed)
    }
}
