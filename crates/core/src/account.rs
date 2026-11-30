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

    /// A mail account someone shared with `parent`'s user (`parent#accountId`).
    pub fn shared(parent: &AccountKey, account_id: &str) -> Self {
        Self(format!("{}#{account_id}", parent.0))
    }

    pub fn as_str(&self) -> &str {
        &self.0
    }

    /// Keyring entry for part `part` of an OpenPGP secret key of `account`:
    /// `pgp:<account>:<fingerprint>` (part 0), then `…:<fingerprint>:<part>`
    /// (Windows' Credential Manager holds at most 2.5 KB per entry).
    pub fn pgp_secret(account: &str, fingerprint: &str, part: usize) -> Self {
        if part == 0 {
            Self(format!("pgp:{account}:{fingerprint}"))
        } else {
            Self(format!("pgp:{account}:{fingerprint}:{part}"))
        }
    }

    /// Keyring entry of an own S/MIME private key (PKCS#8, base64, split like
    /// OpenPGP's for Windows' 2.5 KB limit).
    pub fn smime_secret(account: &str, fingerprint: &str, part: usize) -> Self {
        if part == 0 {
            Self(format!("smime:{account}:{fingerprint}"))
        } else {
            Self(format!("smime:{account}:{fingerprint}:{part}"))
        }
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

/// How an account signs in. The secret itself (password or OAuth refresh
/// token) lives in the OS keyring, never here.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "type", rename_all = "camelCase")]
pub enum AuthMethod {
    /// Username + password (or app password); keyring holds the password.
    #[default]
    Basic,
    /// OAuth 2.0 / OpenID Connect; keyring holds the refresh token.
    #[serde(rename_all = "camelCase")]
    OAuth {
        issuer: String,
        authorization_endpoint: String,
        token_endpoint: String,
        /// RFC 7009 endpoint, used to revoke the refresh token on sign-out.
        #[serde(default)]
        revocation_endpoint: Option<String>,
        client_id: String,
        scopes: Vec<String>,
    },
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
    /// Accounts stored before OAuth support default to password sign-in.
    #[serde(default)]
    pub auth: AuthMethod,
    /// Someone else's mail shared with the user of this account: it signs in
    /// as that account (no secret of its own) and holds mail only.
    #[serde(default)]
    pub shared_from: Option<AccountKey>,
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
