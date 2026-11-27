//! Video calls: the link to join an event's call.
//!
//! An event's call is its JSCalendar `virtualLocations` entry (Tern writes one
//! for "Add video call"; Stalwart turns it into an iCalendar CONFERENCE for
//! invitees and back). Invitations from other programs often only mention the
//! link in the location or description, so known services are found there too.

use serde::Serialize;
use serde_json::Value;

/// A call to join: where, and which service (for the button's wording).
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct MeetingLink {
    pub url: String,
    /// "jitsi", "zoom", "teams", "meet" (Google Meet), "webex", "whereby" or "other".
    pub provider: &'static str,
}

const MAX_URL: usize = 2048;

/// An `https` link fit to hand to the system browser: no spaces or control
/// characters, no user name or password in it, a host with a dot.
pub fn safe_link(url: &str) -> Option<String> {
    let u = url.trim();
    if u.len() > MAX_URL || u.chars().any(|c| c.is_whitespace() || c.is_control()) {
        return None;
    }
    let rest = u
        .get(..8)
        .filter(|p| p.eq_ignore_ascii_case("https://"))
        .map(|_| &u[8..])?;
    let host_end = rest.find(['/', '?', '#']).unwrap_or(rest.len());
    let authority = &rest[..host_end];
    if authority.contains('@') || authority.contains('\\') {
        return None;
    }
    let host = authority.split(':').next().unwrap_or_default();
    if host.is_empty()
        || !host.contains('.')
        || host.starts_with('.')
        || host.ends_with('.')
        || !host
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || c == '.' || c == '-')
    {
        return None;
    }
    Some(format!("https://{rest}"))
}

fn host_and_path(url: &str) -> (String, &str) {
    let rest = &url[8..];
    let end = rest.find(['/', '?', '#']).unwrap_or(rest.len());
    let host = rest[..end].split(':').next().unwrap_or_default();
    (host.to_ascii_lowercase(), &rest[end..])
}

fn on(host: &str, domain: &str) -> bool {
    host == domain || host.ends_with(&format!(".{domain}"))
}

/// The service a link belongs to, if it is a meeting link of a known one.
pub fn provider_of(url: &str) -> Option<&'static str> {
    let (host, path) = host_and_path(url);
    let path = path.to_ascii_lowercase();
    let room = |prefix: &str| path.starts_with(prefix) && path.len() > prefix.len();
    if host == "meet.jit.si" || on(&host, "8x8.vc") {
        return (path.len() > 1).then_some("jitsi");
    }
    if on(&host, "zoom.us") || on(&host, "zoom.com") || on(&host, "zoomgov.com") {
        return (room("/j/") || room("/my/") || room("/w/") || path.starts_with("/wc/join/"))
            .then_some("zoom");
    }
    if host == "teams.microsoft.com" || host == "teams.live.com" || host == "teams.cloud.microsoft"
    {
        return (room("/l/meetup-join/") || room("/meet/")).then_some("teams");
    }
    if host == "meet.google.com" {
        return (path.len() > 4).then_some("meet");
    }
    if on(&host, "webex.com") {
        return (path.contains("/meet/") || path.contains("/j.php") || path.contains("/join"))
            .then_some("webex");
    }
    if on(&host, "whereby.com") {
        return (path.len() > 1).then_some("whereby");
    }
    None
}

/// The first meeting link of a known service in free text.
pub fn find_meeting_link(text: &str) -> Option<MeetingLink> {
    let lower = text.to_ascii_lowercase();
    let mut from = 0;
    while let Some(i) = lower[from..].find("https://") {
        let start = from + i;
        let end = text[start..]
            .find(|c: char| c.is_whitespace() || matches!(c, '<' | '>' | '"' | '\'' | ')' | ']'))
            .map_or(text.len(), |e| start + e);
        let candidate = text[start..end].trim_end_matches(['.', ',', ';', ':', '!', '?']);
        if let Some(url) = safe_link(candidate)
            && let Some(provider) = provider_of(&url)
        {
            return Some(MeetingLink { url, provider });
        }
        from = end.max(start + 8);
    }
    None
}

/// The key and link of the event's first web call (`virtualLocations`).
pub(crate) fn virtual_location(v: &Value) -> Option<(String, String)> {
    let map = v["virtualLocations"].as_object()?;
    let mut entries: Vec<(&String, &Value)> = map.iter().collect();
    // Video first, then by key (stable).
    entries.sort_by_key(|(k, l)| (l["features"]["video"] != true, k.as_str()));
    entries.into_iter().find_map(|(k, l)| {
        l["uri"]
            .as_str()
            .and_then(safe_link)
            .map(|u| (k.clone(), u))
    })
}

/// The call to join for an event: its virtual location, else a known service's
/// link in the location or description.
pub fn meeting_link(v: &Value) -> Option<MeetingLink> {
    if let Some((_, url)) = virtual_location(v) {
        let provider = provider_of(&url).unwrap_or("other");
        return Some(MeetingLink { url, provider });
    }
    let location = v["locations"]
        .as_object()
        .map(|m| {
            m.values()
                .filter_map(|l| l["name"].as_str())
                .collect::<Vec<_>>()
                .join(" ")
        })
        .unwrap_or_default();
    find_meeting_link(&location)
        .or_else(|| find_meeting_link(v["description"].as_str().unwrap_or_default()))
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn safe_links_only() {
        assert_eq!(
            safe_link(" https://meet.jit.si/TernRoom "),
            Some("https://meet.jit.si/TernRoom".into())
        );
        assert_eq!(
            safe_link("HTTPS://Meet.example.org/x"),
            Some("https://Meet.example.org/x".into())
        );
        for bad in [
            "http://meet.jit.si/x",
            "javascript:alert(1)",
            "https://user@evil.example/x",
            "https://meet.jit.si/a b",
            "https://localhost/x",
            "https://exa mple.org",
            "https://evil.example\\@good.example/",
            "file:///etc/passwd",
        ] {
            assert_eq!(safe_link(bad), None, "{bad}");
        }
    }

    #[test]
    fn known_services() {
        let cases = [
            ("https://meet.jit.si/TernBlueFox", Some("jitsi")),
            ("https://meet.jit.si/", None),
            ("https://8x8.vc/vpaas-magic/room", Some("jitsi")),
            (
                "https://us02web.zoom.us/j/81234567890?pwd=abc",
                Some("zoom"),
            ),
            ("https://zoom.us/", None),
            (
                "https://teams.microsoft.com/l/meetup-join/19%3ameeting_abc%40thread.v2/0",
                Some("teams"),
            ),
            ("https://teams.live.com/meet/9876543210", Some("teams")),
            ("https://meet.google.com/abc-defg-hij", Some("meet")),
            ("https://acme.webex.com/meet/jdoe", Some("webex")),
            ("https://whereby.com/team-room", Some("whereby")),
            ("https://example.org/j/123", None),
        ];
        for (url, want) in cases {
            assert_eq!(provider_of(url), want, "{url}");
        }
    }

    #[test]
    fn finds_links_in_text() {
        let text = "Join: <https://us02web.zoom.us/j/812?pwd=x>. Agenda at https://example.org/a.";
        assert_eq!(
            find_meeting_link(text),
            Some(MeetingLink {
                url: "https://us02web.zoom.us/j/812?pwd=x".into(),
                provider: "zoom"
            })
        );
        assert_eq!(
            find_meeting_link("Call: https://meet.google.com/abc-defg-hij, see you"),
            Some(MeetingLink {
                url: "https://meet.google.com/abc-defg-hij".into(),
                provider: "meet"
            })
        );
        assert_eq!(
            find_meeting_link("Notes at https://example.org/notes"),
            None
        );
        assert_eq!(find_meeting_link("ＨＴＴＰＳ://ünïcode https://"), None);
    }

    #[test]
    fn event_links() {
        let own = json!({
            "virtualLocations": {
                "a": { "@type": "VirtualLocation", "uri": "tel:+3212345" },
                "v": { "@type": "VirtualLocation", "uri": "https://meet.libreit.be/TernRoom",
                       "features": { "video": true } }
            },
            "description": "https://meet.google.com/abc-defg-hij"
        });
        assert_eq!(
            meeting_link(&own),
            Some(MeetingLink {
                url: "https://meet.libreit.be/TernRoom".into(),
                provider: "other"
            })
        );
        let invite = json!({
            "locations": { "l": { "name": "Microsoft Teams Meeting" } },
            "description": "Click here to join https://teams.microsoft.com/l/meetup-join/19%3a1/0\nMore"
        });
        assert_eq!(meeting_link(&invite).map(|m| m.provider), Some("teams"));
        assert_eq!(meeting_link(&json!({ "title": "Lunch" })), None);
    }
}
