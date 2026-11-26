//! Judge a domain's published mail authentication (SPF, DKIM, DMARC, MX)
//! against common best practice.

use super::{Finding, Level};

/// The TXT records that start with `v=<version>` (case-insensitive).
fn versioned<'a>(txts: &'a [String], version: &str) -> Vec<&'a str> {
    txts.iter()
        .map(|t| t.trim())
        .filter(|t| {
            t.get(..version.len())
                .is_some_and(|p| p.eq_ignore_ascii_case(version))
                && t[version.len()..]
                    .chars()
                    .next()
                    .is_none_or(|c| c == ' ' || c == ';')
        })
        .collect()
}

/// `tag=value` pairs of a DKIM / DMARC record (tags lower case).
pub fn tags(record: &str) -> Vec<(String, String)> {
    record
        .split(';')
        .filter_map(|p| {
            let (k, v) = p.split_once('=')?;
            Some((k.trim().to_ascii_lowercase(), v.trim().to_owned()))
        })
        .collect()
}

fn tag<'a>(tags: &'a [(String, String)], name: &str) -> Option<&'a str> {
    tags.iter()
        .find(|(k, _)| k == name)
        .map(|(_, v)| v.as_str())
}

/// SPF (the domain's TXT records): one `v=spf1` record ending in `-all`
/// (or `~all`), or delegating with `redirect=`.
pub fn check_spf(txts: &[String]) -> Finding {
    let spf = versioned(txts, "v=spf1");
    let record = match spf.as_slice() {
        [] => return Finding::new(Level::Problem, "spfMissing"),
        [one] => *one,
        _ => return Finding::new(Level::Problem, "spfMultiple").with(spf.join("\n")),
    };
    let terms: Vec<String> = record
        .split_whitespace()
        .skip(1)
        .map(str::to_ascii_lowercase)
        .collect();
    let finding = match terms
        .iter()
        .rev()
        .find(|t| t.ends_with("all"))
        .map(String::as_str)
    {
        Some("-all") => Finding::new(Level::Ok, "spfStrict"),
        Some("~all") => Finding::new(Level::Ok, "spfSoft"),
        Some("all" | "+all") => Finding::new(Level::Problem, "spfPassAll"),
        Some(_) => Finding::new(Level::Warning, "spfNeutral"),
        None if terms.iter().any(|t| t.starts_with("redirect=")) => {
            Finding::new(Level::Ok, "spfRedirect")
        }
        None => Finding::new(Level::Warning, "spfNeutral"),
    };
    finding.with(record)
}

/// DMARC (TXT records of `_dmarc.<domain>`): p=quarantine or reject, with
/// aggregate reports (`rua`), for all mail (`pct` 100).
pub fn check_dmarc(txts: &[String]) -> Finding {
    let dmarc = versioned(txts, "v=DMARC1");
    let record = match dmarc.as_slice() {
        [] => return Finding::new(Level::Problem, "dmarcMissing"),
        [one] => *one,
        _ => return Finding::new(Level::Problem, "dmarcMultiple").with(dmarc.join("\n")),
    };
    let t = tags(record);
    let policy = tag(&t, "p").unwrap_or_default().to_ascii_lowercase();
    let finding = if policy != "quarantine" && policy != "reject" {
        Finding::new(Level::Warning, "dmarcMonitorOnly")
    } else if tag(&t, "rua").is_none_or(str::is_empty) {
        Finding::new(Level::Warning, "dmarcNoReports")
    } else if tag(&t, "pct")
        .and_then(|p| p.parse::<u32>().ok())
        .is_some_and(|p| p < 100)
    {
        Finding::new(Level::Warning, "dmarcPartial")
    } else {
        Finding::new(Level::Ok, "dmarcGood")
    };
    finding.with(record)
}

/// DKIM: the TXT records found per selector tried (`<selector>._domainkey.<domain>`).
/// `known` says whether the selectors are the ones the server signs with
/// (from Stalwart or seen in sent mail) or just common guesses.
pub fn check_dkim(found: &[(String, Vec<String>)], known: bool) -> Finding {
    let mut good = Vec::new();
    let mut revoked = Vec::new();
    for (selector, txts) in found {
        let Some(record) = txts.iter().find(|t| {
            t.contains("p=") && (t.trim_start().starts_with("v=DKIM1") || !t.contains("v="))
        }) else {
            continue;
        };
        match tag(&tags(record), "p") {
            Some(p) if !p.is_empty() => good.push(selector.as_str()),
            _ => revoked.push(selector.as_str()),
        }
    }
    let missing: Vec<&str> = found
        .iter()
        .map(|(s, _)| s.as_str())
        .filter(|s| !good.contains(s) && !revoked.contains(s))
        .collect();
    if !good.is_empty() {
        if known && !missing.is_empty() {
            // The server signs with a selector that isn't published.
            return Finding::new(Level::Warning, "dkimSomeMissing").with(missing.join(", "));
        }
        Finding::new(Level::Ok, "dkimFound").with(good.join(", "))
    } else if !revoked.is_empty() {
        Finding::new(Level::Problem, "dkimRevoked").with(revoked.join(", "))
    } else if found.is_empty() {
        Finding::new(Level::Warning, "dkimNoSelector")
    } else if known {
        Finding::new(Level::Problem, "dkimMissing").with(missing.join(", "))
    } else {
        Finding::new(Level::Warning, "dkimNotFound").with(missing.join(", "))
    }
}

/// MX: at least one mail host, and not the "null MX" (`0 .`, RFC 7505).
pub fn check_mx(mx: &[String]) -> Finding {
    if mx.is_empty() {
        return Finding::new(Level::Problem, "mxMissing");
    }
    let hosts: Vec<&str> = mx
        .iter()
        .filter_map(|r| r.split_whitespace().nth(1))
        .collect();
    if hosts.iter().all(|h| h.is_empty() || *h == ".") || mx.iter().any(|r| r.trim() == "0") {
        return Finding::new(Level::Problem, "mxNull");
    }
    Finding::new(Level::Ok, "mxOk").with(mx.join(", "))
}

/// DKIM selectors in `DKIM-Signature` headers that sign for `domain`.
pub fn dkim_selectors(headers: &[String], domain: &str) -> Vec<String> {
    let mut out: Vec<String> = Vec::new();
    for h in headers {
        let t = tags(&h.split_whitespace().collect::<Vec<_>>().join(" "));
        let (Some(d), Some(s)) = (tag(&t, "d"), tag(&t, "s")) else {
            continue;
        };
        let s = s.replace(' ', "");
        if d.eq_ignore_ascii_case(domain) && super::dns::valid_name(&s) && !out.contains(&s) {
            out.push(s);
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    fn v(items: &[&str]) -> Vec<String> {
        items.iter().map(|s| s.to_string()).collect()
    }

    #[test]
    fn spf() {
        let c = |r: &[&str]| check_spf(&v(r));
        assert_eq!(c(&["v=spf1 mx -all"]).level, Level::Ok);
        assert_eq!(c(&["v=spf1 mx -all"]).code, "spfStrict");
        assert_eq!(c(&["other", "V=SPF1 include:x.net ~ALL"]).code, "spfSoft");
        assert_eq!(c(&["v=spf1 mx ?all"]).code, "spfNeutral");
        assert_eq!(c(&["v=spf1 mx"]).level, Level::Warning);
        assert_eq!(c(&["v=spf1 +all"]).code, "spfPassAll");
        assert_eq!(c(&["v=spf1 redirect=_spf.example.net"]).code, "spfRedirect");
        assert_eq!(c(&[]).code, "spfMissing");
        assert_eq!(c(&["v=spf10 nonsense"]).code, "spfMissing", "not v=spf1");
        assert_eq!(c(&["v=spf1 -all", "v=spf1 mx -all"]).code, "spfMultiple");
        assert_eq!(
            c(&["v=spf1 mx -all"]).detail.as_deref(),
            Some("v=spf1 mx -all")
        );
    }

    #[test]
    fn dmarc() {
        let c = |r: &str| check_dmarc(&v(&[r])).code;
        assert_eq!(
            c("v=DMARC1; p=reject; rua=mailto:d@example.org"),
            "dmarcGood"
        );
        assert_eq!(
            c("v=DMARC1;p=quarantine;rua=mailto:d@example.org;pct=100"),
            "dmarcGood"
        );
        assert_eq!(
            c("v=DMARC1; p=none; rua=mailto:d@example.org"),
            "dmarcMonitorOnly"
        );
        assert_eq!(c("v=DMARC1; p=reject"), "dmarcNoReports");
        assert_eq!(
            c("v=DMARC1; p=reject; rua=mailto:x@y; pct=20"),
            "dmarcPartial"
        );
        assert_eq!(c("v=DMARC1"), "dmarcMonitorOnly");
        assert_eq!(check_dmarc(&[]).code, "dmarcMissing");
        assert_eq!(
            check_dmarc(&v(&["v=DMARC1; p=none", "v=DMARC1; p=reject"])).code,
            "dmarcMultiple"
        );
        assert_eq!(
            check_dmarc(&v(&["v=DMARC1; p=reject; rua=mailto:a@b"])).level,
            Level::Ok
        );
    }

    #[test]
    fn dkim() {
        let key = "v=DKIM1; k=rsa; p=MIIBIjAN".to_string();
        let found = |s: &str, r: &[String]| (s.to_string(), r.to_vec());
        let ok = check_dkim(
            &[found("a", std::slice::from_ref(&key)), found("b", &[])],
            false,
        );
        assert_eq!((ok.code, ok.detail.as_deref()), ("dkimFound", Some("a")));
        let partial = check_dkim(
            &[found("a", std::slice::from_ref(&key)), found("b", &[])],
            true,
        );
        assert_eq!(
            (partial.code, partial.detail.as_deref()),
            ("dkimSomeMissing", Some("b"))
        );
        assert_eq!(
            check_dkim(&[found("a", &["v=DKIM1; p=".into()])], true).code,
            "dkimRevoked"
        );
        assert_eq!(check_dkim(&[found("a", &[])], true).level, Level::Problem);
        assert_eq!(check_dkim(&[found("a", &[])], false).code, "dkimNotFound");
        assert_eq!(check_dkim(&[], false).code, "dkimNoSelector");
        // A record without v= still counts (v is optional in DKIM keys).
        assert_eq!(
            check_dkim(&[found("a", &["k=ed25519; p=abc".into()])], true).code,
            "dkimFound"
        );
    }

    #[test]
    fn mx() {
        assert_eq!(check_mx(&v(&["10 mail.example.org"])).code, "mxOk");
        assert_eq!(check_mx(&[]).code, "mxMissing");
        assert_eq!(check_mx(&v(&["0 "])).code, "mxNull");
        assert_eq!(check_mx(&v(&["0"])).code, "mxNull");
    }

    #[test]
    fn selectors_from_signatures() {
        let headers = v(&[
            "v=1; a=rsa-sha256; c=relaxed/relaxed; d=example.org;\r\n\ts=v1-rsa-20261126; h=From:To; bh=x; b=y",
            "v=1; a=ed25519-sha256; d=Example.org; s=v1-ed25519-20261126; b=z",
            "v=1; d=other.net; s=foreign; b=z",
            "v=1; d=example.org; s=v1-rsa-20261126; b=again",
            "v=1; d=example.org; s=bad selector!; b=z",
        ]);
        assert_eq!(
            dkim_selectors(&headers, "example.org"),
            ["v1-rsa-20261126", "v1-ed25519-20261126"]
        );
    }
}
