//! Send later and snooze: time formats and the snooze keyword.

/// Unix seconds → "2026-11-25T20:23:00Z".
pub fn format_utc(t: i64) -> String {
    let (days, secs) = (t.div_euclid(86_400), t.rem_euclid(86_400));
    // Civil from days (Howard Hinnant's algorithm).
    let z = days + 719_468;
    let era = z.div_euclid(146_097);
    let doe = z - era * 146_097;
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    let y = yoe + era * 400 + i64::from(m <= 2);
    format!(
        "{y:04}-{m:02}-{d:02}T{:02}:{:02}:{:02}Z",
        secs / 3600,
        secs % 3600 / 60,
        secs % 60
    )
}

/// Prefix of the keyword that marks a snoozed message and when it wakes
/// (`$snoozed-<unix seconds>`): kept on the server, so every device agrees.
pub const SNOOZE_PREFIX: &str = "$snoozed-";

pub fn snooze_keyword(until: i64) -> String {
    format!("{SNOOZE_PREFIX}{until}")
}

/// The wake time in a snooze keyword.
pub fn snooze_until(keyword: &str) -> Option<i64> {
    keyword
        .to_ascii_lowercase()
        .strip_prefix(SNOOZE_PREFIX)?
        .parse()
        .ok()
}

/// Prefix of the keyword on a sent message that asks for a follow-up reminder
/// (`$followup-<unix seconds>`): if nobody has replied by then, the message
/// comes back to the Inbox, unread, marked with [`FOLLOW_UP`].
pub const FOLLOW_UP_PREFIX: &str = "$followup-";

/// A sent message that came back because nobody replied ("Follow up" chip).
pub const FOLLOW_UP: &str = "$followup";

pub fn follow_up_keyword(at: i64) -> String {
    format!("{FOLLOW_UP_PREFIX}{at}")
}

/// The reminder time in a follow-up keyword.
pub fn follow_up_due(keyword: &str) -> Option<i64> {
    keyword
        .to_ascii_lowercase()
        .strip_prefix(FOLLOW_UP_PREFIX)?
        .parse()
        .ok()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn utc_round_trip() {
        for t in [0, 951_782_400, 1_795_641_588, 4_102_444_799] {
            assert_eq!(crate::parse_utc(&format_utc(t)), t, "{}", format_utc(t));
        }
        assert_eq!(format_utc(1_795_641_588), "2026-11-25T21:19:48Z");
        assert_eq!(format_utc(951_782_400), "2000-02-29T00:00:00Z");
    }

    #[test]
    fn snooze_keywords() {
        assert_eq!(snooze_keyword(1_795_641_588), "$snoozed-1795641588");
        assert_eq!(snooze_until("$SNOOZED-1795641588"), Some(1_795_641_588));
        assert_eq!(snooze_until("$snoozed"), None);
        assert_eq!(snooze_until("$snoozed-soon"), None);
        assert_eq!(snooze_until("$seen"), None);
    }

    #[test]
    fn follow_up_keywords() {
        assert_eq!(follow_up_keyword(1_795_641_588), "$followup-1795641588");
        assert_eq!(follow_up_due("$FollowUp-1795641588"), Some(1_795_641_588));
        assert_eq!(follow_up_due(FOLLOW_UP), None);
        assert_eq!(follow_up_due("$followup-x"), None);
    }
}
