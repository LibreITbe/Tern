//! ISO 8601 durations as used by JSCalendar ("PT1H30M", "P1D", "P2W", "-PT15M").

/// Seconds in a duration ("P1D" counts as 24 hours; JSCalendar's nominal
/// days only differ on daylight-saving days, which we accept). None if malformed.
pub fn parse_duration(s: &str) -> Option<i64> {
    let (sign, rest) = match s.trim().strip_prefix('-') {
        Some(r) => (-1, r),
        None => (1, s.trim().strip_prefix('+').unwrap_or(s.trim())),
    };
    let rest = rest.strip_prefix('P')?;
    let (date, time) = match rest.split_once('T') {
        Some((d, t)) => (d, Some(t)),
        None => (rest, None),
    };
    let mut total = 0i64;
    let mut seen = false;
    let mut eat = |part: &str, units: &[(char, i64)]| -> Option<()> {
        let mut num = String::new();
        for c in part.chars() {
            if c.is_ascii_digit() {
                num.push(c);
            } else {
                let (_, secs) = units.iter().find(|(u, _)| *u == c)?;
                total += num.parse::<i64>().ok()? * secs;
                num.clear();
                seen = true;
            }
        }
        num.is_empty().then_some(())
    };
    eat(date, &[('W', 7 * 86_400), ('D', 86_400)])?;
    if let Some(t) = time {
        if t.is_empty() {
            return None;
        }
        eat(t, &[('H', 3_600), ('M', 60), ('S', 1)])?;
    }
    seen.then_some(sign * total)
}

/// Seconds → the shortest ISO 8601 duration ("PT0S" for zero).
pub fn format_duration(secs: i64) -> String {
    let (sign, mut s) = if secs < 0 { ("-", -secs) } else { ("", secs) };
    if s == 0 {
        return "PT0S".into();
    }
    let mut out = format!("{sign}P");
    if s % 86_400 == 0 && s / 86_400 % 7 == 0 {
        return format!("{out}{}W", s / 604_800);
    }
    let days = s / 86_400;
    s %= 86_400;
    if days > 0 {
        out.push_str(&format!("{days}D"));
    }
    if s > 0 {
        out.push('T');
        let (h, m, sec) = (s / 3600, s % 3600 / 60, s % 60);
        if h > 0 {
            out.push_str(&format!("{h}H"));
        }
        if m > 0 {
            out.push_str(&format!("{m}M"));
        }
        if sec > 0 {
            out.push_str(&format!("{sec}S"));
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn durations() {
        assert_eq!(parse_duration("PT1H30M"), Some(5400));
        assert_eq!(parse_duration("P1D"), Some(86_400));
        assert_eq!(parse_duration("P2W"), Some(14 * 86_400));
        assert_eq!(parse_duration("P1DT12H"), Some(129_600));
        assert_eq!(parse_duration("-PT15M"), Some(-900));
        assert_eq!(parse_duration("PT0S"), Some(0));
        for bad in ["", "P", "PT", "1H", "PT1X", "PT1H5"] {
            assert_eq!(parse_duration(bad), None, "{bad}");
        }
        assert_eq!(format_duration(5400), "PT1H30M");
        assert_eq!(format_duration(86_400), "P1D");
        assert_eq!(format_duration(604_800), "P1W");
        assert_eq!(format_duration(129_600), "P1DT12H");
        assert_eq!(format_duration(-900), "-PT15M");
        assert_eq!(format_duration(0), "PT0S");
        for s in [60, 3601, 90_061, 2 * 86_400] {
            assert_eq!(parse_duration(&format_duration(s)), Some(s));
        }
    }
}
