//! "My server" health checks: the pure parts (no network). The app gathers
//! the inputs (session, TLS handshake, DNS-over-HTTPS answers, Stalwart's
//! management API) and these functions judge them.
//!
//! Findings carry a `code` that the UI words (and translates) plus raw
//! details (records, host names), never sentences built here.

pub mod cert;
pub mod dns;
pub mod mailauth;
pub mod zone;

use serde::{Deserialize, Serialize};

/// How a check came out (the UI's status dots).
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum Level {
    Ok,
    /// Neutral information (nothing to fix).
    Info,
    Warning,
    Problem,
}

/// One result: a code the UI words, plus raw details (records, names).
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Finding {
    pub level: Level,
    pub code: &'static str,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub detail: Option<String>,
}

impl Finding {
    pub fn new(level: Level, code: &'static str) -> Self {
        Self {
            level,
            code,
            detail: None,
        }
    }

    pub fn with(mut self, detail: impl Into<String>) -> Self {
        self.detail = Some(detail.into());
        self
    }
}

/// Days from 1970-01-01 to a civil date (Howard Hinnant's algorithm).
pub(crate) fn days_from_civil(y: i64, m: i64, d: i64) -> i64 {
    let y = if m <= 2 { y - 1 } else { y };
    let era = y.div_euclid(400);
    let yoe = y - era * 400;
    let mp = (m + 9) % 12;
    let doy = (153 * mp + 2) / 5 + d - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    era * 146_097 + doe - 719_468
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn civil_days() {
        assert_eq!(days_from_civil(1970, 1, 1), 0);
        assert_eq!(days_from_civil(2000, 3, 1), 11_017);
        assert_eq!(days_from_civil(2026, 11, 1) * 86_400, 1_793_491_200);
        assert_eq!(days_from_civil(1969, 12, 31), -1);
    }
}
