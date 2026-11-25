use std::fs;
use std::io::Write;
use std::path::{Path, PathBuf};

use serde::{Deserialize, Serialize};
use tern_core::{Account, AccountKey};

use crate::StoreError;

const FORMAT_VERSION: u32 = 1;

#[derive(Serialize, Deserialize)]
struct FileContents {
    version: u32,
    accounts: Vec<Account>,
}

/// The configured accounts, stored as JSON. Never contains secrets.
#[derive(Debug, Clone)]
pub struct AccountsFile {
    path: PathBuf,
}

impl AccountsFile {
    pub fn new(path: impl Into<PathBuf>) -> Self {
        Self { path: path.into() }
    }

    pub fn path(&self) -> &Path {
        &self.path
    }

    /// All accounts; an absent file means none.
    pub fn load(&self) -> Result<Vec<Account>, StoreError> {
        let bytes = match fs::read(&self.path) {
            Ok(b) => b,
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(Vec::new()),
            Err(e) => return Err(self.io(e)),
        };
        let contents: FileContents =
            serde_json::from_slice(&bytes).map_err(|source| StoreError::Corrupt {
                path: self.path.display().to_string(),
                source,
            })?;
        Ok(contents.accounts)
    }

    /// Insert or replace (by key) an account.
    pub fn upsert(&self, account: &Account) -> Result<(), StoreError> {
        let mut accounts = self.load()?;
        match accounts.iter_mut().find(|a| a.key == account.key) {
            Some(existing) => *existing = account.clone(),
            None => accounts.push(account.clone()),
        }
        self.save(accounts)
    }

    pub fn remove(&self, key: &AccountKey) -> Result<(), StoreError> {
        let mut accounts = self.load()?;
        accounts.retain(|a| &a.key != key);
        self.save(accounts)
    }

    /// Atomic write: temp file in the same directory, fsync, rename.
    fn save(&self, accounts: Vec<Account>) -> Result<(), StoreError> {
        let dir = self.path.parent().unwrap_or(Path::new("."));
        fs::create_dir_all(dir).map_err(|e| self.io(e))?;
        let json = serde_json::to_vec_pretty(&FileContents {
            version: FORMAT_VERSION,
            accounts,
        })
        .expect("account list serializes");
        let tmp = self.path.with_extension("json.tmp");
        let mut f = fs::File::create(&tmp).map_err(|e| self.io(e))?;
        f.write_all(&json).map_err(|e| self.io(e))?;
        f.sync_all().map_err(|e| self.io(e))?;
        drop(f);
        fs::rename(&tmp, &self.path).map_err(|e| self.io(e))
    }

    fn io(&self, source: std::io::Error) -> StoreError {
        StoreError::Io {
            path: self.path.display().to_string(),
            source,
        }
    }
}

#[cfg(test)]
mod tests {
    use tern_core::ServerUrl;

    use super::*;

    /// Unique scratch dir under the system temp dir, removed on drop.
    struct TempDir(PathBuf);
    impl TempDir {
        fn new(name: &str) -> Self {
            let p = std::env::temp_dir().join(format!("tern-store-{name}-{}", std::process::id()));
            let _ = fs::remove_dir_all(&p);
            Self(p)
        }
    }
    impl Drop for TempDir {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0);
        }
    }

    fn account(user: &str, name: &str) -> Account {
        let server = ServerUrl::parse("mail.example.com").unwrap();
        Account {
            shared_from: None,
            key: AccountKey::new(&server, user),
            server,
            username: user.into(),
            display_name: name.into(),
            jmap_account_id: "a1".into(),
            session_url: "https://mail.example.com/jmap/session".into(),
            api_url: "https://mail.example.com/jmap/".into(),
            event_source_url: String::new(),
            upload_url: String::new(),
            download_url: String::new(),
            capabilities: vec!["urn:ietf:params:jmap:mail".into()],
            auth: Default::default(),
        }
    }

    #[test]
    fn missing_file_means_no_accounts() {
        let dir = TempDir::new("missing");
        let file = AccountsFile::new(dir.0.join("accounts.json"));
        assert!(file.load().unwrap().is_empty());
    }

    #[test]
    fn upsert_creates_dirs_replaces_and_removes() {
        let dir = TempDir::new("upsert");
        let file = AccountsFile::new(dir.0.join("nested/accounts.json"));

        file.upsert(&account("alice", "Alice")).unwrap();
        file.upsert(&account("bob", "Bob")).unwrap();
        file.upsert(&account("alice", "Alice B.")).unwrap();

        let all = file.load().unwrap();
        assert_eq!(all.len(), 2);
        assert_eq!(all[0].display_name, "Alice B.");
        assert_eq!(all[1].username, "bob");

        file.remove(&all[0].key).unwrap();
        let all = file.load().unwrap();
        assert_eq!(all.len(), 1);
        assert_eq!(all[0].username, "bob");
        assert!(!dir.0.join("nested/accounts.json.tmp").exists());
    }

    #[test]
    fn corrupt_file_is_reported_not_overwritten() {
        let dir = TempDir::new("corrupt");
        fs::create_dir_all(&dir.0).unwrap();
        let path = dir.0.join("accounts.json");
        fs::write(&path, b"{ not json").unwrap();
        let file = AccountsFile::new(&path);
        assert!(matches!(file.load(), Err(StoreError::Corrupt { .. })));
        assert!(file.upsert(&account("alice", "A")).is_err());
        assert_eq!(fs::read(&path).unwrap(), b"{ not json");
    }
}
