//! Tauri shell for Tern: bridges the Rust core and the Svelte UI through
//! commands and events. The UI never talks to the mail server directly.

mod account_security;
mod accounts;
#[cfg(target_os = "android")]
mod android;
mod app_passwords;
mod attach_index;
mod cleanup;
mod desktop_integration;
mod money;
mod shortcut;
mod system_accent;
mod titlebar;
#[cfg(any(target_os = "android", test))]
mod widget;
// Single-instance is registered in release builds only (see `run`); keep the
// crate linked in debug builds too.
#[cfg(debug_assertions)]
use tauri_plugin_single_instance as _;
mod actions;
mod attachments;
mod backdrop;
mod brand;
mod briefing;
mod browser;
mod calendar;
mod calendar_io;
mod compose;
mod contact_transfer;
mod contacts;
mod error;
mod everything;
mod files;
mod filters;
mod folders;
mod gravatar;
mod health;
mod invoices;
mod logo;
mod mail;
mod mailto;
mod mcp;
mod meetings;
mod notes;
mod notices;
mod notify;
mod offline;
mod open_with;
mod orders;
mod pdf;
mod pgp;
mod picked;
mod polls;
mod print;
mod receipts;
mod remote;
mod search;
mod settings;
mod settings_sync;
mod sharing;
mod smime;
mod spaces;
mod split;
mod team;
mod templates;
mod today;
mod transfer;
mod unified;
mod unsubscribe;
mod updates;
mod webmenu;
mod windows;

use std::sync::{Arc, Mutex};

use serde::Serialize;
use tauri::{AppHandle, Emitter, Manager, State, Url, WebviewUrl};
use tauri_plugin_dialog::DialogExt;
use tern_auth::KeyringStore;
use tern_core::{
    Account, ComposeKind, Draft, DraftAttachment, EmailView, Identity, Mailbox, Secret, ThreadPage,
};
use tern_store::{AccountsFile, Store};
use tern_sync::with_db;

use std::collections::HashMap;

use crate::accounts::{AccountInfo, AccountService, AppEvent, ConnStatus};
use crate::error::{CommandError, ErrorKind};

type CmdResult<T> = Result<T, CommandError>;

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct AppInfo {
    name: &'static str,
    version: &'static str,
}

/// Mail › Clean up: who fills the Inbox (all own accounts, or one).
#[tauri::command]
async fn inbox_senders(
    svc: State<'_, AccountService>,
    account: Option<String>,
) -> CmdResult<cleanup::CleanupList> {
    cleanup::senders(&svc, account).await
}

/// Clean up › Biggest: the biggest messages of every own account (or one).
#[tauri::command]
async fn largest_mail(
    svc: State<'_, AccountService>,
    account: Option<String>,
) -> CmdResult<cleanup::LargeList> {
    cleanup::largest(&svc, account).await
}

/// Remove big messages: to Trash, or for good when already there.
#[tauri::command]
async fn remove_large(
    svc: State<'_, AccountService>,
    account: String,
    items: Vec<cleanup::Removal>,
) -> CmdResult<u32> {
    cleanup::remove_large(&svc, &account, items).await
}

/// Archive (or delete) every Inbox message from a sender; returns how many.
#[tauri::command]
async fn clear_sender(
    svc: State<'_, AccountService>,
    account: String,
    address: String,
    delete: bool,
) -> CmdResult<u32> {
    cleanup::clear_sender(&svc, &account, &address, delete).await
}

/// Leave the mailing list a sender mails from (Clean up).
#[tauri::command]
async fn unsubscribe_sender(
    svc: State<'_, AccountService>,
    account: String,
    address: String,
) -> CmdResult<unsubscribe::Outcome> {
    cleanup::unsubscribe_sender(&svc, &account, &address).await
}

/// Settings › Accounts › Sign-in and security (Stalwart; the user's own).
#[tauri::command]
async fn security_overview(
    svc: State<'_, AccountService>,
    account: String,
) -> CmdResult<account_security::Security> {
    account_security::overview(&svc, &account).await
}

/// Returns whether Tern's own stored password was updated (and reconnected).
#[tauri::command]
async fn change_password(
    svc: State<'_, AccountService>,
    account: String,
    current: String,
    new: String,
) -> CmdResult<bool> {
    account_security::change_password(&svc, &account, Secret::new(current), Secret::new(new)).await
}

/// Deleted items the server keeps (Stalwart Enterprise).
#[tauri::command]
async fn archived_items(
    svc: State<'_, AccountService>,
    account: String,
) -> CmdResult<tern_jmap::Archive> {
    account_security::archived(&svc, &account).await
}

#[tauri::command]
async fn restore_archived(
    svc: State<'_, AccountService>,
    account: String,
    id: String,
) -> CmdResult<()> {
    account_security::restore_archived(&svc, &account, &id).await
}

#[tauri::command]
async fn revoke_grant(
    svc: State<'_, AccountService>,
    account: String,
    id: String,
) -> CmdResult<()> {
    account_security::revoke_grant(&svc, &account, &id).await
}

#[tauri::command]
async fn delete_passkey(
    svc: State<'_, AccountService>,
    account: String,
    id: String,
) -> CmdResult<()> {
    account_security::delete_passkey(&svc, &account, &id).await
}

/// Settings › Accounts › App passwords (Stalwart; the user's own).
#[tauri::command]
async fn list_app_passwords(
    svc: State<'_, AccountService>,
    account: String,
) -> CmdResult<Vec<tern_jmap::AppPassword>> {
    app_passwords::list(&svc, &account).await
}

#[tauri::command]
async fn create_app_password(
    svc: State<'_, AccountService>,
    account: String,
    description: String,
) -> CmdResult<app_passwords::CreatedAppPassword> {
    app_passwords::create(&svc, &account, &description).await
}

#[tauri::command]
async fn delete_app_password(
    svc: State<'_, AccountService>,
    account: String,
    id: String,
) -> CmdResult<()> {
    app_passwords::delete(&svc, &account, &id).await
}

/// The desktop's accent colour (`#rrggbb`), for the "Automatic" accent.
#[tauri::command]
async fn system_accent() -> Option<String> {
    tauri::async_runtime::spawn_blocking(system_accent::accent)
        .await
        .ok()
        .flatten()
}

/// Calendar quick add: "lunch with Carol friday 12:30" → title, local start/end, place.
#[derive(serde::Serialize)]
#[serde(rename_all = "camelCase")]
struct QuickEventView {
    title: String,
    start: String,
    end: String,
    all_day: bool,
    location: Option<String>,
}

/// Plain words in the search box ("from bob last week with pdf") as search
/// operators, read against the computer's local today; `None` = search as typed.
#[tauri::command]
fn interpret_search(text: String) -> Option<String> {
    tern_calendar::natural_search_now(&text)
}

#[tauri::command]
fn parse_quick_event(text: String) -> QuickEventView {
    let e = tern_calendar::parse_quick_event_now(&text);
    let (start, end) = e.times();
    QuickEventView {
        title: e.title,
        start,
        end,
        all_day: e.all_day,
        location: e.location,
    }
}

/// "Their morning" for Send later: the next 09:00 (weekdays) in the timezone of the
/// recipient's last email to us (its Date header). None when unknown or offline.
#[derive(serde::Serialize)]
#[serde(rename_all = "camelCase")]
struct TheirMorning {
    at: i64,
    offset_minutes: i32,
}

#[tauri::command]
async fn their_morning(
    svc: State<'_, AccountService>,
    account: String,
    address: String,
) -> CmdResult<Option<TheirMorning>> {
    let Some(engine) = svc.engine(&account) else {
        return Ok(None);
    };
    let Some(sent) = engine.server().last_sent_at(&address).await.ok().flatten() else {
        return Ok(None);
    };
    let Some(offset) = tern_calendar::utc_offset_minutes(&sent) else {
        return Ok(None);
    };
    let now = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or_default();
    Ok(
        tern_calendar::their_morning(now, offset).map(|at| TheirMorning {
            at,
            offset_minutes: offset,
        }),
    )
}

/// Statistics module: own accounts' Inbox and Sent, from the cache (nothing is sent anywhere).
#[tauri::command]
async fn mail_stats(svc: State<'_, AccountService>) -> CmdResult<tern_store::MailStats> {
    let now = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or_default();
    let weeks = tern_calendar::week_starts(now, 12);
    Ok(with_db(svc.db(), move |s| {
        let accounts: Vec<String> = s
            .accounts()?
            .into_iter()
            .filter(|a| a.shared_from.is_none())
            .map(|a| a.key.as_str().to_owned())
            .collect();
        s.mail_stats(&accounts, &weeks, now)
    })
    .await?)
}

/// Today's nudges: conversations from people waiting for an answer (2+ days) and
/// people who wrote three times this week, in own accounts, from the cache.
#[tauri::command]
async fn nudges(svc: State<'_, AccountService>) -> CmdResult<tern_store::Nudges> {
    let now = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or_default();
    Ok(with_db(svc.db(), move |s| {
        let accounts: Vec<String> = s
            .accounts()?
            .into_iter()
            .filter(|a| a.shared_from.is_none())
            .map(|a| a.key.as_str().to_owned())
            .collect();
        s.nudges(&accounts, now, 2)
    })
    .await?)
}

/// Flock: everyone you mail with from `from` to `until` (unix seconds), own accounts, cache only.
#[tauri::command]
async fn flock(
    svc: State<'_, AccountService>,
    from: i64,
    until: i64,
    space: Option<tern_core::Space>,
) -> CmdResult<tern_store::Flock> {
    let space = space.and_then(tern_core::Space::normalized);
    Ok(with_db(svc.db(), move |s| {
        let accounts: Vec<String> = s
            .accounts()?
            .into_iter()
            .filter(|a| a.shared_from.is_none())
            .map(|a| a.key.as_str().to_owned())
            .collect();
        s.flock(&accounts, from, until, 80, space.as_ref())
    })
    .await?)
}

/// The meeting companion: the people in a meeting and your mail with them (cache only).
#[tauri::command]
async fn meeting_context(
    svc: State<'_, AccountService>,
    account: String,
    event_id: String,
) -> CmdResult<meetings::MeetingContext> {
    meetings::context(&svc, &account, &event_id).await
}

/// "Running late" for a meeting: a note to everyone else, held for undo send.
#[derive(serde::Serialize)]
#[serde(rename_all = "camelCase")]
struct LateNote {
    account: String,
    sent: compose::SendResult,
    people: usize,
}

#[tauri::command]
async fn running_late(
    svc: State<'_, AccountService>,
    account: String,
    event_id: String,
    minutes: u32,
    dutch: bool,
) -> CmdResult<LateNote> {
    let (sent, people, account) =
        meetings::running_late(&svc, &account, &event_id, minutes.clamp(1, 120), dutch).await?;
    Ok(LateNote {
        account,
        sent,
        people,
    })
}

/// Spaces: everything about one client or project (cache only).
#[tauri::command]
async fn space_overview(
    svc: State<'_, AccountService>,
    space: tern_core::Space,
) -> CmdResult<spaces::SpaceOverview> {
    spaces::overview(&svc, space).await
}

/// A space's Pulse: activity per week and reply times both ways (cache only).
#[tauri::command]
async fn space_pulse(
    svc: State<'_, AccountService>,
    space: tern_core::Space,
) -> CmdResult<tern_store::SpacePulse> {
    spaces::pulse(&svc, space).await
}

/// Promises in mail with a space ("I'll send it Friday"), cache only.
#[tauri::command]
async fn space_promises(
    svc: State<'_, AccountService>,
    space: tern_core::Space,
) -> CmdResult<Vec<spaces::SpacePromise>> {
    spaces::promises(&svc, space).await
}

/// Snoozed mail waking up and scheduled mail going out in `[from, until)` (online).
#[tauri::command]
async fn coming_back(
    svc: State<'_, AccountService>,
    from: i64,
    until: i64,
) -> CmdResult<Vec<today::ComingBackRow>> {
    today::coming_back(&svc, from, until).await
}

/// Agreements in mail with a space ("as agreed, …"), cache only.
#[tauri::command]
async fn space_agreements(
    svc: State<'_, AccountService>,
    space: tern_core::Space,
) -> CmdResult<Vec<spaces::SpaceAgreement>> {
    spaces::agreements(&svc, space).await
}

/// Promises in all own mail (Today's promise keeper), cache only.
#[tauri::command]
async fn promises(svc: State<'_, AccountService>) -> CmdResult<Vec<spaces::SpacePromise>> {
    spaces::all_promises(&svc).await
}

/// A follow-up reminder in the calendar: sent mail Tern checks for a reply then.
#[derive(serde::Serialize)]
#[serde(rename_all = "camelCase")]
struct FollowUpDue {
    account: String,
    email_id: String,
    thread_id: String,
    subject: String,
    to: Vec<tern_core::Address>,
    at: i64,
}

/// Follow-up reminders of own accounts in `[from, until)` (unix seconds; cache).
#[tauri::command]
async fn follow_ups_due(
    svc: State<'_, AccountService>,
    from: i64,
    until: i64,
) -> CmdResult<Vec<FollowUpDue>> {
    let accounts = with_db(svc.db(), |s| s.accounts()).await?;
    let mut out = Vec::new();
    for a in accounts.into_iter().filter(|a| a.shared_from.is_none()) {
        let key = a.key.as_str().to_owned();
        let k = key.clone();
        let found = with_db(svc.db(), move |s| s.follow_ups_between(&k, from, until)).await?;
        out.extend(found.into_iter().map(|(e, at)| FollowUpDue {
            account: key.clone(),
            email_id: e.id,
            thread_id: e.thread_id,
            subject: e.subject,
            to: e.to,
            at,
        }));
    }
    out.sort_by_key(|f| f.at);
    Ok(out)
}

/// Spaces and people you wanted to keep in touch with, now due (Today).
#[tauri::command]
async fn keep_in_touch(svc: State<'_, AccountService>) -> CmdResult<Vec<spaces::TouchDue>> {
    spaces::keep_in_touch(&svc).await
}

/// The digest of a long conversation: open questions, promises, dates, newcomers.
#[tauri::command]
async fn thread_digest(
    svc: State<'_, AccountService>,
    account: String,
    thread_id: String,
) -> CmdResult<tern_calendar::Digest> {
    spaces::thread_digest(&svc, &account, &thread_id).await
}

/// Week in review (0 = this week so far, 1 = last week, …), cache only.
#[tauri::command]
async fn week_review(
    svc: State<'_, AccountService>,
    weeks_back: u32,
) -> CmdResult<spaces::WeekReview> {
    spaces::week_review(&svc, weeks_back).await
}

/// Reply coach: the questions and requests in the message being answered
/// (its subject, and its HTML as the composer got it).
#[tauri::command]
fn reply_asks(html: String, subject: String) -> Vec<tern_calendar::Ask> {
    if html.len() > 512 * 1024 {
        return Vec::new();
    }
    tern_calendar::asks_to_answer(&subject, &tern_render::html_to_text(&html), 8)
}

/// Smart reply drafts: what the open message asks (see `compose::message_asks`).
#[tauri::command]
async fn message_asks(
    svc: State<'_, AccountService>,
    account: String,
    email_id: String,
    thread_id: String,
    dutch: bool,
) -> CmdResult<compose::MessageAsks> {
    compose::message_asks(&svc, &account, &email_id, &thread_id, dutch).await
}

/// The inbox radar: what needs you, scored by urgency (cache only).
#[tauri::command]
async fn radar(svc: State<'_, AccountService>) -> CmdResult<Vec<spaces::Blip>> {
    spaces::radar(&svc).await
}

/// Welcome back: the inboxes since `since`, sorted into needs you / solved / FYI.
#[tauri::command]
async fn catch_up(svc: State<'_, AccountService>, since: i64) -> CmdResult<spaces::CatchUp> {
    spaces::catch_up(&svc, since).await
}

/// A space's handover pack in a folder the user picks (summary, contacts,
/// conversations, documents).
#[tauri::command]
async fn space_handover(
    app: AppHandle,
    svc: State<'_, AccountService>,
    space: tern_core::Space,
    summary: String,
    emails: Vec<(String, String)>,
    documents: Vec<transfer::HandoverDocument>,
) -> CmdResult<Option<transfer::HandoverResult>> {
    transfer::space_handover(app, &svc, space, summary, emails, documents).await
}

/// Domains you mail with a lot that could become a space.
#[tauri::command]
async fn space_suggestions(
    svc: State<'_, AccountService>,
    existing: Vec<tern_core::Space>,
) -> CmdResult<Vec<tern_store::SpaceSuggestion>> {
    spaces::suggestions(&svc, existing).await
}

/// AppImage desktop integration (Linux): status, add to / remove from the menu.
#[tauri::command]
fn desktop_integration() -> desktop_integration::IntegrationStatus {
    desktop_integration::status()
}

#[tauri::command]
fn integrate_desktop(add: bool) -> CmdResult<desktop_integration::IntegrationStatus> {
    let result = if add {
        desktop_integration::integrate()
    } else {
        desktop_integration::remove()
    };
    result.map_err(|e| CommandError::new(ErrorKind::Internal, format!("desktop integration: {e}")))
}

/// Windows that may call Tern's own commands: the main window and message /
/// compose windows. Print and PDF viewer windows (untrusted content) may not.
fn may_invoke(label: &str) -> bool {
    label == "main" || label.starts_with(windows::PREFIX)
}

/// Tern's commands, refused for every other window. Tauri checks app commands
/// against the capabilities only for pages it doesn't consider local, and it
/// counts the app's own URI schemes (`tern-print`, `tern-pdf`) as local; plugin
/// commands are checked against the capabilities regardless (and none matches
/// those windows).
fn guarded<R: tauri::Runtime>(
    handler: impl Fn(tauri::ipc::Invoke<R>) -> bool + Send + Sync + 'static,
) -> impl Fn(tauri::ipc::Invoke<R>) -> bool + Send + Sync + 'static {
    move |invoke| {
        if may_invoke(invoke.message.webview_ref().label()) {
            handler(invoke)
        } else {
            invoke
                .resolver
                .reject("this window can't use Tern's commands");
            true
        }
    }
}

/// Basic info about the app; also serves as a smoke test of the command bridge.
#[tauri::command]
fn app_info() -> AppInfo {
    AppInfo {
        name: tern_core::APP_NAME,
        version: tern_core::VERSION,
    }
}

/// All accounts in sidebar order, with colours, without connecting.
#[tauri::command]
async fn list_accounts(svc: State<'_, AccountService>) -> CmdResult<Vec<AccountInfo>> {
    svc.account_infos().await
}

#[tauri::command]
async fn set_account_color(
    svc: State<'_, AccountService>,
    account: String,
    color: String,
) -> CmdResult<()> {
    svc.set_color(&account, &color).await
}

#[tauri::command]
async fn set_account_order(svc: State<'_, AccountService>, accounts: Vec<String>) -> CmdResult<()> {
    svc.set_order(accounts).await
}

/// Sign in with username + (app) password. The password goes straight into a
/// `Secret` and from there only to the server and the keyring.
#[tauri::command]
async fn login_basic(
    svc: State<'_, AccountService>,
    server: String,
    username: String,
    password: String,
) -> CmdResult<Account> {
    svc.login_basic(&server, &username, Secret::new(password))
        .await
}

/// The JMAP server found for an email address (login screen).
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct FoundServer {
    server: String,
    host: String,
    via: tern_jmap::Via,
    /// Sign-in methods the domain announces (PACC), if it does.
    sign_in: Option<tern_jmap::SignIn>,
}

/// Look up the mail server of an email address (autoconfig, autodiscover, the
/// usual names; `tern_jmap::discover_server`). Nothing secret is sent; the UI
/// shows the result before the password goes anywhere.
#[tauri::command]
async fn discover_server(email: String) -> Option<FoundServer> {
    let found = tern_jmap::discover_server(&email).await?;
    Some(FoundServer {
        // host[:port], as shown on the login screen.
        host: found
            .server
            .as_str()
            .split_once("://")
            .map_or(found.server.host(), |(_, rest)| rest)
            .to_owned(),
        server: found.server.to_string(),
        via: found.via,
        sign_in: found.sign_in,
    })
}

/// Sign in through the system browser (OAuth / OpenID Connect). Resolves once
/// the user has finished in the browser (or after `cancel_login`).
#[tauri::command]
async fn login_oauth(
    svc: State<'_, AccountService>,
    server: String,
    provider: accounts::OAuthProvider,
) -> CmdResult<Account> {
    svc.login_oauth(&server, provider, browser::open).await
}

#[tauri::command]
fn cancel_login(svc: State<'_, AccountService>) {
    svc.cancel_login();
}

/// Start the background sessions (sync + push) of all accounts.
/// Returns at once; progress arrives as `tern-event`s.
#[tauri::command]
async fn start_accounts(svc: State<'_, AccountService>) -> CmdResult<Vec<AccountInfo>> {
    svc.start_all().await
}

/// Connection state per account key.
#[tauri::command]
fn connection_statuses(svc: State<'_, AccountService>) -> HashMap<String, ConnStatus> {
    svc.statuses()
}

/// Remove an account from this device.
#[tauri::command]
async fn logout(svc: State<'_, AccountService>, account: String) -> CmdResult<()> {
    svc.logout(&account).await
}

/// Mailboxes from the local cache.
#[tauri::command]
async fn list_mailboxes(
    svc: State<'_, AccountService>,
    account: String,
) -> CmdResult<Vec<Mailbox>> {
    let key = svc.require(&account).await?.key.as_str().to_owned();
    Ok(with_db(svc.db(), move |s| s.mailboxes(&key)).await?)
}

/// One page of the mailbox's thread list, newest first (from the cache).
#[tauri::command]
async fn list_threads(
    svc: State<'_, AccountService>,
    account: String,
    mailbox_id: String,
    position: u32,
    limit: u32,
    category: Option<tern_core::MailCategory>,
) -> CmdResult<ThreadPage> {
    let limit = limit.clamp(1, 200);
    match category {
        // One inbox tab (smart inbox split).
        Some(c) => split::list_threads(&svc, &account, &mailbox_id, c, position, limit).await,
        None => mail::list_threads(&svc, &account, &mailbox_id, position, limit).await,
    }
}

/// One page of "All inboxes", "Unread" or "Flagged" across all accounts.
#[tauri::command]
async fn list_unified(
    svc: State<'_, AccountService>,
    view: tern_store::UnifiedView,
    position: u32,
    limit: u32,
    category: Option<tern_core::MailCategory>,
) -> CmdResult<unified::UnifiedPage> {
    let limit = limit.clamp(1, 200);
    match category {
        // A tab of "All inboxes" (the other views aren't split).
        Some(c) if view == tern_store::UnifiedView::Inboxes => {
            split::list_unified(&svc, c, position, limit).await
        }
        _ => unified::list(&svc, view, position, limit).await,
    }
}

/// Conversations and unread ones per inbox tab, of a mailbox or (without
/// one) of all inboxes, from the cache.
#[tauri::command]
async fn category_counts(
    svc: State<'_, AccountService>,
    account: Option<String>,
    mailbox_id: Option<String>,
) -> CmdResult<tern_store::CategoryCounts> {
    let place = account.as_deref().zip(mailbox_id.as_deref());
    split::counts(&svc, place).await
}

/// Leave the mailing list an email came from (the UI asked the user first).
#[tauri::command]
async fn unsubscribe(
    svc: State<'_, AccountService>,
    account: String,
    email_id: String,
) -> CmdResult<unsubscribe::Outcome> {
    unsubscribe::unsubscribe(&svc, &account, &email_id).await
}

/// Search all accounts, merged by date.
#[tauri::command]
async fn search_all(
    svc: State<'_, AccountService>,
    query: String,
    position: u32,
    limit: u32,
) -> CmdResult<unified::UnifiedPage> {
    unified::search_all(&svc, &query, position, limit.clamp(1, 200)).await
}

/// All emails of a thread, oldest first, sanitized and ready to display.
#[tauri::command]
async fn get_thread(
    svc: State<'_, AccountService>,
    account: String,
    thread_id: String,
) -> CmdResult<Vec<EmailView>> {
    mail::load_thread(&svc, &account, &thread_id).await
}

/// Search mail: server when online (cached for later), local index offline.
#[tauri::command]
async fn search_mail(
    svc: State<'_, AccountService>,
    account: String,
    query: String,
    mailbox_id: Option<String>,
    position: u32,
    limit: u32,
) -> CmdResult<search::SearchResult> {
    search::search(
        &svc,
        &account,
        &query,
        mailbox_id,
        position,
        limit.clamp(1, 200),
    )
    .await
}

#[tauri::command]
async fn get_settings(svc: State<'_, AccountService>) -> CmdResult<tern_core::Settings> {
    settings::get(&svc).await
}

#[tauri::command]
async fn save_settings(
    app: AppHandle,
    svc: State<'_, AccountService>,
    settings: tern_core::Settings,
) -> CmdResult<tern_core::Settings> {
    let before = settings::get(&svc).await?;
    let saved = settings::save(&svc, settings).await?;
    notify::apply_settings(&app, &saved);
    titlebar::apply(&app, &saved);
    if before.language != saved.language {
        webmenu::apply_spelling(&app, &saved);
    }
    if before.compose_shortcut != saved.compose_shortcut {
        shortcut::apply(&app, &saved.compose_shortcut);
    }
    mcp::apply(&app, &saved);
    settings_sync::local_changed(&app, &before, &saved).await;
    // More days (or Wi-Fi only switched off): fetch what is now wanted.
    if saved.offline_days > before.offline_days
        || (before.offline_wifi_only && !saved.offline_wifi_only)
    {
        offline::start_all(&app).await;
    }
    Ok(saved)
}

/// AI assistants (Settings › System): listening, allowed and connected apps,
/// the activity log and how an app starts Tern's bridge.
#[tauri::command]
async fn ai_status(app: AppHandle) -> mcp::Status {
    mcp::status(&app).await
}

/// The user's answer to "<app> wants to use Tern".
#[tauri::command]
fn ai_answer(app: AppHandle, id: u64, allow: bool) {
    mcp::answer(&app, id, allow);
}

/// Take an app off the allowed list (it is asked again next time).
#[tauri::command]
async fn ai_forget(app: AppHandle, client: String) {
    mcp::forget_client(&app, &client).await;
}

/// Mail kept offline (Settings › Reading): emails with contents and bytes stored.
#[tauri::command]
async fn offline_status(svc: State<'_, AccountService>) -> CmdResult<(u64, u64)> {
    Ok(offline::stats(&svc).await)
}

/// Aurora background picture: pick (file dialog in Rust), get, remove.
#[tauri::command]
async fn pick_backdrop(app: AppHandle) -> CmdResult<Option<String>> {
    backdrop::pick(app).await
}

#[tauri::command]
async fn backdrop_image(app: AppHandle) -> CmdResult<Option<String>> {
    backdrop::get(app).await
}

#[tauri::command]
async fn remove_backdrop(app: AppHandle) -> CmdResult<()> {
    backdrop::remove(app).await
}

/// Save an identity's signature (synced to the server's Identity).
#[tauri::command]
async fn set_signature(
    svc: State<'_, AccountService>,
    account: String,
    identity_id: String,
    html: String,
) -> CmdResult<()> {
    settings::set_signature(&svc, &account, &identity_id, &html).await
}

#[tauri::command]
async fn allowed_senders(
    svc: State<'_, AccountService>,
    account: String,
) -> CmdResult<Vec<String>> {
    settings::allowed_senders(&svc, &account).await
}

#[tauri::command]
async fn remove_allowed_sender(
    svc: State<'_, AccountService>,
    account: String,
    sender: String,
) -> CmdResult<()> {
    settings::remove_allowed_sender(&svc, &account, &sender).await
}

/// The mail server's logo as a `data:` URL (None: none). From the cache; with
/// `refresh`, asks the server when the last check is a day old (online only).
#[tauri::command]
async fn account_logo(
    svc: State<'_, AccountService>,
    account: String,
    refresh: bool,
) -> CmdResult<Option<String>> {
    logo::account_logo(&svc, &account, refresh).await
}

/// The account's storage use and limit (None: no limit, or not known yet).
#[tauri::command]
async fn get_quota(
    svc: State<'_, AccountService>,
    account: String,
) -> CmdResult<Option<tern_jmap::Quota>> {
    Ok(svc.quota(&account).await)
}

// --- filters -------------------------------------------------------------------

/// Filters and out-of-office reply as stored on the server (online only).
#[tauri::command]
async fn get_filters(
    svc: State<'_, AccountService>,
    account: String,
) -> CmdResult<tern_jmap::FilterState> {
    filters::load(&svc, &account).await
}

/// Save filters and out-of-office reply; returns what the server now has.
#[tauri::command]
async fn save_filters(
    svc: State<'_, AccountService>,
    account: String,
    filters: tern_core::Filters,
) -> CmdResult<tern_jmap::FilterState> {
    filters::save_from_editor(&svc, &account, filters).await
}

/// Senders waiting in the Screener folder, one row each (cache, offline too).
#[tauri::command]
async fn screened_senders(
    svc: State<'_, AccountService>,
    account: String,
    mailbox_id: String,
) -> CmdResult<Vec<tern_store::ScreenedSender>> {
    filters::screened(&svc, &account, mailbox_id).await
}

/// Stalwart's blocked (Junk) and trusted (never Junk) senders.
#[tauri::command]
async fn sender_lists(
    svc: State<'_, AccountService>,
    account: String,
) -> CmdResult<filters::SenderLists> {
    filters::sender_lists(&svc, &account).await
}

#[tauri::command]
async fn add_sender(
    svc: State<'_, AccountService>,
    account: String,
    list: tern_jmap::SenderList,
    entry: String,
) -> CmdResult<filters::SenderLists> {
    filters::add_sender(&svc, &account, list, &entry).await
}

#[tauri::command]
async fn remove_sender(
    svc: State<'_, AccountService>,
    account: String,
    list: tern_jmap::SenderList,
    id: String,
) -> CmdResult<filters::SenderLists> {
    filters::remove_sender(&svc, &account, list, &id).await
}

/// Let a screened sender in (`allow`) or block them; moves their waiting mail.
#[tauri::command]
async fn screen_sender(
    svc: State<'_, AccountService>,
    account: String,
    address: String,
    allow: bool,
) -> CmdResult<tern_jmap::FilterState> {
    filters::screen_sender(&svc, &account, address, allow).await
}

/// Mail merge: send the draft to each To recipient on their own.
#[tauri::command]
async fn send_merge(
    svc: State<'_, AccountService>,
    account: String,
    id: String,
) -> CmdResult<compose::MergeResult> {
    compose::send_merge(&svc, &account, &id).await
}

/// Stop a held mail merge and reopen its draft.
#[tauri::command]
async fn undo_merge(
    svc: State<'_, AccountService>,
    account: String,
    token: String,
) -> CmdResult<tern_core::Draft> {
    compose::undo_merge(&svc, &account, &token).await
}

/// Contacts that are probably the same person (one account, or all).
#[tauri::command]
async fn contact_duplicates(
    svc: State<'_, AccountService>,
    account: Option<String>,
) -> CmdResult<Vec<contacts::DuplicateGroup>> {
    contacts::duplicates(&svc, account).await
}

/// Merge contacts into one (`keep`); the others are deleted.
#[tauri::command]
async fn merge_contacts(
    svc: State<'_, AccountService>,
    account: String,
    keep: String,
    others: Vec<String>,
) -> CmdResult<tern_core::Contact> {
    contacts::merge(&svc, &account, keep, others).await
}

/// Add an internal team note to a conversation (imported into its folder).
#[tauri::command]
async fn add_team_note(
    svc: State<'_, AccountService>,
    account: String,
    thread_id: String,
    mailbox_id: String,
    text: String,
) -> CmdResult<()> {
    team::add_note(&svc, &account, thread_id, mailbox_id, text).await
}

/// Orders, parcels and bookings found in recent mail (cached; refreshed in the background).
#[tauri::command]
async fn list_orders(app: AppHandle) -> CmdResult<Vec<orders::OrderRow>> {
    orders::list(&app).await
}

/// Collect invoices from the last `days` (then on as usual). Returns how many.
#[tauri::command]
async fn collect_invoices(app: AppHandle, account: String, days: i64) -> CmdResult<usize> {
    invoices::collect_earlier(&app, &account, days).await
}

/// Events, tasks and files matching `query` (the palette's "search everything").
#[tauri::command]
async fn search_everything(
    svc: State<'_, AccountService>,
    query: String,
    limit: usize,
) -> CmdResult<everything::Everything> {
    everything::search(&svc, query, limit).await
}

/// Conversation notes of one own account, or of all (`account` null).
#[tauri::command]
async fn list_notes(
    svc: State<'_, AccountService>,
    account: Option<String>,
) -> CmdResult<Vec<notes::NoteRow>> {
    notes::list(&svc, account).await
}

/// Save a conversation's note ("" deletes it).
#[tauri::command]
async fn save_note(
    app: AppHandle,
    account: String,
    thread_id: String,
    text: String,
    subject: String,
    email_id: String,
) -> CmdResult<()> {
    notes::save(&app, &account, thread_id, text, subject, email_id).await
}

/// The scheduling poll in a conversation and its answers so far (cache).
#[tauri::command]
async fn poll_results(
    svc: State<'_, AccountService>,
    account: String,
    thread_id: String,
) -> CmdResult<Option<polls::PollTally>> {
    polls::poll_results(&svc, &account, &thread_id).await
}

/// Free times from my calendars to propose in a mail (unix seconds).
#[tauri::command]
async fn propose_times(
    svc: State<'_, AccountService>,
    duration: i64,
    count: usize,
) -> CmdResult<Vec<i64>> {
    calendar_io::propose_times(&svc, duration, count).await
}

/// The account's masked addresses (`you+tag@…`; online only).
#[tauri::command]
async fn masked_addresses(
    svc: State<'_, AccountService>,
    account: String,
) -> CmdResult<filters::MaskedList> {
    filters::masked(&svc, &account).await
}

/// Stalwart's own masked addresses (made by the server).
#[tauri::command]
async fn server_masked(
    svc: State<'_, AccountService>,
    account: String,
) -> CmdResult<Vec<tern_jmap::MaskedEmail>> {
    filters::server_masked(&svc, &account).await
}

#[tauri::command]
async fn create_server_masked(
    svc: State<'_, AccountService>,
    account: String,
    description: String,
) -> CmdResult<tern_jmap::MaskedEmail> {
    filters::create_server_masked(&svc, &account, &description).await
}

#[tauri::command]
async fn update_server_masked(
    svc: State<'_, AccountService>,
    account: String,
    id: String,
    enabled: Option<bool>,
    remove: bool,
) -> CmdResult<Vec<tern_jmap::MaskedEmail>> {
    filters::update_server_masked(&svc, &account, &id, enabled, remove).await
}

/// A new masked address for `note` (what it's for).
#[tauri::command]
async fn create_masked(
    svc: State<'_, AccountService>,
    account: String,
    note: String,
) -> CmdResult<filters::MaskedList> {
    filters::create_masked(&svc, &account, note).await
}

/// Switch a masked address off/on, change its note, or remove it.
#[tauri::command]
async fn update_masked(
    svc: State<'_, AccountService>,
    account: String,
    tag: String,
    blocked: Option<bool>,
    note: Option<String>,
    remove: bool,
) -> CmdResult<filters::MaskedList> {
    filters::update_masked(&svc, &account, tag, blocked, note, remove).await
}

/// "Always move / mark read / delete mail from {address}": adds a filter rule
/// (online only); `apply_existing` also acts on their mail already here.
#[tauri::command]
async fn rule_from_sender(
    svc: State<'_, AccountService>,
    account: String,
    address: String,
    name: String,
    action: tern_core::FilterAction,
    apply_existing: bool,
) -> CmdResult<filters::SenderRuleResult> {
    filters::rule_from_sender(&svc, &account, address, name, action, apply_existing).await
}

// --- calendar ------------------------------------------------------------------

/// All accounts' calendars.
#[tauri::command]
async fn list_calendars(svc: State<'_, AccountService>) -> CmdResult<Vec<calendar::CalendarRow>> {
    calendar::calendars(&svc).await
}

/// Event instances in [from, to) (unix seconds), all accounts, from the cache.
#[tauri::command]
async fn list_occurrences(
    svc: State<'_, AccountService>,
    from: i64,
    to: i64,
) -> CmdResult<Vec<calendar::OccurrenceRow>> {
    calendar::occurrences(&svc, from, to).await
}

/// Contacts' birthdays in a range (the computed "Birthdays" calendar).
#[tauri::command]
async fn list_birthdays(
    svc: State<'_, AccountService>,
    from: i64,
    to: i64,
) -> CmdResult<Vec<calendar::BirthdayRow>> {
    calendar::birthdays(&svc, from, to).await
}

#[tauri::command]
async fn get_event(
    svc: State<'_, AccountService>,
    account: String,
    id: String,
) -> CmdResult<Option<tern_calendar::Event>> {
    calendar::get(&svc, &account, &id).await
}

/// Create or change an event (`recurrenceId`: only that instance).
#[tauri::command]
async fn save_event(
    svc: State<'_, AccountService>,
    account: String,
    event: tern_calendar::Event,
    recurrence_id: Option<String>,
    notify: bool,
) -> CmdResult<String> {
    calendar::save(&svc, &account, event, recurrence_id, notify).await
}

#[tauri::command]
async fn delete_event(
    svc: State<'_, AccountService>,
    account: String,
    id: String,
    recurrence_id: Option<String>,
    notify: bool,
) -> CmdResult<()> {
    calendar::delete(&svc, &account, &id, recurrence_id, notify).await
}

/// Accept / maybe / decline an invitation in my calendar.
#[tauri::command]
async fn respond_event(
    svc: State<'_, AccountService>,
    account: String,
    id: String,
    status: tern_calendar::ParticipationStatus,
) -> CmdResult<()> {
    calendar::respond(&svc, &account, &id, status).await
}

/// What an invitation attached to a mail is about.
#[tauri::command]
async fn read_invitation(
    svc: State<'_, AccountService>,
    account: String,
    blob_id: String,
) -> CmdResult<calendar::Invitation> {
    calendar::invitation(&svc, &account, &blob_id).await
}

#[tauri::command]
async fn answer_invitation(
    svc: State<'_, AccountService>,
    account: String,
    blob_id: String,
    status: tern_calendar::ParticipationStatus,
) -> CmdResult<()> {
    calendar::answer_invitation(&svc, &account, &blob_id, status).await
}

// --- calendar files, subscriptions, free/busy (calendar_io.rs) -----------------

#[tauri::command]
async fn pick_calendar_file(app: AppHandle) -> CmdResult<Option<calendar_io::PickedFile>> {
    calendar_io::pick_file(app).await
}

#[tauri::command]
async fn import_calendar_file(
    svc: State<'_, AccountService>,
    account: String,
    calendar_id: String,
    token: String,
) -> CmdResult<tern_calendar::ImportSummary> {
    calendar_io::import(&svc, &account, &calendar_id, &token).await
}

#[tauri::command]
async fn export_calendar(
    app: AppHandle,
    svc: State<'_, AccountService>,
    account: String,
    calendar_id: String,
) -> CmdResult<Option<String>> {
    calendar_io::export(app, &svc, &account, &calendar_id).await
}

#[tauri::command]
async fn subscribe_calendar(
    svc: State<'_, AccountService>,
    account: String,
    url: String,
    name: Option<String>,
    color: Option<String>,
) -> CmdResult<calendar_io::Subscribed> {
    calendar_io::subscribe(&svc, &account, &url, name, color).await
}

#[tauri::command]
async fn refresh_subscription(
    svc: State<'_, AccountService>,
    account: String,
    calendar_id: String,
) -> CmdResult<tern_calendar::ImportSummary> {
    calendar_io::refresh(&svc, &account, &calendar_id).await
}

#[tauri::command]
async fn unsubscribe_calendar(
    svc: State<'_, AccountService>,
    account: String,
    calendar_id: String,
) -> CmdResult<()> {
    calendar_io::unsubscribe(&svc, &account, &calendar_id).await
}

#[tauri::command]
#[allow(clippy::too_many_arguments)]
async fn calendar_availability(
    svc: State<'_, AccountService>,
    account: String,
    attendees: Vec<String>,
    from: i64,
    to: i64,
    start: i64,
    duration: i64,
) -> CmdResult<calendar_io::Availability> {
    calendar_io::availability(&svc, &account, attendees, from, to, start, duration).await
}

/// Refresh subscribed calendars that are due (every 12 h; checked every 10 min).
fn run_feed_refresh(app: AppHandle) {
    tauri::async_runtime::spawn(async move {
        tokio::time::sleep(std::time::Duration::from_secs(60)).await;
        loop {
            calendar_io::refresh_due(&app.state::<AccountService>()).await;
            tokio::time::sleep(std::time::Duration::from_secs(600)).await;
        }
    });
}

/// Show due event reminders as desktop notifications (checked every 30 s).
/// Add or remove the mail others share with each account as its session finds it.
fn run_shared_discovery(app: AppHandle) {
    let Some(mut found) = app.state::<AccountService>().take_discoveries() else {
        return;
    };
    let again = app.clone();
    tauri::async_runtime::spawn(async move {
        while let Some((parent, shared)) = found.recv().await {
            let svc = app.state::<AccountService>();
            if let Err(e) = svc.update_shared(&parent, shared).await {
                eprintln!("shared mail: {}", e.message);
            }
        }
    });
    // Sharing changes while connected: look again now and then. Share and
    // calendar notifications are checked first, so a new share's account shows
    // up right after its notification.
    tauri::async_runtime::spawn(async move {
        tokio::time::sleep(std::time::Duration::from_secs(20)).await;
        loop {
            notices::check(&again).await;
            let svc = again.state::<AccountService>();
            if let Err(e) = svc.rediscover_shared().await {
                eprintln!("shared mail: {}", e.message);
            }
            tokio::time::sleep(std::time::Duration::from_secs(120)).await;
        }
    });
}

fn run_reminders(app: AppHandle) {
    use tauri_plugin_notification::NotificationExt;
    tauri::async_runtime::spawn(async move {
        loop {
            tokio::time::sleep(std::time::Duration::from_secs(30)).await;
            let now = std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .map(|d| d.as_secs() as i64)
                .unwrap_or_default();
            let svc = app.state::<AccountService>();
            let Ok(due) = calendar::due_reminders(&svc, now).await else {
                continue;
            };
            for r in due {
                let _ = notify::styled(app.notification().builder().title(r.title), r.body).show();
            }
        }
    });
}

// --- files ---------------------------------------------------------------------

/// A folder's contents (None: the top level), from the cache.
#[tauri::command]
async fn list_files(
    svc: State<'_, AccountService>,
    account: String,
    parent: Option<String>,
) -> CmdResult<files::FolderView> {
    files::list(&svc, &account, parent).await
}

/// Every folder with its path (for move / save pickers).
#[tauri::command]
async fn list_file_folders(
    svc: State<'_, AccountService>,
    account: String,
) -> CmdResult<Vec<files::FolderChoice>> {
    files::folders(&svc, &account).await
}

#[tauri::command]
async fn create_file_folder(
    svc: State<'_, AccountService>,
    account: String,
    parent: Option<String>,
    name: String,
) -> CmdResult<String> {
    files::create_folder(&svc, &account, parent, &name).await
}

/// Pick files (dialog in Rust) and upload them into `parent`.
#[tauri::command]
async fn upload_files(
    app: AppHandle,
    svc: State<'_, AccountService>,
    account: String,
    parent: Option<String>,
) -> CmdResult<Vec<String>> {
    files::upload_picked(app, &svc, &account, parent).await
}

/// Upload dropped files (bytes from the UI).
#[tauri::command]
async fn upload_file_bytes(
    svc: State<'_, AccountService>,
    account: String,
    parent: Option<String>,
    name: String,
    data: Vec<u8>,
) -> CmdResult<String> {
    files::upload_bytes(&svc, &account, parent, &name, data).await
}

#[tauri::command]
async fn rename_file(
    svc: State<'_, AccountService>,
    account: String,
    id: String,
    name: String,
) -> CmdResult<()> {
    files::rename(&svc, &account, &id, &name).await
}

#[tauri::command]
async fn move_files(
    svc: State<'_, AccountService>,
    account: String,
    ids: Vec<String>,
    parent: Option<String>,
) -> CmdResult<()> {
    files::move_to(&svc, &account, &ids, parent).await
}

/// Delete for good (there's no trash for files).
#[tauri::command]
async fn delete_files(
    svc: State<'_, AccountService>,
    account: String,
    ids: Vec<String>,
) -> CmdResult<()> {
    files::delete(&svc, &account, &ids).await
}

#[tauri::command]
async fn download_file(
    app: AppHandle,
    svc: State<'_, AccountService>,
    account: String,
    id: String,
) -> CmdResult<Option<String>> {
    files::download(app, &svc, &account, &id).await
}

/// In-app preview of images and text (nothing is executed or opened outside).
#[tauri::command]
async fn preview_file(
    svc: State<'_, AccountService>,
    account: String,
    id: String,
) -> CmdResult<files::Preview> {
    files::preview(&svc, &account, &id).await
}

/// The attachments view: cached attachments matching the search box and
/// type chip (`account` None = all accounts), refreshed from the servers.
#[tauri::command]
async fn list_attachments(
    svc: State<'_, AccountService>,
    account: Option<String>,
    query: String,
    kind: Option<String>,
    position: u32,
    limit: u32,
) -> CmdResult<attachments::AttachmentList> {
    attachments::list(&svc, account, &query, kind, position, limit.min(200)).await
}

/// A card's thumbnail: small raster image attachments only (sniffed `data:` URL).
#[tauri::command]
async fn attachment_thumbnail(
    svc: State<'_, AccountService>,
    account: String,
    blob_id: String,
    media_type: String,
    size: u64,
) -> CmdResult<Option<String>> {
    Ok(attachments::thumbnail(&svc, &account, &blob_id, &media_type, size).await)
}

/// An image attachment for the reader's gallery (raster, ≤ 10 MB, as a `data:` URL).
/// Android "Open with…": the attachment in the app's cache; returns its path for
/// `TernAndroid.openFile`.
#[tauri::command]
async fn open_attachment(
    app: AppHandle,
    svc: State<'_, AccountService>,
    account: String,
    blob_id: String,
    name: Option<String>,
    media_type: String,
) -> CmdResult<String> {
    open_with::prepare(&app, &svc, &account, &blob_id, name.as_deref(), &media_type).await
}

#[tauri::command]
async fn gallery_image(
    svc: State<'_, AccountService>,
    account: String,
    blob_id: String,
    media_type: String,
    size: u64,
) -> CmdResult<Option<String>> {
    Ok(attachments::gallery_image(&svc, &account, &blob_id, &media_type, size).await)
}

/// Quick look at a mail attachment (image, text, office document's text).
#[tauri::command]
async fn attachment_preview(
    svc: State<'_, AccountService>,
    account: String,
    blob_id: String,
    name: Option<String>,
    media_type: String,
    size: u64,
) -> CmdResult<files::Preview> {
    attachments::preview(&svc, &account, &blob_id, name.as_deref(), &media_type, size).await
}

/// Save a mail attachment into Files (reuses its blob on the server).
#[tauri::command]
async fn save_attachment_to_files(
    svc: State<'_, AccountService>,
    account: String,
    blob_id: String,
    name: Option<String>,
    media_type: String,
    parent: Option<String>,
) -> CmdResult<String> {
    files::save_attachment(
        &svc,
        &account,
        &blob_id,
        name.as_deref(),
        &media_type,
        parent,
    )
    .await
}

/// Attach files from Files to a draft.
#[tauri::command]
async fn attach_from_files(
    svc: State<'_, AccountService>,
    account: String,
    draft_id: String,
    files_account: String,
    ids: Vec<String>,
) -> CmdResult<Vec<DraftAttachment>> {
    files::attach(&svc, &account, &draft_id, &files_account, &ids).await
}

// --- contacts ------------------------------------------------------------------

#[tauri::command]
async fn list_address_books(
    svc: State<'_, AccountService>,
    account: String,
) -> CmdResult<Vec<tern_core::AddressBook>> {
    contacts::address_books(&svc, &account).await
}

/// Contacts by name; `account`/`address_book` narrow it down, `query` filters
/// on name and address.
#[tauri::command]
async fn list_contacts(
    svc: State<'_, AccountService>,
    account: Option<String>,
    address_book: Option<String>,
    query: String,
    limit: u32,
) -> CmdResult<Vec<contacts::ContactRow>> {
    contacts::list(&svc, account, address_book, query, limit.clamp(1, 5000)).await
}

#[tauri::command]
async fn get_contact(
    svc: State<'_, AccountService>,
    account: String,
    id: String,
) -> CmdResult<Option<tern_core::Contact>> {
    contacts::get(&svc, &account, &id).await
}

/// Save a new or edited contact (locally first; synced in the background).
#[tauri::command]
async fn save_contact(
    svc: State<'_, AccountService>,
    account: String,
    contact: tern_core::Contact,
) -> CmdResult<tern_core::Contact> {
    contacts::save(&svc, &account, contact).await
}

#[tauri::command]
async fn delete_contact(
    svc: State<'_, AccountService>,
    account: String,
    id: String,
) -> CmdResult<()> {
    contacts::delete(&svc, &account, &id).await
}

/// "Add to contacts" for a sender or recipient.
#[tauri::command]
async fn add_to_contacts(
    svc: State<'_, AccountService>,
    account: String,
    name: Option<String>,
    email: String,
) -> CmdResult<tern_core::Contact> {
    contacts::add_person(&svc, &account, name, &email).await
}

/// Recipient suggestions (contacts and people written to), all accounts.
#[tauri::command]
async fn suggest_addresses(
    svc: State<'_, AccountService>,
    query: String,
    limit: u32,
) -> CmdResult<Vec<tern_store::Suggestion>> {
    contacts::suggest(&svc, query, limit.clamp(1, 50)).await
}

/// Which of these addresses are contacts.
#[tauri::command]
async fn find_people(
    svc: State<'_, AccountService>,
    addresses: Vec<String>,
) -> CmdResult<Vec<contacts::Person>> {
    contacts::people(&svc, addresses).await
}

/// Gravatar pictures (opt-in) for these addresses, from the cache; missing
/// ones are fetched in the background (`AvatarsChanged` follows).
#[tauri::command]
async fn gravatars(
    svc: State<'_, AccountService>,
    addresses: Vec<String>,
) -> CmdResult<std::collections::HashMap<String, String>> {
    gravatar::lookup(&svc, addresses).await
}

/// Verified brand logos (BIMI, opt-in) for these From domains, from the cache;
/// missing ones are looked up in the background (`AvatarsChanged` follows).
#[tauri::command]
async fn brand_logos(
    svc: State<'_, AccountService>,
    domains: Vec<String>,
) -> CmdResult<std::collections::HashMap<String, String>> {
    brand::lookup(&svc, domains).await
}

/// A contact's photo as a checked `data:` URL.
#[tauri::command]
async fn contact_photo(
    svc: State<'_, AccountService>,
    account: String,
    id: String,
) -> CmdResult<Option<String>> {
    contacts::photo(&svc, &account, &id).await
}

/// Contact groups (of one account, or all).
#[tauri::command]
async fn list_contact_groups(
    svc: State<'_, AccountService>,
    account: Option<String>,
) -> CmdResult<Vec<contacts::ContactRow>> {
    contact_transfer::groups(&svc, account).await
}

/// A group's members (cached contacts) and how many are unknown here.
#[tauri::command]
async fn contact_group_members(
    svc: State<'_, AccountService>,
    account: String,
    id: String,
) -> CmdResult<contact_transfer::GroupMembers> {
    contact_transfer::group_members(&svc, &account, &id).await
}

/// "Import contacts…": pick a .vcf and preview it (None: cancelled).
#[tauri::command]
async fn import_contacts_open(
    app: AppHandle,
    svc: State<'_, AccountService>,
    account: String,
) -> CmdResult<Option<contact_transfer::ImportPreview>> {
    contact_transfer::import_open(app, &svc, &account).await
}

/// Import the previewed cards with these choices for duplicates.
#[tauri::command]
async fn import_contacts_run(
    svc: State<'_, AccountService>,
    account: String,
    address_book: String,
    choices: Vec<contact_transfer::ImportChoice>,
) -> CmdResult<contact_transfer::ImportSummary> {
    contact_transfer::import_run(&svc, &account, &address_book, choices).await
}

/// "Export contacts…" (all, one account's, or one group) as vCard 4.0.
#[tauri::command]
async fn export_contacts(
    app: AppHandle,
    svc: State<'_, AccountService>,
    account: Option<String>,
    group: Option<String>,
) -> CmdResult<Option<String>> {
    contact_transfer::export(app, &svc, account, group).await
}

/// Throw away the local copy of the mail and sync it again.
#[tauri::command]
async fn reset_cache(svc: State<'_, AccountService>, account: String) -> CmdResult<()> {
    svc.reset_cache(&account).await
}

/// Allow remote images for one message, or (with `sender`) for everything from that sender.
#[tauri::command]
async fn allow_remote_content(
    svc: State<'_, AccountService>,
    account: String,
    email_id: String,
    sender: Option<String>,
) -> CmdResult<()> {
    mail::allow_remote(&svc, &account, &email_id, sender.as_deref()).await
}

/// New mail folder below `parent` (None = top level); online only.
#[tauri::command]
async fn create_mailbox(
    svc: State<'_, AccountService>,
    account: String,
    parent: Option<String>,
    name: String,
) -> CmdResult<String> {
    folders::create(&svc, &account, parent, &name).await
}

#[tauri::command]
async fn rename_mailbox(
    svc: State<'_, AccountService>,
    account: String,
    mailbox_id: String,
    name: String,
) -> CmdResult<()> {
    folders::rename(&svc, &account, &mailbox_id, &name).await
}

/// Delete a folder with its subfolders and the mail in them; online only.
#[tauri::command]
async fn delete_mailbox(
    svc: State<'_, AccountService>,
    account: String,
    mailbox_id: String,
) -> CmdResult<()> {
    folders::delete(&svc, &account, &mailbox_id).await
}

/// Mark every message in a folder as read (queued; works offline for cached mail).
#[tauri::command]
async fn mark_mailbox_read(
    svc: State<'_, AccountService>,
    account: String,
    mailbox_id: String,
) -> CmdResult<()> {
    folders::mark_read(&svc, &account, &mailbox_id).await
}

/// Mark read/unread, flag, move, archive or delete threads. Applied to the
/// cache at once and queued for the server (works offline).
#[tauri::command]
async fn email_action(
    svc: State<'_, AccountService>,
    account: String,
    action: actions::Action,
    email_ids: Option<Vec<String>>,
) -> CmdResult<Option<u64>> {
    actions::perform(&svc, &account, action, email_ids).await
}

/// Undo an archive / delete / move / snooze (`token` from `email_action`).
#[tauri::command]
async fn undo_action(svc: State<'_, AccountService>, account: String, token: u64) -> CmdResult<()> {
    actions::undo(&svc, &account, token).await
}

/// Sync every account now (instead of waiting for push or the periodic sync).
#[tauri::command]
async fn sync_now(svc: State<'_, AccountService>) -> CmdResult<()> {
    svc.kick_all().await;
    Ok(())
}

/// Number of actions not yet confirmed by the server.
#[tauri::command]
async fn pending_actions(svc: State<'_, AccountService>) -> CmdResult<HashMap<String, u32>> {
    svc.pending_counts().await
}

// --- writing mail ---------------------------------------------------------------

#[tauri::command]
async fn save_identity(
    svc: State<'_, AccountService>,
    account: String,
    identity: tern_jmap::IdentityEdit,
) -> CmdResult<Vec<tern_core::Identity>> {
    compose::save_identity(&svc, &account, identity).await
}

#[tauri::command]
async fn delete_identity(
    svc: State<'_, AccountService>,
    account: String,
    id: String,
) -> CmdResult<Vec<tern_core::Identity>> {
    compose::delete_identity(&svc, &account, &id).await
}

#[tauri::command]
async fn list_identities(
    svc: State<'_, AccountService>,
    account: String,
) -> CmdResult<Vec<Identity>> {
    compose::identities(&svc, &account).await
}

/// Start a draft: blank, or a reply/reply-all/forward of `email_id`.
#[tauri::command]
async fn new_draft(
    svc: State<'_, AccountService>,
    account: String,
    kind: Option<ComposeKind>,
    email_id: Option<String>,
    thread_id: Option<String>,
) -> CmdResult<compose::NewDraft> {
    compose::new_draft(&svc, &account, kind, email_id, thread_id).await
}

/// Save locally (sanitized); synced to the server's Drafts in the background.
#[tauri::command]
async fn save_draft(
    svc: State<'_, AccountService>,
    account: String,
    draft: Draft,
) -> CmdResult<Draft> {
    compose::save_draft(&svc, &account, draft).await
}

/// The sending address changed to another account: move the draft there.
#[tauri::command]
async fn move_draft(
    svc: State<'_, AccountService>,
    from: String,
    to: String,
    draft: Draft,
) -> CmdResult<Draft> {
    compose::move_draft(&svc, &from, &to, draft).await
}

#[tauri::command]
async fn list_drafts(svc: State<'_, AccountService>, account: String) -> CmdResult<Vec<Draft>> {
    compose::list_drafts(&svc, &account).await
}

#[tauri::command]
async fn get_draft(
    svc: State<'_, AccountService>,
    account: String,
    id: String,
) -> CmdResult<Option<Draft>> {
    compose::get_draft(&svc, &account, &id).await
}

#[tauri::command]
async fn discard_draft(
    svc: State<'_, AccountService>,
    account: String,
    id: String,
) -> CmdResult<()> {
    compose::discard_draft(&svc, &account, &id).await
}

/// Send now (online only); the draft is removed on success.
#[tauri::command]
async fn send_draft(
    svc: State<'_, AccountService>,
    account: String,
    id: String,
    send_at: Option<i64>,
) -> CmdResult<compose::SendResult> {
    compose::send_draft(&svc, &account, &id, send_at).await
}

#[tauri::command]
async fn cancel_send(
    svc: State<'_, AccountService>,
    account: String,
    email_id: String,
    thread_id: String,
    submission_id: Option<String>,
) -> CmdResult<Draft> {
    compose::cancel_send(
        &svc,
        &account,
        &email_id,
        &thread_id,
        submission_id.as_deref(),
    )
    .await
}

#[tauri::command]
async fn answer_receipt(
    svc: State<'_, AccountService>,
    account: String,
    email_id: String,
    send: bool,
) -> CmdResult<()> {
    receipts::answer(&svc, &account, &email_id, send).await
}

#[tauri::command]
async fn list_templates(
    svc: State<'_, AccountService>,
    account: String,
) -> CmdResult<Vec<tern_core::Template>> {
    templates::list(&svc, &account).await
}

#[tauri::command]
async fn save_template(
    svc: State<'_, AccountService>,
    account: String,
    name: String,
    html: String,
) -> CmdResult<tern_core::Template> {
    templates::save(&svc, &account, &name, &html).await
}

#[tauri::command]
async fn delete_template(
    svc: State<'_, AccountService>,
    account: String,
    id: String,
) -> CmdResult<()> {
    templates::delete(&svc, &account, &id).await
}

#[tauri::command]
async fn read_receipt(
    svc: State<'_, AccountService>,
    account: String,
    email_id: String,
) -> CmdResult<Option<tern_jmap::Receipt>> {
    receipts::read(&svc, &account, &email_id).await
}

#[tauri::command]
async fn list_tasks(svc: State<'_, AccountService>) -> CmdResult<Vec<calendar::TaskRow>> {
    calendar::tasks(&svc).await
}

#[tauri::command]
async fn save_task(
    svc: State<'_, AccountService>,
    account: String,
    task: tern_calendar::Task,
) -> CmdResult<String> {
    calendar::save_task(&svc, &account, task).await
}

#[tauri::command]
async fn delete_task(svc: State<'_, AccountService>, account: String, id: String) -> CmdResult<()> {
    calendar::delete_task(&svc, &account, &id).await
}

#[tauri::command]
async fn list_shares(
    svc: State<'_, AccountService>,
    account: String,
    kind: tern_jmap::ShareKind,
    mailbox_id: String,
) -> CmdResult<Vec<tern_jmap::Share>> {
    sharing::list(&svc, &account, kind, &mailbox_id).await
}

#[tauri::command]
async fn share_folder(
    svc: State<'_, AccountService>,
    account: String,
    kind: tern_jmap::ShareKind,
    mailbox_id: String,
    email: String,
    access: tern_jmap::Access,
) -> CmdResult<Vec<tern_jmap::Share>> {
    sharing::add(&svc, &account, kind, &mailbox_id, &email, access).await
}

#[tauri::command]
async fn set_share(
    svc: State<'_, AccountService>,
    account: String,
    kind: tern_jmap::ShareKind,
    mailbox_id: String,
    principal_id: String,
    access: Option<tern_jmap::Access>,
) -> CmdResult<Vec<tern_jmap::Share>> {
    sharing::set(&svc, &account, kind, &mailbox_id, &principal_id, access).await
}

#[tauri::command]
async fn scheduled_send(
    svc: State<'_, AccountService>,
    account: String,
    email_id: String,
) -> CmdResult<Option<i64>> {
    compose::scheduled_send(&svc, &account, &email_id).await
}

#[tauri::command]
async fn edit_server_draft(
    svc: State<'_, AccountService>,
    account: String,
    email_id: String,
    thread_id: String,
) -> CmdResult<Draft> {
    compose::edit_server_draft(&svc, &account, &email_id, &thread_id).await
}

/// Where a search matched inside attachments of these emails (search results);
/// reads the attachments of emails not read yet first (online).
#[tauri::command]
async fn attachment_hits(
    svc: State<'_, AccountService>,
    account: String,
    email_ids: Vec<String>,
    query: String,
) -> CmdResult<Vec<tern_store::AttachmentHit>> {
    attach_index::hits(&svc, &account, email_ids, &query).await
}

/// Bills to pay and contracts that renew, from the cache (works offline).
#[tauri::command]
async fn money(svc: State<'_, AccountService>) -> CmdResult<money::Money> {
    money::money(&svc).await
}

/// Like `money`, after fetching and reading candidates not on this device yet.
#[tauri::command]
async fn money_refresh(svc: State<'_, AccountService>) -> CmdResult<money::Money> {
    money::refresh(&svc).await
}

/// A sent message again as a new draft to `to` only (a bounce's recipients).
#[tauri::command]
async fn resend_draft(
    svc: State<'_, AccountService>,
    account: String,
    email_id: String,
    thread_id: String,
    to: Vec<tern_core::Address>,
) -> CmdResult<Draft> {
    compose::resend_draft(&svc, &account, &email_id, &thread_id, to).await
}

/// Likely typos in recipients ("gmial.com"): (address, fixed address). People
/// written to before or in contacts are never questioned.
#[tauri::command]
async fn check_addresses(
    svc: State<'_, AccountService>,
    addresses: Vec<String>,
) -> CmdResult<Vec<(String, String)>> {
    let fixes: Vec<(String, String)> = addresses
        .iter()
        .filter_map(|a| tern_core::fix_address(a).map(|f| (a.clone(), f)))
        .collect();
    if fixes.is_empty() {
        return Ok(fixes);
    }
    let asked: Vec<String> = fixes.iter().map(|(a, _)| a.clone()).collect();
    let known = with_db(svc.db(), move |s| s.gravatar_eligible(&asked))
        .await
        .unwrap_or_default();
    Ok(fixes
        .into_iter()
        .filter(|(a, _)| !known.iter().any(|k| k.eq_ignore_ascii_case(a.trim())))
        .collect())
}

/// Files shared from another app (Android) go into the draft.
#[tauri::command]
async fn attach_shared(
    svc: State<'_, AccountService>,
    files: State<'_, mailto::SharedFiles>,
    account: String,
    draft_id: String,
) -> CmdResult<Vec<tern_core::DraftAttachment>> {
    let shared = files.take().into_iter().map(picked::Picked::Uri).collect();
    compose::store_files(&svc, &account, &draft_id, shared).await
}

/// File dialog in Rust; the bytes are stored with the draft.
#[tauri::command]
async fn add_attachments(
    app: AppHandle,
    svc: State<'_, AccountService>,
    account: String,
    draft_id: String,
) -> CmdResult<Vec<DraftAttachment>> {
    compose::add_attachments(app, &svc, &account, &draft_id).await
}

#[tauri::command]
async fn remove_attachment(
    svc: State<'_, AccountService>,
    account: String,
    draft_id: String,
    attachment_id: String,
) -> CmdResult<()> {
    compose::remove_attachment(&svc, &account, &draft_id, &attachment_id).await
}

/// Image picker for the body; returns a `data:` URL (or null if cancelled).
#[tauri::command]
async fn pick_inline_image(app: AppHandle) -> CmdResult<Option<String>> {
    compose::pick_inline_image(app).await
}

/// Pasted/dropped image bytes → checked `data:` URL.
#[tauri::command]
fn image_data_url(data: Vec<u8>) -> CmdResult<String> {
    compose::image_data_url(&data)
}

/// Dropped files (bytes from the UI) as an attachment.
#[tauri::command]
async fn add_attachment_bytes(
    svc: State<'_, AccountService>,
    account: String,
    draft_id: String,
    name: String,
    data: Vec<u8>,
) -> CmdResult<DraftAttachment> {
    compose::add_attachment_bytes(&svc, &account, &draft_id, &name, data).await
}

/// Parse a recipient field ("Name <a@b>, c@d").
#[tauri::command]
fn parse_addresses(input: String) -> CmdResult<Vec<tern_core::Address>> {
    tern_core::parse_addresses(&input)
        .map_err(|e| CommandError::new(ErrorKind::InvalidInput, e.to_string()))
}

/// Sanitize HTML before it enters the editor (loaded content, quotes, tables).
/// `signature`: the signature editor, where any https image may be added.
#[tauri::command]
async fn clean_html(
    svc: State<'_, AccountService>,
    html: String,
    signature: Option<bool>,
) -> CmdResult<String> {
    if signature == Some(true) {
        return Ok(tern_render::sanitize_signature(&html));
    }
    let own = settings::own_signature_images(&svc, None).await;
    Ok(tern_render::sanitize_compose_keeping(&html, &own))
}

/// A signature's web image as a `data:` URL for the editor's preview (the
/// webview never loads remote content itself). `None` if it can't be fetched.
#[tauri::command]
async fn signature_image(url: String) -> Option<String> {
    crate::remote::preview(&url).await
}

/// Sanitize pasted/dropped HTML: structure only, no styles (see `sanitize_paste`).
#[tauri::command]
fn clean_paste(html: String) -> String {
    tern_render::sanitize_paste(&html)
}

/// Ask where to save, then download the blob there. Returns the saved path,
/// or `None` if the user cancelled. The UI gets no file-system access itself.
#[tauri::command]
async fn save_attachment(
    app: AppHandle,
    svc: State<'_, AccountService>,
    account: String,
    blob_id: String,
    name: Option<String>,
) -> CmdResult<Option<String>> {
    // A decrypted message's part lives in memory only.
    let decrypted = pgp::memory_blob(&account, &blob_id).map(|(_, data)| data);
    let engine = match decrypted {
        Some(_) => None,
        None => Some(svc.engine_or_offline(&account)?),
    };
    let file_name = mail::safe_file_name(name.as_deref());
    let dialog_app = app.clone();
    let Some(target) = tokio::task::spawn_blocking(move || {
        let mut dialog = dialog_app.dialog().file().set_file_name(file_name);
        // Start in Downloads (or home), never the process's working directory.
        let path = dialog_app.path();
        if let Ok(dir) = path.download_dir().or_else(|_| path.home_dir()) {
            dialog = dialog.set_directory(dir);
        }
        dialog = crate::windows::parented(dialog, crate::windows::dialog_parent(&dialog_app));
        dialog.blocking_save_file()
    })
    .await?
    else {
        return Ok(None);
    };
    let path = crate::picked::Picked::from_dialog(target)
        .ok_or_else(|| CommandError::new(ErrorKind::Storage, "can't write to that location"))?;

    let bytes = match (decrypted, engine) {
        (Some(bytes), _) => bytes,
        (None, Some(engine)) => match engine.server().download(&blob_id).await {
            Ok(bytes) => bytes,
            Err(e) => {
                path.discard();
                return Err(e.into());
            }
        },
        (None, None) => return Ok(None),
    };
    let written = path.clone();
    tokio::task::spawn_blocking(move || written.write(bytes))
        .await?
        .map_err(|e| {
            CommandError::new(
                ErrorKind::Storage,
                format!("could not save {}: {e}", path.display()),
            )
        })?;
    Ok(Some(path.display().to_string()))
}

/// Is this the app's own page (dev server or bundled assets)?
fn is_app_url(url: &Url) -> bool {
    match url.scheme() {
        "tauri" => true,
        "about" => matches!(url.path(), "blank" | "srcdoc"),
        "http" | "https" => matches!(url.host_str(), Some("localhost" | "tauri.localhost")),
        _ => false,
    }
}

/// Links clicked in mail (they all target a new window) go to the system
/// browser or mail client; nothing ever opens inside the app.
fn open_external(url: &Url) {
    if matches!(url.scheme(), "http" | "https" | "mailto") {
        let _ = browser::open(url.as_str());
    }
}

#[cfg(not(target_os = "android"))]
pub use attach_index::{PDF_FLATTEN_ARG, PDF_HELPER_ARG, pdf_helper};
#[cfg(not(target_os = "android"))]
pub use mcp::{MCP_ARG, bridge as mcp_bridge};

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    // Linux: the window's Wayland app id / X11 WM_CLASS is the program name. Make it
    // "Tern" so the desktop shell finds Tern.desktop (the bundler names it after the
    // product) and shows Tern's icon instead of a generic one.
    #[cfg(target_os = "linux")]
    webkit2gtk::glib::set_prgname(Some("Tern"));
    let builder = tauri::Builder::default();
    // First, so a second launch hands over its arguments (a mailto: link) before
    // anything else starts. Release builds only: the lock is per app identifier,
    // so a development build would otherwise hand itself to an installed Tern
    // and quit (the dev build can't run next to it).
    // Desktop only: Android starts one instance by itself.
    #[cfg(all(desktop, not(debug_assertions)))]
    let builder = builder.plugin(tauri_plugin_single_instance::init(|app, argv, _cwd| {
        mailto::second_instance(app, argv);
    }));
    let builder = builder
        .plugin(tauri_plugin_dialog::init())
        .plugin(tauri_plugin_opener::init())
        .plugin(tauri_plugin_notification::init())
        .plugin(tauri_plugin_updater::Builder::new().build());
    // System-wide shortcuts exist on desktop only.
    #[cfg(desktop)]
    let builder = builder.plugin(shortcut::plugin());
    builder
        .manage(mailto::PendingMailto::default())
        .manage(mailto::SharedFiles::default())
        .manage(print::PrintDocs::default())
        .manage(pdf::PdfDocs::default())
        .manage(transfer::Transfers::default())
        .register_uri_scheme_protocol(print::SCHEME, print::protocol)
        .register_asynchronous_uri_scheme_protocol(pdf::SCHEME, pdf::protocol)
        .setup(|app| {
            // Before anything goes online: https certificate checks on Android.
            #[cfg(target_os = "android")]
            android::init_tls();
            // An integrated AppImage that was moved: point the menu entry at it again.
            desktop_integration::keep_current();
            let store = Store::open(&app.path().app_data_dir()?.join("tern.db"))?;
            let db = Arc::new(Mutex::new(store));
            let legacy = AccountsFile::new(app.path().app_config_dir()?.join("accounts.json"));
            accounts::migrate_legacy_accounts(&db, &legacy)?;
            let prefs = db
                .lock()
                .ok()
                .and_then(|s| s.settings().ok())
                .unwrap_or_default();

            let handle = app.handle().clone();
            let (wake, woken) = tokio::sync::mpsc::unbounded_channel();
            let wake = notify::Wake(wake);
            app.manage(wake.clone());
            app.manage(notify::Tray::default());
            let events = Arc::new(move |event: AppEvent| {
                // New mail may have arrived (or unread counts changed): look.
                if let AppEvent::Synced {
                    account,
                    emails,
                    mailboxes,
                    ..
                } = &event
                    && (*emails || *mailboxes)
                {
                    wake.poke(Some(account.clone()));
                }
                // New mail: the invoice collector looks.
                if let Some(account) = invoices::wants(&event) {
                    let app = handle.clone();
                    tauri::async_runtime::spawn(async move {
                        if let Err(e) = invoices::check(&app, &account).await {
                            eprintln!("invoice collector: {}", e.message);
                        }
                    });
                }
                // New mail or back online: keep recent mail offline.
                if let Some(account) = offline::wants(&event) {
                    offline::start(&handle, &account);
                }
                // Preferences on the server may have changed (settings sync).
                if let Some(account) = settings_sync::wants_check(&event) {
                    let app = handle.clone();
                    tauri::async_runtime::spawn(async move {
                        settings_sync::check(&app, &account).await;
                        // Conversation notes live in the same folder.
                        notes::check(&app, &account).await;
                    });
                }
                let _ = handle.emit("tern-event", event);
            });
            app.manage(settings_sync::SettingsSync::default());
            app.manage(notes::NotesSync::default());
            app.manage(invoices::InvoiceRun::default());
            app.manage(offline::OfflineRun::default());
            app.manage(attach_index::IndexRun::default());
            browser::init(app.handle());
            app.manage(AccountService::new(db, Arc::new(KeyringStore), events));
            run_reminders(app.handle().clone());
            briefing::run(app.handle().clone());
            run_feed_refresh(app.handle().clone());
            offline::run(app.handle().clone());
            run_shared_discovery(app.handle().clone());
            notify::run(app.handle().clone(), woken);

            app.manage(windows::OpenWindows::default());
            mailto::from_start_args(&app.state::<mailto::PendingMailto>());
            app.manage(updates::Updates::new(app.handle()));
            updates::run(app.handle().clone());

            // Built here rather than in tauri.conf.json so we can police navigation.
            app.manage(titlebar::TitleBar::new(&prefs));
            let builder = windows::secure_window(app, "main", WebviewUrl::App("index.html".into()))
                .title("Tern");
            let main = windows::decorated(builder, !titlebar::integrated(app.handle()))
                .transparent(titlebar::transparent_for(app.handle(), "main"))
                .inner_size(1200.0, 800.0)
                .min_inner_size(720.0, 480.0)
                .build()?;
            webmenu::apply_spelling(app.handle(), &prefs);
            webmenu::restrict(&main);
            titlebar::apply_effects(&main);
            notify::setup(app.handle(), &prefs);
            app.manage(shortcut::ShortcutStatus::default());
            shortcut::apply(app.handle(), &prefs.compose_shortcut);
            app.manage(mcp::Mcp::default());
            mcp::apply(app.handle(), &prefs);
            Ok(())
        })
        .on_window_event(|window, event| {
            // Close to the tray (a setting): the main window only hides.
            if let tauri::WindowEvent::CloseRequested { api, .. } = event
                && window.label() == "main"
                && window.state::<notify::Tray>().hides_on_close()
            {
                api.prevent_close();
                let _ = window.hide();
            }
            if let tauri::WindowEvent::Destroyed = event {
                window
                    .state::<windows::OpenWindows>()
                    .window_closed(window.label());
                // Closing the main window quits, even with message windows open.
                if window.label() == "main" {
                    window.app_handle().exit(0);
                }
            }
        })
        .invoke_handler(guarded(tauri::generate_handler![
            pgp::commands::pgp_overview,
            smime::smime_overview,
            smime::smime_import_identity,
            smime::smime_delete_own,
            smime::smime_import_cert,
            smime::smime_delete_cert,
            smime::smime_status,
            pgp::commands::pgp_generate,
            pgp::commands::pgp_import_secret,
            pgp::commands::pgp_delete_own,
            pgp::commands::pgp_unlock,
            pgp::commands::pgp_lock_all,
            pgp::commands::pgp_export_public,
            pgp::commands::pgp_save_public,
            pgp::commands::pgp_save_secret,
            pgp::commands::pgp_contact_keys,
            pgp::commands::pgp_import_public,
            pgp::commands::pgp_set_verified,
            pgp::commands::pgp_delete_key,
            pgp::commands::pgp_key_change,
            pgp::commands::pgp_set_prefs,
            pgp::commands::pgp_lookup_wkd,
            pgp::commands::pgp_recipient_status,
            pgp::commands::pgp_at_rest,
            pgp::commands::pgp_enable_at_rest,
            pgp::commands::pgp_disable_at_rest,
            app_info,
            desktop_integration,
            integrate_desktop,
            inbox_senders,
            largest_mail,
            remove_large,
            clear_sender,
            pdf::view_pdf,
            gallery_image,
            attachment_preview,
            mail_stats,
            their_morning,
            parse_quick_event,
            interpret_search,
            nudges,
            space_overview,
            meeting_context,
            running_late,
            flock,
            space_pulse,
            space_promises,
            space_agreements,
            coming_back,
            promises,
            keep_in_touch,
            follow_ups_due,
            thread_digest,
            week_review,
            catch_up,
            radar,
            reply_asks,
            message_asks,
            space_handover,
            space_suggestions,
            system_accent,
            security_overview,
            change_password,
            revoke_grant,
            archived_items,
            restore_archived,
            delete_passkey,
            list_app_passwords,
            create_app_password,
            delete_app_password,
            unsubscribe_sender,
            titlebar::window_minimize,
            titlebar::window_toggle_maximize,
            titlebar::window_close,
            titlebar::window_drag,
            titlebar::window_frame,
            titlebar::mica_status,
            titlebar::title_bar_layout,
            create_mailbox,
            rename_mailbox,
            delete_mailbox,
            mark_mailbox_read,
            list_accounts,
            set_account_color,
            set_account_order,
            login_basic,
            discover_server,
            login_oauth,
            cancel_login,
            start_accounts,
            connection_statuses,
            logout,
            list_mailboxes,
            list_threads,
            get_thread,
            allow_remote_content,
            email_action,
            undo_action,
            pending_actions,
            sync_now,
            search_mail,
            list_unified,
            search_all,
            get_settings,
            pick_backdrop,
            backdrop_image,
            remove_backdrop,
            save_settings,
            offline_status,
            set_signature,
            allowed_senders,
            remove_allowed_sender,
            reset_cache,
            get_quota,
            account_logo,
            list_calendars,
            list_occurrences,
            list_birthdays,
            save_identity,
            delete_identity,
            transfer::email_source,
            shortcut::shortcut_status,
            notify::app_on_screen,
            notify::notification_tapped,
            get_event,
            save_event,
            delete_event,
            respond_event,
            read_invitation,
            answer_invitation,
            pick_calendar_file,
            import_calendar_file,
            export_calendar,
            subscribe_calendar,
            refresh_subscription,
            unsubscribe_calendar,
            calendar_availability,
            list_files,
            list_file_folders,
            create_file_folder,
            upload_files,
            upload_file_bytes,
            rename_file,
            move_files,
            delete_files,
            download_file,
            preview_file,
            save_attachment_to_files,
            list_attachments,
            attachment_thumbnail,
            attach_from_files,
            get_filters,
            save_filters,
            screened_senders,
            screen_sender,
            sender_lists,
            add_sender,
            remove_sender,
            masked_addresses,
            propose_times,
            poll_results,
            list_notes,
            search_everything,
            collect_invoices,
            list_orders,
            add_team_note,
            contact_duplicates,
            merge_contacts,
            send_merge,
            undo_merge,
            save_note,
            create_masked,
            server_masked,
            create_server_masked,
            update_server_masked,
            update_masked,
            rule_from_sender,
            list_address_books,
            list_contacts,
            get_contact,
            save_contact,
            delete_contact,
            add_to_contacts,
            suggest_addresses,
            find_people,
            gravatars,
            brand_logos,
            contact_photo,
            list_contact_groups,
            contact_group_members,
            import_contacts_open,
            import_contacts_run,
            export_contacts,
            save_attachment,
            open_attachment,
            list_identities,
            new_draft,
            save_draft,
            move_draft,
            list_drafts,
            get_draft,
            discard_draft,
            send_draft,
            edit_server_draft,
            resend_draft,
            attachment_hits,
            money,
            money_refresh,
            check_addresses,
            cancel_send,
            scheduled_send,
            answer_receipt,
            category_counts,
            unsubscribe,
            list_shares,
            list_tasks,
            save_task,
            delete_task,
            share_folder,
            set_share,
            read_receipt,
            list_templates,
            save_template,
            delete_template,
            add_attachments,
            remove_attachment,
            pick_inline_image,
            image_data_url,
            add_attachment_bytes,
            parse_addresses,
            clean_html,
            signature_image,
            clean_paste,
            windows::open_window,
            windows::claim_draft,
            windows::release_draft,
            windows::close_window,
            windows::set_window_title,
            print::print_messages,
            transfer::import_mail,
            transfer::export_mailbox,
            transfer::backup_account,
            transfer::save_email_eml,
            transfer::cancel_transfer,
            health::server_health,
            health::check_server_dns,
            mailto::take_mailto,
            mailto::take_android_share,
            attach_shared,
            mailto::default_mail_app,
            mailto::make_default_mail_app,
            updates::update_status,
            updates::check_for_update,
            updates::restart_to_update,
            updates::open_releases_page,
            ai_status,
            ai_answer,
            ai_forget
        ]))
        .build(tauri::generate_context!())
        .expect("error while running Tern")
        .run(|app, event| {
            // AI access: no endpoint file pointing at a port Tern no longer holds.
            if let tauri::RunEvent::Exit = event {
                mcp::shutdown(app);
            }
        });
}

#[cfg(test)]
mod tests {

    #[test]
    fn only_app_windows_may_use_commands() {
        assert!(super::may_invoke("main"));
        assert!(super::may_invoke("view-3"));
        for label in ["pdf-1", "print-2", "", "mainx", "other"] {
            assert!(!super::may_invoke(label), "{label}");
        }
    }

    use super::*;

    #[test]
    fn only_app_urls_may_load_in_the_window() {
        for ok in [
            "tauri://localhost/index.html",
            "http://localhost:5173/",
            "http://tauri.localhost/index.html",
            "about:srcdoc",
            "about:blank",
        ] {
            assert!(is_app_url(&Url::parse(ok).unwrap()), "{ok}");
        }
        for bad in [
            "https://evil.example/",
            "http://localhost.evil.example/",
            "file:///etc/passwd",
            "javascript:alert(1)",
            "data:text/html,hi",
            "about:config",
        ] {
            assert!(!is_app_url(&Url::parse(bad).unwrap()), "{bad}");
        }
    }

    #[test]
    fn app_info_reports_core_version() {
        let info = app_info();
        assert_eq!(info.name, "Tern");
        assert_eq!(info.version, tern_core::VERSION);
    }
}
