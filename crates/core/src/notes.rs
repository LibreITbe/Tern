//! Private notes on conversations ("called back on 3/12, offer comes
//! Monday"). Kept per account in `.tern/notes.json` in that account's Files,
//! so every device sees them; merged per conversation, the newest edit wins.
//! A deleted note stays as an empty entry (a tombstone) for a while, so the
//! deletion reaches other devices too.

use std::collections::BTreeMap;

use serde::{Deserialize, Serialize};

pub const NOTES_FILE: &str = "notes.json";
const FORMAT: u32 = 1;
pub const MAX_NOTE: usize = 4000;
const MAX_NOTES: usize = 5000;
/// Tombstones are forgotten after this long (ms).
const TOMBSTONE_MS: i64 = 60 * 86_400_000;

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
pub struct Note {
    /// "" = deleted.
    pub text: String,
    /// When it was last edited (unix ms).
    pub updated: i64,
    /// The conversation's subject and newest email, to list and open it.
    pub subject: String,
    pub email_id: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct NotesFile {
    pub app: String,
    pub format: u32,
    /// By thread id.
    pub notes: BTreeMap<String, Note>,
}

impl Default for NotesFile {
    fn default() -> Self {
        NotesFile {
            app: "Tern".into(),
            format: FORMAT,
            notes: BTreeMap::new(),
        }
    }
}

impl NotesFile {
    /// A file Tern wrote (another format or app: None, left alone).
    pub fn parse(bytes: &[u8]) -> Option<NotesFile> {
        let f: NotesFile = serde_json::from_slice(bytes).ok()?;
        (f.format == FORMAT).then_some(f)
    }

    pub fn to_bytes(&self) -> Vec<u8> {
        serde_json::to_vec_pretty(self).expect("notes serialize")
    }

    /// Set (or with "" delete) a conversation's note.
    pub fn set(&mut self, thread: &str, text: &str, subject: &str, email_id: &str, now: i64) {
        let text: String = text.trim().chars().take(MAX_NOTE).collect();
        let entry = self.notes.entry(thread.to_owned()).or_default();
        entry.text = text;
        entry.updated = now.max(entry.updated + 1);
        if !subject.is_empty() {
            entry.subject = subject.chars().take(200).collect();
        }
        if !email_id.is_empty() {
            entry.email_id = email_id.to_owned();
        }
    }

    /// Take the other side's newer notes. Returns whether anything changed.
    pub fn merge(&mut self, other: &NotesFile) -> bool {
        let mut changed = false;
        for (k, theirs) in &other.notes {
            match self.notes.get(k) {
                Some(mine) if mine.updated >= theirs.updated => {}
                _ => {
                    self.notes.insert(k.clone(), theirs.clone());
                    changed = true;
                }
            }
        }
        changed
    }

    /// Forget old tombstones; keep at most the newest notes.
    pub fn prune(&mut self, now: i64) {
        self.notes
            .retain(|_, n| !n.text.is_empty() || now - n.updated < TOMBSTONE_MS);
        if self.notes.len() > MAX_NOTES {
            let mut by_age: Vec<(i64, String)> = self
                .notes
                .iter()
                .map(|(k, n)| (n.updated, k.clone()))
                .collect();
            by_age.sort();
            for (_, k) in by_age.iter().take(self.notes.len() - MAX_NOTES) {
                self.notes.remove(k);
            }
        }
    }
}

/// This device's copy of an account's notes and where its sync stands.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
pub struct NotesLocal {
    pub file: NotesFile,
    /// Changed here since the last upload.
    pub dirty: bool,
    /// The server file's blob last read or written (unchanged = nothing new).
    pub seen_blob: Option<String>,
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn newest_edit_wins_and_deletions_travel() {
        let mut here = NotesFile::default();
        here.set("t1", " Called back ", "Offer", "e1", 100);
        here.set("t2", "Old", "Other", "e2", 100);
        let mut there = NotesFile::default();
        there.set("t1", "Called back; offer Monday", "Offer", "e1", 200);
        there.set("t2", "", "", "", 300); // deleted there
        there.set("t3", "New there", "Third", "e3", 50);
        assert!(here.merge(&there));
        assert_eq!(here.notes["t1"].text, "Called back; offer Monday");
        assert_eq!(here.notes["t2"].text, "");
        assert_eq!(here.notes["t3"].text, "New there");
        assert!(!here.merge(&there), "nothing new the second time");
        // An older remote edit loses.
        let mut stale = NotesFile::default();
        stale.set("t1", "stale", "", "", 150);
        assert!(!here.merge(&stale));

        let bytes = here.to_bytes();
        assert_eq!(NotesFile::parse(&bytes), Some(here.clone()));
        assert_eq!(NotesFile::parse(b"{\"format\": 9}"), None);

        here.prune(300 + TOMBSTONE_MS);
        assert!(!here.notes.contains_key("t2"), "old tombstone forgotten");
        assert!(here.notes.contains_key("t1"));
    }

    #[test]
    fn edits_always_move_forward() {
        let mut f = NotesFile::default();
        f.set("t", "a", "", "", 500);
        // A clock that went back still makes the edit newer.
        f.set("t", "b", "", "", 400);
        assert_eq!(f.notes["t"].updated, 501);
        let long = "x".repeat(MAX_NOTE + 10);
        f.set("t", &long, "", "", 600);
        assert_eq!(f.notes["t"].text.len(), MAX_NOTE);
    }
}
