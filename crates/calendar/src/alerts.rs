//! Reminders: which alerts of an event fall in a time window.

use serde_json::Value;

use crate::duration::parse_duration;
use crate::expand::{Occurrence, occurrences};

/// A reminder to show.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DueAlert {
    /// Stable per event, instance and alert (to show each once).
    pub key: String,
    /// When to show it (unix seconds).
    pub at: i64,
    pub occurrence: Occurrence,
}

/// The alerts of `event` (its own, or the calendar's defaults when it uses
/// them) that are due in [from, to). Cancelled events have none.
pub fn due_alerts(event: &Value, calendar: Option<&Value>, from: i64, to: i64) -> Vec<DueAlert> {
    if event["status"] == "cancelled" {
        return vec![];
    }
    let all_day = event["showWithoutTime"] == true;
    let alerts = if event["useDefaultAlerts"] == true {
        calendar.map(|c| {
            &c[if all_day {
                "defaultAlertsWithoutTime"
            } else {
                "defaultAlertsWithTime"
            }]
        })
    } else {
        Some(&event["alerts"])
    };
    let Some(alerts) = alerts.and_then(|a| a.as_object()).filter(|a| !a.is_empty()) else {
        return vec![];
    };
    // Offsets relative to the start (or end), in seconds; absolute triggers as times.
    let triggers: Vec<(String, Option<i64>, bool, Option<i64>)> = alerts
        .iter()
        .filter(|(_, a)| a["acknowledged"].is_null())
        .filter_map(|(k, a)| {
            let t = &a["trigger"];
            if t["@type"] == "AbsoluteTrigger" {
                let when = t["when"]
                    .as_str()
                    .and_then(|w| crate::expand::utc_of(w.trim_end_matches('Z'), Some("UTC")))?;
                Some((k.clone(), None, false, Some(when)))
            } else {
                let offset = parse_duration(t["offset"].as_str()?)?;
                Some((k.clone(), Some(offset), t["relativeTo"] == "end", None))
            }
        })
        .collect();
    if triggers.is_empty() {
        return vec![];
    }
    // Instances whose reminders could fall in the window (offsets up to a week either way).
    let margin = 8 * 86_400;
    let mut out = Vec::new();
    for occ in occurrences(event, from - margin, to + margin) {
        for (key, offset, from_end, absolute) in &triggers {
            let at = match (absolute, offset) {
                (Some(a), _) => *a,
                (None, Some(o)) => {
                    (if *from_end {
                        occ.end_utc
                    } else {
                        occ.start_utc
                    }) + o
                }
                _ => continue,
            };
            if at >= from && at < to {
                out.push(DueAlert {
                    key: format!(
                        "{}/{}/{}",
                        occ.event_id,
                        occ.recurrence_id.as_deref().unwrap_or("-"),
                        key
                    ),
                    at,
                    occurrence: occ.clone(),
                });
            }
        }
    }
    out.sort_by_key(|a| a.at);
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn ts(s: &str) -> i64 {
        chrono::DateTime::parse_from_rfc3339(s).unwrap().timestamp()
    }

    #[test]
    fn reminders_before_each_instance() {
        let e = json!({"id": "e1", "title": "Standup", "start": "2026-12-07T09:00:00", "timeZone": "UTC",
            "duration": "PT15M", "recurrenceRules": [{"frequency": "daily", "count": 3}],
            "alerts": {"a1": {"trigger": {"@type": "OffsetTrigger", "offset": "-PT10M"}}}});
        let due = due_alerts(
            &e,
            None,
            ts("2026-12-08T08:00:00Z"),
            ts("2026-12-08T09:00:00Z"),
        );
        assert_eq!(due.len(), 1);
        assert_eq!(due[0].at, ts("2026-12-08T08:50:00Z"));
        assert_eq!(due[0].key, "e1/2026-12-08T09:00:00/a1");
        // Different instances have different keys.
        let next = due_alerts(
            &e,
            None,
            ts("2026-12-09T08:00:00Z"),
            ts("2026-12-09T09:00:00Z"),
        );
        assert_ne!(next[0].key, due[0].key);
    }

    #[test]
    fn defaults_absolute_ended_and_cancelled() {
        let cal = json!({"defaultAlertsWithTime": {"d": {"trigger": {"offset": "-PT1H"}}}});
        let e = json!({"id": "e1", "start": "2026-12-07T10:00:00", "timeZone": "UTC", "duration": "PT1H",
                       "useDefaultAlerts": true});
        let due = due_alerts(
            &e,
            Some(&cal),
            ts("2026-12-07T00:00:00Z"),
            ts("2026-12-08T00:00:00Z"),
        );
        assert_eq!(due[0].at, ts("2026-12-07T09:00:00Z"));
        assert_eq!(due[0].key, "e1/-/d");

        let abs = json!({"id": "e2", "start": "2026-12-07T10:00:00", "timeZone": "UTC", "duration": "PT1H",
            "alerts": {"x": {"trigger": {"@type": "AbsoluteTrigger", "when": "2026-12-06T18:00:00Z"}},
                       "y": {"trigger": {"offset": "PT5M", "relativeTo": "end"}},
                       "z": {"trigger": {"offset": "-PT5M"}, "acknowledged": "2026-12-07T09:55:00Z"}}});
        let due = due_alerts(
            &abs,
            None,
            ts("2026-12-06T00:00:00Z"),
            ts("2026-12-08T00:00:00Z"),
        );
        assert_eq!(
            due.iter().map(|d| d.at).collect::<Vec<_>>(),
            [ts("2026-12-06T18:00:00Z"), ts("2026-12-07T11:05:00Z")]
        );

        let mut cancelled = abs.clone();
        cancelled["status"] = json!("cancelled");
        assert!(
            due_alerts(
                &cancelled,
                None,
                ts("2026-12-06T00:00:00Z"),
                ts("2026-12-08T00:00:00Z")
            )
            .is_empty()
        );
        let none = json!({"id": "e3", "start": "2026-12-07T10:00:00"});
        assert!(due_alerts(&none, None, 0, i64::MAX / 2).is_empty());
    }
}
