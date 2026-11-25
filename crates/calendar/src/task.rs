//! Tasks (JSCalendar `@type: "Task"`, RFC 8984 §5.2). Stalwart keeps them in
//! the calendars, next to events (and serves them to CalDAV as VTODO).

use serde::{Deserialize, Serialize};
use serde_json::{Map, Value, json};

/// The part of a task Tern shows and edits.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Task {
    /// Server id (empty for a new task).
    #[serde(default)]
    pub id: String,
    #[serde(default)]
    pub calendar_id: String,
    pub title: String,
    /// Local date-time "YYYY-MM-DDTHH:MM:SS" (in `time_zone`, or floating).
    pub due: Option<String>,
    pub time_zone: Option<String>,
    pub done: bool,
    #[serde(default)]
    pub description: String,
}

pub fn is_task(v: &Value) -> bool {
    v["@type"] == "Task"
}

pub fn task_from_json(v: &Value) -> Task {
    Task {
        id: v["id"].as_str().unwrap_or_default().to_owned(),
        calendar_id: v["calendarIds"]
            .as_object()
            .and_then(|m| m.keys().next().cloned())
            .unwrap_or_default(),
        title: v["title"].as_str().unwrap_or_default().to_owned(),
        due: v["due"].as_str().map(str::to_owned),
        time_zone: v["timeZone"].as_str().map(str::to_owned),
        done: v["progress"] == "completed",
        description: v["description"].as_str().unwrap_or_default().to_owned(),
    }
}

/// `Task/set`-style create object for a new task.
pub fn card_for_new_task(t: &Task, calendar_id: &str) -> Value {
    let mut v = json!({
        "@type": "Task",
        "calendarIds": { calendar_id: true },
        "title": t.title.trim(),
    });
    if let Some(due) = &t.due {
        v["due"] = json!(due);
        if let Some(z) = &t.time_zone {
            v["timeZone"] = json!(z);
        }
    }
    if !t.description.trim().is_empty() {
        v["description"] = json!(t.description);
    }
    if t.done {
        v["progress"] = json!("completed");
    }
    v
}

/// Patch of what changed between the server's task and the edited one.
pub fn task_patch(server: &Value, t: &Task) -> Map<String, Value> {
    let old = task_from_json(server);
    let mut p = Map::new();
    if old.title != t.title.trim() {
        p.insert("title".into(), json!(t.title.trim()));
    }
    if old.due != t.due {
        p.insert("due".into(), json!(t.due));
    }
    if old.due != t.due || old.time_zone != t.time_zone {
        p.insert(
            "timeZone".into(),
            json!(t.due.as_ref().and(t.time_zone.clone())),
        );
    }
    if old.description != t.description {
        p.insert(
            "description".into(),
            if t.description.trim().is_empty() {
                Value::Null
            } else {
                json!(t.description)
            },
        );
    }
    if old.done != t.done {
        p.insert(
            "progress".into(),
            json!(if t.done { "completed" } else { "needs-action" }),
        );
    }
    p
}

#[cfg(test)]
mod tests {
    use super::*;

    fn server() -> Value {
        json!({"id": "t1", "@type": "Task", "calendarIds": {"c": true}, "title": "Buy milk",
            "due": "2026-11-27T10:00:00", "timeZone": "Europe/Amsterdam",
            "x-other": "kept", "priority": 1})
    }

    #[test]
    fn reads_and_patches_only_changes() {
        let t = task_from_json(&server());
        assert_eq!(
            (
                t.title.as_str(),
                t.due.as_deref(),
                t.done,
                t.calendar_id.as_str()
            ),
            ("Buy milk", Some("2026-11-27T10:00:00"), false, "c")
        );
        assert!(task_patch(&server(), &t).is_empty());
        let mut done = t.clone();
        done.done = true;
        assert_eq!(task_patch(&server(), &done), {
            let mut m = Map::new();
            m.insert("progress".into(), json!("completed"));
            m
        });
        let mut undated = t;
        undated.due = None;
        let p = task_patch(&server(), &undated);
        assert_eq!(
            (p["due"].clone(), p["timeZone"].clone()),
            (Value::Null, Value::Null)
        );
    }

    #[test]
    fn new_tasks() {
        let v = card_for_new_task(
            &Task {
                title: " Call Bob ".into(),
                ..Default::default()
            },
            "c",
        );
        assert_eq!(
            v,
            json!({"@type": "Task", "calendarIds": {"c": true}, "title": "Call Bob"})
        );
        assert!(is_task(&v) && !is_task(&json!({"@type": "Event"})));
    }
}
