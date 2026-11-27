//! Contacts: the part of a JSContact card (RFC 9553) that Tern shows and
//! edits, and the conversions to and from the card JSON.
//!
//! Tern never rewrites a whole card: edits become a patch of the properties
//! it understands, so anything else on the card (written by other apps)
//! survives. Entries keep their map keys, and an edited entry keeps its other
//! fields (e.g. `pref`).

use serde::{Deserialize, Serialize};
use serde_json::{Map, Value, json};

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AddressBook {
    pub id: String,
    pub name: String,
    pub is_default: bool,
    pub sort_order: u32,
    pub may_write: bool,
}

/// Work / home / mobile / other, from JSContact `contexts` and `features`.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub enum Label {
    Work,
    Home,
    Mobile,
    #[default]
    Other,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ContactEntry {
    /// Key of the entry in the card's map (None for a new entry).
    #[serde(default)]
    pub key: Option<String>,
    pub value: String,
    #[serde(default)]
    pub label: Label,
}

/// A photo stored on the server (`media` of kind photo).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PhotoRef {
    pub key: String,
    pub blob_id: Option<String>,
    pub uri: Option<String>,
    pub media_type: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct Contact {
    /// Server id, or `local-…` until the server has created it.
    pub id: String,
    pub address_book_ids: Vec<String>,
    /// The name as shown (`name.full`, else given + surname, else org/email).
    pub display_name: String,
    pub given: String,
    pub surname: String,
    pub emails: Vec<ContactEntry>,
    pub phones: Vec<ContactEntry>,
    pub organization: String,
    /// Job title (JSContact `titles`, kind title).
    #[serde(default)]
    pub title: String,
    pub note: String,
    #[serde(default)]
    pub photo: Option<PhotoRef>,
    /// New photo to set (`data:` URL from the editor); "" removes the photo.
    #[serde(default)]
    pub new_photo: Option<String>,
    /// The card's `uid` (what groups list as members). Tern gives new
    /// cards one itself, so they can join a group before they're synced.
    #[serde(default)]
    pub uid: String,
    /// A group card (`kind: "group"`): `display_name` is its name.
    #[serde(default)]
    pub is_group: bool,
    /// A group's members: card uids (`members` map).
    #[serde(default)]
    pub members: Vec<String>,
    /// Birthday (`anniversaries`, kind birth): `YYYY-MM-DD`, or `--MM-DD`
    /// without a year; "" for none.
    #[serde(default)]
    pub birthday: String,
}

impl Contact {
    /// What lists show and sort by.
    pub fn sort_name(&self) -> String {
        let name = if !self.display_name.trim().is_empty() {
            self.display_name.clone()
        } else {
            self.computed_name()
        };
        name.trim().to_lowercase()
    }

    fn computed_name(&self) -> String {
        if self.is_group {
            return self.display_name.trim().to_owned();
        }
        let joined = [self.given.trim(), self.surname.trim()]
            .into_iter()
            .filter(|s| !s.is_empty())
            .collect::<Vec<_>>()
            .join(" ");
        if !joined.is_empty() {
            joined
        } else if !self.organization.trim().is_empty() {
            self.organization.trim().to_owned()
        } else {
            self.emails
                .first()
                .map(|e| e.value.clone())
                .unwrap_or_default()
        }
    }

    /// Lower-case email addresses (for lookups and suggestions).
    pub fn addresses(&self) -> Vec<String> {
        self.emails
            .iter()
            .map(|e| e.value.trim().to_lowercase())
            .collect()
    }

    /// Normalise user input: trim, drop empty entries, refresh the display name.
    pub fn cleaned(mut self) -> Self {
        for field in [
            &mut self.given,
            &mut self.surname,
            &mut self.organization,
            &mut self.title,
        ] {
            *field = field.trim().to_owned();
        }
        for list in [&mut self.emails, &mut self.phones] {
            list.retain(|e| !e.value.trim().is_empty());
            for e in list.iter_mut() {
                e.value = e.value.trim().to_owned();
            }
        }
        self.display_name = self.computed_name();
        self.members.sort();
        self.members.dedup();
        self.birthday = self.birthday.trim().to_owned();
        if parse_birthday(&self.birthday).is_none() {
            self.birthday.clear();
        }
        self
    }
}

/// A fresh `urn:uuid:` (version 4 layout) for a new card. Not for secrets:
/// the bits come from std's randomly keyed hasher.
pub fn new_uid() -> String {
    use std::hash::{BuildHasher, Hasher};
    let mut bits = [0u8; 16];
    for (i, half) in bits.chunks_mut(8).enumerate() {
        let mut h = std::collections::hash_map::RandomState::new().build_hasher();
        h.write_usize(i);
        if let Ok(t) = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH) {
            h.write_u128(t.as_nanos());
        }
        half.copy_from_slice(&h.finish().to_be_bytes());
    }
    bits[6] = (bits[6] & 0x0f) | 0x40;
    bits[8] = (bits[8] & 0x3f) | 0x80;
    let hex: String = bits.iter().map(|b| format!("{b:02x}")).collect();
    format!(
        "urn:uuid:{}-{}-{}-{}-{}",
        &hex[0..8],
        &hex[8..12],
        &hex[12..16],
        &hex[16..20],
        &hex[20..32]
    )
}

// --- card → contact ------------------------------------------------------------------

fn label_of(entry: &Value) -> Label {
    let has = |field: &str, key: &str| entry[field][key].as_bool().unwrap_or(false);
    if has("features", "mobile") {
        Label::Mobile
    } else if has("contexts", "work") {
        Label::Work
    } else if has("contexts", "private") {
        Label::Home
    } else {
        Label::Other
    }
}

fn entries(card: &Value, prop: &str, field: &str) -> Vec<ContactEntry> {
    let mut out: Vec<ContactEntry> = card[prop]
        .as_object()
        .map(|m| {
            m.iter()
                .filter_map(|(k, v)| {
                    Some(ContactEntry {
                        key: Some(k.clone()),
                        value: v[field].as_str()?.to_owned(),
                        label: label_of(v),
                    })
                })
                .collect()
        })
        .unwrap_or_default();
    // Preferred first (`pref`: 1 is most preferred), then a stable order.
    let pref = |e: &ContactEntry| {
        card[prop][e.key.as_deref().unwrap_or_default()]["pref"]
            .as_u64()
            .unwrap_or(101)
    };
    out.sort_by(|a, b| pref(a).cmp(&pref(b)).then_with(|| a.key.cmp(&b.key)));
    out
}

fn component(card: &Value, kind: &str) -> String {
    card["name"]["components"]
        .as_array()
        .map(|parts| {
            parts
                .iter()
                .filter(|p| p["kind"] == kind)
                .filter_map(|p| p["value"].as_str())
                .collect::<Vec<_>>()
                .join(" ")
        })
        .unwrap_or_default()
}

fn first_text(card: &Value, prop: &str, field: &str) -> String {
    card[prop]
        .as_object()
        .and_then(|m| m.values().find_map(|v| v[field].as_str()))
        .unwrap_or_default()
        .to_owned()
}

/// The contact view of a server card.
pub fn contact_from_card(card: &Value) -> Contact {
    let photo = card["media"].as_object().and_then(|m| {
        m.iter()
            .find(|(_, v)| v["kind"] == "photo")
            .map(|(k, v)| PhotoRef {
                key: k.clone(),
                blob_id: v["blobId"].as_str().map(str::to_owned),
                uri: v["uri"].as_str().map(str::to_owned),
                media_type: v["mediaType"].as_str().map(str::to_owned),
            })
    });
    let mut contact = Contact {
        id: card["id"].as_str().unwrap_or_default().to_owned(),
        address_book_ids: card["addressBookIds"]
            .as_object()
            .map(|m| {
                m.iter()
                    .filter(|(_, v)| v == &&json!(true))
                    .map(|(k, _)| k.clone())
                    .collect()
            })
            .unwrap_or_default(),
        display_name: String::new(),
        given: component(card, "given"),
        surname: component(card, "surname"),
        emails: entries(card, "emails", "address"),
        phones: entries(card, "phones", "number"),
        organization: first_text(card, "organizations", "name"),
        title: title_of(card).map(|(_, t)| t).unwrap_or_default(),
        note: first_text(card, "notes", "note"),
        photo,
        new_photo: None,
        uid: card["uid"].as_str().unwrap_or_default().to_owned(),
        is_group: card["kind"] == "group",
        members: members_of(card),
        birthday: birthday_of(card).map(|(_, b)| b).unwrap_or_default(),
    };
    contact.display_name = match card["name"]["full"].as_str().map(str::trim) {
        Some(full) if !full.is_empty() => full.to_owned(),
        _ => contact.computed_name(),
    };
    contact
}

/// The job title entry of a card (kind `title`, or no kind): key and name.
fn title_of(card: &Value) -> Option<(String, String)> {
    card["titles"].as_object()?.iter().find_map(|(k, v)| {
        let kind = v["kind"].as_str().unwrap_or("title");
        (kind == "title")
            .then(|| v["name"].as_str())
            .flatten()
            .map(|n| (k.clone(), n.to_owned()))
    })
}

/// The birthday entry of a card: its key and `YYYY-MM-DD` / `--MM-DD`.
/// JSContact dates are a PartialDate (`year` optional) or a Timestamp.
fn birthday_of(card: &Value) -> Option<(String, String)> {
    let (key, entry) = card["anniversaries"]
        .as_object()?
        .iter()
        .find(|(_, v)| v["kind"] == "birth")?;
    let date = &entry["date"];
    let text = if let Some(utc) = date["utc"].as_str().or(date.as_str()) {
        utc.get(..10)?.to_owned()
    } else {
        let (m, d) = (date["month"].as_u64()?, date["day"].as_u64()?);
        match date["year"].as_u64() {
            Some(y) => format!("{y:04}-{m:02}-{d:02}"),
            None => format!("--{m:02}-{d:02}"),
        }
    };
    parse_birthday(&text).map(|_| (key.clone(), text))
}

/// `YYYY-MM-DD` or `--MM-DD` → (year, month, day), checked.
pub fn parse_birthday(s: &str) -> Option<(Option<u32>, u32, u32)> {
    let (year, rest) = match s.strip_prefix("--") {
        Some(r) => (None, r),
        None => {
            let (y, r) = s.split_once('-')?;
            (
                Some(
                    y.parse::<u32>()
                        .ok()
                        .filter(|y| (1000..=9999).contains(y))?,
                ),
                r,
            )
        }
    };
    let (m, d) = rest.split_once('-')?;
    let (m, d): (u32, u32) = (m.parse().ok()?, d.parse().ok()?);
    let max = match m {
        2 => 29,
        4 | 6 | 9 | 11 => 30,
        1..=12 => 31,
        _ => return None,
    };
    let leap = |y: u32| y.is_multiple_of(4) && (!y.is_multiple_of(100) || y.is_multiple_of(400));
    let ok = if (m, d) == (2, 29) {
        year.is_none_or(leap)
    } else {
        (1..=max).contains(&d)
    };
    ok.then_some((year, m, d))
}

fn birthday_value(birthday: &str) -> Value {
    let Some((year, month, day)) = parse_birthday(birthday) else {
        return Value::Null;
    };
    let mut date = json!({"@type": "PartialDate", "month": month, "day": day});
    if let Some(y) = year {
        date["year"] = json!(y);
    }
    json!({"@type": "Anniversary", "kind": "birth", "date": date})
}

/// A group card's member uids (entries set to true), sorted.
fn members_of(card: &Value) -> Vec<String> {
    let mut out: Vec<String> = card["members"]
        .as_object()
        .map(|m| {
            m.iter()
                .filter(|(_, v)| v == &&json!(true))
                .map(|(k, _)| k.clone())
                .collect()
        })
        .unwrap_or_default();
    out.sort();
    out
}

pub fn address_book_from_json(v: &Value) -> AddressBook {
    AddressBook {
        id: v["id"].as_str().unwrap_or_default().to_owned(),
        name: v["name"].as_str().unwrap_or("Contacts").to_owned(),
        is_default: v["isDefault"].as_bool().unwrap_or(false),
        sort_order: v["sortOrder"].as_u64().unwrap_or(0) as u32,
        may_write: v["myRights"]["mayWrite"].as_bool().unwrap_or(true),
    }
}

// --- contact → card / patch ------------------------------------------------------

fn apply_label(entry: &mut Map<String, Value>, label: Label, is_phone: bool) {
    let mut contexts = entry
        .remove("contexts")
        .and_then(|v| v.as_object().cloned())
        .unwrap_or_default();
    contexts.remove("work");
    contexts.remove("private");
    match label {
        Label::Work => {
            contexts.insert("work".into(), json!(true));
        }
        Label::Home => {
            contexts.insert("private".into(), json!(true));
        }
        Label::Mobile | Label::Other => {}
    }
    if !contexts.is_empty() {
        entry.insert("contexts".into(), Value::Object(contexts));
    }
    if is_phone {
        let mut features = entry
            .remove("features")
            .and_then(|v| v.as_object().cloned())
            .unwrap_or_default();
        if label == Label::Mobile {
            features.insert("mobile".into(), json!(true));
        } else {
            features.remove("mobile");
        }
        if !features.is_empty() {
            entry.insert("features".into(), Value::Object(features));
        }
    }
}

/// Build a property map (`emails` / `phones`), reusing the original entries'
/// keys and extra fields.
fn entry_map(
    original: Option<&Value>,
    list: &[ContactEntry],
    field: &str,
    prefix: &str,
    is_phone: bool,
) -> Value {
    let mut out = Map::new();
    let mut next = 1;
    for (i, e) in list.iter().enumerate() {
        let base = e
            .key
            .as_deref()
            .and_then(|k| original.and_then(|o| o[k].as_object()))
            .cloned();
        let key = match (&e.key, &base) {
            (Some(k), Some(_)) => k.clone(),
            _ => loop {
                let candidate = format!("{prefix}{next}");
                next += 1;
                if original.is_none_or(|o| o[&candidate].is_null())
                    && !list.iter().any(|x| x.key.as_deref() == Some(&candidate))
                {
                    break candidate;
                }
            },
        };
        let mut entry = base.unwrap_or_default();
        entry.insert(field.into(), json!(e.value));
        apply_label(&mut entry, e.label, is_phone);
        // The first entry is the preferred one.
        if i == 0 && list.len() > 1 {
            entry.insert("pref".into(), json!(1));
        } else {
            entry.remove("pref");
        }
        out.insert(key, Value::Object(entry));
    }
    Value::Object(out)
}

fn name_value(c: &Contact) -> Value {
    if c.is_group {
        return json!({"full": c.display_name});
    }
    let mut components = Vec::new();
    if !c.given.is_empty() {
        components.push(json!({"kind": "given", "value": c.given}));
    }
    if !c.surname.is_empty() {
        components.push(json!({"kind": "surname", "value": c.surname}));
    }
    json!({"components": components, "isOrdered": true, "full": c.computed_name()})
}

fn single(prop_key: &str, field: &str, text: &str, original: Option<&Value>) -> Value {
    if text.trim().is_empty() {
        return Value::Null;
    }
    // Keep the first original entry (and its key and other fields).
    let (key, mut entry) = original
        .and_then(|o| o.as_object())
        .and_then(|m| m.iter().next())
        .and_then(|(k, v)| Some((k.clone(), v.as_object()?.clone())))
        .unwrap_or_else(|| (prop_key.to_owned(), Map::new()));
    entry.insert(field.into(), json!(text.trim()));
    json!({ key: entry })
}

fn photo_value(data_url: &str) -> Value {
    let media_type = data_url
        .strip_prefix("data:")
        .and_then(|r| r.split(';').next())
        .unwrap_or("image/png");
    json!({"p1": {"kind": "photo", "uri": data_url, "mediaType": media_type}})
}

/// A new card for `contact` in `address_book`.
pub fn card_for_new(contact: &Contact, address_book: &str) -> Value {
    let c = contact.clone().cleaned();
    let mut card = json!({
        "@type": "Card",
        "version": "1.0",
        "kind": if c.is_group { "group" } else { "individual" },
        "addressBookIds": { address_book: true },
        "name": name_value(&c),
    });
    let obj = card.as_object_mut().expect("object");
    if !c.uid.is_empty() {
        obj.insert("uid".into(), json!(c.uid));
    }
    if c.is_group {
        obj.insert("members".into(), members_value(&c.members));
    }
    if !c.emails.is_empty() {
        obj.insert(
            "emails".into(),
            entry_map(None, &c.emails, "address", "e", false),
        );
    }
    if !c.phones.is_empty() {
        obj.insert(
            "phones".into(),
            entry_map(None, &c.phones, "number", "p", true),
        );
    }
    if !c.organization.is_empty() {
        obj.insert(
            "organizations".into(),
            single("o1", "name", &c.organization, None),
        );
    }
    if !c.title.trim().is_empty() {
        obj.insert(
            "titles".into(),
            json!({"t1": {"@type": "Title", "kind": "title", "name": c.title.trim()}}),
        );
    }
    if !c.note.trim().is_empty() {
        obj.insert("notes".into(), single("n1", "note", &c.note, None));
    }
    if let Some(url) = c.new_photo.as_deref().filter(|u| !u.is_empty()) {
        obj.insert("media".into(), photo_value(url));
    }
    if parse_birthday(&c.birthday).is_some() {
        obj.insert(
            "anniversaries".into(),
            json!({"b1": birthday_value(&c.birthday)}),
        );
    }
    card
}

fn members_value(members: &[String]) -> Value {
    Value::Object(members.iter().map(|m| (m.clone(), json!(true))).collect())
}

/// Member uids usable as a patch path segment (`members/<uid>`). JSON
/// pointer escapes are avoided: such uids get the whole map instead.
fn pointer_safe(uid: &str) -> bool {
    !uid.is_empty() && !uid.contains(['/', '~'])
}

/// The patch turning `card` into `edited` (only what Tern edits, and only
/// what changed).
pub fn patch_for(card: &Value, edited: &Contact) -> Map<String, Value> {
    let before = contact_from_card(card);
    let c = edited.clone().cleaned();
    let mut patch = Map::new();
    if c.is_group {
        if c.display_name != before.display_name {
            if card["name"].is_object() {
                // Keep the rest of the name object (other apps' fields).
                patch.insert("name/full".into(), json!(c.display_name));
            } else {
                patch.insert("name".into(), name_value(&c));
            }
        }
        if c.members != before.members {
            let added = c.members.iter().filter(|m| !before.members.contains(m));
            let removed = before.members.iter().filter(|m| !c.members.contains(m));
            let per_key = card["members"].is_object()
                && added
                    .clone()
                    .chain(removed.clone())
                    .all(|m| pointer_safe(m));
            if per_key {
                // Only the changed members: concurrent edits elsewhere survive.
                for m in added {
                    patch.insert(format!("members/{m}"), json!(true));
                }
                for m in removed {
                    patch.insert(format!("members/{m}"), Value::Null);
                }
            } else {
                // Stalwart refuses `members/<uid>` when there's no map yet.
                patch.insert("members".into(), members_value(&c.members));
            }
        }
    } else if c.given != before.given || c.surname != before.surname {
        patch.insert("name".into(), name_value(&c));
    }
    if c.emails != before.emails {
        let v = entry_map(card.get("emails"), &c.emails, "address", "e", false);
        patch.insert(
            "emails".into(),
            if c.emails.is_empty() { Value::Null } else { v },
        );
    }
    if c.phones != before.phones {
        let v = entry_map(card.get("phones"), &c.phones, "number", "p", true);
        patch.insert(
            "phones".into(),
            if c.phones.is_empty() { Value::Null } else { v },
        );
    }
    if c.organization != before.organization {
        patch.insert(
            "organizations".into(),
            single("o1", "name", &c.organization, card.get("organizations")),
        );
    }
    if c.title.trim() != before.title.trim() && !c.is_group {
        let title = c.title.trim();
        match title_of(card) {
            // Only that entry's name: roles and other apps' titles stay.
            Some((key, _)) if !title.is_empty() => {
                patch.insert(format!("titles/{key}/name"), json!(title));
            }
            Some((key, _)) => {
                patch.insert(format!("titles/{key}"), Value::Null);
            }
            None if title.is_empty() => {}
            None => {
                let entry = json!({"@type": "Title", "kind": "title", "name": title});
                if card["titles"].is_object() {
                    let key = (1..)
                        .map(|n| format!("t{n}"))
                        .find(|k| card["titles"][k].is_null())
                        .expect("a free key");
                    patch.insert(format!("titles/{key}"), entry);
                } else {
                    patch.insert("titles".into(), json!({"t1": entry}));
                }
            }
        }
    }
    if c.note.trim() != before.note.trim() {
        patch.insert(
            "notes".into(),
            single("n1", "note", &c.note, card.get("notes")),
        );
    }
    if c.birthday != before.birthday && !c.is_group {
        let value = if parse_birthday(&c.birthday).is_some() {
            birthday_value(&c.birthday)
        } else {
            Value::Null
        };
        match birthday_of(card) {
            // Only that entry: other anniversaries (weddings, other apps' data) stay.
            Some((key, _)) => {
                patch.insert(format!("anniversaries/{key}"), value);
            }
            None if value.is_null() => {}
            None if card["anniversaries"].is_object() => {
                let key = (1..)
                    .map(|n| format!("b{n}"))
                    .find(|k| card["anniversaries"][k].is_null())
                    .expect("a free key");
                patch.insert(format!("anniversaries/{key}"), value);
            }
            None => {
                patch.insert("anniversaries".into(), json!({"b1": value}));
            }
        }
    }
    if c.address_book_ids != before.address_book_ids && !c.address_book_ids.is_empty() {
        let books: Map<String, Value> = c
            .address_book_ids
            .iter()
            .map(|b| (b.clone(), json!(true)))
            .collect();
        patch.insert("addressBookIds".into(), Value::Object(books));
    }
    match c.new_photo.as_deref() {
        Some("") => {
            if let Some(p) = &before.photo {
                patch.insert(format!("media/{}", p.key), Value::Null);
            }
        }
        Some(url) if card["media"].is_object() => {
            // Patch inside the media map: other media (logos, sounds) stay.
            if let Some(p) = &before.photo {
                patch.insert(format!("media/{}", p.key), Value::Null);
            }
            let key = (1..)
                .map(|n| format!("p{n}"))
                .find(|k| card["media"][k].is_null())
                .expect("a free key");
            patch.insert(format!("media/{key}"), photo_value(url)["p1"].clone());
        }
        Some(url) => {
            patch.insert("media".into(), photo_value(url));
        }
        None => {}
    }
    patch
}

// --- import ---------------------------------------------------------------------

/// Tidy a card from `ContactCard/parse` before creating it. Stalwart (v1.2)
/// turns vCard 3.0 `TYPE=pref` / `TYPE=internet` into contexts; they become
/// `pref: 1` / nothing.
pub fn normalize_imported(card: &mut Value) {
    let Some(obj) = card.as_object_mut() else {
        return;
    };
    for prop in ["emails", "phones", "addresses", "onlineServices", "links"] {
        let Some(map) = obj.get_mut(prop).and_then(Value::as_object_mut) else {
            continue;
        };
        for entry in map.values_mut() {
            let Some(e) = entry.as_object_mut() else {
                continue;
            };
            let mut preferred = false;
            if let Some(ctx) = e.get_mut("contexts").and_then(Value::as_object_mut) {
                preferred = ctx.remove("pref").is_some();
                ctx.remove("internet");
                if ctx.is_empty() {
                    e.remove("contexts");
                }
            }
            if preferred && !e.contains_key("pref") {
                e.insert("pref".into(), json!(1));
            }
        }
    }
    for key in ["id", "addressBookIds", "blobId"] {
        obj.remove(key);
    }
}

/// What makes two entries of a map property "the same" for merging.
fn entry_identity(prop: &str, v: &Value) -> String {
    let text = |field: &str| v[field].as_str().unwrap_or_default().trim().to_lowercase();
    match prop {
        "emails" => text("address"),
        "phones" => v["number"]
            .as_str()
            .unwrap_or_default()
            .chars()
            .filter(|c| c.is_ascii_digit() || *c == '+')
            .collect(),
        "notes" => text("note"),
        "organizations" | "titles" | "nicknames" => text("name"),
        "links" | "media" | "onlineServices" => text("uri"),
        _ => v.to_string(),
    }
}

/// The patch that merges an imported card into an existing one: new entries
/// (addresses, numbers, notes, …) are added under fresh keys, the name is
/// taken from the import, missing properties are set; nothing is removed.
pub fn merge_patch(existing: &Value, imported: &Value) -> Map<String, Value> {
    const SKIP: [&str; 8] = [
        "@type",
        "version",
        "id",
        "uid",
        "addressBookIds",
        "vCard",
        "created",
        "updated",
    ];
    let mut patch = Map::new();
    let Some(new) = imported.as_object() else {
        return patch;
    };
    for (prop, value) in new {
        if SKIP.contains(&prop.as_str()) || value.is_null() {
            continue;
        }
        let old = &existing[prop];
        if old.is_null() {
            patch.insert(prop.clone(), value.clone());
            continue;
        }
        match (prop.as_str(), old.as_object(), value.as_object()) {
            ("name", _, _) => {
                if old != value {
                    patch.insert(prop.clone(), value.clone());
                }
            }
            ("media", Some(old_map), Some(new_map)) => {
                // A photo only when there's none yet.
                let has_photo = old_map.values().any(|m| m["kind"] == "photo");
                for (k, v) in new_map {
                    if v["kind"] == "photo" && has_photo {
                        continue;
                    }
                    let id = entry_identity(prop, v);
                    if !old_map.values().any(|o| entry_identity(prop, o) == id) {
                        patch.insert(format!("{prop}/{}", free_key(old_map, k)), v.clone());
                    }
                }
            }
            ("keywords" | "members", Some(old_map), Some(new_map)) => {
                for (k, v) in new_map {
                    if !old_map.contains_key(k) && pointer_safe(k) {
                        patch.insert(format!("{prop}/{k}"), v.clone());
                    }
                }
            }
            (_, Some(old_map), Some(new_map))
                if new_map.values().all(Value::is_object)
                    && old_map.values().all(Value::is_object) =>
            {
                let mut taken: Vec<String> = Vec::new();
                for (k, v) in new_map {
                    let id = entry_identity(prop, v);
                    if old_map.values().any(|o| entry_identity(prop, o) == id) {
                        continue;
                    }
                    let mut key = free_key(old_map, k);
                    while taken.contains(&key) || old_map.contains_key(&key) {
                        key.push('x');
                    }
                    taken.push(key.clone());
                    let mut entry = v.clone();
                    // The existing preferred entry stays preferred.
                    if let Some(e) = entry.as_object_mut() {
                        e.remove("pref");
                    }
                    patch.insert(format!("{prop}/{key}"), entry);
                }
            }
            // Anything else (kind, language, …): the existing value stays.
            _ => {}
        }
    }
    patch
}

/// `wanted` if it's not taken in `map`, else `wanted` with a number.
fn free_key(map: &Map<String, Value>, wanted: &str) -> String {
    let base = if pointer_safe(wanted) { wanted } else { "k" };
    if !map.contains_key(base) {
        return base.to_owned();
    }
    (2..)
        .map(|n| format!("{base}-{n}"))
        .find(|k| !map.contains_key(k))
        .expect("a free key")
}

#[cfg(test)]
mod tests;
