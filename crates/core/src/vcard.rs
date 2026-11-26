//! JSContact cards (RFC 9553, as Stalwart stores them) → vCard 4.0
//! (RFC 6350) for "Export contacts". Stalwart has no JMAP way to hand out
//! vCard text, so Tern writes it: names, emails, phones, organizations,
//! titles, addresses, notes, anniversaries, links, categories, photos and
//! groups (KIND:group + MEMBER), with RFC 6350 escaping and line folding.

use serde_json::Value;

use crate::contact::contact_from_card;

/// Escape a TEXT value (RFC 6350 §3.4): backslash, comma, semicolon and
/// line breaks.
pub fn escape_text(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    let mut chars = s.chars().peekable();
    while let Some(c) = chars.next() {
        match c {
            '\\' => out.push_str("\\\\"),
            ',' => out.push_str("\\,"),
            ';' => out.push_str("\\;"),
            '\r' => {
                if chars.peek() != Some(&'\n') {
                    out.push_str("\\n");
                }
            }
            '\n' => out.push_str("\\n"),
            c => out.push(c),
        }
    }
    out
}

/// A parameter value (RFC 6868 caret encoding; quoted when needed).
fn param_value(s: &str) -> String {
    let mut v = String::with_capacity(s.len());
    for c in s.chars() {
        match c {
            '^' => v.push_str("^^"),
            '\n' => v.push_str("^n"),
            '"' => v.push_str("^'"),
            '\r' => {}
            c => v.push(c),
        }
    }
    if v.contains([':', ';', ',']) {
        format!("\"{v}\"")
    } else {
        v
    }
}

/// Fold a content line to at most 75 octets per line (RFC 6350 §3.2),
/// never inside a UTF-8 character. Lines end with CRLF.
pub fn fold_line(line: &str) -> String {
    let mut out = String::with_capacity(line.len() + line.len() / 70 * 3 + 2);
    let mut width = 0;
    let mut limit = 75;
    for c in line.chars() {
        let n = c.len_utf8();
        if width + n > limit {
            out.push_str("\r\n ");
            width = 0;
            // Continuation lines start with the space: 74 octets of content.
            limit = 74;
        }
        out.push(c);
        width += n;
    }
    out.push_str("\r\n");
    out
}

struct Writer {
    out: String,
}

impl Writer {
    /// `name` + `params` (already encoded `KEY=value`) + raw `value`.
    fn raw(&mut self, name: &str, params: &[String], value: &str) {
        let mut line = name.to_owned();
        for p in params {
            line.push(';');
            line.push_str(p);
        }
        line.push(':');
        line.push_str(value);
        self.out.push_str(&fold_line(&line));
    }

    fn text(&mut self, name: &str, params: &[String], value: &str) {
        self.raw(name, params, &escape_text(value));
    }
}

fn str_of<'a>(v: &'a Value, field: &str) -> Option<&'a str> {
    v[field].as_str().map(str::trim).filter(|s| !s.is_empty())
}

/// Entries of a map property, preferred first, then by key.
fn sorted_entries(card: &Value, prop: &str) -> Vec<(String, Value)> {
    let mut list: Vec<(String, Value)> = card[prop]
        .as_object()
        .map(|m| m.iter().map(|(k, v)| (k.clone(), v.clone())).collect())
        .unwrap_or_default();
    list.sort_by(|(ka, a), (kb, b)| {
        let pa = a["pref"].as_u64().unwrap_or(101);
        let pb = b["pref"].as_u64().unwrap_or(101);
        pa.cmp(&pb).then_with(|| ka.cmp(kb))
    });
    list
}

/// TYPE (contexts + extra types) and PREF parameters of an entry.
fn entry_params(entry: &Value, extra: &[&str]) -> Vec<String> {
    let mut types: Vec<String> = Vec::new();
    if entry["contexts"]["work"] == true {
        types.push("work".into());
    }
    if entry["contexts"]["private"] == true {
        types.push("home".into());
    }
    types.extend(extra.iter().map(|s| (*s).to_owned()));
    let mut params = Vec::new();
    if !types.is_empty() {
        let joined: Vec<String> = types.iter().map(|t| param_value(t)).collect();
        params.push(format!("TYPE={}", joined.join(",")));
    }
    if let Some(p) = entry["pref"].as_u64().filter(|p| (1..=100).contains(p)) {
        params.push(format!("PREF={p}"));
    }
    if let Some(label) = str_of(entry, "label") {
        params.push(format!("LABEL={}", param_value(label)));
    }
    params
}

/// Components of `kinds` (in card order), escaped and joined by `,`.
fn components(parts: &[Value], kinds: &[&str], joiner: &str) -> String {
    parts
        .iter()
        .filter(|p| p["kind"].as_str().is_some_and(|k| kinds.contains(&k)))
        .filter_map(|p| p["value"].as_str())
        .map(|v| escape_text(v.trim()))
        .filter(|v| !v.is_empty())
        .collect::<Vec<_>>()
        .join(joiner)
}

/// A JSContact date (PartialDate or Timestamp) as a vCard date-and-or-time.
fn date_value(date: &Value) -> Option<String> {
    if let Some(utc) = date["utc"].as_str() {
        // 2024-05-06T07:08:09Z → 20240506T070809Z
        let compact: String = utc.chars().filter(|c| *c != '-' && *c != ':').collect();
        return Some(compact);
    }
    let year = date["year"].as_u64();
    let month = date["month"].as_u64();
    let day = date["day"].as_u64();
    match (year, month, day) {
        (Some(y), Some(m), Some(d)) => Some(format!("{y:04}{m:02}{d:02}")),
        (Some(y), Some(m), None) => Some(format!("{y:04}-{m:02}")),
        (Some(y), None, None) => Some(format!("{y:04}")),
        (None, Some(m), Some(d)) => Some(format!("--{m:02}{d:02}")),
        (None, Some(m), None) => Some(format!("--{m:02}")),
        (None, None, Some(d)) => Some(format!("---{d:02}")),
        _ => None,
    }
}

fn write_card(w: &mut Writer, card: &Value, photo: Option<&str>) {
    w.out.push_str("BEGIN:VCARD\r\n");
    w.raw("VERSION", &[], "4.0");
    if let Some(uid) = str_of(card, "uid") {
        w.raw("UID", &[], uid);
    }
    let kind = str_of(card, "kind").unwrap_or("individual");
    if kind != "individual" {
        w.text("KIND", &[], kind);
    }
    // FN is required: the name as Tern shows it.
    let full = str_of(&card["name"], "full")
        .map(str::to_owned)
        .unwrap_or_else(|| contact_from_card(card).display_name);
    w.text("FN", &[], &full);
    if let Some(parts) = card["name"]["components"].as_array() {
        let n = [
            components(parts, &["surname", "surname2"], ","),
            components(parts, &["given"], ","),
            components(parts, &["given2"], ","),
            components(parts, &["title"], ","),
            components(parts, &["credential", "generation"], ","),
        ];
        if n.iter().any(|f| !f.is_empty()) {
            w.raw("N", &[], &n.join(";"));
        }
    }
    for (_, nick) in sorted_entries(card, "nicknames") {
        if let Some(name) = str_of(&nick, "name") {
            w.text("NICKNAME", &entry_params(&nick, &[]), name);
        }
    }
    for (_, e) in sorted_entries(card, "emails") {
        if let Some(address) = str_of(&e, "address") {
            w.text("EMAIL", &entry_params(&e, &[]), address);
        }
    }
    for (_, p) in sorted_entries(card, "phones") {
        let Some(number) = str_of(&p, "number") else {
            continue;
        };
        let mut extra = Vec::new();
        if let Some(features) = p["features"].as_object() {
            for (feature, on) in features {
                if on != true {
                    continue;
                }
                extra.push(match feature.as_str() {
                    "mobile" => "cell",
                    "voice" => "voice",
                    "fax" => "fax",
                    "pager" => "pager",
                    "text" => "text",
                    "video" => "video",
                    "textphone" => "textphone",
                    _ => continue,
                });
            }
        }
        w.text("TEL", &entry_params(&p, &extra), number);
    }
    for (_, org) in sorted_entries(card, "organizations") {
        let mut fields = vec![escape_text(str_of(&org, "name").unwrap_or_default())];
        if let Some(units) = org["units"].as_array() {
            fields.extend(
                units
                    .iter()
                    .filter_map(|u| u["name"].as_str())
                    .map(|u| escape_text(u.trim())),
            );
        }
        if fields.iter().any(|f| !f.is_empty()) {
            w.raw("ORG", &entry_params(&org, &[]), &fields.join(";"));
        }
    }
    for (_, title) in sorted_entries(card, "titles") {
        if let Some(name) = str_of(&title, "name") {
            let prop = if title["kind"] == "role" {
                "ROLE"
            } else {
                "TITLE"
            };
            w.text(prop, &[], name);
        }
    }
    for (_, adr) in sorted_entries(card, "addresses") {
        let parts = adr["components"].as_array().cloned().unwrap_or_default();
        let street = components(
            &parts,
            &["name", "number", "block", "direction", "landmark"],
            " ",
        );
        let fields = [
            components(&parts, &["postOfficeBox"], ","),
            components(&parts, &["apartment", "room", "floor", "building"], " "),
            street,
            components(&parts, &["locality", "district", "subdistrict"], ","),
            components(&parts, &["region"], ","),
            components(&parts, &["postcode"], ","),
            components(&parts, &["country"], ","),
        ];
        let mut params = entry_params(&adr, &[]);
        if let Some(full) = str_of(&adr, "full") {
            params.push(format!("LABEL={}", param_value(full)));
        }
        if let Some(cc) = str_of(&adr, "countryCode") {
            params.push(format!("CC={}", param_value(cc)));
        }
        if fields.iter().any(|f| !f.is_empty()) {
            w.raw("ADR", &params, &fields.join(";"));
        }
    }
    let mut birthday = false;
    for (_, a) in sorted_entries(card, "anniversaries") {
        let Some(date) = date_value(&a["date"]) else {
            continue;
        };
        let params: Vec<String> = if a["date"]["utc"].is_string() {
            vec!["VALUE=timestamp".into()]
        } else {
            vec![]
        };
        match a["kind"].as_str() {
            Some("birth") if !birthday => {
                birthday = true;
                w.raw("BDAY", &params, &date);
            }
            Some("wedding") => w.raw("ANNIVERSARY", &params, &date),
            Some("death") => w.raw("DEATHDATE", &params, &date),
            _ => {}
        }
    }
    for (_, link) in sorted_entries(card, "links") {
        if let Some(uri) = str_of(&link, "uri") {
            w.raw("URL", &entry_params(&link, &[]), uri);
        }
    }
    for (_, svc) in sorted_entries(card, "onlineServices") {
        if let Some(uri) = str_of(&svc, "uri") {
            w.raw("IMPP", &entry_params(&svc, &[]), uri);
        }
    }
    if let Some(keywords) = card["keywords"].as_object() {
        let list: Vec<String> = keywords
            .iter()
            .filter(|(_, on)| **on == true)
            .map(|(k, _)| escape_text(k))
            .collect();
        if !list.is_empty() {
            w.raw("CATEGORIES", &[], &list.join(","));
        }
    }
    for (_, note) in sorted_entries(card, "notes") {
        if let Some(text) = note["note"].as_str().filter(|n| !n.trim().is_empty()) {
            w.text("NOTE", &[], text);
        }
    }
    let mut wrote_photo = false;
    for (_, m) in sorted_entries(card, "media") {
        let prop = match m["kind"].as_str() {
            Some("photo") => "PHOTO",
            Some("logo") => "LOGO",
            Some("sound") => "SOUND",
            _ => continue,
        };
        let uri = if prop == "PHOTO" && !wrote_photo && m["blobId"].is_string() {
            // A server blob: the caller downloaded it as a data: URL.
            photo.map(str::to_owned)
        } else {
            str_of(&m, "uri").map(str::to_owned)
        };
        if let Some(uri) = uri {
            if prop == "PHOTO" {
                wrote_photo = true;
            }
            let mut params = entry_params(&m, &[]);
            if let Some(t) = str_of(&m, "mediaType").filter(|_| !uri.starts_with("data:")) {
                params.push(format!("MEDIATYPE={}", param_value(t)));
            }
            w.raw(prop, &params, &uri);
        }
    }
    if let Some(members) = card["members"].as_object() {
        let mut list: Vec<&String> = members
            .iter()
            .filter(|(_, on)| **on == true)
            .map(|(k, _)| k)
            .collect();
        list.sort();
        for m in list {
            w.raw("MEMBER", &[], m);
        }
    }
    w.raw("PRODID", &[], "-//Tern//Tern Mail//EN");
    w.out.push_str("END:VCARD\r\n");
}

/// One vCard 4.0 file for these cards. Each card may come with its photo
/// as a `data:` URL (for photos stored as server blobs).
pub fn cards_to_vcard(cards: &[(Value, Option<String>)]) -> String {
    let mut w = Writer { out: String::new() };
    for (card, photo) in cards {
        write_card(&mut w, card, photo.as_deref());
    }
    w.out
}

#[cfg(test)]
mod tests;
