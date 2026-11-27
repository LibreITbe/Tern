//! Mail merge: one message, a personal copy for every recipient, with
//! placeholders filled in per person. English and Dutch names work; matching
//! ignores case and spaces inside the braces.

/// The person a copy goes to.
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct MergePerson {
    pub first_name: String,
    pub name: String,
    pub email: String,
}

/// What a placeholder stands for, by its name inside `{…}`.
fn field<'a>(name: &str, p: &'a MergePerson) -> Option<&'a str> {
    let key: String = name
        .chars()
        .filter(|c| !c.is_whitespace() && *c != '-' && *c != '_')
        .collect::<String>()
        .to_lowercase();
    Some(match key.as_str() {
        "firstname" | "voornaam" => &p.first_name,
        "name" | "naam" | "fullname" | "volledigenaam" => &p.name,
        "email" | "emailaddress" | "emailadres" => &p.email,
        _ => return None,
    })
}

fn escape_html(s: &str) -> String {
    s.replace('&', "&amp;")
        .replace('<', "&lt;")
        .replace('>', "&gt;")
        .replace('"', "&quot;")
}

/// `text` with every known placeholder replaced (escaped for HTML when
/// `html`); unknown `{…}` stay as they are.
pub fn fill_merge(text: &str, person: &MergePerson, html: bool) -> String {
    let mut out = String::with_capacity(text.len());
    let mut rest = text;
    while let Some(open) = rest.find('{') {
        out.push_str(&rest[..open]);
        let after = &rest[open + 1..];
        match after.find('}') {
            Some(close) if close <= 30 => {
                let name = &after[..close];
                match field(name, person) {
                    Some(v) if html => out.push_str(&escape_html(v)),
                    Some(v) => out.push_str(v),
                    None => out.push_str(&rest[open..open + close + 2]),
                }
                rest = &after[close + 1..];
            }
            _ => {
                out.push('{');
                rest = after;
            }
        }
    }
    out.push_str(rest);
    out
}

/// Whether `text` uses any placeholder Tern fills in.
pub fn has_merge_fields(text: &str) -> bool {
    let empty = MergePerson::default();
    let mut rest = text;
    while let Some(open) = rest.find('{') {
        let after = &rest[open + 1..];
        if let Some(close) = after.find('}')
            && close <= 30
            && field(&after[..close], &empty).is_some()
        {
            return true;
        }
        rest = after;
    }
    false
}

/// A first name for a recipient: the contact's given name, else the first
/// word of the display name (not when that is an address).
pub fn first_name_for(given: Option<&str>, display: Option<&str>) -> String {
    if let Some(g) = given.map(str::trim).filter(|g| !g.is_empty()) {
        return g.to_owned();
    }
    display
        .map(str::trim)
        .filter(|d| !d.contains('@'))
        .and_then(|d| {
            // "Smit, Eva" → Eva
            match d.split_once(',') {
                Some((_, first)) if !first.trim().is_empty() => first.split_whitespace().next(),
                _ => d.split_whitespace().next(),
            }
        })
        .unwrap_or("")
        .trim_matches(|c: char| c == '"' || c == '\'')
        .to_owned()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn eva() -> MergePerson {
        MergePerson {
            first_name: "Eva".into(),
            name: "Eva <Smit>".into(),
            email: "eva@northwind.example".into(),
        }
    }

    #[test]
    fn fills_placeholders() {
        assert_eq!(
            fill_merge("Hi {first name}, ({Email}) {unknown} {", &eva(), false),
            "Hi Eva, (eva@northwind.example) {unknown} {"
        );
        assert_eq!(
            fill_merge("<p>Beste {voornaam},</p><p>{naam}</p>", &eva(), true),
            "<p>Beste Eva,</p><p>Eva &lt;Smit&gt;</p>"
        );
        assert_eq!(
            fill_merge("{FirstName}{first_name}", &eva(), false),
            "EvaEva"
        );
        assert!(has_merge_fields("Dear {first name}"));
        assert!(has_merge_fields("{e-mail}"));
        assert!(!has_merge_fields("{json: 1}"));
        assert!(!has_merge_fields("no braces"));
    }

    #[test]
    fn first_names() {
        assert_eq!(first_name_for(Some("Eva"), Some("Dr. E. Smit")), "Eva");
        assert_eq!(first_name_for(None, Some("Eva Smit")), "Eva");
        assert_eq!(first_name_for(None, Some("Smit, Eva")), "Eva");
        assert_eq!(first_name_for(None, Some("eva@x.example")), "");
        assert_eq!(first_name_for(Some("  "), None), "");
    }
}
