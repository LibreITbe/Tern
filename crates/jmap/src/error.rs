/// Errors from talking to a JMAP server. Messages are safe to show in the UI:
/// they never contain credentials.
#[derive(Debug, thiserror::Error)]
pub enum JmapError {
    #[error("wrong username or password")]
    Unauthorized,
    /// Stalwart answers basic auth for a TOTP-protected account with HTTP 402
    /// ("MFA code required"). Basic auth can't carry the code; an app password works.
    #[error(
        "this account uses two-factor authentication: choose \"Browser\" on the sign-in screen, or use an app password (create one in your mail server's account settings)"
    )]
    TwoFactorRequired,
    #[error("could not reach the server: {0}")]
    Network(String),
    #[error("this doesn't look like a JMAP server: {0}")]
    NotJmap(String),
    #[error("the server has no mail account for this user")]
    NoMailAccount,
    #[error("server error: {0}")]
    Server(String),
    /// The server refused a change (method-level error); retrying won't help.
    #[error("the server refused the change: {0}")]
    Rejected(String),
    /// The email a page was anchored on is gone; page by position instead.
    #[error("the list position was lost")]
    AnchorNotFound,
    /// A download's blob isn't on the server (any more): 404 on the download URL.
    #[error("this file is no longer on the server")]
    BlobNotFound,
    /// `Foo/changes` can't go back that far: resync that type from scratch.
    #[error("the server can no longer calculate changes since the stored state")]
    CannotCalculateChanges,
}

impl JmapError {
    pub(crate) fn from_client(err: jmap_client::Error) -> Self {
        use jmap_client::Error as E;
        match err {
            E::Transport(e) => {
                if let Some(status) = e.status() {
                    return Self::from_status(status.as_u16(), &status.to_string());
                }
                Self::Network(chain(&e))
            }
            E::Problem(p) => match p.status {
                Some(code) => Self::from_status(code as u16, &p.to_string()),
                None => Self::Server(p.to_string()),
            },
            // `handle_error` reports non-problem HTTP failures as e.g. "401 Unauthorized".
            E::Server(msg) => {
                let code = msg
                    .split_whitespace()
                    .next()
                    .and_then(|c| c.parse::<u16>().ok());
                match code {
                    Some(code) => Self::from_status(code, &msg),
                    None => Self::Server(msg),
                }
            }
            E::Method(m)
                if *m.error()
                    == jmap_client::core::error::MethodErrorType::CannotCalculateChanges =>
            {
                Self::CannotCalculateChanges
            }
            E::Method(m) => {
                use jmap_client::core::error::MethodErrorType as M;
                match m.error() {
                    M::ServerUnavailable | M::ServerFail | M::ServerPartialFail => {
                        Self::Server(m.to_string())
                    }
                    M::AnchorNotFound => Self::AnchorNotFound,
                    _ => Self::Rejected(m.to_string()),
                }
            }
            E::Parse(e) => Self::NotJmap(format!("invalid session response ({e})")),
            other => Self::Server(other.to_string()),
        }
    }

    pub(crate) fn from_status(code: u16, msg: &str) -> Self {
        match code {
            401 | 403 => Self::Unauthorized,
            402 => Self::TwoFactorRequired,
            404 | 405 => Self::NotJmap(format!("no JMAP endpoint at /.well-known/jmap ({msg})")),
            _ => Self::Server(msg.to_owned()),
        }
    }
}

/// `reqwest` puts the useful detail ("connection refused", "certificate expired")
/// in the source chain, not the top-level message.
pub(crate) fn chain(err: &dyn std::error::Error) -> String {
    let mut msg = err.to_string();
    let mut src = err.source();
    while let Some(e) = src {
        let s = e.to_string();
        if !msg.contains(&s) {
            msg.push_str(": ");
            msg.push_str(&s);
        }
        src = e.source();
    }
    msg
}
