//! Mail filters and the out-of-office reply, as edited in Tern, and the Sieve
//! script (RFC 5228) generated from them.
//!
//! Tern owns one script ("tern"). It starts with a comment line holding the
//! rules as JSON, so Tern reads back exactly what it wrote (it never parses
//! Sieve). Actions run in a fixed order per rule: flags first (they apply to
//! the following fileinto/keep), then forwarding, then moving, then stop.

use serde::{Deserialize, Serialize};

mod masked;
mod screener;
pub use masked::{MaskedAddress, masked_address, masked_tag, tag_for, tag_of};
pub use screener::{SCREENER_FOLDER, Screener, SenderEntry, sender_entry};

/// Name of the script Tern manages on the server.
pub const SCRIPT_NAME: &str = "tern";
const MARKER: &str = "# tern-filters: ";

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
pub struct Vacation {
    pub enabled: bool,
    /// First and last day (YYYY-MM-DD, UTC), both optional.
    pub from_date: Option<String>,
    pub to_date: Option<String>,
    pub subject: String,
    pub text: String,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum Field {
    From,
    /// To or Cc.
    To,
    Subject,
    /// The message text (Sieve `body`).
    Body,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum Op {
    Contains,
    NotContains,
    Is,
    IsNot,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Condition {
    pub field: Field,
    pub op: Op,
    pub value: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "type", rename_all = "camelCase")]
pub enum Action {
    /// Move to a folder (by id, so renames don't break it; the name is a fallback).
    #[serde(rename_all = "camelCase")]
    Move {
        mailbox_id: String,
        mailbox_name: String,
    },
    MarkRead,
    Flag,
    /// Forward a copy (`keep`) or forward only.
    #[serde(rename_all = "camelCase")]
    Forward {
        address: String,
        keep: bool,
    },
    /// Move to Trash.
    Delete,
    /// Don't apply later rules.
    Stop,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct Rule {
    pub name: String,
    pub enabled: bool,
    /// Any condition matches (instead of all).
    pub any: bool,
    pub conditions: Vec<Condition>,
    pub actions: Vec<Action>,
}

impl Default for Rule {
    fn default() -> Self {
        Self {
            name: String::new(),
            enabled: true,
            any: false,
            conditions: vec![],
            actions: vec![],
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
pub struct Filters {
    pub rules: Vec<Rule>,
    pub vacation: Vacation,
    /// Hand-written Sieve appended after the rules (advanced).
    pub extra: String,
    /// First-time senders wait in a Screener folder; blocked senders go to Trash.
    pub screener: Screener,
    /// Masked addresses (`you+tag@…`); switched-off ones go to Trash.
    pub masked: Vec<MaskedAddress>,
}

impl Filters {
    /// Whether a script is needed at all (otherwise the server's standard
    /// out-of-office setting is enough).
    pub fn needs_script(&self) -> bool {
        self.rules.iter().any(|r| r.enabled && r.is_complete())
            || !self.extra.trim().is_empty()
            || self.screener.needs_script()
            || self.masked.iter().any(|m| m.blocked)
    }
}

impl Filters {
    /// Add `rule` at the end unless an enabled rule with the same conditions
    /// and actions is already there. Returns whether it was added.
    pub fn add_rule_once(&mut self, rule: Rule) -> bool {
        let same = self.rules.iter().any(|r| {
            r.enabled
                && r.any == rule.any
                && r.conditions == rule.conditions
                && r.actions == rule.actions
        });
        if !same {
            self.rules.push(rule);
        }
        !same
    }
}

/// "Always … mail from `address`" (from the reader or the message list):
/// one rule matching the sender's address exactly (not the display name).
/// `None` unless `address` is one address and `action` is a move, mark read
/// or delete.
pub fn sender_rule(name: &str, address: &str, action: Action) -> Option<Rule> {
    let address = address.trim().to_lowercase();
    let one = crate::parse_addresses(&address).ok()?;
    if one.len() != 1 || !address.contains('@') {
        return None;
    }
    if !matches!(
        action,
        Action::Move { .. } | Action::MarkRead | Action::Delete
    ) {
        return None;
    }
    Some(Rule {
        name: name.trim().to_owned(),
        enabled: true,
        any: false,
        conditions: vec![Condition {
            field: Field::From,
            op: Op::Is,
            value: address,
        }],
        actions: vec![action],
    })
}

impl Rule {
    /// A rule does something only with a condition and an action.
    pub fn is_complete(&self) -> bool {
        self.conditions.iter().any(|c| !c.value.trim().is_empty()) && !self.actions.is_empty()
    }
}

/// Problems the user has to fix before saving.
pub fn validate(filters: &Filters) -> Result<(), String> {
    for (i, r) in filters.rules.iter().enumerate() {
        let name = if r.name.trim().is_empty() {
            format!("Rule {}", i + 1)
        } else {
            r.name.trim().to_owned()
        };
        if r.conditions.iter().all(|c| c.value.trim().is_empty()) {
            return Err(format!("{name}: add a condition"));
        }
        if r.actions.is_empty() {
            return Err(format!("{name}: choose what to do"));
        }
        for a in &r.actions {
            match a {
                Action::Move { mailbox_id, .. } if mailbox_id.is_empty() => {
                    return Err(format!("{name}: choose a folder"));
                }
                Action::Forward { address, .. }
                    if crate::parse_addresses(address).map(|a| a.len()).ok() != Some(1) =>
                {
                    return Err(format!("{name}: not a valid email address: {address}"));
                }
                _ => {}
            }
        }
    }
    let v = &filters.vacation;
    if v.enabled && v.text.trim().is_empty() {
        return Err("Out of office: write the reply text".into());
    }
    for d in [&v.from_date, &v.to_date].into_iter().flatten() {
        // Compared as text (here and in Sieve): exactly YYYY-MM-DD.
        if d.len() != 10 || crate::parse_date(d).is_none() {
            return Err(format!("Out of office: not a date (YYYY-MM-DD): {d}"));
        }
    }
    if let (Some(a), Some(b)) = (&v.from_date, &v.to_date)
        && a > b
    {
        return Err("Out of office: the last day is before the first".into());
    }
    let s = &filters.screener;
    for e in s.allowed.iter().chain(&s.blocked) {
        if sender_entry(e).is_none() {
            return Err(format!("Screener: not an address or domain: {e}"));
        }
    }
    let mut seen = std::collections::HashSet::new();
    for m in &filters.masked {
        let Some(tag) = masked_tag(&m.tag) else {
            return Err(format!("Masked address: not a valid tag: {}", m.tag));
        };
        if !seen.insert(tag) {
            return Err(format!("Masked address: used twice: {}", m.tag));
        }
    }
    Ok(())
}

/// A Sieve quoted string.
fn quote(s: &str) -> String {
    let mut out = String::with_capacity(s.len() + 2);
    out.push('"');
    for ch in s.chars() {
        match ch {
            '"' | '\\' => {
                out.push('\\');
                out.push(ch);
            }
            '\r' => {}
            _ => out.push(ch),
        }
    }
    out.push('"');
    out
}

fn string_list(items: &[String]) -> String {
    format!(
        "[{}]",
        items
            .iter()
            .map(|s| quote(s))
            .collect::<Vec<_>>()
            .join(", ")
    )
}

fn test(c: &Condition, req: &mut Requires) -> Option<String> {
    let value = c.value.trim();
    if value.is_empty() {
        return None;
    }
    let (negate, matcher) = match c.op {
        Op::Contains => (false, ":contains"),
        Op::NotContains => (true, ":contains"),
        Op::Is => (false, ":is"),
        Op::IsNot => (true, ":is"),
    };
    let t = match c.field {
        // "is" compares the address only; "contains" also sees the display name.
        Field::From if matcher == ":is" => format!("address :all :is \"from\" {}", quote(value)),
        Field::From => format!("header :contains \"from\" {}", quote(value)),
        Field::To if matcher == ":is" => {
            format!("address :all :is [\"to\", \"cc\"] {}", quote(value))
        }
        Field::To => format!("header :contains [\"to\", \"cc\"] {}", quote(value)),
        Field::Subject => format!("header {matcher} \"subject\" {}", quote(value)),
        Field::Body => {
            req.body = true;
            format!("body :text {matcher} {}", quote(value))
        }
    };
    Some(if negate { format!("not {t}") } else { t })
}

#[derive(Default)]
struct Requires {
    envelope: bool,
    subaddress: bool,
    fileinto: bool,
    mailboxid: bool,
    special_use: bool,
    flags: bool,
    copy: bool,
    body: bool,
    vacation: bool,
    date: bool,
    variables: bool,
}

impl Requires {
    fn line(&self) -> Option<String> {
        let mut list = Vec::new();
        for (on, name) in [
            (self.body, "body"),
            (self.copy, "copy"),
            (self.date, "date"),
            (self.envelope, "envelope"),
            (self.fileinto, "fileinto"),
            (self.flags, "imap4flags"),
            (self.mailboxid, "mailboxid"),
            (self.date, "relational"),
            (self.special_use, "special-use"),
            (self.subaddress, "subaddress"),
            (self.vacation, "vacation"),
            (self.variables, "variables"),
        ] {
            if on {
                list.push(name.to_owned());
            }
        }
        (!list.is_empty()).then(|| format!("require {};", string_list(&list)))
    }
}

/// `mark_filed`: rules that file the mail (or forward it away) set a variable,
/// so the screener leaves it alone.
fn rule_block(rule: &Rule, req: &mut Requires, mark_filed: bool) -> Option<String> {
    if !rule.enabled || !rule.is_complete() {
        return None;
    }
    let tests: Vec<String> = rule
        .conditions
        .iter()
        .filter_map(|c| test(c, req))
        .collect();
    let cond = if tests.len() == 1 {
        tests[0].clone()
    } else {
        format!(
            "{}({})",
            if rule.any { "anyof" } else { "allof" },
            tests.join(", ")
        )
    };
    // Flags, then forwarding, then filing, then stop.
    let rank = |a: &Action| match a {
        Action::MarkRead | Action::Flag => 0,
        Action::Forward { .. } => 1,
        Action::Move { .. } | Action::Delete => 2,
        Action::Stop => 3,
    };
    let mut actions = rule.actions.clone();
    actions.sort_by_key(rank);
    let mut body = Vec::new();
    for a in &actions {
        body.push(match a {
            Action::MarkRead => {
                req.flags = true;
                "addflag \"\\\\Seen\";".to_owned()
            }
            Action::Flag => {
                req.flags = true;
                "addflag \"\\\\Flagged\";".to_owned()
            }
            Action::Forward { address, keep } => {
                if *keep {
                    req.copy = true;
                    format!("redirect :copy {};", quote(address.trim()))
                } else {
                    format!("redirect {};", quote(address.trim()))
                }
            }
            Action::Move {
                mailbox_id,
                mailbox_name,
            } => {
                req.fileinto = true;
                req.mailboxid = true;
                format!(
                    "fileinto :mailboxid {} {};",
                    quote(mailbox_id),
                    quote(mailbox_name)
                )
            }
            Action::Delete => {
                req.fileinto = true;
                req.special_use = true;
                "fileinto :specialuse \"\\\\Trash\" \"Trash\";".to_owned()
            }
            Action::Stop => "stop;".to_owned(),
        });
    }
    let files = actions.iter().any(|a| {
        matches!(
            a,
            Action::Move { .. } | Action::Delete | Action::Forward { keep: false, .. }
        )
    });
    if mark_filed && files {
        req.variables = true;
        let at = body.iter().position(|l| l == "stop;").unwrap_or(body.len());
        body.insert(at, format!("set \"{}\" \"1\";", screener::FILED_VAR));
    }
    let label = rule.name.replace(['\n', '\r'], " ");
    Some(format!(
        "# {}\nif {cond} {{\n{}\n}}",
        if label.trim().is_empty() {
            "Rule"
        } else {
            label.trim()
        },
        body.iter()
            .map(|l| format!("    {l}"))
            .collect::<Vec<_>>()
            .join("\n")
    ))
}

fn vacation_block(v: &Vacation, own_addresses: &[String], req: &mut Requires) -> Option<String> {
    if !v.enabled || v.text.trim().is_empty() {
        return None;
    }
    req.vacation = true;
    let mut tests = vec![
        // Never answer mailing lists, bulk mail or other robots.
        "not exists [\"list-id\", \"list-unsubscribe\", \"auto-submitted\"]".to_owned(),
        "not header :contains \"precedence\" [\"list\", \"bulk\", \"junk\"]".to_owned(),
    ];
    if let Some(from) = &v.from_date {
        req.date = true;
        tests.push(format!(
            "currentdate :value \"ge\" \"date\" {}",
            quote(from)
        ));
    }
    if let Some(to) = &v.to_date {
        req.date = true;
        tests.push(format!("currentdate :value \"le\" \"date\" {}", quote(to)));
    }
    let mut args = String::from(":days 3");
    if !v.subject.trim().is_empty() {
        args.push_str(&format!(" :subject {}", quote(v.subject.trim())));
    }
    if !own_addresses.is_empty() {
        args.push_str(&format!(" :addresses {}", string_list(own_addresses)));
    }
    Some(format!(
        "# Out of office\nif allof({}) {{\n    vacation {args} {};\n}}",
        tests.join(", "),
        quote(v.text.trim())
    ))
}

/// The complete script without known people (see [`sieve_script_with`]).
pub fn sieve_script(filters: &Filters, own_addresses: &[String]) -> String {
    sieve_script_with(filters, own_addresses, &[])
}

/// The complete script. `own_addresses` are the account's sending addresses
/// (the out-of-office reply only answers mail sent to them; the screener lets
/// them in). `known`: people the screener lets in besides the allow-list
/// (contacts, people written to), not stored in the JSON.
///
/// Order: blocked senders and switched-off masked addresses (Trash, nothing
/// else runs, no out-of-office reply),
/// out of office, the rules (a rule that files or stops wins over the
/// screener), the screener, then the hand-written part.
pub fn sieve_script_with(filters: &Filters, own_addresses: &[String], known: &[String]) -> String {
    let mut req = Requires::default();
    let blocked = screener::block_block(&filters.screener, &mut req);
    let masked = masked::block(&filters.masked, &mut req);
    let vacation = vacation_block(&filters.vacation, own_addresses, &mut req);
    let screen = screener::screen_block(&filters.screener, known, own_addresses, &mut req);
    let rules: Vec<String> = filters
        .rules
        .iter()
        .filter_map(|r| rule_block(r, &mut req, screen.is_some()))
        .collect();
    // The extra part declares its own `require`s; Sieve allows several.
    let json = serde_json::to_string(filters).expect("filters serialize");
    let mut out = format!(
        "{MARKER}{json}\n# Generated by Tern. Edit the filters in Tern: changes made here are replaced.\n"
    );
    if let Some(line) = req.line() {
        out.push_str(&line);
        out.push('\n');
    }
    let extra = filters.extra.trim();
    // `require` must come first, so hoist the extra part's require lines.
    let (extra_requires, extra_body): (Vec<&str>, Vec<&str>) = extra
        .lines()
        .partition(|l| l.trim_start().starts_with("require "));
    for l in extra_requires {
        out.push_str(l.trim());
        out.push('\n');
    }
    for block in blocked
        .into_iter()
        .chain(masked)
        .chain(vacation)
        .chain(rules)
        .chain(screen)
    {
        out.push('\n');
        out.push_str(&block);
        out.push('\n');
    }
    let extra_body = extra_body.join("\n");
    if !extra_body.trim().is_empty() {
        out.push_str("\n# Extra (written by hand)\n");
        out.push_str(extra_body.trim());
        out.push('\n');
    }
    out
}

/// [`sieve_script_with`] within `max_size` bytes (the server's limit): known
/// people are dropped from the end of the list (callers put the most
/// relevant first) until it fits. Returns the script and how many known
/// people it holds.
pub fn sieve_script_fitting(
    filters: &Filters,
    own_addresses: &[String],
    known: &[String],
    max_size: usize,
) -> (String, usize) {
    let mut n = known.len();
    loop {
        let script = sieve_script_with(filters, own_addresses, &known[..n]);
        if script.len() <= max_size || n == 0 {
            return (script, n);
        }
        // Each entry costs its length plus quotes and ", ".
        let over = script.len() - max_size;
        let mut freed = 0;
        while n > 0 && freed < over {
            n -= 1;
            freed += known[n].len() + 4;
        }
    }
}

/// The filters stored in a script Tern wrote (None for other scripts).
pub fn filters_from_script(script: &str) -> Option<Filters> {
    let line = script.lines().next()?.strip_prefix(MARKER)?;
    serde_json::from_str(line).ok()
}

#[cfg(test)]
mod tests;
