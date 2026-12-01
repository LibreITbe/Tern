//! Inbox radar: how close to the centre (how urgent) something that needs you is.
//! Pure: the app collects open questions, mail to you alone, sent mail nobody
//! answered, promises and unanswered invitations, and asks for an urgency in
//! 0.05..=1 (1 = the centre: now).

use serde::Serialize;

/// What a blip on the radar is (one sector each).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub enum RadarKind {
    /// A question to you nobody answered.
    Question,
    /// Mail to you alone waiting for an answer (from someone you know).
    ForYou,
    /// Your mail came back: nobody replied (follow-up reminder).
    NoReply,
    /// Something you promised, due soon or overdue.
    MyPromise,
    /// Something promised to you, overdue.
    TheirPromise,
    /// An invitation you haven't answered.
    Invite,
}

const HOUR: f32 = 3600.0;
const DAY: f32 = 86_400.0;

/// How urgent a blip is. `at` = when it started (the message), `due` = a
/// promise's date, an invitation's start, or when a follow-up came back.
/// Reply later (`parked`) pulls it outward a little, a VIP pulls it inward.
pub fn radar_urgency(
    kind: RadarKind,
    now: i64,
    at: i64,
    due: Option<i64>,
    vip: bool,
    parked: bool,
) -> f32 {
    let days_since = |t: i64| (now - t).max(0) as f32 / DAY;
    let hours_until = |t: i64| (t - now).max(0) as f32 / HOUR;
    let base = match kind {
        RadarKind::Question => 0.5 + 0.06 * days_since(at),
        // Plain mail never reaches the centre on age alone.
        RadarKind::ForYou => (0.25 + 0.035 * days_since(at)).min(0.7),
        RadarKind::NoReply => 0.35 + 0.06 * days_since(due.unwrap_or(at)),
        RadarKind::MyPromise => match due {
            Some(d) if d <= now => 0.9 + 0.02 * days_since(d),
            Some(d) => 0.95 - (hours_until(d) / (7.0 * 24.0)).min(1.0) * 0.65,
            None => 0.3,
        },
        RadarKind::TheirPromise => 0.3 + 0.06 * days_since(due.unwrap_or(at)),
        RadarKind::Invite => match due {
            Some(d) => 0.95 - (hours_until(d) / (14.0 * 24.0)).min(1.0) * 0.7,
            None => 0.3,
        },
    };
    let mut u = base;
    if vip {
        u += 0.2;
    }
    if parked {
        u *= 0.75;
    }
    u.clamp(0.05, 1.0)
}

#[cfg(test)]
mod tests {
    use super::*;

    const NOW: i64 = 1_800_000_000;
    const D: i64 = 86_400;

    fn u(kind: RadarKind, at: i64, due: Option<i64>) -> f32 {
        radar_urgency(kind, NOW, at, due, false, false)
    }

    #[test]
    fn older_questions_come_closer() {
        assert!(u(RadarKind::Question, NOW - 5 * D, None) > u(RadarKind::Question, NOW, None));
        assert_eq!(u(RadarKind::Question, NOW - 30 * D, None), 1.0);
        // A question weighs more than plain mail of the same age.
        assert!(u(RadarKind::Question, NOW - D, None) > u(RadarKind::ForYou, NOW - D, None));
    }

    #[test]
    fn promises_by_their_date() {
        let overdue = u(RadarKind::MyPromise, NOW - 3 * D, Some(NOW - D));
        let tomorrow = u(RadarKind::MyPromise, NOW - 3 * D, Some(NOW + D));
        let next_week = u(RadarKind::MyPromise, NOW - 3 * D, Some(NOW + 7 * D));
        assert!(overdue >= 0.9);
        assert!(tomorrow > next_week);
        assert!(overdue > tomorrow);
        assert!((next_week - 0.3).abs() < 1e-4);
    }

    #[test]
    fn invitations_by_how_soon() {
        let tomorrow = u(RadarKind::Invite, NOW - D, Some(NOW + D));
        let later = u(RadarKind::Invite, NOW - D, Some(NOW + 10 * D));
        assert!(tomorrow > later);
        assert!(u(RadarKind::Invite, NOW - D, Some(NOW + 30 * D)) >= 0.25);
    }

    #[test]
    fn vip_and_reply_later() {
        let plain = u(RadarKind::ForYou, NOW - D, None);
        let vip = radar_urgency(RadarKind::ForYou, NOW, NOW - D, None, true, false);
        let parked = radar_urgency(RadarKind::ForYou, NOW, NOW - D, None, false, true);
        assert!(vip > plain);
        assert!(parked < plain);
        assert!(radar_urgency(RadarKind::Question, NOW, NOW - 60 * D, None, true, false) <= 1.0);
    }
}
