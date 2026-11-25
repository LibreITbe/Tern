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
    pub note: String,
    #[serde(default)]
    pub photo: Option<PhotoRef>,
    /// New photo to set (`data:` URL from the editor); "" removes the photo.
    #[serde(default)]
    pub new_photo: Option<String>,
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
        for field in [&mut self.given, &mut self.surname, &mut self.organization] {
            *field = field.trim().to_owned();
        }
        for list in [&mut self.emails, &mut self.phones] {
            list.retain(|e| !e.value.trim().is_empty());
            for e in list.iter_mut() {
                e.value = e.value.trim().to_owned();
            }
        }
        self.display_name = self.computed_name();
        self
    }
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
        note: first_text(card, "notes", "note"),
        photo,
        new_photo: None,
    };
    contact.display_name = match card["name"]["full"].as_str().map(str::trim) {
        Some(full) if !full.is_empty() => full.to_owned(),
        _ => contact.computed_name(),
    };
    contact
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
        "kind": "individual",
        "addressBookIds": { address_book: true },
        "name": name_value(&c),
    });
    let obj = card.as_object_mut().expect("object");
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
    if !c.note.trim().is_empty() {
        obj.insert("notes".into(), single("n1", "note", &c.note, None));
    }
    if let Some(url) = c.new_photo.as_deref().filter(|u| !u.is_empty()) {
        obj.insert("media".into(), photo_value(url));
    }
    card
}

/// The patch turning `card` into `edited` (only what Tern edits, and only
/// what changed).
pub fn patch_for(card: &Value, edited: &Contact) -> Map<String, Value> {
    let before = contact_from_card(card);
    let c = edited.clone().cleaned();
    let mut patch = Map::new();
    if c.given != before.given || c.surname != before.surname {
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
    if c.note.trim() != before.note.trim() {
        patch.insert(
            "notes".into(),
            single("n1", "note", &c.note, card.get("notes")),
        );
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

#[cfg(test)]
mod tests;
