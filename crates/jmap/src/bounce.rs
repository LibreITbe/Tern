//! Finding the message a bounce returned. Stalwart v1.2 (verified) answers a
//! `header: ["Message-ID", …]` filter with nothing, so the subject is searched
//! and the exact Message-ID compared.

use serde_json::json;

use crate::{JmapClient, JmapError};

const CORE: &str = "urn:ietf:params:jmap:core";
const MAIL: &str = "urn:ietf:params:jmap:mail";

impl JmapClient {
    /// (email id, thread id) of the message with this Message-ID (without <>).
    pub async fn find_by_message_id(
        &self,
        subject: &str,
        message_id: &str,
    ) -> Result<Option<(String, String)>, JmapError> {
        let account = &self.mail_account_id;
        let r = self
            .raw_call(
                &[CORE, MAIL],
                vec![
                    (
                        "Email/query",
                        json!({"accountId": account, "filter": {"subject": subject},
                               "sort": [{"property": "receivedAt", "isAscending": false}], "limit": 50}),
                    ),
                    (
                        "Email/get",
                        json!({"accountId": account,
                               "#ids": {"resultOf": "c0", "name": "Email/query", "path": "/ids"},
                               "properties": ["messageId", "threadId"]}),
                    ),
                ],
            )
            .await?;
        Ok(r[1]["list"].as_array().into_iter().flatten().find_map(|e| {
            let same = e["messageId"].as_array().into_iter().flatten().any(|m| {
                m.as_str()
                    .is_some_and(|m| m.eq_ignore_ascii_case(message_id))
            });
            same.then(|| {
                Some((
                    e["id"].as_str()?.to_owned(),
                    e["threadId"].as_str()?.to_owned(),
                ))
            })
            .flatten()
        }))
    }
}
