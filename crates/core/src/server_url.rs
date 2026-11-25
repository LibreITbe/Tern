use std::fmt;
use std::net::IpAddr;

use serde::{Deserialize, Serialize};
use url::Url;

/// Base URL of a JMAP server (scheme + host + optional port), as typed by the user.
///
/// Normalisation: a bare host gets `https://`; path, query and fragment are dropped
/// (discovery always goes through `/.well-known/jmap`). Plain `http` is only allowed
/// for loopback hosts, i.e. a local test server.
#[derive(Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(try_from = "String", into = "String")]
pub struct ServerUrl(Url);

#[derive(Debug, thiserror::Error, PartialEq, Eq)]
pub enum ServerUrlError {
    #[error("enter a server address")]
    Empty,
    #[error("not a valid server address")]
    Invalid,
    #[error("only https:// addresses are supported")]
    UnsupportedScheme,
    #[error("plain http is only allowed for localhost; use https://")]
    InsecureRemote,
    #[error("server address must not contain a username or password")]
    HasCredentials,
}

impl ServerUrl {
    pub fn parse(input: &str) -> Result<Self, ServerUrlError> {
        let input = input.trim();
        if input.is_empty() {
            return Err(ServerUrlError::Empty);
        }
        let with_scheme = if input.contains("://") {
            input.to_owned()
        } else {
            format!("https://{input}")
        };
        let mut url = Url::parse(&with_scheme).map_err(|_| ServerUrlError::Invalid)?;
        let host = url.host_str().ok_or(ServerUrlError::Invalid)?.to_owned();
        if !url.username().is_empty() || url.password().is_some() {
            return Err(ServerUrlError::HasCredentials);
        }
        match url.scheme() {
            "https" => {}
            "http" if is_loopback(&host) => {}
            "http" => return Err(ServerUrlError::InsecureRemote),
            _ => return Err(ServerUrlError::UnsupportedScheme),
        }
        url.set_path("");
        url.set_query(None);
        url.set_fragment(None);
        Ok(Self(url))
    }

    /// Host name, used e.g. as the only trusted host for discovery redirects.
    pub fn host(&self) -> &str {
        self.0.host_str().unwrap_or_default()
    }

    /// The URL without trailing slash, e.g. `https://mail.example.com:8443`.
    pub fn as_str(&self) -> &str {
        self.0.as_str().trim_end_matches('/')
    }
}

fn is_loopback(host: &str) -> bool {
    host == "localhost"
        || host
            .trim_start_matches('[')
            .trim_end_matches(']')
            .parse::<IpAddr>()
            .is_ok_and(|ip| ip.is_loopback())
}

impl fmt::Display for ServerUrl {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.as_str())
    }
}

impl fmt::Debug for ServerUrl {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "ServerUrl({})", self.as_str())
    }
}

impl TryFrom<String> for ServerUrl {
    type Error = ServerUrlError;
    fn try_from(s: String) -> Result<Self, Self::Error> {
        Self::parse(&s)
    }
}

impl From<ServerUrl> for String {
    fn from(u: ServerUrl) -> Self {
        u.as_str().to_owned()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn ok(input: &str) -> String {
        ServerUrl::parse(input).unwrap().to_string()
    }

    #[test]
    fn bare_host_defaults_to_https() {
        assert_eq!(ok("mail.example.com"), "https://mail.example.com");
        assert_eq!(
            ok("  mail.example.com:8443  "),
            "https://mail.example.com:8443"
        );
    }

    #[test]
    fn path_query_and_fragment_are_dropped() {
        assert_eq!(
            ok("https://mail.example.com/jmap/session?x=1#y"),
            "https://mail.example.com"
        );
    }

    #[test]
    fn http_only_for_loopback() {
        assert_eq!(ok("http://localhost:8080"), "http://localhost:8080");
        assert_eq!(ok("http://127.0.0.1:8080"), "http://127.0.0.1:8080");
        assert_eq!(ok("http://[::1]:8080"), "http://[::1]:8080");
        assert_eq!(
            ServerUrl::parse("http://mail.example.com"),
            Err(ServerUrlError::InsecureRemote)
        );
    }

    #[test]
    fn rejects_bad_input() {
        assert_eq!(ServerUrl::parse(""), Err(ServerUrlError::Empty));
        assert_eq!(ServerUrl::parse("   "), Err(ServerUrlError::Empty));
        assert_eq!(
            ServerUrl::parse("ftp://example.com"),
            Err(ServerUrlError::UnsupportedScheme)
        );
        assert_eq!(
            ServerUrl::parse("https://user:pw@example.com"),
            Err(ServerUrlError::HasCredentials)
        );
        assert_eq!(ServerUrl::parse("https://"), Err(ServerUrlError::Invalid));
    }

    #[test]
    fn serde_roundtrip_validates() {
        let u: ServerUrl = serde_json::from_str("\"https://a.example\"").unwrap();
        assert_eq!(serde_json::to_string(&u).unwrap(), "\"https://a.example\"");
        assert!(serde_json::from_str::<ServerUrl>("\"http://a.example\"").is_err());
    }
}
