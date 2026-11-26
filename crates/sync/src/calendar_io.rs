//! Importing iCalendar files and refreshing subscribed calendars: the
//! server parses (`CalendarEvent/parse`), `tern-calendar` plans, and the
//! changes go out in batches. Online only; the caller refreshes the cache.

use serde_json::Value;
use tern_calendar::{
    ImportPlan, ImportSummary, PlanMode, normalize_parsed, plan_import, replace_patch,
};
use tern_jmap::{JmapClient, JmapError};

/// At most this many refusal reasons in a summary.
const MAX_ERRORS: usize = 5;

/// Bring iCalendar `data` into `calendar`. `existing`: the account's events
/// as Tern knows them (the cache); UIDs the server already has but `existing`
/// lacks are looked up and updated (or, for a feed, skipped).
pub async fn import_ics(
    server: &JmapClient,
    existing: &[Value],
    data: Vec<u8>,
    calendar: &str,
    mode: PlanMode,
) -> Result<ImportSummary, JmapError> {
    let parsed: Vec<Value> = server
        .parse_ics(data)
        .await?
        .iter()
        .map(normalize_parsed)
        .collect();
    let plan = plan_import(existing, &parsed, calendar, mode);
    apply(server, plan, calendar, mode).await
}

async fn apply(
    server: &JmapClient,
    plan: ImportPlan,
    calendar: &str,
    mode: PlanMode,
) -> Result<ImportSummary, JmapError> {
    let batch = server
        .apply_events(&plan.create, &plan.update, &plan.destroy)
        .await?;
    let mut sum = ImportSummary {
        created: batch.created,
        updated: batch.updated,
        unchanged: plan.unchanged,
        deleted: batch.destroyed,
        skipped: plan.skipped,
        failed: batch.errors.len(),
        errors: batch.errors,
    };
    // UIDs the cache didn't know: the server has them (somewhere in the account).
    if !batch.uid_taken.is_empty() {
        let uids: Vec<String> = batch
            .uid_taken
            .iter()
            .filter_map(|i| plan.create.get(*i))
            .filter_map(|v| v["uid"].as_str().map(str::to_owned))
            .collect();
        let found = server.events_by_uid(&uids).await?;
        let mut updates = Vec::new();
        for i in &batch.uid_taken {
            let Some(new) = plan.create.get(*i) else {
                continue;
            };
            let Some(old) = found.iter().find(|e| e["uid"] == new["uid"]) else {
                sum.failed += 1;
                continue;
            };
            if mode == PlanMode::Feed && old["calendarIds"][calendar] != true {
                sum.skipped += 1;
                continue;
            }
            let patch = replace_patch(old, new);
            if patch.is_empty() {
                sum.unchanged += 1;
            } else {
                updates.push((old["id"].as_str().unwrap_or_default().to_owned(), patch));
            }
        }
        if !updates.is_empty() {
            let again = server.apply_events(&[], &updates, &[]).await?;
            sum.updated += again.updated;
            sum.failed += again.errors.len();
            sum.errors.extend(again.errors);
        }
    }
    sum.errors.truncate(MAX_ERRORS);
    Ok(sum)
}
