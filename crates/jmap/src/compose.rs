//! Writing mail: uploads, building the body structure, saving drafts and
//! sending with `EmailSubmission/set`. The server builds the MIME message.

use jmap_client::email::{EmailAddress, EmailBodyPart};
use jmap_client::email_submission::{Address as EnvelopeAddress, SetArguments};
use tern_core::{Address, Identity, MailboxTarget};

use crate::{JmapClient, JmapError};

/// Content of an outgoing part: bytes to upload, or an existing blob.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum PartContent {
    Bytes(Vec<u8>),
    Blob(String),
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct OutgoingPart {
    pub name: Option<String>,
    pub mime_type: String,
    /// Content-ID (without `<>`) for inline images.
    pub cid: Option<String>,
    pub content: PartContent,
}

/// A message ready for the server: sanitized HTML (with `cid:` images), its
/// plain-text alternative, inline images and attachments.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct OutgoingMessage {
    pub from: Address,
    pub to: Vec<Address>,
    pub cc: Vec<Address>,
    pub bcc: Vec<Address>,
    pub subject: String,
    pub html: String,
    pub text: String,
    pub inline: Vec<OutgoingPart>,
    pub attachments: Vec<OutgoingPart>,
    /// Message-IDs without `<>`.
    pub in_reply_to: Vec<String>,
    pub references: Vec<String>,
    /// Ask for a read receipt (Disposition-Notification-To: the sender).
    pub request_receipt: bool,
    /// Follow-up reminder (unix seconds): sending adds `$followup-<time>`.
    pub follow_up_at: Option<i64>,
}

/// When a submission leaves the server (SMTP FUTURERELEASE, RFC 4865).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum Hold {
    #[default]
    Now,
    /// Held this many seconds (undo send); the message goes to Sent right away.
    For(u32),
    /// Held until this UTC time (send later); the message waits in Scheduled.
    Until(i64),
}

/// A message handed to the server for sending.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Submitted {
    pub email_id: String,
    pub thread_id: String,
    pub submission_id: String,
}

fn addr(a: &Address) -> EmailAddress {
    (a.name.clone().unwrap_or_default(), a.email.clone()).into()
}

fn rejected(e: jmap_client::Error, what: &str) -> JmapError {
    match e {
        jmap_client::Error::Set(e) => JmapError::Rejected(format!(
            "{what}: {}",
            e.description()
                .map(str::to_owned)
                .unwrap_or_else(|| format!("{:?}", e.error()))
        )),
        other => JmapError::from_client(other),
    }
}

impl JmapClient {
    pub async fn identities(&self) -> Result<Vec<Identity>, JmapError> {
        if self.mail_only {
            return Ok(Vec::new()); // can't send from someone else's account
        }
        let mut req = self.inner.build();
        req.get_identity().account_id(&self.mail_account_id);
        let _permit = self.permit().await;
        let mut res = req
            .send_single::<jmap_client::core::response::IdentityGetResponse>()
            .await
            .map_err(JmapError::from_client)?;
        Ok(res
            .take_list()
            .iter()
            .map(|i| Identity {
                id: i.id().unwrap_or_default().to_owned(),
                name: i.name().unwrap_or_default().to_owned(),
                email: i.email().unwrap_or_default().to_owned(),
                text_signature: i.text_signature().unwrap_or_default().to_owned(),
                html_signature: i.html_signature().unwrap_or_default().to_owned(),
            })
            .collect())
    }

    /// Save an identity's signature on the server.
    pub async fn set_signature(&self, identity: &Identity) -> Result<(), JmapError> {
        let mut req = self.inner.build();
        let set = req.set_identity();
        set.account_id(&self.mail_account_id);
        set.update(&identity.id)
            .text_signature(identity.text_signature.clone())
            .html_signature(identity.html_signature.clone());
        let _permit = self.permit().await;
        let mut res = req
            .send_single::<jmap_client::core::response::IdentitySetResponse>()
            .await
            .map_err(JmapError::from_client)?;
        res.updated(&identity.id)
            .map(|_| ())
            .map_err(|e| rejected(e, "the signature couldn't be saved"))
    }

    /// Upload bytes as a blob of the mail account.
    pub async fn upload(&self, data: Vec<u8>, mime_type: &str) -> Result<String, JmapError> {
        let _permit = self.permit().await;
        let res = self
            .inner
            .upload(Some(&self.mail_account_id), data, Some(mime_type))
            .await
            .map_err(JmapError::from_client)?;
        Ok(res.blob_id().to_owned())
    }

    async fn blob_of(&self, part: &OutgoingPart) -> Result<String, JmapError> {
        match &part.content {
            PartContent::Blob(id) => Ok(id.clone()),
            PartContent::Bytes(data) => self.upload(data.clone(), &part.mime_type).await,
        }
    }

    /// multipart/mixed[ multipart/related[ alternative[text, html], images ], attachments ],
    /// with the outer layers only where needed.
    async fn body_structure(&self, msg: &OutgoingMessage) -> Result<EmailBodyPart, JmapError> {
        let alternative = EmailBodyPart::new()
            .content_type("multipart/alternative")
            .sub_part(
                EmailBodyPart::new()
                    .part_id("text")
                    .content_type("text/plain")
                    .into(),
            )
            .sub_part(
                EmailBodyPart::new()
                    .part_id("html")
                    .content_type("text/html")
                    .into(),
            );
        let mut body = alternative;
        if !msg.inline.is_empty() {
            let mut related = EmailBodyPart::new()
                .content_type("multipart/related")
                .sub_part(body.into());
            for part in &msg.inline {
                let mut p = EmailBodyPart::new()
                    .blob_id(self.blob_of(part).await?)
                    .content_type(part.mime_type.clone());
                if let Some(cid) = &part.cid {
                    p = p.content_id(format!("<{cid}>"));
                }
                related = related.sub_part(p.into());
            }
            body = related;
        }
        if !msg.attachments.is_empty() {
            let mut mixed = EmailBodyPart::new()
                .content_type("multipart/mixed")
                .sub_part(body.into());
            for part in &msg.attachments {
                let mut p = EmailBodyPart::new()
                    .blob_id(self.blob_of(part).await?)
                    .content_type(part.mime_type.clone());
                if let Some(name) = &part.name {
                    p = p.name(name.clone());
                }
                mixed = mixed.sub_part(p.into());
            }
            body = mixed;
        }
        Ok(body.into())
    }

    async fn role_mailbox(&self, role: &str, name: &str) -> Result<String, JmapError> {
        self.resolve_target(&MailboxTarget::Role {
            role: role.into(),
            name: name.into(),
        })
        .await
    }

    /// Fill an `Email/set` create for `msg` as a draft in `drafts`.
    fn fill(
        email: &mut jmap_client::email::Email<jmap_client::Set>,
        msg: &OutgoingMessage,
        body: EmailBodyPart,
        drafts: &str,
    ) {
        email
            .mailbox_ids([drafts])
            .keywords(["$draft", "$seen"])
            .from([addr(&msg.from)])
            .subject(msg.subject.clone())
            .body_structure(body)
            .body_value("text".into(), msg.text.as_str())
            .body_value("html".into(), msg.html.as_str());
        if !msg.to.is_empty() {
            email.to(msg.to.iter().map(addr));
        }
        if !msg.cc.is_empty() {
            email.cc(msg.cc.iter().map(addr));
        }
        if !msg.bcc.is_empty() {
            email.bcc(msg.bcc.iter().map(addr));
        }
        if !msg.in_reply_to.is_empty() {
            email.in_reply_to(msg.in_reply_to.iter().cloned());
        }
        if !msg.references.is_empty() {
            email.references(msg.references.iter().cloned());
        }
        if msg.request_receipt {
            email.header(
                jmap_client::email::Header::as_addresses("Disposition-Notification-To", false),
                jmap_client::email::HeaderValue::AsAddresses(vec![addr(&msg.from)]),
            );
        }
    }

    /// Store `msg` in Drafts, replacing the previous server copy. Returns the new email id.
    pub async fn save_draft(
        &self,
        msg: &OutgoingMessage,
        replace: Option<&str>,
    ) -> Result<String, JmapError> {
        let drafts = self.role_mailbox("drafts", "Drafts").await?;
        let body = self.body_structure(msg).await?;
        let mut req = self.inner.build();
        let set = req.set_email();
        set.account_id(&self.mail_account_id);
        Self::fill(set.create_with_id("draft"), msg, body, &drafts);
        if let Some(old) = replace {
            set.destroy([old]);
        }
        let _permit = self.permit().await;
        let mut res = req
            .send_single::<jmap_client::core::response::EmailSetResponse>()
            .await
            .map_err(JmapError::from_client)?;
        let created = res
            .created("draft")
            .map_err(|e| rejected(e, "the draft couldn't be saved"))?;
        created
            .id()
            .map(str::to_owned)
            .ok_or_else(|| JmapError::Server("created draft has no id".into()))
    }

    /// Create the message and submit it in one request. On success the server
    /// moves it from Drafts to Sent (Scheduled when held until later) and clears
    /// `$draft`; the previous draft copy is destroyed.
    pub async fn send(
        &self,
        msg: &OutgoingMessage,
        identity_id: &str,
        replace: Option<&str>,
        hold: Hold,
    ) -> Result<Submitted, JmapError> {
        let drafts = self.role_mailbox("drafts", "Drafts").await?;
        let sent = match hold {
            Hold::Until(_) => self.role_mailbox("scheduled", "Scheduled").await?,
            _ => self.role_mailbox("sent", "Sent").await?,
        };
        let body = self.body_structure(msg).await?;

        let mut req = self.inner.build();
        let set = req.set_email();
        set.account_id(&self.mail_account_id);
        let created = set.create_with_id("msg");
        Self::fill(created, msg, body, &drafts);
        // Extra headers for sent mail only (e.g. Autocrypt), never on drafts.
        for (name, value) in crate::pgp::send_headers(&msg.from.email) {
            created.header(
                jmap_client::email::Header::as_raw(name, false),
                jmap_client::email::HeaderValue::AsText(value),
            );
        }
        if let Some(old) = replace {
            set.destroy([old]);
        }

        let submit = req.set_email_submission();
        submit.account_id(&self.mail_account_id);
        let create = submit.create_with_id("send");
        create.identity_id(identity_id).email_id("#msg");
        if hold != Hold::Now {
            // A held submission needs an explicit envelope to carry the parameter.
            let (name, value) = match hold {
                Hold::For(secs) => ("HOLDFOR", secs.to_string()),
                Hold::Until(at) => ("HOLDUNTIL", crate::later::rfc3339(at)),
                Hold::Now => unreachable!(),
            };
            let from = EnvelopeAddress::new(msg.from.email.clone()).parameter(name, Some(value));
            let mut rcpt: Vec<String> = Vec::new();
            for a in msg.to.iter().chain(&msg.cc).chain(&msg.bcc) {
                let e = a.email.trim().to_lowercase();
                if !rcpt.contains(&e) {
                    rcpt.push(e);
                }
            }
            create.envelope(from, rcpt);
        }
        let args: &mut SetArguments = submit.arguments();
        // One update per created submission (a second call would replace it).
        let update = args
            .on_success_update_email("send")
            .mailbox_id(&drafts, false)
            .mailbox_id(&sent, true)
            .keyword("$draft", false);
        if let Some(at) = msg.follow_up_at {
            update.keyword(&tern_core::follow_up_keyword(at), true);
        }

        let _permit = self.permit().await;
        let mut responses = req
            .send()
            .await
            .map_err(JmapError::from_client)?
            .unwrap_method_responses();
        if responses.len() < 2 {
            return Err(JmapError::Server(format!(
                "expected at least 2 method responses, got {}",
                responses.len()
            )));
        }
        // [Email/set, EmailSubmission/set, (implicit Email/set for onSuccessUpdateEmail)]
        let mut rest = responses.split_off(1);
        let mut email_set = responses
            .pop()
            .unwrap()
            .unwrap_set_email()
            .map_err(JmapError::from_client)?;
        let created = email_set
            .created("msg")
            .map_err(|e| rejected(e, "the message couldn't be created"))?;
        let email_id = created
            .id()
            .map(str::to_owned)
            .ok_or_else(|| JmapError::Server("created message has no id".into()))?;
        let thread_id = created.thread_id().unwrap_or_default().to_owned();
        let mut submission = rest
            .remove(0)
            .unwrap_set_email_submission()
            .map_err(JmapError::from_client)?;
        let submission_id = submission
            .created("send")
            .map_err(|e| rejected(e, "the message couldn't be sent"))?
            .id()
            .unwrap_or_default()
            .to_owned();
        Ok(Submitted {
            email_id,
            thread_id,
            submission_id,
        })
    }
}
