//! Calendar events for Tern (JMAP Calendars; JSCalendar, RFC 8984).
//!
//! - [`Event`]: the part of a JSCalendar event Tern shows and edits, with
//!   conversions from the server JSON and *patches* back (only what Tern
//!   edits and only what changed, so data from other apps survives).
//! - [`occurrences`]: the instances of an event in a time window, computed
//!   here because Stalwart (v1.2) doesn't expand recurrences: recurrence
//!   rules via the `rrule` crate, overrides (moved/changed/excluded
//!   instances, extra dates), and local times → UTC with the IANA database
//!   (`chrono-tz`), daylight-saving changes included.

mod alerts;
mod duration;
mod expand;
mod model;
mod task;

pub use alerts::{DueAlert, due_alerts};
pub use duration::{format_duration, parse_duration};
pub use expand::{Occurrence, occurrences, utc_of};
pub use model::{
    Alert, Calendar, Event, Participant, ParticipationStatus, Recurrence, Role, calendar_from_json,
    card_for_new_event, event_from_json, event_patch, rsvp_patch,
};
pub use task::{Task, card_for_new_task, is_task, task_from_json, task_patch};
