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

/// A mail the invoice collector looks at.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct InvoiceMail {
    pub id: String,
    pub subject: String,
    pub from: Option<Address>,
    /// Unix seconds.
    pub received_at: i64,
    pub done: bool,
    /// (blob id, media type, name, size)
    pub attachments: Vec<(String, String, Option<String>, u64)>,
}

impl JmapClient {
    /// Mail with attachments received after `after` (unix seconds), outside
    /// `exclude` (Sent, Drafts, Trash, Junk), oldest first.
    pub async fn invoice_candidates(
        &self,
        exclude: &[String],
        after: i64,
        limit: u32,
    ) -> Result<Vec<InvoiceMail>, JmapError> {
        let account = &self.mail_account_id;
        let mut filter = json!({
            "hasAttachment": true,
            "after": utc_date(after),
        });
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
                            "sort": [{"property": "receivedAt", "isAscending": true}],
                            "limit": limit,
                        }),
                    ),
                    (
                        "Email/get",
                        json!({
                            "accountId": account,
                            "#ids": {"resultOf": "c0", "name": "Email/query", "path": "/ids"},
                            "properties": ["id", "from", "subject", "receivedAt", "keywords", "attachments"],
                            "bodyProperties": ["blobId", "size", "name", "type"],
                        }),
                    ),
                ],
            )
            .await?;
        let ids: Vec<&str> = r[0]["ids"]
            .as_array()
            .into_iter()
            .flatten()
            .filter_map(Value::as_str)
            .collect();
        let list = r[1]["list"].as_array().cloned().unwrap_or_default();
        Ok(ids
            .into_iter()
            .filter_map(|id| list.iter().find(|e| e["id"].as_str() == Some(id)))
            .map(|e| InvoiceMail {
                id: e["id"].as_str().unwrap_or_default().to_owned(),
                subject: e["subject"].as_str().unwrap_or_default().to_owned(),
                from: e["from"]
                    .as_array()
                    .and_then(|l| l.first())
                    .map(|a| Address {
                        name: a["name"]
                            .as_str()
                            .map(str::to_owned)
                            .filter(|n| !n.trim().is_empty()),
                        email: a["email"].as_str().unwrap_or_default().to_owned(),
                    }),
                received_at: parse_utc(e["receivedAt"].as_str().unwrap_or_default()),
                done: e["keywords"][tern_core::INVOICE_KEYWORD] == true,
                attachments: e["attachments"]
                    .as_array()
                    .into_iter()
                    .flatten()
                    .filter_map(|p| {
                        Some((
                            p["blobId"].as_str()?.to_owned(),
                            p["type"]
                                .as_str()
                                .unwrap_or("application/octet-stream")
                                .to_owned(),
                            p["name"].as_str().map(str::to_owned),
                            p["size"].as_u64().unwrap_or_default(),
                        ))
                    })
                    .collect(),
            })
            .collect())
    }
}

/// Unix seconds as JMAP's UTCDate ("2026-11-27T10:00:00Z").
fn utc_date(t: i64) -> String {
    let days = t.div_euclid(86_400);
    let secs = t.rem_euclid(86_400);
    // Civil date from days since 1970-01-01 (Howard Hinnant's algorithm).
    let z = days + 719_468;
    let era = z.div_euclid(146_097);
    let doe = z - era * 146_097;
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let y = yoe + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    let y = if m <= 2 { y + 1 } else { y };
    format!(
        "{y:04}-{m:02}-{d:02}T{:02}:{:02}:{:02}Z",
        secs / 3600,
        secs % 3600 / 60,
        secs % 60
    )
}

#[cfg(test)]
mod utc_tests {
    #[test]
    fn utc_dates() {
        assert_eq!(super::utc_date(0), "1970-01-01T00:00:00Z");
        assert_eq!(super::utc_date(1_795_783_829), "2026-11-27T12:50:29Z");
        assert_eq!(super::utc_date(951_782_400), "2000-02-29T00:00:00Z");
    }
}

/// A mail that may hold order, parcel or booking data (schema.org).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct OrderMail {
    pub id: String,
    pub thread_id: String,
    pub subject: String,
    pub from: Option<Address>,
    pub received_at: i64,
    pub mailbox_ids: Vec<String>,
    /// The HTML body (first part, up to the server's cut).
    pub html: String,
}

/// Subject words of orders, deliveries and bookings (Stalwart doesn't index
/// the JSON-LD itself, so the candidates are found by subject).
const ORDER_WORDS: &[&str] = &[
    "order",
    "bestelling",
    "commande",
    "bestellung",
    "ordered",
    "besteld",
    "bestellt",
    "shipped",
    "verzonden",
    "versandt",
    "delivered",
    "bezorgd",
    "zugestellt",
    "onderweg",
    "delivery",
    "levering",
    "bezorging",
    "parcel",
    "pakket",
    "package",
    "tracking",
    "booking",
    "boeking",
    "reservation",
    "reservering",
    "confirmation",
    "bevestiging",
    "ticket",
    "flight",
    "vlucht",
    "itinerary",
    "check-in",
    "hotel",
];

impl JmapClient {
    /// Mail received after `after` whose subject sounds like an order,
    /// delivery or booking, outside `exclude`, oldest first, with its HTML.
    pub async fn order_candidates(
        &self,
        exclude: &[String],
        after: i64,
        limit: u32,
    ) -> Result<Vec<OrderMail>, JmapError> {
        let account = &self.mail_account_id;
        let words: Vec<Value> = ORDER_WORDS.iter().map(|w| json!({"subject": w})).collect();
        let mut conds = vec![
            json!({"operator": "OR", "conditions": words}),
            json!({"after": utc_date(after)}),
        ];
        if !exclude.is_empty() {
            conds.push(json!({"inMailboxOtherThan": exclude}));
        }
        let r = self
            .raw_call(
                &USING,
                vec![
                    (
                        "Email/query",
                        json!({
                            "accountId": account,
                            "filter": {"operator": "AND", "conditions": conds},
                            "sort": [{"property": "receivedAt", "isAscending": true}],
                            "limit": limit,
                        }),
                    ),
                    (
                        "Email/get",
                        json!({
                            "accountId": account,
                            "#ids": {"resultOf": "c0", "name": "Email/query", "path": "/ids"},
                            "properties": ["id", "threadId", "from", "subject", "receivedAt", "mailboxIds", "htmlBody", "bodyValues"],
                            "fetchHTMLBodyValues": true,
                            "maxBodyValueBytes": 400_000,
                        }),
                    ),
                ],
            )
            .await?;
        let ids: Vec<&str> = r[0]["ids"]
            .as_array()
            .into_iter()
            .flatten()
            .filter_map(Value::as_str)
            .collect();
        let list = r[1]["list"].as_array().cloned().unwrap_or_default();
        Ok(ids
            .into_iter()
            .filter_map(|id| list.iter().find(|e| e["id"].as_str() == Some(id)))
            .map(|e| {
                let html = e["htmlBody"]
                    .as_array()
                    .into_iter()
                    .flatten()
                    .filter(|p| p["type"] == "text/html")
                    .filter_map(|p| p["partId"].as_str())
                    .filter_map(|part| e["bodyValues"][part]["value"].as_str())
                    .collect::<Vec<_>>()
                    .join("\n");
                OrderMail {
                    id: e["id"].as_str().unwrap_or_default().to_owned(),
                    thread_id: e["threadId"].as_str().unwrap_or_default().to_owned(),
                    subject: e["subject"].as_str().unwrap_or_default().to_owned(),
                    from: e["from"]
                        .as_array()
                        .and_then(|l| l.first())
                        .map(|a| Address {
                            name: a["name"]
                                .as_str()
                                .map(str::to_owned)
                                .filter(|n| !n.trim().is_empty()),
                            email: a["email"].as_str().unwrap_or_default().to_owned(),
                        }),
                    received_at: parse_utc(e["receivedAt"].as_str().unwrap_or_default()),
                    mailbox_ids: e["mailboxIds"]
                        .as_object()
                        .into_iter()
                        .flatten()
                        .filter(|(_, v)| v.as_bool() == Some(true))
                        .map(|(k, _)| k.clone())
                        .collect(),
                    html,
                }
            })
            .collect())
    }
}
