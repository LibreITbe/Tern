//! Read receipts (JMAP MDN, RFC 9007).
//!
//! Stalwart (verified): `MDN/send` builds and sends the report; `MDN/parse`
//! needs the blob of the whole report message (not of its
//! message/disposition-notification part).

use serde::Serialize;
use serde_json::json;

use crate::{JmapClient, JmapError};

const USING: [&str; 3] = [
    "urn:ietf:params:jmap:core",
    "urn:ietf:params:jmap:mail",
    "urn:ietf:params:jmap:mdn",
];

/// A read receipt someone sent back.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Receipt {
    /// Who read it (the receipt's Final-Recipient address).
    pub reader: String,
    /// "displayed", "deleted", …
    pub kind: String,
    /// Message-ID (without `<>`) of the message it is about.
    pub original_message_id: Option<String>,
    pub subject: Option<String>,
}

impl JmapClient {
    pub fn supports_mdn(&self) -> bool {
        !self.mail_only
            && self
                .inner
                .session()
                .has_capability("urn:ietf:params:jmap:mdn")
    }

    /// Send a "displayed" receipt for `email_id` and mark it `$mdnsent`.
    pub async fn send_receipt(
        &self,
        email_id: &str,
        identity_id: &str,
        subject: &str,
    ) -> Result<(), JmapError> {
        let account = &self.mail_account_id;
        let r = self
            .raw_call(
                &USING,
                vec![(
                    "MDN/send",
                    json!({
                        "accountId": account,
                        "identityId": identity_id,
                        "send": {"r": {
                            "forEmailId": email_id,
                            "subject": format!("Read: {subject}"),
                            "textBody": "Your message was displayed. This doesn't guarantee that it was read or understood.",
                            "includeOriginalMessage": false,
                            "disposition": {
                                "actionMode": "manual-action",
                                "sendingMode": "mdn-sent-manually",
                                "type": "displayed",
                            },
                        }},
                        "onSuccessUpdateEmail": {"#r": {"keywords/$mdnsent": true}},
                    }),
                )],
            )
            .await?;
        if let Some((_, e)) = r[0]["notSent"].as_object().and_then(|m| m.iter().next()) {
            return Err(JmapError::Rejected(
                e["description"]
                    .as_str()
                    .or(e["type"].as_str())
                    .unwrap_or("refused")
                    .to_owned(),
            ));
        }
        Ok(())
    }

    /// Don't send a receipt, and don't ask again (`$mdnsent`, as RFC 3503 says).
    pub async fn decline_receipt(&self, email_id: &str) -> Result<(), JmapError> {
        let account = &self.mail_account_id;
        self.raw_call(
            &USING,
            vec![(
                "Email/set",
                json!({"accountId": account, "update": {email_id: {"keywords/$mdnsent": true}}}),
            )],
        )
        .await?;
        Ok(())
    }

    /// Read a receipt from the report message's blob.
    pub async fn parse_receipt(&self, blob_id: &str) -> Result<Option<Receipt>, JmapError> {
        let account = &self.mail_account_id;
        let r = self
            .raw_call(
                &USING,
                vec![(
                    "MDN/parse",
                    json!({"accountId": account, "blobIds": [blob_id]}),
                )],
            )
            .await?;
        let p = &r[0]["parsed"][blob_id];
        if p.is_null() {
            return Ok(None);
        }
        // "rfc822; alice@example.com"
        let reader = p["finalRecipient"]
            .as_str()
            .map(|s| s.rsplit(';').next().unwrap_or(s).trim().to_owned())
            .unwrap_or_default();
        Ok(Some(Receipt {
            reader,
            kind: p["disposition"]["type"]
                .as_str()
                .unwrap_or("displayed")
                .to_owned(),
            original_message_id: p["originalMessageId"].as_str().map(|s| {
                s.trim()
                    .trim_start_matches('<')
                    .trim_end_matches('>')
                    .to_owned()
            }),
            subject: p["subject"].as_str().map(str::to_owned),
        }))
    }
}
