//! Authentication for Tern: secret storage in the OS keyring, and OAuth /
//! OpenID Connect sign-in ([`oauth`]: Authorization Code + PKCE, loopback
//! redirect, token refresh).
//!
//! Keyring calls block (D-Bus on Linux, Win32 on Windows); call them from
//! `tokio::task::spawn_blocking` in async code.

pub mod oauth;

use std::collections::HashMap;
use std::sync::Mutex;

use tern_core::{APP_ID, AccountKey, Secret};

#[derive(Debug, thiserror::Error)]
pub enum AuthError {
    #[error(
        "no system keyring is available (on Linux, a Secret Service such as GNOME Keyring or KWallet must be running)"
    )]
    KeyringUnavailable,
    #[error("keyring error: {0}")]
    Keyring(String),
}

/// Where account secrets live. Implemented by [`KeyringStore`] for real use and
/// [`MemoryStore`] for tests.
pub trait SecretStore: Send + Sync {
    fn get(&self, key: &AccountKey) -> Result<Option<Secret>, AuthError>;
    fn set(&self, key: &AccountKey, secret: &Secret) -> Result<(), AuthError>;
    /// Removes the secret. Deleting a missing entry is not an error.
    fn delete(&self, key: &AccountKey) -> Result<(), AuthError>;
}

/// Secrets in the OS keyring: Secret Service on Linux, Credential Manager on
/// Windows, the Keystore on Android. Entries use service [`APP_ID`] and the account key as user name.
#[derive(Debug, Default, Clone, Copy)]
pub struct KeyringStore;

impl KeyringStore {
    #[cfg(not(target_os = "android"))]
    fn entry(key: &AccountKey) -> Result<keyring::Entry, AuthError> {
        keyring::Entry::new(APP_ID, key.as_str()).map_err(map_keyring)
    }

    /// Android: the keyring crate has no default store, so the keyring project's
    /// Android store is set up on first use (SharedPreferences, encrypted with a
    /// key in the Android Keystore). Tauri provides the app context it needs.
    #[cfg(target_os = "android")]
    fn entry(key: &AccountKey) -> Result<keyring_core::Entry, AuthError> {
        static STORE: std::sync::OnceLock<Result<(), String>> = std::sync::OnceLock::new();
        STORE
            .get_or_init(|| {
                android_native_keyring_store::Store::new()
                    .map(|store| keyring_core::set_default_store(store))
                    .map_err(|e| e.to_string())
            })
            .clone()
            .map_err(AuthError::Keyring)?;
        keyring_core::Entry::new(APP_ID, key.as_str()).map_err(map_keyring)
    }
}

impl SecretStore for KeyringStore {
    fn get(&self, key: &AccountKey) -> Result<Option<Secret>, AuthError> {
        match Self::entry(key)?.get_password() {
            Ok(pw) => Ok(Some(Secret::new(pw))),
            Err(keyring::Error::NoEntry) => Ok(None),
            Err(e) => Err(map_keyring(e)),
        }
    }

    fn set(&self, key: &AccountKey, secret: &Secret) -> Result<(), AuthError> {
        Self::entry(key)?
            .set_password(secret.expose())
            .map_err(map_keyring)
    }

    fn delete(&self, key: &AccountKey) -> Result<(), AuthError> {
        match Self::entry(key)?.delete_credential() {
            Ok(()) | Err(keyring::Error::NoEntry) => Ok(()),
            Err(e) => Err(map_keyring(e)),
        }
    }
}

fn map_keyring(e: keyring::Error) -> AuthError {
    match e {
        keyring::Error::NoDefaultStore | keyring::Error::NoStorageAccess(_) => {
            AuthError::KeyringUnavailable
        }
        // keyring errors describe the store failure, never the secret value.
        other => AuthError::Keyring(other.to_string()),
    }
}

/// In-memory secret store for tests.
#[derive(Debug, Default)]
pub struct MemoryStore(Mutex<HashMap<AccountKey, Secret>>);

impl SecretStore for MemoryStore {
    fn get(&self, key: &AccountKey) -> Result<Option<Secret>, AuthError> {
        Ok(self.0.lock().unwrap().get(key).cloned())
    }

    fn set(&self, key: &AccountKey, secret: &Secret) -> Result<(), AuthError> {
        self.0.lock().unwrap().insert(key.clone(), secret.clone());
        Ok(())
    }

    fn delete(&self, key: &AccountKey) -> Result<(), AuthError> {
        self.0.lock().unwrap().remove(key);
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use tern_core::ServerUrl;

    use super::*;

    fn key(user: &str) -> AccountKey {
        AccountKey::new(&ServerUrl::parse("mail.example.com").unwrap(), user)
    }

    fn roundtrip(store: &dyn SecretStore, k: &AccountKey) {
        store.delete(k).unwrap();
        assert_eq!(store.get(k).unwrap(), None);
        store.set(k, &Secret::new("first")).unwrap();
        store.set(k, &Secret::new("second")).unwrap();
        assert_eq!(store.get(k).unwrap(), Some(Secret::new("second")));
        store.delete(k).unwrap();
        store.delete(k).unwrap(); // idempotent
        assert_eq!(store.get(k).unwrap(), None);
    }

    #[test]
    fn memory_store_roundtrip() {
        roundtrip(&MemoryStore::default(), &key("alice"));
    }

    /// Talks to the real OS keyring, so it needs a desktop session.
    /// Run with `cargo test -p tern-auth -- --ignored`.
    #[test]
    #[ignore = "needs a running OS keyring"]
    fn keyring_store_roundtrip() {
        roundtrip(&KeyringStore, &key("tern-keyring-test"));
    }
}
