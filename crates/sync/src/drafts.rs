//! Drafts and sending, on top of the sync engine (same lock, so a draft is
//! never saved and sent at the same time).

use tern_core::{Address, Draft, DraftAttachment, Identity};
use tern_jmap::{
    Hold, JmapError, MailServer, OutgoingMessage, OutgoingPart, PartContent, Submitted,
};

use crate::{SyncEngine, SyncError, with_db};

impl<S: MailServer + 'static> SyncEngine<S> {
    /// Re-read the sending identities on every sync, so signatures changed in
    /// another app (e.g. a webmail) show up here. One small `Identity/get`.
    /// Runs after `sync_signatures`, so local edits are on the server first.
    /// Returns whether the cached identities changed.
    pub(crate) async fn sync_identities(&self) -> Result<bool, SyncError> {
        let account = self.account.clone();
        let before = with_db(&self.db, move |s| s.identities(&account)).await?;
        self.refresh_identities().await?;
        let account = self.account.clone();
        let after = with_db(&self.db, move |s| s.identities(&account)).await?;
        Ok(after != before)
    }

    /// Fetch and cache the sending identities.
    pub async fn refresh_identities(&self) -> Result<Vec<Identity>, SyncError> {
        let list = self.server.identities().await?;
        let (account, stored) = (self.account.clone(), list.clone());
        with_db(&self.db, move |s| s.replace_identities(&account, &stored)).await?;
        Ok(list)
    }

    /// Push locally edited signatures. Refusals are reported and not retried
    /// until the signature is edited again.
    pub(crate) async fn sync_signatures(&self) -> Result<Vec<String>, SyncError> {
        let account = self.account.clone();
        let pending = with_db(&self.db, move |s| s.dirty_identities(&account)).await?;
        let mut rejected = Vec::new();
        for identity in pending {
            match self.server.set_signature(&identity).await {
                Ok(()) => {}
                Err(JmapError::Rejected(reason)) => {
                    rejected.push(format!(
                        "Couldn't save the signature for {}: {reason}",
                        identity.email
                    ));
                }
                Err(e) => return Err(e.into()),
            }
            let account = self.account.clone();
            with_db(&self.db, move |s| {
                s.mark_identity_synced(&account, &identity)
            })
            .await?;
        }
        Ok(rejected)
    }

    /// Push every locally changed draft to the server's Drafts mailbox.
    /// Network errors abort (drafts stay dirty); a refused draft is reported
    /// and not retried until it is edited again.
    pub(crate) async fn sync_drafts(&self) -> Result<Vec<String>, SyncError> {
        let account = self.account.clone();
        let drafts = with_db(&self.db, move |s| s.dirty_drafts(&account)).await?;
        let mut rejected = Vec::new();
        for draft in drafts {
            if draft.pgp_encrypt {
                // An encrypted message's draft is never stored on the server in
                // plain text: it stays on this device (and an earlier server copy goes).
                self.drop_server_copy(&draft).await?;
                continue;
            }
            let version = draft.updated_at;
            let result = match self.prepare(&draft).await {
                Ok(msg) => {
                    self.server
                        .save_draft(&msg, draft.server_email_id.as_deref())
                        .await
                }
                Err(SyncError::Jmap(e)) => Err(e),
                // A draft that can't be built (e.g. an attachment whose bytes
                // are gone) is reported once; it must not stop the account's
                // sync, which would keep it offline until the draft goes.
                Err(SyncError::Internal(reason)) => Err(JmapError::Rejected(reason)),
                Err(e) => return Err(e),
            };
            let (account, id) = (self.account.clone(), draft.id.clone());
            match result {
                Ok(email_id) => {
                    with_db(&self.db, move |s| {
                        s.mark_draft_synced(&account, &id, version, &email_id)
                    })
                    .await?;
                }
                Err(JmapError::Rejected(reason)) => {
                    rejected.push(format!(
                        "Couldn't save the draft “{}” on the server: {reason}",
                        draft.subject
                    ));
                    let old = draft.server_email_id.clone().unwrap_or_default();
                    // Keep the local draft; stop retrying until it changes.
                    with_db(&self.db, move |s| {
                        s.mark_draft_synced(&account, &id, version, &old)
                    })
                    .await?;
                }
                Err(e) => return Err(e.into()),
            }
        }
        Ok(rejected)
    }

    /// Send a draft now (needs a connection). On success the local draft is gone.
    pub async fn send_draft(&self, draft_id: &str, hold: Hold) -> Result<Submitted, SyncError> {
        let _guard = self.lock.lock().await;
        let (account, id) = (self.account.clone(), draft_id.to_owned());
        let draft = with_db(&self.db, move |s| s.draft(&account, &id))
            .await?
            .ok_or_else(|| SyncError::Internal("the draft no longer exists".into()))?;
        if draft.to.is_empty() && draft.cc.is_empty() && draft.bcc.is_empty() {
            return Err(SyncError::Jmap(JmapError::Rejected(
                "add at least one recipient".into(),
            )));
        }
        let identity = self.identity_for(&draft).await?;
        let msg = self.prepare(&draft).await?;
        let sent = self
            .server
            .send(&msg, &identity.id, draft.server_email_id.as_deref(), hold)
            .await?;
        let (account, id) = (self.account.clone(), draft.id.clone());
        with_db(&self.db, move |s| s.delete_draft(&account, &id)).await?;
        Ok(sent)
    }

    /// Mail merge: send the draft to each of `people` (its To recipients)
    /// on their own, placeholders filled in. Attachments are uploaded once.
    /// All sent: the draft (and its server copy) goes. Stopped by an error:
    /// what was sent stays sent, the draft keeps the people not reached yet,
    /// and the error says how far it got.
    pub async fn send_merge(
        &self,
        draft_id: &str,
        hold: Hold,
        people: &[(tern_core::Address, tern_core::MergePerson)],
    ) -> Result<(Vec<Submitted>, Option<String>), SyncError> {
        let _guard = self.lock.lock().await;
        let (account, id) = (self.account.clone(), draft_id.to_owned());
        let draft = with_db(&self.db, move |s| s.draft(&account, &id))
            .await?
            .ok_or_else(|| SyncError::Internal("the draft no longer exists".into()))?;
        if people.is_empty() {
            return Err(SyncError::Jmap(JmapError::Rejected(
                "add at least one recipient".into(),
            )));
        }
        let identity = self.identity_for(&draft).await?;
        let base = self.prepare(&draft).await?;
        let mut sent = Vec::new();
        for (i, (to, person)) in people.iter().enumerate() {
            let mut msg = base.clone();
            msg.to = vec![to.clone()];
            msg.cc.clear();
            msg.subject = tern_core::fill_merge(&base.subject, person, false);
            msg.html = tern_core::fill_merge(&base.html, person, true);
            msg.text = tern_core::fill_merge(&base.text, person, false);
            match self.server.send(&msg, &identity.id, None, hold).await {
                Ok(s) => sent.push(s),
                Err(e) => {
                    // Keep the draft for the people not reached yet.
                    let left: Vec<tern_core::Address> =
                        people[i..].iter().map(|(a, _)| a.clone()).collect();
                    let (account, mut d) = (self.account.clone(), draft.clone());
                    d.to = left;
                    with_db(&self.db, move |s| s.update_draft_metadata(&account, &d)).await?;
                    let reason = match e {
                        JmapError::Rejected(r) => r,
                        other => other.to_string(),
                    };
                    return Ok((sent, Some(format!("stopped at {}: {reason}", to.email))));
                }
            }
        }
        if let Some(old) = draft.server_email_id.clone().filter(|s| !s.is_empty()) {
            let _ = self
                .server
                .apply_op(&tern_core::EmailOp::Destroy {
                    email_ids: vec![old],
                })
                .await;
        }
        let (account, id) = (self.account.clone(), draft.id.clone());
        with_db(&self.db, move |s| s.delete_draft(&account, &id)).await?;
        Ok((sent, None))
    }

    /// Destroy a draft's server copy (it is being encrypted now) and forget it.
    async fn drop_server_copy(&self, draft: &Draft) -> Result<(), SyncError> {
        let Some(old) = draft.server_email_id.clone().filter(|id| !id.is_empty()) else {
            return Ok(());
        };
        match self
            .server
            .apply_op(&tern_core::EmailOp::Destroy {
                email_ids: vec![old.clone()],
            })
            .await
        {
            Ok(_) | Err(JmapError::Rejected(_)) => {}
            Err(e) => return Err(e.into()),
        }
        let (account, id) = (self.account.clone(), draft.id.clone());
        with_db(&self.db, move |s| {
            if let Some(mut d) = s.draft(&account, &id)?
                && d.server_email_id.as_deref() == Some(old.as_str())
            {
                d.server_email_id = None;
                s.update_draft_metadata(&account, &d)?;
            }
            Ok(())
        })
        .await
    }

    /// Send a draft as a message built by `build` (PGP/MIME: the server
    /// can't build those). `build` gets the draft, its sending identity and
    /// the message with every part as bytes (local attachment bytes, or
    /// downloaded for forwarded ones; nothing is uploaded in plain text) and
    /// returns the complete RFC 5322 message, or why it can't.
    pub async fn send_draft_built<F>(
        &self,
        draft_id: &str,
        hold: Hold,
        build: F,
    ) -> Result<Submitted, SyncError>
    where
        F: FnOnce(&Draft, &Identity, &OutgoingMessage) -> Result<Vec<u8>, String> + Send,
    {
        let _guard = self.lock.lock().await;
        let (account, id) = (self.account.clone(), draft_id.to_owned());
        let draft = with_db(&self.db, move |s| s.draft(&account, &id))
            .await?
            .ok_or_else(|| SyncError::Internal("the draft no longer exists".into()))?;
        let mut rcpt: Vec<String> = Vec::new();
        for a in draft.to.iter().chain(&draft.cc).chain(&draft.bcc) {
            let e = a.email.trim().to_lowercase();
            if !rcpt.contains(&e) {
                rcpt.push(e);
            }
        }
        if rcpt.is_empty() {
            return Err(SyncError::Jmap(JmapError::Rejected(
                "add at least one recipient".into(),
            )));
        }
        let identity = self.identity_for(&draft).await?;
        let msg = self.prepare_plain(&draft, &identity).await?;
        let raw =
            build(&draft, &identity, &msg).map_err(|e| SyncError::Jmap(JmapError::Rejected(e)))?;
        let sent = self
            .server
            .send_raw(
                raw,
                &identity.email,
                &rcpt,
                &identity.id,
                draft.server_email_id.as_deref().filter(|id| !id.is_empty()),
                hold,
                draft.follow_up_at,
            )
            .await?;
        let (account, id) = (self.account.clone(), draft.id.clone());
        with_db(&self.db, move |s| s.delete_draft(&account, &id)).await?;
        Ok(sent)
    }

    /// The outgoing message with every part's bytes, for [`Self::send_draft_built`].
    async fn prepare_plain(
        &self,
        draft: &Draft,
        identity: &Identity,
    ) -> Result<OutgoingMessage, SyncError> {
        let mut attachments = Vec::with_capacity(draft.attachments.len());
        for a in &draft.attachments {
            let (account, draft_id, att_id) =
                (self.account.clone(), draft.id.clone(), a.id.clone());
            let local = with_db(&self.db, move |s| {
                s.draft_attachment_data(&account, &draft_id, &att_id)
            })
            .await?;
            let data = match (local, &a.blob_id) {
                (Some(bytes), _) => bytes,
                (None, Some(blob)) => self.server.download(blob).await?,
                (None, None) => {
                    return Err(SyncError::Internal(format!(
                        "attachment missing: {}",
                        a.name
                    )));
                }
            };
            attachments.push(OutgoingPart {
                name: Some(a.name.clone()),
                mime_type: a.mime_type.clone(),
                cid: None,
                content: PartContent::Bytes(data),
            });
        }
        let own = tern_render::remote_image_urls(&identity.html_signature);
        let clean = tern_render::sanitize_compose_keeping(&draft.html, &own);
        let text = tern_render::html_to_text(&clean);
        let (html, inline) = tern_render::extract_inline_images(&clean, &cid_domain(&draft.id));
        Ok(OutgoingMessage {
            request_receipt: draft.request_receipt,
            follow_up_at: draft.follow_up_at,
            from: Address {
                name: (!identity.name.is_empty()).then(|| identity.name.clone()),
                email: identity.email.clone(),
            },
            to: draft.to.clone(),
            cc: draft.cc.clone(),
            // The identity's own BCC (e.g. an archive address) goes along too.
            bcc: with_identity_bcc(&draft.bcc, &identity.bcc),
            reply_to: identity.reply_to.clone(),
            subject: draft.subject.clone(),
            html: wrap_html(&html),
            text,
            inline: inline
                .into_iter()
                .map(|p| OutgoingPart {
                    name: None,
                    mime_type: p.mime_type,
                    cid: Some(p.cid),
                    content: PartContent::Bytes(p.data),
                })
                .collect(),
            attachments,
            in_reply_to: draft.in_reply_to.clone(),
            references: draft.references.clone(),
        })
    }

    async fn identity_for(&self, draft: &Draft) -> Result<Identity, SyncError> {
        let account = self.account.clone();
        let mut identities = with_db(&self.db, move |s| s.identities(&account)).await?;
        if identities.is_empty() {
            identities = self.refresh_identities().await?;
        }
        identities
            .iter()
            .find(|i| Some(&i.id) == draft.identity_id.as_ref())
            .or_else(|| identities.first())
            .cloned()
            .ok_or_else(|| {
                SyncError::Jmap(JmapError::Rejected(
                    "the server has no sending identity for this account".into(),
                ))
            })
    }

    /// Upload local attachment bytes once (remembering the blob ids in the
    /// draft) and build the outgoing message.
    async fn prepare(&self, draft: &Draft) -> Result<OutgoingMessage, SyncError> {
        let identity = self.identity_for(draft).await?;
        let mut attachments = Vec::with_capacity(draft.attachments.len());
        let mut uploaded: Vec<DraftAttachment> = Vec::new();
        for a in &draft.attachments {
            let blob_id = match &a.blob_id {
                Some(id) => id.clone(),
                None => {
                    let (account, draft_id, att_id) =
                        (self.account.clone(), draft.id.clone(), a.id.clone());
                    let data = with_db(&self.db, move |s| {
                        s.draft_attachment_data(&account, &draft_id, &att_id)
                    })
                    .await?
                    .ok_or_else(|| {
                        SyncError::Internal(format!("attachment missing: {}", a.name))
                    })?;
                    let id = self.server.upload(data, &a.mime_type).await?;
                    let mut done = a.clone();
                    done.blob_id = Some(id.clone());
                    uploaded.push(done);
                    id
                }
            };
            attachments.push(OutgoingPart {
                name: Some(a.name.clone()),
                mime_type: a.mime_type.clone(),
                cid: None,
                content: PartContent::Blob(blob_id),
            });
        }
        if !uploaded.is_empty() {
            self.remember_uploads(&draft.id, uploaded).await?;
        }

        // The sender's own signature images (https links) go out as they are.
        let own = tern_render::remote_image_urls(&identity.html_signature);
        let clean = tern_render::sanitize_compose_keeping(&draft.html, &own);
        let text = tern_render::html_to_text(&clean);
        let (html, inline) = tern_render::extract_inline_images(&clean, &cid_domain(&draft.id));
        Ok(OutgoingMessage {
            request_receipt: draft.request_receipt,
            follow_up_at: draft.follow_up_at,
            from: Address {
                name: (!identity.name.is_empty()).then(|| identity.name.clone()),
                email: identity.email.clone(),
            },
            to: draft.to.clone(),
            cc: draft.cc.clone(),
            // The identity's own BCC (e.g. an archive address) goes along too.
            bcc: with_identity_bcc(&draft.bcc, &identity.bcc),
            reply_to: identity.reply_to.clone(),
            subject: draft.subject.clone(),
            html: wrap_html(&html),
            text,
            inline: inline
                .into_iter()
                .map(|p| OutgoingPart {
                    name: None,
                    mime_type: p.mime_type,
                    cid: Some(p.cid),
                    content: PartContent::Bytes(p.data),
                })
                .collect(),
            attachments,
            in_reply_to: draft.in_reply_to.clone(),
            references: draft.references.clone(),
        })
    }

    /// Store blob ids of freshly uploaded attachments (and drop their local bytes).
    /// Doesn't touch `updated_at`/dirtiness: it's the same draft content.
    async fn remember_uploads(
        &self,
        draft_id: &str,
        uploaded: Vec<DraftAttachment>,
    ) -> Result<(), SyncError> {
        let (account, id) = (self.account.clone(), draft_id.to_owned());
        with_db(&self.db, move |s| {
            let Some(mut draft) = s.draft(&account, &id)? else {
                return Ok(());
            };
            for done in &uploaded {
                if let Some(a) = draft.attachments.iter_mut().find(|a| a.id == done.id) {
                    a.blob_id = done.blob_id.clone();
                    s.delete_draft_attachment(&account, &id, &a.id)?;
                }
            }
            s.update_draft_metadata(&account, &draft)
        })
        .await
    }
}

/// Content-ID domain: the draft id, reduced to characters valid there.
fn cid_domain(draft_id: &str) -> String {
    draft_id
        .chars()
        .filter(|c| c.is_ascii_alphanumeric() || *c == '-')
        .collect()
}

/// A minimal standalone HTML document around the composed body.
fn wrap_html(body: &str) -> String {
    format!("<!DOCTYPE html><html><head><meta charset=\"utf-8\"></head><body>{body}</body></html>")
}

impl<S: MailServer + 'static> SyncEngine<S> {
    /// Search on the server; the results (and their threads) are cached, so
    /// they're findable offline afterwards. Returns (rows, total).
    pub async fn search_server(
        &self,
        query: &tern_core::SearchQuery,
        mailbox: Option<&str>,
        position: u32,
        limit: u32,
    ) -> Result<(Vec<tern_core::EmailSummary>, Option<u32>), SyncError> {
        let page = self.server.search(query, mailbox, position, limit).await?;
        let (account, rows, total) = (self.account.clone(), page.emails.clone(), page.total);
        with_db(&self.db, move |s| {
            s.apply_email_changes(&account, &page.thread_emails, &[], None)?;
            s.apply_email_changes(&account, &page.emails, &[], None)?;
            s.apply_thread_changes(&account, &page.threads, &[], None)
        })
        .await?;
        Ok((rows, total))
    }
}

/// The draft's BCC plus the identity's (each address once).
fn with_identity_bcc(
    bcc: &[tern_core::Address],
    identity: &[tern_core::Address],
) -> Vec<tern_core::Address> {
    let mut out = bcc.to_vec();
    for a in identity {
        if !out.iter().any(|b| b.email.eq_ignore_ascii_case(&a.email)) {
            out.push(a.clone());
        }
    }
    out
}
