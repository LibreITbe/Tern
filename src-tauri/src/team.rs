//! Team inbox: internal notes on a conversation in a (shared) folder. A note
//! is a small text message imported into the folder, in the conversation
//! (In-Reply-To/References; Stalwart v1.2 threads it), marked `$tern-note`
//! and read. Tern shows it as an internal note; other mail programs see an
//! ordinary message from the colleague. Assigning uses the label action
//! with `$assigned:<address>` (see `tern_core::labels`).

use serde_json::{Value, json};
use tern_jmap::{ImportItem, Upload};
use tern_sync::with_db;

use crate::accounts::AccountService;
use crate::error::{CommandError, ErrorKind};

fn now() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |d| d.as_secs() as i64)
}

/// RFC 5322 date in UTC ("Fri, 27 Nov 2026 12:50:29 +0000").
pub fn rfc5322_date(t: i64) -> String {
    let days = t.div_euclid(86_400);
    let secs = t.rem_euclid(86_400);
    let z = days + 719_468;
    let era = z.div_euclid(146_097);
    let doe = z - era * 146_097;
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    let y = yoe + era * 400 + i64::from(m <= 2);
    const WD: [&str; 7] = ["Thu", "Fri", "Sat", "Sun", "Mon", "Tue", "Wed"];
    const MON: [&str; 12] = [
        "Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec",
    ];
    format!(
        "{}, {d} {} {y} {:02}:{:02}:{:02} +0000",
        WD[days.rem_euclid(7) as usize],
        MON[(m - 1) as usize],
        secs / 3600,
        secs % 3600 / 60,
        secs % 60
    )
}

/// One header line: no line breaks; non-ASCII as an RFC 2047 encoded word.
fn header_text(s: &str) -> String {
    let clean: String = s.chars().filter(|c| !c.is_control()).collect();
    if clean.is_ascii() {
        return clean;
    }
    // Q encoding (RFC 2047), in words short enough for one line each.
    let mut words = Vec::new();
    let mut cur = String::new();
    for ch in clean.chars() {
        let mut buf = [0u8; 4];
        let mut piece = String::new();
        for b in ch.encode_utf8(&mut buf).bytes() {
            if b.is_ascii_alphanumeric() {
                piece.push(b as char);
            } else if b == b' ' {
                piece.push('_');
            } else {
                piece.push_str(&format!("={b:02X}"));
            }
        }
        if cur.len() + piece.len() > 60 {
            words.push(std::mem::take(&mut cur));
        }
        cur.push_str(&piece);
    }
    words.push(cur);
    words
        .iter()
        .map(|w| format!("=?UTF-8?Q?{w}?="))
        .collect::<Vec<_>>()
        .join("\r\n ")
}

fn random_id() -> String {
    use ring::rand::SecureRandom;
    let mut b = [0u8; 12];
    ring::rand::SystemRandom::new()
        .fill(&mut b)
        .expect("random");
    b.iter().map(|x| format!("{x:02x}")).collect()
}

/// Add an internal note to the conversation `thread_id` in `mailbox_id`.
pub async fn add_note(
    svc: &AccountService,
    account: &str,
    thread_id: String,
    mailbox_id: String,
    text: String,
) -> Result<(), CommandError> {
    let text = text.trim().to_owned();
    if text.is_empty() || text.len() > 20_000 {
        return Err(CommandError::new(
            ErrorKind::InvalidInput,
            "a team note needs some text (at most 20,000 characters)",
        ));
    }
    let acc = svc.require(account).await?;
    // In a shared account you write as yourself (the account you signed in with).
    let me = match &acc.shared_from {
        Some(parent) => svc.require(parent.as_str()).await?.username.clone(),
        None => acc.username.clone(),
    };
    let engine = svc.engine(account).ok_or_else(|| {
        CommandError::new(
            ErrorKind::NotConnected,
            "you're offline: connect to add a team note",
        )
    })?;
    let client = engine.server().clone();
    let (k, t) = (acc.key.as_str().to_owned(), vec![thread_id.clone()]);
    let cached = with_db(svc.db(), move |s| s.emails_for_threads(&k, &t, None)).await?;
    let ids: Vec<String> = cached.iter().map(|e| e.id.clone()).collect();
    // The conversation's assignment goes on the note too.
    let assigned: Vec<String> = cached
        .iter()
        .flat_map(|e| e.labels.iter())
        .filter(|l| l.starts_with(tern_core::ASSIGNED_PREFIX))
        .cloned()
        .collect();
    let r = client
        .raw_call(
            &["urn:ietf:params:jmap:core", "urn:ietf:params:jmap:mail"],
            vec![(
                "Email/get",
                json!({"accountId": client.mail_account_id(), "ids": ids,
                       "properties": ["messageId", "references", "subject", "receivedAt"]}),
            )],
        )
        .await?;
    let mut list: Vec<Value> = r[0]["list"].as_array().cloned().unwrap_or_default();
    list.sort_by_key(|e| e["receivedAt"].as_str().unwrap_or_default().to_owned());
    let newest = list.last().cloned().unwrap_or(Value::Null);
    // Filed just before the newest message, so the conversation's row in the
    // list stays that message (the note's own time is in its Date header).
    let received_at = newest["receivedAt"]
        .as_str()
        .map(tern_core::parse_utc)
        .filter(|t| *t > 0)
        .map(|t| t - 1);
    let first_subject = list
        .first()
        .and_then(|e| e["subject"].as_str())
        .unwrap_or_default()
        .to_owned();
    let parent = newest["messageId"][0].as_str().map(str::to_owned);
    let mut refs: Vec<String> = newest["references"]
        .as_array()
        .into_iter()
        .flatten()
        .filter_map(|v| v.as_str().map(str::to_owned))
        .collect();
    refs.extend(parent.clone());
    let refs: Vec<String> = refs
        .iter()
        .rev()
        .take(20)
        .rev()
        .map(|r| format!("<{r}>"))
        .collect();
    let mut raw = format!(
        "From: {me}\r\nTo: {me}\r\nSubject: {}\r\nDate: {}\r\nMessage-ID: <note-{}@tern.local>\r\n",
        header_text(&format!("Note: {first_subject}")),
        rfc5322_date(now()),
        random_id()
    );
    if let Some(p) = &parent {
        raw.push_str(&format!("In-Reply-To: <{p}>\r\n"));
    }
    if !refs.is_empty() {
        raw.push_str(&format!("References: {}\r\n", refs.join(" ")));
    }
    raw.push_str("X-Tern-Note: 1\r\nMIME-Version: 1.0\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Transfer-Encoding: 8bit\r\n\r\n");
    for line in text.lines() {
        raw.push_str(line);
        raw.push_str("\r\n");
    }
    // Stalwart (v1.2, verified) takes no uploads into another user's account;
    // a blob uploaded to my own account can be imported into the shared folder.
    let uploader = match &acc.shared_from {
        Some(parent) => svc
            .engine(parent.as_str())
            .map(|e| e.server().clone())
            .ok_or_else(|| {
                CommandError::new(
                    ErrorKind::NotConnected,
                    "you're offline: connect to add a team note",
                )
            })?,
        None => client.clone(),
    };
    let blob = match uploader.upload_message(raw.into_bytes()).await? {
        Upload::Blob(b) => b,
        Upload::Throttled(m) => {
            return Err(CommandError::new(
                ErrorKind::Rejected,
                format!("the server's upload limit was reached: {m}"),
            ));
        }
    };
    client
        .import_emails(
            &mailbox_id,
            &[ImportItem {
                blob_id: blob,
                keywords: ["$seen".to_owned(), tern_core::TEAM_NOTE.to_owned()]
                    .into_iter()
                    .chain(assigned.iter().cloned())
                    .collect(),
                received_at,
            }],
        )
        .await?;
    svc.kick(account).await;
    Ok(())
}

#[cfg(test)]
mod tests {
    #[test]
    fn dates() {
        assert_eq!(super::rfc5322_date(0), "Thu, 1 Jan 1970 00:00:00 +0000");
        assert_eq!(
            super::rfc5322_date(1_795_783_829),
            "Fri, 27 Nov 2026 12:50:29 +0000"
        );
        assert_eq!(
            super::header_text("Note: café"),
            "=?UTF-8?Q?Note=3A_caf=C3=A9?="
        );
        assert_eq!(super::header_text("plain\r\nX: y"), "plainX: y");
    }
}
