//! Server side of OpenPGP mail: sending a message Tern built itself
//! (PGP/MIME can't be expressed as a JMAP body structure), extra headers on
//! ordinary sends (Autocrypt), and Stalwart's encryption at rest.
//!
//! Verified on Stalwart v1.2: an uploaded `message/rfc822` blob that is
//! `Email/import`ed and submitted with `EmailSubmission/set` reaches the
//! recipient with the body byte for byte as uploaded (headers are only
//! prepended: Return-Path, Delivered-To, DKIM-Signature, …), also when held
//! (`HOLDFOR`).

use std::collections::HashMap;
use std::sync::{Mutex, OnceLock};

use serde_json::{Value, json};

use crate::{Hold, JmapClient, JmapError, Submitted};

const CORE: &str = "urn:ietf:params:jmap:core";
const MAIL: &str = "urn:ietf:params:jmap:mail";
const SUBMISSION: &str = "urn:ietf:params:jmap:submission";
/// Stalwart's own objects (account settings, public keys).
const STALWART: &str = "urn:stalwart:jmap";

/// Headers added to ordinary (server-built) sends, per lower-cased sender
/// address (e.g. `Autocrypt`). Set by the app before it sends.
type Headers = HashMap<String, Vec<(String, String)>>;

fn send_headers_map() -> &'static Mutex<Headers> {
    static MAP: OnceLock<Mutex<Headers>> = OnceLock::new();
    MAP.get_or_init(Default::default)
}

/// Add these headers (name, already folded value) to messages sent from
/// `from`; an empty list removes them.
pub fn set_send_headers(from: &str, headers: Vec<(String, String)>) {
    let mut map = send_headers_map().lock().unwrap();
    if headers.is_empty() {
        map.remove(&from.to_lowercase());
    } else {
        map.insert(from.to_lowercase(), headers);
    }
}

pub(crate) fn send_headers(from: &str) -> Vec<(String, String)> {
    send_headers_map()
        .lock()
        .unwrap()
        .get(&from.to_lowercase())
        .cloned()
        .unwrap_or_default()
}

/// Stalwart's encryption at rest for the account: on (with this key) or off.
#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize)]
#[serde(rename_all = "camelCase")]
pub struct AtRest {
    pub enabled: bool,
    /// Fingerprint of the key mail is encrypted to (upper-case hex).
    pub fingerprint: Option<String>,
}

fn created_id(response: &Value, key: &str, what: &str) -> Result<String, JmapError> {
    if let Some(id) = response["created"][key]["id"].as_str() {
        return Ok(id.to_owned());
    }
    let err = &response["notCreated"][key];
    let reason = err["description"]
        .as_str()
        .or_else(|| err["type"].as_str())
        .unwrap_or("refused");
    Err(JmapError::Rejected(format!("{what}: {reason}")))
}

impl JmapClient {
    /// Send a complete RFC 5322 message: upload it, `Email/import` it into
    /// Drafts and submit it (explicit envelope to `rcpt`, since the message
    /// carries no Bcc header), moving it to Sent (Scheduled when held until
    /// later) on success. `replace` (an earlier draft copy) is destroyed.
    #[allow(clippy::too_many_arguments)]
    pub async fn send_raw(
        &self,
        raw: Vec<u8>,
        from: &str,
        rcpt: &[String],
        identity_id: &str,
        replace: Option<&str>,
        hold: Hold,
        follow_up_at: Option<i64>,
    ) -> Result<Submitted, JmapError> {
        if rcpt.is_empty() {
            return Err(JmapError::Rejected("add at least one recipient".into()));
        }
        let drafts = self
            .resolve_target(&tern_core::MailboxTarget::Role {
                role: "drafts".into(),
                name: "Drafts".into(),
            })
            .await?;
        let sent = match hold {
            Hold::Until(_) => ("scheduled", "Scheduled"),
            _ => ("sent", "Sent"),
        };
        let sent = self
            .resolve_target(&tern_core::MailboxTarget::Role {
                role: sent.0.into(),
                name: sent.1.into(),
            })
            .await?;
        let blob = self.upload(raw, "message/rfc822").await?;
        let account = self.mail_account_id.clone();
        let parameters = match hold {
            Hold::Now => Value::Null,
            Hold::For(secs) => json!({ "HOLDFOR": secs.to_string() }),
            Hold::Until(at) => json!({ "HOLDUNTIL": crate::later::rfc3339(at) }),
        };
        let mut update = serde_json::Map::new();
        update.insert(format!("mailboxIds/{drafts}"), Value::Null);
        update.insert(format!("mailboxIds/{sent}"), json!(true));
        update.insert("keywords/$draft".into(), Value::Null);
        if let Some(at) = follow_up_at {
            update.insert(
                format!("keywords/{}", tern_core::follow_up_keyword(at)),
                json!(true),
            );
        }
        let mut in_drafts = serde_json::Map::new();
        in_drafts.insert(drafts.clone(), json!(true));
        let mut calls = vec![
            (
                "Email/import",
                json!({
                    "accountId": account,
                    "emails": { "msg": {
                        "blobId": blob,
                        "mailboxIds": in_drafts,
                        "keywords": { "$draft": true, "$seen": true },
                    }},
                }),
            ),
            (
                "EmailSubmission/set",
                json!({
                    "accountId": account,
                    "create": { "send": {
                        "identityId": identity_id,
                        "emailId": "#msg",
                        "envelope": {
                            "mailFrom": { "email": from, "parameters": parameters },
                            "rcptTo": rcpt.iter().map(|r| json!({ "email": r })).collect::<Vec<_>>(),
                        },
                    }},
                    "onSuccessUpdateEmail": { "#send": update },
                }),
            ),
        ];
        if let Some(old) = replace {
            calls.push((
                "Email/set",
                json!({ "accountId": account, "destroy": [old] }),
            ));
        }
        let out = self.raw_call(&[CORE, MAIL, SUBMISSION], calls).await?;
        let email_id = created_id(&out[0], "msg", "the message couldn't be stored")?;
        let thread_id = out[0]["created"]["msg"]["threadId"]
            .as_str()
            .unwrap_or_default()
            .to_owned();
        let submission_id = created_id(&out[1], "send", "the message couldn't be sent")?;
        Ok(Submitted {
            email_id,
            thread_id,
            submission_id,
        })
    }

    /// Stalwart lists `urn:stalwart:jmap` among the account's capabilities
    /// (not the session's).
    fn has_stalwart_objects(&self) -> bool {
        !self.mail_only
            && self
                .inner
                .session()
                .account(&self.mail_account_id)
                .is_some_and(|a| a.capabilities().any(|c| c == STALWART))
    }

    /// Is Stalwart's encryption at rest on for this account, and with which key?
    /// None: the server doesn't offer it (not Stalwart, or a shared account).
    pub async fn at_rest(&self) -> Result<Option<AtRest>, JmapError> {
        if !self.has_stalwart_objects() {
            return Ok(None);
        }
        let account = self.mail_account_id.clone();
        let out = match self
            .raw_call(
                &[CORE, STALWART],
                vec![(
                    "x:AccountSettings/get",
                    json!({ "accountId": account, "ids": ["singleton"] }),
                )],
            )
            .await
        {
            Ok(out) => out,
            // Not allowed for this user (permissions), or not this kind of server.
            Err(JmapError::Rejected(_)) => return Ok(None),
            Err(e) => return Err(e),
        };
        let setting = &out[0]["list"][0]["encryptionAtRest"];
        if setting["@type"] != "Enabled" {
            return Ok(Some(AtRest {
                enabled: false,
                fingerprint: None,
            }));
        }
        let fingerprint = match setting["publicKey"].as_str() {
            Some(id) => {
                let keys = self
                    .raw_call(
                        &[CORE, STALWART],
                        vec![(
                            "x:PublicKey/get",
                            json!({ "accountId": account, "ids": [id] }),
                        )],
                    )
                    .await?;
                keys[0]["list"][0]["fingerprints"][0]
                    .as_str()
                    .map(str::to_uppercase)
            }
            None => None,
        };
        Ok(Some(AtRest {
            enabled: true,
            fingerprint,
        }))
    }

    /// Store `public_key` (armored OpenPGP) on the server and have it encrypt
    /// every incoming message to it. Replaces a key set earlier.
    pub async fn enable_at_rest(&self, public_key: &str) -> Result<(), JmapError> {
        if !self.has_stalwart_objects() {
            return Err(JmapError::Rejected(
                "your mail server doesn't offer encryption at rest".into(),
            ));
        }
        let old = self.at_rest_key_id().await?;
        let account = self.mail_account_id.clone();
        let mut calls = vec![
            (
                "x:PublicKey/set",
                json!({ "accountId": account, "create": { "k": {
                    "key": public_key,
                    "description": "Tern: encryption at rest",
                }}}),
            ),
            (
                "x:AccountSettings/set",
                json!({ "accountId": account, "update": { "singleton": {
                    "encryptionAtRest": { "@type": "Enabled", "publicKey": "#k" },
                }}}),
            ),
        ];
        if let Some(old) = &old {
            calls.push((
                "x:PublicKey/set",
                json!({ "accountId": account, "destroy": [old] }),
            ));
        }
        let out = self.raw_call(&[CORE, STALWART], calls).await?;
        created_id(&out[0], "k", "the server refused the key")?;
        if let Some(err) = out[1]["notUpdated"]["singleton"].as_object() {
            return Err(JmapError::Rejected(format!(
                "the server refused to switch encryption at rest on: {}",
                err.get("description")
                    .and_then(Value::as_str)
                    .unwrap_or("refused")
            )));
        }
        Ok(())
    }

    /// Switch encryption at rest off (mail already stored stays encrypted)
    /// and remove the key from the server.
    pub async fn disable_at_rest(&self) -> Result<(), JmapError> {
        if !self.has_stalwart_objects() {
            return Ok(());
        }
        let old = self.at_rest_key_id().await?;
        let account = self.mail_account_id.clone();
        let mut calls = vec![(
            "x:AccountSettings/set",
            json!({ "accountId": account, "update": { "singleton": {
                "encryptionAtRest": { "@type": "Disabled" },
            }}}),
        )];
        if let Some(old) = &old {
            calls.push((
                "x:PublicKey/set",
                json!({ "accountId": account, "destroy": [old] }),
            ));
        }
        let out = self.raw_call(&[CORE, STALWART], calls).await?;
        if let Some(err) = out[0]["notUpdated"]["singleton"].as_object() {
            return Err(JmapError::Rejected(format!(
                "the server refused to switch encryption at rest off: {}",
                err.get("description")
                    .and_then(Value::as_str)
                    .unwrap_or("refused")
            )));
        }
        Ok(())
    }

    async fn at_rest_key_id(&self) -> Result<Option<String>, JmapError> {
        let account = self.mail_account_id.clone();
        let out = self
            .raw_call(
                &[CORE, STALWART],
                vec![(
                    "x:AccountSettings/get",
                    json!({ "accountId": account, "ids": ["singleton"] }),
                )],
            )
            .await?;
        Ok(out[0]["list"][0]["encryptionAtRest"]["publicKey"]
            .as_str()
            .map(str::to_owned))
    }
}
