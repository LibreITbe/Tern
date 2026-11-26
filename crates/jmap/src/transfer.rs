//! Import and export of whole messages: uploading RFC 5322 messages as blobs
//! and `Email/import`ing them, listing a folder's messages with their blob
//! ids, and downloading those blobs (the original messages).
//!
//! Uploads and downloads use their own HTTP requests (same auth headers and
//! request limiter as everything else) with a timeout that grows with the
//! size, and report Stalwart's upload quota (HTTP 429: "1000 files or 50 MB"
//! of not-yet-expired uploads per account, verified on v1.2) as
//! [`Upload::Throttled`] so the importer can wait instead of failing.

use std::time::Duration;

use serde_json::{Value, json};
use tern_core::format_utc;

use crate::error::chain;
use crate::{JmapClient, JmapError};

const USING: [&str; 2] = ["urn:ietf:params:jmap:core", "urn:ietf:params:jmap:mail"];
/// Ids per `Email/query` page when listing a folder for export.
const ID_PAGE: u64 = 1000;

/// What happened to one upload.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Upload {
    Blob(String),
    /// The server's upload limit (quota or rate) was hit: try again later.
    Throttled(String),
}

/// One message to `Email/import`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ImportItem {
    pub blob_id: String,
    pub keywords: Vec<String>,
    /// Unix seconds; None = now (the server's choice).
    pub received_at: Option<i64>,
}

/// Outcome per item of [`JmapClient::import_emails`].
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Imported {
    Created(String),
    /// The server already has this message (`alreadyExists`).
    Exists,
    Failed(String),
}

/// A message to export.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ExportEmail {
    pub id: String,
    pub blob_id: String,
    pub received_at: i64,
    pub keywords: Vec<String>,
    /// First From address (for the mbox `From ` line).
    pub sender: Option<String>,
    pub subject: String,
    pub size: u64,
}

/// Generous timeouts for big blobs: 60 s plus 1 s per 100 kB.
fn blob_timeout(size: u64) -> Duration {
    Duration::from_secs(60 + size / 100_000)
}

fn fill(template: &str, pairs: &[(&str, &str)]) -> String {
    let mut out = template.to_owned();
    for (name, value) in pairs {
        out = out.replace(&format!("{{{name}}}"), &encode(value));
    }
    out
}

/// Percent-encode a URL path segment / query value.
fn encode(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for b in s.bytes() {
        if b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.' | b'~') {
            out.push(b as char);
        } else {
            out.push_str(&format!("%{b:02X}"));
        }
    }
    out
}

fn parse_utc_opt(v: &Value) -> i64 {
    tern_core::parse_utc(v.as_str().unwrap_or_default())
}

impl JmapClient {
    /// The session's `maxObjectsInSet` (Stalwart: 500).
    pub fn max_objects_in_set(&self) -> usize {
        self.inner
            .session()
            .core_capabilities()
            .map(|c| c.max_objects_in_set())
            .unwrap_or(50)
    }

    fn blob_http(&self, size: u64) -> Result<reqwest::Client, JmapError> {
        reqwest::Client::builder()
            .redirect(reqwest::redirect::Policy::none())
            .timeout(blob_timeout(size))
            .default_headers(self.inner.headers().clone())
            .build()
            .map_err(|e| JmapError::Network(chain(&e)))
    }

    /// Upload one message (`message/rfc822`) as a blob of the mail account.
    pub async fn upload_message(&self, data: Vec<u8>) -> Result<Upload, JmapError> {
        let url = fill(
            self.inner.session().upload_url(),
            &[("accountId", &self.mail_account_id)],
        );
        let http = self.blob_http(data.len() as u64)?;
        let _permit = self.permit().await;
        let response = http
            .post(url)
            .header("content-type", "message/rfc822")
            .body(data)
            .send()
            .await
            .map_err(|e| JmapError::Network(chain(&e)))?;
        let status = response.status().as_u16();
        let bytes = response
            .bytes()
            .await
            .map_err(|e| JmapError::Network(chain(&e)))?;
        let body: Value = serde_json::from_slice(&bytes).unwrap_or(Value::Null);
        match status {
            200 | 201 => body["blobId"]
                .as_str()
                .map(|b| Upload::Blob(b.to_owned()))
                .ok_or_else(|| JmapError::Server("upload without a blob id".into())),
            429 => Ok(Upload::Throttled(
                body["detail"]
                    .as_str()
                    .unwrap_or("too many uploads")
                    .to_owned(),
            )),
            413 => Err(JmapError::Rejected("the message is too large".into())),
            code => Err(JmapError::from_status(
                code,
                body["detail"]
                    .as_str()
                    .unwrap_or(&String::from_utf8_lossy(&bytes)),
            )),
        }
    }

    /// `Email/import` uploaded messages into a folder; one outcome per item.
    pub async fn import_emails(
        &self,
        mailbox_id: &str,
        items: &[ImportItem],
    ) -> Result<Vec<Imported>, JmapError> {
        if items.is_empty() {
            return Ok(Vec::new());
        }
        let emails: serde_json::Map<String, Value> = items
            .iter()
            .enumerate()
            .map(|(i, item)| {
                let keywords: serde_json::Map<String, Value> = item
                    .keywords
                    .iter()
                    .map(|k| (k.clone(), json!(true)))
                    .collect();
                let mut e = json!({
                    "blobId": item.blob_id,
                    "mailboxIds": { mailbox_id: true },
                    "keywords": keywords,
                });
                if let Some(t) = item.received_at {
                    e["receivedAt"] = json!(format_utc(t));
                }
                (format!("m{i}"), e)
            })
            .collect();
        let r = self
            .raw_call(
                &USING,
                vec![(
                    "Email/import",
                    json!({ "accountId": self.mail_account_id, "emails": emails }),
                )],
            )
            .await?;
        Ok(import_outcomes(&r[0], items.len()))
    }

    /// Every email id in a folder, oldest first.
    pub async fn mailbox_email_ids(&self, mailbox_id: &str) -> Result<Vec<String>, JmapError> {
        let mut ids: Vec<String> = Vec::new();
        let mut seen = std::collections::HashSet::new();
        loop {
            let r = self
                .raw_call(
                    &USING,
                    vec![(
                        "Email/query",
                        json!({
                            "accountId": self.mail_account_id,
                            "filter": { "inMailbox": mailbox_id },
                            "sort": [{ "property": "receivedAt", "isAscending": true }],
                            "position": ids.len(),
                            "limit": ID_PAGE,
                        }),
                    )],
                )
                .await?;
            let page: Vec<String> = r[0]["ids"]
                .as_array()
                .into_iter()
                .flatten()
                .filter_map(|v| v.as_str().map(str::to_owned))
                .collect();
            let n = page.len();
            for id in page {
                if seen.insert(id.clone()) {
                    ids.push(id);
                }
            }
            if n == 0 || ids.len() > 10_000_000 {
                break;
            }
        }
        Ok(ids)
    }

    /// What export needs of these emails (at most `maxObjectsInGet` ids).
    pub async fn export_info(&self, ids: &[String]) -> Result<Vec<ExportEmail>, JmapError> {
        let r = self
            .raw_call(
                &USING,
                vec![(
                    "Email/get",
                    json!({
                        "accountId": self.mail_account_id,
                        "ids": ids,
                        "properties": ["id", "blobId", "receivedAt", "keywords", "from", "subject", "size"],
                    }),
                )],
            )
            .await?;
        let list = r[0]["list"].as_array().cloned().unwrap_or_default();
        // In the order asked for.
        Ok(ids
            .iter()
            .filter_map(|id| list.iter().find(|e| e["id"].as_str() == Some(id)))
            .filter_map(|e| {
                Some(ExportEmail {
                    id: e["id"].as_str()?.to_owned(),
                    blob_id: e["blobId"].as_str()?.to_owned(),
                    received_at: parse_utc_opt(&e["receivedAt"]),
                    keywords: e["keywords"]
                        .as_object()
                        .into_iter()
                        .flatten()
                        .filter(|(_, v)| v.as_bool() == Some(true))
                        .map(|(k, _)| k.clone())
                        .collect(),
                    sender: e["from"][0]["email"].as_str().map(str::to_owned),
                    subject: e["subject"].as_str().unwrap_or_default().to_owned(),
                    size: e["size"].as_u64().unwrap_or_default(),
                })
            })
            .collect())
    }

    /// Download a whole message (or any blob of the mail account), with a
    /// timeout fit for its size.
    pub async fn download_message(&self, blob_id: &str, size: u64) -> Result<Vec<u8>, JmapError> {
        let url = fill(
            self.inner.session().download_url(),
            &[
                ("accountId", &self.mail_account_id),
                ("blobId", blob_id),
                ("name", "message.eml"),
                ("type", "message/rfc822"),
            ],
        );
        let http = self.blob_http(size)?;
        let _permit = self.permit().await;
        let response = http
            .get(url)
            .send()
            .await
            .map_err(|e| JmapError::Network(chain(&e)))?;
        let status = response.status().as_u16();
        let bytes = response
            .bytes()
            .await
            .map_err(|e| JmapError::Network(chain(&e)))?;
        if !(200..300).contains(&status) {
            return Err(JmapError::from_status(
                status,
                &String::from_utf8_lossy(&bytes),
            ));
        }
        Ok(bytes.to_vec())
    }
}

/// Outcomes of an `Email/import` response, in item order (keys `m<i>`).
fn import_outcomes(r: &Value, n: usize) -> Vec<Imported> {
    (0..n)
        .map(|i| {
            let key = format!("m{i}");
            if let Some(id) = r["created"][&key]["id"].as_str() {
                return Imported::Created(id.to_owned());
            }
            let e = &r["notCreated"][&key];
            match e["type"].as_str() {
                Some("alreadyExists") => Imported::Exists,
                Some(kind) => Imported::Failed(match e["description"].as_str() {
                    Some(d) => format!("{kind}: {d}"),
                    None => kind.to_owned(),
                }),
                None => Imported::Failed("the server didn't say".into()),
            }
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn templates_are_filled_and_encoded() {
        let t = "http://h/jmap/download/{accountId}/{blobId}/{name}?accept={type}";
        assert_eq!(
            fill(
                t,
                &[
                    ("accountId", "b"),
                    ("blobId", "x/y"),
                    ("name", "m.eml"),
                    ("type", "message/rfc822")
                ]
            ),
            "http://h/jmap/download/b/x%2Fy/m.eml?accept=message%2Frfc822"
        );
    }

    #[test]
    fn import_outcomes_per_item() {
        let r = json!({
            "created": {"m0": {"id": "e1", "blobId": "b"}},
            "notCreated": {
                "m1": {"type": "alreadyExists", "existingId": "e0"},
                "m2": {"type": "invalidEmail", "description": "no headers"}
            }
        });
        assert_eq!(
            import_outcomes(&r, 4),
            [
                Imported::Created("e1".into()),
                Imported::Exists,
                Imported::Failed("invalidEmail: no headers".into()),
                Imported::Failed("the server didn't say".into()),
            ]
        );
    }
}
