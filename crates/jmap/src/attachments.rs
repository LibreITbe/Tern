//! The attachments view: emails with attachments, newest first, with just
//! the properties the view shows (no bodies).

use serde_json::{Value, json};
use tern_core::{Address, AttachmentItem, classify_attachment, is_inline_decoration, parse_utc};

use crate::{JmapClient, JmapError};

const USING: [&str; 2] = ["urn:ietf:params:jmap:core", "urn:ietf:params:jmap:mail"];

/// One page of the server's `hasAttachment` list.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct AttachmentPage {
    /// Every email of the page (id, received at), newest first.
    pub emails: Vec<(String, i64)>,
    /// Their attachments, minus inline decoration.
    pub items: Vec<AttachmentItem>,
    /// The server's total, if it said.
    pub total: Option<u32>,
}

impl JmapClient {
    /// Emails with attachments outside `exclude` (Trash, Junk), newest first:
    /// `Email/query` + `Email/get` (back-reference) in one request.
    pub async fn attachment_page(
        &self,
        exclude: &[String],
        position: u32,
        limit: u32,
    ) -> Result<AttachmentPage, JmapError> {
        let account = &self.mail_account_id;
        let mut filter = json!({"hasAttachment": true});
        if !exclude.is_empty() {
            filter["inMailboxOtherThan"] = json!(exclude);
        }
        let r = self
            .raw_call(
                &USING,
                vec![
                    (
                        "Email/query",
                        json!({
                            "accountId": account,
                            "filter": filter,
                            "sort": [{"property": "receivedAt", "isAscending": false}],
                            "position": position,
                            "limit": limit,
                            "calculateTotal": true,
                        }),
                    ),
                    (
                        "Email/get",
                        json!({
                            "accountId": account,
                            "#ids": {"resultOf": "c0", "name": "Email/query", "path": "/ids"},
                            "properties": [
                                "id", "threadId", "mailboxIds", "from", "subject",
                                "receivedAt", "attachments"
                            ],
                            "bodyProperties": [
                                "partId", "blobId", "size", "name", "type", "disposition", "cid"
                            ],
                        }),
                    ),
                ],
            )
            .await?;
        let ids: Vec<String> = r[0]["ids"]
            .as_array()
            .into_iter()
            .flatten()
            .filter_map(|v| v.as_str().map(str::to_owned))
            .collect();
        let list = r[1]["list"].as_array().cloned().unwrap_or_default();
        let (emails, items) = page_from_emails(&ids, &list);
        Ok(AttachmentPage {
            emails,
            items,
            total: r[0]["total"].as_u64().map(|t| t as u32),
        })
    }
}

/// The page's emails in the query's order, and their attachments worth showing.
pub(crate) fn page_from_emails(
    ids: &[String],
    list: &[Value],
) -> (Vec<(String, i64)>, Vec<AttachmentItem>) {
    let mut emails = Vec::new();
    let mut items = Vec::new();
    for id in ids {
        let Some(e) = list.iter().find(|e| e["id"].as_str() == Some(id)) else {
            continue; // destroyed between query and get
        };
        let received_at = parse_utc(e["receivedAt"].as_str().unwrap_or_default());
        emails.push((id.clone(), received_at));
        let from = e["from"]
            .as_array()
            .and_then(|l| l.first())
            .map(|a| Address {
                name: a["name"]
                    .as_str()
                    .map(str::to_owned)
                    .filter(|n| !n.trim().is_empty()),
                email: a["email"].as_str().unwrap_or_default().to_owned(),
            });
        let mailbox_ids: Vec<String> = e["mailboxIds"]
            .as_object()
            .into_iter()
            .flatten()
            .filter(|(_, v)| v.as_bool() == Some(true))
            .map(|(k, _)| k.clone())
            .collect();
        for (i, part) in e["attachments"]
            .as_array()
            .into_iter()
            .flatten()
            .enumerate()
        {
            let Some(blob_id) = part["blobId"].as_str() else {
                continue;
            };
            let media_type = part["type"]
                .as_str()
                .unwrap_or("application/octet-stream")
                .to_owned();
            let size = part["size"].as_u64().unwrap_or_default();
            if is_inline_decoration(
                &media_type,
                size,
                part["cid"].as_str(),
                part["disposition"].as_str(),
            ) {
                continue;
            }
            let name = part["name"]
                .as_str()
                .map(str::to_owned)
                .filter(|n| !n.trim().is_empty());
            items.push(AttachmentItem {
                email_id: id.clone(),
                thread_id: e["threadId"].as_str().unwrap_or_default().to_owned(),
                part_id: part["partId"]
                    .as_str()
                    .map(str::to_owned)
                    .unwrap_or_else(|| format!("#{i}")),
                blob_id: blob_id.to_owned(),
                kind: classify_attachment(&media_type, name.as_deref()),
                name,
                media_type,
                size,
                from: from.clone(),
                subject: e["subject"].as_str().unwrap_or_default().to_owned(),
                received_at,
                mailbox_ids: mailbox_ids.clone(),
            });
        }
    }
    (emails, items)
}

#[cfg(test)]
mod tests {
    use super::*;
    use tern_core::AttachmentKind;

    #[test]
    fn keeps_files_and_skips_logos() {
        let list = vec![
            json!({
                "id": "e2", "threadId": "t2", "mailboxIds": {"inbox": true},
                "from": [{"name": "Carol", "email": "carol@x.org"}],
                "subject": "Report", "receivedAt": "2026-11-20T10:00:00Z",
                "attachments": [
                    {"partId": "2", "blobId": "b1", "size": 52000, "name": "report.pdf",
                     "type": "application/pdf", "disposition": "attachment", "cid": null},
                    {"partId": "3", "blobId": "b2", "size": 3000, "name": "logo.png",
                     "type": "image/png", "disposition": "inline", "cid": "logo@x"},
                    {"partId": "4", "blobId": "b3", "size": 80000, "name": null,
                     "type": "image/jpeg", "disposition": "attachment", "cid": null}
                ]
            }),
            json!({
                "id": "e1", "threadId": "t1", "mailboxIds": {"inbox": true},
                "from": [], "subject": "Only a logo", "receivedAt": "2026-11-19T10:00:00Z",
                "attachments": [
                    {"partId": "2", "blobId": "b9", "size": 900, "type": "image/gif", "cid": "s@x"}
                ]
            }),
        ];
        let ids = vec!["e2".to_owned(), "e1".to_owned(), "gone".to_owned()];
        let (emails, items) = page_from_emails(&ids, &list);
        assert_eq!(
            emails,
            [
                ("e2".to_owned(), 1_795_168_800),
                ("e1".to_owned(), 1_795_082_400)
            ]
        );
        assert_eq!(items.len(), 2);
        assert_eq!(items[0].name.as_deref(), Some("report.pdf"));
        assert_eq!(items[0].kind, AttachmentKind::Pdf);
        assert_eq!(items[0].from.as_ref().unwrap().email, "carol@x.org");
        assert_eq!(items[0].mailbox_ids, ["inbox"]);
        assert_eq!(
            (items[1].name.clone(), items[1].kind),
            (None, AttachmentKind::Image)
        );
    }
}
