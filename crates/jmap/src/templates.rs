//! Templates ("quick replies") live on the server so every device has them:
//! emails in a top-level folder named "Templates" (no standard role), created
//! on demand. Subject = template name, body = one text/html part.

use serde_json::{Value, json};
use tern_core::Template;

use crate::{JmapClient, JmapError};

/// The folder's name (there is no JMAP role for templates).
pub const TEMPLATES_FOLDER: &str = "Templates";

const USING: [&str; 2] = ["urn:ietf:params:jmap:core", "urn:ietf:params:jmap:mail"];

/// Most templates listed (they are few; this only bounds the request).
const MAX_TEMPLATES: u32 = 200;

fn set_error(r: &Value, list: &str, what: &str) -> Option<JmapError> {
    let (_, e) = r[list].as_object()?.iter().next()?;
    Some(JmapError::Rejected(format!(
        "{what}: {}",
        e["description"]
            .as_str()
            .or(e["type"].as_str())
            .unwrap_or("refused")
    )))
}

/// `(type, value)` of an `Email/get` result's `htmlBody` / `textBody` parts.
fn parts(email: &Value, key: &str) -> Vec<(String, String)> {
    email[key]
        .as_array()
        .into_iter()
        .flatten()
        .filter_map(|p| {
            let value = email["bodyValues"][p["partId"].as_str()?]["value"].as_str()?;
            let ty = p["type"].as_str().unwrap_or("text/plain").to_lowercase();
            Some((ty, value.to_owned()))
        })
        .collect()
}

/// The HTML of an `Email/get` result's body (text parts become paragraphs).
fn body_html(email: &Value) -> String {
    let mut list = parts(email, "htmlBody");
    if list.is_empty() {
        list = parts(email, "textBody");
    }
    list.into_iter()
        .map(|(ty, v)| if ty == "text/html" { v } else { text_html(&v) })
        .collect()
}

/// Plain text as escaped paragraphs (a template written as text elsewhere).
fn text_html(text: &str) -> String {
    text.split("\n\n")
        .map(|p| {
            let escaped = p
                .replace('&', "&amp;")
                .replace('<', "&lt;")
                .replace('>', "&gt;")
                .replace('\n', "<br>");
            format!("<p>{escaped}</p>")
        })
        .collect()
}

impl JmapClient {
    /// The templates folder's id, creating it when `create` is set.
    pub async fn templates_mailbox(&self, create: bool) -> Result<Option<String>, JmapError> {
        let boxes = crate::MailServer::mailboxes(self).await?.list;
        if let Some(m) = boxes.iter().find(|m| {
            m.parent_id.is_none()
                && m.role.is_none()
                && m.name.eq_ignore_ascii_case(TEMPLATES_FOLDER)
        }) {
            return Ok(Some(m.id.clone()));
        }
        if !create {
            return Ok(None);
        }
        let r = self
            .raw_call(
                &USING,
                vec![(
                    "Mailbox/set",
                    json!({"accountId": self.mail_account_id,
                        "create": {"tpl": {"name": TEMPLATES_FOLDER, "parentId": null}}}),
                )],
            )
            .await?;
        if let Some(id) = r[0]["created"]["tpl"]["id"].as_str() {
            return Ok(Some(id.to_owned()));
        }
        // Created meanwhile by another device?
        if let Some(id) = r[0]["notCreated"]["tpl"]["existingId"].as_str() {
            return Ok(Some(id.to_owned()));
        }
        Err(set_error(
            &r[0],
            "notCreated",
            "the Templates folder couldn't be created",
        )
        .unwrap_or_else(|| JmapError::Server("Mailbox/set created nothing".into())))
    }

    /// Every template, by name.
    pub async fn templates(&self) -> Result<Vec<Template>, JmapError> {
        let Some(folder) = self.templates_mailbox(false).await? else {
            return Ok(Vec::new());
        };
        let account = &self.mail_account_id;
        let r = self
            .raw_call(
                &USING,
                vec![
                    (
                        "Email/query",
                        json!({"accountId": account, "filter": {"inMailbox": folder},
                            "limit": MAX_TEMPLATES}),
                    ),
                    (
                        "Email/get",
                        json!({"accountId": account,
                            "properties": ["id", "subject", "htmlBody", "textBody", "bodyValues"],
                            "fetchHTMLBodyValues": true, "fetchTextBodyValues": true,
                            "#ids": {"resultOf": "c0", "name": "Email/query", "path": "/ids"}}),
                    ),
                ],
            )
            .await?;
        let mut list: Vec<Template> = r[1]["list"]
            .as_array()
            .into_iter()
            .flatten()
            .filter_map(|e| {
                Some(Template {
                    id: e["id"].as_str()?.to_owned(),
                    name: e["subject"].as_str().unwrap_or_default().trim().to_owned(),
                    html: body_html(e),
                })
            })
            .collect();
        list.sort_by_key(|t| t.name.to_lowercase());
        Ok(list)
    }

    /// Save `html` (already sanitized) as template `name`, replacing the
    /// templates in `replace` (e.g. an older one of the same name).
    pub async fn save_template(
        &self,
        name: &str,
        html: &str,
        replace: &[String],
    ) -> Result<Template, JmapError> {
        let folder = self
            .templates_mailbox(true)
            .await?
            .ok_or_else(|| JmapError::Server("no Templates folder".into()))?;
        let mut args = json!({"accountId": self.mail_account_id, "create": {"t": {
            "mailboxIds": {folder: true},
            "keywords": {"$seen": true},
            "subject": name,
            "htmlBody": [{"partId": "html", "type": "text/html"}],
            "bodyValues": {"html": {"value": html}},
        }}});
        if !replace.is_empty() {
            args["destroy"] = json!(replace);
        }
        let r = self.raw_call(&USING, vec![("Email/set", args)]).await?;
        if let Some(e) = set_error(&r[0], "notCreated", "the template couldn't be saved") {
            return Err(e);
        }
        let id = r[0]["created"]["t"]["id"]
            .as_str()
            .ok_or_else(|| JmapError::Server("Email/set created nothing".into()))?;
        Ok(Template {
            id: id.to_owned(),
            name: name.to_owned(),
            html: html.to_owned(),
        })
    }

    pub async fn delete_template(&self, id: &str) -> Result<(), JmapError> {
        let r = self
            .raw_call(
                &USING,
                vec![(
                    "Email/set",
                    json!({"accountId": self.mail_account_id, "destroy": [id]}),
                )],
            )
            .await?;
        match r[0]["notDestroyed"][id]["type"].as_str() {
            None | Some("notFound") => Ok(()),
            Some(_) => Err(
                set_error(&r[0], "notDestroyed", "the template couldn't be deleted")
                    .unwrap_or_else(|| JmapError::Server("Email/set".into())),
            ),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn bodies_become_html() {
        let html = json!({
            "htmlBody": [{"partId": "1", "type": "text/html"}],
            "bodyValues": {"1": {"value": "<p>Hi</p>"}},
        });
        assert_eq!(body_html(&html), "<p>Hi</p>");
        let text = json!({
            "htmlBody": [{"partId": "1", "type": "text/plain"}],
            "bodyValues": {"1": {"value": "a <b>\nc\n\nd"}},
        });
        assert_eq!(body_html(&text), "<p>a &lt;b&gt;<br>c</p><p>d</p>");
        let only_text = json!({
            "textBody": [{"partId": "2", "type": "text/plain"}],
            "bodyValues": {"2": {"value": "x"}},
        });
        assert_eq!(body_html(&only_text), "<p>x</p>");
    }
}
