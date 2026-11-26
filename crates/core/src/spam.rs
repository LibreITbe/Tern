//! Stalwart's spam verdict, as it records it in headers it prepends (verified, v1.2):
//! `X-Spam-Status: Yes|No`, `X-Spam-Score: spam, score=11.00` and
//! `X-Spam-Result: RULE (points), …`. Only the topmost of each is trusted: copies
//! further down came with the message and may be forged.

use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SpamInfo {
    /// The server's verdict.
    pub spam: bool,
    /// Its score as written (e.g. "11.00").
    pub score: Option<String>,
    /// The rules that added points, highest first (at most 8): (name, points).
    pub rules: Vec<(String, String)>,
}

/// From the topmost `X-Spam-Status`, `X-Spam-Score`, `X-Spam-Result` (any may be absent).
pub fn spam_info(
    status: Option<&str>,
    score: Option<&str>,
    result: Option<&str>,
) -> Option<SpamInfo> {
    if status.is_none() && score.is_none() {
        return None;
    }
    let score_text = score.map(str::trim).unwrap_or_default();
    let spam = status.is_some_and(|s| s.trim().eq_ignore_ascii_case("yes"))
        || score_text.to_ascii_lowercase().starts_with("spam");
    let score = score_text
        .split_once("score=")
        .map(|(_, v)| v.split([',', ' ', ';']).next().unwrap_or("").to_owned())
        .filter(|v| v.parse::<f64>().is_ok());
    let mut rules: Vec<(String, String, f64)> = result
        .unwrap_or_default()
        .split(',')
        .filter_map(|r| {
            let (name, rest) = r.trim().split_once('(')?;
            let points = rest.trim_end_matches(')').trim();
            let value: f64 = points.parse().ok()?;
            (value != 0.0).then(|| (name.trim().to_owned(), points.to_owned(), value))
        })
        .collect();
    rules.sort_by(|a, b| b.2.abs().total_cmp(&a.2.abs()));
    rules.truncate(8);
    Some(SpamInfo {
        spam,
        score,
        rules: rules.into_iter().map(|(n, p, _)| (n, p)).collect(),
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reads_stalwarts_headers() {
        let info = spam_info(
            Some("Yes"),
            Some("spam, score=11.00"),
            Some("ARC_NA (0.00), RCVD_COUNT_ZERO (0.10), HELO_IPREV_MISMATCH (1.00), BAYES_SPAM (5.10), DMARC_NA (0.00)"),
        )
        .unwrap();
        assert!(info.spam);
        assert_eq!(info.score.as_deref(), Some("11.00"));
        assert_eq!(
            info.rules,
            vec![
                ("BAYES_SPAM".into(), "5.10".into()),
                ("HELO_IPREV_MISMATCH".into(), "1.00".into()),
                ("RCVD_COUNT_ZERO".into(), "0.10".into())
            ]
        );
        let ham = spam_info(Some("No"), Some("ham, score=-1.50"), None).unwrap();
        assert!(!ham.spam);
        assert_eq!(ham.score.as_deref(), Some("-1.50"));
        assert_eq!(spam_info(None, None, Some("X (1.0)")), None);
    }
}
