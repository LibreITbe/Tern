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

mod agreements;
mod alerts;
mod asks;
mod batch;
mod bills;
mod birthdays;
mod catchup;
mod dates;
mod daytext;
mod digest;
mod duration;
mod expand;
mod freebusy;
mod ical;
mod import;
mod meeting;
mod model;
mod natural;
mod poll;
mod promises;
mod quick;
mod radar;
mod renewals;
mod task;

pub use agreements::{Agreement, find_agreements};
pub use alerts::{DueAlert, due_alerts};
pub use asks::{Ask, AskKind, asks_to_answer, find_asks, find_asks_in, looks_dutch};
pub use batch::{
    is_quiet, last_slot, local_hm_date, parse_slot, their_morning, utc_offset_minutes, week_starts,
    year_start_local,
};
pub use bills::{Bill, first_date, parse_bill, valid_iban};
pub use birthdays::{BirthdayDay, birthday_days, birthday_days_in};
pub use catchup::{Bucket, Verdict, classify};
pub use dates::{DateMention, find_dates, local_date};
pub use digest::{Digest, DigestLine, DigestMessage, DigestPerson, digest};
pub use duration::{format_duration, parse_duration};
pub use expand::{Occurrence, occurrences, utc_of};
pub use freebusy::{
    Busy, busy_from_availability, busy_from_events, free_slot, merge_busy, propose_slots,
    suggest_slot, utc_text, working_hours,
};
pub use ical::{calendar_name, count_events, export_calendar, looks_like_icalendar};
pub use import::{
    FEED_PREFIX, ImportPlan, ImportSummary, PlanMode, feed_description, feed_url, normalize_parsed,
    plan_import, replace_patch, subscription_url,
};
pub use meeting::{MeetingLink, find_meeting_link, meeting_link, provider_of, safe_link};
pub use model::{
    Alert, Calendar, Event, Participant, ParticipationStatus, Recurrence, Role, calendar_from_json,
    card_for_new_event, event_from_json, event_patch, rsvp_patch,
};
pub use natural::{natural_search, natural_search_now};
pub use poll::{MAX_POLL_OPTIONS, POLL_HEADER, PollOption, decode_poll, encode_poll, poll_votes};
pub use promises::{Promise, find_promises};
pub use quick::{QuickEvent, parse_quick_event, parse_quick_event_now};
pub use radar::{RadarKind, radar_urgency};
pub use renewals::{Renewal, parse_renewal};
pub use task::{Task, card_for_new_task, is_task, task_from_json, task_patch};

/// An event's recurrence rules: `recurrenceRules` (RFC 8984), or the single
/// `recurrenceRule` Stalwart (v1.2) stores for events that came from
/// iCalendar (CalDAV clients, `CalendarEvent/parse`).
pub(crate) fn recurrence_rules(v: &serde_json::Value) -> Vec<serde_json::Value> {
    match v["recurrenceRules"].as_array() {
        Some(list) if !list.is_empty() => list.clone(),
        _ if v["recurrenceRule"].is_object() => vec![v["recurrenceRule"].clone()],
        _ => Vec::new(),
    }
}
