use std::fmt;

use serde::{Deserialize, Serialize};

use crate::ServerUrl;

/// Stable local identifier for an account: `username@host[:port]`.
/// Also used as the keyring entry name.
#[derive(Clone, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(transparent)]
pub struct AccountKey(String);

impl AccountKey {
    pub fn new(server: &ServerUrl, username: &str) -> Self {
        let authority = server
            .as_str()
            .split_once("://")
            .map_or(server.as_str(), |(_, rest)| rest);
        Self(format!("{username}@{authority}"))
    }

    pub fn as_str(&self) -> &str {
        &self.0
    }
}

impl fmt::Display for AccountKey {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.0)
    }
}

impl fmt::Debug for AccountKey {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "AccountKey({})", self.0)
    }
}

/// A configured mail account. Holds no secrets; those live in the OS keyring.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Account {
    pub key: AccountKey,
    pub server: ServerUrl,
    /// Login name as typed by the user.
    pub username: String,
    /// Name the server reports for the account (often the email address).
    pub display_name: String,
    /// JMAP `accountId` of the primary mail account.
    pub jmap_account_id: String,
    /// Session resource URL after discovery.
    pub session_url: String,
    pub api_url: String,
    pub event_source_url: String,
    pub upload_url: String,
    pub download_url: String,
    /// Capabilities the server advertises, e.g. `urn:ietf:params:jmap:mail`.
    pub capabilities: Vec<String>,
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn key_includes_port_but_not_scheme() {
        let s = ServerUrl::parse("https://mail.example.com:8443").unwrap();
        assert_eq!(
            AccountKey::new(&s, "alice").as_str(),
            "alice@mail.example.com:8443"
        );
        let s = ServerUrl::parse("mail.example.com").unwrap();
        assert_eq!(
            AccountKey::new(&s, "alice@example.com").as_str(),
            "alice@example.com@mail.example.com"
        );
    }
}
