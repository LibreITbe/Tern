//! Smart inbox split: which tab an email belongs in (people / newsletters /
//! notifications), judged from a few headers, and how to unsubscribe from a
//! mailing list (RFC 2369 `List-Unsubscribe`, RFC 8058 one-click).
//!
//! The rule set is deliberately small (see [`classify`]); the store adds one
//! more: mail from contacts and people written to is always `People`.

use serde::{Deserialize, Serialize};

/// The inbox tab an email is shown under.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum MailCategory {
    #[default]
    People,
    Newsletters,
    Notifications,
}

impl MailCategory {
    pub const ALL: [MailCategory; 3] = [
        MailCategory::People,
        MailCategory::Newsletters,
        MailCategory::Notifications,
    ];

    pub fn as_str(self) -> &'static str {
        match self {
            MailCategory::People => "people",
            MailCategory::Newsletters => "newsletters",
            MailCategory::Notifications => "notifications",
        }
    }

    /// Unknown values (e.g. from a newer version) count as `People`.
    pub fn parse(s: &str) -> MailCategory {
        match s {
            "newsletters" => MailCategory::Newsletters,
            "notifications" => MailCategory::Notifications,
            _ => MailCategory::People,
        }
    }
}

/// The headers the split looks at (as fetched with the list properties).
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct ListHeaders {
    /// `List-Unsubscribe` as URLs (JMAP `asURLs`).
    pub list_unsubscribe: Vec<String>,
    pub list_unsubscribe_post: Option<String>,
    pub list_id: Option<String>,
    pub precedence: Option<String>,
    pub auto_submitted: Option<String>,
    pub auto_response_suppress: Option<String>,
    pub feedback_id: Option<String>,
}

/// Local parts of addresses that only machines send from.
const AUTOMATED_LOCAL_PARTS: [&str; 12] = [
    "noreply",
    "no-reply",
    "no_reply",
    "donotreply",
    "do-not-reply",
    "do_not_reply",
    "notifications",
    "notification",
    "notify",
    "mailer-daemon",
    "postmaster",
    "bounces",
];

/// Whether the address looks like a machine's (`noreply@`, `notifications@`,
/// `mailer-daemon@`, also with a suffix like `noreply+abc@` / `no-reply-x@`).
pub fn is_automated_sender(address: &str) -> bool {
    let Some((local, _)) = address.trim().rsplit_once('@') else {
        return false;
    };
    let local = local.to_ascii_lowercase();
    AUTOMATED_LOCAL_PARTS.iter().any(|p| {
        local == *p
            || local
                .strip_prefix(p)
                .is_some_and(|rest| rest.starts_with(['+', '-', '_', '.']))
    })
}

fn value(v: &Option<String>) -> Option<String> {
    v.as_deref()
        .map(|s| s.trim().to_ascii_lowercase())
        .filter(|s| !s.is_empty())
}

/// The category from the headers alone, first match wins:
/// 1. `Auto-Submitted` other than `no` (RFC 3834), or `Precedence: junk` → notifications;
/// 2. an automated sender address (`noreply@`, `notifications@`, …) → notifications
///    (GitHub-style notification mail also carries list headers);
/// 3. `List-Unsubscribe`, `List-Id` or `Precedence: bulk|list` → newsletters;
/// 4. `X-Auto-Response-Suppress` or `Feedback-ID` (bulk-sender transactional mail) → notifications;
/// 5. otherwise people.
pub fn classify(h: &ListHeaders, from: Option<&str>) -> MailCategory {
    let precedence = value(&h.precedence);
    if value(&h.auto_submitted).is_some_and(|v| !v.starts_with("no")) {
        return MailCategory::Notifications;
    }
    if precedence.as_deref() == Some("junk") {
        return MailCategory::Notifications;
    }
    if from.is_some_and(is_automated_sender) {
        return MailCategory::Notifications;
    }
    if !h.list_unsubscribe.is_empty()
        || value(&h.list_id).is_some()
        || matches!(precedence.as_deref(), Some("bulk" | "list"))
    {
        return MailCategory::Newsletters;
    }
    if value(&h.auto_response_suppress).is_some() || value(&h.feedback_id).is_some() {
        return MailCategory::Notifications;
    }
    MailCategory::People
}

/// How a list says it can be left (stored with the list data).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Unsubscribe {
    /// `https:`, `http:` and `mailto:` URLs in header order.
    pub urls: Vec<String>,
    /// `List-Unsubscribe-Post: List-Unsubscribe=One-Click` (RFC 8058).
    pub one_click: bool,
}

/// At most this many URLs, each at most this long, are kept.
const MAX_URLS: usize = 4;
const MAX_URL_LEN: usize = 2048;

/// The unsubscribe info of an email, if it has a usable `List-Unsubscribe`.
pub fn unsubscribe_info(h: &ListHeaders) -> Option<Unsubscribe> {
    let urls: Vec<String> = h
        .list_unsubscribe
        .iter()
        .map(|u| {
            u.trim()
                .trim_start_matches('<')
                .trim_end_matches('>')
                .trim()
        })
        .filter(|u| u.len() <= MAX_URL_LEN)
        .filter(|u| {
            url::Url::parse(u).is_ok_and(|p| matches!(p.scheme(), "https" | "http" | "mailto"))
        })
        .take(MAX_URLS)
        .map(str::to_owned)
        .collect();
    if urls.is_empty() {
        return None;
    }
    let one_click = h
        .list_unsubscribe_post
        .as_deref()
        .is_some_and(|v| v.trim().eq_ignore_ascii_case("List-Unsubscribe=One-Click"));
    Some(Unsubscribe { urls, one_click })
}

/// What Tern does to unsubscribe.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", tag = "kind")]
pub enum UnsubscribeMethod {
    /// RFC 8058: POST `List-Unsubscribe=One-Click` to this https URL.
    OneClick { url: String },
    /// Send a message to this address.
    Mailto {
        to: String,
        subject: String,
        body: String,
    },
    /// Only a web page: the user opens it in the browser (Tern doesn't fetch it).
    OpenPage { url: String },
}

/// The best way to unsubscribe: one-click POST (https only), else an email,
/// else the web page in the browser.
pub fn unsubscribe_method(u: &Unsubscribe) -> Option<UnsubscribeMethod> {
    let parsed: Vec<url::Url> = u
        .urls
        .iter()
        .filter_map(|s| url::Url::parse(s).ok())
        .collect();
    if u.one_click
        && let Some(url) = parsed.iter().find(|p| p.scheme() == "https")
    {
        return Some(UnsubscribeMethod::OneClick {
            url: url.to_string(),
        });
    }
    if let Some(m) = parsed.iter().find_map(mailto) {
        return Some(m);
    }
    parsed
        .iter()
        .find(|p| matches!(p.scheme(), "https" | "http"))
        .map(|p| UnsubscribeMethod::OpenPage { url: p.to_string() })
}

fn mailto(url: &url::Url) -> Option<UnsubscribeMethod> {
    if url.scheme() != "mailto" {
        return None;
    }
    let path = percent_decode(url.path());
    let to = path.split(',').next().unwrap_or_default().trim().to_owned();
    if !crate::is_valid_email(&to) {
        return None;
    }
    let (mut subject, mut body) = (String::new(), String::new());
    for (k, v) in url.query_pairs() {
        match k.to_ascii_lowercase().as_str() {
            "subject" => subject = v.trim().chars().take(200).collect(),
            "body" => body = v.chars().take(2000).collect(),
            _ => {}
        }
    }
    if subject.trim().is_empty() {
        subject = "unsubscribe".into();
    }
    if body.trim().is_empty() {
        body = "unsubscribe".into();
    }
    Some(UnsubscribeMethod::Mailto { to, subject, body })
}

fn percent_decode(s: &str) -> String {
    let bytes = s.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%'
            && let Some(hex) = s.get(i + 1..i + 3)
            && let Ok(b) = u8::from_str_radix(hex, 16)
        {
            out.push(b);
            i += 3;
        } else {
            out.push(bytes[i]);
            i += 1;
        }
    }
    String::from_utf8_lossy(&out).into_owned()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn h() -> ListHeaders {
        ListHeaders::default()
    }

    #[test]
    fn plain_mail_is_people() {
        assert_eq!(
            classify(&h(), Some("anna@example.org")),
            MailCategory::People
        );
        assert_eq!(classify(&h(), None), MailCategory::People);
        let no = ListHeaders {
            auto_submitted: Some("No".into()),
            ..h()
        };
        assert_eq!(
            classify(&no, Some("anna@example.org")),
            MailCategory::People
        );
    }

    #[test]
    fn list_headers_make_newsletters() {
        for headers in [
            ListHeaders {
                list_unsubscribe: vec!["https://x.example/u".into()],
                ..h()
            },
            ListHeaders {
                list_id: Some("<news.example.com>".into()),
                ..h()
            },
            ListHeaders {
                precedence: Some(" Bulk ".into()),
                ..h()
            },
            ListHeaders {
                precedence: Some("list".into()),
                ..h()
            },
        ] {
            assert_eq!(
                classify(&headers, Some("news@shop.example")),
                MailCategory::Newsletters,
                "{headers:?}"
            );
        }
    }

    #[test]
    fn automated_mail_is_notifications() {
        for headers in [
            ListHeaders {
                auto_submitted: Some("auto-generated".into()),
                ..h()
            },
            ListHeaders {
                precedence: Some("junk".into()),
                ..h()
            },
            ListHeaders {
                auto_response_suppress: Some("All".into()),
                ..h()
            },
            ListHeaders {
                feedback_id: Some("1:2:3:ses".into()),
                ..h()
            },
        ] {
            assert_eq!(
                classify(&headers, Some("billing@shop.example")),
                MailCategory::Notifications,
                "{headers:?}"
            );
        }
        // Auto-Submitted wins over list headers; so does a robot sender.
        let listy = ListHeaders {
            list_id: Some("x".into()),
            auto_submitted: Some("auto-replied".into()),
            ..h()
        };
        assert_eq!(classify(&listy, None), MailCategory::Notifications);
        let github = ListHeaders {
            list_id: Some("<repo.github.com>".into()),
            list_unsubscribe: vec!["mailto:u@reply.github.com".into()],
            ..h()
        };
        assert_eq!(
            classify(&github, Some("notifications@github.com")),
            MailCategory::Notifications
        );
    }

    #[test]
    fn robot_senders() {
        for a in [
            "noreply@x.com",
            "No-Reply@x.com",
            "no_reply@x.com",
            "donotreply@x.com",
            "notifications@github.com",
            "MAILER-DAEMON@mx.example",
            "noreply+abc@x.com",
            "no-reply-billing@x.com",
        ] {
            assert!(is_automated_sender(a), "{a}");
        }
        for a in [
            "anna@x.com",
            "noreplying@x.com",
            "notifyme@x.com",
            "nobody",
            "",
        ] {
            assert!(!is_automated_sender(a), "{a}");
        }
        assert_eq!(
            classify(&h(), Some("noreply@bank.example")),
            MailCategory::Notifications
        );
    }

    #[test]
    fn category_strings_round_trip() {
        for c in MailCategory::ALL {
            assert_eq!(MailCategory::parse(c.as_str()), c);
        }
        assert_eq!(MailCategory::parse("bogus"), MailCategory::People);
    }

    fn info(urls: &[&str], post: Option<&str>) -> Option<Unsubscribe> {
        unsubscribe_info(&ListHeaders {
            list_unsubscribe: urls.iter().map(|s| s.to_string()).collect(),
            list_unsubscribe_post: post.map(str::to_owned),
            ..h()
        })
    }

    #[test]
    fn unsubscribe_info_keeps_web_and_mail_links_only() {
        assert_eq!(info(&[], None), None);
        assert_eq!(info(&["javascript:alert(1)", "ftp://x/y"], None), None);
        let u = info(
            &[
                "<https://x.example/u?a=1>",
                "file:///etc/passwd",
                "mailto:u@x.example",
            ],
            Some("List-Unsubscribe=One-Click"),
        )
        .unwrap();
        assert_eq!(u.urls, ["https://x.example/u?a=1", "mailto:u@x.example"]);
        assert!(u.one_click);
        assert!(
            !info(&["https://x.example/u"], Some("something else"))
                .unwrap()
                .one_click
        );
    }

    #[test]
    fn one_click_needs_https() {
        let u = info(
            &["mailto:u@x.example", "https://x.example/u"],
            Some("List-Unsubscribe=One-Click"),
        )
        .unwrap();
        assert_eq!(
            unsubscribe_method(&u),
            Some(UnsubscribeMethod::OneClick {
                url: "https://x.example/u".into()
            })
        );
        // http with the one-click header: not posted; mail wins, else the page.
        let u = info(
            &["http://x.example/u", "mailto:u@x.example"],
            Some("List-Unsubscribe=One-Click"),
        )
        .unwrap();
        assert!(matches!(
            unsubscribe_method(&u),
            Some(UnsubscribeMethod::Mailto { .. })
        ));
        let u = info(&["http://x.example/u"], Some("List-Unsubscribe=One-Click")).unwrap();
        assert_eq!(
            unsubscribe_method(&u),
            Some(UnsubscribeMethod::OpenPage {
                url: "http://x.example/u".into()
            })
        );
    }

    #[test]
    fn mailto_takes_subject_and_body() {
        let u = info(
            &["mailto:leave%2Dme@lists.example?subject=Remove%20me&body=bye"],
            None,
        )
        .unwrap();
        assert_eq!(
            unsubscribe_method(&u),
            Some(UnsubscribeMethod::Mailto {
                to: "leave-me@lists.example".into(),
                subject: "Remove me".into(),
                body: "bye".into(),
            })
        );
        let u = info(&["mailto:u@x.example", "https://x.example/page"], None).unwrap();
        assert_eq!(
            unsubscribe_method(&u),
            Some(UnsubscribeMethod::Mailto {
                to: "u@x.example".into(),
                subject: "unsubscribe".into(),
                body: "unsubscribe".into(),
            })
        );
        // A broken address falls through to the page.
        let u = info(&["mailto:not-an-address", "https://x.example/page"], None).unwrap();
        assert_eq!(
            unsubscribe_method(&u),
            Some(UnsubscribeMethod::OpenPage {
                url: "https://x.example/page".into()
            })
        );
    }
}
