//! Android home-screen widget (TernWidget.kt): the unread count of the own accounts'
//! inboxes and the newest unread messages (sender and subject). Rust works the
//! content out from the cache and hands it over as JSON in a broadcast to the app's
//! own, non-exported receiver, which stores it and redraws the widgets. With the app
//! lock on, only the count is passed: the home screen shows no senders or subjects.
//! Sent only when something changed (the notifier's loop calls this every 30 s and
//! after syncs).

use serde_json::json;
use tern_core::EmailSummary;
#[cfg(target_os = "android")]
use tern_sync::with_db;

#[cfg(target_os = "android")]
use crate::accounts::AccountService;

/// Rows the widget shows at most.
const ROWS: usize = 4;

/// The widget's content: `unread` (inbox count, all own accounts), `items` (newest
/// unread first) and `locked` (items left out).
pub fn content(unread: u32, mut emails: Vec<EmailSummary>, locked: bool) -> serde_json::Value {
    emails.retain(|e| !e.seen);
    emails.sort_by_key(|e| std::cmp::Reverse(e.received_at));
    let items: Vec<_> = if locked {
        Vec::new()
    } else {
        emails
            .iter()
            .take(ROWS)
            .map(|e| {
                let from = e
                    .from
                    .first()
                    .map(|a| match a.name.as_deref().map(str::trim) {
                        Some(n) if !n.is_empty() => n.to_owned(),
                        _ => a.email.clone(),
                    })
                    .unwrap_or_default();
                json!({ "from": clip(&from, 60), "subject": clip(&e.subject, 120) })
            })
            .collect()
    };
    json!({ "unread": unread, "items": items, "locked": locked })
}

fn clip(s: &str, max: usize) -> String {
    let s: String = s.chars().filter(|c| !c.is_control()).collect();
    if s.chars().count() <= max {
        s
    } else {
        s.chars().take(max - 1).chain(['…']).collect()
    }
}

/// The current content from the cache (own accounts' inboxes).
#[cfg(target_os = "android")]
pub async fn current(svc: &AccountService, look_at: u32) -> Option<serde_json::Value> {
    with_db(svc.db(), move |s| {
        let locked = s.settings()?.app_lock;
        let mut unread = 0u32;
        let mut emails = Vec::new();
        for a in s.accounts()?.iter().filter(|a| a.shared_from.is_none()) {
            let k = a.key.as_str();
            let Some(inbox) = s
                .mailboxes(k)?
                .into_iter()
                .find(|m| m.role.as_deref() == Some("inbox"))
            else {
                continue;
            };
            unread += inbox.unread_emails;
            if !locked {
                emails.extend(s.list_page(k, &inbox.id, 0, look_at, false)?);
            }
        }
        Ok(content(unread, emails, locked))
    })
    .await
    .ok()
}

/// Hand the content to the widget (Android): a broadcast to the app's own receiver.
#[cfg(target_os = "android")]
#[allow(unsafe_code)] // the JNI handles come as raw pointers from ndk-context
pub fn push(data: &serde_json::Value) {
    use jni::objects::{JObject, JValue};
    use jni::{jni_sig, jni_str};
    let ctx = ndk_context::android_context();
    // SAFETY: Tauri initialised ndk-context with this process's VM and application
    // context; both stay valid for the life of the process.
    let vm = unsafe { jni::JavaVM::from_raw(ctx.vm().cast()) };
    let text = data.to_string();
    let result = vm.attach_current_thread(|env| -> Result<(), jni::errors::Error> {
        // SAFETY: a valid global reference to the application context.
        let context = unsafe { JObject::from_raw(env, ctx.context().cast()) };
        let action = env.new_string("dev.tern.app.WIDGET_DATA")?;
        let intent = env.new_object(
            jni_str!("android/content/Intent"),
            jni_sig!("(Ljava/lang/String;)V"),
            &[JValue::Object(&action)],
        )?;
        let package = env.new_string("dev.tern.app")?;
        env.call_method(
            &intent,
            jni_str!("setPackage"),
            jni_sig!("(Ljava/lang/String;)Landroid/content/Intent;"),
            &[JValue::Object(&package)],
        )?;
        let key = env.new_string("json")?;
        let value = env.new_string(&text)?;
        env.call_method(
            &intent,
            jni_str!("putExtra"),
            jni_sig!("(Ljava/lang/String;Ljava/lang/String;)Landroid/content/Intent;"),
            &[JValue::Object(&key), JValue::Object(&value)],
        )?;
        env.call_method(
            &context,
            jni_str!("sendBroadcast"),
            jni_sig!("(Landroid/content/Intent;)V"),
            &[JValue::Object(&intent)],
        )?;
        if env.exception_check() {
            env.exception_clear();
        }
        Ok(())
    });
    if let Err(e) = result {
        eprintln!("widget: {e}");
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tern_core::Address;

    fn mail(id: &str, from: &str, name: Option<&str>, at: i64, seen: bool) -> EmailSummary {
        EmailSummary {
            id: id.into(),
            thread_id: id.into(),
            subject: format!("About {id}"),
            received_at: at,
            seen,
            from: vec![Address {
                name: name.map(str::to_owned),
                email: from.into(),
            }],
            ..Default::default()
        }
    }

    #[test]
    fn newest_unread_first_and_named() {
        let data = content(
            3,
            vec![
                mail("a", "a@x.test", Some("Ann"), 10, false),
                mail("b", "b@x.test", None, 30, false),
                mail("c", "c@x.test", Some("Cy"), 20, true),
            ],
            false,
        );
        assert_eq!(data["unread"], 3);
        let items = data["items"].as_array().unwrap();
        assert_eq!(items.len(), 2);
        assert_eq!(items[0]["from"], "b@x.test");
        assert_eq!(items[1]["from"], "Ann");
        assert_eq!(items[1]["subject"], "About a");
    }

    #[test]
    fn locked_shows_only_the_count() {
        let data = content(1, vec![mail("a", "a@x.test", None, 1, false)], true);
        assert_eq!(data["unread"], 1);
        assert!(data["items"].as_array().unwrap().is_empty());
        assert_eq!(data["locked"], true);
    }

    #[test]
    fn long_text_is_clipped() {
        assert_eq!(clip("abcdef", 4), "abc…");
        assert_eq!(clip("a\u{7}b", 4), "ab");
    }
}
