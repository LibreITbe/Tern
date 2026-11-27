//! Duplicate contacts: cards that are probably the same person (a shared
//! email address, phone number, or the same full name), and merging them
//! into one that keeps every detail.

use std::collections::HashMap;

use crate::Contact;

/// Why contacts were put together (the strongest reason found).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, PartialOrd, Ord, serde::Serialize)]
#[serde(rename_all = "camelCase")]
pub enum DuplicateReason {
    Email,
    Phone,
    Name,
}

/// A phone number's last 9 digits ("+32 470 12 34 56" = "0470/12.34.56").
pub fn phone_key(p: &str) -> Option<String> {
    let d: String = p.chars().filter(char::is_ascii_digit).collect();
    (d.len() >= 8).then(|| d[d.len().saturating_sub(9)..].to_owned())
}

fn name_key(c: &Contact) -> Option<String> {
    let name = if c.given.trim().is_empty() && c.surname.trim().is_empty() {
        c.display_name.clone()
    } else {
        format!("{} {}", c.given, c.surname)
    };
    let words: Vec<String> = name
        .split_whitespace()
        .filter(|w| !w.contains('@'))
        .map(|w| w.to_lowercase())
        .collect();
    // One word ("Jan") is too common to mean the same person.
    (words.len() >= 2).then(|| words.join(" "))
}

fn find(parent: &mut [usize], i: usize) -> usize {
    let mut r = i;
    while parent[r] != r {
        r = parent[r];
    }
    let mut i = i;
    while parent[i] != r {
        let next = parent[i];
        parent[i] = r;
        i = next;
    }
    r
}

/// Groups (indexes into `contacts`, two or more each) of probable
/// duplicates, with the strongest reason linking them. Groups are left out.
pub fn duplicate_groups(contacts: &[Contact]) -> Vec<(Vec<usize>, DuplicateReason)> {
    let mut parent: Vec<usize> = (0..contacts.len()).collect();
    let mut reason: HashMap<usize, DuplicateReason> = HashMap::new();
    let mut seen: HashMap<(DuplicateReason, String), usize> = HashMap::new();
    for (i, c) in contacts.iter().enumerate() {
        if c.is_group {
            continue;
        }
        let mut keys: Vec<(DuplicateReason, String)> = Vec::new();
        keys.extend(
            c.emails
                .iter()
                .map(|e| e.value.trim().to_lowercase())
                .filter(|e| e.contains('@'))
                .map(|e| (DuplicateReason::Email, e)),
        );
        keys.extend(
            c.phones
                .iter()
                .filter_map(|p| phone_key(&p.value))
                .map(|p| (DuplicateReason::Phone, p)),
        );
        if let Some(n) = name_key(c) {
            keys.push((DuplicateReason::Name, n));
        }
        for key in keys {
            let why = key.0;
            match seen.get(&key) {
                Some(&j) => {
                    let (a, b) = (find(&mut parent, i), find(&mut parent, j));
                    if a != b {
                        parent[a] = b;
                    }
                    let r = find(&mut parent, i);
                    let best = [reason.get(&a), reason.get(&b), Some(&why)]
                        .into_iter()
                        .flatten()
                        .min()
                        .copied()
                        .unwrap_or(why);
                    reason.insert(r, best);
                }
                None => {
                    seen.insert(key, i);
                }
            }
        }
    }
    let mut groups: HashMap<usize, Vec<usize>> = HashMap::new();
    for (i, c) in contacts.iter().enumerate() {
        if !c.is_group {
            let r = find(&mut parent, i);
            groups.entry(r).or_default().push(i);
        }
    }
    let mut out: Vec<(Vec<usize>, DuplicateReason)> = groups
        .into_iter()
        .filter(|(_, g)| g.len() > 1)
        .map(|(r, g)| (g, reason.get(&r).copied().unwrap_or(DuplicateReason::Name)))
        .collect();
    out.sort_by_key(|(g, why)| (*why, g[0]));
    out
}

/// `keep` with everything the others add: their addresses and numbers (not
/// already there), and name, company, title and birthday where `keep` has
/// none; notes are joined. Photos stay as they are.
pub fn merge_contacts(keep: &Contact, others: &[Contact]) -> Contact {
    let mut m = keep.clone();
    for o in others {
        for e in &o.emails {
            let v = e.value.trim().to_lowercase();
            if !v.is_empty() && !m.emails.iter().any(|x| x.value.trim().to_lowercase() == v) {
                let mut e = e.clone();
                e.key = None;
                m.emails.push(e);
            }
        }
        for p in &o.phones {
            let k = phone_key(&p.value);
            let known = m.phones.iter().any(|x| {
                k.is_some() && phone_key(&x.value) == k || x.value.trim() == p.value.trim()
            });
            if !p.value.trim().is_empty() && !known {
                let mut p = p.clone();
                p.key = None;
                m.phones.push(p);
            }
        }
        for (mine, theirs) in [
            (&mut m.given, &o.given),
            (&mut m.surname, &o.surname),
            (&mut m.organization, &o.organization),
            (&mut m.title, &o.title),
            (&mut m.birthday, &o.birthday),
        ] {
            if mine.trim().is_empty() && !theirs.trim().is_empty() {
                *mine = theirs.clone();
            }
        }
        let note = o.note.trim();
        if !note.is_empty() && !m.note.contains(note) {
            m.note = if m.note.trim().is_empty() {
                note.to_owned()
            } else {
                format!("{}\n\n{note}", m.note.trim())
            };
        }
    }
    m
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{ContactEntry, Label};

    fn c(name: &str, emails: &[&str], phones: &[&str]) -> Contact {
        let (given, surname) = name.split_once(' ').unwrap_or((name, ""));
        Contact {
            display_name: name.into(),
            given: given.into(),
            surname: surname.into(),
            emails: emails
                .iter()
                .map(|e| ContactEntry {
                    key: Some("k".into()),
                    value: (*e).into(),
                    label: Label::Work,
                })
                .collect(),
            phones: phones
                .iter()
                .map(|p| ContactEntry {
                    key: Some("p".into()),
                    value: (*p).into(),
                    label: Label::Mobile,
                })
                .collect(),
            ..Default::default()
        }
    }

    #[test]
    fn finds_groups() {
        let list = vec![
            c("Eva Smit", &["eva@northwind.example"], &[]),
            c("E. Smit", &["EVA@northwind.example"], &["0470/12.34.56"]),
            c("Eva", &[], &["+32 470 12 34 56"]),
            c("Jan Peeters", &["jan@a.example"], &[]),
            c("Jan Peeters", &["jan@b.example"], &[]),
            c("Jan", &["other@c.example"], &[]),
            c("Ann Lee", &["ann@x.example"], &[]),
        ];
        let groups = duplicate_groups(&list);
        assert_eq!(
            groups,
            vec![
                (vec![0, 1, 2], DuplicateReason::Email),
                (vec![3, 4], DuplicateReason::Name),
            ]
        );
    }

    #[test]
    fn merges_details() {
        let mut keep = c("Eva Smit", &["eva@northwind.example"], &["0470 12 34 56"]);
        keep.organization = String::new();
        let mut other = c(
            "Eva Smit",
            &["EVA@northwind.example", "eva@home.example"],
            &["+32 470 12 34 56", "03 123 45 67"],
        );
        other.organization = "Northwind".into();
        other.title = "CFO".into();
        other.note = "Met at FOSDEM".into();
        let m = merge_contacts(&keep, &[other]);
        assert_eq!(
            m.emails
                .iter()
                .map(|e| e.value.as_str())
                .collect::<Vec<_>>(),
            ["eva@northwind.example", "eva@home.example"]
        );
        assert_eq!(m.emails[1].key, None, "a new entry for the server");
        assert_eq!(
            m.phones.len(),
            2,
            "the same mobile number isn't added twice"
        );
        assert_eq!(
            (m.organization.as_str(), m.title.as_str()),
            ("Northwind", "CFO")
        );
        assert_eq!(m.note, "Met at FOSDEM");
    }
}
